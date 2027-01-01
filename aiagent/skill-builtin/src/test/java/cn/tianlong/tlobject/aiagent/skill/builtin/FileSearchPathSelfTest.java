package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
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
 * file_operation search/glob 支持 path 根目录自测（runnable main，无 JUnit）。
 *
 * <p>背景：旧实现 search/glob 恒从 allowedRoot（workspaceMode 时为用户 workspace）扫描、
 * 忽略 path 参数。审计/多目录任务里模型传入绝对路径却拿到 workspace 根的不相关结果，
 * 只能逐层 list 找文件，迭代步数被耗尽。本测守：</p>
 * <ul>
 *   <li>给了 path → 以 path 为扫描根（绝对路径/workspace 相对路径均可），输出绝对路径；</li>
 *   <li>不给 path → 保持旧行为（从 workspace 根扫描，输出相对路径）；</li>
 *   <li>path 不存在 / 不是目录 → 明确报错；</li>
 *   <li>仍遵守默认排除目录（node_modules 等）与“不越出扫描根”的 symlink 守卫。</li>
 * </ul>
 */
public class FileSearchPathSelfTest extends TLFileOperationSkill {

    private static int passed = 0, failed = 0;

    public FileSearchPathSelfTest() { super(); }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

    static void check(String name, boolean cond, String extra) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name + " | " + extra); }
    }

    static TLMsg call(FileSearchPathSelfTest s, Object... kv) {
        Map<String, Object> input = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) input.put((String) kv[i], kv[i + 1]);
        TLMsg m = new TLMsg();
        m.setParam(AI_P_SKILLINPUT, input);
        m.setSystemParam(AI_P_USERID, "alice");
        m.setSystemParam(AI_P_SESSIONID, "s1");
        return s.execute(null, m);
    }

    static String out(TLMsg r) { return r.getStringParam(AI_P_SKILLOUTPUT, ""); }

    static boolean isOk(TLMsg r) { return r.parseBoolean(RESULT, false); }

    private static void write(Path p, String text) throws Exception {
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.write(p, text.getBytes(StandardCharsets.UTF_8));
    }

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
        String oldProp = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        Path wsBase = Files.createTempDirectory("searchpath-ws");
        Path ext = Files.createTempDirectory("searchpath-ext");
        try {
            System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, wsBase.toString());
            Path wsUser = wsBase.resolve("alice");
            write(wsUser.resolve("sub/X.java"), "class X { /* WS_MARK */ }\n");
            write(wsUser.resolve("ws_only.txt"), "WS_MARK ws only\n");
            // 外部审计目标（workspace 外）：含子目录、默认排除目录 node_modules
            Path extA = ext.resolve("src/main/A.java");
            Path extB = ext.resolve("src/main/B.java");
            write(extA, "class A { // TODO_MARK\n}\n");
            write(extB, "class B {}\n");
            write(ext.resolve("node_modules/x/C.java"), "class C { // TODO_MARK }\n");
            write(ext.resolve("README.md"), "TODO_MARK doc\n");

            FileSearchPathSelfTest s = new FileSearchPathSelfTest();
            s.skillName = "file_operation";
            s.params = new HashMap<>();
            s.params.put("workspaceMode", "true");
            s.setModuleParams();

            // 期望路径用真实路径（技能内部经 TLUserWorkspace.realPath 规范化；Windows 上短名 ADMINI~1 会展开为 Administrator）
            String aAbs = extA.toRealPath().toString().replace('\\', '/');
            String bAbs = extB.toRealPath().toString().replace('\\', '/');
            String wsXAbs = wsUser.resolve("sub/X.java").toRealPath().toString().replace('\\', '/');

            // 1) glob + 绝对 path：扫的是指定目录，输出绝对路径；默认排除 node_modules
            TLMsg r = call(s, "operation", "glob", "path", ext.toString(), "pattern", "**/*.java");
            String o = out(r);
            check("1a glob+abs path 成功", isOk(r), o);
            check("1b glob 命中外部目录文件且输出绝对路径", o.contains(aAbs) && o.contains(bAbs), o);
            check("1c glob 不受 workspace 内容干扰", !o.contains("X.java"), o);
            check("1d glob 仍排除 node_modules", !o.contains("C.java") && !o.contains("node_modules"), o);

            // 2) search + 绝对 path：只搜指定目录，命中行带绝对路径
            r = call(s, "operation", "search", "path", ext.toString(), "pattern", "TODO_MARK");
            o = out(r);
            check("2a search+abs path 成功", isOk(r), o);
            check("2b search 命中外部目录（绝对路径:行号）", o.contains(aAbs + ":1:") || o.contains(aAbs + ":1"), o);
            check("2c search 不扫 workspace 文件", !o.contains("ws_only.txt"), o);
            check("2d search 排除 node_modules", !o.contains("node_modules"), o);

            // 3) path 为 workspace 相对路径：解析到 workspace/{uid}/{path}，输出绝对路径
            r = call(s, "operation", "glob", "path", "sub", "pattern", "**/*.java");
            o = out(r);
            check("3a glob 相对 path 成功", isOk(r), o);
            check("3b glob 相对 path 命中 workspace 子目录且绝对路径", o.contains(wsXAbs), o);

            // 4) 不给 path：保持旧行为（根 = workspace/{uid}，输出相对路径）
            r = call(s, "operation", "glob", "pattern", "**/*.java");
            o = out(r);
            check("4a glob 无 path 仍从 workspace 根扫", isOk(r) && o.contains("sub/X.java"), o);
            check("4b glob 无 path 输出相对路径且不含外部文件",
                    !o.contains(aAbs) && !o.contains("A.java"), o);
            r = call(s, "operation", "search", "pattern", "WS_MARK");
            o = out(r);
            check("4c search 无 path 仍扫 workspace", isOk(r) && o.contains("ws_only.txt"), o);
            check("4d search 无 path 不扫外部目录", !o.contains("A.java"), o);

            // 5) path 不存在 / 不是目录：明确报错
            r = call(s, "operation", "glob", "path", ext.resolve("no_such_dir").toString(), "pattern", "**/*.java");
            check("5a path 不存在报错", !isOk(r) && out(r).contains("Path not found"), out(r));
            r = call(s, "operation", "search", "path", ext.resolve("README.md").toString(), "pattern", "TODO_MARK");
            check("5b path 是文件报错", !isOk(r) && out(r).contains("not a directory"), out(r));

            // 6) schema 描述同步：search/glob 的 path 为可选扫描根
            Object pDesc = s.parameterSchema == null ? null : s.parameterSchema.get("path");
            String pd = pDesc instanceof Map ? String.valueOf(((Map<?, ?>) pDesc).get("description")) : "";
            check("6a path 描述提到 search/glob 可选扫描根", pd.contains("search/glob"), pd);

            // 7) workspaceMode=false + 相对 path（allowedRoot 内子目录）也能指定根；越界仍拒绝
            String oldProp2 = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            try {
                FileSearchPathSelfTest s2 = new FileSearchPathSelfTest();
                s2.skillName = "file_operation";
                s2.params = new HashMap<>();
                s2.params.put("allowedRootPath", ext.toString());
                s2.setModuleParams();
                TLMsg r2 = s2.execute(null, skillMsg("glob", "src", "**/*.java"));
                check("7a 非 workspaceMode 相对 path 取子目录为根",
                        r2.parseBoolean(RESULT, false)
                                && out(r2).contains(ext.resolve("src/main/A.java")
                                    .toRealPath().toString().replace('\\', '/')),
                        out(r2));
                TLMsg r3 = s2.execute(null, skillMsg("glob", "../outside", "**/*.java"));
                check("7b 非 workspaceMode path 越界仍拒绝",
                        !r3.parseBoolean(RESULT, true)
                                && out(r3).contains("outside allowed root"), out(r3));
            } finally {
                if (oldProp2 != null) System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, oldProp2);
            }

            // 8) maxRangeOutputChars 可配：默认 20000 截断；配 40000 一次可读满 500 行
            StringBuilder bigSb = new StringBuilder();
            String pad = "x".repeat(70);
            for (int i = 1; i <= 700; i++) bigSb.append(i).append(' ').append(pad).append('\n');
            write(wsUser.resolve("big_lines.txt"), bigSb.toString());
            TLMsg rb1 = call(s, "operation", "read", "path", "big_lines.txt", "limit", 500);
            String ob1 = out(rb1);
            check("8a 默认 20000 预算：区间读输出被截断并给续读 offset",
                    isOk(rb1) && ob1.length() <= 20200 && ob1.contains("继续读用 offset=")
                            && !ob1.contains("第 1-500 行"), "len=" + ob1.length());
            FileSearchPathSelfTest s40 = new FileSearchPathSelfTest();
            s40.skillName = "file_operation";
            s40.params = new HashMap<>();
            s40.params.put("workspaceMode", "true");
            s40.params.put("maxRangeOutputChars", "60000");
            s40.setModuleParams();
            TLMsg rb2 = call(s40, "operation", "read", "path", "big_lines.txt", "limit", 500);
            String ob2 = out(rb2);
            check("8b maxRangeOutputChars=60000：一次读满 500 行",
                    isOk(rb2) && ob2.contains("第 1-500 行，共 700 行") && ob2.length() > 30000,
                    "len=" + ob2.length());
        } finally {
            if (oldProp != null) System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, oldProp);
            else System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            deleteRecursively(wsBase);
            deleteRecursively(ext);
        }

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static TLMsg skillMsg(String op, String path, String pattern) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("operation", op);
        input.put("path", path);
        input.put("pattern", pattern);
        TLMsg m = new TLMsg();
        m.setParam(AI_P_SKILLINPUT, input);
        m.setSystemParam(AI_P_USERID, "alice");
        m.setSystemParam(AI_P_SESSIONID, "s1");
        return m;
    }
}
