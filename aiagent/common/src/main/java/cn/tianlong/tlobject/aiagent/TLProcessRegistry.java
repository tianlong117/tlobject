package cn.tianlong.tlobject.aiagent;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行中子进程注册表（按执行线程索引）。
 *
 * 用途：让"中断当前 chat"能够杀掉工具/skill 派生的外部进程。
 * 由于工具在 doChat 的 worker 线程上同步执行，skill 无需知道 sessionId 或 agent，
 * 只需以 {@code Thread.currentThread()} 为键登记自己启动的 {@link Process}；
 * Agent 的 stopChat 拿到该会话的 worker 线程后 {@link #killByThread(Thread)} 即可。
 *
 * 线程安全：全部基于 ConcurrentHashMap / newKeySet，可跨线程并发访问。
 *
 * 创建日期：2026/7/14
 * 作者:tianlong
 */
public final class TLProcessRegistry {

    private static final Map<Thread, Set<Process>> BY_THREAD = new ConcurrentHashMap<>();
    /** 按会话维度登记（2026-12-30）：并行工具跑在工具线程而非 chat worker 线程，
     *  stopChat 按 worker 线程 killByThread 命中不了；按 sessionId 维度可即时强杀。 */
    private static final Map<String, Set<Process>> BY_SCOPE = new ConcurrentHashMap<>();
    /** scope → kill 代次（killByScope 递增）。用于关闭"pb.start() 成功 → register 之间 killByScope
     *  已扫过该 scope"的竞态（2026-12-31 审计 M9）：那时代理进程不在集合里、没被杀，登记完
     *  又进了新集合，stop 形同虚设。调用方在 pb.start() 前取 scopeEpoch，启动后用带代次的 register。 */
    private static final Map<String, java.util.concurrent.atomic.AtomicLong> SCOPE_KILL_EPOCH =
            new ConcurrentHashMap<>();

    private TLProcessRegistry() {}

    /** 当前会话杀代次（启动子进程前捕获） */
    public static long scopeEpoch(String scope) {
        if (scope == null || scope.isEmpty()) return 0L;
        java.util.concurrent.atomic.AtomicLong e = SCOPE_KILL_EPOCH.get(scope);
        return e == null ? 0L : e.get();
    }

    /** 登记：某线程启动了一个外部进程。 */
    public static void register(Thread owner, Process process) {
        if (owner == null || process == null) return;
        // compute 而非 computeIfAbsent+add：与 unregister 的 compute 按 key 串行，
        // 避免 unregister 在 isEmpty 后 remove 掉刚被登记进来的新进程集合
        BY_THREAD.compute(owner, (k, set) -> {
            Set<Process> s = set != null ? set : ConcurrentHashMap.newKeySet();
            s.add(process);
            return s;
        });
    }

    /** 注销：进程已正常结束（或已由本方调用方处理）。 */
    public static void unregister(Thread owner, Process process) {
        if (owner == null || process == null) return;
        BY_THREAD.computeIfPresent(owner, (k, set) -> {
            set.remove(process);
            return set.isEmpty() ? null : set;
        });
    }

    /** 登记：某会话（scope，通常 sessionId）启动了一个外部进程。 */
    public static void register(String scope, Process process) {
        if (scope == null || scope.isEmpty() || process == null) return;
        BY_SCOPE.compute(scope, (k, set) -> {
            Set<Process> s = set != null ? set : ConcurrentHashMap.newKeySet();
            s.add(process);
            return s;
        });
    }

    /** 注销：按会话登记的进程正常结束。 */
    public static void unregister(String scope, Process process) {
        if (scope == null || scope.isEmpty() || process == null) return;
        BY_SCOPE.computeIfPresent(scope, (k, set) -> {
            set.remove(process);
            return set.isEmpty() ? null : set;
        });
    }

    /**
     * 带代次的会话登记（2026-12-31 审计 M9）：{@code expectedEpoch} 应在 {@code pb.start()} 之前用
     * {@link #scopeEpoch(String)} 捕获。若启动到登记之间已发生 killByScope（代次变化），
     * 说明那次 stop 没扫到该进程——立即销毁并撤销登记，返回 false。
     */
    public static boolean register(String scope, Process process, long expectedEpoch) {
        if (scope == null || scope.isEmpty() || process == null) return false;
        register(scope, process);
        if (scopeEpoch(scope) != expectedEpoch) {
            unregister(scope, process);
            destroyTree(process);
            return false;
        }
        return true;
    }

    /** 强杀指定会话登记的所有仍存活进程（连同派生进程树）。@return 实际强杀的进程数 */
    public static int killByScope(String scope) {
        if (scope == null || scope.isEmpty()) return 0;
        // 先递增代次再摘集合：与 register(scope, process, epoch) 的复查配对，覆盖"刚 start 还没登记"的进程
        SCOPE_KILL_EPOCH.computeIfAbsent(scope, k -> new java.util.concurrent.atomic.AtomicLong())
                .incrementAndGet();
        Set<Process> set = BY_SCOPE.remove(scope);
        if (set == null) return 0;
        int killed = 0;
        for (Process p : set) {
            if (p != null) {
                boolean alive = p.isAlive();
                destroyTree(p);
                if (alive) killed++;
            }
        }
        return killed;
    }

    /**
     * 强杀指定线程登记的所有仍存活进程（连同它们的派生进程树）。
     * @return 实际强杀的进程数
     */
    public static int killByThread(Thread owner) {
        if (owner == null) return 0;
        Set<Process> set = BY_THREAD.remove(owner);
        if (set == null) return 0;
        int killed = 0;
        for (Process p : set) {
            if (p != null) {
                boolean alive = p.isAlive();
                destroyTree(p);
                if (alive) killed++;
            }
        }
        return killed;
    }

    /**
     * 强杀进程及其派生进程树（尽力而为）。
     *
     * <p>顺序必须是<b>先杀 descendants 再杀自身</b>：父进程先死，子进程会失去父子关系
     * （Windows 上按 ParentProcessId 枚举不到），之后再也没法批量清理。
     * 旧实现只对直接子进程 {@code destroyForcibly()}，python 脚本 fork 出去的进程
     * 会在超时/停止后变成孤儿继续跑。</p>
     *
     * <p>注意：枚举与 fork 存在竞态；需要 100% 可靠时用 Windows Job Object
     * 或 Linux cgroup，这里覆盖绝大多数场景。</p>
     */
    public static void destroyTree(Process process) {
        if (process == null) return;
        try {
            process.descendants().forEach(h -> {
                try { h.destroyForcibly(); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
        try { process.destroyForcibly(); } catch (Exception ignored) { }
    }
}
