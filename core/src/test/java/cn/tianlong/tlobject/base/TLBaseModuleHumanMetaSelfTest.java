package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * 模块人读元数据自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：displayName/summary 默认回退、空白处理、trim、热更新 setParam、
 * 模块自身配置文件 <params> 合并、配置文件优先于创建参数。
 */
public class TLBaseModuleHumanMetaSelfTest {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        // 1) 未配置：displayName 回退模块名，summary 空串；params 为 null 也不 NPE
        ProbeModule bare = new ProbeModule("bareModule", null);
        check("未配置 displayName 回退 name", "bareModule".equals(bare.getDisplayName()));
        check("未配置 summary 为空", "".equals(bare.getSummary()));

        // 2) 创建参数显式配置：trim 后返回
        HashMap<String, String> p1 = new HashMap<>();
        p1.put("displayName", "  文件操作专家  ");
        p1.put("summary", "  读写文件与生成 Word  ");
        ProbeModule explicit = new ProbeModule("fileAgent", null);
        explicit.start(null, p1);
        check("displayName 已 trim", "文件操作专家".equals(explicit.getDisplayName()));
        check("summary 已 trim", "读写文件与生成 Word".equals(explicit.getSummary()));

        // 3) 空白值：displayName 回退 name，summary 空串
        HashMap<String, String> p2 = new HashMap<>();
        p2.put("displayName", "   ");
        p2.put("summary", "  ");
        ProbeModule blank = new ProbeModule("blankModule", null);
        blank.start(null, p2);
        check("空白 displayName 回退 name", "blankModule".equals(blank.getDisplayName()));
        check("空白 summary 为空", "".equals(blank.getSummary()));

        // 4) 热更新 setParam：合并 params 后由基类统一刷新字段
        HashMap<String, String> p3 = new HashMap<>();
        p3.put("displayName", "旧名");
        p3.put("summary", "旧说明");
        ProbeModule hot = new ProbeModule("hotModule", null);
        hot.start(null, p3);
        check("热更新前旧值", "旧名".equals(hot.getDisplayName()) && "旧说明".equals(hot.getSummary()));
        hot.setParam(null, new TLMsg().setAction("setParam")
                .setParam("displayName", "新名").setParam("summary", "新说明"));
        check("setParam 后立即生效",
                "新名".equals(hot.getDisplayName()) && "新说明".equals(hot.getSummary()));
        // 空白值热更新：setHumanMetaParams 置 null，getter 回退 name/空
        hot.setParam(null, new TLMsg().setAction("setParam")
                .setParam("displayName", "  ").setParam("summary", "  "));
        check("空白热更新后回退 name/空", "hotModule".equals(hot.getDisplayName())
                && "".equals(hot.getSummary()));

        // 5) 模块自身配置文件 <params> 合并：基类 setHumanMetaParams 必须在
        //    configure() 末尾（initProperty 之后）执行，写在 setSystemParams() 会漏掉配置文件名
        File cfg = writeTemp("humanMeta", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig><params>"
                + "<displayName value=\"配置名称\"/>"
                + "<summary value=\"配置说明\"/>"
                + "</params></moduleConfig>\n");
        ProbeModule fromFile = new ProbeModule("cfgModule", cfg.getAbsolutePath());
        fromFile.start(cfg.getAbsolutePath(), null);
        check("配置文件 displayName 生效", "配置名称".equals(fromFile.getDisplayName()));
        check("配置文件 summary 生效", "配置说明".equals(fromFile.getSummary()));

        // 6) 配置文件的 <params> 覆盖创建参数（与框架既有合并顺序一致）
        HashMap<String, String> p4 = new HashMap<>();
        p4.put("displayName", "创建参数名");
        p4.put("summary", "创建参数说明");
        ProbeModule override = new ProbeModule("overrideModule", cfg.getAbsolutePath());
        override.start(cfg.getAbsolutePath(), p4);
        check("配置文件优先于创建参数", "配置名称".equals(override.getDisplayName()));
        check("配置文件优先（summary）", "配置说明".equals(override.getSummary()));

        // 7) LLM 专用 description 不受影响：summary 是独立键
        HashMap<String, String> p5 = new HashMap<>();
        p5.put("description", "LLM 工具描述");
        p5.put("summary", "人读说明");
        ProbeModule both = new ProbeModule("bothModule", null);
        both.start(null, p5);
        check("summary 与 description 互不覆盖",
                "人读说明".equals(both.getSummary())
                        && "LLM 工具描述".equals(both.params.get("description")));

        cfg.delete();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static class ProbeModule extends TLBaseModule {
        ProbeModule(String name, String configFile) { super(name, configFile); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    private static File writeTemp(String prefix, String content) throws Exception {
        File file = File.createTempFile(prefix, ".xml");
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
