package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLSubprocessEnv;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * script_execution 技能自测（runnable main，无 JUnit——仓库自测惯例）。
 *
 * 覆盖：正常执行、盘符相对路径 IOError 族（历史"杀应用"路径）、非法字符 InvalidPathException、
 * 脚本不存在、目录内相对子路径、越界路径、script_path/arguments 非字符串（asString 防崩回归）、
 * 目录当脚本（not a file）。
 * 需要本机 PATH 上有 python（本仓库环境已具备）。
 *
 * 运行：
 *   /d/maven/bin/mvn -q -pl aiagent/skill-builtin -am compile
 *   /d/maven/bin/mvn -q -pl aiagent/skill-builtin dependency:build-classpath -Dmdep.outputFile=cp.txt   # 首次或 pom 变化时
 *   CP="aiagent/skill-builtin/target/classes;aiagent/common/target/classes;core/target/classes;$(cat aiagent/skill-builtin/cp.txt)"
 *   java -cp "$CP" cn.tianlong.tlobject.aiagent.skill.builtin.ScriptSkillSelfTest
 * 失败退出码 1。
 */
public class ScriptSkillSelfTest extends TLScriptExecutionSkill {

    private static int passed = 0, failed = 0;
    private static Path tempDir;

    public ScriptSkillSelfTest() { super(); }

    @Override public void putLog(String content, LogLevel logLevel) { /* 静默：绕开未初始化工厂 */ }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    @Override public void putLog(String content, LogLevel logLevel, String tag) { }

    static void check(String name, boolean cond, String extra) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name + " | " + extra); }
    }

    /** 组装一次 SKILLINPUT 调用 */
    static TLMsg call(ScriptSkillSelfTest s, Object... kv) {
        Map<String, Object> input = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) input.put((String) kv[i], kv[i + 1]);
        TLMsg m = new TLMsg();
        m.setParam(AI_P_SKILLINPUT, input);
        return s.execute(null, m);
    }

    static String out(TLMsg r) { return r.getStringParam(AI_P_SKILLOUTPUT, ""); }

    static boolean symlink(Path link, Path target) {
        try {
            Files.deleteIfExists(link);
            Files.createSymbolicLink(link, target.toAbsolutePath());
            return Files.exists(link);
        } catch (Exception e) {
            try {
                Files.deleteIfExists(link);
                Process p = new ProcessBuilder("cmd", "/c", "mklink", link.toString(),
                        target.toAbsolutePath().toString()).redirectErrorStream(true).start();
                p.waitFor();
                return Files.exists(link);
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    /** RESULT 参数为 true 才判成功 */
    static boolean isOk(TLMsg r) { return r.parseBoolean(RESULT, false); }

    /** 找父进程第一个存在且不在白名单的环境变量名（用于隔离断言） */
    static String firstPresent(String... names) {
        for (String n : names) {
            String v = System.getenv(n);
            if (v != null && !v.isEmpty()) return n;
        }
        return null;
    }

    /** 尽力而为递归删除，异常一律吞掉 */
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
        tempDir = Files.createTempDirectory("scriptskilltest");
        Files.write(tempDir.resolve("a.py"), "print(1+1)\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(tempDir.resolve("sub"));
        Files.write(tempDir.resolve("sub").resolve("b.py"), "print(3)\n".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(tempDir.resolve("empty"));

        ScriptSkillSelfTest s = new ScriptSkillSelfTest();
        s.skillName = "script_execution";
        s.params = new HashMap<>();
        s.params.put("allowedScriptDir", tempDir.toString());     // 绝对路径：resolveScriptDir 原样返回
        s.setModuleParams();
        s.init();

        // ---- 1 正常执行 ----
        try {
            TLMsg r = call(s, "script_path", "a.py");
            check("1 正常执行 a.py 输出 2", isOk(r) && out(r).contains("2"), out(r));
        } catch (Throwable e) {
            check("1 正常执行 a.py 输出 2", false, e.toString());
        }

        // ---- 2 盘符相对路径（a:b.py）：WindowsPath.toAbsolutePath 抛 IOError（Error 族，
        //        catch(Exception) 接不住 → 逃出 execute 经框架链 shutdown 整个应用）----
        try {
            TLMsg r = call(s, "script_path", "a:b.py");
            check("2 盘符相对路径不抛异常且优雅失败", !isOk(r) && out(r).contains("Execution error"), out(r));
        } catch (Throwable e) {
            check("2 盘符相对路径不抛异常且优雅失败", false, e.toString());
        }

        // ---- 3 非法字符（*）：Paths.get 抛 InvalidPathException（IllegalArgumentException 族）----
        try {
            TLMsg r = call(s, "script_path", "a*b.py");
            check("3 非法字符不抛异常且报 invalid script_path",
                    !isOk(r) && out(r).contains("invalid script_path"), out(r));
        } catch (Throwable e) {
            check("3 非法字符不抛异常且报 invalid script_path", false, e.toString());
        }

        // ---- 4 不存在脚本 ----
        try {
            TLMsg r = call(s, "script_path", "nope.py");
            check("4 不存在脚本报 not found", !isOk(r) && out(r).contains("not found"), out(r));
        } catch (Throwable e) {
            check("4 不存在脚本报 not found", false, e.toString());
        }

        // ---- 5 目录内相对子路径 ----
        try {
            TLMsg r = call(s, "script_path", "sub/b.py");
            check("5 子路径 sub/b.py 输出 3", isOk(r) && out(r).contains("3"), out(r));
        } catch (Throwable e) {
            check("5 子路径 sub/b.py 输出 3", false, e.toString());
        }

        // ---- 6 越界路径 ----
        try {
            TLMsg r = call(s, "script_path", "../outside.py");
            check("6 越界路径被拒且含 outside", !isOk(r) && out(r).contains("outside"), out(r));
        } catch (Throwable e) {
            check("6 越界路径被拒且含 outside", false, e.toString());
        }

        // ---- 11 根内 symlink 指向外部脚本：真实路径判定必须拒绝（P0-3）----
        try {
            Path outsideDir = Files.createTempDirectory("scriptskillext");
            Path evil = outsideDir.resolve("evil.py");
            Files.write(evil, "print('SYMLINK_SECRET')\n".getBytes(StandardCharsets.UTF_8));
            Path link = tempDir.resolve("link-evil.py");
            if (symlink(link, evil)) {
                TLMsg r = call(s, "script_path", "link-evil.py");
                check("11 根内 symlink 指向外部脚本被拒",
                        !isOk(r) && out(r).contains("outside"), out(r));
            } else {
                System.out.println("SKIP 11 symlink（无权限创建）");
            }
            deleteRecursively(outsideDir);
        } catch (Throwable e) {
            check("11 根内 symlink 指向外部脚本被拒", false, e.toString());
        }

        // ---- 12 引号参数不拆散：`"a b" c` 必须是两个 argv，不是一个引号碎片 ----
        try {
            Files.write(tempDir.resolve("args.py"),
                    "import sys\nprint('|'.join(sys.argv[1:]))\n"
                            .getBytes(StandardCharsets.UTF_8));
            TLMsg r = call(s, "script_path", "args.py", "arguments", "\"a b\" c");
            check("12 引号参数保持完整（\"a b\" c → a b|c）",
                    isOk(r) && out(r).contains("a b|c"), out(r));
        } catch (Throwable e) {
            check("12 引号参数保持完整", false, e.toString());
        }

        // ---- 7 非字符串 script_path（Integer；Gson 真实链路为 Double 同类）：
        //        asString 防崩回归——(String) 强转 CCE 会逃出 execute 经框架链 shutdown 整个应用 ----
        try {
            TLMsg r = call(s, "script_path", 123);
            check("7 非字符串 script_path 不抛异常且不泄 JVM 强转文案",
                    !isOk(r) && !out(r).contains("cannot be cast"), out(r));
        } catch (Throwable e) {
            check("7 非字符串 script_path 不抛异常且不泄 JVM 强转文案", false, e.toString());
        }

        // ---- 8 非字符串 arguments（Integer）：asString 后按参数串传给脚本，正常执行不受影响 ----
        try {
            TLMsg r = call(s, "script_path", "a.py", "arguments", 123);
            check("8 非字符串 arguments 不抛异常且正常执行",
                    isOk(r) && out(r).contains("2"), out(r));
        } catch (Throwable e) {
            check("8 非字符串 arguments 不抛异常且正常执行", false, e.toString());
        }

        // ---- 9 目录当脚本：优雅报 not a file ----
        try {
            TLMsg r = call(s, "script_path", "empty");
            check("9 目录当脚本报 not a file", !isOk(r) && out(r).contains("not a file"), out(r));
        } catch (Throwable e) {
            check("9 目录当脚本报 not a file", false, e.toString());
        }

        // ---- 10 被 /stop interrupt：子进程必须被强杀 ----
        // 回归：原实现 catch (InterruptedException) 直接 return，无 finally → 脚本变孤儿继续跑；
        // ThreadTask.interrupt 只打断 waitFor，杀不掉子进程。修复见 executeScript 的 finally。
        try {
            Path pidFile = tempDir.resolve("sleeper.pid");
            String py = "import os,time\n"
                    + "open(r'" + pidFile + "','w').write(str(os.getpid()))\n"
                    + "time.sleep(60)\n";
            Files.write(tempDir.resolve("sleeper.py"), py.getBytes(StandardCharsets.UTF_8));
            final TLMsg[] holder = new TLMsg[1];
            Thread runner = new Thread(() -> holder[0] = call(s, "script_path", "sleeper.py"),
                    "script-interrupt-test");
            runner.start();
            long pid = -1;
            long deadline = System.currentTimeMillis() + 10000;
            while (System.currentTimeMillis() < deadline) {
                if (Files.exists(pidFile)) {
                    try {
                        pid = Long.parseLong(new String(Files.readAllBytes(pidFile),
                                StandardCharsets.UTF_8).trim());
                        break;
                    } catch (Exception ignored) { }
                }
                Thread.sleep(50);
            }
            check("10 子进程已启动（pid 文件）", pid > 0, "pid=" + pid);
            runner.interrupt();
            runner.join(5000);
            check("10 interrupt 后技能线程退出", !runner.isAlive(), "still alive");
            check("10 interrupt 返回 interrupted", holder[0] != null
                    && out(holder[0]).contains("interrupted"), holder[0] == null ? "null" : out(holder[0]));
            // destroyForcibly 在 Windows 上是异步的：轮询到进程消失
            boolean dead = false;
            long ddl = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < ddl) {
                if (pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive)
                        .orElse(false) == false) {
                    dead = true;
                    break;
                }
                Thread.sleep(50);
            }
            check("10 interrupt 后子进程被强杀", dead, "process " + pid + " still alive");
        } catch (Throwable e) {
            check("10 interrupt 后子进程被强杀", false, e.toString());
        }

        // ---- 13 2026-12-30 审计 P2-1/P3-4：run_script 与 code_execution 同口径隔离 ----
        try {
            String marker = firstPresent("USERNAME", "USER", "LOGNAME", "COMPUTERNAME", "HOSTNAME");
            String py = "import os,sys\n"
                    + "print('ISOLATED=' + str(sys.flags.isolated))\n"
                    + "print('STDOUT=' + (sys.stdout.encoding or '').lower())\n";
            if (marker != null)
                py += "print('MARKER=' + os.environ.get('" + marker + "','MISSING'))\n";
            Files.write(tempDir.resolve("env.py"), py.getBytes(StandardCharsets.UTF_8));
            TLMsg r13 = call(s, "script_path", "env.py");
            check("13a run_script Python -I 隔离 + UTF-8 输出",
                    isOk(r13) && out(r13).contains("ISOLATED=1")
                            && out(r13).toLowerCase().contains("stdout=utf-8"), out(r13));
            if (marker != null) {
                check("13b 父进程非白名单环境变量已清空（" + marker + "）",
                        out(r13).contains("MARKER=MISSING"), out(r13));
                // envWhitelist 显式放行例外
                ScriptSkillSelfTest s2 = new ScriptSkillSelfTest();
                s2.skillName = "script_execution";
                s2.params = new HashMap<>();
                s2.params.put("allowedScriptDir", tempDir.toString());
                s2.params.put("envWhitelist", marker);
                s2.setModuleParams();
                s2.init();
                TLMsg r13d = call(s2, "script_path", "env.py");
                check("13d envWhitelist 显式放行的变量保留",
                        isOk(r13d) && out(r13d).contains("MARKER=")
                                && !out(r13d).contains("MARKER=MISSING"), out(r13d));
            }
            check("13c Python 解释器识别大小写不敏感（含完整路径）",
                    TLSubprocessEnv.isPythonCommand("Python3")
                            && TLSubprocessEnv.isPythonCommand("C:\\Python313\\python.exe")
                            && TLSubprocessEnv.isPythonCommand("python3.13")
                            && !TLSubprocessEnv.isPythonCommand("node"), "");
            // 2026-12-31 审计 N1/M8：Windows py 启动器也按 Python 处理；白名单移除 LD_LIBRARY_PATH、补齐常用变量
            check("13e py/py.exe/pyw 启动器识别为 Python",
                    TLSubprocessEnv.isPythonCommand("py")
                            && TLSubprocessEnv.isPythonCommand("py.exe")
                            && TLSubprocessEnv.isPythonCommand("C:\\Windows\\pyw.exe")
                            && TLSubprocessEnv.isPythonCommand("\"C:\\Windows\\py.exe\""), "");
            java.lang.ProcessBuilder pb13 = new java.lang.ProcessBuilder("cmd");
            pb13.environment().put("LD_LIBRARY_PATH", "/evil/libs");
            pb13.environment().put("DYLD_LIBRARY_PATH", "/evil/libs");
            pb13.environment().put("APPDATA", "C:\\Users\\x\\AppData\\Roaming");
            pb13.environment().put("JAVA_HOME", "C:\\jdk17");
            pb13.environment().put("OPENAI_API_KEY", "sk-secret");
            TLSubprocessEnv.applyWhitelist(pb13, null);
            check("13f 环境白名单移除 LD_LIBRARY_PATH/DYLD_LIBRARY_PATH、保留 APPDATA/JAVA_HOME、清 API Key",
                    !pb13.environment().containsKey("LD_LIBRARY_PATH")
                            && !pb13.environment().containsKey("DYLD_LIBRARY_PATH")
                            && pb13.environment().containsKey("APPDATA")
                            && pb13.environment().containsKey("JAVA_HOME")
                            && !pb13.environment().containsKey("OPENAI_API_KEY"), "");
        } catch (Throwable e) {
            check("13 run_script 环境隔离", false, e.toString());
        }

        System.out.println("\n== " + passed + " passed, " + failed + " failed ==");
        deleteRecursively(tempDir);
        System.exit(failed == 0 ? 0 : 1);
    }
}
