package com.agenthub.adapter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次平台 Agent 运行的结构化滚动摘要：上下文压缩折叠早期工具回执时，
 * 把「改了哪些文件、哪条命令失败过、用户拍过什么决定、当前待办、折叠了多少回执」
 * 写进 system 消息里，保证压缩后这些约束与事实不丢；完整回执原文仍在任务档案 frames.jsonl。
 */
final class AgentRunDigest {
    private final Map<String, Integer> edits = new LinkedHashMap<>();
    private final Set<String> deleted = new LinkedHashSet<>();
    private final List<String> failures = new ArrayList<>();
    private final List<String> decisions = new ArrayList<>();
    private final List<String> foldedSamples = new ArrayList<>();
    private final Map<String, Integer> foldedByTool = new LinkedHashMap<>();
    private String todos = "";
    private int foldedCount;

    void write(String rel, String mode) {
        if (rel == null || rel.isBlank()) return;
        if ("delete_file".equals(mode)) {
            deleted.add(rel);
            edits.remove(rel);
            return;
        }
        deleted.remove(rel);
        edits.merge(rel, 1, Integer::sum);
    }

    void failure(String tool, String target, String detail) {
        String line = tool + (target == null || target.isBlank() ? "" : "(" + target + ")")
            + "：" + clip(detail == null ? "失败" : detail.replace('\n', ' ').replace('\r', ' '), 180);
        if (!failures.contains(line)) {
            if (failures.size() >= 20) failures.remove(0);
            failures.add(line);
        }
    }

    void decision(String question, String choice) {
        String line = "问：" + clip(question == null ? "" : question, 100)
            + " → 选：" + clip(choice == null ? "" : choice, 120);
        if (decisions.size() >= 12) decisions.remove(0);
        decisions.add(line);
    }

    void todos(String summary) {
        this.todos = summary == null ? "" : summary;
    }

    void folded(String tool, String target, int chars, String head) {
        foldedCount++;
        String key = tool == null || tool.isBlank() ? "tool" : tool;
        foldedByTool.merge(key, 1, Integer::sum);
        if (foldedSamples.size() < 8) {
            foldedSamples.add(key + (target == null || target.isBlank() ? "" : "(" + clip(target, 80) + ")")
                + " " + chars + " 字" + (head == null || head.isBlank() ? "" : "：开头「" + clip(head, 80) + "」"));
        }
    }

    int foldedCount() { return foldedCount; }

    /** 生成给 system 消息追加的结构化摘要；总长不超过 cap（超长按行/字符截断并留说明）。 */
    String summary(int cap) {
        StringBuilder sb = new StringBuilder("【平台维护的运行摘要（结构化，上下文压缩后据此继续）】\n");
        if (!edits.isEmpty()) {
            List<String> xs = new ArrayList<>();
            edits.forEach((p, n) -> xs.add(p + (n > 1 ? "（" + n + " 次）" : "")));
            sb.append("- 已改动文件：").append(String.join("、", xs)).append('\n');
        }
        if (!deleted.isEmpty()) {
            sb.append("- 已删除文件：").append(String.join("、", deleted)).append('\n');
        }
        if (!todos.isBlank()) sb.append("- 当前待办：").append(clip(todos, 400)).append('\n');
        if (!decisions.isEmpty()) {
            sb.append("- 已确认决定：\n");
            for (String d : decisions) sb.append("  · ").append(d).append('\n');
        }
        if (!failures.isEmpty()) {
            sb.append("- 失败记录（别再盲目重试，先看原因）：\n");
            for (String f : failures) sb.append("  · ").append(f).append('\n');
        }
        if (foldedCount > 0) {
            List<String> kinds = new ArrayList<>();
            foldedByTool.forEach((k, v) -> kinds.add(k + "×" + v));
            sb.append("- 已折叠早期工具回执 ").append(foldedCount).append(" 条（")
              .append(String.join("、", kinds)).append("）；完整原文在任务档案 frames.jsonl 可查\n");
            for (String s : foldedSamples) sb.append("  · ").append(s).append('\n');
        }
        sb.append("（以上摘要由平台维护；需要原文时请重新 read_file/grep，不要假装记得被折叠的细节。）");
        String out = sb.toString();
        if (out.length() <= cap) return out;
        int keep = Math.max(0, cap - 24);
        return out.substring(0, keep) + "\n…[摘要超长已截断]";
    }

    private static String clip(String s, int n) {
        String t = s == null ? "" : s;
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
