package cn.tianlong.tlobject.aiagent;

import java.util.List;
import java.util.Locale;

/**
 * todo 清单"未完成项"提取：发送视图重锚定（TLAiAgent）与收尾门禁（ChatTurn）共用。
 *
 * <p>只认调用方给定范围内、名字含 todo 的最新 tool 结果——上一轮遗留清单可能与当前话题无关，
 * 由调用方用 roundStartIdx/msgStartIdx 排除。最新结果全部完成即返回 null（不回退看更早的清单）。
 */
public final class TLTodoReminder {

    private TLTodoReminder() { }

    /**
     * 未完成清单行匹配（H-56）：兼容 Markdown 常见列表写法——`-`/`*`/`+` 无序列表与 `1.`/`1)`
     * 编号列表，`[ ]`（空白）与 `[~]`（进行中）视为未完成；`[x]`/`[X]`/`[✗]` 为已完成。
     * 旧实现硬编码 `- [ ]`/`- [~]` 前缀，todo 工具改写法（* / 编号 / 缩进子项）即静默返回 null → 清单门失效。
     */
    private static final java.util.regex.Pattern UNFINISHED_LINE = java.util.regex.Pattern.compile(
            "^\\s*(?:[-*+]|\\d+[.)])\\s+\\[([ ~])\\](?:\\s.*|$)");

    /** 文本里状态为 pending/in_progress 的清单行；没有返回 null。最多 20 行，超出标注截断。 */
    public static String unfinishedItems(String todoText) {
        if (todoText == null || todoText.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String line : todoText.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || !UNFINISHED_LINE.matcher(t).matches()) continue;
            if (n >= 20) {
                sb.append("- …（清单过长，已截断）\n");
                break;
            }
            sb.append(t).append('\n');
            n++;
        }
        return n == 0 ? null : sb.toString();
    }

    /**
     * 从 history 的 (fromExclusive, 末尾] 范围找最新名字含 todo 的 tool 结果，返回其未完成项。
     * 找不到、或最新清单已全部完成 → null。
     */
    public static String latestUnfinishedItems(List<TLConversationHistory> history, int fromExclusive) {
        if (history == null) return null;
        for (int i = history.size() - 1; i > fromExclusive; i--) {
            TLConversationHistory h = history.get(i);
            if (h.getRole() != TLConversationHistory.Role.tool) continue;
            String name = h.getName();
            if (name != null && name.toLowerCase(Locale.ROOT).contains("todo"))
                return unfinishedItems(h.getContent());
        }
        return null;
    }
}
