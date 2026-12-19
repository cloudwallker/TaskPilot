package dev.taskpilot;

import java.net.BindException;
import java.nio.file.Path;

/** 独立版入口，所有默认路径相对发布目录或当前用户目录解析。 */
public final class Workbench {
    private static void defaults(String name, Path path) {
        if (System.getProperty(name) == null) System.setProperty(name, path.toString());
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--help")) {
            System.out.println("用法  java -jar taskpilot.jar [--port 0..65535] [--temporary] [--ollama]");
            System.out.println("默认端口 18765，0 表示自动选择。--temporary 使用内存库，退出即清空。");
            return;
        }
        String appData = System.getenv("LOCALAPPDATA");
        Path local = appData == null || appData.isBlank()
                ? Path.of(System.getProperty("user.home"), ".taskpilot")
                : Path.of(appData, "TaskPilot");
        defaults("taskpilot.data.dir", local);
        System.out.println("TaskPilot | 企业工作流 Agent");
        System.out.println("当前使用模拟工单，请使用虚构内容。");
        try {
            AgentServer.main(args);
        } catch (BindException e) {
            System.err.println("端口被占用。检查已有工作台，或附加参数 --port 0 重新启动。");
            System.exit(1);
        }
    }
}
