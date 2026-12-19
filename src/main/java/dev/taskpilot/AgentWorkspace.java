package dev.taskpilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.sql.*;
import java.util.*;
import static dev.taskpilot.AgentLoop.*;
import static dev.taskpilot.KnowledgeIndex.Document;

/** Single-user durable conversations. The JDBC lock is never held during inference or HTTP writes. */
final class AgentWorkspace implements AutoCloseable {
    private static final ObjectMapper JSON=new ObjectMapper();
    static final class Busy extends RuntimeException {}
    record Conversation(String id,String title,int count) {}
    record DocInfo(String id,String title,int length) {}
    record Message(String id,String question,String mode,Result result) {}
    record Run(String id,String thread,String question,String mode,List<Exchange> prior,AgentLoop agent) {}
    @FunctionalInterface interface Events { void emit(String event,Object data) throws IOException; }
    private final Connection db;
    private final Model model;
    private final String modelName;
    private AgentTools tools;
    private KnowledgeIndex knowledge;
    private Run active;
    private Thread worker;
    private boolean cancelled;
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
            q.execute("CREATE INDEX IF NOT EXISTS agent_runs_thread ON agent_runs(thread_id,n)");
            q.execute("UPDATE agent_runs SET phase='INTERRUPTED' WHERE phase='RUNNING'");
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
        knowledge=new KnowledgeIndex(documents);
        tools=AgentTools.standard(knowledge);
    }

    synchronized Map<String,Object> overview() throws SQLException {
        return Map.of("threads",threads(),"documents",knowledge.documents().stream()
                .map(d->new DocInfo(d.id(),d.title(),d.text().length())).toList(),"tools",tools.descriptions(),
                "model",modelName==null?"":modelName,"maxSteps",MAX_STEPS,
                "active",active==null?Map.of():Map.of("id",active.id(),"thread",active.thread()));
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
        List<Message> messages=new ArrayList<>();
        try(var q=db.prepareStatement("SELECT id,question,mode_name,phase,detail FROM agent_runs WHERE thread_id=? ORDER BY n DESC LIMIT 40")) {
            q.setString(1,thread);
            try(var r=q.executeQuery()) {
                while(r.next()) {
                    Result item=JSON.readValue(r.getString(5),Result.class);
                    if (r.getString(4).equals("INTERRUPTED"))
                        item=new Result("INTERRUPTED","上次运行中断。已保留完成的步骤，未自动重试。",item.steps(),
                                item.modelCalls(),item.inputTokens(),item.outputTokens(),item.elapsedMs());
                    messages.add(new Message(r.getString(1),r.getString(2),r.getString(3),item));
                }
            }
        }
        Collections.reverse(messages);
        return List.copyOf(messages);
    }

    synchronized Run start(String thread,String question,boolean useModel) throws SQLException,IOException {
        if(active!=null) throw new Busy();
        if(question==null || question.isBlank() || question.length()>2048 || question.contains("\0"))
            throw new IllegalArgumentException("问题长度必须为 1 到 2048 个字符");
        if(useModel && model==null) throw new IllegalArgumentException("请用 --ollama 启动本地模型模式");
        var past=history(thread);
        var prior=past.stream().filter(m->m.result().status().equals("DONE"))
                .map(m->new Exchange(m.question(),m.result().answer(),m.result().references())).toList();
        var run=new Run(UUID.randomUUID().toString(),thread,question.strip(),useModel?modelName:"tools",prior,
                new AgentLoop(useModel?model:null,tools));
        db.setAutoCommit(false);
        try (var q=db.prepareStatement("INSERT INTO agent_runs(id,thread_id,question,mode_name,phase,detail) VALUES(?,?,?,?,'RUNNING',?)")) {
            q.setString(1,run.id());q.setString(2,thread);q.setString(3,run.question());q.setString(4,run.mode());
            q.setString(5,JSON.writeValueAsString(new Result("RUNNING","",List.of(),0,0,0,0)));
            q.executeUpdate();
            if(past.isEmpty()) try(var title=db.prepareStatement("UPDATE agent_threads SET title=? WHERE id=?")) {
                String t=run.question().replaceAll("\\s+"," ");
                title.setString(1,t.codePointCount(0,t.length())<=40?t:t.substring(0,t.offsetByCodePoints(0,40))+"…");
                title.setString(2,thread);title.executeUpdate();
            }
            db.commit();
        } catch(SQLException | IOException | RuntimeException e) {db.rollback();throw e;}
        finally { db.setAutoCommit(true); }
        active=run;
        worker=null;
        cancelled=false;
        return run;
    }

    synchronized boolean cancel(String thread,String id) {
        if(active==null || !active.thread().equals(thread) || !active.id().equals(id))return false;
        cancelled=true;
        if(worker!=null)worker.interrupt();
        return true;
    }

    private synchronized void save(Run run,Result result) throws SQLException,IOException {
        try(var q=db.prepareStatement("UPDATE agent_runs SET phase=?,detail=? WHERE id=? AND phase='RUNNING'")){
            q.setString(1,result.status());q.setString(2,JSON.writeValueAsString(result));q.setString(3,run.id());
            if(q.executeUpdate()!=1)throw new IllegalStateException("stale run");
        }
    }

    Result execute(Run run,Events events) throws SQLException,IOException {
        long start=System.nanoTime();
        var finished=new ArrayList<Step>();
        synchronized(this) {
            if(run!=active || worker!=null) throw new IllegalStateException("run is not active");
            worker=Thread.currentThread();
        }
        Result result;
        try {
            events.emit("start",Map.of("id",run.id(),"thread",run.thread(),"mode",run.mode()));
            synchronized(this) { if(cancelled) throw new InterruptedException(); }
            result=run.agent().run(run.question(),run.prior(),step->{
                finished.add(step);
                try {
                    save(run,new Result("RUNNING","",finished,0,0,0,(System.nanoTime()-start)/1_000_000));
                    events.emit("step",step);
                } catch(IOException | SQLException e) { throw new IllegalStateException(e); }
            });
        } catch(InterruptedException e) {
            Thread.interrupted();
            result=new Result("CANCELLED","已停止本轮运行。",finished,0,0,0,(System.nanoTime()-start)/1_000_000);
        } catch(IOException | RuntimeException e) {
            result=new Result("ERROR","连接或工具异常，已保留完成的步骤。",finished,0,0,0,(System.nanoTime()-start)/1_000_000);
        }
        synchronized(this) {
            try {
                if(cancelled) {
                    Thread.interrupted();
                    result=new Result("CANCELLED","已停止本轮运行。",finished,0,0,0,(System.nanoTime()-start)/1_000_000);
                }
                save(run,result);
            } finally {active=null;worker=null;cancelled=false;}
        }
        events.emit("finish",result);
        return result;
    }

    @Override public synchronized void close() throws SQLException {
        if(worker!=null) worker.interrupt();
        db.close();
    }
}
