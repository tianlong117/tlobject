package cn.tianlong.tlobject.aiagent.desktop;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 桌面自动化引擎（Java 版 desktop skill 的底层实现）。
 *
 * 纯 JDK：截图/鼠标/键盘全部走 {@link Robot}——零外部依赖（对比 Python 版的 pyautogui+mss）。
 * 与 Python 版 desktop_agent.py 动作对齐并补足：
 *   screenshot / click / type / move / scroll / get_screen_size
 *   + double_click / drag / key（组合键）/ wait / get_mouse_position / paste（剪贴板，中文输入的正解）
 *
 * DPI 处理（策略：明确报错不误导）：
 *   Robot 截图/点按使用同一坐标体系；若 JVM 非 DPI 感知且系统缩放>100%，Windows 会对该进程
 *   做坐标虚拟化，AWT 报告的逻辑尺寸与物理像素不一致——LLM 从截图上读的坐标会与真实位置错位，
 *   点按将误操作桌面。故初始化时用双信号检测（AWT 变换缩放 + 截图尺寸交叉验证），不一致则**点按/输入类动作
 *   直接拒绝**（截图与坐标查询仍可用），错误文案给出修复方法。
 *
 * 创建日期：2026/10/04 作者:tianlong
 */
public class JavaDesktopEngine {

    /** 截图最大高度（像素）；超出按比例缩小，保证 base64 体量可控（4K 全屏 PNG 可达数 MB）。0=不限 */
    private final int maxShotHeight;

    /** 最近一次截图是否被缩放（imageHeight / rect.height，<1 表示缩过）。
     *  缩放后图像坐标 ≠ 屏幕坐标，此时坐标类动作直接拒绝，避免"看着对、实际错"的整倍错位。 */
    private volatile double lastShotScale = 1.0;
    private volatile String lastShotSize = "";

    private final Robot robot;
    /** 物理像素 / AWT 报告尺寸。1.0=无缩放或 JVM 已 DPI 感知；>1.0=坐标错位风险 */
    private double dpiScale = 1.0;
    /** 检测来源：transform（AWT 变换缩放）/ capture-probe（截图尺寸交叉验证）/ consistent（两信号均一致） */
    private String dpiSource = "consistent";

    private int screenW;    // AWT 报告尺寸（坐标体系）
    private int screenH;
    private int physW;      // 物理像素（截图尺寸）
    private int physH;

    public JavaDesktopEngine(int maxShotHeight) throws AWTException {
        this.maxShotHeight = Math.max(0, maxShotHeight);
        if (GraphicsEnvironment.isHeadless()) {
            throw new AWTException("当前 JVM 处于 headless 模式，无法使用桌面自动化（启动参数勿带 -Djava.awt.headless=true）");
        }
        this.robot = new Robot();
        detectDpi();
    }

    public int getScreenWidth() { return screenW; }
    public int getScreenHeight() { return screenH; }
    public double getDpiScale() { return dpiScale; }
    public String getDpiSource() { return dpiSource; }

    // ======================== DPI 检测 ========================

    private void detectDpi() {
        Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
        screenW = d.width;
        screenH = d.height;
        physW = d.width;
        physH = d.height;
        dpiScale = 1.0;
        // 信号1：AWT 变换缩放（JDK 官方 API；非 DPI 感知 JVM 在缩放系统上 >1.0）
        try {
            GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration();
            double tx = gc.getDefaultTransform().getScaleX();
            if (tx > 1.02) {
                dpiScale = tx;
                physW = (int) Math.round(screenW * tx);
                physH = (int) Math.round(screenH * tx);
                dpiSource = "transform";
                return;
            }
        } catch (Throwable ignored) { }
        // 信号2：截图尺寸交叉验证（构造期直接跑一次，保证早期发现）
        verifyCaptureScaling();
    }

    /**
     * 零依赖 DPI 检测（双信号，任一命中即视为坐标错位风险）：
     *  信号1：AWT 变换缩放——非 DPI 感知 JVM 在缩放系统上 getDefaultTransform()>1.0；
     *  信号2：截图尺寸交叉验证——请求 tkW 宽截图，若返回像素数明显更大（Windows DPI 虚拟化
     *         把 AWT 坐标空间截成物理像素），说明坐标/截图不同空间，点按将错位。
     * 注：JNA 平台库（GetSystemMetrics 精确物理尺寸）不在本模块依赖内——保持零下载。
     */
    private void verifyCaptureScaling() {
        if (dpiScale > 1.02) return;   // 信号1 已命中
        try {
            java.awt.image.BufferedImage probe =
                    robot.createScreenCapture(new java.awt.Rectangle(0, 0, screenW, screenH));
            if (probe.getWidth() > screenW * 1.02) {   // 信号2 命中
                dpiScale = (double) probe.getWidth() / screenW;
                physW = probe.getWidth();
                physH = probe.getHeight();
                dpiSource = "capture-probe";
            }
        } catch (Throwable ignored) {
            // 探测失败（权限/显示变化）：按已有一致处理（100% 缩放机器上必然一致）
        }
    }

    private boolean dpiMismatch() {
        return dpiScale > 1.02;
    }

    /**
     * 每次动作前轻量刷新屏幕尺寸/缩放：用户运行期改分辨率或系统缩放时，
     * 构造期探测一次的结果会过期（坐标越界判定/DPI 拒绝文案跟着失真）。
     * 只用轻量的 Toolkit/getDefaultTransform（不重复构造期的整屏截图探针）。
     */
    private void refreshDisplayMetrics() {
        try {
            Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
            int nw = d.width, nh = d.height;
            double tx = 1.0;
            try {
                GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration();
                tx = gc.getDefaultTransform().getScaleX();
            } catch (Throwable ignored) { }
            boolean sizeChanged = nw != screenW || nh != screenH;
            if (tx > 1.02) {
                int npw = (int) Math.round(nw * tx), nph = (int) Math.round(nh * tx);
                if (sizeChanged || Math.abs(tx - dpiScale) > 0.001) {
                    dpiScale = tx;
                    physW = npw;
                    physH = nph;
                    dpiSource = "transform";
                }
            } else if ("transform".equals(dpiSource)) {
                // 系统缩放已恢复 100%：清掉旧的错位判定
                dpiScale = 1.0;
                dpiSource = "consistent";
            }
            screenW = nw;
            screenH = nh;
            if (!"transform".equals(dpiSource) && !"capture-probe".equals(dpiSource)) {
                physW = nw;
                physH = nh;
            }
        } catch (Throwable ignored) { }
    }

    /** 错位时点按/输入类动作的统一拒绝文案（明确说清 + 给修复方法） */
    private Map<String, Object> dpiReject() {
        return err("JVM 未 DPI 感知而系统缩放约 " + Math.round((dpiScale - 1) * 100) + "%："
                + "AWT 逻辑坐标(" + screenW + "x" + screenH + ")与物理像素(" + physW + "x" + physH + ")不一致，"
                + "鼠标/键盘操作会坐标错位（可能误点）。修复：把系统显示缩放调为 100%。"
                + "截图与坐标查询仍可用。");
    }

    /** 截图被缩放后的坐标动作拒绝：模型读的是图上像素，Robot 点的是屏幕像素，静默错位比失败更糟 */
    private Map<String, Object> scaledReject() {
        return err("截图已缩放到 " + lastShotSize + "，图像坐标与屏幕坐标不一致，点击/移动/拖拽会错位，已拒绝执行；"
                + "请把 desktop skill 的 maxShotHeight 配为 0（或截图后用 get_screen_size 按屏幕坐标操作）。");
    }

    // ======================== 动作分发 ========================

    private static final String VALID_ACTIONS =
            "screenshot, get_screen_size, get_mouse_position, move, click, double_click, "
            + "drag, scroll, type, key, paste, wait";

    /** 复合动作（move→press、按键流）必须整体串行：Robot 方法本身 synchronized 不代表序列原子 */
    private final java.util.concurrent.locks.ReentrantLock actionLock =
            new java.util.concurrent.locks.ReentrantLock();

    public Map<String, Object> execute(String action, Map<String, Object> in) {
        // lock() 不响应中断：被 TLToolExecutor 超时 cancel 的线程会卡死在 lock() 上，
        // finally 的 latch 永不归零 → 整批工具挂到执行超时。改可中断 + 有限等待。
        boolean locked;
        try {
            locked = actionLock.tryLock(90, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return err("interrupted");
        }
        if (!locked) return err("desktop engine busy（等待动作锁 90s 超时）");
        try {
        refreshDisplayMetrics();
        if (action == null || action.isEmpty()) return err("action is required. Valid: " + VALID_ACTIONS);
        try {
            switch (action) {
                case "screenshot":         return screenshot(in);
                case "get_screen_size":    return screenSize(in);
                case "get_mouse_position": return mousePosition(in);
                case "move":               return move(in);
                case "click":              return click(in, 1);
                case "double_click":       return click(in, 2);
                case "drag":               return drag(in);
                case "scroll":             return scroll(in);
                case "type":               return type(in);
                case "key":                return key(in);
                case "paste":              return paste(in);
                case "wait":               return wait(in);
                default:
                    return err("unknown action: " + action + " (valid: " + VALID_ACTIONS + ")");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return err("interrupted");
        } catch (Exception e) {
            return err(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        } finally {
            actionLock.unlock();
        }
    }

    // ======================== 各 action ========================

    private Map<String, Object> screenshot(Map<String, Object> in) throws Exception {
        Integer x = intOf(in, "x"), y = intOf(in, "y");
        Integer w = intOf(in, "width"), h = intOf(in, "height");
        Rectangle rect;
        String clampNotice = null;
        if (x != null && y != null && w != null && h != null && w > 0 && h > 0) {
            // 区域截图越界钳制：不钳会给屏外涂黑的图，LLM 无法区分"黑屏"与"越界"
            int cx = Math.max(0, Math.min(x, screenW - 1));
            int cy = Math.max(0, Math.min(y, screenH - 1));
            int cw = Math.min(w, screenW - cx);
            int ch = Math.min(h, screenH - cy);
            rect = new Rectangle(cx, cy, Math.max(1, cw), Math.max(1, ch));
            if (cx != x || cy != y || cw != w || ch != h) {
                clampNotice = "请求区域 (" + x + "," + y + "," + w + "x" + h + ") 超出屏幕，"
                        + "已钳制为 (" + cx + "," + cy + "," + cw + "x" + ch + ")";
            }
        } else {
            rect = new Rectangle(0, 0, screenW, screenH);   // 主屏可见区域（与 AWT 坐标一致）
        }
        BufferedImage img = robot.createScreenCapture(rect);
        Map<String, Object> out = ok();
        out.put("screenshot_base64", toPngBase64(img));
        out.put("image_for_model", true);   // 技能表态：这张图给模型看（agent 侧据此注入）
        out.put("x", rect.x); out.put("y", rect.y);
        out.put("width", rect.width); out.put("height", rect.height);
        out.put("screen_width", screenW); out.put("screen_height", screenH);
        // 图像尺寸与缩放比：缩放后图像坐标不再是屏幕坐标，坐标类动作会被拒绝
        int imgH = (maxShotHeight > 0 && rect.height > maxShotHeight) ? maxShotHeight : rect.height;
        int imgW = Math.max(1, (int) Math.round((double) rect.width * imgH / rect.height));
        double scale = (double) imgH / rect.height;
        lastShotScale = scale;
        lastShotSize = imgW + "x" + imgH;
        out.put("image_width", imgW);
        out.put("image_height", imgH);
        out.put("image_to_screen", scale > 0 ? (1.0 / scale) : 1.0);   // 屏幕像素 = 图中像素 × 该系数
        if (scale < 1.0) {
            out.put("coord_notice", "截图已缩放到 " + imgW + "x" + imgH + "（屏幕 " + rect.width + "x"
                    + rect.height + "）：图中坐标与屏幕坐标不一致，点击/移动/拖拽会被拒绝。"
                    + "把 desktop skill 的 maxShotHeight 配为 0 即可恢复精确坐标。");
        }
        if (clampNotice != null) out.put("notice", clampNotice);
        if (dpiMismatch()) {
            out.put("dpi_notice", "系统缩放约 " + Math.round((dpiScale - 1) * 100)
                    + "%，截图坐标与点按坐标可能错位，点按类操作已禁用");
        }
        return out;
    }

    private Map<String, Object> screenSize(Map<String, Object> in) {
        Map<String, Object> out = ok();
        out.put("width", screenW);     // 坐标体系（LLM 应使用）
        out.put("height", screenH);
        if (dpiMismatch()) {
            out.put("physical_width", physW);
            out.put("physical_height", physH);
            out.put("dpi_notice", "系统缩放导致逻辑/物理像素不一致，点按类操作已禁用");
        }
        return out;
    }

    private Map<String, Object> mousePosition(Map<String, Object> in) {
        Point p = MouseInfo.getPointerInfo().getLocation();
        Map<String, Object> out = ok();
        out.put("x", p.x);
        out.put("y", p.y);
        out.put("screen_width", screenW);
        out.put("screen_height", screenH);
        return out;
    }

    private Map<String, Object> move(Map<String, Object> in) {
        if (dpiMismatch()) return dpiReject();
        if (lastShotScale < 1.0) return scaledReject();
        Integer x = intOf(in, "x"), y = intOf(in, "y");
        if (x == null || y == null) return err("move requires x,y");
        if (!inBounds(x, y)) return outOfBounds(x, y);
        robot.mouseMove(x, y);
        Map<String, Object> out = ok();
        out.put("moved_to", new int[]{x, y});
        return out;
    }

    private Map<String, Object> click(Map<String, Object> in, int clicks) throws InterruptedException {
        if (dpiMismatch()) return dpiReject();
        if (lastShotScale < 1.0) return scaledReject();
        Integer x = intOf(in, "x"), y = intOf(in, "y");
        if (x == null || y == null) return err((clicks > 1 ? "double_click" : "click") + " requires x,y");
        if (!inBounds(x, y)) return outOfBounds(x, y);
        String button = strOf(in, "button", "left");
        int mask = buttonMask(button);
        robot.mouseMove(x, y);
        for (int i = 0; i < clicks; i++) {
            // 被工具超时/取消中断（RuntimeException/Error/中断）也必须松开按键，避免鼠标卡在按下态
            boolean down = false;
            try {
                robot.mousePress(mask);
                down = true;
            } finally {
                if (down) robot.mouseRelease(mask);
            }
            if (i + 1 < clicks) Thread.sleep(60);   // 双击间隔（系统阈值内）
        }
        Map<String, Object> out = ok();
        out.put(clicks > 1 ? "double_clicked" : "clicked", new int[]{x, y});
        out.put("button", button);
        return out;
    }

    private Map<String, Object> drag(Map<String, Object> in) throws InterruptedException {
        if (dpiMismatch()) return dpiReject();
        if (lastShotScale < 1.0) return scaledReject();
        Integer x1 = intOf(in, "x1"), y1 = intOf(in, "y1");
        Integer x2 = intOf(in, "x2"), y2 = intOf(in, "y2");
        if (x1 == null || y1 == null || x2 == null || y2 == null)
            return err("drag requires x1,y1,x2,y2");
        if (!inBounds(x1, y1) || !inBounds(x2, y2)) return err("drag 坐标超出屏幕范围");
        Integer durationMs = intOf(in, "duration");
        int steps = 12;
        robot.mouseMove(x1, y1);
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
        try {
            for (int i = 1; i <= steps; i++) {
                robot.mouseMove(x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps);
                if (durationMs != null && durationMs > 0) Thread.sleep(Math.max(1, durationMs / steps));
            }
        } finally {
            // 被工具超时/取消中断时也必须松开按键，否则鼠标保持按下、桌面停在拖拽态
            robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        }
        Map<String, Object> out = ok();
        out.put("dragged", new int[]{x1, y1, x2, y2});
        return out;
    }

    private Map<String, Object> scroll(Map<String, Object> in) {
        if (dpiMismatch()) return dpiReject();
        Integer amount = intOf(in, "amount");
        if (amount == null) {
            // 有 amount 键但解析不出数字 → 参数错误显式报（避免静默滚默认量误导）
            if (in != null && in.get("amount") != null) return err("amount 必须是数字（正=上滚，负=下滚）");
            amount = 3;   // 完全未给才用默认
        }
        robot.mouseWheel(toRobotWheel(amount));
        Map<String, Object> out = ok();
        out.put("scrolled", amount);
        return out;
    }

    /**
     * 框架约定正=上滚；JDK {@link Robot#mouseWheel(int)} 正值向下滚。
     * 转换集中在这里，避免文档/默认值（正=上滚）与实现符号漂移。
     */
    static int toRobotWheel(int amount) {
        return -amount;
    }

    /** 文本输入：仅可靠支持 ASCII（Robot 键码映射所限）。中文请用 paste。 */
    private Map<String, Object> type(Map<String, Object> in) throws InterruptedException {
        if (dpiMismatch()) return dpiReject();
        String text = strOf(in, "text", "");
        if (text.isEmpty()) return err("type requires text");
        if (!isAscii(text)) {
            return err("type 仅支持 ASCII 字符；含中文/非 ASCII 请改用 paste（剪贴板粘贴）");
        }
        Integer intervalMs = intOf(in, "interval");
        int iv = intervalMs != null ? Math.max(0, intervalMs) : 20;
        StringBuilder dropped = new StringBuilder();
        for (char c : text.toCharArray()) {
            // 上一个字符 sleep 被中断后不再继续盲打剩余字符
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("type interrupted");
            if (!typeChar(c)) dropped.append(c);
            if (iv > 0) Thread.sleep(iv);
        }
        Map<String, Object> out = ok();
        if (dropped.length() > 0) {
            // 如实报告：声称"全打了"但实际漏键会让 LLM 基于错误前提继续操作
            out.put("typed", text);
            out.put("dropped_chars", dropped.toString());
            out.put("notice", "以下字符无对应键位被跳过（建议改用 paste）: " + dropped);
        } else {
            out.put("typed", text);
        }
        return out;
    }

    /** Shift 符号 → 基础键字符（! 需 Shift+1）。0 表示不是 Shift 符号。 */
    static char shiftBase(char c) {
        switch (c) {
            case '!': return '1';
            case '@': return '2';
            case '#': return '3';
            case '$': return '4';
            case '%': return '5';
            case '^': return '6';
            case '&': return '7';
            case '*': return '8';
            case '(': return '9';
            case ')': return '0';
            case '_': return '-';
            case '+': return '=';
            case '{': return '[';
            case '}': return ']';
            case '|': return '\\';
            case ':': return ';';
            case '"': return '\'';
            case '<': return ',';
            case '>': return '.';
            case '?': return '/';
            case '~': return '`';
            default: return 0;
        }
    }

    /** 该字符是否有可用键位（Shift 符号按基础键判断；非 ASCII/无映射返回 false）。 */
    static boolean hasKeyMapping(char c) {
        if (shiftBase(c) != 0) return true;
        return KeyEvent.getExtendedKeyCodeForChar(c) != KeyEvent.VK_UNDEFINED;
    }

    /** @return false=该字符无可用键位（未输入） */
    private boolean typeChar(char c) {
        char base = shiftBase(c);
        if (base != 0) {
            int baseCode = KeyEvent.getExtendedKeyCodeForChar(base);
            if (baseCode == KeyEvent.VK_UNDEFINED) return false;
            robot.keyPress(KeyEvent.VK_SHIFT);
            boolean baseDown = false;
            try {
                robot.keyPress(baseCode);
                baseDown = true;
                try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            } finally {
                if (baseDown) robot.keyRelease(baseCode);
                robot.keyRelease(KeyEvent.VK_SHIFT);
            }
            return true;
        }
        boolean upper = Character.isUpperCase(c);
        int code = KeyEvent.getExtendedKeyCodeForChar(c);
        if (code == KeyEvent.VK_UNDEFINED) return false;
        if (upper) robot.keyPress(KeyEvent.VK_SHIFT);
        boolean down = false;
        try {
            robot.keyPress(code);
            down = true;
            try { Thread.sleep(10); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        } finally {
            if (down) robot.keyRelease(code);   // 按下→10ms→抬起：避免零间隔丢键（同 key() 的加固）
            if (upper) robot.keyRelease(KeyEvent.VK_SHIFT);
        }
        return true;
    }

    /** 组合键：key 如 "enter" / "ctrl+c" / "alt+tab" / "ctrl+shift+esc"（+ 连接，按序按下逆序释放）。 */
    private Map<String, Object> key(Map<String, Object> in) throws InterruptedException {
        if (dpiMismatch()) return dpiReject();
        String combo = strOf(in, "key", "");
        if (combo.isEmpty()) return err("key requires key（如 enter / ctrl+c）");
        // M-UB7：按 "+" 拆组合键，保留单字符片段大小写（旧实现先 toLowerCase 导致大写字母失去 Shift）；
        // 解析成键序列（单字符符号/大写展开为 Shift+基础键）；空/非法片段返回明确错误（旧实现 combo="+"
        // 拆出空数组 codes[-1] 抛 ArrayIndexOutOfBoundsException）
        String trimmedCombo = combo.trim();
        if (trimmedCombo.equals("+") || trimmedCombo.startsWith("+") || trimmedCombo.endsWith("+"))
            return err("invalid_key: " + combo + "（+ 需连接两个以上键名，如 ctrl+c）");
        String[] parts = trimmedCombo.split("\\+");
        java.util.List<Integer> seq = new java.util.ArrayList<>();
        for (String rawPart : parts) {
            String part = rawPart.trim();
            if (part.isEmpty()) return err("invalid_key: " + combo);
            java.util.List<Integer> sub = keySequence(part);
            if (sub == null || sub.isEmpty()) return err("unknown key name: " + rawPart);
            seq.addAll(sub);
        }
        if (seq.isEmpty()) return err("invalid_key: " + combo);
        int[] codes = new int[seq.size()];
        for (int i = 0; i < seq.size(); i++) {
            if (seq.get(i) == null || seq.get(i) == KeyEvent.VK_UNDEFINED)
                return err("unknown key name: " + combo);
            codes[i] = seq.get(i);
        }
        // 按键间隔：按下与释放之间留 30ms。零间隔（按下与抬起落在同一毫秒）会被部分控件忽略
        // ——典型受害场景：Win+R 运行框的"回车提交"（系统对话框对合成按键更敏感）。
        // 多键组合：修饰键先按下并保持（间隔 20ms），主键按下 → 30ms → 抬起，最后逆序释放修饰键。
        // try/finally：被中断（工具超时/取消）时已按下的键必须逆序释放，否则修饰键卡在按下态。
        int pressed = 0;
        try {
            for (int i = 0; i < codes.length - 1; i++) {
                robot.keyPress(codes[i]);
                pressed = i + 1;
                Thread.sleep(20);
            }
            robot.keyPress(codes[codes.length - 1]);
            pressed = codes.length;
            Thread.sleep(30);
        } finally {
            for (int i = pressed - 1; i >= 0; i--) {
                robot.keyRelease(codes[i]);   // 逆序释放
                if (i > 0) {
                    try { Thread.sleep(20); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }
        }
        Map<String, Object> out = ok();
        out.put("key", combo);
        out.put("keycodes", codes);       // 回执带实际键码：排查"发出去了吗/发的是哪个键"
        return out;
    }

    /** 剪贴板粘贴：写入文本 → Ctrl+V（中文/任意 Unicode 输入的正解）。粘贴后尽力还原系统剪贴板原内容。 */
    private Map<String, Object> paste(Map<String, Object> in) throws InterruptedException {
        if (dpiMismatch()) return dpiReject();
        String text = strOf(in, "text", "");
        if (text.isEmpty()) return err("paste requires text");
        Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
        java.awt.datatransfer.Transferable old = null;
        try { old = cb.getContents(null); } catch (Throwable ignored) {}
        cb.setContents(new StringSelection(text), null);
        try {
            Thread.sleep(80);   // 等剪贴板 owner 就绪（Windows 偶发竞争）
            robot.keyPress(KeyEvent.VK_CONTROL);
            try {
                Thread.sleep(20);
                robot.keyPress(KeyEvent.VK_V);
                try {
                    Thread.sleep(30);   // 按下→30ms→抬起（与 key() 同款加固，避免零间隔丢键）
                } finally {
                    robot.keyRelease(KeyEvent.VK_V);
                }
            } finally {
                robot.keyRelease(KeyEvent.VK_CONTROL);
            }
            Thread.sleep(20);
        } finally {
            // 尽力还原剪贴板（旧内容已不可取时至少清掉本次写入的文本），不把自动化文本留在用户剪贴板
            try {
                if (old != null) cb.setContents(old, null);
                else cb.setContents(new StringSelection(""), null);
            } catch (Throwable ignored) {}
        }
        Map<String, Object> out = ok();
        out.put("pasted", text);
        return out;
    }

    private Map<String, Object> wait(Map<String, Object> in) throws InterruptedException {
        Integer ms = intOf(in, "ms");
        if (ms == null) ms = intOf(in, "amount");
        if (ms == null) return err("wait requires ms（毫秒）");
        int t = Math.max(0, Math.min(ms, 60000));
        Thread.sleep(t);
        Map<String, Object> out = ok();
        out.put("waited_ms", t);
        return out;
    }

    // ======================== 工具方法 ========================

    /**
     * M-UB7：键名/单字符 → 实际键码序列。单字符 Shift 符号（!@#…）与大写字母展开为
     * [VK_SHIFT, 基础键]；无映射字符（如非 ASCII / VK_UNDEFINED）返回 null。
     */
    static java.util.List<Integer> keySequence(String name) {
        if (name == null || name.isEmpty()) return null;
        if (name.length() == 1) {
            char c = name.charAt(0);
            char base = shiftBase(c);
            if (base != 0) {
                int bc = KeyEvent.getExtendedKeyCodeForChar(base);
                if (bc == KeyEvent.VK_UNDEFINED) return null;
                return java.util.Arrays.asList(KeyEvent.VK_SHIFT, bc);
            }
            boolean upper = Character.isUpperCase(c);
            char key = upper ? Character.toLowerCase(c) : c;
            int code = KeyEvent.getExtendedKeyCodeForChar(key);
            if (code == KeyEvent.VK_UNDEFINED) return null;
            if (upper) return java.util.Arrays.asList(KeyEvent.VK_SHIFT, code);
            return java.util.Collections.singletonList(code);
        }
        Integer named = keyCodeByName(name.toLowerCase(java.util.Locale.ROOT));
        return named == null ? null : java.util.Collections.singletonList(named);
    }

    private static Integer keyCodeByName(String name) {
        switch (name) {
            case "enter": case "return": return KeyEvent.VK_ENTER;
            case "tab": return KeyEvent.VK_TAB;
            case "esc": case "escape": return KeyEvent.VK_ESCAPE;
            case "space": return KeyEvent.VK_SPACE;
            case "backspace": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del": return KeyEvent.VK_DELETE;
            case "home": return KeyEvent.VK_HOME;
            case "end": return KeyEvent.VK_END;
            case "pageup": return KeyEvent.VK_PAGE_UP;
            case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            case "up": return KeyEvent.VK_UP;
            case "down": return KeyEvent.VK_DOWN;
            case "left": return KeyEvent.VK_LEFT;
            case "right": return KeyEvent.VK_RIGHT;
            case "ctrl": case "control": return KeyEvent.VK_CONTROL;
            case "alt": return KeyEvent.VK_ALT;
            case "shift": return KeyEvent.VK_SHIFT;
            case "win": case "meta": return KeyEvent.VK_WINDOWS;
            case "f1": return KeyEvent.VK_F1;
            case "f2": return KeyEvent.VK_F2;
            case "f3": return KeyEvent.VK_F3;
            case "f4": return KeyEvent.VK_F4;
            case "f5": return KeyEvent.VK_F5;
            case "f6": return KeyEvent.VK_F6;
            case "f7": return KeyEvent.VK_F7;
            case "f8": return KeyEvent.VK_F8;
            case "f9": return KeyEvent.VK_F9;
            case "f10": return KeyEvent.VK_F10;
            case "f11": return KeyEvent.VK_F11;
            case "f12": return KeyEvent.VK_F12;
            default: return null;
        }
    }

    private Integer keyCode(String name) {
        switch (name) {
            case "enter": case "return": return KeyEvent.VK_ENTER;
            case "tab": return KeyEvent.VK_TAB;
            case "esc": case "escape": return KeyEvent.VK_ESCAPE;
            case "space": return KeyEvent.VK_SPACE;
            case "backspace": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del": return KeyEvent.VK_DELETE;
            case "home": return KeyEvent.VK_HOME;
            case "end": return KeyEvent.VK_END;
            case "pageup": return KeyEvent.VK_PAGE_UP;
            case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            case "up": return KeyEvent.VK_UP;
            case "down": return KeyEvent.VK_DOWN;
            case "left": return KeyEvent.VK_LEFT;
            case "right": return KeyEvent.VK_RIGHT;
            case "ctrl": case "control": return KeyEvent.VK_CONTROL;
            case "alt": return KeyEvent.VK_ALT;
            case "shift": return KeyEvent.VK_SHIFT;
            case "win": case "meta": return KeyEvent.VK_WINDOWS;
            case "f1": return KeyEvent.VK_F1;
            case "f2": return KeyEvent.VK_F2;
            case "f3": return KeyEvent.VK_F3;
            case "f4": return KeyEvent.VK_F4;
            case "f5": return KeyEvent.VK_F5;
            case "f6": return KeyEvent.VK_F6;
            case "f7": return KeyEvent.VK_F7;
            case "f8": return KeyEvent.VK_F8;
            case "f9": return KeyEvent.VK_F9;
            case "f10": return KeyEvent.VK_F10;
            case "f11": return KeyEvent.VK_F11;
            case "f12": return KeyEvent.VK_F12;
            default:
                if (name.length() == 1) {
                    int code = KeyEvent.getExtendedKeyCodeForChar(name.charAt(0));
                    // M-UB7：VK_UNDEFINED(0) 非 null，必须按未知键处理（旧实现 key("!") 静默按 0 键返回 ok）
                    return code == KeyEvent.VK_UNDEFINED ? null : code;
                }
                return null;
        }
    }

    private int buttonMask(String button) {
        switch (button == null ? "" : button.toLowerCase()) {
            case "right":  return InputEvent.BUTTON3_DOWN_MASK;
            case "middle": return InputEvent.BUTTON2_DOWN_MASK;
            default:       return InputEvent.BUTTON1_DOWN_MASK;
        }
    }

    private boolean inBounds(int x, int y) {
        return x >= 0 && y >= 0 && x < screenW && y < screenH;
    }

    private Map<String, Object> outOfBounds(Integer x, Integer y) {
        return err("坐标 (" + x + "," + y + ") 超出屏幕范围 " + screenW + "x" + screenH);
    }

    private boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) return false;
        }
        return true;
    }

    private String toPngBase64(BufferedImage img) throws Exception {
        if (maxShotHeight > 0 && img.getHeight() > maxShotHeight) {
            double scale = (double) maxShotHeight / img.getHeight();
            int nw = Math.max(1, (int) Math.round(img.getWidth() * scale));
            BufferedImage scaled = new BufferedImage(nw, maxShotHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, nw, maxShotHeight, null);
            g.dispose();
            img = scaled;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return Base64.getEncoder().encodeToString(bos.toByteArray());
    }

    private Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    private Map<String, Object> err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }

    private Integer intOf(Map<String, Object> in, String k) {
        Object v = in == null ? null : in.get(k);
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return (int) Double.parseDouble(String.valueOf(v).trim()); }
        catch (NumberFormatException e) { return null; }
    }

    private String strOf(Map<String, Object> in, String k, String def) {
        Object v = in == null ? null : in.get(k);
        return v == null ? def : String.valueOf(v);
    }
}
