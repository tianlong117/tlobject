package cn.tianlong.tlobject.servletutils.utils;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.servletutils.TLRequestContext;
import org.apache.commons.fileupload.FileItem;
import org.apache.commons.fileupload.disk.DiskFileItem;

import javax.servlet.ReadListener;
import javax.servlet.ServletContext;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * uploadfile 分析修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：Content-Type 魔数/扩展名校验、filepath uploadRoot、回滚失败保留备份、
 * parseRequest 请求结束清理与解析期文件数上限、newFileName/文件名净化、危险扩展名显式开关。
 */
public class UploadFileSecurityAudit1216SelfTest {
    static int pass = 0, fail = 0;

    static class TrackItem extends DiskFileItem {
        TrackItem(String field, String type, boolean form, String name, byte[] data) {
            super(field, type, form, name, 1024, null);
            try {
                if (data != null) {
                    getOutputStream().write(data);
                    getOutputStream().close();
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    static class TestUpload extends uploadFile {
        HttpServletRequest request;

        TestUpload(String name, HttpServletRequest req) {
            super(name);
            this.request = req;
            ifLog = false;
        }

        @Override
        protected HttpServletRequest getRequest() {
            return request;
        }
    }

    static Object defaultValue(Class<?> t) {
        if (!t.isPrimitive()) return null;
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        if (t == char.class) return (char) 0;
        if (t == float.class) return 0f;
        if (t == double.class) return 0d;
        return null;
    }

    static HttpServletRequest simpleRequest() {
        ServletContext ctx = (ServletContext) Proxy.newProxyInstance(
                UploadFileSecurityAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{ServletContext.class},
                (p, m, a) -> defaultValue(m.getReturnType()));
        return (HttpServletRequest) Proxy.newProxyInstance(
                UploadFileSecurityAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("getServletContext".equals(m.getName())) return ctx;
                    if ("getSession".equals(m.getName())) return null;
                    return defaultValue(m.getReturnType());
                });
    }

    static class BodyInputStream extends ServletInputStream {
        private final ByteArrayInputStream in;

        BodyInputStream(byte[] body) {
            this.in = new ByteArrayInputStream(body);
        }

        @Override public int read() { return in.read(); }
        @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
        @Override public boolean isFinished() { return in.available() == 0; }
        @Override public boolean isReady() { return true; }
        @Override public void setReadListener(ReadListener l) { }
    }

    static HttpServletRequest multipartRequest(final byte[] body, final String boundary) {
        ServletContext ctx = (ServletContext) Proxy.newProxyInstance(
                UploadFileSecurityAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{ServletContext.class},
                (p, m, a) -> defaultValue(m.getReturnType()));
        return (HttpServletRequest) Proxy.newProxyInstance(
                UploadFileSecurityAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    switch (m.getName()) {
                        case "getServletContext": return ctx;
                        case "getContentType": return "multipart/form-data; boundary=" + boundary;
                        case "getContentLength": return body.length;
                        case "getContentLengthLong": return (long) body.length;
                        case "getMethod": return "POST";
                        case "getCharacterEncoding": return "UTF-8";
                        case "getInputStream": return new BodyInputStream(body);
                        case "getSession": return null;
                        default: return defaultValue(m.getReturnType());
                    }
                });
    }

    static byte[] multipartBody(String boundary, String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            sb.append("--").append(boundary).append("\r\n").append(part).append("\r\n");
        }
        sb.append("--").append(boundary).append("--\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String filePart(String field, String fileName, String contentType, String content) {
        return "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n" + content;
    }

    static String fieldPart(String field, String value) {
        return "Content-Disposition: form-data; name=\"" + field + "\"\r\n\r\n" + value;
    }

    static TLMsg save(TestUpload up, TLMsg msg) throws Exception {
        Method m = uploadFile.class.getDeclaredMethod("saveFile", Object.class, TLMsg.class);
        m.setAccessible(true);
        return (TLMsg) m.invoke(up, null, msg);
    }

    static TLMsg parse(TestUpload up, TLMsg msg) throws Exception {
        Method m = uploadFile.class.getDeclaredMethod("parseRequest", Object.class, TLMsg.class);
        m.setAccessible(true);
        return (TLMsg) m.invoke(up, null, msg);
    }

    static List<TrackItem> items(Object... args) {
        List<TrackItem> list = new ArrayList<>();
        for (int i = 0; i + 3 < args.length; i += 4) {
            list.add(new TrackItem((String) args[i], (String) args[i + 2], false,
                    (String) args[i + 1], String.valueOf(args[i + 3]).getBytes(StandardCharsets.UTF_8)));
        }
        return list;
    }

    public static void main(String[] args) throws Exception {
        testContentValidation();
        testUploadRoot();
        testRollbackRetainsBackup();
        testParseCleanupAndLimits();
        testFileNameSanitize();
        testDangerousOptIn();
        System.out.println("[UploadFileSecurityAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testContentValidation() throws Exception {
        File root = Files.createTempDirectory("uploadSecContent").toFile();
        try {
            HttpServletRequest req = simpleRequest();
            TestUpload up = new TestUpload("uploadSecContent", req);

            // 1) Content-Type 声明 image/jpeg，但内容是脚本 -> 魔数校验拒绝
            List<TrackItem> spoof = items("file", "fake.jpg", "image/jpeg", "<script>alert(1)</script>");
            TLMsg r1 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, spoof)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILETYPES, "image/jpeg"));
            check("1 伪造 image/jpeg 内容被魔数校验拒绝",
                    r1.parseBoolean(UPLOADFILE_R_ERROR, false) && !new File(root, "fake.jpg").exists()
                            && r1.getStringParam(UPLOADFILE_R_ERRORMESSAGE, "").contains("不一致"));

            // 2) 合法 JPEG 魔数可通过
            byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0x10};
            List<TrackItem> valid = new ArrayList<>();
            valid.add(new TrackItem("file", "image/jpeg", false, "ok.jpg", jpeg));
            TLMsg r2 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, valid)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILETYPES, "IMAGE/JPEG")
                    .setParam(UPLOADFILE_P_NOCHANGENAME, false));
            check("2 合法 JPEG 魔数 + 大小写不敏感 MIME 白名单可通过",
                    !r2.parseBoolean(UPLOADFILE_R_ERROR, false) && new File(root, "ok.jpg").isFile());

            // 3) 扩展名与允许类型不一致：image/jpeg 白名单但 .txt
            List<TrackItem> wrongExt = new ArrayList<>();
            wrongExt.add(new TrackItem("file", "image/jpeg", false, "ok.txt", jpeg));
            TLMsg r3 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, wrongExt)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILETYPES, "image/jpeg"));
            check("3 白名单配置下扩展名不一致被拒绝",
                    r3.parseBoolean(UPLOADFILE_R_ERROR, false) && !new File(root, "ok.txt").exists()
                            && r3.getStringParam(UPLOADFILE_R_ERRORMESSAGE, "").contains("扩展名"));

            // 4) 未配置 fileTypes 不强制 MIME/魔数（旧行为保持）
            List<TrackItem> unrestricted = items("file", "plain.jpg", "image/jpeg", "not jpeg");
            TLMsg r4 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, unrestricted)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            check("4 未配置 fileTypes 时不做魔数限制", !r4.parseBoolean(UPLOADFILE_R_ERROR, false));
        } finally {
            deleteRec(root);
        }
    }

    static void testUploadRoot() throws Exception {
        File root = Files.createTempDirectory("uploadSecRoot").toFile();
        File outside = Files.createTempDirectory("uploadSecOutside").toFile();
        try {
            TestUpload up = new TestUpload("uploadSecRoot", simpleRequest());
            up.uploadRoot = root.getAbsolutePath();

            List<TrackItem> inside = items("file", "a.txt", "text/plain", "A");
            TLMsg r1 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, inside)
                    .setParam(UPLOADFILE_P_FILEPATH, "sub")
                    .setParam(UPLOADFILE_P_NOCHANGENAME, false));
            check("5 uploadRoot 内相对 filepath 正常保存",
                    !r1.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && new File(new File(root, "sub"), "a.txt").isFile());

            List<TrackItem> outsideItem = items("file", "evil.txt", "text/plain", "E");
            TLMsg r2 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, outsideItem)
                    .setParam(UPLOADFILE_P_FILEPATH, outside.getAbsolutePath()));
            check("6 uploadRoot 外绝对路径被拒绝",
                    r2.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && !new File(outside, "evil.txt").exists());

            List<TrackItem> escapeItem = items("file", "escape.txt", "text/plain", "E");
            TLMsg r3 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, escapeItem)
                    .setParam(UPLOADFILE_P_FILEPATH, "../upload_escape_target"));
            check("7 uploadRoot 内 ../ 逃逸被拒绝",
                    r3.parseBoolean(UPLOADFILE_R_ERROR, false));
        } finally {
            deleteRec(root);
            deleteRec(outside);
        }
    }

    static void testRollbackRetainsBackup() throws Exception {
        File dir = Files.createTempDirectory("uploadSecRollback").toFile();
        try {
            TestUpload up = new TestUpload("uploadSecRollback", simpleRequest());
            // 目标是非空目录，模拟恢复 move/copy 失败
            File targetDir = new File(dir, "lockedTarget");
            File child = new File(targetDir, "child");
            targetDir.mkdirs();
            Files.write(child.toPath(), "x".getBytes(StandardCharsets.UTF_8));
            File backup = new File(dir, "old.bak");
            Files.write(backup.toPath(), "OLD".getBytes(StandardCharsets.UTF_8));
            List<File[]> backups = new ArrayList<>();
            backups.add(new File[]{targetDir, backup});
            List<String> retained = up.rollbackFiles(new ArrayList<>(), backups);
            check("8 回滚恢复失败时保留备份且返回备份路径",
                    retained.size() == 1 && backup.exists()
                            && retained.get(0).equals(backup.getAbsolutePath())
                            && "OLD".equals(new String(Files.readAllBytes(backup.toPath()), StandardCharsets.UTF_8)));
        } finally {
            deleteRec(dir);
        }
    }

    static void testParseCleanupAndLimits() throws Exception {
        String boundary = "----B4UploadBoundary";
        byte[] oneFile = multipartBody(boundary, filePart("file", "a.txt", "text/plain", "hello"));
        TestUpload up = new TestUpload("uploadSecParse", multipartRequest(oneFile, boundary));

        // parseRequest 成功后临时目录存在；请求上下文结束自动清理
        String tempDirPath;
        TLRequestContext.bind(multipartRequest(oneFile, boundary), null, new HashMap<>());
        try {
            TLMsg r = parse(up, up.createMsg());
            tempDirPath = r.getStringParam("_uploadTempDir", null);
            check("9 parseRequest 成功并登记临时目录",
                    !r.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && tempDirPath != null && new File(tempDirPath).exists());
        } finally {
            TLRequestContext.clear();
        }
        check("10 请求上下文结束临时目录自动清理（只调 parseRequest 不泄漏）",
                tempDirPath != null && !new File(tempDirPath).exists());

        // parseRequest 阶段即按 fileCountMax 拦截（不先读完整个请求）
        byte[] threeFiles = multipartBody(boundary,
                filePart("file", "a.txt", "text/plain", "a"),
                filePart("file", "b.txt", "text/plain", "b"),
                filePart("file", "c.txt", "text/plain", "c"));
        TestUpload upLimit = new TestUpload("uploadSecParseLimit", multipartRequest(threeFiles, boundary));
        TLRequestContext.bind(multipartRequest(threeFiles, boundary), null, new HashMap<>());
        try {
            TLMsg r = parse(upLimit, upLimit.createMsg().setParam(UPLOADFILE_P_FILECOUNTMAX, 2));
            check("11 parseRequest 阶段超文件数上限直接拒绝",
                    r.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && r.containsParam(UPLOADFILE_P_FILECOUNTMAX)
                            && r.getStringParam(UPLOADFILE_R_ERRORMESSAGE, "").contains("文件数量"));
        } finally {
            TLRequestContext.clear();
        }

        // 表单字段保持配置顺序 + 解析异常带 errorMessage
        byte[] formFields = multipartBody(boundary, fieldPart("z", "1"), fieldPart("a", "2"));
        TestUpload upForm = new TestUpload("uploadSecForm", multipartRequest(formFields, boundary));
        TLRequestContext.bind(multipartRequest(formFields, boundary), null, new HashMap<>());
        try {
            TLMsg r = parse(upForm, upForm.createMsg());
            Object params = r.getParam(UPLOADFILE_R_UPLOADPARAMS);
            List<String> keys = new ArrayList<>();
            if (params instanceof Map) {
                for (Object k : ((Map<?, ?>) params).keySet())
                    keys.add(String.valueOf(k));
            }
            check("12 表单字段 params 保持解析顺序",
                    params instanceof LinkedHashMap && keys.equals(Arrays.asList("z", "a")));
        } finally {
            TLRequestContext.clear();
        }

        byte[] badBody = "not multipart".getBytes(StandardCharsets.UTF_8);
        TestUpload upBad = new TestUpload("uploadSecBad", multipartRequest(badBody, ""));
        TLRequestContext.bind(multipartRequest(badBody, ""), null, new HashMap<>());
        try {
            TLMsg r = parse(upBad, upBad.createMsg());
            check("13 multipart 解析异常返回 errorMessage",
                    r.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && r.getStringParam(UPLOADFILE_R_ERRORMESSAGE, "").length() > 0);
        } finally {
            TLRequestContext.clear();
        }
    }

    static void testFileNameSanitize() throws Exception {
        File root = Files.createTempDirectory("uploadSecName").toFile();
        try {
            TestUpload up = new TestUpload("uploadSecName", simpleRequest());

            // newFileName 走净化：Windows 保留名
            List<TrackItem> reserved2 = new ArrayList<>();
            reserved2.add(new TrackItem("file", "CON", false, "orig.txt", "A".getBytes(StandardCharsets.UTF_8)));
            TLMsg r2 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, reserved2)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_NEWFILENAME, "CON"));
            String savedName = null;
            Map<?, ?> sf = r2.getMapParam(UPLOADFILE_R_SAVEFILES, null);
            if (sf != null) savedName = new File(String.valueOf(sf.values().iterator().next())).getName();
            check("14 newFileName 保留设备名被净化（不生成 CON）",
                    !r2.parseBoolean(UPLOADFILE_R_ERROR, false) && savedName != null
                            && !savedName.equalsIgnoreCase("CON.txt") && savedName.startsWith("_CON"));

            // 原文件名含冒号不丢前缀；List 非 ArrayList 也按位置命名
            List<TrackItem> colonItems = new ArrayList<>();
            colonItems.add(new TrackItem("file", "text/plain", false,
                    "foo.bar:orig.txt", "A".getBytes(StandardCharsets.UTF_8)));
            TLMsg r3 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, colonItems)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            Map<?, ?> sf3 = r3.getMapParam(UPLOADFILE_R_SAVEFILES, null);
            String name3 = sf3 == null ? null : new File(String.valueOf(sf3.values().iterator().next())).getName();
            check("15 含冒号文件名保留前缀且不丢扩展名",
                    !r3.parseBoolean(UPLOADFILE_R_ERROR, false) && name3 != null
                            && name3.startsWith("foo.bar_orig") && name3.endsWith(".txt"));

            List<TrackItem> two = new ArrayList<>();
            two.add(new TrackItem("file", "text/plain", false, "x.txt", "1".getBytes(StandardCharsets.UTF_8)));
            two.add(new TrackItem("file", "text/plain", false, "y.txt", "2".getBytes(StandardCharsets.UTF_8)));
            List<String> names = new ArrayList<>();
            names.add("first");
            names.add("second");
            TLMsg r4 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, two)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_NEWFILENAME, java.util.List.of("first", "CON")));
            Map<?, ?> sf4 = r4.getMapParam(UPLOADFILE_R_SAVEFILES, null);
            List<String> saved4 = new ArrayList<>();
            if (sf4 != null) for (Object v : sf4.values())
                saved4.add(new File(String.valueOf(v)).getName());
            check("16 newFileName 非 ArrayList List 正常按位置命名并净化",
                    !r4.parseBoolean(UPLOADFILE_R_ERROR, false) && saved4.size() == 2
                            && saved4.contains("first.txt") && saved4.contains("_CON.txt"));

            List<TrackItem> nulNew = new ArrayList<>();
            nulNew.add(new TrackItem("file", "text/plain", false, "n.txt", "A".getBytes(StandardCharsets.UTF_8)));
            TLMsg r5 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, nulNew)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_NEWFILENAME, "bad\u0000name"));
            check("17 newFileName 含 NUL 被拒绝",
                    r5.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && r5.getStringParam(UPLOADFILE_R_ERRORMESSAGE, "").contains("invalid"));

            // 临时写入失败/保存路径下文件名带尾部点也安全
            List<TrackItem> itemsNull = new ArrayList<>();
            itemsNull.add(null);
            itemsNull.add(new TrackItem("file", "text/plain", false, "ok.txt", "A".getBytes(StandardCharsets.UTF_8)));
            TLMsg r6 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, itemsNull)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            check("18 items 含 null 跳过不 NPE", !r6.parseBoolean(UPLOADFILE_R_ERROR, false));
        } finally {
            deleteRec(root);
        }
    }

    static void testDangerousOptIn() throws Exception {
        File root = Files.createTempDirectory("uploadSecDanger").toFile();
        try {
            TestUpload up = new TestUpload("uploadSecDanger", simpleRequest());
            List<TrackItem> html = items("file", "x.html", "text/html", "<h1>x</h1>");
            TLMsg r1 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, html)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILETYPES, "text/html"));
            check("19 默认危险扩展名强制拒绝（白名单不能放行）",
                    r1.parseBoolean(UPLOADFILE_R_ERROR, false)
                            && "forbidden".equals(r1.getStringParam(UPLOADFILE_R_FILETYPE, "")));

            List<TrackItem> html2 = items("file", "x.html", "text/html", "<h1>x</h1>");
            TLMsg r2 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, html2)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILETYPES, "text/html")
                    .setParam(UPLOADFILE_P_ALLOWDANGEROUS, true)
                    .setParam(UPLOADFILE_P_NOCHANGENAME, false));
            check("20 显式 allowDangerousExtensions=true 才放行危险扩展名",
                    !r2.parseBoolean(UPLOADFILE_R_ERROR, false) && new File(root, "x.html").isFile());
        } finally {
            deleteRec(root);
        }
    }

    static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        f.delete();
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
