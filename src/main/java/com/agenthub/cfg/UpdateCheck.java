package com.agenthub.cfg;

import com.agenthub.cfg.Integrations.Entry;
import com.agenthub.cfg.Integrations.Probe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「已接入的 CLI 有没有新版本」（06 的 Z3）。
 *
 * <p>三条口径是被硬约束逼出来的，改这个类之前先读这段：
 * <ul>
 *   <li><b>只问版本号，不自动装东西。</b>整个类只发一种请求：{@code GET <更新源>/<包名>/latest}，
 *       只读回包里的 {@code version}（没有就退到 {@code dist-tags.latest}）。本类不下载、不自动执行任何
 *       第三方安装命令；升级只在用户在集成卡片里显式点「执行更新」时，由 {@link Integrations#runUpdate}
 *       按目录里核对过的 update.cmd 跑一次（输出当场回显，不自动、不静默）。</li>
 *   <li><b>包名必须是核对过的，不猜。</b>只有 {@code catalog/integrations.yaml} 里显式写了
 *       {@code update.pkg} 与 {@code update.cmd} 两条的条目才查。没写的恒显「没登记更新源 · 平台不猜」——
 *       反例是 opencode：npm 上的 opencode-ai 与本机桌面版自带的 CLI 是两条产品线、两套版本号
 *       （本机 2.0.20 对 npm 1.19.3），照命令名猜个包登记上去，就会把「有新版」报成一份降级邀请。</li>
 *   <li><b>「没查到」与「没问题」是两件事。</b>状态机把 latest / behind / ahead / checking / error /
 *       noversion（本机版本号读不出数字）/ missing（本机没装）/ unconfigured（没登记）/ disabled（开关关了）
 *       分开报，每一档在界面上都有独立文案。绝不把"这一次没问到"显示成"已是最新"。</li>
 * </ul>
 *
 * <p>网络请求一律在后台单线程里发。界面拉目录（{@link Integrations#view}）只读当前结论，
 * 所以镜像源不通、慢、被墙都不会拖慢集成页。
 */
public final class UpdateCheck {
    private static final Logger log = LoggerFactory.getLogger(UpdateCheck.class);
    private static final String NPMJS = "https://registry.npmjs.org";
    /** 版本号形态：本机原话常带前缀（"codex-cli 0.163.0"、"2.1.252 (Claude Code)"），取第一段数字。 */
    private static final Pattern VERSION_CORE = Pattern.compile("\\d+(?:\\.\\d+)*");
    /** 启动后先等这么久再跑第一轮：那一刻要在建库、探网关、读注册表，公网请求排在后面才不抢首屏。 */
    private static final int STARTUP_DELAY_SEC = 15;

    /**
     * 一条目录项在界面上的更新结论。
     *
     * @param state  机器口径；前端只按它挑颜色与图标，不再自己判新旧（两套判据迟早会对撞）
     * @param latest 更新源自报的最新版号，没查到就是<b>空串</b>——绝不拿本机版本或别家的值填进来
     * @param local  本机探测到的版本原话（带前缀也原样留着，好让人跟卡里那一行对上）
     * @param label  中文结论，界面直接显示
     * @param reason 这一档为什么没值／失败原因原话；有值时也带一句"这是问谁问来的"
     */
    public record Result(String state, String latest, String local, String label, String reason, long at) {
        /**
         * 摊给界面的六个键恒在，缺值一律写空串而不是 null（这是本类型的约定，和 {@code Probe.toMap} 相反）：
         * latest 没查到就是 ""，前端不许拿它跟 local 自己比——判新旧只认 {@code state}，两套判据迟早对撞。
         * {@code at} 是这一次问到的毫秒时刻；disabled/unconfigured/missing/noversion/checking 这五档
         * 压根没发过请求，填 0，界面据此不说「X 分钟前查过」。
         */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state); m.put("latest", latest); m.put("local", local);
            m.put("label", label); m.put("reason", reason); m.put("at", at);
            return m;
        }
    }

    /** 一个包名对应一次拉取。pending＝正在后台问、还没回。 */
    private static final class Fetch {
        volatile String latest;
        volatile String error;
        volatile boolean pending;
        volatile long at;
    }

    private final Config cfg;
    private final Integrations catalog;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    /** 包名 → 拉取结果。按包缓存而不是按条目：两家目录项登记同一个包时不必问两次。 */
    private final Map<String, Fetch> fetches = new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledExecutorService timer =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agenthub-update-check");
            t.setDaemon(true);                 // 守护线程：服务退出不该被一次查更新拖住
            return t;
        });
    /** 「这个 latest 是问谁问来的」的中文说明，第一次定源时写好，界面上恒显，不让人以为官方源是唯一天花板。 */
    private volatile String registryNote = "";
    private volatile long lastRunAt;

    public UpdateCheck(Config cfg, Integrations catalog) {
        this.cfg = cfg;
        this.catalog = catalog;
    }

    /** 没装配这个组件时的兜底状态（测试与"查更新整体不可用"两种场景共用，界面上照样有话说）。 */
    public static Result off(Probe p) {
        return new Result("disabled", "", p == null || p.version() == null ? "" : p.version(),
            "查更新不可用", "这个服务实例没装配查更新组件。", 0);
    }

    /**
     * {@link #status()} 的「这个组件压根没装配」版本：{@code Integrations.view} 在 {@code uc == null}
     * 时发这一份，界面照样有话说。
     * 键名与 {@link #status()} 同源，但<b>故意不给 intervalMinutes / timeoutSeconds</b>：
     * 没有这个 bean 就没有「每几分钟问一轮、单次超时几秒」可说，前端把这两项显示成「—」，
     * 补一个看起来合理的数（比如 720）就变成界面在谎报配置。
     * 这里的 {@code enabled=false} 说的也不是配置被关了，是没有这个 bean；registry 与 registrySource
     * 留空串＝「更新源是谁」不知道，不许拿 npm 官方源那串顶上。
     */
    public static Map<String, Object> offStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", false);
        m.put("registry", "");
        m.put("registrySource", "");
        m.put("lastRunAt", 0L);
        return m;
    }

    /** 定时自动查第一轮 + 之后按 interval 反复。开关关了就直接不启。 */
    public void start() {
        if (!cfg.updateCheckEnabled || catalog == null) {
            log.info("查更新：开关={}，没有启动定时任务", cfg.updateCheckEnabled);
            return;
        }
        long periodMin = Math.max(10, cfg.updateCheckIntervalMin);
        timer.scheduleWithFixedDelay(() -> {
            try {
                refresh(catalog.entries(), false);
            } catch (Exception e) {
                log.warn("定时查更新出错（{} 分钟后的下一轮还会再试）：{}", cfg.updateCheckIntervalMin, e.toString());
            }
        }, STARTUP_DELAY_SEC, periodMin * 60, java.util.concurrent.TimeUnit.SECONDS);
        log.info("查更新：已启动，间隔 {} 分钟，更新源 {}", cfg.updateCheckIntervalMin, registry());
    }

    public void stop() { timer.shutdownNow(); }

    /**
     * 界面每拉一次目录就调这里一次。<b>本身不发网络请求</b>：只把"没查过 / 已过期"的包排进后台队列，
     * 当场给出的状态是 checking。这样公网不通也不会让集成页转圈。
     */
    void kick(List<Entry> entries) { refresh(entries, false); }

    /** 界面上点「查更新」：忽略 TTL 重问一遍，照样是异步的。 */
    public void forceRefresh() {
        if (catalog != null) refresh(catalog.entries(), true);
    }

    /**
     * 把「该问的包」排进后台队列——<b>本方法自己不发请求</b>，所以界面每拉一次目录都调它也不会卡在公网超时上。
     * 去重按<b>包名</b>而不是按目录条目（两家登记同一个包只问一次）；置 pending、判 TTL、入队三步必须在
     * {@code fetches} 这把锁里一次做完，否则两次并发 kick 会把同一个包各排一份， timer 里问两遍。
     * TTL 与定时周期同源，都是 {@code max(10, update-check.interval-minutes)} 分钟——Config 已经拒过
     * 小于 10 的配置，这里的下限是双保险，别让改坏配置的人把平台变成压镜像源的脚本。
     * {@code lastRunAt} 记的是「这一批排进队列」的时刻，不是每个包问完的时刻：队是单线程串行消费的，
     * 后者只会比界面显示的数字更晚，还会让人以为一次网络抖动没跑完。
     * 一个包都没到期的时候直接返回，不碰 timer、也不改 lastRunAt。
     * @param force true＝用户点名点了「查更新」：忽略 TTL 重问，并当场把旧的 latest/error 清掉，
     *              这一轮没回来之前不让人取到上一轮的号；
     *              false＝界面刷新带来的被动问，失败结果照 TTL 复用——每刷一次页面就撞一次公网，
     *              只会把源问烦，问不出新结论。
     */
    private void refresh(List<Entry> entries, boolean force) {
        if (!cfg.updateCheckEnabled) return;
        long ttl = Math.max(10, cfg.updateCheckIntervalMin) * 60_000L;
        List<String> due = new ArrayList<>();
        synchronized (fetches) {
            for (Entry e : entries) {
                Integrations.Update u = e.update();
                if (!u.usable()) continue;
                String pkg = u.pkg();
                Fetch f = fetches.computeIfAbsent(pkg, k -> new Fetch());
                if (f.pending) continue;
                // 失败结果也照 TTL 复用：每刷一次页面就撞一次公网，只会把镜像源问烦，问不出新结论。
                if (!force && f.at > 0 && System.currentTimeMillis() - f.at < ttl) continue;
                f.pending = true;
                if (force) { f.latest = null; f.error = null; }
                due.add(pkg);
            }
        }
        if (due.isEmpty()) return;
        lastRunAt = System.currentTimeMillis();
        timer.execute(() -> {
            for (String pkg : due) {
                Fetch f;
                synchronized (fetches) { f = fetches.get(pkg); }
                if (f == null) continue;
                try {
                    f.latest = fetchLatest(pkg);
                    f.error = null;
                } catch (Exception ex) {
                    f.latest = null;
                    f.error = rootMsg(ex);
                    log.info("查更新 {} 失败：{}", pkg, ex.toString());
                } finally {
                    f.at = System.currentTimeMillis();
                    f.pending = false;
                }
            }
        });
    }

    /** 当前结论。纯查表，不发请求，所以每渲染一张卡调一次也不花钱。 */
    public Result stateFor(Entry e, Probe p) {
        String local = p == null || p.version() == null ? "" : p.version();
        if (!cfg.updateCheckEnabled) {
            return new Result("disabled", "", local, "查更新已关",
                "config/agenthub.yaml 的 update-check.enabled=false——关掉之后一个请求都不会往外发。", 0);
        }
        Integrations.Update u = e.update();
        if (!u.usable()) {
            return new Result("unconfigured", "", local, "没登记更新源 · 平台不猜",
                "名单里没写它的 update.pkg / update.cmd。不拿命令名去猜包名：npm 上同名的东西未必是它"
                    + "（opencode 正是这种——npm 的 opencode-ai 与本机桌面版 CLI 不是一条线）。", 0);
        }
        if (p == null || !p.found()) {
            return new Result("missing", "", local, "本机没装，谈不上更新",
                "更新源上 " + u.pkg() + " 最新版查得到，但这一条本机没探到可执行文件，"
                    + "没有「装的这个版本旧不旧」可说。要收这个提示，先照卡里的安装命令装上。", 0);
        }
        if (local.isBlank()) {
            return new Result("noversion", "", "", "本机版本号没读到",
                "探到了可执行文件，但 " + versionHint(e) + " 没回出版本号（可能它把版本写到别处，也可能这条命令要登录）。"
                    + "没有本机版本就没法比新旧——这里不编一个数。", 0);
        }
        long[] ln = core(local);
        if (ln == null) {
            return new Result("noversion", "", local, "本机版本号读不出数字",
                "它回的原话是「" + local + "」，里面没有 x.y.z 这种可比形态——那多半是一句报错，不是版本号。", 0);
        }
        Fetch f;
        synchronized (fetches) { f = fetches.get(u.pkg()); }
        if (f == null || f.pending) {
            return new Result("checking", "", local, "检测中…",
                "要往外发一个 GET 问 " + u.pkg() + " 的 version 字段（只问版本号，不下载任何东西）。"
                    + registryNote, 0);
        }
        if (f.error != null && (f.latest == null || f.latest.isBlank())) {
            return new Result("error", "", local, "这一次没问到",
                "问 " + registry() + " 要 " + u.pkg() + " 的最新版失败：" + f.error
                    + "。查失败只代表这一次没问到，不代表你装的就是最新版。", f.at);
        }
        String latest = f.latest == null ? "" : f.latest.trim();
        long[] up = core(latest);
        if (up == null) {
            return new Result("error", latest, local, "更新源没回可比的版本号",
                "更新源回的原话是「" + latest + "」，读不出 x.y.z 形态。", f.at);
        }
        int cmp = compare(ln, up);
        // 屏幕上写的那一串＝后台真正拿来比的那一串（从原话里取出的 x.y.z），不写整条 `--version` 原话：
        // 「2.1.252 (Claude Code) → 2.1.304」这种药丸又长又分不清哪半截是版本号。原话仍在 local 字段与上面那一档里。
        String disp = coreText(local);
        String src = "更新源 " + registry() + " 上 " + u.pkg() + " 的 latest";
        if (cmp < 0) {
            return new Result("behind", latest, local, "有新版：" + disp + " → " + latest,
                "本机 " + disp + "，" + src + " 是 " + latest
                    + "。有新版时卡片里会出现「执行更新」按钮，点一下才按下面登记过的命令跑一次并回显输出"
                    + "（也可以整行复制到终端自己跑）；平台不会自动装、不会背着你执行。", f.at);
        }
        if (cmp > 0) {
            return new Result("ahead", latest, local, "本机比更新源还新（" + disp + " > " + latest + "）",
                "本机 " + disp + " 高于 " + src + " 的 " + latest + "。"
                    + "两种可能：装的是预览版，或者本机这份压根不是这个包（版本号各走一条线）。别照这一行去降级。", f.at);
        }
        return new Result("latest", latest, local, "已是最新（" + disp + "）",
            "本机 " + disp + " 与 " + src + " 一致。", f.at);
    }

    /** 顶部状态行：更新源是谁、多久查一次、上一轮什么时候跑的。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.updateCheckEnabled);
        m.put("intervalMinutes", cfg.updateCheckIntervalMin);
        m.put("timeoutSeconds", cfg.updateCheckTimeoutSec);
        m.put("registry", cfg.updateCheckEnabled ? registry() : "");
        m.put("registrySource", registryNote);
        m.put("lastRunAt", lastRunAt);
        return m;
    }

    /**
     * 把「该敲哪条命令验版本」拼成人话，只用在 noversion 那一档的文案里（「探到了但没读出号」得告诉人去敲哪条）。
     * 命令名没核对到时写「它 --version」而不拿包名补一个——猜出来的命令粘进终端只会装错东西，
     * 这条名单的口径是「没核对过就说没核对过」。
     * 没写 versionArgs 时这里给 {@code --version}，与 {@code Integrations.probe} 实际跑的那条是同一个兜底，
     * 界面上说的和平台真敲的不会分叉。
     */
    private static String versionHint(Entry e) {
        List<String> a = e.versionArgs();
        return (e.command().isBlank() ? "它" : e.command()) + " "
            + (a.isEmpty() ? "--version" : String.join(" ", a));
    }

    // ---------------------------------------------------------------- 更新源

    /**
     * 用哪个更新源。顺序是"越贴近这台机器实际会装的地方越优先"：
     * config 里写死的 &gt; {@code ~/.npmrc} 的 {@code registry=} &gt; npm 官方。
     *
     * <p>跟 .npmrc 走不是锦上添花：本机 npm 配的是 registry.npmmirror.com，拿官方源去比，
     * 镜像源还没同步过来的那个版本就会被说成"最新"，那一行提示就成了误导。
     * 定过一次就缓存（含来源说明），因为这是配置层面的事实，不会在一次会话里变。
     */
    private String registry() {
        if (!cfg.updateCheckRegistry.isBlank()) {
            registryNote = "更新源 " + cfg.updateCheckRegistry + "（config/agenthub.yaml 里写死的）";
            return trim(cfg.updateCheckRegistry);
        }
        String rc = npmrcRegistry();
        if (rc != null) {
            registryNote = "更新源 " + rc + "（跟着本机 ~/.npmrc 的 registry= 走，也就是你 npm 实际会装的地方）";
            return rc;
        }
        registryNote = "更新源 " + NPMJS + "（本机没读到 ~/.npmrc 的 registry=，用 npm 官方源）";
        return NPMJS;
    }

    /** 只认 {@code registry=} 这一行；带作用域的（@sentry:registry=…）不认，那是给个别 scope 换源的。 */
    private static String npmrcRegistry() {
        try {
            String home = System.getProperty("user.home");
            if (home == null || home.isBlank()) return null;
            File f = new File(home, ".npmrc");
            if (!f.isFile()) return null;
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.startsWith("#") || s.startsWith(";")) continue;
                if (!s.startsWith("registry=")) continue;
                String v = s.substring("registry=".length()).trim().replace("\"", "");
                if (v.startsWith("http://") || v.startsWith("https://")) return trim(v);
            }
        } catch (Exception e) {
            log.debug("读 ~/.npmrc 失败（退回官方源）：{}", e.toString());
        }
        return null;
    }

    /**
     * 问一次 latest 的 version。只读 {@code version}，缺了退到 {@code dist-tags.latest}；
     * 两个都没有就报错，绝不"顺手"拿回包里的别的字段拼一个。
     */
    private String fetchLatest(String pkg) throws Exception {
        String url = registry() + "/" + encode(pkg) + "/latest";
        var req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(cfg.updateCheckTimeoutSec))
            .header("Accept", "application/json")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        JsonNode j = om.readTree(resp.body());
        String v = j.path("version").asText("");
        if (v.isBlank()) v = j.path("dist-tags").path("latest").asText("");
        if (v.isBlank()) throw new IllegalStateException("回包里没有 version / dist-tags.latest 字段");
        return v;
    }

    /** npm 的 scoped 包名要写成 {@code %40scope%2Fname}（2026-10-20 实测官方源与镜像源都认这种写法）。 */
    private static String encode(String pkg) {
        String p = pkg.trim();
        if (p.startsWith("@")) p = "%40" + p.substring(1);
        return p.replace("/", "%2F");
    }

    /** 地址写法收口：去首尾空白与尾部的斜杠（连着多个都去），中间的不动。
     *  只为一件事——{@link #fetchLatest} 是拿 {@code registry() + "/" + 包名 + "/latest"} 拼的，
     *  源地址末尾带一个 / 就会拼出 {@code //latest}，那种 URL 有的源回 404、有的回一屏 HTML，
     *  两种都只会得到一句「这一次没问到」，看不出是配置写法的问题。
     *  这里不校验协议（{@code Config} 已经拒过不是 http/https 开头的值），也不做 URL 编码。 */
    private static String trim(String url) {
        String u = url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    // ---------------------------------------------------------------- 版本比较

    /** 从原话里取第一段 x.y.z（可能多段）；一个数字都取不到返回 null，让调用方去说"读不出数字"。 */
    static long[] core(String raw) {
        if (raw == null) return null;
        Matcher m = VERSION_CORE.matcher(raw);
        if (!m.find()) return null;
        String[] parts = m.group().split("\\.");
        long[] out = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Long.parseLong(parts[i]);
            } catch (NumberFormatException tooBig) {
                return null;                       // 长到放不下也当"读不出数字"，不拿半截去比
            }
        }
        return out;
    }

    /**
     * 界面显示用的版本号＝从 {@code --version} 原话里取出的那一段 x.y.z（"2.1.252 (Claude Code)" → "2.1.252"）。
     * 显示与比较必须用同一个号，否则人看到的和平台判的不是同一件事；取不到就退回原话，不编一个。
     */
    static String coreText(String raw) {
        if (raw == null || raw.isBlank()) return "";
        Matcher m = VERSION_CORE.matcher(raw);
        return m.find() ? m.group() : raw.trim();
    }

    /** 逐段比，短的缺位补 0：0.163 与 0.163.0 算同一个版本，不该报成"有新版"。 */
    static int compare(long[] a, long[] b) {
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            long x = i < a.length ? a[i] : 0L, y = i < b.length ? b[i] : 0L;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    /**
     * 把一次查询失败写成界面能显示的一句话（进 {@code Result.reason}），三条兜底缺一不可：
     * 取最里层的 cause（外面的层往往是 "request failed" 这种包装话，真因在最底下）；
     * 最里层没有 message 就回类名，绝不回空串——那一栏在界面上就是「失败原因：」后面一片空白；
     * 类名里已经含这句 message 就不重复带，否则读起来是「HttpTimeoutException：HttpTimeoutException 超时」。
     * cause 链走到自己指自己的那一环就停（循环条件里的 {@code getCause() != t}），自引用的异常不会转成死循环。
     * <p>注意这与 {@code TaskService.rootMsg} 不是同一份实现：那边截到 500 字、只回 message，
     * 这一份要带类名。两处各改各的，但不要以为是同一个方法。
     */
    private static String rootMsg(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        String s = t.getClass().getSimpleName();
        if (m == null || m.isBlank()) return s;
        if (s.toLowerCase(Locale.ROOT).contains(m.toLowerCase(Locale.ROOT))) return m;
        return s + "：" + m;
    }
}
