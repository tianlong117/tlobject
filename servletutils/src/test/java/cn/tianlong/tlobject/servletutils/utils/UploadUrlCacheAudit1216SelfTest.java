package cn.tianlong.tlobject.servletutils.utils;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.cache.TLBaseCache;
import cn.tianlong.tlobject.cache.TLParamString;
import org.apache.commons.fileupload.disk.DiskFileItem;
import org.apache.commons.fileupload.FileItem;

import javax.imageio.ImageIO;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.tianlong.tlobject.base.TLParamString.RESULT;
import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_VALUE;
import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_CACHENAME;
import static cn.tianlong.tlobject.servletutils.utils.TLParamString.*;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;

/**
 * kimi消息对象分析1216 核实修复自测（uploadFile + URL 缓存/图片缓存，runnable main）。
 */
public class UploadUrlCacheAudit1216SelfTest {
    static int pass = 0, fail = 0;

    static class TrackItem extends DiskFileItem {
        boolean deleted = false;
        TrackItem(String field, String type, boolean form, String name, byte[] data) {
            super(field, type, form, name, 1024, null);
            try {
                if (data != null) {
                    getOutputStream().write(data);
                    getOutputStream().close();
                }
            } catch (Exception e) { throw new RuntimeException(e); }
        }
        @Override public void delete() { deleted = true; super.delete(); }
    }

    static class TestUpload extends uploadFile {
        HttpServletRequest request;
        TestUpload(String name, HttpServletRequest req) { super(name); this.request = req; }
        @Override protected HttpServletRequest getRequest() { return request; }
    }

    static HttpServletRequest mockRequest(File tempRepo) {
        ServletContext ctx = (ServletContext) Proxy.newProxyInstance(
                UploadUrlCacheAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{ServletContext.class},
                (p, m, a) -> {
                    if ("getAttribute".equals(m.getName())) return null;
                    if ("getRealPath".equals(m.getName())) return null;
                    return defaultValue(m.getReturnType());
                });
        return (HttpServletRequest) Proxy.newProxyInstance(
                UploadUrlCacheAudit1216SelfTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (p, m, a) -> {
                    if ("getServletContext".equals(m.getName())) return ctx;
                    if ("getSession".equals(m.getName())) return null;
                    return defaultValue(m.getReturnType());
                });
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

    static TLMsg save(TestUpload up, TLMsg msg) throws Exception {
        Method m = uploadFile.class.getDeclaredMethod("saveFile", Object.class, TLMsg.class);
        m.setAccessible(true);
        return (TLMsg) m.invoke(up, null, msg);
    }

    static List<TrackItem> items(Object... fieldNameFileContentType) {
        List<TrackItem> list = new ArrayList<>();
        for (int i = 0; i + 3 < fieldNameFileContentType.length; i += 4) {
            list.add(new TrackItem((String) fieldNameFileContentType[i], (String) fieldNameFileContentType[i + 2],
                    false, (String) fieldNameFileContentType[i + 1],
                    String.valueOf(fieldNameFileContentType[i + 3]).getBytes(StandardCharsets.UTF_8)));
        }
        return list;
    }

    // 支持同字段多文件/覆盖回滚
    static class UrlTestCache extends TLUrlFileCache {
        Map<String, byte[]> content = new HashMap<>();
        int downloads = 0;
        UrlTestCache(String name) { super(name); ifLog = false; }
        void setup(String dir) {
            cachePath = dir;
            cacheTables = new ConcurrentHashMap<>();
            HashMap<String, String> c = new HashMap<>();
            c.put("exptime", "0");
            cacheTables.put("img", c);
        }
        @Override
        protected InputStream getFileFromHost(String url, Map<String, String> h, Map<String, String> c, Map<String, String> d) {
            downloads++;
            byte[] b = content.get(url);
            return b == null ? null : new ByteArrayInputStream(b);
        }
        TLMsg get(TLMsg msg) { return getCache(null, msg); }
    }

    static class ImageTestCache extends TLUrlImageCache {
        Map<String, byte[]> content = new HashMap<>();
        int downloads = 0;
        ImageTestCache(String name) { super(name); ifLog = false; }
        void setup(String dir) {
            cachePath = dir;
            cacheTables = new ConcurrentHashMap<>();
            HashMap<String, String> c = new HashMap<>();
            c.put("exptime", "0");
            cacheTables.put("img", c);
        }
        @Override
        protected InputStream getFileFromHost(String url, Map<String, String> h, Map<String, String> c, Map<String, String> d) {
            downloads++;
            byte[] b = content.get(url);
            return b == null ? null : new ByteArrayInputStream(b);
        }
        TLMsg get(TLMsg msg) { return getCache(null, msg); }
    }

    public static void main(String[] args) throws Exception {
        testUploadMultiTempRollback();
        testUrlCacheKeyAndFilename();
        testHttpStatusCaching();
        testImageCacheHitAndOutput();
        System.out.println("[UploadUrlCacheAudit1216SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testUploadMultiTempRollback() throws Exception {
        File root = Files.createTempDirectory("upload1216").toFile();
        try {
            HttpServletRequest req = mockRequest(root);
            TestUpload up = new TestUpload("uploadAudit1216", req);

            // 1) 同字段多文件：结果保留两个；临时文件全部清理
            List<TrackItem> sameField = items("files", "a.txt", "text/plain", "AAA",
                    "files", "b.txt", "text/plain", "BBB");
            TLMsg r = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, sameField)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            Map fn = r.getMapParam(UPLOADFILE_R_FILENAMES, null);
            Map sf = r.getMapParam(UPLOADFILE_R_SAVEFILES, null);
            boolean bothExist = sf != null && sf.size() == 2;
            if (bothExist) for (Object v : sf.values()) if (!new File(String.valueOf(v)).isFile()) bothExist = false;
            check("1 同字段两文件 filenames 保留 2 项", fn != null && fn.size() == 2);
            check("2 两个文件均已落盘", bothExist);
            check("3 文件 item 临时文件被清理", sameField.get(0).deleted && sameField.get(1).deleted);

            // 2) 超限拒绝时全部临时文件清理
            List<TrackItem> over = items("files", "c.txt", "text/plain", "C",
                    "files", "d.txt", "text/plain", "D");
            TLMsg r2 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, over)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_FILECOUNTMAX, 1));
            check("4 超限返回错误且临时文件清理", r2.parseBoolean(UPLOADFILE_R_ERROR, false)
                    && over.get(0).deleted && over.get(1).deleted);

            // 3) 覆盖旧文件后后续文件失败 → 旧文件恢复，新文件清理
            File existing = new File(root, "keep.txt");
            Files.write(existing.toPath(), "OLD".getBytes(StandardCharsets.UTF_8));
            List<TrackItem> rollback = items("file", "keep.txt", "text/plain", "NEW",
                    "file", "bad.exe", "application/octet-stream", "BAD");
            TLMsg r3 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, rollback)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath())
                    .setParam(UPLOADFILE_P_NOCHANGENAME, false));
            String kept = new String(Files.readAllBytes(existing.toPath()), StandardCharsets.UTF_8);
            check("5 批失败回滚恢复被覆盖旧文件", r3.parseBoolean(UPLOADFILE_R_ERROR, false)
                    && "OLD".equals(kept) && !new File(root, "bad.exe").exists());

            // 4) 同批同名自动文件名不碰撞
            List<TrackItem> sameName = items("files", "same.txt", "text/plain", "1",
                    "files", "same.txt", "text/plain", "2");
            TLMsg r4 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, sameName)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            Map fn4 = r4.getMapParam(UPLOADFILE_R_FILENAMES, null);
            List<String> names = new ArrayList<>();
            if (fn4 != null) for (Object v : fn4.values()) names.add(String.valueOf(v));
            check("6 同批同名文件生成唯一文件名", fn4 != null && fn4.size() == 2
                    && !names.get(0).equals(names.get(1)));

            // 5) html 主动内容被危险扩展名拒绝
            List<TrackItem> html = items("file", "x.html", "text/html", "<script>");
            TLMsg r5 = save(up, up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, html)
                    .setParam(UPLOADFILE_P_FILEPATH, root.getAbsolutePath()));
            check("7 html 扩展名被拒绝", r5.parseBoolean(UPLOADFILE_R_ERROR, false)
                    && "forbidden".equals(r5.getStringParam(UPLOADFILE_R_FILETYPE, "")));

            // 6) 大 fileSizeMax 用 long 不溢出
            TestUpload cfg = new TestUpload("uploadCfg1216", req);
            HashMap<String, String> p = new HashMap<>();
            p.put("fileSizeMax", "4096");
            java.lang.reflect.Field pf = cn.tianlong.tlobject.base.TLBaseModule.class.getDeclaredField("params");
            pf.setAccessible(true);
            pf.set(cfg, p);
            Method ip = uploadFile.class.getDeclaredMethod("initProperty");
            ip.setAccessible(true);
            ip.invoke(cfg);
            java.lang.reflect.Field ff = uploadFile.class.getDeclaredField("fileSizeMax");
            ff.setAccessible(true);
            long fsm = ((Number) ff.get(cfg)).longValue();
            check("8 fileSizeMax 4GB 配置不溢出为负", fsm == 4096L * 1024L * 1024L && fsm > 0);
        } finally {
            delete(root);
        }
    }

    static void testUrlCacheKeyAndFilename() throws Exception {
        File dir = Files.createTempDirectory("urlcache1216").toFile();
        try {
            UrlTestCache cache = new UrlTestCache("urlCacheAudit1216");
            cache.setup(dir.getAbsolutePath());
            cache.content.put("http://example.com:8080/a.txt", "8080".getBytes(StandardCharsets.UTF_8));
            cache.content.put("http://example.com:9090/a.txt", "9090".getBytes(StandardCharsets.UTF_8));

            TLMsg m1 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, "http://example.com:8080/a.txt"));
            String v1 = readStream(m1);
            TLMsg m2 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, "http://example.com:9090/a.txt"));
            String v2 = readStream(m2);
            check("9 同 host 不同端口缓存不互相命中", cache.downloads == 2 && "8080".equals(v1) && "9090".equals(v2));

            // 带 query 的 URL 文件名在 Windows 上也必须可写
            cache.downloads = 0;
            cache.content.put("http://example.com:8080/img.jpg?x=1&y=2", "Q".getBytes(StandardCharsets.UTF_8));
            TLMsg m3 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, "http://example.com:8080/img.jpg?x=1&y=2"));
            String v3 = readStream(m3);
            check("10 URL query 字符被合法化后可保存读取", "Q".equals(v3));
            cache.content.put("http://example.com:8080/img.jpg?x=2&y=1", "Q2".getBytes(StandardCharsets.UTF_8));
            TLMsg m4 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, "http://example.com:8080/img.jpg?x=2&y=1"));
            String v4 = readStream(m4);
            check("11 不同 query 独立缓存", "Q2".equals(v4));

            // SSRF 配置校验
            check("12 云元数据地址默认被拒", !cache.isAllowedUrl("http://169.254.169.254/latest/meta-data"));
        } finally {
            delete(dir);
        }
    }


    static class RealUrlCache extends TLUrlFileCache {
        RealUrlCache(String name) { super(name); ifLog = false; }
        void setup(String dir) {
            cachePath = dir;
            cacheTables = new ConcurrentHashMap<>();
            HashMap<String, String> c = new HashMap<>();
            c.put("exptime", "0");
            cacheTables.put("img", c);
        }
        TLMsg get(TLMsg msg) { return getCache(null, msg); }
    }

    static void testHttpStatusCaching() throws Exception {
        File dir = Files.createTempDirectory("urlhttp1216").toFile();
        java.net.ServerSocket ss = new java.net.ServerSocket(0);
        int port = ss.getLocalPort();
        final AtomicInteger hits = new AtomicInteger();
        Thread server = new Thread(() -> {
            try {
                while (!ss.isClosed()) {
                    try (java.net.Socket sock = ss.accept()) {
                        hits.incrementAndGet();
                        java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(sock.getInputStream()));
                        String first = br.readLine();
                        String line;
                        while ((line = br.readLine()) != null && !line.isEmpty()) { }
                        boolean missing = first != null && first.contains("/missing");
                        byte[] body = (missing ? "404" : "HELLO").getBytes(StandardCharsets.UTF_8);
                        String head = (missing ? "HTTP/1.1 404 Not Found" : "HTTP/1.1 200 OK")
                                + "\r\nContent-Length: " + body.length
                                + "\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\n";
                        sock.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
                        sock.getOutputStream().write(body);
                        sock.getOutputStream().flush();
                    } catch (Exception ignored) { }
                }
            } catch (Exception ignored) { }
        }, "http-audit-1216");
        server.setDaemon(true);
        server.start();
        try {
            RealUrlCache cache = new RealUrlCache("httpAudit1216");
            cache.setup(dir.getAbsolutePath());
            String badUrl = "http://127.0.0.1:" + port + "/missing";
            TLMsg r1 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, badUrl));
            Object v1 = r1 == null ? null : r1.getParam(CACHE_P_VALUE);
            check("13 HTTP 404 不缓存（返回空值）", v1 == null);

            String okUrl = "http://127.0.0.1:" + port + "/ok";
            int hitsBefore = hits.get();
            TLMsg r2 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, okUrl));
            String b2 = readStream(r2);
            TLMsg r3 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, okUrl));
            String b3 = readStream(r3);
            check("14 HTTP 200 正常缓存且二次命中不再下载",
                    "HELLO".equals(b2) && "HELLO".equals(b3) && hits.get() - hitsBefore == 1);
        } finally {
            try { ss.close(); } catch (Exception ignored) { }
            delete(dir);
        }
    }

    static void testImageCacheHitAndOutput() throws Exception {
        System.setProperty("java.awt.headless", "true");
        File dir = Files.createTempDirectory("imgcache1216").toFile();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            BufferedImage src = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
            ImageIO.write(src, "png", out);
            ImageTestCache cache = new ImageTestCache("imageCacheAudit1216");
            cache.setup(dir.getAbsolutePath());
            String url = "http://example.com:8080/p.png";
            cache.content.put(url, out.toByteArray());

            TLMsg m1 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, url).setParam("width", 100).setParam("height", 100));
            BufferedImage i1 = readImage(m1);
            TLMsg m2 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, url).setParam("width", 50).setParam("height", 50));
            BufferedImage i2 = readImage(m2);
            check("13 首次请求按 100x100 缩放为 100x50", i1 != null && i1.getWidth() == 100 && i1.getHeight() == 50);
            check("14 缓存命中换 50x50 参数仍重新缩放为 50x25",
                    i2 != null && i2.getWidth() == 50 && i2.getHeight() == 25);
            check("15 两次请求只下载一次", cache.downloads == 1);

            // 显式独立 outfile：返回缩略图流（不是原图），输出文件在 cachePath 内
            cache.downloads = 0;
            String url2 = "http://example.com:8080/standalone.png";
            cache.content.put(url2, out.toByteArray());
            File thumb = new File(dir, "thumb.png");
            TLMsg m3 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, url2).setParam("width", 100).setParam("height", 50)
                    .setParam("outfile", thumb.getAbsolutePath()));
            BufferedImage i3 = readImage(m3);
            check("16 指定独立 outfile 时返回缩略图流且文件存在", i3 != null && i3.getWidth() == 100
                    && i3.getHeight() == 50 && thumb.isFile());

            // 越界 outfile 被拒绝，不写外部路径
            File outside = new File(dir.getParentFile(), "evil-out-" + System.nanoTime() + ".png");
            TLMsg m4 = cache.get(cache.createMsg().setParam(CACHE_P_CACHENAME, "img")
                    .setParam(URLFILE_P_URL, url2).setParam("width", 100).setParam("height", 50)
                    .setParam("outfile", outside.getAbsolutePath()));
            try { readStream(m4); } catch (Exception ignored) { }
            check("17 越界 outfile 不落盘", !outside.exists());
        } finally {
            delete(dir);
        }
    }

    static String readStream(TLMsg msg) throws Exception {
        if (msg == null) return null;
        Object v = msg.getParam(CACHE_P_VALUE);
        if (!(v instanceof InputStream)) return null;
        try (InputStream in = (InputStream) v) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static BufferedImage readImage(TLMsg msg) throws Exception {
        if (msg == null) return null;
        Object v = msg.getParam(CACHE_P_VALUE);
        if (!(v instanceof InputStream)) return null;
        try (InputStream in = (InputStream) v) {
            return ImageIO.read(in);
        }
    }

    static void delete(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) delete(c);
        }
        f.delete();
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
