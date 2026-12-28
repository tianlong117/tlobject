package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLBaseSkill;
import cn.tianlong.tlobject.aiagent.TLProcessRegistry;
import cn.tianlong.tlobject.aiagent.TLUserWorkspace;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 代码执行Skill。允许LLM在本地子进程中执行代码片段（宿主用户权限，<b>不是 OS 级沙箱</b>）。
 * 函数名: code_execution
 * 支持Python (需安装)；JavaScript 默认禁用（enableJavaScript=true 时用内建引擎执行，
 * 但 engine.eval 跑在 agent 自己的 JVM 里，没有进程隔离）。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLCodeExecutionSkill extends TLBaseSkill {
    /** 工具策略声明（守卫集中化；配置 pathArgs/networkArgs/risk/domain 可覆盖） */
    @Override
    protected cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec declaredToolPolicy() {
        return cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.of(
                cn.tianlong.tlobject.aiagent.policy.ToolPolicySpec.RISK_EXEC,
                null, null);
    }


    /** 最大执行时间（秒） */
    private int maxExecutionTime = 30;
    /** 最大输出大小 */
    private int maxOutputSize = 1024 * 100; // 100KB
    /**
     * workspaceMode=true：Python 子进程 CWD 设为 workspace/{userId}（按需创建），
     * 脚本里的相对路径读写落在用户工作区；临时脚本文件本身仍在系统临时目录。
     * 默认 false = 旧行为（继承本进程 CWD）。
     */
    private boolean workspaceMode = false;

    /**
     * 是否允许 JavaScript（默认 false）。
     * <p>JDK 17 已移除 Nashorn；即使部署自行补上 GraalJS，{@code engine.eval()} 也在
     * agent 自己的 JVM 进程内执行，没有进程隔离（可触达宿主内存、线程与 classpath）。
     * 需要执行 .js 文件时用 run_script（外部 node 子进程），不要走这里。</p>
     */
    private boolean enableJavaScript = false;

    /**
     * 子进程额外保留的环境变量名（分号分隔，大小写不敏感）。
     * <p>默认只保留 OS 运行必需项与 locale（见 {@link #BASE_KEEP_ENV}），其余全部清空——
     * 父进程环境里的 API Key / token 不应该被模型生成的代码用 {@code os.environ} 读走。
     * 某些脚本依赖自定义变量时用 {@code envWhitelist="MY_VAR;OTHER_VAR"} 显式放行；
     * 注意 {@code -I} 模式下 PYTHONPATH 等 PYTHON* 变量即使放行也不生效（隔离特性）。</p>
     */
    private String envWhitelist = "";

    /** 子进程保留的最小环境变量集合；不在其中的一律清空。 */
    private static final String[] BASE_KEEP_ENV = {
            "PATH", "SystemRoot", "WINDIR", "TEMP", "TMP", "USERPROFILE",
            "HOMEDRIVE", "HOMEPATH", "HOME", "COMSPEC", "PATHEXT", "OS",
            "LANG", "LC_ALL", "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "TZ"
    };

    public TLCodeExecutionSkill() {
        super();
    }

    public TLCodeExecutionSkill(String name) {
        super(name);
    }

    public TLCodeExecutionSkill(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();

        // 每次解析都从默认值开始，避免重复调用 setModuleParams 时旧值残留。
        // 注意：框架 reloadConfig 只 putAll 合并 params、不清理已删除的 key，
        // 从 XML 删掉 enableJavaScript 后热重载仍会保留旧值（与普通模块一致，重启生效）。
        maxExecutionTime = 30;
        maxOutputSize = 1024 * 100;
        workspaceMode = false;
        enableJavaScript = false;
        envWhitelist = "";

        // 先解析 params，再设默认描述/schema：enableJavaScript 影响描述与 language 枚举。
        if (params != null) {
            if (params.get("maxExecutionTime") != null) {
                try { maxExecutionTime = Integer.parseInt(params.get("maxExecutionTime")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("maxOutputSize") != null) {
                try { maxOutputSize = Integer.parseInt(params.get("maxOutputSize")); }
                catch (NumberFormatException ignored) {}
            }
            if (params.get("workspaceMode") != null)
                workspaceMode = Boolean.parseBoolean(params.get("workspaceMode"));
            if (params.get("enableJavaScript") != null)
                enableJavaScript = Boolean.parseBoolean(params.get("enableJavaScript"));
            if (params.get("envWhitelist") != null)
                envWhitelist = params.get("envWhitelist");
        }

        if (skillName == null || skillName.isEmpty())
            skillName = "code_execution";
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Execute code snippets in a local subprocess with the host user's permissions "
                    + "(not an OS-level sandbox). Supports Python (via python3 command)"
                    + (enableJavaScript ? " and JavaScript (built-in ScriptEngine, in-process)" : "")
                    + ". Python stdout/stderr is UTF-8; when reading files, pass the correct encoding "
                    + "to open() (e.g. encoding='gbk' for GBK files).";

        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> langProp = new LinkedHashMap<>();
            langProp.put("type", "string");
            langProp.put("description", "Programming language: python"
                    + (enableJavaScript ? " or javascript" : " (JavaScript is disabled in this deployment)")
                    + ". Do NOT put the script body here.");
            langProp.put("enum", enableJavaScript
                    ? new String[]{"python", "javascript"} : new String[]{"python"});
            langProp.put("required", true);
            parameterSchema.put("language", langProp);

            Map<String, Object> codeProp = new LinkedHashMap<>();
            codeProp.put("type", "string");
            codeProp.put("description", "The full script body to execute (required). "
                    + "Put the script in `code`, not in `language`.");
            codeProp.put("required", true);
            parameterSchema.put("code", codeProp);
        }
    }

    /**
     * 清空继承的父进程环境，只保留白名单变量。
     * <p>Windows 上变量名大小写不敏感，统一按小写比较；POSIX 上多匹配几个大小写变体
     * 也无害（不存在的 key 不会被保留）。</p>
     */
    private void applyEnvWhitelist(ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        java.util.Set<String> keep = new java.util.HashSet<>();
        for (String k : BASE_KEEP_ENV) keep.add(k.toLowerCase(java.util.Locale.ROOT));
        if (envWhitelist != null && !envWhitelist.isEmpty()) {
            for (String k : envWhitelist.split(";")) {
                k = k.trim();
                if (!k.isEmpty()) keep.add(k.toLowerCase(java.util.Locale.ROOT));
            }
        }
        Map<String, String> kept = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey() != null && keep.contains(e.getKey().toLowerCase(java.util.Locale.ROOT)))
                kept.put(e.getKey(), e.getValue());
        }
        env.clear();
        env.putAll(kept);
    }

    @Override
    @SuppressWarnings("unchecked")
    protected TLMsg execute(Object fromWho, TLMsg msg) {
        Map<String, Object> input = (Map<String, Object>) msg.getMapParam(AI_P_SKILLINPUT, new LinkedHashMap<>());
        if (input.isEmpty()) {
            input = new LinkedHashMap<>();
            if (msg.containsParam("language")) input.put("language", msg.getStringParam("language", "python"));
            if (msg.containsParam("code")) input.put("code", msg.getStringParam("code", ""));
        }

        // asString（非 (String) 强转）：LLM 发数字/布尔时 Gson 解析为 Double/Boolean，强转 CCE 会逃出
        // execute 经框架异常链（无 exceptionHandler 时 moduleFactory.shutdown(-1)）终止整个应用
        String language = asString(input.getOrDefault("language", "python"), "python");
        String code = asString(input.getOrDefault("code", ""), "");

        if (code.isEmpty()) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Error: code is required");
        }

        try {
            switch (language.toLowerCase()) {
                case "python":
                    return executePython(code, msg);
                case "javascript":
                case "js":
                    if (!enableJavaScript)
                        return createMsg().setParam(RESULT, false)
                                .setParam(AI_P_SKILLOUTPUT, "JavaScript execution is disabled "
                                        + "(enableJavaScript=false, the default): the built-in engine runs "
                                        + "inside the agent JVM without process isolation. Use Python, or "
                                        + "the run_script skill for an existing .js file.");
                    return executeJavaScript(code);
                default:
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Unsupported language: " + language);
            }
        } catch (Exception e) {
            putLog("Code Execution error: " + e.toString(), LogLevel.ERROR);
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Execution error: " + e.getMessage());
        }
    }

    /** 探测结果缓存：每次执行都起一个 `python3 --version` 子进程是纯开销（几十~几百 ms） */
    private volatile String cachedPythonCommand = null;

    /**
     * 查找可用的Python命令（优先python3，不可用时回退python），结果缓存。
     */
    private String findPythonCommand() {
        String cached = cachedPythonCommand;
        if (cached != null) return cached;
        synchronized (this) {
            if (cachedPythonCommand != null) return cachedPythonCommand;
            String cmd = "python";
            // 先尝试python3
            try {
                Process p = new ProcessBuilder("python3", "--version").start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    cmd = "python3";
                } else {
                    p.destroyForcibly();   // 探测失败/超时：别留下僵进程
                }
            } catch (Exception ignored) {}
            // 回退到python（Windows通常用python）
            cachedPythonCommand = cmd;
            return cmd;
        }
    }

    /**
     * 通过子进程执行Python代码。
     * workspaceMode=true 时子进程工作目录切到 workspace/{userId}（临时脚本仍放系统临时目录）。
     */
    private TLMsg executePython(String code, TLMsg msg) {
        File tempFile = null;
        try {
            // 将代码写入临时文件（固定 UTF-8）：Python 3 按 UTF-8 解析源码，
            // 不能依赖 JVM 默认字符集——无 -Dfile.encoding=UTF-8 时 Windows 默认 GBK，
            // 含中文的脚本会被 Python 当成非法 UTF-8 而 SyntaxError。
            tempFile = File.createTempFile("tl_ai_py_", ".py");
            Files.writeString(tempFile.toPath(), code, StandardCharsets.UTF_8);

            // 兼容Windows (python) 和 Linux/Mac (python3)
            String pythonCmd = findPythonCommand();
            // 隔离与编码：
            // - -I：隔离模式，忽略 PYTHON* 环境变量与用户 site（PYTHONPATH 注入不生效）；
            // - -X utf8：强制 UTF-8 模式。注意 -I 同时忽略 PYTHONIOENCODING（实测 stdout
            //   会退回 gbk），所以必须用命令行开关保证 stdio 编码；
            // - 不要加 -S：site 不加载会让 site-packages 从 sys.path 消失，
            //   requests/pandas 等第三方库全部 import 失败。
            ProcessBuilder pb = new ProcessBuilder(pythonCmd, "-I", "-X", "utf8",
                    tempFile.getAbsolutePath());
            pb.redirectErrorStream(true);
            // 环境变量白名单：清空父进程环境（可能含 API Key/token），只留 OS 必需项与 locale。
            // 需要额外变量时用 envWhitelist 参数显式放行。
            applyEnvWhitelist(pb);
            // -I 下 PYTHONIOENCODING 对主进程无效；保留是给脚本派生出的普通 python 子进程继承。
            // 它只影响 stdio，不改变 open() 的文件编码；GBK 文章仍由脚本用 encoding='gbk' 读取。
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            if (workspaceMode) {
                // 用户工作区作为子进程 CWD：脚本的相对路径读写不落到应用启动目录。
                // 创建失败必须 fail-closed 并如实报告——把不存在的目录交给 pb.start() 会
                // 抛 IOException，被下面的通用 catch 伪装成"Python 未安装"。
                Path ws = TLUserWorkspace.userRoot(msg);
                try {
                    Files.createDirectories(ws);
                } catch (IOException e) {
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Cannot create user workspace: " + ws
                                    + " (" + e.getMessage() + ")");
                }
                if (!Files.isDirectory(ws)) {
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Cannot create user workspace: " + ws);
                }
                pb.directory(ws.toFile());
            }

            Process process = pb.start();
            Thread owner = Thread.currentThread();
            TLProcessRegistry.register(owner, process);   // C：登记进程，供 stopChat 强杀
            final StringBuilder output = new StringBuilder();
            final boolean[] truncated = {false};

            // 必须边跑边读：输出超过管道缓冲（Windows 64KB）时子进程会阻塞在 print()，
            // 先 waitFor 再读会等不到进程退出——脚本早就打印完了也要等到超时，输出全丢。
            // （ScriptExecution / Browser 都有 drainer，这里此前漏了）
            Thread drainer = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        boolean over;
                        synchronized (output) {
                            over = output.length() + line.length() > maxOutputSize;
                            if (!over) output.append(line).append("\n");
                        }
                        if (over) truncated[0] = true;   // 继续排空管道，不能让子进程阻塞
                    }
                } catch (IOException ignored) {
                }
            }, "py-exec-drain");
            drainer.setDaemon(true);
            drainer.start();

            try {
                boolean finished = process.waitFor(maxExecutionTime, TimeUnit.SECONDS);
                if (!finished) {
                    // 先杀整棵树再收尾：只杀直接子进程会留下脚本 fork 出去的孤儿；
                    // descendants 必须在父进程死之前枚举。drainer 读到 EOF 才能退出。
                    TLProcessRegistry.destroyTree(process);
                    drainer.join(1000);
                    return createMsg().setParam(RESULT, false)
                            .setParam(AI_P_SKILLOUTPUT, "Execution timeout (" + maxExecutionTime + "s)");
                }
                // 进程已退出：drainer 读到 EOF 即结束，join 保证输出完整
                drainer.join(2000);

                int exitCode = process.exitValue();
                String result;
                synchronized (output) {
                    result = output.length() > 0 ? output.toString() : "(no output)";
                }
                if (truncated[0]) result += "\n...(output truncated)";
                putLog("Python executed, exit code: " + exitCode, LogLevel.DEBUG);

                return createMsg().setParam(RESULT, exitCode == 0)
                        .setParam(AI_P_SKILLOUTPUT, "Exit code: " + exitCode + "\n" + result)
                        .setParam("exitCode", exitCode);
            } finally {
                // 超时 / 被 /stop interrupt / 任何异常：进程仍存活则强杀整棵树，避免泄漏；再注销
                if (process.isAlive()) TLProcessRegistry.destroyTree(process);
                TLProcessRegistry.unregister(owner, process);
            }
        } catch (IOException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Python execution failed: " + e.getMessage()
                            + "\nMake sure python or python3 is installed and available in PATH.");
        } catch (InterruptedException e) {
            // 被 /stop 中断：进程已在上面的 finally 中强杀，这里只需复位中断标志并返回
            Thread.currentThread().interrupt();
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "Execution interrupted");
        } finally {
            // 兜底删除：超时/中断/IO异常/建进程失败等所有路径都覆盖（原先只在成功与超时分支删）
            if (tempFile != null) {
                try { tempFile.delete(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * 通过Java ScriptEngine执行JavaScript。
     * <p>每次新建 ScriptEngine 是**故意的**：JSR-223 的 ScriptEngine 非线程安全，
     * 池化/单例必须自己加锁（eval 会改引擎内部状态）。此处选择"慢但正确"，
     * 不要为了性能改成 shared 单例。</p>
     */
    /** JS 执行超时：同步 engine.eval 的 while(true) 会永久占线程（Future + 中断兜底） */
    private static final long JS_TIMEOUT_SECONDS = 30L;

    /** 同时在跑的 JS 执行上限：eval 不响应中断，超时线程只能等它自己结束 */
    private static final java.util.concurrent.Semaphore JS_SLOTS =
            new java.util.concurrent.Semaphore(2);
    /** 已超时但线程仍未退出的数量（泄漏线程） */
    private static final java.util.concurrent.atomic.AtomicInteger jsLeaked =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 泄漏达到上限后熔断，避免 while(true) 反复执行占满 CPU */
    private static final int JS_LEAK_CIRCUIT_BREAKER = 4;

    /**
     * 在独立 daemon 线程执行，超时取消并返回 TimeoutException。
     * JSR-223 引擎可能不响应 interrupt，但调用方不再被永久阻塞；超时线程计入泄漏
     * （线程真正退出时归还计数），超过上限熔断。
     */
    static String evalWithTimeout(java.util.concurrent.Callable<String> task, long timeoutSeconds)
            throws Exception {
        if (jsLeaked.get() >= JS_LEAK_CIRCUIT_BREAKER) {
            throw new IllegalStateException(
                    "JavaScript 引擎已有 " + jsLeaked.get() + " 个超时执行未退出（eval 不响应中断），"
                            + "为避免占满 CPU 暂时拒绝新的 JavaScript 执行，请改用 python/bash 技能");
        }
        if (!JS_SLOTS.tryAcquire()) {
            throw new IllegalStateException("并发 JavaScript 执行已达上限（2），请稍后重试");
        }
        java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "js-eval");
                    t.setDaemon(true);
                    return t;
                });
        // 0=running, 1=finished, 2=timedOut, 3=timedOut并已退出（用于归还泄漏计数）
        java.util.concurrent.atomic.AtomicInteger state =
                new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.Future<String> f = ex.submit(() -> {
            try {
                return task.call();
            } finally {
                if (state.compareAndSet(2, 3)) jsLeaked.updateAndGet(v -> Math.max(0, v - 1));
                else state.compareAndSet(0, 1);
            }
        });
        try {
            return f.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            if (state.compareAndSet(0, 2)) jsLeaked.incrementAndGet();
            f.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            // /stop 中断：与超时同口径——取消 Future 并登记泄漏（eval 不响应中断时线程仍存活），
            // 否则泄漏计数与并发上限可被反复中断绕过
            if (state.compareAndSet(0, 2)) jsLeaked.incrementAndGet();
            f.cancel(true);
            throw e;
        } finally {
            ex.shutdownNow();
            JS_SLOTS.release();
        }
    }

    private TLMsg executeJavaScript(String code) {
        try {
            String output = evalWithTimeout(() -> {
                ScriptEngineManager manager = new ScriptEngineManager();
                ScriptEngine engine = manager.getEngineByName("JavaScript");
                if (engine == null) {
                    // 尝试GraalJS
                    engine = manager.getEngineByName("graal.js");
                }
                if (engine == null) return null;

                // 捕获stdout
                StringWriter outputWriter = new StringWriter();
                engine.getContext().setWriter(outputWriter);
                engine.getContext().setErrorWriter(outputWriter);

                Object evalResult = engine.eval(code);
                String stdout = outputWriter.toString();

                StringBuilder result = new StringBuilder();
                if (!stdout.isEmpty()) {
                    result.append(stdout).append("\n");
                }
                if (evalResult != null) {
                    result.append("=> ").append(evalResult.toString());
                }
                if (result.length() == 0) {
                    result.append("(no output)");
                }
                return result.toString();
            }, JS_TIMEOUT_SECONDS);

            if (output == null) {
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_SKILLOUTPUT, "JavaScript engine not available. Install GraalVM or Nashorn.");
            }
            return createMsg().setParam(RESULT, true).setParam(AI_P_SKILLOUTPUT, output);
        } catch (java.util.concurrent.TimeoutException e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "JavaScript execution timeout ("
                            + JS_TIMEOUT_SECONDS + "s)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "JavaScript execution interrupted");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "JavaScript error: " + cause.getMessage());
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false)
                    .setParam(AI_P_SKILLOUTPUT, "JavaScript error: " + e.getMessage());
        }
    }
}
