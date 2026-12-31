package com.agenthub.workspace;

import com.agenthub.cfg.UiLimits;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工作区里的文件搜索（用户要的「像 IDEA 里那样搜一个关键字，可能是文件名也可能是文件里的内容」）。
 *
 * <p>整套是自研的一次目录走查 + 并行读正文，<b>不起任何外部进程</b>（不依赖本机装没装 ripgrep），
 * 也<b>只走一个目录树</b>：搜索范围就是选定的工作区，越不出这个根。
 *
 * <p>两档代价分开走，界面按同一份口径显示：{@code name} 只比文件名（一趟目录走查，本机一万六千个文件
 * 量级亚秒级返回），{@code text} 才读正文（并行读、单文件封顶 1 MB、二进制不读、围栏里的不读）。
 * 任何一条限制走到头都要在 notes 里说出口——「没命中」和「没扫全」在用户眼里是一件事，只有说得分开才分得开。
 *
 * <p>关键字支持 {@code *} 通配（第七十四批，用户点单「不记得连续名字」）：{@code abc*def}、
 * {@code *ServiceImpl}、{@code Config*}。编译一次成 {@link Glob}，name / 正文预筛 / 逐行三处共用同一份，
 * 实现刻意不走正则（取舍见 {@link Glob} 的注释），所以两档性能与纯子串几乎无差别。
 */
public final class FsSearch {
    private FsSearch() {}

    /** 一次搜索最多交回多少条命中（按目录走查的固定次序取前 500 个文件，不是随机 500）。 */
    public static final int MAX_HITS = 500;
    /** 走目录时最多看多少个文件；到量就判「没扫全」，不把大工程的目录树走到底。 */
    public static final int MAX_SCAN_FILES = 50_000;
    // 读正文的单文件上限不在这里另立一份：与「打开文件」共用 config/agenthub.yaml 的 ui.file-read-max-kb
    // （见 UiLimits），超过它才只在文件名里比过。界面念的那句数走 FsBrowser.readMaxLabel()，不自己除 1024
    // ——以前这里是 FsBrowser.MAX_READ_BYTES 的一份编译期快照，改了配置根本不跟。
    /** 一条命中最多带几行正文（IDEA 也只给两三行，多的是刷屏）。 */
    public static final int MAX_LINES_PER_HIT = 3;
    /** 一行正文在结果里最多留多少字符（超长行截断，界面才不会横向溢出）。 */
    public static final int MAX_LINE_CHARS = 200;
    /** 一次搜索的墙钟上限：到点带着「没扫全」回来，别让界面转到用户以为坏了。 */
    public static final long MAX_MS = 8_000;
    /** 翻包那一档自己的墙钟（第七十二批）：与正文扫描分开记账，理由见 search() 里 jar pass 的注释。 */
    static final long JAR_MS = 6_000;

    /**
     * 目录名黑名单：这些下面是编译产物、依赖包、生成文档或工具缓存，不是用户要改的项目文件。
     * 「. 开头的目录」另有单独一条规则（{@code .git .idea .mimosa .reasonix .zcode} 这些全靠它挡掉），
     * 所以这里只列不带点的：{@code docs} 是用户点名要的（生成的说明文档不必再搜出来）。
     */
    static final Set<String> SKIP_DIRS = Set.of(
        "target", "build", "out", "dist", "node_modules", "__pycache__", "docs");

    /**
     * 扩展名黑名单：脚本/日志由用户点名排除，其余是二进制与打包产物（读它们既慢又搜不出人话）。
     * 与 {@link #SKIP_DIRS} 一样只按名字认，不看 MIME。
     * <b>第五十七批起 {@code class} 不在黑名单里</b>：.class 能在编辑器里反编译打开（{@link Decompiler}），
     * 正文搜索也按反编译产物搜（见 {@link #readFile} 的 class 分支）——jar/war 等打包产物照旧排除。
     */
    static final Set<String> SKIP_EXT = Set.of(
        "py", "pyc", "pyo", "log", "tmp", "bak", "swp",
        "jar", "war", "ear", "exe", "dll", "so", "dylib", "pdb", "lib", "obj",
        "png", "jpg", "jpeg", "gif", "ico", "bmp", "webp", "tif", "tiff", "icns",
        "woff", "woff2", "ttf", "otf", "eot", "mp3", "mp4", "avi", "mov", "pdf",
        "zip", "gz", "tgz", "bz2", "xz", "7z", "rar", "pack", "idx", "rmi");

    /** 界面上要念出来的内置排除口径（一行字，用户不用翻文档就知道为什么少了东西）。 */
    public static String builtInNote() {
        return "内置排除：. 开头的目录与文件、" + String.join(" / ", SKIP_DIRS)
            + " 目录，以及 ." + String.join(" .", SKIP_EXT) + " 这些扩展名";
    }

    /** 这一级目录条目算不算「能进搜索范围的正常目录」：与走查同一条规则（点开头 / 黑名单 / 不是目录）。 */
    static boolean scopeDirOk(String lowerName) {
        return !lowerName.startsWith(".") && !SKIP_DIRS.contains(lowerName);
    }

    // ===== 走查的路径级排除（第七十三批） =====
    // workspace 恰好是平台根目录时（本机部署就是这样），runtime/data（任务档案、tmp、工作树）
    // 一个目录就是几万个文件、几个 GB——搜索/找定义每次都在替它们走查、读正文、挤正文缓存，
    // 这就是「全局搜索越来越卡」的根因。它们不是项目文件，整棵不进。
    // 与「额外包含」的关系：这是路径级硬排除，用户口径管不住它（点名 runtime/** 也不进）；
    // 界面 notes 里恒显一句交代去向，不静默。要翻平台自己的档案，走会话页/档案接口，不走搜索。
    private static volatile List<Path> walkExcluded = List.of();

    /** 启动方注入平台数据目录（cfg.dataDir）。传 null/空＝没有路径级排除（独立运行的裸工作区）。 */
    public static void setWalkExcluded(List<Path> dirs) {
        walkExcluded = dirs == null ? List.of()
            : dirs.stream().filter(java.util.Objects::nonNull).map(p -> p.toAbsolutePath().normalize()).toList();
    }

    /** 这个路径是否落在路径级排除里（启动方注入的平台数据目录）。 */
    static boolean walkExcluded(Path p) {
        List<Path> xs = walkExcluded;
        for (Path x : xs) if (com.agenthub.core.PathKey.isUnder(x.toString(), p.toString())) return true;
        return false;
    }

    /** 路径级排除给界面的恒显交代（有注入才念）。 */
    private static void walkExcludedNote(List<String> notes) {
        List<Path> xs = walkExcluded;
        if (!xs.isEmpty()) notes.add("平台自己的数据目录不在搜索范围（任务档案/运行时数据，不是项目文件）："
            + xs.stream().map(Path::toString).reduce((a, b) -> a + "、" + b).orElse(""));
    }

    /**
     * 「范围」多选框要列的候选：工作区下面<b>一级</b>子目录，用的就是 {@link #walk} 那同一张排除表。
     *
     * <p>只做一次 {@code newDirectoryStream}，不往下走、不读任何正文，所以列几十上百个一级目录也是毫秒级。
     * 口径不在前端重讲一遍：这里筛掉什么，界面上就照 {@link #builtInNote()} 原话念出来。
     */
    public static Map<String, Object> scopeDirs(String rawPath) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> dirs = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Path root;
        try { root = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException | NullPointerException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", root.toString());
        if (!Files.isDirectory(root)) { out.put("error", "目录不存在或不是目录: " + root); return out; }
        int skipped = 0;
        try (var s = Files.newDirectoryStream(root)) {
            for (Path k : s) {
                String nm = k.getFileName().toString();
                // Files.isDirectory 自己把 IOException 咽掉回一个 false，所以这里只会撞到 RuntimeException（越界的链接之类）
                boolean dir;
                try { dir = Files.isDirectory(k, LinkOption.NOFOLLOW_LINKS); }
                catch (RuntimeException e) { skipped++; continue; }
                if (!dir) continue;
                if (walkExcluded(k)) { skipped++; continue; }   // 平台数据目录：不进走查，也不进「范围」候选
                if (!scopeDirOk(nm.toLowerCase(Locale.ROOT))) { skipped++; continue; }
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("name", nm);
                e.put("rel", nm.replace('\\', '/'));
                dirs.add(e);
            }
        } catch (IOException | RuntimeException e) {
            out.put("error", "读不到这一级目录：" + e.getClass().getSimpleName() + " " + e.getMessage());
            return out;
        }
        dirs.sort(Comparator.comparing(x -> String.valueOf(x.get("name")).toLowerCase(Locale.ROOT)));
        notes.add(builtInNote());
        if (skipped > 0) notes.add("按上面这套口径跳了 " + skipped + " 个不该搜的一级目录（. 开头的与生成目录）");
        out.put("dirs", dirs);
        out.put("count", dirs.size());
        out.put("notes", notes);
        return out;
    }

    /** 走查中的一个候选文件：路径 + 目录走查时顺手拿到的「多大 / 什么时候改的」（同一趟 readAttributes，不额外花一次 stat）。
     *  后两项也是正文缓存的键：文件一改，键就变，缓存自然不命中。 */
    private record Cand(Path p, long size, long mtime) {
        String cacheKey() { return p + "|" + size + "|" + mtime; }
    }

    /**
     * 搜一个工作区目录。
     *
     * @param mode  {@code name}＝只比文件名，{@code text}＝只读正文，{@code both}＝两档都走（默认）
     * @param exclude 用户临时加的额外排除，空格/逗号/分号分隔；带 {@code *} 走前后缀通配，不带的按包含算
     * @param include 用户临时加的额外包含：命中这些名字/相对路径的文件，即使落在内置排除（点开头、扩展名黑名单、
     *                {@link #SKIP_DIRS}）里也照搜；带 {@code /} 的按相对工作区根的路径匹配，可借此进入
     *                {@code target/}、{@code docs/} 这类默认不进的目录（如 {@code target/*.log}）。留空＝按内置口径
     * @param scope 逗号分隔的<b>一级</b>子目录名（界面那个「范围」多选）。留空＝搜整棵工作区；
     *              给了就必须是这一级下真实存在的普通目录，一个都不合法时<b>报错</b>而不是悄悄退回整棵——
     *              用户勾的是「少扫几个文件夹」，偷偷扫全部既是慢回去，也是把他勾的那件事反过来做
     * @param fencedDirs 读取围栏（平台配置目录、各家 CLI 设置、密钥类文件）：这些一律不读正文，
     *                   否则「读接口挡住的东西」会从搜索结果的两三行上下文里漏出来
     */
    public static Map<String, Object> search(String rawPath, String q, String mode, String exclude, String include,
                                             String scope, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        if (q == null || q.trim().isEmpty()) { out.put("error", "关键字不能为空"); return out; }
        String query = q.trim();
        // 同一条搜索（同工作区／同关键字／同模式与排除）在 45 秒内直接回上一份：
        // 反复点搜索、切回来看、两处搜索框搜同一个词都不用把整棵树再读一遍
        String cacheKey = rawPath + "\u0001" + query + "\u0001" + mode + "\u0001" + exclude + "\u0001"
            + include + "\u0001" + scope + "\u0001" + (fencedDirs == null ? "" : fencedDirs.toString());
        SearchCached sc = SEARCH_CACHE.get(cacheKey);
        if (sc != null && System.currentTimeMillis() - sc.at() < SEARCH_TTL_MS) {
            Map<String, Object> copy = new LinkedHashMap<>(sc.body());
            copy.put("cached", true);
            copy.put("ms", 0L);
            return copy;
        }
        String m = mode == null || mode.isBlank() ? "both" : mode.trim().toLowerCase(Locale.ROOT);
        if (!m.equals("name") && !m.equals("text") && !m.equals("both")) {
            out.put("error", "mode 只认 name / text / both，收到的是 " + mode); return out;
        }
        Path root;
        try { root = Paths.get(rawPath).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "路径不合法: " + rawPath); return out; }
        out.put("path", root.toString());
        if (!Files.isDirectory(root)) { out.put("error", "目录不存在或不是目录: " + root); return out; }
        String ql = query.toLowerCase(Locale.ROOT);
        boolean pathish = query.indexOf('/') >= 0 || query.indexOf('\\') >= 0;
        Glob glob = compileQuery(ql);

        List<String> extra = splitPatterns(exclude);
        List<IncRule> inc = parseInclude(include);
        List<String> scopeBad = new ArrayList<>();
        List<Path> starts = scopeRoots(root, scope, scopeBad);
        if (scope != null && !scope.isBlank() && starts.isEmpty()) {
            out.put("error", "「范围」里没有一个能用的目录，这一步没有搜：" + String.join("；", scopeBad)
                + "（想搜整棵工作区就把范围清空）");
            return out;
        }
        Walked w = walkCached(root, starts, extra, inc);
        Reads reads = Reads.of(fencedDirs);
        List<String> notes = new ArrayList<>();
        notes.add(builtInNote());
        walkExcludedNote(notes);
        if (starts.size() == 1 && starts.get(0).equals(root)) {
            notes.add("范围：整棵工作区");
        } else {
            notes.add("范围：只搜这 " + starts.size() + " 个一级目录 —— "
                + starts.stream().map(p -> p.getFileName().toString()).reduce((a, b) -> a + "、" + b).orElse(""));
        }
        scopeBad.forEach(x -> notes.add("这一条范围没用上：" + x));
        notes.add("匹配不区分大小写" + (pathish ? "（关键字带 / 或 \\，所以也比相对路径）" : ""));
        if (glob.starred()) notes.add("关键字带 *：按通配符匹配（* 代替任意一段连续字符，含空段；? 不支持），两档同一口径");
        if (w.cutoff) notes.add("目录走查撞到 " + MAX_SCAN_FILES + " 个文件的上限，这个工作区没扫完");
        if (!extra.isEmpty()) notes.add("额外排除：" + String.join("、", extra));
        if (!inc.isEmpty()) {
            notes.add("额外包含：" + inc.stream().map(IncRule::raw).reduce((a, b) -> a + "、" + b).orElse("")
                + "（命中这些名字/路径的，即使落在内置排除里也照搜；带 / 的会进到对应目录，如 target/*.log）");
        }

        int n = w.cands.size();
        Object[] slot = new Object[n];
        AtomicInteger hits = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean();
        boolean wantName = !m.equals("text");
        boolean wantText = !m.equals("name");
        AtomicInteger nameHits = new AtomicInteger();
        AtomicInteger textHits = new AtomicInteger();
        AtomicInteger tooBig = new AtomicInteger();
        AtomicInteger binary = new AtomicInteger();
        AtomicInteger classText = new AtomicInteger();
        AtomicInteger fenced = new AtomicInteger();
        AtomicInteger unread = new AtomicInteger();
        AtomicBoolean timedOut = new AtomicBoolean();
        long deadline = t0 + MAX_MS * 1_000_000L;
        List<Map<String, Object>> found = new ArrayList<>();

        // jar/war/ear 条目（第七十二批）：只有「额外包含」点名了打包产物（*.jar 或 target/*.jar）才翻包
        // ——不点名时名单再长也一个字节不读，这就是「想搜才搜」的代价结构。
        // 翻包排在正文扫描<b>前面</b>：点名 jar 就是要搜它，不能让整棵工作区的正文把 8 秒墙钟吃光
        // （实测吃过一次亏：翻包排后面，大工作区一超时只翻了 1 个包）。
        int jarSearched = 0;
        if (!inc.isEmpty() && !w.jars.isEmpty()) {
            List<Cand> sel = new ArrayList<>();
            for (Cand j : w.jars) {
                String jn = j.p().getFileName().toString().toLowerCase(Locale.ROOT);
                if (included(jn, relOf(root, j.p()).toLowerCase(Locale.ROOT), inc)) sel.add(j);
            }
            sel.sort(Comparator.comparing(c -> c.p().toString()));
            int limit = Math.min(sel.size(), JarLens.MAX_JARS_PER_PASS);
            JarLens.Stats js = new JarLens.Stats();
            js.trackedCapped = w.jarCapped;
            // 翻包自己的一格墙钟：目录走查（大工作区冷缓存要几秒）不该吃掉点名翻包的预算——
            // 用户写 *.jar 就是要搜它，走查的账不能记到它头上。正文扫描那档仍用原来的 deadline。
            long jarDeadline = System.nanoTime() + JAR_MS * 1_000_000L;
            for (int i = 0; i < limit; i++) {
                if (hits.get() >= MAX_HITS) { capped.set(true); break; }
                Cand j = sel.get(i);
                jarSearched++;
                List<Map<String, Object>> jh = JarLens.searchInJar(j.p(), relOf(root, j.p()), glob, wantName, wantText, js, jarDeadline);
                for (Map<String, Object> h : jh) {
                    if (hits.get() >= MAX_HITS) { capped.set(true); break; }
                    found.add(h);
                    hits.incrementAndGet();
                    boolean hasLines = !((List<?>) h.get("lines")).isEmpty();
                    if (hasLines) textHits.incrementAndGet();
                    else if (Boolean.TRUE.equals(h.get("nameHit"))) nameHits.incrementAndGet();
                }
                if (js.over) { timedOut.set(true); break; }
            }
            if (jarSearched > 0) {
                notes.add("额外包含点名了 " + jarSearched + " 个 jar/war/ear（这棵树里共 " + w.jars.size()
                    + " 个）：搜了包名、条目名与文本条目，命中路径是 包!/条目 形式，点开＝只读查看条目");
                if (sel.size() > limit) notes.add("包太多，只翻了按路径排序的前 " + limit + " 个（要搜其它的用「范围」收窄）");
                if (js.nested.get() > 0) notes.add("嵌套 jar " + js.nested.get() + " 个未展开（fat jar 内层不翻，这一版如实少）");
                if (js.binaryEntries.get() > 0) notes.add(js.binaryEntries.get() + " 个二进制条目（.class 在内）没读正文"
                    + (classTextResolver != null ? "——class 条目要反编译后才可搜，点开即可看" : ""));
                if (js.bigEntries.get() > 0) notes.add(js.bigEntries.get() + " 个条目超过界面读取上限 " + FsBrowser.readMaxLabel() + " 没读");
                if (js.budgetCuts.get() > 0) notes.add(js.budgetCuts.get() + " 个包文本量超单包预算没扫完（结果不完整）");
                if (js.unreadJars.get() > 0) notes.add(js.unreadJars.get() + " 个包打不开（权限/占用），没搜");
                if (js.nameCapped.get() > 0) notes.add("有包的条目名命中超过单包上限 " + JarLens.MAX_ENTRY_NAME_HITS
                    + " 条：另有 " + js.nameCapped.get() + " 个同名条目没列出（换个更长的关键字能收窄）");
                if (js.trackedCapped) notes.add("jar 名单只记了前 " + JarLens.MAX_JARS_TRACKED + " 个，更多的不在名单里");
            }
        }

        // 一次并行流走完两档：按索引跑、仍按遭遇顺序收集，所以「前 500 条」是哪 500 条是固定的，
        // 同一个关键字搜两次不会换一批结果。
        parallelFor(n, i -> {
            if (hits.get() >= MAX_HITS) { capped.set(true); return; }
            Cand c = w.cands.get(i);
            String name = c.p().getFileName().toString();
            String rel = relOf(root, c.p());
            boolean nh = wantName && (glob.matches(name.toLowerCase(Locale.ROOT))
                || (pathish && glob.matches(rel.toLowerCase(Locale.ROOT))));
            List<Map<String, Object>> lines = null;
            if (wantText) {
                if (System.nanoTime() > deadline) { timedOut.set(true); }
                else lines = textHits(c, glob, reads, tooBig, binary, classText, fenced, unread);
            }
            if (!nh && (lines == null || lines.isEmpty())) return;
            Map<String, Object> hm = new LinkedHashMap<>();
            hm.put("path", c.p().toString());
            hm.put("rel", rel);
            hm.put("name", name);
            hm.put("nameHit", nh);
            hm.put("lines", lines == null ? List.of() : lines);
            if (nh) nameHits.incrementAndGet();
            if (lines != null && !lines.isEmpty()) textHits.incrementAndGet();
            slot[i] = hm;
            hits.incrementAndGet();
        });

        for (Object o : slot) if (o != null) found.add(asMap(o));

        boolean complete = !w.cutoff && !capped.get() && !timedOut.get();
        if (capped.get()) notes.add("命中已达 " + MAX_HITS + " 条上限，工作区里可能还有没列出的命中");
        if (timedOut.get()) notes.add("超过 " + (MAX_MS / 1000) + " 秒没扫完，这份结果不完整（先缩小关键字或改用「只比文件名」）");
        if (tooBig.get() > 0) notes.add(tooBig.get() + " 个文件超过界面读取上限 " + FsBrowser.readMaxLabel()
            + "，没读正文（只在文件名里比过；要一起读进来就放宽 config/agenthub.yaml 的 ui.file-read-max-kb）");
        if (binary.get() > 0) notes.add(binary.get() + " 个文件开头有 0x00，判成二进制没读正文");
        // .class（第五十七批）：命中过反编译产物就如实念一句口径——搜的是重建的 Java，不是源码。
        if (classText.get() > 0) notes.add(classText.get() + " 个 .class 按反编译产物搜了（只读产物，缓存于 runtime/data/.decompiled/）");
        if (fenced.get() > 0) notes.add(fenced.get() + " 个文件落在读取围栏里（平台配置或密钥类），没读正文");
        if (unread.get() > 0) notes.add(unread.get() + " 个文件这一趟打不开（权限不够或刚好被移走），没读正文；"
            + "它们仍可能在「文件名」那一档命中");

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        out.put("query", query);
        out.put("mode", m);
        out.put("include", inc.stream().map(IncRule::raw).toList());
        // 勾了哪几个范围回给界面照原样显示（空数组＝整棵工作区），前端不用自己记住一遍、也不会记歪
        out.put("scope", starts.size() == 1 && starts.get(0).equals(root) ? List.of()
            : starts.stream().map(p -> p.getFileName().toString()).toList());
        out.put("scanned", n);
        out.put("skippedDirs", w.skippedDirs);
        out.put("skippedFiles", w.skippedFiles);
        out.put("jarSearched", jarSearched);
        out.put("nameHits", nameHits.get());
        out.put("textHits", textHits.get());
        out.put("hits", found);
        out.put("total", found.size());
        out.put("ms", ms);
        out.put("complete", complete);
        out.put("notes", notes);
        if (SEARCH_CACHE.size() >= SEARCH_CACHE_MAX) {
            SEARCH_CACHE.entrySet().stream().min(Comparator.comparingLong(e -> e.getValue().at()))
                .ifPresent(e -> SEARCH_CACHE.remove(e.getKey()));
        }
        SEARCH_CACHE.put(cacheKey, new SearchCached(out, System.currentTimeMillis()));
        return out;
    }

    /** 读一个候选文件的正文，返回带行号的命中行；顺手把「为什么不读」计入对应计数器。 */
    private static List<Map<String, Object>> textHits(Cand c, Glob glob, Reads reads,
                                                      AtomicInteger tooBig, AtomicInteger binary,
                                                      AtomicInteger classText,
                                                      AtomicInteger fenced, AtomicInteger unread) {
        if (UiLimits.overRead(c.size())) { tooBig.incrementAndGet(); return List.of(); }
        Read rd = readFile(c, reads);
        if (rd.entry() == null) {
            switch (rd.why()) {
                case Read.FENCED -> fenced.incrementAndGet();
                case Read.BINARY -> binary.incrementAndGet();
                case Read.UNREAD -> unread.incrementAndGet();
                default -> { }
            }
            return List.of();
        }
        if (rd.why() == Read.CLASS_TEXT) classText.incrementAndGet();
        String text = rd.entry().text;
        String lower = rd.entry().lower();
        if (!glob.matches(lower)) return List.of();
        List<Map<String, Object>> lines = new ArrayList<>();
        // 以前是 text.split("\r?\n") 后再逐行 toLowerCase：一万多个文件＝给每一行都新建一份小写串，
        // 大工程里光这块分配和 GC 就吃掉几秒。现在整份小写副本已经算过（lower），逐行只在原区间里 indexOf，
        // 命中那几行才截子串——结果口径（行号、去首尾空白、截 200 字）与原来一致。
        if (lower.length() != text.length()) {
            String[] arr = text.split("\r?\n", -1);
            for (int i = 0; i < arr.length && lines.size() < MAX_LINES_PER_HIT; i++) {
                if (!glob.matches(arr[i].toLowerCase(Locale.ROOT))) continue;
                String s = arr[i].trim();
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("no", i + 1);
                lm.put("text", s.length() > MAX_LINE_CHARS ? s.substring(0, MAX_LINE_CHARS) + "…" : s);
                lines.add(lm);
            }
            return lines;
        }
        int len = text.length(), start = 0, lineNo = 0;
        while (start <= len && lines.size() < MAX_LINES_PER_HIT) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            int lend = end;
            if (lend > start && text.charAt(lend - 1) == '\r') lend--;
            lineNo++;
            if (lend > start && glob.matchesRange(lower, start, lend)) {
                String s = text.substring(start, lend).trim();
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("no", lineNo);
                lm.put("text", s.length() > MAX_LINE_CHARS ? s.substring(0, MAX_LINE_CHARS) + "…" : s);
                lines.add(lm);
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        return lines;
    }

    // ===== 关键字 * 通配（第七十四批） =====

    /**
     * 关键字的通配编译产物：一次编译、三处匹配共用（name 档、正文预筛、逐行）。
     *
     * <p>实现刻意<b>不走正则</b>：按 {@code *} 切成字面量段，段间用原生 {@code indexOf} 顺序衔接——
     * 与纯 {@code contains} 同量级（正文扫描的大头是读文件的 I/O，匹配多两三次原生子串扫描不可测）。
     * 真上正则的话，text 档每行一次 {@code find()} 实测慢 5–15 倍，8 秒墙钟就是被它吃光的。
     *
     * <p>语义是「子串语境的通配」，不是 glob：{@code abc*def}＝「先出现 abc，其后出现 def」，
     * <b>首尾不锚定</b>（初版锚定过，实测 {@code Fs*Search} 匹配不了 {@code FsSearch.java}——
     * 文件名不以 search 结尾；用户在搜索框里要的是「不记得中间连续叫啥」，不是「以…开头以…结尾」，
     * 严格 glob 语义留给「额外包含」那条正则路）。首尾的 {@code *} 因此是冗余但无害的写法。
     *
     * <p>只支持 {@code *}（任意一段连续字符，含空段，{@code **} 视同 {@code *}）；
     * {@code ?} 不做——单字符通配退不成 indexOf、必须正则，与上面这条取舍冲突，真有需要再议。
     */
    record Glob(String raw, String[] parts, boolean starred) {
        /** 匹配已小写的文本。无 * 走原 contains 快路径，不让普通搜索多一次方法转发。 */
        boolean matches(String lower) {
            if (!starred) return lower.contains(raw);
            int from = 0;
            for (String part : parts) {              // 段按顺序衔接：上一段结束处接着找下一段
                int idx = lower.indexOf(part, from);
                if (idx < 0) return false;
                from = idx + part.length();
            }
            return true;
        }
        /** 只在这个区间里匹配（逐行扫描正文用：不切行、不建小写副本，直接在大串上按范围 indexOf）。 */
        boolean matchesRange(String lower, int from, int to) {
            if (!starred) {
                int idx = lower.indexOf(raw, from);
                return idx >= 0 && idx + raw.length() <= to;
            }
            int at = from;
            for (String part : parts) {
                int idx = lower.indexOf(part, at);
                if (idx < 0 || idx + part.length() > to) return false;
                at = idx + part.length();
            }
            return at <= to;
        }
    }

    /** 编译小写查询关键字：无 * 原样走 contains；有 * 按段拆（连续 * 合并，空段丢弃）。
     *  与「额外包含」用的 {@link #compileGlob}（返回正则）不是一回事：这条路径刻意零正则。 */
    static Glob compileQuery(String lowerQuery) {
        boolean starred = lowerQuery.indexOf('*') >= 0;
        if (!starred) return new Glob(lowerQuery, new String[0], false);
        List<String> parts = new ArrayList<>();
        for (String seg : lowerQuery.split("\\*+", -1)) if (!seg.isEmpty()) parts.add(seg);
        return new Glob(lowerQuery, parts.toArray(new String[0]), true);
    }

    /**
     * 把界面上勾的「范围」翻译成走查的起点：只认工作区下面<b>一级</b>的真实目录。
     *
     * <p>带 {@code /} 的深层路径一律不认（多选框给的就是一级目录名，接受深层会让「勾了 cms-tongweb」
     * 变成「勾了 cms-tongweb/../../别的目录」这种越界写法）；名字越出根、不存在、不是目录，
     * 都原样记进 {@code bad} 里回给界面念，不静默丢。
     */
    private static List<Path> scopeRoots(Path root, String scope, List<String> bad) {
        List<Path> out = new ArrayList<>();
        if (scope == null || scope.isBlank()) { out.add(root); return out; }
        for (String raw : scope.split("[,;，、\\s]+")) {
            String nm = raw.trim();
            if (nm.isEmpty()) continue;
            String fwd = nm.replace('\\', '/');
            if (fwd.indexOf('/') >= 0) { bad.add(nm + "（范围只认一级目录名，带路径分隔符的不收）"); continue; }
            if (!scopeDirOk(nm.toLowerCase(Locale.ROOT))) { bad.add(nm + "（按内置排除口径这一类不搜）"); continue; }
            Path one;
            try { one = root.resolve(nm).normalize(); }
            catch (RuntimeException e) { bad.add(nm + "（拼不出合法路径：" + e.getClass().getSimpleName() + "）"); continue; }
            if (!one.startsWith(root)) { bad.add(nm + "（越出了工作区这一棵，不搜到别处去）"); continue; }
            if (!Files.isDirectory(one, LinkOption.NOFOLLOW_LINKS)) {
                bad.add(nm + "（工作区下面没有这个一级文件夹，或它不是文件夹）"); continue;
            }
            out.add(one);
        }
        return out;
    }

    // ---------------------------------------------------------------- 两档复用的缓存（搜索 / 找定义 / 统计共用）

    /* 为什么要有这两份缓存：本机实测（cms-zhaoshang，16433 个文件）一趟目录走查 2.0 秒，
       读 3754 个源码文件再 4.8 秒。用户在同一个框里边打边搜、点开一个候选再回来重试，
       每一趟都在把同一批文件重新 stat、重新读一遍——慢的不是匹配，是重复。
       所以：
         · 走查结果按「起点目录 + 额外排除」复用 {@link #WALK_TTL_MS} 毫秒：目录会变（切分支、别的工具写文件），
           这里只敢认几秒内的快照；
         · 正文按「路径 + 大小 + 修改时间」复用，不需要谁记得去清——文件一改，键就跟着变；
         · 本平台自己保存单个文件时只作废那一个文件的条目（{@link #invalidateFile}），存完立刻搜到新内容。 */

    /** 走查快照留多久：够覆盖「边打边搜」的一串请求，又不至于把切完分支的旧目录树念成现在。
     *  之前是 5 秒，可一趟全文搜索自己就要好几秒——第二个请求回来时快照已经过期，于是每一趟都重走一遍目录
     *  （一万六千个文件约 1.8 秒）。切分支、拉取这类一步动整棵树的动作会整体作废（{@link #invalidateCaches()}），
     *  单个文件的新建/删除只作废罩得住它那一条（{@link #invalidateFile}），
     *  所以这里放宽到 30 秒，只是兜住「别的工具在后台改了目录」这种情况。 */
    public static final long WALK_TTL_MS = 30_000L;
    private static final int WALK_CACHE_MAX = 6;
    /**
     * 正文缓存按字符算的上限：以前 16M 字符只够装半个大工程（实测 cms-zhaoshang 共 1.1 万个文件约 52M 字符），
     * 每换一个关键字都要把整棵树重读、重转小写一遍——「全局搜索要好几秒」的根因就在这次次作废上。
     * 实测这个工程 1.1 万个文件解码后约 1 亿字符（ASCII 用紧凑串 1 字节/字符）：额度放到 170M 字符才装得下，
     * 连同小写副本约占 200MB 堆；装得下之后换关键字只扫内存，不再把整棵树重读重转小写。
     */
    private static final long TEXT_CACHE_MAX_CHARS = 170L << 20;
    private static final int TEXT_CACHE_MAX_FILES = 20_000;
    /** 搜索结果短期缓存：同一条查询 45 秒内不再重扫整棵树；有文件写入/保存时一起作废。 */
    private static final long SEARCH_TTL_MS = 45_000L;
    private static final int SEARCH_CACHE_MAX = 16;
    private record SearchCached(Map<String, Object> body, long at) {}
    private static final Map<String, SearchCached> SEARCH_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private record WalkCached(Walked w, long at) {}

    private static final Map<String, WalkCached> WALK_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 一份正文 + 到时候才算出的小写副本（搜索只比小写，同一条查询里不必给每个文件重算一遍）。 */
    private static final class TextEntry {
        final String text;
        private volatile String lower;
        TextEntry(String text) { this.text = text; }
        String lower() {
            String l = lower;
            if (l == null) { l = text.toLowerCase(Locale.ROOT); lower = l; }
            return l;
        }
    }

    /**
     * .class 的可搜文本从哪来（第五十七批）：启动方把「反编译一份 → 回正文」的口径注入进来
     * （ApiController 用 config 的 decompile.* 与缓存目录包一份 {@link Decompiler#decompile}，
     * 产物在它那边按 mtime+size+engine 落盘缓存，两次搜索之间不重算）。
     * null（未注入）＝.class 退回原口径：按二进制跳过正文、只参与文件名搜索——能力只少不加。
     * 返回 null＝这一份反编译没跑成，调用方按二进制计数，不硬塞。
     */
    private static volatile java.util.function.BiFunction<Path, List<Path>, String> classTextResolver;

    public static void setClassTextResolver(java.util.function.BiFunction<Path, List<Path>, String> r) {
        classTextResolver = r;
    }

    /** 访问顺序的 LRU：`get` 会把用到的挪到队尾，超上限时从队头丢。 */
    private static final LinkedHashMap<String, TextEntry> TEXT_CACHE = new LinkedHashMap<>(256, 0.75f, true);
    private static long textCacheChars = 0;

    /** 读盘用的线程池：读文件是 IO 等待为主，比 common pool（核数-1）多开几路明显更快；上限 16 免得把盘打满。 */
    private static final java.util.concurrent.ForkJoinPool READ_POOL =
        new java.util.concurrent.ForkJoinPool(Math.min(16, Math.max(4, Runtime.getRuntime().availableProcessors() * 2)));

    /** 并行跑 {@code n} 个下标（搜索 / 找定义 / 统计三处读盘都走这一条，顺序与结果收集由调用方自己定）。 */
    private static void parallelFor(int n, java.util.function.IntConsumer body) {
        if (n <= 0) return;
        READ_POOL.submit(() -> java.util.stream.IntStream.range(0, n).parallel().forEach(body)).join();
    }

    /** 让搜索、找定义与统计的缓存一起作废（保存/另存之后调用）：下一屏重新按磁盘上的正文算。 */
    public static void invalidateCaches() {
        WALK_CACHE.clear();
        SEARCH_CACHE.clear();
        synchronized (TEXT_CACHE) { TEXT_CACHE.clear(); textCacheChars = 0; }
        LENS_CACHE.clear();
    }

    /**
     * 只作废<b>这一个文件</b>留下的那几条缓存（平台替 agent 落盘、界面保存单个文件时走这里）。
     *
     * <p>为什么不用 {@link #invalidateCaches()}：那一刀把整仓走查（本机 16433 个文件约 2.0 秒）和
     * 整批正文（读一遍约 4.8 秒）全洗掉。一轮任务写几十个文件就洗几十次，用户感受到的「搜索/找定义
     * 有时很慢」正是这么来的。而这两份缓存本来就有自废的口径：
     * 正文按「路径|大小|修改时间」存键，改过内容的文件键自己会换；统计那份的键里也带被扫文件的修改时间。
     * 唯一会漏的是「走查快照还热、里面的大小/时间是旧的」——那一档只影响这一个文件，所以按路径把它的
     * 正文条目摘掉就够了；目录里多了/少了一个文件（新建或删除）才需要连走查一起作废。
     *
     * @param listingChanged 这次是不是让「目录里有哪些文件」变了（新建、改名过来、删除）；
     *                       只改已有文件的内容传 false——那不动走查快照，正文缓存的键里带大小与时间，自己会换
     */
    public static void invalidateFile(Path f, boolean listingChanged) {
        if (f == null) return;
        SEARCH_CACHE.clear();
        String flat = flatKey(f.toAbsolutePath().normalize().toString());
        synchronized (TEXT_CACHE) {
            // 同一个文件可能留过几条（大小/时间不同的历史键）：按路径段全摘，别只摘最新那条
            var it = TEXT_CACHE.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, TextEntry> e = it.next();
                if (flatKey(keyPath(e.getKey())).equals(flat)) {
                    textCacheChars -= e.getValue().text.length();
                    it.remove();
                }
            }
        }
        if (listingChanged) WALK_CACHE.clear();
        // 符号统计（找定义/调用点）那一格：键里只带「当前打开文件」的大小与时间，别的文件改了不会自己换键。
        // 所以按工作区根判——这个文件落在哪一格的根里，就只作废那几格；写一个文件不该把别的工作区的统计重扫一遍。
        LENS_CACHE.keySet().removeIf(k -> com.agenthub.core.PathKey.isUnder(keyPath(k), flat));
    }

    /** 缓存键里第一段（路径那一段）：{@code 路径|大小|时间}。 */
    private static String keyPath(String key) {
        int bar = key.indexOf('|');
        return bar < 0 ? key : key.substring(0, bar);
    }

    /** 比路径用的口径：反斜杠换 /、转小写（Windows 上大小写不该决定一条缓存认不认得同一个文件）。 */
    private static String flatKey(String p) {
        return p.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private static TextEntry textCached(Cand c) {
        synchronized (TEXT_CACHE) { return TEXT_CACHE.get(c.cacheKey()); }
    }

    private static void textCachePut(Cand c, TextEntry e) {
        // 单个超大文件不占缓存额度：它一进来就会把一整批小文件挤走，而它自己也多半用不上第二次
        if (e.text.length() > TEXT_CACHE_MAX_CHARS / 4) return;
        synchronized (TEXT_CACHE) {
            TextEntry old = TEXT_CACHE.put(c.cacheKey(), e);
            textCacheChars += e.text.length() - (old == null ? 0 : old.text.length());
            var it = TEXT_CACHE.entrySet().iterator();
            while ((textCacheChars > TEXT_CACHE_MAX_CHARS || TEXT_CACHE.size() > TEXT_CACHE_MAX_FILES) && it.hasNext()) {
                textCacheChars -= it.next().getValue().text.length();
                it.remove();
            }
        }
    }

    /** 读一份文件正文的结果：拿到了正文，或者因为什么没读（调用方按自己的计数器把原因念出来）。 */
    private record Read(TextEntry entry, int why) {
        static final int OK = 0, FENCED = 1, BINARY = 2, UNREAD = 3, CLASS_TEXT = 4;
    }

    /**
     * 一趟批量扫描共用的读取上下文：围栏目录的真实路径只解析一次，文件的真实路径按「父目录」缓存。
     *
     * <p>以前每个文件都走 {@link FsBrowser#refuse(Path, List)}：它对这个文件、以及每一个围栏目录
     * 各做一次 {@code toRealPath}——本机实测一万六千个文件就是几万次 {@code FindFirstFile}，
     * 线程栈全停在那一个原生调用上，整趟正文搜索近四分之三的时间花在这里，跟读正文本身无关。
     * 走查给出的路径已经是绝对归一路径、后端列出的也是长文件名，所以「父目录真实路径 + 文件名」
     * 就是这条路径的真实路径；目录（含 junction / 8.3 短名）那一段照样按真实路径判。
     */
    private record Reads(List<Path> fences, java.util.concurrent.ConcurrentHashMap<Path, Path> dirReal) {
        static Reads of(List<Path> fencedDirs) {
            List<Path> fences = new ArrayList<>(fencedDirs.size());
            for (Path d : fencedDirs) fences.add(FsBrowser.realPath(d));
            return new Reads(fences, new java.util.concurrent.ConcurrentHashMap<>());
        }

        /** 命中围栏回中文理由，放行回 null。读不到由调用方的 IOException 计入「打不开」，不在这里先 stat 一次。 */
        String why(Path p) {
            Path parent = p.getParent();
            Path real = parent == null ? p
                : dirReal.computeIfAbsent(parent, FsBrowser::realPath).resolve(p.getFileName().toString());
            return FsBrowser.refuseKnown(real, p, fences, false);
        }
    }

    /** 先问缓存、再读盘。上限（{@code ui.file-read-max-kb}，见 {@link UiLimits}）由调用方先判，因为「超了」与「没读」在不同调用点念法不同。 */
    private static Read readFile(Cand c, Reads reads) {
        TextEntry cached = textCached(c);
        if (cached != null) return new Read(cached, Read.OK);
        if (reads.why(c.p()) != null) return new Read(null, Read.FENCED);
        byte[] raw;
        try { raw = FsBrowser.readCapped(c.p()); }
        catch (IOException e) { return new Read(null, Read.UNREAD); }
        if (FsBrowser.looksBinary(raw)) {
            // .class（第五十七批）：字节码不硬读，走反编译产物拿可搜文本——
            // 内存缓存与其它文件同一份（键 path|size|mtime），磁盘缓存在 Decompiler 那边按 mtime+size+engine 落盘，
            // 两次搜索之间不重算。没注入 resolver 或这一份反编译没跑成 → 按二进制计数，不硬塞。
            if (Decompiler.isClassBytes(raw) && classTextResolver != null) {
                String text = classTextResolver.apply(c.p(), reads.fences());
                if (text != null && !text.isBlank()) {
                    TextEntry e = new TextEntry(text);
                    textCachePut(c, e);
                    return new Read(e, Read.CLASS_TEXT);
                }
            }
            return new Read(null, Read.BINARY);
        }
        // 缓存里放的就是这一份：以前另造一个 TextEntry 返回，小写副本只算给了这一个调用方，
        // 下次从缓存取出来还得再算一遍
        TextEntry e = new TextEntry(FsBrowser.decode(raw));
        textCachePut(c, e);
        return new Read(e, Read.OK);
    }

    /** 走查的缓存版：同一棵树、同一套排除与包含，{@link #WALK_TTL_MS} 内直接复用上一趟的候选清单。 */
    private static Walked walkCached(Path root, List<Path> starts, List<String> extra, List<IncRule> inc) {
        StringBuilder sb = new StringBuilder();
        for (Path p : starts) sb.append(p).append('\n');
        String key = sb.append('|').append(String.join(",", extra))
            .append("|inc:").append(inc.stream().map(IncRule::raw).reduce((a, b) -> a + "," + b).orElse("")).toString();
        long now = System.currentTimeMillis();
        WalkCached hit = WALK_CACHE.get(key);
        if (hit != null && now - hit.at() < WALK_TTL_MS) return hit.w();
        Walked w = walk(root, starts, extra, inc);
        if (WALK_CACHE.size() >= WALK_CACHE_MAX) {
            WALK_CACHE.entrySet().stream().min(Comparator.comparingLong(e -> e.getValue().at()))
                .ifPresent(e -> WALK_CACHE.remove(e.getKey()));
        }
        WALK_CACHE.put(key, new WalkCached(w, now));
        return w;
    }

    /** 一趟目录走查：只收「算项目文件」的候选，顺带把跳过的目录/文件数留下（界面要说得出口）。
     *
     * <p>起点可以是几个一级目录（界面那个「范围」多选勾出来的），也可以就是工作区根本身，
     * 走查规则与上限对每种起点都一样。
     *
     * <p>走查是这里唯一躲不掉的一段（本机一万六千个文件、上千个目录），所以每一项<b>只问一次属性</b>：
     * 「是不是目录」「多大」都从同一条 {@code readAttributes} 里拿（不跟随符号链接）。
     * 之前是一条路径问三回（{@code isDirectory} + {@code size} + {@code isReadable}），
     * 在本机这种带终端防护的 Windows 上，每次原生调用要几十微秒，三回就是 2.6 秒——名字模式本该亚秒级，
     * 慢的就在这三连问上，不在匹配本身。「能不能读」不再单独问那一回：读不到的文件走查阶段照样是候选
     * （它确实有名字，名字档该命中），到读正文那一步打不开才计入 unread，在 notes 里念出来，不静默少。
     */
    private static Walked walk(Path root, List<Path> starts, List<String> extra, List<IncRule> inc) {
        List<Cand> cands = new ArrayList<>();
        List<Cand> jars = new ArrayList<>();
        boolean jarCapped = false;
        ArrayDeque<DirK> stack = new ArrayDeque<>();
        for (int i = starts.size() - 1; i >= 0; i--) stack.push(new DirK(starts.get(i), false));
        int skippedDirs = 0, skippedFiles = 0;
        boolean cutoff = false;
        while (!stack.isEmpty()) {
            DirK dk = stack.pop();
            Path dir = dk.p();
            boolean incOnly = dk.incOnly();   // 这一棵是「因为包含格式才进来的」：只收被点名的文件，不整棵收
            List<Entry> kids = new ArrayList<>();
            try (var s = Files.newDirectoryStream(dir)) {
                for (Path k : s) {
                    java.nio.file.attribute.BasicFileAttributes a;
                    try {
                        a = Files.readAttributes(k, java.nio.file.attribute.BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException | RuntimeException e) { skippedFiles++; continue; }
                    kids.add(new Entry(k.toAbsolutePath(), a.isDirectory(),
                        a.isRegularFile() ? a.size() : -1L,
                        a.isRegularFile() ? a.lastModifiedTime().toMillis() : 0L));
                }
            }
            catch (IOException | RuntimeException e) { continue; }   // 读不到的目录不猜，直接跳过
            kids.sort(Comparator.comparing((Entry x) -> x.p().getFileName().toString().toLowerCase(Locale.ROOT)));
            for (int i = kids.size() - 1; i >= 0; i--) {             // 倒序压栈，弹出来就是名字升序
                Entry k = kids.get(i);
                String nm = k.p().getFileName().toString().toLowerCase(Locale.ROOT);
                if (k.dir()) {
                    boolean excludedDir = nm.startsWith(".") || SKIP_DIRS.contains(nm) || isExcluded(nm, extra)
                        || walkExcluded(k.p());
                    if (excludedDir && !dirIncluded(nm, inc)) { skippedDirs++; continue; }
                    stack.push(new DirK(k.p(), incOnly || excludedDir));
                } else {
                    // 路径级排除（平台数据目录）：文件级硬排除，走在 include 前面——用户口径救不回它们
                    if (walkExcluded(k.p())) { skippedFiles++; continue; }
                    String ext = extOf(nm);
                    // jar/war/ear（第七十二批）：不进候选（当文本硬读全是乱码），只把路径记进 jar 名单——
                    // 搜索只有「额外包含」点名了它才翻包；找定义在工作区源码落空时按条目名退这一步。
                    // 名单无论点不点名都记（只记路径，一次属性读取的大小/时间顺手就有），点开头的照样不认。
                    if (JarLens.JAR_EXT.contains(ext)) {
                        if (!nm.startsWith(".") && k.size() >= 0) {
                            if (jars.size() >= JarLens.MAX_JARS_TRACKED) jarCapped = true;
                            else jars.add(new Cand(k.p(), k.size(), k.mtime()));
                        }
                        skippedFiles++;   // 走查计数与旧口径一致：它名义上仍是被黑名单挡掉的
                        continue;
                    }
                    String rel = inc.isEmpty() ? "" : relOf(root, k.p()).toLowerCase(Locale.ROOT);
                    boolean skipped = nm.startsWith(".") || SKIP_EXT.contains(extOf(nm)) || isExcluded(nm, extra);
                    if ((skipped || incOnly) && !included(nm, rel, inc)) { skippedFiles++; continue; }
                    if (k.size() < 0) { skippedFiles++; continue; }   // 符号链接、设备之类不算普通文件，不跟进去
                    if (cands.size() >= MAX_SCAN_FILES) { cutoff = true; stack.clear(); break; }
                    cands.add(new Cand(k.p(), k.size(), k.mtime()));
                }
            }
        }
        return new Walked(cands, cutoff, skippedDirs, skippedFiles, jars, jarCapped);
    }

    /** 走查栈里的一项：目录 + 它是不是「因为包含格式才走进来的」（是的话只收点名文件）。 */
    private record DirK(Path p, boolean incOnly) {}

    /** 目录里的一项：路径 + 那一次属性读取拿到的「是不是目录 / 多大 / 什么时候改的」，不再逐条追问。 */
    private record Entry(Path p, boolean dir, long size, long mtime) {}

    /** 走查结果：候选文件 + jar/war/ear 名单（只记路径不读内容）+ 三条「没看全」的账。 */
    private record Walked(List<Cand> cands, boolean cutoff, int skippedDirs, int skippedFiles,
                          List<Cand> jars, boolean jarCapped) {}

    /** 后缀：最后一个点之后的部分；没有点（Makefile、Dockerfile）返回空串，空串不会被 {@link #SKIP_EXT} 挡掉。 */
    private static String extOf(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot > 0 ? lowerName.substring(dot + 1) : "";
    }

    /** 额外排除：带 * 的走 {@link FsBrowser#matches}（前/后缀通配），不带的按「名字里含有」算。 */
    private static boolean isExcluded(String lowerName, List<String> extra) {
        for (String pat : extra) {
            if (pat.indexOf('*') >= 0) { if (FsBrowser.matches(lowerName, pat)) return true; }
            else if (lowerName.contains(pat.replace("*", ""))) return true;
        }
        return false;
    }

    /** 分隔符按界面上说得出口的来：空格、逗号、分号（中英文都收）。 */
    private static List<String> splitPatterns(String exclude) {
        List<String> out = new ArrayList<>();
        if (exclude == null || exclude.isBlank()) return out;
        for (String s : exclude.split("[,;，、\\s]+")) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** 「额外包含」的一条：不带 / 的只看文件名；带 / 的看相对工作区根的路径。 */
    private record IncRule(String raw, boolean pathRule, java.util.regex.Pattern rx,
                           java.util.regex.Pattern headRx, String head) {}

    /**
     * 解析「包含格式」：空格/逗号/分号分隔，如 {@code *.log target/*.yml}。
     * 不带 / 的按文件名（{@code *.log} 能救回被扩展名黑名单挡掉的 .log，也能救回 .env 这种点文件）；
     * 带 / 的按相对路径，且第一段会用来决定「要不要走进默认不进的目录」（{@code target/*.log} 才进 target，
     * 只写 {@code *.log} 不会把 node_modules 也翻一遍）。
     */
    private static List<IncRule> parseInclude(String include) {
        List<IncRule> out = new ArrayList<>();
        for (String raw : splitPatterns(include)) {
            String pat = raw.replace('\\', '/');
            boolean pathRule = pat.indexOf('/') >= 0;
            java.util.regex.Pattern rx = (pat.indexOf('*') >= 0 || pat.indexOf('?') >= 0) ? compileGlob(pat) : null;
            String head = pathRule ? pat.substring(0, pat.indexOf('/')) : "";
            java.util.regex.Pattern headRx = (pathRule && (head.indexOf('*') >= 0 || head.indexOf('?') >= 0))
                ? compileGlob(head) : null;
            out.add(new IncRule(pat, pathRule, rx, headRx, head));
        }
        return out;
    }

    /** 包含规则里的通配：`*` 与 `**` 都当任意串（含 /），`?` 当任意一个字符；没有通配就是「含有」。 */
    private static java.util.regex.Pattern compileGlob(String pat) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < pat.length(); i++) {
            char c = pat.charAt(i);
            if (c == '*') {
                while (i + 1 < pat.length() && pat.charAt(i + 1) == '*') i++;
                sb.append(".*");
            } else if (c == '?') sb.append('.');
            else sb.append(java.util.regex.Pattern.quote(String.valueOf(c)));
        }
        return java.util.regex.Pattern.compile(sb.append('$').toString());
    }

    /** 这一份文件是否被「额外包含」点名（点名了就无视内置排除）。 */
    private static boolean included(String lowerName, String lowerRel, List<IncRule> inc) {
        for (IncRule r : inc) {
            String s = r.pathRule() ? lowerRel : lowerName;
            if (r.rx() == null) { if (s.contains(r.raw())) return true; }
            else if (r.rx().matcher(s).matches()) return true;
        }
        return false;
    }

    /** 这个默认不进的目录，是否被某条带路径的包含规则点名要进（看规则第一段）。 */
    private static boolean dirIncluded(String lowerName, List<IncRule> inc) {
        for (IncRule r : inc) {
            if (!r.pathRule()) continue;
            if (r.head().equals("*") || r.head().equals("**")) return true;
            if (r.headRx() != null) { if (r.headRx().matcher(lowerName).matches()) return true; }
            else if (r.head().equals(lowerName)) return true;
        }
        return false;
    }

    /** 相对搜索根的路径，一律 '/' 分隔；拿不到（跨盘之类）就退回绝对路径，界面至少有个能认的位置。 */
    private static String relOf(Path root, Path p) {
        try { return root.relativize(p).toString().replace('\\', '/'); }
        catch (Exception e) { return p.toString(); }
    }

    // ---------------------------------------------------------------- 找定义（Ctrl+悬停）

    /** 一次最多交回几个候选定义（同名的往往不止一处，多了就是刷屏，让用户点）。 */
    public static final int MAX_DEF_CANDS = 12;

    /** 能出「定义」的文件类型：源码 + MyBatis 那类 xml 映射（其余后缀读了也声明不出东西）。 */
    static final Set<String> DEF_EXT = Set.of(
        "java", "kt", "kts", "groovy", "scala", "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue",
        "py", "go", "rb", "php", "c", "h", "cpp", "hpp", "cc", "cs", "swift", "rs", "xml",
        "class");

    /* class 进找定义名单（第五十七批补）：.class 在编辑器里以反编译产物（只读 Java）展示，
       readFile 的 class 分支会把字节码换成反编译正文，declScore 在它上面照常工作——
       所以「只有 class 没有源码」的工程里，Ctrl+悬停也能定位到方法声明。 */

    /** 行尾是这些词的 ⇒ 这行是在声明一个「类型」。 */
    private static final Set<String> TYPE_WORDS = Set.of(
        "class", "interface", "enum", "record", "struct", "trait", "object",
        "protocol", "module", "union", "annotation", "type");

    /** 行尾是这些词的 ⇒ 这行是在声明一个「函数／方法」。 */
    private static final Set<String> MEMBER_WORDS = Set.of("fun", "func", "def", "fn", "sub", "function", "method");

    /** 只跟着修饰符（没有返回类型）的行：多半是字段声明那一头。 */
    private static final Set<String> MODIFIER_WORDS = Set.of(
        "public", "private", "protected", "internal", "static", "final", "abstract", "override",
        "open", "sealed", "async", "synchronized", "default", "virtual", "readonly", "inline", "export");

    /** 基本类型：常量声明形如 {@code public static final int MAX_SIZE =}，靠「前面的词是不是类型」认形状。 */
    private static final Set<String> PRIMITIVE_WORDS = Set.of(
        "boolean", "byte", "char", "short", "int", "long", "float", "double", "void");

    /** 文件里声明的第一个类型（类 / 接口 / 枚举 / record）：用来认「这是不是接口、它实现谁」。 */
    private static final Pattern TYPE_DECL = Pattern.compile(
        "\\b(class|interface|enum|record|struct|trait|object|protocol)\\s+([A-Za-z_$][A-Za-z0-9_$]*)");

    /** {@code implements A, B<C>} 这一小段（截到 { 或 ; 为止），用来把接口实现类认出来。 */
    private static final Pattern IMPLEMENTS_DECL = Pattern.compile("\\bimplements\\b([^{;]*)");

    /** MyBatis 映射头的 namespace：{@code <mapper namespace="com.x.FooMapper">}。 */
    private static final Pattern XML_NAMESPACE = Pattern.compile("\\bnamespace\\s*=\\s*[\"']([^\"']+)[\"']");

    /** MyBatis 映射语句的类型（只为了界面念得出口：这一条 id 是 select 还是 update）。 */
    private static final Pattern XML_STMT = Pattern.compile("<(select|insert|update|delete|sql|resultMap)\\b");

    /** 全大写的名字按「常量」档找：{@code MAX_SIZE}、{@code DEFAULT_TIMEOUT}。
     *  它以前被 {@code Character.isUpperCase} 误认成类型，于是只找同名文件、从不读声明行——这就是常量定位不到的根因。 */
    private static boolean constantName(String s) {
        return s.matches("[A-Z][A-Z0-9_]*") && (s.length() > 1 || s.indexOf('_') >= 0);
    }

    /** 这一行里 {@code sym} 出现在「声明的形状」上给几分（0＝不像声明）。
     *  三种调用形态都直接不计分：{@code a.sym(} 前面挂着别的对象，{@code sym(} 光秃秃一句（前面什么都没有）＝脚本式调用，
     *  {@code a = sym(} 赋值/实参右边（v47 起——这类行以前与声明同分，先出现就把声明顶出该文件的候选）。
     *  真的声明总得有个类型或关键字打头（{@code void sym(}、{@code fun sym(}、{@code List<X> sym(}）；
     *  「类型 名字(」骨架（] 收尾 / 原生类型 / 修饰符 / 大写类型名打头）再抬一档到 4，稳压 {@code return sym(} 这类 3 分残余调用。 */
    private static int declScore(String line, String sym, boolean xml) {
        String t = line.strip();
        if (t.isEmpty() || t.startsWith("//") || t.startsWith("/*") || t.startsWith("*")
            || t.startsWith("#") || t.startsWith("--") || t.startsWith("<!--")) return 0;
        // import/package 行里也会出现大写名字（import static Constants.MAX_SIZE），它引用而不声明
        if (t.startsWith("import ") || t.startsWith("package ")
            || t.startsWith("from ") || t.startsWith("using ")) return 0;
        int best = 0;
        String l = line.toLowerCase(Locale.ROOT), s = sym.toLowerCase(Locale.ROOT);
        boolean constName = constantName(sym);
        for (int from = 0; ; ) {
            int i = l.indexOf(s, from);
            if (i < 0) break;
            from = i + s.length();
            char pre = i == 0 ? ' ' : line.charAt(i - 1);
            if (pre == '.' || pre == '_' || Character.isLetterOrDigit(pre)) continue;   // 挂在别的对象上＝调用，不是声明
            String before = line.substring(0, i).strip();
            String after = line.substring(from).strip();
            String last = lastWord(before);
            int sc;
            if (before.isEmpty()) continue;                            // 前面什么都没有：那就是句「哪儿调了一下」，不是声明
            else if (xml && after.startsWith("\"") && before.toLowerCase(Locale.ROOT).contains("id=")) sc = 6;  // MyBatis：id="sym"
            // 赋值/实参右边的名字是调用不是声明（v47）：a = sym(、具名实参 x = sym(、x == sym( 的右 operand。
            // 声明里名字前面永远不会是 =（MyBatis 的 id="sym" 上一分支已接走，不受这条影响）。
            else if (!xml && before.endsWith("=")) continue;
            // 名字只出现在引号里／行内注释里（接口路径 "fs/definition"、提示语、URL、SQL）：那是文字，不是声明
            else if (insideString(line, i)) continue;
            else if (line.indexOf("//") >= 0 && line.indexOf("//") < i) continue;
            else if (TYPE_WORDS.contains(last)) sc = 6;
            else if (MEMBER_WORDS.contains(last)) sc = 5;
            else if (MODIFIER_WORDS.contains(last)) sc = 3;
            else sc = 2;                                             // 前面是一段返回类型（Java 接口方法就这样）
            // 「类型 名字(」声明骨架加档（v47）：名字后面紧跟 "("、名字前面收在类型上
            //（数组收在 ]、原生类型、修饰符紧邻、或大写开头的类型名）⇒ 抬到 4，文件内稳压残余的
            // return sym( 这类 3 分调用行。抬不上去的都是调用位：收尾是 ( ) : ; { } , ? -> 的
            //（foo(a, sym(、(String[]) sym(、case X: sym(、new Foo(sym(、一行式方法体 { return sym(）。
            if (!xml && after.startsWith("(") && !before.endsWith("(") && !before.endsWith(")")
                && !before.endsWith(":") && !before.endsWith(";") && !before.endsWith("{")
                && !before.endsWith("}") && !before.endsWith(",") && !before.endsWith("?")
                && !before.endsWith("->")
                && (before.endsWith("]") || PRIMITIVE_WORDS.contains(last)
                    || MODIFIER_WORDS.contains(last) || startsUpper(lastRaw(before)))) sc = Math.max(sc, 4);
            // 常量声明：前面是类型或修饰符、后面不是括号。`int MAX_SIZE;`（没有初始化）也认，
            // 但 `return MAX_SIZE;`、`int x = MAX_SIZE;`、`static { MAX_SIZE = 1; }`、`@Ann(MAX_SIZE)` 都不算。
            if (constName && (MODIFIER_WORDS.contains(last) || PRIMITIVE_WORDS.contains(last)
                || (!last.isEmpty() && Character.isUpperCase(last.charAt(0))))
                && !after.startsWith("(")
                && !before.endsWith("{") && !before.endsWith("(")
                && !before.endsWith(";") && !before.endsWith("}")) {
                sc = Math.max(sc, 4);
            }
            if (after.startsWith("(") || after.startsWith("=") || after.startsWith(":") || after.startsWith("<")) sc++;
            best = Math.max(best, sc);
        }
        return best;
    }

    /** 命中位置是否落在这一行的某个字符串字面量里（只算这一行，转义的引号跳过）。 */
    private static boolean insideString(String line, int i) {
        char q = 0;
        for (int k = 0; k < i; k++) {
            char c = line.charAt(k);
            if (q == 0) {
                if (c == '"' || c == '\'') q = c;
            } else if (c == '\\') {
                k++;
            } else if (c == q) {
                q = 0;
            }
        }
        return q != 0;
    }

    /** 取一段文本末尾那个「词」（小写）：前面的空格、泛型尖括号、逗号都不算词。 */
    private static String lastWord(String s) {
        return lastRaw(s).toLowerCase(Locale.ROOT);
    }

    /** 同 {@link #lastWord} 但保留原大小写：判「类型名是不是大写开头」（声明骨架，v47）要用原词。 */
    private static String lastRaw(String s) {
        int e = s.length();
        while (e > 0 && !Character.isLetterOrDigit(s.charAt(e - 1))) e--;
        int b = e;
        while (b > 0 && (Character.isLetterOrDigit(s.charAt(b - 1)) || s.charAt(b - 1) == '_' || s.charAt(b - 1) == '$')) b--;
        return s.substring(b, e);
    }

    /** 词是不是大写字母开头：{@code Cr parseCc(} 这种自定义类型打头的声明靠它认（{@code return sym(} 的小写 return 抬不上来）。 */
    private static boolean startsUpper(String w) {
        return !w.isEmpty() && Character.isUpperCase(w.charAt(0));
    }

    /** 同名（去掉后缀）就算命中：大小写按各系统的实际文件名字面比，找不到再说找不到。 */
    private static boolean sameBaseName(Path p, String sym) {
        String nm = p.getFileName().toString();
        int dot = nm.lastIndexOf('.');
        String base = dot > 0 ? nm.substring(0, dot) : nm;
        return base.equalsIgnoreCase(sym);
    }

    /**
     * 按名字找一个符号的定义（界面上 Ctrl+悬停那一档）。
     *
     * <p><b>这不是 LSP</b>，也没有读任何 IDE 的索引：只按两条名字规则认——
     * ① {@code Foo} 这类首字母大写的，先找<b>同名源文件</b>（{@code Foo.java}、{@code Foo.vue} 之类），
     * 再在那份文件里挑一行「类型声明形状」；同名文件一个都没有时，退一步在名字含它的文件里找声明行。
     * ② {@code bar} 这类方法／字段的，读源码正文找「声明形状」的行（{@code def bar(}、{@code fun bar(}、
     * Java 那类 {@code 返回类型 bar(...)}，以及 MyBatis 映射里的 {@code id="bar"}）；
     * {@code x.bar(} 这种挂在别的对象上的调用行一律不计分。
     *
     * <p>命中多处就把候选都交回界面让用户点，<b>不替他猜</b>；一条都没有也要说清为什么没有
     * （扫了哪些、按什么口径、有没有没扫全），不把「没找到」写成「不存在」。
     *
     * <p>第三版起按「对象.方法」先消一层歧（离 IDEA 近一点，但不是语义分析）：从<b>调用文件</b>里
     * 把接收者认成类型——{@code this} 就是本文件的类型、{@code Foo} 就是 Foo、{@code foo} 就在调用文件里
     * 找 {@code Foo foo} 这样的声明；认出来之后，同名候选里属于这个类型的排前面，参数个数对得上的再靠前。
     * 认不出来就退回只按名字与声明形状排，并在 notes 里说清「为什么这次没按对象认」。
     *
     * <p>第四版（2026-10-31）补「裸调用」这条最常见的路（悬停不带接收者的本类方法 / 静态调用）：
     * 赋值右边的调用行（{@code a = sym(}）不再算声明——以前它与声明同分，先出现就把声明顶出该文件的
     * 唯一候选，这是「悬停跳到另一处调用」的主根因；「类型 名字(」的声明骨架抬到 4 分；
     * 「对象/本文件」两个排序加成只给形状分 ≥4 的候选，调用行不再能靠「恰好在本文件」压过别文件里的真声明。
     *
     * @param rawWorkspace 选定的工作区根：走查越不出这一棵
     * @param fromPath     当前正在看的文件（用来把同目录、同后缀的候选排前面；也是认接收者类型的依据；可空）
     * @param rawSymbol    界面上取到的那个词，允许 {@code Foo.bar} 这种写法（取最后一段，前一段用来认对象）
     * @param exclude      跟搜索共用的那份「额外排除」
     * @param scope        跟搜索共用的那份「范围」：逗号分隔的一级子目录名，留空＝整棵工作区
     */
    public static Map<String, Object> definition(String rawWorkspace, String fromPath, String rawSymbol,
                                                 String exclude, String scope, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        String raw = rawSymbol == null ? "" : rawSymbol.trim();
        if (raw.isEmpty()) { out.put("error", "没有要找定义的词"); return out; }
        String sym = raw, owner = "";
        int cut = Math.max(raw.lastIndexOf('.'), raw.lastIndexOf('$'));
        if (cut >= 0) {
            sym = raw.substring(cut + 1);
            owner = raw.substring(0, cut);
        }
        if (!sym.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            out.put("error", "「" + raw + "」不是一个能找定义的词：这一版只认字母开头的标识符（字母、数字、下划线和 $，"
                + "可以带 Foo.bar 这种前缀）；中文、纯数字或带运算符的选区没有「定义」可找。");
            return out;
        }
        Path root;
        try { root = Paths.get(rawWorkspace).toAbsolutePath().normalize(); }
        catch (InvalidPathException | NullPointerException e) { out.put("error", "工作区路径不合法: " + rawWorkspace); return out; }
        if (!Files.isDirectory(root)) { out.put("error", "工作区不存在或不是目录: " + root); return out; }
        Path from = null;
        if (fromPath != null && !fromPath.isBlank()) {
            try { from = Paths.get(fromPath).toAbsolutePath().normalize(); }
            catch (InvalidPathException e) { from = null; }
            if (from != null && !from.startsWith(root)) from = null;   // 越出工作区的当前文件不拿来定优先级
        }
        final String want = sym;
        // 全大写名字先按常量档认：它以前被首字母大写直接判成「类型」，于是只找同名文件（不会有人给
        // MAX_SIZE 建一个 MAX_SIZE.java），从不读声明行——这就是「常量类.常量名」定位不到的根本原因。
        final boolean constish = constantName(want);
        boolean typeish = !want.isEmpty() && Character.isUpperCase(want.charAt(0)) && !constish;
        // 调用点写了「对象.方法」时，接收者那一段就是类型；常量档不拿它去认实现（Constants 不是接口）
        String ownerSimple = owner.isEmpty() ? "" : owner.substring(owner.lastIndexOf('.') + 1).replaceAll("[^A-Za-z0-9_$]", "");
        if (constish || ownerSimple.isEmpty() || !Character.isUpperCase(ownerSimple.charAt(0))) ownerSimple = "";
        List<String> extra = splitPatterns(exclude);
        List<String> scopeBad = new ArrayList<>();
        List<Path> starts = scopeRoots(root, scope, scopeBad);
        if (scope != null && !scope.isBlank() && starts.isEmpty()) {
            out.put("error", "「范围」里没有一个能用的目录，这一步没有找：" + String.join("；", scopeBad)
                + "（想找整棵工作区就把范围清空）");
            return out;
        }
        Walked w = walkCached(root, starts, extra, List.of());
        List<String> notes = new ArrayList<>();
        notes.add(builtInNote());
        walkExcludedNote(notes);
        if (starts.size() == 1 && starts.get(0).equals(root)) {
            notes.add("范围：整棵工作区");
        } else {
            notes.add("范围：只在这 " + starts.size() + " 个一级目录里找 —— "
                + starts.stream().map(p -> p.getFileName().toString()).reduce((a, b) -> a + "、" + b).orElse(""));
        }
        scopeBad.forEach(x -> notes.add("这一条范围没用上：" + x));
        Reads reads = Reads.of(fencedDirs);
        // 调用点：接收者是谁、参数几个——只在调用文件里认（不读工程索引），认不出就明说这次没按对象排
        CallSite site = callSiteOf(from, owner, want, fencedDirs);
        notes.add(site.note());
        notes.add(constish
            ? "找定义的口径（按名字，不是 LSP）：常量名按「字段声明形状」读源码找（public static final int " + want
              + " =、static final String " + want + " =、const " + want + " = 这类）；返回 " + want
              + "、int x = " + want + " 这种引用行不算声明。"
            : typeish
            ? "找定义的口径（按名字，不是 LSP）：先找同名源文件 " + want + ".java/.kt/.vue 这些，再在那份文件里挑「类型声明」那一行；"
              + "同名文件没有时，退一步在名字含它的源文件里找声明行。"
            : "找定义的口径（按名字，不是 LSP）：读源码正文找「声明形状」的行（def/fun/function " + want + "(、"
              + "Java 那类「返回类型 " + want + "(…」，以及映射 xml 里的 id=\"" + want + "\"）；"
              + "x." + want + "( 挂在别的对象上的、光一句 " + want + "( 的、以及 a = " + want + "( 赋值右边的调用行都不算声明。");
        if (w.cutoff) notes.add("目录走查撞到 " + MAX_SCAN_FILES + " 个文件的上限，这个工作区没扫完，候选可能不全");

        // ① 同名文件优先（类型档几乎都落在这一档，也是唯一不用读正文的一档）
        List<Cand> named = new ArrayList<>();
        List<Cand> srcs = new ArrayList<>();
        for (Cand c : w.cands) {
            String e = extOf(c.p().getFileName().toString().toLowerCase(Locale.ROOT));
            if (!DEF_EXT.contains(e)) continue;
            srcs.add(c);
            if (sameBaseName(c.p(), want)) named.add(c);
        }
        List<Map<String, Object>> cands = new ArrayList<>();
        // 同一趟扫描顺手留下的文件级事实：这个文件声明了什么类型、它 implements 谁、xml 的 namespace 是什么。
        // 接口实现与 MyBatis 映射就是拿这些跟「这次找的是哪个接口」对出来的，不另开第二趟读盘。
        Map<String, FileScan> scans = new java.util.concurrent.ConcurrentHashMap<>();
        long deadline = t0 + MAX_MS * 1_000_000L;
        AtomicBoolean over = new AtomicBoolean();
        // 同名文件先就地读一遍：这一档只读那几份，通常一两个文件
        for (Cand c : named) {
            FileScan fs = scanFile(c, want, reads, 0, null);
            scans.put(c.p().toString(), fs);
            if (fs.decl() != null) cands.add(cand(c.p(), root, fs.decl(), from, want, owner, site, "同名源文件里的声明行"));
        }
        cands.sort(DEF_RANK);
        if (cands.isEmpty() && typeish) {
            // 类名没有同名文件：只在「名字里含它」的源文件里找（内部类、文件名与类名不一致那类），一趟就够
            String lw = want.toLowerCase(Locale.ROOT);
            List<Cand> inName = new ArrayList<>();
            for (Cand c : srcs) {
                if (c.p().getFileName().toString().toLowerCase(Locale.ROOT).contains(lw)) inName.add(c);
            }
            notes.add(!named.isEmpty()
                ? "有 " + named.size() + " 个同名源文件，但里面没找到「" + want + "」的声明行"
                  + "（文件名对上了不等于它在这儿声明了这个类型；也可能声明那一行的写法不在上面这套形状里）"
                : inName.isEmpty()
                  ? "按名字一条候选都没有：这一棵里没有文件名含「" + want + "」的源文件（不是它一定不存在，"
                    + "是这一版只按名字认，不做语义分析）"
                  : "没有同名源文件，退到「文件名含「" + want + "」」的 " + inName.size() + " 个源文件里找声明行");
            scanDecls(inName, want, reads, cands, root, from, owner, site, deadline, over, scans);
        } else if (cands.isEmpty() && !named.isEmpty()) {
            notes.add("有 " + named.size() + " 个同名源文件，但里面没找到「" + want + "」的声明行"
                + "（可能是这份文件只有引用、或声明那行的写法不在上面这套形状里）");
        }
        if (cands.isEmpty() && !typeish) {
            // 按调用文件的语言族先读同一族：整棵 cms-zhaoshang 有 3754 个源码文件，其中 2221 个是 JS，
            // 对一份 Java 页的方法声明毫无用处却占掉四分之三的读盘；同一族里一条都没有时再读剩下的，不丢候选。
            String curFam = from == null ? ""
                : LENS_FAMILY_OF.getOrDefault(extOf(from.getFileName().toString().toLowerCase(Locale.ROOT)), "");
            List<Cand> sameFam = new ArrayList<>();
            List<Cand> rest = new ArrayList<>();
            for (Cand c : srcs) {
                String e = extOf(c.p().getFileName().toString().toLowerCase(Locale.ROOT));
                if (!curFam.isEmpty() && curFam.equals(LENS_FAMILY_OF.get(e))) sameFam.add(c);
                else rest.add(c);
            }
            if (sameFam.isEmpty() || rest.isEmpty()) {
                notes.add("这一趟要读 " + srcs.size() + " 个源码文件（并行，单文件读取上限 "
                    + FsBrowser.readMaxLabel() + "，" + (MAX_MS / 1000) + " 秒墙钟）");
                scanDecls(srcs, want, reads, cands, root, from, owner, site, deadline, over, scans);
                if (cands.isEmpty()) {
                    notes.add(srcs.isEmpty()
                        ? "这一棵里没有可找的源文件（按上面那套内置排除＋" + DEF_EXT.size() + " 种源码后缀筛完是 0 个）"
                        : "读完这 " + srcs.size() + " 个源码文件，没有一行形状像「" + want + "」的声明"
                          + "（也可能它藏在别的写法里，这一版不猜——可以先用上面的关键字搜索）");
                }
            } else {
                notes.add("先读跟当前文件同族的 " + sameFam.size() + " 个源码文件（另一种语言的 " + rest.size()
                    + " 个先不读；同族里找不到再读它们）");
                scanDecls(sameFam, want, reads, cands, root, from, owner, site, deadline, over, scans);
                if (cands.isEmpty() && !over.get()) {
                    notes.add("同一族里没有「" + want + "」的声明，再读剩下 " + rest.size() + " 个源码文件");
                    scanDecls(rest, want, reads, cands, root, from, owner, site, deadline, over, scans);
                }
                if (cands.isEmpty()) {
                    notes.add(over.get()
                        ? "同一族里没有「" + want + "」的声明，另一种语言的文件没读完（" + (MAX_MS / 1000) + " 秒墙钟到了）"
                        : "读完这 " + srcs.size() + " 个源码文件，没有一行形状像「" + want + "」的声明"
                          + "（也可能它藏在别的写法里，这一版不猜——可以先用上面的关键字搜索）");
                }
            }
        }
        // 同一符号既有「真声明」（形状分 ≥3）又有「句子里刚好提到这个名字」（分 <3，典型是 foo(bar) 这种调用、
        // this::bar 这种方法引用）时，后者不是定义：留着只会让单候选自动跳转跳错地方。
        if (!cands.isEmpty() && cands.stream().anyMatch(c -> num(c.get("score")) >= 3)) {
            cands.removeIf(c -> num(c.get("score")) < 3);
        }
        // 接口实现 / MyBatis 映射：拿「这次找的接口」跟同一趟扫描留下的 implements / namespace 对，
        // 对上就把候选标成「实现」「SQL」，排到同名散落声明前面；一条都对不上也要在口径里说清。
        classify(cands, scans, want, ownerSimple, constish, notes);
        cands.sort(DEF_RANK);
        // 「对象.方法」已经认出接收者类型时，IDEA 的手感是只看这个类型自己的声明。以前只把匹配项排前面，
        // 实现类与 MyBatis 映射仍会一起列出来（用户实报「还是把 dao 层和 mybatis 一起搜出来」）。
        // 这里收窄：只要有对得上的源码声明就只留它（重载仍然是多条）；一条都没有才退回按名字排，并说清原因。
        if (!constish && !owner.isEmpty() && !site.type().isEmpty()) {
            String t = site.type();
            List<Map<String, Object>> inType = cands.stream()
                .filter(c -> !Boolean.TRUE.equals(c.get("xml")))
                .filter(c -> baseOf(Paths.get(String.valueOf(c.get("path")))).equalsIgnoreCase(t))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            if (!inType.isEmpty()) {
                int dropped = cands.size() - inType.size();
                cands = inType;
                // classify 先写过一句「实现 / 映射也一并列了」；收窄把它们拿掉以后那句就不成立了。
                // 口径要么别写、要么写现在的样子：这里把旧句撤掉，只留下收窄这一条交代去向。
                if (dropped > 0) notes.removeIf(n -> n.startsWith("接口实现 / MyBatis 映射也一并列了"));
                notes.add("按接收者类型「" + t + "」收窄：只在 " + t + " 的源文件里找这个方法"
                    + (cands.size() > 1 ? "（同名有 " + cands.size() + " 处，可能是重载，由你点）" : "")
                    + (dropped > 0 ? "；另外 " + dropped + " 条同名的实现/映射没有列进来" : ""));
            } else {
                notes.add("接收者类型认成了「" + t + "」，但找到的声明都不在 " + t
                    + " 的源文件里（可能是继承/默认方法，这一版不读继承链）：下面退回按名字与形状排");
            }
        }
        // jar/war/ear 条目（第七十二批）：工作区源码一条都没有、找的是类型名时，退到这趟走到的包里按条目名找。
        // 只比条目名不读内容（中央目录一趟，大包也是毫秒级）；点开＝伪路径，/api/fs/read 反编译只读。
        // 名单只来自走查走到的目录：target 这类默认不进的目录里的包不在名单（搜索侧可用「额外包含」点名进），
        // 仓库（.m2）里的依赖 jar 越不出工作区根，本来也够不着。
        if (cands.isEmpty() && typeish && !w.jars.isEmpty()) {
            List<Cand> sel = new ArrayList<>(w.jars);
            sel.sort(Comparator.comparing(c -> c.p().toString()));
            int limit = Math.min(sel.size(), JarLens.MAX_JARS_PER_PASS);
            int jarEntries = 0;
            for (int i = 0; i < limit && cands.size() < MAX_DEF_CANDS; i++) {
                Cand j = sel.get(i);
                for (String en : JarLens.classEntries(j.p(), want, JarLens.MAX_DEF_JAR_ENTRIES)) {
                    if (cands.size() >= MAX_DEF_CANDS) break;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("path", j.p() + "!/" + en);
                    m.put("rel", relOf(root, j.p()) + "!/" + en);
                    m.put("name", en.substring(en.lastIndexOf('/') + 1));
                    m.put("line", 1);
                    m.put("text", "class 条目 " + en);
                    m.put("score", 5);
                    m.put("why", "jar 条目同名 class（" + j.p().getFileName() + "；点开＝反编译只读，非源码）");
                    cands.add(m);
                    jarEntries++;
                }
            }
            if (cands.isEmpty()) {
                notes.add("jar 名单里也没有：这趟走到的 " + sel.size() + " 个 jar/war 里没有条目名对得上「" + want
                    + "」的 class（依赖仓库里的 jar 够不着——找定义只搜工作区；target 这类默认不进的目录里的包也不在名单）");
            } else {
                notes.add("工作区源码里没有，退到 jar/war 条目名找：交回 " + jarEntries + " 个 class 条目（点开＝反编译只读）");
            }
        }
        if (cands.size() > MAX_DEF_CANDS) {
            notes.add("候选超过 " + MAX_DEF_CANDS + " 个，只交回排在前面的这些（关键字更长或先搜类名能收窄）");
            cands = new ArrayList<>(cands.subList(0, MAX_DEF_CANDS));
        }
        out.put("symbol", want);
        out.put("raw", raw);
        out.put("owner", owner);
        out.put("kind", constish ? "constant" : typeish ? "type" : "member");
        out.put("implCount", cands.stream().filter(c -> "impl".equals(c.get("role"))).count());
        out.put("sqlCount", cands.stream().filter(c -> "sql".equals(c.get("role"))).count());
        out.put("from", from == null ? "" : from.toString());
        out.put("scope", starts.size() == 1 && starts.get(0).equals(root) ? List.of()
            : starts.stream().map(p -> p.getFileName().toString()).toList());
        out.put("candidates", cands);
        out.put("total", cands.size());
        out.put("scannedFiles", w.cands.size());
        if (over.get()) notes.add("超过 " + (MAX_MS / 1000) + " 秒没读完，这份候选不完整（先缩小关键字或勾上范围）");
        out.put("complete", !w.cutoff && !over.get());
        out.put("notes", notes);
        out.put("ms", (System.nanoTime() - t0) / 1_000_000L);
        return out;
    }

    /** 一趟读源码找声明行，命中就地收进 {@code out}；到点没读完的把 {@code over} 立起来（不把「没读」念成「没有」）。
     *  同一趟也把文件级事实（类型声明 / implements / xml namespace）记进 {@code scans}，接口实现与映射 id 都从这儿对。 */
    private static void scanDecls(List<Cand> list, String want, Reads reads, List<Map<String, Object>> out,
                                  Path root, Path from, String owner, CallSite site, long deadline, AtomicBoolean over,
                                  Map<String, FileScan> scans) {
        parallelFor(list.size(), i -> {
            FileScan fs = scanFile(list.get(i), want, reads, deadline, over);
            scans.put(list.get(i).p().toString(), fs);
            if (fs.decl() == null) return;
            synchronized (out) {
                out.add(cand(list.get(i).p(), root, fs.decl(), from, want, owner, site,
                    "按声明形状找到（这一行的形状分 " + fs.decl().score() + "）"));
            }
        });
    }

    /** 一次声明命中：行号（1 起）、那一行原文、以及「有多像声明」的分。 */
    private record Decl(int line, String text, int score) {}

    /** 一个文件读一遍留下的、跟「找定义」有关的事实：最像声明的那一行、声明的类型、实现了谁、xml 的 namespace。 */
    private record FileScan(Decl decl, String typeName, String typeKind, List<String> impls, String namespace) {
        static final FileScan EMPTY = new FileScan(null, "", "", List.of(), "");
    }

    /**
     * 这份文件里最像「{@code want} 的声明」的那一行，顺手把类型 / implements / namespace 认下来；没有就交回空。
     *
     * <p>读的上限与搜索同一套：单文件走 {@link UiLimits}（config 的 ui.file-read-max-kb）、开头有 0x00 的不读、读取围栏里的不读。
     * 给了 {@code deadline} 就认墙钟：到点不读了，把 {@code over} 立起来——「没读到」与「没有」是两件事。
     */
    private static FileScan scanFile(Cand c, String want, Reads reads, long deadline, AtomicBoolean over) {
        if (UiLimits.overRead(c.size())) return FileScan.EMPTY;
        if (deadline > 0 && System.nanoTime() > deadline) { if (over != null) over.set(true); return FileScan.EMPTY; }
        Read rd = readFile(c, reads);
        if (rd.entry() == null) return FileScan.EMPTY;
        String text = rd.entry().text;
        if (!rd.entry().lower().contains(want.toLowerCase(Locale.ROOT))) return FileScan.EMPTY;
        boolean xml = c.p().getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
        String[] arr = text.split("\r?\n", -1);
        // 跨行字符串（Java 文本块、JS 模板串、Python 三引号）里的行整行跳过：提示语、模板里的词不是声明。
        // 单引号/双引号那类只在本行内闭合的，交给 declScore 的逐行判断。
        List<String> blocks = switch (extOf(c.p().getFileName().toString().toLowerCase(Locale.ROOT))) {
            case "java", "kt", "kts", "groovy", "scala" -> List.of("\"\"\"");
            case "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue" -> List.of("`");
            case "py" -> List.of("\"\"\"", "'''");
            default -> List.of();
        };
        boolean inBlock = false;
        Decl best = null;
        String typeName = "", typeKind = "", namespace = "";
        List<String> impls = new ArrayList<>();
        for (int i = 0; i < arr.length; i++) {
            String ln = arr[i];
            if (!blocks.isEmpty()) {
                boolean flip = false;
                for (String b : blocks) {
                    int n = 0;
                    for (int k = ln.indexOf(b); k >= 0; k = ln.indexOf(b, k + b.length())) n++;
                    if (n % 2 == 1) flip = true;
                }
                if (inBlock) { if (flip) inBlock = false; continue; }
                if (flip) { inBlock = true; continue; }
            }
            if (ln.length() > MAX_LINE_CHARS * 4) continue;         // 超长行多半是压缩产物，不是声明
            if (!isCommentLine(ln)) {
                if (xml) {
                    if (namespace.isEmpty()) {
                        Matcher m = XML_NAMESPACE.matcher(ln);
                        if (m.find()) namespace = m.group(1);
                    }
                } else {
                    if (typeName.isEmpty()) {
                        Matcher m = TYPE_DECL.matcher(ln);
                        if (m.find()) { typeKind = m.group(1).toLowerCase(Locale.ROOT); typeName = m.group(2); }
                    }
                    Matcher m = IMPLEMENTS_DECL.matcher(ln);
                    if (m.find()) impls.addAll(implNames(m.group(1)));
                }
            }
            int sc = declScore(ln, want, xml);
            if (sc > (best == null ? 0 : best.score())) {
                best = new Decl(i + 1, clip(ln.strip()), sc);
                // 声明行已经足够像，且这文件该认的头部事实也拿到了，就不再往下翻（大文件省时间）；
                // 头部事实还没拿到时继续往后走一小段，避免 implements / namespace 写在后一行就没认出来。
                if (sc >= 7 && (xml ? !namespace.isEmpty() : !typeName.isEmpty())) break;
            }
        }
        return new FileScan(best, typeName, typeKind, impls, namespace);
    }

    /** 注释行：类型 / implements / namespace 只在真正的声明行上认，注释里写例子不算。 */
    private static boolean isCommentLine(String ln) {
        String t = ln.strip();
        return t.startsWith("//") || t.startsWith("/*") || t.startsWith("*")
            || t.startsWith("#") || t.startsWith("--") || t.startsWith("<!--");
    }

    /** {@code implements} 后面那一小段拆成简单类名：{@code Foo, Bar<Baz>, com.x.Qux} → Foo / Bar / Qux。 */
    private static List<String> implNames(String rest) {
        String cleaned = rest.replaceAll("<[^<>]*>", "").replaceAll("<[^<>]*>", "");
        List<String> out = new ArrayList<>();
        for (String part : cleaned.split(",")) {
            String x = part.strip().replaceAll("@[A-Za-z0-9_$.]+", "").strip();
            int dot = x.lastIndexOf('.');
            if (dot >= 0) x = x.substring(dot + 1);
            x = x.replaceAll("[^A-Za-z0-9_$].*$", "");
            if (!x.isEmpty()) out.add(x);
        }
        return out;
    }

    /**
     * 给候选标上「这是接口 / 实现 / MyBatis SQL / 普通声明」，并说清这一档展开没有。
     *
     * <p>对的是同一趟扫描留下的 {@link FileScan}：{@code implements} 里出现这次找的接口 ⇒ 这一条是实现；
     * xml 的 {@code namespace} 指向它 ⇒ 这一条是映射 id。不读依赖、不建索引，所以「没对上」只说
     * 「这一棵里没找到」，不说「不存在」。
     */
    private static void classify(List<Map<String, Object>> cands, Map<String, FileScan> scans, String want,
                                 String ownerSimple, boolean constish, List<String> notes) {
        java.util.LinkedHashSet<String> targets = new java.util.LinkedHashSet<>();
        if (!constish) {
            if (!ownerSimple.isEmpty()) targets.add(ownerSimple);
            for (Map<String, Object> c : cands) {
                FileScan fs = scans.get(String.valueOf(c.get("path")));
                if (fs != null && "interface".equals(fs.typeKind()) && !fs.typeName().isEmpty()) targets.add(fs.typeName());
            }
        }
        int implN = 0, sqlN = 0;
        for (Map<String, Object> c : cands) {
            FileScan fs = scans.get(String.valueOf(c.get("path")));
            boolean xml = Boolean.TRUE.equals(c.get("xml"));
            String role;
            if (constish) {
                role = xml ? "xml" : "const";
                if (!xml) appendWhy(c, "；这是常量（静态字段）声明");
            } else if (xml) {
                String ns = fs == null ? "" : fs.namespace();
                String simple = ns.isEmpty() ? "" : ns.substring(ns.lastIndexOf('.') + 1);
                boolean link = !ns.isEmpty() && !targets.isEmpty()
                    && targets.stream().anyMatch(t -> t.equalsIgnoreCase(simple));
                if (link) {
                    role = "sql";
                    c.put("link", ns);
                    Matcher m = XML_STMT.matcher(String.valueOf(c.get("text")));
                    appendWhy(c, "；这是 MyBatis 映射 namespace=\"" + ns + "\" 里的 id=\"" + want + "\""
                        + (m.find() ? "（" + m.group(1) + " 语句）" : ""));
                } else {
                    role = "xml";
                }
            } else if (fs != null && "interface".equals(fs.typeKind())) {
                role = "iface";
                appendWhy(c, "；这是接口里的方法声明");
            } else if (fs != null && firstHit(fs.impls(), targets) != null) {
                String hit = firstHit(fs.impls(), targets);
                role = "impl";
                c.put("link", hit);
                appendWhy(c, "；这是实现「" + hit + "」的类里的同名方法");
            } else {
                role = "decl";
            }
            c.put("role", role);
            if ("impl".equals(role)) implN++;
            if ("sql".equals(role)) sqlN++;
        }
        if (constish) return;
        if (implN + sqlN > 0) {
            notes.add("接口实现 / MyBatis 映射也一并列了：对上 " + implN + " 个实现、 " + sqlN
                + " 条 SQL id（同一趟读源码顺手认的 implements / namespace，不读依赖）；候选里带「实现」「SQL」标的就是。");
        } else if (!targets.isEmpty()) {
            notes.add("按「implements " + String.join(" / ", targets) + "」和 MyBatis 的 namespace 找过实现与 SQL，"
                + "这一棵里一条都没对上（实现可能在依赖里，或这一版没从这几行里认出来——不是它们一定不存在）。");
        } else {
            notes.add("这一档没展开接口实现 / MyBatis 映射：没认出这次找的是哪个接口"
                + "（取词时带上「接口.方法」更准，悬停接口里的方法也可以）。");
        }
    }

    private static String firstHit(List<String> impls, java.util.Set<String> targets) {
        for (String i : impls) {
            for (String t : targets) if (i.equalsIgnoreCase(t)) return i;
        }
        return null;
    }

    private static void appendWhy(Map<String, Object> c, String s) {
        c.put("why", String.valueOf(c.get("why")) + s);
    }

    /** 一行原文在界面上只留这么长（与搜索结果同一个截断口径）。 */
    private static String clip(String s) {
        return s.length() > MAX_LINE_CHARS ? s.substring(0, MAX_LINE_CHARS) + "…" : s;
    }

    /**
     * 调用点认出来的接收者线索：type=认出的接收者类型（文件名猜的本类 / 显式接收者 / 字段声明类型，认不出为空）、
     * 是不是「本文件/这个对象自己」、调用处的参数个数（不知道为 -1）；
     * related=参与排序的类型名单（本类 + extends/implements 继承链，第六十九批补）——
     * 无 this 的调用 foo() 的方法多半声明在本类或它的父类/接口里，光拿文件名猜的类名只覆盖前者，
     * 继承的声明排不上（用户实报「本类方法不加 this 有时定位不准」）。空表=这次没有可靠的类型依据。
     */
    private record CallSite(String type, boolean loose, int arity, String note, java.util.List<String> related) {
        CallSite(String type, boolean loose, int arity, String note) { this(type, loose, arity, note, java.util.List.of()); }
    }

    /**
     * 从调用文件里认接收者：只做「一眼能认」的那几档，认不出就回空类型并写清原因——
     * 这一版的目标是「对象.方法」多数时候能落到对的类，而不是假装自己在做类型推导。
     */
    private static CallSite callSiteOf(Path from, String owner, String want, List<Path> fenced) {
        if (from == null) {
            return new CallSite("", false, -1,
                "这次没带调用文件：只按名字与声明形状排（不知道这个方法是挂在哪个对象上调的）");
        }
        if (FsBrowser.refuse(from, fenced) != null) {
            return new CallSite("", false, -1, "调用文件落在读取围栏里，没读它来认接收者：只按名字与声明形状排");
        }
        byte[] raw;
        try { raw = FsBrowser.readCapped(from); }
        catch (IOException e) {
            return new CallSite("", false, -1, "调用文件没读到（" + e.getClass().getSimpleName() + "）：只按名字与声明形状排");
        }
        if (FsBrowser.looksBinary(raw)) {
            // .class 调用文件（第五十七批补）：字节码不硬读，走反编译产物认接收者——
            // 反编译产物就是规整 Java，declaredTypeOf / arityOfCall 在它上面照常工作；
            // 反编译没跑成（没注入/引擎不可用）才放弃，并如实说明。
            String dec = classTextFrom(from, fenced);
            if (dec != null) return callSiteAnalyze(dec, from, owner, want, true);
            return new CallSite("", false, -1, "调用文件是二进制且反编译没跑成，没读它来认接收者：只按名字与声明形状排");
        }
        String text = FsBrowser.decode(raw);
        return callSiteAnalyze(text, from, owner, want, false);
    }

    /** .class 调用文件的反编译正文（第五十七批）：resolver 由启动方注入；没注入/没跑成回 null。 */
    private static String classTextFrom(Path p, List<Path> fenced) {
        var r = classTextResolver;
        if (r == null) return null;
        try { return r.apply(p, fenced); } catch (Exception e) { return null; }
    }

    /** callSiteOf 的分析段：text 是调用文件的正文（源码或反编译产物），规则完全同一套。 */
    private static CallSite callSiteAnalyze(String text, Path from, String owner, String want, boolean fromClass) {
        String selfType = baseOf(from);
        String seg = owner.isEmpty() ? "" : owner.substring(owner.lastIndexOf('.') + 1)
            .replaceAll("[^A-Za-z0-9_$]", "");
        int callArity = arityOfCall(text, seg, want);
        // 本类与继承链（第六十九批补）：无 this/this/super 调用的方法多半声明在本类或它的
        // 父类/接口里——把 extends/implements 链上的类型一起带进排序依据。
        java.util.List<String> chain = new java.util.ArrayList<>();
        if (selfType != null && !selfType.isBlank()) chain.add(selfType);
        for (String sup : supertypesOf(text, selfType)) {
            if (!chain.stream().anyMatch(x -> x.equalsIgnoreCase(sup))) chain.add(sup);
        }
        if (seg.isEmpty()) {
            // 没有接收者时不比参数个数：这个名字在这一行里第一次出现可能是声明本身或别处的引用，数出来的不是「这一处调用」
            String note = (fromClass ? "调用文件是 .class（接收者与同名声明都按反编译产物认的）。" : "")
                + "这次取到的是不带接收者的名字：同文件与继承链（extends/implements）上的声明排在前面"
                + (chain.size() > 1 ? "（" + String.join("、", chain) + "）" : "")
                + "（同名方法在别的类里时，用「对象.方法」取词更准）";
            return new CallSite(selfType, true, -1, note, chain);
        }
        if (seg.equals("this") || seg.equals("super")) {
            return new CallSite(selfType, true, callArity,
                "按「" + seg + "」认成本文件的类型 " + selfType + "：这个类型的声明排在前面", chain);
        }
        if (Character.isUpperCase(seg.charAt(0))) {
            return new CallSite(seg, seg.equalsIgnoreCase(selfType), callArity,
                "按「对象.方法」认接收者：接收者是类型名 " + seg + "，这个类型的声明排在前面",
                java.util.List.of(seg));
        }
        String t = declaredTypeOf(text, seg);
        if (t != null && !t.isEmpty()) {
            return new CallSite(t, t.equalsIgnoreCase(selfType), callArity,
                "按「对象.方法」认接收者：调用文件里「" + seg + "」声明成 " + t + "，它的声明排在前面",
                java.util.List.of(t));
        }
        return new CallSite("", false, callArity,
            "接收者「" + seg + "」在这一版里认不出是哪个类型（调用文件里没找到它的声明，也可能是链式调用的返回值）："
            + "这次只按名字与声明形状排");
    }

    /**
     * 调用文件的 extends/implements 类型名单（第六十九批补）：无 this 的调用 foo() 的方法多半
     * 声明在本类或它的父类/接口里——光拿「文件名猜的类名」只覆盖本类，继承的声明排不上。
     * 只抓「class/interface/enum &lt;本类名&gt;」那一行的 extends/implements 主名（剥掉泛型段），
     * 不追继承链的更上层（那是递归工程，这一版不猜）。抓不到回空表。
     */
    private static java.util.List<String> supertypesOf(String text, String selfType) {
        java.util.List<String> out = new ArrayList<>();
        if (selfType == null || selfType.isBlank()) return out;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^(?:(?:public|protected|private|final|abstract|static|sealed|non-sealed)\\s+)*"
                    + "(?:class|interface|enum)\\s+" + java.util.regex.Pattern.quote(selfType)
                    + "\\b([^{;]*)")
                .matcher(text);
            if (!m.find()) return out;
            String head = m.group(1);
            java.util.regex.Matcher s = java.util.regex.Pattern
                .compile("(?:extends|implements)\\s+(.*?)(?=\\s*(?:\\{|//|$))").matcher(head);
            if (!s.find()) return out;
            for (String tk : s.group(1).split("[,\\s]+")) {
                tk = tk.replaceAll("[^A-Za-z0-9_$]", "");
                if (!tk.isEmpty() && Character.isUpperCase(tk.charAt(0)) && !out.contains(tk)) out.add(tk);
            }
        } catch (Exception ignore) { /* 声明行长得很奇怪就不猜，排序退回名字与形状 */ }
        return out;
    }

    /** 调用处那个方法的参数个数：从 {@code obj.sym(} 那个括号数到配对的那一个；跨行调用也认，数不清回 -1。
     *  名字后面不是紧跟括号（{@code Constants.MAX_SIZE * 2}、{@code x = MAX_SIZE;}）就不是调用，不数——否则会把
     *  几百字符外某个不相干的 {@code (} 当成它的参数表，参数个数一错，候选就排歪。 */
    private static int arityOfCall(String text, String recv, String sym) {
        String needle = (recv.isEmpty() ? "" : recv + ".") + sym;
        int i = text.indexOf(needle);
        if (i < 0) i = text.indexOf(sym + "(");
        if (i < 0) return -1;
        int p = text.indexOf('(', i + sym.length());
        if (p < 0 || p - i > 400) return -1;
        if (!text.substring(i + sym.length(), p).isBlank()) return -1;
        return argsIn(text, p, 4_000);
    }

    /** 声明那一行的参数个数（只认同一行里写完的括号表，跨行声明回 -1，这一版不猜）。 */
    private static int arityOfDecl(String text, String sym) {
        int i = text.toLowerCase(Locale.ROOT).indexOf(sym.toLowerCase(Locale.ROOT));
        if (i < 0) return -1;
        int p = text.indexOf('(', i + sym.length());
        if (p < 0) return -1;
        return argsIn(text, p, text.length());
    }

    /** 从 {@code '('} 数到配对的 {@code ')'}：顶层逗号 +1；泛型里的逗号不算；扫到 {@code ';'} 还没收口就认作数不清。 */
    private static int argsIn(String s, int open, int limit) {
        int depth = 0, angle = 0, commas = 0;
        boolean any = false;
        for (int k = open; k < Math.min(s.length(), limit); k++) {
            char c = s.charAt(k);
            if (c == '(') { depth++; continue; }
            if (c == ')') {
                depth--;
                if (depth == 0) return any ? commas + 1 : 0;
                continue;
            }
            if (depth != 1) continue;
            if (c == '<') angle++;
            else if (c == '>') angle = Math.max(0, angle - 1);
            else if (c == ',' && angle == 0) commas++;
            else if (c == ';' && angle == 0) return -1;
            else if (!Character.isWhitespace(c)) any = true;
        }
        return -1;
    }

    /** 调用文件里 {@code name} 声明成什么类型：{@code Foo name}、{@code Foo<X> name}、{@code name = new Foo(}。
     *  多处声明取「离调用点最近的那一处之前的一条」；找不到回 null（不猜）。 */
    private static String declaredTypeOf(String text, String name) {
        String n = Pattern.quote(name);
        Pattern[] ps = {
            // 名字后面允许先有空格再是 ;=,)：`private Foo svc ;` 这种写法以前认不出来，
            // 于是接收者类型丢了、同名方法只能按形状排，最坏会跳进别的类——悬停「查错对象」多半是这一条。
            Pattern.compile("\\b(?:final\\s+)?([A-Z][A-Za-z0-9_$]*)\\s*(?:<[^;(){}]*>)?\\s+" + n + "\\s*(?=[=;,)\\s])"),
            Pattern.compile("\\b" + n + "\\s*=\\s*new\\s+([A-Z][A-Za-z0-9_$]*)"),
            Pattern.compile("\\bvar\\s+" + n + "\\s*=\\s*new\\s+([A-Z][A-Za-z0-9_$]*)"),
        };
        int callAt = text.indexOf(name + ".");
        for (Pattern p : ps) {
            Matcher m = p.matcher(text);
            String hit = null;
            while (m.find()) {
                hit = m.group(1);
                if (callAt >= 0 && m.start() > callAt) break;
            }
            if (hit != null) return hit;
        }
        return null;
    }

    /** 文件名去掉后缀：{@code Foo.java → Foo}，用来把「类型」与「文件」对上。 */
    private static String baseOf(Path p) {
        String nm = p.getFileName().toString();
        int dot = nm.lastIndexOf('.');
        return dot > 0 ? nm.substring(0, dot) : nm;
    }

    /** 一个候选定义：路径＋行号＋那一行原文，外加「凭什么把它排在这儿」。 */
    private static Map<String, Object> cand(Path p, Path root, Decl d, Path from,
                                            String want, String owner, CallSite site, String why) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", p.toString());
        m.put("rel", relOf(root, p));
        m.put("name", p.getFileName().toString());
        m.put("line", d.line());
        m.put("text", d.text());
        m.put("score", d.score());
        String type = site.type() == null ? "" : site.type();
        String ext = extOf(p.getFileName().toString().toLowerCase(Locale.ROOT));
        // MyBatis 映射的 id="同名" 也算一处「定义」，但它不是 Java 声明：在源码里悬停时，
        // 它以前靠形状分 6 压过接口/实现里的声明（形状分 3），跳过去就成了「查错对象」。
        // 单列一个标记，排序时排在源码声明之后，只在没有源码声明时才落到它身上。
        boolean xmlCand = ext.equals("xml");
        // 映射文件常与接口同名（FooMapper.xml），不能拿「文件名对上接收者类型」去抬它：typeHit 只给源码。
        // 「类型对上 / 就在调用文件里」这两个加成只给形状分 ≥4 的候选（v47）：它们是排序的第一把尺子，
        // 调用行（赋值右边的已剔掉，残余 return sym( 这类 3 分）不能靠「恰好在本文件」压过别文件里 5 分的真声明。
        boolean strong = d.score() >= 4;
        // 类型命中扩展到继承链（第六十九批补）：related=本类+extends/implements 链上的类型，
        // 显式接收者分支里=接收者/字段声明类型。声明文件的类名对上任何一个都算对上——
        // 「无 this 调用、方法声明在父类/接口」的场景从此能吃到这个加成。
        java.util.List<String> related = site.related() == null ? java.util.List.of() : site.related();
        String typeMatched = related.stream()
            .filter(r2 -> baseOf(p).equalsIgnoreCase(r2)).findFirst().orElse("");
        boolean typeHit = strong && !xmlCand && !typeMatched.isEmpty();
        boolean selfHit = strong && site.loose() && from != null && from.equals(p);
        boolean arityHit = site.arity() >= 0 && arityOfDecl(d.text(), want) == site.arity();
        StringBuilder w = new StringBuilder(why);
        // 命中的到底是 related 里的哪一个（本类名 / 父类 / 接口）——文案要说准（审查纪律）
        String matchedType = typeMatched.isEmpty() ? type : typeMatched;
        if (typeHit) w.append(site.loose() ? "；本类/继承链上的类型 " : "；接收者类型 ").append(matchedType).append(" 对上了");
        if (selfHit) w.append("；声明就在调它的这个文件里");
        if (arityHit) w.append("；参数个数 ").append(site.arity()).append(" 对上了");
        if (xmlCand) w.append("；这是 MyBatis 映射里的 id=，不是 Java 声明");
        m.put("why", w.toString());
        m.put("typeHit", typeHit);
        m.put("selfHit", selfHit);
        m.put("arityHit", arityHit);
        m.put("sameDir", from != null && from.getParent() != null && from.getParent().equals(p.getParent()));
        m.put("sameExt", from != null && ext.equals(extOf(from.getFileName().toString().toLowerCase(Locale.ROOT))));
        String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
        m.put("ownerHit", !owner.isEmpty() && !owner.equalsIgnoreCase(want) && lower.contains(owner.toLowerCase(Locale.ROOT))
            || (!type.isEmpty() && lower.contains(type.toLowerCase(Locale.ROOT))));
        m.put("xml", xmlCand);
        return m;
    }

    /** 排序：先看「对象.方法」对上的类型（只对形状分 ≥4 的候选生效，调用行吃不到这两个加成——v47）；再分「像声明」与「只是句子里提到这个名字」；同组里接口声明在前，
     *  实现类的方法其次，MyBatis 的 SQL id 再其次，同名散落声明与对不上 namespace 的映射垫后；
     *  然后按声明形状；再同文件、参数个数、同目录、同后缀、前缀对得上，最后按路径（同一符号每次排同一批）。 */
    private static final Comparator<Map<String, Object>> DEF_RANK = (a, b) -> {
        int p = Boolean.TRUE.equals(a.get("typeHit")) ? 1 : 0, q = Boolean.TRUE.equals(b.get("typeHit")) ? 1 : 0;
        if (p != q) return q - p;
        int as = num(a.get("score")) >= 3 ? 1 : 0, bs = num(b.get("score")) >= 3 ? 1 : 0;
        if (as != bs) return bs - as;
        int ar = roleRank(a), br = roleRank(b);
        if (ar != br) return ar - br;
        int x = num(a.get("score")), y = num(b.get("score"));
        if (x != y) return y - x;
        for (String k : new String[] {"selfHit", "arityHit", "sameDir", "sameExt", "ownerHit"}) {
            int r = Boolean.TRUE.equals(a.get(k)) ? 1 : 0, s = Boolean.TRUE.equals(b.get(k)) ? 1 : 0;
            if (r != s) return s - r;
        }
        return String.valueOf(a.get("rel")).compareToIgnoreCase(String.valueOf(b.get("rel")));
    };

    /** 同一符号在候选里扮演的角色：接口声明 → 实现类里的同名方法 → MyBatis SQL id → 普通声明 → 没对上 namespace 的映射。 */
    private static int roleRank(Map<String, Object> c) {
        return switch (String.valueOf(c.get("role"))) {
            case "iface", "const" -> 0;
            case "impl" -> 1;
            case "sql" -> 2;
            case "decl" -> 3;
            default -> 4;
        };
    }

    private static int num(Object v) { return v instanceof Number n ? n.intValue() : 0; }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return (Map<String, Object>) o; }

    // ---------------------------------------------------------------- 用法 / 实现（编辑器行尾徽标）

    /** 一次最多统计多少个声明：一整个类的方法数（最多的那些实体有 148 个 getter/setter，截在前面这些）。 */
    public static final int MAX_LENS_SYMS = 80;
    /** 一个符号最多交回多少条位置（明细面板里够点；剩下的只报数，不把正文灌爆）。 */
    public static final int MAX_LENS_SITES = 60;
    /** 一次返回里所有符号加起来最多带多少条位置。 */
    public static final int MAX_LENS_SITES_ALL = 600;
    /** 结果留多久：同一页切走再切回来不重扫。键里只带当前打开那个文件的时间，所以别的文件改了要靠
     *  {@link #invalidateFile} 按工作区根作废（见那一段）。 */
    public static final long LENS_TTL_MS = 120_000L;
    /** 缓存最多留几份，超了按最早写进去的丢。 */
    public static final int LENS_CACHE_MAX = 8;

    /** 统计结果缓存：键里带着「这一页的声明清单 + 文件修改时间」，所以文件一变就自然不命中。 */
    private static final Map<String, LensCached> LENS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 缓存与扫描串行化：本机单用户，一次只算一份，切标签时旧的那份不会跟新的抢盘。 */
    private static final Object LENS_LOCK = new Object();

    private record LensCached(long at, Map<String, Object> body) {}

    /** 要统计的一个声明：名字、行号（1 起）、种类（method / class / interface …）、所属类型（方法才有）。 */
    private record LensSym(String name, int line, String kind, String owner) {}

    /** 一处出现：文件、行号、那一行原文、以及它在这次统计里算什么（decl / call / ref / sql / sup / impl）。 */
    private record LensSite(String path, String rel, String name, int line, String text, String role) {}

    /** 同一行出现两种角色时留哪一条：越靠前越强（实现 > 声明 > SQL > 调用 > 父类型 > 引用）。 */
    private static final List<String> LENS_ROLE_RANK = List.of("impl", "decl", "sql", "call", "sup", "ref");

    /**
     * 语言族：一次统计只读同一族的文件。理由是本机实测——整棵 cms-zhaoshang 有 3754 个源码文件，
     * 其中 2221 个是 JS（61 MB），对一份 Java 页的「谁调用、谁实现」毫无用处，却占了四分之三的读盘时间。
     * 当前文件后缀不在表里（纯文本页 / 没给当前文件）时不分族，仍按全后缀统计。
     */
    private static final Map<String, String> LENS_FAMILY_OF = Map.ofEntries(
        Map.entry("java", "jvm"), Map.entry("kt", "jvm"), Map.entry("kts", "jvm"),
        Map.entry("groovy", "jvm"), Map.entry("scala", "jvm"), Map.entry("xml", "jvm"),
        Map.entry("class", "jvm"),   // 反编译产物与 Java 同族（第五十七批）：同族先读的那一档把 .class 一起带上
        Map.entry("js", "js"), Map.entry("mjs", "js"), Map.entry("cjs", "js"), Map.entry("jsx", "js"),
        Map.entry("ts", "js"), Map.entry("tsx", "js"), Map.entry("vue", "js"),
        Map.entry("py", "py"), Map.entry("go", "go"), Map.entry("rb", "rb"), Map.entry("php", "php"),
        Map.entry("c", "c"), Map.entry("h", "c"), Map.entry("cpp", "c"), Map.entry("hpp", "c"),
        Map.entry("cc", "c"), Map.entry("cs", "cs"), Map.entry("swift", "swift"), Map.entry("rs", "rs"));

    /** 一个文件读一遍留下的事实：最外层类型是什么、它继承了谁、这次要统计的名字各出现几次。 */
    private static final class LensFile {
        String path = "";
        String typeName = "", typeKind = "";
        int typeLine;
        String typeText = "";
        final List<String> parents = new ArrayList<>();
        final java.util.Set<String> declared = new java.util.HashSet<>();
        final List<LensSite> sites = new ArrayList<>();
        /** 样本被「每个文件每个名字最多 20 条」截过的名字：界面要照实说「还有更多」。 */
        final java.util.Set<String> siteCapped = new java.util.HashSet<>();
        /** 名字 -> {调用, 引用, 声明, SQL id, 父类型提及}；都是精确数，sites 只是前几条样本。 */
        final Map<String, int[]> counts = new HashMap<>();
    }

    /**
     * 「这个接口/方法有多少实现、多少调用」（编辑器里声明行尾那一枚徽标）。
     *
     * <p><b>按名字统计，不是编译器级别的语义分析</b>：一趟目录走查 + 并行读源码，同一个正则把这一页
     * 所有声明的名字一起数出来（不是每个名字扫一遍全仓——那是 N 倍的时间）。
     * 数法：声明＝名字出现在声明形状上；调用＝名字后面跟括号；实现＝
     * implements/extends 了这个类型的类里也有同名声明（方法）或就是这个类型的子类型（类型）。
     *
     * <p>结果按「这一页的声明清单 + 文件修改时间」缓存 {@link #LENS_TTL_MS} 毫秒，
     * 保存单个文件由 {@link #invalidateFile} 按工作区根作废它那几格——切标签回来不会重新扫一遍全仓。
     *
     * @param rawWorkspace 工作区根（走查越不出这一棵）
     * @param rawFile      当前打开的文件（缓存键、以及「自己不算自己的实现」）
     * @param rawSyms      这一页的声明清单：[{name,line,kind,owner}]，由编辑器按语法树取
     * @param exclude      跟搜索共用的那份「额外排除」
     * @param scope        跟搜索共用的那份「范围」：逗号分隔的一级子目录名，留空＝整棵工作区
     */
    public static Map<String, Object> lens(String rawWorkspace, String rawFile, List<Map<String, Object>> rawSyms,
                                           String exclude, String scope, List<Path> fencedDirs) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        Path root;
        try { root = Paths.get(rawWorkspace).toAbsolutePath().normalize(); }
        catch (InvalidPathException | NullPointerException e) { out.put("error", "工作区路径不合法: " + rawWorkspace); return out; }
        if (!Files.isDirectory(root)) { out.put("error", "工作区不存在或不是目录: " + root); return out; }
        Path file = null;
        if (rawFile != null && !rawFile.isBlank()) {
            try { file = Paths.get(rawFile).toAbsolutePath().normalize(); }
            catch (InvalidPathException e) { file = null; }
            if (file != null && !file.startsWith(root)) file = null;
        }
        // 声明清单只收「像标识符」的：编辑器给的是语法树上的名字，正常不会脏；脏了的这条直接不计。
        List<LensSym> syms = new ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (Map<String, Object> m : rawSyms == null ? List.<Map<String, Object>>of() : rawSyms) {
            if (m == null) continue;
            String nm = String.valueOf(m.getOrDefault("name", "")).trim();
            if (!nm.matches("[A-Za-z_$][A-Za-z0-9_$]*")) continue;
            int line = m.get("line") instanceof Number n ? n.intValue() : 0;
            String kind = String.valueOf(m.getOrDefault("kind", "")).trim().toLowerCase(Locale.ROOT);
            String owner = String.valueOf(m.getOrDefault("owner", "")).trim();
            if (!owner.matches("[A-Za-z_$][A-Za-z0-9_$]*")) owner = "";
            if (!seen.add(kind + ":" + nm + ":" + line + ":" + owner)) continue;
            if (syms.size() >= MAX_LENS_SYMS) continue;
            syms.add(new LensSym(nm, line, kind.isEmpty() ? "member" : kind, owner));
        }
        if (syms.isEmpty()) {
            out.put("file", file == null ? "" : file.toString());
            out.put("symbols", List.of());
            out.put("total", 0);
            out.put("complete", true);
            out.put("ms", (System.nanoTime() - t0) / 1_000_000L);
            return out;
        }
        List<String> extra = splitPatterns(exclude);
        List<String> scopeBad = new ArrayList<>();
        List<Path> starts = scopeRoots(root, scope, scopeBad);
        if (scope != null && !scope.isBlank() && starts.isEmpty()) {
            out.put("error", "「范围」里没有一个能用的目录，这一步没有统计：" + String.join("；", scopeBad)
                + "（想统计整棵工作区就把范围清空）");
            return out;
        }
        // 缓存键：根 + 范围 + 排除 + 文件（含修改时间）+ 声明清单。任何一条变了就是要重新算。
        long mtime = 0;
        if (file != null) {
            try { mtime = Files.getLastModifiedTime(file).toMillis(); } catch (IOException | RuntimeException e) { /* 读不到就按 0，键里还有声明清单 */ }
        }
        StringBuilder kb = new StringBuilder();
        kb.append(root).append('|').append(scope == null ? "" : scope).append('|')
          .append(exclude == null ? "" : exclude).append('|').append(file).append('|').append(mtime).append('|');
        for (LensSym s : syms) kb.append(s.kind()).append(':').append(s.name()).append('@').append(s.line())
            .append('/').append(s.owner()).append(';');
        String key = kb.toString();
        LensCached hit = LENS_CACHE.get(key);
        if (hit != null && System.currentTimeMillis() - hit.at() < LENS_TTL_MS) {
            Map<String, Object> cached = new LinkedHashMap<>(hit.body());
            cached.put("cached", true);
            cached.put("ms", (System.nanoTime() - t0) / 1_000_000L);
            return cached;
        }
        synchronized (LENS_LOCK) {
            hit = LENS_CACHE.get(key);
            if (hit != null && System.currentTimeMillis() - hit.at() < LENS_TTL_MS) {
                Map<String, Object> cached = new LinkedHashMap<>(hit.body());
                cached.put("cached", true);
                cached.put("ms", (System.nanoTime() - t0) / 1_000_000L);
                return cached;
            }
            Map<String, Object> body = lensScan(root, file, syms, starts, extra, fencedDirs, t0);
            if (!body.containsKey("error")) {
                if (LENS_CACHE.size() >= LENS_CACHE_MAX) {
                    LENS_CACHE.entrySet().stream().min(Comparator.comparingLong(e -> e.getValue().at()))
                        .ifPresent(e -> LENS_CACHE.remove(e.getKey()));
                }
                LENS_CACHE.put(key, new LensCached(System.currentTimeMillis(), body));
                Map<String, Object> copy = new LinkedHashMap<>(body);
                copy.put("cached", false);
                return copy;
            }
            return body;
        }
    }

    /** 真正那趟扫描：并行读源码，一个正则把这一页所有名字一起数出来，再按 implements/extends 对实现。 */
    private static Map<String, Object> lensScan(Path root, Path file, List<LensSym> syms, List<Path> starts,
                                                List<String> extra, List<Path> fencedDirs, long t0) {
        Map<String, Object> out = new LinkedHashMap<>();
        Walked w = walkCached(root, starts, extra, List.of());
        // 按当前文件的语言族收窄：读同一族的源文件才可能在同一份代码里对得上「谁调用、谁实现」。
        String curExt = file == null ? "" : extOf(file.getFileName().toString().toLowerCase(Locale.ROOT));
        String fam = LENS_FAMILY_OF.getOrDefault(curExt, "");
        List<Cand> srcs = new ArrayList<>();
        for (Cand c : w.cands) {
            String e = extOf(c.p().getFileName().toString().toLowerCase(Locale.ROOT));
            if (!DEF_EXT.contains(e)) continue;
            if (!fam.isEmpty() && !fam.equals(LENS_FAMILY_OF.get(e))) continue;
            srcs.add(c);
        }
        // 一个正则数所有名字：名字之间用 | 连起来，前后各加一条「不是标识符字符」的断言，
        // 保证 getName 不会把 getUserName 里的那截也数进来。
        java.util.LinkedHashSet<String> uniq = new java.util.LinkedHashSet<>();
        for (LensSym s : syms) uniq.add(s.name());
        String alt = uniq.stream().map(Pattern::quote).reduce((a, b) -> a + "|" + b).orElse("");
        Pattern pat = Pattern.compile("(?<![A-Za-z0-9_$])(" + alt + ")(?![A-Za-z0-9_$])");

        Reads reads = Reads.of(fencedDirs);
        List<LensFile> facts = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean over = new AtomicBoolean();
        long deadline = t0 + MAX_MS * 1_000_000L;
        parallelFor(srcs.size(), i -> {
            Cand c = srcs.get(i);
            boolean xml = c.p().getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
            LensFile f = lensFile(c, root, pat, xml, reads, deadline, over);
            if (f != null) facts.add(f);
        });
        String declFile = file == null ? "" : file.toString();
        List<Map<String, Object>> rows = new ArrayList<>();
        int siteBudget = MAX_LENS_SITES_ALL;
        for (LensSym s : syms) {
            int uses = 0, implN = 0, sqlN = 0;
            List<LensSite> sites = new ArrayList<>();
            for (LensFile f : facts) {
                int[] cnt = f.counts.get(s.name());
                if (cnt != null) {
                    uses += cnt[0] + cnt[1];
                    sqlN += cnt[3];
                }
                for (LensSite site : f.sites) if (site.name().equals(s.name())) sites.add(site);
            }
            boolean typeSym = !"method".equals(s.kind());
            for (LensFile f : facts) {
                if (f.typeName.isEmpty() || f.path.equals(declFile)) continue;
                boolean typeImpl = typeSym && f.parents.stream().anyMatch(p -> p.equals(s.name()));
                boolean methodImpl = !typeSym && !s.owner().isEmpty()
                    && f.parents.stream().anyMatch(p -> p.equals(s.owner())) && f.declared.contains(s.name());
                if (typeImpl) {
                    implN++;
                    sites.add(new LensSite(f.path, relOf(root, Paths.get(f.path)), s.name(), f.typeLine, f.typeText, "impl"));
                } else if (methodImpl) {
                    implN++;
                    LensSite decl = null;
                    for (LensSite site : f.sites) {
                        if (site.name().equals(s.name()) && "decl".equals(site.role())) { decl = site; break; }
                    }
                    sites.add(decl != null ? new LensSite(decl.path(), decl.rel(), decl.name(), decl.line(), decl.text(), "impl")
                        : new LensSite(f.path, relOf(root, Paths.get(f.path)), s.name(), 0, "", "impl"));
                }
            }
            // 同一行只留一条（声明行同时被认成「声明」与「实现」时留实现那条；父类型提及被实现那条顶掉）：
            // 面板里一行出现两回只会让人以为有两处。
            java.util.LinkedHashMap<String, LensSite> byLine = new java.util.LinkedHashMap<>();
            for (LensSite x : sites) {
                String lk = x.path() + "#" + x.line();
                LensSite old = byLine.get(lk);
                if (old == null || LENS_ROLE_RANK.indexOf(x.role()) < LENS_ROLE_RANK.indexOf(old.role())) byLine.put(lk, x);
            }
            sites = new ArrayList<>(byLine.values());
            sites.sort(Comparator.comparing(LensSite::path).thenComparingInt(LensSite::line)
                .thenComparing(LensSite::role));
            boolean truncated = sites.size() > MAX_LENS_SITES
                || facts.stream().anyMatch(f -> f.siteCapped.contains(s.name()));
            int keep = Math.min(Math.min(sites.size(), MAX_LENS_SITES), Math.max(0, siteBudget));
            siteBudget -= keep;
            List<Map<String, Object>> sm = new ArrayList<>(keep);
            for (int i = 0; i < keep; i++) {
                LensSite x = sites.get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("path", x.path());
                m.put("rel", x.rel());
                m.put("line", x.line());
                m.put("text", x.text());
                m.put("role", x.role());
                sm.add(m);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", s.name());
            row.put("line", s.line());
            row.put("kind", s.kind());
            row.put("owner", s.owner());
            row.put("uses", uses);
            row.put("impls", implN);
            row.put("sql", sqlN);
            row.put("sites", sm);
            row.put("truncated", truncated || sm.size() < sites.size());
            rows.add(row);
        }
        out.put("file", file == null ? "" : file.toString());
        out.put("scope", starts.size() == 1 && starts.get(0).equals(root) ? List.of()
            : starts.stream().map(p -> p.getFileName().toString()).toList());
        out.put("scannedFiles", srcs.size());
        out.put("symbols", rows);
        out.put("total", rows.size());
        out.put("complete", !w.cutoff && !over.get());
        out.put("ms", (System.nanoTime() - t0) / 1_000_000L);
        return out;
    }

    /**
     * 读一份源码，把这次要统计的名字各数一遍，顺手认下最外层类型与它的 extends/implements。
     *
     * <p>读的上限与搜索同一套（单文件走 {@link UiLimits}、开头 0x00 的不读、围栏里的不读）；
     * 给了 {@code deadline} 就认墙钟，到点不读了并把 {@code over} 立起来——「没读完」不念成「没有」。
     * 名字一处都找不到的文件直接回 null（省下后面所有逐行判断）。
     */
    private static LensFile lensFile(Cand c, Path root, Pattern pat, boolean xml, Reads reads,
                                     long deadline, AtomicBoolean over) {
        if (UiLimits.overRead(c.size())) return null;
        if (System.nanoTime() > deadline) { over.set(true); return null; }
        Read rd = readFile(c, reads);
        if (rd.entry() == null) return null;
        String text = rd.entry().text;
        Matcher probe = pat.matcher(text);
        if (!probe.find()) return null;
        LensFile f = new LensFile();
        f.path = c.p().toAbsolutePath().normalize().toString();
        String rel = relOf(root, c.p());
        String[] arr = text.split("\r?\n", -1);
        boolean inBlock = false;
        List<String> blocks = switch (extOf(c.p().getFileName().toString().toLowerCase(Locale.ROOT))) {
            case "java", "kt", "kts", "groovy", "scala" -> List.of("\"\"\"");
            case "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue" -> List.of("`");
            case "py" -> List.of("\"\"\"", "'''");
            default -> List.of();
        };
        Matcher m = pat.matcher("");
        for (int i = 0; i < arr.length; i++) {
            String ln = arr[i];
            if (!blocks.isEmpty()) {
                boolean flip = false;
                for (String b : blocks) {
                    int n = 0;
                    for (int k = ln.indexOf(b); k >= 0; k = ln.indexOf(b, k + b.length())) n++;
                    if (n % 2 == 1) flip = true;
                }
                if (inBlock) { if (flip) inBlock = false; continue; }
                if (flip) { inBlock = true; continue; }
            }
            if (ln.length() > MAX_LINE_CHARS * 4) continue;
            boolean comment = isCommentLine(ln);
            if (!comment) {
                // 最外层类型 + 它的 extends/implements 只从「声明那一行」认（多行书写的认不全，notes 里说了）
                if (xml) {
                    if (f.typeName.isEmpty()) {
                        Matcher nm2 = XML_NAMESPACE.matcher(ln);
                        if (nm2.find()) {
                            String ns = nm2.group(1);
                            f.typeName = ns.substring(ns.lastIndexOf('.') + 1);
                            f.typeKind = "xml";
                            f.typeLine = i + 1;
                            f.typeText = clip(ln.strip());
                        }
                    }
                } else if (f.typeName.isEmpty()) {
                    Matcher t = TYPE_DECL.matcher(ln);
                    if (t.find() && !insideString(ln, t.start())) {
                        f.typeKind = t.group(1).toLowerCase(Locale.ROOT);
                        f.typeName = t.group(2);
                        f.typeLine = i + 1;
                        f.typeText = clip(ln.strip());
                        String rest = ln.substring(t.end());
                        int brace = rest.indexOf('{');
                        if (brace >= 0) rest = rest.substring(0, brace);
                        Matcher im = IMPLEMENTS_DECL.matcher(rest);
                        if (im.find()) f.parents.addAll(implNames(im.group(1)));
                        if (!"interface".equals(f.typeKind)) {
                            Matcher ex = EXTENDS_DECL.matcher(rest);
                            if (ex.find()) f.parents.addAll(implNames(ex.group(1)));
                        }
                    }
                }
            }
            if (comment) continue;
            m.reset(ln);
            while (m.find()) {
                String nm = m.group(1);
                if (insideString(ln, m.start())) continue;
                int after = m.end();
                while (after < ln.length() && Character.isWhitespace(ln.charAt(after))) after++;
                int sc = declScore(ln, nm, xml);
                // 「implements/extends 后面那个名字」是父类型提及，不是「用了一下」：单独一档，不计进用法数
                // （否则一个接口的用法数会把它自己的实现声明也算进去，跟 IDEA 的数对不上）。
                String role = sc >= 6 && xml ? "sql" : sc >= 3 ? "decl"
                    : !f.parents.isEmpty() && f.parents.contains(nm) ? "sup"
                    : after < ln.length() && ln.charAt(after) == '(' ? "call" : "ref";
                int[] cnt = f.counts.computeIfAbsent(nm, k -> new int[5]);
                switch (role) {
                    case "decl" -> { cnt[2]++; f.declared.add(nm); }
                    case "sql" -> cnt[3]++;
                    case "call" -> cnt[0]++;
                    case "sup" -> cnt[4]++;
                    default -> cnt[1]++;
                }
                // 每个名字在每个文件里最多留 20 条样本：数是精确的，位置只是给面板点的
                int seenN = cnt[0] + cnt[1] + cnt[2] + cnt[3] + cnt[4];
                if (seenN <= 20) f.sites.add(new LensSite(f.path, rel, nm, i + 1, clip(ln.strip()), role));
                else f.siteCapped.add(nm);
            }
        }
        return f;
    }

    /** {@code extends} 后面那一小段：只在「声明那一行、且不是接口」时用来认父类。 */
    private static final Pattern EXTENDS_DECL = Pattern.compile("\\bextends\\b([^{]*)");

    /* ================= 跨文件批量替换（第七十一批，用户点单「ctrl+f 弹框 + 批量替换」） =================
       两段式是安全设计：scan 只数不写（回「哪些文件、各几处、为什么这几份替换不了」），
       用户在界面上看过清单、点过确认，apply 才落盘。写盘每一份都走 FsBrowser.save 的四道门
       （围栏、工作区前缀、mtime 冲突、原编码原 BOM 原行尾写回 + 不在版本库的先备份）——
       不在这里另起一套写盘：编辑器里存一份要过四道门，批量替换就没有只过一道门的道理。 */

    /** 一次批量替换最多替多少个文件：撞了就如实报「没扫全」，绝不静默继续。 */
    public static final int REPLACE_MAX_FILES = 300;
    /** skipped / failed 明细最多回多少条：再多只报数，明细进日志。 */
    private static final int REPLACE_LIST_MAX = 50;

    /** 一份「找到字但替换不了／不让碰」的明细：回给界面，让用户知道为什么它没算进可替换总数。 */
    private record RepSkip(String path, String why) { }

    /** 扫描阶段的一行结果：哪个文件、多少处、扫描那一刻的 mtime（apply 拿它当 baseMtime，挡住「扫描后被别人改过」）。 */
    private record RepHit(Path p, int count, long mtime) { }

    /**
     * 跨文件批量替换。{@code apply=false} 只扫描计数；{@code apply=true} 对扫描出的同一批文件逐份落盘。
     *
     * <p>口径与 {@link #search} 同一套：同一条目录走查（缓存与内置排除都一样）、同一套读取围栏、
     * 同一个读取上限。替换自己的三条闸：
     * <ol>
     *   <li>{@code excludePaths}：编辑器里开着且有未保存改动的页签——界面端着一份新草稿，盘上那版不能碰；</li>
     *   <li>编码可还原：{@link FsBrowser#detect} 判 writable 才参与替换（GBK 往返、BOM、混合行尾这些
     *       「存回去不保证一致」的口径，编辑器里不让写，批量替换同样不让）；有命中但替换不了的逐份列在 skipped；</li>
     *   <li>TOCTOU：apply 对每份重新读盘、重新数数——扫描到执行之间被改过的（数变 0 或 mtime 对不上）
     *       跳过并如实报，绝不拿扫描时的旧正文去覆盖。</li>
     * </ol>
     */
    public static Map<String, Object> replaceAll(String rawDir, String find, String repl, boolean caseSensitive,
            boolean apply, List<String> excludePaths, List<Path> fencedDirs, FsBrowser browser, Path backupRoot) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        out.put("mode", apply ? "apply" : "scan");
        if (find == null || find.isEmpty()) { out.put("error", "要查找的字不能是空"); return out; }
        if (repl == null) repl = "";
        Path root;
        try { root = Paths.get(rawDir).toAbsolutePath().normalize(); }
        catch (InvalidPathException e) { out.put("error", "目录路径不合法: " + rawDir); return out; }
        out.put("dir", root.toString());
        if (!Files.isDirectory(root)) { out.put("error", "目录不存在或不是目录: " + root); return out; }
        Reads reads = Reads.of(fencedDirs);
        String rootWhy = reads.why(root);
        if (rootWhy != null) { out.put("error", "这个目录不让读（读取围栏）：" + rootWhy); return out; }
        Walked w = walkCached(root, List.of(root), List.of(), List.of());
        Set<String> excl = new java.util.HashSet<>();
        if (excludePaths != null) for (String s : excludePaths) {
            if (s == null || s.isBlank()) continue;
            try { excl.add(Paths.get(s).toAbsolutePath().normalize().toString()); }
            catch (InvalidPathException ignore) { /* 单条写坏只影响它自己，别的照替 */ }
        }

        List<String> notes = new ArrayList<>();
        notes.add(builtInNote());
        walkExcludedNote(notes);
        if (w.cutoff) notes.add("目录走查撞到 " + MAX_SCAN_FILES + " 个文件的上限，这个工作区没扫完");

        int n = w.cands.size();
        Object[] slot = new Object[n];
        AtomicInteger found = new AtomicInteger(), tooBig = new AtomicInteger(), binary = new AtomicInteger(),
            fenced = new AtomicInteger(), unread = new AtomicInteger(), classN = new AtomicInteger(),
            undecodable = new AtomicInteger(), excluded = new AtomicInteger(), listed = new AtomicInteger();
        AtomicBoolean capped = new AtomicBoolean(), timedOut = new AtomicBoolean();
        long deadline = t0 + MAX_MS * 1_000_000L;

        parallelFor(n, i -> {
            Cand c = w.cands.get(i);
            Path p = c.p();
            if (excl.contains(p.toString())) {
                excluded.incrementAndGet();
                if (listed.incrementAndGet() <= REPLACE_LIST_MAX)
                    slot[i] = new RepSkip(p.toString(), "编辑器里开着这一页且有未保存改动，不碰盘上这份");
                return;
            }
            if (found.get() >= REPLACE_MAX_FILES) { capped.set(true); return; }
            if (System.nanoTime() > deadline) { timedOut.set(true); return; }
            if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".class")) {
                classN.incrementAndGet(); return;      // 字节码不能写文本，正文替换不参与（与 fs/save 同一条闸）
            }
            if (UiLimits.overRead(c.size())) { tooBig.incrementAndGet(); return; }
            if (reads.why(p) != null) { fenced.incrementAndGet(); return; }
            byte[] raw;
            try { raw = FsBrowser.readCapped(p); } catch (IOException e) { unread.incrementAndGet(); return; }
            if (FsBrowser.looksBinary(raw)) { binary.incrementAndGet(); return; }
            FsBrowser.Enc enc = FsBrowser.detect(raw);
            String text = decodeBodyStrict(raw, enc);
            if (text == null) { undecodable.incrementAndGet(); return; }
            int cnt = countIn(text, find, caseSensitive);
            if (cnt == 0) return;
            if (!enc.writable()) {
                if (listed.incrementAndGet() <= REPLACE_LIST_MAX)
                    slot[i] = new RepSkip(p.toString(), "有 " + cnt + " 处，但替换不了：" + enc.why());
                return;
            }
            long mtime;
            try { mtime = Files.getLastModifiedTime(p).toMillis(); }
            catch (IOException e) { unread.incrementAndGet(); return; }
            slot[i] = new RepHit(p, cnt, mtime);
            found.incrementAndGet();
        });

        List<RepHit> hits = new ArrayList<>();
        long totalHits = 0;
        for (Object o : slot) if (o instanceof RepHit h) { hits.add(h); totalHits += h.count(); }
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Object o : slot) if (o instanceof RepSkip s) skipped.add(Map.of("path", s.path(), "why", s.why()));

        if (!apply) {
            List<Map<String, Object>> files = new ArrayList<>();
            for (RepHit h : hits)
                files.add(Map.of("path", h.p().toString(), "rel", relOf(root, h.p()), "count", h.count()));
            out.put("files", files);
        } else {
            List<Map<String, Object>> changed = new ArrayList<>(), failed = new ArrayList<>();
            for (RepHit h : hits) {
                Path p = h.p();
                Map<String, Object> f = applyOne(root, p, h.mtime(), find, repl, caseSensitive, fencedDirs, browser, backupRoot);
                if (Boolean.TRUE.equals(f.get("ok"))) {
                    changed.add(Map.of("path", p.toString(), "rel", relOf(root, p),
                        "count", f.get("count"), "note", String.valueOf(f.get("note"))));
                    FsBrowser.afterDiskWrite(p, false);
                } else if (Boolean.TRUE.equals(f.get("skip"))) {
                    skipped.add(Map.of("path", p.toString(), "why", String.valueOf(f.get("error"))));
                } else {
                    failed.add(Map.of("path", p.toString(), "error", String.valueOf(f.get("error"))));
                }
            }
            out.put("changed", changed);
            out.put("changedN", changed.size());
            out.put("failed", failed);
            out.put("failedN", failed.size());
        }
        out.put("totalFiles", hits.size());
        out.put("totalHits", totalHits);
        out.put("scanned", n);
        out.put("skipped", skipped);
        out.put("skippedN", skipped.size());
        out.put("counts", Map.of(
            "excluded", excluded.get(), "tooBig", tooBig.get(), "binary", binary.get(),
            "fenced", fenced.get(), "unread", unread.get(), "class", classN.get(),
            "undecodable", undecodable.get(), "listed", listed.get()));
        out.put("truncated", capped.get() || timedOut.get() || w.cutoff);
        if (capped.get()) notes.add("可替换文件已达 " + REPLACE_MAX_FILES + " 个的上限，这份清单不完整（先缩小查找字，或按子目录分几批来）");
        if (timedOut.get()) notes.add("超过 " + (MAX_MS / 1000) + " 秒没扫完，这份结果不完整");
        if (excluded.get() > 0) notes.add(excluded.get() + " 个文件在编辑器里开着且有未保存改动，按约定不碰（界面传来的清单）");
        if (tooBig.get() > 0) notes.add(tooBig.get() + " 个文件超过界面读取上限 " + FsBrowser.readMaxLabel()
            + "，没读正文——里面有没有这个字没验证，也不会被替换");
        if (binary.get() > 0) notes.add(binary.get() + " 个文件开头有 0x00，判成二进制没读");
        if (classN.get() > 0) notes.add(classN.get() + " 个 .class 不参与（字节码不能写文本；要改请改 .java 源码）");
        if (fenced.get() > 0) notes.add(fenced.get() + " 个文件落在读取围栏里（平台配置或密钥类），不读不替");
        if (unread.get() > 0) notes.add(unread.get() + " 个文件这一趟打不开（权限不够或刚好被移走）");
        if (undecodable.get() > 0) notes.add(undecodable.get() + " 个文件按 UTF-8/GBK/Latin-1 都解不出能还原的正文，当作二进制跳过");
        out.put("notes", notes);
        out.put("ms", (System.nanoTime() - t0) / 1_000_000L);
        return out;
    }

    /** apply 的一份：重新读盘、重新数数（挡扫描→执行之间被改动），替换后交给 {@link FsBrowser#save} 落盘。
     *  返回 {@code ok=true} 带 count/note；{@code skip=true} 是「数变 0」这类按跳过算的；其余 error 都算失败。 */
    private static Map<String, Object> applyOne(Path root, Path p, long scannedMtime, String find, String repl,
            boolean caseSensitive, List<Path> fencedDirs, FsBrowser browser, Path backupRoot) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(p)) { out.put("error", "扫描后这份文件被移走或删掉了，没写"); return out; }
            if (UiLimits.overRead(Files.size(p))) { out.put("error", "扫描后这份超过了界面读取上限，没写"); return out; }
            byte[] raw = FsBrowser.readCapped(p);
            if (FsBrowser.looksBinary(raw)) { out.put("error", "扫描后这份判成了二进制，没写"); return out; }
            String text = decodeBodyStrict(raw, FsBrowser.detect(raw));
            if (text == null) { out.put("error", "扫描后这份解不出能还原的正文，没写"); return out; }
            int cnt = countIn(text, find, caseSensitive);
            if (cnt == 0) {
                out.put("skip", true);
                out.put("error", "扫描到执行之间文件又被动过：这一份现在没有这个字了，没写");
                return out;
            }
            Map<String, Object> r = browser.save(p.toString(), replaceIn(text, find, repl, caseSensitive),
                scannedMtime, false, root.toString(), fencedDirs, backupRoot);
            if (r.containsKey("error")) { out.put("error", r.get("error")); return out; }
            out.put("ok", true);
            out.put("count", cnt);
            out.put("note", r.get("note"));
            return out;
        } catch (IOException e) {
            out.put("error", "读这份文件没成功：" + e.getMessage());
            return out;
        }
    }

    /** 严格按 detect 出的那个字符集解正文：BOM 先摘掉再解（写回时 encode 会按原样补回去）。
     *  detect 的「Latin-1」是给界面看的口径名，真名是 ISO-8859-1；这一步解不动回 null（调用方按跳过计）。 */
    private static String decodeBodyStrict(byte[] raw, FsBrowser.Enc enc) {
        byte[] body = enc.bom() && raw.length >= 3 ? java.util.Arrays.copyOfRange(raw, 3, raw.length) : raw;
        try {
            java.nio.charset.Charset cs = "Latin-1".equals(enc.charset())
                ? java.nio.charset.StandardCharsets.ISO_8859_1
                : java.nio.charset.Charset.forName(enc.charset());
            java.nio.charset.CharsetDecoder d = cs.newDecoder();
            d.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT);
            d.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            return d.decode(java.nio.ByteBuffer.wrap(body)).toString();
        } catch (Exception e) { return null; }
    }

    /** 数一个字面串出现多少处；{@code cs=false} 走 regionMatches 忽略大小写（与界面那档的口径一致）。 */
    private static int countIn(String text, String find, boolean cs) {
        int n = 0;
        for (int i = indexOfIn(text, find, 0, cs); i >= 0; i = indexOfIn(text, find, i + find.length(), cs)) n++;
        return n;
    }

    /** 把所有命中换成 repl（字面替换，不碰正则）；替换串原样插入，不解析任何转义。 */
    private static String replaceIn(String text, String find, String repl, boolean cs) {
        StringBuilder sb = new StringBuilder(text.length() + 16);
        int i = 0, at;
        while ((at = indexOfIn(text, find, i, cs)) >= 0) {
            sb.append(text, i, at).append(repl);
            i = at + find.length();
        }
        return sb.append(text, i, text.length()).toString();
    }

    private static int indexOfIn(String text, String find, int from, boolean cs) {
        if (cs) return text.indexOf(find, Math.max(0, from));
        final int lim = text.length() - find.length();
        for (int i = Math.max(0, from); i <= lim; i++)
            if (text.regionMatches(true, i, find, 0, find.length())) return i;
        return -1;
    }
}
