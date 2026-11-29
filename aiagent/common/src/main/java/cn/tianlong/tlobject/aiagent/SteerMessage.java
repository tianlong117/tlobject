package cn.tianlong.tlobject.aiagent;

/** 轮内插话消息（Agent 队列 → ChatTurn 安全点注入；包级不可变载体）。 */
final class SteerMessage {
    final String steerId;
    final String text;
    final String userId;
    final String loginId;

    SteerMessage(String steerId, String text, String userId, String loginId) {
        this.steerId = steerId;
        this.text = text;
        this.userId = userId;
        this.loginId = loginId;
    }
}
