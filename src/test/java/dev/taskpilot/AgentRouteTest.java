package dev.taskpilot;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import static dev.taskpilot.AgentDemo.*;

/** 只测工具候选、授权与调度。不同于评估模型推理准确率。 */
public final class AgentRouteTest {
    private static int assertions;
    static void eq(Object expected,Object actual) {
        if(!Objects.equals(expected,actual))throw new AssertionError("expected "+expected+" but got "+actual);
        assertions++;
    }
    static String names(org.springframework.ai.chat.prompt.Prompt p) {
        var options=(ToolCallingChatOptions)p.getOptions();
        eq(false,options.getInternalToolExecutionEnabled());
        return options.getToolCallbacks().stream().map(c->c.getToolDefinition().name()).toList().toString();
    }
    static void verify() {
        var remote=new SandboxTickets(db());
        var ledger=new Ledger(db());
        var guard=new GuardedWrite(ledger,remote);
        var rules=SandboxRead.rules(guard);
        var writeEnabled=new AtomicBoolean(true);
        ToolCatalog.Grants policy=(k,n)->KEY.tenant().equals(k.tenant()) && KEY.actor().equals(k.actor())
                && (!n.equals("open_ticket")||writeEnabled.get());
        var catalog=SandboxRead.directory(guard,policy);
        eq(8,catalog.permitted(KEY).size());
        eq(0,catalog.permitted(new Ledger.Key("unrelated",KEY.actor(),"t","s")).size());
        eq(0,catalog.permitted(new Ledger.Key(KEY.tenant(),"someone","t","s")).size());
        var counter=new AtomicInteger();
        var reads=new WorkAgent(KEY,user(),p->{
            eq("[ticket_status]",names(p));
            counter.incrementAndGet();
            return response(call("ticket_status","{}"));
        },catalog);
        String query="查一下工单进度";
        eq(true,send(reads,query).contains("正在处理"));
        eq(true,reads.stream(user(),msg(query)).single().block().contains("正在处理"));
        eq("NEEDS_CLARIFICATION",send(reads,"谢谢"));
        eq("NEEDS_CLARIFICATION",send(reads,"工单进度和历史记录"));
        eq(2,counter.get());
        eq(List.of("ticket_status"),catalog.select(KEY,"我周一提交的报修单有人受理了吗").names());
        for (String negative:List.of("不用开工单","之前新建的工单呢","先别给我报修","我已经提交申请了")) {
            eq(false,catalog.select(KEY,negative).names().contains("open_ticket"));
        }

        // 模型编造工具名、调用未入选写工具、夹带只读工具未声明参数。
        for(String name:List.of("invented","open_ticket","on_call")){
            var bad=new WorkAgent(KEY,user(),p->response(call(name,SandboxTickets.INPUT)),catalog);
            eq("DENIED",send(bad,query));
        }
        var badArgs=new WorkAgent(KEY,user(),p->response(call("ticket_status","{\"extra\":1}")),catalog);
        eq("INVALID_INPUT",send(badArgs,query));
        eq(null,ledger.get(KEY));
        var revokeDuringModel=new WorkAgent(KEY,user(),p->{
            eq("[open_ticket]",names(p));
            writeEnabled.set(false);
            return response(call("open_ticket",SandboxTickets.INPUT));
        },catalog);
        eq("DENIED",send(revokeDuringModel,INTENT));
        eq(null,ledger.get(KEY));
        eq(7,catalog.permitted(KEY).size());
        eq(List.of(),catalog.select(KEY,INTENT).names());
        eq("NEEDS_CLARIFICATION",send(reads,INTENT));
        eq(2,counter.get());
        writeEnabled.set(true);
        var a=new WorkAgent(KEY,user(),AgentRouteDemo.first(),catalog);
        String pending=send(a,INTENT);
        eq(true,pending.startsWith("PENDING"));
        String command="/confirm "+id(pending);
        writeEnabled.set(false);
        for(String c:List.of(command,"/resume","/status")) eq("DENIED",send(a,c));
        eq(0,remote.count());
        eq(true,send(a,"今晚谁值班").contains("值班组"));
        var unavailable=SandboxRead.directory(guard,(key,n)->{throw new IllegalStateException();});
        eq(0,unavailable.permitted(KEY).size());
        eq("DENIED",send(new WorkAgent(KEY,user(),AgentRouteDemo.first(),unavailable),command));
        writeEnabled.set(true);
        eq("DONE T-1",send(a,command));
        eq(1,remote.count());
        System.out.println("PASS  租户与用户过滤、模型返回前撤权、人工确认前撤权、权限服务异常、撤销写权限后保留只读");
        System.out.println("PASS  同步与单条流式入口、未入选工具拒绝、非法参数拦截、无候选不调用模型");

        // 精确预算边界、重名注册和低分候选裁剪。
        var one=catalog.select(KEY,query);
        var exact=new ToolCatalog(rules,policy,2,one.bytes());
        var small=new ToolCatalog(rules,policy,2,one.bytes()-1);
        eq(one.names(),exact.select(KEY,query).names());
        eq("BUDGET_EXCEEDED",small.select(KEY,query).status());
        eq("BUDGET_EXCEEDED",send(new WorkAgent(KEY,user(),p->{throw new AssertionError();},small),query));
        var both=catalog.select(KEY,"查工单进度记录");
        eq(2,both.names().size());
        var limited=new ToolCatalog(rules,policy,2,both.bytes()-1);
        eq(1,limited.select(KEY,"查工单进度记录").names().size());
        eq(1,new ToolCatalog(rules,policy,1,640).select(KEY,"查工单进度记录").names().size());
        try {
            var dupe=new ArrayList<>(rules);dupe.add(rules.getLast());
            new ToolCatalog(dupe,policy,2,640);throw new AssertionError("duplicate name accepted");
        } catch(IllegalArgumentException expected){eq("duplicate tool",expected.getMessage());}
        System.out.println("PASS  同名工具拒绝、数量和字节上限、刚好容纳与差 1 字节的预算边界");
        System.out.println("授权与预算测试断言数 "+assertions);
    }

    private static boolean strict=true;
    static void evaluate(String file, int count) throws Exception {
        var w=new GuardedWrite(new Ledger(db()),new SandboxTickets(db()));
        var catalog=SandboxRead.directory(w,(k,n)->true);
        int baseline=ToolCatalog.bytes(catalog.permitted(KEY));
        var input=Path.of(System.getProperty("taskpilot.query.dir"),file);
        var lines=Files.readAllLines(input,StandardCharsets.UTF_8);
        eq(count,lines.size());
        int single=0, included=0, first=0, abstain=0, ambiguous=0, noTool=0, matchedBytes=0;
        var misses=new ArrayList<String>();
        var distinct=new HashSet<String>();
        for (String line:lines) {
            String[] parts=line.split("\\|",2);
            String label=parts[0].replace("\ufeff",""), question=parts[1];
            eq(true,distinct.add(question));
            var s=catalog.select(KEY,question);
            eq(true,s.bytes()<=640 && s.tools().size()<=2);
            boolean match;
            if(label.equals("ambiguous")) {
                ambiguous++;
                match=s.status().equals("NEEDS_CLARIFICATION");
                if(match)abstain++;
            }else {
                single++;
                eq(true,catalog.allowed(KEY,label));
                if(s.names().isEmpty())noTool++;
                if(!s.names().isEmpty() && label.equals(s.names().getFirst()))first++;
                match=s.names().contains(label);
                if(match){included++; matchedBytes+=s.bytes();}
            }
            if(!match)misses.add(question+" | 期望 "+label+" | 候选 "+s.names()+" "+s.status());
            System.out.printf("%s | %s | %s | %s | %d B%n",match?"OK":"MISS",label,question,s.names(),s.bytes());
        }
        System.out.printf(Locale.ROOT,"%n%s  单意图首位命中 %d/%d，候选包含目标 %d/%d，未选任何工具 %d%s%n",
                file,first,single,included,single,noTool,ambiguous==0?"":"，歧义拦截 "+abstain+"/"+ambiguous);
        if(included>0)System.out.printf(Locale.ROOT,
                "只对命中请求比较相同 UTF-8 JSON 口径。全量 %d B/次，合计 %d B。按需合计 %d B，平均 %.1f B，减少 %.1f%%%n",
                baseline,baseline*included,matchedBytes,matchedBytes/(double)included,100.0*(1.0-matchedBytes/(double)(baseline*included)));
        for(String miss:misses)System.out.println("待改进  "+miss);
        if(strict && (!misses.isEmpty() || first!=single || abstain!=ambiguous))
            throw new AssertionError("路由回归失败 "+file);
        System.out.println();
    }
    public static void main(String[] args) throws Exception {
        strict=!Arrays.asList(args).contains("--baseline");
        verify();
        evaluate("regular.txt",29);
        evaluate("holdout.txt",16);
        evaluate("blind.txt",28);
        evaluate("final-check.txt",38);
    }
}
