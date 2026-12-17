package cn.tianlong.tlobject.aiagent.memory;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLBaseMemory;
import cn.tianlong.tlobject.aiagent.TLMemoryEntry;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * kimi 对 agent 的分析1217 核实修复自测（memory-store，runnable main，无 JUnit）。
 * 覆盖：agentNamespace 下长期文件记忆 search/seedSummaryBuffer；DB 长期记忆
 * upsert 事务/失败不更新缓存/retrieve 取最新行/search 去重/deleteRows null 不当成功。
 */
public class MemoryAudit1217SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    static class FakeTable extends TLBaseModule {
        final List<TLMsg> received = new ArrayList<>();
        boolean failWrites = false;
        boolean nullOnDelete = false;
        List<Map<String, Object>> queryRows = new ArrayList<>();

        FakeTable() {
            super("aiMemory");
            ifLog = false;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            received.add(msg);
            String a = msg.getAction() == null ? "" : msg.getAction();
            if (DB_QUERY.equals(a)) {
                return createMsg().setParam(RESULT, true)
                        .setParam(DB_R_RESULT, new ArrayList<>(queryRows));
            }
            if (DB_DELETE.equals(a) && nullOnDelete) return null;
            if (DB_STARTTRANSACTION.equals(a) || DB_INSERT.equals(a)
                    || DB_DELETE.equals(a) || DB_UPDATE.equals(a)) {
                return createMsg().setParam(RESULT, !failWrites);
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("tl-memory-audit1217");
        try {
            testNamespaceSearch(base);
        } finally {
            deleteRecursively(base);
        }
        testDbMemoryUpsertAndErrors();
        System.out.println("[MemoryAudit1217SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testNamespaceSearch(Path base) throws Exception {
        Files.createDirectories(base);
        TLLongTermMemoryModule m = new TLLongTermMemoryModule("nsMemAudit");
        setField(m, TLLongTermMemoryModule.class, "storagePath", base.toString());
        setField(m, TLBaseMemory.class, "agentNamespace", "nsA");
        m.init();
        TLMsg s1 = m.store(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryKey", "k1")
                .setParam("memoryValue", "hello namespace world")
                .setParam("memoryTag", "chat_history"));
        TLMsg s2 = m.store(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryKey", "k2")
                .setParam("memoryValue", "plain value"));
        boolean stored = s1 != null && s1.parseBoolean(RESULT, false)
                && s2 != null && s2.parseBoolean(RESULT, false);
        TLMsg rt = m.retrieve(null, new TLMsg().setParam("userId", "alice")
                .setParam("memoryTag", "chat_history")
                .setParam("memoryKey", "k1"));
        boolean retrieveOk = rt != null && rt.parseBoolean(RESULT, false)
                && "hello namespace world".equals(rt.getParam(AI_P_MEMORYVALUE));
        TLMsg sr = m.search(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryQuery", "hello"));
        List<?> results = sr == null ? null : sr.getListParam(AI_P_MEMORYRESULT, null);
        boolean searchOk = sr != null && sr.parseBoolean(RESULT, false)
                && results != null && results.size() == 1
                && String.valueOf(results.get(0)).contains("k1");
        List<String> seeds = m.seedSummaryBuffer("alice", 0L);
        check("1 namespace 下 retrieve 正常、search 能搜到、seedSummaryBuffer 有数据",
                stored && retrieveOk && searchOk
                        && seeds != null && seeds.size() == 1
                        && seeds.get(0).contains("hello namespace world"));
    }

    static void testDbMemoryUpsertAndErrors() throws Exception {
        TLDatabaseMemoryModule m = new TLDatabaseMemoryModule("dbMemAudit1217");
        FakeTable table = new FakeTable();
        @SuppressWarnings("unchecked")
        Map<String, TLMemoryEntry> cache = new ConcurrentHashMap<>();
        setField(m, TLDatabaseMemoryModule.class, "cache", cache);
        Gson gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        setField(m, TLDatabaseMemoryModule.class, "gson", gson);
        setField(m, TLDatabaseMemoryModule.class, "memTable", table);

        TLMsg r1 = m.store(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryKey", "k")
                .setParam("memoryValue", "v1"));
        TLMsg tx = table.received.isEmpty() ? null : table.received.get(table.received.size() - 1);
        boolean txOk = tx != null && DB_STARTTRANSACTION.equals(tx.getAction());
        List<?> txMsgs = tx == null ? null : tx.getListParam(DB_P_MSGLIST, null);
        boolean txShape = txMsgs != null && txMsgs.size() == 2
                && DB_DELETE.equals(((TLMsg) txMsgs.get(0)).getAction())
                && DB_INSERT.equals(((TLMsg) txMsgs.get(1)).getAction())
                && "alice:k".equals(((Map<?, ?>) ((TLMsg) txMsgs.get(0))
                        .getParam(DB_P_PARAMS)).get("mem_key"))
                && "v1".equals(((Map<?, ?>) ((TLMsg) txMsgs.get(1))
                        .getParam(DB_P_PARAMS)).get("mem_value"));
        check("2 store 通过事务「先删同 key 再插」实现 upsert（不再恒 INSERT 产生重复行）",
                r1 != null && r1.parseBoolean(RESULT, false) && txOk && txShape);

        table.failWrites = true;
        TLMsg rFail = m.store(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryKey", "k")
                .setParam("memoryValue", "v2"));
        table.failWrites = false;
        TLMemoryEntry cached = cache.get("alice:k");
        check("3 DB 写失败返回 RESULT=false 且不覆盖缓存",
                rFail != null && !rFail.parseBoolean(RESULT, true)
                        && cached != null && "v1".equals(cached.getValue()));

        // retrieve：缓存清空后查库，SQL 取最新行
        cache.clear();
        table.received.clear();
        table.queryRows = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("mem_key", "alice:k");
        row.put("mem_value", "db-latest");
        row.put("mem_type", "longTerm");
        row.put("tag", null);
        row.put("created_at", 100L);
        row.put("expires_at", 0L);
        row.put("metadata", null);
        table.queryRows.add(row);
        TLMsg rt = m.retrieve(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryKey", "k"));
        String querySql = "";
        for (TLMsg x : table.received) {
            if (DB_QUERY.equals(x.getAction())) querySql = x.getStringParam(DB_P_SQL, "");
        }
        check("4 retrieve 查库按 id 倒序取最新一条",
                rt != null && rt.parseBoolean(RESULT, false)
                        && "db-latest".equals(rt.getParam(AI_P_MEMORYVALUE))
                        && querySql.contains("order by id desc limit 1"));

        // search：旧数据同 mem_key 多行时去重
        cache.clear();
        table.queryRows = new ArrayList<>();
        Map<String, Object> rNew = new LinkedHashMap<>(row);
        rNew.put("mem_value", "newer");
        rNew.put("created_at", 200L);
        Map<String, Object> rOld = new LinkedHashMap<>(row);
        rOld.put("mem_value", "older");
        rOld.put("created_at", 100L);
        table.queryRows.add(rNew);
        table.queryRows.add(rOld);
        TLMsg sr = m.search(null, new TLMsg().setParam("userId", "alice")
                .setParam("sessionId", "s1").setParam("memoryQuery", ""));
        List<?> entries = sr == null ? null : sr.getListParam(AI_P_MEMORYRESULT, null);
        check("5 search 同 mem_key 多行只返回一条（取最新）",
                sr != null && entries != null && entries.size() == 1
                        && "newer".equals(((TLMemoryEntry) entries.get(0)).getValue()));

        // deleteRows：DB 返回 null 不能当成功（彻底删用户不能谎报已删）
        table.nullOnDelete = true;
        table.queryRows = new ArrayList<>();
        TLMsg purge = m.purgeUser("alice", new ArrayList<>());
        table.nullOnDelete = false;
        check("6 deleteRows 对 null 响应返回失败（purgeUser RESULT=false）",
                purge != null && !purge.parseBoolean(RESULT, true));
    }

    static void setField(Object target, Class<?> cls, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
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
