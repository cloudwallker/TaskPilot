package dev.taskpilot;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.taskpilot.AgentLoop.*;

/** Local-only fixture. Exercise the production workbench with a deterministic read-only model. */
public final class RecoveryDemo {
    private static final String QUESTION="星桥项目本月费用是多少？";
    static final String MODEL="演示模型";

    static Model model(boolean hold,CountDownLatch checkpoint) {
        return frame -> {
            if(frame.steps().isEmpty()) return new Decision("search_docs","星桥 计算 本月",16,4);
            if(frame.steps().size()==1) {
                checkpoint.countDown();
                if(hold) {
                    System.out.println("CHECKPOINT");
                    new CountDownLatch(1).await(110,TimeUnit.SECONDS);
                }
                return new Decision("calculate","36 * 8.5",32,5);
            }
            String refs=frame.steps().getFirst().sources().stream()
                    .map(s->"["+s.ref()+"]").reduce("",String::concat);
            return new Decision("answer","本月共使用 36 小时，每小时 8.5 元，合计 "
                    +frame.steps().getLast().output()+" 元。"+refs,48,15);
        };
    }

    private static void seed(Path data) throws Exception {
        var latch=new CountDownLatch(1);
        try(var w=new AgentWorkspace(AgentServer.jdbc(data,"ledger"),model(true,latch),MODEL)) {
            w.submit("inbox",QUESTION,true,"initial-demo");
            if(!latch.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("checkpoint not saved");
        }
    }

    public static void main(String[] args) throws Exception {
        boolean demo=Arrays.equals(args,new String[]{"--demo"});
        if(!demo && (args.length!=2 || !Set.of("--hold","--continue").contains(args[0])))
            throw new IllegalArgumentException("--demo | --hold DIR | --continue DIR");
        Path data=demo?Files.createTempDirectory("taskpilot-resume-"):Path.of(args[1]);
        try {
            if(demo) seed(data);
            try(var app=new AgentServer(0,Path.of(System.getProperty("taskpilot.web.dir","web")),
                    data,null,model(args[0].equals("--hold"),new CountDownLatch(1)))) {
                app.start();
                System.out.println(app.origin()+"/");
                System.out.println("本地测试模型。打开上面的地址查看会话，按 Enter 退出。");
                new BufferedReader(new InputStreamReader(System.in)).readLine();
            }
        } finally {
            if(demo) {
                try(var files=Files.list(data)) {
                    for(Path p:files.toList()) Files.delete(p);
                }
                Files.delete(data);
            }
        }
    }
}
