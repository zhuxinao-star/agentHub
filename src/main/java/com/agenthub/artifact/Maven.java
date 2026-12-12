package com.agenthub.artifact;

import com.agenthub.core.ProcOut;
import com.agenthub.core.ProcTree;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 目录树里 pom.xml 那一行的「跑 Maven」：解析这台电脑自己的 mvn 与 JDK、把白名单里的目标拼成一条命令、起子进程跑完把原话交回界面。
 *
 * <p>工具链只用<b>系统环境</b>，不碰平台自带的那一套：平台为了自己能跑在 21 上会带一份 maven、一份 JDK，
 * 但那套与用户平时在终端里用的不是一回事——老项目要 JDK 8、settings.xml 里配着私服与凭据、本地仓库也不是同一个；
 * 拿平台那套去编译老项目，只会多出一堆离题的报错。所以：
 * <pre>
 *   mvn : 系统 PATH 上的 mvn.cmd / mvn（与在终端里敲 mvn 是同一把）
 *         不读 AH_MVN / AH_TOOLS，也不去 &lt;运行根&gt;\tools 找
 *   JDK : 系统环境变量 JAVA_HOME（要有 bin\javac.exe）→ PATH 上那个 java 反推出来的 JDK
 *         不读 AH_JDK，也不拿平台自己那个 JVM（java.home）顶替
 * </pre>
 *
 * <p>settings.xml 同样不干预：命令里不带 {@code -s}，由 maven 按它自己的默认位置（~/.m2/settings.xml）去找，
 * 与用户在终端里敲 mvn 用的是同一份。私服与凭据都留在那一份里，平台不复制、不覆盖。
 *
 * <p>这套环境从注册表里读（用户级 HKCU\Environment → 机器级 HKLM\...\Environment），不是 {@code System.getenv}：
 * 服务是 deploy/bin/start.bat 拉起来的，而 _env.bat 为了让平台自己跑在 21 上会把 JAVA_HOME 改写成平台那把，
 * 启动脚本里的 set 全部被服务继承——读进程环境等于又把平台工具链拿回来了，正是要避开的那个坑。
 *
 * <p>为什么仍然显式给 JAVA_HOME：mvn.cmd 只认 JAVA_HOME。这里注入的就是上面解析出来的<b>系统那一把</b>，
 * 保证「面板上念的」与「子进程实际用的」是同一个；面板上恒显是哪一把，个别工程要换就在面板里填，只影响这一次。
 *
 * <p>安全边界：目标只认白名单（clean/compile/package/install…），不收自由参数；路径必须是叫 pom.xml 的文件。
 * 这个端点因此不可能被用来跑任意命令。真要传别的参数，自己去终端跑 mvn，平台不替你拼命令行。
 *
 * <p>取消：每一次运行用一个 runId 在 {@link #RUNS} 里登记 {@link ProcTree}，取消＝整棵树收掉（mvn.cmd 是 cmd.exe 包的，
 * 只杀包装层会把真正的 java 留在机器上——这是第四十批踩过的同一个坑）。
 */
public final class Maven {

    /** 一次运行最多跑多久（秒）；超时连整棵树一起收，并把「超时」原话交回界面。 */
    public static final int DEFAULT_TIMEOUT_SEC = 600;
    /** 交给界面的输出字符上限：只留尾部（BUILD FAILURE 与它上面的根因都在尾巴上）。 */
    private static final int OUT_KEEP_CHARS = 200_000;
    /** 管道最多收多少字节：再往后的直接丢弃，但要读空——不读会把子进程写满管道顶死。 */
    private static final int OUT_READ_BYTES = 8 * 1024 * 1024;

    /** 一条记录：这次运行登记的进程树（取消用）＋ 有没有人点过取消。 */
    private static final Map<String, ProcTree> RUNS = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> CANCELED = new ConcurrentHashMap<>();

    private Maven() { }

    /** 面板上的一个目标：id 原样进命令行，label/desc 只给界面念。 */
    public record Goal(String id, String label, String desc) { }

    /** 工具链里的一项：路径 + 它是从哪条规则找到的（界面要能一眼看出「为什么是这一把」）。 */
    public record Tool(String path, String source) { }

    /** 面板要念的东西；settings 不在里面——平台不指定 -s，这件事没有「值」可回。 */
    public record Info(String pom, String projectDir, Tool mvn, Tool javaHome,
                       boolean hasJavac, String note, List<Goal> goals, int timeoutSec) { }

    public record Run(boolean ok, boolean canceled, boolean timeout, int exit, String command,
                      String out, String err, long ms, String note) { }

    /** 白名单：全是单目标，可以叠加（clean + install 就是 mvn clean install）。顺序由界面点的顺序决定。 */
    private static final List<Goal> GOALS = List.of(
        new Goal("clean", "clean", "删掉 target/ 下上一次的编译产物"),
        new Goal("validate", "validate", "只校验 pom 与目录结构，不编译"),
        new Goal("compile", "compile", "编译主代码到 target/classes"),
        new Goal("test", "test", "编译并跑单元测试（surefire）"),
        new Goal("package", "package", "打成 jar / war，产物落在 target/"),
        new Goal("verify", "verify", "跑集成测试与打包校验"),
        new Goal("install", "install", "打包并装进本地仓库（~/.m2），别的模块才依赖得到"),
        new Goal("deploy", "deploy", "上传到远端仓库（会推出去，要仓库凭据）"),
        new Goal("dependency:tree", "dependency:tree", "打印依赖树"),
        new Goal("dependency:resolve", "dependency:resolve", "只把依赖下到本地仓库"));

    /** 目标白名单：界面传上来的每个 id 都必须在里面，否则整次拒绝（不猜、不纠正）。 */
    public static List<Goal> goals() { return GOALS; }

    private static Goal goalOf(String id) {
        for (Goal g : GOALS) if (g.id().equalsIgnoreCase(id)) return g;
        return null;
    }

    // ---------------------------------------------------------------- 工具链解析（只用系统环境）

    private static boolean isWin() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * PATH 上按顺序找第一个真实存在的文件：与 where 一样，先命中的就是用终端敲到时的那一个。
     * 目录两头的引号先剥掉（注册表里的 PATH 常有人写成 "D:\xxx\bin";...），空格不算错。
     */
    private static String onPath(String pathEnv, List<String> names) {
        if (pathEnv == null || pathEnv.isBlank()) return null;
        for (String raw : pathEnv.split(File.pathSeparator)) {
            String dir = raw == null ? "" : raw.trim();
            if (dir.length() > 1 && dir.startsWith("\"") && dir.endsWith("\"")) dir = dir.substring(1, dir.length() - 1);
            if (dir.isBlank()) continue;
            for (String n : names) {
                Path p;
                try { p = Path.of(dir).resolve(n); } catch (Exception badDir) { continue; }
                if (Files.isRegularFile(p)) return p.toString();
            }
        }
        return null;
    }

    // ---- 系统的两份环境：注册表 ----
    // 为什么不能读 System.getenv：服务是被 deploy/bin/start.bat 拉起来的，而 _env.bat 为了让平台自己跑在 21 上，
    // 会把 JAVA_HOME 改写为平台自带那把再启动——启动脚本里的 set 全部被服务继承，于是 getenv("JAVA_HOME")
    // 念出来的正是用户要避开的那一套。新开一个终端看到的环境只存在于注册表里：
    //   用户级 HKCU\Environment 优先，机器级 HKLM\...\Environment 兜底；PATH 是「机器级在前、用户级在后」。
    // 不拉 powershell（本机策略会拒），reg.exe 是系统自带，一次读整块、60 秒内复用。

    private static final String REG_USER = "HKCU\\Environment";
    private static final String REG_MACHINE = "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment";
    private static final long REG_TTL_MS = 60_000;
    private static final Pattern REG_LINE =
        Pattern.compile("^\\s+(\\S+)\\s+(REG_SZ|REG_EXPAND_SZ|REG_MULTI_SZ)(?:\\s+(.*))?$");
    private static final Map<String, Block> REG_BLOCKS = new ConcurrentHashMap<>();

    /** 一块注册表环境：ok=false 表示这块没读到（没有 reg.exe / 被策略拒 / 超时），与「读到了但这项没设」是两回事。 */
    private static final class Block {
        final boolean ok;
        final long at;
        final Map<String, String> values;   // 键一律小写：注册表的环境变量名大小写不敏感
        Block(boolean ok, long at, Map<String, String> values) {
            this.ok = ok; this.at = at; this.values = values;
        }
    }

    /** 这一项在系统环境里的值（已展开 %VAR%）；null＝两边都没设。 */
    private record Reg(boolean ok, String value) { }

    /** 解析出来的系统环境：PATH 与 JAVA_HOME，以及它们是不是从注册表读到的。 */
    private record SysEnv(String path, String javaHome, boolean fromRegistry) { }

    private static Block regBlock(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        Block hit = REG_BLOCKS.get(k);
        if (hit != null && now - hit.at < REG_TTL_MS) return hit;
        Block fresh = regBlockRun(key, now);
        REG_BLOCKS.put(k, fresh);
        return fresh;
    }

    private static Block regBlockRun(String key, long now) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("reg.exe", "query", key);
            pb.redirectErrorStream(true);
            p = pb.start();
            byte[] raw = p.getInputStream().readAllBytes();
            if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); return new Block(false, now, Map.of()); }
            if (p.exitValue() != 0) return new Block(false, now, Map.of());
            Map<String, String> vals = new java.util.HashMap<>();
            for (String line : ProcOut.decode(raw).split("\\R")) {
                Matcher m = REG_LINE.matcher(line);
                if (m.matches()) vals.put(m.group(1).toLowerCase(Locale.ROOT), m.group(3) == null ? "" : m.group(3).trim());
            }
            return new Block(true, now, vals);
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return new Block(false, now, Map.of());
        }
    }

    /** 用户级优先、机器级兜底。 */
    private static Reg sysVar(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        Block u = regBlock(REG_USER), m = regBlock(REG_MACHINE);
        if (!u.ok && !m.ok) return new Reg(false, null);
        String v = u.ok ? u.values.get(n) : null;
        if (v == null && m.ok) v = m.values.get(n);
        return new Reg(true, v == null || v.isBlank() ? null : expand(v, 2));
    }

    /** PATH 不是覆盖关系：机器级在前、用户级在后，与新开一个终端看到的顺序一致。 */
    private static Reg sysPathVar() {
        Block u = regBlock(REG_USER), m = regBlock(REG_MACHINE);
        if (!u.ok && !m.ok) return new Reg(false, null);
        String mp = m.ok ? m.values.get("path") : null;
        String up = u.ok ? u.values.get("path") : null;
        StringBuilder sb = new StringBuilder();
        if (mp != null && !mp.isBlank()) sb.append(expand(mp, 2));
        if (up != null && !up.isBlank()) {
            if (sb.length() > 0) sb.append(File.pathSeparator);
            sb.append(expand(up, 2));
        }
        return new Reg(true, sb.length() == 0 ? null : sb.toString());
    }

    /**
     * 展开 %JAVA_HOME% 这种写法，值也必须取自注册表那套：用进程环境展开会把平台 JDK 重新塞回 PATH，
     * 等于绕一圈又用上了要避开的那套。展开不了就原样留着（与新终端里看到的一样）。
     */
    private static String expand(String s, int depth) {
        if (s == null || depth <= 0 || s.indexOf('%') < 0) return s;
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            int a = s.indexOf('%', i);
            int b = a < 0 ? -1 : s.indexOf('%', a + 1);
            if (a < 0 || b < 0) { out.append(s, i, s.length()); break; }
            out.append(s, i, a);
            String name = s.substring(a + 1, b);
            String v = name.isBlank() ? null : rawVar(name);
            out.append(v == null ? s.substring(a, b + 1) : expand(v, depth - 1));
            i = b + 1;
        }
        return out.toString();
    }

    /** 未展开的原始值：注册表（用户→机器），再退回进程环境（APPDATA 这类两边都有的系统变量）。 */
    private static String rawVar(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        Block u = regBlock(REG_USER), m = regBlock(REG_MACHINE);
        String v = u.ok ? u.values.get(n) : null;
        if (v == null && m.ok) v = m.values.get(n);
        if (v == null) v = System.getenv(name);
        return v;
    }

    /** 系统环境快照；非 Windows 或注册表整块都读不到时，退回服务进程自己的环境并在 source 里说明。 */
    private static SysEnv sysEnv() {
        if (isWin()) {
            Reg p = sysPathVar(), jh = sysVar("JAVA_HOME");
            if (p.ok() || jh.ok()) return new SysEnv(p.value(), jh.value(), true);
        }
        return new SysEnv(System.getenv("PATH"), System.getenv("JAVA_HOME"), false);
    }

    /** 系统 PATH 上的 mvn：不读 AH_MVN、不去平台工具链目录找。 */
    private static Tool resolveMvn(SysEnv env) {
        String p = onPath(env.path(), isWin() ? List.of("mvn.cmd", "mvn.bat", "mvn.exe", "mvn") : List.of("mvn"));
        if (p != null) return new Tool(p, env.fromRegistry()
            ? "系统 PATH 上找到的（注册表里那份，与在终端里敲 mvn 是同一把）"
            : "系统 PATH 上找到的（注册表读不到，用的是服务进程的 PATH）");
        return new Tool(null, env.fromRegistry() ? "系统 PATH 上没有" : "系统 PATH 上没有（注册表读不到，这一份来自服务进程）");
    }

    private static boolean hasJavac(Path jdk) {
        if (jdk == null) return false;
        for (String n : List.of("javac.exe", "javac")) {
            if (Files.isRegularFile(jdk.resolve("bin").resolve(n))) return true;
        }
        return false;
    }

    private static boolean hasJava(Path jdk) {
        if (jdk == null) return false;
        for (String n : List.of("java.exe", "java")) {
            if (Files.isRegularFile(jdk.resolve("bin").resolve(n))) return true;
        }
        return false;
    }

    /**
     * 系统 JDK：JAVA_HOME（要有 javac）→ PATH 上那个 java 往上两级反推的 JDK。
     * 不读 AH_JDK，也不拿平台自己那个 JVM 顶替——平台跑在 21 上，老工程按它编译只会离题。
     */
    private static Tool resolveJdk(SysEnv env) {
        String jh = env.javaHome();
        if (jh != null && !jh.isBlank() && hasJavac(safeJdk(jh)))
            return new Tool(jh, env.fromRegistry() ? "系统环境变量 JAVA_HOME" : "服务进程里的 JAVA_HOME（注册表读不到）");
        String java = onPath(env.path(), isWin() ? List.of("java.exe", "java") : List.of("java"));
        if (java != null) {
            // PATH 上的 java 可能是 <JDK>\bin\java.exe，也可能是 Oracle 的 javapath 转发器（那里没有 javac）
            Path bin = Path.of(java).getParent();
            Path home = bin == null ? null : bin.getParent();
            if (home != null && hasJavac(home))
                return new Tool(home.toString(), "PATH 上那个 java 往上两级反推出来的 JDK");
        }
        if (jh != null && !jh.isBlank() && hasJava(safeJdk(jh)))
            return new Tool(jh, "系统 JAVA_HOME（但这把只有 java、没有 javac，不像完整 JDK）");
        if (java != null) return new Tool(null, "PATH 上有 java（" + java + "），但它旁边没有 javac，不像 JDK");
        return new Tool(null, "没找到");
    }

    private static Path safeJdk(String raw) {
        try { return Path.of(raw); } catch (Exception e) { return null; }
    }

    /** 只允许「叫 pom.xml 的文件」：这个端点起进程，收路径就得收得死，不给「随便一个文件也能当 -f」。 */
    private static Path checkPom(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Path p;
        try { p = Path.of(raw).toAbsolutePath().normalize(); } catch (Exception e) { return null; }
        if (!Files.isRegularFile(p)) return null;
        Path name = p.getFileName();
        if (name == null || !"pom.xml".equalsIgnoreCase(name.toString())) return null;
        return p;
    }

    public static Info info(String pomPath, int timeoutSec) {
        Path pom = checkPom(pomPath);
        if (pom == null) {
            String why = pomPath == null || pomPath.isBlank() ? "没给路径"
                : !Files.isRegularFile(safePath(pomPath)) ? "这个路径不是磁盘上一个能读的文件"
                : "这个文件不叫 pom.xml";
            return new Info(pomPath, null, null, null, false, "这个文件不能当 Maven 工程：" + why
                + "。目录树里点 pom.xml 那一行的图标才会走到这里。", List.of(), timeoutSec);
        }
        SysEnv env = sysEnv();
        Tool mvn = resolveMvn(env);
        Tool jdk = resolveJdk(env);
        boolean javac = hasJavac(jdk == null || jdk.path() == null ? null : Path.of(jdk.path()));
        List<String> notes = new ArrayList<>();
        if (mvn.path() == null) {
            notes.add("系统 PATH 上找不到 mvn（这个入口不碰平台自带的工具链，用的是电脑自己的环境）："
                + "把 apache-maven 的 bin 目录加进系统 PATH，重启平台后再点一次。");
        }
        if (jdk.path() == null) {
            notes.add("系统环境里找不到能编译的 JDK（需要 bin\\javac.exe）：JAVA_HOME 没设，"
                + "PATH 上那个 java 旁边也没有 javac。设好系统 JAVA_HOME 再跑；面板上也可以直接填一个 JDK 根目录，只影响这一次。");
        } else if (!javac) {
            notes.add("系统 JAVA_HOME（" + jdk.path() + "）里没有 javac，不像完整 JDK：面板上换一把再跑，"
                + "或者只跑 clean / dependency:tree 这类不需要编译的目标。");
        }
        String note = notes.isEmpty() ? null : String.join("；", notes);
        return new Info(pom.toString(), pom.getParent().toString(), mvn, jdk, javac, note, GOALS, timeoutSec);
    }

    private static Path safePath(String raw) {
        try { return Path.of(raw).toAbsolutePath().normalize(); } catch (Exception e) { return Path.of("."); }
    }

    /** 把一条命令拼成能给人看的字符串：带空格的参数加引号（只是显示，真正执行用的是参数表）。 */
    public static String display(List<String> cmd) {
        StringBuilder sb = new StringBuilder();
        for (String a : cmd) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(a.contains(" ") ? "\"" + a + "\"" : a);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 运行

    /**
     * 真正要起的那条命令（到 {@code -f} 为止，目标由调用方往后接）：面板预览与执行共用这一份，
     * 避免「屏幕上写着 A、按下去跑 B」。
     *
     * <p>为什么 .cmd 启动器要用<b>裸名 + 相对 pom.xml</b>，而不是两个绝对路径：
     * cmd.exe 的 {@code /c} 规则是「引号多于两个时，剥掉首尾各一个」；而 ProcessBuilder 只会把带空格的参数
     * 各自包一层引号，转义用的反斜杠 cmd 又不认。于是
     * {@code cmd /c "D:\Program Files\...\mvn.cmd" -f "D:\...\a b\pom.xml"} 会被剥成
     * {@code D:\Program Files\...}，报「'D:\Program' 不是内部或外部命令」——这正是照抄「绝对路径最保险」会踩的坑。
     * 这里的做法一个引号都不产生：mvn.cmd 交给 PATH 找（与终端里敲 mvn 同一套规则），pom 写成相对名，
     * 工作目录又被设成工程目录，所以 {@code -f pom.xml} 指的就是这一个文件。
     * 只有在工程目录里真躺着 mvn.cmd / mvn.bat / mvn.exe（cmd 会先跑当前目录那个）时，才改用绝对路径钉死它：
     * 那时命令行上只剩 mvn 这一处引号，正好两个，cmd 按规则原样保留。
     */
    public static List<String> invoke(Tool mvn, Path pom) {
        List<String> cmd = new ArrayList<>();
        if (mvn == null || mvn.path() == null || pom == null) return cmd;
        String path = mvn.path();
        String low = path.toLowerCase(Locale.ROOT);
        boolean bat = low.endsWith(".cmd") || low.endsWith(".bat");
        cmd.add(bat ? "cmd.exe" : path);
        if (bat) { cmd.add("/d"); cmd.add("/c"); }
        if (bat) cmd.add(shadowed(pom) ? path : new File(path).getName());
        cmd.add("-B");
        cmd.add("-Dstyle.color=never");    // 输出里不要 ANSI 转义，回执要能直接读
        cmd.add("-f");
        cmd.add(bat ? pom.getFileName().toString() : pom.toString());
        return cmd;
    }

    /** 工程目录里有没有同名启动器：cmd 解析裸命令名时当前目录优先，有的话就换成绝对路径钉死。 */
    private static boolean shadowed(Path pom) {
        Path dir = pom.getParent();
        if (dir == null) return false;
        for (String n : List.of("mvn.cmd", "mvn.bat", "mvn.exe"))
            if (Files.isRegularFile(dir.resolve(n))) return true;
        return false;
    }

    /**
     * 跑一次。任何异常都收成 ok=false 的回执，绝不往外抛——抛出去界面上只剩一句「请求失败」，看不到命令原话。
     *
     * @param runId     界面生成的一次运行标识；取消时拿它找进程树。空串＝这次不能取消（照样跑）
     * @param jdkOverride 这一次指定用的 JDK 根目录；空＝用 info() 解析出来的那一个
     */
    public static Run run(String pomPath, List<String> goalIds, boolean skipTests, String jdkOverride,
                          String runId, int timeoutSec) {
        long t0 = System.currentTimeMillis();
        Path pom = checkPom(pomPath);
        if (pom == null) return fail("这个路径不是 pom.xml（或者它已经不在了），没有执行任何命令。", t0);
        List<String> picked = new ArrayList<>();
        for (String g : goalIds == null ? List.<String>of() : goalIds) {
            Goal ok = goalOf(g == null ? "" : g.trim());
            if (ok == null) return fail("目标「" + g + "」不在允许跑的名单里（" + allowedIds() + "）。没有执行任何命令。", t0);
            if (!picked.contains(ok.id())) picked.add(ok.id());
        }
        if (picked.isEmpty()) return fail("没选任何目标：至少选一个（clean / compile / package / install…）才会跑。", t0);

        SysEnv sys = sysEnv();
        Tool mvn = resolveMvn(sys);
        if (mvn.path() == null) return fail("系统 PATH 上找不到 mvn，没有执行任何命令。" + info(pomPath, timeoutSec).note(), t0);
        Tool jdk = resolveJdk(sys);
        if (jdkOverride != null && !jdkOverride.isBlank()) {
            Path j = Path.of(jdkOverride.trim());
            if (!Files.isDirectory(j)) return fail("指定的 JDK 目录不存在：" + jdkOverride + "。没有执行任何命令。", t0);
            if (!hasJavac(j)) return fail("指定的目录不是完整 JDK（缺 bin\\javac.exe）：" + jdkOverride + "。没有执行任何命令。", t0);
            jdk = new Tool(j.toString(), "这一次在面板上指定的");
        }
        if (jdk.path() == null) return fail("系统环境里没有可用的 JAVA_HOME，mvn 起不来。" + info(pomPath, timeoutSec).note(), t0);

        List<String> cmd = invoke(mvn, pom);
        // 不传 -s：settings.xml 由 maven 按它自己的默认位置（~/.m2/settings.xml）去找，
        // 与用户在终端里敲 mvn 用的是同一份，平台不替他指定。
        if (skipTests) cmd.add("-DskipTests");
        cmd.addAll(picked);
        String shown = display(cmd);

        ProcTree tree = null;
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(pom.getParent().toFile());
            Map<String, String> env = pb.environment();
            env.put("JAVA_HOME", jdk.path());
            String jb = Path.of(jdk.path()).resolve("bin").toString();
            String pathEnv = env.getOrDefault("PATH", env.getOrDefault("Path", ""));
            env.put("PATH", jb + File.pathSeparator + pathEnv);
            env.put("Path", jb + File.pathSeparator + pathEnv);
            p = pb.start();
            tree = ProcTree.watch(p);
            if (runId != null && !runId.isBlank()) RUNS.put(runId, tree);
            final Process proc = p;
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r); t.setDaemon(true); return t;
            });
            var so = pool.submit(() -> drain(proc.getInputStream()));
            var se = pool.submit(() -> drain(proc.getErrorStream()));
            pool.shutdown();
            boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            String out, err;
            if (!finished) {
                tree.reap();
                p.destroyForcibly();
                out = so.get(5, TimeUnit.SECONDS);
                err = se.get(5, TimeUnit.SECONDS);
                long ms = System.currentTimeMillis() - t0;
                return new Run(false, false, true, -1, shown, clip(out), clip(err), ms,
                    "超过 " + timeoutSec + " 秒还没结束，已把整棵进程树收掉（javac / surefire 的子进程一起）。"
                        + "嫌短就把 config/agenthub.yaml 的 build.timeout-seconds 调大。");
            }
            out = so.get(5, TimeUnit.SECONDS);
            err = se.get(5, TimeUnit.SECONDS);
            long ms = System.currentTimeMillis() - t0;
            boolean canceled = runId != null && Boolean.TRUE.equals(CANCELED.get(runId));
            int exit = p.exitValue();
            String note = canceled ? "这一跑是用户点了「取消」收掉的，不是构建自己的结论。"
                : exit == 0 ? null : "mvn 以退出码 " + exit + " 结束：原因在上面这段原话里（平台不改写、不重试）。";
            return new Run(!canceled && exit == 0, canceled, false, exit, shown, clip(out), clip(err), ms, note);
        } catch (Exception e) {
            return new Run(false, false, false, -1, shown, "", e.toString(),
                System.currentTimeMillis() - t0, "起进程就失败了（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
        } finally {
            if (runId != null && !runId.isBlank()) {
                RUNS.remove(runId);
                CANCELED.remove(runId);
            }
            if (tree != null) tree.reap();
        }
    }

    private static Run fail(String note, long t0) {
        return new Run(false, false, false, -1, "", "", "", System.currentTimeMillis() - t0, note);
    }

    private static String allowedIds() {
        List<String> ids = new ArrayList<>();
        for (Goal g : GOALS) ids.add(g.id());
        return String.join(" / ", ids);
    }

    /** 读空一条管道，最多留 {@link #OUT_READ_BYTES}：再多的丢掉，但继续读——不读会把子进程顶死。 */
    private static String drain(InputStream in) {
        try (InputStream i = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) {
                if (bos.size() < OUT_READ_BYTES) bos.write(buf, 0, Math.min(n, OUT_READ_BYTES - bos.size()));
            }
            return ProcOut.decode(bos.toByteArray());
        } catch (Exception e) {
            return "";
        }
    }

    /** 只留尾部：Maven 把「哪一行失败、为什么」放在最后，前面几百行都是下载进度。 */
    private static String clip(String s) {
        if (s == null) return "";
        if (s.length() <= OUT_KEEP_CHARS) return s;
        int cut = s.length() - OUT_KEEP_CHARS;
        return "（前面 " + cut + " 个字符没带：只留最后 " + OUT_KEEP_CHARS + " 个字符）\n" + s.substring(cut);
    }

    // ---------------------------------------------------------------- Maven 依赖清单（第八十三批）

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Maven.class);

    /**
     * 一次解析出来的依赖清单：jars 是本地仓库里依赖 jar 的绝对路径（按 classpath 顺序去重）。
     * ok=false 时 note 说清为什么（没有 mvn / 没解析出 classpath / mvn 自己报错），jars 为空。
     */
    public record Deps(boolean ok, String note, List<String> jars, long ms) { }

    /** 依赖解析最多跑多久（秒）：build-classpath 不编译，冷启动加下载插件一般几十秒内；超时收树如实说。 */
    public static final int DEPS_TIMEOUT_SEC = 120;

    /**
     * 缓存按 pom 的「路径 + 修改时间 + 大小」记：pom 没动就复用上一次问 mvn 的答案（跑一次 mvn 是秒级，
     * 树每次展开都要现等会很难受）。TTL 兜住「pom 没变但依赖世界变了」（install 了新版本、换了私服配置）
     * 这种缓存键看不见的变化；容量上限防多模块工程把缓存刷成仓库清单。
     *
     * <p><b>过了 TTL 不再让界面等 mvn</b>：mtime+size 都对得上的旧清单先原样交出去并注明「后台核对中」，
     * 同时后台重跑一次 build-classpath 换新——用户点开就是清单，核对完再展开一次才是最新的一份。
     * 只有 pom 真变了（或从没解析过）才同步跑 mvn：那时旧清单不再可信，等它是应该的。
     */
    private static final long DEPS_TTL_MS = 600_000;
    private static final int DEPS_CACHE_MAX = 8;
    private record DepsCache(Deps deps, long mtime, long size, long at) { }
    private static final Map<String, DepsCache> DEPS_CACHE = new ConcurrentHashMap<>();

    /**
     * 清单一并落盘（cfg.dataDir/maven-deps-cache.json）：进程一重启，内存缓存就没了，
     * 以前每次重启后的第一次展开都要再等一次 mvn（实测 2.6～15 秒）。落盘后重启也是热的；
     * 盘上那份只是加速手段——读不出来、写不下去都只 WARN，绝不拦着解析。
     * 只留 7 天内、最多 16 条（多模块工程不至于把文件刷成仓库级清单）。
     */
    private static final String DEPS_CACHE_FILE = "maven-deps-cache.json";
    private static final int DEPS_DISK_VERSION = 1;
    private static final long DEPS_DISK_MAX_AGE_MS = 7L * 24 * 3600 * 1000;
    private static final int DEPS_DISK_MAX = 16;
    private static final com.fasterxml.jackson.databind.ObjectMapper DEPS_OM =
        new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Object DEPS_DISK_LOCK = new Object();
    private static Path depsDisk;                 // 这个进程把缓存落在哪份文件上（null＝不落盘）
    private static boolean depsDiskLoaded;
    /** 过了 TTL 的后台核对：单线程串行（mvn 本身吃 CPU/网络），同一个 key 只排一次。 */
    private static final java.util.concurrent.ExecutorService DEPS_REFRESH =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "maven-deps-refresh");
            t.setDaemon(true);
            return t;
        });
    private static final java.util.Set<String> DEPS_REFRESHING = ConcurrentHashMap.newKeySet();

    /**
     * 问 mvn 要这个工程运行要用的依赖 jar 清单——像 IDEA 的 External Libraries。
     *
     * <p><b>为什么不自己解析 pom.xml</b>：Maven 的依赖计算要把 parent 继承、dependencyManagement、
     * BOM 导入、属性插值、profile、依赖调解整套规则跑一遍才准——自己写解析器只会对简单工程碰巧正确，
     * 对多模块 / Spring Boot 这类工程必然给错清单。所以只信 Maven 本人：跑
     * {@code mvn dependency:build-classpath}，它吐出来的 classpath 就是 IDEA 用的同一份答案。
     *
     * <p>解析口径：build-classpath 不带 outputFile 时会把 classpath 打进标准输出
     * （{@code [INFO] Dependencies classpath:} 的下一行）。不用 {@code -Dmdep.outputFile} 写文件：
     * 那要把一个带空格的绝对路径塞进 cmd.exe 的命令行，正好撞上 {@link #invoke} 注释里那颗
     * 「引号多于两个就剥」的雷。classpath 按系统分隔符拆开，只留真实存在的 .jar——
     * target/classes 这类工程自己的输出目录不在清单里（那不是「引用的 jar」）。
     *
     * <p>工具链与 {@link #run} 完全同一套（系统 PATH 的 mvn + 系统 JAVA_HOME，注册表口径），不碰平台自带的那份。
     *
     * @param dataDir 落盘缓存目录（平台是 runtime/data）；null/空＝只走内存缓存
     */
    public static Deps deps(String pomPath, int timeoutSec, Path dataDir) {
        long t0 = System.currentTimeMillis();
        Path pom = checkPom(pomPath);
        if (pom == null) return new Deps(false,
            "这个路径不是 pom.xml（或者它已经不在了），没有解析依赖。", List.of(), System.currentTimeMillis() - t0);
        ensureDepsDisk(dataDir);

        // 缓存命中：pom 没动就用上一次的答案（这一层是树展开的高频路径）
        String key = pom.toString();
        long mtime = 0, size = 0;
        try {
            mtime = Files.getLastModifiedTime(pom).toMillis();
            size = Files.size(pom);
            DepsCache hit = DEPS_CACHE.get(key);
            long now = System.currentTimeMillis();
            if (hit != null && hit.mtime() == mtime && hit.size() == size) {
                long age = now - hit.at();
                if (age < DEPS_TTL_MS) return hit.deps();
                // 过保鲜期：先把旧清单交出去，不让界面再等一次 mvn；后台核对完换新
                refreshDepsAsync(pom, key, mtime, size, timeoutSec);
                return staleDeps(hit.deps(), age);
            }
        } catch (Exception e) { /* stat 不到就不走缓存，照常问 mvn */ }

        Deps r = depsResolve(pom, Math.max(30, timeoutSec));
        putDepsCache(key, r, mtime, size);
        saveDepsDisk();
        return r;
    }

    /** 过了 TTL 的那一份：原样交出，note 头一行如实说它是几分钟前的缓存、后台正在核对。 */
    private static Deps staleDeps(Deps d, long ageMs) {
        long min = Math.max(1, ageMs / 60_000);
        String age = min >= 60 ? (min / 60) + " 小时" : min + " 分钟";
        String head = "这份清单是 " + age + "前解析的缓存（pom 没动、已过 " + (DEPS_TTL_MS / 60_000)
            + " 分钟保鲜期）：后台正在问 mvn 核对最新依赖，核对完再展开一次就是新的一份。";
        return new Deps(d.ok(), head + (d.note() == null || d.note().isBlank() ? "" : "\n" + d.note()),
            d.jars(), 0);
    }

    /** 记一条缓存（带上 eviction）：超上限把最旧的那条挤出去（mvn 一次几秒，重新问的代价可接受）。 */
    private static void putDepsCache(String key, Deps r, long mtime, long size) {
        DEPS_CACHE.put(key, new DepsCache(r, mtime, size, System.currentTimeMillis()));
        if (DEPS_CACHE.size() > DEPS_CACHE_MAX) {
            DEPS_CACHE.entrySet().stream()
                .min(java.util.Comparator.comparingLong(e -> e.getValue().at()))
                .ifPresent(e -> DEPS_CACHE.remove(e.getKey()));
        }
    }

    /** 后台把过期的清单重新跑一遍；同一个 pom+mtime+size 只排队一次（连点展开不会叠出几路 mvn）。 */
    private static void refreshDepsAsync(Path pom, String key, long mtime, long size, int timeoutSec) {
        String token = key + '|' + mtime + '|' + size;
        if (!DEPS_REFRESHING.add(token)) return;
        DEPS_REFRESH.submit(() -> {
            long t0 = System.currentTimeMillis();
            try {
                Deps r = depsResolve(pom, Math.max(30, timeoutSec));
                putDepsCache(key, r, mtime, size);
                saveDepsDisk();
                log.info("Maven 依赖后台核对完成 {}：{} 个 jar · {} 毫秒（{}）", pom, r.jars().size(),
                    System.currentTimeMillis() - t0, r.ok() ? "ok" : "仍失败");
            } catch (Exception e) {
                log.warn("Maven 依赖后台核对失败 {}: {}", pom, e.toString());
            } finally {
                DEPS_REFRESHING.remove(token);
            }
        });
    }

    /** 第一次用到依赖清单时把盘上那份读进来（同一条路径只读一次；换目录不再重读）。 */
    private static void ensureDepsDisk(Path dataDir) {
        if (dataDir == null) return;
        Path f = dataDir.resolve(DEPS_CACHE_FILE);
        synchronized (DEPS_DISK_LOCK) {
            if (depsDiskLoaded && f.equals(depsDisk)) return;
            depsDisk = f;
            depsDiskLoaded = true;
            loadDepsDisk(f);
        }
    }

    private static void loadDepsDisk(Path f) {
        if (!Files.isRegularFile(f)) return;
        try {
            var root = DEPS_OM.readTree(Files.readString(f, java.nio.charset.StandardCharsets.UTF_8));
            if (root.path("version").asInt(0) != DEPS_DISK_VERSION) {
                log.info("Maven 依赖清单缓存版本不符（文件里={}，本程序认 {}），忽略并重新解析",
                    root.path("version").asInt(0), DEPS_DISK_VERSION);
                return;
            }
            long now = System.currentTimeMillis();
            int n = 0;
            for (var it = root.path("entries").fields(); it.hasNext();) {
                var en = it.next();
                var v = en.getValue();
                long at = v.path("at").asLong(0);
                if (at <= 0 || now - at > DEPS_DISK_MAX_AGE_MS) continue;
                List<String> jars = new ArrayList<>();
                int stored = 0;
                for (var j : v.path("jars")) {
                    stored++;
                    String s = j.asText("");
                    try { if (!s.isEmpty() && Files.isRegularFile(Path.of(s))) jars.add(s); }
                    catch (Exception ignore) { /* 写坏的路径当它不在，整条下面会被丢掉 */ }
                }
                // 本地仓库里少了 jar（换版本/清仓库）：这份清单已经不准，丢掉重新解析，别拿缺口清单糊弄
                if (jars.size() != stored) continue;
                var noteNode = v.path("note");
                Deps d = new Deps(v.path("ok").asBoolean(false),
                    noteNode.isNull() || noteNode.isMissingNode() ? null : noteNode.asText(null),
                    jars, v.path("ms").asLong(0));
                DEPS_CACHE.put(en.getKey(), new DepsCache(d, v.path("mtime").asLong(0),
                    v.path("size").asLong(0), at));
                if (++n >= DEPS_DISK_MAX) break;
            }
            log.info("Maven 依赖清单缓存：读到 {} 条 ← {}", n, f);
        } catch (Exception e) {
            log.warn("Maven 依赖清单缓存读盘失败（不影响功能，只是重启后第一层展开要现场跑一次 mvn）{}: {}",
                f, e.toString());
        }
    }

    /** 整份缓存落盘（先写临时文件再原子挪过去：读到半截 JSON 只会让下次变冷启动，不会坏功能）。 */
    private static void saveDepsDisk() {
        Path f = depsDisk;
        if (f == null) return;
        synchronized (DEPS_DISK_LOCK) {
            try {
                var root = DEPS_OM.createObjectNode();
                root.put("version", DEPS_DISK_VERSION);
                var es = root.putObject("entries");
                long now = System.currentTimeMillis();
                for (var e : new java.util.LinkedHashMap<>(DEPS_CACHE).entrySet()) {
                    var c = e.getValue();
                    if (now - c.at() > DEPS_DISK_MAX_AGE_MS) continue;
                    var v = es.putObject(e.getKey());
                    v.put("ok", c.deps().ok());
                    if (c.deps().note() == null) v.putNull("note");
                    else v.put("note", c.deps().note());
                    var arr = v.putArray("jars");
                    for (String j : c.deps().jars()) arr.add(j);
                    v.put("ms", c.deps().ms());
                    v.put("mtime", c.mtime());
                    v.put("size", c.size());
                    v.put("at", c.at());
                }
                Files.createDirectories(f.getParent());
                Path tmp = f.resolveSibling(DEPS_CACHE_FILE + ".tmp");
                Files.writeString(tmp, DEPS_OM.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                    java.nio.charset.StandardCharsets.UTF_8);
                Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                log.warn("Maven 依赖清单缓存没写下去（本次进程内还能用，重启后要现场重跑）: {}", e.toString());
            }
        }
    }

    /**
     * 解析顺序：先离线（{@code -o}）再在线。离线模式全部命中本地仓库时秒级返回，而且跳过
     * {@code _remote.repositories} 的来源检查——本地仓库里明明有的包，在线模式会因为「它是从别的镜像
     * 下载的、当前 settings 不认识这个来源」而重新联网核对，私服不通时 mvn 就在重试上耗到超时。
     * 离线没成（缺插件、缺依赖、依赖来源对不上）自动在线重跑一遍：正常网络下在线才是权威路径，
     * 缺的东西当场补齐。两边的结果都在 note 里说清走了哪条路。
     */
    private static Deps depsResolve(Path pom, int timeoutSec) {
        Deps offline = depsRun(pom, Math.min(60, timeoutSec), true);
        if (offline.ok()) return offline;
        // 工具链问题离线在线都一样，不重试
        if (offline.note() != null && offline.note().contains("系统 PATH 上找不到 mvn")) return offline;
        if (offline.note() != null && offline.note().contains("找不到可用的 JAVA_HOME")) return offline;
        Deps online = depsRun(pom, timeoutSec, false);
        if (online.ok()) return new Deps(true,
            (online.note() == null ? "" : online.note() + " ")
                + "（离线模式没解析全，已自动联网重算了一遍。）", online.jars(), online.ms() + offline.ms());
        return new Deps(false, "离线没解析成（" + firstLine(offline.note()) + "）；联网重试也没成：\n" + online.note(),
            List.of(), offline.ms() + online.ms());
    }

    /** note 的第一行（给合并说明用，别把整段错误贴两遍）。 */
    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }

    /** 真正起 mvn 的那一段（缓存之外）。任何异常都收成 ok=false，不往外抛。 */
    private static Deps depsRun(Path pom, int timeoutSec, boolean offline) {
        long t0 = System.currentTimeMillis();
        SysEnv sys = sysEnv();
        Tool mvn = resolveMvn(sys);
        if (mvn.path() == null) return depsFail(pom, t0,
            "系统 PATH 上找不到 mvn，没法解析依赖（这个入口不碰平台自带的工具链）。"
                + "把 apache-maven 的 bin 目录加进系统 PATH，重启平台后再点一次。");
        Tool jdk = resolveJdk(sys);
        if (jdk.path() == null) return depsFail(pom, t0,
            "系统环境里找不到可用的 JAVA_HOME，mvn 起不来，没法解析依赖。设好系统 JAVA_HOME 再试。");

        List<String> cmd = invoke(mvn, pom);
        // 离线模式：只用本地仓库，跳过 _remote.repositories 的来源核对（私服不通的机器在线核对必卡超时）。
        // -o 是裸标志不产生引号，不碰 invoke() 精心维持的「cmd.exe 引号不超两个」约束。
        if (offline) cmd.add("-o");
        cmd.add("dependency:build-classpath");
        String shown = display(cmd);
        ProcTree tree = null;
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(pom.getParent().toFile());
            Map<String, String> env = pb.environment();
            env.put("JAVA_HOME", jdk.path());
            String jb = Path.of(jdk.path()).resolve("bin").toString();
            String pathEnv = env.getOrDefault("PATH", env.getOrDefault("Path", ""));
            env.put("PATH", jb + File.pathSeparator + pathEnv);
            env.put("Path", jb + File.pathSeparator + pathEnv);
            p = pb.start();
            tree = ProcTree.watch(p);
            final Process proc = p;
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r); t.setDaemon(true); return t;
            });
            var so = pool.submit(() -> drain(proc.getInputStream()));
            var se = pool.submit(() -> drain(proc.getErrorStream()));
            pool.shutdown();
            boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            long ms = System.currentTimeMillis() - t0;
            if (!finished) {
                tree.reap();
                p.destroyForcibly();
                // 进程树收掉后管道未必立刻关干净（cmd.exe 包装层、还在写日志的 java），
                // so.get 带时限硬等会把「超时」这个结论整个吃成 TimeoutException——
                // 用户看到的就成了「起进程就失败了：null」。拿不到就不拿，note 里如实说超时。
                String o = quietGet(so), e2 = quietGet(se);
                return depsFail(pom, t0,
                    "解析依赖超过 " + timeoutSec + " 秒还没结束，已把进程树收掉。第一次跑要下载 maven-dependency-plugin"
                        + " 和缺的依赖，私服不通时 mvn 会在重试上耗很久（把代理/网络弄通再试）。"
                        + "停止前输出末尾：\n" + tail(o + "\n" + e2, 1200));
            }
            String out = so.get(5, TimeUnit.SECONDS);
            String err = se.get(5, TimeUnit.SECONDS);
            int exit = p.exitValue();
            if (exit != 0) return depsFail(pom, t0,
                "mvn 以退出码 " + exit + " 结束，没拿到依赖清单（多半是 pom 有问题或依赖下载失败）。"
                    + "原话末尾：\n" + tail(out + "\n" + err, 1500));
            // 从输出里找 "Dependencies classpath:" 的下一行：各版本 maven-dependency-plugin 的文案一致
            String cp = null;
            String[] lines = out.split("\\R");
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].contains("Dependencies classpath:")) {
                    for (int j = i + 1; j < lines.length; j++) {
                        String s = lines[j].trim();
                        if (s.isEmpty()) continue;
                        if (s.startsWith("[INFO]")) s = s.substring(6).trim();
                        if (s.isEmpty() || s.startsWith("[") || s.startsWith("---")) continue;
                        cp = s;
                        break;
                    }
                    break;
                }
            }
            if (cp == null) return depsFail(pom, t0,
                "mvn 跑完了，但输出里没认出 build-classpath 的 classpath 行（版本差异或插件换了文案）。"
                    + "原话末尾：\n" + tail(out, 1500));
            // 拆 classpath：只留真实存在的 .jar，按顺序去重
            java.util.LinkedHashSet<String> jars = new java.util.LinkedHashSet<>();
            for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
                String s = part.trim();
                if (s.isEmpty() || !s.toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
                Path j;
                try { j = Path.of(s).toAbsolutePath().normalize(); } catch (Exception bad) { continue; }
                if (Files.isRegularFile(j)) jars.add(j.toString());
            }
            if (jars.isEmpty()) return new Deps(true,
                "classpath 里没有找到 jar：多模块工程要在具体模块的 pom.xml 上展开（顶层聚合 pom 没有自己的依赖），"
                    + "或者这个工程确实没有依赖。", List.of(), ms);
            return new Deps(true, null, new ArrayList<>(jars), ms);
        } catch (Exception e) {
            return depsFail(pom, t0, "起进程就失败了（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
        } finally {
            if (tree != null) tree.reap();
        }
    }

    private static Deps depsFail(Path pom, long t0, String note) {
        return new Deps(false, note, List.of(), System.currentTimeMillis() - t0);
    }

    /** 收完进程树后安全取输出：拿不到（管道没关、读卡住）就回空串，不把超时结论吃成异常。 */
    private static String quietGet(java.util.concurrent.Future<String> f) {
        try { return f.get(2, TimeUnit.SECONDS); } catch (Exception e) { return ""; }
    }

    /** 给 note 用的输出尾部（mvn 的错误都在最后几行）。 */
    private static String tail(String s, int max) {
        if (s == null) return "";
        s = s.strip();
        if (s.length() <= max) return s;
        return s.substring(s.length() - max);
    }

    /** 取消：整棵树收掉。回一句话给界面（收到 / 已经跑完了）。 */
    public static String cancel(String runId) {
        if (runId == null || runId.isBlank()) return "没有指定是哪一次运行，什么都没做。";
        ProcTree tree = RUNS.get(runId);
        if (tree == null) return "这一跑已经结束了（或者不是这个进程起的），没有可收的进程。";
        CANCELED.put(runId, Boolean.TRUE);
        String r = tree.reap();
        return "已取消：" + (r == null || r.isBlank() ? "进程树已收" : r);
    }
}
