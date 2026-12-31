package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;

/**
 * 附件登记模块：图片/文件的落盘、去重、元数据本地抽取与清理。
 * 本体是模块（配置进 XML，工厂单例）；两个静态方法供 provider 热路径零往返调用。
 *
 * 存储布局：
 *   workspace/{uid}/uploads/...                            用户上传件（原地引用，不复制）
 *   data/{uid}/attachments/auto/{hash[0:2]}/{hash}.{ext}   系统自动产物（截图/base64 输入），内容哈希去重
 *
 * 创建日期：2026/10/5
 * 作者:tianlong
 */
public class TLAttachmentStore extends TLBaseModule implements TLAiAgentParamString {

    private String dataBasePath = "./data/";
    private int maxImageMB = 32;
    /** 图片最大像素数（防小体积解压炸弹：超限在注册/落盘前拒绝，默认 64MP，<=0 不限） */
    private long maxImagePixels = 64_000_000L;
    /** 本地元数据抽取（文本/PDF）单文件读取上限：只影响元数据，超限跳过不读全文 */
    private static final long META_READ_MAX_BYTES = 16L * 1024 * 1024;
    private int retentionDays = 7;
    private int storeMaxMB = 500;

    public TLAttachmentStore() { super(); }
    public TLAttachmentStore(String name) { super(name); }
    public TLAttachmentStore(String name, TLObjectFactory modulefactory) { super(name, modulefactory); }

    @Override
    protected void setModuleParams() {
        if (params != null) {
            if (params.get("dataBasePath") != null) dataBasePath = params.get("dataBasePath");
            maxImageMB = intParam("maxImageMB", maxImageMB);
            retentionDays = intParam("attachmentRetentionDays", retentionDays);
            storeMaxMB = intParam("attachmentStoreMaxMB", storeMaxMB);
            if (params.get("maxImagePixels") != null) {
                try { maxImagePixels = Long.parseLong(params.get("maxImagePixels").trim()); }
                catch (NumberFormatException ignored) {}
            }
        }
    }

    private int intParam(String key, int def) {
        if (params == null || params.get(key) == null) return def;
        try { return Integer.parseInt(params.get(key)); } catch (NumberFormatException e) { return def; }
    }

    @Override
    protected TLBaseModule init() { return this; }

    @Override
    public void runStartMsg() {          // ⚠ 基类签名为无参 void，不是 TLMsg
        super.runStartMsg();
        // 先把旧 dataBasePath/{uid}/uploads 迁到 workspace/{uid}/uploads
        //（幂等；正常部署已由 agent 启动阶段的 migrateOnce 完成，这里覆盖自定义数据根）
        TLUploadMigration.Result migration = TLUploadMigration.migrate(new File(dataBasePath).toPath());
        if (migration.moved > 0)
            putLog("attach: 已迁移 " + migration.moved + " 个旧上传件到 workspace", LogLevel.INFO);
        for (String warning : migration.warnings)
            putLog("attach: 迁移 " + warning, LogLevel.WARN);
        // 启动清理：所有用户目录各清一次（失败不影响启动）
        try {
            File root = new File(dataBasePath);
            File[] users = root.listFiles(File::isDirectory);
            if (users != null) for (File u : users) cleanupUser(u.getName());
        } catch (Exception e) {
            putLog("attachment cleanup on start failed: " + e, LogLevel.WARN);
        }
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case ATTACH_REGISTER:    return register(fromWho, msg);
            case ATTACH_STOREBASE64: return storeBase64(fromWho, msg);
            case ATTACH_CLEANUP:     return cleanup(fromWho, msg);
            default: return null;
        }
    }

    // ======================== 登记 ========================

    @SuppressWarnings("unchecked")
    protected TLMsg register(Object fromWho, TLMsg msg) {
        Map<String, Object> cfg = (Map<String, Object>) msg.getParam("config", new LinkedHashMap<>());
        String userId = msg.getStringParam(AI_P_USERID, "default");
        String path = str(cfg.get("path"));
        String name = str(cfg.get("name"));
        String origin = str(cfg.get("origin"));
        if (path.isEmpty()) return fail("path 为空");

        File f = new File(path);
        boolean absolute = f.isAbsolute();
        if (!absolute) {
            // 相对路径按 workspace/{uid} 解析；旧调用方传 uploads/xxx 时回退到 dataBasePath/{uid}
            f = TLUserWorkspace.resolveUploadPath(userId, path).toFile();
            if (!f.isFile()) {
                File legacy = new File(userRoot(userId), path);
                if (legacy.isFile()) f = legacy;
            }
        } else if (!f.isFile()) {
            // 绝对旧路径（dataBasePath/{uid}/uploads/...）已迁移：按文件名回退到 workspace 上传目录
            File legacyUploads = new File(userRoot(userId), "uploads");
            if (isUnder(f, legacyUploads)) {
                File mapped = new File(TLUserWorkspace.uploadsDir(userId).toFile(), f.getName());
                if (mapped.isFile()) f = mapped;
            }
        }
        if (!f.isFile()) return fail("文件不存在: " + path);
        // 越界判定：只接受本用户 workspace 或 data（上传件在 workspace，自动附件/旧件在 data）
        if (!isUnderAny(f, userRoot(userId), TLUserWorkspace.userRoot(userId).toFile()))
            return fail("路径越界: " + path);
        if (name.isEmpty()) name = f.getName();

        Map<String, Object> sn = sniff(f);
        String mime = sn != null ? (String) sn.get("mime") : guessMime(f.getName());
        long limit = (long) maxImageMB * 1024 * 1024;
        if (sn != null && f.length() > limit) return fail("图片超过 " + maxImageMB + "MB: " + name);
        if (sn != null && exceedsPixels(sn)) return fail("图片尺寸过大（像素超限）: " + name);

        TLAttachmentRef ref = sn != null
                ? TLAttachmentRef.forImage(f.getAbsolutePath(), name, mime, origin)
                : TLAttachmentRef.forFile(f.getAbsolutePath(), name, mime, origin);
        ref.setSize(f.length());
        Map<String, Object> meta = new LinkedHashMap<>();
        if (sn != null) { meta.put("width", sn.get("width")); meta.put("height", sn.get("height")); }
        Map<String, Object> extra = extractMeta(f, mime);
        if (extra != null) meta.putAll(extra);
        if (!meta.isEmpty()) ref.setMeta(meta);

        putLog("attach register: " + name + " (" + mime + ", " + f.length() + "B) -> " + ref.getKind(),
                LogLevel.DEBUG);
        return createMsg().setParam(RESULT, true).setParam("ref", ref);
    }

    protected TLMsg storeBase64(Object fromWho, TLMsg msg) {
        String userId = msg.getStringParam(AI_P_USERID, "default");
        String b64 = msg.getStringParam("base64", "");
        String name = msg.getStringParam("name", "image");
        String origin = msg.getStringParam("origin", "api");
        if (b64.isEmpty()) return fail("base64 为空");
        String raw = stripDataUrl(b64);
        long limit = (long) maxImageMB * 1024 * 1024;
        // 解码前按 Base64 长度估算解码后字节上界：超限直接拒绝，避免为超大 payload 分配解码 buffer
        long maxEncodedLen = ((limit + 2) / 3) * 4 + 4;
        if (raw.length() > maxEncodedLen) return fail("图片超过 " + maxImageMB + "MB");
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(raw); }
        catch (IllegalArgumentException e) { return fail("base64 解码失败"); }
        if (bytes.length > limit) return fail("图片超过 " + maxImageMB + "MB");
        try {
            String hash = sha256(bytes);
            Map<String, Object> sn = sniffBytes(bytes);
            if (sn == null) return fail("不是支持的图片格式（PNG/JPEG/GIF/WebP）");
            if (exceedsPixels(sn)) return fail("图片尺寸过大（像素超限）");
            String ext = extFor((String) sn.get("mime"));
            File dir = new File(userRoot(userId), "attachments/auto/" + hash.substring(0, 2));
            File f = new File(dir, hash + "." + ext);
            if (!f.exists()) {   // 内容寻址：同内容天然去重
                dir.mkdirs();
                Files.write(f.toPath(), bytes);
            }
            TLAttachmentRef ref = TLAttachmentRef.forImage(f.getAbsolutePath(), name,
                    (String) sn.get("mime"), origin);
            ref.setSize(bytes.length);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("width", sn.get("width")); meta.put("height", sn.get("height"));
            ref.setMeta(meta);
            return createMsg().setParam(RESULT, true).setParam("ref", ref);
        } catch (Exception e) {
            putLog("attach store failed: " + e, LogLevel.ERROR);
            return fail("落盘失败: " + e.getMessage());
        }
    }

    protected TLMsg cleanup(Object fromWho, TLMsg msg) {
        int n = cleanupUser(msg.getStringParam(AI_P_USERID, "default"));
        return createMsg().setParam(RESULT, true).setParam("removed", n);
    }

    // ======================== 静态工具（provider 热路径） ========================

    /** 读附件字节；文件缺失返回 null（调用方降级，不抛） */
    public static byte[] readBytes(TLAttachmentRef ref) {
        if (ref == null || ref.getPath() == null) return null;
        File f = new File(ref.getPath());
        if (!f.isFile()) return null;
        try { return Files.readAllBytes(f.toPath()); }
        catch (IOException e) { return null; }
    }

    private boolean exceedsPixels(Map<String, Object> sn) {
        if (maxImagePixels <= 0 || sn == null) return false;
        Object w = sn.get("width"), h = sn.get("height");
        if (!(w instanceof Number) || !(h instanceof Number)) return false;
        long px = ((Number) w).longValue() * ((Number) h).longValue();
        return px > maxImagePixels;
    }

    /** 只读图片头拿宽高（ImageReader.getWidth/getHeight 不解码像素），读不到返回 {0,0} */
    private static int[] readDimensions(Object input) {
        javax.imageio.stream.ImageInputStream iis = null;
        try {
            iis = input instanceof File
                    ? ImageIO.createImageInputStream(input)
                    : ImageIO.createImageInputStream(new java.io.ByteArrayInputStream((byte[]) input));
            if (iis == null) return new int[]{0, 0};
            java.util.Iterator<javax.imageio.ImageReader> it = ImageIO.getImageReaders(iis);
            if (!it.hasNext()) return new int[]{0, 0};
            javax.imageio.ImageReader reader = it.next();
            try {
                reader.setInput(iis, true, true);
                return new int[]{reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return new int[]{0, 0};
        } finally {
            if (iis != null) {
                try { iis.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** 魔数嗅探：PNG/JPEG/GIF/WebP；返回 {mime,width,height}，非图片返回 null。尺寸读不到时为 0。
     *  宽高只读图片头，不做整图像素解码（避免大图/解压炸弹在嗅探阶段分配巨量内存） */
    public static Map<String, Object> sniff(File f) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] head = new byte[32];
            int n = raf.read(head);
            if (n < 12) return null;
            String mime = magicMime(head);
            if (mime == null) return null;
            int[] wh = "image/webp".equals(mime) ? webpDimensions(head) : null;
            if (wh == null) wh = readDimensions(f);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mime", mime); m.put("width", wh[0]); m.put("height", wh[1]);
            return m;
        } catch (IOException e) {
            return null;
        }
    }

    private static Map<String, Object> sniffBytes(byte[] b) {
        if (b.length < 12) return null;
        byte[] head = Arrays.copyOf(b, Math.min(b.length, 32));
        String mime = magicMime(head);
        if (mime == null) return null;
        int[] wh = "image/webp".equals(mime) ? webpDimensions(head) : null;
        if (wh == null) wh = readDimensions(b);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mime", mime); m.put("width", wh[0]); m.put("height", wh[1]);
        return m;
    }

    /**
     * WebP 头宽高解析（VP8 有损 / VP8L 无损 / VP8X 扩展）（2026-12-31 审计1231-4 S7）：
     * JDK ImageIO 没有 WebP reader，旧实现宽高恒为 0 → exceedsPixels 0*0 永远不超 → 像素守卫
     * 对 WebP 解压炸弹形同虚设（只剩文件大小兜底）。读不到返回 null 交给调用方回退。
     */
    static int[] webpDimensions(byte[] b) {
        if (b == null || b.length < 30) return null;
        if (!(b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P')) return null;
        String tag = new String(b, 12, 4, java.nio.charset.StandardCharsets.US_ASCII);
        if ("VP8 ".equals(tag)) {
            // 帧头偏移 23 起 9d 01 2a，随后 2 字节宽 + 2 字节高（各 14 位，小端）
            if ((b[23] & 0xFF) != 0x9d || (b[24] & 0xFF) != 0x01 || (b[25] & 0xFF) != 0x2a)
                return null;
            int w = ((b[26] & 0xFF) | ((b[27] & 0xFF) << 8)) & 0x3FFF;
            int h = ((b[28] & 0xFF) | ((b[29] & 0xFF) << 8)) & 0x3FFF;
            return w > 0 && h > 0 ? new int[]{w, h} : null;
        }
        if ("VP8L".equals(tag)) {
            if (b.length < 25 || (b[20] & 0xFF) != 0x2f) return null;
            int bits = (b[21] & 0xFF) | ((b[22] & 0xFF) << 8)
                    | ((b[23] & 0xFF) << 16) | ((b[24] & 0xFF) << 24);
            int w = (bits & 0x3FFF) + 1;
            int h = ((bits >> 14) & 0x3FFF) + 1;
            return new int[]{w, h};
        }
        if ("VP8X".equals(tag)) {
            // 画布宽/高各 24 位小端（存的是值-1），偏移 24/27
            int w = ((b[24] & 0xFF) | ((b[25] & 0xFF) << 8) | ((b[26] & 0xFF) << 16)) + 1;
            int h = ((b[27] & 0xFF) | ((b[28] & 0xFF) << 8) | ((b[29] & 0xFF) << 16)) + 1;
            return new int[]{w, h};
        }
        return null;
    }

    private static String magicMime(byte[] h) {
        if (h.length >= 8 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G')
            return "image/png";
        if (h.length >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF)
            return "image/jpeg";
        if (h.length >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F')
            return "image/gif";
        if (h.length >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P')
            return "image/webp";
        return null;
    }

    /**
     * 本地抽取元数据（不调 LLM，失败静默返回 null）：
     * 文本/CSV → rows/chars/columns；PDF → pages（粗估）。
     */
    public static Map<String, Object> extractMeta(File f, String mime) {
        try {
            String lower = f.getName().toLowerCase();
            boolean textish = (mime != null && mime.startsWith("text/"))
                    || lower.endsWith(".csv") || lower.endsWith(".txt") || lower.endsWith(".md")
                    || lower.endsWith(".json") || lower.endsWith(".log") || lower.endsWith(".tsv");
            if (textish && f.length() <= META_READ_MAX_BYTES) {
                String content = new String(Files.readAllBytes(f.toPath()), "UTF-8");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chars", content.length());
                // 不用 -1 上限：尾部换行产生的空串不计入行数
                String[] lines = content.isEmpty() ? new String[0] : content.split("\r?\n");
                m.put("rows", lines.length);
                if ((lower.endsWith(".csv") || lower.endsWith(".tsv")) && lines.length > 0) {
                    String sep = lower.endsWith(".tsv") ? "\t" : ",";
                    String[] cols = lines[0].split(java.util.regex.Pattern.quote(sep), -1);
                    if (cols.length > 1 && cols.length <= 64) m.put("columns", String.join(",", cols));
                }
                return m;
            }
            if (lower.endsWith(".pdf")) {
                // 元数据只是粗估页数：超大 PDF 直接跳过，不能整文件 readAllBytes + 再复制成 String
                if (f.length() > META_READ_MAX_BYTES) return null;
                byte[] all = Files.readAllBytes(f.toPath());
                String s = new String(all, "ISO-8859-1");
                int pages = 0;
                // 2026-12-31 审计1231-4 S7：PDF 实际常写 "/Type /Page"（带空白）——旧实现只认
                // 紧凑 "/Type/Page" 漏计成 0；用正则容忍任意空白，排除 /Pages
                java.util.regex.Matcher pm = java.util.regex.Pattern
                        .compile("/Type\\s*/Page(?![A-Za-z])").matcher(s);
                while (pm.find()) pages++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pages", pages);   // 粗估：无 xref 解析
                return m;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ======================== 清理 ========================

    private int cleanupUser(String userId) {
        int removed = 0;
        long cutoff = System.currentTimeMillis() - (long) retentionDays * 24 * 3600 * 1000;
        File dir = new File(userRoot(userId), "attachments");
        List<File> files = new ArrayList<>();
        collect(dir, files);
        for (File f : files)
            if (f.lastModified() < cutoff && f.delete()) removed++;
        // 总量上限：只统计自动附件（用户上传件在 workspace，不自动清理）
        List<File> all = new ArrayList<>();
        collect(new File(userRoot(userId), "attachments"), all);
        long total = 0;
        for (File f : all) total += f.length();
        long cap = (long) storeMaxMB * 1024 * 1024;
        if (total > cap) {
            all.sort(Comparator.comparingLong(File::lastModified));
            for (File f : all) {
                if (total <= cap) break;
                long len = f.length();
                if (f.delete()) { total -= len; removed++; }
            }
        }
        return removed;
    }

    private static void collect(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collect(f, out);
            else out.add(f);
        }
    }

    // ======================== 辅助 ========================

    private File userRoot(String userId) {
        File root = new File(dataBasePath, safe(userId));
        // 第二层防御：safe() 已防 "."/".."，这里再用 canonical 校验兜住未来规则漂移
        try {
            String base = new File(dataBasePath).getCanonicalPath() + File.separator;
            if (!(root.getCanonicalPath() + File.separator).startsWith(base)) {
                putLog("attach: 非法 userId，回落到 default: " + userId, LogLevel.WARN);
                return new File(dataBasePath, "default");
            }
        } catch (Exception e) {
            return new File(dataBasePath, "default");
        }
        return root;
    }

    private static String safe(String s) {
        return TLPathSafety.safeSegment(s, "default");
    }

    private static boolean isUnder(File f, File root) {
        try {
            return f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator);
        } catch (IOException e) { return false; }
    }

    private static boolean isUnderAny(File f, File... roots) {
        for (File root : roots) if (isUnder(f, root)) return true;
        return false;
    }

    private static String sha256(byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String extFor(String mime) {
        switch (mime) {
            case "image/png": return "png";
            case "image/jpeg": return "jpg";
            case "image/gif": return "gif";
            case "image/webp": return "webp";
            default: return "bin";
        }
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".csv")) return "text/csv";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".md")) return "text/markdown";
        if (n.endsWith(".txt") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    private static String stripDataUrl(String b64) {
        int comma = b64.indexOf(',');
        return b64.startsWith("data:") && comma > 0 ? b64.substring(comma + 1) : b64;
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }

    private TLMsg fail(String reason) {
        putLog("attach: " + reason, LogLevel.WARN);
        return createMsg().setParam(RESULT, false).setParam("error", reason);
    }
}
