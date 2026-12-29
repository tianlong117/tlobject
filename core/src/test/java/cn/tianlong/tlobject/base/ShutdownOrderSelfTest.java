package cn.tianlong.tlobject.base;

import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 工厂关闭销毁顺序自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>背景（2026-12-29 真机）：WebUI 的 SSE 长连接（/api/events）在 shutdown 时仍挂着，
 * TLJettyServerEE8.doStop() 要等 servletdispatch.getNowRequestNumber() 归零（上限 180s），
 * 而 SSE 请求线程阻塞在 awaitClosed()，只有 webui.destroy() 关闭通道才释放。
 * 旧实现按 ConcurrentHashMap 哈希桶序销毁模块，模块表扩容（64→128）后 jettyServer 排到 webui 前面，
 * 关机空等满 180s 超时。修复：实现 IShutdownLast 的模块（Jetty/Tomcat）固定排在普通模块之后销毁。</p>
 *
 * <p>本自测把「迟到销毁」模块之一命名为哈希桶最靠前的 "aaa"：若工厂不按 IShutdownLast 分段，
 * 哈希序会让它第一个被销毁——用例必然失败，防回归。</p>
 */
public class ShutdownOrderSelfTest {
    private static int passed = 0, failed = 0;
    private static final List<String> destroyed = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("shutdownOrder").toFile();
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"webui\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "    <module name=\"chatFrontend\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "    <module name=\"normalA\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "    <module name=\"normalB\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "    <module name=\"aaa\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$LateModule\"/>\n"
                + "    <module name=\"jettyServer\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$LateModule\"/>\n"
                + "    <module name=\"log\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "    <module name=\"logThreadPool\" classfile=\"cn.tianlong.tlobject.base.ShutdownOrderSelfTest$RecordingModule\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(new File(dir, "moduleFactory_config.xml").toPath(), xml.getBytes(StandardCharsets.UTF_8));

        TLObjectFactory factory = TLObjectFactory.getInstance(dir.getAbsolutePath(), "moduleFactory_config.xml");
        factory.startFactory(null, null);
        factory.boot();

        String[] names = {"webui", "chatFrontend", "normalA", "normalB", "aaa", "jettyServer", "log", "logThreadPool"};
        for (String n : names) {
            factory.getMsg(null, new TLMsg().setAction("getModule").setDestination("moduleFactory")
                    .setParam("moduleName", n));
        }
        boolean allCreated = true;
        for (String n : names) if (!factory.containsModule(n)) allCreated = false;
        check("测试模块全部创建进工厂实例表", allCreated);

        destroyed.clear();
        factory.destroyModule();

        check("所有模块都被销毁一次: " + destroyed,
                destroyed.size() == names.length && destroyed.containsAll(Arrays.asList(names)));

        int lastNormal = -1;
        for (String n : new String[]{"webui", "chatFrontend", "normalA", "normalB"})
            lastNormal = Math.max(lastNormal, destroyed.indexOf(n));
        int firstLate = Integer.MAX_VALUE;
        for (String n : new String[]{"aaa", "jettyServer"})
            firstLate = Math.min(firstLate, destroyed.indexOf(n));
        check("IShutdownLast 模块（aaa/jettyServer）全部排在普通模块之后: " + destroyed,
                lastNormal >= 0 && firstLate > lastNormal);
        check("哈希桶最靠前的 aaa 未被哈希序提前销毁: " + destroyed,
                destroyed.indexOf("aaa") > lastNormal);

        int lastLate = Math.max(destroyed.indexOf("aaa"), destroyed.indexOf("jettyServer"));
        check("日志模块 log/logThreadPool 最后销毁: " + destroyed,
                destroyed.indexOf("log") > lastLate && destroyed.indexOf("logThreadPool") > lastLate);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        System.exit(failed > 0 ? 1 : 0);
    }

    public static class RecordingModule extends TLBaseModule {
        public RecordingModule(String name, TLObjectFactory factory) { super(name, factory); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg destroy(Object fromWho, TLMsg msg) {
            destroyed.add(name);
            return createMsg().setParam("destroy", true);
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    public static class LateModule extends RecordingModule implements IShutdownLast {
        public LateModule(String name, TLObjectFactory factory) { super(name, factory); }
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
