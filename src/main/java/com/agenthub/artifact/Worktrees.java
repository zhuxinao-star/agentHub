package com.agenthub.artifact;

import com.agenthub.cfg.Config;
import com.agenthub.core.PathKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 独立工作树（06 的 W2）：让"多家 Agent 并发写同一个工程"不再互相覆盖。
 *
 * 为什么用 `--detach` 而不是 `-b <分支>`：不建分支就没有"悬空分支"要回收，
 * 删掉目录 + prune 一次登记即清干净；交付物本来就是 patch（W1 能一键落回原工作区），
 * 不靠分支承载结果。
 *
 * 回收是硬要求：成功、失败、取消三条路都要走到 release，走不到就靠启动清扫兜底。
 */
public final class Worktrees {
    private static final Logger log = LoggerFactory.getLogger(Worktrees.class);

    /** 一棵已经开好的工作树。runDir＝这次真正给 Agent 用的目录；repoDir＝用户自己的工程目录。 */
    public record Iso(String runDir, String repoDir, Path dir, String baseline) {}

    private final Config cfg;

    public Worktrees(Config cfg) { this.cfg = cfg; }

    public String mode() { return cfg.worktreeMode; }
    public Path baseDir() { return cfg.worktreeDir; }
    public boolean keep() { return cfg.worktreeKeep; }

    /** 这次执行该不该隔离（只看配置与开关，不看目录是不是 git——那部分问 {@link #block}）。 */
    public boolean wanted(boolean allowWrite, boolean fanout) {
        if (!allowWrite) return false;
        switch (cfg.worktreeMode) {
            case "never": return false;
            case "always": return true;
            default: return fanout;
        }
    }

    /**
     * 能不能隔离：返回 null＝能，否则返回"为什么不能"。
     * 界面提示与后端判定共用这一处，避免两边口径不一致（赛马资格就吃过这个亏）。
     */
    public String block(String workdir) {
        if ("never".equals(cfg.worktreeMode)) return "worktree.mode=never（配置为不隔离，同目录直写）";
        if (workdir == null || workdir.isBlank()) return "任务没有工作目录，没有可隔离的工程";
        if (!Git.isRepo(workdir)) return "工作目录不是 git 仓库，开不了工作树（只能同目录直写）";
        return null;
    }

    /** 建一棵本次专用的工作树。失败＝抛异常：隔离是为了安全，开不出来绝不能悄悄退回直写。 */
    public Iso create(String taskId, String repoDir) throws IOException {
        Files.createDirectories(cfg.worktreeDir);
        Path dir = cfg.worktreeDir.resolve(safeName(taskId)).normalize();
        if (!dir.startsWith(cfg.worktreeDir)) throw new IOException("工作树路径越界（不在 " + cfg.worktreeDir + " 下）: " + dir);
        if (Files.exists(dir)) {
            log.warn("工作树目录已存在，先清掉旧的：{}", dir);
            deleteUnderFence(dir);
        }
        Git.ApplyResult r = Git.worktreeAdd(repoDir, dir);
        if (!r.ok()) {
            throw new IllegalStateException("git worktree add 失败（退出 " + r.exit() + "）："
                + oneLine(r.err().isEmpty() ? r.out() : r.err()));
        }
        String runDir = PathKey.of(dir.toString());
        String baseline = Git.head(runDir);
        if (baseline == null) throw new IllegalStateException("工作树建好了但读不到 HEAD：" + runDir);
        log.info("已开独立工作树 {}（仓库 {}，基线 {}）", runDir, repoDir, baseline);
        return new Iso(runDir, repoDir, dir, baseline);
    }

    /**
     * 回收：删工作树 + prune 登记 + 确认目录真的没了。
     * 返回一句人话，直接写进任务时间线——用户要能看出"它到底收干净了没有"。
     */
    public String release(Iso iso) {
        if (iso == null) return null;
        if (cfg.worktreeKeep) {
            String s = "已保留（worktree.keep=true）：" + iso.runDir() + "；排查完请手工 "
                + "git -C \"" + iso.repoDir() + "\" worktree remove --force \"" + iso.runDir() + "\"";
            log.warn("工作树按配置未回收：{}", iso.runDir());
            return s;
        }
        List<String> steps = new ArrayList<>();
        Git.ApplyResult rm = Git.worktreeRemove(iso.repoDir(), iso.dir());
        steps.add("worktree remove 退出 " + rm.exit());
        if (!rm.ok()) {
            // remove 失败多半是目录里有 git 认不出的残留或路径被占用；目录在本工具围栏内，直接删，再 prune
            try {
                deleteUnderFence(iso.dir());
                steps.add("目录已按围栏删除");
            } catch (Exception e) { steps.add("目录删除失败 " + e); }
        }
        Git.worktreePrune(iso.repoDir());
        boolean gone = !Files.exists(iso.dir());
        String s = gone ? "工作树已回收（" + String.join("，", steps) + "，prune 已做）"
            : "⚠ 工作树没收回干净（" + String.join("，", steps) + "）：" + iso.runDir();
        if (gone) log.info("工作树已回收 {}", iso.runDir()); else log.warn(s);
        return s;
    }

    /**
     * 启动清扫：上一代服务被杀掉时留下的工作树在这里收掉。
     * 从工作树里的 .git 指针反查仓库，再走正常回收；指针读不出来就直接删目录（都在本工具围栏内）。
     */
    public int recoverOrphans() {
        if (!Files.isDirectory(cfg.worktreeDir)) return 0;
        List<Path> left;
        try (Stream<Path> s = Files.list(cfg.worktreeDir)) {
            left = s.filter(Files::isDirectory).toList();
        } catch (IOException e) {
            log.warn("工作树目录列不出来（跳过启动清扫）：{}", e.toString());
            return 0;
        }
        int n = 0;
        for (Path d : left) {
            String repo = repoOf(d);
            if (repo != null) {
                Git.worktreeRemove(repo, d);
                Git.worktreePrune(repo);
            }
            // git worktree remove 自己就把目录删了；这时再 walk 会 NoSuchFileException，
            // 那是「已经收干净」的信号，不能报成清扫失败、更不能少算回收数。
            boolean gone = !Files.exists(d);
            if (!gone) {
                try { deleteUnderFence(d); gone = !Files.exists(d); }
                catch (Exception e) { log.warn("启动清扫：工作树 {} 删除失败: {}", d, e.toString()); }
            }
            if (gone) {
                n++;
                log.info("启动清扫：回收上次遗留的工作树 {}{}", d, repo == null ? "（没找到所属仓库，只清了目录）" : "（仓库 " + repo + "）");
            } else {
                log.warn("启动清扫：工作树 {} 还收不掉，请手工执行 git -C \"{}\" worktree prune", d, repo);
            }
        }
        return n;
    }

    /** 工作树里的 .git 是个文本指针：`gitdir: <repo>/.git/worktrees/<name>`；反推出主仓库目录。
     *  审批中心也用它：「始终允许」按工作区记，隔离任务跑在 worktree 里，
     *  不映射回主仓库的话，同一个仓库的授权会被拆成「一个目录一条」，等于记了也用不上。 */
    public static String repoOf(Path worktreeDir) {
        try {
            String s = Files.readString(worktreeDir.resolve(".git"), StandardCharsets.UTF_8).trim();
            if (!s.startsWith("gitdir:")) return null;
            Path g = Paths.get(s.substring("gitdir:".length()).trim()).toAbsolutePath().normalize();
            String marker = Paths.get(".git", "worktrees").toString();
            String full = g.toString();
            int i = full.toLowerCase().indexOf(marker.toLowerCase() + java.io.File.separator);
            if (i < 0) return null;
            return full.substring(0, i);
        } catch (Exception e) { return null; }
    }

    /** 只删本工具自己建的工作树目录：必须在 worktree.dir 之下，否则拒绝（防止把用户工程删了）。 */
    private void deleteUnderFence(Path dir) throws IOException {
        Path base = cfg.worktreeDir.toAbsolutePath().normalize();
        Path p = dir.toAbsolutePath().normalize();
        if (!p.startsWith(base) || p.equals(base)) throw new IOException("拒绝删除工作树目录（不在 " + base + " 下）：" + p);
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) {
                try { Files.deleteIfExists(x); } catch (Exception e) { throw new IOException("删除 " + x + " 失败: " + e, e); }
            }
        }
    }

    /** 任务 id 会直接当目录名用，去掉任何可能被当成路径片段的东西。 */
    private static String safeName(String taskId) {
        String s = taskId == null ? "task" : taskId.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isBlank() ? "task" : s;
    }

    /** 某条任务的工作树该落在哪（删除预演与真删都用它，免得两处各拼一遍名字对不上）。 */
    public Path dirOf(String taskId) { return cfg.worktreeDir.resolve(safeName(taskId)).normalize(); }

    /**
     * 删除任务档案时顺手收掉它的工作树：先按 .git 指针反查仓库走 git 的正规回收，
     * 认不出来（指针丢了）就只按围栏删目录——两种都要让主仓库的 worktree 登记不残留。
     */
    public String removeForDelete(String taskId) {
        Path dir = dirOf(taskId);
        if (!Files.isDirectory(dir)) return null;
        String repo = repoOf(dir);
        if (repo != null) {
            Git.worktreeRemove(repo, dir);
            Git.worktreePrune(repo);
        }
        if (Files.exists(dir)) {
            try { deleteUnderFence(dir); }
            catch (Exception e) {
                String s = "⚠ 工作树没删掉：" + dir + "（" + e.getMessage() + "）";
                log.warn(s);
                return s;
            }
        }
        boolean gone = !Files.exists(dir);
        String s = gone ? "工作树已随任务删除回收：" + dir + (repo == null ? "（没找到所属仓库，只清了目录）" : "（仓库 " + repo + "）")
            : "⚠ 工作树还在：" + dir;
        if (gone) log.info(s); else log.warn(s);
        return s;
    }

    /**
     * git 的话压成一句，只服务一处：{@link #create} 那句「git worktree add 失败（退出 X）：…」的异常文案
     * （调用它时 err 为空才退回取 out，所以两边都可能是这里吃进去的原文）。
     * 换行全折成空格、超过 400 字截断加省略号——这个 400 是本类的口径，跟 TaskService 里那条 600 字不是一个数，
     * 那边包的是 apply 的输出，别顺手「统一」掉。
     * 两边都没内容时写「(git 没有输出)」而不是空串：空串会让这条异常读起来像根本没带原因。
     */
    private static String oneLine(String s) {
        if (s == null || s.isBlank()) return "(git 没有输出)";
        String x = s.replaceAll("\r?\n+", " ").trim();
        return x.length() > 400 ? x.substring(0, 400) + "…" : x;
    }
}
