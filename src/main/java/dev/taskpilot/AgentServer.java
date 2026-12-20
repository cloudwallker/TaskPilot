package dev.taskpilot;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 单机、单用户演示。宿主固定租户与身份，浏览器只能选择演示角色和已有任务。
 * 所有写入都经 WorkAgent；下游是独立的模拟工单库。角色切换不代表真实身份认证。
 */
public final class AgentServer implements AutoCloseable {
    private static final ActorSession SESSION = new ActorSession("demo-user", "web", "inbox", false);
    private static final int LIMIT = 8192;
    private static final int DOCUMENT_LIMIT = 196608;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(6).maxStringLength(32_000).maxNumberLength(64).build());
    }
    private static final Map<String,String> ASSETS = Map.of(
            "/index.html", "text/html", "/app.js", "text/javascript", "/style.css", "text/css",
            "/agent.html", "text/html", "/agent.js", "text/javascript", "/agent.css", "text/css");
    private static final Set<String> ACTIONS = Set.of(
            "/api/chat", "/api/task", "/api/role", "/api/confirm", "/api/cancel", "/api/resume");
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    // An idle EventSource must not starve cancellation or state requests.
    private final Semaphore subscribers = new Semaphore(16);
    private final Map<String,byte[]> assets = new HashMap<>();
    private final Connection db, downstream;
    private final boolean persistent;
    private final Ledger ledger;
    private final SandboxTickets sink;
    private final ToolCatalog catalog;
    private final AgentPlanner planner;
    private final AgentWorkspace workspace;
    private final OllamaAgent localAgent;
    private long revision;
    private String task, role;

    static String jdbc(Path data, String name) {
        if (data == null) return "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=0;LOCK_TIMEOUT=10000";
        String file = data.resolve(name).toAbsolutePath().normalize().toString().replace('\\', '/');
        if (file.contains(";")) throw new IllegalArgumentException("演示数据目录不能含有分号");
        return "jdbc:h2:file:" + file + ";LOCK_TIMEOUT=10000;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE";
    }

    AgentServer(int port, Path web, Path data) throws IOException, SQLException {
        this(port, web, data, null);
    }
    AgentServer(int port, Path web, Path data, AgentPlanner.Engine engine) throws IOException, SQLException {
        this(port, web, data, engine, null);
    }

    AgentServer(int port,Path web,Path data,AgentPlanner.Engine engine,AgentLoop.Model fixture)
            throws IOException, SQLException {
        planner=new AgentPlanner(engine);
        // 启动时只读固定资源。用户请求不参与文件路径拼接。
        for (String path : ASSETS.keySet()) {
            byte[] bytes;
            if (web == null) {
                try (var stream = AgentServer.class.getResourceAsStream("/web" + path)) {
                    if (stream == null) throw new IOException("内置工作台缺失 " + path);
                    bytes = stream.readNBytes(2_000_001);
                }
            } else {
                Path file = web.resolve(path.substring(1));
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 2_000_000)
                    throw new IOException("工作台资源缺失或无效 " + path);
                bytes = Files.readAllBytes(file);
            }
            if (bytes.length == 0 || bytes.length > 2_000_000) throw new IOException("工作台大小无效 " + path);
            assets.put(path, bytes);
        }
        persistent = data != null;
        if (persistent) Files.createDirectories(data);
        String operations = jdbc(data, "ledger"), tickets = jdbc(data, "tickets");
        server = HttpServer.create();
        db = DriverManager.getConnection(operations);
        try {
            downstream = DriverManager.getConnection(tickets);
            try {
                ledger = new Ledger(operations);
                sink = new SandboxTickets(tickets);
                initTasks();
                catalog = SandboxRead.live(new GuardedWrite(ledger, sink),
                        (k, name) -> key().equals(k) && (role.equals("operator") || !name.equals("open_ticket")),
                        this::localRead);
                server.createContext("/", this::handle);
                server.setExecutor(executor);
                server.bind(new InetSocketAddress("127.0.0.1", port), 32);
                localAgent = engine instanceof AgentPlanner.Local ? new OllamaAgent() : null;
                try {
                    workspace = fixture==null
                            ? new AgentWorkspace(operations, localAgent, localAgent==null?null:localAgent.name())
                            : new AgentWorkspace(operations, fixture, "演示模型");
                } catch (SQLException | RuntimeException e) {
                    if(localAgent!=null) localAgent.close();
                    server.stop(0);
                    throw e;
                }
            } catch (IOException | SQLException | RuntimeException failure) {
                downstream.close();
                throw failure;
            }
        } catch (IOException | SQLException | RuntimeException failure) {
            db.close();
            throw failure;
        }
    }

    void start() { server.start(); }
    String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Override public void close() throws SQLException {
        try {
            workspace.shutdown();
        } finally {
            stopServer();
        }
    }

    private void stopServer() throws SQLException {
        server.stop(1);
        executor.close();
        if(localAgent!=null) localAgent.close();
        try { workspace.close(); } finally {
            try { downstream.close(); } finally { db.close(); }
        }
    }

    private void initTasks() throws SQLException {
        try (var s = db.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS demo_tasks(task_id VARCHAR PRIMARY KEY)");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS demo_ui(
                      singleton INT PRIMARY KEY, active_task VARCHAR REFERENCES demo_tasks(task_id),
                      demo_role VARCHAR CHECK (demo_role IN ('operator','readonly')))""");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS demo_history(
                      event_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                      task_id VARCHAR NOT NULL REFERENCES demo_tasks(task_id), question VARCHAR, detail VARCHAR)""");
            s.execute("CREATE INDEX IF NOT EXISTS demo_history_task ON demo_history(task_id,event_id)");
            s.executeUpdate("INSERT INTO demo_tasks SELECT 'task-001' WHERE NOT EXISTS(SELECT 1 FROM demo_tasks)");
            s.executeUpdate("""
                    INSERT INTO demo_ui SELECT 1,'task-001','operator'
                    WHERE NOT EXISTS(SELECT 1 FROM demo_ui WHERE singleton=1)""");
            try (var row = s.executeQuery("SELECT active_task,demo_role FROM demo_ui WHERE singleton=1")) {
                row.next();
                task = row.getString(1);
                role = row.getString(2);
            }
        }
    }

    private Ledger.Key key() {
        return new Ledger.Key("demo-tenant", SESSION.actor(), task, "ticket");
    }

    private void choose(String next, String mode) throws SQLException {
        try (var s = db.prepareStatement("UPDATE demo_ui SET active_task=?,demo_role=? WHERE singleton=1")) {
            s.setString(1, next);
            s.setString(2, mode);
            s.executeUpdate();
        }
        task = next;
        role = mode;
        revision++;
    }

    private void selectTask(JsonNode body) throws SQLException {
        fields(body, "task");
        String next;
        if (body.has("task")) {
            next = string(body, "task");
            try (var s = db.prepareStatement("SELECT 1 FROM demo_tasks WHERE task_id=?")) {
                s.setString(1, next);
                try (var r = s.executeQuery()) {
                    if (!r.next()) throw new Problem(404, "未找到该任务");
                }
            }
        } else {
            int count;
            try (var s = db.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM demo_tasks")) {
                r.next();
                count = r.getInt(1);
            }
            if (count >= 500) throw new Problem(409, "本地演示最多保留 500 个任务");
            next = String.format(Locale.ROOT, "task-%03d", count + 1);
            try (var s = db.prepareStatement("INSERT INTO demo_tasks(task_id) VALUES(?)")) {
                s.setString(1, next);
                s.executeUpdate();
            }
        }
        choose(next, role);
    }

    private record Turn(String input, String result, String message, List<String> selected, int bytes) {}
    private record TaskInfo(String task, String title, String state) {}
    private record Operation(String id, String tool, String payload, String state, String receipt) {}

    private void log(Turn turn) throws SQLException, IOException {
        try (var s = db.prepareStatement("INSERT INTO demo_history(task_id,question,detail) VALUES(?,?,?)")) {
            s.setString(1, task);
            s.setString(2, turn.input());
            s.setString(3, JSON.writeValueAsString(turn));
            s.executeUpdate();
        }
    }

    private List<Turn> history() throws SQLException, IOException {
        var history = new ArrayList<Turn>();
        try (var s = db.prepareStatement("""
                SELECT detail FROM demo_history WHERE task_id=? ORDER BY event_id DESC LIMIT 100""")) {
            s.setString(1, task);
            try (var rows = s.executeQuery()) {
                while (rows.next()) history.add(JSON.readValue(rows.getString(1), Turn.class));
            }
        }
        Collections.reverse(history);
        return history;
    }

    private List<TaskInfo> taskInfo() throws SQLException {
        var items = new ArrayList<TaskInfo>();
        try (var s = db.prepareStatement("""
                SELECT t.task_id,
                       (SELECT question FROM demo_history h WHERE h.task_id=t.task_id ORDER BY event_id LIMIT 1),
                       COALESCE(l.phase,'IDLE')
                FROM demo_tasks t LEFT JOIN operation_ledger l
                  ON l.task_id=t.task_id AND l.tenant_id=? AND l.actor_id=? AND l.step_id=?
                ORDER BY t.task_id DESC""")) {
            var scope = key();
            s.setString(1, scope.tenant());
            s.setString(2, scope.actor());
            s.setString(3, scope.step());
            try (var rows = s.executeQuery()) {
                while (rows.next()) {
                    String title = Objects.toString(rows.getString(2), "新任务");
                    if (title.codePointCount(0, title.length()) > 48)
                        title = title.substring(0, title.offsetByCodePoints(0, 48)) + "…";
                    items.add(new TaskInfo(rows.getString(1), title, rows.getString(3)));
                }
            }
        }
        return items;
    }

    private String localRead(Ledger.Key scope,String name) {
        if (!scope.equals(key())) throw new IllegalStateException();
        var e=ledger.get(scope);
        String state=e==null ? "当前任务尚未提议工单" : switch(e.state()) {
            case "PENDING" -> "待本人确认，尚未提交";
            case "CANCELLED" -> "已撤销，没有提交";
            case "DONE" -> "已核实提交，回执 "+e.receipt();
            case "READY" -> "已确认，等待执行";
            default -> "提交结果待查证，请核对原回执";
        };
        if ("ticket_status".equals(name)) return state;
        var trail=new ArrayList<String>();
        try {
            for(var event:history()) {
                var label=switch(event.result().split(" ",2)[0]) {
                    case "PENDING" -> "提出工单";
                    case "CANCELLED" -> "已撤销";
                    case "UNKNOWN","IN_FLIGHT" -> "回执待查";
                    case "NEEDS_REVIEW" -> "暂停待核对";
                    case "DONE" -> event.input().equals("/resume") ? "查证成功" : "返回已提交回执";
                    case "CONFLICT" -> "参数冲突";
                    case "DENIED" -> "请求被拒";
                    default -> "";
                };
                if(!label.isEmpty()) trail.add(label);
            }
        } catch (SQLException|IOException failure) {return state+"。操作记录暂不可用。";}
        return state+"。最近 100 条交互中的操作（最多显示 8 项）"
                +(trail.isEmpty()?"暂无。":"　"+String.join(" → ",trail.subList(Math.max(0,trail.size()-8),trail.size())));
    }

    private Map<String,Object> snapshot() throws SQLException, IOException {
        var state = new LinkedHashMap<String,Object>();
        state.put("engine",planner.inference()?"qwen3:1.7b":"rules");
        state.put("modelRequests",planner.modelRequests());
        var tasks = taskInfo();
        state.put("task", task);
        state.put("tasks", tasks.stream().map(TaskInfo::task).toList());
        state.put("taskInfo", tasks);
        state.put("role", role);
        state.put("persistent", persistent);
        var tools = catalog.permitted(key());
        state.put("tools", tools.stream().map(t -> t.getToolDefinition().name()).toList());
        state.put("fullBytes", ToolCatalog.bytes(tools));
        state.put("maxBytes", 640);
        state.put("maxCount", 2);
        var e = ledger.get(key());
        state.put("entry", e == null ? null : new Operation(e.id(), e.tool(), e.payload(), e.state(), e.receipt()));
        var turns = history();
        var last = turns.isEmpty() ? new Turn("", "", "", List.of(), 0) : turns.getLast();
        state.put("history", turns);
        state.put("result", last.result());
        state.put("message", last.message());
        state.put("selected", last.selected());
        state.put("bytes", last.bytes());
        state.put("attempts", sink.attempts.get());
        state.put("lookups", sink.lookups.get());
        state.put("tickets", sink.count());
        return state;
    }

    private static String explain(String result) {
        if (result.startsWith("本地 | ")) return result.substring("本地 | ".length());
        if (result.startsWith("示例 | ")) return result.substring("示例 | ".length());
        return switch (result.split(" ", 2)[0]) {
            case "PENDING" -> "已生成模拟工单，尚未提交。请核对队列和主题后确认或撤销。";
            case "MISSING_ARGUMENTS" -> "请明确一个队列（IT 或 OPS）和一个主题（demo- 加 1 至 5 位数字），例如“给 OPS 新建一张 demo-88 工单”。";
            case "ARGUMENT_MISMATCH" -> "模型参数与原文不一致，已停止。请核对队列和主题。";
            case "MODEL_UNAVAILABLE" -> "本地推理未成功。请确认 Ollama 已运行且有 qwen3:1.7b 模型，稍后重试。";
            case "MODEL_BUSY" -> "本地模型正在处理另一条请求，请稍后重试。";
            case "OTHER_TICKET" -> "仅支持当前任务的工单。请切换到对应任务，或不带编号查询当前进度。";
            case "DONE" -> "已核实工单回执 " + result.substring(5) + "。重复确认不会再次提交。";
            case "READY" -> "已确认，等待执行。";
            case "UNKNOWN", "IN_FLIGHT" -> "未收到回执，提交结果待核实。可查证原记录，不会重新发送。";
            case "NEEDS_REVIEW" -> "本次未能查到唯一回执，操作保持暂停。请恢复查证后再试。";
            case "CANCELLED" -> "本任务的提议已撤销。要重新演示，请新建任务。";
            case "DENIED" -> "当前角色无权执行该操作。";
            case "NEEDS_CLARIFICATION" -> "请一次描述一个明确的任务，例如查询工单进度。";
            case "CONFLICT" -> "当前步骤已绑定不同的操作，请新建任务。";
            case "BUDGET_EXCEEDED" -> "工具定义超过本次预算，未执行。";
            default -> "未执行，请检查输入和当前任务状态。";
        };
    }

    private void requireTask(JsonNode body) {
        if (!task.equals(string(body, "task")))
            throw new Problem(409, "活动任务已改变，请刷新后重试");
    }

    private Turn run(String path, JsonNode body,AgentPlanner.Plan plan) {
        boolean chat = path.equals("/api/chat");
        requireTask(body);
        var scope = key();
        String text;
        boolean lose = false, canLookup = true;
        if (chat) {
            fields(body, "task", "text");
            text = string(body, "text").strip();
            if (text.isEmpty() || text.length() > 1024 || text.startsWith("/") || text.indexOf('\0') >= 0)
                throw new Problem(400, "请输入 1 至 1024 个字符，控制命令请使用独立按钮");
        } else {
            String id = string(body, "id");
            var op = ledger.get(scope);
            if (op == null || !op.id().equals(id)) throw new Problem(409, "该操作不属于当前任务");
            switch (path) {
                case "/api/confirm" -> {
                    fields(body, "task", "id", "loseReply");
                    lose = flag(body, "loseReply", false);
                    text = "/confirm " + id;
                }
                case "/api/cancel" -> {
                    fields(body, "task", "id");
                    text = "/cancel " + id;
                }
                case "/api/resume" -> {
                    fields(body, "task", "id", "canLookup");
                    canLookup = flag(body, "canLookup", true);
                    text = "/resume";
                }
                default -> throw new Problem(404, "接口不存在");
            }
        }
        var selected = chat ? catalog.select(scope, text) : null;
        var agent = new WorkAgent(scope, SESSION, ignored -> {
            if(plan==null) throw new IllegalStateException("control commands cannot invoke model");
            return plan.answer();
        }, catalog);
        sink.fault = lose ? SandboxTickets.Fault.LOSE_REPLY : SandboxTickets.Fault.NONE;
        sink.canLookup = canLookup;
        try {
            String result = chat && plan.stop()!=null ? plan.stop() : agent.process(SESSION, new InboundMessage(SESSION, text));
            return new Turn(text, result, explain(result), chat ? selected.names() : List.of(),
                    chat ? selected.bytes() : 0);
        } finally {
            sink.fault = SandboxTickets.Fault.NONE;
            sink.canLookup = true;
        }
    }

    // 推理在锁外，期间允许撤权。即便权限或活动任务切回原值，也不沿用旧计划。
    private Map<String,Object> api(String path, JsonNode body) throws SQLException, IOException {
        if(!path.equals("/api/chat")) return apply(path,body,null);
        String text;
        long version;
        ToolCatalog.Selection selected;
        synchronized(this) {
            fields(body,"task","text");
            requireTask(body);
            text=string(body,"text").strip();
            if(text.isEmpty() || text.length()>1024 || text.startsWith("/") || text.indexOf('\0')>=0)
                throw new Problem(400,"请输入 1 至 1024 个字符，控制命令请使用独立按钮");
            version=revision;
            selected=catalog.select(key(),text);
            if ((selected.names().contains("ticket_status") || selected.names().contains("ticket_history"))
                    && !AgentPlanner.referencesCurrent(text,ledger.get(key())))
                return apply(path,body,new AgentPlanner.Plan("OTHER_TICKET",null));
        }
        var plan=planner.decide(selected,text);
        synchronized(this) {
            if(version!=revision) throw new Problem(409,"权限或任务已更新，已丢弃旧的规划结果，请刷新");
            return apply(path,body,plan);
        }
    }

    private synchronized Map<String,Object> apply(String path,JsonNode body,AgentPlanner.Plan plan) throws SQLException,IOException {
        switch (path) {
            case "/api/state" -> {}
            case "/api/task" -> selectTask(body);
            case "/api/role" -> {
                fields(body, "role");
                String mode = string(body, "role");
                if (!Set.of("operator", "readonly").contains(mode)) throw new Problem(400, "未知角色");
                choose(task, mode);
            }
            default -> log(run(path, body,plan));
        }
        return snapshot();
    }

    private static final class Problem extends RuntimeException {
        final int code;
        Problem(int code, String message) { super(message); this.code = code; }
    }

    private static void fields(JsonNode body, String... keys) {
        if (!Set.of(keys).containsAll(body.properties().stream().map(Map.Entry::getKey).toList()))
            throw new Problem(400, "存在未声明字段");
    }

    private static String string(JsonNode body, String name) {
        if (!body.path(name).isTextual()) throw new Problem(400, "字段缺失或不是字符串");
        return body.path(name).textValue();
    }

    private static boolean flag(JsonNode body, String name, boolean fallback) {
        if (!body.has(name)) return fallback;
        if (!body.get(name).isBoolean()) throw new Problem(400, "开关值应为布尔类型");
        return body.get(name).booleanValue();
    }

    private static JsonNode parse(HttpExchange x) throws IOException {
        var h = x.getRequestHeaders();
        var type = h.getOrDefault("Content-Type", List.of());
        if (type.size() != 1 || !type.getFirst().matches("(?i)application/json(?:\\s*;\\s*charset=utf-8)?")
                || h.containsKey("Content-Encoding")) throw new Problem(415, "仅接收 UTF-8 JSON");
        int limit=x.getRequestURI().getRawPath().equals("/api/agent/add") ? DOCUMENT_LIMIT : LIMIT;
        byte[] input = x.getRequestBody().readNBytes(limit + 1);
        if (input.length > limit) throw new Problem(413, "请求体过大");
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input)).toString();
            JsonNode body = JSON.readTree(json);
            if (body != null && body.isObject()) return body;
        } catch (CharacterCodingException | com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new Problem(400, "JSON 格式错误");
        }
        throw new Problem(400, "需要 JSON 对象");
    }

    private byte[] general(HttpExchange x,String route) throws IOException,SQLException {
        if(x.getRequestURI().getRawQuery()!=null) throw new Problem(400,"不接受 URL 参数");
        if(!Set.of("state","new","history","read","add","cancel","run","submit","lookup","events","resume").contains(route))
            throw new Problem(404,"接口不存在");
        boolean state=route.equals("state");
        if(!x.getRequestMethod().equals(state?"GET":"POST")) throw new Problem(405,"请求方法错误");
        if(state) {
            var overview=new LinkedHashMap<>(workspace.overview());
            overview.put("persistent",persistent);
            return JSON.writeValueAsBytes(overview);
        }
        var body=parse(x);
        try {
            Object result=switch(route) {
                case "new" -> {
                    fields(body);
                    yield Map.of("id",workspace.createThread());
                }
                case "history" -> {
                    fields(body,"thread");
                    yield workspace.history(string(body,"thread"));
                }
                case "read" -> {
                    fields(body,"id");
                    yield workspace.document(string(body,"id"));
                }
                case "add" -> {
                    fields(body,"title","text");
                    yield workspace.add(string(body,"title"),string(body,"text"));
                }
                case "cancel" -> {
                    fields(body,"thread","id");
                    yield Map.of("cancelled",workspace.cancel(string(body,"thread"),string(body,"id")));
                }
                case "submit" -> {
                    fields(body,"thread","requestId","question","model");
                    yield workspace.submit(string(body,"thread"),string(body,"question"),
                            flag(body,"model",false),string(body,"requestId"));
                }
                case "lookup" -> {
                    fields(body,"thread","requestId");
                    yield workspace.lookup(string(body,"thread"),string(body,"requestId"));
                }
                case "resume" -> {
                    fields(body,"thread","id","requestId");
                    yield workspace.resume(string(body,"thread"),string(body,"id"),string(body,"requestId"));
                }
                case "events" -> {
                    fields(body,"thread","id","after");
                    if(body.has("after") && (!body.get("after").isIntegralNumber() ||
                            !body.get("after").canConvertToInt() || body.get("after").intValue()<0))
                        throw new Problem(400,"after 应为非负整数");
                    observe(x,string(body,"thread"),string(body,"id"),body.path("after").asInt(0));
                    yield null;
                }
                case "run" -> {
                    fields(body,"thread","question","model");
                    var run=workspace.start(string(body,"thread"),string(body,"question"),flag(body,"model",false));
                    stream(x,run);
                    yield null;
                }
                default -> throw new Problem(404,"接口不存在");
            };
            return result==null?null:JSON.writeValueAsBytes(result);
        } catch(RunJournal.Missing missing) {
            throw new Problem(404,"未找到本会话的请求。");
        } catch(RunJournal.Conflict conflict) {
            throw new Problem(409,conflict.getMessage());
        } catch(AgentWorkspace.Busy busy) {
            throw new Problem(429,"当前对话或工作区已满，请等待任务完成后再试");
        } catch(IllegalArgumentException invalid) {
            throw new Problem(400,invalid.getMessage());
        }
    }

    private void observe(HttpExchange x,String thread,String id,int after) throws IOException,SQLException {
        if(!subscribers.tryAcquire()) throw new Problem(429,"事件连接数已达上限，请稍后续收。");
        try {
            // Check ownership and cursor before committing the HTTP status.
            var batch=workspace.events(thread,id,after);
            eventHeaders(x);
            x.sendResponseHeaders(200,0);
            try {
                var stream=x.getResponseBody();
                while(true) {
                    for(var frame:batch.frames()) {
                        stream.write(("id: "+frame.seq()+"\nevent: "+frame.event()+"\ndata: ")
                                .getBytes(StandardCharsets.UTF_8));
                        stream.write(JSON.writeValueAsBytes(frame));
                        stream.write('\n');
                        stream.write('\n');
                        after=frame.seq();
                    }
                    if(batch.frames().isEmpty() && !batch.terminal())
                        stream.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    stream.flush();
                    if(batch.terminal()) return;
                    batch=workspace.follow(thread,id,after);
                }
            } catch(InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch(IOException | SQLException disconnected) {
                // Headers are committed. Readers can always resume from their last full frame.
            }
        } finally {subscribers.release();}
    }

    private static void eventHeaders(HttpExchange x) {
        var h=x.getResponseHeaders();
        h.set("Content-Type","text/event-stream; charset=utf-8");
        h.set("Cache-Control","no-store");
        h.set("X-Content-Type-Options","nosniff");
    }

    private void stream(HttpExchange x,AgentWorkspace.Run run) {
        eventHeaders(x);
        try {
            workspace.execute(run,(event,value)->{
                if(event.equals("start")) x.sendResponseHeaders(200,0);
                var stream=x.getResponseBody();
                byte[] data=JSON.writeValueAsBytes(Map.of("event",event,"value",value,"id",run.id(),"thread",run.thread()));
                stream.write(("event: "+event+"\ndata: ").getBytes(StandardCharsets.UTF_8));
                stream.write(data);
                stream.write('\n');
                stream.write('\n');
                stream.flush();
            });
        } catch(IOException | SQLException disconnected) {
            System.err.println("任务连接已中断，请刷新查看保存的步骤。");
        }
    }

    private void handle(HttpExchange x) throws IOException {
        int status = 200;
        String mime = "application/json";
        byte[] response;
        try (x) {
            try {
                String path = x.getRequestURI().getRawPath();
                String method = x.getRequestMethod();
                var h = x.getRequestHeaders();
                if (!List.of(origin().substring(7)).equals(h.get("Host"))
                        || (h.containsKey("Origin") || method.equals("POST")) && !List.of(origin()).equals(h.get("Origin"))
                        || x.getRequestURI().isAbsolute()) throw new Problem(403, "仅允许本机同源访问");
                if (path.equals("/")) path = "/agent.html";
                if (path.equals("/tickets")) path = "/index.html";
                if (assets.containsKey(path)) {
                    if (!method.equals("GET")) throw new Problem(405, "仅支持 GET");
                    response = assets.get(path);
                    mime = ASSETS.get(path);
                } else if (path.startsWith("/api/agent/")) {
                    response = general(x,path.substring("/api/agent/".length()));
                    if(response==null) return;
                } else {
                    boolean post = ACTIONS.contains(path);
                    if (!post && !path.equals("/api/state")) throw new Problem(404, "未找到资源");
                    if (!method.equals(post ? "POST" : "GET")) throw new Problem(405, "请求方法错误");
                    if (x.getRequestURI().getRawQuery() != null) throw new Problem(400, "不接受 URL 参数");
                    response = JSON.writeValueAsBytes(api(path, post ? parse(x) : null));
                }
            } catch (Problem problem) {
                status = problem.code;
                response = JSON.writeValueAsBytes(Map.of("error", problem.getMessage()));
            } catch (SQLException | RuntimeException | IOException failure) {
                status = 500;
                response = JSON.writeValueAsBytes(Map.of("error", "本机服务暂时不可用，请先刷新并核实操作状态"));
            }
            var h = x.getResponseHeaders();
            h.set("Cache-Control", "no-store");
            h.set("Content-Type", mime + "; charset=utf-8");
            h.set("X-Content-Type-Options", "nosniff");
            h.set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                    + "frame-ancestors 'none'; object-src 'none'; base-uri 'none'; form-action 'none'");
            h.set("Referrer-Policy", "no-referrer");
            x.sendResponseHeaders(status, response.length);
            x.getResponseBody().write(response);
        }
    }

    public static void main(String[] args) throws Exception {
        int port = 18765;
        boolean temporary = false,ollama=false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--temporary" -> temporary = true;
                case "--ollama" -> ollama=true;
                default -> throw new IllegalArgumentException("用法 AgentServer [--port 0..65535] [--temporary] [--ollama]");
            }
        }
        var engine=ollama ? new AgentPlanner.Local() : null;
        String web = System.getProperty("taskpilot.web.dir");
        var app = new AgentServer(port, web == null ? null : Path.of(web),
                temporary ? null : Path.of(System.getProperty("taskpilot.data.dir", "local-data")),engine);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { app.close(); } catch (SQLException e) { System.err.println("本地数据库关闭失败"); }
            if(engine!=null) engine.close();
        }));
        app.start();
        System.out.println("TaskPilot 本机演示 " + app.origin() + "/");
        System.out.println(ollama?"已选择本机推理 qwen3:1.7b。":"使用确定性规则。");
        System.out.println((temporary ? "内存模式，退出即清空。" : "本机持久化，任务和对话保存在本地。")
                + "仅输入合成测试样例，按 Ctrl+C 停止。");
    }
}
