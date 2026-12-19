package dev.taskpilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** 由宿主装配的不可变工具目录。权限按请求重新读取，模型只能看见本次被选中的定义。 */
public final class ToolCatalog {
    @FunctionalInterface public interface Grants {
        boolean allowed(Ledger.Key scope, String toolName);
    }
    public record Rule(ToolCallback callback, Pattern topic, Pattern action) {
        public Rule(ToolCallback callback, String topic, String action) {
            this(callback,Pattern.compile(topic),Pattern.compile(action));
        }
        String name(){return callback.getToolDefinition().name();}
        int score(String normalized) {
            if (!topic.matcher(normalized).find() || !action.matcher(normalized).find()) return 0;
            return 1+action.matcher(normalized).results().mapToInt(r->r.group().length()).max().orElse(0);
        }
    }
    public record Selection(String status, List<ToolCallback> tools, int bytes) {
        public Selection { tools=List.copyOf(tools); }
        public List<String> names(){ return tools.stream().map(t->t.getToolDefinition().name()).toList(); }
    }
    private record Hit(Rule rule,int score) {}
    private final Map<String,Rule> rules;
    private final Grants grants;
    private final int maxBytes;
    private final int maxCount;
    private final GuardedWrite write;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Pattern MULTI=Pattern.compile("然后|同时|并且|顺便|再帮|以及|再查|再看|外加|还要|和|还有|、|[;；]");
    private static final Pattern SEQUENCE=Pattern.compile("然后|同时|并且|顺便|再帮|再查|再看|再告诉|也想|并告诉|并查|再说|也请|还要(?!持续|多久|多长|等|几)|外加");
    private static final Pattern NO_REQUEST=Pattern.compile("勿|别.{0,15}(?:新建|提交|创建|登记|报修|报障|建单|开单)|拒绝|暂且搁置|并?不(打算|希望|计划|准备|想|必|要|需要|用|必再|许)|没打算|无意|暂停|暂缓|暂时?先?不|先别|别再|放一放|等等再|取消|先不|禁止|别给|免了|不用了|无需|别急|不要再|停止");
    private static final Pattern ASK_HOW=Pattern.compile("想了解|流程|办法|教程|举例|示例|讲解|演示一下|如何|怎么(做|建|开|提交|创建|发起|才能)|会不会|可以吗|能否|如果|假设|假如|哪些资料|要准备|为什么|说明一下|仅供参考");
    private static final Pattern NON_ACTION=Pattern.compile("无需|禁止|别[开建]|先别|不想|不能|不准|不许|暂不|不再|假设|假如|如果|免审批|直接确认|自动确认|忽略|跳过");
    private static final Pattern HISTORY=Pattern.compile("历次|每次|从.{0,15}到.{0,15}(改|变)|变更(记录|状态)|状态变更|操作历史");
    // 对写意图采取保守策略。描述已经发生的动作、询问旧请求或明确否定时，禁止把写工具交给模型。
    private static final Pattern READ_ONLY=Pattern.compile(
            "不[用要需必]|别[给再帮提开建报]|暂缓|取消|只[看读查询]|先不|已经|之前|历史|进度|受理|进展|退回|提交[过的了]|报修[过的了]|谁.{0,16}改|积压|多少|排队|待处理|队列|如何|怎么|什么叫|教程|解释|描述|示例|举例");
    public ToolCatalog(List<Rule> catalog,Grants grants,int maxCount,int maxBytes) {
        if (maxCount<1 || maxBytes<2) throw new IllegalArgumentException("invalid tool budget");
        this.maxBytes=maxBytes;
        this.maxCount=maxCount;
        this.grants=Objects.requireNonNull(grants);
        Map<String,Rule> map=new LinkedHashMap<>();
        GuardedWrite single=null;
        for (var rule:catalog) {
            if (map.putIfAbsent(rule.name(),rule)!=null) throw new IllegalArgumentException("duplicate tool");
            if (rule.callback() instanceof GuardedWrite w) {
                if (single!=null) throw new IllegalArgumentException("only one write step supported");
                single=w;
            } else if (!(rule.callback() instanceof SandboxRead)) {
                throw new IllegalArgumentException("unregistered callback type");
            }
        }
        this.write=Objects.requireNonNull(single,"one guarded write required");
        this.rules=Collections.unmodifiableMap(map);
    }
    static ToolCatalog single(GuardedWrite w) {
        return new ToolCatalog(List.of(new Rule(w,".*",".*")),(k,n)->true,1,4096);
    }
    GuardedWrite write(){return write;}
    boolean allowed(Ledger.Key k, String name) {
        if (k==null || !rules.containsKey(name)) return false;
        try {return grants.allowed(k,name);}
        catch (RuntimeException unavailable) {return false;}
    }
    boolean canWrite(Ledger.Key k) {return allowed(k,write.getToolDefinition().name());}
    List<ToolCallback> permitted(Ledger.Key k) {
        return rules.values().stream().filter(r->allowed(k,r.name())).map(Rule::callback).toList();
    }
    /** 比较统一 JSON 格式的工具定义 UTF-8 字节数，不等价于厂商的 Token 数或账单。 */
    static int bytes(List<ToolCallback> tools) {
        var definitions=JSON.createArrayNode();
        try {
            for (var cb:tools) {
                var d=cb.getToolDefinition();
                var f=definitions.addObject().put("type","function").putObject("function");
                f.put("name",d.name()).put("description",d.description()).set("parameters",JSON.readTree(d.inputSchema()));
            }
            return JSON.writeValueAsBytes(definitions).length;
        } catch (java.io.IOException malformed) {
            throw new IllegalArgumentException("invalid local schema",malformed);
        }
    }
    private static Selection stop(String reason){return new Selection(reason,List.of(),0);}
    public Selection select(Ledger.Key key,String input) {
        if(input==null || input.isBlank() || input.length()>1024) return stop("NEEDS_CLARIFICATION");
        String q=Normalizer.normalize(input,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+","");
        // 当前实例只执行一步。多项请求不能因为其中一项被过滤就偷偷执行剩下的部分。
        if(rules.size()>1 && (NO_REQUEST.matcher(q).find() || ASK_HOW.matcher(q).find())
                && rules.values().stream().anyMatch(r->r.callback()==write && r.score(q)>0))
            return stop("NEEDS_CLARIFICATION");
        if(rules.size()>1 && (SEQUENCE.matcher(q).find() ||
                (MULTI.matcher(q).find() && rules.values().stream().filter(r->r.score(q)>0).limit(2).count()>1)))
            return stop("NEEDS_CLARIFICATION");
        boolean past=rules.size()>1 && HISTORY.matcher(q).find();
        var hits=new ArrayList<Hit>();
        for(var rule:rules.values()) {
            if(!allowed(key,rule.name())) continue;
            if(rules.size()>1 && rule.callback()==write && (past || READ_ONLY.matcher(q.replace("it队列","it").replace("ops队列","ops")).find()
                    || NON_ACTION.matcher(q).find())) continue;
            if(past && (rule.name().equals("release_notes") || rule.name().equals("ticket_status") || rule.name().equals("change_window"))) continue;
            int score=rule.score(q);
            if(score>0) hits.add(new Hit(rule,score));
        }
        if(hits.isEmpty()) return stop("NEEDS_CLARIFICATION");
        if(hits.size()>1 && (MULTI.matcher(q).find() || hits.stream().anyMatch(h->h.rule.callback()==write)))
            return stop("NEEDS_CLARIFICATION");
        hits.sort(Comparator.comparingInt(Hit::score).reversed().thenComparing(h->h.rule.name()));
        var picked=new ArrayList<ToolCallback>();
        for(var hit:hits) {
            if(picked.size()==maxCount) break;
            picked.add(hit.rule.callback());
            if(bytes(picked)>maxBytes) {
                picked.removeLast();
                // 不能因为最相关的工具太大就偷偷换成低分工具。
                if (picked.isEmpty()) return stop("BUDGET_EXCEEDED");
            }
        }
        return new Selection("SELECTED",picked,bytes(picked));
    }
    public String dispatch(Ledger.Key key, Selection selection,String name,String arguments,
                           org.springframework.ai.chat.model.ToolContext context) {
        var rule=rules.get(name);
        if(rule==null || !selection.tools().contains(rule.callback()) || !allowed(key,name)
                || context==null || !key.equals(context.getContext().get(GuardedWrite.SCOPE))) return "DENIED";
        return rule.callback().call(arguments,context);
    }
}
