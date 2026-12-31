package cn.tianlong.tlobject.aiagent;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 外部子进程环境变量白名单与 Python 解释器识别的共享工具（2026-12-30 审计）。
 *
 * <p>此前 code_execution / 个人 Skill / run_script 三个能跑 Python 的入口各自实现隔离：
 * code_execution 与个人 Skill 有白名单 + {@code -I -X utf8}，run_script 直接继承父进程全部
 * 环境变量（API Key / token 可被脚本 {@code os.environ} 读走），且解释器判定区分大小写
 * （{@code Python3} 不设 PYTHONIOENCODING）。现统一到本类，消除口径漂移。</p>
 */
public final class TLSubprocessEnv {

    private TLSubprocessEnv() { }

    /** 子进程保留的最小环境变量集合；不在其中的一律清空。
     *  2026-12-31 审计 M8：
     *  - 补齐常用非机密运行变量：Windows APPDATA/SystemDrive/ProgramFiles/ProgramData、
     *    POSIX TMPDIR/USER/TERM/LC_CTYPE、JAVA_HOME（依赖它们的脚本不再直接失败）；
     *  - 移除 LD_LIBRARY_PATH/DYLD_LIBRARY_PATH：它们是动态库搜索路径，父进程被注入时
     *    会让子进程加载非受信目录的 .so/.dylib；确有需要由 envWhitelist 显式放行；
     *  - 代理/自签 CA 相关变量（HTTP_PROXY/HTTPS_PROXY/NO_PROXY/SSL_CERT_FILE 等）维持
     *    2026-12-30 的默认清除（防模型生成代码改道网络/信任源），需要时用 envWhitelist。 */
    private static final String[] BASE_KEEP_ENV = {
            "PATH", "SystemRoot", "WINDIR", "TEMP", "TMP", "TMPDIR", "USERPROFILE",
            "HOMEDRIVE", "HOMEPATH", "HOME", "USER", "COMSPEC", "PATHEXT", "OS",
            "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ",
            "LOCALAPPDATA", "APPDATA", "SystemDrive", "ProgramFiles", "ProgramData",
            "JAVA_HOME"
    };

    /**
     * 清空继承的父进程环境，只保留白名单变量。
     * <p>Windows 上变量名大小写不敏感，统一按小写比较；POSIX 上多匹配几个大小写变体也无害。</p>
     *
     * @param envWhitelist 额外保留的变量名（分号分隔，可空）
     */
    public static void applyWhitelist(ProcessBuilder pb, String envWhitelist) {
        if (pb == null) return;
        Set<String> keep = new HashSet<>();
        for (String k : BASE_KEEP_ENV) keep.add(k.toLowerCase(Locale.ROOT));
        if (envWhitelist != null && !envWhitelist.isEmpty()) {
            for (String k : envWhitelist.split(";")) {
                k = k.trim();
                if (!k.isEmpty()) keep.add(k.toLowerCase(Locale.ROOT));
            }
        }
        Map<String, String> env = pb.environment();
        Map<String, String> kept = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey() != null && keep.contains(e.getKey().toLowerCase(Locale.ROOT)))
                kept.put(e.getKey(), e.getValue());
        }
        env.clear();
        env.putAll(kept);
    }

    /**
     * 解释器命令是否 Python 变体（python / python3 / python3.13 / python.exe / 完整路径 / Python3…，
     * 以及 Windows 的 py / py.exe / pyw / pyw.exe 启动器）。
     * 大小写不敏感（Windows 常见 {@code Python3}），只取命令的 basename 判断。
     * 2026-12-31 审计 N1/M8：旧实现只认 python 前缀，Windows 常用的 {@code py -3} 启动器
     * 拿不到 -I（用户 site-packages 隔离）与 -X utf8（GBK 中文乱码）。
     */
    public static boolean isPythonCommand(String interpreter) {
        if (interpreter == null) return false;
        String s = interpreter.trim();
        if (s.isEmpty()) return false;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\""))
            s = s.substring(1, s.length() - 1).trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        String base = s.toLowerCase(Locale.ROOT);
        if (base.startsWith("python")) return true;
        return "py".equals(base) || "py.exe".equals(base)
                || "pyw".equals(base) || "pyw.exe".equals(base);
    }
}
