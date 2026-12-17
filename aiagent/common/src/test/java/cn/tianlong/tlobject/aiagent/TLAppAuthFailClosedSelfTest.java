package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * TLAppAuthModule failClosedOnError 自测（1214-3，runnable main，无 JUnit）。
 *
 * <p>用户信息/授权模块不可用时：默认 fail-open 放行（旧语义）；failClosedOnError=true
 * 时本批非内建工具全部拒绝并写入 _deniedTasks，不调用真实模块。</p>
 */
public class TLAppAuthFailClosedSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    static class NoModulesAuth extends TLAppAuthModule {
        NoModulesAuth(String name) { super(name); }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) { return null; }
        void configure(boolean failClosed) {
            params = new HashMap<>();
            params.put("userModule", "missingUserModule");
            params.put("authModule", "missingAuthModule");
            params.put("failClosedOnError", String.valueOf(failClosed));
            initProperty();
        }
    }

    public static void main(String[] args) {
        run(false, 1, null);
        run(true, 0, "auth_unavailable");
        extraCases();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    @SuppressWarnings("unchecked")
    private static void run(boolean failClosed, int expectedTasks, String expectedDenyType) {
        NoModulesAuth auth = new NoModulesAuth("appAuthTest");
        auth.configure(failClosed);

        cn.tianlong.tlobject.base.TLBaseModule dummy =
                new cn.tianlong.tlobject.base.TLBaseModule("dummySkill") {
                    @Override protected cn.tianlong.tlobject.base.TLBaseModule init() { return this; }
                    @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
                };
        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask("tc1", dummy,
                "SKILL_EXECUTE", new HashMap<>());
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
        tasks.add(task);
        TLMsg original = new TLMsg().setAction("_exec")
                .setParam("tasks", tasks)
                .setSystemParam("userId", "u1");
        TLMsg m = new TLMsg().setAction("authForBatch")
                .setSystemParam(DOWITHMSG, original);
        auth.checkMsgAction(null, m);

        List<TLToolExecutor.ToolTask> after =
                (List<TLToolExecutor.ToolTask>) original.getListParam("tasks", new ArrayList<>());
        check("failClosed=" + failClosed + " 剩余任务数=" + expectedTasks,
                after.size() == expectedTasks);
        List<Map<String, String>> denied = (List<Map<String, String>>) original.getSystemParam("_deniedTasks");
        if (expectedDenyType == null) {
            check("failClosed=false 不写 denied", denied == null || denied.isEmpty());
        } else {
            check("failClosed=true 写 denied 类型", denied != null && denied.size() == 1
                    && expectedDenyType.equals(denied.get(0).get("denyType"))
                    && "tc1".equals(denied.get(0).get("toolCallId")));
        }
    }

    static class BehaviorAuth extends TLAppAuthModule {
        final boolean passNull;      // auth 模块放行返回 null（TLAuthModule 正常通过约定）
        final boolean missingMarker; // auth 模块缺失：框架标记 IGNOREMODULEISNULL=false
        boolean storageError = false;
        BehaviorAuth(String name, boolean passNull, boolean missingMarker) {
            super(name);
            this.passNull = passNull;
            this.missingMarker = missingMarker;
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("userMod".equals(moduleName)) {
                TLMsg r = createMsg().setParam(RESULT, true)
                        .setParam("userid", "u1").setParam("role", "member").setParam("group", "0");
                if (storageError) r.setParam("storageError", true);
                return r;
            }
            if (missingMarker) return createMsg().setParam(IGNOREMODULEISNULL, false);
            return null;
        }
        void setup() {
            params = new HashMap<>();
            params.put("userModule", "userMod");
            params.put("authModule", "authMod");
            params.put("failClosedOnError", "true");
            initProperty();
        }
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }

    @SuppressWarnings("unchecked")
    private static void checkBehavior(String name, BehaviorAuth auth, int expectedTasks) {
        auth.setup();
        cn.tianlong.tlobject.base.TLBaseModule dummy =
                new cn.tianlong.tlobject.base.TLBaseModule("dummySkill2") {
                    @Override protected cn.tianlong.tlobject.base.TLBaseModule init() { return this; }
                    @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
                };
        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask("tc-b", dummy,
                "SKILL_EXECUTE", new HashMap<>());
        List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
        tasks.add(task);
        TLMsg original = new TLMsg().setAction("_exec").setParam("tasks", tasks)
                .setSystemParam("userId", "u1");
        auth.checkMsgAction(null, new TLMsg().setAction("authForBatch")
                .setSystemParam(DOWITHMSG, original));
        List<TLToolExecutor.ToolTask> after =
                (List<TLToolExecutor.ToolTask>) original.getListParam("tasks", new ArrayList<>());
        check(name, after.size() == expectedTasks);
    }

    private static void extraCases() {
        // TLAuthModule 放行返回 null：fail-closed 开启时也不得误判为"授权模块不可用"
        checkBehavior("auth 模块返回 null（通过）不被误判为不可用",
                new BehaviorAuth("authPassNull", true, false), 1);
        // 框架缺失模块标记 IGNOREMODULEISNULL=false → 不可用，fail-closed 拒绝
        checkBehavior("授权模块缺失标记 → fail-closed 拒绝",
                new BehaviorAuth("authMissing", false, true), 0);
        // 用户存储故障（getUserInfo 返回降级身份 + storageError=true）→ 视为不可用，fail-closed 拒绝
        BehaviorAuth storageFail = new BehaviorAuth("authStorageErr", true, false);
        storageFail.storageError = true;
        checkBehavior("用户 storageError=true → fail-closed 拒绝（不按降级身份放行）", storageFail, 0);
    }
}
