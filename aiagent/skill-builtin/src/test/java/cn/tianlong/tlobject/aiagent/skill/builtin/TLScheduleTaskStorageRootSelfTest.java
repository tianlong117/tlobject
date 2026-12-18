package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

/**
 * schedule_task 持久化根目录解析自测（1218，runnable main，无 JUnit）。
 *
 * <p>相对 storageRoot 必须按进程 CWD（user.dir）解析，与 ./data、data/aiagent.db 等一致；
 * 不能相对 moduleFactory.getConfigDir()（CLASSPATH 部署下是 target/classes/conf/...，
 * mvn clean 会连同任务文件一起清掉）。</p>
 */
public class TLScheduleTaskStorageRootSelfTest extends TLScheduleTaskSkill {

    private static int passed = 0, failed = 0;

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
        return createMsg().setParam(RESULT, true);
    }

    /** 模拟 CLASSPATH 部署：configDir 指向 target/classes/conf/demo/aiagent 这类易被 clean 的目录 */
    static class ConfigDirFactory extends TLObjectFactory {
        final String fakeConfigDir;
        ConfigDirFactory(String name, String fakeConfigDir) {
            super(name, (String) null);
            this.fakeConfigDir = fakeConfigDir;
        }
        @Override public String getConfigDir() {
            return fakeConfigDir;
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("schedule_root_target");
        try {
            String fakeConfigDir = tmp.resolve("target/classes/conf/demo/aiagent/").toString();
            String cwd = System.getProperty("user.dir");
            File expected = new File(new File(cwd, "./data/").getCanonicalPath());
            File configDirData = new File(fakeConfigDir + "./data/").getCanonicalFile();

            TLScheduleTaskStorageRootSelfTest s = new TLScheduleTaskStorageRootSelfTest();
            s.skillName = "schedule_task";
            s.params = new HashMap<>();
            s.params.put("ownerAgent", "testAgent");
            s.setModuleParams();
            s.setFactory(new ConfigDirFactory("facRootTest", fakeConfigDir));
            File resolved = new File(resolveRoot(s)).getCanonicalFile();
            check("1 相对 storageRoot 按 CWD 解析而非 configDir", resolved.equals(expected)
                    && !resolved.equals(configDirData));
            check("2 默认 ./data/ 落在 CWD 下、不在 target/classes 内",
                    !resolved.getPath().contains("target" + File.separator + "classes"));

            TLScheduleTaskStorageRootSelfTest abs = new TLScheduleTaskStorageRootSelfTest();
            abs.skillName = "schedule_task";
            abs.params = new HashMap<>();
            String absRoot = tmp.resolve("abs_data").toString();
            abs.params.put("storageRoot", absRoot);
            abs.setModuleParams();
            abs.setFactory(new ConfigDirFactory("facRootAbs", fakeConfigDir));
            File resolvedAbs = new File(resolveRoot(abs)).getCanonicalFile();
            check("3 绝对 storageRoot 原样生效", resolvedAbs.equals(new File(absRoot).getCanonicalFile()));
        } finally {
            deleteRecursively(tmp);
        }
        System.out.println("[TLScheduleTaskStorageRootSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static String resolveRoot(TLScheduleTaskSkill s) throws Exception {
        Method m = TLScheduleTaskSkill.class.getDeclaredMethod("resolveStorageRoot");
        m.setAccessible(true);
        return (String) m.invoke(s);
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }

    private static void deleteRecursively(Path p) {
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                try { Files.deleteIfExists(x); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }
}
