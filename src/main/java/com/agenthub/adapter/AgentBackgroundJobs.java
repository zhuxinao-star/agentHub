package com.agenthub.adapter;

import com.agenthub.core.ProcTree;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 平台 Agent 的后台命令登记处（run_command background:true）：
 * 每次任务一份，进程退出后写一条时间线事件、给模型留一条完成通知，等模型下一轮或 job_status 来取。
 * 任务结束/用户取消时由 closeAll / cancel 钩子把仍在跑的整棵进程树收掉，不留孤儿。
 */
final class AgentBackgroundJobs {
    final class Job {
        final String id;
        final String command;
        final long timeoutMs;
        final Process proc;
        final ProcTree tree;
        final long startedAt = System.currentTimeMillis();
        final StringBuilder out = new StringBuilder();
        final AtomicBoolean stopReq = new AtomicBoolean(false);
        volatile boolean truncated;
        volatile boolean done;
        volatile boolean timedOut;
        volatile int exitCode = Integer.MIN_VALUE;
        volatile long finishedAt;
        volatile String state = "running";   // running / done / stopped / timeout
        private Thread watcher;

        Job(String id, String command, long timeoutMs, Process proc) {
            this.id = id;
            this.command = command;
            this.timeoutMs = timeoutMs;
            this.proc = proc;
            this.tree = ProcTree.watch(proc);
        }

        long elapsedMs() { return (done ? finishedAt : System.currentTimeMillis()) - startedAt; }

        String output() {
            synchronized (out) { return out.toString(); }
        }
    }

    private final AgentAdapter.RunContext ctx;
    private final Path base;
    private final int maxOutputChars;
    private final int maxJobs;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final List<String> notices = new ArrayList<>();
    private final Runnable cancelHook = this::cancelAll;
    private int seq;

    AgentBackgroundJobs(AgentAdapter.RunContext ctx, Path base, int maxOutputChars, int maxJobs) {
        this.ctx = ctx;
        this.base = base;
        this.maxOutputChars = Math.max(500, maxOutputChars);
        this.maxJobs = Math.max(1, maxJobs);
        AgentAdapter.addCancelHook(ctx.taskId(), cancelHook);
    }

    synchronized int runningCount() {
        int n = 0;
        for (Job j : jobs.values()) if (!j.done) n++;
        return n;
    }

    /** 起一条后台命令（调用方已完成审批与命令非空校验）；超过并发上限抛 IllegalStateException。 */
    synchronized Job start(String cmd, long timeoutMs) throws IOException {
        if (runningCount() >= maxJobs) {
            throw new IllegalStateException("同时最多保留 " + maxJobs + " 个后台命令，先等一个结束或用 job_status 停掉一个");
        }
        ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", cmd);
        pb.directory(base.toFile());
        pb.redirectErrorStream(true);
        for (String k : CliHeadlessAdapter.SDK_ENV) pb.environment().remove(k);
        Process p = pb.start();
        Job job = new Job("bg-" + (++seq), cmd, timeoutMs, p);
        jobs.put(job.id, job);
        Thread drain = Thread.ofVirtual().name("bg-drain-" + job.id).start(() -> {
            try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (job.out) {
                        if (job.out.length() < maxOutputChars) job.out.append(line).append('\n');
                        else job.truncated = true;
                    }
                }
            } catch (IOException ignore) {
                // 进程被停掉时管道断开是正常结局，已有多少输出算多少
            }
        });
        job.watcher = Thread.ofVirtual().name("bg-watch-" + job.id).start(() -> watch(job, drain));
        return job;
    }

    private void watch(Job job, Thread drain) {
        boolean settled;
        try {
            settled = job.proc.waitFor(job.timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            settled = false;
        }
        if (!settled) {
            boolean userStop = job.stopReq.get();
            if (!userStop) job.timedOut = true;
            job.tree.reap();
            try {
                if (!job.proc.waitFor(2, TimeUnit.SECONDS)) job.proc.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try { drain.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try { job.exitCode = job.proc.isAlive() ? -1 : job.proc.exitValue(); }
        catch (Exception e) { job.exitCode = -1; }
        job.finishedAt = System.currentTimeMillis();
        job.state = job.stopReq.get() ? "stopped" : job.timedOut ? "timeout" : "done";
        job.done = true;
        String notice = buildNotice(job);
        synchronized (this) { notices.add(notice); }
        // 完成后立刻在时间线上留一行（Sink.emit 是 synchronized 的，后台线程可发）
        try {
            ObjectNode data = om.createObjectNode()
                .put("job_id", job.id).put("command", GatewayAgentAdapter.clip(job.command, 400))
                .put("state", job.state).put("exit_code", job.exitCode)
                .put("elapsed_ms", job.elapsedMs()).put("timeout_ms", job.timeoutMs)
                .put("output_chars", job.output().length());
            ctx.sink().emit("background", summaryLine(job), data.toString());
        } catch (Exception ignore) {
            // 任务已收口时 sink 可能不可写：通知仍留在 notices 里，不影响主流程
        }
    }

    private String summaryLine(Job job) {
        String tail = switch (job.state) {
            case "stopped" -> "已被停止";
            case "timeout" -> "超时被平台终止";
            default -> "已完成";
        };
        return "后台命令 " + job.id + " " + tail + "（退出码 " + job.exitCode + "，用时 "
            + (job.elapsedMs() / 1000) + " 秒）：" + GatewayAgentAdapter.clip(job.command, 100);
    }

    private String buildNotice(Job job) {
        String text = job.output();
        String head = text.length() <= 3000 ? text : text.substring(0, 3000) + "\n…[通知里只带前 3000 字符，完整输出用 job_status(job_id=\"" + job.id + "\") 查]";
        String tailState = switch (job.state) {
            case "stopped" -> "已停止（你调用过停止）";
            case "timeout" -> "超过 " + (job.timeoutMs / 1000) + " 秒没结束，已被平台连同进程树终止";
            default -> "已完成";
        };
        return "【平台通知·后台命令结束】\n- 编号：" + job.id + "\n- 命令：" + job.command
            + "\n- 结局：" + tailState + "\n- 退出码：" + job.exitCode
            + "\n- 用时：" + (job.elapsedMs() / 1000) + " 秒\n- 输出：\n"
            + (head.isEmpty() ? "（没有输出）" : head);
    }

    /** 取走尚未注入模型的完成通知。 */
    synchronized List<String> drainNotices() {
        if (notices.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(notices);
        notices.clear();
        return out;
    }

    synchronized boolean hasPendingNotices() { return !notices.isEmpty(); }

    synchronized Job get(String id) { return jobs.get(id); }

    synchronized List<Job> all() { return new ArrayList<>(jobs.values()); }

    /** job_status：list 摘要 / 单条详情 / 可选等待最多 waitSec 秒 / 停止。 */
    String status(String jobId, int waitSec, boolean stop) {
        Job job;
        if (jobId == null || jobId.isBlank()) {
            StringBuilder sb = new StringBuilder();
            synchronized (this) {
                if (jobs.isEmpty()) return "还没有后台命令（run_command 传 background:true 可起一条）。";
                sb.append("后台命令 ").append(jobs.size()).append(" 条：\n");
                for (Job j : jobs.values()) {
                    sb.append("- ").append(j.id).append(" [").append(stateZh(j)).append("] 用时 ")
                      .append(j.elapsedMs() / 1000).append(" 秒：")
                      .append(GatewayAgentAdapter.clip(j.command, 120)).append('\n');
                }
            }
            sb.append("用 job_status(job_id=\"bg-1\") 看输出/等待/停止。");
            return sb.toString();
        }
        synchronized (this) { job = jobs.get(jobId); }
        if (job == null) return "没有这个后台命令：" + jobId + "（用 job_status 不带 job_id 列出当前编号）。";
        if (stop) {
            if (job.done) return job.id + " 已经结束（退出码 " + job.exitCode + "，状态 " + stateZh(job) + "），不用再停。";
            job.stopReq.set(true);
            job.tree.reap();
            return "已请求停止 " + job.id + "（整棵进程树一起收）。";
        }
        if (waitSec > 0 && !job.done) {
            int sec = Math.min(30, Math.max(1, waitSec));
            long deadline = System.currentTimeMillis() + sec * 1000L;
            while (!job.done && System.currentTimeMillis() < deadline) {
                if (ctx.sink().cancelled() || ctx.sink().aborted()) break;
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(job.id).append(" 状态：").append(stateZh(job))
          .append("；退出码：").append(job.done ? String.valueOf(job.exitCode) : "（还在跑）")
          .append("；用时：").append(job.elapsedMs() / 1000).append(" 秒\n")
          .append("命令：").append(job.command).append('\n');
        if (!job.done) sb.append("（还没结束；可再带 wait_sec 等最多 30 秒，或 stop:true 停止。）\n");
        String out = job.output();
        if (job.truncated) out = out + "…[输出超过 " + maxOutputChars + " 字符，后面的未保留]\n";
        sb.append("输出：\n").append(out.isEmpty() ? "（暂无输出）" : out);
        return sb.toString();
    }

    private String stateZh(Job j) {
        if (!j.done) return "运行中";
        return switch (j.state) {
            case "stopped" -> "已停止";
            case "timeout" -> "超时被终止";
            default -> "已完成";
        };
    }

    /** 停掉所有还在跑的后台命令并摘掉取消钩子（execute finally 必须调用）。 */
    void cancelAll() {
        List<Job> running = new ArrayList<>();
        synchronized (this) {
            for (Job j : jobs.values()) if (!j.done) running.add(j);
        }
        for (Job j : running) {
            j.stopReq.set(true);
            try { j.tree.reap(); } catch (Exception ignore) { }
        }
    }

    /**
     * 任务模型循环收尾时调用：还有在跑的就终止它们，并回一句要贴进结果的说明；否则回空串。
     * 无论是否还有在跑的，都会把取消钩子摘掉，避免任务结束后的取消呼到已死的登记处。
     */
    String closeAllAndNote() {
        AgentAdapter.removeCancelHook(ctx.taskId(), cancelHook);
        List<String> alive = new ArrayList<>();
        synchronized (this) {
            for (Job j : jobs.values()) if (!j.done) alive.add(j.id + "（" + GatewayAgentAdapter.clip(j.command, 60) + "）");
        }
        if (alive.isEmpty()) return "";
        cancelAll();
        return "平台收尾：后台命令 " + String.join("、", alive) + " 还在跑，已随任务结束一并终止（要长跑请放前台或交给外部服务）。";
    }
}
