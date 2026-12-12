package cn.tianlong.tlobject.aiagent.group;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Agent 组运行态全量快照（checkpoint 的最小状态单元）。
 *
 * <p>与工作流图级 checkpoint 同一取舍：<b>只在原子边界整体写入</b>（成员终态 /
 * 审核决定 / 收尾），恢复只读最新一份，不做事件重放。这样不会出现“成员已完成、
 * 下一步输入还没落”的悬挂窗口。</p>
 *
 * <p>成员状态：
 * <ul>
 *   <li>{@link #PENDING} 未开始</li>
 *   <li>{@link #RUNNING} 崩溃/中断瞬间在跑（恢复时视为 UNCERTAIN 重跑）</li>
 *   <li>{@link #DONE} 成功，恢复复用输出</li>
 *   <li>{@link #FAILED} 业务失败，恢复保持失败不自动重试</li>
 *   <li>{@link #CANCELLED} 用户停止，恢复重跑</li>
 *   <li>{@link #TIMEOUT} parallel waitTime 到期（正常终态，不触发续跑）</li>
 * </ul>
 *
 * @author tianlong
 * @since 2026/12/12
 */
public class TLGroupSnapshot {

    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    public static final String TIMEOUT = "TIMEOUT";

    /** 快照序号（存储实现分配，0=未落盘） */
    public int seq;
    /** 快照语义状态（通常 RUNNING；终态快照与 run 行的 status 同步） */
    public String status = "RUNNING";
    /** 写入原因（RUN/MEMBER_DONE/SUPERVISOR_DECISION/INTERRUPTED/TERMINAL...） */
    public String reason = "";
    /** EXECUTING / SUPERVISING / FINALIZING */
    public String phase = "EXECUTING";
    /** 组收到的原始任务（恢复以它为准，忽略新的 task 参数） */
    public String task = "";
    /** sequential / parallel / vote */
    public String mode = "";
    /** 启动时的成员名单快照（保序） */
    public List<String> memberNames = new ArrayList<>();
    /** 成员名 → 状态（LinkedHashMap 保持名单顺序） */
    public LinkedHashMap<String, MemberState> memberStates = new LinkedHashMap<>();
    /** sequential 下一个要执行的成员下标 */
    public int sequentialIndex;
    /** 下一次要执行的审核轮次（0 基） */
    public int supervisorRound;
    /** 上一次审核返回的 retry 指令（成员→反馈），执行后清空 */
    public LinkedHashMap<String, String> pendingRetry = new LinkedHashMap<>();
    /** 终审已产出但尚未返回给调用方的文本（恢复直接收尾，不重调 LLM） */
    public String supervisorTerminalOutput = "";
    /** vote 已选出的胜出成员 */
    public String voteWinner = "";
    /** 恢复时明确的 UNCERTAIN 成员（中断瞬间在跑，已重跑） */
    public List<String> uncertainMembers = new ArrayList<>();
    /** 运行期告警（去重、上限 200，与引擎一致） */
    public List<String> warnings = new ArrayList<>();

    public static class MemberState {
        public String status = PENDING;
        public String output = "";
        public long durationMs;
        public int attempt;
        public String error = "";
    }

    public MemberState member(String name) {
        return memberStates.computeIfAbsent(name, k -> new MemberState());
    }

    public boolean isDone(String name) {
        MemberState s = memberStates.get(name);
        return s != null && DONE.equals(s.status);
    }

    public boolean isFailed(String name) {
        MemberState s = memberStates.get(name);
        return s != null && (FAILED.equals(s.status) || TIMEOUT.equals(s.status));
    }

    public boolean isCancelled(String name) {
        MemberState s = memberStates.get(name);
        return s != null && CANCELLED.equals(s.status);
    }

    public boolean isUncertain(String name) {
        MemberState s = memberStates.get(name);
        return s != null && (CANCELLED.equals(s.status) || RUNNING.equals(s.status));
    }

    public void setMember(String name, String status, String output,
                          long durationMs, int attempt, String error) {
        MemberState s = member(name);
        s.status = status == null ? PENDING : status;
        s.output = output == null ? "" : output;
        s.durationMs = durationMs;
        s.attempt = attempt;
        s.error = error == null ? "" : error;
    }

    /** 中断瞬间仍在跑的成员转成 UNCERTAIN 清单（同一成员只记一次） */
    public void markUncertain(String name) {
        if (name != null && !uncertainMembers.contains(name)) uncertainMembers.add(name);
    }

    /** 告警去重 + 上限 200（checkpoint 反复失败时不能无限膨胀） */
    public void addWarning(String warning) {
        if (warning == null || warnings.contains(warning) || warnings.size() >= 200) return;
        warnings.add(warning);
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    public static TLGroupSnapshot fromJson(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            TLGroupSnapshot s = GSON.fromJson(json, TLGroupSnapshot.class);
            if (s == null) return null;
            if (s.memberNames == null) s.memberNames = new ArrayList<>();
            if (s.memberStates == null) s.memberStates = new LinkedHashMap<>();
            if (s.pendingRetry == null) s.pendingRetry = new LinkedHashMap<>();
            if (s.uncertainMembers == null) s.uncertainMembers = new ArrayList<>();
            if (s.warnings == null) s.warnings = new ArrayList<>();
            if (s.status == null) s.status = "RUNNING";
            if (s.phase == null) s.phase = "EXECUTING";
            if (s.task == null) s.task = "";
            if (s.mode == null) s.mode = "";
            if (s.supervisorTerminalOutput == null) s.supervisorTerminalOutput = "";
            if (s.voteWinner == null) s.voteWinner = "";
            return s;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
