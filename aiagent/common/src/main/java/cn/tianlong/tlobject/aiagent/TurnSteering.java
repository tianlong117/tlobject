package cn.tianlong.tlobject.aiagent;

import java.util.List;

/** ChatTurn 在安全点取轮内插话；生产由 TLAiAgent.TurnRoles 实现，测试用替身。 */
interface TurnSteering {
    List<SteerMessage> drainSteering(String sessionId);
}
