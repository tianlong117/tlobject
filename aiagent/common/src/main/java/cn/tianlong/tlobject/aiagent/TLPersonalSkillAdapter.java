package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 个人 Skill 适配器：以独立子进程执行 {@code data/{uid}/personal/skills/<slug>/scripts} 下的脚本。
 *
 * <p>不是工厂模块、不注册全局；只实现与 TLBaseSkill 对齐的消息接口（SKILL_VALIDATE / SKILL_EXECUTE /
 * SKILL_GETINFO），由 TLToolExecutor 经 putMsg 直接调用。保护：
 * 脚本必须位于该技能 scripts 目录内（realpath 校验）、仅允许受支持脚本扩展名、解释器白名单、
 * Python 使用 -I -X utf8、环境变量白名单、超时强杀整棵进程树、输出上限。默认需要审批
 * （由执行器按个人 Skill 身份强制触发）。</p>
 */
public class TLPersonalSkillAdapter extends TLBaseModule implements TLAiAgentParamString {

    private final String userId;
    private final String assetId;
    private final long assetVersion;
    private final String functionName;
    private final String description;
    private final Path skillRoot;
    private final Path scriptsDir;
    private String interpreter = "python";
    private int maxExecutionTime = 120;
    private int maxOutputSize = 1024 * 1024;
    /** 额外保留的父进程环境变量（分号分隔，管理员在资产 definition 里显式放行；默认空=只留白名单） */
    private String envWhitelist = "";
    private TLUserToolManager userToolManager;

    public void setUserToolManager(TLUserToolManager manager) {
        this.userToolManager = manager;
    }

    public TLPersonalSkillAdapter(TLObjectFactory factory, TLPersonalAsset asset, Path skillRoot) {
        super("personal_skill_" + asset.assetId, factory);
        this.userId = asset.userId;
        this.assetId = asset.assetId;
        this.assetVersion = asset.version;
        this.functionName = asset.functionName;
        this.description = asset.description != null && !asset.description.isEmpty()
                ? asset.description : asset.functionName;
        this.skillRoot = skillRoot.toAbsolutePath().normalize();
        this.scriptsDir = this.skillRoot.resolve("scripts").normalize();
        if (asset.definition != null) {
            Object v = asset.definition.get("interpreter");
            if (v != null && !String.valueOf(v).trim().isEmpty())
                interpreter = String.valueOf(v).trim();
            Object mt = asset.definition.get("maxExecutionTime");
            if (mt instanceof Number) maxExecutionTime = ((Number) mt).intValue();
            Object mo = asset.definition.get("maxOutputSize");
            if (mo instanceof Number) maxOutputSize = ((Number) mo).intValue();
            // 2026-12-31 审计 M8：个人 Skill 也支持 envWhitelist 逃生口（如依赖 JAVA_HOME/代理/CA 的脚本）
            Object ew = asset.definition.get("envWhitelist");
            if (ew != null && !String.valueOf(ew).trim().isEmpty())
                envWhitelist = String.valueOf(ew).trim();
        }
        if (maxExecutionTime <= 0) maxExecutionTime = 120;
        if (maxOutputSize <= 0) maxOutputSize = 1024 * 1024;
    }

    public String getFunctionName() { return functionName; }
    public String getUserId() { return userId; }
    public String getAssetId() { return assetId; }
    public long getAssetVersion() { return assetVersion; }
    public Path getSkillRoot() { return skillRoot; }
    public String getSkillDescription() { return description; }

    public static Map<String, Object> scriptParameterSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        Map<String, Object> p1 = new LinkedHashMap<>();
        p1.put("type", "string");
        p1.put("description", "脚本文件名或 scripts 下的相对路径（如 translate.py）");
        p1.put("required", true);
        schema.put("script_path", p1);
        Map<String, Object> p2 = new LinkedHashMap<>();
        p2.put("type", "string");
        p2.put("description", "可选，传给脚本的参数（空格分隔，支持引号）");
        schema.put("arguments", p2);
        return schema;
    }

    @Override
    protected TLBaseModule init() {
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        String action = msg == null ? null : msg.getAction();
        try {
            if (SKILL_VALIDATE.equals(action)) return validateInput(msg);
            if (SKILL_EXECUTE.equals(action)) return execute(msg);
            if (SKILL_GETINFO.equals(action)) {
                return createMsg()
                        .setParam(AI_P_SKILLNAME, functionName)
                        .setParam(AI_P_SKILLDESCRIPTION, description)
                        .setParam(AI_P_SKILLPARAMS, scriptParameterSchema());
            }
            return null;
        } catch (Throwable t) {
            try {
                putLog("Personal skill execute error: " + t, LogLevel.ERROR);
            } catch (Throwable ignored) {}
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Skill internal error: "
                            + t.getClass().getSimpleName() + "（详见日志）");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> inputOf(TLMsg msg) {
        Map<String, Object> input = msg.getMapParam(AI_P_SKILLINPUT, null);
        if (input == null || input.isEmpty()) {
            input = new LinkedHashMap<>();
            if (msg.containsParam("script_path"))
                input.put("script_path", msg.getStringParam("script_path", ""));
            if (msg.containsParam("arguments"))
                input.put("arguments", msg.getStringParam("arguments", ""));
        }
        return input;
    }

    private static String asString(Object raw, String def) {
        if (raw == null) return def;
        if (raw instanceof String) return (String) raw;
        return String.valueOf(raw);
    }

    private TLMsg validateInput(TLMsg msg) {
        Map<String, Object> input = inputOf(msg);
        String scriptPath = asString(input.get("script_path"), "").trim();
        if (scriptPath.isEmpty())
            return createMsg().setParam(RESULT, false).setParam("error", "缺少必填参数: script_path");
        if (scriptPath.contains(" ") || scriptPath.contains("\"") || scriptPath.contains("'"))
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "script_path 必须是脚本文件名，不是 shell 命令");
        Object args = input.get("arguments");
        if (args != null && !(args instanceof String))
            return createMsg().setParam(RESULT, false)
                    .setParam("error", "参数 arguments 类型应为 string");
        return createMsg().setParam(RESULT, true);
    }

    @SuppressWarnings("unchecked")
    private TLMsg execute(TLMsg msg) {
        if (userToolManager != null) {
            String gateErr = userToolManager.validatePersonalCall(userId, assetId,
                    assetVersion, TLUserToolService.KIND_SKILL);
            if (gateErr != null) return failOutput("Error: " + gateErr);
        }
        Map<String, Object> input = inputOf(msg);
        String scriptPath = asString(input.get("script_path"), "").trim();
        String arguments = asString(input.get("arguments"), "");
        if (scriptPath.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: script_path is required");
        }
        if (scriptPath.contains(" ") || scriptPath.contains("\"") || scriptPath.contains("'")) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: script_path must be a script file name, not a shell command. "
                            + availableScriptsHint());
        }
        try {
            Path realRoot = TLUserWorkspace.realPath(scriptsDir);
            Path candidate = scriptsDir.resolve(scriptPath).normalize().toAbsolutePath();
            Path resolved = TLUserWorkspace.realPath(candidate);
            if (!resolved.startsWith(realRoot)) {
                return failOutput("Error: script path is outside allowed directory: " + realRoot);
            }
            // 只允许受支持脚本扩展名的直接子文件（与公共脚本技能同一套白名单）
            List<Path> usable = TLToolManager.findUsableScripts(scriptsDir);
            boolean allowed = false;
            for (Path p : usable) {
                try {
                    if (TLUserWorkspace.realPath(p).equals(resolved)) { allowed = true; break; }
                } catch (Exception ignored) {}
            }
            if (!allowed) {
                return failOutput("Error: script not found or unsupported type: " + scriptPath
                        + ". " + availableScriptsHint());
            }
            if (!Files.isRegularFile(resolved)) {
                return failOutput("Error: not a file: " + scriptPath);
            }
            return executeScript(resolved, arguments, msg);
        } catch (InvalidPathException e) {
            return failOutput("Error: invalid script_path '" + scriptPath + "'. " + availableScriptsHint());
        } catch (Exception | java.io.IOError e) {
            return failOutput("Execution error: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    private TLMsg failOutput(String text) {
        return createMsg().setParam(RESULT, false).setParam(AI_P_SKILLOUTPUT, text);
    }

    private String availableScriptsHint() {
        try {
            List<Path> scripts = TLToolManager.findUsableScripts(scriptsDir);
            if (scripts.isEmpty()) return "";
            List<String> names = new ArrayList<>();
            for (Path p : scripts) names.add(p.getFileName().toString());
            Collections.sort(names);
            if (names.size() > 20) names = names.subList(0, 20);
            return "Available scripts: " + String.join(", ", names);
        } catch (Exception e) {
            return "";
        }
    }

    private static List<String> splitArguments(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private String effectiveInterpreter(Path script) {
        String byExt = TLToolManager.interpreterFor(script);
        // 若配置了显式解释器且与扩展名推断不同，仍以扩展名为准防止用 python 跑任意文件；
        // 但配置解释器可作为同族 python 变体（python/python3）使用。
        if (interpreter != null && !interpreter.isEmpty()) {
            String interp = interpreter.trim();
            if ("python".equalsIgnoreCase(byExt) && (interp.equalsIgnoreCase("python")
                    || interp.equalsIgnoreCase("python3")))
                return interp;
        }
        return byExt;
    }

    private TLMsg executeScript(Path scriptPath, String arguments, TLMsg msg) {
        String interp = effectiveInterpreter(scriptPath);
        List<String> cmdList = new ArrayList<>();
        cmdList.add(interp);
        boolean isPython = TLSubprocessEnv.isPythonCommand(interp);
        if (isPython) {
            // 与 code_execution 同口径：-I 隔离 + -X utf8（-I 会忽略 PYTHONIOENCODING，所以 -X utf8 必须）
            cmdList.add("-I");
            cmdList.add("-X");
            cmdList.add("utf8");
        }
        cmdList.add(scriptPath.toString());
        for (String a : splitArguments(arguments == null ? "" : arguments.trim())) cmdList.add(a);
        Process process = null;
        Thread owner = null;
        String scope = sessionScopeOf(msg);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmdList);
            pb.redirectErrorStream(true);
            pb.directory(skillRoot.toFile());
            TLSubprocessEnv.applyWhitelist(pb, envWhitelist);
            if (isPython) pb.environment().put("PYTHONIOENCODING", "utf-8");
            long scopeEpoch = TLProcessRegistry.scopeEpoch(scope);   // 2026-12-31：start 前捕获代次
            process = pb.start();
            owner = Thread.currentThread();
            TLProcessRegistry.register(owner, process);
            TLProcessRegistry.register(scope, process, scopeEpoch);
            final Process p = process;
            StringBuffer output = new StringBuffer();
            Thread drainer = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    int totalBytes = 0;
                    boolean truncated = false;
                    while ((line = reader.readLine()) != null) {
                        if (truncated) continue;
                        totalBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
                        if (totalBytes > maxOutputSize) {
                            truncated = true;
                            output.append("\n...(output truncated)");
                        } else {
                            output.append(line).append("\n");
                        }
                    }
                } catch (IOException ignored) {}
            }, "personal-skill-output-drainer");
            drainer.setDaemon(true);
            drainer.start();

            boolean finished = process.waitFor(maxExecutionTime, TimeUnit.SECONDS);
            if (!finished) {
                TLProcessRegistry.destroyTree(process);
                drainer.join(2000);
                return failOutput("Script execution timeout (" + maxExecutionTime + "s)");
            }
            drainer.join(2000);
            int exitCode = process.exitValue();
            String result = output.length() > 0 ? output.toString() : "(no output)";
            TLMsg resultMsg = createMsg()
                    .setParam(RESULT, exitCode == 0)
                    .setParam(AI_P_SKILLOUTPUT, exitCode == 0
                            ? result : ("Script failed with exit code " + exitCode + "\n" + result))
                    .setParam("exitCode", exitCode)
                    .setParam("script", scriptPath.toString());
            return resultMsg;
        } catch (IOException e) {
            return failOutput("Script execution failed: " + e.getMessage()
                    + "\nMake sure '" + interp + "' is installed and available in PATH.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null && process.isAlive()) TLProcessRegistry.destroyTree(process);
            return failOutput("Execution interrupted");
        } finally {
            if (process != null && process.isAlive()) TLProcessRegistry.destroyTree(process);
            if (process != null && owner != null) {
                TLProcessRegistry.unregister(owner, process);
                TLProcessRegistry.unregister(scope, process);
            }
        }
    }

    /** 子进程登记用的会话 scope（优先 systemArgs；缺省空 = 不按会话登记） */
    private static String sessionScopeOf(TLMsg msg) {
        if (msg == null) return "";
        Object v = msg.getSystemParam("sessionId", null);
        if (v == null) v = msg.getParam("sessionId");
        String s = v == null ? "" : String.valueOf(v).trim();
        return "null".equals(s) ? "" : s;
    }
}
