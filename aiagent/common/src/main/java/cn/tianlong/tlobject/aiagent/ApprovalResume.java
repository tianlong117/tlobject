package cn.tianlong.tlobject.aiagent;

import java.util.Map;

/**
 * 审批恢复的输入（历史设计占位，H-51 核实：当前实现从未构造/读取本类型）。
 *
 * <p>现状：审批恢复不走本 record——TLAiAgent 在恢复前查询 approvalGate 的 decision 并
 * 把 modifiedArgs 折算进待执行的 {@link TLToolCall#arguments}，ChatTurn 不感知审批模块。
 * 保留该类型仅为兼容 {@code TurnSeed} 构造签名（测试都传 null）；新代码不要依赖它。</p>
 */
record ApprovalResume(String state, TLToolCall pendingToolCall, String approvalId,
                      String decision, Map<String, Object> modifiedArgs, String rejectReason) {
}
