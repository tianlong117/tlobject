package cn.tianlong.tlobject.aiagent.desktop;

/**
 * 桌面滚动方向自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-34）：工具 schema/文档/默认值都约定"正=上滚"，
 * 但 JDK {@code Robot.mouseWheel} 正值向下滚；旧实现原样透传，模型说上滚实际下滚。
 *
 * <p>失败退出码 1。
 */
public class DesktopWheelDirectionSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        check("正数（上滚）→ Robot 负值", JavaDesktopEngine.toRobotWheel(3) == -3);
        check("负数（下滚）→ Robot 正值", JavaDesktopEngine.toRobotWheel(-2) == 2);
        check("0 保持 0", JavaDesktopEngine.toRobotWheel(0) == 0);
        System.out.println("[DesktopWheelDirectionSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
