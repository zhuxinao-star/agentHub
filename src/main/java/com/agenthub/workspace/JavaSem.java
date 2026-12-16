package com.agenthub.workspace;

import com.agenthub.artifact.Maven;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java 编辑器语义服务（路线 B：后端 javac 语义引擎，第七十四批之后新增）。
 *
 * <p>三期能力共用这一套符号服务，全部进程内调用 JDK 自带的 {@code jdk.compiler}（不起子进程、不引新依赖）：
 * <ul>
 * <li><b>诊断 / 语义检查</b>：{@link #lint} 把编辑器里的正文交给 JavacTask 解析并分析，
 *     回编译器原话（行、列、级别、错误信息），不自己写规则引擎；</li>
 * <li><b>对象.成员补全</b>：{@link #complete} 在光标处补一个方法调用哨兵，从语法树取接收者表达式，
 *     用 {@code Trees.getTypeMirror} 算真实类型，再用 {@code Elements.getAllMembers} 列成员；</li>
 * <li><b>悬停信息</b>：{@link #hover} 取光标处标识符对应的元素，回签名/所属类/文档注释。</li>
 * </ul>
 *
 * <p>依赖与工具链：
 * <ul>
 * <li>classpath 复用「目录树里 pom.xml 的 Maven 依赖」同一份 {@link Maven#deps} 缓存——
 *     pom 没动就是热的，第一回冷启动会跑一次 build-classpath；</li>
 * <li>项目内的其它源码走 {@code -sourcepath}（{@code src/main/java}、{@code src/test/java}），
 *     依赖的类直接从源码分析，不拿过期的 target/classes；</li>
 * <li>lombok：classpath 里找得到 lombok jar 就把它挂成注解处理器（{@code -processorpath}），
 *     这样 {@code @Data} 生成的 getter/setter 能正常解析；找不到时用 {@code -proc:none} 并如实提示；</li>
 * <li>编码：读项目里的其它源码时按 UTF-8 → GBK → Latin-1 的同一套口径解码（老工程 GBK 源码不会乱码）；
 *     编辑器传来的当前文件正文原样作为 Unicode 文本参与分析。</li>
 * </ul>
 *
 * <p>性能与内存：一份正文按「路径 + 内容哈希 + 工程键」缓存已分析好的 JavacTask，最多留
 * {@link #MAX_SESSIONS} 份、空闲超过 {@link #SESSION_TTL_MS} 回收；同一份正文的 lint 与 hover
 * 复用同一份分析结果。补全因为要在源码里插哨兵（正文不同），不落缓存，单次一般几百毫秒。
 * 大文件（超过 {@link #MAX_SOURCE_CHARS}）直接跳过，别把编辑器拖住。
 */
public final class JavaSem {
    private static final Logger log = LoggerFactory.getLogger(JavaSem.class);

    /** 语义分析的最大正文字符数：正常 Java 文件远小于这个数，只拦极端生成文件。 */
    public static final int MAX_SOURCE_CHARS = 600_000;
    /** 补全一次最多回多少条（继续打字由前端本地过滤，所以这一档给得比弹窗显示数宽）。 */
    public static final int MAX_COMPLETE_ITEMS = 300;
    /** 悬停文档注释最多回多少字符。 */
    public static final int MAX_DOC_CHARS = 2000;
    /** 分析会话缓存：最多留几份、空闲多久回收。 */
    private static final int MAX_SESSIONS = 3;
    private static final long SESSION_TTL_MS = 10 * 60_000L;
    /** 工程上下文（classpath/sourcepath/lombok）缓存多久。 */
    private static final long PROJECT_TTL_MS = 5 * 60_000L;
    private static final int MAX_PROJECTS = 16;
    /** 调 mvn build-classpath 的墙钟（与目录树里展开 Maven 依赖同一套；冷启动可能几秒）。 */
    private static final int MVN_TIMEOUT_SEC = 45;
    /** 哨兵标识符：补全时插在「对象.」后面，用来在语法树里定位接收者表达式。 */
    private static final String SENTINEL = "__AHCOMP__";

    private JavaSem() {}

    private static final ReentrantLock LOCK = new ReentrantLock();
    private static final Map<String, Session> SESSIONS = new LinkedHashMap<>(8, 0.75f, true);
    private static final Map<String, Project> PROJECTS = new ConcurrentHashMap<>();

    // ================================================================ 工程上下文

    /** 一个 .java 文件所属工程的编译上下文。 */
    private record Project(String key, Path pom, String classpath, String sourcepath,
                           String lombokJar, int sourceLevel, String note) {
        boolean maven() { return pom != null; }
        int jarCount() { return classpath == null || classpath.isEmpty() ? 0
            : classpath.split(Pattern.quote(java.io.File.pathSeparator), -1).length; }
    }

    /**
     * 解析工程：最近的 pom.xml → Maven.deps 取 classpath；源码根；lombok jar；Java 版本。
     * 同一份 pom（路径+修改时间+大小）在 {@link #PROJECT_TTL_MS} 内复用。
     */
    private static Project projectFor(Path file, Path dataDir) {
        Path pom = findPom(file);
        String key;
        long mtime = 0, size = 0;
        if (pom != null) {
            try {
                mtime = Files.getLastModifiedTime(pom).toMillis();
                size = Files.size(pom);
            } catch (IOException ignore) { /* 拿不到属性就不进缓存稳定键 */ }
            key = pom.toString().toLowerCase(Locale.ROOT) + "|" + mtime + "|" + size;
        } else {
            key = "no-pom|" + sourceRoots(file, null).stream().map(String::valueOf)
                .reduce("", (a, b) -> a + ";" + b);
        }
        Project hit = PROJECTS.get(key);
        if (hit != null && System.currentTimeMillis() - PROJECTS_AT.getOrDefault(key, 0L) < PROJECT_TTL_MS) {
            return hit;
        }
        Project pr = buildProject(file, pom, key, dataDir);
        PROJECTS.put(key, pr);
        PROJECTS_AT.put(key, System.currentTimeMillis());
        if (PROJECTS.size() > MAX_PROJECTS) {
            String oldest = PROJECTS_AT.entrySet().stream()
                .min(Comparator.comparingLong(Map.Entry::getValue))
                .map(Map.Entry::getKey).orElse(null);
            if (oldest != null) { PROJECTS.remove(oldest); PROJECTS_AT.remove(oldest); }
        }
        return pr;
    }

    private static final Map<String, Long> PROJECTS_AT = new ConcurrentHashMap<>();

    private static Path findPom(Path file) {
        Path d = file.getParent();
        while (d != null) {
            Path p = d.resolve("pom.xml");
            if (Files.isRegularFile(p)) return p;
            d = d.getParent();
        }
        return null;
    }

    private static Project buildProject(Path file, Path pom, String key, Path dataDir) {
        List<String> notes = new ArrayList<>();
        String classpath = "";
        String lombok = null;
        int sourceLevel = 0;
        if (pom != null) {
            Maven.Deps d;
            try {
                d = Maven.deps(pom.toString(), MVN_TIMEOUT_SEC, dataDir);
            } catch (Exception e) {
                d = new Maven.Deps(false, "解析依赖时出错：" + e.getMessage(), List.of(), 0);
            }
            if (d.ok()) {
                classpath = String.join(java.io.File.pathSeparator, d.jars());
                for (String j : d.jars()) {
                    String nm = Path.of(j).getFileName().toString().toLowerCase(Locale.ROOT);
                    if (nm.startsWith("lombok-") && nm.endsWith(".jar") && !nm.contains("mapstruct")) {
                        lombok = j;
                        break;
                    }
                }
                if (d.note() != null && !d.note().isBlank()) notes.add(d.note());
            } else {
                notes.add("Maven 依赖解析失败：" + d.note() + "（第三方库可能报找不到符号）");
            }
            sourceLevel = readSourceLevel(pom);
        } else {
            notes.add("没有找到 pom.xml：按 JDK 自带类库分析，第三方依赖解析不到时会报找不到符号");
        }
        List<Path> roots = sourceRoots(file, pom);
        String sourcepath = roots.isEmpty() ? "" : roots.stream().map(Path::toString)
            .reduce((a, b) -> a + java.io.File.pathSeparator + b).orElse("");
        return new Project(key, pom, classpath, sourcepath, lombok, sourceLevel,
            notes.isEmpty() ? null : String.join("；", notes));
    }

    /** 源码根：pom 同级的 src/main/java、src/test/java，再补当前文件所在的源码根。 */
    private static List<Path> sourceRoots(Path file, Path pom) {
        LinkedHashSet<Path> out = new LinkedHashSet<>();
        if (pom != null && pom.getParent() != null) {
            Path dir = pom.getParent();
            for (String rel : List.of("src/main/java", "src/test/java", "target/generated-sources/annotations")) {
                Path r = dir.resolve(rel);
                if (Files.isDirectory(r)) out.add(r.toAbsolutePath().normalize());
            }
        }
        Path derived = sourceRootFromFile(file);
        if (derived != null) out.add(derived);
        if (out.isEmpty() && file.getParent() != null) out.add(file.getParent().toAbsolutePath().normalize());
        return new ArrayList<>(out);
    }

    /** 从路径里认 .../src/main/java/... 或 .../src/test/java/...，返回 java 这一层。 */
    private static Path sourceRootFromFile(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        int n = abs.getNameCount();
        for (int i = 2; i < n; i++) {
            String name = abs.getName(i).toString();
            String p1 = abs.getName(i - 1).toString();
            String p2 = abs.getName(i - 2).toString();
            if ("java".equals(name) && ("main".equals(p1) || "test".equals(p1)) && "src".equals(p2)) {
                return abs.subpath(0, i + 1);
            }
        }
        return null;
    }

    /** 从 pom 里读 Java 源码级别：maven.compiler.source / release / java.version / <source>。 */
    private static int readSourceLevel(Path pom) {
        try {
            String s = Files.readString(pom, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile(
                "<(?:maven\\.compiler\\.(?:source|release)|java\\.version|source)>\\s*([^<\\s]+)\\s*</")
                .matcher(s);
            if (m.find()) return clampLevel(m.group(1));
        } catch (Exception ignore) { /* 读不了就不设 -source，按当前 JDK 走 */ }
        return 0;
    }

    private static int clampLevel(String raw) {
        String v = raw.trim();
        if (v.startsWith("1.")) v = v.substring(2);
        try {
            int n = Integer.parseInt(v.replaceAll("[^0-9]", ""));
            if (n <= 0) return 0;
            return Math.max(8, Math.min(21, n));   // JDK 21 javac 支持 8..21
        } catch (Exception e) { return 0; }
    }

    // ================================================================ 内存源码与文件管理器

    private static final class MemSrc extends SimpleJavaFileObject {
        final String text;
        MemSrc(Path p, String text) { super(p.toUri(), Kind.SOURCE); this.text = text; }
        MemSrc(URI u, String text) { super(u, Kind.SOURCE); this.text = text; }
        @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return text; }
    }

    /**
     * 拦截源码读取：当前文件永远用编辑器传来的那一份；其它源码按 UTF-8 → GBK → Latin-1 解码，
     * 老工程的 GBK 源码不会因编码不匹配而满屏语法错。类文件与目录列表照旧交给标准管理器。
     */
    private static final class MemFM extends ForwardingJavaFileManager<StandardJavaFileManager> {
        final Path target;
        final String targetText;
        MemFM(StandardJavaFileManager d, Path target, String targetText) {
            super(d);
            this.target = target;
            this.targetText = targetText;
        }
        @Override public JavaFileObject getJavaFileForInput(Location loc, String className, JavaFileObject.Kind kind)
            throws IOException {
            JavaFileObject o = super.getJavaFileForInput(loc, className, kind);
            return wrap(o, kind);
        }
        @Override public FileObject getFileForInput(Location loc, String pkg, String rel)
            throws IOException {
            FileObject o = super.getFileForInput(loc, pkg, rel);
            return o instanceof JavaFileObject j ? wrap(j, JavaFileObject.Kind.SOURCE) : o;
        }
        private JavaFileObject wrap(JavaFileObject o, JavaFileObject.Kind kind) {
            if (o == null || kind != JavaFileObject.Kind.SOURCE) return o;
            Path p = toPath(o);
            if (p == null) return o;
            String flat = flatPath(p);
            if (flat.equals(flatPath(target))) return new MemSrc(target, targetText);
            try {
                return new MemSrc(p, FsBrowser.decode(Files.readAllBytes(p)));
            } catch (IOException e) {
                return o;
            }
        }
        private static Path toPath(JavaFileObject o) {
            try {
                URI u = o.toUri();
                if (u == null || !"file".equalsIgnoreCase(u.getScheme())) return null;
                return Path.of(u).toAbsolutePath().normalize();
            } catch (Exception e) { return null; }
        }
    }

    private static String flatPath(Path p) {
        return p.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    // ================================================================ 分析会话

    private static final class Session {
        final Path target;
        final String text;
        final String hash;
        final String projectKey;
        final JavacTask task;
        final CompilationUnitTree cu;
        final Trees trees;
        final Elements elements;
        final Types types;
        final DiagnosticCollector<JavaFileObject> dc;
        final StandardJavaFileManager sfm;
        final Throwable analyzeError;
        final long at;
        Session(Path target, String text, String hash, String projectKey, JavacTask task,
                CompilationUnitTree cu, Trees trees, Elements elements, Types types,
                DiagnosticCollector<JavaFileObject> dc, StandardJavaFileManager sfm,
                Throwable analyzeError) {
            this.target = target; this.text = text; this.hash = hash; this.projectKey = projectKey;
            this.task = task; this.cu = cu; this.trees = trees; this.elements = elements;
            this.types = types; this.dc = dc; this.sfm = sfm; this.analyzeError = analyzeError;
            this.at = System.currentTimeMillis();
        }
        void close() { try { sfm.close(); } catch (IOException ignore) { /* 关不掉不影响结果 */ } }
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { return Integer.toHexString(s.hashCode()); }
    }

    private static Session buildSession(Path target, String text, Project pr) throws Exception {
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        if (jc == null) {
            throw new IllegalStateException("当前运行环境没有 javac（需要 JDK 而非 JRE）");
        }
        DiagnosticCollector<JavaFileObject> dc = new DiagnosticCollector<>();
        StandardJavaFileManager sfm = jc.getStandardFileManager(dc, Locale.ROOT, StandardCharsets.UTF_8);
        List<String> opts = new ArrayList<>();
        if (!pr.classpath().isEmpty()) { opts.add("-classpath"); opts.add(pr.classpath()); }
        if (!pr.sourcepath().isEmpty()) { opts.add("-sourcepath"); opts.add(pr.sourcepath()); }
        opts.add("-encoding"); opts.add("UTF-8");
        opts.add("-implicit:none");
        opts.add("-Xmaxerrs"); opts.add("200");
        if (pr.sourceLevel() > 0) {
            opts.add("-source"); opts.add(String.valueOf(pr.sourceLevel()));
            opts.add("-Xlint:-options");
        }
        if (pr.lombokJar() != null) {
            // 只挂 lombok 这一个注解处理器：项目里别的处理器（MapStruct 等）可能依赖自身参数或
            // 生成文件，自动跑一遍既慢又容易报与之无关的错；lombok 是实体 getter/setter 的关键。
            opts.add("-processorpath"); opts.add(pr.lombokJar());
        } else {
            opts.add("-proc:none");
        }
        MemFM fm = new MemFM(sfm, target, text);
        JavacTask task;
        try {
            task = (JavacTask) jc.getTask(null, fm, dc, opts, null, List.of(new MemSrc(target, text)));
        } catch (Exception e) {
            try { sfm.close(); } catch (IOException ignore) { }
            throw e;
        }
        CompilationUnitTree cu;
        try {
            var parsed = task.parse();
            cu = parsed.iterator().hasNext() ? parsed.iterator().next() : null;
        } catch (Exception e) {
            try { sfm.close(); } catch (IOException ignore) { }
            throw e;
        }
        if (cu == null) {
            try { sfm.close(); } catch (IOException ignore) { }
            throw new IllegalStateException("javac 没给出语法树");
        }
        Throwable analyzeErr = null;
        try {
            task.analyze();
        } catch (Exception | LinkageError e) {   // 注解处理器崩了之类的：保留语法树，诊断照常回
            analyzeErr = e;
        }
        Trees trees = Trees.instance(task);
        return new Session(target, text, sha256(text), pr.key(), task, cu, trees,
            task.getElements(), task.getTypes(), dc, sfm, analyzeErr);
    }

    /** 取当前正文的分析会话：同一 (路径, 内容哈希, 工程) 直接复用，最多留 MAX_SESSIONS 份。 */
    private static Session sessionFor(Path target, String text, Project pr) throws Exception {
        String key = flatPath(target) + "|" + sha256(text) + "|" + pr.key();
        long now = System.currentTimeMillis();
        Session hit = SESSIONS.get(key);
        if (hit != null && now - hit.at < SESSION_TTL_MS) return hit;
        Session s = buildSession(target, text, pr);
        SESSIONS.put(key, s);
        evictSessions(now);
        return s;
    }

    private static void evictSessions(long now) {
        List<String> drop = new ArrayList<>();
        for (Map.Entry<String, Session> e : SESSIONS.entrySet()) {
            if (now - e.getValue().at >= SESSION_TTL_MS) drop.add(e.getKey());
        }
        for (String k : drop) SESSIONS.remove(k).close();
        while (SESSIONS.size() > MAX_SESSIONS) {
            var it = SESSIONS.entrySet().iterator();
            if (!it.hasNext()) break;
            var e = it.next();
            it.remove();
            e.getValue().close();
        }
    }

    // ================================================================ 对外入口：lint

    /**
     * 语义 / 语法检查（javac diagnostics）。
     *
     * @param rawPath 文件绝对路径（用来找工程、认包；正文由 text 传入，未保存的编辑也能检查）
     * @param text    当前编辑器正文（必填）
     * @param caretLine 自动检查时传光标所在行（1 基）；0＝全报（手动检查/保存后）。
     *                  传了光标行时，光标所在行与下一行的诊断先计入 deferredCount 暂缓显示——
     *                  用户正在敲的那半句不报假错，别处的真实错误照常标；光标挪走/保存/点检查即全量。
     */
    public static Map<String, Object> lint(String rawPath, String text, int caretLine, Path dataDir) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        String baseErr = checkInput(rawPath, text);
        if (baseErr != null) { out.put("error", baseErr); return out; }
        Path target = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        if (!isJavaPath(target)) return skipped(out, "语义检查只对 .java 文件生效", t0);
        if (text.length() > MAX_SOURCE_CHARS) {
            return skipped(out, "文件超过 " + MAX_SOURCE_CHARS + " 字符，javac 语义检查先跳过（避免拖慢编辑器）", t0);
        }
        Project pr = projectFor(target, dataDir);
        Session s;
        try {
            LOCK.lock();
            try {
                s = sessionFor(target, text, pr);
                return lintFrom(out, s, pr, text, caretLine, t0);
            } finally { LOCK.unlock(); }
        } catch (Throwable e) {
            log.debug("java/lint 分析失败 {}: {}", target, e.toString());
            out.put("error", "javac 语义分析没跑成：" + rootMsg(e));
            out.put("ms", msSince(t0));
            return out;
        }
    }

    private static Map<String, Object> lintFrom(Map<String, Object> out, Session s, Project pr,
                                                String text, int caretLine, long t0) {
        List<Map<String, Object>> diagnostics = new ArrayList<>();
        int errors = 0, warnings = 0, deferred = 0, otherFileErrors = 0;
        Set<String> seen = new LinkedHashSet<>();
        int[] starts = lineStarts(text);
        for (Diagnostic<? extends JavaFileObject> d : s.dc.getDiagnostics()) {
            Diagnostic.Kind k = d.getKind();
            if (k != Diagnostic.Kind.ERROR && k != Diagnostic.Kind.WARNING
                && k != Diagnostic.Kind.MANDATORY_WARNING) continue;
            Path src = null;
            try {
                if (d.getSource() != null && d.getSource().toUri() != null
                    && "file".equalsIgnoreCase(d.getSource().toUri().getScheme())) {
                    src = Path.of(d.getSource().toUri()).toAbsolutePath().normalize();
                }
            } catch (Exception ignore) { /* 源文件路径认不出就不标在这一页上 */ }
            boolean mine = src != null && flatPath(src).equals(flatPath(s.target));
            if (!mine) {
                if (k == Diagnostic.Kind.ERROR) otherFileErrors++;
                continue;
            }
            int from = diagStart(d, starts, text.length());
            int end = diagEnd(d, starts, text.length(), from);
            int line = d.getLineNumber() > 0 ? (int) d.getLineNumber() : lineAt(starts, from);
            int col = d.getColumnNumber() > 0 ? (int) d.getColumnNumber() : colAt(starts, from);
            int endLine = lineAt(starts, end);
            int endCol = colAt(starts, end);
            String msg = d.getMessage(Locale.ROOT);
            if (msg == null) msg = "";
            String sev = k == Diagnostic.Kind.ERROR ? "error" : "warning";
            String key = sev + "|" + from + "|" + end + "|" + msg;
            if (!seen.add(key)) continue;
            if (caretLine > 0 && (line == caretLine || line == caretLine + 1)) { deferred++; continue; }
            if (k == Diagnostic.Kind.ERROR) errors++; else warnings++;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("line", line);
            m.put("col", col);
            m.put("endLine", endLine);
            m.put("endCol", endCol);
            m.put("from", from);
            m.put("to", end);
            m.put("severity", sev);
            m.put("message", msg);
            m.put("code", d.getCode());
            diagnostics.add(m);
        }
        diagnostics.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("from"))
            .thenComparing(m -> String.valueOf(m.get("severity"))));
        List<String> notes = new ArrayList<>();
        if (pr.note() != null) notes.add(pr.note());
        if (s.analyzeError != null) {
            notes.add("分析阶段中断（下方诊断是中断前已收到的）：" + rootMsg(s.analyzeError));
        }
        if (otherFileErrors > 0) {
            notes.add("依赖的其它源码里另有 " + otherFileErrors + " 个编译错误（不在当前文件里，未标在这一页）");
        }
        if (deferred > 0) {
            notes.add("自动检查暂缓了光标所在行与下一行的 " + deferred
                + " 条诊断（避免敲到一半的假报错；光标挪开、点「检查」或保存后全报）");
        }
        if (pr.lombokJar() == null && looksLikeLombok(text)) {
            notes.add("源码用了 lombok，但依赖清单里没找到 lombok jar：@Data 等生成的成员可能报找不到");
        }
        out.put("ok", true);
        out.put("path", s.target.toString());
        out.put("diagnostics", diagnostics);
        out.put("errorCount", errors);
        out.put("warningCount", warnings);
        out.put("deferredCount", deferred);
        out.put("otherFileErrors", otherFileErrors);
        out.put("classpath", classpathInfo(pr));
        out.put("ms", msSince(t0));
        if (!notes.isEmpty()) out.put("notes", notes);
        return out;
    }

    /** 不是 Java 文件 / 太大：按「跳过」回，不当失败。 */
    private static Map<String, Object> skipped(Map<String, Object> out, String note, long t0) {
        out.put("ok", true);
        out.put("skipped", true);
        out.put("diagnostics", List.of());
        out.put("errorCount", 0);
        out.put("warningCount", 0);
        out.put("deferredCount", 0);
        out.put("ms", msSince(t0));
        out.put("note", note);
        return out;
    }

    private static Map<String, Object> classpathInfo(Project pr) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("maven", pr.maven());
        m.put("pom", pr.pom() == null ? "" : pr.pom().toString());
        m.put("jars", pr.jarCount());
        m.put("lombok", pr.lombokJar() != null);
        m.put("sourceLevel", pr.sourceLevel());
        return m;
    }

    private static boolean looksLikeLombok(String text) {
        return text != null && (text.contains("import lombok.") || text.contains("@lombok"));
    }

    // ================================================================ 对外入口：complete

    /**
     * 「对象.」成员补全。offset 是编辑器里的字符下标（0 基，光标位置）。
     * 返回 items（label/kind/detail）、接收者类型、替换区间；不假设前端一定在点号后：光标在标识符中间也能用。
     */
    public static Map<String, Object> complete(String rawPath, String text, int offset, Path dataDir) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        String baseErr = checkInput(rawPath, text);
        if (baseErr != null) { out.put("error", baseErr); return out; }
        Path target = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        if (!isJavaPath(target)) return completionEmpty(out, "补全只对 .java 文件生效", t0);
        if (text.length() > MAX_SOURCE_CHARS) {
            return completionEmpty(out, "文件超过 " + MAX_SOURCE_CHARS + " 字符，补全先跳过", t0);
        }
        int off = Math.max(0, Math.min(offset, text.length()));
        // 前缀：光标前连续标识符字符；点：前缀前跳过空白后的那个 '.'
        int ps = off;
        while (ps > 0 && Character.isJavaIdentifierPart(text.charAt(ps - 1))) ps--;
        int identEnd = off;
        while (identEnd < text.length() && Character.isJavaIdentifierPart(text.charAt(identEnd))) identEnd++;
        String prefix = text.substring(ps, off);
        int dot = ps - 1;
        while (dot >= 0 && Character.isWhitespace(text.charAt(dot))) dot--;
        if (dot < 0 || text.charAt(dot) != '.') {
            return completionEmpty(out, "光标不在「对象.」后面，没有成员可列", t0);
        }
        if (dot > 0 && text.charAt(dot - 1) == '.') {
            return completionEmpty(out, "「..」不是成员访问，没有成员可列", t0);
        }
        // 补一个方法调用哨兵：成员补全真正需要的只是接收者表达式的类型。
        // 用「成员选择 + 调用括号」而不是裸成员选择：表达式语句位置（单独一行 e.）在 Java 语法里
        // 只有方法调用/赋值等才算合法语句，裸 user.xxx 会被 javac 判成 not a statement 并把语法树丢掉；
        // 补上 () 后 e.__AHCOMP__() 在语句、参数、赋值、链式调用里都能正常成树。
        boolean hasParen = identEnd < text.length() && text.charAt(identEnd) == '(';
        // 语句位置（形如一行只敲了 e. 就换行/收括号）补一个分号让源码语法保持合法：
        // 有语法错误时 javac 会跳过注解处理，lombok 的 @Data getter 就列不出来（实测踩过）。
        boolean needSemi = !hasParen && needSentinelSemi(text, dot, identEnd);
        String insert = SENTINEL + (hasParen ? "" : "()") + (needSemi ? ";" : "");
        String modified = text.substring(0, dot + 1) + insert + text.substring(identEnd);
        int sentinelStart = dot + 1;
        int sentinelEnd = sentinelStart + SENTINEL.length();

        Project pr = projectFor(target, dataDir);
        Session s = null;
        try {
            LOCK.lock();
            try {
                s = buildSession(target, modified, pr);
                return completionFrom(out, s, pr, text, dot, ps, identEnd, off, prefix,
                    sentinelStart, sentinelEnd, t0);
            } finally { LOCK.unlock(); }
        } catch (Throwable e) {
            log.debug("java/complete 分析失败 {}: {}", target, e.toString());
            out.put("error", "javac 补全分析没跑成：" + rootMsg(e));
            out.put("ms", msSince(t0));
            return out;
        } finally {
            if (s != null) s.close();
        }
    }

    private static Map<String, Object> completionEmpty(Map<String, Object> out, String note, long t0) {
        out.put("ok", true);
        out.put("items", List.of());
        out.put("total", 0);
        out.put("note", note);
        out.put("ms", msSince(t0));
        return out;
    }

    private static Map<String, Object> completionFrom(Map<String, Object> out, Session s, Project pr,
                                                      String originalText, int dot, int ps, int identEnd,
                                                      int offset, String prefix,
                                                      int sentinelStart, int sentinelEnd, long t0) {
        // 1) 在语法树里找回哨兵所在的 MemberSelect，并顺手记下「哨兵所在的最内层类」用于可见性判断
        final TreePath[] msPath = {null};
        final long[] best = {Long.MAX_VALUE};
        final TreePath[] hereClass = {null};
        final long[] hereSpan = {Long.MAX_VALUE};
        var sp = s.trees.getSourcePositions();
        new TreePathScanner<Void, Void>() {
            @Override public Void visitClass(ClassTree node, Void p) {
                long a = sp.getStartPosition(s.cu, node), b = sp.getEndPosition(s.cu, node);
                if (a <= sentinelStart && b >= sentinelEnd && (b - a) < hereSpan[0]) {
                    hereSpan[0] = b - a;
                    hereClass[0] = getCurrentPath();
                }
                return super.visitClass(node, p);
            }
            @Override public Void visitMemberSelect(MemberSelectTree node, Void p) {
                if (SENTINEL.equals(node.getIdentifier().toString())) {
                    long end = sp.getEndPosition(s.cu, node);
                    long dist = Math.abs(end - sentinelEnd);
                    if (dist < best[0]) {
                        best[0] = dist;
                        msPath[0] = getCurrentPath();
                    }
                }
                return super.visitMemberSelect(node, p);
            }
        }.scan(s.cu, null);

        if (msPath[0] == null) {
            return completionEmpty(out, "没认出这个点号前面的对象（可能是在注释/字符串里，或前面的代码语法不完整）", t0);
        }
        MemberSelectTree ms = (MemberSelectTree) msPath[0].getLeaf();
        ExpressionTree recv = ms.getExpression();
        TreePath recvPath = new TreePath(msPath[0], recv);
        TypeMirror type = s.trees.getTypeMirror(recvPath);
        Element recvEl = s.trees.getElement(recvPath);
        TypeElement here = hereClass[0] == null ? null : asType(s.trees.getElement(hereClass[0]));
        boolean typeAccess = recvEl instanceof TypeElement && !isThisOrSuper(recv);

        List<Item> items = new ArrayList<>();
        String receiverName = "";
        if (type == null || type.getKind() == TypeKind.ERROR || type.getKind() == TypeKind.NONE) {
            String why = s.analyzeError == null ? "" : "（分析中断：" + rootMsg(s.analyzeError) + "）";
            out.put("ok", true);
            out.put("items", List.of());
            out.put("total", 0);
            out.put("dot", dot);
            out.put("from", ps);
            out.put("to", identEnd);
            out.put("prefix", prefix);
            out.put("note", "接收者「" + recv + "」的类型没解析出来" + why
                + "：可能是前面的代码有错或依赖没解析到");
            out.put("ms", msSince(t0));
            return out;
        }
        type = unwrap(type);
        receiverName = shortType(type);
        if (recvEl instanceof PackageElement pkg && typeAccess) {
            collectPackage(pkg, prefix, items, here, s.types);
        } else if (type instanceof DeclaredType dt) {
            TypeElement te = asType(dt.asElement());
            if (te != null) collectMembers(dt, te, typeAccess, prefix, items, here, s);
        } else if (type instanceof ArrayType) {
            if (prefix.isEmpty() || "length".startsWith(prefix.toLowerCase(Locale.ROOT))) {
                items.add(new Item("length", "field", "int", 0));
            }
        }
        // 去重 + 排序：本类直接声明的排在继承来的前面，同分按名字不区分大小写
        LinkedHashMap<String, Item> uniq = new LinkedHashMap<>();
        for (Item it : items) {
            String k = it.kind() + "|" + it.label() + "|" + it.detail();
            uniq.putIfAbsent(k, it);
        }
        List<Item> list = new ArrayList<>(uniq.values());
        list.sort(Comparator.comparingInt((Item it) -> it.ownRank())
            .thenComparingInt(it -> switch (it.kind()) {
                case "method" -> 0; case "field" -> 1; default -> 2;
            })
            .thenComparing(it -> it.label().toLowerCase(Locale.ROOT))
            .thenComparing(Item::detail));
        int total = list.size();
        List<Map<String, Object>> maps = new ArrayList<>();
        for (int i = 0; i < list.size() && i < MAX_COMPLETE_ITEMS; i++) {
            Item it = list.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", it.label());
            m.put("kind", it.kind());
            m.put("detail", it.detail());
            maps.add(m);
        }
        List<String> notes = new ArrayList<>();
        if (pr.note() != null) notes.add(pr.note());
        if (total > MAX_COMPLETE_ITEMS) notes.add("共 " + total + " 个成员，按名字取了前 " + MAX_COMPLETE_ITEMS + " 个");
        out.put("ok", true);
        out.put("items", maps);
        out.put("total", total);
        out.put("dot", dot);
        out.put("from", ps);
        out.put("to", identEnd);
        out.put("prefix", prefix);
        out.put("receiver", receiverName);
        out.put("receiverType", type.toString());
        if (!notes.isEmpty()) out.put("notes", notes);
        out.put("ms", msSince(t0));
        return out;
    }

    /** 补全条目：ownRank=0 表示接收者类型自己声明的成员，排在继承来前面（排序用）。 */
    private record Item(String label, String kind, String detail, int ownRank) { }

    /**
     * 哨兵法插入后要不要在末尾补一个分号，让「e.」这种只敲到一半的语句不产生语法错误。
     * 表达式内部（括号/方括号还没闭合，或是逗号/右括号/运算符/点号后面接着写）不补；
     * 语句位置（e. 后面是换行+}、换行+下一句、或是文件结尾）补一个。
     */
    private static boolean needSentinelSemi(String text, int dot, int identEnd) {
        if (insideParensOrBrackets(text, dot)) return false;
        int i = identEnd;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        if (i >= text.length()) return true;
        char c = text.charAt(i);
        if (c == ';' || c == ',' || c == ')' || c == ']' || c == ':' || c == '.' || c == '?') return false;
        if ("+-*/%&|^!<>=~".indexOf(c) >= 0) return false;
        return true;   // 标识符/字面量/}/其它：按语句结束补分号，让后面的代码另起一句也能通过语法解析
    }

    /** 前缀 [0,pos) 里有没有未闭合的圆括号或方括号（跳过注释、字符串、字符与文本块）。 */
    private static boolean insideParensOrBrackets(String text, int pos) {
        int paren = 0, bracket = 0;
        int n = Math.min(pos, text.length());
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i), c2 = i + 1 < n ? text.charAt(i + 1) : '\0';
            if (c == '/' && c2 == '/') {
                int nl = text.indexOf('\n', i + 2);
                if (nl < 0 || nl >= n) break;
                i = nl;
            } else if (c == '/' && c2 == '*') {
                int end = text.indexOf("*/", i + 2);
                if (end < 0 || end >= n) break;
                i = end + 1;
            } else if (c == '"' && c2 == '"' && i + 2 < n && text.charAt(i + 2) == '"') {
                int end = text.indexOf("\"\"\"", i + 3);
                if (end < 0 || end >= n) break;
                i = end + 2;
            } else if (c == '"') {
                for (i++; i < n; i++) {
                    if (text.charAt(i) == '\\') { i++; continue; }
                    if (text.charAt(i) == '"') break;
                }
            } else if (c == '\'') {
                for (i++; i < n; i++) {
                    if (text.charAt(i) == '\\') { i++; continue; }
                    if (text.charAt(i) == '\'') break;
                }
            } else if (c == '(') paren++;
            else if (c == ')') paren = Math.max(0, paren - 1);
            else if (c == '[') bracket++;
            else if (c == ']') bracket = Math.max(0, bracket - 1);
        }
        return paren > 0 || bracket > 0;
    }

    private static boolean isThisOrSuper(ExpressionTree e) {
        if (e instanceof IdentifierTree it) {
            String n = it.getName().toString();
            return "this".equals(n) || "super".equals(n);
        }
        return false;
    }

    private static TypeMirror unwrap(TypeMirror t) {
        for (int i = 0; i < 4 && t != null; i++) {
            if (t instanceof TypeVariable tv) {
                TypeMirror up = tv.getUpperBound();
                if (up == null || up.getKind() == TypeKind.NULL) break;
                t = up;
            } else if (t instanceof WildcardType wt && wt.getExtendsBound() != null) {
                t = wt.getExtendsBound();
            } else break;
        }
        return t;
    }

    private static TypeElement asType(Element e) {
        return e instanceof TypeElement te ? te : null;
    }

    private static void collectPackage(PackageElement pkg, String prefix, List<Item> out,
                                       TypeElement here, Types types) {
        try {
            for (Element e : pkg.getEnclosedElements()) {
                if (!(e instanceof TypeElement te)) continue;
                if (!visibleFrom(te, here, types)) continue;
                String nm = te.getSimpleName().toString();
                if (!startsWithIgnoreCase(nm, prefix)) continue;
                String kind = typeKind(te);
                out.add(new Item(nm, kind, te.getQualifiedName().toString(), 1));
            }
        } catch (Exception ignore) { /* 包成员列不出来就少这一档，不抛给界面 */ }
    }

    private static void collectMembers(DeclaredType dt, TypeElement te, boolean typeAccess, String prefix,
                                       List<Item> out, TypeElement here, Session s) {
        List<? extends Element> members;
        try {
            members = s.elements.getAllMembers(te);
        } catch (Exception e) { return; }
        for (Element m : members) {
            ElementKind ek = m.getKind();
            if (ek == ElementKind.CONSTRUCTOR || ek == ElementKind.STATIC_INIT
                || ek == ElementKind.INSTANCE_INIT || ek == ElementKind.PACKAGE) continue;
            String nm = m.getSimpleName().toString();
            if (nm.isEmpty() || nm.startsWith("<")) continue;
            if (!startsWithIgnoreCase(nm, prefix)) continue;
            Set<Modifier> mods = m.getModifiers();
            if (typeAccess && !mods.contains(Modifier.STATIC)) continue;
            if (!visibleFrom(m, here, s.types)) continue;
            int own = m.getEnclosingElement() == te ? 0 : 1;
            if (m instanceof ExecutableElement ex) {
                if (ek != ElementKind.METHOD) continue;
                String detail = methodDetail(dt, ex, s);
                if (mods.contains(Modifier.STATIC)) detail = "static " + detail;
                out.add(new Item(nm, "method", detail, own));
            } else if (m instanceof VariableElement ve) {
                TypeMirror mt = ve.asType();
                try { mt = s.types.asMemberOf(dt, ve); } catch (Exception ignore) { }
                String detail = shortType(mt) + (mods.contains(Modifier.STATIC) ? " · static" : "");
                String kind = ek == ElementKind.ENUM_CONSTANT ? "field" : "field";
                out.add(new Item(nm, kind, detail, own));
            } else if (m instanceof TypeElement nte) {
                String kind = typeKind(nte);
                out.add(new Item(nm, kind, nte.getQualifiedName().toString(), own));
            }
        }
    }

    private static String methodDetail(DeclaredType dt, ExecutableElement ex, Session s) {
        List<? extends VariableElement> ps = ex.getParameters();
        List<? extends TypeMirror> ptypes = null;
        TypeMirror ret = ex.getReturnType();
        try {
            var mt = s.types.asMemberOf(dt, ex);
            if (mt instanceof javax.lang.model.type.ExecutableType et) {
                ptypes = et.getParameterTypes();
                ret = et.getReturnType();
            }
        } catch (Exception ignore) { /* 泛型代入失败就用声明本身那一份 */ }
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) sb.append(", ");
            TypeMirror tm = ptypes != null && i < ptypes.size() ? ptypes.get(i) : ps.get(i).asType();
            sb.append(shortType(tm));
            if (ex.isVarArgs() && i == ps.size() - 1 && sb.toString().endsWith("[]")) {
                sb.setLength(sb.length() - 2);
                sb.append("...");
            }
        }
        sb.append(")");
        if (ret.getKind() != TypeKind.VOID) sb.append(" : ").append(shortType(ret));
        return sb.toString();
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return prefix == null || prefix.isEmpty() || s.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT));
    }

    private static String typeKind(TypeElement te) {
        ElementKind k = te.getKind();
        return switch (k) {
            case INTERFACE -> "interface";
            case ENUM -> "enum";
            case ANNOTATION_TYPE -> "annotation";
            case RECORD -> "record";
            default -> "class";
        };
    }

    /** 成员对「当前正在编辑的类」是否可见：public 恒可见；private 仅同类/同顶层类；protected 同包或子类；包内私有同包。 */
    private static boolean visibleFrom(Element m, TypeElement here, Types types) {
        Set<Modifier> mods = m.getModifiers();
        if (mods.contains(Modifier.PUBLIC)) return true;
        if (here == null) return false;
        Element owner = m.getEnclosingElement();
        TypeElement ownerType = asType(owner);
        String herePkg = packageOf(here);
        if (mods.contains(Modifier.PRIVATE)) {
            if (ownerType == null) return false;
            return flatName(enclosingTop(ownerType)).equals(flatName(enclosingTop(here)));
        }
        boolean samePkg = Objects.equals(herePkg, packageOf(owner));
        if (samePkg) return true;
        if (ownerType == null) return false;
        if (mods.contains(Modifier.PROTECTED)) {
            return isSameOrSubtype(here, ownerType, types) || isEnclosedIn(here, ownerType);
        }
        return isEnclosedIn(here, ownerType);   // 包内私有：跨包只有嵌套在声明类里时可见
    }

    private static String packageOf(Element e) {
        Element cur = e;
        while (cur != null) {
            if (cur instanceof PackageElement pe) return pe.getQualifiedName().toString();
            cur = cur.getEnclosingElement();
        }
        return "";
    }

    private static TypeElement enclosingTop(TypeElement te) {
        Element cur = te;
        while (cur.getEnclosingElement() instanceof TypeElement p) cur = p;
        return cur instanceof TypeElement t ? t : te;
    }

    private static String flatName(Element e) {
        return e instanceof TypeElement te ? te.getQualifiedName().toString() : String.valueOf(e);
    }

    private static boolean isSameOrSubtype(TypeElement sub, TypeElement sup, Types types) {
        if (flatName(enclosingTop(sub)).equals(flatName(enclosingTop(sup)))) return true;
        try {
            return types != null
                && types.isSubtype(types.erasure(sub.asType()), types.erasure(sup.asType()));
        } catch (Exception e) { return false; }
    }

    private static boolean isEnclosedIn(Element inner, TypeElement outer) {
        Element cur = inner.getEnclosingElement();
        while (cur != null) {
            if (cur == outer || flatName(cur).equals(flatName(outer))) return true;
            cur = cur.getEnclosingElement();
        }
        return false;
    }

    private static String shortType(TypeMirror t) {
        if (t == null) return "?";
        return switch (t.getKind()) {
            case DECLARED -> {
                DeclaredType dt = (DeclaredType) t;
                Element e = dt.asElement();
                String n = e != null ? e.getSimpleName().toString() : dt.toString();
                if (dt.getTypeArguments().isEmpty()) yield n;
                StringBuilder sb = new StringBuilder(n).append('<');
                for (int i = 0; i < dt.getTypeArguments().size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(shortType(dt.getTypeArguments().get(i)));
                }
                yield sb.append('>').toString();
            }
            case ARRAY -> shortType(((ArrayType) t).getComponentType()) + "[]";
            case TYPEVAR -> ((TypeVariable) t).asElement().getSimpleName().toString();
            case WILDCARD -> {
                WildcardType w = (WildcardType) t;
                if (w.getExtendsBound() != null) yield "? extends " + shortType(w.getExtendsBound());
                if (w.getSuperBound() != null) yield "? super " + shortType(w.getSuperBound());
                yield "?";
            }
            default -> t.toString();
        };
    }

    // ================================================================ 对外入口：hover

    /**
     * 光标处标识符的语义信息：元素类型、签名、所属类、Javadoc。
     * offset 为字符下标；落在标识符右边一格（光标紧贴词尾）也算命中该词。
     */
    public static Map<String, Object> hover(String rawPath, String text, int offset, Path dataDir) {
        Map<String, Object> out = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        String baseErr = checkInput(rawPath, text);
        if (baseErr != null) { out.put("error", baseErr); return out; }
        Path target = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        if (!isJavaPath(target)) {
            out.put("ok", true); out.put("found", false); out.put("note", "悬停语义信息只对 .java 文件生效");
            out.put("ms", msSince(t0)); return out;
        }
        if (text.length() > MAX_SOURCE_CHARS) {
            out.put("ok", true); out.put("found", false); out.put("note", "文件太大，悬停语义信息先跳过");
            out.put("ms", msSince(t0)); return out;
        }
        int off = Math.max(0, Math.min(offset, text.length()));
        if (off == text.length() || !isIdentPart(text.charAt(off))) {
            if (off > 0 && isIdentPart(text.charAt(off - 1))) off--;
        }
        if (off >= text.length() || !isIdentPart(text.charAt(off))) {
            out.put("ok", true); out.put("found", false); out.put("ms", msSince(t0)); return out;
        }
        int ws = off, we = off;
        while (ws > 0 && isIdentPart(text.charAt(ws - 1))) ws--;
        while (we < text.length() && isIdentPart(text.charAt(we))) we++;
        String tok = text.substring(ws, we);

        Project pr = projectFor(target, dataDir);
        try {
            LOCK.lock();
            try {
                Session s = sessionFor(target, text, pr);
                return hoverFrom(out, s, pr, ws, we, tok, t0);
            } finally { LOCK.unlock(); }
        } catch (Throwable e) {
            log.debug("java/hover 分析失败 {}: {}", target, e.toString());
            out.put("error", "javac 悬停分析没跑成：" + rootMsg(e));
            out.put("ms", msSince(t0));
            return out;
        }
    }

    private static Map<String, Object> hoverFrom(Map<String, Object> out, Session s, Project pr,
                                                 int ws, int we, String tok, long t0) {
        var sp = s.trees.getSourcePositions();
        final TreePath[] best = {null};
        final long[] bestSpan = {Long.MAX_VALUE};
        new TreePathScanner<Void, Void>() {
            private void consider() {
                TreePath cur = getCurrentPath();
                if (cur == null) return;
                Tree tree = cur.getLeaf();
                long a = sp.getStartPosition(s.cu, tree), b = sp.getEndPosition(s.cu, tree);
                if (a >= 0 && b >= a && a <= ws && b >= we) {
                    long span = b - a;
                    if (span < bestSpan[0]) {
                        bestSpan[0] = span;
                        best[0] = cur;
                    }
                }
            }
            @Override public Void visitIdentifier(IdentifierTree n, Void p) { consider(); return super.visitIdentifier(n, p); }
            @Override public Void visitMemberSelect(MemberSelectTree n, Void p) { consider(); return super.visitMemberSelect(n, p); }
            @Override public Void visitMethodInvocation(MethodInvocationTree n, Void p) { consider(); return super.visitMethodInvocation(n, p); }
            @Override public Void visitParameterizedType(ParameterizedTypeTree n, Void p) { consider(); return super.visitParameterizedType(n, p); }
            @Override public Void visitNewClass(NewClassTree n, Void p) { consider(); return super.visitNewClass(n, p); }
            @Override public Void visitMemberReference(MemberReferenceTree n, Void p) { consider(); return super.visitMemberReference(n, p); }
            @Override public Void visitVariable(VariableTree n, Void p) { consider(); return super.visitVariable(n, p); }
            @Override public Void visitMethod(MethodTree n, Void p) { consider(); return super.visitMethod(n, p); }
        }.scan(s.cu, null);

        Element el = null;
        TreePath p = best[0];
        while (p != null && el == null) {
            try { el = s.trees.getElement(p); } catch (Exception ignore) { el = null; }
            p = p.getParentPath();
        }
        out.put("ok", true);
        out.put("token", tok);
        if (el == null) {
            out.put("found", false);
            if (s.analyzeError != null) out.put("note", "分析中断：" + rootMsg(s.analyzeError));
            out.put("ms", msSince(t0));
            return out;
        }
        out.put("found", true);
        out.put("kind", elementKindZh(el.getKind()));
        out.put("label", el.getSimpleName().toString());
        out.put("from", ws);
        out.put("to", we);
        String owner = ownerOf(el);
        if (!owner.isEmpty()) out.put("owner", owner);
        out.put("signature", elementSignature(el, s));
        try {
            String doc = s.elements.getDocComment(el);
            if (doc != null && !doc.isBlank()) {
                doc = cleanDoc(doc);
                if (doc.length() > MAX_DOC_CHARS) doc = doc.substring(0, MAX_DOC_CHARS) + "…";
                out.put("doc", doc);
            }
        } catch (Exception ignore) { /* 文档注释读不到不影响签名 */ }
        if (pr.note() != null) out.put("classpathNote", pr.note());
        out.put("ms", msSince(t0));
        return out;
    }

    private static String elementKindZh(ElementKind k) {
        return switch (k) {
            case METHOD -> "方法";
            case CONSTRUCTOR -> "构造方法";
            case FIELD -> "字段";
            case ENUM_CONSTANT -> "枚举常量";
            case PARAMETER -> "参数";
            case LOCAL_VARIABLE -> "局部变量";
            case CLASS -> "类";
            case INTERFACE -> "接口";
            case ENUM -> "枚举";
            case RECORD -> "记录类";
            case ANNOTATION_TYPE -> "注解";
            case TYPE_PARAMETER -> "类型参数";
            case PACKAGE -> "包";
            default -> k.name().toLowerCase(Locale.ROOT);
        };
    }

    private static String ownerOf(Element el) {
        Element cur = el.getEnclosingElement();
        while (cur != null) {
            if (cur instanceof TypeElement te) return te.getQualifiedName().toString();
            if (cur instanceof PackageElement pe) return pe.getQualifiedName().toString();
            cur = cur.getEnclosingElement();
        }
        return "";
    }

    private static String elementSignature(Element el, Session s) {
        if (el instanceof ExecutableElement ex) {
            StringBuilder sb = new StringBuilder();
            if (ex.getKind() == ElementKind.CONSTRUCTOR) {
                sb.append(shortType(ex.getEnclosingElement().asType()));
            } else {
                TypeMirror ret = ex.getReturnType();
                if (ret.getKind() != TypeKind.VOID) sb.append(shortType(ret)).append(' ');
                sb.append(ex.getSimpleName());
            }
            sb.append('(');
            List<? extends VariableElement> ps = ex.getParameters();
            for (int i = 0; i < ps.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(shortType(ps.get(i).asType()));
                if (ex.isVarArgs() && i == ps.size() - 1 && sb.toString().endsWith("[]")) {
                    sb.setLength(sb.length() - 2);
                    sb.append("...");
                }
            }
            sb.append(')');
            List<? extends TypeMirror> th = ex.getThrownTypes();
            if (!th.isEmpty()) {
                sb.append(" throws ");
                for (int i = 0; i < th.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(shortType(th.get(i)));
                }
            }
            return sb.toString();
        }
        if (el instanceof VariableElement ve) {
            return shortType(ve.asType()) + " " + ve.getSimpleName();
        }
        if (el instanceof TypeElement te) {
            String kw = switch (te.getKind()) {
                case INTERFACE -> "interface ";
                case ENUM -> "enum ";
                case RECORD -> "record ";
                case ANNOTATION_TYPE -> "@interface ";
                default -> "class ";
            };
            return kw + te.getQualifiedName();
        }
        return el.getSimpleName().toString();
    }

    private static String cleanDoc(String doc) {
        String[] lines = doc.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (String ln : lines) {
            String t = ln.trim();
            if (t.startsWith("*")) t = t.substring(1).trim();
            if (t.startsWith("@")) break;   // 到 @param/@return 这些标签之前就够悬停看了
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
    }

    // ================================================================ 公共工具

    private static String checkInput(String rawPath, String text) {
        if (rawPath == null || rawPath.isBlank()) return "path 不能为空";
        if (text == null) return "text 不能为空（语义分析用的是编辑器里这一份正文，不读盘）";
        try { Path.of(rawPath.trim()); } catch (Exception e) { return "路径不合法: " + rawPath; }
        return null;
    }

    private static boolean isJavaPath(Path p) {
        String n = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".java");
    }

    private static boolean isIdentPart(char c) {
        return Character.isJavaIdentifierPart(c);
    }

    private static long msSince(long t0) {
        return (System.nanoTime() - t0) / 1_000_000L;
    }

    private static String rootMsg(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        String m = cur.getMessage();
        return m == null || m.isBlank() ? cur.getClass().getSimpleName() : m;
    }

    /** 每行起始字符下标（0 基），配合 lineAt/colAt 把偏移换成 1 基行列。 */
    private static int[] lineStarts(String text) {
        List<Integer> xs = new ArrayList<>();
        xs.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') xs.add(i + 1);
        }
        int[] a = new int[xs.size()];
        for (int i = 0; i < a.length; i++) a[i] = xs.get(i);
        return a;
    }

    private static int lineAt(int[] starts, int pos) {
        int lo = 0, hi = starts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= pos) lo = mid; else hi = mid - 1;
        }
        return lo + 1;
    }

    private static int colAt(int[] starts, int pos) {
        int ln = lineAt(starts, pos);
        return pos - starts[ln - 1] + 1;
    }

    private static int diagStart(Diagnostic<?> d, int[] starts, int len) {
        long p = d.getStartPosition();
        if (p < 0) p = d.getPosition();
        if (p >= 0 && p <= len) return (int) p;
        int line = (int) Math.max(1, d.getLineNumber());
        int col = (int) Math.max(1, d.getColumnNumber());
        if (line - 1 < starts.length) return Math.min(len, starts[line - 1] + col - 1);
        return 0;
    }

    private static int diagEnd(Diagnostic<?> d, int[] starts, int len, int from) {
        long e = d.getEndPosition();
        if (e < 0) e = d.getPosition();
        if (e < 0) e = from;
        int to = (int) Math.min(len, Math.max(from + 1, e));
        return Math.max(from, Math.min(len, to));
    }
}
