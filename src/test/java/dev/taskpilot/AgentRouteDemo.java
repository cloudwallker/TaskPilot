package dev.taskpilot;

import static dev.taskpilot.AgentDemo.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** 模型替身只取排名第一的已授权工具。用于测候选注册与调度，无法测量真实模型效果。 */
public final class AgentRouteDemo {
    static ChatModel first() {
        return p->{
            var options=(ToolCallingChatOptions)p.getOptions();
            String selected=options.getToolCallbacks().getFirst().getToolDefinition().name();
            return response(call(selected,selected.equals("open_ticket")?SandboxTickets.INPUT:"{}"));
        };
    }
    static String show(WorkAgent a,ToolCatalog catalog, String text) {
        System.out.println("\n> "+text);
        if(!text.startsWith("/")){
            var selection=catalog.select(KEY,text);
            System.out.println("本轮工具 "+selection.names()+" | 工具定义 "+selection.bytes()+" 字节");
        }
        String reply=send(a,text);
        System.out.println(reply);
        return reply;
    }
    public static void main(String[] args) {
        var allowed=new AtomicBoolean(true);
        var sink=new SandboxTickets(db());
        var guard=new GuardedWrite(new Ledger(db()),sink);
        var catalog=SandboxRead.directory(guard,(k,n)->KEY.equals(k) && (allowed.get() || !n.equals("open_ticket")));
        var agent=new WorkAgent(KEY,user(),first(),catalog);
        System.out.println("离线工具路由 | 8 个合成工具 | 模型替身 | 同一模拟任务");
        System.out.println("全部授权工具定义 "+ToolCatalog.bytes(catalog.permitted(KEY))+" 字节");
        if(args.length>0 && args[0].equals("--interactive")){
            System.out.println("输入中文问题。/readonly 撤销写权限，/exit 退出。只读工具返回固定样例。");
            try(var scanner=new Scanner(System.in)){
                while(scanner.hasNextLine()){
                    String text=scanner.nextLine().strip();
                    if(text.equals("/exit"))break;
                    if(text.equals("/readonly")){allowed.set(false);System.out.println("写权限已撤销");continue;}
                    show(agent,catalog,text);
                }
            }
            return;
        }
        show(agent,catalog,"查一下工单进度");
        show(agent,catalog,"工单进度和历史记录都要");
        show(agent,catalog,"这周的维护窗口怎么安排");
        String id=id(show(agent,catalog,INTENT));
        allowed.set(false);
        System.out.println("\n宿主已撤销写权限。");
        show(agent,catalog,"/confirm "+id);
        show(agent,catalog,INTENT);
        show(agent,catalog,"现在谁值班");
        System.out.println("\n模拟下游新增工单数 "+sink.count());
    }
}
