package com.agenthub.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * .class 文件的只读反编译（第五十七批）：文件树/搜索里点开 .class，编辑器里直接看到重建的 Java 源码。
 *
 * <p>引擎两档，<b>全部进程内</b>（不起任何子进程、不经过任何 shell）：
 * <ul>
 * <li><b>fernflower</b>——Fernflower 系反编译 jar（IDEA Community 自带的
 * {@code plugins/java-decompiler/lib/java-decompiler.jar}，Apache-2.0，在项目的许可证白名单内），
 * 用 URLClassLoader 进程内调它的 {@code ConsoleDecompiler.main}（官方入口，字节码里没有 System.exit，
 * 不会带走平台 JVM）。jar 路径可配（{@code decompile.tool-jar}），不配就按常见安装位自动探测——
 * 只找本机盘，不联网、不下载。</li>
 * <li><b>javap</b>——JDK 自带的 {@code java.util.spi.ToolProvider} 进程内跑 {@code javap -p -c}，
 * 字节码档，永远可用（给的是助记符不是源码，界面要如实念「字节码档」）。</li>
 * </ul>
 *
 * <p>边界（不可让）：
 * <ol>
 * <li>判定不只看后缀：文件头必须是 {@code CA FE BA BE} 才走反编译（后缀 .class 而内容不是字节码的照旧按原路处理）；</li>
 * <li><b>在线反编译刻意不做</b>——公司代码出机器，违背平台「不外发」的底线；</li>
 * <li>产物按 路径哈希+mtime+size+engine 缓存在 {@code runtime/data/decompiled/}（已在 purge 围栏内），
 * 同一个 class 第二次打开零成本；盘上一变键就换新；</li>
 * <li>编辑器侧只读、{@code /api/fs/save} 对 .class 一律拒写——把文本写回字节码文件就是一次文件破坏；</li>
 * <li>读取围栏沿用 {@link FsBrowser#refuse}：.git 内部、平台配置目录、凭据文件照旧不碰。</li>
 * </ol>
 */
public final class Decompiler {
    private static final Logger log = LoggerFactory.getLogger(Decompiler.class);

    private Decompiler() {}

    /** 产物文本的字符上限：超过截断并如实说明（正常单类反编译在几十 KB 量级，这档只拦极端产物）。 */
    static final int MAX_OUTPUT_CHARS = 4_000_000;
    /** 反编译 jar 的大小上限（MB）：正规 jar 在几 MB 量级，这一档只拦「把别的东西指进来」。 */
    static final long TOOL_JAR_MAX_MB = 64;

    // ===== 引擎探测（只找本机盘，进程内记一份，不重复扫） =====

    private static volatile Path probedToolJar;
    private static volatile boolean toolJarProbed;

    /**
     * Fernflower 系反编译 jar 的落点：配置指了就用配置的（不在则如实报，不悄悄换）；
     * 没配就按常见安装位探测（JetBrains 一级目录下任意 IntelliJ IDEA*，C/D/E 盘的两种 Program Files）。
     * 探测结果进程内记一份；找不到回 null——调用方按引擎档如实说话，绝不猜一个。
     */
    public static Path toolJar(String configured) {
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.trim());
            return Files.isRegularFile(p) ? p : null;
        }
        if (toolJarProbed) return probedToolJar;
        Path found = probeToolJar();
        probedToolJar = found;
        toolJarProbed = true;
        if (found != null) log.info("反编译引擎 jar 自动探测到：{}", found);
        else log.info("没探测到 Fernflower 系反编译 jar（JetBrains 目录下没有），.class 反编译退回 javap 字节码档");
        return found;
    }

    private static Path probeToolJar() {
        for (String drive : new String[] {"C:", "D:", "E:"}) {
            for (String pfn : new String[] {"Program Files", "Program Files (x86)"}) {
                Path jet = Path.of(drive + "\\" + pfn + "\\JetBrains");
                if (!Files.isDirectory(jet)) continue;
                try (var s = Files.newDirectoryStream(jet)) {
                    List<Path> ideas = new ArrayList<>();
                    for (Path idea : s) {
                        String nm = idea.getFileName().toString();
                        if (nm.startsWith("IntelliJ IDEA")) ideas.add(idea);
                    }
                    ideas.sort(java.util.Comparator.comparing((Path p) -> p.getFileName().toString(),
                        String.CASE_INSENSITIVE_ORDER).reversed());   // 多版本取名字最大的那家（2025.2 > 2025.1）
                    for (Path idea : ideas) {
                        Path jar = idea.resolve("plugins\\java-decompiler\\lib\\java-decompiler.jar");
                        if (Files.isRegularFile(jar)) return jar;
                    }
                } catch (IOException ignore) {
                    // 这个盘根没有 JetBrains 或读不动：换下一个盘根继续
                }
            }
        }
        return null;
    }

    // ===== 判定 =====

    /** 文件头是不是 Java class 的魔数 CA FE BA BE（判定只认字节，不只认后缀）。 */
    public static boolean isClassBytes(byte[] head) {
        return head != null && head.length >= 4
            && (head[0] & 0xFF) == 0xCA && (head[1] & 0xFF) == 0xFE
            && (head[2] & 0xFF) == 0xBA && (head[3] & 0xFF) == 0xBE;
    }

    /** 名字是不是 .class（保存闸用：文本一律不许写进这个名字里）。 */
    public static boolean isClassPath(Path p) {
        String nm = p == null || p.getFileName() == null ? "" : p.getFileName().toString();
        return nm.toLowerCase(Locale.ROOT).endsWith(".class");
    }

    // ===== 主入口 =====

    /**
     * 反编译一个 .class 文件，返回与 {@code /api/fs/read} 同形的载荷：
     * {@code content / engine / engineNote / decompiled:true / editable:false / mtime / size / note / notes}。
     * 出错时回 {@code error}（调用方并进自己的话里，不让用户只看到「二进制」三个字）。
     *
     * @param engine   auto / fernflower / javap（auto＝jar 找得到就用它，否则 javap）
     * @param cacheDir 产物缓存目录（runtime/data/decompiled），不存在会建
     * @param fenced   读取围栏（与 /api/fs/read 同一份）：.git 内部、平台配置、凭据文件照旧不碰
     */
    public static Map<String, Object> decompile(Path abs, String engine, String toolJarCfg, Path cacheDir,
                                                List<Path> fenced) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (abs == null) { out.put("error", "路径不能为空"); return out; }
        String why = FsBrowser.refuse(abs, fenced);
        if (why != null) { out.put("error", why); out.put("refused", true); return out; }
        if (!Files.isRegularFile(abs)) { out.put("error", "文件不存在: " + abs); return out; }
        long mtime, size;
        byte[] head;
        try {
            mtime = Files.getLastModifiedTime(abs).toMillis();
            size = Files.size(abs);
            try (var in = Files.newInputStream(abs)) {
                head = in.readNBytes(4);
            }
        } catch (IOException e) {
            out.put("error", "读不到文件（" + e.getMessage() + "）"); return out;
        }
        if (!isClassBytes(head)) {
            out.put("error", "这个文件不是 Java 字节码（文件头不是 CA FE BA BE），不走反编译。");
            return out;
        }
        String eng = resolveEngine(engine, toolJarCfg);
        if (eng == null) {
            out.put("error", "没找到 Fernflower 系反编译 jar（config 的 decompile.tool-jar 可以指一个，"
                + "或把 engine 设为 javap 用字节码档）");
            return out;
        }

        // 缓存：键＝路径哈希 + mtime + size + engine。盘上一变键就换新；命中就直接回。
        // 目录在最前面建： Fernflower 的临时目录也落在这里，首次调用时它还不存在（实测踩过：临时目录建不出来）。
        try {
            Files.createDirectories(cacheDir);
        } catch (IOException e) {
            out.put("error", "反编译缓存目录建不出来（" + e.getMessage() + "）");
            return out;
        }
        String key = sha16(abs.toString()) + "-" + mtime + "-" + size + "-" + eng;
        Path cached = cacheDir.resolve(key + ".java");
        if (Files.isRegularFile(cached)) {
            try {
                String text = limit(Files.readString(cached, StandardCharsets.UTF_8), out);
                fill(out, abs, eng, toolJarCfg, text, mtime, size, true);
                return out;
            } catch (IOException e) {
                log.warn("反编译缓存 {} 读不出来（{}），现算一遍", cached, e.toString());
            }
        }

        String text;
        if ("fernflower".equals(eng)) text = runFernflower(abs, toolJarCfg, cacheDir, key, out);
        else text = runJavap(abs, out);
        if (text == null) return out;                     // 引擎侧已把原因写进 out
        text = limit(text, out);
        try {
            Files.createDirectories(cacheDir);
            Files.writeString(cached, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            out.put("note", "反编译产物没能进缓存（" + e.getMessage() + "）：这次能看，下次要重算");
        }
        fill(out, abs, eng, toolJarCfg, text, mtime, size, false);
        return out;
    }

    private static void fill(Map<String, Object> out, Path abs, String eng, String toolJarCfg,
                             String text, long mtime, long size, boolean cached) {
        out.put("path", abs.toString());
        out.put("name", abs.getFileName().toString());
        out.put("decompiled", true);
        out.put("editable", false);
        out.put("engine", eng);
        out.put("engineNote", "fernflower".equals(eng)
            ? "Fernflower 系（" + toolJar(toolJarCfg) + "）"
            : "javap -p -c（平台自带 JDK，字节码档）");
        out.put("content", text);
        out.put("chars", text.length());
        out.put("mtime", mtime);
        out.put("size", size);
        out.put("cached", cached);
        out.put("charset", "UTF-8");
        out.put("eol", "LF");
        String nm = abs.getFileName().toString();
        String base = nm.endsWith(".class") ? nm.substring(0, nm.length() - 6) : nm;
        out.put("note", "反编译产物 · 只读（引擎 " + eng + "）。这不是源码，由字节码重建——保存被禁用，"
            + "改动请回到 .java 源码。内部类在旁边的 " + base + "$XXX.class 里。");
        List<String> notes = new ArrayList<>();
        notes.add("缓存：" + (cached ? "命中（同 mtime+size+engine 算过）" : "本次现算，已落盘"));
        out.put("notes", notes);
    }

    private static String resolveEngine(String engine, String toolJarCfg) {
        String e = engine == null || engine.isBlank() ? "auto" : engine.strip().toLowerCase(Locale.ROOT);
        if (e.equals("javap")) return "javap";
        if (e.equals("fernflower")) return toolJar(toolJarCfg) != null ? "fernflower" : null;
        return toolJar(toolJarCfg) != null ? "fernflower" : "javap";   // auto
    }

    // ===== 引擎一：Fernflower 系（进程内 ConsoleDecompiler.main） =====

    /** 引擎 jar 的类加载器按 jar 路径各存一份：同一个 jar 反编译几十个类只加载一次（进程内的红利）。 */
    private static final Map<String, URLClassLoader> LOADERS = new ConcurrentHashMap<>();

    /**
     * 进程内调 {@code ConsoleDecompiler.main(String[]{class 文件, 输出目录})}：它把产物<b>写进目标目录</b>
     * （同名 .java），不吐 stdout——所以先给它一个临时目录，跑完读回来、挪进正式缓存名，临时目录随手清。
     * 字节码里没有 System.exit（javap -c 查过），不会把平台 JVM 带走；异常经 InvocationTargetException 收敛。
     * 一个 .class 正常产一份；带内部类时可能多份 .java，取正文最长的那份当主产物。
     */
    private static String runFernflower(Path abs, String toolJarCfg, Path cacheDir, String key, Map<String, Object> out) {
        Path jar = toolJar(toolJarCfg);
        if (jar == null) { out.put("error", "反编译 jar 不可用"); return null; }
        try {
            if (!jar.toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                throw new IllegalArgumentException("反编译工具不是 .jar 文件");
            if (Files.size(jar) > TOOL_JAR_MAX_MB * 1024L * 1024L)
                throw new IllegalArgumentException("反编译工具 jar 超过 " + TOOL_JAR_MAX_MB + "MB 上限，不加载");
        } catch (IOException e) {
            out.put("error", "反编译 jar 读不到（" + e.getMessage() + "）");
            return null;
        } catch (IllegalArgumentException e) {
            out.put("error", e.getMessage());
            return null;
        }
        Path tmp;
        try {
            tmp = Files.createTempDirectory(cacheDir, "ff-");
        } catch (IOException e) {
            out.put("error", "临时目录建不出来（" + e.getMessage() + "）");
            return null;
        }
        try {
            URLClassLoader cl = LOADERS.computeIfAbsent(jar.toAbsolutePath().normalize().toString(), j -> {
                try { return new URLClassLoader(new URL[] {Path.of(j).toUri().toURL()}, Decompiler.class.getClassLoader()); }
                catch (Exception e) { throw new IllegalStateException(e.getMessage(), e); }
            });
            Class<?> main = Class.forName("org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler", true, cl);
            main.getMethod("main", String[].class).invoke(null, (Object) new String[] {abs.toString(), tmp.toString()});
            // 产物按源文件名落盘：PathKey.class → tmp/PathKey.java
            Path produced = tmp.resolve(stripClass(abs.getFileName().toString()) + ".java");
            if (!Files.isRegularFile(produced)) {
                // 带内部类时可能多出几份 .java：取正文最长的那份当主产物
                Path best = null;
                try (var s = Files.list(tmp)) {
                    for (Path f : s.filter(x -> x.toString().endsWith(".java")).toList()) {
                        if (best == null || sizeOf(best) < sizeOf(f)) best = f;
                    }
                }
                if (best == null) {
                    out.put("error", "反编译引擎跑完了但没有产出 .java（文件可能不是标准 class）");
                    return null;
                }
                produced = best;
            }
            String text = Files.readString(produced, StandardCharsets.UTF_8);
            Files.createDirectories(cacheDir);
            Files.move(produced, cacheDir.resolve(key + ".java"), StandardCopyOption.REPLACE_EXISTING);
            log.info("反编译 {} → {} 字符（{}，进程内）", abs.getFileName(), text.length(), jar.getFileName());
            return text;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable c = e.getCause();
            String msg = c == null ? "异常" : c.getClass().getSimpleName() + " " + c.getMessage();
            out.put("error", "反编译引擎抛了 " + clip(msg));
            return null;
        } catch (java.lang.ClassNotFoundException e) {
            out.put("error", "这个反编译 jar 里没有 ConsoleDecompiler 入口（不是 IDEA 系的 jar？）");
            return null;
        } catch (Exception e) {
            out.put("error", "反编译引擎没跑成：" + e.getClass().getSimpleName() + " " + e.getMessage());
            return null;
        } finally {
            cleanDir(tmp);
        }
    }

    // ===== 引擎二：javap（ToolProvider 进程内） =====

    private static String runJavap(Path abs, Map<String, Object> out) {
        java.util.spi.ToolProvider javap = java.util.spi.ToolProvider.findFirst("javap").orElse(null);
        if (javap == null) {
            out.put("error", "这个 JDK 里没有 javap 工具（jdk.jdeps 模块缺失），字节码档不可用");
            return null;
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw, true);
        int rc = javap.run(pw, pw, "-p", "-c", abs.toString());
        String text = sw.toString();
        if (rc != 0) {
            out.put("error", "javap 退出码 " + rc + "：" + clip(text));
            return null;
        }
        if (text.isBlank()) {
            out.put("error", "javap 没有输出（这个文件可能不是标准 class）");
            return null;
        }
        return text;
    }

    // ===== 小工具 =====

    private static String limit(String text, Map<String, Object> out) {
        if (text.length() <= MAX_OUTPUT_CHARS) return text;
        out.put("truncated", true);
        out.put("note", "反编译产物超过 " + (MAX_OUTPUT_CHARS / 1_000_000)
            + "M 字符，只带前面一段（完整产物在缓存目录里）");
        return text.substring(0, MAX_OUTPUT_CHARS) + "\n\n// …[产物超长已截断]";
    }

    private static long sizeOf(Path p) {
        try { return Files.size(p); } catch (Exception e) { return -1; }
    }

    private static void cleanDir(Path dir) {
        try (var s = Files.list(dir)) {
            for (Path f : s.toList()) {
                try { Files.deleteIfExists(f); } catch (Exception ignore) { }
            }
            Files.deleteIfExists(dir);
        } catch (Exception ignore) {
            // 临时目录清不干净只是留个空壳，不影响正确性
        }
    }

    private static String stripClass(String name) {
        return name.endsWith(".class") ? name.substring(0, name.length() - 6) : name;
    }

    private static String clip(String s) {
        String t = s == null ? "" : s.strip();
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }

    /** 路径的 SHA-256 前 16 位（缓存文件名用：路径不同键不同，文件名里不放分隔符）。 */
    /** jar 条目提取的镜像目录名也要用哈希（JarLens）：开放成 public，别复制第二份实现。 */
    public static String sha16(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
