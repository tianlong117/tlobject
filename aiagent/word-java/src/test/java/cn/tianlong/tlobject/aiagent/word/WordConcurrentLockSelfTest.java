package cn.tianlong.tlobject.aiagent.word;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * word 技能同文件并发操作自测（runnable main，无 JUnit——仓库自测惯例）。
 *
 * 背景：模型常在同一批里并行发起多个 word format/append 调用改同一个 docx，
 * 而 word 是"读整本→改→重写整本"，并发会撞 Windows 文件锁或互相覆盖。
 * 修复：TLWordJavaSkill 按引擎解析后的规范路径加进程内文件锁。
 *
 * 覆盖：同一文件裸名/绝对路径混合并发 format 全部成功；最终文档可读且段落完整；
 * 不同文件并发互不阻塞（两个文件操作都成功）。
 */
public class WordConcurrentLockSelfTest extends TLWordJavaSkill {
    private static int passed = 0, failed = 0;

    public WordConcurrentLockSelfTest() { super(); }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

    static void check(String name, boolean cond, String extra) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name + " | " + extra); }
    }

    static TLMsg call(WordConcurrentLockSelfTest s, Object... kv) {
        Map<String, Object> input = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) input.put((String) kv[i], kv[i + 1]);
        TLMsg m = new TLMsg();
        m.setParam(AI_P_SKILLINPUT, input);
        m.setSystemParam(AI_P_USERID, "alice");
        m.setSystemParam(AI_P_SESSIONID, "s1");
        return s.execute(null, m);
    }

    static boolean isOk(TLMsg r) { return r != null && r.parseBoolean(RESULT, false); }
    static String out(TLMsg r) { return r == null ? "null" : r.getStringParam(AI_P_SKILLOUTPUT, ""); }

    private static void deleteRecursively(Path p) {
        try {
            if (Files.isDirectory(p)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                    for (Path c : ds) deleteRecursively(c);
                }
            }
            Files.deleteIfExists(p);
        } catch (Exception ignored) { }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("wordlock");
        try {
            WordConcurrentLockSelfTest s = new WordConcurrentLockSelfTest();
            s.skillName = "word";
            s.params = new HashMap<>();
            s.params.put("allowedRootPath", root.toString());
            s.params.put("workDir", root.resolve("data/documents").toString());
            s.params.put("layout", "plain");
            s.setModuleParams();

            StringBuilder content = new StringBuilder("# Title\n");
            for (int i = 1; i <= 12; i++) content.append("Paragraph line ").append(i).append('\n');
            TLMsg created = call(s, "action", "create", "path", "doc.docx",
                    "content", content.toString(), "lineMode", "lines");
            check("1 创建测试文档成功", isOk(created), out(created));
            Path docPath = root.resolve("data/documents/alice/doc.docx");
            check("2 文档落盘", Files.isRegularFile(docPath), "path=" + docPath);

            // 同一 docx：裸名与绝对路径混合并发调用 format，锁必须按规范路径归并
            int threads = 8;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicInteger failures = new AtomicInteger();
            List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int t = 0; t < threads; t++) {
                final int id = t;
                new Thread(() -> {
                    try {
                        start.await();
                        String pathArg = (id % 2 == 0) ? "doc.docx" : docPath.toString();
                        TLMsg r = call(s, "action", "format", "path", pathArg,
                                "from", 1, "to", 12,
                                "fontName", "SimSun", "fontSize", id % 2 == 0 ? 12 : 14,
                                "bold", false);
                        if (!isOk(r)) {
                            failures.incrementAndGet();
                            errors.add("t" + id + ":" + out(r));
                        }
                    } catch (Throwable e) {
                        failures.incrementAndGet();
                        errors.add("t" + id + ":" + e);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            done.await(30, TimeUnit.SECONDS);
            check("3 同一文件并发 format 全部成功（不再 file is locked/互相覆盖）",
                    failures.get() == 0, errors.toString());

            TLMsg read = call(s, "action", "read", "path", "doc.docx");
            String text = out(read);
            check("4 并发操作后文档仍完整可读", isOk(read)
                            && text.contains("Title") && text.contains("Paragraph line 1")
                            && text.contains("Paragraph line 12"),
                    text.length() > 500 ? text.substring(0, 200) : text);

            // 不同文件并发：都应成功（文件锁按路径隔离，不互相阻塞/不错误串锁）
            TLMsg c2 = call(s, "action", "create", "path", "other.docx", "content", "# Other\nX\n",
                    "lineMode", "lines");
            check("5 第二个文档创建成功", isOk(c2), out(c2));
            CountDownLatch start2 = new CountDownLatch(1);
            CountDownLatch done2 = new CountDownLatch(2);
            AtomicInteger fail2 = new AtomicInteger();
            List<String> errors2 = java.util.Collections.synchronizedList(new ArrayList<>());
            String[] paths = {"doc.docx", "other.docx"};
            for (int t = 0; t < 2; t++) {
                final String p = paths[t];
                new Thread(() -> {
                    try {
                        start2.await();
                        TLMsg r = call(s, "action", "format", "path", p, "from", 0, "to", 0,
                                "bold", true);
                        if (!isOk(r)) {
                            fail2.incrementAndGet();
                            errors2.add(p + ":" + out(r));
                        }
                    } catch (Throwable e) {
                        fail2.incrementAndGet();
                        errors2.add(p + ":" + e);
                    } finally {
                        done2.countDown();
                    }
                }).start();
            }
            start2.countDown();
            done2.await(30, TimeUnit.SECONDS);
            check("6 不同文件并发操作互不影响且都成功", fail2.get() == 0, errors2.toString());
        } finally {
            deleteRecursively(root);
        }
        System.out.println("\n==== WordConcurrentLockSelfTest: " + passed + " passed, " + failed + " failed ====");
        if (failed > 0) System.exit(1);
    }
}
