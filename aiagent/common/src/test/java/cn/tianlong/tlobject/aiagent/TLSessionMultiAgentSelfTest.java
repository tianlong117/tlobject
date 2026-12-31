package cn.tianlong.tlobject.aiagent;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件版会话「同 sessionId 多 Agent 文件」歧义自测（kimi 1217 核实修复，runnable main）。
 * 覆盖：历史多 Agent 前缀文件合并读取、删除全清、列表按 sessionId 去重、storeRound 复用已有文件。
 */
public class TLSessionMultiAgentSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("tl-session-multiagent-1217");
        try {
            TLSessionManager mgr = new TLSessionManager("multiAgentSelfTest1217");
            setField(mgr, "sessionStorePath", tmp.toString() + java.io.File.separator);
            mgr.enableCheckpoint = true;   // storeRound 在 enableCheckpoint=false 时是 no-op
            Path dir = tmp.resolve("alice").resolve("session_store");
            Files.createDirectories(dir);
            // 历史数据：同 sessionId 被两个 Agent 各写了一个文件
            Files.write(dir.resolve("agentA_s1.json"),
                    (line("s1", "rA", "agentA", 1) + "\n").getBytes(StandardCharsets.UTF_8));
            Files.write(dir.resolve("agentB_s1.json"),
                    (line("s1", "rB", "agentB", 2) + "\n").getBytes(StandardCharsets.UTF_8));

            List<Map<String, Object>> rounds = mgr.loadRoundData("s1", "alice");
            boolean merged = rounds != null && rounds.size() == 2;
            if (merged) {
                java.util.Set<String> rids = new java.util.HashSet<>();
                for (Map<String, Object> r : rounds) rids.add(String.valueOf(r.get("roundId")));
                merged = rids.contains("rA") && rids.contains("rB");
            }
            check("1 同 sessionId 多 Agent 文件合并读取（不丢另一 Agent 轮次）", merged);

            List<Map<String, Object>> metas = mgr.listSessionsMeta("alice");
            check("2 listSessionsMeta 按 sessionId 去重（不重复列会话）",
                    metas != null && metas.size() == 1);

            mgr.deleteSessionData("s1", "alice");
            java.io.File[] left = dir.toFile().listFiles((d, n) -> n.endsWith("_s1.json"));
            check("3 deleteSessionData 删除该 sessionId 的全部 Agent 文件",
                    left == null || left.length == 0);

            // 新写入：换 Agent 继续同一 sessionId 时复用已有文件，不再拆出第二个文件
            Map<String, Object> r1 = roundMap("s2", "r1", "agentA", 1);
            mgr.storeRound(r1);
            Map<String, Object> r2 = roundMap("s2", "r2", "agentB", 2);
            mgr.storeRound(r2);
            java.io.File[] s2Files = dir.toFile().listFiles((d, n) -> n.endsWith("_s2.json"));
            List<Map<String, Object>> s2Rounds = mgr.loadRoundData("s2", "alice");
            check("4 storeRound 换 Agent 复用同一会话文件（不产生第二个文件）",
                    s2Files != null && s2Files.length == 1
                            && s2Rounds != null && s2Rounds.size() == 2);

            // 2026-12-31 审计1231-4 S1：同一 roundId 重写沿用原 roundSeq（resume/断点收尾不能把旧轮挪到末尾）
            Map<String, Object> a1 = roundMapNoSeq("s3", "r1", "agentA");
            mgr.storeRound(a1);
            int seqR1 = ((Number) a1.get("roundSeq")).intValue();
            Map<String, Object> b1 = roundMapNoSeq("s3", "r2", "agentB");
            mgr.storeRound(b1);
            int seqR2 = ((Number) b1.get("roundSeq")).intValue();
            Map<String, Object> a2 = roundMapNoSeq("s3", "r1", "agentA");
            mgr.storeRound(a2);
            int seqR1b = ((Number) a2.get("roundSeq")).intValue();
            check("5 同一 roundId 重写沿用原 roundSeq（旧轮不被挪到末尾）",
                    seqR1b == seqR1 && seqR1 < seqR2);
            // 显式 roundSeq 仍原样保留（discardPendingRound 重存已有轮契约）
            Map<String, Object> explicit = roundMap("s3", "r1", "agentA", 7);
            mgr.storeRound(explicit);
            check("6 显式 roundSeq 原样保留",
                    ((Number) explicit.get("roundSeq")).intValue() == 7);
        } finally {
            deleteRecursively(tmp);
        }
        System.out.println("[TLSessionMultiAgentSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static String line(String sid, String rid, String agent, int seq) {
        return "{\"sessionId\":\"" + sid + "\",\"roundId\":\"" + rid + "\",\"agentName\":\""
                + agent + "\",\"state\":\"completed\",\"roundSeq\":" + seq + ",\"messages\":[]}";
    }

    static Map<String, Object> roundMap(String sid, String rid, String agent, int seq) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", sid);
        m.put("roundId", rid);
        m.put("agentName", agent);
        m.put("state", "completed");
        m.put("roundSeq", seq);
        m.put("messages", new ArrayList<>());
        m.put("userId", "alice");
        return m;
    }

    static Map<String, Object> roundMapNoSeq(String sid, String rid, String agent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", sid);
        m.put("roundId", rid);
        m.put("agentName", agent);
        m.put("state", "completed");
        m.put("messages", new ArrayList<>());
        m.put("userId", "alice");
        return m;
    }

    static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
