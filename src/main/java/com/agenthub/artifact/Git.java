package com.agenthub.artifact;

import com.agenthub.cfg.UiLimits;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 交付物（详细设计 §8）：任务完成后把「相对已提交版本的改动」收成一份 patch，一等公民是 diff 不是聊天。
 *
 * <p>这一个类是平台的版本管理驱动，git 与 svn 两家都在这儿：两家的取数、转格式、取改前正文各有一套方法，
 * 但对外只交一份 git 形态的 patch——平台只留一套解析器（{@link PatchView}）、一条落地路径（git apply，
 * 它在非仓库目录里同样能把 patch 打进工作区，实测过）。
 */
public final class Git {

    /**
     * 这个仓库的「已提交版本」在哪（规则①比的就是它）：短 HEAD，5 秒取不到就回 null。
     * null 涵盖「不是仓库」「一次提交都没有」「git 不在 PATH」「命令超时」四种——只知道「取不出基线」，
     * 不知道是哪一种，所以调用方只拿它判「能不能比」（{@link #isRepo}、{@link #addRepo}、
     * {@link com.agenthub.artifact.Worktrees#create}），不许改成空串：空串会被读成「有基线，名字是空的」。
     */
    public static String head(String dir) {
        String out = run(List.of("git", "-C", dir, "rev-parse", "--short", "HEAD"), 5);
        return out == null || out.isBlank() ? null : out.trim();
    }

    /**
     * 版本管理形态。两家的「已提交版本」不是同一个东西：git 看 HEAD，svn 看 BASE
     * （上一次 update 下来的那份 pristine）。基线取错等于给用户看一份对不上的对比。
     */
    public enum Kind { GIT, SVN }

    /** 这个目录是不是仓库根；只认 .git / .svn 两个标记（git worktree/子模块的 .git 是个文件，同样算）。 */
    public static Kind kindOf(String dir) {
        if (dir == null || dir.isBlank()) return null;
        Path p = Path.of(dir);
        if (!Files.isDirectory(p)) return null;
        if (Files.exists(p.resolve(".git"))) return Kind.GIT;
        if (Files.exists(p.resolve(".svn"))) return Kind.SVN;
        return null;
    }

    /** 往下找仓库时不进来的目录：这些下面不会放用户要交付的仓库，进去一趟就是几分钟。 */
    private static final Set<String> SKIP_DIRS = java.util.Set.of(
        "node_modules", "target", "dist", "build", "out", "obj", "bin", "vendor",
        "__pycache__", ".idea", ".vscode", ".gradle");

    /** 一次扫描的结果：仓库根清单 + 是不是撞到上限没看完（撞到了要能说出来，不能假装扫全了）。 */
    public record Roots(List<String> repos, boolean truncated) {}

    /**
     * 工作目录里有哪几个仓库：自己就是仓库就不再往下找；不是就往下探两级。
     * 「一个目录装着好几个仓库」（D:\git\cms-zhaoshang 那种容器目录）是常态——
     * 过去只把工作目录本身当仓库根，认不出就整条交付物链路直接不产出，用户看到的就是「没有文件对比」。
     */
    public static Roots repoRoots(String workdir, int cap) {
        List<String> found = new ArrayList<>();
        boolean cut = false;
        if (workdir == null || workdir.isBlank()) return new Roots(found, false);
        Path root = Path.of(workdir);
        if (!Files.isDirectory(root)) return new Roots(found, false);
        if (kindOf(workdir) != null) return new Roots(List.of(root.toString()), false);
        List<Path> frontier = List.of(root);
        for (int depth = 0; depth < 2 && !cut; depth++) {
            List<Path> next = new ArrayList<>();
            for (Path dir : frontier) {
                List<Path> kids = new ArrayList<>();
                try (java.util.stream.Stream<Path> s = Files.list(dir)) { s.forEach(kids::add); }
                catch (Exception e) { continue; }
                if (kids.size() > 400) { kids = kids.subList(0, 400); cut = true; }   // 巨型目录先保扫描有界
                // 每项只问一次属性（是不是目录、多大、标记文件还在不在），不再像以前那样一项三四趟原生调用。
                // 这一趟实测 1～2 毫秒，所以<b>串行就够，没有并行</b>：真正烧秒的是每个仓库那一次进程启动
                // （见 {@link #scan(String, int, boolean)}），不是这里的目录走查。
                for (Path k : kids) {
                    Child h = probeChild(k);
                    if (h == null) continue;
                    if (h.repo() != null) {
                        found.add(h.repo());
                        if (found.size() >= cap) { cut = true; break; }
                    } else {
                        next.add(h.dir());
                    }
                }
                if (cut) break;
            }
            frontier = next;
        }
        return new Roots(found, cut);
    }

    /** 目录里的一项：是仓库根（带路径），还是普通目录（要往下钻），或者压根不看（null）。 */
    private record Child(String repo, Path dir) {}

    /**
     * 问一项的形态：先看名字（{@code .} 开头与 {@link #SKIP_DIRS} 那些一眼跳过，一次原生调用都不花），
     * 再看它是不是目录，最后问标记文件在不在。与 {@link #kindOf} 同一条判据，只是把「不看」那两类
     * 提前挡住，并且一次给出「是仓库根」还是「要往下钻」，调用方不必再问第二遍。
     */
    private static Child probeChild(Path k) {
        String nm = k.getFileName().toString();
        if (nm.startsWith(".") || SKIP_DIRS.contains(nm)) return null;
        if (!Files.isDirectory(k)) return null;
        if (Files.exists(k.resolve(".git")) || Files.exists(k.resolve(".svn"))) return new Child(k.toString(), null);
        return new Child(null, k);
    }

    /**
     * 这个文件归哪个仓库管：从文件往上一直找，找到标记为止。
     * 要越过工作目录：工作目录本身可能就是个仓库子目录，那种文件照样有已提交版本可比（规则①），
     * 不能因为它上面三层的 .git 出了工作目录范围就把它说成「没进版本管理」。
     * 返回 null＝它确实没进版本管理（这时才有「跟本轮改动前比」那条口径可言）。
     */
    public static String ownerRepo(String workdir, Path absFile) {
        if (workdir == null || workdir.isBlank() || absFile == null) return null;
        Path p = absFile.toAbsolutePath().normalize().getParent();
        Path stop = Path.of(workdir).toAbsolutePath().normalize().getRoot();
        int hops = 0;
        while (p != null && hops++ < 24) {
            if (kindOf(p.toString()) != null) return p.toString();
            if (p.equals(stop)) break;
            p = p.getParent();
        }
        return null;
    }

    /** 仓库根相对工作目录的位置，用 '/' 分隔；patch 里的路径要靠它把「哪个仓库」说清楚。 */
    public static String relToWorkdir(String workdir, String repo) {
        if (workdir == null || repo == null) return "";
        Path w = Path.of(workdir).toAbsolutePath().normalize();
        Path r = Path.of(repo).toAbsolutePath().normalize();
        if (w.equals(r)) return "";
        try { return w.relativize(r).toString().replace('\\', '/'); } catch (Exception e) { return ""; }
    }

    /** Agent 新建的未跟踪文件上限：再多只按清单统计，不逐文件展开 diff。 */
    private static final int MAX_NEW_FILES = 50;
    // 单个新文件「正文写不写进 patch」的体积上限＝界面读文件的上限（config 的 ui.file-read-max-kb）：
    // 原来这里是另一份 512 KB，于是新存的文件在界面里打得开、在交付物里却没有正文，两处说法对不上。
    /**
     * 向 git/svn 要「没被管起来的文件」这张清单时的取数上限。
     * 它只是防止一条命令回几十万行、或把一个没被管的 {@code node_modules} 整棵摊平，
     * <b>不充当「算不算本轮改动」的判据</b>——判据是 {@link Window} 那个时间窗。
     * 名单会漏（这次就漏了 {@code .smarttomcat}、{@code .zcode}），时间窗不用猜名字。
     * 旧代码在这里也写死 {@link #MAX_NEW_FILES}（50），于是一摞没动过的 IDE 旧文件能把名额占满，
     * 把这一轮真新建的文件挤到清单外面——所以取数放宽到 500，筛完之后再按 50 截。
     */
    private static final int MAX_SCAN_LIST = 500;
    /** 一份交付物 patch 的正文上限：超了只留前半，并写明被截断（不假装完整）。 */
    private static final int MAX_PATCH_CHARS = 2_000_000;
    /** 一个容器目录里最多认几个子仓库（再多就如实说「没扫全」）。 */
    public static final int REPO_CAP = 12;

    /** git 的统一入口：路径按原样输出，否则中文文件名会变成八进制转义，patch 头与界面都读不出真路径。 */
    private static List<String> git(String dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", dir, "-c", "core.quotepath=false"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    /**
     * 同上，但这一条<b>只问不改</b>：带上 {@code --no-optional-locks}，git 就不会顺手把刷新过的索引写回盘。
     *
     * <p>位置有讲究：它是 git 的<b>全局开关</b>，必须排在子命令前面。当 {@code status} 的选项写在后面，
     * git 直接 rc=129「unknown option」并回一份空正文——而空正文和「这个仓库此刻没有改动」在界面上长一个样。
     * 这一步实测（本机 10 仓库、同一份 1497 字节的输出）单仓 482 → 212 毫秒。
     */
    private static List<String> gitRo(String dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "--no-optional-locks", "-C", dir,
            "-c", "core.quotepath=false"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    // ---------- 一个工作目录里可能装着好几个仓库，两家 VCS 都要能读 ----------

    /**
     * 扫出来的一个仓库。
     *
     * @param baseline git＝短 HEAD；svn＝工作副本 BASE 的修订号（配合 {@link #svnCatBase} 取改前正文）
     * @param prefix   仓库根相对工作目录的位置，patch 里的路径靠它说明「这个文件归哪个仓库」
     * @param runDir   命令在哪个目录跑。工作目录是仓库里的子目录时＝那个子目录（只比这个子树，
     *                 不把整个仓库里别人的改动也算进这份交付物），其余情况为 null，就在仓库根跑。
     */
    public record Root(String path, Kind kind, String baseline, String prefix, String runDir) {
        public Root(String path, Kind kind, String baseline, String prefix) { this(path, kind, baseline, prefix, null); }

        /** 命令在哪儿跑：没特别指定就是仓库根。 */
        public String cmdDir() { return runDir == null || runDir.isBlank() ? path : runDir; }

        /** 跑命令的目录相对仓库根的位置（只有「工作目录在仓库里面」那种才有值，形如 sub/app）。 */
        public String sub() {
            if (runDir == null || runDir.isBlank() || runDir.equals(path)) return "";
            return relToWorkdir(path, runDir);
        }

        /** 界面上要念得出口的口径：git 跟的是那次任务时的 HEAD，svn 跟的是上次 update 下来的那份。 */
        public String label() {
            // baseline=null 说的是「这一路没问过基线」（见 scan 的 needBaseline），不是「没有已提交版本」，
            // 也不能就这么念成 "git HEAD null" 给用户看。
            if (baseline == null) return (kind == Kind.GIT ? "git" : "svn") + " 仓库（这一路没问过基线）";
            return kind == Kind.GIT ? "git HEAD " + baseline : "svn BASE r" + baseline;
        }
        /** 相对工作目录的名字；仓库就是工作目录本身时给「.」。 */
        public String display() { return prefix == null || prefix.isEmpty() ? "." : prefix; }
    }

    /**
     * 扫描结果：能用基线的仓库 + 拿来比但没能用的原因 + 这份 patch 该落在哪个目录。
     * notes 不能省——空表和「有仓库但还没第一次提交」在用户眼里都是「没有文件对比」，只有说出口才分得开。
     *
     * @param applyDir patch 里那些路径的落脚点。工作目录是仓库子目录时，diff 记的是仓库根口径的路径，
     *                 就得在仓库根落地；其余情况落在工作目录本身。
     */
    public record Scan(List<Root> roots, List<String> notes, String applyDir) {
        public Scan(List<Root> roots, List<String> notes) { this(roots, notes, null); }
        /** 落脚点：没特别给就是工作目录（调用方本来就知道它）。 */
        public String applyDirOr(String workdir) { return applyDir == null || applyDir.isBlank() ? workdir : applyDir; }
    }

    /** 工作目录里能拿来对比的仓库：目录自己是仓库就用它；在仓库里面就用上层那个仓库根；都不是就往下探。 */
    public static Scan scan(String workdir, int cap) { return scan(workdir, cap, true); }

    /** 仓库发现（scan）的视图档缓存：键＝工作区+cap+要不要基线，TTL 同状态快照（30 秒）。见 {@link #scanForView}。 */
    private record ScanSnap(long at, Scan scan) {}

    private static final Map<String, ScanSnap> SCAN_VIEW_CACHE = new ConcurrentHashMap<>();
    private static final int SCAN_VIEW_MAX = 32;   // 第五十六批 8 → 32：键含工作区路径，多工作区来回切不再互相挤掉

    /**
     * {@link #scan} 的视图档：结果缓存 30 秒，给「改动清单」「工作区体检」这些<b>展示</b>路用——
     * 这条目录走查在容器目录上实测 0.6~1.0 秒，statusMs 快照化之后它就是清单热跑的全部成本。
     * <b>交付物采集（TaskService）不许用这一档</b>：任务执行中 Agent 可能新建仓库，发现必须现问；
     * 展示路的新鲜度口径与文件树同一份——平台自己的写盘走 {@link #dropStatusCache} 清掉，fresh=1 也走同一个口。
     */
    public static Scan scanForView(String workdir, int cap, boolean needBaseline) {
        String key = workdir + "|" + cap + "|" + needBaseline;
        long now = System.currentTimeMillis();
        ScanSnap hit = SCAN_VIEW_CACHE.get(key);
        if (hit != null && now - hit.at() < STATUS_TTL_MS) return hit.scan();
        Scan s = scan(workdir, cap, needBaseline);
        if (SCAN_VIEW_CACHE.size() >= SCAN_VIEW_MAX) SCAN_VIEW_CACHE.clear();
        SCAN_VIEW_CACHE.put(key, new ScanSnap(now, s));
        return s;
    }

    /** 两参重载：与 {@link #scan(String, int)} 对齐，默认要基线。 */
    public static Scan scanForView(String workdir, int cap) {
        return scanForView(workdir, cap, true);
    }

    /**
     * 同上，但 {@code needBaseline=false} 时<b>一个仓库都不起进程取基线</b>：只认出「有哪几个仓库、
     * 各是 git 还是 svn、命令该在哪儿跑」，{@link Root#baseline()} 留 null。
     *
     * <p>null 说的是「这一路没问过基线」，<b>不是</b>「这个仓库没有基线」——拿这份结果去比版本之前
     * 必须自己再问一次，不许把 null 读成「没有已提交版本」，更不许现编一个。
     *
     * <p>为什么要这一档：「改动清单」那份视图只列文件、界面上不显示基线，原先却照样走 {@link #scan}，
     * 于是每个仓库白起一次 {@code rev-parse --short HEAD}。本机 8 核、容器目录 10 个仓库，
     * 一次进程启动实测 365～550 毫秒（终端防护每次都拦下来过一遍），这一档就省掉 1.3～1.8 秒。
     * 「还没有第一次提交」那条不再靠取基线失败来说，改由 status 自己那条 {@code ## No commits yet on …}
     * 头记录说出口（见 {@link StatusList#initial()}），一条命令两用，信息不丢。
     */
    public static Scan scan(String workdir, int cap, boolean needBaseline) {
        List<Root> roots = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        if (workdir == null || workdir.isBlank() || !Files.isDirectory(Path.of(workdir))) {
            return new Scan(roots, notes, null);
        }
        Kind self = kindOf(workdir);
        if (self != null) {
            addRepo(roots, notes, workdir, workdir, "", needBaseline);
            return new Scan(roots, notes, null);
        }
        // 工作目录自己没有 .git/.svn，不代表它没被版本管理：monorepo 的子包、svn 的子目录都是这种。
        // 这一步过去缺席，于是「在仓库的子目录里跑任务」比子目录之外的改动一无所获。
        String top = gitTopLevel(workdir);
        if (top != null) {
            addRepo(roots, notes, top, workdir, "", needBaseline);
            return new Scan(roots, notes, top);
        }
        if (svnRevision(workdir) != null) {
            // svn 在子目录里就能出 diff，路径也按这个子目录给，所以仓库就用工作目录自己
            addRepo(roots, notes, workdir, workdir, "", needBaseline);
            return new Scan(roots, notes, null);
        }
        Roots rs = repoRoots(workdir, cap);
        // 每个仓库取基线都要起一次 git，串行＝仓库数 × 一次进程启动；容器目录十几个仓库时这一步本身就
        // 是好几秒。仓库之间互不相关，按索引并行、仍按遭遇顺序收集，roots/notes 的次序与串行时一致。
        // 实测本机 10 个仓库：串行 4.0～4.6 秒 / 并行 1.3～1.8 秒，所以这一处并行是赚的（不是回退）。
        List<String> found = rs.repos();
        List<Probe> probes = java.util.stream.IntStream.range(0, found.size()).parallel()
            .mapToObj(i -> probeRepo(found.get(i), found.get(i), relToWorkdir(workdir, found.get(i)), needBaseline))
            .collect(java.util.stream.Collectors.toList());
        for (Probe pr : probes) {
            if (pr.root() != null) roots.add(pr.root());
            if (pr.note() != null) notes.add(pr.note());
        }
        if (rs.truncated()) notes.add("往下找仓库时撞到上限（只探两级、每个目录最多 400 项、最多 " + cap
            + " 个仓库），这个工作目录里可能还有仓库没算进来");
        return new Scan(roots, notes, null);
    }

    /** 一个仓库探下来能用的那一条（root），或「拿来比但用不了」的那一行原因（note）；两者只会有一个非空。 */
    private record Probe(Root root, String note) {}

    /** 认一个仓库并写进结果：能用就进 roots，读不到基线就只留一行原因，不装作可用。 */
    private static void addRepo(List<Root> roots, List<String> notes, String repo, String runDir,
                                String prefix, boolean needBaseline) {
        Probe pr = probeRepo(repo, runDir, prefix, needBaseline);
        if (pr.root() != null) roots.add(pr.root());
        if (pr.note() != null) notes.add(pr.note());
    }

    /**
     * 同上，但不碰任何共享集合——并行扫仓库时靠这条才安全（往 ArrayList 里 add 是多线程做不得的）。
     *
     * @param needBaseline 要不要现在就把已提交版本问出来。false 时一个进程都不起，baseline 留 null，
     *                     「还没有第一次提交」这类原因也不在这里说（改由 status 那条头记录说），
     *                     所以这份结果<b>只能用来列清单，不能直接拿去做版本对比</b>。
     */
    private static Probe probeRepo(String repo, String runDir, String prefix, boolean needBaseline) {
        Kind k = kindOf(runDir != null ? runDir : repo);
        if (k == null) k = kindOf(repo);
        boolean git = k == Kind.GIT;
        String run = runDir.equals(repo) ? null : runDir;
        if (!needBaseline) return new Probe(new Root(repo, git ? Kind.GIT : Kind.SVN, null, prefix, run), null);
        if (git) {
            String h = head(repo);
            if (h == null) return new Probe(null, "仓库 " + (prefix.isEmpty() ? "（工作目录所在仓库）" : prefix)
                + " 还没有第一次提交，没有可比的已提交版本");
            return new Probe(new Root(repo, Kind.GIT, h, prefix, run), null);
        }
        String rev = svnRevision(runDir);
        if (rev == null) return new Probe(null, "仓库 " + (prefix.isEmpty() ? "本目录" : prefix)
            + " 是 svn 工作副本，但读不到 BASE 修订号（svn 不在 PATH 或这个目录不能工作）");
        return new Probe(new Root(repo, Kind.SVN, rev, prefix, run), null);
    }

    /** 工作目录之上的 git 仓库根；不在任何仓库里时返回 null。 */
    private static String gitTopLevel(String dir) {
        String out = run(git(dir, "rev-parse", "--show-toplevel"), 8);
        if (out == null || out.isBlank()) return null;
        Path top;
        try { top = Path.of(out.trim()).toAbsolutePath().normalize(); } catch (Exception e) { return null; }
        Path w = Path.of(dir).toAbsolutePath().normalize();
        if (!top.startsWith(w) && !w.startsWith(top)) return null;    // 路径对不上，宁可当没有
        if (top.equals(w) || kindOf(top.toString()) != Kind.GIT) return null;
        return top.toString();
    }

    /**
     * 本轮的时间窗（毫秒，两头都含）：只有修改时间落在里面的「没进版本管理的文件」才算这一轮的改动。
     *
     * <p>为什么非要它：git 的未跟踪清单和 svn 的 {@code '?'} 行照的是「工作副本里现在有哪些文件没被管」，
     * 跟这一轮动没动过毫无关系。一个用了些年的 IDEA＋Tomcat 工作副本里本来就躺着 {@code .idea/}、
     * {@code .smarttomcat/}、上一个 AI 工具留下的 {@code .zcode/}。过去每一轮都把它们整份补成「本轮新增」，
     * 实测 {@code t-aaabab89}：一条 55 次工具调用、{@code Write}/{@code Edit} 一次都没发生的只读任务，
     * 交付物里 23 个文件全标着新增，其中一个的修改时间是 2017-09-01。
     *
     * <p>另一半代价在采纳那一步：这些「新建」段落对着盘上本来就存在的文件，{@code git apply --check}
     * 逐条报 {@code already exists}，而预检是<b>整份一次调用</b>——于是一个 IDE 旧文件就能让这条任务
     * 真正写出来的那些改动再也落不了地。
     */
    public record Window(long fromMs, long toMs) {}

    /**
     * 这个仓库这一轮相对基线的改动：git 形态、路径带上仓库前缀，好把几个仓库合成同一份 patch。
     * 读不动时把原因写进 notes 并返回空串——绝不编正文。
     */
    public static String section(Root r, List<String> notes, Window w) {
        String body = r.kind == Kind.GIT ? gitBody(r, notes, w) : svnBody(r, notes, w);
        if (body == null || body.isBlank()) return "";
        String p = prefixPaths(body, r.prefix);
        if (p == null) {
            notes.add("仓库 " + r.display() + " 的 diff 头有一行没认出形态（多半是路径里带引号），"
                + "这一份没有并进交付物，请在那个目录里自己看 diff");
            return "";
        }
        return p;
    }

    /**
     * 规则①的 git 那一半，两段拼起来才是「这个仓库这一轮改了什么」的完整答案：
     * ① 已跟踪内容跟 HEAD 比（`diff HEAD`，不管改了几次、没提交就一直比到那份为止）；
     * ② Agent 新建的未跟踪文件 {@code diff HEAD} 根本看不见，另走 {@link #untracked} + {@link #newFileDiff}
     *    从 /dev/null 造「整份都是新增」补在后面。只走 ① 的话「改了文件却没有文件对比」就是这么来的。
     * ② 那一段先按 {@link Window} 筛（这一轮真写过的才要），再受 {@link #MAX_NEW_FILES} 限——
     *    顺序反了就会被一摞没动过的 IDE 旧文件占满名额，把真新建的文件挤掉。
     * 取数范围一律收在 {@code -- .} 这个子树上，且必须走 {@link Root#cmdDir()}：
     * 工作目录是仓库里的子目录时，既不能漏掉里面的改动，也不能把仓库里别的目录的改动算进这份交付物。
     * diff 没跑成只写 notes 并返回空串（绝不编正文）；未跟踪那段撞到 {@link #MAX_PATCH_CHARS} 就停手。
     */
    private static String gitBody(Root r, List<String> notes, Window w) {
        // 在 cmdDir（可能是仓库里的子目录）跑：git 输出的是仓库根口径的路径，而 `-- .` 把范围收在这个子树里，
        // 于是既不会漏掉工作目录里的改动，也不会把仓库里别的目录的改动算进来。
        String diff = runLines(git(r.cmdDir(), "diff", "HEAD", "--src-prefix=a/", "--dst-prefix=b/", "--", "."), 20);
        if (diff == null) { notes.add("仓库 " + r.display() + " 的 git diff 没跑成（超时或 git 报错）"); return ""; }
        StringBuilder sb = new StringBuilder();
        if (!diff.isBlank()) sb.append(diff.trim()).append('\n');
        // Agent 写代码通常会新建文件，而 `git diff HEAD` 只看已跟踪内容；未跟踪文件用 --no-index 补进交付物，
        // 这样即使不碰用户的 git 索引（不做 git add）也能拿到完整改动。
        List<String> fresh = freshOnes(untracked(r.cmdDir(), MAX_SCAN_LIST),
            rel -> Path.of(r.path, fromSub(r, rel)), notes, r, w);
        for (int i = 0; i < fresh.size(); i++) {
            String one = newFileDiff(r.path, fresh.get(i), notes);
            if (one != null) sb.append(one);
            if (sb.length() > MAX_PATCH_CHARS) {
                notes.add("仓库 " + r.display() + " 这一轮新建的文件还有 " + (fresh.size() - i - 1)
                    + " 个没并进这份 patch（交付物正文撞到上限）");
                break;
            }
        }
        return sb.toString();
    }

    /** ls-files 给的是「相对跑命令目录」的路径，而 diff 头用仓库根口径，两边要对齐才不会出现两份不同名字。 */
    private static String fromSub(Root r, String rel) {
        String sub = r.sub();
        return sub.isEmpty() || rel.startsWith(sub + "/") ? rel : sub + "/" + rel;
    }

    /**
     * 规则①的 svn 那一半：比的是工作副本的 BASE（上次 update 下来那份已提交正文），不是 HEAD；
     * 拿到 svn 自己那套 diff 后由 {@link #svnToGit} 转成 git 形态——平台只留一份解析器和一条落地路径。
     * 与 git 那半的两处差别：二进制文件进不了 patch（数量会写进 notes，正文谁也没法装），
     * svn add 过与否决定新建文件在不在 diff 里，所以未版本化那些还要用 {@link #svnUnversioned} 补一遍
     * ——补哪几个同样按 {@link Window} 筛，理由与 git 那半一致。
     * 超时给的是 30 秒（git diff 那一路是 20 秒），跑不成只写 notes 返回空串，绝不编正文。
     */
    private static String svnBody(Root r, List<String> notes, Window w) {
        // 目标一定写成 "."、并把进程工作目录摆到仓库那儿：svn 拿到绝对路径参数就照抄绝对路径回 patch，
        // 那种头 `git apply` 直接报 invalid path（实测）。用 "." 才拿到「相对这个仓库」的路径口径。
        String d = runAtLines(r.cmdDir(), List.of("svn", "--non-interactive", "diff", "."), 30);
        if (d == null) { notes.add("仓库 " + r.display() + " 的 svn diff 没跑成（svn 不在 PATH 或工作副本读不动）"); return ""; }
        StringBuilder sb = new StringBuilder(svnToGit(d, r.display(), notes));
        // svn 的 diff 只包含 svn add 过的文件；新建又没 add 的文件跟 git 的未跟踪文件一回事，用同一套补法
        List<String> fresh = freshOnes(svnUnversioned(r.cmdDir(), MAX_SCAN_LIST),
            rel -> Path.of(r.path, rel), notes, r, w);
        for (int i = 0; i < fresh.size(); i++) {
            String one = newFileDiff(r.path, fresh.get(i), notes);
            if (one != null) sb.append(one);
            if (sb.length() > MAX_PATCH_CHARS) {
                notes.add("仓库 " + r.display() + " 这一轮新建的文件还有 " + (fresh.size() - i - 1)
                    + " 个没并进这份 patch（交付物正文撞到上限）");
                break;
            }
        }
        return sb.toString();
    }

    /**
     * 「这一轮新建的、没被版本管理的文件」取数结果：清单 + 被遍历护栏挡在门外的目录数。
     * 那个数必须带出来——不然 {@code .idea/}、{@code .smarttomcat/} 是"因为目录名被跳过"才消失的，
     * 界面却一个字不提，用户没法知道平台到底略过了什么。
     */
    private record Sweep(List<String> rels, int prunedDirs) {}

    /**
     * 「这张没被版本管理的清单里，哪些是这一轮写的」——时间窗是唯一判据，不看不认识谁的目录名。
     * 筛掉了东西必须说一句（不然界面只剩「没有文件对比」，没人知道这里本来有 N 个旧文件）；
     * 被遍历护栏挡掉的目录与撞到 {@link #MAX_NEW_FILES} 的溢出同样照实报数，不含糊成「没有更多」。
     *
     * @param abs 把清单里的相对路径换成能 stat 修改时间的绝对路径（git 那一路要先补仓库前缀，svn 那一路本来就带）
     * @return 这一轮写过的路径，按 {@link #MAX_NEW_FILES} 截好
     */
    private static List<String> freshOnes(Sweep s, java.util.function.Function<String, Path> abs,
                                          List<String> notes, Root r, Window w) {
        List<String> fresh = new ArrayList<>();
        int cut = 0, bad = 0;
        for (String rel : s.rels()) {
            // svn status 按控制台编码输出，文件名里带控制字符/私有区字符时会被打成 '?'（Windows 非法路径字符）：
            // 直接 Path.of 会抛 InvalidPathException 把整条已跑完的任务判成「收尾失败」，这里跳过这一条并记一句
            Path absPath;
            try { absPath = abs.apply(rel); }
            catch (java.nio.file.InvalidPathException e) { bad++; continue; }
            if (touchedIn(w, absPath)) fresh.add(rel); else cut++;
        }
        if (bad > 0) {
            notes.add("仓库 " + r.display() + " 里有 " + bad + " 个未纳管文件名含 Windows 不允许的字符（如 '?'），"
                + "没法读盘也没法进 diff，已跳过（不影响其余改动）");
        }
        if (cut > 0) {
            notes.add("仓库 " + r.display() + " 里有 " + cut + " 个没进版本管理的文件，修改时间不在本轮 "
                + stamp(w.fromMs()) + "–" + stamp(w.toMs()) + " 之内（这一轮没动过它们），没有算进这份交付物");
        }
        if (s.prunedDirs() > 0) {
            notes.add("另有 " + s.prunedDirs() + " 个没进版本管理的目录按遍历护栏跳过了（.idea/、.smarttomcat/、"
                + "target/ 这类 IDE 与编译输出目录）——它们里面就算有这一轮新建的文件也没有列出来");
        }
        if (fresh.size() > MAX_NEW_FILES) {
            notes.add("这一轮新建的文件有 " + fresh.size() + " 个，只有前 " + MAX_NEW_FILES
                + " 个展开了正文，其余 " + (fresh.size() - MAX_NEW_FILES) + " 个没写进这份 patch");
            return fresh.subList(0, MAX_NEW_FILES);
        }
        return fresh;
    }

    /** 这个文件是不是在这一轮里被写过。读不到修改时间按「写过」处理：宁可多列一份，也不悄悄丢掉真改动。 */
    private static boolean touchedIn(Window w, Path p) {
        try {
            long m = Files.getLastModifiedTime(p).toMillis();
            return m >= w.fromMs() && m <= w.toMs();
        } catch (Exception e) { return true; }
    }

    /** 时间窗写进说明文字时要能读——只给毫秒数没人看得懂。 */
    private static String stamp(long ms) {
        return java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms),
            java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"));
    }

    /** 未跟踪（git）/未版本化（svn）的新建文件：用 git --no-index 从空文件造一份「整份都是新增」的 diff。 */
    static String newFileDiff(String repo, String rel, List<String> notes) {
        try {
            Path p = Path.of(repo, rel);
            if (!Files.isRegularFile(p)) return null;
            long size = Files.size(p);
            if (UiLimits.overRead(size)) {
                notes.add("新建的 " + rel + " 有 " + size + " 字节，超过单文件上限 " + UiLimits.readMaxLabel()
                    + "（config 的 ui.file-read-max-kb），正文没有写进 patch（只在改动清单里计数）");
                return null;
            }
        } catch (Exception e) { return null; }
        // --no-index 在仓库目录之外也能用，路径按给的样子写回 patch，所以这里给它仓库内的相对路径
        String one = runLines(git(repo, "diff", "--no-index", "--src-prefix=a/", "--dst-prefix=b/",
            "--", "/dev/null", rel), 10);
        if (one == null || one.isBlank()) return null;
        return one.trim() + '\n';      // 每段必须以换行收尾，否则 git apply 报 corrupt patch
    }

    /**
     * 未跟踪文件清单（git ls-files --others，已排除 .gitignore 命中的内容），最多取 cap 行。
     * cap 给得比 {@link #MAX_NEW_FILES} 大：先按时间窗筛完再截，才不会被没动过的旧文件占满名额。
     */
    static Sweep untracked(String dir, int cap) {
        String out = runLines(git(dir, "ls-files", "--others", "--exclude-standard", "--", "."), 10);
        // git 这一路没有目录闸：.gitignore 已经把该挡的挡掉了，再按名字猜只会多挡掉真改动
        return new Sweep(toRelList(out, cap), 0);
    }

    /**
     * svn status 里 '?' 的那些路径（最多摊平到 cap 个文件），口径同 {@link #untracked}。
     * 未版本化的目录 svn 只列目录自己（不递归），所以要把目录里面的文件自己走一遍，
     * 否则「Agent 新建了一个目录」这种情况在交付物里一个字都看不到。
     */
    static Sweep svnUnversioned(String root, int cap) {
        String out = runAtLines(root, List.of("svn", "--non-interactive", "status", "."), 15);
        List<String> files = new ArrayList<>();
        if (out == null) return new Sweep(files, 0);
        Path base = Path.of(root).toAbsolutePath().normalize();
        int pruned = 0;
        for (String line : out.split("\r?\n")) {
            SvnEntry e = svnEntry(line);
            if (e == null || !"?".equals(e.code())) continue;
            String relArg = e.path();
            // svn 在这里给的是「相对 . 」的路径，分隔符还是反斜杠：先拼回绝对路径再算相对仓库根
            Path p;
            try { p = base.resolve(relArg.replace('\\', '/')).normalize(); }
            catch (java.nio.file.InvalidPathException badPath) { continue; }   // 含 '?' 等 Windows 非法字符的坏名字：跳过，别把整轮收尾炸掉
            if (!p.startsWith(base)) continue;         // svn 报的路径要在本仓库内，越界的不要
            if (pruned(p)) { pruned++; continue; }     // 顶层那个目录名也要过同一道闸，见 pruned()
            pruned += collectUnversioned(base, p, files, cap);
            if (files.size() >= cap) break;
        }
        return new Sweep(files, pruned);
    }

    /**
     * 这道目录闸只管「要不要走进去」，是遍历规模的护栏，不是「这条改动要不要算」的判据（那归 {@link Window}）。
     *
     * <p>补这一手是因为旧代码只在递归里查名字：svn 把 {@code .idea}、{@code .smarttomcat} 这样的
     * <b>顶层</b>未版本化目录直接递进 {@link #collectUnversioned} 当遍历起点，起点自己的名字没人看，
     * 于是黑名单对最该挡住的那一层失效（实测 {@code .idea/dbnavigator.xml} 这种嵌套文件全量进了交付物）。
     * 只挡目录、不挡文件：{@code .gitignore} 这类以点开头的新建文件仍然是真改动。
     */
    private static boolean pruned(Path p) {
        if (!Files.isDirectory(p)) return false;
        String nm = p.getFileName().toString();
        return nm.startsWith(".") || SKIP_DIRS.contains(nm);
    }

    /**
     * 把一个「未版本化的路径」摊平成文件清单：svn 对未版本化的目录只列目录自己、不往下递归，
     * 不摊的话「Agent 新建了一整个目录」这种情况在交付物里一个字都看不到。
     * 目录本身不进清单（patch 装不了目录），只收普通文件；一路沿用那道目录闸 {@link #pruned}
     * （顶层那一路在 {@link #svnUnversioned} 里过同一个判断），条数撞到 cap 就地收手，不做无界遍历。
     * rel 一律 '/' 分隔，跟 svn status 其它行同一个口径才拼得出同一份 patch。
     *
     * @return 这一路被目录闸挡掉的目录数（要能报出口，不能静默少列）
     */
    private static int collectUnversioned(Path base, Path p, List<String> files, int cap) {
        String rel = base.relativize(p).toString().replace('\\', '/');
        if (Files.isDirectory(p)) {
            List<Path> kids = new ArrayList<>();
            try (java.util.stream.Stream<Path> s = Files.list(p)) { s.forEach(kids::add); }
            catch (Exception e) { return 0; }
            int pruned = 0;
            for (Path k : kids) {
                if (files.size() >= cap) return pruned;
                if (pruned(k)) { pruned++; continue; }
                pruned += collectUnversioned(base, k, files, cap);
            }
            return pruned;
        }
        if (!rel.isEmpty() && !files.contains(rel)) files.add(rel);
        return 0;
    }

    /**
     * svn diff 的输出转成 git 形态。svn 的文件头是 `Index: <路径>` 加一行 `===`，改前改后写成
     * `--- 路径\t(revision 1)` / `+++ 路径\t(working copy|nonexistent)`；界面与 git apply 只认 git 那一套，
     * 所以在这里一次性补齐 `diff --git`、把 nonexistent 换成 /dev/null、补 new/deleted file mode。
     *
     * <p>属性改动块（`Property changes on:` 起）整段丢掉：git apply 认不了 svn 属性，
     * 混进去只会让整份 patch 预检失败。二进制文件同样不进 patch（正文装不下），但要留一句明话。
     */
    private static String svnToGit(String svnDiff, String repoName, List<String> notes) {
        StringBuilder out = new StringBuilder();
        StringBuilder hunks = new StringBuilder();
        String path = null;
        String[] oldTag = null, newTag = null;
        boolean skipProps = false, binary = false;
        int binaries = 0;
        for (String line : svnDiff.split("\r?\n", -1)) {
            if (line.startsWith("Index: ")) {
                binaries += flushSvn(out, path, oldTag, newTag, hunks, binary) ? 1 : 0;
                path = line.substring("Index: ".length()).trim();
                oldTag = null; newTag = null; binary = false; skipProps = false;
                continue;
            }
            if (line.startsWith("Property changes on:")) { skipProps = true; continue; }
            if (skipProps) continue;
            if (line.startsWith("Cannot display: file marked as a binary type")) { binary = true; continue; }
            if (line.startsWith("svn:mime-type =")) continue;
            if (line.startsWith("===================================================================")) continue;
            if (line.startsWith("--- ")) { oldTag = svnTag(line.substring(4)); continue; }
            if (line.startsWith("+++ ")) { newTag = svnTag(line.substring(4)); continue; }
            if (path == null) continue;                 // 头部之外的杂行不进 patch
            if (!binary) hunks.append(line).append('\n');
        }
        binaries += flushSvn(out, path, oldTag, newTag, hunks, binary) ? 1 : 0;
        if (binaries > 0) notes.add("仓库 " + repoName + " 有 " + binaries
            + " 个文件是二进制改动，patch 装不下正文，请在该仓库里自己看（svn status 里有它们）");
        return out.toString();
    }

    /** `--- exist.txt\t(revision 1)` → {路径, 标记}；标记用来判断改前/改后哪一侧不存在。 */
    private static String[] svnTag(String rest) {
        String[] two = new String[] { rest.trim(), "" };
        int tab = rest.indexOf('\t');
        if (tab >= 0) {
            two[0] = rest.substring(0, tab).trim();
            two[1] = rest.substring(tab + 1).trim();
        }
        return two;
    }

    /**
     * 收尾一个 svn 文件段：写成 git 那几行头 + 原样保留的 hunk。
     *
     * @return true＝这一件是二进制（整段不进 patch），调用方拿去计数
     */
    private static boolean flushSvn(StringBuilder out, String path, String[] oldTag, String[] newTag,
                                    StringBuilder hunks, boolean binary) {
        if (path == null) return false;
        if (binary) return true;
        if (hunks.length() == 0) return false;           // 只有属性改动、正文没动的文件不进 patch
        boolean oldMissing = oldTag == null || oldTag[1].contains("nonexistent");
        boolean newMissing = newTag != null && newTag[1].contains("nonexistent");
        out.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
        if (oldMissing) out.append("new file mode 100644\n");
        if (newMissing) out.append("deleted file mode 100644\n");
        out.append("--- ").append(oldMissing ? "/dev/null" : "a/" + path).append('\n');
        out.append("+++ ").append(newMissing ? "/dev/null" : "b/" + path).append('\n');
        out.append(hunks);
        hunks.setLength(0);
        return false;
    }

    /**
     * 临时仓库里造 diff 要按字节原样比：本机 git 全局 core.autocrlf=true，
     * 否则留底那份 LF 正文一进版本库就被换成 CRLF，凭空造出满屏「整篇都改了」。
     */
    private static List<String> gitRaw(String dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", dir,
            "-c", "core.quotepath=false", "-c", "core.autocrlf=false", "-c", "core.safecrlf=false"));
        cmd.addAll(List.of(args));
        return cmd;
    }

    /** 一次性临时 git 仓库（只建在平台自己的目录里，绝不碰用户仓库）；建不成返回 false。 */
    public static boolean ensureSnapRepo(Path dir) {
        try {
            Files.createDirectories(dir);
            if (Files.isDirectory(dir.resolve(".git"))) return true;
            if (!runProc(List.of("git", "init", "-q", dir.toString()), 20).ok()) return false;
            runProc(gitRaw(dir.toString(), "config", "user.name", "agenthub"), 10);
            runProc(gitRaw(dir.toString(), "config", "user.email", "agenthub@local"), 10);
            return true;
        } catch (Exception e) { return false; }
    }

    /**
     * 把「改前正文 → 改后正文」造成一段能 git apply 的 diff（after=null 表示这份文件被删了）。
     *
     * <p>为什么不直接 {@code git diff --no-index <改前文件> <改后文件>}：那样头里写的是改前那份
     * 临时文件的名字，git apply 会照着去找那个文件（实测报 {@code _before.tmp: No such file or directory}），
     * 交付物就落不了地。走临时仓库的 HEAD，头里的路径才是工作目录里那个真路径。
     *
     * @return diff 正文；两份正文其实一模一样时返回空串；临时仓库没跑成时返回 null（调用方要说明）
     */
    public static String syntheticDiff(Path tmpRepo, String rel, String before, String after) {
        if (!ensureSnapRepo(tmpRepo)) return null;
        Path inTmp;
        try {
            inTmp = com.agenthub.core.PathKey.inside(tmpRepo.toString(), rel);
            Files.createDirectories(inTmp.getParent());
            Files.writeString(inTmp, before == null ? "" : before, StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
        runProc(gitRaw(tmpRepo.toString(), "add", "-A"), 20);
        runProc(gitRaw(tmpRepo.toString(), "commit", "-qm", "snap"), 20);
        // 内容跟上一轮一样时提交是空的，但 HEAD 里这份正文本来就是它，diff 照样对
        try {
            if (after == null) Files.delete(inTmp);
            else Files.writeString(inTmp, after, StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
        String d = run(gitRaw(tmpRepo.toString(), "diff", "HEAD", "--src-prefix=a/",
            "--dst-prefix=b/", "--", rel), 20);
        runProc(gitRaw(tmpRepo.toString(), "add", "-A"), 20);
        runProc(gitRaw(tmpRepo.toString(), "commit", "-qm", "clean"), 20);   // 清场：下一份文件另起一轮
        if (d == null) return null;
        String t = d.trim();
        return t.isEmpty() ? "" : t + "\n";
    }

    /**
     * 把一段 git 形态 diff 里的路径统一加上「仓库相对工作目录」这一层。
     * 认不出的 diff 头返回 null：宁可整份不并进交付物并说明原因，也不造个假路径——
     * 它既会被当成改前正文的取数路径，也会被一键采纳当成落地目标。
     */
    static String prefixPaths(String diff, String pfx) {
        if (pfx == null || pfx.isEmpty()) return diff;
        String p = pfx + "/";
        StringBuilder out = new StringBuilder();
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                String spec = line.substring("diff --git ".length()).trim();
                int sp = spec.indexOf(" b/");
                if (sp <= 0 || spec.startsWith("\"")) return null;
                String oldSide = spec.substring(0, sp);
                if (oldSide.startsWith("a/")) oldSide = oldSide.substring(2);
                out.append("diff --git a/").append(p).append(oldSide)
                   .append(" b/").append(p).append(spec.substring(sp + 3));
            } else if (line.startsWith("--- a/")) {
                out.append("--- a/").append(p).append(line.substring("--- a/".length()));
            } else if (line.startsWith("+++ b/")) {
                out.append("+++ b/").append(p).append(line.substring("+++ b/".length()));
            } else if (line.startsWith("rename from ") || line.startsWith("rename to ")) {
                String pre = line.startsWith("rename from ") ? "rename from " : "rename to ";
                out.append(pre).append(p).append(line.substring(pre.length()).trim());
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        return out.toString();
    }

    /**
     * 各仓库的变更文件清单，路径带仓库前缀，状态码原样留着（用户要看 M/A/?? 到底是什么）。
     * 容器目录不能只看工作目录自己——那正是过去「有改动却报没有」的根源。
     */
    public static List<String> changedFiles(List<Root> roots) {
        List<String> files = new ArrayList<>();
        for (Root r : roots) {
            String pfx = r.prefix == null || r.prefix.isEmpty() ? "" : r.prefix + "/";
            for (String s : statusOf(r)) {
                files.add(pfx.isEmpty() ? s : withRepo(s, pfx));
                if (files.size() >= 500) return files;
            }
        }
        return files;
    }

    /**
     * 一行变更清单前面是状态码、后面才是路径（「M a.txt」「?? tmp/x.txt」）。
     * 加仓库前缀必须加在路径上：写成「repoA/M a.txt」既不像任何一个工具的输出，也看不出这是哪个文件的什么状态。
     */
    private static String withRepo(String entry, String pfx) {
        int sp = entry.indexOf(' ');
        if (sp < 0) return pfx + entry;
        String code = entry.substring(0, sp), path = entry.substring(sp + 1);
        return path.isEmpty() ? pfx + code : code + " " + pfx + path;
    }

    /** 一条 svn status 条目：前 8 列状态码（已去空白）+ 第 9 列起的路径（原样，分隔符未换）。 */
    private record SvnEntry(String code, String path) { }

    /** svn status 条目行前八列允许出现的字符（状态码字母/符号与空白）。 */
    private static final String SVN_STATUS_CHARS = "ACDIMRX?!~BCGKOTELNE";

    /**
     * svn status 的一行拆成「状态码 + 路径」。不是条目就回 null。
     *
     * <p>为什么要专门认一遍：svn status 除了条目行，还会打<b>附注行</b>——
     * 一次未提交的 {@code svn mv} 会多出「{@code         > moved to 新路径}」和
     * 「{@code         > moved from 旧路径}」，树冲突也有「{@code       >   local edit, incoming delete upon update}」。
     * 这些行没有状态码，第一个非空白字符是 {@code '>'}。以前按「第 9 列起就是路径」硬切，
     * 把附注文本当路径去 {@code Path.resolve}，{@code >} 是 Windows 非法字符，当场抛
     * {@link java.nio.file.InvalidPathException} 冒出 {@code /api/fs/stat} → 整个工作区体检 500
     * （实测 E:\workspace\workAppPa 一次 svn move 就让「添加工作区」报 Internal Server Error）。
     * 冲突附注的 {@code '>'} 落在第 7 列、移动附注落在第 9 列，所以按「第一个非空白字符」认，
     * 不按固定列号认。Windows 文件名不允许 {@code '>'}，不会误吞真实路径。
     *
     * <p>第二类附注（第八十一批补）：svn 1.9+ 在工作副本有冲突时，status 输出<b>末尾</b>会打
     * 「{@code Summary of conflicts:}」「{@code   Tree conflicts: 1}」这样的汇总——它们不以 {@code >}
     * 开头，前八列又混着普通字母（"Summary " 正好占八列，按列硬切就把 {@code of conflicts:}
     * 当成了路径），Windows 下中间的 {@code :} 非法，{@code Path.resolve} 当场炸——
     * 2026-12-03 会话 s-4e7cd082 三条任务「跑完正文却在收尾失败」就是这个根源（副本里挂着
     * 一个树冲突，每条任务收集变更清单都必踩）。所以前八列再验一遍：必须是状态码字符或空白，
     * 不像就整行当附注丢弃——附注本来就是给人看的，不进变更清单。
     */
    private static SvnEntry svnEntry(String line) {
        if (line == null || line.length() < 9) return null;
        String lead = line.stripLeading();
        if (lead.isEmpty() || lead.charAt(0) == '>') return null;
        for (int i = 0; i < 8; i++) {
            char c = line.charAt(i);
            if (c != ' ' && SVN_STATUS_CHARS.indexOf(c) < 0) return null;
        }
        String path = line.substring(8).trim();
        if (path.isEmpty()) return null;
        return new SvnEntry(line.substring(0, 8).trim(), path);
    }

    /** 一个仓库自己的变更清单。 */
    public static List<String> statusOf(Root r) {
        if (r.kind == Kind.GIT) {
            String out = runLines(git(r.cmdDir(), "status", "--porcelain", "--", "."), 10);
            return toStatusList(out);
        }
        String out = runAtLines(r.cmdDir(), List.of("svn", "--non-interactive", "status", "."), 15);
        List<String> files = new ArrayList<>();
        if (out == null) return files;
        Path base = Path.of(r.cmdDir()).toAbsolutePath().normalize();
        for (String line : out.split("\r?\n")) {
            SvnEntry e = svnEntry(line);
            if (e == null) continue;
            // 同上：svn 给的是相对 "." 的路径（还是反斜杠），要和 svn diff 的口径一致才拼得出同一份 patch
            String rel;
            try {
                rel = base.relativize(base.resolve(e.path().replace('\\', '/')).normalize())
                    .toString().replace('\\', '/');
            } catch (java.nio.file.InvalidPathException badPath) { continue; }
            if (rel.isBlank() || rel.startsWith("..")) continue;
            String code = e.code().isEmpty() ? "?" : e.code();
            files.add(code + " " + rel);
            if (files.size() >= 500) break;
        }
        return files;
    }

    /**
     * `git status --porcelain` 的输出转成变更清单：每行「状态码 + 路径」整体原样留着
     * （M/A/D/?? 与重命名行的「旧 -> 新」都不拆不改），用户要看的就是这些码到底是什么。
     * 只做两件事：去掉行首行尾空白、反斜杠换成 '/'。
     * out=null（命令超时或 git 报错）也回空表——这里分不出「没改动」和「没跑成」；
     * 500 条封顶，到量就截且不留痕，与 {@link #changedFiles} 的总额上限是同一个数。
     */
    private static List<String> toStatusList(String out) {
        List<String> files = new ArrayList<>();
        if (out == null) return files;
        for (String line : out.split("\r?\n")) {
            String s = line.trim().replace('\\', '/');
            if (s.isEmpty()) continue;
            files.add(s);
            if (files.size() >= 500) break;
        }
        return files;
    }

    // ---------- 工作区「文件」模块：列状态 / 单文件对比 / 只提交勾选的文件 ----------

    /**
     * 这个文件/目录归哪个仓库管：从它自己往上找最近的 .git / .svn，最多走 32 层。
     * 返回 null ＝它不在任何仓库里；「仓库在、但状态读不到」是另一件事，由 {@link StatusList#note()} 说明。
     * 与 {@link #ownerRepo} 的区别只在于这里没有「工作目录」这个上界——文件树可以浏览到任意目录。
     */
    public static String repoOf(String abs) {
        if (abs == null || abs.isBlank()) return null;
        Path p;
        try { p = Path.of(abs).toAbsolutePath().normalize(); } catch (Exception e) { return null; }
        if (!Files.isDirectory(p)) p = p.getParent();
        int hops = 0;
        while (p != null && hops++ < 32) {
            if (kindOf(p.toString()) != null) return p.toString();
            p = p.getParent();
        }
        return null;
    }

    /**
     * 展开一个目录时要标的版本状态：键是「相对这个目录」的路径（'/' 分隔），
     * 值是归一化状态（modified / added / untracked / deleted / conflict / renamed）。
     *
     * <p>repo=null 表示这个目录不在任何仓库里，<b>不是</b>「没有改动」——调用方不许把空表读成前者。
     * repo 非空而 byRel 为空、note 也非空时，说明命令没跑成（超时、git/svn 报错），同样不是「没有改动」。
     *
     * @param branch git 当前分支名（分离头指针给 {@code HEAD}）；svn 没有分支概念，恒为 null
     * @param initial git 那条 {@code ## } 头记录写的是 {@code No commits yet on …}，也就是这个仓库
     *                一次提交都还没有。svn 恒为 false。用它来说「还没有第一次提交」，就不必再为这条
     *                单独起一次 {@code rev-parse}（改动清单每个仓库只起一条命令的口径靠这个才立得住）
     * @param ahead   相对上游领先几个提交，直接读 {@code ##} 头里的 {@code [ahead N]}；<b>没配上游、
     *                上游已 gone、或读不到时是 null</b>——null 是「没上报」，不是「领先 0 个」。
     *                界面靠它说「已提交、还没推送」，不必为每个仓库再起一次 {@code rev-list}
     * @param behind  同上，{@code [behind N]}；读不到同样是 null
     */
    public record StatusList(String repo, Kind kind, Map<String, String> byRel, String note, String branch,
                             boolean initial, Set<String> phantom, Integer ahead, Integer behind) {
        /** 没有「从未提交过又已删掉」这一档可报时（命令没问成、或退回文本态的 svn）就是空集。
         *  第五十六批起 svn 那条路也报幽灵了：{@code svn status --xml} 的 {@code revision="-1"}，
         *  见 {@link #svnSnap}。 */
        StatusList(String repo, Kind kind, Map<String, String> byRel, String note, String branch, boolean initial) {
            this(repo, kind, byRel, note, branch, initial, java.util.Set.of(), null, null);
        }
        StatusList(String repo, Kind kind, Map<String, String> byRel, String note, String branch, boolean initial,
                   Set<String> phantom) {
            this(repo, kind, byRel, note, branch, initial, phantom, null, null);
        }
        static StatusList noRepo() { return new StatusList(null, null, Map.of(), null, null, false); }
    }

    /**
     * 列一个目录时顺手要一次状态。git 在仓库根跑 {@code status --porcelain -z -b}，路径是仓库根口径的；
     * svn 也改在副本根跑一次 {@code status .}（见 {@link #svnSnap}），同样折算成「相对传入目录」。
     *
     * <p>为什么用 {@code -z}：带空格/中文的路径在普通 porcelain 输出里会被加引号，路径就对不上；
     * -z 用 NUL 分隔、原样给路径。500 条封顶（与变更清单同一个数），到量要能说出来。
     *
     * <p>为什么带上 {@code -b}：它把分支名放在第一条记录里，于是「问分支」不再单独起一次 git。
     * 一次改动清单要为十几个仓库各问一遍，多一条命令就多十几乘以 0.2 秒的进程启动——这是它原先要点下去
     * 九秒多才出结果的主因（本机 D:\git\cms-zhaoshang 实测：一次 git 进程启动 365～550 毫秒，
     * 10 个仓库串行 4.4～5.9 秒、并行 1.8～2.3 秒）。换成一条 {@code -z -b} 之后一个仓库只起一次。
     *
     * <p>为什么带 {@code --no-optional-locks}：这一条只是<b>看</b>。默认 git status 会顺手刷新索引并写回盘，
     * 于是每点一次「改动清单」都动一次用户的仓库；带上它就不写，问回来的正文一字不差（同一仓库同为 1497 字节）。
     * 本机实测单仓 482 → 212 毫秒。它是 git 的全局开关，只能放在子命令<b>前面</b>（见 {@link #gitRo}）；
     * 放后面会被当成 status 的非法选项，git 回 rc=129 加一份空正文——那种空正文会被读成「没有改动」，
     * 所以这几处一律改看退出码（{@link #runRc}），问不成就说问不成。
     */
    public static StatusList statusUnder(String dir) {
        if (dir == null || dir.isBlank()) return StatusList.noRepo();
        Path base;
        try { base = Path.of(dir).toAbsolutePath().normalize(); } catch (Exception e) { return StatusList.noRepo(); }
        if (!Files.isDirectory(base)) return StatusList.noRepo();
        String repo = repoOf(base.toString());
        if (repo == null) return StatusList.noRepo();
        Kind k = kindOf(repo);
        Map<String, String> byRel = new LinkedHashMap<>();
        boolean cut = false;
        String branch = null;
        boolean initial = false;
        Integer ahead = null, behind = null;
        if (k == Kind.GIT) {
            Path root = Path.of(repo).toAbsolutePath().normalize();
            String rel;
            try { rel = root.relativize(base).toString().replace('\\', '/'); }
            catch (Exception e) { rel = ""; }
            // -uall：未跟踪目录要摊成一个个文件，否则展开一个未跟踪目录时只会回「?? 目录/」，
            // 里面的文件一个都标不上；.gitignore 命中的内容仍然不会进来。
            CmdResult cr = runRc(null, gitRo(repo, "status", "--porcelain", "-z",
                "--untracked-files=all", "-b", "--", rel.isEmpty() ? "." : rel), 15);
            if (!cr.ok()) {
                String why = cr.err() == null || cr.err().isBlank()
                    ? "git 没给原因" : cr.err().trim().split("\r?\n")[0];
                if (why.length() > 160) why = why.substring(0, 160) + "…";
                return new StatusList(repo, k, byRel,
                    "读不到 " + repo + " 的 git 状态（命令退出码 " + cr.exit() + "：" + why
                    + "），这一层先不标状态色——这不等于「这个仓库没有改动」", null, false);
            }
            GitPorcelain gp = parsePorcelain(cr.out(), 500);
            branch = gp.branch();
            initial = gp.initial();
            ahead = gp.ahead();
            behind = gp.behind();
            for (Map.Entry<String, String> en : gp.byRepoRel().entrySet()) {
                String r = stripDirPrefix(rel, en.getKey());
                if (r == null || r.isBlank()) continue;
                byRel.put(r, en.getValue());
                if (byRel.size() >= 500) { cut = true; break; }
            }
        } else if (k == Kind.SVN) {
            // 整副本快照 + 内存按前缀筛（见 svnSnap）：目录树逐级展开时不再一层起一次递归 svn。
            Path root = Path.of(repo).toAbsolutePath().normalize();
            String rel;
            try { rel = root.relativize(base).toString().replace('\\', '/'); }
            catch (Exception e) { rel = ""; }
            SvnSnap snap = svnSnap(repo);
            if (snap.error() != null) return new StatusList(repo, k, byRel, snap.error(), null, false);
            Set<String> svnPh = new HashSet<>();
            for (Map.Entry<String, String> en : snap.byRepoRel().entrySet()) {
                String r = stripDirPrefix(rel, en.getKey());
                if (r == null) continue;
                if (r.isEmpty()) {
                    // 这一条说的就是这一层自己（整层还没纳入 svn）：与原先 svn status . 回的「? .」对齐
                    if ("untracked".equals(en.getValue())) byRel.put(".", "untracked");
                    continue;
                }
                byRel.put(r, en.getValue());
                if (snap.phantom().contains(en.getKey())) svnPh.add(r);
                if (byRel.size() >= 500) { cut = true; break; }
            }
            // 未版本化的目录套着未版本化的目录时，svn 对里层连「? .」都不回，只报 W155010。
            // 快照里认得出「路径本身或它的某一层祖先被标了 ?」，就不再逐级起 svn 去问；
            // 认不出（快照到上限截断等）才退回原来那一路逐级问。
            if (byRel.isEmpty()) {
                if (svnUntrackedIn(snap, rel)) byRel.put(".", "untracked");
                else if (snap.cut() && svnUntrackedAncestor(root, base)) byRel.put(".", "untracked");
            }
            return new StatusList(repo, k, byRel,
                cut ? "这一层下面的改动超过 500 个，只标了前 500 个"
                    : snap.cut() ? "整个工作副本的改动超过 " + STATUS_SNAP_CAP + " 个（读到上限就停了），这一层可能少标了一部分"
                    : null, null, false, svnPh);
        }
        return new StatusList(repo, k, byRel,
            cut ? "这一层下面的改动超过 500 个，只标了前 500 个" : null, branch, initial,
            java.util.Set.of(), ahead, behind);
    }

    /** {@code git status --porcelain -z} 解析出来的东西：仓库根口径的改动表 + 头记录里的分支／初始仓库标记／领先落后。 */
    private record GitPorcelain(Map<String, String> byRepoRel, boolean cut, String branch, boolean initial,
                                Set<String> phantom, Integer ahead, Integer behind) {
        static final GitPorcelain EMPTY = new GitPorcelain(Map.of(), false, null, false, java.util.Set.of(),
            null, null);
    }

    /**
     * 一份 porcelain -z 正文 → 仓库根口径的改动表。{@code ## } 那条头记录里除了分支，还夹着
     * 「No commits yet on …」，于是「一次提交都还没有」也不用另外起一次 rev-parse 去问。
     * cap 是这张表的条数上限：到量就停并标记 cut（调用方要能说出来「只读了前 N 个」）。
     */
    private static GitPorcelain parsePorcelain(String out, int cap) {
        if (out == null) return GitPorcelain.EMPTY;
        Map<String, String> byRel = new LinkedHashMap<>();
        boolean cut = false;
        String branch = null;
        boolean initial = false;
        Set<String> phantom = new HashSet<>();
        String[] parts = out.split("\u0000", -1);
        int from = 0;
        Integer ahead = null, behind = null;
        if (parts.length > 0 && parts[0].startsWith("## ")) {
            from = 1;
            branch = parseBranch(parts[0]);
            initial = parts[0].contains("No commits yet on ");
            // 头记录形如 `## main...origin/main [ahead 1, behind 2]`；没配上游时没有方括号，
            // 上游 gone 时是 `[gone]`——这两种都不填数，留给界面念「未上报」，不许冒充 0。
            java.util.regex.Matcher zone = java.util.regex.Pattern.compile("\\[([^\\]]+)\\]").matcher(parts[0]);
            if (zone.find()) {
                ahead = countIn(zone.group(1), "ahead");
                behind = countIn(zone.group(1), "behind");
            }
        }
        for (int i = from; i < parts.length; i++) {
            String t = parts[i];
            if (t.length() < 4) continue;
            String code = t.substring(0, 2);
            String p = t.substring(3).replace('\\', '/');
            // -z 里重命名/复制会在这条后面再跟一条原路径，那不是另一处改动
            if (code.indexOf('R') >= 0 || code.indexOf('C') >= 0) i++;
            if (p.isBlank()) continue;
            if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
            byRel.put(p, normGit(code));
            // 「索引里记过一次新增、盘上文件随后没了」（git 的 AD）：这条一次都没进过 HEAD，
            // 清单上没有任何可做的动作（提交交不了它、删除又早发生了），单独认出来好让界面不列它。
            if ("AD".equals(code)) phantom.add(p);
            if (byRel.size() >= cap) { cut = true; break; }
        }
        return new GitPorcelain(byRel, cut, branch, initial, phantom, ahead, behind);
    }

    /** 从 {@code [ahead 1, behind 2]} 里取一个数；没出现就 null（不把「没写」读成 0）。 */
    private static Integer countIn(String s, String word) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b" + word + " (\\d+)").matcher(s);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    // ---------- 目录树展开用的状态快照 ----------

    /**
     * 一个仓库的整仓状态快照。目录树是逐级展开的，原先每展开一层就在那一层跑一次
     * {@code git status -- <那一层>}；同一个仓库的兄弟目录挨着点开时，这就是把同一条命令
     * 重跑一遍（本机实测一次 git 进程启动 0.2～0.6 秒，每层还要再加一次 {@code rev-parse} 判断仓库）。
     * 改成「整个仓库问一次，短时留着，各层在内存里按前缀筛」：展开第一层付一次进程启动，
     * 之后同仓库的兄弟层只花一次过滤。
     */
    private record RepoSnap(long at, GitPorcelain data, String error) {}

    private static final Map<String, RepoSnap> STATUS_CACHE = new ConcurrentHashMap<>();
    /** 按仓库各一把的快照锁（第五十五批）：同仓库的并发展开仍只起一条命令，跨仓库互不排队——
     *  改动清单那份视图是「仓库之间并行」的，原先这把全局锁会把 10 个仓库的冷跑串成一条队
     *  （实测冷跑从 1.5 秒级退回 7 秒级，正是「清单半天不出来」）。 */
    private static final Map<String, Object> STATUS_KEY_LOCKS = new ConcurrentHashMap<>();
    /**
     * 快照多旧就不再直接用。
     *
     * <p>为什么是 30 秒不是 4 秒：这台机器上量过（第五十一批，两个真实 svn 工作副本，都在这套代码上线后各复跑多遍）。
     * 冷的一趟＝重新问 {@code svn status .}：这条命令单独跑 1.12～1.70 秒，走 HTTP 0.67～3.9 秒
     * （同一份代码连测四遍，两个副本各自的数：3.94/3.55、3.39/2.45、0.80/0.67、3.58/1.53——差在系统文件
     * 缓存凉热与磁盘位置，快照该省的钱照样省；最冷那一趟之后紧接着同一层只要 0.021～0.030 秒）；
     * 快照还热的那一趟 HTTP 只要 0.019～0.11 秒。而 TTL 一过，<b>下一次点开任何一个文件夹都要重新付这笔钱</b>。
     * 人翻目录的节奏是十几二十秒一层，4 秒等于每一层都冷——正是用户说的「加载太慢」。
     * 30 秒够把连续几层的展开都走热（界面实测：切工作区画根层 54～161 毫秒，连点三层 9～138 毫秒；
     * 两份留档的探针输出逐条比对，12 个带状态标注的步骤全等——根层 3 条与 5 条、子层 6/6/1 条，
     * 快不是靠少标东西换来的）。
     *
     * <p>代价说清楚：这 30 秒里你在 IDE 里改的文件，树上的颜色还是改前的。三条兜底：
     * ①平台自己写的盘（保存、加入 VCS、提交、拉取、切分支）当场作废，不等 TTL：一步动整棵树的走
     * {@link #dropStatusCache()}，只动一个文件的走 {@link #dropStatusCacheFor(Path)}（都挂在
     * {@code FsBrowser.afterDiskWrite} 这一个口子上）；
     * ②文件抽屉那枚「刷新」带 {@code fresh=1} 强制重问（见 {@code ApiController.freshDrop}）；
     * ③每一轮交付物的改动对比走 {@code statusOf}，从来不吃这份快照，不受这里影响。
     *
     * <p>第五十六批 30 秒 → 120 秒：实测这台机器上冷跑的成本涨了一个量级——单仓库一条 status
     * 第一遍 2~7.7 秒（进程每次过终端防护、{@code -uall} 全量枚举未跟踪文件、磁盘缓存凉），一个 10 仓库
     * 的容器目录整趟冷跑 17.5 秒；30 秒的 TTL 在它面前形同虚设（一趟冷跑自己就把前面仓库的快照拖过期，
     * 复测第二遍还是 2.9 秒）。120 秒之内「切工作区 → 看树 → 点清单」全程是热的；新鲜度的三条兜底不变，
     * 且<b>提交那条路的 {@code vcs/plan} 永远现问状态</b>（不进这份缓存），看着旧颜色勾上去提交也不会提错东西。
     */
    private static final long STATUS_TTL_MS = 120_000;
    /** 第五十六批 16 → 64：快照缓存原本只有目录树在用（几个仓库就够），第五十四批起「改动清单」也往这张表
     *  塞（一个容器目录就是 10 条）——16 个槽装不下两个工作区，满了就整表清空，把树刚焐热的快照连带洗掉，
     *  表现成「目录树也比以前慢了」。64 个槽 ≈ 六个容器目录的工作区来回切都不清台。 */
    private static final int STATUS_CACHE_MAX = 64;
    /** 整仓快照的内部分条上限：比界面一层的 500 大，别让未跟踪文件多的仓库把某个子目录的改动挤掉。 */
    private static final int STATUS_SNAP_CAP = 5000;

    /**
     * 平台自己写完盘（保存、加入 VCS、提交、拉取、切分支）之后调一次：下一次展开重新问 git。
     * 不靠 TTL 兜——那几秒里颜色对不上用户刚做的动作，正是最难解释的一种「看着像坏了」。
     */
    public static void dropStatusCache() {
        STATUS_CACHE.clear();
        SVN_CACHE.clear();
        SVN_KIDS_CACHE.clear();
        DIFF_CACHE.clear();
        SCAN_VIEW_CACHE.clear();
        BRANCH_CACHE.clear();   // 分支清单里的脏文件计数跟着状态走；写盘后一并作废（远端名单不在内，60 秒自过期）
    }

    /**
     * 只作废「这一个文件所属仓库」的那一份状态快照，外加它自己留下的对比条目与罩得住它的走查条目。
     *
     * <p>为什么要有这一条：{@link #dropStatusCache()} 是整表清，一次动作（提交、拉取、切分支、加入 VCS）
     * 清一次是对的——那几步确实可能改到整棵树。但「平台替 agent 落盘」是<b>一个文件一次</b>：一轮写几十个文件
     * 就整表清几十次，等于把别的仓库刚焐热的快照反复洗掉。这台机器上单仓库一条 status 冷跑 2~7.7 秒、
     * 10 个仓库的容器目录整趟 17.5 秒（数字见 {@code STATUS_TTL_MS} 那一段），表现就是用户说的
     * 「目录树和改动清单有时半天出不来」。写一个文件只可能动一个仓库的状态，那就只清那一个仓库。
     *
     * <p>不认「大概同一个前缀」：路径归一走 {@link com.agenthub.core.PathKey}，罩得住它的走查条目
     * 用 {@link com.agenthub.core.PathKey#isUnder} 判（工作目录是容器目录时也算罩得住）。
     */
    public static void dropStatusCacheFor(Path f) {
        if (f == null) return;
        String abs = com.agenthub.core.PathKey.of(f.toString());
        if (abs == null) return;
        String repo = repoOf(abs);
        if (repo != null) {
            STATUS_CACHE.remove(repo);
            SVN_CACHE.remove(repo);
            SVN_KIDS_CACHE.remove(repo);
        }
        // 对比缓存的键是「绝对路径|mtime|size」，正文一改键自己就换；这里只把这个文件那几条旧条目摘掉，
        // 别处刚点开的对比不跟着重付一次进程启动（本机一次 365~550 毫秒，是对比卡顿的大头）。
        String flatFile = flat(abs);
        DIFF_CACHE.keySet().removeIf(k -> flat(keyPath(k)).equals(flatFile));
        // 走查快照的键是「工作目录|上限|要不要基线」：只有那个工作目录罩得住这个文件时，那份结果才真的旧了。
        SCAN_VIEW_CACHE.keySet().removeIf(k -> {
            String wd = keyPath(k);
            return !wd.isEmpty() && com.agenthub.core.PathKey.isUnder(wd, abs);
        });
    }

    /** 复合键里第一段（路径那一段）：{@code 路径|别的东西}。 */
    private static String keyPath(String key) {
        int bar = key.indexOf('|');
        return bar < 0 ? key : key.substring(0, bar);
    }

    /** 比路径用的口径：反斜杠换 /、转小写（与 {@code PathKey} 的比较口径一致）。 */
    private static String flat(String p) {
        return p.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * svn 工作副本的整副本状态快照，口径与 git 那一份完全一样：一次问清、短时留着、各层在内存里按前缀筛。
     *
     * <p>为什么要这一份：{@code svn status .} 是<b>递归</b>的，每展开一层就要把这个子树从头走一遍。
     * 本机实测（第五十一批，两个真实副本各跑两遍）：整副本问一次——
     * E:\\workspace\\new_guolianminshengzhengquan 1.70 秒、E:\\workspace\\new_xindazhengquan_xc 1.12 秒；
     * 走 HTTP 问同一层，快照过期那一趟 0.67～3.9 秒（与这条命令本身同量级，差别只在系统文件缓存凉热），
     * 快照还在时只要 0.019～0.11 秒。
     * 以前按目录逐个问，「展开全部」就是目录数 × 这一笔，十几秒起步；兄弟层挨着点开也每次重算。
     * 改成整副本问一次、各层在内存里筛，一个 TTL 窗口内只付一次进程启动。
     *
     * <p>路径是副本根口径的（{@code svn status} 在根目录跑），筛的时候按这一层的前缀裁。
     * 未纳入版本管理的目录：svn 不往里面钻，只会给上层那一条「? 目录」，所以「这一层整个没纳入」
     * 也从这张表里认——不再为它逐级起 svn 进程（{@link #svnUntrackedAncestor} 只留作兜底）。
     *
     * <p>问的是 {@code svn status --xml}，不是文本态那一条（第五十六批）。两个原因：
     * ① 文本里「库里真有这份、盘上没了」（该显示，提交要记删）和「从没提交过、盘上又没了」（该收走，
     *    见 {@link StatusList#phantom()}）打出来是<b>同一个</b> {@code !}，分不开；XML 的 entry 上带着
     *    {@code revision}，本机实测真删除那条是 {@code item="missing" revision="166208"}，
     *    幽灵那条是 {@code item="missing" revision="-1"}。
     * ② XML 固定 UTF-8，中文路径不再靠本机代码页猜档（文本态那一份是 GBK，见 {@link #decode}）。
     * 成本一样：还是同一条 status 走同一棵树，一次进程。
     */
    private record SvnSnap(long at, Map<String, String> byRepoRel, boolean cut, String error, Set<String> phantom) {
        /** 问不成、或退回文本态那一路时：没有幽灵可报，就是空集。 */
        SvnSnap(long at, Map<String, String> byRepoRel, boolean cut, String error) {
            this(at, byRepoRel, cut, error, java.util.Set.of());
        }
    }

    private static final Map<String, SvnSnap> SVN_CACHE = new ConcurrentHashMap<>();
    /** 按副本各一把（第五十五批，理由同 {@link #STATUS_KEY_LOCKS}）：svn status 一条 1.1~1.7 秒，全局锁串多副本更疼。 */
    private static final Map<String, Object> SVN_KEY_LOCKS = new ConcurrentHashMap<>();
    /** {@link #svnVersionedKids} 的那条 {@code --depth immediates} 结果（连时刻），口径跟着 {@code STATUS_TTL_MS}。 */
    private record SvnKidsSnap(long at, SvnKids kids) {}

    private static final Map<String, SvnKidsSnap> SVN_KIDS_CACHE = new ConcurrentHashMap<>();
    /** 按副本各一把（与 {@link #SVN_KEY_LOCKS} 同款）：两个不同副本根同时冷跑时互不排队——
     *  目录树那边已把这一条与 status 并行发（见 FsBrowser.list），全局一把锁会把并行又串回去。 */
    private static final Map<String, Object> SVN_KIDS_KEY_LOCKS = new ConcurrentHashMap<>();

    /** 拿这个副本的状态快照：{@code STATUS_TTL_MS} 内复用；过期就在锁里重问一次，几个展开同时到也只起一条 svn。 */
    private static SvnSnap svnSnap(String repo) {
        long now = System.currentTimeMillis();
        SvnSnap hit = SVN_CACHE.get(repo);
        if (hit != null && now - hit.at() < STATUS_TTL_MS) return hit;
        Object svnLock = SVN_KEY_LOCKS.computeIfAbsent(repo, k -> new Object());
        synchronized (svnLock) {
            hit = SVN_CACHE.get(repo);
            if (hit != null && System.currentTimeMillis() - hit.at() < STATUS_TTL_MS) return hit;
            CmdResult cr = runRc(repo, List.of("svn", "--non-interactive", "status", "--xml", "."), 20);
            SvnSnap fresh;
            if (!cr.ok()) {
                String why = cr.err() == null || cr.err().isBlank()
                    ? "svn 没给原因" : cr.err().trim().split("\r?\n")[0];
                if (why.length() > 160) why = why.substring(0, 160) + "…";
                fresh = new SvnSnap(System.currentTimeMillis(), Map.of(), false,
                    "读不到 " + repo + " 的 svn 状态（命令退出码 " + cr.exit() + "：" + why
                    + "），这一层先不标状态色——这不等于「这个副本没有改动」");
            } else {
                List<SvnStat> xs = svnStatusXml(cr.out());
                if (xs == null) {
                    // XML 没解析成（svn 版本换了形状、正文被截断）：退回文本态那一条问法。
                    // 状态色与条数一模一样，只是这一趟认不出幽灵——宁可少收一条无效行，
                    // 也不能因为解析形状变了就把整棵树的标色弄没。
                    fresh = svnSnapText(repo);
                } else {
                    Map<String, String> m = new LinkedHashMap<>();
                    Set<String> ph = new HashSet<>();
                    boolean cut = false;
                    for (SvnStat e : xs) {
                        String r = svnSnapPath(e.path());
                        if (r.isBlank()) continue;
                        String st = normSvnItem(e.item());
                        if ("ignored".equals(st)) continue;
                        m.put(r, st);
                        // 「一次都没进过库（revision=-1）、盘上又没了」＝svn 侧的 AD：
                        // 提交交不了它，删除也早发生了，界面按幽灵收走（见 fsPhantom）。
                        // rev 有值的那条是真删除——库里还有这份，提交要把「删掉它」记进去，照旧列。
                        if ("deleted".equals(st) && e.rev() < 0) ph.add(r);
                        if (m.size() >= STATUS_SNAP_CAP) { cut = true; break; }
                    }
                    fresh = new SvnSnap(System.currentTimeMillis(), m, cut, null, ph);
                }
            }
            if (SVN_CACHE.size() >= STATUS_CACHE_MAX) SVN_CACHE.clear();
            SVN_CACHE.put(repo, fresh);
            return fresh;
        }
    }

    /**
     * 文本态 {@code svn status .} 的老问法（第五十六批起只作 XML 解析不成时的退路）：
     * 状态色与条数跟 XML 那一路一致，只是分不出幽灵——「库里有、盘上没了」和
     * 「从没提交过又没了」打的都是同一个 {@code !}。
     */
    private static SvnSnap svnSnapText(String repo) {
        CmdResult cr = runRc(repo, List.of("svn", "--non-interactive", "status", "."), 20);
        if (!cr.ok()) {
            return new SvnSnap(System.currentTimeMillis(), Map.of(), false,
                "读不到 " + repo + " 的 svn 状态（XML 没解析成，退回文本态问法也没跑成，退出码 " + cr.exit() + "）");
        }
        Map<String, String> m = new LinkedHashMap<>();
        boolean cut = false;
        for (String line : cr.out().split("\r?\n")) {
            SvnEntry e = svnEntry(line);
            if (e == null) continue;
            String r = svnSnapPath(e.path());
            if (r.isBlank()) continue;
            String st = normSvn(e.code());
            if ("ignored".equals(st)) continue;
            m.put(r, st);
            if (m.size() >= STATUS_SNAP_CAP) { cut = true; break; }
        }
        return new SvnSnap(System.currentTimeMillis(), m, cut, null);
    }

    /** svn 回的路径统一成「副本根口径 + 正斜杠」，带 {@code ./} 前缀的剥掉。 */
    private static String svnSnapPath(String p) {
        String r = p == null ? "" : p.replace('\\', '/');
        while (r.startsWith("./")) r = r.substring(2);
        return r;
    }

    /** {@code svn status --xml} 一条 entry 要的三个字段；{@code rev} 没这个属性按 -1 认（＝一次都没进过库）。 */
    private record SvnStat(String path, String item, int rev) { }

    /**
     * 解析 {@code svn status --xml} 的正文。形状不对／解析不成回 <b>null</b>（调用方退回文本态那一路），
     * 干净的副本回<b>空表</b>——这两件事必须分开：把「没解析出来」当成空表，界面就念成「这个副本没有改动」。
     */
    private static List<SvnStat> svnStatusXml(String out) {
        if (out == null || out.isBlank()) return null;
        try {
            var bf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            // 这份正文来自本机 svn 的管道，照样不开放实体：挡掉 DTD 与外部实体，
            // 免得哪天 svn 换版本把别处的东西卷进这台只监听本机的服务里。
            bf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            bf.setExpandEntityReferences(false);
            var doc = bf.newDocumentBuilder()
                .parse(new java.io.ByteArrayInputStream(out.getBytes(StandardCharsets.UTF_8)));
            var nodes = doc.getElementsByTagName("entry");
            List<SvnStat> list = new java.util.ArrayList<>(nodes.getLength());
            for (int i = 0; i < nodes.getLength(); i++) {
                if (!(nodes.item(i) instanceof org.w3c.dom.Element en)) continue;
                var wcs = en.getElementsByTagName("wc-status");
                if (wcs.getLength() == 0 || !(wcs.item(0) instanceof org.w3c.dom.Element st)) continue;
                String path = en.getAttribute("path");
                String item = st.getAttribute("item");
                if (path.isBlank() || item.isBlank()) continue;
                int rev = -1;
                try {
                    rev = Integer.parseInt(st.getAttribute("revision").trim());
                } catch (NumberFormatException e) {
                    // 没有 revision 属性：这份东西一次都没提交过（幽灵那一档就靠它认）
                }
                list.add(new SvnStat(path, item, rev));
            }
            return list;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * wc-status 的 {@code item} → 与 {@link #normSvn} 同一张词表（界面与提交管线都按这些词判）。
     * 一一对着文本态的字母来，不改口径：{@code obstructed} 就是文本里的 {@code ~}＝冲突；
     * {@code external}／{@code replaced} 在老口径里落到 default＝modified，这里也照旧，不顺手改判。
     */
    private static String normSvnItem(String item) {
        if (item == null || item.isEmpty()) return "modified";
        switch (item) {
            case "unversioned": return "untracked";
            case "added": return "added";
            case "deleted": case "missing": return "deleted";
            case "conflicted": case "obstructed": return "conflict";
            case "ignored": return "ignored";
            default: return "modified";
        }
    }

    /**
     * 这一层（副本根口径的 rel）是不是落在一条「未纳入版本管理」的目录里——只在整副本快照里找，
     * 不再逐级起 svn。{@code ?} 那条说的是目录自己（svn 不往未纳管目录里钻），
     * 所以「rel 等于它」与「rel 在它下面」都算。
     */
    private static boolean svnUntrackedIn(SvnSnap snap, String rel) {
        if (rel == null || rel.isBlank()) return false;
        for (Map.Entry<String, String> en : snap.byRepoRel().entrySet()) {
            if (!"untracked".equals(en.getValue())) continue;
            String p = en.getKey();
            if (rel.equals(p) || rel.startsWith(p + "/")) return true;
        }
        return false;
    }

    /** 拿这个仓库的状态快照：{@code STATUS_TTL_MS} 内复用；过期就在<b>这个仓库自己的锁</b>里重问一次——
     *  同仓库几个展开同时到也只起一条 git，不同仓库互不排队（第五十五批，理由见 {@link #STATUS_KEY_LOCKS}）。 */
    private static RepoSnap statusSnap(String repo) {
        long now = System.currentTimeMillis();
        RepoSnap hit = STATUS_CACHE.get(repo);
        if (hit != null && now - hit.at() < STATUS_TTL_MS) return hit;
        Object lock = STATUS_KEY_LOCKS.computeIfAbsent(repo, k -> new Object());
        synchronized (lock) {
            hit = STATUS_CACHE.get(repo);
            if (hit != null && System.currentTimeMillis() - hit.at() < STATUS_TTL_MS) return hit;
            CmdResult cr = runRc(null, gitRo(repo, "status", "--porcelain", "-z",
                "--untracked-files=all", "-b"), 15);
            RepoSnap fresh;
            if (!cr.ok()) {
                String why = cr.err() == null || cr.err().isBlank()
                    ? "git 没给原因" : cr.err().trim().split("\r?\n")[0];
                if (why.length() > 160) why = why.substring(0, 160) + "…";
                fresh = new RepoSnap(System.currentTimeMillis(), GitPorcelain.EMPTY,
                    "读不到 " + repo + " 的 git 状态（命令退出码 " + cr.exit() + "：" + why
                    + "），这一层先不标状态色——这不等于「这个仓库没有改动」");
            } else {
                fresh = new RepoSnap(System.currentTimeMillis(),
                    parsePorcelain(cr.out(), STATUS_SNAP_CAP), null);
            }
            if (STATUS_CACHE.size() >= STATUS_CACHE_MAX) STATUS_CACHE.clear();
            STATUS_CACHE.put(repo, fresh);
            return fresh;
        }
    }

    /**
     * 目录树展开时取状态：口径与 {@link #statusUnder} 一样（相对这一层的路径、500 条封顶、问不成就说问不成），
     * 只是 git 仓库走整仓快照 {@link #statusSnap}，再在内存里按这一层的前缀筛。
     *
     * <p>svn 走副本快照 {@link #svnSnap}（同一个思路）：{@code svn status .} 是递归的，每层重跑一遍
     * 等于把同一棵子树反复走；整副本问一次、各层在内存里筛，兄弟层与「展开全部」就不用再起进程。
     *
     * <p>整仓快照撞到内部分条上限时 note 要如实说「可能少标了一部分」——空表不能被读成「没有改动」。
     */
    public static StatusList statusForTree(String dir) {
        if (dir == null || dir.isBlank()) return StatusList.noRepo();
        Path base;
        try { base = Path.of(dir).toAbsolutePath().normalize(); } catch (Exception e) { return StatusList.noRepo(); }
        if (!Files.isDirectory(base)) return StatusList.noRepo();
        String repo = repoOf(base.toString());
        if (repo == null) return StatusList.noRepo();
        Kind k = kindOf(repo);
        if (k != Kind.GIT) return statusUnder(base.toString());
        Path root = Path.of(repo).toAbsolutePath().normalize();
        String rel;
        try { rel = root.relativize(base).toString().replace('\\', '/'); }
        catch (Exception e) { rel = ""; }
        RepoSnap snap = statusSnap(repo);
        if (snap.error() != null) return new StatusList(repo, k, Map.of(), snap.error(), null, false);
        GitPorcelain gp = snap.data();
        Map<String, String> byRel = new LinkedHashMap<>();
        Set<String> ph = new HashSet<>();
        boolean cut = false;
        for (Map.Entry<String, String> en : gp.byRepoRel().entrySet()) {
            String r = stripDirPrefix(rel, en.getKey());
            if (r == null || r.isBlank()) continue;
            byRel.put(r, en.getValue());
            if (gp.phantom().contains(en.getKey())) ph.add(r);
            if (byRel.size() >= 500) { cut = true; break; }
        }
        String note = cut ? "这一层下面的改动超过 500 个，只标了前 500 个"
            : gp.cut() ? "仓库里的改动超过 " + STATUS_SNAP_CAP + " 个（读到上限就停了），这一层可能少标了一部分"
            : null;
        return new StatusList(repo, k, byRel, note, gp.branch(), gp.initial(), ph, gp.ahead(), gp.behind());
    }

    /**
     * {@code ## } 那条头记录折成分支名：可能是 {@code master}、{@code master...origin/master}、
     * {@code No commits yet on master}（一次提交都没有）、{@code HEAD (no branch)}（分离头指针）。
     * 认不出形状时回 null——界面把「没问出来」显示成一个没名字的分支，比显示不出来更难查。
     * 分离头指针念成 {@code HEAD}，与 {@link #branch} 那条老口径保持一致，免得同一个仓库两个界面说两个名。
     */
    private static String parseBranch(String header) {
        String h = header.substring(3).trim();
        if (h.startsWith("No commits yet on ")) h = h.substring("No commits yet on ".length()).trim();
        int dots = h.indexOf("...");
        if (dots >= 0) h = h.substring(0, dots);           // 后半截是上游分支，界面这一列只念本地分支
        if (h.isEmpty()) return null;
        return "HEAD (no branch)".equals(h) ? "HEAD" : h;
    }

    /** 仓库根口径的路径 → 相对待列目录的路径；不在这个目录下面回 null。 */
    private static String stripDirPrefix(String dirRel, String repoRel) {
        if (dirRel == null || dirRel.isEmpty() || ".".equals(dirRel)) return repoRel;
        if (repoRel.equals(dirRel)) return "";
        return repoRel.startsWith(dirRel + "/") ? repoRel.substring(dirRel.length() + 1) : null;
    }

    /**
     * base 是不是落在一个「还没纳入 svn」的目录里：逐级往上问，看哪一层的 status 里有条 '?' 罩住它。
     * 只往上问目录，不猜——没找到就回 false（那就按 svn 自己的空输出处理）。
     */
    private static boolean svnUntrackedAncestor(Path repoRoot, Path base) {
        String rel;
        try {
            Path rp = repoRoot.relativize(base);
            rel = rp.toString().replace('\\', '/');
        } catch (Exception e) {
            return false;
        }
        if (rel.isBlank() || rel.startsWith("..")) return false;
        int slash = rel.lastIndexOf('/');
        String anc = slash > 0 ? rel.substring(0, slash) : "";
        for (int hop = 0; hop < 32 && !anc.isEmpty(); hop++) {
            String out = runAtLines(repoRoot.toString(), List.of("svn", "--non-interactive", "status", anc), 10);
            if (out != null) {
                for (String line : out.split("\r?\n")) {
                    SvnEntry e = svnEntry(line);
                    if (e == null || !"?".equals(e.code())) continue;
                    String p = e.path().replace('\\', '/');
                    if (p.startsWith("./")) p = p.substring(2);
                    if (rel.equals(p) || rel.startsWith(p + "/")) return true;
                }
            }
            slash = anc.lastIndexOf('/');
            if (slash <= 0) break;
            anc = anc.substring(0, slash);
        }
        return false;
    }

    /** git porcelain 的两列状态压成一个词。U/AA/DD 是冲突；A 在任一侧都算「新增（还没提交）」。 */
    private static String normGit(String xy) {
        if (xy == null || xy.length() < 2) return "modified";
        if (xy.indexOf('U') >= 0 || "AA".equals(xy) || "DD".equals(xy)) return "conflict";
        if ("??".equals(xy)) return "untracked";
        char x = xy.charAt(0), y = xy.charAt(1);
        // 第二列（工作区）说「文件没了」就先说没了，不让第一列的 A 把它盖成「增」。
        // {@code AD} 是「git add 过、随后文件被改名或删掉」那一档：盘上已经没有它，报成「新增待提交」
        // 会让人以为还有一个新文件等着提交（2026-11-02 用户实测：清单报 3 个新增，实际只剩 2 个）。
        if (y == 'D') return "deleted";
        if (x == 'A' || y == 'A') return "added";
        if (x == 'D') return "deleted";
        if (x == 'R' || y == 'R' || x == 'C' || y == 'C') return "renamed";
        return "modified";
    }

    /** svn 状态码压成同一个词表。{@code !}＝文件没了但没 svn delete，显示成删除；{@code ~}＝被别的东西挡住，算冲突。 */
    private static String normSvn(String code) {
        if (code == null || code.isEmpty()) return "modified";
        switch (code.charAt(0)) {
            case '?': return "untracked";
            case 'A': return "added";
            case 'D': case '!': return "deleted";
            case 'C': case '~': return "conflict";
            case 'I': return "ignored";
            default: return "modified";
        }
    }

    /**
     * 一个文件当前相对已提交版本的改动。git 与 svn 各按自己的口径取，统一转成 git 形态的 patch；
     * 未跟踪/未版本化的文件用 {@link #newFileDiff} 从空文件造一份「整份新增」。
     *
     * <p>before＝已提交版本那份正文，供界面做左右两栏。patch 为空、notes 非空时，
     * 调用方要把 note 原话交出去——「没有改动」「二进制」「命令没跑成」是三件不同的事。
     */
    public record FileDiff(String path, String repo, Kind kind, String rel, String status,
                           boolean untracked, boolean binary, String patch, String before,
                           String baseline, String beforeSource, List<String> notes) {}

    /** 读一个文件当前相对已提交版本的改动；不在仓库里也回一份带 note 的 FileDiff，让界面能说清原因。 */
    /** diffOf 的结果缓存：键＝路径+mtime+size，TTL 跟状态快照同一份（30 秒）。见 {@link #diffOf} 内注释。 */
    private record DiffSnap(long at, FileDiff diff) {}

    private static final Map<String, DiffSnap> DIFF_CACHE = new ConcurrentHashMap<>();
    private static final int DIFF_CACHE_MAX = 32;

    /** 对比的三条只读命令彼此不依赖，并行跑（虚拟线程）：墙钟从「三次进程启动相加」变成「最慢的那一个」。 */
    private static final java.util.concurrent.Executor DIFF_EXEC =
        java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /** 供应商里的异常收成 null：命令层（run/runLines/runProc）自己已经把异常折进返回值，这里只兜结构上的意外。 */
    private static <T> java.util.concurrent.CompletableFuture<T> supply(java.util.function.Supplier<T> s) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return s.get(); } catch (RuntimeException e) { return null; }
        }, DIFF_EXEC);
    }

    public static FileDiff diffOf(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        Path abs;
        try { abs = Path.of(rawPath).toAbsolutePath().normalize(); } catch (Exception e) { return null; }
        // 结果缓存（第五十四批）：同一路径 mtime+size 没变就 30 秒内直接复用——
        // 「点开 A、关掉、点开 B、再点回 A」不再各付一遍进程启动（本机一次 365~550 毫秒，这是对比卡顿的大头）。
        // 盘上一变 mtime/size 就变，键自然换新；平台自己的写盘（保存/提交/拉取/切分支）走 dropStatusCache 清掉，
        // 与文件树同一份新鲜度口径。读不到 mtime/size 就没有可靠键：这份不缓存，按老路现算。
        String key = null;
        try { key = abs + "|" + Files.getLastModifiedTime(abs).toMillis() + "|" + Files.size(abs); }
        catch (Exception ignore) { }
        if (key != null) {
            DiffSnap hit = DIFF_CACHE.get(key);
            if (hit != null && System.currentTimeMillis() - hit.at() < STATUS_TTL_MS) return hit.diff();
        }
        FileDiff d = diffOfFresh(abs);
        if (key != null && d != null) {
            if (DIFF_CACHE.size() >= DIFF_CACHE_MAX) DIFF_CACHE.clear();
            DIFF_CACHE.put(key, new DiffSnap(System.currentTimeMillis(), d));
        }
        return d;
    }

    private static FileDiff diffOfFresh(Path abs) {
        List<String> notes = new ArrayList<>();
        String rawPath = abs.toString();
        String repo = repoOf(rawPath);
        if (repo == null) {
            notes.add("这个文件不在任何 git / svn 仓库里，没有已提交版本可比。");
            return new FileDiff(abs.toString(), null, null, null, "", true, false,
                "", null, null, null, notes);
        }
        Kind k = kindOf(repo);
        String rel;
        try { rel = Path.of(repo).toAbsolutePath().normalize().relativize(abs).toString().replace('\\', '/'); }
        catch (Exception e) { rel = abs.getFileName() == null ? "" : abs.getFileName().toString(); }
        final String frel = rel;   // lambda 要用：rel 是 try/catch 两路赋值，不是实际最终变量

        String status = snapStatus(k, repo, rel);
        if (status == null) status = oneStatus(k, repo, rel, notes);
        boolean untracked = "untracked".equals(status);
        boolean binary = false;
        String patch = null, before = null, beforeSource = null, baseline = null;

        if (k == Kind.GIT) {
            if (untracked) {
                java.util.concurrent.CompletableFuture<String> h = supply(() -> head(repo));
                patch = newFileDiff(repo, frel, notes);
                String hv = h.join();
                baseline = hv == null ? null : "git HEAD " + hv;
                beforeSource = "工作目录里的新文件，版本库里还没有它";
            } else {
                // 三条都只读、互不依赖（diff/show 都用 HEAD 字面量，head 只为界面念基线号）：并行。
                java.util.concurrent.CompletableFuture<String> h = supply(() -> head(repo));
                java.util.concurrent.CompletableFuture<String> df = supply(() -> runLines(git(repo, "diff", "HEAD", "--", frel), 30));
                java.util.concurrent.CompletableFuture<ApplyResult> sh = supply(() -> showFileRaw(repo, "HEAD", frel));
                String hv = h.join();
                baseline = hv == null ? null : "git HEAD " + hv;
                if (hv == null) notes.add("这个仓库还没有第一次提交，没有已提交版本可比（整份文件都算新内容）");
                patch = df.join();
                if (patch == null) notes.add("git diff 没跑成（命令超时或 git 报错）");
                ApplyResult b = sh.join();
                if (b != null && b.ok()) {
                    before = b.out();
                    beforeSource = "git show HEAD:" + rel;
                } else if (b == null) {
                    notes.add("取不到这份文件在 HEAD 里的正文（git show 没跑成）");
                } else if (!"added".equals(status)) {
                    notes.add("取不到这份文件在 HEAD 里的正文：" + (b.err().isBlank() ? "git show 没给原因" : b.err().trim()));
                }
            }
        } else {
            java.util.concurrent.CompletableFuture<String> rv = supply(() -> svnRevision(repo));
            java.util.concurrent.CompletableFuture<String> df = supply(() -> runAtLines(repo, List.of("svn", "--non-interactive", "diff", frel), 30));
            java.util.concurrent.CompletableFuture<ApplyResult> cat = supply(() -> svnCatBase(repo, frel));
            String rev = rv.join();
            baseline = rev == null ? null : "svn BASE r" + rev;
            if (rev == null) notes.add("读不到 svn 工作副本的 BASE 修订号（svn 不在 PATH 或这个目录不能工作）");
            if (untracked) {
                patch = newFileDiff(repo, frel, notes);
                beforeSource = "工作目录里的新文件，svn 还没把它纳入版本管理";
            } else {
                String raw = df.join();
                if (raw == null) {
                    notes.add("svn diff 没跑成（命令超时或 svn 报错）");
                } else {
                    if (raw.contains("Cannot display: file marked as a binary type")) binary = true;
                    patch = svnToGit(raw, shortName(repo), notes);
                }
                ApplyResult b = cat.join();
                if (b != null && b.ok()) {
                    before = b.out();
                    beforeSource = "svn cat -r BASE " + rel;
                } else if (b == null) {
                    notes.add("取不到这份文件在 BASE 里的正文（svn cat 没跑成）");
                } else if (!"added".equals(status)) {
                    notes.add("取不到这份文件在 BASE 里的正文：" + (b.err().isBlank() ? "svn cat 没给原因" : b.err().trim()));
                }
            }
        }
        // 快照落后于磁盘的兜底（第五十四批）：快照里没有这条、其实文件是快照之后才新建的——
        // 上面按 tracked 走完，diff 是空的、show/cat 也取不到。这种形状不许说成「和已提交版本一致」：
        // 实问一次状态，真是 untracked 就按新建文件重算。平时（快照是准的）一次进程都不多花。
        if (!untracked && (patch == null || patch.isBlank()) && before == null && Files.isRegularFile(abs)) {
            String real = oneStatus(k, repo, rel, new ArrayList<>());
            if ("untracked".equals(real)) {
                status = "untracked";
                untracked = true;
                before = null;
                beforeSource = k == Kind.GIT ? "工作目录里的新文件，版本库里还没有它"
                                             : "工作目录里的新文件，svn 还没把它纳入版本管理";
                patch = newFileDiff(repo, frel, notes);
            }
        }
        if (patch != null && (patch.contains("Binary files") || patch.contains("GIT binary patch"))) binary = true;
        if (binary) patch = "";
        if (patch != null && patch.isBlank() && !binary) {
            notes.add("这个文件和已提交版本一致，没有可看的改动。");
        }
        return new FileDiff(abs.toString(), repo, k, rel, status, untracked, binary,
            patch == null ? "" : patch, before, baseline, beforeSource, notes);
    }

    /**
     * diffOf 的文件状态从整仓快照认（第五十四批）：与文件树同一份 30 秒缓存，多数点击都发生在
     * 浏览过树/清单之后，这一次进程启动全省。git：快照是 -uall 全仓表，没有这一条＝tracked-clean；
     * svn：先查条目，再看是否落在「未纳管目录」里。快照本身没读成（命令挂了）回 null，
     * 调用方退回 {@link #oneStatus} 实问——「问不出」绝不冒充「没有改动」。
     * 快照里没有、其实文件是快照之后才新建的那种错法，由 {@link #diffOfFresh} 的兜底实问接住。
     */
    private static String snapStatus(Kind k, String repo, String rel) {
        if (k == Kind.GIT) {
            RepoSnap snap = statusSnap(repo);
            if (snap.error() != null) return null;
            String st = snap.data().byRepoRel().get(rel);
            return st == null ? "" : st;
        }
        SvnSnap snap = svnSnap(repo);
        if (snap.error() != null) return null;
        String st = snap.byRepoRel().get(rel);
        if (st != null) return st;
        return svnUntrackedIn(snap, rel) ? "untracked" : "";
    }

    /** 一份文件自己的状态；读不到时补一条 note，但只回空串（不猜一个状态）。 */
    private static String oneStatus(Kind k, String repo, String rel, List<String> notes) {
        if (k == Kind.GIT) {
            String out = run(git(repo, "status", "--porcelain", "-z", "--", rel), 10);
            if (out == null) { notes.add("读不到这个文件的 git 状态（命令超时或 git 报错）"); return ""; }
            for (String t : out.split("\u0000", -1)) {
                if (t.length() < 4) continue;
                return normGit(t.substring(0, 2));
            }
            return "";
        }
        String out = runAtLines(repo, List.of("svn", "--non-interactive", "status", rel), 15);
        if (out == null) { notes.add("读不到这个文件的 svn 状态（命令超时或 svn 报错）"); return ""; }
        for (String line : out.split("\r?\n")) {
            SvnEntry e = svnEntry(line);
            if (e == null) continue;
            return normSvn(e.code());
        }
        // svn status <文件> 对「未版本化目录里的文件」只回一条 warning、不给状态行（实测 W155010）。
        // 逐级往上问父目录：哪一行的 '?' 路径罩住了这个文件，它就是未跟踪——不猜、也不当成「没有改动」。
        String anc = rel;
        for (int hop = 0; hop < 32; hop++) {
            int slash = anc.lastIndexOf('/');
            if (slash <= 0) break;
            anc = anc.substring(0, slash);
            String up = runAtLines(repo, List.of("svn", "--non-interactive", "status", anc), 10);
            if (up == null) break;
            for (String line : up.split("\r?\n")) {
                SvnEntry e = svnEntry(line);
                if (e == null || !"?".equals(e.code())) continue;
                String p = e.path().replace('\\', '/');
                if (p.startsWith("./")) p = p.substring(2);
                if (rel.equals(p) || rel.startsWith(p + "/")) return "untracked";
            }
        }
        return "";
    }

    /** 结果里念仓库名用：绝对路径最后一段。 */
    private static String shortName(String repo) {
        Path p = Path.of(repo);
        return p.getFileName() == null ? repo : p.getFileName().toString();
    }

    /** svn status 的路径口径跟着参数走：绝对、相对都出现过；统一换成绝对串，越出仓库的回 null。 */
    private static String absUnder(Path root, String given) {
        try {
            Path p = Path.of(given);
            Path abs = (p.isAbsolute() ? p : root.resolve(given)).toAbsolutePath().normalize();
            return abs.startsWith(root) ? abs.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 同一路径在不同命令输出里大小写/分隔符可能不同，作为集合键先归一再比。 */
    private static String absKey(String abs) {
        return abs.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 有没有版本号。排入 add、还没提交的路径 {@code svn info --show-item revision} 是空串（rc=0），
     * 完全没纳入的才是非零码——两件事都不能读成「已经提交过」。
     */
    private static boolean hasRevision(String abs) {
        ApplyResult i = runProc(List.of("svn", "--non-interactive", "info", "--show-item", "revision", abs), 10);
        return i.ok() && !i.out().isBlank();
    }

    // ---------- 加入版本管理 / 提交 / 推送：三步分开，每一步都由用户点 ----------

    /** 要先「加入 VCS」：勾选里还没纳入版本管理的新文件。这一步之后才谈提交与推送。 */
    public static final String BUCKET_ADD = "add";
    /** 可以直接提交：已经在版本管理里，且相对已提交版本有改动。 */
    public static final String BUCKET_COMMIT = "commit";
    /** 这一步轮不到它：与已提交版本一致、被忽略规则挡住、磁盘上没有、或冲突没解决。 */
    public static final String BUCKET_SKIP = "skip";

    /**
     * 一条勾选路径的逐条版本状态——「先加入 VCS，再决定提交或推送」这条流程的判据。
     *
     * @param status 归一化状态词（modified / added / untracked / deleted / conflict / renamed / ignored / clean），读不出来是空串
     * @param bucket 这一步轮到哪个动作：{@link #BUCKET_ADD} / {@link #BUCKET_COMMIT} / {@link #BUCKET_SKIP}
     * @param reason 给界面念的原话；bucket 为 skip 时必有，其余为空串
     * @param kids 只有「勾选的是一个目录、且这一步收目录」时才非空：这一棵下面还没纳管的那些文件的相对路径
     *             （{@link #inspectPaths(String, List, boolean)} 在同一次状态查询里顺手筛出来，不再多起一条命令）。
     *             文件那一条、以及其余调用方都是空表——交回 {@code null} 会被下游读成「没有可加的东西」，所以用空表。
     */
    public record PathState(String rel, String abs, String status, String bucket, String reason,
                            List<String> kids) {
        /** 老的五参写法：不是目录，没有「下面那些」。 */
        PathState(String rel, String abs, String status, String bucket, String reason) {
            this(rel, abs, status, bucket, reason, List.of());
        }
    }

    /** 「加入 VCS」与「提交」共用的结果形状：done 是真动了的路径，blocked 是没动的逐条原因。 */
    public record VcsOp(String repo, Kind kind, List<String> done, List<PathState> blocked,
                        boolean ok, int exit, String out, String err) {}

    /**
     * 逐条判勾选路径：哪些要先加入版本管理、哪些可以直接提交、哪些这一步轮不到。
     * 命令没跑成时全部落 {@code skip} 并带原因——「读不到状态」绝不能被下游读成「没有改动」。
     *
     * @param rels 仓库内相对路径（'/' 分隔）；目录、越界、以 - 开头的在这里就判掉
     */
    public static List<PathState> inspectPaths(String repo, List<String> rels) {
        return inspectPaths(repo, rels, false);
    }

    /**
     * @param allowDir 收不收目录。<b>只有「加入 VCS」这一步传 true</b>：目录行尾那一枚图标交的就是目录本身。
     *                 提交那一步收目录等于把整棵树塞进一次提交，风险不该由这一枚图标背，所以其余调用方照旧逐文件。
     *                 为 true 时目录按「这一棵下面有没有还没纳管的东西」判（见 {@code classifyDir}），
     *                 判成可加入时把那些子路径放进 {@link PathState#kids()}，交给 add 直接用——
     *                 同一次状态查询里顺带筛出来的，不为目录再起第二条命令。
     */
    public static List<PathState> inspectPaths(String repo, List<String> rels, boolean allowDir) {
        List<PathState> res = new ArrayList<>();
        Kind k = kindOf(repo);
        if (k == null) {
            for (String r : rels) res.add(new PathState(r, "", "", BUCKET_SKIP, "这里不是 git / svn 仓库根: " + repo));
            return res;
        }
        Path root;
        try { root = Path.of(repo).toAbsolutePath().normalize(); } catch (Exception e) {
            for (String r : rels) res.add(new PathState(r, "", "", BUCKET_SKIP, "仓库路径不合法: " + repo));
            return res;
        }
        List<String> want = new ArrayList<>();
        Map<String, String> abs = new LinkedHashMap<>();
        for (String given : rels) {
            String bad = badRel(root, given, allowDir);
            if (bad != null) { res.add(new PathState(given, "", "", BUCKET_SKIP, bad)); continue; }
            String r = given.replace('\\', '/');
            if (abs.containsKey(r)) continue;
            abs.put(r, root.resolve(r).toString());
            want.add(r);
        }
        if (want.isEmpty()) return res;
        Map<String, String> codes = k == Kind.GIT ? gitCodes(repo, want) : svnCodes(root, want, abs);
        if (codes == null) {
            for (String r : want) res.add(new PathState(r, abs.get(r), "", BUCKET_SKIP,
                "读不到 " + repo + " 的" + (k == Kind.GIT ? " git" : " svn") + " 状态（命令超时或报错），这一步没有动任何文件"));
            return res;
        }
        for (String r : want) {
            Path ap = Path.of(abs.get(r));
            if (allowDir && Files.isDirectory(ap)) {
                res.add(classifyDir(r, abs.get(r), codes, k));
                continue;
            }
            res.add(k == Kind.GIT ? classifyGit(r, abs.get(r), codes.get(r), Files.isRegularFile(ap))
                                  : classifySvn(r, abs.get(r), codes.get(r)));
        }
        return res;
    }

    /**
     * 目录那一条怎么判：看的是<b>这一棵下面有没有还没纳管的东西</b>，不是目录自己有没有状态行。
     *
     * <p>git 用 {@code --untracked-files=all} 问，未纳管的目录不会回「?? 目录」这一行，而是把里面每个文件
     * 各回一行（实测），所以「这个目录该不该登记」只能从它下面的那些行里读——顺带这些行就是 {@code kids}。
     * svn 两种来路都要认：目录本身没纳管时它直接回一行「? 目录」；目录已纳管、里面有新文件时只回子项那几行。
     *
     * <p>{@code kids} 到上限就截（见 {@link #ADD_DIR_CAP}）并落 skip：一次点几万条既会把命令行拼爆，
     * 也不是用户点这枚图标时心里想的事，宁可让他进子目录分批点。
     */
    private static PathState classifyDir(String rel, String absPath, Map<String, String> codes, Kind k) {
        String prefix = rel + "/";
        List<String> kids = new ArrayList<>();
        boolean anyIgnored = false, anyStagedNew = false, anyTrackedChange = false;
        String self = codes.get(rel);
        for (Map.Entry<String, String> en : codes.entrySet()) {
            String key = en.getKey();
            if (!key.startsWith(prefix)) continue;
            String code = en.getValue();
            if (isUnversioned(code, k)) kids.add(key);
            else if (k == Kind.GIT && "!!".equals(code)) anyIgnored = true;
            else if (isStagedNew(code, k)) anyStagedNew = true;
            else anyTrackedChange = true;
        }
        if (kids.isEmpty() && k == Kind.SVN && "?".equals(self)) kids.add(rel);   // 整棵还没纳管：svn 自己递归，交目录本身
        if (kids.size() > ADD_DIR_CAP) return new PathState(rel, absPath, "untracked", BUCKET_SKIP,
            "这一棵下面还没纳入版本管理的文件超过 " + ADD_DIR_CAP + " 个（一次交这么多，命令行都拼不下，"
                + "也不是点这一枚时心里想的事）：请进到子目录里分批点这一枚，或先确认哪些本来就不该收进来");
        if (!kids.isEmpty()) {
            java.util.Collections.sort(kids);
            return new PathState(rel, absPath, "untracked", BUCKET_ADD, "", kids);
        }
        if (anyStagedNew) return new PathState(rel, absPath, "added", BUCKET_SKIP,
            "这个目录下面的新文件已经登记过了（在待提交里），这一步不用再点一次；要落进版本库走「提交」那一步");
        if (anyIgnored && !anyTrackedChange) return new PathState(rel, absPath, "ignored", BUCKET_SKIP,
            "这一棵下面的文件都被 .gitignore 挡住了：平台不会替你改忽略规则，要收进去请自己决定");
        if (anyTrackedChange) return new PathState(rel, absPath, "modified", BUCKET_SKIP,
            "这个目录已经在版本管理里，下面没有还没纳管的文件——已纳管文件的改动走「提交」那一步，不是这一枚");
        return new PathState(rel, absPath, "clean", BUCKET_SKIP,
            "这个目录下面没有还没纳入版本管理的文件（这一棵是干净的），这一步没有可登记的");
    }

    /** 「还没纳管」那一档：git 是整条 {@code ??}，svn 的首列是 {@code ?}。 */
    private static boolean isUnversioned(String code, Kind k) {
        return k == Kind.GIT ? "??".equals(code) : "?".equals(code);
    }

    /** 「已经登记、等着提交」那一档：git 看首列 {@code A}（索引里的新增），svn 是 {@code A}。 */
    private static boolean isStagedNew(String code, Kind k) {
        if (code == null || code.isEmpty()) return false;
        return k == Kind.GIT ? code.charAt(0) == 'A' : "A".equals(code);
    }

    /** 勾选路径能不能用：回 null 表示可以，否则回给用户看的原话（越界、以 - 开头都不收）。
     *  {@code allowDir} 见 {@link #inspectPaths(String, List, boolean)}：只有「加入 VCS」那一步收目录。 */
    private static String badRel(Path root, String rel, boolean allowDir) {
        if (rel == null || rel.isBlank()) return "路径是空的";
        String r = rel.replace('\\', '/');
        if (r.startsWith("-") || r.equals("..") || r.startsWith("../")) return "路径不合法: " + rel;
        Path p;
        try { p = root.resolve(r).normalize(); } catch (Exception e) { return "路径不合法: " + rel; }
        if (!p.startsWith(root)) return "路径越出仓库范围: " + rel;
        if (allowDir && Files.isDirectory(p)) return null;
        if (Files.exists(p) && !Files.isRegularFile(p)) return "只支持逐个文件操作，不接收目录: " + rel;
        return null;
    }

    /**
     * 一条命令问完这批路径：{@code status --porcelain -z --untracked-files=all --ignored=matching -- <路径…>}。
     * 实测（git 2.45.1）：改过的回 {@code  M}、没进版本管理的回 {@code ??}、被 .gitignore 挡住的回 {@code !!}、
     * 磁盘上删掉的回 {@code  D}；与已提交版本一致的文件和「git 不认识又不存在」的路径都不回行，
     * 所以这两种要靠调用方比磁盘存在性才分得开。命令没跑成回 null（跟「一条都没有」不是一回事）。
     */
    private static Map<String, String> gitCodes(String repo, List<String> rels) {
        List<String> cmd = new ArrayList<>(git(repo, "status", "--porcelain", "-z",
            "--untracked-files=all", "--ignored=matching", "--"));
        cmd.addAll(rels);
        String out = run(cmd, 20);
        if (out == null) return null;
        Map<String, String> m = new LinkedHashMap<>();
        String[] parts = out.split("\u0000", -1);
        for (int i = 0; i < parts.length; i++) {
            String t = parts[i];
            if (t.length() < 4) continue;
            String code = t.substring(0, 2), p = t.substring(3).replace('\\', '/');
            // -z 里重命名/复制会在这条后面再跟一条原路径，那不是另一处改动
            if (code.indexOf('R') >= 0 || code.indexOf('C') >= 0) i++;
            m.put(p, code);
        }
        return m;
    }

    /**
     * svn 那一套：{@code svn status <绝对路径…>} 的首列状态码。两个已知的坑都是实测撞过的——
     * 未版本化目录里的文件只回 W155010 警告、不给状态行，所以没出现的要再问一句有没有版本号；
     * 版本号按父目录缓存，同一个新建目录下的 N 个文件只问一次，避免一次操作起 N 个进程。
     * 「没出现在状态里」用 {@code clean}／{@code gone} 两个自造码顶上，回 null 才是命令整体没跑成。
     */
    private static Map<String, String> svnCodes(Path root, List<String> rels, Map<String, String> abs) {
        List<String> cmd = new ArrayList<>(List.of("svn", "--non-interactive", "status"));
        rels.forEach(r -> cmd.add(abs.get(r)));
        ApplyResult st = runProc(cmd, 30);
        if (st.exit() == -1 && st.out().isBlank()) return null;
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : st.out().split("\r?\n")) {
            SvnEntry e = svnEntry(line);
            if (e == null) continue;
            String a = absUnder(root, e.path());
            if (a == null) continue;
            String rel;
            try { rel = root.relativize(Path.of(a)).toString().replace('\\', '/'); } catch (Exception ex) { continue; }
            if (!e.code().isEmpty()) m.put(rel, e.code().substring(0, 1));
        }
        Map<String, Boolean> parentVersioned = new java.util.HashMap<>();
        for (String r : rels) {
            if (m.containsKey(r)) continue;
            String a = abs.get(r);
            if (!Files.isRegularFile(Path.of(a))) { m.put(r, "gone"); continue; }
            Path par = Path.of(a).getParent();
            boolean pv = par == null || cachedRevision(parentVersioned, par.toString());
            m.put(r, pv && hasRevision(a) ? "clean" : "?");
        }
        return m;
    }

    /** 目录有没有版本号的缓存版（同一个目录只问一次 svn info）。 */
    private static boolean cachedRevision(Map<String, Boolean> cache, String dir) {
        Boolean hit = cache.get(dir);
        if (hit == null) { hit = hasRevision(dir); cache.put(dir, hit); }
        return hit;
    }

    /** git 的两列码 → 这一步的结论。raw=null＝命令里没这条路径，只能靠磁盘存在性分「一致」还是「没有」。 */
    private static PathState classifyGit(String rel, String absPath, String raw, boolean exists) {
        if (raw == null) {
            return exists ? new PathState(rel, absPath, "clean", BUCKET_SKIP, "和已提交版本（HEAD）一致，提交它没有改动")
                          : new PathState(rel, absPath, "", BUCKET_SKIP, "磁盘上没有这个文件，git 也没有它的路径记录");
        }
        if ("!!".equals(raw)) {
            return new PathState(rel, absPath, "ignored", BUCKET_SKIP,
                "被 .gitignore 挡住了：平台不会替你改忽略规则，要收进去请自己决定");
        }
        String st = normGit(raw);
        if ("untracked".equals(st)) return new PathState(rel, absPath, st, BUCKET_ADD, "");
        if ("conflict".equals(st)) return new PathState(rel, absPath, st, BUCKET_SKIP, "有未解决的冲突，先解决再提交");
        // {@code AD}＝索引里记了一次新增、盘上文件随后没了。它从没进过 HEAD，所以「提交」这一步交不了它：
        // 要的是撤掉索引里那次登记（git rm --cached），不是提交。列成「可提交」会让人勾一个不存在的文件。
        if (!exists && raw.length() > 0 && raw.charAt(0) == 'A') {
            return new PathState(rel, absPath, st, BUCKET_SKIP,
                "磁盘上已经没有这个文件，而它一次都没提交过：要撤掉的是索引里那次新增登记（git rm --cached），提交这一步交不了它");
        }
        return new PathState(rel, absPath, st, BUCKET_COMMIT, "");
    }

    /**
     * svn 的首列码 → 这一步的结论。{@code ?}＝还没纳入（要先 add）；{@code A}＝已排入待提交（可直接提交）；
     * {@code !}＝丢失但不是「已删除」，svn 自己要求先 {@code svn delete}，这一步不替用户决定。
     */
    private static PathState classifySvn(String rel, String absPath, String code) {
        switch (code) {
            case "gone": return new PathState(rel, absPath, "", BUCKET_SKIP, "磁盘上没有这个文件，svn 也没有它的状态行");
            case "clean": return new PathState(rel, absPath, "clean", BUCKET_SKIP,
                "和已提交版本（BASE）一致，提交它没有改动");
            case "?": return new PathState(rel, absPath, "untracked", BUCKET_ADD, "");
            case "I": return new PathState(rel, absPath, "ignored", BUCKET_SKIP,
                "被 svn 的忽略规则（svn:ignore）挡住了");
            case "!": return new PathState(rel, absPath, "deleted", BUCKET_SKIP,
                "这个文件在 svn 里是「丢失」状态（不是已删除），要先 svn delete 再提交");
            case "C": case "~": return new PathState(rel, absPath, "conflict", BUCKET_SKIP,
                "有未解决的冲突，先在别处解决再提交");
            default: return new PathState(rel, absPath, normSvn(code), BUCKET_COMMIT, "");
        }
    }

    /**
     * 「加入 VCS」：只把勾选里还没纳入版本管理的文件登记进去（{@code git add} / {@code svn add --parents}），
     * 不提交、不推送、不改忽略规则、不碰没勾选的文件。被忽略规则挡住的这里同样不动——
     * 那需要用户自己决定要不要绕过忽略，平台不许替他做这个主。
     *
     * <p>这一步是<b>唯一收目录的口</b>（第五十六批：目录树每一行行尾放了同一枚图标，交的是目录本身）。
     * 目录不是把 {@code rel} 原样递给工具就完事，两家的坑都实测过：
     * ① {@code git add -- 目录} 会把目录里<b>已纳管文件的改动一起暂存</b>（实测：M pack/old.txt 跟着进了索引），
     *    那不是这一枚图标承诺的事，所以 git 这边只交 {@link PathState#kids()} 里那些「还没纳管的」具体文件；
     * ② svn 给整棵还没纳管的目录一条 {@code ?} 就停了（不往里钻），所以那种情况交目录本身、由 svn 自己递归；
     *    目录已纳管、里面有新文件时交的仍是那些新文件。{@code --parents} 管的是父目录还没登记的那一种。
     * ③ 提交那一步照旧逐个文件（{@code git commit -- 目录} 会把整棵树带进一次提交）。
     *
     * <p>路径按 {@link #ADD_CHUNK} 一批一批交：Windows 一条命令行只有 32767 字符，
     * 目录展开后动辄上千条，一批交完再交下一批，前面那批已经进索引了不会白做。
     */
    public static VcsOp add(String repo, List<String> rels) {
        Kind k = kindOf(repo);
        List<PathState> all = inspectPaths(repo, rels, true);
        List<String> toAdd = new ArrayList<>();
        List<PathState> blocked = new ArrayList<>();
        for (PathState p : all) {
            if (!BUCKET_ADD.equals(p.bucket())) { blocked.add(p); continue; }
            if (p.kids().isEmpty()) toAdd.add(p.rel()); else toAdd.addAll(p.kids());
        }
        if (toAdd.isEmpty()) return new VcsOp(repo, k, List.of(), blocked, false, -1, "",
            "勾选里没有「还没纳入版本管理」的文件，这一步没有可加入的（每条的原因列在下面）");
        Path root = Path.of(repo).toAbsolutePath().normalize();
        List<String> done = new ArrayList<>();
        StringBuilder outs = new StringBuilder(), errs = new StringBuilder();
        boolean ok = true;
        int exit = 0;
        for (int i = 0; i < toAdd.size(); i += ADD_CHUNK) {
            List<String> part = new ArrayList<>(toAdd.subList(i, Math.min(toAdd.size(), i + ADD_CHUNK)));
            List<String> cmd;
            if (k == Kind.GIT) {
                cmd = new ArrayList<>(git(repo, "add", "--"));
                cmd.addAll(part);
            } else {
                cmd = new ArrayList<>(List.of("svn", "--non-interactive", "add", "--parents"));
                part.forEach(r -> cmd.add(root.resolve(r).toString()));
            }
            ApplyResult a = runProc(cmd, 120);
            if (!a.ok()) {
                ok = false;
                exit = a.exit();
                if (a.err() != null && !a.err().isBlank()) errs.append(a.err().trim()).append('\n');
            }
            // svn 只知道自己交了哪几条（一条目录能带出下面一叠），进了索引的以它自己念出来的为准
            List<String> landed = k == Kind.GIT ? part : svnAddedLines(a.out(), root);
            done.addAll(landed.isEmpty() ? part : landed);
            if (a.out() != null && !a.out().isBlank()) outs.append(a.out().trim()).append('\n');
        }
        String tool = k == Kind.GIT ? "git add" : "svn add";
        return new VcsOp(repo, k, ok ? distinct(done) : List.of(), blocked, ok, exit, outs.toString(),
            ok ? "" : (errs.toString().isBlank() ? tool + " 没有输出原因（退出码 " + exit + "）" : errs.toString().trim()));
    }

    /** svn 输出里的 {@code A  路径} 那几行 → 仓库根口径的相对路径（读不出来回空表，调用方退回交进去的那批）。 */
    private static List<String> svnAddedLines(String out, Path root) {
        List<String> rels = new ArrayList<>();
        if (out == null) return rels;
        for (String line : out.split("\r?\n")) {
            if (line.length() < 3 || line.charAt(0) != 'A') continue;
            String p = line.substring(1).trim();
            if (p.isEmpty()) continue;
            String under = absUnder(root, p);
            if (under == null) continue;   // 念出来的路径在这个副本外面：不是这一步要报给用户的那些
            rels.add(root.relativize(Path.of(under)).toString().replace('\\', '/'));
        }
        return rels;
    }

    private static List<String> distinct(List<String> in) {
        return new ArrayList<>(new java.util.LinkedHashSet<>(in));
    }

    /** 一次 {@code git add}/{@code svn add} 交多少个路径：命令行上限在这儿，不在勾选数量上限那儿。 */
    private static final int ADD_CHUNK = 80;
    /** 目录那一枚一次最多登记多少个未纳管文件（超过就让用户进子目录分批点，见 {@code classifyDir}）。 */
    private static final int ADD_DIR_CAP = 2000;

    /**
     * 提交勾选的路径（一个仓库一次）。这一步只做「已纳入版本管理、且相对已提交版本有改动」的那些：
     * <b>还没加入 VCS 的文件不会被顺手 add</b>——那是上一步「加入 VCS」的事，用户没点就是没同意
     * （实测过反例：{@code git commit -- <未跟踪文件>} 直接 rc=1 {@code pathspec ... did not match any file(s) known to git}，
     * 一个坏路径会把整批提交顶掉，所以预筛必须在这里做）。
     * 轮不到的路径逐条带原因回出去；一条能提交的都没有时整批不提交并说明为什么。
     * 不 push、不改 user.name/email——身份没配就原话把 git 的错误交回去。
     *
     * @param rels 仓库内相对路径，'/' 分隔；只接收普通文件，目录一律拒绝（避免一次提交把整棵树带上）
     */
    public static VcsOp commit(String repo, List<String> rels, String message) {
        Kind k = kindOf(repo);
        List<PathState> all = inspectPaths(repo, rels);
        List<String> toCommit = new ArrayList<>();
        List<PathState> blocked = new ArrayList<>();
        for (PathState p : all) {
            if (BUCKET_COMMIT.equals(p.bucket())) toCommit.add(p.rel()); else blocked.add(p);
        }
        if (toCommit.isEmpty()) {
            long needAdd = blocked.stream().filter(p -> BUCKET_ADD.equals(p.bucket())).count();
            return new VcsOp(repo, k, List.of(), blocked, false, -1, "", needAdd > 0
                ? "有 " + needAdd + " 个文件还没加入版本管理，先点「加入 VCS」再提交；这一步没有提交任何文件"
                : "没有可提交的文件（要么和已提交版本一致，要么这一步轮不到）；这一步没有提交任何文件");
        }
        if (k == Kind.GIT) return gitCommitPaths(repo, toCommit, message, blocked);
        return svnCommitPaths(repo, toCommit, message, blocked);
    }

    /** git：只把勾选且已纳入的那些路径交给 pathspec，用户另外暂存的内容不会被带进来（实测过）。 */
    private static VcsOp gitCommitPaths(String repo, List<String> rels, String message, List<PathState> blocked) {
        List<String> cmd = new ArrayList<>(git(repo, "commit", "-m", message, "--"));
        cmd.addAll(rels);
        ApplyResult c = runProc(cmd, 180);
        return new VcsOp(repo, Kind.GIT, c.ok() ? rels : List.of(), blocked, c.ok(), c.exit(), c.out(),
            c.ok() ? "" : (c.err().isBlank() ? "git commit 没有输出原因（退出码 " + c.exit() + "）" : c.err().trim()));
    }

    /**
     * svn：勾选文件所在的新建目录必须一起提交（E200009：父目录不在提交里，子文件也提不上去）。
     * 目录目标加 {@code --depth empty}，只把目录本身带进去，不把同目录下没勾选的文件顺走（实测过）。
     * 「这一步只提交已排入的那些」——还没 {@code svn add} 的文件在上一步就已经被挡掉了。
     */
    private static VcsOp svnCommitPaths(String repo, List<String> rels, String message, List<PathState> blocked) {
        Path root;
        try { root = Path.of(repo).toAbsolutePath().normalize(); } catch (Exception e) {
            return new VcsOp(repo, Kind.SVN, List.of(), blocked, false, -1, "", "仓库路径不合法: " + repo);
        }
        Map<String, String> abs = new LinkedHashMap<>();
        rels.forEach(r -> abs.put(r, root.resolve(r).toString()));
        List<String> cmd = new ArrayList<>(List.of("svn", "--non-interactive", "commit"));
        Map<String, String> codes = svnCodes(root, rels, abs);
        java.util.LinkedHashSet<String> newDirs = new java.util.LinkedHashSet<>();
        Set<String> dirChecked = new HashSet<>();
        if (codes != null) {
            for (Map.Entry<String, String> en : codes.entrySet()) {
                if (!"A".equals(en.getValue())) continue;
                Path par = Path.of(abs.get(en.getKey())).getParent();
                while (par != null && par.startsWith(root) && !par.equals(root)) {
                    String ps = par.toString();
                    if (!dirChecked.add(ps)) break;
                    ApplyResult q = runProc(List.of("svn", "--non-interactive", "status", "--depth", "empty", ps), 10);
                    if (!q.out().stripLeading().startsWith("A")) break;
                    newDirs.add(ps);
                    par = par.getParent();
                }
            }
        }
        if (!newDirs.isEmpty()) { cmd.add("--depth"); cmd.add("empty"); }
        cmd.add("-m"); cmd.add(message);
        cmd.addAll(newDirs);
        cmd.addAll(abs.values());
        ApplyResult c = runProc(cmd, 180);
        return new VcsOp(repo, Kind.SVN, c.ok() ? rels : List.of(), blocked, c.ok(), c.exit(),
            maskUrl(c.out()), c.ok() ? ""
                : (c.err().isBlank() ? "svn commit 没有输出原因（退出码 " + c.exit() + "）" : maskUrl(c.err()).trim()));
    }

    /**
     * 推送的结果。{@code command} 是实际执行的那条（地址已抹掉账号段），让用户看得见「推到哪儿」；
     * 没执行成功时它是 null——不能把「打算跑」说成「跑了」。
     */
    public record PushResult(String repo, Kind kind, String branch, String remote, String target,
                             String command, boolean ok, int exit, String out, String err) {}

    /**
     * 把当前分支推到它<b>自己在 git 配置里指着</b>的那个上游：远端名与目标分支都从
     * {@code branch.<分支>.remote} / {@code branch.<分支>.merge} 读，两个有一个是空的就不推——
     * 「用户没配远端」和「平台替他猜一个远端」是两件事，后者会把提交推到不知道哪儿去。
     * 不加 {@code --force}、不加 {@code --set-upstream}、不碰别的分支。
     * svn 没有推送这一步（提交即入库），这句原话也照样回出去，不只进日志。
     */
    public static PushResult push(String repo) {
        Kind k = kindOf(repo);
        if (k == Kind.SVN) return new PushResult(repo, k, null, null, null, null, false, 0, "",
            "svn 提交即入库，没有推送这一步；要把别人的改动拿下来请自己执行 svn update");
        if (k == null) return new PushResult(repo, null, null, null, null, null, false, -1, "",
            "不是 git / svn 仓库根: " + repo);
        String b = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "HEAD"), 10));
        if (b == null || b.isEmpty()) {
            return new PushResult(repo, k, null, null, null, null, false, -1, "", "读不到当前分支（git 命令没跑成）");
        }
        if ("HEAD".equals(b)) {
            return new PushResult(repo, k, b, null, null, null, false, -1, "",
                "现在拿不到分支名（游离 HEAD，或这个分支还没有一次提交）——先切到分支并提交，再推");
        }
        String remote = oneLine(run(git(repo, "config", "--get", "branch." + b + ".remote"), 10));
        String merge = oneLine(run(git(repo, "config", "--get", "branch." + b + ".merge"), 10));
        if (remote == null || merge == null) {
            return new PushResult(repo, k, b, remote, merge, null, false, -1, "",
                "分支 " + b + " 没有配好上游（branch." + b + ".remote / .merge 有一个是空的），"
                + "平台不会替你猜远端地址：要推请自己在仓库里执行 git push <远端> " + b + "（首次可以加 -u 让它记住）");
        }
        ApplyResult p = runProc(git(repo, "push", remote, "HEAD:" + merge), 180);
        return new PushResult(repo, k, b, remote, merge, "git push " + remote + " HEAD:" + merge,
            p.ok(), p.exit(), maskUrl(p.out()),
            p.ok() ? "" : (p.err().isBlank() ? "git push 没有输出原因（退出码 " + p.exit() + "）" : maskUrl(p.err()).trim()));
    }

    /**
     * 「取消 commit」的结果：只处理<b>已提交、还没推送</b>的本地提交（{@code upstream..HEAD}）。
     * {@code commits} 是撤下来的提交数；{@code command} 是实际执行的那条（没执行成功时为 null），
     * 让用户看得见「退回到哪儿」。
     */
    public record UndoResult(String repo, Kind kind, String branch, String upstream, int commits,
                             String command, boolean ok, int exit, String out, String err) {}

    /**
     * 取消本地还没推送的提交：{@code git reset --soft <上游>}。
     *
     * <p>只碰领先上游的那几个提交——已经推上去的提交不在范围内，也不会动别人的提交。
     * {@code --soft} 表示改动不丢：提交撤销后，文件改动全部留在暂存区，可以改说明重新提交，
     * 也可以继续改。没有上游、领先数读不出来、领先 0 个，都明确回原因而不是跑一条猜的命令。
     */
    public static UndoResult undoCommit(String repo) {
        Kind k = kindOf(repo);
        if (k == Kind.SVN) {
            return new UndoResult(repo, k, null, null, 0, null, false, 0, "",
                "svn 提交即入库，没有「取消提交」这一步；这条只处理 git 还没推送的本地提交");
        }
        if (k == null) {
            return new UndoResult(repo, null, null, null, 0, null, false, -1, "", "不是 git / svn 仓库根: " + repo);
        }
        String b = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "HEAD"), 10));
        if (b == null || b.isEmpty() || "HEAD".equals(b)) {
            return new UndoResult(repo, k, b, null, 0, null, false, -1, "",
                "现在拿不到分支名（游离 HEAD，或这个分支还没有提交），没法取消提交");
        }
        String upstream = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"), 10));
        if (upstream == null) {
            return new UndoResult(repo, k, b, null, 0, null, false, -1, "",
                "分支 " + b + " 没有配好上游（或本地还没有跟踪引用），不知道要退回到哪一个提交；"
                    + "平台的「取消 commit」只处理已提交、还没推送的提交");
        }
        String cnt = oneLine(run(git(repo, "rev-list", "--count", "@{u}..HEAD"), 15));
        int n = -1;
        if (cnt != null && cnt.matches("\\d+")) n = Integer.parseInt(cnt);
        if (n < 0) {
            return new UndoResult(repo, k, b, upstream, 0, null, false, -1, "",
                "领先上游的提交数读不出来（git rev-list 没跑成），不敢猜着退");
        }
        if (n == 0) {
            return new UndoResult(repo, k, b, upstream, 0, null, false, -1, "",
                "这个仓库没有已提交、还没推送的提交，不需要取消");
        }
        ApplyResult r = runProc(git(repo, "reset", "--soft", upstream), 60);
        return new UndoResult(repo, k, b, upstream, n,
            "git reset --soft " + upstream, r.ok(), r.exit(), maskUrl(r.out()),
            r.ok() ? "" : (r.err().isBlank() ? "git reset 没有输出原因（退出码 " + r.exit() + "）" : maskUrl(r.err()).trim()));
    }

    /** 一条最近提交：界面只念 {@code subject}，rev/作者/时间是用来认「是不是我要的那一次」。 */
    public record LogEntry(String rev, String author, String when, String subject) {}

    /**
     * 一个节点（仓库根、子目录或单个文件）自己的提交历史，一页。
     *
     * @param repo 这个节点归哪个仓库管；null＝它不在任何 git / svn 仓库里（不是「没有提交」，两者由 {@code note} 分开念）
     * @param more 后面还有没有下一条。多取一条来判，不拿 {@code entries.size()==limit} 猜——历史正好 10 条时
     *             那种猜法会摆一个点下去没反应的「更多」
     */
    public record HistoryPage(String repo, Kind kind, String target, List<LogEntry> entries, boolean more, String note) {}

    /**
     * 读一个节点自己的提交历史（只读，一个字节都不写）。{@code target} 可以是仓库根，也可以是仓库里的
     * 任意目录或单个文件：git 用 {@code -- <相对路径>} 收窄，svn 本来就能按路径查。
     *
     * <p>「路径不在仓库里」「仓库里还没有提交」「命令没跑成」三件事都写进 {@code note}，不许压成同一张空表。
     * 分隔符用 {@code \x1e}（记录）＋ {@code \x1f}（字段）这两个控制字符，换成空格或竖线都会被提交说明本身打断。
     *
     * <p>{@code query} 非空＝只列说明里含这一段文字的提交（界面「按提交内容过滤」）。过滤交给 VCS 自己做，
     * 不在前端挑：前端手里只有当前这一页 10 条，挑出来的「没有匹配」是假的。
     * git 用 {@code -F -i --grep=}：{@code -F} 按普通字符串比，【生产】这种带方括号的说明不会被当成正则；
     * {@code --grep=} 用等号形式，过滤词以 {@code -} 开头时也不会被 git 当成开关。svn 用 {@code --search=}（同样是等号形式）。
     */
    public static HistoryPage historyOf(String target, int limit, int skip, String query) {
        String t = target == null ? "" : target.strip();
        if (t.isEmpty()) return new HistoryPage(null, null, target, List.of(), false, "路径是空的");
        int n = Math.max(1, Math.min(limit, 50));
        int s = Math.max(0, skip);
        String q = clipQuery(query);
        String repo = repoOf(t);
        if (repo == null) {
            return new HistoryPage(null, null, t, List.of(), false,
                "这个路径不在任何 git / svn 仓库里，没有提交历史可看：" + t);
        }
        Kind k = kindOf(repo);
        return k == Kind.SVN ? svnHistory(repo, t, n, s, q) : gitHistory(repo, t, n, s, q);
    }

    /** 过滤词：去首尾空白、掐到 200 字（一条命令行不该被粘进来的整段说明撑爆），没有就回空串。 */
    private static String clipQuery(String query) {
        String q = query == null ? "" : query.strip();
        return q.length() > 200 ? q.substring(0, 200) : q;
    }

    /** git 这一支：{@code --skip} 让 git 自己跳过前几页；多取一条判 {@code more}。 */
    private static HistoryPage gitHistory(String repo, String target, int n, int skip, String q) {
        Path root = Path.of(repo).toAbsolutePath().normalize();
        String rel = "";
        try {
            Path abs = Path.of(target).toAbsolutePath().normalize();
            if (!abs.equals(root)) rel = root.relativize(abs).toString().replace('\\', '/');
        } catch (Exception e) {
            rel = "";   // 路径解析不了就当整仓：宁可多列，也不假装这个节点没历史
        }
        List<String> args = new ArrayList<>(List.of("log", "--skip", String.valueOf(skip), "-n", String.valueOf(n + 1),
            "--pretty=format:%x1e%h%x1f%an%x1f%ad%x1f%s", "--date=format:%Y-%m-%d %H:%M"));
        if (!q.isEmpty()) args.addAll(List.of("-F", "-i", "--grep=" + q));
        if (!rel.isEmpty()) {
            // :(literal) 是必需的：文件名里的 * ? [ 会被 git 当通配符，收窄成别的路径
            args.add("--");
            args.add(":(literal)" + rel);
        }
        ApplyResult r = runProc(gitRo(repo, args.toArray(new String[0])), 20);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new HistoryPage(repo, Kind.GIT, target, List.of(), false,
                "读不到提交记录：" + (why == null ? "git log 没给原因（退出码 " + r.exit() + "）" : why));
        }
        List<LogEntry> all = parseLog(r.out());
        boolean more = all.size() > n;
        List<LogEntry> es = more ? new ArrayList<>(all.subList(0, n)) : all;
        return new HistoryPage(repo, Kind.GIT, target, es, more, emptyNote(es, skip, q, "git log 回的是空"));
    }

    /**
     * svn 的提交历史：走 {@code --xml}，中文说明才不会随控制台代码页变形；{@code -r HEAD:1} 的理由
     * 见这段下面的长注释。svn 没有 {@code --skip}：多取 {@code skip+n+1} 条回来自己切。
     * {@code -l} 是「最多几条」，所以这一页够不够靠多出来的那一条判。
     *
     * <p><b>{@code -r HEAD:1} 不是可选的修饰，是这条命令对不对的关口</b>：不带 {@code -r} 时 svn 默认按
     * 「这个工作副本节点的 BASE 修订号往回走」（BASE:1），BASE 是这片目录上次 update/checkout 停留的版本，
     * 于是比它新的提交——包括用户刚在别处（IDEA、命令行、另一台机器）推上去的那几次——一条都读不到。
     * 实测 E:\workspace\new_xindazhengquan_xc：BASE=162781，界面上就只念到 162615（两个月前），
     * 而当天 10:47/10:55 的两次提交（r165891、r165893）明明在服务器上；同一目标加 {@code -r HEAD:1}
     * 立刻列出这两条。git 那边没有这个坑（{@code git log} 读本地 HEAD，本地提交天然在内），所以只有这一支要钉。
     *
     * <p>{@code --search} 的口径和 git 那支<b>不完全一样</b>，这是 svn 自己的规矩：它同时比对说明、作者、
     * 日期和版本号，git 的 {@code --grep} 只比对说明。所以 svn 仓库里输一个人名也会中——界面那行说明照实写了。
     */
    private static HistoryPage svnHistory(String repo, String target, int n, int skip, String q) {
        List<String> cmd = new ArrayList<>(List.of("svn", "--non-interactive", "log", "--xml",
            "-r", "HEAD:1", "-l", String.valueOf(skip + n + 1)));
        if (!q.isEmpty()) cmd.add("--search=" + q);
        cmd.add(target);
        ApplyResult r = runProc(cmd, 60);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new HistoryPage(repo, Kind.SVN, target, List.of(), false,
                "读不到提交记录：" + (why == null ? "svn log 没给原因（退出码 " + r.exit() + "）" : why));
        }
        List<LogEntry> all = parseSvnLog(r.out());
        boolean more = all.size() > skip + n;
        List<LogEntry> es = skip >= all.size() ? List.of()
            : new ArrayList<>(all.subList(skip, Math.min(all.size(), skip + n)));
        return new HistoryPage(repo, Kind.SVN, target, es, more,
            emptyNote(es, skip, q, "svn log 没回任何一条（这条路径在服务器上一次提交都没有，或服务器连不上）"));
    }

    /** 空结果分两种：第一页就空＝这个节点还没有提交；skip>0 还空＝后面没有了。带着过滤词时要说清是「没匹配上」。 */
    private static String emptyNote(List<LogEntry> es, int skip, String q, String firstPageWhy) {
        if (!es.isEmpty()) return null;
        if (!q.isEmpty()) {
            return skip > 0 ? "没有更多匹配的了：过滤「" + q + "」的就这些"
                : "没有过滤得出来的提交：说明里不含「" + q + "」";
        }
        return skip > 0 ? "没有更多了：这个节点的提交记录就到这里" : "这个节点还没有提交过（" + firstPageWhy + "）";
    }

    /** 解析 {@code %x1e/%x1f} 分隔的 git log 输出；字段不全的记录跳过。 */
    private static List<LogEntry> parseLog(String out) {
        List<LogEntry> es = new ArrayList<>();
        for (String rec : out.split("\u001e")) {
            if (rec.isBlank()) continue;
            String[] f = rec.split("\u001f", -1);
            if (f.length < 4) continue;
            String s = oneLine(f[3]);
            es.add(new LogEntry(f[0].trim(), f[1].trim(), f[2].trim(), s == null ? "（这条没有说明）" : clipLine(s, 200)));
        }
        return es;
    }

    /**
     * 把 {@code svn log --xml} 的正文解析成提交清单：只要标题行（msg 首行），时间只留到分钟。
     * 标签缺失时回空串（不编一个值出来）。
     */
    private static List<LogEntry> parseSvnLog(String out) {
        List<LogEntry> es = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            "<logentry\\s+revision=\"([^\"]*)\">([\\s\\S]*?)</logentry>").matcher(out);
        while (m.find()) {
            String author = xmlText(m.group(2), "author");
            String date = xmlText(m.group(2), "date");
            String msg = xmlText(m.group(2), "msg");
            es.add(new LogEntry(m.group(1), author.isEmpty() ? "（未记作者）" : author,
                date.length() >= 16 ? date.substring(0, 10) + " " + date.substring(11, 16) : date,
                msg.isEmpty() ? "（这条没有说明）" : clipLine(msg.split("\r?\n", 2)[0], 200)));
        }
        return es;
    }

    /** 从 svn 的 --xml 片段里取一个标签的正文并反转义；标签缺失回空串（不编一个值出来）。 */
    private static String xmlText(String block, String tag) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            "<" + tag + ">([\\s\\S]*?)</" + tag + ">").matcher(block);
        if (!m.find()) return "";
        return m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&").trim();
    }

    private static String clipLine(String s, int cap) {
        return s.length() <= cap ? s : s.substring(0, cap) + "…";
    }

    /* ---------- 跨提交按文件汇总 ----------
       同一个需求分几次提交、同一个文件反复出现时，逐条点开提交看不出「这个需求一共动了哪些文件」。
       这一条把匹配过滤词的提交一次读完（git 一条 log、svn 一条 log），按文件去重：每个文件只留
       最新那次命中的状态与版本号，另记最早那次命中（累计对比的左端）与命中次数。
       纯只读：不 checkout、不写盘，也不缓存——历史随提交变，缓存只会念旧。 */

    /**
     * 汇总清单里的一个文件。
     *
     * @param hits      匹配到的提交里这个文件被改过几次（反复提交的那几次都算）
     * @param latestRev 最新那次命中的版本号；{@code firstRev} 是最早那次命中的版本号
     * @param adds      命中各次的增删行合计；数不出来（svn、二进制、改名、有一次缺数）为 null，
     *                  不拿「其中几次的和」冒充合计
     */
    public record FileHit(String rel, String abs, String oldRel, String status, int hits,
                          String latestRev, String latestWhen, String latestAuthor, String latestSubject,
                          String firstRev, Integer adds, Integer dels, boolean binary) {}

    /**
     * 一个节点跨提交的文件汇总。
     *
     * @param commits   实际汇总了多少次提交（截断之后的数）
     * @param truncated 匹配的提交超过上限、只算了最近这些——「算了一部分」不许念成「全部」
     */
    public record HistoryFiles(String repo, Kind kind, String target, String query, int commits,
                               boolean truncated, List<FileHit> files, String note) {}

    /** 一次汇总最多读多少次提交：一条命令的输出与耗时都在这里封顶，超了如实报截断。 */
    private static final int HIST_FILES_CAP = 200;
    /** 汇总清单最多列多少个文件。 */
    private static final int HIST_FILES_MAX = 2000;

    /**
     * 读一个节点跨提交的文件汇总（只读）。{@code query} 的口径与 {@link #historyOf} 完全一致：
     * git 只比对提交说明，svn 的 {@code --search} 连作者、日期、版本号一起比对。
     * 汇总的是<b>匹配到的全部提交</b>（封顶 {@link #HIST_FILES_CAP} 次），不是界面当前那一页。
     */
    public static HistoryFiles historyFilesOf(String target, String query, int limit) {
        String t = target == null ? "" : target.strip();
        if (t.isEmpty()) return new HistoryFiles(null, null, target, query, 0, false, List.of(), "路径是空的");
        String repo = repoOf(t);
        if (repo == null) {
            return new HistoryFiles(null, null, t, query, 0, false, List.of(),
                "这个路径不在任何 git / svn 仓库里，没有提交历史可汇总：" + t);
        }
        int cap = Math.max(1, Math.min(limit <= 0 ? HIST_FILES_CAP : limit, 500));
        String q = clipQuery(query);
        Kind k = kindOf(repo);
        return k == Kind.SVN ? svnHistoryFiles(repo, t, q, cap) : gitHistoryFiles(repo, t, q, cap);
    }

    /** 一次提交＋它改到的文件（汇总用的中间形状；abs 由汇总那一步按仓库根统一算）。 */
    private record RevFiles(String rev, String author, String when, String subject, List<CommitFile> files) {}

    /**
     * git 这一支：<b>一条</b> {@code log --raw --numstat} 同时拿到状态、改名前路径与增删行数
     * （实测 {@code --name-status --numstat} 一起给时 git 只输出前者，{@code --raw --numstat} 才两样都有）。
     * 命令条数与文件数无关：几百个文件也是这一条，不是每个文件各问一次。
     */
    private static HistoryFiles gitHistoryFiles(String repo, String target, String q, int cap) {
        Path root = Path.of(repo).toAbsolutePath().normalize();
        String rel = "";
        try {
            Path abs = Path.of(target).toAbsolutePath().normalize();
            if (!abs.equals(root)) rel = root.relativize(abs).toString().replace('\\', '/');
        } catch (Exception e) {
            rel = "";   // 路径解析不了就当整仓：宁可多列，也不假装这个节点没历史
        }
        List<String> args = new ArrayList<>(List.of("log", "-n", String.valueOf(cap + 1), "--first-parent",
            "--raw", "--numstat", "-M", "--pretty=format:%x1e%h%x1f%an%x1f%ad%x1f%s",
            "--date=format:%Y-%m-%d %H:%M"));
        if (!q.isEmpty()) args.addAll(List.of("-F", "-i", "--grep=" + q));
        if (!rel.isEmpty()) {
            args.add("--");
            args.add(":(literal)" + rel);
        }
        ApplyResult r = runProc(gitRo(repo, args.toArray(new String[0])), 40);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new HistoryFiles(repo, Kind.GIT, target, q, 0, false, List.of(),
                "读不到提交记录：" + (why == null ? "git log 没给原因（退出码 " + r.exit() + "）" : why));
        }
        List<RevFiles> revs = parseRawLog(r.out());
        boolean truncated = revs.size() > cap;
        if (truncated) revs = new ArrayList<>(revs.subList(0, cap));
        return aggregateFiles(repo, Kind.GIT, target, q, revs, truncated);
    }

    /**
     * svn 这一支：一条 {@code log --xml -v --search} 拿到每次提交改到的路径与动作。
     * svn 数不出增删行数（这一支的 {@code adds}/{@code dels} 一律 null，界面据此不显示 +N/−N）。
     * {@code -r HEAD:1} 的理由见 {@link #svnHistory}：不带它只能读到工作副本 BASE 往回的那一段。
     */
    private static HistoryFiles svnHistoryFiles(String repo, String target, String q, int cap) {
        List<String> cmd = new ArrayList<>(List.of("svn", "--non-interactive", "log", "--xml", "-v",
            "-r", "HEAD:1", "-l", String.valueOf(cap + 1)));
        if (!q.isEmpty()) cmd.add("--search=" + q);
        cmd.add(target);
        ApplyResult r = runProc(cmd, 90);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new HistoryFiles(repo, Kind.SVN, target, q, 0, false, List.of(),
                "读不到提交记录：" + (why == null ? "svn log 没给原因（退出码 " + r.exit() + "）" : why));
        }
        String urlPath = svnUrlPath(repo);
        if (urlPath == null) {
            return new HistoryFiles(repo, Kind.SVN, target, q, 0, false, List.of(),
                "读不到这个 svn 工作副本在仓库里的路径，没法把提交里的路径折回本地相对路径。");
        }
        List<RevFiles> revs = new ArrayList<>();
        int outside = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            "<logentry\\s+revision=\"([^\"]*)\">([\\s\\S]*?)</logentry>").matcher(r.out());
        while (m.find()) {
            String block = m.group(2);
            String author = xmlText(block, "author");
            String date = xmlText(block, "date");
            String msg = xmlText(block, "msg");
            List<CommitFile> files = new ArrayList<>();
            java.util.regex.Matcher pm = java.util.regex.Pattern.compile(
                "<path\\s+([^>]*)>([\\s\\S]*?)</path>").matcher(block);
            while (pm.find()) {
                String attrs = pm.group(1);
                String repoPath = pm.group(2).trim();
                if (repoPath.isEmpty() || !attrs.contains("kind=\"file\"")) continue;
                String rel = underUrl(urlPath, repoPath);
                if (rel == null || rel.isEmpty()) { outside++; continue; }
                String action = attr(attrs, "action");
                String status = "A".equals(action) ? "added" : "D".equals(action) ? "deleted"
                    : "R".equals(action) ? "renamed" : "modified";
                String oldRel = null;
                String cp = attr(attrs, "copyfrom-path");
                if ("R".equals(action) && cp != null) oldRel = underUrl(urlPath, cp);
                files.add(new CommitFile(rel, null, oldRel, status, null, null, false));
            }
            revs.add(new RevFiles(m.group(1), author.isEmpty() ? "（未记作者）" : author,
                date.length() >= 16 ? date.substring(0, 10) + " " + date.substring(11, 16) : date,
                msg.isEmpty() ? "（这条没有说明）" : clipLine(msg.split("\r?\n", 2)[0], 200), files));
        }
        boolean truncated = revs.size() > cap;
        if (truncated) revs = new ArrayList<>(revs.subList(0, cap));
        HistoryFiles hf = aggregateFiles(repo, Kind.SVN, target, q, revs, truncated);
        if (outside == 0) return hf;
        String n = "这些提交里还改了工作副本之外的 " + outside + " 个路径，不在这里列（它们不在当前工作副本里）。";
        return new HistoryFiles(hf.repo(), hf.kind(), hf.target(), hf.query(), hf.commits(), hf.truncated(),
            hf.files(), hf.note() == null ? n : hf.note() + " " + n);
    }

    /**
     * 解析 {@code log --raw --numstat} 的输出：{@code \x1e} 分提交，提交内首行是 {@code \x1f} 分的头字段，
     * 之后以 {@code :} 开头的是 raw 行（状态＋路径），其余是 numstat 行（增删行＋路径）。
     * 两者靠首字符分开，不靠行序——git 换个输出顺序也不会把行数读成状态。
     */
    private static List<RevFiles> parseRawLog(String out) {
        List<RevFiles> revs = new ArrayList<>();
        for (String rec : out.split("\u001e")) {
            if (rec.isBlank()) continue;
            String[] lines = rec.split("\r?\n", -1);
            String[] h = lines[0].split("\u001f", -1);
            if (h.length < 4) continue;
            Map<String, int[]> counts = new LinkedHashMap<>();
            List<String[]> raws = new ArrayList<>();
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isBlank()) continue;
                if (line.charAt(0) == ':') { raws.add(line.split("\t", -1)); continue; }
                String[] f = line.split("\t", -1);
                if (f.length < 3) continue;
                int a = f[0].matches("\\d+") ? Integer.parseInt(f[0]) : -1;
                int d = f[1].matches("\\d+") ? Integer.parseInt(f[1]) : -1;
                counts.put(unquoteGitPath(f[2]), new int[] {a, d});
            }
            List<CommitFile> files = new ArrayList<>();
            for (String[] f : raws) {
                if (f.length < 2) continue;
                int sp = f[0].lastIndexOf(' ');
                if (sp < 0 || sp + 1 >= f[0].length()) continue;
                char code = f[0].charAt(sp + 1);      // M / A / D / R100 / C075：只认首字母
                String oldRel = null, rel;
                if (code == 'R' || code == 'C') {
                    if (f.length < 3) continue;
                    oldRel = unquoteGitPath(f[1]);
                    rel = unquoteGitPath(f[2]);
                } else {
                    rel = unquoteGitPath(f[1]);
                }
                if (rel.isEmpty()) continue;
                String status = code == 'A' ? "added" : code == 'D' ? "deleted"
                    : code == 'R' ? "renamed" : "modified";
                Integer adds = null, dels = null;
                boolean binary = false;
                int[] c = counts.get(rel);
                if (c != null) {
                    if (c[0] < 0 || c[1] < 0) binary = true;
                    else if (!"renamed".equals(status)) { adds = c[0]; dels = c[1]; }
                }
                files.add(new CommitFile(rel, null, oldRel, status, adds, dels, binary));
            }
            String s = oneLine(h[3]);
            revs.add(new RevFiles(h[0].trim(), h[1].trim(), h[2].trim(),
                s == null ? "（这条没有说明）" : clipLine(s, 200), files));
        }
        return revs;
    }

    /** 汇总中途的一个文件（可变）：命中次数与增删行要一路累加，落进 {@link FileHit} 时才定稿。 */
    private static final class Hit {
        String rel, abs, oldRel, status, latestRev, latestWhen, latestAuthor, latestSubject, firstRev;
        int hits, latestIdx, adds, dels;
        boolean binary, partial;
    }

    /**
     * 按文件去重：{@code revs} 是最新→最旧，所以一个文件第一次被看到的那次就是「最新命中」，
     * 最后一次写到的 {@code firstRev} 就是「最早命中」。改名的时候把旧路径那一条并进新路径
     * （旧路径最新那次比改名还新时不并——那是改名之后又建起来的同名文件，不是同一个）。
     */
    private static HistoryFiles aggregateFiles(String repo, Kind kind, String target, String q,
                                               List<RevFiles> revs, boolean truncated) {
        Path root = Path.of(repo).toAbsolutePath().normalize();
        Map<String, Hit> byPath = new LinkedHashMap<>();
        for (int i = 0; i < revs.size(); i++) {
            RevFiles rv = revs.get(i);
            for (CommitFile f : rv.files()) {
                Hit h = byPath.get(f.rel());
                if (h == null) {
                    h = new Hit();
                    h.rel = f.rel();
                    try { h.abs = root.resolve(f.rel()).toString(); } catch (Exception e) { h.abs = f.rel(); }
                    h.latestRev = rv.rev();
                    h.latestWhen = rv.when();
                    h.latestAuthor = rv.author();
                    h.latestSubject = rv.subject();
                    h.latestIdx = i;
                    h.status = f.status();
                    h.oldRel = f.oldRel();
                    byPath.put(f.rel(), h);
                }
                h.hits++;
                h.firstRev = rv.rev();
                if (f.binary()) h.binary = true;
                if (f.adds() == null || f.dels() == null) h.partial = true;
                else { h.adds += f.adds(); h.dels += f.dels(); }
            }
        }
        boolean merged = true;
        while (merged) {
            merged = false;
            for (Hit h : new ArrayList<>(byPath.values())) {
                if (byPath.get(h.rel) != h || h.oldRel == null || h.oldRel.equals(h.rel)) continue;
                Hit old = byPath.get(h.oldRel);
                if (old == null || old.latestIdx <= h.latestIdx) continue;
                h.hits += old.hits;
                h.firstRev = old.firstRev;
                h.adds += old.adds;
                h.dels += old.dels;
                h.binary |= old.binary;
                h.partial |= old.partial;
                h.oldRel = old.oldRel != null ? old.oldRel : old.rel;
                byPath.remove(old.rel);
                merged = true;
            }
        }
        List<String> notes = new ArrayList<>();
        List<FileHit> files = new ArrayList<>();
        for (Hit h : byPath.values()) {
            if (files.size() >= HIST_FILES_MAX) {
                notes.add("去重后的文件超过 " + HIST_FILES_MAX + " 个，只列了前 " + HIST_FILES_MAX + " 个。");
                break;
            }
            boolean noNum = h.binary || h.partial || "renamed".equals(h.status);
            files.add(new FileHit(h.rel, h.abs, h.oldRel, h.status, h.hits, h.latestRev, h.latestWhen,
                h.latestAuthor, h.latestSubject, h.firstRev,
                noNum ? null : h.adds, noNum ? null : h.dels, h.binary));
        }
        if (revs.isEmpty()) {
            notes.add(q.isEmpty() ? "这个节点还没有提交过，没有可汇总的文件。"
                : "没有过滤得出来的提交：说明里不含「" + q + "」");
        } else if (files.isEmpty()) {
            notes.add("匹配到的 " + revs.size() + " 次提交里没有可列的文件改动"
                + "（空提交，或改动全来自被合进来的分支）。");
        }
        if (truncated) {
            notes.add("匹配的提交超过 " + revs.size() + " 次，只汇总了最近 " + revs.size()
                + " 次（更早的没算进来）。");
        }
        return new HistoryFiles(repo, kind, target, q, revs.size(), truncated, files,
            notes.isEmpty() ? null : String.join(" ", notes));
    }

    /* ---------- 一次提交改了什么（第四十八批） ----------
       历史小弹屏里点一条记录，要能当场看到这次提交改到哪些文件、每个文件加删几行，再点进去看那一版的两栏对比。
       这是一条纯只读的路：git 只跑 log/show/diff，svn 只跑 log/info/diff/cat，不 checkout、不 update、不写盘。 */

    /**
     * 一次提交里的一个文件。
     *
     * @param abs   本地绝对路径（删除的文件也照样给：它现在不在盘上，但这个路径仍是仓库里的那一个）
     * @param oldRel 改名/复制前的仓库内相对路径；没有改名时为 null（不拿空串冒充「改名前叫空」）
     * @param adds   git 能数出来时是真数；svn 与二进制改动为 null——界面据此不显示 +N/−N，而不是显示成 0
     */
    public record CommitFile(String rel, String abs, String oldRel, String status, Integer adds, Integer dels,
                             boolean binary) {}

    /**
     * 一次提交的明细。{@code files} 为空时必须由 {@code note} 说清是「这次提交没改文件」「合并提交」还是「顺序号不合法」。
     *
     * @param rev git 是提交 hash，svn 是修订号（不带前缀 r）
     */
    public record CommitDetail(String repo, Kind kind, String target, String rev, String author, String when,
                               String subject, List<CommitFile> files, String note) {}

    /** 读一次提交改了哪些文件。只读。 */
    public static CommitDetail commitOf(String target, String rev) {
        String t = target == null ? "" : target.strip();
        if (t.isEmpty()) return new CommitDetail(null, null, target, rev, null, null, null, List.of(), "路径是空的");
        String repo = repoOf(t);
        if (repo == null) {
            return new CommitDetail(null, null, t, rev, null, null, null, List.of(),
                "这个路径不在任何 git / svn 仓库里，看不到提交明细：" + t);
        }
        Kind k = kindOf(repo);
        String r = safeRev(k, rev);
        if (r == null) {
            return new CommitDetail(repo, k, t, rev, null, null, null, List.of(),
                "版本号不合法（只认 git 的十六进制 hash 或 svn 的修订号）：" + (rev == null ? "空" : rev));
        }
        return k == Kind.SVN ? svnCommit(repo, t, r) : gitCommit(repo, t, r);
    }

    /** 提交号只认两种形状；其余一律不交给 git/svn——像 {@code --output=...} 这种参数会从「版本号」的位置溜进去。 */
    private static String safeRev(Kind k, String raw) {
        String r = raw == null ? "" : raw.trim();
        if (k == Kind.SVN) {
            String n = (r.startsWith("r") || r.startsWith("R")) ? r.substring(1) : r;
            return n.matches("\\d{1,12}") ? n : null;
        }
        return r.matches("[0-9a-fA-F]{4,40}") ? r : null;
    }

    /** git 这一支：{@code --name-status} 认路径与状态，{@code --numstat} 数增删行，两件分开跑再按路径拼。 */
    private static CommitDetail gitCommit(String repo, String target, String rev) {
        ApplyResult ns = runProc(gitRo(repo, "show", "--format=", "--name-status", "-M", "--first-parent", rev), 20);
        if (!ns.ok()) {
            String why = oneLine(ns.err().isBlank() ? ns.out() : ns.err());
            return new CommitDetail(repo, Kind.GIT, target, rev, null, null, null, List.of(),
                "读不到这次提交的明细：" + (why == null ? "git show 没给原因（退出码 " + ns.exit() + "）" : why));
        }
        // --no-renames：改名在 numstat 里会写成「old => new」，拿它去对 name-status 的路径对不上；
        // 关掉之后改名被拆成「删旧 + 增新」，新路径这一条正好给出这个文件的总行数。
        ApplyResult num = runProc(gitRo(repo, "show", "--format=", "--numstat", "--no-renames",
            "--first-parent", rev), 20);
        Map<String, int[]> counts = parseNumstat(num.ok() ? num.out() : "");
        ApplyResult hd = runProc(gitRo(repo, "show", "-s", "--format=%an%x1f%ad%x1f%s",
            "--date=format:%Y-%m-%d %H:%M", rev), 10);
        String author = null, when = null, subject = null;
        if (hd.ok()) {
            String[] f = hd.out().split("\u001f", -1);
            if (f.length >= 3) {
                author = f[0].trim();
                when = f[1].trim();
                String s = oneLine(f[2]);
                subject = s == null ? null : clipLine(s, 200);
            }
        }
        Path root = Path.of(repo).toAbsolutePath().normalize();
        List<CommitFile> files = new ArrayList<>();
        for (String line : ns.out().split("\r?\n")) {
            if (line.isBlank()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 2) continue;
            char code = f[0].isEmpty() ? 'M' : f[0].charAt(0);
            String oldRel = null, rel;
            if (code == 'R' || code == 'C') {
                if (f.length < 3) continue;
                oldRel = unquoteGitPath(f[1]);
                rel = unquoteGitPath(f[2]);
            } else {
                rel = unquoteGitPath(f[1]);
            }
            if (rel.isEmpty()) continue;
            String status = code == 'A' ? "added" : code == 'D' ? "deleted"
                : code == 'R' ? "renamed" : "modified";
            Integer adds = null, dels = null;
            boolean binary = false;
            int[] c = counts.get(rel);
            if (c != null) {
                if (c[0] < 0 || c[1] < 0) binary = true;
                else if (!"renamed".equals(status)) { adds = c[0]; dels = c[1]; }
            }
            String abs;
            try { abs = root.resolve(rel).toString(); } catch (Exception e) { abs = rel; }
            files.add(new CommitFile(rel, abs, oldRel, status, adds, dels, binary));
        }
        String note = files.isEmpty()
            ? "这次提交没有改任何文件（空提交），或它是一次合并提交、改动全来自被合进来的分支。" : null;
        return new CommitDetail(repo, Kind.GIT, target, rev, author, when, subject, files, note);
    }

    /** git 对带引号/反斜杠的路径会加一层引号；这里还原成真路径（{@code core.quotepath=false} 只管中文不再转义）。 */
    private static String unquoteGitPath(String s) {
        String v = s == null ? "" : s.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return v;
    }

    /** numstat：{@code adds\tdels\t路径}；二进制是 {@code -\t-\t路径}，用 -1 记下来（0 行改动是另一件事）。 */
    private static Map<String, int[]> parseNumstat(String out) {
        Map<String, int[]> m = new LinkedHashMap<>();
        for (String line : out.split("\r?\n")) {
            if (line.isBlank()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 3) continue;
            int a = f[0].matches("\\d+") ? Integer.parseInt(f[0]) : -1;
            int d = f[1].matches("\\d+") ? Integer.parseInt(f[1]) : -1;
            m.put(unquoteGitPath(f[2]), new int[] {a, d});
        }
        return m;
    }

    /**
     * svn 这一支：一次 {@code svn log -v --xml -r REV} 同时拿到作者/时间/说明与改动路径。
     * 服务器回的是「仓库绝对路径」，这里按工作副本的 URL 前缀折回本地相对路径；不在这个前缀下的
     * （同一次提交里改到别处的路径）不硬塞进清单，另起一句说明有几个。
     */
    private static CommitDetail svnCommit(String repo, String target, String rev) {
        ApplyResult r = runProc(List.of("svn", "--non-interactive", "log", "--xml", "-v", "-r", rev, repo), 60);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new CommitDetail(repo, Kind.SVN, target, rev, null, null, null, List.of(),
                "读不到这次提交的明细：" + (why == null ? "svn log 没给原因（退出码 " + r.exit() + "）" : why));
        }
        String author = xmlText(r.out(), "author");
        String date = xmlText(r.out(), "date");
        String msg = xmlText(r.out(), "msg");
        String urlPath = svnUrlPath(repo);
        Path root = Path.of(repo).toAbsolutePath().normalize();
        List<CommitFile> files = new ArrayList<>();
        int outside = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<path\\s+([^>]*)>([\\s\\S]*?)</path>").matcher(r.out());
        while (m.find()) {
            String attrs = m.group(1);
            String repoPath = m.group(2).trim();
            if (repoPath.isEmpty()) continue;
            if (!attrs.contains("kind=\"file\"")) continue;          // 只看文件；目录本身没有正文可比
            String rel = urlPath == null ? null : underUrl(urlPath, repoPath);
            if (rel == null || rel.isEmpty()) { outside++; continue; }
            String action = attr(attrs, "action");
            String status = "A".equals(action) ? "added" : "D".equals(action) ? "deleted"
                : "R".equals(action) ? "renamed" : "modified";
            String oldRel = null;
            String cp = attr(attrs, "copyfrom-path");
            if ("R".equals(action) && cp != null && urlPath != null) oldRel = underUrl(urlPath, cp);
            String abs;
            try { abs = root.resolve(rel).toString(); } catch (Exception e) { abs = rel; }
            files.add(new CommitFile(rel, abs, oldRel, status, null, null, false));
        }
        String note = null;
        if (files.isEmpty()) {
            note = outside > 0
                ? "这次提交只改了工作副本之外的 " + outside + " 个路径，这里没有可列的文件。"
                : "这次提交没有改任何文件（空提交）。";
        } else if (outside > 0) {
            note = "这次提交还改了工作副本之外的 " + outside + " 个路径，那些不在这里列（它们不在当前工作副本里）。";
        }
        return new CommitDetail(repo, Kind.SVN, target, rev,
            author.isEmpty() ? null : author,
            date.length() >= 16 ? date.substring(0, 10) + " " + date.substring(11, 16) : (date.isEmpty() ? null : date),
            msg.isEmpty() ? null : clipLine(msg.split("\r?\n", 2)[0], 200), files, note);
    }

    /** 工作副本的仓库 URL（svn info 原话，百分号编码原样保留）；读不到回 null。 */
    private static String svnUrl(String repo) {
        String url = oneLine(run(List.of("svn", "--non-interactive", "info", "--show-item", "url", repo), 15));
        return url == null || url.isEmpty() ? null : url;
    }

    /**
     * 工作副本在「仓库里的绝对路径」（以 {@code /} 开头），与 {@code svn log -v --xml} 给的 {@code <path>} 同一口径。
     *
     * <p>不能直接拿 {@code svn info url} 的路径来比：仓库 URL 前面常有多一级项目路径
     * （例：{@code .../svn/Securities-Dev/2.Trunk/Standard_Edition/unifiedvideovisit}，而 log 里的
     * 路径从仓库根 {@code /2.Trunk/...} 起算）。拿整条 URL 路径去比前缀，所有路径都会被判成「不在工作副本里」，
     * 点开提交只剩一句「改了工作副本之外的路径」。所以先按 {@code repos-root-url} 把仓库根那截减掉。
     */
    private static String svnUrlPath(String repo) {
        String url = svnUrl(repo);
        String rootUrl = oneLine(run(List.of("svn", "--non-interactive", "info",
            "--show-item", "repos-root-url", repo), 15));
        if (url == null || rootUrl == null || rootUrl.isEmpty()) return null;
        String urlPath = percentDecode(urlPathOf(url));
        String rootPath = percentDecode(urlPathOf(rootUrl));
        if (!urlPath.startsWith(rootPath)) return null;
        String p = urlPath.substring(rootPath.length());
        return p.isEmpty() ? "/" : p;
    }

    /** URL 里 {@code scheme://host} 之后的那一段（不做解码）。 */
    private static String urlPathOf(String url) {
        int scheme = url.indexOf("://");
        int start = scheme < 0 ? 0 : url.indexOf('/', scheme + 3);
        return start < 0 ? "" : url.substring(start);
    }

    /** 仓库绝对路径 {@code /trunk/sub/a.txt} 在 {@code /trunk} 之下时回 {@code sub/a.txt}；不在其下回 null。 */
    private static String underUrl(String urlPath, String repoPath) {
        String p = repoPath.replace('\\', '/');
        String base = urlPath.endsWith("/") ? urlPath.substring(0, urlPath.length() - 1) : urlPath;
        if (!p.equals(base) && !p.startsWith(base + "/")) return null;
        String rel = p.length() == base.length() ? "" : p.substring(base.length() + 1);
        return rel;
    }

    /** 取一个属性值（xml 里的 {@code key="value"}）；没有这个属性回 null。 */
    private static String attr(String attrs, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
            java.util.regex.Pattern.quote(key) + "=\"([^\"]*)\"").matcher(attrs);
        return m.find() ? m.group(1) : null;
    }

    /** URL 路径的百分号解码。不用 URLDecoder：它会把路径里的 {@code +} 也当成空格。 */
    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        StringBuilder plain = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()
                && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                bos.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                i += 2;
                continue;
            }
            if (bos.size() > 0) { plain.append(decode(bos.toByteArray())); bos.reset(); }
            plain.append(c);
        }
        if (bos.size() > 0) plain.append(decode(bos.toByteArray()));
        return plain.toString();
    }

    /**
     * 这一次提交里某个文件的两栏对比：左＝它在这一版之前的正文，右＝这一版之后的正文（由这次提交的 patch 重建）。
     * 形状与 {@link #diffOf} 一致，界面复用同一个全文对比弹层。
     *
     * <p>git 用 {@code show -m --first-parent}：普通提交就是跟唯一那个父提交比，合并提交跟第一个父提交比
     * （不这样写，合并提交的 patch 是空的，用户点开只会看到「没有改动」这种假话）。
     * svn 用 URL 取 diff/cat：工作副本里被删掉的文件在本地已经没有了，只有 URL 这一条路还读得到。
     */
    public static FileDiff commitDiffOf(String rawPath, String rev) {
        return commitDiffOf(rawPath, rev, null);
    }

    public static FileDiff commitDiffOf(String rawPath, String rev, String from) {
        return commitDiffOf(rawPath, rev, from, false);
    }

    /**
     * 同上，另给一个起点 {@code from}＝「累计改动」口径：左＝{@code from} 这次提交<b>之前</b>那一版，
     * 右＝{@code rev} 这一版，中间反复提交的改动合成一份（跨提交文件汇总里点一个文件走的就是这一支）。
     *
     * <p>{@code from} 为空时与两参版本完全一致（老的「看单次提交」调用方不受影响）。
     * 区间对比是<b>两版之间</b>的对比：区间里若有不匹配过滤词的提交，它们的改动也在这份对比里——
     * 这句话由界面恒显，后端不假装「只含命中的那几次」。
     *
     * <p>区间这一支先问一次 {@code diff --name-status}（只有路径与状态、没有正文，输出很小）定下这个文件
     * 在区间里到底是新增、删除还是改名：改名的时候旧路径不在过滤集里 git 就 pair 不上，会把整份正文当新增，
     * 于是界面说出「这个需求开始前还没有这份文件」这种假话。先认清状态再取 patch，就不会编这一句。
     */
    public static FileDiff commitDiffOf(String rawPath, String rev, String from, boolean exactLeft) {
        List<String> notes = new ArrayList<>();
        if (rawPath == null || rawPath.isBlank()) return null;
        Path abs;
        try { abs = Path.of(rawPath).toAbsolutePath().normalize(); } catch (Exception e) { return null; }
        String repo = repoOf(abs.toString());
        if (repo == null) {
            return new FileDiff(abs.toString(), null, null, null, "", false, false,
                "", null, null, null, List.of("这个文件不在任何 git / svn 仓库里，没有哪一版提交可看。"));
        }
        Kind k = kindOf(repo);
        Path root = Path.of(repo).toAbsolutePath().normalize();
        String rel;
        try { rel = root.relativize(abs).toString().replace('\\', '/'); }
        catch (Exception e) { rel = abs.getFileName() == null ? "" : abs.getFileName().toString(); }
        String r = safeRev(k, rev);
        if (r == null) {
            return new FileDiff(abs.toString(), repo, k, rel, "", false, false, "", null, null, null,
                List.of("版本号不合法（只认 git 的十六进制 hash 或 svn 的修订号）：" + (rev == null ? "空" : rev)));
        }
        boolean range = from != null && !from.isBlank();
        String f = range ? safeRev(k, from) : null;
        if (range && f == null) {
            return new FileDiff(abs.toString(), repo, k, rel, "", false, false, "", null, null, null,
                List.of("累计对比的起点版本号不合法（只认 git 的十六进制 hash 或 svn 的修订号）：" + from));
        }
        String patch = null, before = null, beforeSource = null, baseline = null;
        String rangeStatus = null;
        boolean binary = false;
        if (k == Kind.GIT) {
            // exactLeft＝「任意两版」精确对比（第六十批）：左端就是 from 版本身，不是它的上一版——
            // 累计档（exactLeft=false）的 left 永远是 from^，那是"从 from 那次之前到现在"的合成视图，
            // 拿它当「A 版 vs B 版」会说谎（A 版自己的改动会被算进左边）。
            String left = range ? (exactLeft ? f : f + "^") : r + "^";
            String oldRel = null;
            boolean leftMissing = false;
            if (range) {
                ApplyResult lp = runProc(gitRo(repo, "rev-parse", "--verify", "--quiet", left + "^{commit}"), 10);
                if (!lp.ok()) {
                    leftMissing = true;
                    if (!exactLeft) {
                        String empty = emptyTree(repo);
                        if (empty != null) left = empty;
                        else notes.add("取不到仓库空树，无法从第一次提交之前计算累计改动。");
                    }
                }
            }
            if (range) {
                ApplyResult ns = runProc(gitRo(repo, "diff", "--name-status", "-M", left, r), 30);
                if (ns.ok()) {
                    for (String line : ns.out().split("\r?\n")) {
                        if (line.isBlank()) continue;
                        String[] ff = line.split("\t", -1);
                        if (ff.length < 2) continue;
                        char c = ff[0].isEmpty() ? 'M' : ff[0].charAt(0);
                        boolean pair = (c == 'R' || c == 'C') && ff.length >= 3;
                        String nr = unquoteGitPath(pair ? ff[2] : ff[1]);
                        if (!nr.equals(rel)) continue;
                        rangeStatus = c == 'A' ? "added" : c == 'D' ? "deleted"
                            : c == 'R' ? "renamed" : "modified";
                        if (pair) oldRel = unquoteGitPath(ff[1]);
                        break;
                    }
                    if (rangeStatus == null) notes.add("这两版之间这个文件没有被改过（它不在区间的改动清单里）。");
                } else {
                    // 起点那次就是仓库第一次提交时 left 根本不存在：左栏为空是事实，不是「读不到」
                    ApplyResult vp = runProc(gitRo(repo, "rev-parse", "--verify", "--quiet", left + "^{commit}"), 10);
                    if (!vp.ok()) leftMissing = true;
                    else notes.add("读不到这两版之间的改动清单："
                        + oneLine(ns.err().isBlank() ? ns.out() : ns.err()));
                }
            } else {
                // 改名要看「从哪改过来的」：只按新路径过滤 diff，git 认不出这一对（旧路径被过滤掉了），
                // 会把整份正文当新增——界面就会说「上一版没有这份文件」，与清单里那句「改名」自相矛盾。
                oldRel = renamedFrom(repo, r, rel);
            }
            List<String> spec = new ArrayList<>();
            spec.add(":(literal)" + rel);
            if (oldRel != null) spec.add(":(literal)" + oldRel);
            List<String> cmd;
            if (range) {
                cmd = new ArrayList<>(gitRo(repo, "diff", "-M"));
                cmd.add(left);
                cmd.add(r);
            } else {
                cmd = new ArrayList<>(gitRo(repo, "show", "--format=", "-m", "--first-parent"));
                if (oldRel != null) cmd.add("-M");      // 两条路径都在过滤集里，才pair得上
                cmd.add(r);
            }
            cmd.add("--");
            cmd.addAll(spec);
            ApplyResult p = runProc(cmd, 30);
            if (!p.ok()) notes.add((range ? "git diff 没跑成" : "git show 没跑成")
                + "（命令超时或 git 报错）：" + oneLine(p.err()));
            else patch = p.out();
            baseline = range
                ? (exactLeft ? "git " + f + "（你选的左版）" : "git " + left + "（最早命中提交 " + f + " 之前）")
                : "git " + r + "^";
            List<PatchView.File> fs = parsePatch(patch);
            String beforeRel = oldRel != null ? oldRel : rel;
            if (!fs.isEmpty() && fs.get(0).oldPath() != null && !fs.get(0).oldPath().isBlank()) {
                beforeRel = fs.get(0).oldPath();
            }
            boolean newHere = range ? "added".equals(rangeStatus)
                : (!fs.isEmpty() && fs.get(0).emptyBefore());
            if (leftMissing) {
                before = "";
                beforeSource = exactLeft ? "左版 " + f + " 在版本库里已不存在"
                    : "起点那次提交就是仓库的第一次提交，之前没有这一版";
                baseline = exactLeft ? "左版已不存在" : "仓库第一次提交之前（没有上一版）";
            } else {
                ApplyResult b = showFileRaw(repo, left, beforeRel);
                if (b.ok()) {
                    before = b.out();
                    beforeSource = "git show " + left + ":" + beforeRel;
                } else if (newHere) {
                    before = "";
                    beforeSource = range ? "这个需求开始前版本库里还没有这份文件"
                        : "这次提交新建了这份文件，上一版里没有它";
                    baseline = range ? "最早命中提交之前版本库里还没有这份文件"
                        : "这次提交之前版本库里还没有这份文件";
                } else {
                    notes.add("取不到这份文件在上一版里的正文："
                        + (b.err().isBlank() ? "git show 没给原因" : oneLine(b.err())));
                }
            }
        } else {
            String wcUrl = svnUrl(repo);
            String fileUrl = wcUrl == null ? null : wcUrl + "/" + encodeUrlPath(rel);
            if (fileUrl == null) notes.add("读不到这个 svn 工作副本的 URL，没法按版本号取这份文件。");
            else {
                // exactLeft（第六十批「任意两版」）：左端就是 from 版本身 r(f)，不再减 1——
                // 累计档保持 f-1（"from 之前那一版"）；svn diff -r A:B 对任意两个修订号都成立。
                int leftNum = range
                    ? (exactLeft ? Integer.parseInt(f) : Integer.parseInt(f) - 1)
                    : Integer.parseInt(r) - 1;
                String raw = range
                    ? runAtLines(repo, List.of("svn", "--non-interactive", "diff",
                        "-r", leftNum + ":" + r, fileUrl), 60)
                    : runAtLines(repo, List.of("svn", "--non-interactive", "diff", "-c", r, fileUrl), 60);
                if (raw == null) notes.add("svn diff " + (range ? "-r " + leftNum + ":" + r : "-c " + r)
                    + " 没跑成（命令超时或 svn 报错）");
                else {
                    if (raw.contains("Cannot display: file marked as a binary type")) binary = true;
                    patch = svnToGit(raw, shortName(repo), notes);
                }
                baseline = leftNum >= 1
                    ? (range ? (exactLeft ? "svn r" + leftNum + "（你选的左版）"
                                            : "svn r" + leftNum + "（最早命中提交 r" + f + " 之前）")
                             : "svn r" + leftNum)
                    : "svn r1 之前没有上一版";
                if (leftNum >= 1) {
                    ApplyResult b = runProc(List.of("svn", "--non-interactive", "cat",
                        "-r", String.valueOf(leftNum), fileUrl), 20);
                    if (b.ok()) {
                        before = b.out();
                        beforeSource = "svn cat -r " + leftNum + " " + rel;
                    } else if (!parsePatch(patch).isEmpty() && parsePatch(patch).get(0).emptyBefore()) {
                        before = "";
                        beforeSource = range ? "这个需求开始前版本库里还没有这份文件（r" + leftNum + " 里没有它）"
                            : "这次提交新建了这份文件，r" + leftNum + " 里没有它";
                    } else {
                        notes.add("取不到这份文件在 r" + leftNum + " 里的正文："
                            + (b.err().isBlank() ? "svn cat 没给原因" : oneLine(b.err())));
                    }
                } else {
                    before = "";
                    beforeSource = range ? "起点那次就是仓库的第一次提交，之前没有这一版"
                        : "这是仓库的第一次提交，之前没有这一版";
                }
            }
        }
        if (patch != null && (patch.contains("Binary files") || patch.contains("GIT binary patch"))) binary = true;
        if (binary) patch = "";
        List<PatchView.File> fp = parsePatch(patch);
        String status = rangeStatus != null ? rangeStatus : (fp.isEmpty() ? "" : fp.get(0).kind());
        if (patch != null && patch.isBlank() && !binary) {
            notes.add(range ? "这两版之间这个文件没有正文改动（可能只是权限/属性改动）。"
                : "这次提交里这个文件没有正文改动（可能只是权限/属性改动，或它是一次合并提交）。");
        }
        return new FileDiff(abs.toString(), repo, k, rel, status, false, binary,
            patch == null ? "" : patch, before, baseline, beforeSource, notes);
    }

    /** 这次提交把 {@code rel} 从哪个旧路径改过来（改名/复制）；不是改名回 null。只问这一条，不摊整份清单。 */
    private static String renamedFrom(String repo, String rev, String rel) {
        ApplyResult ns = runProc(gitRo(repo, "show", "--format=", "--name-status", "-M", "--first-parent", rev), 20);
        if (!ns.ok()) return null;
        for (String line : ns.out().split("\r?\n")) {
            if (line.isBlank()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 3) continue;
            char c = f[0].isEmpty() ? 'M' : f[0].charAt(0);
            if ((c == 'R' || c == 'C') && unquoteGitPath(f[2]).equals(rel)) return unquoteGitPath(f[1]);
        }
        return null;
    }

    /** URL 拼一个仓库内相对路径：逐段百分号编码，空格与中文都能被 svn 认。 */
    private static String encodeUrlPath(String rel) {
        StringBuilder sb = new StringBuilder();
        for (String seg : rel.split("/", -1)) {
            if (sb.length() > 0) sb.append('/');
            try {
                sb.append(java.net.URLEncoder.encode(seg, StandardCharsets.UTF_8).replace("+", "%20"));
            } catch (Exception e) {
                sb.append(seg);
            }
        }
        return sb.toString();
    }

    /** patch 正文按行切开交给 {@link PatchView}；空正文回空表。 */
    private static List<PatchView.File> parsePatch(String patch) {
        if (patch == null || patch.isEmpty()) return List.of();
        return PatchView.parse(java.util.Arrays.asList(patch.replace("\r\n", "\n").split("\n", -1)));
    }

    /**
     * 「提交前先把服务器最新的文件拿下来」的结果。
     *
     * @param conflicts 拉下来发现冲突的行（svn update 的 {@code C} 行、git 的 CONFLICT 行）；空表＝没有冲突
     * @param note      没执行的原因（没配上游、游离 HEAD），执行成功时为空串
     * @param scope     这一次实际更新的是哪一片（恒显给界面）：整仓／整副本／工作副本里单独一个目录。
     *                  两家本来就不一样——svn 能按目录拉，git 的 pull 只有仓库这一级，
     *                  点在仓库里的目录上也只能整仓拉；这句把实际跑到的范围写在脸上，不让人靠猜。
     */
    public record UpdateResult(String repo, Kind kind, String branch, String command, boolean ok, int exit,
                               String out, String err, List<String> conflicts, String note, String scope) {}

    /**
     * 拉取最新的版本：<b>参数可以是仓库根，也可以是 svn 工作副本里的一个子目录</b>。
     * git 只跑 {@code git pull --ff-only}（在它所属的仓库根跑），svn 跑 {@code svn --non-interactive update <这一条路径>}。
     *
     * <p>为什么是 {@code --ff-only}：这一步是用户点出来要「把服务器最新的拿下来」，不是点出来要
     * 「平台帮我把两条历史合起来」。默认 pull 在本地与上游分叉时会自己起一次合并提交、还可能就地造出冲突文件，
     * 那是把用户没同意的动作做掉；--ff-only 合不上就原样失败，把 git 的话交回去让用户自己决定怎么合。
     * 同理不加 {@code --rebase}（改写本地提交）、不加 {@code --force}、不 {@code --set-upstream}、不碰任何配置。
     * 没配上游就不拉——跟推送一条规矩：平台不替你猜远端地址。
     *
     * <p>svn 这一支按目录走是它本来就支持的口径（{@code svn update <目录>} 只更这一片），不是平台造的开关；
     * 所以界面上工作副本里每个已纳管目录都能单独点更新，而 git 那边仍然只有仓库那一枚。
     */
    public static UpdateResult update(String target) {
        Kind self = kindOf(target);
        String repo = self != null ? target : repoOf(target);
        if (repo == null) return new UpdateResult(target, null, null, null, false, -1, "", "", List.of(),
            "这里既不是 git / svn 仓库根，也不在任何仓库里，没有可拉取的目标: " + target, "");
        Kind k = kindOf(repo);
        boolean sub = !samePath(repo, target);
        if (k == Kind.SVN) {
            String where = sub ? target : repo;
            ApplyResult u = runProc(List.of("svn", "--non-interactive", "update", where), 300);
            String out = maskUrl(u.out());
            // sub 的 target 可能是目录（updateTargets 保下来的子目录）也可能是文件（svn 的文件粒度更新，第七十八批）
            boolean file = !Files.isDirectory(Path.of(target));
            String what = file ? "文件" : "目录";
            return new UpdateResult(repo, k, null,
                sub ? "svn update <" + baseName(target) + ">（只这个" + what + "）" : "svn update <这个工作副本>",
                u.ok(), u.exit(), out,
                u.ok() ? "" : maskUrl(u.err()).trim(), conflictLines(out),
                u.ok() ? "" : (oneLine(maskUrl(u.err())) == null ? "svn update 没有输出原因（退出码 " + u.exit() + "）" : ""),
                sub ? "更新范围：只有「" + baseName(target) + "」这一个" + what
                    + "（svn 支持" + (file ? "文件" : "目录") + "粒度，工作副本里别的" + (file ? "文件" : "目录") + "没动）。所属工作副本：" + repo
                    : "更新范围：整个工作副本 " + repo);
        }
        String scope = sub ? "更新范围：整个仓库 " + repo + "（点的是仓库里的一个目录，但 git 的拉取只有仓库这一级，"
            + "不存在「只拉这一个目录」）" : "更新范围：整个仓库 " + repo;
        String b = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "HEAD"), 10));
        if (b == null || b.isEmpty()) {
            return new UpdateResult(repo, k, null, null, false, -1, "", "", List.of(),
                "读不到当前分支（git 命令没跑成），这一步没有拉取", scope);
        }
        if ("HEAD".equals(b)) {
            return new UpdateResult(repo, k, b, null, false, -1, "", "", List.of(),
                "现在是游离 HEAD（没在任何分支上），没有可拉取的上游——这一步没有拉取", scope);
        }
        String remote = oneLine(run(git(repo, "config", "--get", "branch." + b + ".remote"), 10));
        String merge = oneLine(run(git(repo, "config", "--get", "branch." + b + ".merge"), 10));
        if (remote == null || merge == null) {
            return new UpdateResult(repo, k, b, null, false, -1, "", "", List.of(),
                "分支 " + b + " 没有配好上游（branch." + b + ".remote / .merge 有一个是空的），"
                + "平台不会替你猜远端地址：要拉取请自己在仓库里执行 git pull <远端> " + b, scope);
        }
        ApplyResult u = runProc(git(repo, "pull", "--ff-only"), 300);
        String out = maskUrl(u.out());
        String err = maskUrl(u.err());
        return new UpdateResult(repo, k, b, "git pull --ff-only", u.ok(), u.exit(), out,
            u.ok() ? "" : (oneLine(err) == null ? "git pull 没有输出原因（退出码 " + u.exit() + "）" : err.trim()),
            conflictLines(out), "", scope);
    }

    /** 两条路径是不是同一个地方（Windows 上大小写与分隔符都不算差别）。 */
    private static boolean samePath(String a, String b) {
        try {
            return Path.of(a).toAbsolutePath().normalize().toString().toLowerCase(java.util.Locale.ROOT)
                .equals(Path.of(b).toAbsolutePath().normalize().toString().toLowerCase(java.util.Locale.ROOT));
        } catch (Exception e) { return String.valueOf(a).equals(String.valueOf(b)); }
    }

    /** 路径最后一段：命令念成 {@code svn update <目录名>} 用，不念一整条绝对路径。 */
    private static String baseName(String p) {
        try {
            Path n = Path.of(p).getFileName();
            return n == null ? p : n.toString();
        } catch (Exception e) { return p; }
    }

    /**
     * 工作副本根下面第一层条目的纳管情况：由 {@link #svnVersionedKids} 一条命令问出来。
     *
     * @param versioned 已经纳入 svn 的第一层条目名（{@code item} 是 {@code unversioned} / {@code ignored} 的不算）
     * @param readable  命令跑成了没有。<b>false 是「问不成」，不等于「一个都没纳入」</b>，界面两句话要分开说
     */
    public record SvnKids(Set<String> versioned, boolean readable, String error) {}

    /**
     * 问一次 {@code svn status --non-interactive --verbose --depth immediates --xml .}，取出工作副本根
     * <b>第一层哪些条目已经纳入 svn</b>。
     *
     * <p>为什么要单独问这一条：svn 1.7 之后整份工作副本只有根目录带 {@code .svn}，子目录没有标记文件，
     * {@link #kindOf} 在子目录上永远是 false——于是「这是不是一个仓库」那条廉价判断认不出工作副本里的模块，
     * 界面只能在工作副本那一行挂标识。可 svn 的更新本来就按目录走（{@code svn update <目录>} 是它的正常口径），
     * 用户要的就是逐个模块点一下；挂标识就得先分清「这个目录在版本控制里」和
     * 「它只是副本里一个没纳入的文件夹（{@code .idea} 那种）」——后者挂了图标，点下去 svn 回 W155010，那是骗人。
     *
     * <p>为什么只问第一层：这一条只在「列的正是工作副本根」时跑，一次一层、一次一条命令，
     * 展开到里面第二层就不再挂标识（否则一个 java 工程每一层都顶一枚图标，谁也不会去点 {@code src/main/java/com}
     * 的更新）。{@code --depth immediates} 给的本来就只有这一层。
     *
     * <p>为什么还要缓存这一条：本机量到它自己 0.18 秒（两个真实副本各跑一遍），看着不贵，
     * 但每次切回这个工作区、每次刷新根这一层都要重付一次——整副本快照已经热了，这一条却是冷的。
     * 改造前量的正是这一层热的 HTTP：0.41～0.48 秒（list）与 0.57 秒（stat），里面就有它 0.18 秒；
     * 跟着缓存以后，同一层热的 HTTP 降到 0.019～0.11 秒（两个真实副本根层界面画完 54～161 毫秒）。
     * 跟着 {@code STATUS_TTL_MS} 走、{@link #dropStatusCache()} 一起清；<b>只缓存问成的那份</b>，
     * 问不成（副本被别的 svn 占着、路径没了）不锁住 30 秒，下一次照样重问。
     *
     * <p>为什么走 {@code --xml} 而不是普通输出：{@code svn st -v} 的定长列在 1.14 里是
     * 「8 列状态 + 最后改动版本号 + 作者 + 路径」四段，路径前面压着两段数字/名字，
     * 按固定列位切会把「165650 wujianfeng callproxy」整段当成路径（写这版时先按列位切过一遍，
     * 结果一个目录都没匹配上，界面全空）；带空格的路径同一条输出里还会和前两段挤在一起。
     * {@code --xml} 给的 {@code <entry path=...>} + {@code <wc-status item=...>} 才是机器读得准的形状，
     * 中文路径也固定按 UTF-8 出（本机 1.14.5 实测 {@code MOT听录音程序} 原样在里）。
     *
     * <p>{@code item} 为 {@code unversioned}（没纳入）与 {@code ignored}（被 ignore 规则挡掉）的两档不进结果；
     * 其余都算在版本控制里，包括 {@code normal}（没改动，靠 {@code -v} 才会列出来）、{@code added}、
     * {@code missing}、{@code conflicted}、{@code external}、{@code obstructed}。
     */
    public static SvnKids svnVersionedKids(String wcRoot) {
        SvnKidsSnap hit = SVN_KIDS_CACHE.get(wcRoot);
        long now = System.currentTimeMillis();
        if (hit != null && now - hit.at() < STATUS_TTL_MS) return hit.kids();
        Object kidsLock = SVN_KIDS_KEY_LOCKS.computeIfAbsent(wcRoot, k -> new Object());
        synchronized (kidsLock) {
            hit = SVN_KIDS_CACHE.get(wcRoot);
            if (hit != null && System.currentTimeMillis() - hit.at() < STATUS_TTL_MS) return hit.kids();
            SvnKids kids = svnVersionedKidsRun(wcRoot);
            // 只留问成的那份：问不成一般是副本被别的 svn 占着或路径没了，缓存 30 秒会把恢复也一并锁住。
            if (kids.readable()) {
                if (SVN_KIDS_CACHE.size() >= STATUS_CACHE_MAX) SVN_KIDS_CACHE.clear();
                SVN_KIDS_CACHE.put(wcRoot, new SvnKidsSnap(System.currentTimeMillis(), kids));
            }
            return kids;
        }
    }

    /** 真的去问一条 {@code svn status --verbose --depth immediates --xml .}（不缓存那一层）。 */
    private static SvnKids svnVersionedKidsRun(String wcRoot) {
        Set<String> names = new HashSet<>();
        CmdResult cr = runRc(wcRoot, List.of("svn", "--non-interactive", "status",
            "--verbose", "--depth", "immediates", "--xml", "."), 15);
        if (!cr.ok()) {
            String why = cr.err() == null || cr.err().isBlank() ? "svn 没给原因" : cr.err().trim().split("\r?\n")[0];
            if (why.length() > 160) why = why.substring(0, 160) + "…";
            return new SvnKids(names, false, "svn status --depth immediates 退出码 " + cr.exit() + "：" + why);
        }
        for (String chunk : cr.out().split("<entry")) {
            if (chunk.isBlank()) continue;
            String p = xmlAttr(chunk, "path");
            if (p.isEmpty() || ".".equals(p)) continue;     // 工作副本自己那一条不是子项
            String item = xmlAttr(chunk, "item");
            if ("unversioned".equals(item) || "ignored".equals(item)) continue;
            p = p.replace('\\', '/');
            int slash = p.indexOf('/');
            if (slash > 0) p = p.substring(0, slash);       // 只认第一层（depth immediates 本来也只给第一层）
            names.add(p);
        }
        return new SvnKids(names, true, null);
    }

    /** 一段 svn --xml 输出里第一个 {@code name="…"} 属性的值（属性可能被换行分开写在下一行，所以不按行切）。 */
    private static String xmlAttr(String chunk, String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile(name + "=\"([^\"]*)\"").matcher(chunk);
        if (!m.find()) return "";
        return m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&").trim();
    }

    /** 拉取输出里的冲突行：svn 是行首 {@code C}，git 是 {@code CONFLICT}。只认这两种形状，不猜。 */
    private static List<String> conflictLines(String out) {
        List<String> cs = new ArrayList<>();
        if (out == null || out.isEmpty()) return cs;
        for (String line : out.split("\r?\n")) {
            String s = line.trim();
            if (s.matches("^C[ +]\\S.*") || s.startsWith("CONFLICT")) cs.add(clipLine(s, 200));
            if (cs.size() >= 50) break;
        }
        return cs;
    }

    /**
     * 一个仓库的分支清单（只读）。
     *
     * @param head       当前分支；读不到或游离 HEAD 时为 null
     * @param detached   现在是游离 HEAD（不在任何分支上）。这时界面要写明白，不能拿一个空分支名糊过去
     * @param branches   <b>本地</b>分支名（{@code git branch --list}）
     * @param remotes    已经 fetch 下来的<b>远端跟踪</b>分支（{@code refs/remotes}）；只读那份快照，<b>不 fetch</b>。
     *                   切远端分支＝建一条同名本地跟踪分支（{@code checkout -b X --track <远端>/X}），
     *                   这一步由 {@link #checkout(String, String, boolean)} 显式执行，界面先把命令念出来
     * @param dirtyCount <b>已纳入版本管理</b>的未提交文件数；-1 ＝没读到（这时界面念「脏不脏没查到」，checkout 那一步会再拦）。
     *                   未纳管（{@code ??}）不算在这里：它们不挡切分支，单独在 {@code untrackedCount} 里报
     * @param untrackedCount 还没纳入版本管理的文件数（{@code ??}）；同样 -1 ＝没读到。它们不参与「能不能切」的判断
     */
    public record BranchInfo(String repo, Kind kind, String head, boolean detached, List<String> branches,
                             int dirtyCount, List<String> dirtySample, int untrackedCount,
                             List<String> untrackedSample, String note, List<RemoteBranch> remotes) {}

    /**
     * 一条远端跟踪分支。
     *
     * @param remote   远端名（{@code origin}）
     * @param name     远端上的分支名（{@code feature/x}），也是切过去时会建出来的本地分支名
     * @param ref      可以原样交给 git 的短引用（{@code origin/feature/x}）
     * @param hasLocal 本地已经有同名分支。这时点它切的是本地那条，不再建跟踪分支（不重复建、也不动已有配置）
     */
    public record RemoteBranch(String remote, String name, String ref, boolean hasLocal) {}

    /** 列一个目录所属仓库的本地分支与远端跟踪分支（各一次只读命令，不 fetch、不写盘）。 */
    /**
     * 分支清单缓存（第七十八批，用户点单「切分支太慢」）。原来一次 branches() 要跑 <b>3 条</b> git 进程
     * （branch --list、remote、for-each-ref refs/remotes），这台机器上实测 1.7~1.9 秒——右键「切换分支」
     * 的子面板每次悬停都要等这么久。三步收拾：
     * ①本地分支与远端跟踪分支并成<b>一条</b> {@code for-each-ref}（refs/heads + refs/remotes 一次拿全）；
     * ②远端名单（{@code git remote}，几乎永不变）单独缓存 60 秒；
     * ③整份 BranchInfo 缓存 5 秒——悬停反复展开不再重跑；平台写盘走 {@link #dropStatusCache()} 时一并清。
     */
    private record CachedBranch(long at, BranchInfo info) {}
    private static final Map<String, CachedBranch> BRANCH_CACHE = new ConcurrentHashMap<>();
    private static final long BRANCH_TTL_MS = 5_000;
    private record CachedRemotes(long at, List<String> names) {}
    private static final Map<String, CachedRemotes> REMOTE_CACHE = new ConcurrentHashMap<>();
    private static final long REMOTE_TTL_MS = 60_000;

    public static BranchInfo branches(String dir) {
        String repo = repoOf(dir);
        if (repo == null) return new BranchInfo(dir, null, null, false, List.of(), -1, List.of(), -1, List.of(),
            "这里不在任何 git / svn 仓库里，切分支这一步用不上（它下面的文件提交不了，也谈不上分支）", List.of());
        Kind k = kindOf(repo);
        if (k == Kind.SVN) return new BranchInfo(repo, k, null, false, List.of(), -1, List.of(), -1, List.of(),
            "svn 没有「本地分支」这一步：切分支＝换个目录重新 checkout 别的 URL，平台不替你动工作副本", List.of());
        CachedBranch hit = BRANCH_CACHE.get(repo);
        if (hit != null && System.currentTimeMillis() - hit.at() < BRANCH_TTL_MS) return hit.info();
        // 一条命令把本地分支（含 * 当前标记）与远端跟踪分支全拿到；用全名自己裁，含斜杠的本地分支名才不会和远端混淆
        ApplyResult r = runProc(gitRo(repo, "for-each-ref",
            "--format=%(HEAD)%1F%(refname)", "refs/heads", "refs/remotes"), 20);
        if (!r.ok()) {
            String why = oneLine(r.err().isBlank() ? r.out() : r.err());
            return new BranchInfo(repo, k, null, false, List.of(), -1, List.of(), -1, List.of(),
                "读不到分支清单：" + (why == null ? "git for-each-ref 没给原因（退出码 " + r.exit() + "）" : why), List.of());
        }
        List<String> bs = new ArrayList<>();
        String head = null;
        List<String> remoteShorts = new ArrayList<>();
        for (String line : r.out().split("\r?\n")) {
            if (line.isBlank()) continue;
            String[] f = line.split("\u001f", 2);
            if (f.length < 2) continue;
            String ref = f[1].trim();
            if (ref.startsWith("refs/heads/")) {
                String nm = ref.substring("refs/heads/".length()).trim();
                if (nm.isEmpty()) continue;
                bs.add(nm);
                if ("*".equals(f[0].trim())) head = nm;
            } else if (ref.startsWith("refs/remotes/")) {
                String s = ref.substring("refs/remotes/".length()).trim();
                if (!s.isEmpty()) remoteShorts.add(s);
            }
        }
        boolean detached = head == null;
        if (detached) {
            // 没有一行带 * 有两种：游离 HEAD，或一次提交都还没有（分支还没长出来）。分开说。
            String ab = oneLine(run(gitRo(repo, "rev-parse", "--abbrev-ref", "HEAD"), 10));
            if (ab == null) {
                return new BranchInfo(repo, k, null, true, bs, -1, List.of(), -1, List.of(),
                    "分支状态读不出来（git rev-parse 没跑成），这一步不猜当前分支", List.of());
            }
            if (!"HEAD".equals(ab)) head = ab;
        }
        StatusList sl = statusOfRepo(repo);
        // 两笔账必须分开：「已纳入但没提交」会被 checkout 带着走、可能与目标分支打架；
        // 「还没纳入」git 不会带走、也不会覆盖，除非目标分支里正好有同名文件。前一类才需要用户决定。
        int dirty = sl == null ? -1 : 0;
        int untracked = sl == null ? -1 : 0;
        List<String> sample = new ArrayList<>();
        List<String> usample = new ArrayList<>();
        if (sl != null) {
            for (Map.Entry<String, String> en : sl.byRel().entrySet()) {
                if ("untracked".equals(normGit(en.getValue()))) {
                    untracked++;
                    if (usample.size() < 6) usample.add(en.getKey());
                } else {
                    dirty++;
                    if (sample.size() < 6) sample.add(en.getKey());
                }
            }
        }
        String note = bs.isEmpty() ? "这个仓库还没有任何本地分支（一次提交都还没做），没有可切的目标"
            : detached && head == null ? "现在是游离 HEAD：不在任何分支上。切之前先想清楚要落回哪条分支。" : "";
        BranchInfo info = new BranchInfo(repo, k, head, detached && head == null, bs, dirty, sample,
            untracked, usample, note, remotesOf(repo, bs, remoteShorts));
        BRANCH_CACHE.put(repo, new CachedBranch(System.currentTimeMillis(), info));
        return info;
    }

    /**
     * 已经 fetch 下来的远端跟踪分支。refs/remotes 的原始名单来自 branches() 主命令顺带的 shortRef 清单
     * （不再单独起一条 for-each-ref）；只有「远端名」那张 {@code git remote} 小名单走 60 秒缓存。
     * 不发网络请求、不改配置。
     *
     * <p>远端名可能带 {@code /}，所以按「远端名 + /」做最长前缀匹配，不按第一段切；{@code origin/HEAD}
     * 是符号引用，不列（它等于远端默认分支，点了也切不过去）。
     * 读不到就回空表，界面念「没有远端跟踪分支或还没 fetch」——不把探针没问出来的账算成「这个仓库没有远端」。
     */
    private static List<RemoteBranch> remotesOf(String repo, List<String> locals, List<String> remoteShorts) {
        if (remoteShorts.isEmpty()) return List.of();
        CachedRemotes hit = REMOTE_CACHE.get(repo);
        List<String> names = hit != null && System.currentTimeMillis() - hit.at() < REMOTE_TTL_MS
            ? hit.names() : null;
        if (names == null) {
            ApplyResult rr = runProc(gitRo(repo, "remote"), 10);
            if (!rr.ok()) return List.of();
            List<String> fresh = new ArrayList<>();
            for (String line : rr.out().split("\r?\n")) {
                String s = line.trim();
                if (!s.isEmpty()) fresh.add(s);
            }
            if (fresh.isEmpty()) return List.of();
            names = List.copyOf(fresh);
            REMOTE_CACHE.put(repo, new CachedRemotes(System.currentTimeMillis(), names));
        }
        List<RemoteBranch> out = new ArrayList<>();
        for (String shortRef : remoteShorts) {
            String remote = null;
            for (String rn : names) {
                if (shortRef.startsWith(rn + "/") && (remote == null || rn.length() > remote.length())) remote = rn;
            }
            if (remote == null) continue;
            String leaf = shortRef.substring(remote.length() + 1);
            if (leaf.isEmpty() || "HEAD".equals(leaf)) continue;
            out.add(new RemoteBranch(remote, leaf, shortRef, locals.contains(leaf)));
        }
        // 同一远端里按名字排；多个远端按远端名排，界面上分组顺序才稳定
        out.sort(Comparator.comparing(RemoteBranch::remote).thenComparing(RemoteBranch::name));
        return out;
    }

    /** 整个仓库的未提交状态（一次 {@code status --porcelain -z -uall}，只问不写）；读不到回 null，调用方说原因。 */
    private static StatusList statusOfRepo(String repo) {
        if (kindOf(repo) == Kind.SVN) return null;
        CmdResult cr = runRc(null, gitRo(repo, "status", "--porcelain", "-z", "--untracked-files=all"), 15);
        if (!cr.ok()) return null;
        Map<String, String> byRel = new LinkedHashMap<>();
        for (String rec : cr.out().split("\u0000", -1)) {
            if (rec.length() < 4) continue;
            String path = rec.substring(3).trim();
            if (!path.isEmpty()) byRel.put(path, rec.substring(0, 2));
        }
        return new StatusList(repo, Kind.GIT, byRel, null, null, false);
    }

    /**
     * 切分支的结果。
     *
     * @param to      切完落在哪条<b>本地</b>分支上
     * @param command 真正跑过的那条命令原话（远端分支那条会带上 {@code -b ... --track ...}）；
     *                被拦下来没跑时为空串——界面与日志都不许把「准备跑」念成「跑过了」
     * @param note    这一步<b>没有执行</b>的原因；执行了（不论成败）时为空串，失败原因看 {@code err}
     * @param blockedTracked   命令跑了但 git 不肯切时，它点名的「已纳入版本管理的本地改动」文件（绝对路径）。
     *                         界面据此让用户逐个处理（打开看、放弃本地改动）后重试
     * @param blockedUntracked 同一次失败里点名「未纳管、但会被目标分支覆盖」的文件（绝对路径）。
     *                         这类不挡「有没有分支可切」，但 git 不允许覆盖：界面给出删除这几个文件的选项
     */
    public record CheckoutResult(String repo, Kind kind, String from, String to, boolean ok, int exit,
                                 String out, String err, String note, String command,
                                 List<String> blockedTracked, List<String> blockedUntracked) {}

    /** 切到<b>本地已有</b>分支（{@code git checkout <分支>}）。 */
    public static CheckoutResult checkout(String dir, String branch) {
        return checkout(dir, branch, false);
    }

    /**
     * 切分支：本地分支跑一条 {@code git checkout <分支>}；远端跟踪分支跑
     * {@code git checkout -b <同名本地分支> --track <远端>/<分支>}。
     *
     * <p>硬边界，都是「这一步动的是用户的工作树」决定的：① 目标必须是 {@link #branches} 那张清单里
     * 真有的（本地分支比本地清单，远端 ref 比 {@code refs/remotes} 那份已 fetch 的快照——不从字符串里猜远端，
     * 平台也<b>不替你 fetch</b>）；② 远端分支如果本地已经有同名分支，切的是本地那条，不重建、不改它的上游配置；
     * ③ 未纳管文件不挡切换（git 只在目标分支里有同名文件时才拒绝，那时把点名的文件摊回去让用户决定）；
     * 已纳管的未提交改动先交给 git 自己带——带不过去的才逐个点名，平台不替用户 stash、更不 {@code --force} 丢掉；
     * ④ 不加 {@code --force}、不 rebase、不改任何配置；⑤ svn 没有这一步，原话说清楚。
     * 分支名里带 {@code ..}、以 {@code -} 开头的一律拒：那会让 git 把参数读成选项或多一层路径穿越。
     *
     * @param fromRemote true 时 {@code branch} 是远端 ref（如 {@code origin/feature/x}），而不是本地分支名
     */
    public static CheckoutResult checkout(String dir, String branch, boolean fromRemote) {
        String to = branch == null ? "" : branch.trim();
        String repo = repoOf(dir);
        if (repo == null) return new CheckoutResult(dir, null, null, to, false, -1, "", "",
            "这里不在任何 git / svn 仓库里，没有分支可切", "", List.of(), List.of());
        Kind k = kindOf(repo);
        if (k == Kind.SVN) return new CheckoutResult(repo, k, null, to, false, -1, "", "",
            "svn 没有切分支这一步（切分支＝换个目录重新 checkout 别的 URL），平台不替你动工作副本", "",
            List.of(), List.of());
        if (to.isEmpty()) return new CheckoutResult(repo, k, null, to, false, -1, "", "", "没有点名要切哪条分支", "",
            List.of(), List.of());
        if (to.startsWith("-") || to.contains("..") || to.contains(" ") || to.contains("\t")) {
            return new CheckoutResult(repo, k, null, to, false, -1, "", "",
                "分支名 \"" + to + "\" 不是能安全传给 git 的样子（以 - 开头、带 .. 或空白都拒）", "",
                List.of(), List.of());
        }
        BranchInfo bi = branches(repo);
        if (bi.note() != null && !bi.note().isBlank() && bi.branches().isEmpty()) {
            return new CheckoutResult(repo, k, bi.head(), to, false, -1, "", "", bi.note(), "",
                List.of(), List.of());
        }
        String local, trackRef = null;
        if (fromRemote) {
            RemoteBranch rb = bi.remotes().stream().filter(x -> x.ref().equals(to)).findFirst().orElse(null);
            if (rb == null) {
                return new CheckoutResult(repo, k, bi.head(), to, false, -1, "", "",
                    "远端跟踪分支里没有 \"" + to + "\"（这一列只认 refs/remotes 里已经 fetch 下来的那份快照；"
                        + "要更新它请你自己在仓库里 git fetch——平台不替你发网络请求）", "",
                    List.of(), List.of());
            }
            local = rb.name();
            if (!rb.hasLocal()) trackRef = rb.ref();
        } else {
            if (!bi.branches().contains(to)) {
                return new CheckoutResult(repo, k, bi.head(), to, false, -1, "", "",
                    "本地没有名叫 \"" + to + "\" 的分支（这一列只认 git branch 报出来的本地分支；"
                        + "要从远端建，请在远端分支那一组里点）", "",
                    List.of(), List.of());
            }
            local = to;
        }
        if (local.equals(bi.head())) {
            return new CheckoutResult(repo, k, bi.head(), local, true, 0, "", "",
                "已经在 " + local + " 上了" + (trackRef == null ? "" : "（本地已有同名分支，没有重建跟踪关系）")
                    + "，这一步没有跑任何命令", "", List.of(), List.of());
        }
        if (bi.dirtyCount() < 0) {
            return new CheckoutResult(repo, k, bi.head(), local, false, -1, "", "",
                "读不到这个仓库有没有未提交改动（git status 没跑成），保险起见这一步没有切：切过去会动工作树，"
                    + "不能在脏不脏都不知道的时候动手", "", List.of(), List.of());
        }
        // 不再因为「有已纳管的未提交改动」就一律拦下：git 自己会把与目标分支不冲突的改动原样带过去
        // （这正是 IDEA 智能签出的第一步）。带不过去的，git 会在 stderr 里逐个点名；那才是需要用户决定的部分。
        // 未纳管（??）文件从来不在这里拦——它们不进 git 的合并，除非目标分支里正好有同名文件。
        ApplyResult r = trackRef == null
            ? runProc(git(repo, "checkout", local), 60)
            : runProc(git(repo, "checkout", "-b", local, "--track", trackRef), 60);
        String out = maskUrl(r.out());
        String err = maskUrl(r.err());
        String cmd = trackRef == null ? "git checkout " + local : "git checkout -b " + local + " --track " + trackRef;
        List<String> bt = new ArrayList<>();
        List<String> bu = new ArrayList<>();
        if (!r.ok()) collectCheckoutBlockers(err, repo, bt, bu);
        return new CheckoutResult(repo, k, bi.head(), local, r.ok(), r.exit(), out,
            r.ok() ? "" : (oneLine(err) == null ? "git checkout 没有输出原因（退出码 " + r.exit() + "）" : err.trim()),
            "", cmd, bt, bu);
    }

    /**
     * git 拒绝切分支时，把 stderr 里两份名单摊成绝对路径：一份「已纳管的本地改动会被覆盖」，
     * 一份「未纳管但会被目标分支覆盖」。只认 git 的原话标题行，不按路径长相猜；
     * 标题行之后到空行/下一句提示之前都是路径。路径里带 {@code ..} 或跑出仓库的直接丢掉——那不是 git 会给出的东西。
     */
    private static void collectCheckoutBlockers(String err, String repo, List<String> tracked, List<String> untracked) {
        if (err == null || err.isBlank()) return;
        Path root;
        try { root = Path.of(repo).toAbsolutePath().normalize(); } catch (Exception e) { return; }
        int mode = 0;   // 1＝已纳管，2＝未纳管，0＝名单以外
        for (String raw : err.split("\r?\n")) {
            String s = raw.trim();
            if (s.isEmpty()) continue;
            if (s.startsWith("error: Your local changes to the following files would be overwritten by checkout")) {
                mode = 1; continue;
            }
            if (s.startsWith("error: The following untracked working tree files would be overwritten by checkout")) {
                mode = 2; continue;
            }
            if (s.startsWith("Please ") || s.startsWith("Aborting") || s.startsWith("error:")
                || s.startsWith("fatal:")) {
                mode = 0; continue;
            }
            if (mode == 0) continue;
            String rel = s.replace('\\', '/');
            if (rel.startsWith("/") || rel.contains("..")) continue;
            Path abs;
            try { abs = root.resolve(rel).normalize(); } catch (Exception e) { continue; }
            if (!abs.startsWith(root)) continue;
            (mode == 1 ? tracked : untracked).add(abs.toString());
        }
    }

    /**
     * 删除「还没纳入版本管理」的文件（{@code ??}）。这是用户明确点的一步，但边界仍然钉死：
     * ① 逐个文件，目录不收；② 删之前现问一次状态，只有此刻仍是 {@code ??} 的才删——
     * 界面上的清单可能是几秒前的，这期间用户可能已经 add/提交过它，那就绝不能删；
     * ③ 已忽略（{@code !!}）的不动：那是被忽略规则挡住的文件，删不删得用户自己决定；
     * ④ 不删空目录、不碰 .git、不改忽略规则。git 与 svn 的未纳管都走同一套（svn 的 {@code ?}）。
     */
    public static VcsOp deleteUntracked(String repo, List<String> rels) {
        Kind k = kindOf(repo);
        List<PathState> all = inspectPaths(repo, rels);
        if (all.isEmpty()) return new VcsOp(repo, k, List.of(), List.of(), false, -1, "", "没有可删的文件");
        List<String> done = new ArrayList<>();
        List<PathState> blocked = new ArrayList<>();
        Path root;
        try { root = Path.of(repo).toAbsolutePath().normalize(); }
        catch (Exception e) {
            return new VcsOp(repo, k, List.of(), all, false, -1, "", "仓库路径不合法: " + repo);
        }
        for (PathState p : all) {
            if (!"untracked".equals(p.status())) { blocked.add(p); continue; }
            Path abs = root.resolve(p.rel()).normalize();
            if (!abs.startsWith(root)) {
                blocked.add(new PathState(p.rel(), p.abs(), p.status(), BUCKET_SKIP, "路径越出仓库范围，没有删"));
                continue;
            }
            try {
                if (Files.isDirectory(abs, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    blocked.add(new PathState(p.rel(), p.abs(), p.status(), BUCKET_SKIP,
                        "这是目录：这一步只删逐个文件，不整目录递归"));
                    continue;
                }
                if (Files.deleteIfExists(abs)) done.add(p.rel());
                else blocked.add(new PathState(p.rel(), p.abs(), p.status(), BUCKET_SKIP,
                    "磁盘上已经没有这个文件（可能刚被别处删掉）"));
            } catch (Exception e) {
                blocked.add(new PathState(p.rel(), p.abs(), p.status(), BUCKET_SKIP,
                    "删不掉：" + (e.getMessage() == null ? e.toString() : e.getMessage())));
            }
        }
        // 只有「勾的全删掉了」才算整组成功；部分成功也照实回（done 与 blocked 两边都摊开），不粉饰成全成
        boolean ok = done.size() == all.size();
        return new VcsOp(repo, k, done, blocked, ok, 0, "",
            done.isEmpty() ? "没有一个文件被删掉（逐条原因见下）" : "");
    }

    /**
     * 放弃勾选文件里「已纳管的本地改动」，把它恢复到当前分支已提交的那一版（{@code git checkout HEAD -- <路径>} /
     * {@code svn revert}）。只用于切分支被挡、用户点「放弃这个文件的本地改动」之后——这是破坏性动作，
     * 界面必须先逐个列清楚；这里再加一道现状校验：
     * <ul>
     *   <li>只收 {@code modified} / {@code deleted}：这两个状态有已提交版本可回退；</li>
     *   <li>未纳管（{@code ??}）不走这里（那是「删除未纳管」的事）；</li>
     *   <li>已加入待提交的新文件（{@code added}）不走这里：HEAD 里没有它，「恢复」等于把文件删掉，
     *       不能伪装成「撤销改动」；</li>
     *   <li>冲突 / 改名不走这里：怎么算「放弃」没有唯一答案，交给用户自己处理。</li>
     * </ul>
     * 不接受任何 git 选项，路径一律走 {@code --} 之后；不 force、不 stash。
     */
    public static VcsOp discardTracked(String repo, List<String> rels) {
        Kind k = kindOf(repo);
        List<PathState> all = inspectPaths(repo, rels);
        List<String> toDiscard = new ArrayList<>();
        List<PathState> blocked = new ArrayList<>();
        for (PathState p : all) {
            boolean okStatus = "modified".equals(p.status()) || "deleted".equals(p.status());
            if (!okStatus) {
                String why = switch (p.status() == null ? "" : p.status()) {
                    case "untracked" -> "这是未纳管的文件：要丢弃请用「删除未纳管」，这里不删文件";
                    case "added" -> "这是已加入待提交的新文件：HEAD 里没有它，「放弃改动」等于删掉文件；请提交或删除它，这里不动";
                    case "conflict" -> "这个文件有未解决的冲突：怎么算放弃没有唯一答案，请自己处理";
                    case "renamed" -> "这个文件是改名状态：放弃会牵涉旧路径，请自己处理";
                    default -> p.reason() == null || p.reason().isBlank() ? "这个文件当前没有可放弃的本地改动" : p.reason();
                };
                blocked.add(new PathState(p.rel(), p.abs(), p.status(), BUCKET_SKIP, why));
                continue;
            }
            toDiscard.add(p.rel());
        }
        if (toDiscard.isEmpty()) {
            return new VcsOp(repo, k, List.of(), blocked, false, -1, "",
                "勾选里没有可以放弃本地改动的文件（逐条原因见下）");
        }
        ApplyResult a;
        if (k == Kind.GIT) {
            List<String> cmd = new ArrayList<>(git(repo, "checkout", "HEAD", "--"));
            cmd.addAll(toDiscard);
            a = runProc(cmd, 120);
        } else {
            Path root = Path.of(repo).toAbsolutePath().normalize();
            List<String> cmd = new ArrayList<>(List.of("svn", "--non-interactive", "revert"));
            toDiscard.forEach(r -> cmd.add(root.resolve(r).toString()));
            a = runProc(cmd, 120);
        }
        String tool = k == Kind.GIT ? "git checkout HEAD --" : "svn revert";
        return new VcsOp(repo, k, a.ok() ? toDiscard : List.of(), blocked, a.ok(), a.exit(), a.out(),
            a.ok() ? "" : (a.err().isBlank() ? tool + " 没有输出原因（退出码 " + a.exit() + "）" : a.err().trim()));
    }

    /**
     * 提交/推送弹窗顶部要念的仓库事实。取不到的一律是 null，界面念「未上报」——
     * {@code ahead}/{@code behind} 尤其不许在读不到时填 0，那会被用户读成「没有要推的提交」。
     *
     * @param upstream 形如 {@code origin/master}；分支配了远端但本地还没有那个跟踪引用时为 null（git 自己标 {@code [gone]}）
     * @param url      svn 的仓库 URL；git 那边看 {@code remote}/{@code remoteUrl}
     * @param pending  {@code ahead > 0} 时本地领先上游的那几个提交（最多 20 条，给「已提交、还没推送」
     *                 这一块逐条念）；没有领先、或领先数读不出来时是空表——空表不能说成「没有未推送的提交」，
     *                 那是 {@code ahead} 的活
     */
    public record RepoInfo(String repo, Kind kind, String branch, String upstream, String remote,
                           String remoteUrl, Integer ahead, Integer behind, String url, String revision, String note,
                           List<LogEntry> pending) {}

    /** 读一个仓库的分支/上游/远端（git）或 URL/修订号（svn）；只读，不 fetch、不改任何东西。 */
    public static RepoInfo info(String repo) {
        Kind k = kindOf(repo);
        if (k == null) return new RepoInfo(repo, null, null, null, null, null, null, null, null, null,
            "这里不是 git / svn 仓库根: " + repo, List.of());
        if (k == Kind.SVN) {
            String u = oneLine(run(List.of("svn", "--non-interactive", "info", "--show-item", "url", repo), 10));
            return new RepoInfo(repo, k, null, null, null, null, null, null, maskUrl(u), svnRevision(repo),
                "svn 提交即入库，没有推送这一步", List.of());
        }
        String branch = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "HEAD"), 10));
        String upstream = oneLine(run(git(repo, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"), 10));
        String remote = branch == null || branch.isEmpty() ? null
            : oneLine(run(git(repo, "config", "--get", "branch." + branch + ".remote"), 10));
        String remoteUrl = remote == null ? null
            : maskUrl(oneLine(run(git(repo, "remote", "get-url", remote), 10)));
        Integer ahead = null, behind = null;
        String note;
        if (upstream != null) {
            String c = run(git(repo, "rev-list", "--left-right", "--count", "@{u}...HEAD"), 15);
            String[] ab = c == null ? new String[0] : c.trim().split("\\s+");
            if (ab.length == 2 && ab[0].matches("\\d+") && ab[1].matches("\\d+")) {
                behind = Integer.valueOf(ab[0]);
                ahead = Integer.valueOf(ab[1]);
                note = "";
            } else {
                note = "上游 " + upstream + " 的领先/落后数读不出来（命令没跑成或输出不是两个数）";
            }
        } else if (remote != null) {
            note = "分支 " + branch + " 配了远端 " + remote + "，但本地还没有它记的上游分支（git 标 [gone]）——"
                + "领先/落后没有可比对象，推送会先把这个分支建到远端";
        } else {
            note = "分支 " + (branch == null ? "（读不出）" : branch) + " 没有配置远端与上游，这一步没法推送";
        }
        // 已经提交、还没推送的那几个提交：只在确实领先时多问一条 git log（20 条封顶）。
        // 这一条只服务于「让用户看见哪些提交没推」，读不到就留空表；ahead 本身照旧按上面的口径念。
        List<LogEntry> pending = List.of();
        if (ahead != null && ahead > 0) {
            ApplyResult p = runProc(gitRo(repo, "log", "-n", "20",
                "--pretty=format:%x1e%h%x1f%an%x1f%ad%x1f%s", "--date=format:%Y-%m-%d %H:%M", "@{u}..HEAD"), 20);
            if (p.ok()) pending = parseLog(p.out());
        }
        return new RepoInfo(repo, k, branch, upstream, remote, remoteUrl, ahead, behind, null, null, note, pending);
    }

    /** 命令输出的一行读数：空白与 null 统一成 null（「没报」），不改写成空串（会被读成「报了个空值」）。 */
    private static String oneLine(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * 远端地址可能带账号口令（{@code https://user:token@host/…}），界面与日志一律先抹掉账号段。
     * 也用在 push/commit 的 stdout/stderr 上：git 会把「To &lt;地址&gt;」原样打出来。
     */
    static String maskUrl(String s) {
        return s == null ? null : s.replaceAll("://[^/@\\s]+@", "://***@");
    }


    /**
     * 「一行一个路径」那种命令输出的通用取数（{@link #untracked} 走这里）：去空白、反斜杠换 '/'、空行丢掉。
     * 上限由调用方给，别在这里写死——未跟踪文件只肯逐文件展开 50 个（再多只在清单里计数）。
     * out=null 时同样回空表：既不报错也不说明，所以「没跑成」这件事得由调用方看着 run 的返回值补进 notes，
     * 光看这张空表是查不出来的。条数撞到 cap 也不留痕，只能自己比总数。
     */
    private static List<String> toRelList(String out, int cap) {
        List<String> files = new ArrayList<>();
        if (out == null) return files;
        for (String line : out.split("\r?\n")) {
            String s = line.trim().replace('\\', '/');
            if (s.isEmpty()) continue;
            files.add(s);
            if (files.size() >= cap) break;
        }
        return files;
    }

    /** svn 工作副本的 BASE 修订号；读不到返回 null（不猜一个 0 给用户）。 */
    public static String svnRevision(String dir) {
        String out = run(List.of("svn", "--non-interactive", "info", "--show-item", "revision", dir), 10);
        if (out == null) return null;
        String s = out.trim();
        return s.matches("\\d+") ? s : null;
    }

    /**
     * 取 svn 工作副本里 BASE 那份正文（上次 update 下来的已提交版本）。
     * 走绝对路径拼接前先过路径围栏：relPath 是从 patch 文本里读出来的，不能当可信输入。
     */
    public static ApplyResult svnCatBase(String repo, String relPath) {
        if (repo == null || repo.isBlank()) return new ApplyResult(false, -1, "", "没有仓库目录");
        if (relPath == null || relPath.isBlank() || relPath.startsWith("-"))
            return new ApplyResult(false, -1, "", "文件路径为空或以 - 开头，不交给 svn");
        Path abs;
        try { abs = com.agenthub.core.PathKey.inside(repo, relPath); }
        catch (Exception e) { return new ApplyResult(false, -1, "", "路径越出仓库范围: " + relPath); }
        return runProc(List.of("svn", "--non-interactive", "cat", "-r", "BASE", abs.toString()), 15);
    }

    /**
     * 当前分支名——交付物要标「是在哪条分支上取的」（工作区详情与一键采纳的预检结果都带这一列）。
     * 5 秒取不到就回 null：非仓库、git 不在 PATH、命令超时都只是「不知道」，
     * 不许拿空串或猜一个 main 顶上，那样界面会把「没问出来」显示成「一个没名字的分支」。
     * svn 工作副本没有分支这个概念，调用方对 SVN 仓库一律不取这一列。
     */
    public static String branch(String dir) {
        String out = run(List.of("git", "-C", dir, "rev-parse", "--abbrev-ref", "HEAD"), 5);
        return out == null || out.isBlank() ? null : out.trim();
    }

    public static boolean isRepo(String dir) { return dir != null && head(dir) != null; }

    /**
     * 取「某个版本里这份文件」的正文（{@code git show <rev>:<相对路径>}），连 git 的退出码与 stderr 一起交出来。
     * 全文对比的「改前」只认这个口径：工作目录之后可能又被你自己动过，读磁盘会把
     * 「这条任务当时交出的是什么」和「你现在手里有什么」混成一件事。
     * 失败原因必须能说出来（ok=false 加 err），否则界面只剩一句「取不到改前正文」，谁也查不出是哪步错。
     */
    public static ApplyResult showFileRaw(String dir, String rev, String relPath) {
        if (dir == null || dir.isBlank()) return new ApplyResult(false, -1, "", "没有工作目录");
        if (rev == null || rev.isBlank() || relPath == null || relPath.isBlank())
            return new ApplyResult(false, -1, "", "基线 commit 或文件路径为空");
        if (rev.startsWith("-") || relPath.startsWith("-")) return new ApplyResult(false, -1, "", "参数以 - 开头，不交给 git");
        return runProc(List.of("git", "-C", dir, "show", rev + ":" + relPath), 15);
    }

    /** 按对象直接取正文。patch 的 index 行里记着改前那份 blob，基线 commit 找不回来时用它兜底。 */
    public static String showBlob(String dir, String blob) {
        if (dir == null || blob == null || !blob.matches("[0-9a-fA-F]{7,40}")) return null;
        ApplyResult r = runProc(List.of("git", "-C", dir, "show", blob), 15);
        return r.ok() ? r.out() : null;
    }

    /** git apply 的结果：git 把错误写在 stderr，两边都要留着，否则用户只看到一个非零码。 */
    public record ApplyResult(boolean ok, int exit, String out, String err) {}

    /**
     * 预检：{@code git apply --check --verbose}，一个字节都不写，只回答「这份 patch 现在能不能干净落地」。
     * 界面那道「确认落地」按钮的第一道门就是它（见 TaskService.applyPatch），必须先过路径围栏再跑这里，
     * 两道门缺一道，就等于把模型间接产出的 patch 直接打进用户工程。
     * 30 秒上限；ok=false 时 exit/out/err 三样都得留着——git 把「哪个文件哪一行对不上」写在 stderr，
     * 只回一个布尔值就答不出「预检为什么没过」。
     */
    public static ApplyResult checkApply(String dir, Path patch) {
        return runProc(List.of("git", "-C", dir, "apply", "--check", "--whitespace=nowarn", "--verbose", patch.toString()), 30);
    }

    /** 真落地：不 add、不 commit，改动留在工作区里由用户自己处置。git apply 是原子的——任一 hunk 对不上就整批不写。 */
    public static ApplyResult apply(String dir, Path patch) {
        return runProc(List.of("git", "-C", dir, "apply", "--whitespace=nowarn", patch.toString()), 60);
    }

    /**
     * 预检（<b>反向</b>）：{@code git apply --check --reverse --verbose}——回答「这份 patch 现在能不能<b>干净退回</b>」，
     * 一个字节都不写（第六十五批，整轮回退）。可回退的判定比落地更挑剔：这一轮的每个 hunk 都要能在当前盘上
     * 找到「正是它改出来的样子」，后面又改过、内容对不上就预检失败——失败的仓库一个字节都不会动。
     */
    public static ApplyResult checkApplyReverse(String dir, Path patch) {
        // whitespace 口径与 apply/checkApply 同带 nowarn（审查修复）：否则用户 git 配了
        // apply.whitespace=error 时预检永远失败，回退的确认按钮到不了本可成功的执行。
        return runProc(List.of("git", "-C", dir, "apply", "--check", "--reverse", "--whitespace=nowarn",
            "--verbose", patch.toString()), 30);
    }

    /** 真回退：{@code git apply --reverse}。原子性与正向同一档；已纳管文件回到改动前，该轮新建的未纳管文件被删除。 */
    public static ApplyResult applyReverse(String dir, Path patch) {
        return runProc(List.of("git", "-C", dir, "apply", "--reverse", "--whitespace=nowarn", patch.toString()), 60);
    }

    // ---------- 独立工作树（W2）----------
    // 用 --detach 而不是 -b：不建分支，就没有"悬空分支"要回收，删掉目录即干净。

    public static ApplyResult worktreeAdd(String repo, Path dir) {
        return runProc(List.of("git", "-C", repo, "worktree", "add", "--detach", dir.toString(), "HEAD"), 120);
    }

    /**
     * 回收一棵工作树。必须带 {@code --force}：那里面全是本轮 Agent 留下的未提交改动，
     * 不带 force git 会拒绝删——而这个「未提交」正是隔离跑法的产物，不是异常。
     * 120 秒上限（大仓库清理检出内容本来就慢）。
     * 成功时 git 顺手把目录也删了；失败（目录被占用/有 git 认不出的残留）时目录还在，
     * 由调用方按围栏自己删并补一次 prune，别把这里的非零码当成「已经收干净」。
     */
    public static ApplyResult worktreeRemove(String repo, Path dir) {
        return runProc(List.of("git", "-C", repo, "worktree", "remove", "--force", dir.toString()), 120);
    }

    /** 把工作树登记表里已经没有目录的条目清掉（remove 失败或目录被手工删过时会留下悬空登记）。 */
    public static ApplyResult worktreePrune(String repo) {
        return runProc(List.of("git", "-C", repo, "worktree", "prune"), 60);
    }

    /**
     * 子进程输出的解码口径统一在 {@link com.agenthub.core.ProcOut}（UTF-8 严格解，解不动退回本机 ANSI 代码页）。
     * 这里只留一层转发：svn 把中文路径按 GBK 写管道，硬按 UTF-8 解会得到不可逆的 U+FFFD，
     * 既显示成「◆◆◆」又让后续 {@code svn cat} 找不到文件——规则改一处就要全体生效，所以不留第二份实现。
     */
    static String decode(byte[] b) {
        return com.agenthub.core.ProcOut.decode(b);
    }

    /**
     * git / svn <b>结构性</b>输出（diff、status、ls-files）专用的逐行判档解码入口。
     *
     * <p>为什么不能和 {@link #decode} 共用一档：这些命令的输出里，路径是 UTF-8（{@code core.quotepath=false}
     * 要求原样吐中文路径），而正文是从磁盘上那份文件里抄出来的——老 Oracle 工程里 {@code .tab}/{@code .syn}/
     * {@code .bdy} 是 GBK。一份 blob 两种编码，整段判档必然把其中一边弄花，被弄花的恰好是最要紧的那些路径。
     * 读<b>文件正文</b>（{@code git show}、{@code svn cat}）不走这里，那一份是一种编码贯到底的，整段判档更稳。
     */
    static String decodeLines(byte[] b) {
        return com.agenthub.core.ProcOut.decodeLines(b);
    }

    /** 空树对象：累计区间从根提交开始时，左端不是 root^，而是这个真正的空树。 */
    private static String emptyTree(String repo) {
        try {
            Process p = new ProcessBuilder(gitRo(repo, "hash-object", "-t", "tree", "--stdin")).start();
            p.getOutputStream().close();
            String out = decode(p.getInputStream().readAllBytes()).strip();
            p.getErrorStream().transferTo(java.io.OutputStream.nullOutputStream());
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 && !out.isBlank() ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 同时收 stdout/stderr（各起一个线程读，管道满了不会把子进程顶死）。git 与 svn 的命令都走这里。 */
    private static ApplyResult runProc(java.util.List<String> cmd, int sec) {
        try {
            Process p = new ProcessBuilder(cmd).start();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r); t.setDaemon(true); return t;
            });
            var so = pool.submit(() -> decode(p.getInputStream().readAllBytes()));
            var se = pool.submit(() -> decode(p.getErrorStream().readAllBytes()));
            pool.shutdown();
            boolean finished = p.waitFor(sec, java.util.concurrent.TimeUnit.SECONDS);
            String out = so.get(3, java.util.concurrent.TimeUnit.SECONDS);
            String err = se.get(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new ApplyResult(false, -1, out, err + "\n(超过 " + sec + " 秒未结束，进程已强制结束)");
            }
            return new ApplyResult(p.exitValue() == 0, p.exitValue(), out, err);
        } catch (Exception e) {
            return new ApplyResult(false, -1, "", e.toString());
        }
    }

    /** 只取 stdout：git 的 warning（如 CRLF 转换提示）绝不能混进 patch 正文，否则 git apply 会失败。 */
    private static String run(java.util.List<String> cmd, int sec) {
        return exec(null, cmd, sec, false);
    }

    /** 同 {@link #run}，但输出走「逐行判档」：diff / status / ls-files 这种结构与正文混排的都用它。 */
    private static String runLines(java.util.List<String> cmd, int sec) {
        return exec(null, cmd, sec, true);
    }

    /**
     * 同上，但可以指定进程的工作目录。svn 那一套必须用它：svn 的输出路径口径跟着参数与 CWD 走，
     * 给绝对路径参数就回绝对路径（patch 里没法用），只有在仓库里跑 `diff .` 才回相对路径。
     */
    private static String runAt(String dir, java.util.List<String> cmd, int sec) {
        return exec(dir, cmd, sec, false);
    }

    /** 同 {@link #runAt}，结构性输出逐行判档（svn 的 diff 与 git 同一回事：路径一种编码、正文另一种）。 */
    private static String runAtLines(String dir, java.util.List<String> cmd, int sec) {
        return exec(dir, cmd, sec, true);
    }

    private static String exec(String dir, java.util.List<String> cmd, int sec, boolean perLine) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
            if (dir != null && !dir.isBlank()) pb.directory(new File(dir));
            Process p = pb.start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) { in.transferTo(bos); }
            if (!p.waitFor(sec, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return null; }
            byte[] raw = bos.toByteArray();
            return perLine ? decodeLines(raw) : decode(raw);
        } catch (Exception e) { return null; }
    }

    /** 一条「只问一句」的命令跑成什么样：退出码 + stdout + stderr（-1＝压根没跑起来或超时）。 */
    private record CmdResult(int exit, String out, String err) {
        boolean ok() { return exit == 0; }
    }

    /**
     * 与 {@link #runAt} 同一件事，但把<b>退出码</b>一起交回调用方。
     *
     * <p>为什么非要这个退出码：{@code runAt} 只回正文，命令跑挂时回的是空串，而空串和「这个仓库此刻
     * 一条改动都没有」在界面上长得一模一样——于是一次问失败会被读成一个结论。写这版的时候本机就踩过：
     * 把 {@code --no-optional-locks} 当成 status 的选项放到了子命令后面，git 回 rc=129 加空正文，
     * 「改动清单」当场显示成 10 个仓库 0 个改动文件，一句错都不报。
     * 只读的那几处（列状态）改看这条，问不成就要说「问不成」，不许说「没有改动」。
     */
    private static CmdResult runRc(String dir, java.util.List<String> cmd, int sec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (dir != null && !dir.isBlank()) pb.directory(new File(dir));
            Process p = pb.start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) { in.transferTo(bos); }
            ByteArrayOutputStream bes = new ByteArrayOutputStream();
            try (InputStream er = p.getErrorStream()) { er.transferTo(bes); }
            if (!p.waitFor(sec, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new CmdResult(-1, decode(bos.toByteArray()),
                    decode(bes.toByteArray()) + "\n(超过 " + sec + " 秒没结束，进程已强制结束)");
            }
            return new CmdResult(p.exitValue(), decode(bos.toByteArray()), decode(bes.toByteArray()));
        } catch (Exception e) {
            return new CmdResult(-1, "", e.toString());
        }
    }
}
