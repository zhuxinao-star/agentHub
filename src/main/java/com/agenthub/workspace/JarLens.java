package com.agenthub.workspace;

import com.agenthub.cfg.UiLimits;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * jar/war/ear 包内容的只读查看与搜索（第七十二批）。
 *
 * <p>定位与边界（继承第五十七批 .class 反编译那一套的底线）：
 * <ul>
 * <li><b>不默认参与</b>：jar 在 {@link FsSearch} 的扩展名黑名单里，只有「额外包含」点名了它
 *     （{@code *.jar} 或 {@code target/*.jar}）才进搜索；找定义是工作区源码一条都没有时才退到 jar 条目名。</li>
 * <li><b>只读</b>：条目正文一律 {@code editable:false}；class 条目走 {@link Decompiler} 反编译（产物缓存复用），
 *     文本条目原样展示；写盘口对伪路径天然无效（盘上没有这个文件），前端也拿不到保存按钮。</li>
 * <li><b>伪路径</b>：{@code <jar绝对路径>!<条目名>}（IDE 惯例）。fs/search 与 fs/definition 的命中
 *     交回这种路径，/api/fs/read 认得它——前端 {@code edOpen} 一行都不用改。</li>
 * <li><b>围栏照旧</b>：jar 本体先过 {@link FsBrowser#refuseAbs}，平台配置/凭据目录里的包照旧不碰。</li>
 * <li><b>嵌套 jar 不展开</b>（fat jar 的 BOOT-INF/lib/*.jar）：要展开得把内层拷到临时文件，复杂度翻一倍
 *     而收益很小，第一版只计数并如实说明。</li>
 * <li><b>上限兜底</b>：单包文本预算、单条目读取上限（{@link UiLimits} 同一款）、条目名命中上限、
 *     每趟翻包个数上限——最坏情况封死，不会让一次搜索拖住平台。</li>
 * </ul>
 */
public final class JarLens {
    private JarLens() {}

    /** 认作「打包产物」的后缀：搜索的额外包含与走查的 jar 名单都按它认。 */
    public static final Set<String> JAR_EXT = Set.of("jar", "war", "ear");

    /** 走查最多记多少个 jar 的路径（只记路径不读内容，这一档只防极端目录把名单撑爆）。 */
    static final int MAX_JARS_TRACKED = 500;
    /** 一趟搜索/找定义最多翻多少个包（翻包 = 开 ZipFile 走一遍中央目录，本身很快，慢在文本条目）。 */
    static final int MAX_JARS_PER_PASS = 200;
    /** 单包条目名命中上限：大仓库的 jar 里同名条目可能上百，全交回去界面也看不完。 */
    static final int MAX_ENTRY_NAME_HITS = 30;
    /** 单包单趟的文本读取预算（字节）：文本条目全读一遍的总量到这就停，notes 里如实说明。 */
    static final long PER_JAR_TEXT_BUDGET = 48L << 20;
    /** 找定义时单包最多交回的条目数（同名精确条目排前面，内部类跟在后面）。 */
    static final int MAX_DEF_JAR_ENTRIES = 40;

    /** 名字（已小写）是不是打包产物。 */
    public static boolean isJarName(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        return dot > 0 && JAR_EXT.contains(lowerName.substring(dot + 1));
    }

    /** 一趟翻包攒下的账：notes 要念的「为什么没搜全」全从这儿来。 */
    public static final class Stats {
        public final AtomicInteger nested = new AtomicInteger();        // 跳过的嵌套 jar 条目
        public final AtomicInteger binaryEntries = new AtomicInteger(); // 判成二进制没读的条目
        public final AtomicInteger bigEntries = new AtomicInteger();    // 超单条目读取上限没读的
        public final AtomicInteger unreadJars = new AtomicInteger();    // 打不开的包
        public final AtomicInteger budgetCuts = new AtomicInteger();    // 文本预算用完没扫完的包
        public final AtomicInteger nameCapped = new AtomicInteger();    // 条目名命中超上限的包
        public volatile boolean over;                                   // 墙钟到了
        public boolean trackedCapped;                                   // 走查的 jar 名单被截断
    }

    /** 伪路径解析出来的一截：jar 本体 + 里面的条目名。 */
    public record JarRef(Path jar, String entry) {}

    /**
     * 拆伪路径（{@code <jar>!<entry>}，取最后一处 {@code !/}）：jar 本体必须是普通文件且后缀认账。
     * 不合式回 null——调用方按「不是 jar 条目路径」处理，不猜。
     */
    public static JarRef parse(String pseudo) {
        if (pseudo == null) return null;
        int i = pseudo.lastIndexOf("!/");
        if (i <= 0) return null;
        Path jar;
        try { jar = Path.of(pseudo.substring(0, i)).toAbsolutePath().normalize(); }
        catch (Exception e) { return null; }
        String entry = pseudo.substring(i + 2);
        if (entry.isBlank() || !Files.isRegularFile(jar) || !isJarName(jar.getFileName().toString().toLowerCase(Locale.ROOT)))
            return null;
        return new JarRef(jar, entry);
    }

    /** 一条包内命中：伪路径 + 展示用相对形 + 命中行。结构跟 FsSearch 的 hit map 同形，前端零改动。 */
    public static Map<String, Object> hit(Path jar, String jarRel, String entry, boolean nameHit,
                                          List<Map<String, Object>> lines) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", jar + "!/" + entry);
        m.put("rel", jarRel + "!/" + entry);
        String en = entry;
        int slash = en.lastIndexOf('/');
        if (slash >= 0) en = en.substring(slash + 1);
        m.put("name", en);
        m.put("nameHit", nameHit);
        m.put("lines", lines);
        return m;
    }

    // ===== 搜索：翻一个包的条目名与文本条目 =====

    /**
     * 翻一个包：条目名比关键字（{@code wantName}），文本条目读正文（{@code wantText}）。
     * 关键字是编译好的 {@link FsSearch.Glob}——带 {@code *} 时的通配口径与工作区搜索同一份（第七十四批）。
     * 命中按条目名排序交回；预算/上限撞了就停并记账，绝不硬扫到底。
     */
    public static List<Map<String, Object>> searchInJar(Path jar, String jarRel, FsSearch.Glob glob,
                                                        boolean wantName, boolean wantText,
                                                        Stats st, long deadline) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, List<Map<String, Object>>> textHits = new LinkedHashMap<>();
        int nameHits = 0;
        long budget = 0;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (deadline > 0 && System.nanoTime() > deadline) { st.over = true; break; }
                if (e.isDirectory()) continue;
                String name = e.getName();
                String ln = name.toLowerCase(Locale.ROOT);
                if (isJarName(ln)) { st.nested.incrementAndGet(); continue; }   // 嵌套 jar：只记账，不展开
                if (glob.matches(ln)) {
                    if (nameHits < MAX_ENTRY_NAME_HITS) { nameHits++; out.add(hit(jar, jarRel, name, true, List.of())); }
                    else st.nameCapped.incrementAndGet();
                }
                if (!wantText || budget >= PER_JAR_TEXT_BUDGET) continue;
                // 文本条目：扩展名黑名单（图片/二进制资产）与超限条目直接跳过；其余读了比正文
                String ext = "";
                int dot = ln.lastIndexOf('.');
                if (dot > 0) ext = ln.substring(dot + 1);
                if (FsSearch.SKIP_EXT.contains(ext)) continue;
                long size = e.getSize();
                if (size >= 0 && UiLimits.overRead(size)) { st.bigEntries.incrementAndGet(); continue; }
                byte[] raw;
                try (InputStream in = zf.getInputStream(e)) {
                    raw = UiLimits.readMaxBytes > 0
                        ? in.readNBytes((int) Math.min(UiLimits.readMaxBytes + 1, Integer.MAX_VALUE))
                        : in.readAllBytes();
                } catch (IOException io) { st.binaryEntries.incrementAndGet(); continue; }
                budget += raw.length;
                if (FsBrowser.looksBinary(raw)) { st.binaryEntries.incrementAndGet(); continue; }
                String text = FsBrowser.decode(raw);
                if (text.length() > 0 && text.charAt(0) == (char) 0xFEFF) text = text.substring(1);
                if (!glob.matches(text.toLowerCase(Locale.ROOT))) continue;
                List<Map<String, Object>> lines = new ArrayList<>();
                String[] arr = text.split("\r?\n", -1);
                for (int i = 0; i < arr.length && lines.size() < FsSearch.MAX_LINES_PER_HIT; i++) {
                    if (!glob.matches(arr[i].toLowerCase(Locale.ROOT))) continue;
                    String s = arr[i].trim();
                    Map<String, Object> lm = new LinkedHashMap<>();
                    lm.put("no", i + 1);
                    lm.put("text", s.length() > FsSearch.MAX_LINE_CHARS ? s.substring(0, FsSearch.MAX_LINE_CHARS) + "…" : s);
                    lines.add(lm);
                }
                if (!lines.isEmpty()) textHits.put(name, lines);
            }
        } catch (IOException io) {
            st.unreadJars.incrementAndGet();
            return out;
        }
        if (budget >= PER_JAR_TEXT_BUDGET) st.budgetCuts.incrementAndGet();
        // 文本命中排在条目名命中后面，按条目名排序：同一关键字搜两次结果顺序一致
        for (var en2 : new java.util.TreeMap<>(textHits).entrySet()) {
            out.add(hit(jar, jarRel, en2.getKey(), false, en2.getValue()));
        }
        return out;
    }

    // ===== 找定义：按条目名找同名 class =====

    /**
     * 在一个包里找条目名对得上的 class：精确同名（{@code com/foo/Bar.class} 的末段 == {@code Bar.class}）排前面，
     * 内部类（{@code Bar$1.class}）跟在后面。只比条目名，不读内容——中央目录一趟就完，大包也是毫秒级。
     */
    public static List<String> classEntries(Path jar, String want, int max) {
        List<String> exact = new ArrayList<>(), inner = new ArrayList<>();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements() && (exact.size() < max || inner.size() < max)) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!base.toLowerCase(Locale.ROOT).endsWith(".class")) continue;
                if (base.equalsIgnoreCase(want + ".class")) exact.add(name);
                else {
                    String bl = base.toLowerCase(Locale.ROOT);
                    int dollar = bl.indexOf('$');
                    if (dollar > 0 && bl.substring(0, dollar).equals(want.toLowerCase(Locale.ROOT))) inner.add(name);
                }
            }
        } catch (IOException io) {
            return List.of();   // 打不开的包不猜：找定义那边把条数记进 notes
        }
        List<String> out = new ArrayList<>(exact);
        out.addAll(inner);
        return out.size() > max ? out.subList(0, max) : out;
    }

    // ===== fs/list：包文件与包内虚拟目录 → 条目列表（第八十二批） =====

    /**
     * 列一个包（jar/war/ear）里面某一层的条目，载荷与 {@code FsBrowser.list} 同形——磁盘目录树与包内
     * 虚拟树共用前端同一套展开机制，前端只多认一种「包文件行」。
     *
     * <p>path 两种来路：包文件本身的盘上路径（列包根），或 {@code <jar>!/com/x} 这样的包内虚拟目录
     * （列这一层）。返回条目的 path 一律继续用伪路径（子目录 {@code <jar>!/com/x}、文件
     * {@code <jar>!/com/x/Y.class}），前端点开/再展开把伪路径原样送回来就是下一层。
     *
     * <p>边界（与 {@link #searchInJar} 同一条底线）：
     * <ul>
     * <li><b>只读</b>：条目 status 恒空串——版本状态是盘上文件的事，前端据此不给包内行挂勾选/提交/历史；</li>
     * <li><b>嵌套 jar 不展开</b>：列出来的内层包（fat jar 的 BOOT-INF/lib/*.jar）只是普通文件行，
     *     点开在 {@link #readEntry} 里给人话说明；继续展开不做——展开内层要先把内层提取成临时文件，
     *     复杂度翻倍而收益很小；</li>
     * <li><b>围栏照旧</b>：包本体过 {@link FsBrowser#refuseAbs}，平台配置/凭据目录里的包照旧不碰；</li>
     * <li><b>上限复用</b>：单层 {@link FsBrowser#MAX_ENTRIES} 条，超了 truncated 如实说明；
     *     走一遍中央目录就是毫秒级，不做分页。</li>
     * </ul>
     */
    public static Map<String, Object> listEntries(String pseudo, List<Path> fences) {
        Map<String, Object> out = new LinkedHashMap<>();
        String p = pseudo == null ? "" : pseudo.trim();
        if (p.endsWith("!/")) p = p.substring(0, p.length() - 2);   // 末尾多带的 !/ 当包根看，不报错
        Path jar;
        String prefix = "";
        if (p.contains("!/")) {
            JarRef ref = parse(p);
            if (ref == null) {
                out.put("error", "这不是能展开的包内路径（要形如 xxx.jar 或 xxx.jar!/com/x）：" + p);
                return out;
            }
            jar = ref.jar();
            prefix = ref.entry();
            if (!prefix.endsWith("/")) prefix = prefix + "/";
        } else {
            if (p.isEmpty()) { out.put("error", "path 不能为空"); return out; }
            try { jar = Path.of(p).toAbsolutePath().normalize(); }
            catch (Exception e) { out.put("error", "路径不合法: " + p); return out; }
            if (!Files.isRegularFile(jar)
                || !isJarName(jar.getFileName().toString().toLowerCase(Locale.ROOT))) {
                out.put("error", "不是打包文件（jar/war/ear）: " + jar);
                return out;
            }
        }
        String why = FsBrowser.refuseAbs(jar, fences);
        if (why != null) { out.put("error", why); out.put("refused", true); return out; }

        // 一趟中央目录归并出这一层：直接文件进 files，带 / 的归出虚拟子目录（TreeSet 顺带去重）
        java.util.SortedSet<String> dirs = new java.util.TreeSet<>();
        java.util.SortedSet<String> files = new java.util.TreeSet<>();
        Map<String, Long> sizes = new java.util.HashMap<>();
        int nestedJars = 0;
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                String rel;
                if (prefix.isEmpty()) rel = name;
                else {
                    if (!name.startsWith(prefix)) continue;
                    rel = name.substring(prefix.length());
                    if (rel.isEmpty()) continue;
                }
                int slash = rel.indexOf('/');
                if (slash >= 0) dirs.add(rel.substring(0, slash));
                else {
                    files.add(rel);
                    long sz = e.getSize();
                    sizes.put(rel, sz >= 0 ? sz : -1L);
                    if (isJarName(rel.toLowerCase(Locale.ROOT))) nestedJars++;
                }
            }
        } catch (IOException io) {
            out.put("error", "打不开这个包（" + io.getMessage() + "）");
            return out;
        }
        // 目录在前文件在后、各自按拼音序：与磁盘树同一排序口径；条目总数同一个上限
        java.text.Collator byName = java.text.Collator.getInstance(Locale.CHINA);
        List<String> dirList = new ArrayList<>(dirs);
        List<String> fileList = new ArrayList<>(files);
        dirList.sort(byName);
        fileList.sort(byName);
        List<Map<String, Object>> entries = new ArrayList<>();
        boolean truncated = false;
        for (String d : dirList) {
            if (entries.size() >= FsBrowser.MAX_ENTRIES) { truncated = true; break; }
            entries.add(entryRow(d, jar + "!/" + prefix + d, true, -1L));
        }
        for (String f : fileList) {
            if (entries.size() >= FsBrowser.MAX_ENTRIES) { truncated = true; break; }
            entries.add(entryRow(f, jar + "!/" + prefix + f, false, sizes.getOrDefault(f, -1L)));
        }
        // 目录伪路径不带结尾斜杠：前端拿它原样回来列下一层，parse/前缀拼接都按这个口径
        out.put("path", jar + (prefix.isEmpty() ? "" : "!/" + prefix.substring(0, prefix.length() - 1)));
        out.put("parent", prefix.isEmpty() ? (jar.getParent() == null ? "" : jar.getParent().toString())
            : upPseudo(jar, prefix));
        out.put("entries", entries);
        out.put("fileCount", fileList.size());
        out.put("dirCount", dirList.size());
        out.put("withFiles", true);
        out.put("truncated", truncated);
        // 说明只挂在包根这一层：每个包说一遍就够，往下钻不重复念
        if (prefix.isEmpty()) {
            StringBuilder note = new StringBuilder(
                "包内条目 · 只读：双击文件看正文（class 自动反编译），目录点开往下走。");
            if (nestedJars > 0) note.append("这一层有 ").append(nestedJars)
                .append(" 个内层包（jar/war/ear），嵌套包不展开——要看的类多半在外层包的 classes 目录里。");
            out.put("note", note.toString());
        }
        return out;
    }

    /** 一条包内条目：字段与 {@code FsBrowser.Entry} 同形（前端同一套渲染）。 */
    private static Map<String, Object> entryRow(String name, String path, boolean dir, long size) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("path", path);
        m.put("directory", dir);
        m.put("readable", true);
        m.put("git", false);
        m.put("vcs", "");
        m.put("vcsIn", "");
        m.put("size", size);
        m.put("status", "");
        m.put("statusCount", 0);
        return m;
    }

    /** 包内虚拟目录的上一层伪路径：com/x/ → {@code jar!/com}；com/ → jar 本身。 */
    private static String upPseudo(Path jar, String prefix) {
        String p = prefix.substring(0, prefix.length() - 1);
        int i = p.lastIndexOf('/');
        return i < 0 ? jar.toString() : jar + "!/" + p.substring(0, i);
    }

    // ===== fs/read：伪路径 → 条目正文 =====

    /**
     * 读一个包内条目给编辑器看。返回与 {@code FsBrowser.read} 同形的载荷（{@code content/chars/size/
     * editable:false/mtime/note/...}）；class 条目走反编译（产物与 .class 同一套缓存），文本条目原样给。
     * 出错回 {@code error}，人话。
     *
     * @param jarCacheDir 条目提取的镜像目录（data/decompiled/jars）：包路径哈希+包mtime+包size 当目录名，
     *                    条目按原包内路径落进去——同一个包的同一个条目只提取一次，反编译缓存因此在包不变时全命中
     */
    public static Map<String, Object> readEntry(String pseudo, String engine, String toolJarCfg,
                                                Path cacheDir, Path jarCacheDir, List<Path> fences) {
        Map<String, Object> out = new LinkedHashMap<>();
        JarRef ref = parse(pseudo);
        if (ref == null) {
            out.put("error", "这不是 jar 包条目路径（要形如 xxx.jar!/com/x/Y.class）："
                + "包内条目是搜索/找定义点开才有的只读视图，直接开文件请用普通路径");
            return out;
        }
        Path jar = ref.jar();
        String why = FsBrowser.refuseAbs(jar, fences);
        if (why != null) { out.put("error", why); out.put("refused", true); return out; }
        long jarMtime;
        try { jarMtime = Files.getLastModifiedTime(jar).toMillis(); }
        catch (IOException e) { out.put("error", "读不到包的修改时间：" + e.getMessage()); return out; }
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry e = zf.getEntry(ref.entry());
            if (e == null) {
                out.put("error", "包里没有这个条目（" + ref.entry() + "）：包可能换过了（更新/重装），"
                    + "重新搜一次就能拿到新名单");
                return out;
            }
            if (e.isDirectory()) { out.put("error", "这是包里的目录不是文件"); return out; }
            // 内层包（fat jar 嵌套的 jar/war/ear）：读出来只会是一坨压缩字节，明确说不展开、不打开
            if (isJarName(ref.entry().toLowerCase(Locale.ROOT))) {
                out.put("error", "这是包里的内层包（fat jar 嵌套的 jar/war/ear），不展开也不打开。"
                    + "要看的类多半在外层包的 classes 目录里：回到包根一层层往下走。");
                return out;
            }
            long size = e.getSize();
            // 超限条目也读（截到上限+1 用于判 capped），不读成空的——空的会被误判成文本
            byte[] raw;
            try (InputStream in = zf.getInputStream(e)) {
                raw = UiLimits.readMaxBytes > 0
                    ? in.readNBytes((int) Math.min(UiLimits.readMaxBytes + 1, Integer.MAX_VALUE))
                    : in.readAllBytes();
            }
            boolean capped = UiLimits.readMaxBytes > 0 && raw.length > UiLimits.readMaxBytes;
            // class 条目：提取到镜像目录再反编译——提取文件不变（包不变）时，反编译缓存按它自己的
            // mtime+size+engine 键全命中，同一个类第二次点开零成本
            if (Decompiler.isClassBytes(raw)) {
                Path mirror = jarCacheDir.resolve(Decompiler.sha16(jar + "|" + jarMtime + "|" + Files.size(jar)));
                Path ext = mirror.resolve(ref.entry());
                if (!Files.isRegularFile(ext) || Files.size(ext) != raw.length) {
                    Files.createDirectories(ext.getParent());
                    Files.write(ext, raw);
                }
                Map<String, Object> d = Decompiler.decompile(ext, engine, toolJarCfg, cacheDir, fences);
                if (d.containsKey("error")) return d;
                d.put("note", "jar 条目反编译 · 只读（来自 " + jar.getFileName() + " 的 " + ref.entry() + "）。"
                    + "这不是源码，由字节码重建——改动请回到工程里的 .java 源码。");
                return d;
            }
            if (FsBrowser.looksBinary(raw)) {
                out.put("error", "这个条目是二进制（开头有 0x00 字节），界面不展示正文。");
                return out;
            }
            String text = FsBrowser.decode(raw);
            if (text.length() > 0 && text.charAt(0) == (char) 0xFEFF) text = text.substring(1);
            if (capped) {
                int cut = text.lastIndexOf('\n');
                text = cut > 0 ? text.substring(0, cut) : text;
            }
            out.put("path", pseudo);
            out.put("name", ref.entry());
            out.put("content", text);
            out.put("chars", text.length());
            out.put("size", size >= 0 ? size : raw.length);
            out.put("mtime", jarMtime);
            out.put("charset", "UTF-8（按内容判）");
            out.put("eol", "原样");
            out.put("editable", false);
            out.put("truncated", capped);
            out.put("note", "jar 包条目 · 只读（来自 " + jar.getFileName() + "）。要改请回到工程里的源文件，"
                + "改完重新打包。");
            if (capped) out.put("editNote", "条目超过界面读取上限 " + UiLimits.readMaxLabel() + "，只有开头一段。");
            return out;
        } catch (IOException io) {
            out.put("error", "打不开这个包（" + io.getMessage() + "）");
            return out;
        }
    }
}
