package com.agenthub.orchest;

import com.agenthub.artifact.Worktrees;
import com.agenthub.cfg.Config;
import com.agenthub.core.Models.Task;
import com.agenthub.core.PathKey;
import com.agenthub.store.Db;
import com.agenthub.workspace.Storage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「删记录时连带删磁盘」的预演与执行（用户要求：不管工作区还是会话，我删了就把磁盘上的文件一起删掉）。
 *
 * 三条不可协商的口径：
 * 1. **预演与真删共用一份清单**（{@link TaskService#cascadeIdsOf}）。preview 算出来的目录，
 *    purge 就照着删——两处各列一遍迟早不一致，而这里不一致的代价是「界面说删 12 MB、实际删走了别的东西」。
 * 2. **路径围栏＝平台自己的目录**（{@link Config#insideOwned}：data / tasks / patches / worktrees）。
 *    工作区指向的工程目录永远不在这张表里，所以无论界面里填了什么路径都删不到。
 * 3. **默认什么都不删**。purgeFiles 是显式勾选的开关，不勾就退回原来的行为：只删记录，档案留着。
 */
public final class Purge {
    private static final Logger log = LoggerFactory.getLogger(Purge.class);

    private final Config cfg;
    private final Db db;
    private final TaskService tasks;
    private final Worktrees worktrees;

    public Purge(Config cfg, Db db, TaskService tasks) {
        this.cfg = cfg; this.db = db; this.tasks = tasks;
        this.worktrees = new Worktrees(cfg);
    }

    /** 一条会动的磁盘路径：档案目录 / patch / 工作树。kind 说清它是干什么的，界面原样列出来。 */
    public record Target(String path, String kind, long bytes, int files, boolean inside, boolean exists) {}

    /**
     * 预演结果：这些任务、这些目录、一共多大。fence 一并带上——record 里没有外部实例可读。
     * {@code rows} 只数 tasks 表里真有的行：{@code taskIds} 是「会落盘的档案名」，含 {@code .summary}
     * 这类不在表里的，界面若拿它报「任务几条」就会和真删返回的行数对不上。
     */
    public record Plan(List<String> taskIds, int rows, List<Target> targets, long bytes, int files, int refused,
                       List<String> fence) {
        /** 给界面/接口的形状：controller 的预演与确认两条路都回这个，字段不能两边各写一份。 */
        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tasks", rows);
            m.put("archiveIds", taskIds.size());
            m.put("taskIds", taskIds);
            List<Map<String, Object>> ts = new ArrayList<>();
            for (Target t : targets) {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("path", t.path()); x.put("kind", t.kind());
                x.put("bytes", t.bytes()); x.put("human", Storage.human(t.bytes()));
                x.put("files", t.files()); x.put("inside", t.inside()); x.put("exists", t.exists());
                ts.add(x);
            }
            m.put("targets", ts);
            m.put("bytes", bytes);
            m.put("human", Storage.human(bytes));
            m.put("files", files);
            m.put("refused", refused);
            m.put("fence", fence);
            m.put("note", "只删平台自己写下的运行档案 / patch / 隔离工作树；"
                + "你工作区指向的工程目录不在允许范围内，一个字节都不会动。已经改出去的代码要撤销请用 git。");
            return m;
        }
    }

    /** 只读预演：一个字都不删，把「删下去会动到什么」量出来给用户看。 */
    public Plan preview(List<String> rootTaskIds, List<String> extraArchivePaths) {
        List<String> ids = new ArrayList<>();
        Map<Path, String> wanted = new LinkedHashMap<>();
        for (String rid : dedupe(rootTaskIds)) {
            for (String id : tasks.cascadeIdsOf(rid)) {
                if (!ids.contains(id)) ids.add(id);
                put(wanted, cfg.taskArchive(id), id.endsWith(".summary") ? "汇总结论档案" : "任务运行档案");
                put(wanted, worktrees.dirOf(id), "隔离工作树");
            }
            Task t = db.getTask(rid);
            if (t != null && t.patchFile != null && !t.patchFile.isBlank()) put(wanted, Path.of(t.patchFile), "交付物 patch");
        }
        if (extraArchivePaths != null) {
            for (String x : extraArchivePaths) put(wanted, asPath(x), "会话摘要档案");
        }

        List<Target> targets = new ArrayList<>();
        long bytes = 0;
        int files = 0, refused = 0;
        for (Map.Entry<Path, String> e : wanted.entrySet()) {
            Target x = target(e.getKey(), e.getValue());
            if (x == null || !x.exists()) continue;
            targets.add(x);
            bytes += x.bytes(); files += x.files();
            if (!x.inside()) refused++;
        }
        targets.sort(Comparator.comparing(Target::path, String.CASE_INSENSITIVE_ORDER));
        List<String> fence = new ArrayList<>();
        for (Path p : cfg.ownedDirs()) fence.add(p.toString());
        int rows = 0;
        for (String id : ids) if (db.getTask(id) != null) rows++;
        return new Plan(ids, rows, targets, bytes, files, refused, fence);
    }

    /** 预演的清单按「父任务 id」展开，界面上要能逐条对上号。 */
    private static void put(Map<Path, String> m, Path p, String kind) {
        if (p == null) return;
        try { m.putIfAbsent(p.toAbsolutePath().normalize(), kind); } catch (Exception ignore) { }
    }

    /**
     * 把外部传进来的档案路径转成 Path：null、空串、非法字符一律回 **null**，由 {@link #put} 就地丢掉，
     * 一条脏输入不该把整份预演炸掉。
     * 只有 preview 这条路经过它——purge 删 extras 时是直接 {@code Path.of(p)}（见该方法），
     * 非法路径在那儿会原样抛出来；所以「预演没列出这一条」不等于「真删时会安全忽略它」。
     */
    private static Path asPath(String s) {
        try { return s == null ? null : Path.of(s); } catch (Exception e) { return null; }
    }

    /**
     * 量一个会动的磁盘路径，得出清单上那一行。三件事必须分清：
     * ① exists=false 照样返回记录（bytes/files 都记 0），由 preview 筛掉——
     *    「目录本来就没有」和「有但是空的」数字上长得一样，只能靠 exists 区分；
     * ② inside＝是否严格落在平台自己的目录里（{@link Config#insideOwned}，认的是 {@link Config#ownedDirs()}
     *    那五项：数据／档案／patch／临时／工作树；工作区指向的工程目录永远不在其中）。
     *    **越界的仍然列进清单**，只累加 refused，为的是界面上看得见到底是哪一条被拦了；
     * ③ 返回 null＝这个路径连量都量不出来（拼不出、遍历抛异常），它既不进清单也不计 refused——
     *    那是脏输入，不是「被围栏拦下」，两者不许混成同一个数。
     */
    private Target target(Path p, String kind) {
        try {
            Path n = p.toAbsolutePath().normalize();
            boolean exists = Files.exists(n);
            long[] sf = exists ? Storage.measure(n) : new long[]{0, 0};
            return new Target(n.toString(), kind, sf[0], (int) sf[1], cfg.insideOwned(n), exists);
        } catch (Exception e) { return null; }
    }

    /**
     * 真删：先按预演核对围栏，越界的有一条就整批中止（不做「删一半」——那样用户无法知道删到哪了）。
     * 实际动手仍走 TaskService.deleteTask，它自己带档案围栏与工作树回收，保证单删与批量删同一套行为。
     * 删除范围＝预览那份清单：级联的全部任务行（含赛马子任务与 events/metrics/approvals）＋每个 id 的档案目录
     * ＋ patch 文件＋隔离工作树，再加调用方点名的 extras。**不留快照、没有回收站**：档案是逐个 Files.delete 真删，
     * 库里那几行也一并级联删掉，删完没有第二份可还原——唯一安全的反悔是 deleteFiles=false 那趟（只删记录，
     * 档案目录留着，见下面那句 note），勾了就没有回头路。
     */
    public Map<String, Object> purge(List<String> rootTaskIds, List<String> extraArchivePaths, boolean deleteFiles) {
        Map<String, Object> out = new LinkedHashMap<>();
        Plan plan = preview(rootTaskIds, extraArchivePaths);
        out.put("preview", plan.json());
        if (!deleteFiles) {
            out.put("ok", true);
            out.put("filesDeleted", false);
            out.put("note", "没勾「连带删除磁盘文件」：只删记录，档案目录留着（随时能再删）");
            return out;
        }
        if (plan.refused() > 0) {
            out.put("ok", false);
            out.put("error", "预演里有 " + plan.refused() + " 个路径不在平台目录围栏内，整批中止（一个都没删）。"
                + "清单在 preview 里，请核对后手工处理。");
            log.warn("连带删除中止：{} 个越围栏路径，任务 {}", plan.refused(), rootTaskIds);
            return out;
        }
        int n = 0;
        for (String id : dedupe(rootTaskIds)) n += tasks.deleteTask(id);
        // 会话摘要这类「不挂在任务上的档案目录」由调用方点名传进来，deleteTask 管不到它们
        int extra = 0;
        if (extraArchivePaths != null) {
            for (String p : extraArchivePaths) {
                Path n2 = Path.of(p);
                if (!Files.exists(n2)) continue;
                if (!cfg.insideOwned(n2)) { log.warn("拒绝删除越围栏的档案目录：{}", n2); continue; }
                try (var s = Files.walk(n2)) {
                    s.sorted(Comparator.reverseOrder()).forEach(x -> { try { Files.delete(x); } catch (Exception ignore) { } });
                    extra++;
                } catch (Exception e) { log.warn("档案目录删除失败 {}: {}", n2, e.toString()); }
            }
        }
        out.put("ok", true);
        out.put("filesDeleted", true);
        out.put("deletedTasks", n);
        out.put("extraArchives", extra);
        out.put("freedBytes", plan.bytes());
        out.put("freedHuman", Storage.human(plan.bytes()));
        log.info("连带删除完成：{} 条任务、{} 个磁盘项（另清 {} 个非任务档案）、约 {}；围栏={}，工作区工程目录未动",
            n, plan.targets().size(), extra, Storage.human(plan.bytes()), cfg.ownedDirs());
        return out;
    }

    /**
     * 去掉 null／空白与重复的父任务 id，保持传进来的顺序。
     * 预演与真删各调它一次（类注释第 1 条），所以两边的清单顺序、条数必然一致——
     * 界面那句「会删 N 条」才等于真删的 N 条。入参为 null 回空表（＝什么都不删），不是「全删」。
     * 重复 id 必须在这儿收掉：{@link TaskService#deleteTask} 第二次只会回 0，看着像「删了但没删干净」。
     */
    private static List<String> dedupe(List<String> ids) {
        List<String> out = new ArrayList<>();
        if (ids == null) return out;
        for (String s : ids) if (s != null && !s.isBlank() && !out.contains(s)) out.add(s);
        return out;
    }

    // ---------- 会话 / 工作区两个入口 ----------

    /**
     * 会话名下会落盘的东西：它跑出来的任务（含子任务、汇总与会话摘要的档案目录）。
     * 会话摘要档案挂在 "&lt;sessionId&gt;.summarize" 上，不对应任何任务行，只能点名算进去。
     */
    public Plan sessionPlan(String sessionId) {
        return preview(db.rootTaskIdsBySession(sessionId),
            List.of(cfg.taskArchive(sessionId + ".summarize").toString()));
    }

    /** 工作区名下会落盘的东西：登记过这个目录的任务 + 该目录下每个会话的摘要档案。 */
    public Plan workspacePlan(String wsPath) {
        return preview(taskIdsOfWorkspace(wsPath), extrasOfWorkspace(wsPath));
    }

    /**
     * 一个目录名下所有会落盘的父任务＝「工作目录正好是这个目录」的任务 ∪ 「这个目录下的会话跑出来」的任务。
     * 只按 workdir 查会漏：纯对话会话不绑定目录，但它的轮次照样在磁盘上有档案——
     * 删掉这一组之后档案还留着，就是用户看到的"删不干净/删不掉"。
     * 预演与真删共用这一个方法（见类注释第 1 条口径），两处不许各列一遍。
     * 入参先过 {@link PathKey}：库里存的是反斜杠写法，界面/接口传进来的可能是正斜杠，
     * 不归一就会出现「预演说 0 条、点删除什么也没删掉」——按路径删必踩。
     */
    private List<String> taskIdsOfWorkspace(String wsPath) {
        String key = groupKey(wsPath);
        List<String> ids = new ArrayList<>(db.rootTaskIdsByWorkdir(key));
        for (com.agenthub.core.Models.Session s : db.sessionsByWorkspace(key)) {
            for (String id : db.rootTaskIdsBySession(s.id())) if (!ids.contains(id)) ids.add(id);
        }
        return ids;
    }

    /**
     * 工作区分组键：归一化后的目录，空白＝「不绑定目录」那一组（库里这一组存的是空串，不是 NULL）。
     * 不能直接把 {@link PathKey#of} 的结果拿去查：它对空白返回 null，而 SQL 里
     * {@code workspace_path = NULL} 永远不成立——纯对话那一组于是预演 0 条、真删 0 条，
     * 界面关掉弹层后分组还在，看着就是「删除按钮坏了」。
     */
    private static String groupKey(String wsPath) {
        String k = PathKey.of(wsPath);
        return k == null ? "" : k;
    }

    /**
     * 删会话。purgeFiles＝false 时就是原来的行为（只删消息与会话行，任务记录与档案留着）；
     * ＝true 时先把名下任务连档案一起删，再删会话行。
     * 顺序很重要：**先删任务、后删会话**——删会话会把任务的 session_id 置空，
     * 反过来做就再也找不回这些任务是哪个会话跑的了。
     */
    public Map<String, Object> session(String sessionId, boolean purgeFiles) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        if (!purgeFiles) {
            int n = db.deleteSession(sessionId);
            out.put("ok", n > 0);
            out.put("deleted", n);
            out.put("filesDeleted", false);
            if (n == 0) out.put("error", "会话不存在或已被删除: " + sessionId);
            log.info("删除会话 {}（只删记录；它跑出来的任务与档案按原样保留）", sessionId);
            return out;
        }
        Map<String, Object> p = purge(db.rootTaskIdsBySession(sessionId),
            List.of(cfg.taskArchive(sessionId + ".summarize").toString()), true);
        out.putAll(p);
        if (!Boolean.TRUE.equals(p.get("ok"))) {
            out.put("error", "连带删除没做完，会话记录保持原样： " + p.get("error"));
            return out;
        }
        int n = db.deleteSession(sessionId);
        out.put("deletedSession", n);
        out.put("ok", true);
        log.info("删除会话 {} 连带档案：任务 {} 条、约 {}（工作区工程目录未动）",
            sessionId, p.get("deletedTasks"), p.get("freedHuman"));
        return out;
    }

    /**
     * 删工作区。purgeFiles＝true 时连带删该目录下跑出来的任务与档案，并删掉它下面的会话记录；
     * **永远不删工作区指向的工程目录本身**（那不在围栏里，压根删不到）。
     */
    public Map<String, Object> workspace(long id, boolean purgeFiles) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workspaceId", id);
        com.agenthub.core.Models.Workspace w = db.wsById(id);
        if (w == null) { out.put("ok", false); out.put("error", "工作区不存在: " + id); return out; }
        out.put("path", w.path());
        if (!purgeFiles) {
            out.put("ok", db.removeWorkspace(id));
            out.put("filesDeleted", false);
            log.info("移除工作区 #{} {}（只删登记；任务记录、档案与该目录下的会话都原样保留）", id, w.path());
            return out;
        }
        Map<String, Object> p = purge(taskIdsOfWorkspace(w.path()),
            extrasOfWorkspace(w.path()), true);
        out.putAll(p);
        if (!Boolean.TRUE.equals(p.get("ok"))) {
            out.put("error", "连带删除没做完，工作区登记保持原样： " + p.get("error"));
            return out;
        }
        int sess = 0;
        // 同一个 groupKey：清单是按归一化路径算出来的，这里若拿 w.path() 原样去查，
        // 斜杠写法不一致时就会「预演讲了会话、真删一条也没删」——和上面那个空路径踩的是同一个坑。
        for (com.agenthub.core.Models.Session s : db.sessionsByWorkspace(groupKey(w.path()))) sess += db.deleteSession(s.id());
        out.put("removedWorkspace", db.removeWorkspace(id));
        out.put("deletedSessions", sess);
        out.put("projectDirTouched", false);
        log.info("移除工作区 #{} {} 连带档案：任务 {} 条、会话 {} 条、约 {}；工程目录本身未动",
            id, w.path(), p.get("deletedTasks"), sess, p.get("freedHuman"));
        return out;
    }

    /**
     * 删「未登记」的目录分组。侧栏里只要某个目录下跑过对话就会长出这么一组（workspaces 表里并没有这一行），
     * 所以它没有「登记」可删——要让它消失，只能删它名下的会话与轮次（连运行档案）。
     * 与 {@link #workspace} 同一套围栏：只删平台自己目录里的档案，工程目录本身删不到。
     */
    public Map<String, Object> workspaceByPath(String wsPath, boolean purgeFiles) {
        Map<String, Object> out = new LinkedHashMap<>();
        String key = groupKey(wsPath);
        List<com.agenthub.core.Models.Session> group = db.sessionsByWorkspace(key);
        out.put("path", wsPath);
        out.put("groupKey", key);
        out.put("matchedSessions", group.size());
        out.put("registered", false);
        if (!purgeFiles) {
            out.put("ok", false);
            out.put("error", "这个目录没登记成工作区，没有「登记行」可删；要让它从侧栏消失，"
                + "只能删它名下的会话与轮次（连带运行档案），界面走 purgeFiles=true 那条确认");
            return out;
        }
        // 一条都没匹配到却回 ok=true 就是「界面说删了、分组还在」的来路：宁可报错也不假装成功。
        if (group.isEmpty() && taskIdsOfWorkspace(key).isEmpty()) {
            out.put("ok", false);
            out.put("error", "按这个路径没匹配到任何会话或轮次（分组键=\"" + key + "\"），一个文件都没动。"
                + "多半是这一组已经删空了，刷新一下侧栏即可。");
            log.warn("清空未登记目录 {} 没匹配到任何会话（分组键={}），未执行删除", wsPath, key);
            return out;
        }
        // 与 workspacePlan 共用 taskIdsOfWorkspace：这里曾经单独写了一遍 rootTaskIdsByWorkdir，
        // 结果预演列出的会话轮次在真删时漏掉——「界面说删了、侧栏那组还在」就是这么来的。
        Map<String, Object> p = purge(taskIdsOfWorkspace(key), extrasOfWorkspace(key), true);
        out.putAll(p);
        if (!Boolean.TRUE.equals(p.get("ok"))) {
            out.put("error", "连带删除没做完，会话与轮次保持原样： " + p.get("error"));
            return out;
        }
        int sess = 0;
        for (com.agenthub.core.Models.Session s : group) sess += db.deleteSession(s.id());
        out.put("deletedSessions", sess);
        out.put("projectDirTouched", false);
        log.info("清空未登记目录 {} 名下的对话（分组键={}）：任务 {} 条、会话 {} 条、约 {}；工程目录本身未动",
            wsPath, key, p.get("deletedTasks"), sess, p.get("freedHuman"));
        return out;
    }

    /**
     * 这个目录名下「不挂在任何任务上」的档案＝组内每个会话的摘要档案（{@code &lt;sessionId&gt;.summarize}）；
     * 它由 askFree 那类后台调用落盘，deleteTask 顺着任务 id 收不到，只能在这儿按会话名单点名。
     * 查询按 {@link #groupKey} 归一后的键，理由同它：斜杠写法不一致就会少列几条，摘要档案留在盘上。
     * 这里既不看文件在不在、也不判围栏——两件事都由 preview 的 {@link #target} 统一做；
     * 但注意真删 extras 那一段只逐条跳过越围栏的（WARN 后继续），不像任务档案那样「有一条越界就整批中止」，
     * 所以 extras 的部分失败必须靠日志看，不能只看返回的 ok。
     * 组里没有会话时回空表（＝这组只有任务，没有摘要档案），不是出错。
     */
    private List<String> extrasOfWorkspace(String wsPath) {
        List<String> extras = new ArrayList<>();
        for (com.agenthub.core.Models.Session s : db.sessionsByWorkspace(groupKey(wsPath))) {
            extras.add(cfg.taskArchive(s.id() + ".summarize").toString());
        }
        return extras;
    }
}
