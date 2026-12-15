package com.agenthub.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Plain-Java regression harness for AgentToolSupport / AgentRunDigest (no test framework). */
public final class AgentToolSupportTest {
    private static int checks;
    private static final ObjectMapper OM = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        timeoutClamp();
        grepWindow();
        grepFormatting();
        multiEditAtomic();
        todoValidation();
        pathFence();
        digestSummary();
        System.out.println("AgentToolSupportTest OK: " + checks + " checks");
    }

    private static void timeoutClamp() {
        eq(120, AgentToolSupport.clampTimeoutSec(0, 120, 900), "missing timeout uses default");
        eq(120, AgentToolSupport.clampTimeoutSec(-5, 120, 900), "negative timeout uses default");
        eq(300, AgentToolSupport.clampTimeoutSec(300, 120, 900), "in-range timeout kept");
        eq(900, AgentToolSupport.clampTimeoutSec(99999, 120, 900), "over-max clamped");
        eq(10, AgentToolSupport.clampTimeoutSec(10, 50, 50), "requested shorter than default honored");
    }

    private static void grepWindow() throws Exception {
        int[] w = AgentToolSupport.grepWindow(OM.readTree("{\"context\":3}"));
        eq(3, w[0], "context sets before");
        eq(3, w[1], "context sets after");
        w = AgentToolSupport.grepWindow(OM.readTree("{\"context\":3,\"before\":1}"));
        eq(1, w[0], "explicit before overrides context");
        eq(3, w[1], "after still from context");
        w = AgentToolSupport.grepWindow(OM.readTree("{\"context\":99}"));
        eq(AgentToolSupport.GREP_CONTEXT_MAX, w[0], "before clamped to max");
        eq(AgentToolSupport.GREP_CONTEXT_MAX, w[1], "after clamped to max");
        w = AgentToolSupport.grepWindow(OM.readTree("{\"before\":-2}"));
        eq(0, w[0], "negative before becomes 0");
        eq(0, w[1], "missing after is 0");
        w = AgentToolSupport.grepWindow(OM.readTree("{}"));
        eq(0, w[0], "no args -> 0 before");
        eq(0, w[1], "no args -> 0 after");
        eq(7, AgentToolSupport.intArg(OM.readTree("{\"timeout_sec\":\"7\"}"), "timeout_sec", 0), "string int arg");
        eq(3, AgentToolSupport.intArg(OM.readTree("{\"timeout_sec\":\"x\"}"), "timeout_sec", 3), "bad string -> default");
        eq(4, AgentToolSupport.intArg(OM.readTree("{}"), "timeout_sec", 4), "missing int arg -> default");
    }

    private static void grepFormatting() {
        String[] lines = {"  one", "two", "three", "four", "five", "six", "seven", " eight"};
        // hits at index 1 and 3, context 1 merges into one window; hit at 7 separated by "--"
        List<String> out = AgentToolSupport.grepFile("A.java", lines, List.of(1, 3, 7), 1, 1, 240);
        eq(8, out.size(), "merged windows + separator + trailing window");
        eq("A.java-1- one", out.get(0), "context line format strips indent");
        eq("A.java:2: two", out.get(1), "hit line format");
        eq("A.java-3- three", out.get(2), "context between hits");
        eq("A.java:4: four", out.get(3), "second hit");
        eq("A.java-5- five", out.get(4), "trailing context of second hit");
        eq("--", out.get(5), "separate windows separated by --");
        eq("A.java-7- seven", out.get(6), "leading context of last hit");
        eq("A.java:8: eight", out.get(7), "last hit clipped window");
        // duplicate hit indexes collapse
        out = AgentToolSupport.grepFile("B.java", lines, List.of(2, 2), 0, 0, 240);
        eq(1, out.size(), "duplicate hit index emitted once");
        // line clipping
        out = AgentToolSupport.grepFile("C.java", new String[]{"abcdefghij"}, List.of(0), 0, 0, 4);
        eq("C.java:1: abcd…", out.get(0), "long line clipped with ellipsis");
        // out-of-range hits ignored / empty input
        eq(0, AgentToolSupport.grepFile("D.java", lines, List.of(99), 1, 1, 240).size(), "out-of-range hit ignored");
        eq(0, AgentToolSupport.grepFile("D.java", lines, List.of(), 1, 1, 240).size(), "no hits -> empty");
    }

    private static void multiEditAtomic() throws Exception {
        String original = "alpha\nbeta\ngamma\nbeta\n";
        // sequential edits: second edit targets text produced by the first
        JsonNode edits = OM.readTree("[{\"search\":\"alpha\",\"replace\":\"ALPHA\"},"
            + "{\"search\":\"ALPHA\\nbeta\",\"replace\":\"A\\nB\"}]");
        String out = AgentToolSupport.applyMultiEdits(original, null, edits);
        eq("A\nB\ngamma\nbeta\n", out, "sequential multi_edit applies on evolving text");
        // duplicate match rejects whole batch
        expectFail(original, "[{\"search\":\"beta\",\"replace\":\"x\"}]", "命中了多处");
        // second edit missing -> throws, original unchanged (in-memory only)
        expectFail(original, "[{\"search\":\"alpha\",\"replace\":\"A\"},{\"search\":\"nope\",\"replace\":\"x\"}]", "第 2 条");
        expectFail(original, "[{\"search\":\"\",\"replace\":\"x\"}]", "search 是空的");
        expectFail(original, "[]", "至少一条");
        expectFail(original, "{\"search\":\"alpha\"}", "edits 数组");
        // prior edit changing text so later search no longer unique
        expectFail("x x", "[{\"search\":\"x\",\"replace\":\"y\"}]", "命中了多处");
    }

    private static void expectFail(String original, String json, String needle) throws Exception {
        try {
            AgentToolSupport.applyMultiEdits(original, null, OM.readTree(json));
            throw new AssertionError("expected failure containing: " + needle);
        } catch (IllegalArgumentException e) {
            check(e.getMessage() != null && e.getMessage().contains(needle),
                "failure message should mention [" + needle + "], got: " + e.getMessage());
        }
    }

    private static void todoValidation() throws Exception {
        ObjectNode plan = AgentToolSupport.todoPlan(OM, OM.readTree(
            "[{\"content\":\"读代码\",\"status\":\"done\"},{\"content\":\" 改逻辑 \",\"status\":\"doing\",\"priority\":\"HIGH\"}]"));
        eq("agent", plan.path("source").asText(), "plan source agent");
        eq("running", plan.path("state").asText(), "plan state running");
        eq(false, plan.path("approximate").asBoolean(), "plan exact");
        eq(2, plan.path("entries").size(), "two entries");
        eq("completed", plan.path("entries").get(0).path("status").asText(), "status alias done->completed");
        eq("in_progress", plan.path("entries").get(1).path("status").asText(), "status alias doing->in_progress");
        eq("改逻辑", plan.path("entries").get(1).path("content").asText(), "content trimmed");
        eq("high", plan.path("entries").get(1).path("priority").asText(), "priority lowercased");
        eq("normal", plan.path("entries").get(0).path("priority").asText(), "priority default normal");
        expectTodoFail("[]", "至少一条");
        expectTodoFail("[{\"content\":\" \"}]", "缺 content");
        expectTodoFail("[{\"content\":\"a\",\"status\":\"in_progress\"},{\"content\":\"b\",\"status\":\"in_progress\"}]", "最多只能有一条");
        expectTodoFail("[{\"content\":\"a\",\"status\":\"weird\"}]", "status 只认");
        expectTodoFail("{\"content\":\"a\"}", "todos 数组");
    }

    private static void expectTodoFail(String json, String needle) throws Exception {
        try {
            AgentToolSupport.todoPlan(OM, OM.readTree(json));
            throw new AssertionError("expected todo failure containing: " + needle);
        } catch (IllegalArgumentException e) {
            check(e.getMessage() != null && e.getMessage().contains(needle),
                "todo failure should mention [" + needle + "], got: " + e.getMessage());
        }
    }

    private static void pathFence() throws Exception {
        Path base = Files.createTempDirectory("ah-tool-support-");
        try {
            Files.writeString(base.resolve("ok.txt"), "x");
            Path p = AgentToolSupport.resolveInside(base, "ok.txt");
            check(AgentToolSupport.isRegular(p), "inside path resolves to regular file");
            boolean rejected = false;
            try { AgentToolSupport.resolveInside(base, "../escape.txt"); }
            catch (Exception e) { rejected = true; check(e.getMessage().contains("越界"), "escape rejected as 越界"); }
            check(rejected, "parent traversal rejected");
            boolean gitRejected = false;
            try { AgentToolSupport.resolveInside(base, ".git/config"); }
            catch (Exception e) { gitRejected = true; check(e.getMessage().contains(".git"), ".git rejected"); }
            check(gitRejected, ".git path rejected");
        } finally {
            Files.walk(base).sorted(java.util.Comparator.reverseOrder()).forEach(q -> {
                try { Files.deleteIfExists(q); } catch (Exception ignore) { }
            });
        }
    }

    private static void digestSummary() {
        AgentRunDigest d = new AgentRunDigest();
        d.write("src/A.java", "edit_file");
        d.write("src/A.java", "multi_edit");
        d.write("tmp/old.txt", "delete_file");
        d.decision("用哪种方案", "方案A");
        d.failure("edit_file", "src/B.java", "search 找不到");
        d.todos("[x]读代码；[>]改逻辑");
        d.folded("read_file", "src/C.java", 1234, "package com.example;");
        String s = d.summary(4000);
        check(s.contains("已改动文件：src/A.java（2 次）"), "summary lists edited file with count");
        check(s.contains("已删除文件：tmp/old.txt"), "summary lists deleted file");
        check(!s.contains("src/A.java、tmp/old.txt"), "deleted not also listed as edited");
        check(s.contains("当前待办：[x]读代码；[>]改逻辑"), "summary includes todos");
        check(s.contains("问：用哪种方案 → 选：方案A"), "summary includes decision");
        check(s.contains("edit_file(src/B.java)：search 找不到"), "summary includes failure");
        check(s.contains("已折叠早期工具回执 1 条（read_file×1）"), "summary includes folded count/tool");
        check(s.contains("read_file(src/C.java) 1234 字"), "summary includes folded sample");
        check(s.contains("frames.jsonl"), "summary points to archive");
        eq(1, d.foldedCount(), "folded count tracked");
        String cut = d.summary(120);
        check(cut.length() <= 120, "summary respects cap length");
        check(cut.endsWith("…[摘要超长已截断]"), "truncated summary ends with marker");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void eq(Object expected, Object actual, String msg) {
        checks++;
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("FAIL: " + msg + " expected=<" + expected + "> actual=<" + actual + ">");
        }
    }
}
