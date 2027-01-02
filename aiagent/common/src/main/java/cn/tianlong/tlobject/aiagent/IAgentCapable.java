package cn.tianlong.tlobject.aiagent;

/**
 * Marker interface for agent-capable modules.
 * Implemented by TLAiAgent, TLAgentGroup, TLAgentWorkflow and TLMcpAgent (plus the test-only
 * TLTestGroupMember stub, never registered in the production registry).
 * Used for type validation during hot-install (/install -a), short-name agent resolution,
 * and agent group member validation.
 * Note: TLApprovalModule does NOT implement this marker (non-agent module; removed per audit H-52).
 *
 * @author tianlong
 * @date 2026-07-22
 */
public interface IAgentCapable {
}
