package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 工具人读显示名自测（runnable main，无 JUnit——仓库惯例）。
 * 判定：ToolTask 解析 displayName；ToolResultAppender 回调/历史元数据带人读名；
 * 控制台工具进度优先显示人读名。
 * 失败退出码 1。
 */
public class ToolDisplayNameSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        toolTaskDisplayName();
        appenderCarriesDisplayName();
        consoleUsesDisplayName();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void toolTaskDisplayName() {
        DisplayModule agent = new DisplayModule("poemWorkflow", "诗歌创作评审工作流");
        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "tc1", agent, "chat", new LinkedHashMap<>());
        task.functionName = "poemWorkflow";
        check("模块 displayName 优先于函数名",
                "诗歌创作评审工作流".equals(task.resolveDisplayName()));

        task.displayName = "显式名称";
        check("显式 displayName 优先", "显式名称".equals(task.resolveDisplayName()));

        DisplayModule noName = new DisplayModule("fileOperationSkill", "fileOperationSkill");
        TLToolExecutor.ToolTask fallback = new TLToolExecutor.ToolTask(
                "tc2", noName, "skillExecute", new LinkedHashMap<>());
        fallback.functionName = "file_operation";
        check("模块未配 displayName 时回落函数名（不显示内部模块名）",
                "file_operation".equals(fallback.resolveDisplayName()));

        TLToolExecutor.ToolTask empty = new TLToolExecutor.ToolTask(
                "tc3", null, "skillExecute", new LinkedHashMap<>());
        empty.functionName = "unknown_function";
        check("无模块任务回落函数名", "unknown_function".equals(empty.resolveDisplayName()));
    }

    private static void appenderCarriesDisplayName() {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        ToolResultAppender appender = new ToolResultAppender(attachments);
        DisplayModule agent = new DisplayModule("poemWorkflow", "诗歌创作评审工作流");
        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "tc1", agent, "chat", new LinkedHashMap<>());
        task.functionName = "poemWorkflow";
        List<TLConversationHistory> history = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> displays = new ArrayList<>();
        appender.appendAll(history, List.of(task),
                List.of(new TLToolExecutor.ToolResult("tc1", "out")),
                "s1", "u1", (name, display, output) -> {
                    names.add(name);
                    displays.add(display);
                });
        check("工具完成回调 toolName 仍为函数名",
                names.size() == 1 && "poemWorkflow".equals(names.get(0)));
        check("工具完成回调带 toolDisplayName",
                displays.size() == 1 && "诗歌创作评审工作流".equals(displays.get(0)));
        check("历史工具消息 name 仍为函数名",
                history.size() == 1 && "poemWorkflow".equals(history.get(0).getName()));
        check("历史工具消息 metadata 带 toolDisplayName",
                history.size() == 1 && history.get(0).getMetadata() != null
                        && "诗歌创作评审工作流".equals(
                                history.get(0).getMetadata().get("toolDisplayName")));

        // 无自定义 displayName 时不写冗余 metadata
        DisplayModule plain = new DisplayModule("search", "search");
        TLToolExecutor.ToolTask plainTask = new TLToolExecutor.ToolTask(
                "tc2", plain, "skillExecute", new LinkedHashMap<>());
        plainTask.functionName = "search";
        List<TLConversationHistory> h2 = new ArrayList<>();
        List<String> d2 = new ArrayList<>();
        appender.appendAll(h2, List.of(plainTask),
                List.of(new TLToolExecutor.ToolResult("tc2", "out")),
                "s1", "u1", (name, display, output) -> d2.add(display));
        check("无 displayName 时回调回落函数名",
                d2.size() == 1 && "search".equals(d2.get(0)));
        check("无 displayName 时历史 metadata 不冗余",
                h2.size() == 1 && h2.get(0).getMetadata() == null);
    }

    private static void consoleUsesDisplayName() {
        TLChatConsole c = new TLChatConsole("toolDisplayFormatTest");
        TLMsg msg = new TLMsg()
                .setParam("toolName", "poemWorkflow")
                .setParam("toolDisplayName", "诗歌创作评审工作流")
                .setParam("status", TOOL_STATUS_DONE)
                .setParam("index", 0)
                .setParam("total", 1)
                .setParam("durationMs", 1200L);
        String line = c.formatToolProgress(msg);
        check("控制台工具进度显示人读名",
                line.contains("诗歌创作评审工作流") && !line.contains("poemWorkflow"));
        TLMsg legacy = new TLMsg()
                .setParam("toolName", "browser")
                .setParam("status", TOOL_STATUS_DONE)
                .setParam("index", 0)
                .setParam("total", 1);
        check("旧事件无 toolDisplayName 回落 toolName",
                c.formatToolProgress(legacy).contains("browser"));
    }

    static final class DisplayModule extends TLBaseModule {
        private final String shown;
        DisplayModule(String name, String shown) {
            super(name);
            this.shown = shown;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public String getDisplayName() {
            return shown != null ? shown : super.getDisplayName();
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
