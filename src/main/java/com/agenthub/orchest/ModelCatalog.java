package com.agenthub.orchest;

import com.agenthub.adapter.AcpAdapter;
import com.agenthub.adapter.AgentAdapter;
import com.agenthub.adapter.CliHeadlessAdapter;
import com.agenthub.cfg.Config;
import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.Models.Kind;
import com.agenthub.core.ProcTree;
import com.agenthub.observe.TaskArchive;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 模型候选清单（用户要求：各家 Agent 工具自带的免费模型，下发任务时能点名用）。
 *
 * 三个来源，按"能不能拿到真相"排序：
 * · 网关类（OPENAI_COMPAT）→ 现读 llmGateway 的 /api/overview（免鉴权），拿组名与免费模型；15 秒缓存。
 * · CLI 类且配了 modelProbe（如 qodercli --list-models）→ 起一个子进程读它的输出。
 * · ACP 类 → 现场握手一次（initialize → session/new）才拿得到它自己的名单。
 * 其余 → 只报 config/agents.yaml 里写死的 models 名单。
 * 任何一路都不会凭空编模型名：拿不到就说明拿不到的原因。
 *
 * <p><b>读名单这件事一律不在界面请求线程上做</b>，这是这一版的核心改动。原来的口径是"60 秒内存缓存，
 * 过期就当场读一次"，实测出三个问题：
 * <ul>
 *   <li>CLI 探测跑在 HTTP 请求线程里，冷缓存时点一下下拉干等 3 秒（2026-10-20 实测 qoder-cli 3043ms）；</li>
 *   <li>探测超时形同虚设——{@code readLine} 循环排在 {@code waitFor(12 秒)} 之前，进程不关 stdout 就一直堵着；</li>
 *   <li>界面每 10 秒重画一次，等于每隔一分钟就把几家 CLI 同时点起来挤在一起，ACP 握手因此超时
 *       （2026-10-20 22:09:03／22:09:05 日志：{@code ACP 模型探测 codebuddy/opencode 失败: 握手超时（25 秒没回包）}），
 *       而这两家 yaml 里没有静态 models 段，回退到空名单后就被判成"不能换模型"——
 *       可 40 秒后同一接口拿到的是 10／20／46 个模型。<b>把"这一轮没读到"说成"这家不能换模型"是错的</b>，
 *       现在只有"没配 modelArgs"和"握手成功但它自报零候选"两种情况才允许这么写。</li>
 * </ul>
 *
 * <p>现在的口径：名单落盘 {@code runtime/data/model-cache.json}（重启即热，不再冷启动）；
 * 请求线程永远只读缓存，过期就把这一家的重读排进<b>单线程</b>队列（串行，不再几家 CLI 互挤），
 * 旧名单照样先给界面用并写明是几分钟前的；另外按 {@code models.refresh-minutes}（默认 15 分钟）
 * 定时预取全部启用的通道。<b>重读失败绝不把已有名单降级</b>——继续供上一份好名单，界面照实说这份是几时读到的；
 * 网关那一路一开始就是这么写的，CLI/ACP 这一路以前漏了（2026-10-21 实测：codebuddy 一次握手超时把 20 个候选
 * 顶成 0 个，界面要等满 15 分钟才恢复）。过期判定认「上次去读的时刻」而不是「名单读到的时刻」，
 * 两者在保住旧名单的那一轮里就是两个数，详见 {@link Entry}。
 */
public final class ModelCatalog {
    private static final Logger log = LoggerFactory.getLogger(ModelCatalog.class);
    /** 落盘缓存的文件版本号：口径变了就整体作废重读，不试图兼容旧结构。 */
    private static final int DISK_VERSION = 3;   // v3：qoder-cli 名单口径改为「静态原生名单兜底 + 两条自定义模型登记放行」，旧盘缓存整体作废

    /**
     * usable=false＝这条只用来「让你看得见」，不能点名下发：它是在 Qoder 桌面版里配的自定义模型，
     * 实测 qodercli 无头模式的 -m 校验只认它自带的那份名单（见 customProviders 里写明的证据），
     * 硬选它会让任务直接失败，所以宁可不给选。
     * price＝这一家自己报的费率原话（实测只有 ACP 握手里的 description 会给，如 "x0.29 credits"）；
     * 空串＝它没报，界面显示"未上报"。网关侧只有 costTier 这一档粗粒度标签，没有单价，所以网关模型一律留空。
     */
    public record Model(String id, String label, String costTier, String note, boolean usable, String price,
                        String group) {
        Model(String id, String label, String costTier, String note) { this(id, label, costTier, note, true, "", null); }
        Model(String id, String label, String costTier, String note, boolean usable) {
            this(id, label, costTier, note, usable, "", null);
        }
        Model(String id, String label, String costTier, String note, boolean usable, String price) {
            this(id, label, costTier, note, usable, price, null);
        }
        /** group 为空＝不分组（老口径的平铺名单）；"default"＝本机 8317 网关，其余＝模型平台 id。 */
    }
    /** 桌面版自定义模型名单（60 秒缓存）：那份 settings.json 是 Qoder 自己在写的，不宜每次点下拉就读盘。 */
    private record CustomModels(List<Model> list, String note) {}

    /**
     * defaultModel＝这家「不指定模型时实际会用的那个」，只有来源能给出真相时才填：
     * 网关填平台配的 gatewayModel，ACP 填它 session/new 回读的 currentValue，其余填 null。
     * null 不是「没有默认模型」，是「这个来源不知道」——界面据此显示成"通道/网关自己的默认"，
     * 绝不拿名单第一项或别家的值冒充默认（那会让用户以为选中的就是它）。
     *
     * at＝这份名单实际读到的时刻（毫秒），从没读到过就是 0——界面显示"还没读过"而不是编一个时间。
     *     一轮失败但保住了上一份时，它仍是那份名单自己的时刻（所以「读于 20 分钟前」是真话），
     *     别拿它当"上次什么时候去读"，那是 {@code Entry.attemptAt}。
     * stale＝上一次去读已老过 models.cache-ttl-seconds（名单仍可用，只是后台正在重读）。
     * refreshing＝这一家此刻正排在后台重读队列里。界面据此决定过几秒再问一次。
     */
    public record Catalog(String agentId, boolean selectable, String source, List<Model> models,
                          String reason, String defaultModel, long at, boolean stale, boolean refreshing) {
        Catalog(String agentId, boolean selectable, String source, List<Model> models,
                String reason, String defaultModel) {
            this(agentId, selectable, source, models, reason, defaultModel, 0, false, false);
        }
    }

    /**
     * 缓存条目：名单 + 读它时那家的 command + <b>上一次去读的时刻</b>。
     * command 对不上＝换了 CLI 路径，旧名单不再算这家的真相。
     *
     * <p>attemptAt 与 {@code catalog.at()} 是两个数，别合起来：保住上一份名单的那一轮里，
     * {@code at} 仍是那份名单真被读到的时刻（界面照实说「名单读于 20 分钟前」），
     * attemptAt 才是「最后一次去读是什么时候」，过期判定只认它——
     * 拿 at 判过期会让保下来的老名单永久过期，界面每 10 秒重排一次探测，一直撞到用户那条在跑的任务。
     * 盘上那份缺这个字段（老文件）时按名单自己的 at 补，见 loadFromDisk。
     */
    private record Entry(Catalog catalog, String command, long attemptAt) {}

    /** 一次后台重读的结果。fallback=true＝这一轮<b>没</b>读到，catalog 里装的是退路（配置名单或空表）。 */
    private record Read(Catalog catalog, boolean fallback) {}

    /** 一次列模型命令的结果：lines＝读到的名单，error＝没读到的原因。两者不会同时有值。 */
    private record ProbeResult(List<String> lines, String error) {}

    /** 与 CliHeadlessAdapter 同一套：这几个环境变量会让 CLI 改参数契约，探测进程也必须剥掉。 */
    private static final List<String> SDK_ENV = CliHeadlessAdapter.SDK_ENV;

    private final Config cfg;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final Object lock = new Object();
    private final Map<String, Entry> cache = new LinkedHashMap<>();
    /** 正在排队／重读中的通道 id（同一家只排一个，界面连点不该刷出一堆探测进程）。 */
    private final Set<String> inFlight = new LinkedHashSet<>();
    /** 连续探测失败退避：cursor 没登录、deveco 没装这类失败每 15 分钟重试一遍只是白起进程刷日志。 */
    private final Map<String, Integer> failCounts = new LinkedHashMap<>();
    private final Map<String, Long> failUntil = new LinkedHashMap<>();
    private static final long FAIL_BACKOFF_BASE_MS = 30 * 60_000L;
    private static final long FAIL_BACKOFF_MAX_MS = 6 * 3600_000L;
    /** 定时线程：只管"到点了把名单排一遍"，真正读在 queue 那条线程上。 */
    private final java.util.concurrent.ScheduledExecutorService timer =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "model-cache-timer");
            t.setDaemon(true);
            return t;
        });
    /** 待读队列，由 drainLoop 那一条线程按序处理——串行是关键，见类注释第三条。 */
    private final java.util.concurrent.BlockingQueue<String> queue =
        new java.util.concurrent.LinkedBlockingQueue<>();
    private volatile boolean running;
    private volatile boolean gwHealthy = true;

    private volatile Catalog gwCache;
    private volatile long gwCacheAt;
    /** 桌面版自定义模型名单（60 秒缓存）：那份 settings.json 是 Qoder 自己在写的，不宜每次点下拉就读盘。 */
    private volatile CustomModels customCache = new CustomModels(List.of(), "");
    private volatile Long customCacheAt;
    /** 上一份自定义名单是按哪份放行名单算的：config/agents.yaml 的 customModels 一改就重算，不等 60 秒。 */
    private volatile String customCacheKey = "";

    public ModelCatalog(Config cfg) { this.cfg = cfg; }

    /* ================= 生命周期 ================= */

    /** 启动：先读盘（首屏立刻有名单），8 秒后跑第一轮预取，之后按 models.refresh-minutes 循环。 */
    public void start() {
        loadFromDisk();
        synchronized (lock) {
            log.info("模型候选缓存：载入 {} 家（文件 {}），单家复用 {} 秒，后台预取每 {} 分钟一轮",
                cache.size(), cacheFile(), cfg.modelCacheTtlSec, cfg.modelRefreshMinutes);
        }
        running = true;
        Thread.ofVirtual().name("model-cache-read").start(this::drainLoop);
        int minutes = Math.max(1, cfg.modelRefreshMinutes);
        timer.scheduleWithFixedDelay(this::runRound, 8, minutes * 60L, TimeUnit.SECONDS);
    }

    /**
     * 收掉预取定时器（Beans 上登记的 destroyMethod＝stop，容器关闭时走这里）：关掉它就不再排新一轮的队。
     * running 同时落下来——但读线程不在这里 join，它处理完手上那一家才退出，
     * 那一趟起的探测进程由 probe() 自己的 finally 收干净，stop 不管这个。
     */
    public void stop() {
        running = false;
        timer.shutdownNow();
    }

    /** 一轮预取：启用的通道挨个排队（不等结果，交给读线程串行跑）。 */
    private void runRound() {
        if (!running) return;
        try {
            for (AgentProfile p : cfg.agents.values()) {
                if (!p.enabled()) continue;
                // 网关是本地一次 HTTP（实测 0.8 秒），界面实时读才有意义，不占预取队列
                if (p.kind() == Kind.OPENAI_COMPAT) continue;
                if (p.kind() != Kind.ACP && p.modelProbe().isEmpty()) continue;   // 只能来自配置的，没必要反复问
                enqueue(p.id());
            }
        } catch (Exception e) {
            log.warn("模型名单预取排程失败（不影响界面，只是名单不会自己变新）: {}", e.toString());
        }
    }

    /** 读线程：一次只处理一家，读完落盘。多家并行起 CLI 会把 ACP 握手挤超时，所以必须串行。 */
    private void drainLoop() {
        while (running) {
            String id;
            try {
                id = queue.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                AgentProfile p = cfg.agents.get(id);
                if (p == null) continue;
                long t0 = System.currentTimeMillis();
                Read r = readNow(p);
                noteProbeResult(id, r.fallback());
                Catalog c = r.catalog();
                synchronized (lock) {
                    if (c != null) {
                        // 类注释里那句「重读失败绝不把已有名单降级」：网关那一路早就这么做（第七十一批并入 platformCatalog），
                        // CLI/ACP 这一路以前漏了——握手超时那轮交回的是退路名单（yaml 没登记就是空表），
                        // 直接 put 会把上一份真好名单顶掉，界面从「20 个模型」变成「0 个」要等满 TTL 才回来
                        // （2026-10-21 09:57 codebuddy 实测：与 t-e600619b 同时起跑，initialize 25 秒没回包）。
                        Entry prev = cached(id, p);
                        if (r.fallback() && prev != null
                            && prev.catalog().models().size() > c.models().size()) {
                            c = keepPrevious(prev.catalog(), c);
                            log.info("模型名单读取 {}：这一轮没读到，继续供 {} 个候选那份（读于 {} 毫秒前）",
                                id, prev.catalog().models().size(), t0 - prev.catalog().at());
                        }
                        cache.put(id, new Entry(c, p.command(), System.currentTimeMillis()));
                    }
                    inFlight.remove(id);
                }
                if (c != null) {
                    saveToDisk();
                    log.info("模型名单读取 {}：{} 个候选 selectable={}（用时 {} 毫秒）",
                        id, c.models().size(), c.selectable(), System.currentTimeMillis() - t0);
                }
            } catch (Exception e) {
                log.warn("模型名单读取 {} 异常（保留上一份名单）: {}", id, e.toString());
                synchronized (lock) { inFlight.remove(id); }
            }
        }
    }

    /**
     * 排一次后台重读。同一家同时只允许排一个（inFlight 去重）：界面十秒重画一次，
     * 不去重就会把几家 CLI 同时点起来互挤，ACP 握手因此超时（见类注释第三条）。
     * 标记由 drainLoop 取出后摘掉；那一家已经从注册表里消失时 drainLoop 会跳过而不摘，
     * 于是这个 id 长期算「在队」——但 forAgent 对不存在的通道在更早一步就返回了，界面读不到这个状态。
     */
    private void enqueue(String agentId) { enqueue(agentId, false); }

    /** force＝用户点「立即重读」：无视退避，并且把失败计数清零重来。 */
    private void enqueue(String agentId, boolean force) {
        if (force) {
            synchronized (lock) { failCounts.remove(agentId); failUntil.remove(agentId); }
        } else if (inBackoff(agentId)) {
            return;
        }
        boolean add;
        synchronized (lock) { add = inFlight.add(agentId); }
        if (add) queue.add(agentId);
    }

    /** 一次探测的结果：成功清退避；失败按 30 分钟 → 1 小时 → 2 小时… 指数退避，封顶 6 小时。 */
    private void noteProbeResult(String agentId, boolean failed) {
        synchronized (lock) {
            if (!failed) { failCounts.remove(agentId); failUntil.remove(agentId); return; }
            int n = failCounts.merge(agentId, 1, Integer::sum);
            long wait = FAIL_BACKOFF_BASE_MS << Math.min(4, n - 1);
            failUntil.put(agentId, System.currentTimeMillis() + Math.min(FAIL_BACKOFF_MAX_MS, wait));
        }
    }

    private boolean inBackoff(String agentId) {
        synchronized (lock) {
            Long u = failUntil.get(agentId);
            return u != null && System.currentTimeMillis() < u;
        }
    }

    /** 这一家此刻在不在重读队列里。只用来填 Catalog.refreshing（界面那句「正在后台重读」），
     *  它说的是「排上了队」，不等于「已经读到」——名单新不新看 Catalog.at。 */
    private boolean isQueued(String agentId) {
        synchronized (lock) { return inFlight.contains(agentId); }
    }

    /* ================= 界面读名单的唯一入口（永不阻塞） ================= */

    public Catalog forAgent(String agentId) { return forAgent(agentId, false); }

    /**
     * @param forceRefresh 界面「立即重读」：不管过没过期都排一次后台重读，本次照样先回手上的名单。
     */
    public Catalog forAgent(String agentId, boolean forceRefresh) {
        AgentProfile p = cfg.agents.get(agentId);
        if (p == null) return new Catalog(agentId, false, "none", List.of(), "Agent 不存在: " + agentId, null);
        if (p.kind() == Kind.OPENAI_COMPAT) {
            // 第七十一批：平台才是模型的真相源——8317 网关只是默认平台之一，与各登记平台一起按组给名单
            return inject(p, platformCatalog(p, forceRefresh));
        }

        Entry e = cached(agentId, p);
        // 过期判定认「上次什么时候去读的」(attemptAt)，不是「名单是几时读到的」(catalog.at)：
        // 后者在一轮失败、保住旧名单时会永远老于时限，界面每 10 秒就重排一次探测。
        boolean expired = e == null
            || System.currentTimeMillis() - e.attemptAt() > cfg.modelCacheTtlSec * 1000L;
        if (expired || forceRefresh) enqueue(agentId, forceRefresh);
        boolean queued = isQueued(agentId);
        if (e == null) return inject(p, neverRead(p, queued));
        Catalog c = e.catalog();
        String why = "名单读于 " + ago(c.at()) + "。";
        if (forceRefresh) why += "已按你点的那样重新去读（这一家排在后台串行队列里，读回来自动换上）。";
        else if (expired) why += "已过 " + (cfg.modelCacheTtlSec / 60) + " 分钟的复用时限"
            + (queued ? "，正在后台重读" : "") + "。";
        return inject(p, new Catalog(c.agentId(), c.selectable(), c.source(), c.models(), why + c.reason(),
            c.defaultModel(), c.at(), expired, queued));
    }

    /**
     * 把用户在 Agent 列表里手动关联进来的平台模型（config/agent-models.yaml）并进这一家的名单。
     * 只在这一处并、不写进盘上缓存：关联表一改，下一次读名单就跟着变，不用去动每家的缓存文件。
     * <ul>
     *   <li>名单里已有的（同 id）＝<b>置顶</b>并标「已关联」，其余条目原样跟在后面；</li>
     *   <li>网关类通道：id 是「模型@平台」。平台名单里已经没有这个模型了，仍列出来但 <b>不可选</b>，
     *       把话说清（点名了平台也发不出去，悄悄藏掉只会让人以为关联丢了）；</li>
     *   <li>CLI 类通道：id 就是模型名本身，按 modelArgs 原样传给那个 CLI。它认不认得这个名字平台没法校验
     *       （{@code AgentModels.support} 的 why 里写明了这一点），所以按可选给出、由关联的人负责。</li>
     * </ul>
     */
    private Catalog inject(AgentProfile p, Catalog c) {
        if (cfg.agentModels == null) return c;
        List<com.agenthub.cfg.AgentModels.Bound> bound = cfg.agentModels.of(p.id());
        if (bound.isEmpty() || !c.selectable()) return c;
        boolean platform = p.kind() == Kind.OPENAI_COMPAT;
        Map<String, Model> byId = new LinkedHashMap<>();
        for (Model m : c.models()) byId.put(m.id(), m);
        List<Model> head = new ArrayList<>();
        Set<String> promoted = new java.util.HashSet<>();
        for (var b : bound) {
            String id = platform ? b.model() + "@" + b.provider() : b.model();
            String pname = pname(b.provider());
            String tag = " · 已关联自" + pname;
            Model old = byId.get(id);
            if (old != null) {
                promoted.add(id);
                head.add(new Model(old.id(), old.label() + tag, old.costTier(),
                    old.note() + "　【关联】" + (platform ? "Agent 列表里手动关联，置顶显示。" : "Agent 列表里手动关联；下发时注入端点环境变量并按名字请求切模型。"),
                    old.usable(), old.price(), old.group()));
            } else if (platform) {
                head.add(new Model(id, b.model() + " · " + pname + "（平台上已没有它）", "paid",
                    "关联登记表里有它，但「模型平台」的名单里已经没有这个模型：点名了也发不出去。回「模型平台」页拉取/补上，或在这里取消关联。",
                    false, "", b.provider()));
            } else {
                head.add(new Model(id, b.model() + tag, p.costTier(),
                    "Agent 列表里手动关联自「" + pname + "」；下发时平台把它的端点/密钥注入子进程环境变量"
                        + "（OPENAI_* 与 ANTHROPIC_* 双族），并按名字请求切模型——认环境变量或自报名单里有它的通道直接可用。", true));
            }
        }
        List<Model> out = new ArrayList<>(head);
        for (Model m : c.models()) if (!promoted.contains(m.id())) out.add(m);
        return new Catalog(c.agentId(), c.selectable(), c.source(), List.copyOf(out), c.reason(),
            c.defaultModel(), c.at(), c.stale(), c.refreshing());
    }

    private String pname(String provider) {
        if ("default".equals(provider)) return "本机 8317 网关";
        var pv = cfg.providers.get(provider);
        return pv == null ? "平台「" + provider + "」" : "「" + pv.name() + "」";
    }

    /** 这台服务上从没读到过名单（首次启动、或 agents.yaml 刚换过这家的 CLI）：给配置名单＋一句在读什么。 */
    private Catalog neverRead(AgentProfile p, boolean queued) {
        List<Model> configured = configured(p);
        boolean selectable = p.kind() == Kind.ACP || !p.modelArgs().isEmpty();
        String why = selectable
            ? "这是本服务第一次读 " + p.id() + " 的模型名单，正在后台读取"
                + (p.kind() == Kind.ACP ? "（要和它握手一次，约 5~25 秒）" : "（要起一次它的列模型命令）")
                + "；下面先给 config/agents.yaml 里登记的名单，读回来会自动换上。"
            : "该通道没有配置 modelArgs（怎么把模型传给它的 CLI 参数），所以不能按任务指定模型；用它自己的默认模型。";
        // Qoder 的自定义模型来自本地 settings.json，不必等后台探测回来：首屏就跟原生名单一起摆出来
        if (isQoder(p)) {
            CustomModels cm = customProviders(p);
            if (!cm.list().isEmpty()) {
                List<Model> out = new ArrayList<>(configured);
                out.addAll(cm.list());
                configured = List.copyOf(out);
                why += " " + cm.note();
            }
        }
        return new Catalog(p.id(), selectable, "none", configured, why, null, 0, false, queued);
    }

    /**
     * 取这一家的缓存条目。command 对不上就回 **null**＝「这一家按当前配置从没读到过」，
     * 不是「读到过、名单是空的」：换了 CLI 路径后旧名单不再是这家的真相，
     * 于是宁可走 neverRead 讲「第一次读」，也不顶着旧那份用。调用方：forAgent 判过期。
     */
    private Entry cached(String agentId, AgentProfile p) {
        synchronized (lock) {
            Entry x = cache.get(agentId);
            // command 变了＝读名单的那条命令都换了，旧名单不再算这一家的真相
            return x != null && x.command().equals(p.command()) ? x : null;
        }
    }

    /**
     * 配置文件里的静态名单（agents.yaml 的 models），每次现拼一份新表——交出去的引用不会被别家改动波及。
     * 空表＝「这家没登记过模型」，与「现场读到了但一条都不给用」是两回事；
     * 它既是 neverRead 的首屏兜底，也是探测／握手失败时退回的那份名单，两条路都靠它兜着。
     */
    private List<Model> configured(AgentProfile p) {
        List<Model> out = new ArrayList<>();
        Map<String, String> labels = p.modelLabels() == null ? Map.of() : p.modelLabels();
        for (String m : p.models()) {
            String label = labels.get(m);
            if (label != null && !label.isBlank()) {
                out.add(new Model(m, label, p.costTier(),
                    "来自 config/agents.yaml 的 models/modelLabels 名单（传给 CLI 的键：" + m + "）"));
            } else {
                out.add(new Model(m, m, p.costTier(), "来自 config/agents.yaml 的 models 名单"));
            }
        }
        return out;
    }

    /**
     * 把绝对时刻翻成「多久前」给人看：60 秒内报秒，之后分、时、天四档。
     * at 必须是真读到的时刻——传 0（Catalog 里「从没读过」的那个 0）会算成几万年前，
     * 所以两个调用点都只在手里确实有一份名单时才用它，「还没读过」那句话另有出处（neverRead）。
     */
    private static String ago(long at) {
        long sec = Math.max(0, (System.currentTimeMillis() - at) / 1000);
        if (sec < 60) return sec + " 秒前";
        if (sec < 3600) return (sec / 60) + " 分钟前";
        if (sec < 86400) return String.format(Locale.ROOT, "%.1f 小时前", sec / 3600.0);
        return String.format(Locale.ROOT, "%.1f 天前", sec / 86400.0);
    }

    /**
     * 读线程里真正执行的那一步（CLI 探测／ACP 握手都在这儿，绝不在 HTTP 请求线程上）。
     * 交回 {@link Read} 而不只是名单：调用方（drainLoop）得知道这一轮<b>读没读到</b>，
     * 才能决定要不要保住上一份好名单——光看名单空不空分不开「它自报零候选」和「我这轮没读到」。
     */
    private Read readNow(AgentProfile p) {
        long now = System.currentTimeMillis();
        if (p.kind() == Kind.ACP) {
            Read r = doAcpProbe(p, configured(p));
            return new Read(stamp(r.catalog(), now), r.fallback());
        }
        List<Model> configured = configured(p);
        if (p.modelArgs().isEmpty()) {
            return new Read(stamp(new Catalog(p.id(), false, "config", configured,
                "该通道没有配置 modelArgs（怎么把模型传给它的 CLI 参数），所以不能按任务指定模型；用它自己的默认模型。",
                null), now), false);
        }
        // 「我在 Qoder 里配的自定义模型」这一问：只有 Qoder 自家的 CLI 该显示这份，
        // 挂到 Claude Code 那种通道上就是把别人家的配置冒充成它的支持，所以按命令名认一家。
        boolean qoder = isQoder(p);
        Catalog base;
        boolean failed = false;   // 这一轮现场探测没回来（≠ 它自报零候选）
        if (p.modelProbe().isEmpty()) {
            String why = configured.isEmpty()
                ? "该通道支持 -m 指定模型，但没配 models 名单：可以自己往 config/agents.yaml 的 models 里加。"
                : "模型名单来自 config/agents.yaml（该 CLI 没有可用的列模型命令）。";
            why += " 想现场读取它支持的模型，就给该 Agent 配 modelProbe（例如 [\"--list-models\"]）。";
            base = new Catalog(p.id(), true, "config", configured, why, null);
        } else {
            ProbeResult r = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                r = probe(p);
                // 第一次没读到可能是那家 CLI 自己启动慢一下；隔 1.5 秒再试一次，还不行才算这轮没读到。
                if (r.lines() != null) break;
                log.info("模型探测 {} 第{}次没读到（{}）", p.id(), attempt, r.error());
                if (attempt == 1) {
                    try { Thread.sleep(1500); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (r == null || r.lines() == null) {
                base = new Catalog(p.id(), true, "config", configured,
                    "这一轮现场探测没读到（" + p.command() + " " + String.join(" ", p.modelProbe()) + "："
                        + (r == null ? "读取线程被打断" : r.error()) + "）。"
                        + (configured.isEmpty() ? "这家没有静态名单可退，留空＝用它的默认模型。"
                            : "下面退回 config/agents.yaml 里的名单。"), null);
                failed = true;
            } else {
                List<Model> out = new ArrayList<>();
                for (String l : r.lines()) {
                    out.add(new Model(l, l, p.costTier(), "现场读自 " + p.command() + " "
                        + String.join(" ", p.modelProbe())));
                }
                base = new Catalog(p.id(), true, "probe", List.copyOf(out),
                    "实时探测（" + (cfg.modelCacheTtlSec / 60) + " 分钟内复用，后台每 "
                        + cfg.modelRefreshMinutes + " 分钟重读一次）。名字要原样传给该 CLI，"
                        + "所以列表里是什么就选什么。", null);
            }
        }
        if (qoder) {
            CustomModels cm = customProviders(p);
            if (!cm.list().isEmpty()) {
                List<Model> out = new ArrayList<>(base.models());
                out.addAll(cm.list());
                base = new Catalog(base.agentId(), base.selectable(), base.source(), List.copyOf(out),
                    base.reason() + " " + cm.note(), base.defaultModel());
            }
        }
        return new Read(stamp(base, now), failed);
    }

    /** 按命令名认 Qoder CLI（自定义 provider 名单只该挂到它身上）。 */
    private static boolean isQoder(AgentProfile p) {
        return p.command() != null && p.command().toLowerCase().contains("qodercli");
    }

    /** 统一给读出来的名单盖时间戳（新记录的 Catalog 一律由这里落地，界面才认得出"读于几分钟前"）。 */
    private static Catalog stamp(Catalog c, long at) {
        return new Catalog(c.agentId(), c.selectable(), c.source(), c.models(), c.reason(),
            c.defaultModel(), at, false, false);
    }

    /**
     * 这一轮没读到、但手上那份更全：名单、默认模型与 {@code at} 一律沿用旧那份——
     * {@code at} 是「这份名单什么时候读到的」，不是「上次什么时候去读的」，盖成本轮时刻就是谎报
     * （界面那句「名单读于 X 分钟前」由 forAgent 现拼，所以旧时刻会照实显示出来）。
     * 这里只补一句「这份是保住上一份」，失败原因交给本轮那份自己的说明。
     * 比较用「旧的更多」而不是「新的为空」，与网关那一路（第七十一批并入 platformCatalog）同口径。
     *
     * @param good      手上那份（真读到的）
     * @param thisRound 这一轮交回的退路（配置名单或空表）
     */
    private static Catalog keepPrevious(Catalog good, Catalog thisRound) {
        return new Catalog(good.agentId(), good.selectable(), good.source(), good.models(),
            "这一轮没读到，界面继续用上一份好名单。" + thisRound.reason(),
            good.defaultModel(), good.at(), true, false);
    }

    /**
     * 网关类通道的模型名单（第七十一批）：8317 网关与各登记平台一起给，按组（Model.group）分组。
     * 本意是「部署到别处时平台自带的 8317 不一定在」——所以名单不再只有本机网关：
     * <ul>
     *   <li>group="default"：8317 的实时清单（15 秒缓存，{@link #gateway}），id 带 {@code @default} 后缀；</li>
     *   <li>group=&lt;平台id&gt;：config/providers.yaml 各启用平台登记的静态名单，id 带 {@code @<平台id>} 后缀，
     *       下发时 GatewayChat.select 按后缀把请求打向那家。</li>
     * </ul>
     * 没绑通道的平台也进名单（用户点名即用）；disabled 的不进（点名了也发不出去，白给一个失败选项）。
     * defaultModel 给 composite 形：通道绑了平台就那家的默认；没绑认 providers.yaml 根键 default: 的默认平台。
     * 刻意不做各平台的实时 /models 探测（那要带 key 出网）：名单由「模型平台」页维护，这里原样展示。
     */
    private Catalog platformCatalog(AgentProfile p, boolean forceRefresh) {
        List<Model> out = new ArrayList<>();
        Catalog g = gateway(forceRefresh);
        for (Model m : g.models()) {
            out.add(new Model(m.id() + "@default", m.label() + "（8317）", m.costTier(), m.note(), true, "", "default"));
        }
        for (var prov : cfg.providers.values()) {
            if (!prov.enabled()) continue;
            for (String id : prov.models()) {
                boolean isDefault = id.equals(prov.defaultModel());
                out.add(new Model(id + "@" + prov.id(), id + " · " + prov.name(), "paid",
                    "config/providers.yaml 里平台「" + prov.name() + "」登记的模型" + (isDefault ? "（该平台默认）" : ""),
                    true, "", prov.id()));
            }
            if (prov.models().isEmpty()) {
                out.add(new Model(prov.defaultModel() == null ? "" : prov.defaultModel() + "@" + prov.id(),
                    "（平台「" + prov.name() + "」的名单是空的，去「模型平台」页拉取）", "paid",
                    "这个平台一条模型都没登记：在「模型平台」页点「拉取模型」或手动补", false, "", prov.id()));
            }
        }
        // 默认模型（composite 形）：绑了平台→那家的默认；没绑→providers.yaml 根键 default: 指的那家
        String dm = null;
        var bound = cfg.providerFor(p.id());
        if (bound != null) {
            dm = bound.defaultModel() == null ? null : bound.defaultModel() + "@" + bound.id();
        } else if ("default".equals(cfg.defaultProviderId)) {
            dm = cfg.gatewayModel + "@default";
        } else {
            var def = cfg.providers.get(cfg.defaultProviderId);
            dm = def == null || def.defaultModel() == null ? null : def.defaultModel() + "@" + def.id();
        }
        String reason = "名单=本机 8317 实时清单（" + (gwHealthy ? "当前可达" : "此刻不通，default 组只剩默认模型")
            + "）+ 各启用平台登记的静态名单；选「模型@平台」下发时请求直接打向那个平台，部署到别处不依赖 8317。"
            + (cfg.providers.isEmpty() ? "还没登记任何额外平台，去「模型平台」页添加。" : "");
        Catalog c = new Catalog(p.id(), true, "providers", List.copyOf(out), reason, dm,
            System.currentTimeMillis(), false, false);
        synchronized (lock) {
            cache.put(p.id(), new Entry(c, p.command(), System.currentTimeMillis()));
        }
        return c;
    }

    /* ================= 落盘缓存 ================= */

    private Path cacheFile() { return cfg.dataDir.resolve("model-cache.json"); }

    /**
     * 读盘：文件不在／坏了都只影响"要不要重新读一遍"，绝不影响启动。
     * 只认 DISK_VERSION 对得上的结构，版本不符就整体作废（口径变了还硬读旧文件，会把老字段读成新字段）。
     */
    private void loadFromDisk() {
        Path f = cacheFile();
        if (!java.nio.file.Files.isRegularFile(f)) return;
        try {
            JsonNode root = om.readTree(java.nio.file.Files.readString(f, StandardCharsets.UTF_8));
            if (root.path("version").asInt(0) != DISK_VERSION) {
                log.info("模型名单缓存版本不符（文件里={}，本程序认 {}），忽略并按新口径重读",
                    root.path("version").asInt(0), DISK_VERSION);
                return;
            }
            JsonNode agents = root.path("agents");
            int n = 0;
            for (var it = agents.fields(); it.hasNext();) {
                Map.Entry<String, JsonNode> en = it.next();
                try {
                    Catalog c = fromJson(en.getValue());
                    if (c != null) {
                        // 旧文件没有 attemptAt 这个字段：那份名单只可能是"读到的时刻＝去读的时刻"写下去的，
                        // 所以缺字段就退回 at，别当 0——当 0 会让重启后每家都被立刻重排一遍，
                        // 几家 CLI 串行握手能跑一分多钟，正撞用户重启后马上发的那条任务。
                        long att = en.getValue().path("attemptAt").asLong(0);
                        if (att == 0) att = c.at();
                        synchronized (lock) {
                            cache.put(en.getKey(), new Entry(c, en.getValue().path("command").asText(""), att));
                        }
                        n++;
                    }
                } catch (Exception one) {
                    log.warn("模型名单缓存里 {} 这一条读不出来（这一家会重读）: {}", en.getKey(), one.toString());
                }
            }
            log.info("模型名单缓存：读到 {} 家 ← {}", n, f);
        } catch (Exception e) {
            log.warn("模型名单缓存读盘失败（不影响功能，只是首屏要现场读一次）{}: {}", f, e.toString());
        }
    }

    /**
     * 整份缓存落盘（重启即热）。锁内先拷一份快照再出去写盘：读线程还在往 cache 里塞，
     * 边写边迭代 LinkedHashMap 会直接抛，所以这里拷的是那一刻的整份，后写进来的那一家留给下一轮。
     * 调用点：drainLoop（后台读完每家）。网关那一路第七十一批起不再落盘（名单现读现给，15 秒内存缓存就够），
     * 别把这里扩成请求线程上的批量写。
     * 写失败只 WARN：盘上那份是加速手段，不是名单的唯一来源，缺了它下次启动现场重读一遍而已。
     */
    private void saveToDisk() {
        Map<String, Entry> snap;
        synchronized (lock) { snap = new LinkedHashMap<>(cache); }
        try {
            java.nio.file.Files.createDirectories(cfg.dataDir);
            var root = om.createObjectNode();
            root.put("version", DISK_VERSION);
            var agents = root.putObject("agents");
            for (Map.Entry<String, Entry> en : snap.entrySet()) {
                agents.set(en.getKey(), toJson(en.getValue()));
            }
            // 先写临时文件再原子挪过去：读到一半被截断的 JSON 会让下一次启动变成冷启动
            Path tmp = cacheFile().resolveSibling("model-cache.json.tmp");
            java.nio.file.Files.writeString(tmp, om.writerWithDefaultPrettyPrinter().writeValueAsString(root),
                StandardCharsets.UTF_8);
            java.nio.file.Files.move(tmp, cacheFile(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("模型名单缓存没写下去（本次进程内还能用，重启后要重读）: {}", e.toString());
        }
    }

    private com.fasterxml.jackson.databind.node.ObjectNode toJson(Entry e) {
        Catalog c = e.catalog();
        var n = om.createObjectNode();
        n.put("agentId", c.agentId());
        n.put("command", e.command());
        n.put("at", c.at());
        n.put("attemptAt", e.attemptAt());
        n.put("selectable", c.selectable());
        n.put("source", c.source());
        n.put("reason", c.reason());
        n.put("defaultModel", c.defaultModel() == null ? "" : c.defaultModel());
        var arr = n.putArray("models");
        for (Model m : c.models()) {
            var x = arr.addObject();
            x.put("id", m.id()); x.put("label", m.label()); x.put("costTier", m.costTier());
            x.put("note", m.note()); x.put("usable", m.usable()); x.put("price", m.price());
        }
        return n;
    }

    /**
     * 盘上一条记录装回 Catalog。**回 null＝这条作废**（不是对象），调用方（loadFromDisk）据此把这家
     * 留在缓存外，界面于是走 neverRead 说「第一次读」，而不是拿一份残缺名单顶上。
     * 模型条目按 id 认，id 为空的跳过——半条记录比没记录更难解释。
     * 其余字段缺失一律用宽默认（selectable=true、source=config、price/note 空串），
     * 唯独 defaultModel 的空串必须翻回 **null**：那是「这个来源不知道默认是哪个」，
     * 留着空串界面就显示成「默认模型＝无名字」，与 Catalog 记的那套三态口径对不上。
     * at 缺失也是 0＝「没读到过」，而 stale/refreshing 恒为 false——这两个数是本次进程的状态，盘上记了反而骗人。
     */
    private Catalog fromJson(JsonNode n) {
        if (!n.isObject()) return null;
        String src = n.path("source").asText("config");
        List<Model> ms = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        for (JsonNode x : n.path("models")) {
            String id = x.path("id").asText("");
            if (id.isEmpty()) continue;
            // 只清 probe 那一路：这条路上曾经把 CLI 的崩溃栈当模型存进盘（见 looksLikeProbeModelId）。
            // 不手动删缓存文件也能自愈——坏条目读进来就被丢掉，一家全丢光＝这份不可信，交给下面重读。
            if ("probe".equals(src) && !looksLikeProbeModelId(id)) { dropped.add(id); continue; }
            ms.add(new Model(id, x.path("label").asText(id), x.path("costTier").asText(""),
                x.path("note").asText(""), x.path("usable").asBoolean(true), x.path("price").asText("")));
        }
        if (!dropped.isEmpty()) {
            log.warn("模型名单缓存 {}：丢掉 {} 条不像模型名的旧条目（{}）——这一家会重读",
                n.path("agentId").asText(""), dropped.size(), oneLineErr(String.join(" / ", dropped)));
            if (ms.isEmpty()) return null;
        }
        long at = n.path("at").asLong(0);
        String def = n.path("defaultModel").asText("");
        return new Catalog(n.path("agentId").asText(""), n.path("selectable").asBoolean(true),
            src, List.copyOf(ms), n.path("reason").asText(""),
            def.isEmpty() ? null : def, at, false, false);
    }

    /**
     * 读 Qoder 桌面版的自定义模型（BYOK）名单：只读 ~/.qoder/settings.json 的 providers.<id> 里的
     * type / baseUrl 的 host:port / models[].model / models[].displayName 这几项。
     * 同一个文件里就有 apiKey——这个方法的返回值里不允许出现它，日志与界面都不例外，所以按字段白名单取，
     * 绝不遍历整个对象，也绝不把 baseUrl 原文带出去（地址的 query 里也可能挂 token）。
     * 拿到多少报多少；文件不在/读不动就返回空名单＋一句原因，不编模型名。
     */
    private CustomModels customProviders(AgentProfile p) {
        long now = System.currentTimeMillis();
        String allowKey = p.customModels() == null ? "" : String.join("\u0001", p.customModels());
        if (customCacheAt != null && now - customCacheAt < 60_000 && allowKey.equals(customCacheKey)) return customCache;
        CustomModels cm;
        Path f = qoderSettings();
        if (f == null) {
            cm = new CustomModels(List.of(), "");
        } else {
            List<Model> out = new ArrayList<>();
            try {
                JsonNode root = om.readTree(java.nio.file.Files.readString(f, StandardCharsets.UTF_8));
                JsonNode ps = root.path("providers");
                if (ps.isObject()) {
                    var it = ps.fields();
                    while (it.hasNext()) {
                        Map.Entry<String, JsonNode> en = it.next();
                        JsonNode pv = en.getValue();
                        String host = safeHost(pv.path("baseUrl").asText(""));
                        String type = pv.path("type").asText("");
                        List<String> names = new ArrayList<>();
                        for (JsonNode mm : pv.path("models")) {
                            String id = mm.path("model").asText("");
                            if (!id.isBlank() && !names.contains(id)) names.add(id);
                        }
                        String def = pv.path("model").asText("");
                        if (!def.isBlank() && !names.contains(def)) names.add(def);
                        for (String id : names) {
                            boolean allowed = p.customModelAllowed(id);
                            String where = "读自 " + f + " 的 providers." + en.getKey()
                                + (type.isBlank() ? "" : "（" + type + "）")
                                + (host.isEmpty() ? "" : " · 指向 " + host);
                            String why = allowed
                                ? where + "。已在 config/agents.yaml 的 customModels 里登记放行"
                                    + "（实测 qodercli 无头模式 -m " + id + " 可用），选中后按 modelArgs 传 -m " + id + "。"
                                : where + "。可见但不能点名：没登记到 config/agents.yaml 的 "
                                    + p.id() + ".customModels（没实测确认过这个名字，放开只会让任务失败）。"
                                    + "先实测 qodercli 无头模式 -m " + id + " 可用，再把名字登记到 customModels 放行。";
                            out.add(new Model(id, id + (allowed ? "（Qoder 里配的 · 已登记）" : "（Qoder 里配的）"),
                                "自定义", why, allowed));
                        }
                    }
                }
            } catch (Exception e) {
                log.info("读取 Qoder 自定义模型名单失败（只影响这一栏显示）：{}", e.toString());
            }
            int allowedCount = (int) out.stream().filter(Model::usable).count();
            String note = out.isEmpty() ? "" : "另外附了 " + out.size() + " 条你在 Qoder 桌面版里配的自定义模型：其中 "
                + allowedCount + " 条已在 config/agents.yaml 的 customModels 里登记放行（可选），其余 "
                + (out.size() - allowedCount) + " 条灰着不可选。";
            cm = new CustomModels(List.copyOf(out), note);
        }
        synchronized (this) { customCache = cm; customCacheAt = now; customCacheKey = allowKey; }
        return cm;
    }

    /**
     * 找桌面版那份设置文件：先 {@code ~/.qoder/settings.json}，再 {@code ~/.qoder/qoder.settings.json}，
     * 只回第一个真存在的（两处都在时以 settings.json 为准，不把两份的模型并起来）。
     * **回 null＝这台机器上没有 Qoder 桌面版**，customProviders 据此直接给空名单＋空说明，
     * 这不是「桌面版里一个自定义模型都没配」——后者是找到文件、providers 里为空。
     */
    private Path qoderSettings() {
        Path home = Path.of(System.getProperty("user.home"));
        for (Path cand : List.of(home.resolve(".qoder").resolve("settings.json"),
                                 home.resolve(".qoder").resolve("qoder.settings.json"))) {
            if (java.nio.file.Files.isRegularFile(cand)) return cand;
        }
        return null;
    }

    /** 只留 host:port——baseUrl 的其余部分（路径、query）可能挂凭证，一个字都不往外带。 */
    private static String safeHost(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return "";
        try {
            URI u = URI.create(baseUrl);
            if (u.getHost() == null) return "";
            return u.getPort() > 0 ? u.getHost() + ":" + u.getPort() : u.getHost();
        } catch (Exception e) { return ""; }
    }

    /**
     * ACP 通道的真读：名单不在配置文件里，是它自己在 session/new 的 configOptions 里给的，
     * 所以必须现场起一次握手（实测 opencode 2.0.20：默认那项之外名单里还有若干条）。
     * 只由读线程调用，界面请求线程拿的是上一份名单。
     *
     * <p>fallback 只在「我这轮没读到」那一路为真。握手成功但它自报零候选<b>不算</b>没读到——
     * 那是真相，允许把名单降级成不能选；两种情况都写「没读到」会把用户自己登出/清空模型这件事也藏起来。
     */
    private Read doAcpProbe(AgentProfile p, List<Model> configured) {
        TaskArchive ar = null;
        try {
            Path dir = cfg.dataDir.resolve("modelprobe").resolve(p.id());
            java.nio.file.Files.createDirectories(dir);
            // 探测档案只留最近一轮：同一个目录反复追加会让 frames/stdout 无限涨（实测已到 516MB）。
            // 而且探测只要名单，不需要原始帧——固定不写 verbose，只留 events.jsonl 这一份小档。
            for (String f : new String[]{"frames.jsonl", "stdout.log", "stderr.log", "events.jsonl"}) {
                try { java.nio.file.Files.deleteIfExists(dir.resolve(f)); } catch (Exception ignore) { }
            }
            AgentAdapter.RunContext ctx = new AgentAdapter.RunContext("modelprobe-" + p.id(), p,
                "(模型候选探测：不发提示词)", dir.toString(), false, false,
                new NoopSink(), (taskId, title, opts) -> null,
                ar = new TaskArchive(dir, false), cfg.root, null, null, null, List.of(),
                // 模型探测只握手会话，不带附加可读目录
                List.of());
            AcpAdapter.ModelProbe mp = AcpAdapter.probeModels(ctx);
            // 模式名单顺手落盘（第七十九批）：界面「模式」下拉读的就是这份（/api/agents/{id}/models 带出）。
            // 探测成功才写——失败/异常路径不动旧档，宁缺勿假。
            try {
                java.nio.file.Files.writeString(dir.resolve("modes.json"),
                    om.writeValueAsString(mp.modes()));
            } catch (Exception ignore) { /* 写不盘只影响界面下拉，不影响名单本身 */ }
            if (mp.models().isEmpty()) {
                // 这是"它自己说没有候选"，不是"我没读到"——只有这种才允许写不能换模型
                return new Read(new Catalog(p.id(), false, "acp", configured,
                    "已和 " + p.command() + " 握手成功，但它在 session/new 里两处都没给模型候选"
                        + "（configOptions 里的 id=model 与顶层 models 都是空；它给出的可选项："
                        + (mp.configIds().isEmpty() ? "一个都没有" : String.join("、", mp.configIds()))
                        + "）。要它自己先登录/配好模型才会有名单——这条通道不能按任务指定模型，先用它自己的默认模型"
                        + (mp.current().isEmpty() ? "" : "（当前 " + mp.current() + "）") + "。",
                        mp.current().isEmpty() ? null : mp.current()), false);
            }
            List<Model> out = new ArrayList<>();
            int priced = 0;
            for (AcpAdapter.ModelOpt mo : mp.models()) {
                String label = mo.value();
                if (!mo.name().isEmpty() && !mo.name().equals(mo.value())) label = mo.value() + "（" + mo.name() + "）";
                if (!mo.price().isEmpty()) priced++;
                out.add(new Model(mo.value(), label, p.costTier(),
                    (mo.value().equals(mp.current()) ? "现场读自 ACP 握手 · 它当前的默认"
                        : "现场读自 ACP 握手（" + mp.source() + "）")
                        + (mo.price().isEmpty() ? "" : " · 它自报的费率原话：" + mo.price()),
                    true, mo.price()));
            }
            log.info("ACP 模型探测 {}：{} 个候选 默认={} 来源={} 报费率={} 个", p.id(), out.size(),
                mp.current().isEmpty() ? "(未回读)" : mp.current(), mp.source(), priced);
            return new Read(new Catalog(p.id(), true, "acp", List.copyOf(out),
                "实时读自一次 ACP 握手。名字要原样发给它，所以列表里是什么就选什么。"
                    + (mp.current().isEmpty() ? " 它没回 currentValue，所以默认那项只能由通道自己定。" : ""),
                mp.current().isEmpty() ? null : mp.current()), false);
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("ACP 模型探测 {} 失败: {}", p.id(), m);
            // 关键：这一路不再按"配置名单空不空"决定能不能换模型。握手失败＝这一轮没读到，
            // 名单留空并说明原因，界面显示"正在后台重读/这轮没读到"，而不是"该通道不能换模型"。
            // fallback=true 让 drainLoop 在有更好名单时保住那一份，别把这一轮的退路顶上去。
            return new Read(new Catalog(p.id(), true, "config", configured,
                "这一轮现场握手没读回来（" + oneLineErr(m) + "）——多半是命令缺失、起不了 stdio 服务、"
                    + "它不支持 session/new，或几家 CLI 同时在启动把它挤到了超时。"
                    + (configured.isEmpty() ? "这家没有静态名单可退，留空＝用它的默认模型；"
                        : "下面退回 config/agents.yaml 里的名单；")
                    + "这不等于这条通道不能换模型，下轮预取读到就会放开。", null), true);
        } finally {
            if (ar != null) ar.close();
        }
    }

    /**
     * 把报错压成一行并截到 200 字：这句话是要拼进界面那段中文理由里的（握手失败、探测失败、输出里没模型名
     * 三处都用它），带堆栈的原文会把整行说明顶爆。
     * null 也回空串——它是「原因的文字」，不是判据，别拿它的空与非空去分辨读没读到名单。
     */
    private static String oneLineErr(String s) {
        String x = (s == null ? "" : s).replaceAll("\\s+", " ").trim();
        return x.length() > 200 ? x.substring(0, 200) + "…" : x;
    }

    /**
     * 从一趟失败探测的输出里挑出「这家 CLI 想说的那句人话」，而不是把整段崩溃栈搬进界面。
     *
     * <p>为什么不能直接用 {@link #oneLineErr}：合并流里<b>源码位置那行排在最前面</b>
     * （实测 codex 0.163.0 缺 win32 二进制时，第一行是 {@code file:///…/codex.js:107}，
     * 第二行 {@code throw new Error(}，第三行才是那句 {@code Error: Missing optional dependency …
     * Reinstall Codex: npm install -g @openai/codex@latest}）。从头截 200 字＝把最该让用户看到的
     * 那句「怎么办」正好截没。
     *
     * <p>挑法与形状判据同源，都是「栈行长这样、人话行长那样」：丢掉空行、丢掉 {@code at …} 调用帧、
     * 丢掉带括号/尖括号的代码回显、丢掉结尾挂行号的源码位置、丢掉纯符号与 {@code Node.js vX} 那种版本行，
     * 剩下里取<b>最长的一条</b>（报错正文总比装饰行长）。一条都不剩就退回整段压缩，不编内容。
     */
    private static String errLineOf(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String best = null;
        for (String line : raw.split("\\R")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("at ") || s.startsWith("~")) continue;
            if (s.contains("(") || s.contains("<") || s.matches("[^A-Za-z0-9]+")) continue;
            if (s.matches("^(?:file:///?)?\\S*:\\d+(:\\d+)?$")) continue;      // file:///x.js:107 / x.js:107:9 / 107:9
            if (s.matches("(?i)node(\\.js)? v[0-9.]+")) continue;             // 运行时版本行，不是原因
            if (best == null || s.length() > best.length()) best = s;
        }
        return oneLineErr(best == null ? raw : best);
    }

    /** 探测进程的事件不进库、不进界面，只要别把 stdout 读满：一个吞掉一切的 sink。 */
    private static final class NoopSink implements AgentAdapter.EventSink {
        @Override public long emit(String type, String text, String dataJson) { return 0; }
        @Override public void delta(String type, String chunk) { }
        @Override public void flushDeltas() { }
        @Override public boolean cancelled() { return false; }
    }

    /**
     * 跑一次探测命令。
     *
     * <p>stdout 必须在<b>另一条线程</b>里读：管道一直不关的话 {@code readLine} 会永远堵在这儿，
     * 排在其后的 {@code waitFor} 超时就成了摆设（上一版就是这么把界面请求线程挂住十几秒的）。
     * 现在到点就 {@code destroyForcibly} 并按进程树收干净。
     */
    private ProbeResult probe(AgentProfile p) {
        Process proc = null;
        ProcTree tree = null;
        try {
            List<String> cmd = new ArrayList<>();
            String exe = p.command();
            if (exe.toLowerCase().endsWith(".cmd") || exe.toLowerCase().endsWith(".bat")) {
                cmd.add("cmd.exe"); cmd.add("/d"); cmd.add("/c"); cmd.add(exe);
            } else cmd.add(exe);
            for (String a : p.modelProbe()) cmd.add(a);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cfg.root.toFile());
            pb.redirectErrorStream(true);
            for (String k : SDK_ENV) pb.environment().remove(k);
            proc = pb.start();
            tree = ProcTree.watch(proc);
            final StringBuilder sb = new StringBuilder();
            final Process fp = proc;
            Thread reader = Thread.ofVirtual().start(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append('\n');
                } catch (Exception e) { /* 进程被强杀时管道必然断，读到的部分照用 */ }
            });
            int timeout = cfg.modelProbeTimeoutSec;
            if (!proc.waitFor(timeout, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                proc.waitFor(3, TimeUnit.SECONDS);
                String got = sb.toString();
                List<String> part = parseProbeLines(got);
                reader.interrupt();
                log.warn("模型探测 {} 超过 {} 秒没退出（已读到 {} 行），已强杀", p.id(), timeout,
                    part == null ? 0 : part.size());
                // 到点了但已经读出一批：用读到的这份，别把半截名单白白扔掉（原因是实时读出来的）
                if (part != null && !part.isEmpty()) return new ProbeResult(part, null);
                return new ProbeResult(null, "超过 " + timeout + " 秒没回名单，已强杀该进程");
            }
            reader.join(2000);
            String raw = sb.toString();
            int exit = proc.exitValue();
            List<String> asJson = jsonModelNames(raw);
            // 结构化目录是 CLI 自己主动吐的（崩掉吐不出合法 JSON），退出码非零也照用——有的家列完模型
            // 会因为别的缘由回非零，不能拿退出码把人家本来能用的名单收走。日志留一句，不静默。
            if (asJson != null) {
                if (exit != 0) log.warn("模型探测 {}：退出码 {} 但读出了结构化目录，按目录用（{} 个）",
                        p.id(), exit, asJson.size());
                else log.info("模型探测 {}：JSON 名单 {} 个（exit={}）", p.id(), asJson.size(), exit);
                return new ProbeResult(asJson, null);
            }
            // 退出码非零＝这一家自己没跑成，它写出来的什么都不算名单。2026-10-25 实测：codex 缺
            // @openai/codex-win32-x64 直接崩，崩溃栈走的是 stderr，而本方法 redirectErrorStream(true)
            // 把它并进了同一条流；栈里恰好有两行"不带空格也不含 error 字样"，被按行解析当成了两枚模型
            // （file:///…codex.js:107 与一枚 ^）还标成 source=probe 落盘。
            // 判失败才走得到"保住上一份好名单＋把原因显示出来"那条路，绝不拿崩溃输出冒充名单。
            // 那句原因只取 errLineOf（人话行），不从头截整段栈——从头截正好把"怎么办"那句截没。
            if (exit != 0) {
                return new ProbeResult(null, "退出码 " + exit + "（这一家自己没跑成，输出按报错处理）："
                    + errLineOf(raw));
            }
            List<String> out = parseProbeLines(raw);
            if (out == null || out.isEmpty()) {
                return new ProbeResult(null, "退出码 " + exit + "，输出里没有模型名：" + errLineOf(raw));
            }
            log.info("模型探测 {}：{} 行（exit={}）", p.id(), out.size(), exit);
            return new ProbeResult(out, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) proc.destroyForcibly();
            return new ProbeResult(null, "读取线程被打断");
        } catch (Exception e) {
            if (proc != null) proc.destroyForcibly();
            log.warn("模型探测 {} 失败: {}", p.id(), e.toString());
            return new ProbeResult(null, e.getClass().getSimpleName() + "：" + oneLineErr(e.getMessage()));
        } finally {
            // .cmd 启动器要 cmd.exe 包一层，探测命令只杀包装层的话，真跑列表的子孙会留在机器上。
            if (tree != null) {
                String reaped = tree.reap();
                if (reaped.startsWith("没有残留")) log.debug("模型探测 {} 进程树：{}", p.id(), reaped);
                else log.warn("模型探测 {} 进程树回收：{}", p.id(), reaped);
            }
        }
    }

    /**
     * 一枚字符串像不像「CLI 自己列出来的模型名」。<b>只用于 modelProbe 那一路的纯文本输出</b>——
     * ACP 与网关的名单是结构化回包，里面本来就有 {@code grok-4.7[context=256k,…]} 这种带方括号逗号的
     * 合法 id（实测 cursor 46 条），拿这把尺子量它们会静默吃掉人家的模型。
     *
     * <p>判据一律「宁可当场判死这一条，也不把别的东西摆进模型下拉」：模型名要能原样传给 CLI
     * （实测形状 {@code gpt-5-codex}／{@code qwen3-coder}／{@code google/gemini-3}／{@code Auto}），
     * 而 CLI 崩掉时往 stdout 写的长这样（2026-10-25 实测 codex 缺 win32 二进制）：
     * {@code file:///…/codex.js:107}、孤零零一枚 {@code ^}、{@code throw new Error(}、
     * {@code at findCodexExecutable (…)}、{@code Node.js v22.14.0}。
     */
    static boolean looksLikeProbeModelId(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 96) return false;
        if (t.indexOf(' ') >= 0) return false;                                   // 名单里没有带空格的名字（Node.js v22 / throw new Error 都在这挡掉）
        if (t.contains("://") || t.contains("\\")) return false;                 // URL 与 Windows 路径
        if (t.contains("(") || t.contains(")")) return false;                    // 调用栈与函数调用
        if (t.matches("[A-Za-z0-9._+/-]*:\\d+(:\\d+)?")) return false;           // 结尾挂行号＝源码位置
        if (t.matches("[^A-Za-z0-9]+")) return false;                            // 纯符号（^ --- *** ……）
        if (t.matches(".*\\.(js|cjs|mjs|ts|tsx|json|py|java|class|exe|cmd|bat|ps1|sh|md|log|txt|yaml|yml)$"))
            return false;                                                        // 文件名
        if (!t.matches("[A-Za-z0-9][A-Za-z0-9._+/\\[\\]-]*")) return false;      // 首字符要字母数字，-v 那种开关挡掉
        return true;
    }

    /** 按行的纯文本名单（qodercli 那种）：说明行、表头、进度行、报错行都不要。读不出返回 null。 */
    private static List<String> parseProbeLines(String raw) {
        if (raw == null || raw.isBlank()) return null;
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\\R")) {
            String s = line.trim();
            if (s.isEmpty() || s.equals("MODEL")) continue;
            if (!looksLikeProbeModelId(s)) continue;
            if (s.toLowerCase().contains("error") || s.toLowerCase().contains("login")) continue;
            if (!out.contains(s)) out.add(s);
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * 有的 CLI 的"列模型"命令吐的是 JSON 目录而不是按行的名单（实测 codex 0.163.0 `debug models`：
     * {"models":[{"slug":"…","display_name":"…"}]}）。先按 JSON 读：只认 slug / model / id 里第一个非空，
     * 读不出（不是 JSON、没这个数组、一个都没有）就返回 null，让调用方退回按行解析——
     * qodercli 那种纯文本名单走的就是后面那条路。
     */
    private List<String> jsonModelNames(String raw) {
        try {
            int i = raw.indexOf('{');
            if (i < 0) return null;
            JsonNode root = om.readTree(raw.substring(i));
            JsonNode arr = root.path("models").isArray() ? root.path("models") : root;
            if (!arr.isArray()) return null;
            List<String> out = new ArrayList<>();
            List<String> hidden = new ArrayList<>();
            for (JsonNode m : arr) {
                String id = m.path("slug").asText(m.path("model").asText(m.path("id").asText("")));
                if (id.isEmpty() || out.contains(id) || hidden.contains(id)) continue;
                // visibility 是 CLI 自己标的「这条不摆给用户选」。字段缺失＝它没上报，照常留在名单里：
                // 不能把"没上报"读成"要隐藏"，那会静默吃掉别家 CLI 的模型。
                if ("hide".equalsIgnoreCase(m.path("visibility").asText(""))) hidden.add(id);
                else out.add(id);
            }
            if (!hidden.isEmpty()) log.info("模型探测：{} 条被该 CLI 自己标为 visibility=hide，不摆进下拉（{}）",
                    hidden.size(), String.join(" ", hidden));
            return out.isEmpty() ? null : out;
        } catch (Exception e) { return null; }
    }

    /**
     * 裸网关名单（不带 @default 后缀、不掺各平台模型，第七十一批）：ApiController 给带图通道补视觉候选时用——
     * 那条路的图最终都由 8317 的模型读，补进来的名字必须还是裸模型名，混进 composite id 会进 CLI 参数。
     */
    public Catalog gatewayModels(boolean forceRefresh) { return gateway(forceRefresh); }

    /** 组名（网关侧的路由单元）+ 免费的具体模型；只列免费的，付费的要用户改 config 才会出现。 */
    private Catalog gateway(boolean force) {
        if (!force && gwCache != null && System.currentTimeMillis() - gwCacheAt < 15_000) return gwCache;
        List<Model> out = new ArrayList<>();
        String reason;
        boolean ok = true;
        try {
            var req = HttpRequest.newBuilder(URI.create(cfg.gatewayOverviewUrl)).timeout(Duration.ofSeconds(4)).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                ok = false;
                reason = "网关 overview 返回 HTTP " + resp.statusCode() + "，只给出默认模型。";
            } else {
                JsonNode j = om.readTree(resp.body());
                String strategy = j.path("strategy").asText("");
                for (JsonNode g : j.path("groups")) {
                    String name = g.path("name").asText("");
                    if (name.isEmpty()) continue;
                    out.add(new Model(name, "网关组名 · " + name + (g.path("autoAll").asBoolean() ? "（自动纳入全部可用）" : " · " + g.path("members").size() + " 个成员"),
                        "free", "整组按网关策略路由，最稳"));
                }
                Set<String> seen = new HashSet<>();
                for (JsonNode pv : j.path("providers")) {
                    boolean free = "free".equalsIgnoreCase(pv.path("costTier").asText(""));
                    for (JsonNode m : pv.path("models")) {
                        String id = m.path("model").asText("");
                        String tier = m.path("costTier").asText(pv.path("costTier").asText(""));
                        if (id.isEmpty() || !seen.add(pv.path("id").asText() + "/" + id)) continue;
                        if (!"free".equalsIgnoreCase(tier) && !free) continue;      // 免费清单：宁缺毋滥
                        if (m.path("enabled").isBoolean() && !m.path("enabled").asBoolean()) continue;
                        out.add(new Model(id, id + " · " + pv.path("name").asText(pv.path("id").asText("")),
                            tier, category(m.path("category").asText(""))));
                    }
                }
                reason = "实时读自网关 /api/overview（策略 " + (strategy.isEmpty() ? "—" : strategy) + "，"
                    + j.path("catalogSize").asInt(0) + " 个模型），只列免费档；15 秒缓存。";
            }
        } catch (Exception e) {
            ok = false;
            log.warn("读网关模型清单失败 {}: {}", cfg.gatewayOverviewUrl, e.toString());
            reason = "网关不可达（" + e.getClass().getSimpleName() + "），列不出模型；先确认 8317 起了。";
        }
        if (out.stream().noneMatch(m -> m.id().equals(cfg.gatewayModel))) {
            out.add(0, new Model(cfg.gatewayModel, cfg.gatewayModel + " · 本系统默认", "free", "config/agenthub.yaml 的 gateway.model"));
        }
        Catalog c = new Catalog("gateway", true, "gateway", List.copyOf(out), reason, cfg.gatewayModel);
        gwCache = c; gwCacheAt = System.currentTimeMillis();
        gwHealthy = ok;
        return c;
    }

    /**
     * 网关那条 category 翻成人话给界面显示。只认代码里列的三种；
     * 认不出的**原样返回**，不猜一个中文类别顶上；空值给「—」＝网关这一项没标。
     */
    private static String category(String c) {
        return switch (c) {
            case "code" -> "代码见长";
            case "doc" -> "文档/长文";
            case "general" -> "通用";
            case "" -> "—";
            default -> c;
        };
    }
}
