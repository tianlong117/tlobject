package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 路径守卫符号链接逃逸自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P0-3）：evaluate/resolveInput 只做词法 normalize，
 * workspace 内指向外部（~/.ssh/id_rsa、其他用户 workspace）的 symlink 被判为可信，
 * 绕过 path_access 审批与跨用户硬拒绝。修复要求所有越界判定用 toRealPath
 * （目标不存在时按最近存在祖先解析）。
 *
 * <p>失败以退出码 1 结束；无法创建链接的平台跳过相关断言。
 */
public class TLUserWorkspaceSymlinkGuardSelfTest {
    static int pass = 0, fail = 0, skip = 0;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-ws-symlink-test");
        String oldRoot = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        Path wsRoot = base.resolve("workspace");
        try {
            System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, wsRoot.toString());
            Files.createDirectories(wsRoot.resolve("alice"));
            Files.createDirectories(wsRoot.resolve("bob"));
            Path outside = Files.createDirectories(base.resolve("outside"));
            write(outside.resolve("secret.txt"), "TOP-SECRET");
            write(wsRoot.resolve("bob/secret.txt"), "BOB-SECRET");
            write(wsRoot.resolve("alice/normal.txt"), "normal");

            TLMsg msg = new TLMsg().setSystemParam("userId", "alice");

            // 1) 文件 symlink → 外部
            Path fileLink = wsRoot.resolve("alice/link.txt");
            if (symlink(fileLink, outside.resolve("secret.txt"))) {
                check("realPath 解析文件 symlink 到真实目标",
                        TLUserWorkspace.realPath(fileLink).equals(outside.toRealPath().resolve("secret.txt")));
                check("外部文件 symlink 走审批（不再 ALLOW）",
                        evaluate(msg, "link.txt") == TLUserWorkspace.Decision.Kind.NEED_APPROVAL);
            } else {
                skipped("文件 symlink（无权限创建）");
            }

            // 2) 不存在的文件 + 目录 symlink → 外部目录
            Path dirLink = wsRoot.resolve("alice/linkdir");
            if (dirLink(dirLink, outside)) {
                check("不存在的目标按最近存在祖先解析到外部",
                        TLUserWorkspace.realPath(dirLink.resolve("new.txt"))
                                .equals(outside.toRealPath().resolve("new.txt")));
                check("目录 symlink 下的新文件走审批",
                        evaluate(msg, "linkdir/new.txt") == TLUserWorkspace.Decision.Kind.NEED_APPROVAL);
            } else {
                skipped("目录 symlink/junction（无权限创建）");
            }

            // 3) 指向其他用户 workspace 的 symlink：必须硬拒绝（跨用户）
            Path crossLink = wsRoot.resolve("alice/steal.txt");
            if (symlink(crossLink, wsRoot.resolve("bob/secret.txt"))) {
                check("跨用户 symlink 硬拒绝",
                        evaluate(msg, "steal.txt") == TLUserWorkspace.Decision.Kind.DENY);
            } else {
                skipped("跨用户 symlink（无权限创建）");
            }

            // 4) 正常文件仍然放行
            check("正常 workspace 文件仍 ALLOW",
                    evaluate(msg, "normal.txt") == TLUserWorkspace.Decision.Kind.ALLOW);

            // 5) 绝对路径的正常文件仍放行
            Map<String, Object> absArgs = new LinkedHashMap<>();
            absArgs.put("path", wsRoot.resolve("alice/normal.txt").toString());
            check("正常绝对路径仍 ALLOW",
                    TLUserWorkspace.evaluate("file_operation", absArgs, msg).kind
                            == TLUserWorkspace.Decision.Kind.ALLOW);
        } finally {
            if (oldRoot == null) System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            else System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, oldRoot);
            deleteRecursively(base);
        }
        System.out.println("[TLUserWorkspaceSymlinkGuardSelfTest] pass=" + pass
                + " fail=" + fail + " skip=" + skip);
        if (fail > 0) System.exit(1);
    }

    static TLUserWorkspace.Decision.Kind evaluate(TLMsg msg, String path) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", path);
        TLUserWorkspace.Decision d = TLUserWorkspace.evaluate("file_operation", args, msg);
        System.out.println("  path=" + path + " -> " + d.kind
                + (d.error.isEmpty() ? "" : " (" + d.error + ")"));
        return d.kind;
    }

    /** 先试 JDK symlink；无权限时退回目录 junction（Windows 不需要管理员）。 */
    static boolean symlink(Path link, Path target) {
        try {
            Files.deleteIfExists(link);
            Files.createSymbolicLink(link, target.toAbsolutePath());
            return Files.isSymbolicLink(link) || Files.exists(link);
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

    static boolean dirLink(Path link, Path targetDir) {
        if (symlink(link, targetDir)) return Files.isDirectory(link);
        try {
            Files.deleteIfExists(link);
            Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(),
                    targetDir.toAbsolutePath().toString()).redirectErrorStream(true).start();
            p.waitFor();
            return Files.isDirectory(link);
        } catch (Exception ignored) {
            return false;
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
