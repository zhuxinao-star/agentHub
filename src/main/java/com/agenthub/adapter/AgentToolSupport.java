package com.agenthub.adapter;

import com.agenthub.core.PathKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 平台 Agent 工具的纯逻辑：从适配器里拆出来，不经模型/审批也能单独回归。
 * 这些方法只管校验、格式化与内存计算，不碰事件、不写盘。
 */
final class AgentToolSupport {
    /** grep 上下文最多带几行：再大回执会被上下文预算吃掉，按行数硬封顶。 */
    static final int GREP_CONTEXT_MAX = 8;
    static final int TODO_MAX_ITEMS = 50;
    static final int TODO_CONTENT_MAX = 200;
    static final int MULTI_EDIT_MAX = 30;

    private AgentToolSupport() {}

    /** 请求超时档位：没写/非正数用默认；超过上限按上限截断（配置校验过的合法范围）。 */
    static int clampTimeoutSec(int requestedSec, int defaultSec, int maxSec) {
        int d = Math.max(1, defaultSec);
        int m = Math.max(d, maxSec);
        if (requestedSec <= 0) return d;
        return Math.min(requestedSec, m);
    }

    /** grep 的上下文行数：context 同时设 before/after；显式 before/after 覆盖 context。封顶 0..GREP_CONTEXT_MAX。 */
    static int[] grepWindow(JsonNode args) {
        int common = clampContext(args.has("context") ? args.path("context").asInt(0) : 0);
        int before = args.has("before") ? clampContext(args.path("before").asInt(common)) : common;
        int after = args.has("after") ? clampContext(args.path("after").asInt(common)) : common;
        return new int[]{before, after};
    }

    private static int clampContext(int n) {
        if (n <= 0) return 0;
        return Math.min(n, GREP_CONTEXT_MAX);
    }

    /**
     * 把一个文件里的命中行连同上下文格式化成 grep 风格文本：
     * 命中行 `rel:行号: 正文`，上下文行 `rel-行号- 正文`，不相邻的窗口之间用 `--` 隔开。
     * 行号 1 起；同一行只出现一次（窗口重叠自动合并）；每行去掉行首空白后按 maxLineChars 截断。
     */
    static List<String> grepFile(String rel, String[] lines, List<Integer> hitIndexes,
                                 int before, int after, int maxLineChars) {
        List<String> out = new ArrayList<>();
        if (lines == null || hitIndexes == null || hitIndexes.isEmpty()) return out;
        Set<Integer> hits = new LinkedHashSet<>(hitIndexes);
        int n = lines.length;
        int last = -2;
        boolean firstWindow = true;
        for (int h : hits) {
            if (h < 0 || h >= n) continue;
            int from = Math.max(0, h - Math.max(0, before));
            int to = Math.min(n - 1, h + Math.max(0, after));
            if (!firstWindow && from > last + 1) out.add("--");
            for (int i = Math.max(from, last + 1); i <= to; i++) {
                String body = clipLine(lines[i], maxLineChars);
                out.add(hits.contains(i)
                    ? rel + ":" + (i + 1) + ": " + body
                    : rel + "-" + (i + 1) + "- " + body);
                last = i;
            }
            firstWindow = false;
        }
        return out;
    }

    private static String clipLine(String s, int max) {
        String t = (s == null ? "" : s).stripLeading();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /**
     * 单文件多处替换的内存预演：edits 为 [{search, replace}, ...]，按顺序在 evolving 文本上定位，
     * 任意一条找不到/命中多处就整批失败（返回异常，调用方不会落盘），已成功的改动一条也不写。
     * 返回替换后的完整文本。
     */
    static String applyMultiEdits(String original, JsonNode cur, JsonNode edits) {
        if (edits == null || !edits.isArray() || edits.isEmpty()) {
            throw new IllegalArgumentException("multi_edit 要给 edits 数组，至少一条 {search, replace}");
        }
        if (edits.size() > MULTI_EDIT_MAX) {
            throw new IllegalArgumentException("edits 最多 " + MULTI_EDIT_MAX + " 条，收到 " + edits.size() + " 条；请拆开或合并");
        }
        String text = original == null ? "" : original;
        for (int i = 0; i < edits.size(); i++) {
            JsonNode e = edits.get(i);
            String s = GatewayWriterAdapter.lf(e.path("search").asText(""));
            String r = GatewayWriterAdapter.lf(e.path("replace").asText(""));
            String at = "第 " + (i + 1) + " 条 edit";
            if (!e.isObject()) throw new IllegalArgumentException(at + " 不是对象，要 {search, replace}");
            if (s.isEmpty()) throw new IllegalArgumentException(at + " 的 search 是空的：要从 read_file 原文里逐字复制");
            GatewayWriterAdapter.Hit hit = GatewayWriterAdapter.locate(text, s);
            if (hit.idx() < 0) {
                throw new IllegalArgumentException(at + " 的 search 在当前文本里找不到（缩进/换行要逐字一致；前序 edit 会改变文本，按顺序对照）");
            }
            if (hit.multi()) {
                throw new IllegalArgumentException(at + " 的 search 命中了多处，平台不猜是哪一处；请多带几行上下文让它唯一");
            }
            text = text.substring(0, hit.idx()) + r + text.substring(hit.idx() + hit.len());
        }
        return text;
    }

    /**
     * todo 工具 → 平台计划事件（plan_update，source=agent）：校验条目、归一状态与优先级，
     * 保证「最多一条 in_progress」「content 非空」。非法输入抛 IllegalArgumentException，由适配器回灌给模型。
     */
    static ObjectNode todoPlan(ObjectMapper om, JsonNode todos) {
        if (todos == null || !todos.isArray() || todos.isEmpty()) {
            throw new IllegalArgumentException("todo 要给 todos 数组，至少一条 {content, status}");
        }
        if (todos.size() > TODO_MAX_ITEMS) {
            throw new IllegalArgumentException("todo 最多 " + TODO_MAX_ITEMS + " 条，收到 " + todos.size() + " 条");
        }
        ArrayNode entries = om.createArrayNode();
        int inProgress = 0;
        for (int i = 0; i < todos.size(); i++) {
            JsonNode t = todos.get(i);
            String at = "第 " + (i + 1) + " 条待办";
            if (!t.isObject()) throw new IllegalArgumentException(at + " 不是对象，要 {content, status}");
            String content = t.path("content").asText("").strip();
            if (content.isEmpty()) throw new IllegalArgumentException(at + " 缺 content（一句中文说清这一步做什么）");
            if (content.length() > TODO_CONTENT_MAX) content = content.substring(0, TODO_CONTENT_MAX) + "…";
            String st = t.path("status").asText("pending").strip().toLowerCase();
            String status = switch (st) {
                case "pending", "todo", "not_started" -> "pending";
                case "in_progress", "doing", "active" -> "in_progress";
                case "completed", "done", "complete" -> "completed";
                case "failed", "error", "blocked" -> "failed";
                default -> throw new IllegalArgumentException(at + " 的 status 只认 pending / in_progress / completed / failed，收到「" + st + "」");
            };
            if ("in_progress".equals(status)) inProgress++;
            if (inProgress > 1) throw new IllegalArgumentException("同一时间最多只能有一条 in_progress（" + at + " 又标了一条）；先完成/暂停上一条");
            String pr = t.path("priority").asText("normal").strip().toLowerCase();
            String priority = switch (pr) {
                case "high" -> "high";
                case "low" -> "low";
                default -> "normal";
            };
            ObjectNode e = entries.addObject();
            e.put("content", content);
            e.put("status", status);
            e.put("priority", priority);
        }
        ObjectNode plan = om.createObjectNode();
        plan.put("source", "agent");
        plan.put("state", "running");
        plan.put("approximate", false);
        plan.set("entries", entries);
        return plan;
    }

    /** 从 JSON 参数里读整数：数字或数字字符串都认，缺失/非法回 default。 */
    static int intArg(JsonNode args, String key, int def) {
        if (args == null || !args.has(key) || args.get(key).isNull()) return def;
        JsonNode n = args.get(key);
        if (n.isNumber()) return n.asInt(def);
        if (n.isTextual()) {
            try { return Integer.parseInt(n.asText().strip()); } catch (Exception e) { return def; }
        }
        return def;
    }

    /** 供测试/校验用：把一个可能越界的相对路径按 PathKey 规则解析成绝对路径（不碰盘）。 */
    static Path resolveInside(Path base, String rel) throws IOException {
        return PathKey.inside(base.toString(), rel == null ? "" : rel);
    }

    /** 文件存在且非目录才当常规文件；给测试与工具共用。 */
    static boolean isRegular(Path p) {
        return p != null && Files.isRegularFile(p);
    }
}
