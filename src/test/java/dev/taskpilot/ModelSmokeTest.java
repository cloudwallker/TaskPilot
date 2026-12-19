package dev.taskpilot;

import java.util.*;
import static dev.taskpilot.KnowledgeIndex.Document;

/** Opt-in live tests. Only synthetic prompts go to the loopback model. */
public final class ModelSmokeTest {
    public static void main(String[] args) throws Exception {
        var docs=List.of(new Document("D1","夜航项目 · 实例单价","夜航项目采用标准实例，每小时 7.5 元，不足一小时按一小时计。"),
                new Document("D2","夜航项目 · 使用情况","夜航项目本月运行标准实例 12 小时。"),
                new Document("D3","演示表格","group,amount\nA,45\nB,72\nC,12"));
        var tools=AgentTools.standard(new KnowledgeIndex(docs));
        int failed=0;
        try(var model=new OllamaAgent()) {
            var agent=new AgentLoop(frame -> {
                try {
                    var next=model.next(frame);
                    if(next.action().equals("answer") && Boolean.getBoolean("taskpilot.test.verbose"))
                        System.out.println("Candidate: "+next.input());
                    return next;
                }
                catch (java.io.IOException failure) {
                    System.err.println("Model request failed: " + failure.getClass().getSimpleName()+
                            " at "+failure.getStackTrace()[0].getMethodName());
                    throw failure;
                }
            },tools);
            for(String q:List.of("请查资料，夜航项目本月的实例费用是多少？要调用计算器并列出两个资料来源。",
                    "计算 (129 + 47) * 0.85，使用计算器。","用表格统计工具算一下 D3 的 amount 合计。")) {
                var r=agent.run(q,List.of(),s->System.out.println(s.number()+" "+s.tool()+"("+s.input()+") "+s.ok()));
                System.out.println(r.status()+" "+r.modelCalls()+" "+r.elapsedMs()+" ms "+r.answer());
                boolean ok=r.status().equals("DONE") && r.steps().stream().allMatch(AgentLoop.Step::ok);
                if(q.contains("实例")) ok &= r.answer().contains("90") && r.answer().contains("[D1.1]") &&
                        r.answer().contains("[D2.1]") && r.steps().stream().anyMatch(s->s.tool().equals("calculate"));
                else if(q.contains("表格")) ok &= r.answer().contains("129") &&
                        r.steps().stream().anyMatch(s->s.tool().equals("table_stats"));
                else ok &= r.answer().contains("149.6") && r.steps().stream().anyMatch(s->s.tool().equals("calculate"));
                if(!ok)failed++;
            }
        }
        if(failed>0) throw new AssertionError("failed prompts "+failed);
    }
}
