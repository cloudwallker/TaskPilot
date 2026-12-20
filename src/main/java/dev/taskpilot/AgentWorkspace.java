package dev.taskpilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.taskpilot.AgentLoop.*;
import static dev.taskpilot.KnowledgeIndex.Document;
import static dev.taskpilot.RunJournal.*;

/** Single-user durable conversations. The JDBC lock is never held during inference or HTTP writes. */
final class AgentWorkspace implements AutoCloseable {
    private static final ObjectMapper JSON=new ObjectMapper();
    static final class Busy extends RuntimeException {}
    record Conversation(String id,String title,int count) {}
    record DocInfo(String id,String title,int length) {}
    record Message(String id,String question,String mode,Result result,Long waitMs,
                   String requestId,String resumedFrom,String resumedBy,int reusedSteps,
                   boolean resumable,String resumeHint,int lastSeq) {}
    private record Event(String name,Object value) {}

    static final class Run {
        private final String id=UUID.randomUUID().toString();
        private final String thread, question, mode;
        private final AgentLoop agent;
        // One running notification, up to MAX_STEPS checkpoints and one terminal event.
        private final BlockingQueue<Event> events=new ArrayBlockingQueue<>(MAX_STEPS+2);
        private Result saved=new Result("QUEUED","",List.of(),0,0,0,0);
        private Request request;
        private Snapshot original;
        private Revision revision;
        private long admitted, started, resumedElapsed;
        private boolean subscribed, terminal;
        private Thread worker;

        private Run(String thread,String question,String mode,AgentLoop agent) {
            this.thread=thread;
            this.question=question;
            this.mode=mode;
            this.agent=agent;
        }

        String id() { return id; }
        String thread() { return thread; }
        private Long waitMs() { return started==0?null:(started-admitted)/1_000_000; }
        private long elapsed() { return started==0?0:(System.nanoTime()-started)/1_000_000; }
        private Result partial(String status,String message) {
            return new Result(status,message,saved.steps(),saved.modelCalls(),saved.inputTokens(),
                    saved.outputTokens(),Math.max(saved.elapsedMs(),resumedElapsed+elapsed()),List.of(),
                    saved.corrections(),saved.duplicates());
        }
        private Map<String,String> summary() {
            return Map.of("id",id,"thread",thread,"status",terminal?"STOPPING":started==0?"QUEUED":"RUNNING");
        }
    }
    @FunctionalInterface interface Events { void emit(String event,Object data) throws IOException; }
    private final Connection db;
    private final RunJournal journal;
    private Revision revision;
    private final Model model;
    private final String modelName;
    private AgentTools tools;
    private KnowledgeIndex knowledge;
    static final int PARALLELISM=2, CAPACITY=4, PER_THREAD=2;
    private static final String INTERRUPT_PENDING=
            "UPDATE agent_runs SET phase='INTERRUPTED' WHERE phase IN ('QUEUED','RUNNING')";
    static final String INTERRUPTED="上次运行中断。已保留完成的步骤，未自动重试。";
    private final Map<String,Run> pending=new LinkedHashMap<>();
    private boolean closing;
    private static final String FIRST="inbox";
    private static final String EMPTY="新对话";

    AgentWorkspace(String url, Model model, String modelName) throws SQLException {
        this.model=model;
        this.modelName=modelName;
        db=DriverManager.getConnection(url);
        try (var q=db.createStatement()) {
            q.execute("CREATE TABLE IF NOT EXISTS agent_docs (n BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,title VARCHAR(90),content CLOB)");
            q.execute("CREATE TABLE IF NOT EXISTS agent_threads (n BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,id VARCHAR(48) UNIQUE,title VARCHAR(120))");
            q.execute("""
                    CREATE TABLE IF NOT EXISTS agent_runs (
                      n BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, id VARCHAR(48) UNIQUE,
                      thread_id VARCHAR(48) REFERENCES agent_threads(id), question VARCHAR(2048),
                      mode_name VARCHAR(100), phase VARCHAR(24), detail CLOB)""");
            q.execute("ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS wait_ms BIGINT");
            q.execute("CREATE INDEX IF NOT EXISTS agent_runs_thread ON agent_runs(thread_id,n)");
            journal=new RunJournal(db);
            q.execute(INTERRUPT_PENDING);
            boolean seed;
            try(var rows=q.executeQuery("SELECT COUNT(*) FROM agent_threads")) { rows.next(); seed=rows.getInt(1)==0; }
            if(seed) {
                db.setAutoCommit(false);
                try {
                    insertThread(FIRST);
                    insertDoc("星桥 · 计算资源价格","星桥项目使用标准计算节点，单价为每小时 8.5 元。费用按实际运行小时数结算。");
                    insertDoc("星桥 · 本月运行报告","星桥项目本月使用标准计算节点 36 小时。下月计划在此基础上减少 25% 的运行时长。");
                    insertDoc("各组用量.csv","team,hours,items\nNorth,12,36\nSouth,19,57\nWest,5,15");
                    db.commit();
                } catch(SQLException | RuntimeException e) { db.rollback(); throw e; }
                finally {db.setAutoCommit(true);}
            }
            reload();
        } catch (SQLException | RuntimeException e) { db.close(); throw e; }
    }

    private void reload() throws SQLException {
        List<Document> documents=new ArrayList<>();
        try(var q=db.createStatement();var r=q.executeQuery("SELECT n,title,content FROM agent_docs ORDER BY n")){
            while(r.next()) documents.add(new Document("D"+r.getLong(1),r.getString(2),r.getString(3)));
        }
        try {revision=Revision.of(documents);}
        catch(IOException failure) {throw new SQLException("cannot fingerprint corpus",failure);}
        knowledge=new KnowledgeIndex(documents);
        tools=AgentTools.standard(knowledge);
    }

    synchronized Map<String,Object> overview() throws SQLException {
        var active=pending.values().stream().map(Run::summary).toList();
        return Map.of("threads",threads(),"documents",knowledge.documents().stream()
                .map(d->new DocInfo(d.id(),d.title(),d.text().length())).toList(),"tools",tools.descriptions(),
                "model",modelName==null?"":modelName,"maxSteps",MAX_STEPS,
                "active",active.isEmpty()?Map.of():active.getFirst(),"activeRuns",active,
                "limits",Map.of("parallelism",PARALLELISM,"capacity",CAPACITY,"perThread",PER_THREAD));
    }

    synchronized Document document(String id) { return knowledge.document(id); }
    private String insertDoc(String title,String text) throws SQLException {
        try(var q=db.prepareStatement("INSERT INTO agent_docs(title,content) VALUES(?,?)",Statement.RETURN_GENERATED_KEYS)) {
            q.setString(1,title);
            q.setString(2,text);
            q.executeUpdate();
            try(var keys=q.getGeneratedKeys()) {keys.next();return "D"+keys.getLong(1);}
        }
    }
    synchronized Document add(String title,String text) throws SQLException {
        if(title.isBlank() || title.length()>90 || text.isBlank() || text.length()>32_000
                || title.chars().anyMatch(Character::isISOControl) || text.contains("\0"))
            throw new IllegalArgumentException("请填写 1 到 90 个字符的标题和 1 到 32000 个字符的正文");
        if(knowledge.documents().size()>=32 ||
                knowledge.documents().stream().mapToInt(d->d.text().length()).sum()+text.length()>260_000)
            throw new IllegalArgumentException("资料库最多 32 份资料，正文共 26 万字符");
        String id=insertDoc(title.strip(),text.strip());
        reload();
        return knowledge.document(id);
    }

    synchronized List<Conversation> threads() throws SQLException {
        List<Conversation> list=new ArrayList<>();
        try (var q=db.createStatement();var r=q.executeQuery("""
                SELECT t.id,t.title,COUNT(r.n) FROM agent_threads t
                LEFT JOIN agent_runs r ON r.thread_id=t.id
                GROUP BY t.id,t.title,t.n ORDER BY MAX(r.n) DESC NULLS LAST,t.n DESC""")) {
            while(r.next()) list.add(new Conversation(r.getString(1),r.getString(2),r.getInt(3)));
        }
        return List.copyOf(list);
    }
    private void insertThread(String id) throws SQLException {
        try(var q=db.prepareStatement("INSERT INTO agent_threads(id,title) VALUES(?,?)")) {
            q.setString(1,id);q.setString(2,EMPTY);q.executeUpdate();
        }
    }
    synchronized String createThread() throws SQLException {
        if(threads().size()>=250) throw new IllegalArgumentException("最多 250 个对话");
        String id=UUID.randomUUID().toString();
        insertThread(id);
        return id;
    }
    private void requireThread(String id) throws SQLException {
        try(var q=db.prepareStatement("SELECT 1 FROM agent_threads WHERE id=?")) {
            q.setString(1,id);
            try(var r=q.executeQuery()) {if(!r.next()) throw new IllegalArgumentException("没有这个对话");}
        }
    }
    synchronized List<Message> history(String thread) throws SQLException, IOException {
        requireThread(thread);
        var messages=new ArrayList<Message>();
        for(var row:journal.history(thread)) {
            var req=row.request();
            String hint=row.resumeHint(modelName);
            boolean interrupted=row.result().status().equals("INTERRUPTED");
            if(interrupted && hint.isEmpty() && row.snapshot().revision().resolve(knowledge.documents())==null)
                hint="资料已变更，无法使用原快照。";
            messages.add(new Message(row.id(),row.question(),row.mode(),row.result(),row.waitMs(),
                    req==null?null:req.key(),req==null?null:req.parent(),row.child(),
                    req==null?0:req.reusedSteps(),interrupted && hint.isEmpty(),hint,row.lastSeq()));
        }
        return List.copyOf(messages);
    }

    synchronized Receipt lookup(String thread,String key) throws SQLException,IOException {
        var row=journal.byKey(thread,key);
        if(row==null) throw new Missing();
        return row.receipt(true);
    }

    synchronized Receipt submit(String thread,String question,boolean useModel,String key)
            throws SQLException,IOException {
        var row=journal.byKey(thread,key);
        if(row!=null) {
            if(row.request().parent()!=null || row.request().useModel()!=useModel ||
                    !row.question().equals(question.strip()))
                throw new Conflict("该请求编号已经绑定了不同的问题或模式。");
            return row.receipt(true);
        }
        return admit(thread,question,useModel,new Request(key,useModel,null,0),null);
    }

    synchronized Receipt resume(String thread,String id,String key) throws SQLException,IOException {
        var known=journal.byKey(thread,key);
        if(known!=null) {
            if(!id.equals(known.request().parent())) throw new Conflict("该请求编号已用于其他操作。");
            return known.receipt(true);
        }
        var parent=journal.byId(thread,id);
        if(!parent.result().status().equals("INTERRUPTED")) throw new Conflict("只能继续已中断的任务。");
        String hint=parent.resumeHint(modelName);
        if(!hint.isEmpty()) throw new Conflict(hint);
        var request=new Request(key,parent.request().useModel(),id,parent.result().steps().size());
        return admit(thread,parent.question(),request.useModel(),request,parent);
    }

    private Receipt admit(String thread,String question,boolean useModel,Request request,Row parent)
            throws SQLException,IOException {
        var run=enqueue(thread,question,useModel,request,parent);
        // Sending the receipt and observing the event stream are independent of execution.
        run.subscribed=true;
        dispatch();
        return new Receipt(run.id,thread,run.mode,request.key(),false,request.parent(),request.reusedSteps());
    }

    synchronized Batch events(String thread,String id,int after) throws SQLException,IOException {
        var batch=journal.byId(thread,id).events(after);
        if(!batch.terminal() && !pending.containsKey(id)) throw new IOException("incomplete run");
        return batch;
    }

    synchronized Batch follow(String thread,String id,int after)
            throws SQLException,IOException,InterruptedException {
        var batch=events(thread,id,after);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!batch.terminal() && batch.frames().isEmpty()) {
            long wait=end-System.nanoTime();
            if(wait<=0) break;
            TimeUnit.NANOSECONDS.timedWait(this,wait);
            batch=events(thread,id,after);
        }
        return batch;
    }

    synchronized Run start(String thread,String question,boolean useModel) throws SQLException,IOException {
        return enqueue(thread,question,useModel,null,null);
    }

    private Run enqueue(String thread,String question,boolean useModel,Request request,Row parent)
            throws SQLException,IOException {
        if(closing) throw new Busy();
        if(question==null || question.isBlank() || question.length()>2048 || question.contains("\0"))
            throw new IllegalArgumentException("问题长度必须为 1 到 2048 个字符");
        if(useModel && model==null) throw new IllegalArgumentException("请用 --ollama 启动本地模型模式");
        requireThread(thread);
        if(pending.size()>=CAPACITY || pending.values().stream()
                .filter(r->r.thread.equals(thread)).count()>=PER_THREAD) throw new Busy();

        // Pin the document index at admission. Resolve conversation history only at dispatch.
        var runTools=tools;
        if(parent!=null) {
            var docs=parent.snapshot().revision().resolve(knowledge.documents());
            if(docs==null) throw new Conflict("资料已变更，无法使用原快照。");
            runTools=AgentTools.standard(new KnowledgeIndex(docs));
        }
        var run=new Run(thread,question.strip(),useModel?modelName:"tools",new AgentLoop(useModel?model:null,runTools));
        run.request=request;
        run.revision=revision;
        if(parent!=null) {
            run.original=parent.snapshot();
            run.saved=parent.result().withStatus("QUEUED","");
            run.resumedElapsed=run.saved.elapsedMs();
        }
        db.setAutoCommit(false);
        try (var q=db.prepareStatement("INSERT INTO agent_runs(id,thread_id,question,mode_name,phase,detail) VALUES(?,?,?,?,'QUEUED',?)")) {
            try(var title=db.prepareStatement("""
                    UPDATE agent_threads SET title=? WHERE id=?
                    AND NOT EXISTS(SELECT 1 FROM agent_runs WHERE thread_id=?)""")) {
                String t=run.question.replaceAll("\\s+"," ");
                title.setString(1,t.codePointCount(0,t.length())<=40?t:t.substring(0,t.offsetByCodePoints(0,40))+"…");
                title.setString(2,thread);
                title.setString(3,thread);
                title.executeUpdate();
            }
            q.setString(1,run.id); q.setString(2,thread); q.setString(3,run.question); q.setString(4,run.mode);
            q.setString(5,JSON.writeValueAsString(run.saved));
            q.executeUpdate();
            if(request!=null) journal.bind(run.id,thread,request,run.original);
            db.commit();
        } catch(SQLException | IOException | RuntimeException e) {db.rollback();throw e;}
        finally { db.setAutoCommit(true); }
        run.admitted=System.nanoTime();
        pending.put(run.id,run);
        return run;
    }

    // All state transitions and JDBC operations hold the workspace monitor. No HTTP or model I/O does.
    private void save(Run run,Result result) throws SQLException,IOException {
        try(var q=db.prepareStatement("""
                UPDATE agent_runs SET phase=?,detail=?,wait_ms=?
                WHERE id=? AND phase IN ('QUEUED','RUNNING')""")){
            q.setString(1,result.status());
            q.setString(2,JSON.writeValueAsString(result));
            q.setObject(3,run.waitMs());
            q.setString(4,run.id);
            if(q.executeUpdate()!=1)throw new IllegalStateException("stale run");
            run.saved=result;
            notifyAll();
        }
    }

    private List<Exchange> prior(String thread) throws SQLException, IOException {
        var rows=new ArrayDeque<Exchange>();
        try(var q=db.prepareStatement("""
                SELECT question,detail FROM agent_runs WHERE thread_id=? AND phase='DONE'
                ORDER BY n DESC LIMIT 4""")){
            q.setString(1,thread);
            try(var results=q.executeQuery()) {
                while(results.next()) {
                    Result result=JSON.readValue(results.getString(2),Result.class);
                    rows.addFirst(new Exchange(results.getString(1),result.answer(),result.references()));
                }
            }
        }
        return List.copyOf(rows);
    }

    // Earliest eligible head first. A queued follow-up never occupies a model worker.
    private void dispatch() {
        if(closing) return;
        long slots=PARALLELISM-pending.values().stream().filter(r->r.worker!=null).count();
        Set<String> seen=new HashSet<>();
        for(Run r:pending.values()) {
            if(slots==0) break;
            if(!seen.add(r.thread) || !r.subscribed || r.worker!=null) continue;
            r.worker=Thread.ofVirtual().name("taskpilot-run-"+r.id).start(()->work(r));
            slots--;
        }
    }

    private void release(Run run) {
        pending.remove(run.id);
        notifyAll();
        dispatch();
    }

    private synchronized void checkpoint(Run run,Result snapshot) {
        if(run.terminal) throw new CancellationException();
        try {
            save(run,snapshot);
            if(run.request==null) run.events.add(new Event("step",snapshot.steps().getLast()));
        } catch (IOException | SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private List<Exchange> begin(Run run) throws SQLException,IOException {
        var prior=run.original==null?prior(run.thread):run.original.history();
        run.started=System.nanoTime();
        db.setAutoCommit(false);
        try {
            if(run.request!=null && run.original==null)
                journal.capture(run.id,new Snapshot(run.revision,prior));
            save(run,run.saved.withStatus("RUNNING",""));
            db.commit();
        } catch(SQLException | IOException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {db.setAutoCommit(true);}
        if(run.request==null) run.events.add(new Event("running",Map.of("waitMs",run.waitMs())));
        return prior;
    }

    private void complete(Run run,Result result) throws IOException, SQLException {
        save(run,result);
        run.terminal=true;
        if(run.request==null) run.events.add(new Event("finish",result));
    }

    private void work(Run run) {
        Result result=null;
        try {
            List<Exchange> prior;
            Result seed;
            synchronized(this) {
                if(run.terminal) return;
                prior=begin(run);
                seed=run.saved;
            }
            result=run.agent.continueFrom(run.question,prior,seed,snapshot->checkpoint(run,snapshot));
        } catch(InterruptedException | IOException | SQLException | RuntimeException failure) {
            // Cancellation/shutdown may already have committed a terminal state.
        } finally {
            synchronized(this) {
                Thread.interrupted();
                if(!run.terminal) {
                    if(result==null) result=run.partial("ERROR","连接或工具异常，已保留完成的步骤。");
                    try {
                        complete(run,result);
                    } catch(IOException | SQLException | RuntimeException failure) {
                        // Do not send a successful finish if the terminal transition failed.
                        run.terminal=true;
                        run.events.add(new Event("failure",failure));
                    }
                }
                release(run);
            }
        }
    }

    synchronized boolean cancel(String thread,String id) throws IOException,SQLException {
        Run run=pending.get(id);
        if(run==null || !run.thread.equals(thread) || run.terminal) return false;
        complete(run,run.partial("CANCELLED","已停止本轮运行。"));
        // Hold a running slot until the worker actually exits, even if the adapter ignores interrupt.
        if(run.worker==null) release(run);
        else run.worker.interrupt();
        return true;
    }

    Result execute(Run run,Events events) throws IOException, SQLException {
        synchronized(this) {
            if(run.subscribed || !run.terminal && pending.get(run.id)!=run)
                throw new IllegalStateException("run is not available");
            run.subscribed=true;
            dispatch();
        }
        events.emit("start",Map.of("id",run.id,"thread",run.thread,"mode",run.mode));
        // A slow or disconnected client cannot block another conversation or roll back committed steps.
        while(true) {
            Event e;
            try { e=run.events.take(); }
            catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("event reader interrupted");
            }
            if(e.name.equals("failure")) throw new IOException("result was not committed",(Exception)e.value);
            events.emit(e.name,e.value);
            if(e.name.equals("finish")) return (Result)e.value;
        }
    }

    synchronized void shutdown() throws SQLException {
        if(closing) return;
        closing=true;
        try(var q=db.createStatement()) {
            q.executeUpdate(INTERRUPT_PENDING);
        } finally {
            for(Run run:pending.values()) {
                if(!run.terminal) {
                    run.terminal=true;
                    run.events.add(new Event("finish",run.partial("INTERRUPTED",INTERRUPTED)));
                }
                if(run.worker!=null) run.worker.interrupt();
            }
            pending.clear();
            notifyAll();
        }
    }

    @Override public synchronized void close() throws SQLException {
        try { shutdown(); } finally { db.close(); }
    }
}
