package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * file_operation 符号链接逃逸自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-3）：
 * ① 非 workspaceMode 的 allowedRootPath 只做词法 startsWith，根内 symlink 指向外部可读；
 * ② workspaceMode 的 search 走 Files.walk，无 path 参数、执行器守卫看不到，
 *    根内 symlink 文件会被 readAllLines 读出内容。
 *
 * <p>失败以退出码 1 结束；无权限创建链接时跳过相关断言。
 */
public class TLFileOperationSymlinkSelfTest implements cn.tianlong.tlobject.aiagent.TLAiAgentParamString {
    static int pass = 0, fail = 0, skip = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-fileop-symlink");
        String oldRoot = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        Path wsRoot = base.resolve("workspace");
        try {
            System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, wsRoot.toString());
            Path alice = Files.createDirectories(wsRoot.resolve("alice"));
            Path outside = Files.createDirectories(base.resolve("outside"));
            write(outside.resolve("secret.txt"), "TOP_SECRET_TOKEN");
            write(alice.resolve("normal.txt"), "hello world");
            Path link = alice.resolve("secret-link.txt");
            if (!symlink(link, outside.resolve("secret.txt"))) {
                skipped("symlink（无权限创建）");
                return;
            }

            // ① 非 workspaceMode：allowedRootPath 内的 symlink 指向根外必须拒绝
            TLFileOperationSkill legacy = new TLFileOperationSkill("legacyFileOp");
            setField(legacy, "workspaceMode", false);
            setField(legacy, "allowedRootPath", wsRoot.toString());
            TLMsg legacyRead = legacy.execute(null, msg("alice", "read",
                    "alice/secret-link.txt", null));
            check("allowedRootPath 内 symlink 指向根外：read 拒绝",
                    !legacyRead.parseBoolean("result", false)
                            && String.valueOf(legacyRead.getParam(AI_P_SKILLOUTPUT)).contains("outside allowed root"));

            // ② workspaceMode：search 不得读取根外 symlink 文件内容
            TLFileOperationSkill wsm = new TLFileOperationSkill("wsFileOp");
            setField(wsm, "workspaceMode", true);
            TLMsg secretSearch = wsm.execute(null, msg("alice", "search", "",
                    "TOP_SECRET_TOKEN"));
            String secretOut = String.valueOf(secretSearch.getParam(AI_P_SKILLOUTPUT));
            check("workspace search 不读根外 symlink 文件",
                    !secretOut.contains("secret-link.txt")
                            && secretOut.contains("无命中"));

            TLMsg normalSearch = wsm.execute(null, msg("alice", "search", "",
                    "hello world"));
            String normalOut = String.valueOf(normalSearch.getParam(AI_P_SKILLOUTPUT));
            check("workspace search 正常文件仍可检索",
                    normalSearch.parseBoolean("result", false)
                            && normalOut.contains("normal.txt"));
        } finally {
            if (oldRoot == null) System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            else System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, oldRoot);
            deleteRecursively(base);
        }
        System.out.println("[TLFileOperationSymlinkSelfTest] pass=" + pass
                + " fail=" + fail + " skip=" + skip);
        if (fail > 0) System.exit(1);
    }

    static TLMsg msg(String user, String operation, String path, String pattern) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("operation", operation);
        if (path != null && !path.isEmpty()) input.put("path", path);
        if (pattern != null && !pattern.isEmpty()) input.put("pattern", pattern);
        return new TLMsg().setSystemParam("userId", user).setParam(AI_P_SKILLINPUT, input);
    }

    static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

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

    static void write(Path p, String text) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
    }

    static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    static void skipped(String name) {
        skip++;
        System.out.println("[SKIP] " + name);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
