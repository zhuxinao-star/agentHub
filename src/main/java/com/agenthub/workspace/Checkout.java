package com.agenthub.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 新建工作区时把 Git / SVN 代码签出到一个新目录（第九十四批，用户点单）。
 *
 * <p>以前「添加工作区」只能登记磁盘上已有的目录；要开一个新项目得先自己去资源管理器建目录、
 * 再开终端 clone / checkout。这里把这两步收进「添加工作区」弹层：先建目录，再按填的地址签出，
 * 签完自动登记成工作区。
 *
 * <p>边界：
 * <ul>
 *   <li><b>命令形状由平台写死</b>：只有 {@code git clone} 与 {@code svn checkout} 两种，
 *       用户填的每一项先过白名单（{@link #URL_OK} / {@link #NAME_OK}），带引号、百分号、
 *       {@code ^ & | < >} 这类能改写命令行的字符一律拒——然后才拼进那一行命令，交给平台现成的
 *       {@link DevTools#runOne}（经 cmd.exe，超时整棵进程树回收）；</li>
 *   <li><b>只往一个空的（或还不存在的）目录里写</b>：目录里已经有东西就拒——绝不在别人的工程目录上盖；</li>
 *   <li><b>只走免交互</b>：平台不代填密码。需要账号的仓库请先在终端里签出过一次（凭证已缓存），
 *       或用 ssh 地址；免交互下签不出就如实报 svn / git 的原话；</li>
 *   <li><b>异步跑</b>：签出可能要几十分钟，这里起一个任务立刻返回，界面轮询状态；超时 60 分钟；</li>
 *   <li>只保留最近 {@link #MAX_JOBS} 个任务的记录（平台重启即清，不落盘）。</li>
 * </ul>
 */
public final class Checkout {
    private Checkout() {}

    /** 版本库地址允许的字符：字母数字、路径与 URL 符号、中文（公司 svn 路径常见中文）、成对的 %XX；
     *  空格与反斜杠也认（本地仓库直接填盘上路径时用得着——整段在引号里，不会被切分）。
     *  不允许：引号、反引号、^ & | < > 、单个 %、控制字符。 */
    private static final Pattern URL_OK = Pattern.compile("^[\\p{L}\\p{N} ._~#:/?@\\\\\\[\\]()+=,;\\-]*(%[0-9A-Fa-f]{2}[\\p{L}\\p{N} ._~#:/?@\\\\\\[\\]()+=,;\\-]*)*$");
    /** 分支 / 版本号 / 账号这类短名字：更窄，只认字母数字与 {@code . _ / -}。 */
    private static final Pattern NAME_OK = Pattern.compile("^[\\p{L}\\p{N}._/\\-]+$");

    private static final int MAX_JOBS = 20;
    private static final int MAX_OUT = 200_000;
    private static final long TIMEOUT_SEC = 3600;
    private static final Map<String, Run> JOBS = new LinkedHashMap<>();

    public static final class Refused extends RuntimeException { Refused(String m) { super(m); } }

    private static final class Run {
        final String id;
        final String kind;
        final String url;
        final String dir;
        final String command;
        final long startedAt = System.currentTimeMillis();
        volatile String state = "running";
        volatile Long finishedAt;
        volatile Integer exitCode;
        volatile boolean timedOut;
        volatile String output = "";
        Run(String id, String kind, String url, String dir, String command) {
            this.id = id; this.kind = kind; this.url = url; this.dir = dir; this.command = command;
        }
        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id); m.put("kind", kind); m.put("url", url); m.put("dir", dir);
            m.put("state", state); m.put("command", command);
            m.put("startedAt", startedAt); m.put("finishedAt", finishedAt);
            m.put("exitCode", exitCode); m.put("timedOut", timedOut);
            // 只回输出尾巴：git --progress 的回车进度行能把输出刷得很大
            String o = output == null ? "" : output;
            m.put("output", o.length() > MAX_OUT ? o.substring(o.length() - MAX_OUT) : o);
            m.put("entries", entries());
            return m;
        }
        long entries() {
            try (var s = Files.list(Path.of(dir))) { return s.count(); }
            catch (Exception e) { return 0; }
        }
    }

    public static Map<String, Object> get(String id) {
        if (id == null || !id.matches("co-[0-9a-f]{8}")) return null;
        synchronized (JOBS) { Run r = JOBS.get(id); return r == null ? null : r.json(); }
    }

    /** 目录参数的闸：必须是绝对路径，且不许带能改写命令行的字符（引号、百分号、^、!）。 */
    private static Path dir(Path dir) {
        if (dir == null || !dir.isAbsolute()) throw new Refused("目标目录必须是绝对路径");
        String s = dir.toString();
        for (char c : "\"%".toCharArray()) if (s.indexOf(c) >= 0) throw new Refused("目录路径里有平台不支持的字符：" + c);
        if (s.indexOf('^') >= 0 || s.indexOf('!') >= 0) throw new Refused("目录路径里有平台不支持的字符：^ 或 !");
        for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) throw new Refused("目录路径里有控制字符");
        Path d = dir.toAbsolutePath().normalize();
        if (d.getParent() == null) throw new Refused("不能直接往盘符根目录里签出：" + d);
        return d;
    }

    private static String name(String v, String what) {
        if (v == null || v.isBlank()) return null;
        String s = v.trim();
        if (!NAME_OK.matcher(s).matches()) throw new Refused(what + "只能用字母、数字和 . _ / -");
        return s;
    }

    private static String url(String u) {
        if (u == null || u.isBlank()) throw new Refused("版本库地址不能为空");
        String s = u.trim();
        if (s.length() > 2000) throw new Refused("版本库地址太长");
        if (!URL_OK.matcher(s).matches()) throw new Refused("版本库地址里有平台不支持的字符（引号、% 单独出现、^ & | < > 等都不行）");
        if (s.startsWith("-")) throw new Refused("版本库地址不能以 - 开头");
        return s;
    }

    /**
     * 起一个签出任务并立刻返回。目录必须不存在或为空。
     *
     * @param kind     {@code git} 或 {@code svn}
     * @param branch   git：分支/标签（可空）
     * @param revision svn：版本号（可空）
     * @param depth    git：浅克隆深度（≤0＝完整克隆）
     */
    public static Map<String, Object> start(String kind, Path path, String repo, String branch,
                                            String revision, int depth) {
        String k = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!k.equals("git") && !k.equals("svn")) throw new Refused("只支持 git 或 svn");
        Path d = dir(path);
        String u = url(repo);
        String b = name(branch, "分支"), rev = name(revision, "版本号");
        int dep = Math.min(Math.max(depth, 0), 100000);
        if (!k.equals("git") && b != null) throw new Refused("svn 不认「分支」，要指定版本请填版本号");
        if (k.equals("git") && rev != null) throw new Refused("git 不认「版本号」，要指定请填分支/标签");
        if (Files.exists(d)) {
            if (!Files.isDirectory(d)) throw new Refused("这个路径已经是一个文件，不是目录：" + d);
            try (var st = Files.list(d)) {
                if (st.findAny().isPresent())
                    throw new Refused("这个目录不是空的，平台不在已有内容的目录里签出（要覆盖请先自己清空它）：" + d);
            } catch (IOException e) { throw new Refused("读不了这个目录：" + e.getMessage()); }
        }
        synchronized (JOBS) {
            for (Run r : JOBS.values()) if ("running".equals(r.state) && r.dir.equalsIgnoreCase(d.toString()))
                throw new Refused("这个目录正有一份签出在跑，等它结束再试");
        }
        try { Files.createDirectories(d.getParent()); }
        catch (IOException e) { throw new Refused("上级目录建不出来：" + e.getMessage()); }

        StringBuilder c = new StringBuilder();
        if (k.equals("git")) {
            c.append("git clone --progress");
            if (b != null) c.append(" --branch ").append(b);
            if (dep > 0) c.append(" --depth ").append(dep).append(" --single-branch");
        } else {
            c.append("svn checkout --non-interactive");
            // 公司内网的自签证书在 --non-interactive 下必失败：这几类证书问题按「已信任」处理，其余照旧报错
            c.append(" --trust-server-cert-failures=unknown-ca,cn-mismatch,expired,not-yet-valid");
            if (rev != null) c.append(" --revision ").append(rev);
        }
        c.append(" -- \"").append(u).append("\" \"").append(d).append('"');
        String cmd = c.toString();

        Run run = new Run("co-" + UUID.randomUUID().toString().substring(0, 8), k, u, d.toString(), cmd);
        synchronized (JOBS) {
            JOBS.put(run.id, run);
            // 只清已结束的旧任务；都在跑就先留着
            while (JOBS.size() > MAX_JOBS) {
                String oldest = JOBS.values().stream().filter(r -> !"running".equals(r.state))
                    .map(r -> r.id).findFirst().orElse(null);
                if (oldest == null) break;
                JOBS.remove(oldest);
            }
        }
        final String workDir = d.getParent().toString();
        Thread.ofVirtual().name("checkout-" + run.id).start(() -> {
            Map<String, Object> r = DevTools.runOne(workDir, cmd, TIMEOUT_SEC);
            run.output = r.containsKey("error")
                ? String.valueOf(r.get("error")) : String.valueOf(r.getOrDefault("output", ""));
            Object ex = r.get("exit");
            run.exitCode = ex instanceof Number n ? n.intValue() : null;
            run.timedOut = Boolean.TRUE.equals(r.get("timeout")) || r.containsKey("error");
            run.finishedAt = System.currentTimeMillis();
            run.state = run.exitCode != null && run.exitCode == 0 ? "ok" : "failed";
        });
        return run.json();
    }
}
