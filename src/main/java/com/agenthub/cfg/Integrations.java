package com.agenthub.cfg;

import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.ProcTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 「集成中心」的后端（config/agents.yaml 之外的第二份注册数据：市面 ACP/无头 Agent 的目录）。
 *
 * 三条设计口径，都是被硬约束逼出来的：
 * · 目录是**打进 jar 的静态名单**（catalog/integrations.yaml），运行时不联网抓取——界面显示的每一项都能回到这份文件核对。
 *   要改不动 jar 也能调整，就放一份 config/integrations.yaml，同 id 按字段覆盖。
 * · **只探测、只指路，不自动下载不自动安装**。「不分发第三方 Agent 二进制」是平台硬约束，
 *   所以安装文档照官方页写清楚（且只写现场核对过的命令），动手装由人自己执行；
 *   更新时有新版才在卡片里给「执行更新」按钮，用户点一下才按目录里登记过的 update.cmd 跑一次（不自动、不静默）。
 * · 探到之后生成的是 config/agents.yaml 的**一段草稿**，写入前给你看一眼，写完热加载，不用重启服务。
 */
public final class Integrations {
    private static final Logger log = LoggerFactory.getLogger(Integrations.class);
    private static final String RESOURCE = "/catalog/integrations.yaml";
    private static final int PROBE_TIMEOUT_SEC = 8;
    /**
     * 更新命令的上限。第九十三批从 240 秒放到 30 分钟（系统属性 {@code agenthub.updateTimeoutSec} 可改）。
     *
     * <p>为什么：本机日志坐实——npm 更新<b>成功</b>时也要跑 173～200 秒（12-17 claude、12-23 codex），
     * 而 12-18 / 12-22 / 12-24 三次全是 242 秒被平台掐死、输出 0 字。被掐死的那一刻 npm 已经把旧版本
     * 卸了、新的还没落完，这家通道当场就不能用；几条更新同时跑时抢同一个 npm 缓存与带宽，更容易越线。
     * 对「装到一半」这条命令来说，早点收掉比多等一会儿危险得多，所以上限宁大勿小；
     * 真卡死的命令 30 分钟后照样会被整棵进程树回收。
     */
    private static final int UPDATE_TIMEOUT_SEC = Integer.getInteger("agenthub.updateTimeoutSec", 1800);
    /** 控制器与界面说明用的同一个数（只有一处口径）。 */
    public static int updateTimeoutSec() { return UPDATE_TIMEOUT_SEC; }
    private static final long CACHE_MS = 60_000;
    /** 同一家通道同一时刻只允许一条更新命令在跑（防止连点两次 npm 互相踩文件）。 */
    private static final Set<String> UPDATING = ConcurrentHashMap.newKeySet();
    /**
     * 所有家的更新排一条队（公平锁）：npm 系的更新共用同一个缓存目录与出网带宽，并行跑会互相等锁、
     * 每一条都变慢——用户实报「多个更新一起点，失败概率更大」正是这么来的。排队的请求原地等，
     * 前一条跑完自动接着跑，不是把后来的拒掉。
     */
    private static final java.util.concurrent.locks.ReentrantLock UPDATE_LANE = new java.util.concurrent.locks.ReentrantLock(true);

    /**
     * 「怎么打开它 / 怎么登录 / 怎么验证登录成功」这三条命令。
     * 之所以拆成三个字段而不是一串自由文本：界面每行都要配一颗复制按钮，
     * 命令和中文说明混在一行时，按钮复制进终端的就是半句中文——那比不给按钮更害人。
     * 空字段＝官方文档没查到这条命令（界面显示「未核实」，绝不编一条看着像的）。
     */
    public record Login(String open, String auth, String verify, List<String> notes) {
        static final Login NONE = new Login("", "", "", List.of());
        /**
         * 从一个 YAML 映射取这三条命令。这里只剔掉 notes 里的空白项、不填任何默认值：
         * 三个字段留空正是「官方文档没核对到这条命令」的记法，被兜成一句看着像的话就毁了那个约定。
         * 传进来的不是映射（整段 login 缺失、或被人写成一个字符串）回 NONE，不抛——
         * 名单里没登记登录信息的条目多的是，它们照样要出现在界面上。
         */
        @SuppressWarnings("unchecked")
        static Login from(Object o) {
            if (!(o instanceof Map<?, ?> raw)) return NONE;
            Map<String, Object> m = (Map<String, Object>) raw;
            List<String> ns = new ArrayList<>();
            for (String x : list(m.get("notes"))) if (!x.isBlank()) ns.add(x);
            return new Login(str(m.get("open")), str(m.get("auth")), str(m.get("verify")), List.copyOf(ns));
        }
        boolean empty() { return open.isEmpty() && auth.isEmpty() && verify.isEmpty() && notes.isEmpty(); }
        /** 摊给界面的四个键恒在（没核对到的就是空串、空表），前端不必防缺键，也不许在这里把空串折成 null。 */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("open", open); m.put("auth", auth); m.put("verify", verify); m.put("notes", notes);
            return m;
        }
    }

    /**
     * 「查更新」用的两个字段（界面上那行可复制的更新命令就从这里来）。
     *
     * <p>pkg 与 cmd 都必须是名单里现场核对过的原文，缺一条就不给按钮：宁可写「没登记更新源 · 平台不猜」，
     * 也不能拿命令名去 npm 上猜一个同名的包。反例就在隔壁——opencode 的桌面版 CLI 与 npm 上的 opencode-ai
     * 是两条产品线、两套版本号（本机 2.0.20 对 npm 1.19.3），登记了反而会把人骗去"升级"到另一个东西上。
     * 同理，一条没核对过的更新命令粘进终端只会装错包或报错，所以 <b>cmd 也是核对项，不是拼出来的</b>。
     */
    public record Update(String pkg, String cmd) {
        static final Update NONE = new Update("", "");
        /**
         * 只认 update.pkg / update.cmd 这两个键，别的键一概不要。
         * 缺 update 段、或者整段不是映射都回 NONE（＝没登记），不当成解析失败：
         * 查更新是加分项，一条没登记的目录项不该让集成页报错。
         */
        @SuppressWarnings("unchecked")
        static Update from(Object o) {
            if (!(o instanceof Map<?, ?> raw)) return NONE;
            Map<String, Object> m = (Map<String, Object>) raw;
            return new Update(str(m.get("pkg")), str(m.get("cmd")));
        }
        /** 包名与命令齐了才谈得上查更新；只有其中一条也算没登记，不各判一半。 */
        boolean usable() { return !pkg.isBlank() && !cmd.isBlank(); }
        /** 原样摊给界面：没登记时两个键就是空串，前端按 {@link #usable} 显示「没登记更新源 · 平台不猜」。 */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pkg", pkg); m.put("cmd", cmd);
            return m;
        }
    }

    /** 一条目录项。字段含义见 catalog/integrations.yaml 头部注释。 */
    public record Entry(String id, String name, String protocol, String docs, String command,
                        List<String> extraPaths, List<String> acpArgs, List<String> versionArgs,
                        List<String> install, String redline, String note,
                        Login login, String personalLogin, String license, boolean acpArgsGiven,
                        Update update) {
        boolean acp() { return "acp".equals(protocol); }

        /**
         * 从 YAML 映射取一条。字段一律在这里取，load() 只负责合并与列表——
         * 这个 record 已经十几个分量，再按位置传参会让"哪个是 install 哪个是 login"变成猜谜。
         */
        static Entry from(Map<String, Object> m) {
            // acpArgs 写了但留空（acpArgs: []）＝「核对过，它的 ACP 模式不需要参数」；
            // 整个字段缺失＝没核对过。这两种在 YAML 里长得几乎一样，判成一种就会把
            // vibe-acp 这种「零参数入口」说成「接不了」，也会让没核对的条目蒙过接入校验。
            boolean given = m.containsKey("acpArgs");
            return new Entry(str(m.get("id")), orDefault(str(m.get("name")), str(m.get("id"))),
                orDefault(str(m.get("protocol")), "unknown"), str(m.get("docs")), str(m.get("command")),
                list(m.get("extraPaths")), list(m.get("acpArgs")), list(m.get("versionArgs")),
                list(m.get("install")), str(m.get("redline")), str(m.get("note")),
                Login.from(m.get("login")), str(m.get("personalLogin")).toLowerCase(Locale.ROOT),
                str(m.get("license")), given, Update.from(m.get("update")));
        }
    }

    /** 本机探测结果。found=false 时 reason 说清"为什么探不到"，绝不把"没探到"写成"没装"。 */
    public record Probe(boolean found, String path, String version, String how, String reason) {
        /**
         * 五个键恒在，null 照原样交出去、不折成空串，因为两者说的不是同一件事：
         * found=false 时 path/version/how 全是 null（＝这一步压根没结果），reason 才是给界面看的那句；
         * found=true 而 version=null 是「文件在、命令也跑了，但没回出一行可读的版本号」，
         * 查更新据此单列一档「本机版本号没读到」，不能被空串或 0 冒充成知道版本号。
         */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("found", found); m.put("path", path); m.put("version", version);
            m.put("how", how); m.put("reason", reason);
            return m;
        }
    }

    private final String catalogVersion, source;
    private final List<Entry> entries;
    private final Map<String, Probe> cache = new LinkedHashMap<>();
    private long cacheAt;

    private Integrations(String catalogVersion, String source, List<Entry> entries) {
        this.catalogVersion = catalogVersion; this.source = source; this.entries = entries;
    }

    /**
     * 读内置名单 + 可选的 config/integrations.yaml 覆盖层。
     * 覆盖层按 id 合并、只覆盖它写了的字段——这样名单能随版本升级，本机定制不会被冲掉。
     */
    public static Integrations load(Path root) {
        Map<String, Object> base = readYaml(resourceStream(), "内置名单 " + RESOURCE);
        List<Map<String, Object>> raw = rows(base.get("entries"));
        Path overrideFile = root.resolve("config/integrations.yaml");
        if (Files.isRegularFile(overrideFile)) {
            Map<String, Object> ov = readYaml(open(overrideFile), "覆盖层 " + overrideFile);
            int applied = 0;
            for (Map<String, Object> o : rows(ov.get("entries"))) {
                String id = str(o.get("id"));
                if (id.isEmpty()) continue;
                int at = -1;
                for (int i = 0; i < raw.size(); i++) if (id.equals(str(raw.get(i).get("id")))) { at = i; break; }
                if (at < 0) { raw.add(o); applied++; continue; }
                Map<String, Object> merged = new LinkedHashMap<>(raw.get(at));
                merged.putAll(o);
                raw.set(at, merged); applied++;
            }
            // 覆盖层声明了自己的核对日期就在名单日期后面带上它：界面上的日期必须能反映"这份目录被动过"
            String ovVer = str(ov.get("version"));
            if (!ovVer.isEmpty()) {
                base = new LinkedHashMap<>(base);
                base.put("version", str(base.get("version")) + " · 本机覆盖层 " + ovVer);
            }
            log.info("集成目录覆盖层 {}：影响 {} 条", overrideFile, applied);
        }
        List<Entry> out = new ArrayList<>();
        for (Map<String, Object> m : raw) {
            if (str(m.get("id")).isEmpty()) continue;
            out.add(Entry.from(m));
        }
        return new Integrations(str(base.get("version")), str(base.get("source")), List.copyOf(out));
    }

    public String catalogVersion() { return catalogVersion; }
    public String source() { return source; }
    public List<Entry> entries() { return entries; }

    /**
     * 界面要的那一份：目录 + 本机探测 + 是否已在注册表里 + 能不能一键接入（以及不能的原因）。
     * 探测结果缓存 60 秒（跑一次版本命令要起子进程），refresh=true 强制重探。
     *
     * <p>{@code uc} 负责「有没有更新版本」：这里只问它取当前结论（{@link UpdateCheck#stateFor} 不发网络请求），
     * 顺手让它把过期的包排进后台队列（{@link UpdateCheck#kick}）。界面一次拉取因此不会卡在联网上。
     */
    public Map<String, Object> view(Config cfg, boolean refresh, UpdateCheck uc) {
        synchronized (cache) {
            if (refresh || cache.isEmpty() || System.currentTimeMillis() - cacheAt > CACHE_MS) {
                cache.clear();
                for (Entry e : entries) cache.put(e.id(), probe(e));
                cacheAt = System.currentTimeMillis();
            }
        }
        if (uc != null) uc.kick(entries);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Entry e : entries) {
            Probe p = cache.get(e.id());
            String wired = wiredAgentId(cfg, e, p);
            AgentProfile wiredProfile = wired == null ? null : cfg.agents.get(wired);
            // 「已接入」与「还没探到」不能同时出现在一张卡上：这条通道本来就跑在注册表写的那个文件上。
            p = fromWiredPath(p, e, wiredProfile);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.id()); row.put("name", e.name()); row.put("protocol", e.protocol());
            row.put("docs", e.docs()); row.put("command", e.command());
            row.put("install", e.install()); row.put("redline", e.redline()); row.put("note", e.note());
            // 登录这一环以前只写在 note 的大段实测里，界面上没人去长文里捞「那我现在该敲什么」：
            // 拆成能逐条复制的 login，配上 personalLogin（free/paid/key/none/空＝没查到）这个分档字段。
            row.put("login", e.login().toMap()); row.put("personalLogin", e.personalLogin()); row.put("license", e.license());
            row.put("acpArgsGiven", e.acpArgsGiven());
            row.put("acpArgs", e.acpArgs());
            row.put("versionArgs", e.versionArgs());   // 界面要能写出"装完拿哪条命令验一下"，不让人猜
            row.put("probe", p.toMap());
            row.put("wired", wired);
            // 「已经接好了」不能只给一句结论：把注册表里那条用的哪个文件一起交出去，
            // 用户对着下拉框和这一行就能自己核对是不是同一个东西。
            row.put("wiredPath", wiredProfile == null ? "" : wiredProfile.command());
            row.put("canWire", wired == null && e.redline().isEmpty() && canWire(e, p));
            row.put("whyNot", whyNot(e, p, wired));
            // 「推荐区」的判据放在后端：界面上那份过滤规则不该和目录字段口径各写一遍。
            // 已经接进来的算推荐——它显然能个人用（CodeBuddy 就是这种：个人登录查不到官方免费档明文，
            // 但用户已经拿它跑通过任务了），不能因为 personalLogin 保守留空就把它挤出推荐区。
            row.put("recommended", e.acp() && e.redline().isEmpty() && (personalUsable(e) || wired != null));
            row.put("update", e.update().toMap());
            row.put("updateCheck", (uc == null ? UpdateCheck.off(p) : uc.stateFor(e, p)).toMap());
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("catalogVersion", catalogVersion);
        out.put("source", source);
        out.put("probedAt", cacheAt);
        out.put("agentsFile", cfg.root.resolve("config/agents.yaml").toString());
        out.put("updateCheck", uc == null ? UpdateCheck.offStatus() : uc.status());
        out.put("entries", rows);
        return out;
    }

    /** 能不能接入：讲 ACP、探得到可执行文件、启动参数这一项在名单里被核对过（显式写了，含"核对结果是零参数"）。 */
    private static boolean canWire(Entry e, Probe p) {
        return e.acp() && p.found() && e.acpArgsGiven();
    }

    /**
     * 个人登录这一档到底算不算"能个人用"：free/paid/key 三档都算（推荐区按这个收，
     * 差别由界面用不同药丸显示），none（官方把个人入口撤了）与空（没查到）不算。
     */
    static boolean personalUsable(Entry e) {
        return switch (e.personalLogin()) {
            case "free", "paid", "key" -> true;
            default -> false;
        };
    }

    /**
     * 不能接入的原因：一条话说清缺哪一环，界面恒显，不让人对着灰按钮猜。
     * 红线那句由界面单独那行红字显示，这里不重复一遍——只补红线之外还缺的环节
     * （Trae 就是既踩红线又没有无头入口，两件事分两行说，别把同一句印两次）。
     */
    private static String whyNot(Entry e, Probe p, String wired) {
        if (wired != null) return "已经在注册表里了（config/agents.yaml 的 " + wired + "），一家不必接两遍";
        if (!e.acp()) return "目录里没核对到它的 ACP/无头入口（protocol=" + e.protocol() + "），只能照官方文档自己接";
        if (!p.found()) return "本机没探到：" + p.reason();
        if (!e.acpArgsGiven()) return "探到了可执行文件，但 ACP 启动参数没核对过：在下面的草稿里手填 args 再接";
        return null;
    }

    /** 这条目录是不是已经有对应的注册表条目（按 id 或按同一个可执行文件认）。 */
    private static String wiredAgentId(Config cfg, Entry e, Probe p) {
        for (AgentProfile ap : cfg.agents.values()) {
            if (ap.id().equals(e.id())) return ap.id();
            if (p.found() && !ap.command().isEmpty() && sameExe(ap.command(), p.path())) return ap.id();
        }
        return null;
    }

    /**
     * 是不是同一个可执行文件。
     * PATH 探测给出的是不带扩展名的垫片名（D:/nodejs/claude），注册表里写的却是带扩展名的真身
     * （D:/nodejs/claude.cmd），两边字面不等就会把已经接好的一家说成"现在接不了"——
     * 所以只要有一边没写扩展名，就按去扩展名的同名认；两边都写了扩展名则必须一字不差
     * （git.exe 与 git.cmd 这种同目录不同壳的情况不算同一个）。
     */
    private static boolean sameExe(String a, String b) {
        String x = norm(a), y = norm(b);
        if (x.equals(y)) return true;
        return hasNoExe(x) || hasNoExe(y) ? stripExe(x).equals(stripExe(y)) : false;
    }

    /**
     * 这个路径算不算「没写扩展名」。两种情况算：最后一个点出现在最后一个 / 之前
     * （点属于目录名，如 {@code d:/a.b/cmd}），或者点后那串压根不在 {@link #EXES} 里。
     * 第二条是关键：npm 的入口常写成 {@code foo.js}，按「有点就算带扩展名」会把脚本也认成壳，
     * {@link #sameExe} 就再也不肯把 {@code foo} 和 {@code foo.cmd} 认成同一个文件，
     * 已经接好的一家会被界面说成「现在接不了」。
     * 传进来的一律是 {@link #norm} 过的（反斜杠已换成 /、已转小写），否则盘符那一截会算错。
     */
    private static boolean hasNoExe(String p) {
        int dot = p.lastIndexOf('.');
        return dot < p.lastIndexOf('/') || EXES.stream().noneMatch(p::endsWith);
    }

    /** 削掉 {@link #EXES} 里第一个命中的尾巴，用来让 {@code d:/nodejs/claude.cmd} 与 {@code d:/nodejs/claude} 可比。
     *  没带这几种扩展名就原样返回（返回的那串可能仍没有扩展名）；大小写敏感，靠调用方先过 {@link #norm}。 */
    private static String stripExe(String p) {
        return EXES.stream().filter(p::endsWith).findFirst().map(s -> p.substring(0, p.length() - s.length())).orElse(p);
    }

    private static final java.util.List<String> EXES = java.util.List.of(".cmd", ".exe", ".bat", ".com", ".ps1");

    /** 同一个文件在 agents.yaml / PATH / extraPaths 里可能写出三种斜杠与大小写，比较前统一一次。 */
    private static String norm(String p) {
        return p == null ? "" : p.replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- 探测

    /** PATH 上找命令，找到返回绝对路径，找不到返回 null。ApiController 的健康检查共用这一份口径。 */
    public static String which(String name) {
        return locate(name);
    }

    /**
     * 按 PATH 找命令，Windows 口径：每个目录都拿「原名 + 扩展名」各试一遍，扩展名表来自 PATHEXT
     * （读不到 PATHEXT 就用 .exe/.cmd/.bat 这三档）。空串与只有空白的那一段直接跳过。
     * 先试不带扩展名的那一个（{@code exts} 第一个元素是 ""），所以 npm 装的那个无扩展名 shell 垫片会先命中——
     * 那是 {@link #runnableFor} 要处理的对象，它只换「拿哪个文件去读版本」，不改这里报出去的路径。
     * 判据只有 {@code isFile()}：同名目录不算命中，也不检查有没有执行权限。
     * @return 命中的绝对路径；找不到（含 PATH 本身取不到）回 <b>null</b>，调用方按 null 判「本机没探到」，
     *         不许折成空串——空串会写进 {@code Probe.path}，界面就分不清是没装还是装了个空路径。
     */
    public static String locate(String name) {
        if (name == null || name.isBlank()) return null;
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        List<String> exts = new ArrayList<>();
        exts.add("");
        String pe = System.getenv("PATHEXT");
        if (pe != null && !pe.isBlank()) for (String x : pe.split(File.pathSeparator)) if (!x.isBlank()) exts.add(x.toLowerCase(Locale.ROOT));
        else exts.addAll(List.of(".exe", ".cmd", ".bat"));
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            for (String ext : exts) {
                File f = new File(dir, name + ext);
                if (f.isFile()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    /** 命令名 + extraPaths + 版本号，三件事一次探完。任何一步失败都写清"失败在哪一步"。 */
    public Probe probe(Entry e) {
        String hit = locate(e.command());
        String how = hit != null ? "PATH 上的 " + e.command() : null;
        if (hit == null) {
            for (String tmpl : e.extraPaths()) {
                String cand = newestIn(expandEnv(tmpl));
                if (cand != null) { hit = cand; how = "extraPaths 里的 " + tmpl; break; }
            }
        }
        if (hit == null) {
            return new Probe(false, null, null, null, e.command().isEmpty()
                ? "目录里没写它的命令名（不猜），所以探不了本机；要接入请照官方文档把命令名和参数填进草稿"
                : missReason(e));
        }
        String run = runnableFor(hit);
        String ver = readVersion(run, e.versionArgs().isEmpty() ? List.of("--version") : e.versionArgs());
        return new Probe(true, hit, ver, how + " → " + hit + runNote(hit, run), null);
    }

    /** 换了个文件才跑出版本号时，把换的是哪个、为什么换写进「探测方式」那一行，不让人对着两条路径犯迷糊。 */
    private static String runNote(String hit, String run) {
        if (hit.equals(run)) return "";
        return "（读版本改用同目录的 " + new File(run).getName() + "：PATH 上先命中的是没有扩展名的 shell 垫片，Windows 跑不动它）";
    }

    /**
     * 注册表里那条通道自己写了绝对路径，而 PATH 与目录里的备用位置都没提到它——
     * 这种情况「这台机器上到底有没有它」已经有了答案：那个文件就在磁盘上，而且平台正用它跑任务。
     * 以前只看 PATH，于是 Codex 这张卡上半句写「已接入 · codex-cli」、下半句写「现在还没探到」，
     * 用户没法判断该信哪一句。这里按注册表写的路径补一次探测（顺带读一次版本号）。
     * 只给「已经接进来」的条目补：没接进来的仍然只认 PATH 与备用位置，不凭猜测报 found。
     */
    private Probe fromWiredPath(Probe p, Entry e, AgentProfile wiredProfile) {
        if (p.found() || wiredProfile == null) return p;
        String cmd = wiredProfile.command();
        if (cmd == null || cmd.isBlank()) return p;
        File f = new File(cmd);
        if (!f.isFile()) return p;
        String abs = f.getAbsolutePath();
        String run = runnableFor(abs);
        String ver = readVersion(run, e.versionArgs().isEmpty() ? List.of("--version") : e.versionArgs());
        return new Probe(true, abs, ver,
            "注册表里 " + wiredProfile.id() + " 这条通道写的路径 → " + abs + runNote(abs, run), null);
    }

    /**
     * 探不到时把「查过哪几个位置」原样列出来。
     * 原来只回一句「备用位置也不在这个文件」，用户按安装文档装完再点刷新，看到这句既不知道
     * 平台查的是哪个目录、也没法判断是自己装错了地方还是条目写错了位置——
     * 环境变量在目录里是模板（%APPDATA%/...），这里展开成实际查过的绝对路径再回话。
     */
    private static String missReason(Entry e) {
        if (e.extraPaths().isEmpty()) {
            return "PATH 上没有 " + e.command() + "，目录里也没有备用位置（extraPaths 为空），所以只查了 PATH 这一处";
        }
        List<String> tried = new ArrayList<>();
        for (String tmpl : e.extraPaths()) {
            String exp = expandEnv(tmpl);
            tried.add(tmpl.equals(exp) ? exp : tmpl + "（展开＝" + exp + "）");
        }
        return "PATH 上没有 " + e.command() + "；备用位置逐条查过也没有可执行文件：" + String.join("、", tried)
            + "。装错了目录（或装完没重开终端让 PATH 生效）都会是这个结果。";
    }

    /** 探到的路径可能写了目录（如 opencode 的版本号子目录）：目录就取其中 mtime 最新的一份可执行文件。 */
    private static String newestIn(String path) {
        if (path == null || path.isBlank()) return null;
        File f = new File(path);
        if (f.isFile()) return f.getAbsolutePath();
        if (!f.isDirectory()) return null;
        File best = null;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                File cand = k.isFile() ? k : null;
                if (k.isDirectory()) {                       // 桌面版爱用 cli/<版本>/ 这种分层
                    File[] inner = k.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".exe"));
                    if (inner != null && inner.length > 0) {
                        Arrays.sort(inner, (x, y) -> Long.compare(y.lastModified(), x.lastModified()));
                        cand = inner[0];
                    }
                }
                if (cand == null || !isExec(cand.getName())) continue;
                if (best == null || cand.lastModified() > best.lastModified()) best = cand;
            }
        }
        // 目录里连一份可执行文件都没有，就等于没探到——把目录当"装好了"是假阳性
        return best == null ? null : best.getAbsolutePath();
    }

    /**
     * 在备用位置里挑「能拿去跑的那一份」时用这一档：只认 .exe/.cmd/.bat 三种尾巴（忽略大小写），
     * 比 {@link #EXES} 少 .com 与 .ps1——{@link #newestIn} 往下钻的那一层本来就只收 .exe，
     * 顶层再放进 .ps1 就等于挑出一个非 shell 跑不动的脚本，版本号那一栏会一直是空的。
     * 传进来的是文件名（{@code getName()}），带目录时最后一个点会算错。
     */
    private static boolean isExec(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".exe") || n.endsWith(".cmd") || n.endsWith(".bat");
    }

    /** %APPDATA% 这类环境变量写法在 Windows 上很自然，Java 不认，这里自己展开。 */
    static String expandEnv(String s) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int close = s.charAt(i) == '%' ? s.indexOf('%', i + 1) : -1;
            if (i < s.length() && s.charAt(i) == '%' && close > i) {
                String val = System.getenv(s.substring(i + 1, close));
                if (val == null) { out.append(s, i, close + 1); i = close + 1; continue; }   // 认不出就原样留着，不猜
                out.append(val.replace('\\', '/'));
                i = close + 1;
                continue;
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }

    /**
     * 拿哪个文件去跑版本命令。
     *
     * <p>Windows 上 PATH 扫描会先命中 npm 装的那个<b>无扩展名</b> POSIX shell 垫片（实测
     * {@code D:\nodejs\claude}、{@code D:\ai-cli\CodeBuddy\codebuddy}），它不是 Windows 可执行文件：
     * 让 cmd.exe 去跑只会立刻退出、一个字节都不吐，于是这两家的版本号一直是 null——
     * 而同一目录里的 {@code claude.cmd} 一跑就回 2.1.252。查更新要靠本机版本号做对比，
     * 读不到就只能报「版本号没读到」，明明有新版也提示不出来，所以这一处改成优先取同名的 .cmd/.exe/.bat 兄弟。
     *
     * <p>只影响"用哪个文件跑一下版本命令"，不改 {@code probe.path} 报出去的路径（那是接入草稿要写进
     * config/agents.yaml 的东西，动它得单独核对，不在这里顺手改）。
     */
    static String runnableFor(String path) {
        if (path == null || path.isBlank()) return path;
        File f = new File(path);
        if (!f.isFile()) return path;
        String name = f.getName();
        String low = name.toLowerCase(Locale.ROOT);
        if (low.contains(".")) return path;              // 已经带扩展名（.cmd/.exe/真身），照原样跑
        for (String ext : EXES) {
            File sib = new File(f.getParentFile(), name + ext);
            if (sib.isFile()) return sib.getAbsolutePath();
        }
        return path;
    }

    /** 跑一次版本命令拿第一行；失败不编版本号，返回 null 让界面显示"探到了但版本没读到"。 */
    private static String readVersion(String exe, List<String> args) {
        try {
            List<String> cmd = new ArrayList<>();
            String low = exe.toLowerCase(Locale.ROOT);
            if (low.endsWith(".cmd") || low.endsWith(".bat")) { cmd.add("cmd.exe"); cmd.add("/d"); cmd.add("/c"); }
            cmd.add(exe);
            cmd.addAll(args);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            ProcTree tree = ProcTree.watch(p);
            String text;
            try {
                // 读全部字节再交给 ProcOut.decode，而不是逐行按 UTF-8 解：
                // 本机原生命令行（cmd 包装、各家 .cmd、svn）吐的是 ANSI 代码页，硬按 UTF-8 逐行解
                // 会得到一串不可逆的 U+FFFD——实测 cursor 那句 GBK 的「拒绝访问。」在界面上就是一排黑方块。
                text = com.agenthub.core.ProcOut.decode(readBounded(p.getInputStream(), 8192));
                if (!p.waitFor(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    return null;
                }
                for (String line : text.split("\\R")) {
                    String s = line.trim();
                    if (!s.isEmpty()) return s.length() > 120 ? s.substring(0, 120) + "…" : s;
                }
                return null;
            } finally {
                // 版本命令同样经 cmd.exe 包一层：只杀包装层会把真 CLI 留在机器上（见 core/ProcTree）。
                String reaped = tree.reap();
                if (!reaped.startsWith("没有残留")) log.warn("版本探测 {} 进程树回收：{}", exe, reaped);
            }
        } catch (Exception ex) {
            log.debug("版本探测失败 {}: {}", exe, ex.toString());
            return null;
        }
    }

    /** 有上限地把管道读空：版本号本来就只有几十字节，超上限说明这条命令在刷屏，够了就收手。 */
    private static byte[] readBounded(InputStream in, int cap) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[2048];
        int n;
        while (buf.size() < cap && (n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        return buf.toByteArray();
    }

    // ---------------------------------------------------------------- 执行更新（用户点击触发）

    /**
     * 按目录里登记过的 {@code update.cmd} 真跑一次更新命令（集成卡片的「执行更新」按钮）。
     *
     * <p>边界（不可让）：
     * <ol>
     * <li><b>只跑目录里登记的命令</b>：请求只带 id，命令从 catalog/integrations.yaml（或 config 覆盖）里取，
     *     绝不接受前端传进来的任意命令行；没登记 pkg+cmd 的条目直接拒；</li>
     * <li><b>不自动、不静默</b>：只在用户点按钮时执行，同步等结果并把输出原样带回界面，失败连退出码一起说；</li>
     * <li>同一家同时只跑一条；子进程 PATH 前面补上这家探测到的目录（mcode 这类不在 PATH 上的裸命令也能执行）；</li>
     * <li>进程走 cmd.exe 时用 {@link ProcTree} 看住整棵进程树，超时/结束统一回收，别把真 CLI 留在后台。</li>
     * </ol>
     */
    public Map<String, Object> runUpdate(Entry e, Probe p, int timeoutSec) {
        Update up = e.update();
        if (!up.usable()) throw new IllegalStateException("集成目录里这一条没登记完整的更新命令（update.pkg 与 update.cmd 都要有），平台不猜着跑。");
        if (!UPDATING.add(e.id())) throw new IllegalStateException("这一家的更新命令正在执行，等它这一次跑完再看。");
        long t0 = System.currentTimeMillis();
        Process proc = null;
        ProcTree tree = null;
        boolean laneHeld = false;
        try {
            // 排队等前一条更新让路（上限同样是整个超时）；没排上就如实说「没执行」，绝不动手
            laneHeld = UPDATE_LANE.tryLock(Math.max(5, timeoutSec), TimeUnit.SECONDS);
            if (!laneHeld) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", false); out.put("id", e.id()); out.put("name", e.name());
                out.put("command", up.cmd().trim()); out.put("ms", System.currentTimeMillis() - t0);
                out.put("output", ""); out.put("notRun", true);
                out.put("error", "前面还有别家的更新在跑，等了 " + timeoutSec + " 秒没排上，这一条没有执行（本机文件没被动）");
                return out;
            }
            long queuedMs = System.currentTimeMillis() - t0;
            String cmd = up.cmd().trim();
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            List<String> argv = new ArrayList<>();
            if (windows) { argv.add("cmd.exe"); argv.add("/d"); argv.add("/s"); argv.add("/c"); argv.add(cmd); }
            else { argv.add("/bin/sh"); argv.add("-c"); argv.add(cmd); }
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            String work = System.getProperty("java.io.tmpdir");
            if (work != null && !work.isBlank()) pb.directory(new File(work));
            // 探测到的可执行文件目录补到 PATH 前面：catalog 里写的是裸命令名（如 mcode update），
            // 它不在系统 PATH 上、只靠 extraPaths / 注册表 wired 路径探到，这里补上才找得到。
            if (p != null && p.found() && p.path() != null && !p.path().isBlank()) {
                File pf = new File(p.path());
                File dir = pf.isFile() ? pf.getParentFile() : pf;
                if (dir != null && dir.isDirectory()) {
                    String oldKey = null, oldVal = "";
                    for (String k : new ArrayList<>(pb.environment().keySet())) {
                        if (k.equalsIgnoreCase("PATH")) { oldKey = k; oldVal = pb.environment().get(k); break; }
                    }
                    if (oldKey != null) pb.environment().remove(oldKey);
                    pb.environment().put("PATH", dir.getAbsolutePath() + File.pathSeparator + (oldVal == null ? "" : oldVal));
                }
            }
            proc = pb.start();
            tree = ProcTree.watch(proc);
            final Process fp = proc;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = fp.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (buf) {
                            int room = 2_000_000 - buf.size();
                            if (room > 0) buf.write(b, 0, Math.min(n, room));
                        }
                    }
                } catch (IOException ignore) { /* 进程被回收时管道会断，正常 */ }
            }, "integration-update-reader");
            reader.setDaemon(true);
            reader.start();
            boolean done = proc.waitFor(Math.max(5, timeoutSec), TimeUnit.SECONDS);
            int code;
            if (!done) {
                proc.destroyForcibly();
                proc.waitFor(3, TimeUnit.SECONDS);
                code = -1;
            } else {
                code = proc.exitValue();
            }
            reader.join(2000);
            byte[] raw;
            synchronized (buf) { raw = buf.toByteArray(); }
            String output = com.agenthub.core.ProcOut.decode(raw);
            boolean truncated = false;
            if (output.length() > 20_000) {
                truncated = true;
                output = "…（前面省略 " + (output.length() - 20_000) + " 字）\n" + output.substring(output.length() - 20_000);
            }
            long ms = System.currentTimeMillis() - t0;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", done && code == 0);
            out.put("id", e.id());
            out.put("name", e.name());
            out.put("command", cmd);
            out.put("pkg", up.pkg());
            out.put("exitCode", code);
            out.put("timedOut", !done);
            out.put("truncated", truncated);
            out.put("ms", ms);
            out.put("queuedMs", queuedMs);
            out.put("output", output);
            if (queuedMs > 1000) out.put("note", "前面有别的更新在跑，这一条排队等了 " + (queuedMs / 1000) + " 秒才开工");
            if (!done) out.put("error", "更新命令超时（" + timeoutSec + " 秒）已终止（退出码不可用）");
            else if (code != 0) out.put("error", "更新命令退出码 " + code + "（看下面输出末尾的原因）");
            // 没跑成的更新要当场回答「这家现在还能不能用」：npm 系更新被中断时旧版本可能已经卸掉、
            // 新的还没落完——这正是用户实报的「更新失败，整个通道不能用」。重探一次，找不到就明说并给补救办法。
            if (!(done && code == 0)) {
                try {
                    if (!probe(e).found()) {
                        out.put("missingAfter", true);
                        out.put("error", String.valueOf(out.get("error"))
                            + "。更新没跑完，这一家的命令现在找不到了（旧版本已被卸掉、新的没装上）——"
                            + "再点一次「执行更新」通常就能装回来；装不回来就照卡片里登记的命令在终端里跑。");
                    }
                } catch (Exception ignore) { /* 重探本身失败不拖累更新结论 */ }
            }
            log.info("集成中心执行更新 {}：{}（退出码 {}，{} ms，输出 {} 字）", e.id(), cmd, code, ms, output.length());
            return out;
        } catch (Exception ex) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("id", e.id());
            out.put("name", e.name());
            out.put("command", up.cmd());
            out.put("ms", System.currentTimeMillis() - t0);
            out.put("output", "");
            out.put("error", "更新命令没跑起来：" + ex.getMessage());
            return out;
        } finally {
            if (tree != null) {
                String reaped = tree.reap();
                if (!reaped.startsWith("没有残留")) log.warn("集成更新 {} 进程树回收：{}", e.id(), reaped);
            } else if (proc != null && proc.isAlive()) {
                proc.destroyForcibly();
            }
            if (laneHeld) UPDATE_LANE.unlock();
            UPDATING.remove(e.id());
        }
    }

    // ---------------------------------------------------------------- 草稿与写入

    /**
     * 生成 config/agents.yaml 的一段条目。argsOverride 给定时用它（界面上手填的场景），
     * 否则用目录里的 acpArgs。commandOverride 同理——命令名未知的目录项也能靠它接进去。
     */
    public String draft(Entry e, Probe p, String commandOverride, List<String> argsOverride) {
        String id = safeId(e.id());
        String exe = commandOverride != null && !commandOverride.isBlank() ? commandOverride.trim()
            : (p != null && p.found() ? p.path() : e.command());
        List<String> args = argsOverride != null && !argsOverride.isEmpty() ? argsOverride : e.acpArgs();
        StringBuilder sb = new StringBuilder();
        sb.append("  # ↓ 「集成中心」").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
          .append(" 写入：").append(e.name()).append(" · ACP stdio");
        if (p != null && p.found()) sb.append("（探测：").append(p.how()).append(p.version() == null ? "" : " · " + p.version()).append("）");
        sb.append('\n');
        sb.append("  - id: ").append(id).append('\n');
        sb.append("    name: ").append(yamlScalar(e.name())).append('\n');
        sb.append("    kind: ACP\n");
        sb.append("    command: ").append(yamlScalar(exe.replace('\\', '/'))).append('\n');
        sb.append("    args: [");
        for (int i = 0; i < args.size(); i++) sb.append(i > 0 ? ", " : "").append(yamlScalar(args.get(i)));
        sb.append("]\n");
        sb.append("    capabilities: [codegen, refactor, review, research]\n");
        sb.append("    streaming: true\n");
        sb.append("    longRunning: true\n");
        sb.append("    costTier: quota        # 它自己带登录态与额度，不吃本平台的 8317 网关\n");
        sb.append("    latencyClass: medium\n");
        sb.append("    fileAccess: true\n");
        sb.append("    parallelSafe: false       # 它会往工作目录写盘：两家并写同一目录会互相覆盖，所以不进赛马名单\n");
        // 图片走 ACP 的 image 内容块。这一行只负责让闸门放行，真正的依据是它自己 initialize 帧里报的
        //   promptCapabilities.image——AcpAdapter 发 prompt 前会再读一次，报 false 就当场失败并把它的原话贴进时间线，
        //   不会悄悄发一张没图的题。所以「接入时声明、发问时按它自报的算」是两层，不是一层。
        sb.append("    imageInput: acp-block     # 图按 ACP 内容块发；能不能吃由它 initialize 自报的 promptCapabilities.image 说了算\n");
        sb.append("    priority: 40\n");
        sb.append("    enabled: true\n");
        return sb.toString();
    }

    /**
     * 追加草稿到 config/agents.yaml，然后热加载。
     * 写之前把原文备份进 runtime/data/integrations/（那是本工具自己的目录，删除体检的围栏也覆盖得到）；
     * 解析失败当场退回原文——坏一次写入不能把已有通道一起弄没。
     */
    public Map<String, Object> apply(Config cfg, Entry e, String commandOverride, List<String> argsOverride) throws IOException {
        Path agents = cfg.root.resolve("config/agents.yaml");
        String text = Files.readString(agents, StandardCharsets.UTF_8);
        if (cfg.agents.containsKey(e.id())) {
            throw new IllegalStateException("注册表里已经有 id=" + e.id() + "，先删掉那一条再接");
        }
        if (!e.redline().isEmpty()) throw new IllegalStateException("这条踩着平台红线，不写入：" + e.redline());
        String block = draft(e, probe(e), commandOverride, argsOverride);
        Path dir = cfg.dataDir.resolve("integrations");
        Files.createDirectories(dir);
        Path bak = dir.resolve("agents-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".yaml");
        Files.copy(agents, bak, StandardCopyOption.REPLACE_EXISTING);
        String merged = (text.endsWith("\n") ? text : text + "\n") + "\n" + block;
        Files.writeString(agents, merged, StandardCharsets.UTF_8);
        int n;
        try {
            n = cfg.reloadAgents();
        } catch (Exception ex) {
            Files.writeString(agents, text, StandardCharsets.UTF_8);   // 退回原文，再把原因抛出去
            throw new IllegalStateException("新写入的条目没能解析，已退回原文（备份：" + bak + "）：" + ex.getMessage(), ex);
        }
        log.info("集成中心写入 {} → config/agents.yaml 现有 {} 家，备份 {}", e.id(), n, bak);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.id());
        out.put("written", block);
        out.put("agentsFile", agents.toString());
        out.put("backup", bak.toString());
        out.put("agentCount", n);
        out.put("reloaded", true);
        return out;
    }

    /**
     * 这一条能不能删。预演与真删共用同一份判定，界面上"按钮点下去才告诉我不行"是最差的体验。
     * gateway 是平台自己的免费通道：赛马汇总结论与会话摘要（TaskService.askFree）按 id 写死用它，
     * 删掉之后那两件事会静默不做了——这种"看不见的坏掉"必须在动手前拦住，而不是等用户回头猜。
     */
    private static void assertRemovable(Config cfg, String id) {
        if (id == null || id.isBlank()) throw new IllegalStateException("没说要删哪个通道");
        if ("gateway".equals(id)) {
            throw new IllegalStateException("gateway 这条不能删：赛马的汇总结论、会话摘要都写死用它，"
                + "删了这两件事会静默失效（界面上看不出任何错）。网关地址要换请改 config/agenthub.yaml 的 gateway.*；"
                + "不想在任务里用它就别选这一家。");
        }
        // 摘掉最后一家 enabled 的通道＝把路由逼到无处可去，界面上"删完发现没人能跑"比"这个不给删"难查得多。
        long usable = cfg.agents.values().stream().filter(AgentProfile::enabled).count();
        AgentProfile self = cfg.agents.get(id);
        if (self != null && self.enabled() && usable <= 1) {
            throw new IllegalStateException("这是注册表里唯一一家 enabled 的通道（" + id + "）：删了就没有任何能路由的执行者。"
                + "要先试别的，请在 config/agents.yaml 里补一条 enabled 的再接着删。");
        }
    }

    /**
     * 这一家通道占的是哪几行（闭区间 [from,to]，0 基）。
     * 往上只收"和条目首行同缩进的注释"——集成中心写入时那行横幅就是同缩进；
     * 文件头部那些缩进 0 的说明注释不属于某一家，不能跟着一起删。
     * 往下收到第一个"缩进不比首行深"的非空行为止（那是下一家，或者下一段配置）。
     */
    private static int[] cutOf(List<String> lines, String id) {
        int item = -1, dashCol = 0;
        for (int i = 0; i < lines.size(); i++) {
            java.util.regex.Matcher mm = ITEM_ID.matcher(lines.get(i));
            if (!mm.matches()) continue;
            if (id.equals(unquote(mm.group(1)))) { item = i; dashCol = col(lines.get(i)); break; }
        }
        if (item < 0) throw new IllegalStateException("config/agents.yaml 里没有 id=" + id + " 这一条（可能已经删过了）");
        int from = item;
        while (from > 0) {
            String prev = lines.get(from - 1);
            if (col(prev) == dashCol && prev.trim().startsWith("#")) from--; else break;
        }
        int to = item;
        for (int j = item + 1; j < lines.size(); j++) {
            String l = lines.get(j);
            if (l.isBlank()) continue;                     // 空行先跳过：只有确认后面还是本条目的行才算进来
            if (col(l) > dashCol) to = j; else break;
        }
        return new int[]{from, to};
    }

    /** 按任意换行切行并保留结尾的空行（limit=-1）。预演（{@link #removePreview}）与真删（{@link #remove}）
     *  都走这一种切法——两边切得不一样，界面上摊开给人看的行号就不是真要被砍的那几行。 */
    private static List<String> linesOf(String text) {
        // \\R＝正则的"任意换行"：CRLF 与 LF 都算一个分隔符，切出来的行不会挂着 \r
        return new ArrayList<>(Arrays.asList(text.split("\\R", -1)));
    }

    /** 只算不改盘：界面上先摊开「点移除会砍掉哪几行」，看清楚再动手。与真删共用 {@link #cutOf}。 */
    public Map<String, Object> removePreview(Config cfg, String id) throws IOException {
        assertRemovable(cfg, id);
        Path agents = cfg.root.resolve("config/agents.yaml");
        String text = Files.readString(agents, StandardCharsets.UTF_8);
        List<String> lines = linesOf(text);
        int[] cut = cutOf(lines, id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("removed", String.join("\n", lines.subList(cut[0], cut[1] + 1)));
        out.put("agentsFile", agents.toString());
        out.put("agentCount", cfg.agents.size());
        out.put("note", "移除＝从注册表里摘掉这一条，本机那个 CLI 一个字节都不动（还在 PATH 上，集成中心照样探得到）。"
            + "写之前整份备份进 runtime/data/integrations/，上面这几行也原样留在返回里，贴回去就恢复。");
        return out;
    }

    /**
     * 从 config/agents.yaml 里摘掉一家通道（界面上的「移除」）。
     *
     * 与 {@link #apply} 对称的三道保险：整份先备份进 runtime/data/integrations/、写坏了解析不通过当场退回原文、
     * 摘掉的那几行原样返回给界面显示（要恢复就贴回 agents.yaml，或回集成中心重新接入一次）。
     * 删的是注册表里的**条目**，不是本机那个 CLI——它还在 PATH 上，探测照样探得到。
     */
    public Map<String, Object> remove(Config cfg, String id) throws IOException {
        assertRemovable(cfg, id);
        Path agents = cfg.root.resolve("config/agents.yaml");
        String text = Files.readString(agents, StandardCharsets.UTF_8);
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = linesOf(text);
        AgentProfile self = cfg.agents.get(id);

        int[] cut = cutOf(lines, id);
        List<String> removed = new ArrayList<>(lines.subList(cut[0], cut[1] + 1));
        List<String> kept = new ArrayList<>(lines.subList(0, cut[0]));
        kept.addAll(lines.subList(cut[1] + 1, lines.size()));
        // 期望条目数必须在动笔之前定下来：reloadAgents() 会整张换掉 cfg.agents，
        // 写完再取 cfg.agents.size() 就成了「拿删完的数量再减一」，闸把自己也判成删除失败并退回原文。
        long expect = self != null ? cfg.agents.size() - 1
            : lines.stream().filter(l -> ITEM_ID.matcher(l).matches()).count() - 1;

        Path dir = cfg.dataDir.resolve("integrations");
        Files.createDirectories(dir);
        Path bak = dir.resolve("agents-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".yaml");
        Files.copy(agents, bak, StandardCopyOption.REPLACE_EXISTING);
        String merged = String.join(nl, kept);
        Files.writeString(agents, merged, StandardCharsets.UTF_8);
        int n;
        try {
            n = cfg.reloadAgents();
        } catch (Exception ex) {
            Files.writeString(agents, text, StandardCharsets.UTF_8);
            throw new IllegalStateException("删完的 agents.yaml 没能解析，已退回原文（备份：" + bak + "）：" + ex.getMessage(), ex);
        }
        // 少删一行（比如把下一家的首行一起吃掉）会静默少一家通道：用条目数当闸，数量不对就整批退回。
        if (n != expect) {
            Files.writeString(agents, text, StandardCharsets.UTF_8);
            int back = cfg.reloadAgents();
            throw new IllegalStateException("删除后注册表变成 " + n + " 家，与预期的 " + expect
                + " 家对不上（说明砍掉的行数不对），已整份退回原文（注册表恢复 " + back + " 家，备份：" + bak + "）");
        }
        log.info("集成中心移除 {} ← config/agents.yaml 现有 {} 家，备份 {}", id, n, bak);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("removed", String.join("\n", removed));
        out.put("agentsFile", agents.toString());
        out.put("backup", bak.toString());
        out.put("agentCount", n);
        out.put("reloaded", true);
        out.put("note", "已从注册表摘掉这一条；本机那个 CLI 没动，重装或改回配置随时能再接进来。");
        return out;
    }

    /** `  - id: zcode` 这类条目首行；组 1 是 id 原文（可能带引号）。 */
    private static final java.util.regex.Pattern ITEM_ID =
        java.util.regex.Pattern.compile("^\\s*-\\s*id:\\s*(.*?)\\s*$");

    /** 条目块里的 `enabled: true|false` 那一行。组 3 原样留着（值后面可能挂着行尾注释），
     *  改的时候只换组 2 —— 把注释一起吃掉，等于顺手删了人家手写的一句为什么。 */
    private static final java.util.regex.Pattern ENABLED_LINE =
        java.util.regex.Pattern.compile("^(\\s*enabled:\\s*)(true|false)(\\s*(?:#.*)?)$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 停用/启用这一家通道的护栏（预演与真改共用，两边判得不一样是最差的体验）。
     * 与 {@link #assertRemovable} 同源的两条理由：
     * ① gateway 被赛马汇总结论与会话摘要按 id 写死用着——停用之后那两件事会静默不做，界面看不出任何错；
     * ② 最后一家 enabled 的通道不许再停：停完就没有任何能路由的执行者，
     *    而"点下发才告诉没人能跑"比"这一家不给停"难查得多。
     * 与删除不同的是：**没拦**"有未结束的任务点名这一家"——停用不删条目，在跑的那一轮照跑完，
     * 排队的那条到下发口会被路由挡下并说明原因，那是看得见的失败，不是静默丢失。
     */
    private static void assertToggleable(Config cfg, String id, boolean on) {
        if (id == null || id.isBlank()) throw new IllegalStateException("没说要停用哪个通道");
        if (!cfg.agents.containsKey(id)) throw new IllegalStateException("注册表里没有 id=" + id + " 这一家");
        if (!on) {
            if ("gateway".equals(id)) {
                throw new IllegalStateException("gateway 这条不能停用：赛马的汇总结论、会话摘要都写死用它，"
                    + "停掉之后那两件事会静默不做（界面上看不出任何错）。不想用它就别在任务里选这一家。");
            }
            AgentProfile self = cfg.agents.get(id);
            long usable = cfg.agents.values().stream().filter(AgentProfile::enabled).count();
            if (self != null && self.enabled() && usable <= 1) {
                throw new IllegalStateException("这是注册表里唯一一家 enabled 的通道（" + id + "）：停掉就没有任何能路由的执行者。"
                    + "要先试别的，请先把另一家启用起来。");
            }
        }
    }

    /** 这一家的 `enabled:` 行在整份文件的第几行；块里没有就返回 -1（真改时在块尾补一行）。 */
    private static int enabledLineOf(List<String> lines, int[] cut) {
        for (int i = cut[0]; i <= cut[1]; i++) if (ENABLED_LINE.matcher(lines.get(i)).matches()) return i;
        return -1;
    }

    /**
     * 停用/启用的预演：只算不改盘，把「改哪一行、从什么改成什么」原样摊给界面。
     * 与 {@link #setEnabled} 共用 {@link #cutOf}＋{@link #ENABLED_LINE}——预演说改 A 行、点下去改了 B 行是不允许的。
     */
    public Map<String, Object> enabledPreview(Config cfg, String id, boolean on) throws IOException {
        assertToggleable(cfg, id, on);
        Path agents = cfg.root.resolve("config/agents.yaml");
        List<String> lines = linesOf(Files.readString(agents, StandardCharsets.UTF_8));
        int[] cut = cutOf(lines, id);
        int at = enabledLineOf(lines, cut);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("enabled", on);
        out.put("agentsFile", agents.toString());
        out.put("agentCount", cfg.agents.size());
        if (at >= 0) {
            java.util.regex.Matcher m = ENABLED_LINE.matcher(lines.get(at));
            m.matches();
            out.put("lineNo", at + 1);
            out.put("before", lines.get(at));
            out.put("after", m.group(1) + (on ? "true" : "false") + m.group(3));
        } else {
            out.put("lineNo", cut[1] + 2);
            out.put("before", "（这一家没写 enabled，按启用处理）");
            out.put("after", "    enabled: " + (on ? "true" : "false") + "        # 「Agents」页停用/启用写入");
        }
        out.put("note", "停用＝只是暂时不用这一家：条目还在 config/agents.yaml 里，改的就是上面这一行。"
            + "它不再出现在下发名单里，历史任务与运行档案一个都不动；点「启用」就原样回来。"
            + "要彻底摘掉条目请用「移除」（那个会砍掉整段，本机 CLI 同样不动）。");
        return out;
    }

    /**
     * 停用 / 启用一家通道（界面上「移除」旁边那一枚）。**只改 enabled 那一行**，条目、其余字段、
     * 本机那个 CLI 与历史任务一概不碰——用户要的是"暂时不用"，不是"删掉"。
     *
     * <p>为什么改配置文件而不是在库里另开一份开关：注册表里"能不能用"这件事已经有六处在判
     * （{@code Router.route}、{@code TaskService} 两处下发口、{@code ModelCatalog} 名单、
     * {@code Router.fanoutBlock} 赛马资格、集成页健康列），全部认 {@code AgentProfile.enabled()}。
     * 再叠一层"界面停用了但配置还 enabled"就是第二个口径——这个仓库吃过两次两个口径的亏。
     *
     * <p>与 {@link #remove} 对称的三道保险：整份先备份进 runtime/data/integrations/、写坏解析不通退回原文、
     * 改完当场回读注册表核对"这一家现在真的是 on/off 了没"（对不上就整份退回，绝不留下半改状态）。
     */
    public Map<String, Object> setEnabled(Config cfg, String id, boolean on) throws IOException {
        assertToggleable(cfg, id, on);
        Path agents = cfg.root.resolve("config/agents.yaml");
        String text = Files.readString(agents, StandardCharsets.UTF_8);
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = linesOf(text);
        int[] cut = cutOf(lines, id);
        int before = cfg.agents.size();
        int at = enabledLineOf(lines, cut);
        String newLine;
        if (at >= 0) {
            java.util.regex.Matcher m = ENABLED_LINE.matcher(lines.get(at));
            m.matches();
            newLine = m.group(1) + (on ? "true" : "false") + m.group(3);
            lines.set(at, newLine);
        } else {
            // 块里没写 enabled：Config 的默认值就是 true，要停它就得补一行；补在块尾，缩进照块里其它字段。
            at = cut[1] + 1;
            newLine = "    enabled: " + (on ? "true" : "false") + "        # 「Agents」页停用/启用写入";
            lines.add(at, newLine);
        }

        Path dir = cfg.dataDir.resolve("integrations");
        Files.createDirectories(dir);
        Path bak = dir.resolve("agents-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".yaml");
        Files.copy(agents, bak, StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(agents, String.join(nl, lines), StandardCharsets.UTF_8);
        int n;
        try {
            n = cfg.reloadAgents();
        } catch (Exception ex) {
            Files.writeString(agents, text, StandardCharsets.UTF_8);
            throw new IllegalStateException("改完的 agents.yaml 没能解析，已退回原文（备份：" + bak + "）：" + ex.getMessage(), ex);
        }
        AgentProfile now = cfg.agents.get(id);
        // 两道当场回读：家数不许变（改串了行会多吃/少吃一家）、这一家的 enabled 必须真翻过来。
        if (n != before || now == null || now.enabled() != on) {
            Files.writeString(agents, text, StandardCharsets.UTF_8);
            int back = cfg.reloadAgents();
            throw new IllegalStateException("改完回读对不上（注册表 " + n + " 家/预期 " + before
                + " 家，这一家 enabled=" + (now == null ? "读不到" : now.enabled()) + "/预期 " + on
                + "），已整份退回原文（恢复 " + back + " 家，备份：" + bak + "）");
        }
        log.info("集成中心{} {} ← config/agents.yaml 第 {} 行改成「{}」，注册表 {} 家，备份 {}",
            on ? "启用" : "停用", id, at + 1, newLine.trim(), n, bak);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("enabled", on);
        out.put("lineNo", at + 1);
        out.put("line", newLine.trim());
        out.put("agentsFile", agents.toString());
        out.put("backup", bak.toString());
        out.put("agentCount", n);
        out.put("reloaded", true);
        out.put("note", on ? "已启用：这一家重新回到下发名单里了。"
            : "已停用：条目还在 config/agents.yaml，只是不再出现在下发名单里；历史任务与运行档案一个没动，点「启用」随时回来。");
        return out;
    }

    /** 行首第一个非空白字符的列号（0 基），就是 YAML 的缩进深度：{@link #cutOf} 靠它划条目的上下边界。
     *  整行都是空白时返回行长而不是 0——0 在这一处只可能表示「贴着行首的顶层行」，别让空行冒充它。 */
    private static int col(String line) {
        for (int i = 0; i < line.length(); i++) if (!Character.isWhitespace(line.charAt(i))) return i;
        return line.length();
    }

    /** 成对的首尾引号才剥（只有一边、或整串就一个引号字符都原样返回）。
     *  只服务 {@link #cutOf} 里的 id 比对：YAML 转义不在这里管，所以带反斜杠的写法会连着反斜杠一起比，
     *  这也是条目首行的 id 要靠 {@link #safeId} 限成干净小写名的原因。 */
    private static String unquote(String v) {
        String s = v.trim();
        if (s.length() > 1 && (s.charAt(0) == '"' || s.charAt(0) == '\'') && s.charAt(s.length() - 1) == s.charAt(0)) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /** id 会直接变成 YAML 的键与界面上的名字，限死字符集，别让一次写入把配置结构改了。 */
    private static String safeId(String id) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{1,31}")) {
            throw new IllegalStateException("集成目录里的 id 只能是小写字母、数字、下划线和短横线（2~32 位），当前是：" + id);
        }
        return id;
    }

    /** 单个标量：带空格/冒号/引号的一律加引号，内部引号与反斜杠转义（值可能来自用户手填）。 */
    private static String yamlScalar(String v) {
        String s = v == null ? "" : v;
        if (s.contains("\n") || s.contains("\r")) throw new IllegalStateException("配置值里不能有换行：" + s);
        boolean needQuote = s.isEmpty() || s.matches(".*[:#\"'{}\\[\\],&*?|>-].*") || s.startsWith("-") || s.endsWith(" ");
        if (!needQuote) return s;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // ---------------------------------------------------------------- 读取工具

    private static InputStream resourceStream() {
        InputStream in = Integrations.class.getResourceAsStream(RESOURCE);
        if (in == null) throw new IllegalStateException("集成目录缺失：" + RESOURCE + "（jar 里的 catalog/ 没打进去？）");
        return in;
    }

    /** 提前把文件打开，异常里带上路径：{@link #readYaml} 只拿到一个流，说不出坏的是哪个文件，
     *  而 config/integrations.yaml 是本机可写的覆盖层，坏了必须当场指得出文件名，不能只回一句「读取失败」。 */
    private static InputStream open(Path p) {
        try {
            return Files.newInputStream(p);
        } catch (IOException e) {
            throw new IllegalStateException("读不了 " + p + "：" + e.getMessage(), e);
        }
    }

    /**
     * 读一份 YAML 成映射，两类问题分开说：顶层不是映射（写成列表、裸标量，或空文件读出 null）
     * 与根本读不出来，两个分支都带上 {@code what}——内置名单和覆盖层共用这一处，靠它区分是谁坏了。
     * 这里不兜一张空表：目录读成空等于界面上「一个可接入的 Agent 都没有」，
     * 那种假象必须抛出来让人去修文件，不能当成一份合法的名单跑下去。
     * 流在这里关掉（try-with-resources 接管传进来的 {@code in}）。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYaml(InputStream in, String what) {
        try (InputStream is = in) {
            Object o = new Yaml().load(is);
            if (!(o instanceof Map)) throw new IllegalStateException(what + " 不是一个映射（顶层要写 key: value）");
            return (Map<String, Object>) o;
        } catch (IOException e) {
            throw new IllegalStateException(what + " 读取失败：" + e.getMessage(), e);
        }
    }

    /** 取一个「列表的列表」字段（entries），只把里面的映射收进来：混进标量、嵌套列表或 null 都跳过，
     *  回已收到的那部分。这个键缺失回<b>空表</b>，调用方据此走「覆盖层没写条目」的分支，不抛。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) if (x instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        return out;
    }

    /** 把 YAML 里的一个列表摊成字符串。非列表（写成标量或映射）一律回空表，不抛。
     *  元素为 null 的那条是<b>跳过</b>而不是转成字符串——{@code String.valueOf(null)} 会给出字面量
     *  "null"，混进 extraPaths 就去查一个叫 null 的路径，混进 acpArgs 就当参数传给 Agent 了。 */
    private static List<String> list(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) if (x != null) out.add(String.valueOf(x));
        return out;
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
    private static String orDefault(String v, String d) { return v == null || v.isBlank() ? d : v; }
}
