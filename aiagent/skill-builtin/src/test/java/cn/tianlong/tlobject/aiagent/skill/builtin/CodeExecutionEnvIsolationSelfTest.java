package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * code_execution 环境隔离自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-11 外部评估第一层止血）：旧实现直接继承父进程全部环境变量，
 * 模型生成的代码可用 {@code os.environ} 读走 API Key/token；且超时只杀直接子进程。
 * 本自测覆盖：</p>
 * <ol>
 *   <li>{@code -I} 隔离模式生效（PYTHON* 注入不生效）；</li>
 *   <li>{@code -X utf8} 生效（-I 会忽略 PYTHONIOENCODING，编码必须靠命令行开关）；</li>
 *   <li>非白名单环境变量在子进程不可见，PATH 保留；</li>
 *   <li>JavaScript 默认禁用（enableJavaScript=false）。</li>
 * </ol>
 *
 * <p>失败退出码 1。</p>
 */
public class CodeExecutionEnvIsolationSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        // 找一个父进程里存在、但不在白名单里的变量，验证它被子进程清掉
        // （2026-12-31：USER 已加入白名单（POSIX 常用非机密变量），候选去掉 USER/LOGNAME）
        String marker = firstPresent("USERNAME", "COMPUTERNAME", "HOSTNAME");

        String py = "import os,sys\n"
                + "print('ISOLATED=' + str(sys.flags.isolated))\n"
                + "print('STDOUT=' + (sys.stdout.encoding or ''))\n"
                + "print('IOENC=' + os.environ.get('PYTHONIOENCODING','MISSING'))\n"
                + "print('PATH=' + ('YES' if os.environ.get('PATH') else 'NO'))\n";
        if (marker != null)
            py += "print('MARKER=' + os.environ.get('" + marker + "','MISSING'))\n";

        String out = runPython(py);
        check("-I 隔离模式生效（sys.flags.isolated=1）", out.contains("ISOLATED=1"), out);
        check("-X utf8 生效（stdout 编码 utf-8）", lower(out).contains("stdout=utf-8"), out);
        check("PYTHONIOENCODING=utf-8 已设置（供子进程继承）", out.contains("IOENC=utf-8"), out);
        check("PATH 保留（解释器/子进程可用）", out.contains("PATH=YES"), out);
        if (marker != null)
            check("非白名单环境变量 " + marker + " 已清空", out.contains("MARKER=MISSING"), out);

        // JavaScript 默认禁用：不能因为 engine 碰巧存在就把 JVM 进程权限交给模型代码
        TestSkill skill = new TestSkill();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("language", "javascript");
        input.put("code", "1+1");
        TLMsg r = skill.execute(null, skill.createMsg().setParam(AI_P_SKILLINPUT, input));
        String msg = r == null ? "" : r.getStringParam(AI_P_SKILLOUTPUT, "");
        boolean rejected = r != null && !r.parseBoolean(RESULT, false);
        check("JavaScript 默认禁用（RESULT=false 且提示 disabled）",
                rejected && lower(msg).contains("disabled"), msg);

        System.out.println("========================================");
        System.out.println("CodeExecutionEnvIsolationSelfTest: passed=" + passed + ", failed=" + failed);
        System.out.println("RESULT: " + (failed == 0 ? "PASS" : "FAIL"));
        if (failed > 0) System.exit(1);
    }

    private static String runPython(String code) {
        TestSkill skill = new TestSkill();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("language", "python");
        input.put("code", code);
        TLMsg r = skill.execute(null, skill.createMsg().setParam(AI_P_SKILLINPUT, input));
        String out = r == null ? "" : r.getStringParam(AI_P_SKILLOUTPUT, "");
        System.out.println("[output] " + out.replace("\r", "\\r").replace("\n", "\\n"));
        return out;
    }

    private static String firstPresent(String... names) {
        for (String n : names) {
            String v = System.getenv(n);
            if (v != null && !v.isEmpty()) return n;
        }
        return null;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + detail);
        }
    }

    /** 屏蔽日志依赖：技能未走工厂初始化，putLog 访问 log 配置会 NPE */
    static class TestSkill extends TLCodeExecutionSkill {
        TestSkill() { super("codeExecEnvIsolationSelfTest"); }

        @Override
        public void putLog(String content, LogLevel logLevel) { /* 自测静默 */ }
    }
}
