package com.agenthub.adapter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 第三批的两块纯逻辑/本地进程验证（不依赖实时网关与模型）：
 * 1) AgentRunDigest：压缩折叠后的结构化摘要是否保留改动/删除/失败/决定/待办/折叠统计，超长是否截断；
 * 2) AgentBackgroundJobs：真起 cmd 后台命令，验证输出/完成通知/时间线事件、超时连同进程树终止、
 *    并发上限、收尾时仍在跑的命令被终止且取消钩子摘干净。
 * 用法同 AgentToolSupportTest：java -cp "target/classes;target/test-classes;<cp>" com.agenthub.adapter.AgentBatch3Test
 */
public final class AgentBatch3Test {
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

    private static AgentAdapter.RunContext ctx(String taskId, Sink sink, Path dir) {
        return new AgentAdapter.RunContext(taskId, null, "", dir.toString(), false, true,
            sink, null, null, null, null, null, null, null, null);
    }

    private static void waitDone(AgentBackgroundJobs.Job job, long ms) throws Exception {
        long t0 = System.currentTimeMillis();
        while (!job.done && System.currentTimeMillis() - t0 < ms) Thread.sleep(50);
    }

    public static void main(String[] args) throws Exception {
        // ---------- AgentRunDigest ----------
        AgentRunDigest d = new AgentRunDigest();
        d.write("src/A.java", "write_file");
        d.write("src/A.java", "edit_file");
        d.write("tmp/B.txt", "write_file");
        d.write("tmp/B.txt", "delete_file");
        d.failure("run_command", "mvn test", "exit 1\nBUILD FAILURE");
        d.decision("存储用哪个", "SQLite");
        d.todos("1. 改 A\n2. 跑测试");
        d.folded("grep", "src/A.java", 5000, "class A {");
        d.folded("grep", "src/A.java", 4000, "class A {");
        String s = d.summary(5000);
        eq(2, d.foldedCount(), "digest foldedCount");
        has(s, "【平台维护的运行摘要（结构化，上下文压缩后据此继续）】", "digest header");
        has(s, "src/A.java（2 次）", "digest edits merged and counted");
        has(s, "已删除文件：tmp/B.txt", "digest deleted file");
        yes(!s.contains("已改动文件：src/A.java（2 次）、tmp/B.txt"), "digest deleted file not left in edits");
        has(s, "run_command(mvn test)：exit 1 BUILD FAILURE", "digest failure line normalized");
        has(s, "问：存储用哪个 → 选：SQLite", "digest decision");
        has(s, "当前待办：1. 改 A", "digest todos first line");
        has(s, "2. 跑测试", "digest todos second line");
        has(s, "已折叠早期工具回执 2 条（grep×2）", "digest folded stats");
        has(s, "grep(src/A.java) 5000 字：开头「class A {」", "digest folded sample");
        String cut = d.summary(80);
        yes(cut.length() <= 80 && cut.endsWith("…[摘要超长已截断]"), "digest cap truncates with note, len=" + cut.length());
        String empty = new AgentRunDigest().summary(5000);
        yes(empty.contains("【平台维护的运行摘要") && !empty.contains("已改动文件") && !empty.contains("已折叠早期工具回执"),
            "digest empty only carries header and footnote");

        // ---------- AgentBackgroundJobs ----------
        Path dir = Files.createTempDirectory("ah-bg-probe-");
        String tid = "probe-bg-" + System.nanoTime();
        Sink sink = new Sink();
        AgentBackgroundJobs bg = new AgentBackgroundJobs(ctx(tid, sink, dir), dir, 20000, 2);
        yes(AgentAdapter.CANCEL_HOOKS.containsKey(tid), "bg registers cancel hook");

        AgentBackgroundJobs.Job j1 = bg.start("echo bg-probe-output", 10000);
        eq("bg-1", j1.id, "bg first job id");
        waitDone(j1, 5000);
        yes(j1.done && "done".equals(j1.state), "bg echo job finishes done, state=" + j1.state);
        eq(0, j1.exitCode, "bg echo job exit code");
        has(bg.status("bg-1", 1, false), "bg-probe-output", "job_status shows output");
        has(bg.status("bg-1", 1, false), "已完成", "job_status shows done state");
        List<String> notes = bg.drainNotices();
        eq(1, notes.size(), "bg one completion notice");
        has(notes.get(0), "【平台通知·后台命令结束】", "bg notice header");
        has(notes.get(0), "bg-probe-output", "bg notice carries output");
        eq(List.of(), bg.drainNotices(), "bg notices drained once");
        for (int i = 0; i < 40 && sink.events.isEmpty(); i++) Thread.sleep(50);
        synchronized (sink) {
            yes(sink.events.size() == 1 && sink.events.get(0).startsWith("background|")
                && sink.events.get(0).contains("\"job_id\":\"bg-1\"")
                && sink.events.get(0).contains("\"state\":\"done\"")
                && sink.events.get(0).contains("\"exit_code\":0"), "bg emits background timeline event");
        }

        AgentBackgroundJobs.Job j2 = bg.start("ping -n 6 127.0.0.1 >nul", 300);
        waitDone(j2, 5000);
        yes(j2.done && j2.timedOut && "timeout".equals(j2.state), "bg timeout kills long job, state=" + j2.state + " ms=" + j2.elapsedMs());
        has(bg.status("bg-2", 1, false), "超时被终止", "bg timeout state in job_status");
        has(bg.drainNotices().get(0), "已被平台连同进程树终止", "bg timeout notice wording");
        yes(bg.runningCount() == 0, "bg no running jobs after done/timeout");

        // 并发上限 + 收尾终止 + 取消钩子摘除
        String tid2 = "probe-bg-" + System.nanoTime();
        AgentBackgroundJobs bg2 = new AgentBackgroundJobs(ctx(tid2, new Sink(), dir), dir, 20000, 1);
        AgentBackgroundJobs.Job j3 = bg2.start("ping -n 10 127.0.0.1 >nul", 30000);
        String capMsg = "";
        try { bg2.start("echo should-not-run", 5000); } catch (IllegalStateException e) { capMsg = e.getMessage(); }
        has(capMsg, "同时最多保留 1 个后台命令", "bg max jobs enforcement");
        eq(1, bg2.all().size(), "bg only one job registered when capped");
        String closeNote = bg2.closeAllAndNote();
        has(closeNote, "平台收尾：后台命令 bg-1", "bg closeAllAndNote names running job");
        yes(!AgentAdapter.CANCEL_HOOKS.containsKey(tid2), "bg closeAllAndNote removes cancel hook");
        waitDone(j3, 5000);
        yes(j3.done && "stopped".equals(j3.state), "bg closeAllAndNote stops running job, state=" + j3.state);

        bg.closeAllAndNote();
        yes(!AgentAdapter.CANCEL_HOOKS.containsKey(tid), "bg first registry hook removed at close");
        try { Files.deleteIfExists(dir); } catch (Exception ignore) { }

        System.out.println("AgentBatch3Test " + (fail == 0 ? "OK" : "FAILED") + ": " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
