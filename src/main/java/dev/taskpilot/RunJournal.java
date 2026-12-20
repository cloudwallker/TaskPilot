package dev.taskpilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import static dev.taskpilot.AgentLoop.*;
import static dev.taskpilot.KnowledgeIndex.Document;

/**
 * Durable request identity and a bounded SSE projection over the existing H2 results.
 * The caller owns the workspace monitor and transaction. No event list or subscriber
 * queue is persisted: start, wait_ms, the immutable step prefix and finish suffice.
 */
final class RunJournal {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Pattern KEY=Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final int VERSION=1;
    static final class Conflict extends RuntimeException {
        Conflict(String reason) { super(reason); }
    }
    static final class Missing extends RuntimeException {}
    record Receipt(String id,String thread,String mode,String requestId,boolean replayed,
                   String resumedFrom,int reusedSteps) {}
    record Frame(int seq,String event,String thread,String id,Object value) {}
    record Batch(List<Frame> frames,boolean terminal) {}
    record Revision(int count,String digest) {
        static Revision of(List<Document> docs) throws IOException {
            try {
                byte[] hash=MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(docs));
                return new Revision(docs.size(),HexFormat.of().formatHex(hash));
            } catch(NoSuchAlgorithmException e) {throw new AssertionError(e);}
        }
        // Imports are append-only. A changed or missing prefix must never be silently replaced.
        List<Document> resolve(List<Document> current) throws IOException {
            if(count<0 || count>current.size()) return null;
            var subset=current.subList(0,count);
            return equals(of(subset))?subset:null;
        }
    }
    record Snapshot(int version,Revision revision,List<Exchange> history) {
        Snapshot(Revision revision,List<Exchange> history) { this(VERSION,revision,List.copyOf(history)); }
    }
    record Request(String key,boolean useModel,String parent,int reusedSteps) {
        Request {
            validate(key);
        }
        static void validate(String key) {
            if(key==null || !KEY.matcher(key).matches()) throw new IllegalArgumentException("请求编号格式错误");
        }
    }

    record Row(String id,String thread,String question,String mode,Result result,Long waitMs,
               Request request,String child,Snapshot snapshot) {
        boolean terminal() {
            return !Set.of("QUEUED","RUNNING").contains(result.status());
        }
        Receipt receipt(boolean replayed) {
            return new Receipt(id,thread,mode,request.key(),replayed,request.parent(),request.reusedSteps());
        }
        String resumeHint(String currentModel) {
            if(!result.status().equals("INTERRUPTED")) return "";
            if(child!=null) return "已创建后续任务，请查看续跑记录。";
            if(request==null || snapshot==null) return "没有可用的执行快照，请核对内容后重新发送。";
            if(snapshot.version()!=VERSION) return "快照版本不兼容，请重新发送。";
            if(request.useModel() && !mode.equals(currentModel)) return "请先启用原来的本机模型。";
            if(result.steps().size()>=MAX_STEPS || result.elapsedMs()>=AgentLoop.BUDGET_MILLIS)
                return "上次运行已用完工具或时间预算。";
            return "";
        }
        int lastSeq() {
            return request==null ? 0 : 1+(waitMs==null?0:1+result.steps().size())+(terminal()?1:0);
        }
        Batch events(int after) {
            if(request==null) throw new Conflict("旧版任务请从历史记录查看。");
            if(after<0 || after>lastSeq()) throw new Conflict("事件序号超出当前记录范围。");
            var frames=new ArrayList<Frame>(MAX_STEPS+3);
            int n=1;
            if(after<1) frames.add(new Frame(n,"start",thread,id,receipt(false)));
            if(waitMs!=null) {
                if(++n>after) frames.add(new Frame(n,"running",thread,id,Map.of("waitMs",waitMs)));
                for(Step step:result.steps())
                    if(++n>after) frames.add(new Frame(n,"step",thread,id,step));
            }
            if(terminal() && ++n>after) frames.add(new Frame(n,"finish",thread,id,result));
            return new Batch(List.copyOf(frames),terminal());
        }
    }

    private final Connection db;
    RunJournal(Connection db) throws SQLException {
        this.db=db;
        try(var s=db.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS agent_requests (
                      run_id VARCHAR(48) PRIMARY KEY REFERENCES agent_runs(id),
                      thread_id VARCHAR(48) NOT NULL REFERENCES agent_threads(id),
                      request_id VARCHAR(80) NOT NULL, use_model BOOLEAN NOT NULL,
                      parent_id VARCHAR(48) UNIQUE REFERENCES agent_runs(id),
                      reused_steps INTEGER NOT NULL, snapshot CLOB,
                      UNIQUE(thread_id,request_id))""");
        }
    }
    void bind(String id,String thread,Request request,Snapshot snapshot) throws SQLException,IOException {
        try(var q=db.prepareStatement("""
                INSERT INTO agent_requests(run_id,thread_id,request_id,use_model,parent_id,reused_steps,snapshot)
                VALUES(?,?,?,?,?,?,?)""")) {
            q.setString(1,id);
            q.setString(2,thread);
            q.setString(3,request.key());
            q.setBoolean(4,request.useModel());
            q.setString(5,request.parent());
            q.setInt(6,request.reusedSteps());
            q.setString(7,snapshot==null?null:JSON.writeValueAsString(snapshot));
            q.executeUpdate();
        }
    }
    void capture(String id,Snapshot snapshot) throws IOException,SQLException {
        try(var q=db.prepareStatement("UPDATE agent_requests SET snapshot=? WHERE run_id=? AND snapshot IS NULL")) {
            q.setString(1,JSON.writeValueAsString(snapshot));
            q.setString(2,id);
            if(q.executeUpdate()!=1) throw new IllegalStateException("snapshot already captured");
        }
    }
    private static final String ROWS="""
            SELECT r.id,r.thread_id,r.question,r.mode_name,r.phase,r.detail,r.wait_ms,
                   a.request_id,a.use_model,a.parent_id,a.reused_steps,c.run_id,a.snapshot
            FROM agent_runs r
            LEFT JOIN agent_requests a ON r.id=a.run_id
            LEFT JOIN agent_requests c ON r.id=c.parent_id
            WHERE r.thread_id=?
            """;
    // A newer or damaged resume payload must not hide the underlying receipt, history or SSE.
    // Only the explicit continuation operation requires a compatible snapshot.
    private static Snapshot decode(String encoded) {
        if(encoded==null) return null;
        try {
            var tree=JSON.readTree(encoded);
            if(tree==null || !tree.path("version").isInt()) return null;
            int version=tree.get("version").intValue();
            if(version!=VERSION) return new Snapshot(version,null,List.of());
            var value=JSON.treeToValue(tree,Snapshot.class);
            if(value.revision()==null || value.revision().digest()==null ||
                    value.history()==null || value.history().size()>4) return null;
            for(var turn:value.history()) {
                if(turn==null || turn.question()==null || turn.answer()==null) return null;
                for(var source:turn.references())
                    if(source.ref()==null || source.title()==null || source.text()==null) return null;
            }
            return value;
        } catch(IOException | IllegalArgumentException invalid) {
            return null;
        }
    }
    private Row read(ResultSet r) throws SQLException,IOException {
        var result=JSON.readValue(r.getString(6),Result.class);
        if("INTERRUPTED".equals(r.getString(5))) result=result.withStatus("INTERRUPTED",AgentWorkspace.INTERRUPTED);
        Request request=r.getString(8)==null?null:
                new Request(r.getString(8),r.getBoolean(9),r.getString(10),r.getInt(11));
        String encoded=result.status().equals("INTERRUPTED")?r.getString(13):null;
        Snapshot snapshot=decode(encoded);
        return new Row(r.getString(1),r.getString(2),r.getString(3),r.getString(4),result,
                r.getObject(7,Long.class),request,r.getString(12),snapshot);
    }
    Row byKey(String thread,String key) throws SQLException,IOException {
        Request.validate(key);
        return select(thread,key,true);
    }
    Row byId(String thread,String id) throws SQLException,IOException {
        Row row=select(thread,id,false);
        if(row==null) throw new Missing();
        return row;
    }
    private Row select(String thread,String value,boolean byKey) throws SQLException,IOException {
        try(var q=db.prepareStatement(ROWS+(byKey?" AND a.thread_id=r.thread_id AND a.request_id=?":" AND r.id=?"))) {
            q.setString(1,thread);
            q.setString(2,value);
            try(var r=q.executeQuery()) {return r.next()?read(r):null;}
        }
    }
    List<Row> history(String thread) throws SQLException,IOException {
        var rows=new ArrayList<Row>();
        try(var q=db.prepareStatement(ROWS+" ORDER BY r.n DESC LIMIT 40")) {
            q.setString(1,thread);
            try(var r=q.executeQuery()) {while(r.next()) rows.add(read(r));}
        }
        return rows.reversed();
    }
}
