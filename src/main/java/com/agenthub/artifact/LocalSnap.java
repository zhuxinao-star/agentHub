package com.agenthub.artifact;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.agenthub.cfg.UiLimits;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 规则②的那份「改前」只有平台自己留得住：没进版本管理的文件，动手写之前抄一份底，
 * 收尾时按这份底造出「跟本轮改动前比」的 diff。
 *
 * <p>抄不成的那些（超过上限、二进制、留底目录写不进去）如实记一行原因进交付物说明——
 * 绝不把「读不到改前」当成「原本没有这个文件」，那会把一份改动凭空说成新建。
 *
 * <p>已经被 git/svn 收着的文件不走这条路：那份归规则①（跟已提交版本比），两边都出就成重复改动。
 */
public final class LocalSnap {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LocalSnap.class);

    /** 存在运行档案目录里的这个子目录下：随任务档案一起清理，不留到平台别处。 */
    public static final String SUB = "prewrite";
    // 留底的体积上限＝界面读文件的上限（config 的 ui.file-read-max-kb）：一条规矩，两处不吵架。
    // 以前这里是写死的 512 KB，比界面那 1 MB 还小，于是出现过「界面打得开、交付物里却说这份太大没留底」。
    private static final int MAX_FILES = 50;
    private static final ObjectMapper OM = new ObjectMapper();

    private LocalSnap() {}

    /** 一条留底记录：path 是工作目录内的相对路径（用 '/'），state 说明这一刻能不能拿到改前正文。 */
    private record Rec(String path, String state, String file, long bytes, String why) {}

    /**
     * 写入／删除之前调用。同一条任务里同一个文件只认第一次留的那份底——
     * 用户口径是「跟前一次改动比」＝这一轮开始时的样子，不是上一段改完的中间态。
     */
    public static void beforeWrite(Path archiveDir, String workdir, Path target) {
        if (archiveDir == null || target == null || workdir == null || workdir.isBlank()) return;
        String rel = relOf(workdir, target);
        if (rel == null) return;
        Path dir = archiveDir.resolve(SUB);
        List<Rec> recs = read(dir);
        for (Rec r : recs) if (r.path().equals(rel)) return;
        try {
            if (Files.isDirectory(target)) { add(dir, new Rec(rel, "dir", null, 0, "是个目录，不抄正文")); return; }
            if (!Files.isRegularFile(target)) { add(dir, new Rec(rel, "new", null, 0, null)); return; }
            long size = Files.size(target);
            if (UiLimits.overRead(size)) {
                add(dir, new Rec(rel, "tooBig", null, size, "改前正文有 " + size + " 字节，超过留底上限 "
                    + UiLimits.readMaxLabel() + "（config 的 ui.file-read-max-kb）"));
                return;
            }
            byte[] raw = Files.readAllBytes(target);
            if (isBinary(raw)) { add(dir, new Rec(rel, "binary", null, size, "二进制文件，正文不抄")); return; }
            Files.createDirectories(dir);
            String name = recs.size() + "-" + Integer.toHexString(rel.hashCode()) + "-before.txt";
            Files.write(dir.resolve(name), raw);
            add(dir, new Rec(rel, "had", name, size, null));
        } catch (Exception e) {
            try { add(dir, new Rec(rel, "failed", null, 0, "留底没成功：" + e)); } catch (Exception ignore) { }
        }
    }

    /**
     * 收尾时把留得住的那些补成 patch 段，路径是工作目录内的相对路径（没有仓库前缀，因为它本来就不在仓库里）。
     *
     * @param tmpRepo 一次性临时 git 仓库，放在平台自己的目录里，只用来造 diff
     */
    public static void appendTo(Path archiveDir, String workdir, StringBuilder merged,
                                List<String> notes, List<Map<String, Object>> repoInfo, Path tmpRepo) {
        List<Rec> recs = read(archiveDir.resolve(SUB));
        if (recs.isEmpty()) return;
        int local = 0;
        for (Rec r : recs) {
            Path abs;
            try { abs = com.agenthub.core.PathKey.inside(workdir, r.path()); }
            catch (Exception e) { notes.add(r.path() + " 的留底路径越出了工作目录，这段没有并进交付物"); continue; }
            if (Git.ownerRepo(workdir, abs) != null) continue;      // 有版本管理的归规则①，不重复出一份
            String after = null;
            boolean gone = false;
            try {
                if (Files.isRegularFile(abs)) {
                    if (UiLimits.overRead(Files.size(abs))) {
                        notes.add(r.path() + " 改后有 " + Files.size(abs) + " 字节，超过上限 "
                            + UiLimits.readMaxLabel() + "，正文没写进交付物");
                        continue;
                    }
                    after = new String(Files.readAllBytes(abs), StandardCharsets.UTF_8);
                } else gone = true;
            } catch (Exception e) { notes.add(r.path() + " 的改后正文读不出来：" + e); continue; }

            switch (r.state()) {
                case "new" -> {
                    if (gone) { notes.add(r.path() + " 这轮新建之后又被删掉了，交付物里没有它（也没改动可言）"); continue; }
                    String one = Git.newFileDiff(workdir, r.path(), notes);
                    if (one != null && !one.isBlank()) { merged.append(one); local++; }
                }
                case "had" -> {
                    if (gone) {
                        String d = Git.syntheticDiff(tmpRepo, r.path(), beforeText(archiveDir, r), null);
                        if (d == null) { notes.add(r.path() + " 的删除没能造成 diff（临时 git 仓库没跑成）"); continue; }
                        if (!d.isBlank()) { merged.append(d); local++; }
                    } else {
                        String b = beforeText(archiveDir, r);
                        if (b == null) { notes.add(r.path() + " 留过底但那份底读不出来，没有改前正文可比"); continue; }
                        if (b.equals(after)) continue;              // 写回了一模一样的内容＝没改动
                        String d = Git.syntheticDiff(tmpRepo, r.path(), b, after);
                        if (d == null) { notes.add(r.path() + " 的改动没能造成 diff（临时 git 仓库没跑成）"); continue; }
                        if (!d.isBlank()) { merged.append(d); local++; }
                    }
                }
                default -> {
                    if (r.why() != null && !"new".equals(r.state())) notes.add(r.path() + "：" + r.why());
                }
            }
        }
        if (local > 0) {
            Map<String, Object> ri = new LinkedHashMap<>();
            ri.put("rel", "."); ri.put("root", workdir);
            ri.put("kind", "none"); ri.put("baseline", null);
            ri.put("label", "没进版本管理，跟本轮改动前比（平台写的" + local + " 份留了底）");
            repoInfo.add(ri);
        }
    }

    /**
     * 这条任务给这个路径留过改前底本吗？全文对比的「改前」在没版本管理的那条腿上只认这一份。
     *
     * @return 留底正文；没留过／留不了（新建、二进制、超大）都返回 null，由调用方说明是哪一种
     */
    public static String beforeOf(Path archiveDir, String rel) {
        if (archiveDir == null || rel == null) return null;
        for (Rec r : read(archiveDir.resolve(SUB))) {
            if (!r.path().equals(rel) || !"had".equals(r.state())) continue;
            return beforeText(archiveDir, r);
        }
        return null;
    }

    /**
     * 把留底那份正文读回来（'/' 无关，直接按 UTF-8 整份读）。
     * 返回 null 有三种可能，且对调用方是同一件事：这份底根本不存在（state 是 new/dir/tooBig/binary/failed，
     * file 本来就是 null）、留底文件不在了、或读不动——都只表示「没有改前正文可比」。
     * 不许改成返回空串：空串读起来是「改前是个空文件」，会把一份修改凭空说成新建。
     */
    private static String beforeText(Path archiveDir, Rec r) {
        if (r.file() == null) return null;
        try {
            Path p = archiveDir.resolve(SUB).resolve(r.file());
            return Files.isRegularFile(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : null;
        } catch (Exception e) { return null; }
    }

    /** 工作目录内的相对路径（'/' 分隔）；越出工作目录的返回 null，那种东西不是这条任务的改动。 */
    private static String relOf(String workdir, Path target) {
        try {
            Path base = Path.of(workdir).toAbsolutePath().normalize();
            Path t = target.toAbsolutePath().normalize();
            if (!t.startsWith(base)) return null;
            String rel = base.relativize(t).toString().replace('\\', '/');
            return rel.isBlank() ? null : rel;
        } catch (Exception e) { return null; }
    }

    /**
     * 二进制判定：只看开头 8000 字节里有没有 NUL，有就当二进制（整份字节都读进来了才判，不额外开文件）。
     * 判错的代价只朝一个方向——文本被误判成二进制就不抄底，交付物里会写一句「二进制文件，正文不抄」，
     * 那份改动只是比较不了；反过来若真把二进制抄成 -before.txt，回头按 UTF-8 读回来造 diff，
     * 得到的是一篇花掉的正文和一份没人能落地的 patch。
     */
    private static boolean isBinary(byte[] raw) {
        int n = Math.min(raw.length, 8000);
        for (int i = 0; i < n; i++) if (raw[i] == 0) return true;
        return false;
    }

    /**
     * 读留底索引 index.jsonl（追加写的那份），返回的顺序＝动手写的顺序。
     * 目录不存在、没有索引文件、整个文件读不动都回空表——空表＝「这条任务一个写前留底都没有」，
     * 不是「留过底但读不出来」，调用方（{@link #appendTo}／{@link #beforeOf}）都只按空表往下走。
     * 单行坏掉（正在写的半行、坏 JSON）只跳过那一行，其余照收：绝不因为最后一条没写完就作废整份账。
     * state 原样带回、这里不解释（had/new/dir/tooBig/binary/failed 的含义见 {@link #beforeWrite} 的分支）。
     */
    private static List<Rec> read(Path dir) {
        List<Rec> out = new ArrayList<>();
        Path idx = dir == null ? null : dir.resolve("index.jsonl");
        if (!Files.isRegularFile(idx)) return out;
        try {
            for (String line : Files.readAllLines(idx, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    var n = OM.readTree(line);
                    out.add(new Rec(n.path("path").asText(""), n.path("state").asText(""),
                        blankToNull(n.path("file").asText(null)), n.path("bytes").asLong(0),
                        blankToNull(n.path("why").asText(null))));
                } catch (Exception ignore) { }      // 半行（正在写）或坏行都跳过，不影响其余记录
            }
        } catch (Exception ignore) { }
        return out;
    }

    /** 索引里空串代表「没有这份」，读回来要还原成 null，别让它变成指向留底目录自己的空文件名。 */
    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }

    /**
     * 追加一条留底记录。synchronized 是必要的：一次任务里多个虚拟线程会并发写索引，
     * 不加锁就可能把两条记录交织成一行谁也读不出的东西（锁的是 LocalSnap 这个类，跨任务也是串行的）。
     * 写不进去只记一行 WARN 并把异常吞掉——留底失败只是少一条规则②的对比口径，
     * 绝不能把用户要点的那次文件写入一起拖失败（本方法在写入之前被调用，一抛就打断用户的动作）。
     */
    private static synchronized void add(Path dir, Rec r) {
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve("index.jsonl"),
                (OM.writeValueAsString(Map.of("path", r.path(), "state", r.state(),
                    "bytes", r.bytes(),
                    "file", r.file() == null ? "" : r.file(),
                    "why", r.why() == null ? "" : r.why())) + "\n").getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            // 留底失败只是少了规则②那条对比口径，绝不能把用户的写入动作一起拖失败
            log.warn("写前留底记录落不下 {}：{}", r.path(), e.toString());
        }
    }
}
