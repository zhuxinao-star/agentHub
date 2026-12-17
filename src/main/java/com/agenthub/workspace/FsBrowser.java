package com.agenthub.workspace;

import com.agenthub.artifact.Git;
import com.agenthub.cfg.UiLimits;
import com.agenthub.core.PathKey;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 工作目录浏览（用户要求：像各家 Agent 那样先选目录，再让它读内容干活）。
 * 只列目录不列文件正文；服务只监听 127.0.0.1，目录树本身是本机的，不做额外鉴权，
 * 但会拒绝不可读目录与遍历符号链接（防止一次列表把整盘扫穿）。
 */
public final class FsBrowser {
    /**
     * 一层最多列出多少条目（目录选择器/两棵树共用）。
     * 400 → 1000（第六十六批，用户实报「添加工作区看不到磁盘下的全部目录，像 E 盘下的 workspace 就没有」）：
     * 大盘根目录按拼音序排完，400 条截不到 w 开头的——调到 1000 后一层 1000 条 JSON 约 150KB，可接受；
     * 真正海量的层（超过 1000）配合目录选择器的过滤框与「已截断」横条兜底。
     */
    public static final int MAX_ENTRIES = 1000;

    /**
     * vcs＝这一层子目录自己是不是仓库根（git/svn），只认标记不起进程；不是仓库根时为空串。
     * vcsIn＝这一层子目录<b>在</b>某个仓库/工作副本里面（ svn 工作副本根下面第一层那些<b>已纳入版本管理</b>的目录才给）：
     * svn 1.7 之后只有根目录带 .svn，子目录认不出标记，但 svn 的更新本来就按目录走，界面要逐个模块挂图标
     * 就得靠这个字段。git 不给（它的 pull 只有仓库这一级，给子目录挂上就是许一个做不到的能力）。
     * status＝相对目录所属仓库的归一化状态（modified/added/untracked/deleted/conflict/renamed），
     * 文件用；目录用它下面所有改动的「最重那一档」，statusCount 是下面改动的个数（0＝没有改动）。
     * 不在任何仓库里时 status 为空串——这与「仓库里、但没有改动」不是同一件事，由 statusNote/statusRepo 分开说。
     */
    public record Entry(String name, String path, boolean directory, boolean readable, boolean git, String vcs,
                        String vcsIn, long size, String status, int statusCount) {}

    /** 目录选择器用的老口径：只列子目录。 */
    public Map<String, Object> list(String rawPath) {
        return list(rawPath, false);
    }

    /**
     * @param withFiles true 时把文件也列出来（工作区的「看它下面的文件夹和文件」要能看见文件，
     *                  不然只有目录树用户没法判断任务改的东西到底在哪一层）。目录选择器仍然只要目录。
     */
    public Map<String, Object> list(String rawPath, boolean withFiles) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path p;
        try {
            p = (rawPath == null || rawPath.isBlank()) ? defaultDir() : Paths.get(rawPath);
        } catch (InvalidPathException e) {
            out.put("error", "路径不合法: " + rawPath);
            return out;
        }
        p = p.toAbsolutePath().normalize();
        if (!Files.exists(p)) { out.put("error", "目录不存在: " + p); return out; }
        if (!Files.isDirectory(p)) { out.put("error", "不是目录: " + p); return out; }

        List<Entry> entries = new ArrayList<>();
        boolean truncated = false;
        int fileCount = 0;
        int dirCount = 0;
        // 版本状态只在「连文件一起列」时要：目录选择器不看状态，为它起一次 git status 纯属让选目录变慢。
        Map<String, String> fileStatus = new HashMap<>();
        Map<String, String> dirStatus = new HashMap<>();
        Map<String, Integer> dirCounts = new HashMap<>();
        boolean allUnversioned = false;
        // 工作副本根下面「第一层哪些目录已经纳入 svn」（存小写名：Windows 上大小写不该决定一枚标识有没有）。
        // 空表有两种来路，由 svnKidNote 那句分开说：命令问不成 vs 这一层压根不是工作副本根。
        java.util.Set<String> svnKids = new java.util.HashSet<>();
        // svn 副本根这一层要起两条 svn 进程（status + list --depth immediates），实测各 270～370ms、
        // 串行 ~640ms——目录树第一次画 svn 工作区比 git 慢一截的大头（git 仓库同层冷跑只要 5～10ms）。
        // 两条互不依赖：发请求的同时就把 immediates 并行发出去；预测不准（这层其实用不上 kids）也无妨，
        // 结果本来就进 TTL 缓存，不白算。
        final Path wcRoot = p;   // lambda 里要用：p 上面还在被赋值，不是有效 final
        java.util.concurrent.CompletableFuture<Git.SvnKids> kidsAsync =
            Files.exists(p.resolve(".svn"))
                ? java.util.concurrent.CompletableFuture.supplyAsync(() -> Git.svnVersionedKids(wcRoot.toString()))
                : null;
        if (withFiles) {
            // 目录树是逐级展开的：走整仓快照，同一仓库的兄弟层只付一次 git 进程启动（见 Git.statusForTree）
            Git.StatusList sl = Git.statusForTree(p.toString());
            if (sl.repo() != null) {
                out.put("statusRepo", sl.repo());
                out.put("statusKind", sl.kind() == Git.Kind.SVN ? "svn" : "git");
            }
            if (sl.note() != null) out.put("statusNote", sl.note());
            // 整个目录还没纳入 svn 时，svn 只回一行「? .」（里层嵌套时连这行都没有）。
            // 这行说的是这一层本身，不是某个子项；不翻成「下面全是未跟踪」，子项就一条状态都对不上，
            // 勾选框和颜色全丢。Git.statusUnder 已经把「落在未纳入目录里」统一折成 byRel["."]=untracked。
            allUnversioned = sl.kind() == Git.Kind.SVN && "untracked".equals(sl.byRel().get("."));
            if (allUnversioned && sl.note() == null) {
                out.put("statusNote", "这一层整个还没纳入 svn：下面列出的文件和子目录都按未纳入版本管理标色");
            }
            for (Map.Entry<String, String> en : sl.byRel().entrySet()) {
                String rel = en.getKey();
                // 「从没进过 HEAD、盘上又没了」的那一档不罩任何一行：它在这棵树里没有对应的文件，
                // 让目录行为了它挂一枚「删」的色块，只会让人以为这一层有个待处理的删除。
                if (sl.phantom().contains(rel)) continue;
                int slash = rel.indexOf('/');
                if (slash < 0) {
                    Path child = p.resolve(rel);
                    if (Files.isDirectory(child)) {
                        dirStatus.merge(rel, en.getValue(), FsBrowser::worse);
                        dirCounts.merge(rel, 1, Integer::sum);
                    } else {
                        fileStatus.putIfAbsent(rel, en.getValue());
                    }
                } else {
                    // 目录下面的改动按「第一层子目录」归堆：目录行只报个数与最重的那一档，不展开成一行行。
                    String first = rel.substring(0, slash);
                    dirStatus.merge(first, en.getValue(), FsBrowser::worse);
                    dirCounts.merge(first, 1, Integer::sum);
                }
            }
            // 列的正是 svn 工作副本根时，多问一条 --depth immediates：子目录没有 .svn 标记，
            // 「是不是仓库根」那条廉价判断在它们身上永远是 false，可 svn 的更新本来就按目录走，
            // 界面要逐个模块挂「svn 仓库 + 更新」就只能靠这一条问出纳管情况（一次一层，只问第一层）。
            if (sl.repo() != null && sl.kind() == Git.Kind.SVN && samePath(sl.repo(), p) && !allUnversioned) {
                Git.SvnKids sk;
                try { sk = kidsAsync != null ? kidsAsync.join() : Git.svnVersionedKids(p.toString()); }
                catch (Exception e) { sk = Git.svnVersionedKids(p.toString()); }   // 并行那条出了意外就现场补问，口径不变
                for (String s : sk.versioned()) svnKids.add(s.toLowerCase(Locale.ROOT));
                if (!sk.readable()) {
                    out.put("svnKidNote", "这一层是 svn 工作副本，但第一层目录的纳管情况没读到（" + sk.error()
                        + "），所以这一层先不给各个目录挂「svn 仓库」与更新图标——这不等于「它们都没纳入 svn」");
                }
            }
        }
        try (Stream<Path> s = Files.list(p)) {
            // 一次读目录、一次分类：子项是否 git 仓库只看「有没有 .git」，不逐个起进程
            // （每个子目录起一次 git 会让 C:\Users\xxx 这种大目录卡十几秒）。
            List<Path> dirs = new ArrayList<>();
            List<Path> files = new ArrayList<>();
            for (Path d : s.toList()) {
                String nm = d.getFileName().toString();
                // .git/.svn 是版本库自己的元数据（worktree 的 .git 还是个文件），不是用户项目文件：
                // 列出来只会让树更乱，也会让「勾选提交」多出一堆不该选的东西。
                if (nm.equals(".git") || nm.equals(".svn")) continue;
                if (Files.isDirectory(d)) dirs.add(d); else files.add(d);
            }
            // 排序用中文拼音序（Collator/Locale.CHINA）：原来按 Unicode 码点排，所有中文名目录沉到列表最底，
            // 一层里英文目录多的时候，用户要找的中文名目录就像「看不到」（第六十一批补，用户实报）。
            // Collator 的顺序与资源管理器的拼音序一致（字母数字在前，汉字按拼音）。
            final Comparator<Path> byName = Comparator.comparing(
                (Path x) -> x.getFileName().toString(), Collator.getInstance(Locale.CHINA));
            dirs.sort(byName);
            files.sort(byName);
            for (Path d : dirs) {
                if (entries.size() >= MAX_ENTRIES) { truncated = true; break; }
                dirCount++;
                String v = vcsTag(d);
                String nm = d.getFileName().toString();
                // 工作副本根下面第一层、且已经纳入 svn 的目录：给一枚「在 svn 里」的标识，界面据此挂更新图标。
                // 自己就是仓库根的子项不走这条（它已经有 vcs）；未纳入的（svn 的 ?）也不走，挂了会被 svn 拒。
                String in = v.isEmpty() && svnKids.contains(nm.toLowerCase(Locale.ROOT)) ? "svn" : "";
                entries.add(new Entry(nm, d.toString(), true,
                    Files.isReadable(d), !v.isEmpty(), v, in, -1L,
                    allUnversioned ? "untracked" : dirStatus.getOrDefault(nm, ""),
                    allUnversioned ? 0 : dirCounts.getOrDefault(nm, 0)));
            }
            // 文件排在目录后面，共用一个 400 条上限：一个塞了几千个文件的目录不该把子目录挤没
            if (withFiles) {
                for (Path f : files) {
                    if (entries.size() >= MAX_ENTRIES) { truncated = true; break; }
                    fileCount++;
                    String nm = f.getFileName().toString();
                    entries.add(new Entry(nm, f.toString(), false,
                        Files.isReadable(f), false, "", "", sizeOf(f),
                        allUnversioned ? "untracked" : fileStatus.getOrDefault(nm, ""), 0));
                }
            }
            // fileTotal 两种口径都给：目录选择器不列文件，但那句「这一层还有 N 个文件」要说得准
            out.put("fileTotal", files.size());
        } catch (IOException e) {
            out.put("error", "无法读取目录: " + e.getMessage());
            return out;
        }
        out.put("path", p.toString());
        out.put("parent", p.getParent() == null ? "" : p.getParent().toString());
        out.put("roots", roots());
        out.put("entries", entries);
        out.put("fileCount", fileCount);
        out.put("dirCount", dirCount);
        out.put("withFiles", withFiles);
        out.put("truncated", truncated);
        // 只用「往上找 .git」判断，不起 rev-parse：这一字段只是问「在不在 git 仓库里」。
        // 原来走 isRepo（底层是 rev-parse --short HEAD），每展开一层就多一次进程启动；
        // 它还顺带把「仓库在、但一次提交都没有」答成 false，与本字段的含义对不上。
        String repoHere = Git.repoOf(p.toString());
        out.put("git", repoHere != null && Git.kindOf(repoHere) == Git.Kind.GIT);
        out.put("vcs", vcsTag(p));      // 这一层自己是不是仓库根（git/svn），容器目录里挑子仓库要用它
        return out;
    }

    /** 单个文件读不到大小（断链、权限）时给 -1，别让整个目录列表失败。 */
    private static long sizeOf(Path f) {
        try { return Files.isSymbolicLink(f) ? -1L : Files.size(f); } catch (Exception e) { return -1L; }
    }

    /** 廉价判断：这一层是不是仓库根（.git / .svn 两个标记），不起子进程。 */
    private static String vcsTag(Path dir) {
        Git.Kind k = Git.kindOf(dir.toString());
        return k == null ? "" : k == Git.Kind.GIT ? "git" : "svn";
    }

    /** 两条路径指的不是同一个地方就算不同（Windows 上大小写与分隔符写法都不算差别）。 */
    private static boolean samePath(String a, Path b) {
        try {
            return a != null && Path.of(a).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT)
                .equals(b.toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT));
        } catch (Exception e) { return false; }
    }

    /** 目录行要报的那一档：同一层下面有几种状态时，取最该被看见的（冲突 > 删除 > 改动 > 新增 > 未跟踪 > 改名）。 */
    private static final List<String> SEVERITY = List.of(
        "conflict", "deleted", "modified", "added", "untracked", "renamed");

    /** 两档取更重的那一档（SEVERITY 里越靠前越重）。认不出的档（空串＝不在任何仓库里）不当成「干净」，直接取另一档。 */
    private static String worse(String a, String b) {
        int ia = SEVERITY.indexOf(a), ib = SEVERITY.indexOf(b);
        if (ia < 0) return b;
        if (ib < 0) return a;
        return ia <= ib ? a : b;
    }

    /** 选中前的体检：是否 git 仓库、分支、HEAD、是否有未提交改动、是否可写。 */
    public Map<String, Object> stat(String rawPath) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawPath == null || rawPath.isBlank()) { out.put("error", "path 不能为空"); return out; }
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法"); return out; }
        boolean exists = Files.exists(p) && Files.isDirectory(p);
        String dir = p.toString();
        boolean isGit = exists && Git.isRepo(dir);
        out.put("path", dir);
        out.put("exists", exists);
        out.put("writable", exists && Files.isWritable(p));
        out.put("git", isGit);
        if (isGit) {
            out.put("branch", Git.branch(dir));
            out.put("head", Git.head(dir));
        }
        // 自己不是仓库不代表没版本管理：装着子仓库的容器目录要按子仓库报，
        // 否则「这个目录有 7 个仓库、每个都有未提交改动」会被显示成「不是 git 仓库、没有改动」。
        List<Map<String, Object>> repos = new ArrayList<>();
        List<String> files = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        if (exists) {
            Git.Scan sc = Git.scanForView(dir, Git.REPO_CAP);   // 展示路：30 秒内同一工作区不重走目录走查（第五十四批）
            // 一个仓库两条命令（变更清单、分支），串行＝仓库数 × 两次进程启动。
            // /api/workspaces?stat=true 已经在按工作区并行了，这里再按仓库并行；次序仍按 scan 给的走。
            List<Git.Root> rs = sc.roots();
            List<RepoStat> probed = java.util.stream.IntStream.range(0, rs.size()).parallel()
                .mapToObj(i -> repoStat(rs.get(i), dir)).collect(java.util.stream.Collectors.toList());
            for (RepoStat pr : probed) {
                repos.add(pr.row());
                String pfx = pr.prefix();
                for (String s : pr.changed()) { if (files.size() < 500) files.add(pfx + s); }
                if (pr.note() != null) notes.add(pr.note());
            }
            notes.addAll(sc.notes());
        }
        out.put("repos", repos);
        out.put("notes", notes);
        out.put("dirty", !files.isEmpty());
        out.put("changedCount", files.size());
        if (exists) {
            try (Stream<Path> s = Files.list(p)) {
                out.put("entries", s.limit(500).count());
            } catch (IOException ignore) { }
        }
        return out;
    }

    /** 一个仓库体检下来的几样：给界面的那一行、仓库相对工作目录的前缀、变更清单、读不到时的原因。 */
    private record RepoStat(Map<String, Object> row, String prefix, List<String> changed, String note) {}

    /**
     * 只读地探一个仓库（变更清单 + 分支）。要起两条 git，所以只在并行流里调用，且只碰自己的局部变量。
     *
     * <p>变更清单走 {@link Git#statusUnder}：svn 那一份与目录树共用同一张副本快照
     * （切工作区时树和这张卡片同时到，不再各起一条递归 svn status 抢同一块盘）。
     */
    private RepoStat repoStat(Git.Root r, String dir) {
        // 与目录树、改动清单共用同一张 30 秒仓库快照（Git.statusForTree）：以前这里走不缓存的
        // Git.statusUnder 再额外起一条 git branch，容器工作区第一次体检要重跑十来个仓库的
        // git status + 十来个 git branch；启动后第一次进会话页，前端又 await 这份体检，整页白等十几秒。
        // 分支名本来就在 status --porcelain -b 的头记录里，不用再起进程。
        Git.StatusList sl = Git.statusForTree(r.cmdDir());
        Map<String, Object> ri = new LinkedHashMap<>();
        ri.put("rel", r.display());
        ri.put("root", r.path());
        ri.put("kind", r.kind() == Git.Kind.GIT ? "git" : "svn");
        ri.put("label", r.label());
        ri.put("branch", r.kind() == Git.Kind.GIT ? sl.branch() : null);
        ri.put("above", !r.path().equals(dir) && (r.prefix() == null || r.prefix().isEmpty()));
        List<String> changed = new ArrayList<>();
        for (String k : sl.byRel().keySet()) if (!k.isEmpty() && !".".equals(k)) changed.add(k);
        ri.put("changedCount", changed.size());
        return new RepoStat(ri, r.prefix() == null || r.prefix().isEmpty() ? "" : r.prefix() + "/",
            changed, sl.note());
    }

    /**
     * 「改动清单」视图：把工作区下面每个仓库此刻未提交的改动摊平成一组组，让用户整组勾选，
     * 不用逐层展开文件夹。只读——一个仓库一条 status 命令，不读任何文件正文。
     *
     * <p>为什么不在前端把目录树递归展开凑出来：那要按层发 N 次 /api/fs/list，每层还各起一次
     * status，一个几十层的工程能把抽屉点死；这里一个仓库一条 {@code status --porcelain -z -b -uall}
     * （免锁那次开关放在 {@code git} 后面，见 {@link Git#statusUnder}），分支名与「还没有第一次提交」
     * 也从这同一条里拿，仓库之间再并行。整条链路的进程启动次数＝仓库数 1（外加认工作目录归属那一次）。
     * 本机 10 个仓库 / 102 个改动文件实测：最初 9.2 秒 → 一条 status 兼问分支 3.1 秒 →
     * 再去掉每仓库一次的 {@code rev-parse} 并改免锁 <b>1.45～1.69 秒</b>（同一份清单，一个文件没少）。
     *
     * <p>不在任何仓库里的文件不会出现在这份清单里——它提交不了（git/svn 都不认），列出来只会让人
     * 勾完再逐条收到「轮不到」。这条边界在界面头部恒显，不靠悬停。
     */
    public Map<String, Object> changes(String rawPath) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        if (rawPath == null || rawPath.isBlank()) { out.put("error", "path 不能为空"); return out; }
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", p.toString());
        if (!Files.isDirectory(p)) { out.put("error", "目录不存在或不是目录: " + p); return out; }
        List<String> notes = new ArrayList<>();
        // 第三个参数 false＝「这一路不问基线」：这份清单只列文件，界面上没有基线那一列，
        // 走原来的 scan 就要为每个仓库白起一次 rev-parse（本机一次进程启动 365～550 毫秒，
        // 10 个仓库并行就是 1.3～1.8 秒）。没有第一次提交这件事改由 status 那条头记录说，见 changeGroup。
        Git.Scan sc = Git.scanForView(p.toString(), Git.REPO_CAP, false);   // 展示路：走查结果 30 秒内复用（第五十四批）
        long tScan = System.nanoTime();
        notes.addAll(sc.notes());
        // 一个仓库一条 status、仓库之间并行：串行就是「仓库数 × 一次进程启动」，
        // 本机这个容器目录有 10 个仓库，串行点下去要九秒多（见 Git.statusUnder 的说明）。
        // parallel stream 仍按遭遇顺序收集，分组次序与 scan 给出的一致。
        List<Git.Root> rs = sc.roots();
        List<Map<String, Object>> repos = java.util.stream.IntStream.range(0, rs.size()).parallel()
            .mapToObj(i -> changeGroup(rs.get(i))).collect(java.util.stream.Collectors.toList());
        long tRepos = System.nanoTime();
        int total = 0;
        for (Map<String, Object> ri : repos) total += ((List<?>) ri.get("files")).size();
        out.put("repos", repos);
        out.put("notes", notes);
        out.put("total", total);
        // 三段时间恒显给界面与日志：这份清单慢的时候，要能说出是「找仓库」慢还是「问每个仓库」慢，
        // 否则只能看到「点了半天」，无从判断该改哪一处。
        out.put("scanMs", (tScan - t0) / 1_000_000L);
        out.put("statusMs", (tRepos - tScan) / 1_000_000L);
        out.put("ms", (tRepos - t0) / 1_000_000L);
        out.put("repoCount", rs.size());
        return out;
    }

    /**
     * 平台替 agent 落盘之后的那一下作废——三条通道（ACP 文件桥、平台 Agent 的 write_file/edit_file、
     * 执行器的 patch）共用这一个口，界面自己保存文件也走它。
     *
     * <p>为什么单独立一条：这三处原先要么整表清（一轮写几十个文件就把别的仓库刚焐热的快照反复洗掉，
     * 见 {@link Git#dropStatusCacheFor}），要么一条都不清（那两条通道写完不动缓存，界面上「任务明明写了
     * 文件，清单里还是老样子」）。一个文件动的是它自己那个仓库，就只作废那个仓库；正文缓存的键里带
     * 大小与修改时间，也只摘它自己那几条。
     *
     * @param listingChanged 这一次是不是让「目录里有哪些文件」变了：新建、改名过来、删除算变；
     *                       只改已有文件的内容不算（那不影响走查快照，正文缓存的键自己会换）
     */
    public static void afterDiskWrite(Path f, boolean listingChanged) {
        if (f == null) return;
        Git.dropStatusCacheFor(f);
        FsSearch.invalidateFile(f, listingChanged);
    }

    /** 一个仓库的那一组：分支与状态取自同一条 {@code status --porcelain -z -b}，不再各起一次 git。
     *  第五十四批起走 {@link Git#statusForTree}：git 复用整仓快照（30 秒 TTL，与目录树同一份），
     *  清单在这个窗口里反复点只花一次内存过滤；svn 本来就走 svnSnap，口径不变。
     *  仓库根自己就是 base，快照按前缀筛出来的就是全仓清单，上限与老路同为 500 条。 */
    private Map<String, Object> changeGroup(Git.Root r) {
        String base = r.cmdDir();
        Git.StatusList sl = Git.statusForTree(base);
        Map<String, Object> ri = new LinkedHashMap<>();
        ri.put("repo", r.path());
        ri.put("kind", r.kind() == Git.Kind.GIT ? "git" : "svn");
        ri.put("display", r.display());
        ri.put("branch", sl.branch());
        // 领先/落后直接取 status 头记录里的 [ahead N]/[behind N]（零额外进程）；读不到就不放这两个键，
        // 界面念「未上报」，不填 0 冒充「没有未推送的提交」。
        if (sl.ahead() != null) ri.put("ahead", sl.ahead());
        if (sl.behind() != null) ri.put("behind", sl.behind());
        ri.put("note", groupNote(r, sl));
        List<Map<String, Object>> files = new ArrayList<>();
        Path bdir = Path.of(base);
        for (Map.Entry<String, String> en : sl.byRel().entrySet()) {
            String rel = en.getKey();
            // svn 整层没纳入时 byRel 只有「.」这一条，它说的是目录自己，不是一份能勾的文件
            if (rel.isEmpty() || ".".equals(rel)) continue;
            Path abs = bdir.resolve(rel);
            if (Files.isDirectory(abs)) continue;
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("path", abs.toString());
            fm.put("rel", rel);
            fm.put("status", en.getValue());
            // git 报了改动不等于盘上还有这个文件：AD（索引里挂着新增、文件随后被改名或删掉）这类
            // 状态词已经是「删」，但界面要能说出「磁盘上现在没有它」这句原话，不能只丢一个药丸。
            fm.put("exists", Files.isRegularFile(abs));
            // 「从没进过 HEAD、盘上又没了」的那一档单独说：它在这份清单里没有任何可做的动作
            // （提交交不了它，删除也早发生了），界面据此不列成一行，只在组上留一句它在干什么。
            fm.put("phantom", sl.phantom().contains(rel));
            files.add(fm);
        }
        files.sort(Comparator
            .comparingInt((Map<String, Object> f) -> sev(f.get("status")))
            .thenComparing(f -> (String) f.get("rel")));
        ri.put("files", files);
        return ri;
    }

    /**
     * 这一组要念出口的一句原因，没有就 null。
     *
     * <p>「还没有第一次提交」这句话原先由 {@code rev-parse} 失败来发现（一个仓库多起一次进程），
     * 现在同一条 status 的头记录里本来就写着 {@code No commits yet on …}，照着它说即可。
     * 注意这条只在 status 问成功时才可能给出：命令没跑成时念的是「读不到状态」那句，不拿没问出来
     * 冒充「一次提交都没有」。
     */
    private static String groupNote(Git.Root r, Git.StatusList sl) {
        if (sl.repo() == null) {
            return "读不到这个仓库此刻的版本状态（目录没了或命令没跑成），这一组先不列";
        }
        if (sl.note() != null) return sl.note();
        if (sl.initial()) {
            return "这个仓库还没有第一次提交，下面列的每一份都在等着进 git——提交这一步照样从这里勾着做";
        }
        return null;
    }

    /** 分组清单里的排序档：越该被看见的越靠前；认不出的状态排最后，不装作它是「干净」。 */
    private static int sev(Object status) {
        int i = SEVERITY.indexOf(String.valueOf(status));
        return i < 0 ? SEVERITY.size() : i;
    }

    /**
     * 「在资源管理器里打开这个文件夹」：文件抽屉里那枚 git/svn 标识与「打开目录」按钮走这里。
     * 只是把本机的一个窗口叫到前面——不读正文、不跑仓库命令、不写盘。
     *
     * <p>为什么要试好几条路：本机安全策略按<b>父进程</b>拦新建进程，java 派生的外壳一律 {@code CreateProcess
     * error=5}（同一类拦法在本机 {@code Notifier.probePowerShell} 上量过：powershell 换绝对路径、换 cmd 中转都拦得住）。
     * 第五十一批实测这一条也一样：只起 {@code explorer.exe} 时，点标签返回的就是「拒绝访问」，功能看着像坏了。
     * 所以顺序是「不惊动新建进程」的在前：AWT 的 {@code Desktop.open} 走 ShellExecute，由已经在跑的 shell
     * 开这个窗口，父进程不是我们的 JVM；后面才是 explorer.exe / cmd /c start / rundll32 三种起进程的开法。
     * 哪条成了回在 {@code via} 里，全不成把<b>每一条</b>的原因并起来回给界面——不静默换路、也不只报最后一条。
     *
     * <p>传进来的是单个参数，不拼命令行，中文/空格/括号路径都不会被当成语法（{@code cmd /c start} 那条除外，
     * 它只经 cmd 转一次，路径仍是一个独立参数）。
     */
    public Map<String, Object> revealDir(String rawPath) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawPath == null || rawPath.isBlank()) { out.put("error", "path 不能为空"); return out; }
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        if (!Files.exists(p)) { out.put("error", "目录不存在: " + p); return out; }
        Path dir = Files.isDirectory(p) ? p : p.getParent();
        if (dir == null) { out.put("error", "这个路径没有所在目录: " + p); return out; }
        List<String> why = new ArrayList<>();
        for (String route : revealRoutes(System.getProperty("os.name", "").toLowerCase(Locale.ROOT))) {
            String bad = tryReveal(route, dir);
            if (bad == null) {
                out.put("ok", true);
                out.put("path", dir.toString());
                out.put("via", route);
                return out;
            }
            why.add(route + "：" + bad);
        }
        out.put("error", "没能打开这个目录（试了 " + String.join(" / ", why) + "）");
        out.put("tried", why);
        return out;
    }

    /** 这台系统上打开目录的几条路，从最不依赖「我们的 JVM 能不能新建进程」排起。 */
    static List<String> revealRoutes(String osLower) {
        if (osLower.contains("win")) return List.of("awt-desktop", "explorer", "cmd-start", "rundll32");
        if (osLower.contains("mac")) return List.of("awt-desktop", "open");
        return List.of("awt-desktop", "xdg-open");
    }

    /** 走一条路打开目录：开成回 null，没开成回这一路的原因（只留一行，多条并起来还要给界面看）。 */
    private static String tryReveal(String route, Path dir) {
        try {
            String t = dir.toString();
            switch (route) {
                case "awt-desktop" -> java.awt.Desktop.getDesktop().open(dir.toFile());
                case "explorer" -> new ProcessBuilder("explorer.exe", t).start();
                case "cmd-start" -> new ProcessBuilder("cmd.exe", "/c", "start", "", t).start();
                case "rundll32" -> new ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", t).start();
                case "open" -> new ProcessBuilder("open", t).start();
                default -> new ProcessBuilder("xdg-open", t).start();
            }
            return null;
        } catch (Throwable e) {
            String m = e.getMessage();
            if (m == null || m.isBlank()) m = e.getClass().getSimpleName();
            m = m.trim().replaceAll("\\s+", " ");
            return m.length() > 120 ? m.substring(0, 120) + "…" : m;
        }
    }

    /**
     * 读一个文件的正文给界面看（结果里写出的 .md 报告、文件树里点开的源码都走这里）。
     * 口径与 /api/fs/list 一致：服务只监听 127.0.0.1，本机本来就能全盘浏览，所以不做「根目录白名单」
     * ——白名单会把用户真正要打开的文件（例如 ~/.qoder/projects/ 下那份报告）挡在外面，反而像坏了。
     * 围栏是内容级的：凭据文件、平台配置目录、.git 内部不读；二进制不硬塞；超上限只给开头一段。
     *
     * @param fencedDirs 这些目录（含子目录）下的文件一律不读，由调用方从 Config 推出来，前端传不进来。
     */
    public Map<String, Object> read(String rawPath, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawPath == null || rawPath.isBlank()) { out.put("error", "path 不能为空"); return out; }
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", p.toString());
        out.put("name", p.getFileName() == null ? "" : p.getFileName().toString());
        if (!Files.exists(p)) { out.put("error", "文件不存在: " + p); return out; }
        if (Files.isDirectory(p)) { out.put("error", "这是文件夹不是文件——在文件树里点开它就行"); return out; }
        String why = refuse(p, fencedDirs);
        if (why != null) { out.put("error", why); out.put("refused", true); return out; }
        long size;
        try { size = Files.size(p); } catch (IOException e) { out.put("error", "读不到文件大小: " + e.getMessage()); return out; }
        out.put("size", size);
        byte[] raw;
        try { raw = readCapped(p); }
        catch (IOException e) { out.put("error", "无法读取: " + e.getMessage()); return out; }
        if (looksBinary(raw)) {
            out.put("binary", true);
            // .class 是唯一有现成桥的"二进制"：fsRead 的 .class 分支据此改交反编译产物（第五十七批）。
            // 其余二进制照旧一句话拒绝，口径不变。
            if (Decompiler.isClassBytes(raw)) out.put("classFile", true);
            // 图片（第六十五批）：正文给不出、但界面能直接看——标 image:true 让编辑器进预览视图，
            // <img> 走 /api/fs/raw 原样输出（不经过 fsRead 的正文通道）。
            String ln = p.getFileName().toString().toLowerCase();
            boolean image = ln.endsWith(".png") || ln.endsWith(".jpg") || ln.endsWith(".jpeg")
                || ln.endsWith(".gif") || ln.endsWith(".webp") || ln.endsWith(".bmp") || ln.endsWith(".ico");
            if (image) {
                out.put("image", true);
                out.put("error", "这是图片文件：编辑器里直接显示预览（只读）。");
                return out;
            }
            out.put("error", "这个文件是二进制（开头有 0x00 字节），界面不展示正文。路径已复制得到，用系统编辑器打开。");
            return out;
        }
        String text = decode(raw);
        boolean capped = UiLimits.overRead(size);
        if (capped) {
            // 按字节上限截一刀后退回最后一个整行：留半行看起来像文件坏了
            int cut = text.lastIndexOf('\n');
            text = cut > 0 ? text.substring(0, cut) : text;
        }
        // 编码口径恒显给界面（用户要求「保存不能改变原文件编码」，那界面先要看得见它是什么编码）。
        // BOM 那个不可见字符从正文里剥掉再交出去：留着它在编辑框里第一位，用户看不见也删不干净，
        // 存回去就成了双 BOM；写回时由 detect() 按盘上那份原样补回来。
        Enc enc = detect(raw);
        if (text.length() > 0 && text.charAt(0) == (char) 0xFEFF) text = text.substring(1);
        out.put("content", text);
        out.put("chars", text.length());
        out.put("truncated", capped);
        if (capped) out.put("note", "文件 " + (size / 1024) + " KB 超过界面读取上限 " + readMaxLabel()
            + "，这里只有开头一段。");
        // 编辑口要的三样：mtime（判「你手里那版是否还和盘上一致」）、编码口径（恒显给用户看）、能不能改。
        // mtime 取不到就单独说明，不写 0——0 会被读成「1970 年改的」，冲突判定也跟着失灵。
        try { out.put("mtime", Files.getLastModifiedTime(p).toMillis()); }
        catch (IOException e) { out.put("mtimeNote", "读不到这个文件的修改时间（" + e.getMessage() + "），保存时无法判冲突"); }
        out.put("charset", enc.charset());
        out.put("bom", enc.bom());
        out.put("eol", enc.eol());
        out.put("editable", enc.writable() && !capped);
        if (!enc.writable()) out.put("editNote", enc.why());
        else if (capped) out.put("editNote", "文件超过 " + readMaxLabel()
            + "，界面只拿到开头一段，存回去会把后面丢掉，所以这一份只能看不能改"
            + "（要整份都能看能改，改 config/agenthub.yaml 的 ui.file-read-max-kb，重启服务生效）。");
        return out;
    }

    /**
     * 一份文件「原本的写法」：字符集、有没有 BOM、行尾是哪一种，外加能不能按原样写回去。
     *
     * @param writable false 时 {@code why} 必非空——「不能改」这件事必须说得出原因，不能只给一个灰按钮
     */
    public record Enc(String charset, boolean bom, String eol, boolean writable, String why) {}

    /** 行尾档位：整本文件只见过 \r\n 才算 CRLF，只见过 \n 才算 LF，其余（老 Mac 的 \r、两种混着来）算混合。 */
    public static final String EOL_CRLF = "CRLF";
    public static final String EOL_LF = "LF";
    public static final String EOL_MIXED = "混合";

    /**
     * 从盘上那份字节里读出口径——<b>只看字节，不看后缀</b>。
     * 后缀在这儿没有发言权：中文老工程里 .java/.jsp 是 GBK 的不少，按后缀猜会把两份都弄坏。
     * 判定顺序与 {@link #decode} 完全一致（UTF-8 严格 → GBK → Latin-1 兜底），
     * 并且额外验一次「按这个字符集编回去还是不是原来那些字节」——round-trip 不过就判不可写，
     * 因为那时「存盘不改编码」这句话没人能保证。
     */
    static Enc detect(byte[] raw) {
        boolean bom = raw.length >= 3 && (raw[0] & 0xFF) == 0xEF
            && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF;
        byte[] body = bom ? java.util.Arrays.copyOfRange(raw, 3, raw.length) : raw;
        int lf = 0, cr = 0, crlf = 0;
        for (int i = 0; i < body.length; i++) {
            int b = body[i] & 0xFF;
            if (b == 10) lf++;
            else if (b == 13) { cr++; if (i + 1 < body.length && body[i + 1] == 10) crlf++; }
        }
        int loneLf = lf - crlf, loneCr = cr - crlf;
        String eol = crlf > 0 && loneLf == 0 && loneCr == 0 ? EOL_CRLF
            : (crlf == 0 && loneCr == 0 && loneLf > 0 ? EOL_LF : (body.length == 0 ? EOL_LF : EOL_MIXED));
        String charset = strictUtf8(body) != null ? "UTF-8" : null;
        boolean roundTrip = true;
        if (bom && charset == null) return new Enc("UTF-8", true, eol, false,
            "这份文件带着 UTF-8 的 BOM，但正文里有按 UTF-8 解不动的字节（多半是坏了一半的文件），"
            + "界面按兜底口径读出来给你看，但这一份不能编辑。");
        if (charset == null && !bom) {
            try {
                java.nio.charset.Charset gbk = java.nio.charset.Charset.forName("GBK");
                String s = decodeWith(body, gbk, true);
                if (s != null && java.util.Arrays.equals(s.getBytes(gbk), body)) charset = "GBK";
                else roundTrip = false;
            } catch (Exception ignore) { roundTrip = false; }
        }
        if (charset == null) {
            return new Enc("Latin-1", bom, eol, false,
                "这份文件既不是 UTF-8 也不是能还原的 GBK，界面只能按兜底口径读出来看看，"
                + "存回去改不动编码就没法保证，所以这一份不能编辑（请用原编辑器改）。");
        }
        if (!roundTrip) return new Enc(charset, bom, eol, false, "按 GBK 解出来的正文编不回原来那些字节，这一份不能编辑。");
        // 行尾混写（CRLF 与 LF 都有，或夹着老 Mac 的 \r）照样给编辑：用户点单「小改动我要自己改了提交」。
        // 存回去时不是整本换一种写法——encode() 会逐行沿用原文件那一句的行尾，只有新敲/改过的行才补成主流那一档，
        // 这样 git 里只出现真正改过的那几行，不会因为换行尾变成全文重写。
        return new Enc(charset, bom, eol, true, null);
    }

    /** 严格解 UTF-8：解得动返回正文，解不动返回 null（不当作「空文件」）。 */
    private static String strictUtf8(byte[] body) { return decodeWith(body, java.nio.charset.StandardCharsets.UTF_8, true); }

    /**
     * 按指定字符集解码。{@code strict} 时遇到坏字节就判解不动（返回 null），
     * 这是「到底是不是这个编码」唯一的问法；非严格模式留给展示用（永不抛异常、不半字符）。
     */
    private static String decodeWith(byte[] body, java.nio.charset.Charset cs, boolean strict) {
        try {
            java.nio.charset.CharsetDecoder d = cs.newDecoder();
            if (strict) {
                d.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT);
                d.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            } else d.onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE);
            return d.decode(java.nio.ByteBuffer.wrap(body)).toString();
        } catch (Exception e) { return null; }
    }

    /**
     * 界面里改完存盘。<b>口径与 {@link #read} 对称</b>：同一套读取围栏、同一套编码判定，
     * 写回去的是「原编码 + 原 BOM + 原行尾」那份字节，只换正文。
     *
     * <p>四道门，一道都不能少（用户要的「别把工程写坏」）：
     * <ol>
     *   <li>围栏与工作区前缀：配置/密钥类一律不写；给了 workspace 就只能写它下面那一棵；</li>
     *   <li>冲突：盘上这份的 mtime 与客户端读到的不一致，说明这中间有别的东西动过它（Agent 跑完一轮、
     *       或你自己在编辑器里存了一版），直接覆盖就是把那一段工作抹掉——所以拒写，并把两边的时间都念出来，
     *       界面上留着用户刚敲的正文，给他「重读磁盘版」或「另存为新文件」两条出路；</li>
     *   <li>大文件：{@link #read} 给的是截过的开头，那种正文存回去会把后面丢掉，读接口已标 editable=false，
     *       这里再拦一道（不能只信前端）；</li>
     *   <li>备份：不在任何 git/svn 仓库里的文件没有「回退」这条路，写之前先把盘上那份原字节存进
     *       {@code runtime/data/backups/<时间戳>/} 并把路径报出来。在仓库里的不另存，靠版本库回退。</li>
     * </ol>
     *
     * <p>写本身用「同目录临时文件 + move 替换」：写一半失败时原文件还是完整的，
     * 不会留下半份正文。失败一律回 error（不是 WARN）——写盘没成却回成功，比写坏更难查。
     *
     * @param baseMtime 客户端读出这份文件时拿到的 mtime 毫秒。<b>盘上这份存在就必须带</b>：
     *                  少了它没法判断这是不是一次盲写，一律拒写（{@code saveAs} 到新路径时目标还不存在，用不上）
     * @param saveAs    true＝存成一个新文件（目标必须还不存在），用于冲突时不想覆盖盘上那份的场合
     */
    public Map<String, Object> save(String rawPath, String content, Long baseMtime, boolean saveAs,
                                    String workspace, List<Path> fencedDirs, Path backupRoot) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (content == null) { out.put("error", "content 不能为 null（没正文就没什么可存）"); return out; }
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", p.toString());
        boolean exists = Files.isRegularFile(p);
        // 围栏一条不减，只把「这条路径该已经有文件」这一条按场合分开：新建的目标本来还不存在。
        String why = refuse(p, fencedDirs, exists);
        if (why != null) { out.put("error", "这个文件不让从界面里写：" + why); out.put("refused", true); return out; }
        if (p.getParent() != null && !Files.isDirectory(p.getParent())) {
            out.put("error", "这个文件所在的目录已经不在了：" + p.getParent() + "。没有写任何东西。");
            return out;
        }
        if (workspace != null && !workspace.isBlank()) {
            Path w;
            try { w = Paths.get(workspace).toAbsolutePath().normalize(); }
            catch (InvalidPathException e) { out.put("error", "工作区路径不合法: " + workspace); return out; }
            if (!p.startsWith(w)) {
                out.put("error", "这个文件不在选定的工作区 " + w + " 下面，界面里不写它。");
                out.put("refused", true); return out;
            }
        }
        if (Files.isDirectory(p)) { out.put("error", "这是文件夹不是文件，界面里不写目录。"); return out; }
        if (saveAs && exists) { out.put("error", "另存为新文件：这个路径上已经有文件了，不覆盖。" + p); return out; }
        if (!saveAs && !exists) {
            out.put("error", "文件不存在（可能被移动或删掉了）：要用「另存为新文件」再存吗？" + p); return out;
        }

        Enc enc;
        long diskMtime = -1;
        // 盘上原字节留一份：混合行尾的文件要按原样逐行沿用行尾（见 encode），只有真改过的行才换写法
        byte[] raw = null;
        if (exists) {
            long size;
            try { size = Files.size(p); } catch (IOException e) { out.put("error", "读不到文件大小: " + e.getMessage()); return out; }
            if (UiLimits.overRead(size)) {
                out.put("error", "文件 " + (size / 1024) + " KB 超过界面读取上限 " + readMaxLabel()
                    + "，界面里的正文只是开头一段，存回去会把后面丢掉，所以这一份不写。");
                return out;
            }
            try { raw = Files.readAllBytes(p); } catch (IOException e) { out.put("error", "读不到文件: " + e.getMessage()); return out; }
            enc = detect(raw);
            if (!enc.writable()) { out.put("error", enc.why()); out.put("charset", enc.charset()); return out; }
            try { diskMtime = Files.getLastModifiedTime(p).toMillis(); }
            catch (IOException e) { out.put("error", "读不到文件的修改时间，无法确认这一版还和盘上一致，不写: " + e.getMessage()); return out; }
            if (baseMtime == null) {
                out.put("error", "没带这份文件读出来时的修改时间（baseMtime），这次不写：盘上已经有这份文件，"
                    + "少了这个时间就没法判断它在你编辑这段时间里被动过没有。关掉这一页重新打开再存一次就行。");
                out.put("diskMtime", diskMtime);
                out.put("conflict", true);
                return out;
            }
            if (baseMtime != diskMtime) {
                out.put("conflict", true);
                out.put("diskMtime", diskMtime);
                out.put("error", "盘上这一份在你读出来之后又被动过：你读到的是 " + at(baseMtime)
                    + "，现在盘上是 " + at(diskMtime) + "。这一步没有写任何东西，你刚改的正文还在编辑框里。"
                    + "要么重读磁盘那份再改，要么用「另存为新文件」留下你这一版。");
                return out;
            }
        } else {
            enc = new Enc("UTF-8", false, EOL_LF, true, null);
        }

        byte[] bytes;
        try { bytes = encode(content, enc, raw); }
        catch (Exception e) {
            out.put("error", "这份正文按 " + enc.charset() + " 编不出来（里面有这个编码写不下的字符）："
                + e.getClass().getSimpleName() + " " + e.getMessage() + "。没有写任何东西，原文件还是原来那份。");
            return out;
        }

        String backup = null;
        String vcsRepo = null;
        if (exists) {                                  // saveAs 到这里必然还不存在，不用再看那个旗标
            vcsRepo = com.agenthub.artifact.Git.repoOf(p.toString());
            if (vcsRepo == null) {
                try { backup = backupOriginal(p, backupRoot); }
                catch (IOException e) {
                    out.put("error", "这个文件不在任何 git/svn 仓库里，改之前要先留一份原样备份，但备份没写成（"
                        + e.getMessage() + "），所以这一步没有动原文件。");
                    return out;
                }
            }
        }

        Path tmp = p.resolveSibling(p.getFileName().toString() + ".agenthub-tmp-" + System.nanoTime());
        try {
            Files.write(tmp, bytes);
            try { Files.move(tmp, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ame) {
                Files.move(tmp, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignore) { }
            out.put("error", "写盘没成功（" + e.getClass().getSimpleName() + ": " + e.getMessage()
                + "）。原文件没动过——要是这个文件正被别的程序占着（IDE、Tomcat 那类），关掉它再存一次。");
            if (backup != null) out.put("backup", backup);
            return out;
        }
        out.put("ok", true);
        out.put("bytes", bytes.length);
        out.put("charset", enc.charset());
        out.put("bom", enc.bom());
        out.put("eol", enc.eol());
        out.put("mtime", nowMtime(p));
        if (vcsRepo != null) out.put("repo", vcsRepo);
        if (backup != null) out.put("backup", backup);
        out.put("note", (exists ? "已存回 " : "新建 ") + enc.charset()
            + (enc.bom() ? "（带 BOM）" : "（不带 BOM）") + " · 行尾 " + enc.eol()
            + (vcsRepo != null ? " · 这个文件在版本库里，回退走 git/svn" : "")
            + (backup == null ? "" : " · 这一份不在版本库里，改前那份备份在 " + backup));
        return out;
    }

    /**
     * 树里右键「重命名」那一步：只改名字，不改内容，也不跨目录搬。
     *
     * <p>四道闸，一条都不减：源路径过 {@link #refuse}（平台配置目录、密钥名、.git 内部一律不动）；
     * 新名字不许带路径分隔符、不许是 {@code .} / {@code ..}（那等于把文件搬到别处或指到父目录去）；
     * 目标也过一遍 refuse（按「还没有这个文件」判，围栏照旧）；目标已经存在就直接拒，不覆盖、不合并。
     *
     * <p>大小写改名单独判一次：Windows 那套文件系统不分大小写，{@code a.sql → A.sql} 在它眼里是同一个
     * 路径，{@code Files.move} 会静默什么都不做。这里不假装成功，直接把「这台机器的名字不分大小写」
     * 这句实话回给界面——用户以为改成了、其实没改，比报一个错更坑。
     *
     * <p>版本库里的文件用普通改名（不是 {@code git mv}）：git 会看成「删一个 + 增一个」，
     * 改动清单里两行都在，提交时一起交上去即可。这一点写进 note，不让人以为名字在库里是原地改的。
     */
    public Map<String, Object> rename(String rawPath, String rawTo, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path from;
        try { from = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "原路径不合法: " + rawPath); return out; }
        String to = rawTo == null ? "" : rawTo.trim();
        out.put("from", from.toString());
        if (!Files.exists(from, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            out.put("error", "这个路径在盘上已经不在了（可能被移动或删掉了）：什么都没动。" + from);
            return out;
        }
        String why = refuse(from, fencedDirs, true);
        if (why != null) { out.put("error", "这个名字不让从界面里改：" + why); out.put("refused", true); return out; }
        if (to.isEmpty()) { out.put("error", "新名字是空的：没有改名。"); return out; }
        if (to.contains("/") || to.contains("\\") || to.indexOf('\0') >= 0) {
            out.put("error", "新名字只能是一个名字，不能带路径（带 / 或 \\ 就成了搬家，这一条路不做）：「" + to + "」");
            return out;
        }
        if (to.equals(".") || to.equals("..")) { out.put("error", "新名字不能是 . 或 ..：没有改名。"); return out; }
        if (ILLEGAL_NAME_CHARS.chars().anyMatch(c -> to.indexOf((char) c) >= 0)
            || to.chars().anyMatch(c -> c < 32)) {
            out.put("error", "新名字里有这台机器不允许的字符（\\ / : * ? \" < > | 与控制字符）：「" + to + "」");
            return out;
        }
        String old = from.getFileName().toString();
        if (old.equals(to)) { out.put("error", "新名字和原来一样：什么都没动。"); return out; }
        Path target = from.resolveSibling(to);
        String whyTo = refuse(target, fencedDirs, false);
        if (whyTo != null) { out.put("error", "改成这个名字会被围栏挡住：" + whyTo); out.put("refused", true); return out; }
        boolean existsTo = Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        // 只差大小写的改名在 Windows 上会走到这里：不分大小写的文件系统里 target 就是 from 自己，
        // Files.exists 当然为 true。这时候不能报「已经有这个文件」（那是假话，目录里并没有两份），
        // 要说清「这台机器不分大小写，改不出效果」——用 isSameFile 判，一次读盘，不在用户目录里建探针。
        boolean sameFile;
        try { sameFile = Files.isSameFile(from, target); } catch (IOException e) { sameFile = false; }
        if (existsTo && !sameFile) {
            out.put("error", "同一个目录里已经有叫「" + to + "」的了，不覆盖它：" + target);
            out.put("exists", true);
            return out;
        }
        if (sameFile) {
            out.put("error", "这台电脑的文件系统不分大小写：「" + old + "」和「" + to + "」是同一个名字，改不出效果。"
                + "要真换成这个写法，得先改成一个中间名（比如 " + old + ".tmp-rename）再改成「" + to + "」。");
            out.put("caseOnly", true);
            return out;
        }
        try {
            Files.move(from, target);
        } catch (IOException e) {
            out.put("error", moveFail(e, from, target));
            return out;
        }
        out.put("ok", true);
        out.put("to", target.toString());
        out.put("name", to);
        out.put("directory", Files.isDirectory(target));
        String repo = com.agenthub.artifact.Git.repoOf(target.toString());
        out.put("note", "已改名 " + old + " → " + to
            + (repo == null ? " · 这个路径不在 git/svn 仓库里，改完就是盘上的样子"
              : " · 这个文件在版本库里：git 会把它看成「删掉旧的 + 新增这个」（改动清单里两行都在，一起提交即可），"
                + "不是原地改名"));
        return out;
    }

    /**
     * 树里右键那一步「删除」：<b>任何文件都能删</b>（第六十四批补，用户点单）——不再只限「还没纳入版本管理」的
     * （原来那条 {@code Git.deleteUntracked} 只收此刻仍是 ?? 的，已纳管的一律拒）。
     * 两种下场在确认弹层里都写明，用户点了确认才动手：
     * 已纳管的删掉后版本库把它记成「已删除未提交」，右键「还原到已提交版本」随时找回（找回的是删前提交过的那一版）；
     * 未纳管的删了就是没了。删的对象在版本库之外，这一步不发任何 git 命令、不动暂存区。
     *
     * <p>闸与 {@link #rename} 同一套口径，一条不减：路径过 {@link #refuse} 写围栏
     * （平台配置目录、密钥名、.git 内部一律拒）；只收普通文件——整棵目录的删除不在右键这一步
     * （体积与破坏面都大一个量级，去资源管理器或走版本库）。
     */
    public Map<String, Object> deleteFile(String rawPath, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", p.toString());
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            out.put("error", "这个文件在盘上已经不在了（可能被移动或删掉了）：什么都没动。" + p);
            return out;
        }
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            out.put("error", "这一条是文件夹：整棵目录的删除不在右键这一步里（走版本库那条路，或到资源管理器里删）。" + p);
            return out;
        }
        String why = refuse(p, fencedDirs, true);
        if (why != null) { out.put("error", "这个文件不让从界面里删：" + why); out.put("refused", true); return out; }
        try {
            Files.delete(p);
        } catch (IOException e) {
            String s = e.toString();
            out.put("error", "删的时候系统不让："
                + (s.contains("being used by another process") ? "文件正被别的程序占用（关掉占它的程序再试）" : s));
            return out;
        }
        out.put("ok", true);
        out.put("path", p.toString());
        String repo = com.agenthub.artifact.Git.repoOf(p.toString());
        out.put("note", "已删除 " + p.getFileName()
            + (repo == null ? " · 这个路径不在 git/svn 仓库里，删了就是没了"
              : " · 版本库把它记成「已删除未提交」：反悔了在右键里点「还原到已提交版本」找回（找回的是删前提交过的那一版）"));
        return out;
    }

    /**
     * 图片预览的原样读（第六十五批）：编辑器图片视图的 &lt;img&gt; 直接指到 /api/fs/raw，这条是它的后端。
     * 读围栏与 {@link #read} 同一套（凭据文件、平台配置目录、.git 内部拒）；只收普通文件；
     * 30MB 上限——预览不是下载器，超了让用户自己去资源管理器。拒绝/超限/不存在都返回 null，
     * 由调用方统一回 404，不把「为什么拒绝」回给浏览器（那等于给公网探测者递情报）。
     */
    public byte[] readRaw(String rawPath, List<Path> fencedDirs) {
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (Exception e) { return null; }
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return null;
        try { if (Files.size(p) > 30L << 20) return null; } catch (IOException e) { return null; }
        if (refuse(p, fencedDirs, true) != null) return null;
        try { return Files.readAllBytes(p); } catch (IOException e) { return null; }
    }

    /** 一次「粘贴」最多拷多少条目／多少字节：超了就回一句实话，让人去资源管理器（见 {@link #measureCopy}）。 */
    private static final long COPY_MAX_ENTRIES = 50_000;
    private static final long COPY_MAX_BYTES = 2L << 30;

    /**
     * 树里右键那一步「复制 → 粘贴到这里」：把一份文件或整个文件夹<b>拷</b>进目标目录，原件一行不动。
     *
     * <p>这是复制不是移动——所以不需要「剪切」那半套：移动会把原件从版本库里抽走，那是另一条更大的闸，
     * 用户要的是「在别的目录也来一份」。
     *
     * <p>闸与 {@link #rename} 同一套口径，一条不减：源过 {@link #refuse}（平台配置目录、密钥名、
     * .git 内部一律不许从界面里拷走——复制正好是绕过只读围栏把密钥搬到别处的路子，所以这一条比改名更要紧）；
     * 递归树里的每个文件／目录也逐项过同一道围栏，任一项命中就整份拒拷，不能跳过后假装成功；
     * 目标目录过一遍（不许粘进围栏里）；算出来的落点再过一遍；同名自动改名，不覆盖不合并；
     * 不许把一个目录粘到它自己或它自己的子目录里（那是自我递归，会把盘填满）。
     *
     * <p>拷之前先数一遍条目与字节（{@link #measureCopy}），同一趟里做递归围栏预检：这个口是点一下菜单就跑的，
     * 几个 G 的依赖目录整棵拷进来会把这条 HTTP 线程挂几十秒，界面看起来就是「点了没反应」。超上限就明说去资源管理器，
     * 不假装在做；预检读不动也整份拒拷。符号链接与非普通文件不拷（跟 {@code Files.walkFileTree} 的默认口径一致，不跟链接），
     * 跳过了几个写在 note 里，不悄悄吞掉。
     */
    public Map<String, Object> copyTo(String rawFrom, String rawToDir, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path from;
        try { from = Paths.get(rawFrom).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "源路径不合法: " + rawFrom); return out; }
        Path dir;
        try { dir = Paths.get(rawToDir).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "目标目录不合法: " + rawToDir); return out; }
        out.put("from", from.toString());
        out.put("into", dir.toString());
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
            out.put("error", "要粘的这份在盘上已经不在了（可能被移动或删掉了）：什么都没写。" + from);
            return out;
        }
        if (!Files.isDirectory(dir)) {
            out.put("error", "目标不是一个目录（不存在，或它自己就是个文件）：粘贴只往目录里放。" + dir);
            return out;
        }
        String whyFrom = refuse(from, fencedDirs, true);
        if (whyFrom != null) {
            out.put("error", "这一份不让从界面里拷走：" + whyFrom);
            out.put("refused", true);
            return out;
        }
        String whyDir = refuse(dir, fencedDirs, true);
        if (whyDir != null) { out.put("error", "粘到那里会被围栏挡住：" + whyDir); out.put("refused", true); return out; }
        String name = from.getFileName().toString();
        boolean isDir = Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS);
        Path target = dir.resolve(name);
        String whyTo = refuse(target, fencedDirs, false);
        if (whyTo != null) { out.put("error", "粘出来这个名字会被围栏挡住：" + whyTo); out.put("refused", true); return out; }
        // 同名不覆盖的落法（第五十八批）：目标已有同名 → 自动改名成「名字 - 副本.后缀」「名字 - 副本 (2).后缀」……
        // （与资源管理器同款习惯）——用户复制同目录下的一份文件改副本是高频动作，原来这里直接拒，
        // 等于把这条高频路堵死。改名后的落点重新过一次围栏（改名不能变成绕围栏的后门）；
        // 兄弟位置不构成自我递归（目录粘进自己那条在改名前已拦）。
        boolean renamed = false;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Path cand = uniqueSiblingName(target);
            String whyRenamed = refuse(cand, fencedDirs, false);
            if (whyRenamed != null) {
                out.put("error", "自动改名后的落点被围栏挡住：" + whyRenamed);
                out.put("refused", true);
                return out;
            }
            target = cand;
            renamed = true;
        }
        // 自我递归（只对目录有意义，文件没有"肚子里"可言）：把 a\b 粘到 a\b\c 里，
        // 拷的过程中新目录又会进遍历，一路套下去直到把盘填满。组件级判法：
        // target==from 或 target 在 from 的直接前缀之下才算；同父目录的兄弟位置（改名后的落点）不算。
        if (isDir && PathKey.isUnder(from.toString(), target.toString())) {
            out.put("error", "不能把这个文件夹粘到它自己或它的子目录里（会一路套下去）：源 " + from + " · 目标 " + dir);
            return out;
        }
        long[] m;
        try {
            m = measureCopy(from, fencedDirs);
        } catch (CopyRefusedException e) {
            out.put("error", "这一份里有不让从界面里拷走的条目，所以整份都没有粘贴：" + e.getMessage());
            out.put("refused", true);
            return out;
        } catch (IOException e) {
            out.put("error", "粘贴前没能完整检查这一份（" + e.getClass().getSimpleName() + ": " + e.getMessage()
                + "），所以什么都没写。源：" + from);
            return out;
        }
        if (m[2] > 0) {
            out.put("error", "这一份太大（超过 " + COPY_MAX_ENTRIES + " 个条目，或超过 "
                + (COPY_MAX_BYTES >> 30) + " GiB），这个口不做：整棵目录交给资源管理器去拷更快也更稳，"
                + "在这儿点一下会把请求挂几十秒，看着就像没反应。源：" + from);
            out.put("tooBig", true);
            return out;
        }
        long[] skipped = new long[1];
        try {
            copyTree(from, target, skipped, fencedDirs);
        } catch (CopyRefusedException e) {
            out.put("error", "粘贴已中止：递归到 " + e.getMessage()
                + " 时被同一道围栏挡住，没有静默跳过这一项。源 " + from + " · 目标 " + target);
            out.put("refused", true);
            return out;
        } catch (IOException e) {
            String m2 = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
            String head = "粘贴没成功（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）。";
            if (e instanceof java.nio.file.AccessDeniedException) head += "那一层不让写（只读、或没权限）。";
            else if (m2.contains("no space")) head += "磁盘满了。";
            out.put("error", head + " 源 " + from + " · 目标 " + target);
            return out;
        }
        long written = countTree(target);
        out.put("ok", true);
        out.put("to", target.toString());
        out.put("name", target.getFileName().toString());
        out.put("renamed", renamed);
        out.put("directory", isDir);
        out.put("entries", m[0]);
        out.put("bytes", m[1]);
        out.put("written", written);
        String repo = com.agenthub.artifact.Git.repoOf(target.toString());
        out.put("note", "已粘贴 " + target.getFileName() + "（" + (isDir ? "整个文件夹" : "文件") + " · " + m[0] + " 个条目 · "
            + Storage.human(m[1]) + "）· 原件还在原地 " + from
            + (renamed ? " · 目标同名，已自动改名成副本" : "")
            + (skipped[0] > 0 ? " · 另有 " + skipped[0] + " 个不是普通文件／目录的东西没拷（符号链接那类）" : "")
            + (repo == null ? " · 这个位置不在 git/svn 仓库里，粘完就是盘上的样子"
              : " · 这一份落在版本库里，会看成一条新增（要留就一起提交）"));
        return out;
    }

    /**
     * 一次粘贴多份（Ctrl+V、批量复制）：围栏与体积口径与 {@link #copyTo} 完全一致。
     *
     * <p>{@code onExists} 三档：{@code ask}＝先只检查，有同名就一份都不写、把 {@code conflicts} 交给界面问；
     * {@code overwrite}＝覆盖同名文件／合并同名目录；{@code rename}＝自动改名成「- 副本」再落盘。
     * 同名判断只看最外层落点；覆盖目录时里面的同名文件按覆盖处理（与资源管理器一致）。
     *
     * <p>{@code renames}（第七十四批）：冲突行上的<b>手工名字</b>（键＝源绝对路径，值＝想要的新名字）。
     * 只对 rename 档的冲突条目生效：给了就用它（严格校验——名字里带路径分隔符/解析出来不是单个文件名、
     * 或目标目录已有这个名字，都按条目报错不写盘），没给或留空照旧走「- 副本」自动名。
     */
    public Map<String, Object> pasteMany(List<String> rawPaths, String rawToDir, String onExists,
                                         Map<String, String> renames, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path dir;
        try { dir = Paths.get(rawToDir).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "目标目录不合法: " + rawToDir); return out; }
        out.put("into", dir.toString());
        if (!Files.isDirectory(dir)) {
            out.put("error", "目标不是一个目录（不存在，或它自己就是个文件）：粘贴只往目录里放。" + dir);
            return out;
        }
        String whyDir = refuse(dir, fencedDirs, true);
        if (whyDir != null) {
            out.put("error", "粘到那里会被围栏挡住：" + whyDir);
            out.put("refused", true);
            return out;
        }
        String mode = onExists == null || onExists.isBlank() ? "rename" : onExists.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("ask") && !mode.equals("overwrite") && !mode.equals("rename")) mode = "rename";

        List<Map<String, Object>> results = new ArrayList<>();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Path> froms = new ArrayList<>();
        List<Path> tos = new ArrayList<>();
        List<Boolean> replaces = new ArrayList<>();
        List<Map<String, Object>> outs = new ArrayList<>();

        for (String raw : rawPaths) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("from", raw);
            Path from;
            try { from = Paths.get(raw).toAbsolutePath().normalize(); }
            catch (Exception e) { one.put("error", "源路径不合法: " + raw); results.add(one); continue; }
            one.put("from", from.toString());
            if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
                one.put("error", "要粘的这份在盘上已经不在了（可能被移动或删掉了）：什么都没写。" + from);
                results.add(one); continue;
            }
            String whyFrom = refuse(from, fencedDirs, true);
            if (whyFrom != null) {
                one.put("error", "这一份不让从界面里拷走：" + whyFrom);
                one.put("refused", true); results.add(one); continue;
            }
            boolean isDir = Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS);
            Path target = dir.resolve(from.getFileName().toString());
            String whyTo = refuse(target, fencedDirs, false);
            if (whyTo != null) {
                one.put("error", "粘出来这个名字会被围栏挡住：" + whyTo);
                one.put("refused", true); results.add(one); continue;
            }
            boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            boolean replace = false;
            boolean renamed = false;
            if (exists && mode.equals("ask")) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("from", from.toString());
                c.put("name", from.getFileName().toString());
                c.put("to", target.toString());
                c.put("directory", isDir);
                conflicts.add(c);
                continue;
            }
            if (exists && mode.equals("rename")) {
                // 第七十四批：冲突弹层的手工名字优先——用户在输入框里改过就用它，没改照旧「- 副本」
                String custom = renames == null ? null : renames.get(from.toString());
                if (custom != null && !custom.isBlank()) {
                    String nm = custom.trim();
                    Path t2;
                    try { t2 = dir.resolve(nm); }
                    catch (Exception e) { one.put("error", "这个名字不合法：" + nm); results.add(one); continue; }
                    // 解析出来的文件名必须还是原样单个名字：带 \ / 或 .. 之类的会解析成别的层级，一律拒
                    if (!nm.equals(t2.getFileName().toString())) {
                        one.put("error", "名字里带了路径或特殊字符，不能当单个文件名用：" + nm);
                        results.add(one); continue;
                    }
                    if (Files.exists(t2, LinkOption.NOFOLLOW_LINKS)) {
                        one.put("error", "目标目录里已经有叫「" + nm + "」的了：换个名字，或选「覆盖」");
                        results.add(one); continue;
                    }
                    target = t2;
                } else {
                    target = uniqueSiblingName(target);
                }
                String whyRenamed = refuse(target, fencedDirs, false);
                if (whyRenamed != null) {
                    one.put("error", "改名后的落点被围栏挡住：" + whyRenamed);
                    one.put("refused", true); results.add(one); continue;
                }
                renamed = true;
            }
            if (exists && mode.equals("overwrite")) {
                boolean targetDir = Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS);
                if (targetDir != isDir) {
                    one.put("error", isDir
                        ? "目标位置有一个同名文件，不能用文件夹覆盖它：" + target
                        : "目标位置有一个同名文件夹，不能用文件覆盖它：" + target);
                    results.add(one); continue;
                }
                replace = true;
            }
            if (isDir && PathKey.isUnder(from.toString(), target.toString())) {
                one.put("error", "不能把这个文件夹粘到它自己或它的子目录里（会一路套下去）：源 " + from + " · 目标 " + dir);
                results.add(one); continue;
            }
            one.put("name", target.getFileName().toString());
            one.put("to", target.toString());
            one.put("renamed", renamed);
            one.put("overwritten", replace);
            froms.add(from); tos.add(target); replaces.add(replace); outs.add(one);
        }
        if (mode.equals("ask") && !conflicts.isEmpty()) {
            out.put("ok", false);
            out.put("done", 0);
            out.put("pending", true);
            out.put("conflicts", conflicts);
            out.put("results", results);
            out.put("error", "有 " + conflicts.size() + " 份同名文件：覆盖，还是重新生成一个？");
            return out;
        }

        int done = 0;
        for (int i = 0; i < froms.size(); i++) {
            Path from = froms.get(i), target = tos.get(i);
            Map<String, Object> one = outs.get(i);
            boolean isDir = Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS);
            long[] m;
            try {
                m = measureCopy(from, fencedDirs);
            } catch (CopyRefusedException e) {
                one.put("error", "这一份里有不让从界面里拷走的条目，所以整份都没有粘贴：" + e.getMessage());
                one.put("refused", true); results.add(one); continue;
            } catch (IOException e) {
                one.put("error", "粘贴前没能完整检查这一份（" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "），所以什么都没写。源：" + from);
                results.add(one); continue;
            }
            if (m[2] > 0) {
                one.put("error", "这一份太大（超过 " + COPY_MAX_ENTRIES + " 个条目，或超过 "
                    + (COPY_MAX_BYTES >> 30) + " GiB），这个口不做：整棵目录交给资源管理器去拷更快也更稳。源：" + from);
                one.put("tooBig", true); results.add(one); continue;
            }
            long[] skipped = new long[1];
            try {
                copyTree(from, target, skipped, fencedDirs, replaces.get(i));
            } catch (CopyRefusedException e) {
                one.put("error", "粘贴已中止：递归到 " + e.getMessage()
                    + " 时被同一道围栏挡住，没有静默跳过这一项。源 " + from + " · 目标 " + target);
                one.put("refused", true); results.add(one); continue;
            } catch (IOException e) {
                String msg = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
                String head = "粘贴没成功（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）。";
                if (e instanceof java.nio.file.AccessDeniedException) head += "那一层不让写（只读、或没权限）。";
                else if (msg.contains("no space")) head += "磁盘满了。";
                one.put("error", head + " 源 " + from + " · 目标 " + target);
                results.add(one); continue;
            }
            one.put("ok", true);
            one.put("directory", isDir);
            one.put("entries", m[0]);
            one.put("bytes", m[1]);
            one.put("written", countTree(target));
            String repo = Git.repoOf(target.toString());
            one.put("note", "已粘贴 " + target.getFileName() + "（" + (isDir ? "整个文件夹" : "文件") + " · "
                + m[0] + " 个条目 · " + com.agenthub.workspace.Storage.human(m[1]) + "）"
                + (Boolean.TRUE.equals(one.get("renamed")) ? " · 同名，已重新生成一份副本" : "")
                + (Boolean.TRUE.equals(one.get("overwritten")) ? " · 已覆盖同名的那一份" : "")
                + (skipped[0] > 0 ? " · 另有 " + skipped[0] + " 个不是普通文件／目录的东西没拷" : "")
                + (repo == null ? " · 这个位置不在 git/svn 仓库里，粘完就是盘上的样子"
                  : " · 这一份落在版本库里，会看成一条新增（要留就一起提交）"));
            results.add(one);
            done++;
        }
        out.put("ok", done == rawPaths.size() && !rawPaths.isEmpty());
        out.put("done", done);
        out.put("conflicts", conflicts);
        out.put("results", results);
        return out;
    }

    /* ================= 设置编码格式（右键文件/文件夹） =================
       文件＝把这一份的字节转成目标编码；文件夹＝递归处理其下的文本文件。
       必须两步：预演只读、把「从什么编码到什么编码」逐条列出来；用户确认后才写盘。
       写盘沿用 /api/fs/save 的两条底线：预演之后 mtime 变了就拒写（别把别人刚改的内容冲掉）；
       不在 git/svn 里的文件写前先备份原字节。二进制、超大、认不出编码、目标编码写不下的逐条说明，不静默跳过。 */
    public static final List<String> ENC_TARGETS = List.of("UTF-8", "UTF-8+BOM", "GBK", "GB18030");
    private static final long ENC_MAX_BYTES = 32L * 1024 * 1024;
    private static final int ENC_MAX_FILES = 2000;
    private static final java.util.Set<String> ENC_SKIP_DIRS = java.util.Set.of(
        ".git", ".svn", ".idea", ".vscode", ".gradle", "node_modules", "target", "build", "dist", "out");

    /** 预演：只读，不写盘。单文件会回一段按「源编码」解出来的样例，方便肉眼确认没选错。 */
    public Map<String, Object> encodingPreview(String rawPath, String rawTarget, String rawSource,
                                               String workspace, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path p;
        try { p = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (Exception e) { out.put("error", "路径不合法: " + rawPath); return out; }
        String bad = encGuard(p, workspace, fencedDirs, true);
        if (bad != null) { out.put("error", bad); return out; }
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) { out.put("error", "这个路径在盘上已经不在了：" + p); return out; }
        String target = encTarget(rawTarget);
        if (target == null) { out.put("error", "目标编码只支持 " + String.join(" / ", ENC_TARGETS)); return out; }
        String source = encSource(rawSource);
        if (source == null) {
            out.put("error", "源编码只支持「自动识别 / UTF-8 / UTF-8+BOM / GBK / GB18030 / ISO-8859-1」");
            return out;
        }
        boolean dir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
        if (dir) source = "auto";                  // 文件夹逐份识别：一份文件一个真实口径，不为整棵树猜一个

        List<Path> candidates = new ArrayList<>();
        boolean[] truncated = { false };
        if (dir) {
            try {
                Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
                    @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                        if (!d.equals(p)) {
                            String nm = d.getFileName() == null ? "" : d.getFileName().toString().toLowerCase(Locale.ROOT);
                            if (ENC_SKIP_DIRS.contains(nm)) return FileVisitResult.SKIP_SUBTREE;
                            if (refuse(d, fencedDirs, true) != null) return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        if (!a.isRegularFile()) return FileVisitResult.CONTINUE;
                        if (candidates.size() >= ENC_MAX_FILES) { truncated[0] = true; return FileVisitResult.TERMINATE; }
                        candidates.add(f);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                out.put("error", "遍历文件夹失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
                return out;
            }
        } else {
            candidates.add(p);
        }
        candidates.sort(Comparator.comparing((Path x) -> x.toString().toLowerCase(Locale.ROOT)));

        List<Map<String, Object>> files = new ArrayList<>();
        int convertible = 0, skipped = 0;
        for (Path f : candidates) {
            Map<String, Object> one = encInspect(f, target, source, fencedDirs, !dir);
            if ("convert".equals(one.get("action"))) convertible++; else skipped++;
            files.add(one);
        }
        out.put("ok", true);
        out.put("kind", dir ? "dir" : "file");
        out.put("path", p.toString());
        out.put("target", target);
        out.put("source", source);
        out.put("total", files.size());
        out.put("convertible", convertible);
        out.put("skipped", skipped);
        out.put("truncated", truncated[0]);
        out.put("files", files);
        String note = dir
            ? "扫描到 " + files.size() + " 个文本候选：可转换 " + convertible + " 份，跳过 " + skipped + " 份"
              + (truncated[0] ? "（超过 " + ENC_MAX_FILES + " 份，这次只列出前 " + ENC_MAX_FILES + " 份）" : "")
              + "。构建产物、版本库内部目录不会进去。"
            : (files.isEmpty() ? "没读到这一份。" : String.valueOf(files.get(0).getOrDefault("note",
                files.get(0).getOrDefault("reason", ""))));
        out.put("note", note);
        return out;
    }

    /**
     * 真转换：items 是预演里 action=convert 的那些（path + 预演时的 mtime）。
     * mtime 对不上就拒这一份，不写；其它份照常。任何一份不在一开始就写，逐条回报。
     */
    public Map<String, Object> encodingApply(List<Map<String, Object>> items, String rawTarget, String rawSource,
                                             String workspace, List<Path> fencedDirs, Path backupRoot) {
        Map<String, Object> out = new LinkedHashMap<>();
        String target = encTarget(rawTarget);
        if (target == null) { out.put("error", "目标编码只支持 " + String.join(" / ", ENC_TARGETS)); return out; }
        String source = encSource(rawSource);
        if (source == null) { out.put("error", "源编码不合法"); return out; }
        if (items == null || items.isEmpty()) { out.put("error", "items 不能为空：先预演，再把要转换的那几份交过来"); return out; }

        List<Map<String, Object>> results = new ArrayList<>();
        int done = 0, failed = 0;
        for (Map<String, Object> item : items) {
            Map<String, Object> one = new LinkedHashMap<>();
            String raw = item == null || item.get("path") == null ? null : String.valueOf(item.get("path"));
            one.put("path", raw);
            if (raw == null || raw.isBlank()) { one.put("error", "这一条没带路径"); results.add(one); failed++; continue; }
            Path p;
            try { p = Paths.get(raw).toAbsolutePath().normalize(); }
            catch (Exception e) { one.put("error", "路径不合法: " + raw); results.add(one); failed++; continue; }
            String bad = encGuard(p, workspace, fencedDirs, true);
            if (bad != null) { one.put("error", bad); results.add(one); failed++; continue; }
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                one.put("error", "这一份不是普通文件（可能被删了或变成了目录）：没有写"); results.add(one); failed++; continue;
            }
            long expectMtime = -1;
            Object mt = item.get("mtime");
            if (mt instanceof Number n) expectMtime = n.longValue();
            long diskMtime;
            try { diskMtime = Files.getLastModifiedTime(p).toMillis(); }
            catch (IOException e) { one.put("error", "读不到修改时间，无法确认预演后有没有被动过：" + e.getMessage()); results.add(one); failed++; continue; }
            if (expectMtime > 0 && diskMtime != expectMtime) {
                one.put("error", "这一份在预演之后被动过（预演时 " + expectMtime + "，现在是 " + diskMtime
                    + "）：为免冲掉别人的改动，这一份没写。重新预演一次再转换。");
                results.add(one); failed++; continue;
            }
            Map<String, Object> inspect = encInspect(p, target, source, fencedDirs, false);
            if (!"convert".equals(inspect.get("action"))) {
                one.put("error", String.valueOf(inspect.getOrDefault("reason", "这一份现在不需要转换")));
                results.add(one); failed++; continue;
            }
            try {
                byte[] rawBytes = Files.readAllBytes(p);
                String srcCs = encCharset(source.equals("auto")
                    ? detect(rawBytes).charset() : source);
                boolean rawBom = encHasUtf8Bom(rawBytes);
                byte[] body = (srcCs.equals("UTF-8") && rawBom)
                    ? java.util.Arrays.copyOfRange(rawBytes, 3, rawBytes.length) : rawBytes;
                String text = decodeWith(body, java.nio.charset.Charset.forName(srcCs), true);
                if (text == null) { one.put("error", "按 " + srcCs + " 解不出来，没有写"); results.add(one); failed++; continue; }
                if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
                byte[] bytes = encEncode(text, target);
                if (bytes == null) { one.put("error", "目标编码 " + target + " 写不下这份正文里的字符，没有写"); results.add(one); failed++; continue; }

                String repo = Git.repoOf(p.toString());
                String backup = null;
                if (repo == null) {
                    try { backup = backupOriginal(p, backupRoot); }
                    catch (IOException e) {
                        one.put("error", "这一份不在版本库里，改前要先备份原字节，但备份没写成（"
                            + e.getMessage() + "）：没有动原文件"); results.add(one); failed++; continue;
                    }
                }
                Path tmp = p.resolveSibling(p.getFileName().toString() + ".agenthub-tmp-" + System.nanoTime());
                try {
                    Files.write(tmp, bytes);
                    try {
                        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException ame) {
                        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    try { Files.deleteIfExists(tmp); } catch (IOException ignore) { }
                    one.put("error", "写盘没成功（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
                    results.add(one); failed++; continue;
                }
                afterDiskWrite(p, true);
                one.put("ok", true);
                one.put("from", inspect.get("from"));
                one.put("to", target);
                one.put("bytes", bytes.length);
                if (backup != null) one.put("backup", backup);
                one.put("note", "已转成 " + target + " · " + bytes.length + " 字节"
                    + (repo == null ? " · 不在版本库里，改前那份备份在 " + backup : " · 在版本库里，可用版本库回退"));
                results.add(one); done++;
            } catch (IOException e) {
                one.put("error", "读写失败（" + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
                results.add(one); failed++;
            }
        }
        out.put("ok", failed == 0 && done > 0);
        out.put("done", done);
        out.put("failed", failed);
        out.put("target", target);
        out.put("results", results);
        out.put("note", "转换完成：" + done + " 份成功" + (failed > 0 ? "，" + failed + " 份没有写（原因逐条列在上面）" : "")
            + "。已经打开的编辑器页请关掉重开，才能按新编码显示。");
        return out;
    }

    /** 预演/写盘共用的一道门：工作区前缀 + 围栏 + 存不存在。 */
    private static String encGuard(Path p, String workspace, List<Path> fencedDirs, boolean asSource) {
        try {
            Path w = (workspace == null || workspace.isBlank()) ? null : Paths.get(workspace).toAbsolutePath().normalize();
            if (w != null && !PathKey.isUnder(w.toString(), p.toString())) {
                return "这个路径不在选定的工作区 " + w + " 下面，界面里不改它。";
            }
        } catch (Exception e) { return "工作区路径不合法: " + workspace; }
        return refuse(p, fencedDirs, asSource);
    }

    private static String encTarget(String raw) {
        if (raw == null || raw.isBlank()) return "UTF-8";
        String v = raw.trim().toUpperCase(Locale.ROOT).replace(" ", "");
        if (v.equals("UTF8") || v.equals("UTF-8") || v.equals("UTF-8NOBOM")) return "UTF-8";
        if (v.equals("UTF8+BOM") || v.equals("UTF-8+BOM") || v.equals("UTF-8BOM")) return "UTF-8+BOM";
        if (v.equals("GBK")) return "GBK";
        if (v.equals("GB18030")) return "GB18030";
        return null;
    }

    /** auto 或具体源编码；「带 BOM」只对 UTF-8 有意义。 */
    private static String encSource(String raw) {
        if (raw == null || raw.isBlank()) return "auto";
        String v = raw.trim().toUpperCase(Locale.ROOT).replace(" ", "");
        if (v.equals("AUTO")) return "auto";
        if (v.equals("UTF8") || v.equals("UTF-8")) return "UTF-8";
        if (v.equals("UTF8+BOM") || v.equals("UTF-8+BOM") || v.equals("UTF-8BOM")) return "UTF-8+BOM";
        if (v.equals("GBK")) return "GBK";
        if (v.equals("GB18030")) return "GB18030";
        if (v.equals("ISO-8859-1") || v.equals("LATIN1") || v.equals("LATIN-1")) return "ISO-8859-1";
        return null;
    }

    private static String encCharset(String canonical) {
        return "UTF-8+BOM".equals(canonical) ? "UTF-8" : canonical;
    }

    private static boolean encBom(String canonical) { return "UTF-8+BOM".equals(canonical); }

    private static boolean encHasUtf8Bom(byte[] raw) {
        return raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF;
    }

    private static boolean encBinary(byte[] raw) {
        int n = Math.min(raw.length, 8192);
        for (int i = 0; i < n; i++) if (raw[i] == 0) return true;
        return false;
    }

    /** 按目标编码编字节；编不动返回 null（不是抛出去半个文件）。 */
    private static byte[] encEncode(String text, String target) {
        String csName = encCharset(target);
        try {
            java.nio.charset.CharsetEncoder e = java.nio.charset.Charset.forName(csName).newEncoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            java.nio.ByteBuffer buf = e.encode(java.nio.CharBuffer.wrap(text));
            byte[] body = new byte[buf.remaining()];
            buf.get(body);
            if (!encBom(target)) return body;
            byte[] all = new byte[3 + body.length];
            all[0] = (byte) 0xEF; all[1] = (byte) 0xBB; all[2] = (byte) 0xBF;
            System.arraycopy(body, 0, all, 3, body.length);
            return all;
        } catch (Exception ex) { return null; }
    }

    /** 看一份文件：能转就给 convert 与目标字节数，不能转就在 reason 里说清为什么。 */
    private static Map<String, Object> encInspect(Path p, String target, String source,
                                                  List<Path> fencedDirs, boolean withSample) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("path", p.toString());
        one.put("name", p.getFileName() == null ? p.toString() : p.getFileName().toString());
        try {
            one.put("size", Files.size(p));
            one.put("mtime", Files.getLastModifiedTime(p).toMillis());
        } catch (IOException e) {
            one.put("action", "skip"); one.put("reason", "读不到文件信息：" + e.getMessage()); return one;
        }
        long size = ((Number) one.get("size")).longValue();
        if (size > ENC_MAX_BYTES) {
            one.put("action", "skip");
            one.put("reason", "文件太大（" + (size >> 20) + " MiB，超过 " + (ENC_MAX_BYTES >> 20) + " MiB），这个口不整份读进来转换");
            return one;
        }
        byte[] raw;
        try { raw = Files.readAllBytes(p); }
        catch (IOException e) { one.put("action", "skip"); one.put("reason", "读不到文件：" + e.getMessage()); return one; }
        if (encBinary(raw)) { one.put("action", "skip"); one.put("reason", "二进制（开头有 0x00 字节），不是文本"); return one; }
        String bad = refuse(p, fencedDirs, true);
        if (bad != null) { one.put("action", "skip"); one.put("reason", "围栏挡住：" + bad); return one; }
        Enc cur = detect(raw);
        String srcCs;
        if (source.equals("auto")) {
            if ("Latin-1".equals(cur.charset())) {
                one.put("action", "skip");
                one.put("reason", "自动识别只认出 Latin-1 兜底（既不是合法 UTF-8，也不是能还原的 GBK）。"
                    + "如果确定它是什么编码，在「源编码」里手动指定后再预演。");
                return one;
            }
            srcCs = cur.charset();
        } else {
            srcCs = encCharset(source);
            if (!java.nio.charset.Charset.isSupported(srcCs)) {
                one.put("action", "skip"); one.put("reason", "这个 JVM 不支持字符集 " + srcCs); return one;
            }
        }
        boolean rawBom = encHasUtf8Bom(raw);
        boolean fromBom = "UTF-8".equals(srcCs) && rawBom;
        byte[] body = ("UTF-8".equals(srcCs) && rawBom)
            ? java.util.Arrays.copyOfRange(raw, 3, raw.length) : raw;
        String text = decodeWith(body, java.nio.charset.Charset.forName(srcCs), true);
        if (text == null) {
            one.put("action", "skip");
            one.put("reason", "按 " + srcCs + " 解不出来：这份不是这个编码（换一个源编码再预演）");
            return one;
        }
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') text = text.substring(1);
        String from = srcCs + (fromBom ? "+BOM" : "");
        one.put("from", from);
        one.put("to", target);
        one.put("eol", cur.eol());
        if (withSample) {
            String s = text.length() > 240 ? text.substring(0, 240) + "…" : text;
            one.put("sample", s);
        }
        if (from.equals(target)) {
            one.put("action", "skip");
            one.put("reason", "已经是 " + target + "，不用转");
            return one;
        }
        byte[] bytes = encEncode(text, target);
        if (bytes == null) {
            one.put("action", "skip");
            one.put("reason", "目标编码 " + target + " 写不下这份正文里的字符（比如 GBK 装不下的生僻字/emoji），"
                + "转过去会丢字，所以这一份不动");
            return one;
        }
        one.put("action", "convert");
        one.put("outBytes", bytes.length);
        one.put("note", from + " → " + target + " · " + (size >> 10) + " KiB → " + (bytes.length >> 10) + " KiB");
        return one;
    }

    /**
     * 目标已存在时的自动改名（第五十八批）：{@code a.txt → a - 副本.txt → a - 副本 (2).txt → …}
     * （与资源管理器的中文习惯同款）；目录同样适用（{@code a → a - 副本}）。
     * 返回的第一个落点保证不存在；上限 999 个，防意外死循环。隐藏文件（{@code .gitignore}）的点不拆——
     * {@code dot > 0} 才认后缀，否则整名当 base。
     */
    private static Path uniqueSiblingName(Path target) {
        String name = target.getFileName().toString();
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        java.util.function.Function<String, Path> at =
            s -> target.getParent().resolve(s);
        if (!Files.exists(at.apply(base + " - 副本" + ext), LinkOption.NOFOLLOW_LINKS))
            return at.apply(base + " - 副本" + ext);
        for (int i = 2; i < 1000; i++) {
            Path cand = at.apply(base + " - 副本 (" + i + ")" + ext);
            if (!Files.exists(cand, LinkOption.NOFOLLOW_LINKS)) return cand;
        }
        return at.apply(base + " - 副本 (999)" + ext);   // 兜底：调用方的 exists 检查会兜住极端情况
    }

    /**
     * 把一份文件／目录放上<b>系统剪贴板</b>（第五十八批）：资源管理器里 Ctrl+V 可粘到平台之外的任何目录
     * （Windows 走 CF_HDROP，目录连内容一起粘）。围栏照旧：凭据/平台配置/.git 内部不上剪贴板；
     * 目录会先递归逐项预检，任一项命中就整份不上剪贴板，不能只查根目录。
     * 依赖 {@code java.awt.headless=false}（AgentHubApp 启动时已显式设置——托盘通知同款前提）。
     * 剪贴板所有权在平台进程：服务重启会清掉剪贴板（复制后立刻粘的正常使用不受影响）。
     */
    public Map<String, Object> systemClipboardCopy(String rawPath, List<Path> fencedDirs) {
        if (rawPath == null || rawPath.isBlank()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("error", "path 不能为空");
            return out;
        }
        return systemClipboardCopyMany(List.of(rawPath), fencedDirs);
    }

    /** 多份一起放上系统剪贴板（批量复制）：任何一份过不了围栏就整批都不写，避免「悄悄少拷一份」。 */
    public Map<String, Object> systemClipboardCopyMany(List<String> rawPaths, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (rawPaths == null || rawPaths.isEmpty()) { out.put("error", "paths 不能为空"); return out; }
        List<java.io.File> files = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        for (String raw : rawPaths) {
            if (raw == null || raw.isBlank()) continue;
            Path p;
            try { p = Paths.get(raw).toAbsolutePath().normalize(); }
            catch (Exception e) { out.put("error", "路径不合法: " + raw); return out; }
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                out.put("error", "文件在盘上已经不在了（可能被移动或删掉了）：" + p);
                return out;
            }
            String why = refuse(p, fencedDirs, true);
            if (why != null) {
                out.put("error", "这一份不上剪贴板：" + why);
                out.put("refused", true);
                return out;
            }
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    measureCopy(p, fencedDirs, false);
                } catch (CopyRefusedException e) {
                    out.put("error", "这个目录里有不让从界面里拷走的条目，所以整份都没有上剪贴板：" + e.getMessage());
                    out.put("refused", true);
                    return out;
                } catch (IOException e) {
                    out.put("error", "上剪贴板前没能完整检查这个目录（" + e.getClass().getSimpleName() + ": "
                        + e.getMessage() + "），所以没有动剪贴板。");
                    return out;
                }
            }
            files.add(p.toFile());
            paths.add(p.toString());
        }
        if (files.isEmpty()) { out.put("error", "没有可放上剪贴板的路径"); return out; }
        try {
            java.awt.datatransfer.Clipboard clip = java.awt.Toolkit.getDefaultToolkit().getSystemClipboard();
            String text = String.join(System.lineSeparator(), paths);
            java.awt.datatransfer.Transferable t = new java.awt.datatransfer.Transferable() {
                public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() {
                    return new java.awt.datatransfer.DataFlavor[]{
                        java.awt.datatransfer.DataFlavor.javaFileListFlavor,
                        java.awt.datatransfer.DataFlavor.stringFlavor};
                }
                public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) {
                    return java.awt.datatransfer.DataFlavor.javaFileListFlavor.equals(f)
                        || java.awt.datatransfer.DataFlavor.stringFlavor.equals(f);
                }
                public Object getTransferData(java.awt.datatransfer.DataFlavor f)
                        throws java.awt.datatransfer.UnsupportedFlavorException {
                    if (java.awt.datatransfer.DataFlavor.javaFileListFlavor.equals(f)) return files;
                    if (java.awt.datatransfer.DataFlavor.stringFlavor.equals(f)) return text;
                    throw new java.awt.datatransfer.UnsupportedFlavorException(f);
                }
            };
            clip.setContents(t, null);
            out.put("ok", true);
            out.put("paths", paths);
            out.put("count", files.size());
            out.put("path", paths.get(0));
            out.put("name", Paths.get(paths.get(0)).getFileName() == null ? "" : Paths.get(paths.get(0)).getFileName().toString());
            out.put("directory", files.size() == 1 && files.get(0).isDirectory());
            out.put("note", "已按文件放到系统剪贴板（" + files.size() + " 份）：资源管理器里 Ctrl+V 可粘到平台之外的任何目录"
                + "；粘进文本框拿到的是完整路径。原件不动，平台内还能继续粘贴。");
        } catch (java.awt.HeadlessException e) {
            out.put("error", "图形环境不可用（headless），系统剪贴板写不了：" + e.getMessage());
        } catch (Exception e) {
            out.put("error", "系统剪贴板写入失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        return out;
    }

    /**
     * 读系统剪贴板里的文件列表（Ctrl+V 粘从资源管理器复制过来的文件）。
     * 只回路径，不读正文；过期/不存在的条目放进 skipped 并说明原因，不让界面拿到一条死路径。
     * 围栏照旧：凭据、平台配置目录、.git 内部这些即使被复制了也不往界面送。
     */
    public Map<String, Object> systemClipboardFiles(List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            java.awt.datatransfer.Clipboard clip = java.awt.Toolkit.getDefaultToolkit().getSystemClipboard();
            if (!clip.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) {
                out.put("ok", true);
                out.put("paths", List.of());
                out.put("skipped", List.of());
                out.put("note", "系统剪贴板里没有文件（先在资源管理器里复制文件或文件夹）。");
                return out;
            }
            Object data = clip.getData(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
            List<?> raw = data instanceof List<?> l ? l : List.of();
            List<String> paths = new ArrayList<>();
            List<Map<String, Object>> skipped = new ArrayList<>();
            for (Object o : raw) {
                if (!(o instanceof java.io.File f)) continue;
                Path p = f.toPath().toAbsolutePath().normalize();
                if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
                    skipped.add(Map.of("path", p.toString(), "reason", "盘上已经不存在"));
                    continue;
                }
                String why = refuse(p, fencedDirs, true);
                if (why != null) {
                    skipped.add(Map.of("path", p.toString(), "reason", why));
                    continue;
                }
                paths.add(p.toString());
            }
            out.put("ok", true);
            out.put("paths", paths);
            out.put("skipped", skipped);
            out.put("note", paths.isEmpty() ? "系统剪贴板里没有能粘贴的文件。" : "系统剪贴板里有 " + paths.size() + " 份。");
        } catch (java.awt.HeadlessException e) {
            out.put("error", "图形环境不可用（headless），读不了系统剪贴板：" + e.getMessage());
        } catch (Exception e) {
            out.put("error", "读系统剪贴板失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        return out;
    }

    /** 递归复制时被围栏挡住的条目；调用方按「整份拒绝」处理，不能把它降级成跳过。 */
    private static final class CopyRefusedException extends IOException {
        private static final long serialVersionUID = 1L;
        CopyRefusedException(Path p, String why) { super(p + "（" + why + "）"); }
    }

    /** 复制树专用入口：与读取口共用 {@link #refuse}，不给递归子项另开一套名单。 */
    private static void refuseCopyEntry(Path p, List<Path> fencedDirs, boolean mustExist) throws CopyRefusedException {
        String why = refuse(p, fencedDirs, mustExist);
        if (why != null) throw new CopyRefusedException(p, why);
    }

    /** 拷之前数一遍：{@code [条目数, 字节数, 超限标记]}。不跟符号链接（默认口径）。
     *  每个文件／目录先过同一道围栏，读不动或走查失败直接抛，绝不把「没检查完」当成「可以拷」。
     *  超限那一头必须把标记立起来再停：只 TERMINATE 不置标记，调用方拿到的是一棵「数到一半的树」，
     *  接着就会去拷一份被截断的东西——少拷了还不吭声，比直接拒更坑。 */
    private static long[] measureCopy(Path from, List<Path> fencedDirs) throws IOException {
        return measureCopy(from, fencedDirs, true);
    }

    /** {@code enforceLimit=false} 给系统剪贴板用：只做完整递归围栏预检，不改变它原先的体积口径。 */
    private static long[] measureCopy(Path from, List<Path> fencedDirs, boolean enforceLimit) throws IOException {
        final long[] acc = new long[3];
        Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                refuseCopyEntry(d, fencedDirs, true);
                acc[0]++;
                if (enforceLimit && overCopy(acc)) { acc[2] = 1; return FileVisitResult.TERMINATE; }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                // 符号链接不跟，但仍要查它自己的名字与真实落点；断链不因「不可读」把整份复制拒掉。
                refuseCopyEntry(f, fencedDirs, a.isRegularFile());
                acc[0]++;
                acc[1] += a.size();
                if (enforceLimit && overCopy(acc)) { acc[2] = 1; return FileVisitResult.TERMINATE; }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path f, IOException e) throws IOException { throw e; }
        });
        return acc;
    }

    private static boolean overCopy(long[] acc) {
        return acc[0] > COPY_MAX_ENTRIES || acc[1] > COPY_MAX_BYTES;
    }

    /** 真拷：目录先建、普通文件带属性复制；每个源条目与落点都重新过围栏，防预检后目录内容被换掉。
     *  非普通文件（符号链接那类）计入 {@code skipped} 不悄悄吞。 */
    private static void copyTree(Path from, Path target, long[] skipped, List<Path> fencedDirs) throws IOException {
        copyTree(from, target, skipped, fencedDirs, false);
    }

    /** {@code replace=true} 给「覆盖」用：同名文件直接换掉；目录则合并（同名的文件覆盖，目标里多出来的留着，
     *  与资源管理器的粘贴覆盖口径一致）。 */
    private static void copyTree(Path from, Path target, long[] skipped, List<Path> fencedDirs, boolean replace)
            throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                refuseCopyEntry(d, fencedDirs, true);
                Path dest = at(from, d, target);
                refuseCopyEntry(dest, fencedDirs, false);
                Files.createDirectories(dest);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                refuseCopyEntry(f, fencedDirs, a.isRegularFile());
                if (!a.isRegularFile()) { skipped[0]++; return FileVisitResult.CONTINUE; }
                Path dest = at(from, f, target);
                refuseCopyEntry(dest, fencedDirs, false);
                if (replace) Files.copy(f, dest, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
                else Files.copy(f, dest, StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path f, IOException e) throws IOException { throw e; }
        });
    }

    /** {@code from} 下面这一条相对 {@code from} 摆到 {@code base} 上；{@code from} 自己（rel 为空）就落回 {@code base}。 */
    private static Path at(Path from, Path p, Path base) {
        Path rel = from.relativize(p);
        return rel.toString().isEmpty() ? base : base.resolve(rel.toString());
    }

    /** 粘完落盘上到底有多少条（只数，不再判大小）：回执里的「写进去多少」要说得出数。 */
    private static long countTree(Path target) {
        final long[] n = new long[1];
        try {
            Files.walkFileTree(target, new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) { n[0]++; return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) { n[0]++; return FileVisitResult.CONTINUE; }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException e) { return -1; }
        return n[0];
    }

    /** 改名失败的三种原因分开说：被占用、没权限、其它——只回一句「操作失败」用户没法据此决定下一步。 */
    private static String moveFail(IOException e, Path from, Path to) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        String head = "改名没成功（" + e.getClass().getSimpleName() + ": " + e.getMessage()
            + "）。「" + from + "」还是原来的样子，没有变成「" + to + "」。";
        if (m.contains("being used") || m.contains("used by another"))
            return head + "它正被别的程序占着（IDE、编辑器、Tomcat 那类），关掉那个程序再改一次。";
        if (e instanceof java.nio.file.AccessDeniedException)
            return head + "这一层目录不让写（只读、或没权限）。";
        return head;
    }

    /** Windows 上文件名不能出现的字符（POSIX 上除了 / 与 NUL 都合法，多挡这几条不会伤到正常名字）。 */
    private static final String ILLEGAL_NAME_CHARS = "\\/*?\"<>|";

    private static Long nowMtime(Path p) {
        try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return null; }
    }

    /** 毫秒念成人看得懂的时间（冲突那句话说的是「什么时候被动过」，只给一个数等于没说）。 */
    private static String at(Long millis) {
        if (millis == null) return "（没记到时间）";
        try {
            return java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis),
                java.time.ZoneId.systemDefault()).format(
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) { return String.valueOf(millis); }
    }

    /**
     * 正文 → 字节：先按原文件的行尾写法换算，再按原字符集编码（编不下就抛，让调用方拒写）。
     *
     * <p>为什么要换算：{@code <textarea>} 按 HTML 规范把行尾统一成 {@code \n} 交出来，
     * 一份 CRLF 的文件原样写回去就成了 LF——那正是「改了编码格式」。所以这里按原文件那一档补回来，
     * 用户新敲的行也跟着同一个写法。混合行尾的文件走 {@link #mixedEolKeep}：逐行沿用原来那一句的行尾，
     * 不整本统一（整本统一等于「全文重写」，git 里看不出你到底改了哪几行）。
     *
     * @param original 盘上原来的字节；新建文件时为 null
     */
    private static byte[] encode(String content, Enc enc, byte[] original) throws java.io.IOException {
        String text = content;
        if (text.endsWith("\r")) text = text.substring(0, text.length() - 1);   // 别把半个 \r 配上新补的 \n
        String unix = text.replace("\r\n", "\n").replace("\r", "\n");
        String body = EOL_MIXED.equals(enc.eol()) && original != null ? mixedEolKeep(unix, enc, original)
            : (EOL_CRLF.equals(enc.eol()) ? unix.replace("\n", "\r\n") : unix);
        java.nio.charset.Charset cs = java.nio.charset.Charset.forName(enc.charset());
        java.nio.charset.CharsetEncoder e = cs.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
        java.nio.ByteBuffer buf = e.encode(java.nio.CharBuffer.wrap(body));
        byte[] one = new byte[buf.remaining()];
        buf.get(one);
        byte[] bom = enc.bom() ? new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF } : new byte[0];
        byte[] all = new byte[bom.length + one.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(one, 0, all, bom.length, one.length);
        return all;
    }

    /**
     * 混合行尾的文件存回去：逐行沿用原文件那一句的行尾，只有新敲／改过的行才补成主流那一档。
     *
     * <p>为什么不整本统一：这份文件本来就是 CRLF、LF 混着，一刀切成一种写法，git 里就是「全文重写」——
     * 用户只想改几行，却交出一整个文件的 diff，还是他自己都看不出改了哪儿的那种。
     * 按行沿用之后，diff 里只剩真正动过的行。
     *
     * <p>唯一会跟着变的边角：同一句正文在文件里出现多次、而行尾写得不一样时，按第一处那一条算。
     */
    private static String mixedEolKeep(String unix, Enc enc, byte[] original) {
        byte[] body = original;
        if (enc.bom() && body.length >= 3) body = java.util.Arrays.copyOfRange(body, 3, body.length);
        String orig;
        try { orig = new String(body, java.nio.charset.Charset.forName(enc.charset())); }
        catch (Exception e) { orig = ""; }                          // 解不动就退回「全按主流补」，正文不丢
        Map<String, String> eolOf = new HashMap<>();
        int crlfN = 0, lfN = 0, crN = 0, i = 0, lineStart = 0;
        while (i < orig.length()) {
            char c = orig.charAt(i);
            if (c != '\r' && c != '\n') { i++; continue; }
            String eol;
            if (c == '\r' && i + 1 < orig.length() && orig.charAt(i + 1) == '\n') { eol = "\r\n"; crlfN++; i += 2; }
            else if (c == '\r') { eol = "\r"; crN++; i++; }
            else { eol = "\n"; lfN++; i++; }
            eolOf.putIfAbsent(orig.substring(lineStart, i - eol.length()), eol);
            lineStart = i;
        }
        String dom = crlfN >= lfN && crlfN >= crN ? "\r\n" : (lfN >= crN ? "\n" : "\r");
        String[] lines = unix.split("\n", -1);
        StringBuilder sb = new StringBuilder(unix.length() + 64);
        for (int k = 0; k < lines.length; k++) {
            if (k > 0) sb.append(eolOf.getOrDefault(lines[k - 1], dom));
            sb.append(lines[k]);
        }
        return sb.toString();
    }

    /**
     * 把盘上那份原字节存进 {@code backups/<时间戳-唯一后缀>/<原路径摊平>}。
     * 目录由 {@link Files#createTempDirectory} 原子创建，绝不复用旧目录；文件用整条绝对路径摊平，
     * 并且复制时不带 REPLACE_EXISTING——同一秒里连改两次也会留下两份，旧备份不会被覆盖。
     */
    private static String backupOriginal(Path p, Path backupRoot) throws IOException {
        String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String flat = p.toString().replace('\\', '/').replace("/", "__").replaceAll(":", "_");
        Files.createDirectories(backupRoot);
        Path dir = Files.createTempDirectory(backupRoot, stamp + "-");
        Path target = dir.resolve(flat + ".orig");
        Files.copy(p, target);
        return target.toString();
    }

    /**
     * 按 {@link UiLimits#readMaxBytes} 把正文读进内存：上限是 0（不限）时整份读，
     * 否则最多读那么多字节。<b>读文件／搜正文／看定义／留底这几条路都从这里走</b>，
     * 免得各处再各写一个 readNBytes(自己的数)——那正是「同一个文件三处三种说法」的来源。
     */
    public static byte[] readCapped(Path p) throws IOException {
        long cap = UiLimits.readMaxBytes;
        if (cap <= 0) return Files.readAllBytes(p);
        try (var in = Files.newInputStream(p)) {
            return in.readNBytes((int) Math.min(cap, Integer.MAX_VALUE - 8L));
        }
    }

    /** 上限是多少这件事只有一处答案，界面念的、日志写的都拿这一句。 */
    public static String readMaxLabel() {
        return UiLimits.readMaxLabel();
    }

    /** 文件名/后缀黑名单：这些一律不读——本机 ~/.qoder/settings.json 那种「同文件里就有 apiKey」是真实存在的。 */
    private static final List<String> SECRET_NAMES = List.of(
        ".env", ".env*", "*env.local", "*.env", "credentials", "credentials*", "*credentials*",
        "secrets*", "*secret*", "id_rsa", "id_rsa*", "id_dsa", "id_ecdsa", "id_ed25519",
        ".netrc", "_netrc", ".npmrc", ".pypirc", "*.tfstate", "*.tfvars", "serviceaccount*.json");
    private static final List<String> SECRET_EXT = List.of(
        ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx", ".asc", ".gpg", ".kdb");

    /** 命中围栏返回中文理由，放行返回 null。搜索口也用它，免得「读被挡住的文件能在搜索结果里看到正文」。 */
    static String refuse(Path p, List<Path> fencedDirs) { return refuse(p, fencedDirs, true); }

    /**
     * 给「非文件浏览口」用的一道公开闸（docs/10 §6.1-S2）：像 {@code /api/memory/global/import} 那种
     * 直接收绝对路径的端点，原来只判「是不是普通文件、大不大」，等于绕开了整套读取围栏——
     * {@code path=C:\Users\<你>\.codex\auth.json} 的正文会整段回显在响应里。
     * 这里把围栏判定原样递进去，命中就报「为什么被挡」、没命中报 {@code null}，让调用方继续走它自己的读取。
     * 公开这一个入口而不是把 readFences() 抄第二份：名单只有一处真相，新增一条密钥文件名不会只补一半。
     */
    public static String refuseAbs(Path p, List<Path> fencedDirs) { return refuse(p, fencedDirs, true); }

    public static String refuseAbs(Path p, List<Path> fencedDirs, boolean mustExist) {
        return refuse(p, fencedDirs, mustExist);
    }

    /**
     * @param mustExist 这条路径该不该已经存在。「另存为新文件」传 false——那种路径本来还没有文件，
     *                  按「读不到」判死会把新建一并挡掉；围栏（平台配置目录、密钥名、.git）一条都不减。
     */
    static String refuse(Path p, List<Path> fencedDirs, boolean mustExist) {
        // 判定之前先做一次真实路径归一（S3）：Windows 的 8.3 短名（AUTH~1）与目录软链/junction
        // 都能让 normalize() 后的串躲开黑名单，而进程照样读得到正文——审查者实测过这条绕过。
        // 归一不了（文件还不存在、或没权限 stat）就退回原路径：黑名单那几条是按名字判的，不该因为
        // 「拿不到真实路径」而整批失效，宁可少挡一条也不要把新建文件的口堵死。
        List<Path> fences = new ArrayList<>(fencedDirs.size());
        for (Path d : fencedDirs) fences.add(realPath(d));
        return refuseKnown(realPath(p), p, fences, mustExist);
    }

    /**
     * 围栏判定的「真实路径已经算好」那一半：批量扫描（搜索 / 找定义 / 统计）专用。
     *
     * <p>那几处一条路径只读一次盘，如果每个文件都 {@code toRealPath} 一次、每个围栏目录再各算一次，
     * 一万六千个文件就是几万次原生目录查询——本机实测这一项占了整趟正文搜索的近四分之三
     * （线程栈全停在 {@code WindowsNativeDispatcher.FindFirstFile0}）。真实路径按目录缓存、
     * 围栏目录只解析一次之后，判定本身只是几次字符串比较。
     *
     * @param real   {@code p} 已解析好的真实路径（目录级缓存的真实路径 + 文件名）；空则退回 {@code p}
     * @param fences 已解析好的围栏目录真实路径
     */
    static String refuseKnown(Path real, Path p, List<Path> fences, boolean mustExist) {
        if (real == null) real = p;
        for (Path rd : fences) {
            if (rd != null && (real.startsWith(rd) || p.startsWith(rd))) {
                return "这一条在读取口的围栏里：它属于平台配置目录或各家 CLI 自己的设置文件，里面可能写着密钥，所以只给路径不给正文。";
            }
        }
        for (Path seg : real) {
            if (seg.toString().equalsIgnoreCase(".git")) return ".git 目录内部的对象与配置不在读取口里（里面可能带凭据）。";
        }
        String n = real.getFileName().toString().toLowerCase(Locale.ROOT);
        for (String pat : SECRET_NAMES) if (matches(n, pat)) return "文件名命中凭据类黑名单（" + pat + "），界面不读正文。";
        for (String suf : SECRET_EXT) if (n.endsWith(suf)) return "后缀属于密钥类（" + suf + "），界面不读正文。";
        if (mustExist && !Files.isReadable(p)) return "当前进程没有读这个文件的权限。";
        return null;
    }

    /** 最短路径解析（顺带把 8.3 短名与软链还原成真实路径）；拿不到就退回归一化路径，绝不在这一步抛。
     *  批量扫描按目录缓存它（见 {@code FsSearch.Reads}），所以是包内可见。 */
    static Path realPath(Path p) {
        if (p == null) return null;
        try { return p.toRealPath(); }
        catch (Exception e) {
            try { return p.toAbsolutePath().normalize(); } catch (Exception ignore) { return p; }
        }
    }

    /** 黑名单支持 `*` 前/后缀通配（*.pem、id_rsa*、.env*）。搜索口的「额外排除」共用这一条通配规则。 */
    static boolean matches(String name, String pat) {
        if (pat.startsWith("*") && pat.endsWith("*")) return name.contains(pat.substring(1, pat.length() - 1));
        if (pat.startsWith("*")) return name.endsWith(pat.substring(1));
        if (pat.endsWith("*")) return name.startsWith(pat.substring(0, pat.length() - 1));
        return name.equals(pat);
    }

    /**
     * 二进制判定：唯一一条规则是「头部字节里出现 0x00 就算」，别的（后缀、编码、mime）一概不看。
     * head 就是 {@link #read} 那一次按 {@code ui.file-read-max-kb} 读到的头部，不是全文——
     * 所以正文中段才出现 NUL 的文件在这儿判不成二进制（它照样会被 decode 兜底硬解一次），
     * 而纯文本里恰好夹一个 NUL 会被拒，这是刻意的「宁可少给一份正文」。
     */
    static boolean looksBinary(byte[] head) {
        for (byte b : head) if (b == 0) return true;
        return false;
    }

    /** 中文仓库里 GBK 文件不少：先按 UTF-8 严格解，解不动退回 GBK，再不行 Latin-1 保底（不抛异常、不半字符）。 */
    static String decode(byte[] raw) {
        String utf8 = strictUtf8(raw);
        if (utf8 != null) return utf8;
        try { return new String(raw, java.nio.charset.Charset.forName("GBK")); } catch (Exception ignore) { }
        return new String(raw, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** 给目录选择器「跳到根」用的一层入口：本机文件系统根（Windows 上是所有盘符，含可插拔盘）。
     *  拿不到或抛异常时兜一条 "/"——空列表在界面上会被读成「这台机器没有盘」，比给个不准的 "/" 更糟。 */
    private static List<String> roots() {        List<String> rs = new ArrayList<>();
        try {
            for (Path r : Paths.get("").getFileSystem().getRootDirectories()) rs.add(r.toString());
        } catch (Exception ignore) { }
        if (rs.isEmpty()) rs.add("/");
        return rs;
    }

    /** 没给路径时的落点：用户主目录；它不存在或不是目录就退回当前工作目录的绝对路径。
     *  这里只挑一个「大概率读得开」的起点，不预先判可读性——真读不到由 list() 报「无法读取目录」那一句。 */
    private static Path defaultDir() {
        Path user = Paths.get(System.getProperty("user.home", "."));
        return Files.isDirectory(user) ? user : Paths.get(".").toAbsolutePath().normalize();
    }
}
