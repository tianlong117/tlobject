package cn.tianlong.tlobject.servletutils.utils;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.cache.TLBaseCache;
import org.apache.commons.fileupload.FileItem;
import org.apache.commons.fileupload.disk.DiskFileItem;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.cache.TLParamString.CACHE_P_EXPTTIME;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_P_FILETYPES;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_ERROR;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_ERRORMESSAGE;
import static cn.tianlong.tlobject.servletutils.TLParamString.UPLOADFILE_R_UPLOADITEMS;

/**
 * servletutils.utils 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：uploadFile 模块级 fileTypes 生效/错误标志不被文案覆盖、urlFileCache 路径穿越与
 * 过期时间溢出、urlImageCache size(width,height) 顺序。失败退出码 1。
 */
public class UtilsHardeningSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testUploadFileTypes();
        testUploadErrorFlag();
        testContainedCachePath();
        testExptimeOverflow();
        testImageSizeOrder();
        System.out.println("[UtilsHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- uploadFile：模块级 fileTypes 回退 ----------
    static void testUploadFileTypes() {
        uploadFile up = new uploadFile("uploadTypeTest");
        up.fileTypes = new String[]{"image/png"};      // protected，同包可见
        check("1 无消息参数用模块配置", eqArr(up.resolveFileTypes(up.createMsg()), "image/png"));
        check("2 消息参数优先", eqArr(up.resolveFileTypes(
                up.createMsg().setParam(UPLOADFILE_P_FILETYPES, "image/jpeg;application/pdf")),
                "image/jpeg", "application/pdf"));
        check("3 空字符串回退模块配置", eqArr(up.resolveFileTypes(
                up.createMsg().setParam(UPLOADFILE_P_FILETYPES, "")), "image/png"));
        check("4 数组参数直接使用", eqArr(up.resolveFileTypes(
                up.createMsg().setParam(UPLOADFILE_P_FILETYPES, new String[]{"a/b"})), "a/b"));
        up.fileTypes = null;
        check("5 都未配置 → null（不限制）", up.resolveFileTypes(up.createMsg()) == null);
    }

    // ---------- uploadFile：错误布尔标志不能被 error 文案覆盖 ----------
    static void testUploadErrorFlag() throws Exception {
        uploadFile up = new uploadFile("uploadErrTest");
        Method save = uploadFile.class.getDeclaredMethod("saveFile", Object.class, TLMsg.class);
        save.setAccessible(true);
        TLMsg r = (TLMsg) save.invoke(up, null,
                up.createMsg().setParam(UPLOADFILE_R_UPLOADITEMS, items(1)));
        check("6 无请求上下文：error 标志可被 parseBoolean 读回",
                r != null && r.parseBoolean(UPLOADFILE_R_ERROR, false));
        check("7 error 键仍是布尔标志", r != null && r.getParam(UPLOADFILE_R_ERROR) instanceof Boolean);
        check("8 错误文案走独立键 errorMessage", r != null && r.containsParam(UPLOADFILE_R_ERRORMESSAGE));
    }

    // ---------- urlFileCache：缓存路径必须落在 cachePath 内 ----------
    static void testContainedCachePath() {
        String base = new File(System.getProperty("java.io.tmpdir"), "tlservletcachetest").getAbsolutePath();
        check("9 子目录文件通过",
                TLUrlFileCache.containedCachePath(base, base + File.separator + "a" + File.separator + "f.txt") != null);
        check("10 base 自身通过", TLUrlFileCache.containedCachePath(base, base) != null);
        check("11 ../ 穿越拒绝",
                TLUrlFileCache.containedCachePath(base, base + File.separator + ".." + File.separator + "evil.txt") == null);
        check("12 绝对路径逃逸拒绝",
                TLUrlFileCache.containedCachePath(base,
                        new File(base).getParent() + File.separator + "evil.txt") == null);
        check("13 null/空拒绝",
                TLUrlFileCache.containedCachePath(base, null) == null
                        && TLUrlFileCache.containedCachePath(null, base + File.separator + "x") == null);
    }

    // ---------- urlFileCache：过期时间 long 运算不溢出 ----------
    static void testExptimeOverflow() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "tlconf" + System.nanoTime());
        dir.mkdirs();
        TLUrlFileCache cache = new TLUrlFileCache("urlFileCacheTest");
        ConcurrentHashMap<String, HashMap<String, String>> tables = new ConcurrentHashMap<>();
        HashMap<String, String> conf = new HashMap<>();
        conf.put(CACHE_P_EXPTTIME, "40000");        // 分钟，约 27.8 天：原 int 乘法必溢出
        tables.put("img", conf);
        Field f = TLBaseCache.class.getDeclaredField("cacheTables");
        f.setAccessible(true);
        f.set(cache, tables);

        String cached = new File(dir, "c.bin").getAbsolutePath();
        cache.saveConfFile("img", cached);
        File confFile = new File(cached + ".conf");
        check("14 过期配置文件已写", confFile.exists());
        long exp = Long.parseLong(new String(Files.readAllBytes(confFile.toPath()), StandardCharsets.UTF_8).trim());
        check("15 40000 分钟不溢出（过期时间在未来）", exp > System.currentTimeMillis());

        conf.put(CACHE_P_EXPTTIME, "abc");
        String invalid = new File(dir, "d.bin").getAbsolutePath();
        boolean ok;
        try {
            cache.saveConfFile("img", invalid);
            ok = true;
        } catch (Exception e) {
            ok = false;
        }
        check("16 非法过期时间不抛异常", ok);
        check("17 非法过期时间不写 conf", !new File(invalid + ".conf").exists());
    }

    // ---------- urlImageCache：Thumbnailator size(width,height) 顺序 ----------
    static void testImageSizeOrder() throws Exception {
        System.setProperty("java.awt.headless", "true");
        File dir = new File(System.getProperty("java.io.tmpdir"), "tlimg" + System.nanoTime());
        dir.mkdirs();
        File src = new File(dir, "src.png");
        BufferedImage img = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        ImageIO.write(img, "png", src);
        File out = new File(dir, "out.jpg");

        TLUrlImageCache pic = new TLUrlImageCache("urlImageCacheTest");
        // 参数顺序是 (input, output, height, width)：限高 400、限宽 100 → 200x100 应缩成 100x50
        String outPath = pic.compressPic(src.getAbsolutePath(), out.getAbsolutePath(), 400, 100, 1.0f);
        File outFile = outPath == null ? null : new File(outPath);
        check("18 压缩输出存在", outFile != null && outFile.exists());
        BufferedImage result = outFile != null ? ImageIO.read(outFile) : null;
        check("19 size(width,height) 顺序正确（100x50）",
                result != null && result.getWidth() == 100 && result.getHeight() == 50);
    }

    // ---------- 工具 ----------
    static boolean eqArr(String[] arr, String... expected) {
        if (arr == null || arr.length != expected.length) return false;
        for (int i = 0; i < expected.length; i++)
            if (!expected[i].equals(arr[i])) return false;
        return true;
    }

    static List<FileItem> items(int fileCount) {
        List<FileItem> list = new ArrayList<>();
        for (int i = 0; i < fileCount; i++)
            list.add(new DiskFileItem("file_" + i, "text/plain", false, "f" + i + ".txt", 1024, null));
        return list;
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
