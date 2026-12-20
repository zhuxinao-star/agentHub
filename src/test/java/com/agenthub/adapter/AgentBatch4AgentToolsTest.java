package com.agenthub.adapter;

import com.agenthub.authz.Secrets;
import com.agenthub.cfg.Config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 第四批本机校验（不依赖模型与网关）：
 * 1) 平台自研 Agent 的只读工具能吃「附加可读目录」：绝对路径/相对路径都能解析，回执里用绝对路径标注；
 * 2) 围栏没松：越界路径、.git 仍拒绝；写工具在 allowWrite=false 与子 Agent 档下都拒绝；
 * 3) 子 Agent 只读工具目录不含 task / todo / ask_user / 写与命令。
 * 用法同 AgentBatch3Test。
 */
public final class AgentBatch4AgentToolsTest {
    private static int pass, fail;

    private static void eq(Object want, Object got, String name) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; } else { fail++; System.out.println("FAIL " + name + "\n  want=" + want + "\n  got =" + got); }
    }

    private static void yes(boolean cond, String name) { eq(true, cond, name); }

    private static void has(String text, String needle, String name) {
        boolean ok = text != null && text.contains(needle);
        if (ok) { pass++; } else { fail++; System.out.println("FAIL " + name + "\n  missing=" + needle + "\n  text=" + text); }
    }

    private static final class Sink implements AgentAdapter.EventSink {
        final List<String> events = new ArrayList<>();
        @Override public synchronized long emit(String type, String text, String dataJson) {
            events.add(type + "|" + text + "|" + dataJson);
            return events.size();
        }
        @Override public void delta(String type, String chunk) { }
        @Override public void flushDeltas() { }
        @Override public boolean cancelled() { return false; }
    }

    private static AgentAdapter.RunContext ctx(Path base, Sink sink, List<String> extraDirs, boolean allowWrite) {
        return new AgentAdapter.RunContext("probe-b4", null, "", base.toString(), true, allowWrite,
            sink, null, null, null, null, null, null, null, extraDirs);
    }

    private static GatewayChat.ToolUse use(String name, String args) {
        return new GatewayChat.ToolUse("call-1", name, args);
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ah-b4-tools-");
        Path base = Files.createDirectories(root.resolve("work"));
        Path extra = Files.createDirectories(root.resolve("outside"));
        Files.writeString(base.resolve("inside.txt"), "工作区里的文件\n");
        Files.writeString(extra.resolve("note.txt"), "附加目录里的文件：BLUE-WHALE\n");
        Files.createDirectories(base.resolve(".git"));
        Files.writeString(base.resolve(".git/config"), "[core]\n");
        Files.writeString(root.resolve("secret.txt"), "不该读到\n");

        Files.createDirectories(root.resolve("config"));
        for (String f : List.of("agenthub.yaml", "agents.yaml", "routes.yaml", "providers.yaml")) {
            Files.writeString(root.resolve("config").resolve(f), "");
        }
        Config cfg = Config.load(root);
        try {
            GatewayAgentAdapter adapter = new GatewayAgentAdapter(cfg, new Secrets(), null);
            Sink sink = new Sink();

            var absRead = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("read_file", "{\"path\":\"" + extra.resolve("note.txt").toString().replace("\\", "\\\\") + "\"}"),
                List.of(), null, false);
            yes(absRead.ok(), "read_file accepts absolute path in extra dir");
            has(absRead.content(), "BLUE-WHALE", "read_file returns extra-dir content");
            has(absRead.content(), extra.toString().replace('\\', '/'), "read receipt labels extra path as absolute");

            var relRead = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("read_file", "{\"path\":\"note.txt\"}"), List.of(), null, false);
            yes(relRead.ok(), "read_file resolves relative name in extra dir when absent in base");
            has(relRead.content(), "BLUE-WHALE", "relative extra-dir read returns content");

            var baseWins = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("read_file", "{\"path\":\"inside.txt\"}"), List.of(), null, false);
            yes(baseWins.ok() && baseWins.content().contains("工作区里的文件"), "base wins for same relative name");

            var escape = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("read_file", "{\"path\":\"../secret.txt\"}"), List.of(), null, false);
            yes(!escape.ok(), "read_file rejects path outside all roots");
            has(escape.content(), "不在可读范围", "escape explains fence");

            var git = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("read_file", "{\"path\":\".git/config\"}"), List.of(), null, false);
            yes(!git.ok(), "read_file still rejects .git");

            var write = adapter.run(ctx(base, sink, List.of(extra.toString()), false), base,
                use("write_file", "{\"path\":\"x.txt\",\"content\":\"x\"}"), List.of(), null, false);
            yes(!write.ok(), "write_file rejected when allowWrite=false");
            has(write.content(), "没勾「允许改文件」", "write rejection explains why");

            var subWrite = adapter.run(ctx(base, sink, List.of(extra.toString()), true), base,
                use("write_file", "{\"path\":\"x.txt\",\"content\":\"x\"}"), List.of(), null, true);
            yes(!subWrite.ok(), "write_file rejected in sub-agent mode even with allowWrite=true");
            has(subWrite.content(), "子 Agent 只能只读调查", "sub write rejection explains why");

            var subTask = adapter.run(ctx(base, sink, List.of(extra.toString()), true), base,
                use("task", "{\"prompt\":\"再派一个\"}"), List.of(), null, true);
            yes(!subTask.ok(), "sub-agent cannot recurse via task");
            has(subTask.content(), "子 Agent 只能只读调查", "recursion rejection explains why");

            var catalog = adapter.subToolCatalog(List.of());
            List<String> names = new ArrayList<>();
            for (var t : catalog) names.add(t.path("function").path("name").asText());
            yes(!names.contains("task") && !names.contains("todo") && !names.contains("ask_user"),
                "sub tool catalog excludes task/todo/ask_user: " + names);
            yes(!names.contains("write_file") && !names.contains("run_command"),
                "sub tool catalog excludes write/command: " + names);
            yes(names.contains("read_file") && names.contains("grep"), "sub tool catalog keeps read tools");
        } finally {
            try (var s = Files.walk(root)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignore) { }
                });
            }
        }
        System.out.println("AgentBatch4AgentToolsTest " + (fail == 0 ? "OK" : "FAILED") + ": " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
