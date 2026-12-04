package com.agenthub.artifact;

import com.agenthub.cfg.UiLimits;

import java.util.ArrayList;
import java.util.List;

/**
 * 把一份 unified diff 拆成「按文件、按块」的结构，给界面做左右对比用。
 *
 * <p>只按 patch 本身重建，不去读工作目录：patch 记的是「这条任务当时改了什么」，
 * 而工作目录之后可能又被你自己动过——读实时目录会把两件事混成一件，
 * 界面也就说不清"这条任务到底改了哪几行"。
 */
public final class PatchView {

    /**
     * 对比表里的一行：kind＝add（只有改后有）/ del（只有改前有）/ ctx（两边都有）。
     * 两个行号是 Integer 而不是 int：null＝这一侧压根没有这一行（新增行的老侧、删除行的新侧都是 null）。
     * 这里不会出现 0——块头老侧起始写成 0（{@code -0,0}，新建文件那种）时这一侧就不发号，
     * 所以「行号 0」不是合法值，界面对不上号要先怀疑把 null 读成了 0。
     */
    public record Line(String kind, Integer oldNo, Integer newNo, String text) {}
    /**
     * 一个 {@code @@} 块：lines 是块内按 patch 顺序排好的行，oldStart/newStart 是两侧各自的起始行号。
     * oldStart＝0 表示这个块在改前那一侧没有行——纯插入块 git 会把起点记在插入点的前一行，
     * {@link File#emptyBefore()} 与 {@link #compare} 都靠这个 0 决定要不要去 git 取改前正文，别改成默认 1。
     */
    public record Hunk(int oldStart, int newStart, List<Line> lines) {}
    /** preBlob：patch 的 index 行里记着的改前那份 git 对象，基线 commit 找不回来时的兜底。 */
    public record File(String path, String oldPath, String kind, int adds, int dels,
                       List<Hunk> hunks, String preBlob) {

        /**
         * 改前是不是空文件。新建文件有两种写法：仓库内 {@code new file mode}，以及未跟踪文件走的
         * {@code git diff --no-index /dev/null <路径>}——后者不带 new file mode，标志是每个 hunk 的
         * 老侧都从第 0 行开始（{@code @@ -0,0 +1,5 @@}）。全文对比要靠这个判断决定要不要去 git 取改前正文。
         */
        public boolean emptyBefore() {
            if ("deleted".equals(kind) || "renamed".equals(kind)) return false;
            if ("added".equals(kind)) return true;
            return !hunks.isEmpty() && hunks.stream().allMatch(h -> h.oldStart() == 0);
        }
    }

    private PatchView() {}

    /** kind：added＝新建，deleted＝删除，renamed＝改名（正文可能同时带内容改动），modified＝普通改动。 */
    public static List<File> parse(List<String> patchLines) {
        List<File> out = new ArrayList<>();
        String path = null, oldPath = null, preBlob = null;
        boolean newFile = false, deleted = false, renamed = false;
        List<Line> lines = new ArrayList<>();
        List<Hunk> hunks = new ArrayList<>();
        int oldNo = 0, newNo = 0, adds = 0, dels = 0;
        int oldStart = 0, newStart = 0, oldRem = 0, newRem = 0;

        for (String raw : patchLines) {
            if (raw.startsWith("diff --git ")) {
                // 上一份文件收尾
                if (path != null) {
                    flushHunk(hunks, oldStart, newStart, lines);
                    out.add(file(path, oldPath, newFile, deleted, renamed, adds, dels, hunks, preBlob));
                }
                // 路径以 b/ 那一份为准（含空格的文件名 git 会加引号，这里按最常见的不加引号形态取）。
                // 两半都要把 git 的 a/ b/ 前缀摘掉才剩下真路径：只摘 b/ 那半、留着 a/ 那半，
                // oldPath 就成了「a/ + 真路径」这种半截东西，实测两次踩：
                // ① git show <基线>:a/notes/hello.txt 取不到改前正文（假路径，只能退回 patch 记的 blob），
                // ② 文件行标题被显示成「a/notes/hello.txt → notes/hello.txt」这种看着像改名的箭头。
                String spec = raw.substring("diff --git ".length()).trim();
                int sp = spec.indexOf(" b/");
                oldPath = sp > 0 ? dropPre(unquote(spec.substring(0, sp)), "a/") : null;
                path = sp > 0 ? unquote(spec.substring(sp + 3)) : unquote(spec);
                newFile = false; deleted = false; renamed = false;
                adds = 0; dels = 0; hunks = new ArrayList<>(); lines = new ArrayList<>();
                oldRem = 0; newRem = 0;
                preBlob = null;
                continue;
            }
            if (path == null) continue;                       // 头部说明（index 行等）先跳过
            if (raw.startsWith("new file mode")) newFile = true;
            else if (raw.startsWith("deleted file mode")) deleted = true;
            else if (raw.startsWith("rename from ")) { renamed = true; oldPath = raw.substring("rename from ".length()).trim(); }
            else if (raw.startsWith("rename to ")) { renamed = true; path = raw.substring("rename to ".length()).trim(); }
            else if (raw.startsWith("@@")) {
                flushHunk(hunks, oldStart, newStart, lines);
                lines = new ArrayList<>();
                int close = raw.indexOf("@@", 2);
                String range = close > 0 ? raw.substring(2, close).trim() : "";
                int[] r = parseRange(range);
                oldStart = r[0]; newStart = r[1];
                oldNo = oldStart == 0 ? 0 : oldStart;
                newNo = newStart == 0 ? 0 : newStart;
                oldRem = r[2]; newRem = r[3];
                continue;
            } else if (raw.startsWith("index ")) {
                preBlob = preImage(raw);            // "index 771cfa9..dd0b6a9 100644" → 771cfa9
                continue;
            } else if (raw.startsWith("--- ") || raw.startsWith("+++ ")
                || raw.startsWith("similarity ") || raw.startsWith("Binary files")) {
                continue;
            } else if (raw.startsWith("GIT binary patch") || raw.startsWith("commit ")
                || raw.startsWith("Author:") || raw.startsWith("Date:")) {
                continue;
            }
            // 空上下文行 git 会省掉前导空格，直接是空串——先接住它，否则下面 charAt(0) 越界。
            // 但这个块按 @@ 声明的行数已经走完时，这个空行是拼接多仓库 patch 留在两段之间的分隔空行，
            // 不是文件里的一行：收进来会让右栏凭空多一行、把「改后共几行」念多，
            // 还把「磁盘当前内容与改后是否一致」核成不一致（容器目录那份 patch 每个仓库段都吃过一次）。
            if (raw.isEmpty()) {
                if (oldRem <= 0 && newRem <= 0) continue;
                Integer e0 = oldNo > 0 ? oldNo++ : null, n0 = newNo > 0 ? newNo++ : null;
                oldRem--; newRem--;
                lines.add(new Line("ctx", e0, n0, ""));
                continue;
            }
            char c = raw.charAt(0);
            String text = raw.substring(1);
            // 新增行：先给当前新行号再自增——这是全函数唯一的例外会写错号（实测 t-eb2bdc7e：
            // 改前第 2 行 vs 改后第 3 行，两栏对不上，用户看不出这到底是替换还是插入）。
            if (c == '+') { adds++; newRem--; lines.add(new Line("add", null, newNo > 0 ? newNo++ : null, text)); }
            else if (c == '-') { dels++; oldRem--; lines.add(new Line("del", oldNo > 0 ? oldNo++ : null, null, text)); }
            else if (c == ' ') {
                Integer o = oldNo > 0 ? oldNo++ : null, n = newNo > 0 ? newNo++ : null;
                oldRem--; newRem--;
                lines.add(new Line("ctx", o, n, text));
            }
            // 其它前缀（"\ No newline at end of file" 之类）不进对比表
        }
        if (path != null) {
            flushHunk(hunks, oldStart, newStart, lines);
            out.add(file(path, oldPath, newFile, deleted, renamed, adds, dels, hunks, preBlob));
        }
        return out;
    }

    /**
     * 收一份文件的头，把 git 那几种标记压成界面认的唯一一个 kind。
     * 判定顺序写死为 deleted > added > renamed > modified：同一段里同时出现多种标记时结果就按这个顺序取，
     * 界面读到的是四种之一，不存在「既是删除又是改名」那种叠加状态。
     * adds/dels 是这一整份文件跨所有块的累计（不是某个块的），hunks 直接交引用、不再复制一份，
     * 由调用方 parse 保证收尾之后不再往这个列表里追加。
     */
    private static File file(String path, String oldPath, boolean newFile, boolean deleted,
                             boolean renamed, int adds, int dels, List<Hunk> hunks, String preBlob) {
        String kind = deleted ? "deleted" : newFile ? "added" : renamed ? "renamed" : "modified";
        return new File(path, oldPath, kind, adds, dels, hunks, preBlob);
    }

    /** {@code index 771cfa9..dd0b6a9 100644} → 改前那半截对象名；形态不对就返回 null（不猜）。 */
    private static String preImage(String raw) {
        String body = raw.substring("index ".length()).trim();
        int dots = body.indexOf("..");
        if (dots <= 0) return null;
        String head = body.substring(0, dots);
        return head.matches("[0-9a-fA-F]{7,40}") ? head : null;
    }

    /** IDE／工具自己写的目录名（按路径段整段匹配，不猜前缀）。 */
    private static final List<String> TOOL_DIRS = List.of(
        ".idea", ".vscode", ".settings", ".gradle", ".reasonix", ".terraform", ".smarttomcat", ".zcode",
        "node_modules", "__pycache__", ".pytest_cache", "target");
    /** 一眼能认出来的工具产物后缀（编译输出、工程文件、日志）。 */
    private static final List<String> TOOL_EXTS = List.of(
        ".iml", ".class", ".pyc", ".log", ".user", ".suo", ".tlog", ".ds_store", "thumbs.db");

    /**
     * 这一份文件是不是「IDE／工具目录里的东西」——用来决定它在改动清单里默认收不收起。
     *
     * <p>为什么还需要它：采集那一头已经改成按<b>本轮时间窗</b>筛了（见 {@link Git.Window}），
     * 没动过的旧文件不再进交付物。但只要这一轮真的碰了 IDE 目录，那份改动还是会出现——
     * 比如 qoder-cli 正在跑的时候 IntelliJ 自己把 {@code .idea/workspace.xml} 存了一遍盘。
     * 这种"确实是本轮写的、但不是用户要的改动"就归这里折叠。名单缺一个名字就多摊一行，
     * 所以 {@code .smarttomcat}（Smart Tomcat 插件的配置目录）、{@code .zcode}（另一个 AI 工具的
     * plan 目录）都补进来了——都是这台机器的工作副本里实测存在、mtime 又会跟着用户开 IDE 走的。
     *
     * <p>它和 {@code Git.SKIP_DIRS}／{@link Git} 里那道目录闸<b>故意不合并成一张表</b>：
     * 那一张管的是"要不要走进这个目录遍历"（规模护栏），这一张管的是"要不要默认收起"（显示）。
     * 把显示名单当采集黑名单用，就会把真改动悄悄丢掉——那是更坏的错误。
     *
     * <p>这还是<b>只影响显示</b>：进了 patch 的文件，预检与确认写入照旧一个不少，界面上永远留着展开入口。
     * 宁可少折叠（{@code WEB-INF/classes} 这种看着像编译输出、其实是源码的目录就不折），也不悄悄藏东西。
     */
    public static boolean generated(String path) {
        if (path == null || path.isBlank()) return false;
        String p = path.replace('\\', '/').toLowerCase();
        for (String seg : p.split("/")) {
            if (TOOL_DIRS.contains(seg)) return true;
        }
        String name = p.substring(p.lastIndexOf('/') + 1);
        for (String ext : TOOL_EXTS) {
            if (name.equals(ext) || (ext.length() > 1 && name.endsWith(ext))) return true;
        }
        return false;
    }

    /** 摘掉 git diff 头行的 {@code a/} 前缀。真路径自己就以 "a/" 开头时（仓库根有个 a 目录），
     *  摘掉的这一层正是 git 加的那一层，两边规则一致，不会误伤。 */
    private static String dropPre(String p, String pre) {
        return p != null && p.startsWith(pre) ? p.substring(pre.length()) : p;
    }

    // ---------- 全文并排 ----------

    /** 并排的一栏里的一格：行号 + 正文 + 行内改动区间（hiFrom&lt;0 ＝整行不亮或整行亮，由 kind 决定）。 */
    public record Side(Integer no, String text, int hiFrom, int hiTo) {}
    /** 并排的一行：ctx＝两边一样，chg＝两边都有但内容变了，add＝只有改后有，del＝只有改前有。 */
    public record Row(String kind, Side old, Side nw) {}
    /** 整份文件的重建结果：并排行、改后正文、patch 上下文与改前正文对不上的行数。 */
    public record Full(List<Row> rows, List<String> after, int mismatch) {}

    // 全文对比的行数上限收在 config/agenthub.yaml 的 ui.full-diff-max-lines（0＝不限），
    // 这里不再自带一份数字——以前写死 4000 行，一份攒了很多年的包体光打开就撞墙。

    /**
     * 把这条任务的改动块打到「改前正文」上，重建出整份文件的左右两栏——全程在内存里算，
     * 不读工作目录：磁盘后来可能又被你自己动过，那属于另一件事（接口另给 diskDiffers 提示）。
     *
     * <p>改动块之外的那些行两边逐行相同（改后本来就是从改前推出来的），所以不需要再跑一次 diff；
     * 块内把连续的删除行和新增行按位置配对成 chg，配不上的剩下部分单独占一边。
     * 调用方需先确认 {@link File#emptyBefore()} 之外的文件真拿到了改前正文。
     */
    public static Full compare(List<String> beforeIn, File f) {
        List<String> before = beforeIn == null ? List.of() : beforeIn;
        if (UiLimits.overDiff(before.size()) || UiLimits.overDiff(before.size() + f.adds() - f.dels())) {
            return new Full(List.of(), List.of(), 0);
        }
        List<Row> rows = new ArrayList<>();
        List<String> after = new ArrayList<>();
        int[] mis = new int[1];
        int bi = 0;                                  // 改前正文里下一个还没消费的整行
        List<Line> dels = new ArrayList<>(), adds = new ArrayList<>();
        for (Hunk h : f.hunks()) {
            int oldLen = 0;
            for (Line l : h.lines()) if (!"add".equals(l.kind())) oldLen++;
            // 这个块之前那段两边逐行相同。老侧一行都没有的纯插入块，git 把起点记在插入点的前一行上
            int keep = h.oldStart() == 0 ? 0 : (oldLen == 0 ? h.oldStart() : h.oldStart() - 1);
            while (bi < keep && bi < before.size()) {
                rows.add(copyRow(bi + 1, after.size() + 1, before.get(bi)));
                after.add(before.get(bi));
                bi++;
            }
            for (Line l : h.lines()) {
                if ("add".equals(l.kind())) { adds.add(l); continue; }
                if ("del".equals(l.kind())) { dels.add(l); continue; }
                flushRun(rows, dels, adds, before, after, mis);
                rows.add(new Row("ctx", new Side(l.oldNo(), oldText(before, l, mis), -1, -1),
                    new Side(l.newNo(), l.text(), -1, -1)));
                after.add(l.text());
            }
            flushRun(rows, dels, adds, before, after, mis);
            bi = Math.max(bi, keep + oldLen);
        }
        while (bi < before.size()) {
            rows.add(copyRow(bi + 1, after.size() + 1, before.get(bi)));
            after.add(before.get(bi));
            bi++;
        }
        return new Full(rows, after, mis[0]);
    }

    /** 改动块之外那些行的「两边一模一样」：正文同一个字符串交给两栏，高亮区间填 -1（整行不亮）。
     *  行号由调用方按两侧各自的进度给——老侧顺着改前数、新侧顺着已重建的改后数，两者从第一个块之后就会岔开。 */
    private static Row copyRow(int oldNo, int newNo, String text) {
        return new Row("ctx", new Side(oldNo, text, -1, -1), new Side(newNo, text, -1, -1));
    }

    /** 改前正文里这一行的原文；与 patch 对不上就记一次不匹配（基线后来动过），正文仍按 patch 那一份显示。 */
    private static String oldText(List<String> before, Line l, int[] mis) {
        Integer no = l.oldNo();
        if (no != null && no > 0 && no <= before.size() && !before.get(no - 1).equals(l.text())) mis[0]++;
        return l.text();
    }

    /** 一组连续的删除/新增行 → 左右对照行：配得上号的算替换（带行内高亮），多出来的那几行单独占一边。 */
    private static void flushRun(List<Row> rows, List<Line> dels, List<Line> adds,
                                 List<String> before, List<String> after, int[] mis) {
        if (dels.isEmpty() && adds.isEmpty()) return;
        int n = Math.min(dels.size(), adds.size());
        for (int i = 0; i < n; i++) {
            String o = oldText(before, dels.get(i), mis), w = adds.get(i).text();
            int[] sp = commonSpan(o, w);
            rows.add(new Row("chg",
                new Side(dels.get(i).oldNo(), o, sp[0], sp[1]),
                new Side(adds.get(i).newNo(), w, sp[0], sp[2])));
            after.add(w);
        }
        for (int i = n; i < dels.size(); i++) {
            rows.add(new Row("del", new Side(dels.get(i).oldNo(), oldText(before, dels.get(i), mis), -1, -1), null));
        }
        for (int i = n; i < adds.size(); i++) {
            rows.add(new Row("add", null, new Side(adds.get(i).newNo(), adds.get(i).text(), -1, -1)));
            after.add(adds.get(i).text());
        }
        dels.clear(); adds.clear();
    }

    /** 行内到底哪一段变了：掐掉两边公共的前缀和后缀，中间剩下的就是。返回 {起点, 改前终点, 改后终点}。 */
    private static int[] commonSpan(String a, String b) {
        int m = Math.min(a.length(), b.length()), i = 0;
        while (i < m && a.charAt(i) == b.charAt(i)) i++;
        int j = 0;
        while (j < m - i && a.charAt(a.length() - 1 - j) == b.charAt(b.length() - 1 - j)) j++;
        return new int[] { i, Math.max(i, a.length() - j), Math.max(i, b.length() - j) };
    }

    /** 把攒下来的行封成一个块；一行都没有就不封——界面上不该出现「有个块头却什么都没有」的改动块，
     *  {@link #compare} 重建改后正文时也要按块走，空块只是白占一个位置。
     *  封进去的内容用 List.copyOf 定死：调用方随后换掉或清空那个临时列表，都改不到已经封好的块。 */
    private static void flushHunk(List<Hunk> hunks, int oldStart, int newStart, List<Line> lines) {
        if (!lines.isEmpty()) hunks.add(new Hunk(oldStart, newStart, List.copyOf(lines)));
    }

    /** {@code @@ -3,7 +3,9 @@} → {老侧起始, 新侧起始, 老侧行数, 新侧行数}；起始缺省按 1，删除段的 "+0,0" 记 0，
     *  行数省略不写（{@code -1 +2}）就是 1 行。行数为 0 表示这一侧压根没有行，不是「不知道」。 */
    private static int[] parseRange(String range) {
        int oldStart = 1, newStart = 1, oldCount = 1, newCount = 1;
        String[] parts = range.split("\\s+");
        for (String p : parts) {
            if (!p.startsWith("-") && !p.startsWith("+")) continue;
            String body = p.substring(1);
            int comma = body.indexOf(',');
            int n, c;
            try {
                n = Integer.parseInt(comma < 0 ? body : body.substring(0, comma));
                c = comma < 0 ? 1 : Integer.parseInt(body.substring(comma + 1));
            } catch (NumberFormatException e) { n = 1; c = 1; }
            if (p.startsWith("-")) { oldStart = n; oldCount = c; } else { newStart = n; newCount = c; }
        }
        return new int[] { oldStart, newStart, oldCount, newCount };
    }

    /** 剥掉 git 给带空格/特殊字符路径加的那对双引号（trim 后长度 >1 且首尾都是引号才剥），除此之外原样返回。
     *  不做转义还原：取 diff 时 git 带着 {@code -c core.quotepath=false}（见 Git.git），
     *  中文路径本来就是原文进 patch，这里再解一遍八进制转义反而会把好路径解坏。 */
    private static String unquote(String s) {
        String t = s.trim();
        if (t.length() > 1 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length() - 1);
        return t;
    }
}
