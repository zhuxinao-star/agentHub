package com.agenthub.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 给"只会说话、没有工具"的模型准备上下文：一棵目录树 + 若干相关文件的真实内容。
 * 「平台执行器」通道靠它把工程喂给模型，模型才可能给出能落地的编辑块；
 * 预算是硬上限——不然一次任务先把上下文撑爆，再怪模型答得差。
 */
public final class WorkspaceBrief {
    private WorkspaceBrief() {}

    /** focus() 往点名目录里钻多深：Java 的 controller/service 包通常在第 5~7 层，留够余量。 */
    static final int FOCUS_DEPTH = 12;

    /** 这些目录对"改代码"没信息量，列出来只会挤掉真正相关的文件。 */
    private static final Set<String> SKIP_DIRS = Set.of(
        ".git", "target", "build", "out", "node_modules", "dist", ".idea", ".vscode",
        "runtime", "logs", "__pycache__", ".gradle", "bin", "obj");

    private static final Set<String> TEXT_EXT = Set.of(
        "java", "kt", "groovy", "scala", "js", "mjs", "cjs", "ts", "tsx", "jsx", "vue", "svelte",
        "py", "go", "rs", "c", "h", "cpp", "hpp", "cs", "rb", "php", "swift", "sh", "bat", "ps1",
        "sql", "yaml", "yml", "json", "json5", "toml", "xml", "properties", "env",
        "md", "markdown", "txt", "html", "htm", "css", "scss", "less", "gradle", "pom", "make", "mk");

    private static final Set<String> ALWAYS = Set.of(
        "readme", "readme.md", "pom.xml", "package.json", "build.gradle", "requirements.txt", "go.mod");

    /**
     * 一份被塞进上下文的相关文件（{@link #files} 产出，平台执行器/网关适配器拼 prompt 时逐条消费）。
     * rel 是相对 base 的路径，且一定是文件——{@link #tree} 那种以 / 结尾的目录行在 files() 里就被筛掉了。
     * 三个数各管各的，不许互相顶替：size 是**原文件**字节数（不是 content 长度），
     * content 是已按 perFileChars 截过的正文（截过时末尾自带「后面还有 N 字符」那句），
     * truncated 只说 content 截没截——两个适配器拼「相关文件当前内容」那段时，
     * 标题行 `(size 字节，已截断)` 里的正是 size 与 truncated 这两件事，跟 content 长度无关。
     */
    public record Slice(String rel, long size, String content, boolean truncated) {}

    /** 目录树（相对路径，目录以 / 结尾），按"浅的、名字短的"优先，最多 maxEntries 条。 */
    public static List<String> tree(Path base, int maxEntries, int maxDepth) {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(base, maxDepth)) {
            s.forEach(p -> {
                if (p.equals(base)) return;
                String rel = base.relativize(p).toString().replace('\\', '/');
                // 只看第一段会把子仓库的 .git/target 放进来（实测 cms-zhaoshang 的树里混进 db_prod/.git/HEAD
                // 这类条目，白挤掉真正的项目文件），所以整条路径逐段判
                if (skipped(rel)) return;
                out.add(Files.isDirectory(p) ? rel + "/" : rel);
            });
        } catch (IOException e) {
            return List.of("（目录读取失败：" + e + "）");
        }
        out.sort(Comparator.comparingInt(String::length));
        return out.size() > maxEntries ? new ArrayList<>(out.subList(0, maxEntries)) : out;
    }

    /**
     * 按指令挑相关文件：文件名/路径命中提示词的词 → 得分高；README/构建清单一类的"门面文件"保底带上。
     * 单文件截到 perFileChars，总量超 budgetChars 就停（并带上被截标记，不假装读全了）。
     */
    public static List<Slice> files(Path base, List<String> treeLines, String prompt,
                                    int perFileChars, int budgetChars) {
        List<String> words = keywords(prompt);
        List<String> rels = new ArrayList<>();
        for (String t : treeLines) if (!t.endsWith("/")) rels.add(t.substring(0, t.length() - (t.endsWith("/") ? 1 : 0)));

        List<String> ranked = new ArrayList<>(rels);
        ranked.sort(Comparator.comparingInt((String rel) -> -score(rel, words))
            .thenComparingInt(String::length));

        List<Slice> out = new ArrayList<>();
        long used = 0;
        for (String rel : ranked) {
            if (used >= budgetChars) break;
            Path p = base.resolve(rel);
            try {
                if (!Files.isRegularFile(p) || Files.isSymbolicLink(p)) continue;
                long size = Files.size(p);
                if (size > 512_000) continue;
                if (!isText(rel)) continue;
                String raw = Files.readString(p, StandardCharsets.UTF_8);
                boolean cut = raw.length() > perFileChars;
                String body = cut ? raw.substring(0, perFileChars) + "\n…（本文件已截断，后面还有 " + (raw.length() - perFileChars) + " 字符）" : raw;
                if (used + body.length() > budgetChars && !out.isEmpty()) break;
                out.add(new Slice(rel, size, body, cut));
                used += body.length();
            } catch (Exception ignore) { }
        }
        return out;
    }

    /**
     * 指令里点名的那层子目录，单独深挖一份"包地图 + 文件清单"。
     * 为什么要有这一步：tree() 是"按长度排序后截断"的全量浅快照（默认只走 3 层），
     * Java 工程的源码在 `模块/src/main/java/…/controller/` 这种五六层深的地方——
     * 全量树既到不了那儿、又会被别的目录挤掉名额，于是模型只看得到顶层几个名字，接着又开始编。
     * 这里按关键词命中第一层目录名，命中了就往下钻到 FOCUS_DEPTH 层：先把目录（包）行列全，
     * 再用剩下的名额列文本类文件；两处都受 maxEntries/charCap 约束，截掉了多少会写在段尾，绝不假装列全了。
     */
    public static List<String> focus(Path base, String prompt, int maxEntries, int charCap) {
        List<String> words = keywords(prompt);
        if (words.isEmpty()) return List.of();
        List<Path> hit = new ArrayList<>();
        try (Stream<Path> s = Files.list(base)) {
            s.filter(Files::isDirectory).forEach(p -> {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (SKIP_DIRS.contains(name) || name.startsWith(".")) return;
                for (String w : words) {
                    if (name.contains(w)) { hit.add(p); return; }
                }
            });
        } catch (IOException e) {
            return List.of();
        }
        // 目录行排前面：包名本身就是「这项目分几层、接口在哪个包」的答案，比一长串同类文件名值钱。
        // 之前按遍历顺序取前 N 条，实测 unifiedvisit-instruct 447 个条目里只捞到开头 140 条，
        // controller 包一条都没进上下文，模型于是回「看不到控制器」——这是同一句"没检索"的病根。
        List<String> dirs = new ArrayList<>(), files = new ArrayList<>();
        for (Path d : hit) {
            try (Stream<Path> deep = Files.walk(d, FOCUS_DEPTH)) {
                deep.forEach(p -> {
                    if (p.equals(d)) return;
                    String rel = base.relativize(p).toString().replace('\\', '/');
                    if (skipped(rel)) return;
                    if (Files.isDirectory(p)) dirs.add(rel + "/");
                    else if (isText(rel)) files.add(rel);      // 非文本（.log/.class/图片/jar）列出来只会挤掉源码
                });
            } catch (IOException ignore) { }
        }
        List<String> out = new ArrayList<>();
        long used = 0, cutDirs = 0, cutFiles = 0;
        for (String s : dirs) {
            if (out.size() >= maxEntries || used + s.length() + 1 > charCap) { cutDirs++; continue; }
            out.add(s); used += s.length() + 1;
        }
        for (String s : files) {
            if (out.size() >= maxEntries || used + s.length() + 1 > charCap) { cutFiles++; continue; }
            out.add(s); used += s.length() + 1;
        }
        if (cutDirs + cutFiles > 0) {
            out.add("…（另有 " + cutDirs + " 个目录、" + cutFiles + " 个文件没列出：本段上限 "
                + maxEntries + " 条 / " + charCap + " 字符。上面已列出的目录名足够说明代码在哪一层，"
                + "要看某个包里的具体文件请指名道姓再问一次）");
        }
        return out;
    }

    /** 路径里任何一段命中黑名单或以 . 开头（含子仓库的 .git、构建产物 target）都算该跳过。 */
    private static boolean skipped(String rel) {
        for (String seg : rel.split("/")) {
            if (SKIP_DIRS.contains(seg) || seg.startsWith(".")) return true;
        }
        return false;
    }

    /**
     * 「值不值得占上下文名额」的门槛，不是内容检测：
     * 门面文件（ALWAYS 那份名字表）一律放行，无扩展名的（Makefile、LICENSE）也算文本——
     * 它们往往正是模型最需要看的那份；其余只认后缀白名单，名单外的（.log/.class/图片/jar）一条不进。
     * 判的是文件名，所以后缀骗人时会跟着错（一个 .txt 的压缩包照样会被试读）；
     * 真正兜住代价的是 files() 那道 512_000 字节上限和读不出就跳过的 catch。
     */
    private static boolean isText(String rel) {
        String name = rel.substring(rel.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (ALWAYS.contains(name)) return true;
        int dot = name.lastIndexOf('.');
        if (dot < 0) return true;                      // 无扩展名（Makefile、LICENSE…）当文本试读
        return TEXT_EXT.contains(name.substring(dot + 1));
    }

    /**
     * 排序分，只用来决定谁先进上下文，不是「相关度」的绝对尺子：
     * 门面文件 +6、文件名命中关键词 +5、只有路径命中 +2（文件名比路径值钱：一个 controller 命中，
     * 比整包都命中更能说明要改的是哪儿）；同分由调用方 {@code files()} 按路径短的先取。
     * 词表来自 {@link #keywords}，它有自己的取词门槛（英文段 3 个字符以上、中文段取 2~8 字连续串，再滤停用词）
     * ——词表为空时这里必然是 0，那是「无关键词可排」，不等于「这个文件不相关」，此时名单靠 ALWAYS 那几项撑住。
     */
    private static int score(String rel, List<String> words) {
        String r = rel.toLowerCase(Locale.ROOT);
        String name = r.substring(r.lastIndexOf('/') + 1);
        int s = 0;
        if (ALWAYS.contains(name)) s += 6;
        for (String w : words) {
            if (name.contains(w)) s += 5;
            else if (r.contains(w)) s += 2;
        }
        return s;
    }

    /** 提示词里可当文件名片段的词：英文按非字母数字切，中文按连续 2~8 字整段留（小模型常直接写中文文件名）。 */
    static List<String> keywords(String prompt) {
        List<String> out = new ArrayList<>();
        if (prompt == null) return out;
        String p = prompt.toLowerCase(Locale.ROOT);
        for (String w : p.split("[^0-9a-z_.\\-]+")) {
            if (w.length() >= 3 && !STOP.contains(w)) out.add(w);
        }
        StringBuilder cjk = new StringBuilder();
        for (char c : p.toCharArray()) {
            if (c >= '一' && c <= '鿿') cjk.append(c);
            else { if (cjk.length() >= 2 && cjk.length() <= 8) out.add(cjk.toString()); cjk.setLength(0); }
        }
        if (cjk.length() >= 2 && cjk.length() <= 8) out.add(cjk.toString());
        return out;
    }

    private static final Set<String> STOP = Set.of(
        "the", "and", "for", "with", "you", "are", "this", "that", "have", "will", "please",
        "什么", "一个", "这个", "可以", "然后", "帮我", "一下", "不要", "为什", "如何", "进行");
}
