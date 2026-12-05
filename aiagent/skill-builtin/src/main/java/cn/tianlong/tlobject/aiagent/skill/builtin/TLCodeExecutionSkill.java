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
 * 代码执行Skill。允许LLM在沙箱环境中执行代码片段。
 * 函数名: code_execution
 * 支持Python (需安装) 和 JavaScript (内建Nashorn/GraalVM)。
 *
 * 创建日期：2026/7/4
 * 作者:tianlong
 */
public class TLCodeExecutionSkill extends TLBaseSkill {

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
        if (skillName == null || skillName.isEmpty())
            skillName = "code_execution";
        if (skillDescription == null || skillDescription.isEmpty())
            skillDescription = "Execute code snippets in a sandboxed environment. Supports Python (via python3 command) "
                    + "and JavaScript (via built-in ScriptEngine). Python stdout/stderr is UTF-8; when reading files, "
                    + "pass the correct encoding to open() (e.g. encoding='gbk' for GBK files).";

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
        }

        if (parameterSchema == null || parameterSchema.isEmpty()) {
            parameterSchema = new LinkedHashMap<>();
            Map<String, Object> langProp = new LinkedHashMap<>();
            langProp.put("type", "string");
            langProp.put("description", "Programming language: python or javascript. "
                    + "Do NOT put the script body here.");
            langProp.put("enum", new String[]{"python", "javascript"});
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
            ProcessBuilder pb = new ProcessBuilder(pythonCmd, tempFile.getAbsolutePath());
            pb.redirectErrorStream(true);
            // 强制子进程 stdout/stderr 用 UTF-8：Windows 下 Python 管道输出默认是 GBK(cp936)，
            // 而本类按 UTF-8 解码，中文会变成 U+FFFD——模型看到的工具结果成了乱码，会误判
            // 执行失败并反复重跑（2026-10-31 真机会话 codeAgent 烧满 10 轮的疑似主因）。
            // 注意：PYTHONIOENCODING 只影响 stdio，不改变 open() 的文件编码；
            // GBK 文章仍由脚本用 encoding='gbk' 读取，不会被转坏。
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
                    process.destroyForcibly();   // 先杀再收尾：drainer 读到 EOF 才能退出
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
                // 超时 / 被 /stop interrupt / 任何异常：进程仍存活则强杀，避免泄漏；再注销
                if (process.isAlive()) process.destroyForcibly();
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
