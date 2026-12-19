package dev.taskpilot;

import java.util.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.chat.model.ToolContext;

/** 工作台进度与历史只查询当前任务。路由实验及其他查询使用固定样例。 */
final class SandboxRead implements ToolCallback {
    private final ToolDefinition definition;
    private final String result;
    private final java.util.function.Function<Ledger.Key,String> snapshot;
    private SandboxRead(String name,String description,String value) {
        this(name,description,value,null);
    }
    private SandboxRead(String name,String description,String value,java.util.function.Function<Ledger.Key,String> snapshot) {
        definition=ToolDefinition.builder().name(name).description(description+(snapshot==null?"。只读当前模拟任务的固定样例。":"。只读当前本地任务的操作记录。"))
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
        result=value;
        this.snapshot=snapshot;
    }
    public ToolDefinition getToolDefinition(){return definition;}
    public String call(String input){return "DENIED";}
    public String call(String input,ToolContext ctx){
        if(ctx==null || !(ctx.getContext().get(GuardedWrite.SCOPE) instanceof Ledger.Key key)
                || !key.actor().equals(ctx.getContext().get("actor"))) return "DENIED";
        if(input==null || input.length()>64 || !input.matches("\\s*\\{\\s*}\\s*"))return "INVALID_INPUT";
        return snapshot==null?"示例 | "+result:"本地 | "+snapshot.apply(key);
    }
    private static ToolCatalog.Rule read(String name,String desc,String value,String topic,String action){
        return new ToolCatalog.Rule(new SandboxRead(name,desc,value),topic,action);
    }
    static List<ToolCatalog.Rule> rules(GuardedWrite write){
        String ticket="工单|故障|申请|请求|维修单|问题单|报障|单子|[这那该]单|张.{0,5}单|号单|建单|提单|提个单|开单|派单|报[个一]?修|报个故障|[a-z]+-\\d+|ticket";
        return List.of(
            new ToolCatalog.Rule(write,ticket,
                "新建|新开|录成|录入|建单|报(?:个|一张)?工单|加(?:个|一个|一张)?新工单|建[个一张]|开[一张个单]|提[一张个单]|提交(?!了|的|过)|发起|申请一|报个故障|报个修|报修一下|(?:帮我|替我|给我|麻烦|请|需要|我要).{0,8}(?:报修|报障)(?!单|过|的|了)|登记|创建(?!到|的|于)|open_ticket"),
            read("ticket_status","查看工单当前阶段和处理进展","工单 demo-42 正在处理",ticket,
                "进度|进展|状态(?!变更)|到哪|解决|处理完|处理好|受理|通过|退回|驳回|审批到|处理得|有结果|等人|接单|有人接|接手了|关闭了|办完|办结|完成了|处理了|结单|在哪个|哪一步|办好|卡在|怎么样了|ticket_status"),
            read("ticket_history","查看工单历次操作、转派与状态变更","demo-42 创建 → 分配 → 处理中",ticket,
                "操作|历史|记录|历次|转给|转派|转过|流转|谁处理|轨迹|变更|时间线|谁.{0,20}(改|调|转|动)|经手|改过|过程|转手|经过|ticket_history"),
            read("queue_load","统计服务队列长度和待处理工单数量","队列内共有 6 个待处理请求",
                "负载|队列|排队|积压|待处理|未处理|待办|分派|未分配|排着|多少单|工单|请求|queue_load","负载|数量|多少|多长|最多|长度|多不多|忙不忙|最严重|最忙|最少|几[单人件张个]|积压|queue_load"),
            read("service_health","查看系统、服务或接口的当前健康状态","演示服务运行正常",
                "服务(?!台)|接口|系统|应用|网站|平台|网关|集群|数据库|环境|推送|预览|登录|客户端|api|宕机|挂了|正常用|service_health","可用|在线|正常|健康|恢复|故障|异常|能用|挂了|中断|宕机|活着|可访问|连得上|能访问|运行状况|能不能用|好了吗|service_health"),
            read("on_call","查询当前值班和应急响应人员","值班组 A，本地演示无联系方式",
                "值班|值守|轮班|当班|应急|联系|告警|保障|值夜|轮值|轮到|守着|排班|oncall|on_call","谁|哪一?位|值班人|找|负责|名单|电话|联系人|接手|排班|人员|同事|on_call"),
            read("release_notes","查阅发布版本的更新内容和修复说明","演示版本新增筛选功能",
                "版本|版|上线|发布|更新|补丁|发版|\\d+\\.\\d+|release_notes","要点|改了|新增|修复|修了|解决|日志|内容|说明|更新|变化|改动|功能|优化|调整|加了|亮点|release_notes"),
            read("change_window","查询维护、停机与变更允许时段","下次演示维护时段为周六凌晨",
                "维护|检修|停机|变更|升级|保养|停服|停用|割接|调整|改动|发版|change_window","窗口|几点|时候|何时|时间|时段|日期|安排|哪天|几号|多久|开始|结束|change_window")
        );
    }
    static ToolCatalog directory(GuardedWrite write, ToolCatalog.Grants grants){
        return new ToolCatalog(rules(write),grants,2,640);
    }
    static ToolCatalog live(GuardedWrite write, ToolCatalog.Grants grants,
                            java.util.function.BiFunction<Ledger.Key,String,String> reader) {
        var live=new ArrayList<ToolCatalog.Rule>();
        for(var rule:rules(write)) {
            String name=rule.name();
            if(name.equals("ticket_status") || name.equals("ticket_history")) {
                String desc=name.equals("ticket_status") ? "查看工单当前阶段和处理进展" : "查看工单历次提议、确认与查证";
                live.add(new ToolCatalog.Rule(new SandboxRead(name,desc,null,k->reader.apply(k,name)),
                        rule.topic(),rule.action()));
            } else live.add(rule);
        }
        return new ToolCatalog(live,grants,2,640);
    }
}
