package cn.tianlong.tlobject.aiagent.desktop;

/**
 * 桌面按键符号映射自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-35）：getExtendedKeyCodeForChar('!') 返回扩展键码，
 * Robot.keyPress 打不出符号；现 Shift 符号映射到「Shift+基础键」。
 *
 * <p>失败退出码 1。
 */
public class DesktopTypeSymbolsSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        check("! → Shift+1", JavaDesktopEngine.shiftBase('!') == '1'
                && JavaDesktopEngine.hasKeyMapping('!'));
        check("@ → Shift+2", JavaDesktopEngine.shiftBase('@') == '2');
        check("# → Shift+3", JavaDesktopEngine.shiftBase('#') == '3');
        check("_ → Shift+-", JavaDesktopEngine.shiftBase('_') == '-');
        check("+ → Shift+=", JavaDesktopEngine.shiftBase('+') == '=');
        check("| → Shift+\\", JavaDesktopEngine.shiftBase('|') == '\\');
        check("\" → Shift+'", JavaDesktopEngine.shiftBase('"') == '\'');
        check("~ → Shift+`", JavaDesktopEngine.shiftBase('~') == '`');

        check("普通字母/数字/空格有映射",
                JavaDesktopEngine.hasKeyMapping('A')
                        && JavaDesktopEngine.hasKeyMapping('1')
                        && JavaDesktopEngine.hasKeyMapping(' '));
        check("非 Shift 符号 shiftBase=0",
                JavaDesktopEngine.shiftBase('A') == 0
                        && JavaDesktopEngine.shiftBase('1') == 0);
        check("中文无映射（引导 paste）", !JavaDesktopEngine.hasKeyMapping('中'));

        System.out.println("[DesktopTypeSymbolsSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
