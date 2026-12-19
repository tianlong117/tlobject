package cn.tianlong.tlobject.aiagent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 个人工具资产记录（DB 行 ↔ 对象）。secret 字段只用于内部执行（如 MCP 凭据），
 * 绝不进入对外列表/日志。
 */
public class TLPersonalAsset {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type MAP_TYPE = new TypeToken<LinkedHashMap<String, Object>>() {}.getType();

    public String assetId;
    public String userId;
    /** skill / mcp / agent */
    public String kind;
    /** 人读名称 */
    public String name;
    /** LLM 函数名（个人 MCP 为工具名前缀） */
    public String functionName;
    public String description;
    /** 类型相关配置（无凭据） */
    public LinkedHashMap<String, Object> definition = new LinkedHashMap<>();
    /** 凭据（MCP env 等）；不对外返回 */
    public LinkedHashMap<String, Object> secret = new LinkedHashMap<>();
    public long version;
    /** active / pending / disabled */
    public String status = "active";
    public long createdAt;
    public long updatedAt;

    public TLPersonalAsset() {}

    public boolean isActive() {
        return "active".equals(status);
    }

    public TLPersonalAsset copy() {
        TLPersonalAsset a = new TLPersonalAsset();
        a.assetId = assetId;
        a.userId = userId;
        a.kind = kind;
        a.name = name;
        a.functionName = functionName;
        a.description = description;
        a.definition = definition == null ? new LinkedHashMap<>() : new LinkedHashMap<>(definition);
        a.secret = secret == null ? new LinkedHashMap<>() : new LinkedHashMap<>(secret);
        a.version = version;
        a.status = status;
        a.createdAt = createdAt;
        a.updatedAt = updatedAt;
        return a;
    }

    /** 对外展示（不含 secret；definition 里也不应含凭据）。 */
    public Map<String, Object> toPublicMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assetId", assetId);
        out.put("userId", userId);
        out.put("kind", kind);
        out.put("name", name != null ? name : functionName);
        out.put("functionName", functionName);
        out.put("description", description != null ? description : "");
        out.put("definition", safeDefinition());
        out.put("version", version);
        out.put("status", status);
        out.put("createdAt", createdAt);
        out.put("updatedAt", updatedAt);
        out.put("active", isActive());
        return out;
    }

    private Map<String, Object> safeDefinition() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (definition == null) return out;
        for (Map.Entry<String, Object> e : definition.entrySet()) {
            String k = e.getKey();
            if (k == null) continue;
            String lk = k.toLowerCase();
            if (lk.contains("secret") || lk.contains("token") || lk.contains("password")
                    || lk.contains("credential") || lk.equals("env")) continue;
            out.put(k, e.getValue());
        }
        return out;
    }

    public LinkedHashMap<String, Object> toRow() {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("asset_id", assetId);
        row.put("user_id", userId);
        row.put("kind", kind);
        row.put("name", name == null ? "" : name);
        row.put("function_name", functionName);
        row.put("description", description == null ? "" : description);
        row.put("definition", definition == null ? "{}" : GSON.toJson(definition));
        row.put("secret", secret == null || secret.isEmpty() ? "" : GSON.toJson(secret));
        row.put("version", version);
        row.put("status", status == null ? "active" : status);
        row.put("created_at", createdAt);
        row.put("updated_at", updatedAt);
        return row;
    }

    public static TLPersonalAsset fromRow(Map<String, Object> row) {
        if (row == null) return null;
        TLPersonalAsset a = new TLPersonalAsset();
        a.assetId = str(row, "asset_id");
        a.userId = str(row, "user_id");
        a.kind = str(row, "kind");
        a.name = str(row, "name");
        a.functionName = str(row, "function_name");
        a.description = str(row, "description");
        a.definition = parseMap(str(row, "definition"));
        a.secret = parseMap(str(row, "secret"));
        a.version = num(row, "version");
        a.status = str(row, "status");
        if (a.status == null || a.status.isEmpty()) a.status = "active";
        a.createdAt = num(row, "created_at");
        a.updatedAt = num(row, "updated_at");
        return a;
    }

    static String str(Map<String, Object> row, String key) {
        if (row == null) return null;
        if (row.containsKey(key)) {
            Object v = row.get(key);
            return v == null ? null : String.valueOf(v);
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                Object v = e.getValue();
                return v == null ? null : String.valueOf(v);
            }
        }
        return null;
    }

    static long num(Map<String, Object> row, String key) {
        if (row == null) return 0L;
        Object v = row.containsKey(key) ? row.get(key) : null;
        if (v == null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) { v = e.getValue(); break; }
            }
        }
        if (v instanceof Number) return ((Number) v).longValue();
        if (v != null) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    static LinkedHashMap<String, Object> parseMap(String json) {
        if (json == null || json.trim().isEmpty()) return new LinkedHashMap<>();
        try {
            LinkedHashMap<String, Object> m = GSON.fromJson(json, MAP_TYPE);
            return m == null ? new LinkedHashMap<>() : m;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    static String toJson(Object obj) {
        return obj == null ? "{}" : GSON.toJson(obj);
    }

    static boolean parseBoolean(String s) {
        if (s == null) return false;
        String t = s.trim();
        return "true".equalsIgnoreCase(t) || "1".equals(t);
    }
}
