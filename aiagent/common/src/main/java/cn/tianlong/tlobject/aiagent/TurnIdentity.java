package cn.tianlong.tlobject.aiagent;

/**
 * 一轮的身份字段；会话/轮次/用户隔离都从这里取。
 *
 * <p>H-62：record 五字段全可空时，两个真实用户的消息都没带身份时会同时落到兜底值
 * （如 "default"）导致用户隔离静默失效——核心身份（sessionId/roundId/userId）在构造处
 * 做非空校验（null 直接 NPE，fail-fast）；rootSessionId/agentName 允许为空（由上层回落）。</p>
 */
record TurnIdentity(String sessionId, String rootSessionId, String roundId,
                    String userId, String agentName) {
    TurnIdentity {
        java.util.Objects.requireNonNull(sessionId, "sessionId");
        java.util.Objects.requireNonNull(roundId, "roundId");
        java.util.Objects.requireNonNull(userId, "userId");
    }
}
