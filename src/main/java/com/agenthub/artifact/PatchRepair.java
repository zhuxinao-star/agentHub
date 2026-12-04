package com.agenthub.artifact;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * 把「修好解码之前存下来的」patch 头部路径行回位到工作区里的真名。
 *
 * <p>为什么要它：Windows 原生 CLI（svn）往管道里写的是 ANSI 字节，老版本按 UTF-8 硬解，坏字节在
 * 那一刻就变成了不可逆的 U+FFFD，而这份坏结果被原样存进了 {@code patches/*.diff}。于是历史轮次
 * 的改动清单显示成乱码，「打开全文对比」更直接失败——它要拿这个路径去仓库里取改前正文。
 *
 * <p>坏法有两类，这一类类都要认：
 * ① <b>硬解失败</b>（{@code U+FFFD}）：字节不是合法的 GBK，字符已经丢了，只能靠工作目录里的真名对回来；
 * ② <b>硬解「成功」</b>：字节被合法地解成了另一批中文（{@code 存储过程和表} → {@code 瀛樺偍杩囩▼鍜岃〃}），
 *    字面看着是正常中文，靠「有没有坏字符」认不出来，只能靠 {@link #unMojibake} 那条反解。
 *
 * <p>能修的只有<b>路径</b>，不能修的也只有一样：<b>正文里那几行坏掉的中文</b>。
 * 正文想修只能重取一次 diff，而重取拿到的是今天的另一份基线（实测：存的那轮 BASE 是 r163923，
 * 现在工作副本已经是 r165458；同一个文件当时是 {@code new file}，现在已经是 {@code M}），
 * 拿今天的内容覆盖当时的记录等于篡改历史，所以这个类<b>一个字都不动正文</b>。
 *
 * <p>回位的依据要硬：坏路径里没坏的文件名（ASCII 那截）回任务的工作目录里找，
 * ① 整棵树里只能命中一个文件；② 路径按段对齐后，没坏的每一段目录名必须逐字相同，坏掉的段才算通配。
 * 两条有一条不满足就放弃、原样留着，并在结果里写清为什么放弃——宁可不修，也不猜一个路径出来。
 */
public final class PatchRepair {

    private static final Logger log = Logger.getLogger(PatchRepair.class.getName());
    /** 老版本硬按 UTF-8 解码留下的坑位。 */
    static final char BAD = '\uFFFD';
    /** 原件备份目录（在 patchDir 里面，跟着平台自己的目录围栏走）。 */
    public static final String BACKUP = "pre-repair";

    private final Path patchDir;
    private final Function<String, String> workdirOf;                 // 任务号 → 当时的工作目录
    private final Map<String, Map<String, List<Path>>> index = new HashMap<>();   // 目录 → 文件名倒排

    /** @param workdirOf 任务号取工作目录；取不到（任务已删、目录不在）就放弃那一份，不猜。 */
    public PatchRepair(Path patchDir, Function<String, String> workdirOf) {
        this.patchDir = patchDir;
        this.workdirOf = workdirOf;
    }

    /** 一次扫描的结果，够写日志与体检报告用。{@code repaired} 只数真的换掉的路径。 */
    public record Result(int scanned, int touched, int repaired, List<String> skipped) {}

    /** 扫 {@code patchDir} 下所有 {@code *.diff}。任何一份出错都不影响其它份。 */
    public Result run() {
        List<Path> files;
        try (var s = Files.list(patchDir)) {
            files = s.filter(p -> p.getFileName().toString().endsWith(".diff")).sorted().toList();
        } catch (IOException none) {
            return new Result(0, 0, 0, List.of("读不到 patch 目录：" + none.getMessage()));
        }
        int touched = 0, repaired = 0;
        List<String> skipped = new ArrayList<>();
        for (Path p : files) {
            try {
                int n = repairOne(p, skipped);
                if (n > 0) { touched++; repaired += n; }
            } catch (Exception e) {
                skipped.add(p.getFileName() + "：读改写失败 " + e.getMessage());
            }
        }
        return new Result(files.size(), touched, repaired, skipped);
    }

    /**
     * 一份历史 patch 走一遍：先按 {@code diff --git} 切成「一个文件一段」，坏路径只在段内的头部行里找，
     * 头部行以外一个字都不重写——正文里那几行坏掉的中文只能重取 diff 才修得好，而重取拿到的是今天的另一份
     * 基线（见类注释），拿它覆盖当时的记录等于篡改历史。
     * 写回之前先把原件备到 pre-repair/，且只在备份不存在时拷：跑第二遍不会把第一次的原件盖掉。
     * 任务号是从文件名反推的（{@code <taskId>.diff}），它的工作目录取不到就整份放弃并记一行 skipped。
     *
     * @return 这一份里回位了几条路径（0＝没有坏头部行，或全部放弃）
     */
    private int repairOne(Path file, List<String> skipped) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        // 两种坏法都只在「头部行里带非 ASCII 字符」时才可能出现：U+FFFD 那一种与非 ASCII 是一回事，
        // 「被按 GBK 读成另一批中文」那一种也必然带非 ASCII。纯 ASCII 的头部行一律不用看。
        if (lines.stream().noneMatch(l -> isHeader(l) && !isAscii(l))) return 0;
        String taskId = file.getFileName().toString().replaceFirst("\\.diff$", "");
        String workdir = workdirOf.apply(taskId);
        if (workdir == null || workdir.isBlank() || !Files.isDirectory(Path.of(workdir))) {
            skipped.add(taskId + "：工作目录取不到（" + workdir + "），这份 patch 原样留着");
            return 0;
        }
        // 按「diff --git」切段：一段＝一个文件，坏路径只出现在这一段的头部行里
        Map<String, String> fix = new LinkedHashMap<>();
        List<String> section = new ArrayList<>();
        for (String raw : lines) {
            if (raw.startsWith("diff --git ")) {
                collect(section, fix, workdir, skipped, taskId);
                section = new ArrayList<>();
            }
            section.add(raw);
        }
        collect(section, fix, workdir, skipped, taskId);
        Map<String, String> usable = new LinkedHashMap<>();
        fix.forEach((k, v) -> { if (!k.equals(v)) usable.put(k, v); });
        if (usable.isEmpty()) return 0;

        List<String> out = new ArrayList<>(lines.size());
        for (String raw : lines) out.add(isHeader(raw) ? rewrite(raw, fix) : raw);
        Path bak = patchDir.resolve(BACKUP).resolve(file.getFileName());
        Files.createDirectories(bak.getParent());
        if (!Files.exists(bak)) Files.copy(file, bak, StandardCopyOption.COPY_ATTRIBUTES);
        Files.write(file, out, StandardCharsets.UTF_8);
        usable.forEach((k, v) -> log.info("历史 patch 路径回位 " + taskId + "：" + show(k) + " → " + v));
        log.info("原件备份在 " + bak);
        return usable.size();
    }

    /** 一段（一个文件）里所有坏掉的头部路径 → 真路径；命不中记成「改不了」，别每条头部行重复报一遍。 */
    private void collect(List<String> section, Map<String, String> fix, String workdir,
                         List<String> skipped, String taskId) {
        for (String raw : section) {
            if (!isHeader(raw)) continue;
            for (String token : pathTokens(raw)) {
                String bad = unquote(stripPre(token));
                if (fix.containsKey(bad)) continue;
                String t = locateAny(bad, workdir, skipped, taskId);
                fix.put(bad, t == null ? bad : t);
            }
        }
    }

    /**
     * 一段坏路径该按哪一档去找：{@link #hasBad} 认得出的（U+FFFD）走 {@link #locate}，
     * 认不出的（UTF-8 被按 GBK 读成了另一批合法中文）走 {@link #locateMojibake}。
     *
     * <p>只有 U+FFFD 那一档会记「改不了」：另一种坏法对每一段正常路径都会试一遍反解，
     * 试不中就是「这不是坏路径」，不是「坏路径改不回来」——两者在报告里不能混成一条。
     */
    private String locateAny(String badPath, String workdir, List<String> skipped, String taskId) {
        String t = hasBad(badPath) ? locate(badPath, workdir) : null;
        if (t == null) t = locateMojibake(badPath, workdir);
        if (t == null && hasBad(badPath)) {
            skipped.add(taskId + "：" + show(badPath) + " 在工作目录里没找到唯一对得上的文件，原样留着");
        } else if (t == null && looksMojibake(badPath)) {
            skipped.add(taskId + "：" + show(badPath)
                + " 像是被按另一种编码读了一遍的中文，反解回来在工作目录里找不到对应文件，原样留着");
        }
        return t;
    }

    /**
     * 这一段路径「像」是被按另一种编码读了一遍的中文：反解得出来、且反解结果是一串像样的中文。
     *
     * <p>用它在报告里把「认不出的那种坏」单独说出来，别让它跟正常的中文路径混成一条——
     * 正常路径反解不出东西（GBK 字节不是合法 UTF-8），只有被误读过的才会反解出一串中文。
     */
    private static boolean looksMojibake(String s) {
        String t = unMojibake(s);
        if (t == null) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    /** 真名定位：文件名（没坏的那截）倒排 + 未坏目录段逐段核对。返回相对根的路径，用 / 分隔；命不中或歧义返回 null。 */
    private String locate(String badPath, String workdir) {
        String[] want = badPath.split("/");
        String name = want[want.length - 1];
        if (hasBad(name)) return null;                    // 连文件名都坏了就没有可对齐的锚点
        for (String root : roots(workdir)) {
            List<String> hits = new ArrayList<>();
            for (Path abs : byName(root).getOrDefault(name, List.of())) {
                String rel = relativize(root, abs);
                String[] got = rel.split("/");
                if (got.length != want.length) continue;
                boolean ok = true;
                for (int i = 0; i < got.length; i++) {
                    if (hasBad(want[i])) continue;        // 坏掉的段＝通配
                    if (!want[i].equals(got[i])) { ok = false; break; }
                }
                if (ok) hits.add(rel);
            }
            if (hits.size() == 1) return hits.get(0);
            if (hits.size() > 1) return null;             // 歧义：宁可回去问人，不替用户挑一个
        }
        return null;
    }

    /** 先在工作目录里找；找不到再到它的上一层找一次（工作目录是仓库子目录时，patch 记的是仓库根相对路径）。 */
    private static List<String> roots(String workdir) {
        List<String> out = new ArrayList<>();
        out.add(workdir);
        Path parent = Path.of(workdir).toAbsolutePath().getParent();
        if (parent != null && Files.isDirectory(parent)) out.add(parent.toString());
        return out;
    }

    /**
     * 「UTF-8 被按 GBK 读了一遍」那一档坏法的定位。
     *
     * <p>与 {@link #locate} 走的是同一条安全线，但判据更严：反解出来的整条路径必须<b>原样存在</b>
     * 于工作目录（或它的上一层）里。存在就是它，不存在就放弃——反解是确定的一一映射，
     * 能对上真实文件就说明这串怪字确实是那份文件名的误读，不存在猜的成分。
     *
     * <p>原路径自己就在磁盘上存在时一律不换：那说明路径没坏，只是长得古怪。
     */
    private String locateMojibake(String badPath, String workdir) {
        if (isAscii(badPath)) return null;              // 纯 ASCII 的路径不可能是「被读错的中文」
        List<String> rs = roots(workdir);
        for (String root : rs) {
            if (existsUnder(root, badPath)) return null;   // 原路径本来就在磁盘上：它没坏，只是长得古怪
        }
        for (String cand : mojibakeCandidates(badPath)) {
            int hits = 0;
            for (String root : rs) if (existsUnder(root, cand)) hits++;
            if (hits == 1) return cand;
            if (hits > 1) return null;                     // 两个根下都命中：不知道算哪个，放弃
        }
        return null;
    }

    /** 反解候选：① 整条一起反解；② 逐段各反解（只反解得出、且解出来的与原样不同的那些段）。
        两种都试，是因为一整条路径里可能只有一段是被误读的（那段之外的字节本来就不是这一档）。 */
    private static List<String> mojibakeCandidates(String badPath) {
        List<String> out = new ArrayList<>();
        String whole = unMojibake(badPath);
        if (whole != null) out.add(whole);
        String[] segs = badPath.split("/", -1);
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        for (int i = 0; i < segs.length; i++) {
            String r = unMojibake(segs[i]);
            if (r != null) { sb.append(r); any = true; } else sb.append(segs[i]);
            if (i < segs.length - 1) sb.append('/');
        }
        if (any) out.add(sb.toString());
        return out;
    }

    /**
     * 「UTF-8 的字节被按 GBK 成功解成了另一批合法中文」这一档坏法的反解。
     *
     * <p>为什么单列一档：{@link #hasBad} 认的是 U+FFFD（硬解失败留下的坑位），
     * 而这一种解码<b>没报错</b>——字面看着是正常中文（{@code 存储过程和表} 被读成了
     * {@code 瀛樺偍杩囩▼鍜岃〃}），靠「有没有坏字符」根本认不出来，只能靠这条反解。
     *
     * <p>反解必须<b>逐字无损</b>才算数：GBK 编回去时只要有一个字编不出来（编成 {@code ?}），
     * 解出来的就不是原文，这种一律当成解不出来——宁可留着乱码，也不改出一个更糟的路径。
     */
    static String unMojibake(String s) {
        if (s == null || s.isEmpty() || isAscii(s)) return null;
        Charset gbk;
        try { gbk = Charset.forName("GBK"); } catch (Exception e) { return null; }
        byte[] back = s.getBytes(gbk);
        String t = new String(back, StandardCharsets.UTF_8);
        if (t.indexOf(BAD) >= 0 || t.equals(s)) return null;
        // 逐字回编一遍：GBK→UTF-8→GBK 走得回去，才说明这串字确实是被误读过的原文
        if (!new String(t.getBytes(StandardCharsets.UTF_8), gbk).equals(s)) return null;
        return t;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 0x7F) return false;
        return true;
    }

    /** root 下有没有这个相对路径的文件（'/' 分隔的 patch 口径要翻成本机分隔符）。 */
    private static boolean existsUnder(String root, String rel) {
        try {
            Path p = Path.of(root);
            for (String seg : rel.split("/")) p = p.resolve(seg);
            return Files.isRegularFile(p);
        } catch (Exception e) { return false; }
    }

    /** 一棵树里「文件名 → 该名字的所有路径」倒排；一棵树只扫一次。 */
    private Map<String, List<Path>> byName(String root) {
        return index.computeIfAbsent(root, r -> {
            Map<String, List<Path>> m = new HashMap<>();
            try (var s = Files.walk(Path.of(r), 12)) {
                s.filter(Files::isRegularFile).forEach(p ->
                    m.computeIfAbsent(p.getFileName().toString(), k -> new ArrayList<>()).add(p));
            } catch (IOException e) {
                log.fine("扫不动 " + r + "：" + e.getMessage());
            }
            return m;
        });
    }

    /** 绝对路径 → 相对这棵查找根的路径，'/' 分隔。patch 头部记的就是相对路径，
     *  两边必须同一个口径才比得上；分隔符留着反斜杠会让每一段目录名都对不上，坏路径也就永远修不回来。 */
    private static String relativize(String root, Path abs) {
        return Path.of(root).toAbsolutePath().normalize().relativize(abs.toAbsolutePath().normalize())
            .toString().replace('\\', '/');
    }

    // ---------- 头部行 ----------

    private static boolean hasBad(String s) { return s != null && s.indexOf(BAD) >= 0; }

    /** 只有这几类行里出现路径。正文永远不算——正文里可能正好有一行以 "++ " 开头。 */
    private static boolean isHeader(String raw) {
        return raw.startsWith("diff --git ") || raw.startsWith("--- ") || raw.startsWith("+++ ")
            || raw.startsWith("rename from ") || raw.startsWith("rename to ");
    }

    /** 摘出这一行里的路径原样（含 git 的 a/ b/ 前缀）。 */
    private static List<String> pathTokens(String raw) {
        List<String> out = new ArrayList<>();
        if (raw.startsWith("diff --git ")) {
            String spec = raw.substring("diff --git ".length()).trim();
            int sp = spec.indexOf(" b/");
            // 取的是「去掉 b/ 前缀」那半截，跟 rewrite 拼回去时用的偏移必须一致，
            // 否则 fix 的键（"/Y"）和查表用的键（"Y"）对不上，b/ 那侧永远修不动。
            if (sp > 0) { out.add(spec.substring(0, sp)); out.add(spec.substring(sp + 3)); }
            else out.add(spec);
        } else if (raw.startsWith("--- ") || raw.startsWith("+++ ")) {
            out.add(raw.substring(4));
        } else if (raw.startsWith("rename from ")) {
            out.add(raw.substring("rename from ".length()).trim());
        } else if (raw.startsWith("rename to ")) {
            out.add(raw.substring("rename to ".length()).trim());
        }
        return out;
    }

    /** 按 fix 表把一行头部路径换成真名；不是头部行、或这一段拆不出两半（{@code diff --git} 里没有 " b/"）就整行原样回。
     *  取半截的偏移必须与 {@link #pathTokens} 完全一致，否则查表用的键和写回去的键对不上，b/ 那侧永远修不动。
     *  表里没有这个路径时 {@link #done} 会把 token 原样退回，所以好路径过这里是不变量。 */
    private static String rewrite(String raw, Map<String, String> fix) {
        if (raw.startsWith("diff --git ")) {
            String spec = raw.substring("diff --git ".length()).trim();
            int sp = spec.indexOf(" b/");
            if (sp > 0) return "diff --git " + done(spec.substring(0, sp), fix) + " b/" + done(spec.substring(sp + 3), fix);
            return raw;
        }
        if (raw.startsWith("--- ")) return "--- " + done(raw.substring(4), fix);
        if (raw.startsWith("+++ ")) return "+++ " + done(raw.substring(4), fix);
        if (raw.startsWith("rename from ")) return "rename from " + done(raw.substring("rename from ".length()).trim(), fix);
        if (raw.startsWith("rename to ")) return "rename to " + done(raw.substring("rename to ".length()).trim(), fix);
        return raw;
    }

    /** token 形如 {@code a/坏路径}：前缀原样留着，后半截换成真路径（真路径本身不带前缀）。 */
    private static String done(String token, Map<String, String> fix) {
        String pre = token.startsWith("a/") || token.startsWith("b/") ? token.substring(0, 2) : "";
        String body = stripPre(token);
        String q = unquote(body), rep = fix.get(q);
        return rep == null || rep.equals(q) ? token : pre + (rep.indexOf(' ') >= 0 ? "\"" + rep + "\"" : rep);
    }

    /** 先 trim，再摘掉 git 头行里的 a/ 或 b/ 这一层；两种前缀都不带的原样返回，不做任何猜测。
     *  不摘的话路径会凭空多出一段目录，{@link #locate} 那边「段数相等 + 未坏段逐字相同」就永远对不上。 */
    private static String stripPre(String token) {
        String t = token.trim();
        return (t.startsWith("a/") || t.startsWith("b/")) ? t.substring(2) : t;
    }

    /** 剥掉 git 给含空格/特殊字符路径加的那对双引号：trim 后长度 >1 且首尾都是引号才剥，
     *  孤零零一个引号不当引号处理，其余字符一律不动（不做八进制/反斜杠转义还原——
     *  取 diff 时 git 已经关了 core.quotepath，正常 patch 里不该出现转义形态）。 */
    private static String unquote(String s) {
        String t = s.trim();
        return t.length() > 1 && t.startsWith("\"") && t.endsWith("\"") ? t.substring(1, t.length() - 1) : t;
    }

    /** 日志里别打一串方块：坏字符按可见占位收起来。 */
    private static String show(String s) {
        return s.indexOf(BAD) < 0 ? s : s.replace(String.valueOf(BAD), "?");
    }
}
