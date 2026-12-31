package com.agenthub.api;

import com.agenthub.adapter.AgentAdapter;
import com.agenthub.artifact.Git;
import com.agenthub.artifact.Maven;
import com.agenthub.artifact.PatchView;
import com.agenthub.authz.ApprovalService;
import com.agenthub.cfg.Config;
import com.agenthub.cfg.Integrations;
import com.agenthub.cfg.UiLimits;
import com.agenthub.core.Errors;
import com.agenthub.core.Models;
import com.agenthub.core.PathKey;
import com.agenthub.core.Models.*;
import com.agenthub.orchest.ModelCatalog;
import com.agenthub.orchest.SessionService;
import com.agenthub.orchest.TaskService;
import com.agenthub.router.Router;
import com.agenthub.store.Db;
import com.agenthub.workspace.FsBrowser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

/**
 * 本机 HTTP 口（只监听 127.0.0.1:8321）：前端三件套唯一的后端入口。
 * 72 个映射（GET 39 / POST 22 / PUT 3 / DELETE 7 / PATCH 1），其中 69 个带 /api 前缀（去重 60 条路径），
 * 另外三条是不带前缀的页面口：首页 `/`、操作手册 `/manual`、截图 `/screenshots/{name}`。
 *
 * <p>这里只做「取数 + 摆形状 + 权限围栏」，业务判断一律不在这儿：任务怎么跑归 TaskService，
 * 通道怎么说话归 adapter 包，谁能读哪个文件归 FsBrowser 的围栏。同一个口径在两处各算一遍，
 * 界面就会出现「A 处说能参赛、B 处说不能」——这种分歧当年真吃过亏。
 *
 * <p>返回体一律是 Map 而不是 DTO：前端按键取值，缺键就是「没有这一项」。
 * 所以这里不许把 null 编成 0 或空串，也不许为了「字段整齐」补一个假值。
 * 失败同样用返回体里的 error / errorKind / errorAdvice 表达，不抛 HTTP 状态码——前端只有一条错误显示路径。
 */
@RestController
public class ApiController {
    private static final Logger log = LoggerFactory.getLogger(ApiController.class);

    private final Config cfg;
    private final Db db;
    private final TaskService tasks;
    private final ApprovalService approvals;
    private final SessionService sessions;
    /** 会话上的「方案 → 实现」偏好（第九十七批）：设值注入，不动构造器那一长串参数。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.agenthub.orchest.ChainPrefs chainPrefs;
    private final ModelCatalog models;
    private final com.agenthub.notify.Notifier notifier;
    /** 连带删除磁盘档案（预演 + 围栏）：会话/工作区的删除都走它，界面上先看见要删什么再落刀。 */
    private final com.agenthub.orchest.Purge purge;
    /** 集成中心（Z2）：市面 ACP 工具目录 + 本机探测 + 接入草稿。只读目录，写入靠用户点「接入」。 */
    private final com.agenthub.cfg.Integrations integrations;
    /** 查更新（Z3）：只向更新源问版本号，不下载不安装；界面拿它的状态药丸。 */
    private final com.agenthub.cfg.UpdateCheck updates;
    /** 连接器宿主（第七批）：平台托管 MCP 连接器的进程与工具清单，统一桥从它取所有连接器工具。 */
    private final com.agenthub.cfg.ConnectorHub connectors;
    private final FsBrowser fs = new FsBrowser();
    /** 手机访问密码与会话（密码闸）：设置/清除只认本机来源，登录接口给手机用。 */
    private final com.agenthub.authz.LanAuth lanAuth;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    /** 版本只有一处真相源：pom.xml 的 version → build-info.properties。读不到时（IDE 直跑）退化 dev。 */
    private final String version;
    /** 平台模式下整个 JVM 里还跑着网关和 preflight，单应用关机口必须关掉（否则一条 POST 带走全部）。 */
    private final boolean allowShutdown;

    public ApiController(Config cfg, Db db, TaskService tasks, ApprovalService approvals,
                         SessionService sessions, ModelCatalog models,
                         com.agenthub.notify.Notifier notifier, com.agenthub.orchest.Purge purge,
                         com.agenthub.cfg.Integrations integrations, com.agenthub.cfg.UpdateCheck updates,
                         com.agenthub.cfg.ConnectorHub connectors, com.agenthub.authz.LanAuth lanAuth,
                         ObjectProvider<BuildProperties> build,
                         @org.springframework.beans.factory.annotation.Value("${agenthub.allow-shutdown:true}") boolean allowShutdown) {
        this.cfg = cfg; this.db = db; this.tasks = tasks; this.approvals = approvals;
        this.sessions = sessions; this.models = models; this.notifier = notifier; this.purge = purge;
        this.integrations = integrations; this.updates = updates;
        this.connectors = connectors;
        this.lanAuth = lanAuth;
        this.allowShutdown = allowShutdown;
        BuildProperties bp = build.getIfAvailable();
        this.version = bp != null && bp.getVersion() != null ? bp.getVersion() : "dev";
        // 全局搜索的 .class 正文（第五十七批）：把「反编译一份 → 回正文」的口径注入给 FsSearch——
        // 引擎与缓存目录都来自 config 的 decompile.*，产物按 mtime+size+engine 落盘缓存；
        // 反编译没跑成回 null，搜索侧按二进制计数（不硬塞）。围栏随每次搜索的 readFences 传过去。
        com.agenthub.workspace.FsSearch.setClassTextResolver((p, fences) -> {
            try {
                Map<String, Object> r = com.agenthub.workspace.Decompiler.decompile(p,
                    cfg.decompileEngine, cfg.decompileToolJar, cfg.dataDir.resolve(".decompiled"), fences);
                return r.containsKey("error") ? null : (String) r.get("content");
            } catch (Exception e) {
                return null;
            }
        });
        // 走查的路径级排除（第七十三批）：平台自己的数据目录（任务档案/tmp/工作树）整棵不进搜索与找定义。
        // workspace 恰好是平台根目录时，这一个目录占掉九成文件数与几个 GB——「全局搜索越来越卡」的根因。
        com.agenthub.workspace.FsSearch.setWalkExcluded(List.of(cfg.dataDir));
        log.info("AgentHub 版本={}（来源={}）", this.version, bp != null ? "build-info" : "无 build-info，退化 dev");
    }

    /**
     * 首页＝界面本体，服务端 forward，地址栏保持 `/`。
     * 原先这里回一段 meta-refresh 跳到 /web/index.html：那一跳会把地址栏里的 `#/task/任务号`
     * 丢掉（fragment 是浏览器端的东西，跳转后不保留），于是"把任务/会话链接收藏下来下次直接打开"
     * 每次都落回工作台，看不出自己点错了。forward 不动地址栏，深链接就还在。
     */
    @GetMapping(value = "/", produces = "text/html;charset=UTF-8")
    void index(jakarta.servlet.http.HttpServletRequest req,
               jakarta.servlet.http.HttpServletResponse resp)
            throws java.io.IOException, jakarta.servlet.ServletException {
        req.getRequestDispatcher(cfg.pathPrefix + "/web/index.html").forward(req, resp);
    }

    /**
     * 首页要的所有数一次给齐：任务状态分布、累计成本、网关是否可用、通知状态，
     * 加「当前真正生效的配置」（工作树模式与保留、赛马默认值、审查段字数、并发上限、各目录路径）。
     * 配置项在这里全量回出是刻意的——界面不许自带一份默认值，否则 agenthub.yaml 一改，界面还在显示旧口径。
     * tasks 取最近 200 条：概览是「一眼看清现在」不是报表；byState 与 totalTasks 同一个窗口算出来的，
     * 两个数对得上才说明没被窗口截掉。
     * agents 那一项要逐条探本机命令在不在（agentList），所以这个接口不是一次纯数据库读取。
     */
    @GetMapping("/api/overview")
    Map<String, Object> overview() {
        List<Task> all = db.taskMeta(200);
        Map<String, Integer> byState = new TreeMap<>();
        for (Task t : all) byState.merge(t.state.name(), 1, Integer::sum);
        double cost = all.stream().mapToDouble(t -> t.costUsd).sum();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("product", "AgentHub"); m.put("version", version);
        m.put("home", cfg.root.toString());
        m.put("tasks", byState); m.put("totalTasks", all.size());
        m.put("costAccumUsd", Math.round(cost * 10000) / 10000.0);
        m.put("gateway", gatewayHealth());
        m.put("approvalTimeoutSec", cfg.approvalTimeoutSec);
        m.put("verbose", cfg.verbose);
        m.put("fanoutSummary", cfg.fanoutSummary);
        m.put("fanoutAllowWrite", cfg.fanoutAllowWrite);
        m.put("worktreeMode", cfg.worktreeMode);
        m.put("worktreeKeep", cfg.worktreeKeep);
        m.put("worktreeDir", cfg.worktreeDir.toString());
        m.put("fanoutDefaults", cfg.fanoutDefaults);
        m.put("chainReviewer", cfg.chainReviewer);
        m.put("chainReviewChars", cfg.chainReviewChars);
        m.put("chainPlanner", cfg.chainPlanner);           // 方案 → 实现（第九十七批）
        m.put("chainPlanChars", cfg.chainPlanChars);
        m.put("notify", notifyJson());
        m.put("projectBrief", briefJson(null, null));
        m.put("maxRunning", cfg.maxRunning);
        m.put("defaultModel", cfg.gatewayModel);
        // 带图口径原样回给界面（第三十五批）：前端不许自带一份张数/大小/特征词，
        // 否则 agenthub.yaml 改了上限，界面还在按老上限拦人——拦错了用户只会以为「这平台传不上去」。
        m.put("vision", Map.of("maxImages", cfg.visionMaxImages, "maxImageKb", cfg.visionMaxImageKb,
            "modelHints", cfg.visionModelHints));
        // 界面读文件／全文对比的上限也原样回出来（第三十九批）：同一套规矩——界面不许自带一份数字，
        // 而且「yaml 里写的数」与「服务此刻真在用的数」是不是一个，得有一条能从 HTTP 侧量的证据。
        m.put("uiLimits", Map.of("fileReadMaxKb", cfg.uiFileReadMaxKb,
            "fullDiffMaxLines", cfg.uiFullDiffMaxLines,
            "readMaxLabel", com.agenthub.cfg.UiLimits.readMaxLabel(),
            "diffMaxLabel", com.agenthub.cfg.UiLimits.diffMaxLabel()));
        m.put("dataDir", cfg.dataDir.toString());
        m.put("logFile", cfg.logDir.resolve("agenthub.log").toString());
        m.put("archiveDir", cfg.archiveDir.toString());
        m.put("agents", agentList());
        return m;
    }

    /** 任务列表。只有「还在跑 / 在等授权」的任务才多查一次 lastEvent（列表里要看得见最新一步在干什么），
     *  已结束的不查——否则列表一长就变成每条两次查询。limit 是刻意的上限，不是漏了分页。
     *  session=xxx 是另一把尺子：只取这一条会话名下的行（含分段），界面上「只看当前会话」走它。
     *  别拿全局 limit 当会话的口径——老会话的轮次会整条掉出窗口，界面就念成「这条会话没跑过」。 */
    @GetMapping("/api/tasks")
    List<Map<String, Object>> taskList(@RequestParam(defaultValue = "50") int limit,
                                       @RequestParam(required = false) String session,
                                       @RequestParam(defaultValue = "0") int brief) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Task t : db.listTasks(limit, session)) {
            Map<String, Object> m = taskJson(t);
            // brief=1：列表轮询（3 秒一次）不要 result 全文——列表行只画状态/标题/模型，
            // 全文只有点开详情才用；去掉后 60 条列表的体积大头就没了。
            if (brief == 1) m.remove("result");
            // 只给没结束的任务多查一次事件：跑长任务时列表里也要看得见"最新一步在干什么"，
            // 已结束的不必查（否则每条任务两次查询，列表一长就慢）。
            if (t.state == Models.TaskState.running || t.state == Models.TaskState.awaiting_approval) {
                Map<String, Object> le = db.lastEvent(t.id);
                if (le != null) m.put("lastEvent", le);
            }
            out.add(m);
        }
        return out;
    }

    /**
     * 看板专用的轻列表（第六十一批补，用户实报「看板半天不加载」）：/api/tasks?limit=300
     * 回 1.1MB——大头是 300 条任务的 <b>result 全文（463KB）</b>与各种档案字段，看板一个都用不到；
     * 看板只要 id/会话/通道/模型/状态/prompt 首行/成本/时间/进行中的最新事件首行。
     * 单独裁一份（prompt 160 字、事件 80 字），体积落到 ~100KB；15 秒一次的全量刷新不再拖着全文跑。
     */
    @GetMapping("/api/tasks/board")
    List<Map<String, Object>> taskBoard(@RequestParam(defaultValue = "300") int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Task t : db.listTasks(limit, null)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id);
            m.put("sessionId", t.sessionId);
            m.put("agentId", t.agentId);
            m.put("model", t.model);
        m.put("mode", t.mode);
            m.put("state", t.state.name());
            String p = String.valueOf(t.prompt == null ? "" : t.prompt).replaceAll("\\s+", " ").trim();
            m.put("prompt", p.length() > 160 ? p.substring(0, 160) + "…" : p);
            if (t.costUsd > 0) m.put("costUsd", t.costUsd);
            m.put("startedAt", t.startedAt);
            m.put("finishedAt", t.finishedAt);
            if (t.state == Models.TaskState.running || t.state == Models.TaskState.awaiting_approval) {
                Map<String, Object> le = db.lastEvent(t.id);
                if (le != null) {
                    String txt = String.valueOf(le.get("text") == null ? le.get("kind") : le.get("text")).trim();
                    if (!txt.isEmpty()) m.put("lastEvent", txt.length() > 80 ? txt.substring(0, 80) + "…" : txt);
                }
            }
            out.add(m);
        }
        return out;
    }

    /**
     * 任务详情：任务行 + 事件（从头，最多 500 条）+ 指标行 + 子任务 + 交付物正文 + 运行档案目录清单。
     * 事件用 after=0 全量取，不是增量游标——详情页要的是「这一轮从头到尾」；
     * 增量拉取是 eventsAfter 那个接口的用法，别在这里改成分页。
     * patch 正文超 60000 字截断并留一句「...[截断]」，全文在 patchFile 那个路径里。
     * 子任务各自再带一份 metrics：Task 行的 token 列分不清「这一家没报」和「它报了 0」，
     * 只有 metrics 行的 NULL 能——赛马/串联的对比栏靠这个才不至于把没报的读成 0。
     * archive 键只在档案目录真存在时才放：没有这个键＝这一轮没档案，不是档案是空的。
     */
    @GetMapping("/api/tasks/{id}")
    Map<String, Object> taskDetail(@PathVariable String id,
                                   @RequestParam(defaultValue = "0") int light) throws Exception {
        Task t = db.getTask(id);
        if (t == null) return Map.of("error", "not found");
        // light=1：只回「这一轮跑完没有」要的几个字段（前端 2.5 秒一次的收尾判定走它）。
        // 完整详情会把 500 条事件原文一起搬出来（实测大任务一次 5~9MB），每 2.5 秒搬一次纯属浪费。
        if (light == 1) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("id", t.id); lm.put("sessionId", t.sessionId);
            lm.put("state", t.state.name()); lm.put("finishedAt", t.finishedAt);
            return lm;
        }
        Map<String, Object> m = taskJson(t);
        m.put("eventCount", db.countEvents(id));
        List<Map<String, Object>> kids = new ArrayList<>();
        for (Task c : db.children(id)) {
            Map<String, Object> kj = taskJson(c);
            // 子任务也带上一行指标：赛马/串联的对比栏要能分清「这一家没报 token」和「它报了 0」。
            // Task 表里的 token 列是原始 long，读不出这两档，只有 metrics 行的 NULL 能——所以在这里补。
            kj.put("metrics", db.metricFor(c.id));
            kids.add(kj);
        }
        m.put("children", kids);
        if (t.patchFile != null && Files.exists(Path.of(t.patchFile))) {
            String p = Files.readString(Path.of(t.patchFile));
            m.put("patch", p.length() > 60000 ? p.substring(0, 60000) + "\n...[截断]" : p);
        }
        m.put("events", db.eventsAfter(id, 0, 500));
        m.put("metrics", db.metricFor(id));
        Path ar = cfg.taskArchive(id);
        if (Files.isDirectory(ar)) {
            List<Map<String, Object>> files = new ArrayList<>();
            try (Stream<Path> s = Files.list(ar)) {
                for (Path f : s.sorted().toList()) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("name", f.getFileName().toString());
                    fm.put("bytes", Files.isRegularFile(f) ? Files.size(f) : 0);
                    files.add(fm);
                }
            } catch (Exception ignore) { }
            m.put("archive", Map.of("dir", ar.toString(), "files", files));
        }
        return m;
    }

    /**
     * 时间线往后的分页（第九十二批，用户实报「越来越卡」）：回 {@code after} 之后最多 {@code limit} 条事件
     * （上限 500，与详情那一份同一口径）。
     *
     * <p>为什么要它：详情只回开头 500 条，以前剩下的全靠 SSE 流按 200 条一批续推——一条 4889 事件的轮次
     * 点开后要在接下来二十多秒里被推二十几批，每批都重画一次时间线；而这条轮次早就跑完了，
     * 根本没有什么「直播」可看。现在已结束的轮次不再挂流，界面在时间线末尾给「后面还有 N 步」，
     * 点一次才从这里取下一段；在跑的轮次照旧走流。
     */
    @GetMapping("/api/tasks/{id}/events")
    List<AgentEvent> taskEventsAfter(@PathVariable String id,
                                     @RequestParam(defaultValue = "0") long after,
                                     @RequestParam(defaultValue = "500") int limit) {
        if (db.getTask(id) == null) return List.of();
        return db.eventsAfter(id, Math.max(0, after), Math.max(1, Math.min(500, limit)));
    }

    /**
     * 这一轮「还要等多久」的估计，只拿真实历史撑着：同一家通道（有模型就同模型）最近 50 条
     * **成功**任务的 run_ms 分位。样本不足 3 条照实回 n，界面写「样本不够，不估计」——
     * 不拿 0 或默认值编一个"预计 5 分钟"出来。run_ms 不含排队，所以界面只在通道真开跑之后才把它当剩余时间用。
     */
    @GetMapping("/api/tasks/{id}/eta")
    Map<String, Object> taskEta(@PathVariable String id) {
        Task t = db.getTask(id);
        if (t == null) return Map.of("error", "not found");
        Map<String, Object> out = new LinkedHashMap<>(db.runStats(t.agentId, t.model, 50, 3));
        out.put("taskState", String.valueOf(t.state));
        out.put("startedAt", t.startedAt);
        out.put("createdAt", t.createdAt);
        return out;
    }

    /**
     * 下发一条任务。body 里每一项都是「这一条任务的写法」，没有全局默认：
     * budgetZero / fanout / chain / allowWrite 用 Boolean.TRUE.equals——键缺失与显式 false 同样落 false；
     * 唯独 injectBrief 是三态（没带＝跟随配置，带 true/false＝这条任务点名），别顺手把它也改成 TRUE.equals，
     * 那样用户「这条不注入」的点名就会被读成「没点名」。
     * 没带 sessionId 的下发（工作台、CLI、赛马、串联）一律先落一条会话——任务即会话，跑得完能回看能追问；
     * 带着 sessionId 进来的（在会话里问的）不重复建。
     * prompt 为空直接回 error、不进队列：空指令跑起来只会白烧一次通道超时。
     * attachments＝这条指令贴的图（第三十五批）：这里只把 JSON 变成 Image，通道/模型/形态三闸门都在 TaskService，
     * 判不过就是一条 RuntimeException，由下面的 catch 回成一句给用户看的中文。
     */
    @PostMapping("/api/tasks")
    Map<String, Object> create(@RequestBody Map<String, Object> body) {
        String prompt = String.valueOf(body.getOrDefault("prompt", "")).trim();
        if (prompt.isEmpty()) return Map.of("error", "prompt 不能为空");
        try {
            @SuppressWarnings("unchecked")
            List<String> fanoutAgents = (List<String>) body.get("agents");
            TaskService.NewTask req = new TaskService.NewTask(prompt,
                (String) body.get("agent"), (String) body.get("workdir"),
                Boolean.TRUE.equals(body.get("budgetZero")),
                Boolean.TRUE.equals(body.get("fanout")), fanoutAgents,
                Boolean.TRUE.equals(body.get("allowWrite")),
                strOrNull(body.get("model")), strOrNull(body.get("sessionId")), null,
                Boolean.TRUE.equals(body.get("chain")), strOrNull(body.get("reviewer")),
                // 三态：界面没这个字段＝跟随配置；给了 true/false＝这条任务点名
                body.containsKey("injectBrief") && body.get("injectBrief") != null
                    ? Boolean.TRUE.equals(body.get("injectBrief")) : null,
                imagesFrom(body.get("attachments")), strListOrEmpty(body.get("skills")),
                strOrNull(body.get("mode")),
                // 方案 → 实现：勾了才带（给了空串＝按 config 的 chain.planner）；没勾＝null，行为与以前一致
                Boolean.TRUE.equals(body.get("plan"))
                    ? (strOrNull(body.get("planner")) == null ? "auto" : strOrNull(body.get("planner"))) : null,
                // 方案段点名的模型：没给＝方案段用那家通道自己的默认（与实现段的 model 分开）
                Boolean.TRUE.equals(body.get("plan")) ? strOrNull(body.get("plannerModel")) : null);
            // 没带 sessionId 的下发（工作台、CLI、赛马、串联）一律先落一条会话：任务即会话，
            // 跑得完能回看历史、能接着追问。带着 sessionId 进来的（会话里问的）不重复建。
            Task t = req.sessionId() == null ? sessions.spawnWithSession(req) : tasks.createAndStart(req);
            return taskJson(t);
        } catch (RuntimeException e) {
            log.error("创建任务失败 body={}", body, e);
            return errorJson(TaskService.rootMsg(e));
        }
    }

    /** body 里的可选字符串：缺键、空串、以及前端 JSON 拼出来的字面 "null"，一律算「没有这一项」回 null。
     *  重试的「这一项要不要改」不能用它——那里「没带」和「清空」是两回事，见 pickOrNull。 */
    private static String strOrNull(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || s.equals("null") ? null : s;
    }

    /** 日志里的 URL 只留「协议+主机+端口+路径」，query 与 fragment 一律省略（可能带 token）。 */
    private static String logUrl(String u) {
        if (u == null) return "null";
        try {
            java.net.URI uri = java.net.URI.create(u);
            if (uri.getScheme() == null || uri.getHost() == null) return u.split("[?#]", 2)[0];
            StringBuilder sb = new StringBuilder(uri.getScheme()).append("://").append(uri.getHost());
            if (uri.getPort() != -1) sb.append(':').append(uri.getPort());
            if (uri.getRawPath() != null) sb.append(uri.getRawPath());
            if (uri.getRawQuery() != null) sb.append("?…");
            if (uri.getRawFragment() != null) sb.append("#…");
            return sb.toString();
        } catch (RuntimeException e) {
            return u.split("[?#]", 2)[0];
        }
    }

    /**
     * body.attachments（第三十五批）：前端把用户贴的图读成 data URL 后发 [{name,dataUrl}]。
     * 这里只换形状、不做判断——类型、张数、大小、通道、模型全在 TaskService 的闸门里，
     * 判不过会抛回一句中文，由 create() 的 catch 变成界面看得见的错误。
     * 但「这项根本读不出图」不放过：静默少收一张等于让用户以为模型看过了那张图。
     */
    private static List<AgentAdapter.Image> imagesFrom(Object o) {
        List<AgentAdapter.Image> out = new ArrayList<>();
        if (o == null) return out;                                     // 没带这个键＝这条指令没贴图
        if (!(o instanceof List<?> list)) {
            throw new IllegalArgumentException("attachments 必须是个数组（[{name,dataUrl}]），这次发的是 "
                + o.getClass().getSimpleName());
        }
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            String tag = "第 " + (i + 1) + " 张贴图";
            if (!(item instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException(tag + "不是对象，前端没拼对（要的是 {name,dataUrl}）");
            }
            String url = strOrNull(m.get("dataUrl"));
            if (url == null) {
                throw new IllegalArgumentException(tag + "没有 dataUrl——前端没把这张图读成 base64，"
                    + "这种半截贴图发出去等于没发");
            }
            String name = strOrNull(m.get("name"));
            out.add(new AgentAdapter.Image(name, url));
        }
        return out;
    }

    /**
     * 重试时「这一项要不要改」的三态读取：键不在 body 里＝不改，沿用原任务那一项（返回 null）；
     * 键在但值是空串＝改成"不点名"（返回空串，由 TaskService 落成 null＝走通道/自动路由）。
     * 用 strOrNull 会把这两种情况混成同一种，用户点了"换成别家、模型留空"却什么都没换。
     */
    private static String pickOrNull(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return null;
        Object v = body.get(key);
        return v == null || v.equals("null") ? "" : String.valueOf(v).trim();
    }

    /** 界面传的 args 是字符串数组；空表在 Integrations 那边意味着"用目录里核对过的启动参数"。 */
    private static List<String> strListOrEmpty(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) {
            String s = x == null ? "" : String.valueOf(x).trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /** 报错统一带分类码与处置建议：界面不用自己猜该显示哪句人话。 */
    private Map<String, Object> errorJson(String raw) {
        Errors.Classified c = Errors.classify(raw);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", raw);
        m.put("errorKind", c.kind());
        m.put("errorTitle", c.title());
        m.put("errorAdvice", c.advice());
        return m;
    }

    /** 取消一条任务。ok=false 只表示「这条已经终态或不存在」，不是接口出错——界面据此把按钮点灰，
     *  不该弹错误框。真正的收尾在 TaskService.cancel（先置标志、再收进程、终态由工作线程写）。 */
    @PostMapping("/api/tasks/{id}/cancel")
    Map<String, Object> cancel(@PathVariable String id) {
        log.info("取消任务 {}", id);
        return Map.of("ok", tasks.cancel(id));
    }

    /**
     * 重试：默认同指令/同 Agent/同目录/同权限档/同模型再开一个新任务，旧任务与档案原样保留。
     * 带 body 时可以换一家或换个模型再跑（用户要求：失败常常就是那一家那一刻的事，
     * 原样重发只会再失败一次）。只改这两项——目录、权限档、指令一律跟着原任务。
     */
    @PostMapping("/api/tasks/{id}/retry")
    Map<String, Object> retry(@PathVariable String id,
                              @RequestBody(required = false) Map<String, Object> body) {
        String pickAgent = pickOrNull(body, "agent");
        String pickModel = pickOrNull(body, "model");
        try {
            Task t = tasks.retry(id, pickAgent, pickModel);
            log.info("重试 {} → 新任务 {}（通道={} 模型={}）", id, t.id,
                pickAgent == null ? "沿用" : (pickAgent.isEmpty() ? "改为由平台路由" : pickAgent),
                pickModel == null ? "沿用" : (pickModel.isEmpty() ? "改为通道默认" : pickModel));
            return taskJson(t);
        } catch (RuntimeException e) {
            log.warn("重试 {} 失败: {}", id, e.toString());
            return errorJson(TaskService.rootMsg(e));
        }
    }

    /**
     * 这条任务改了哪几个文件、每个文件的改动块（给界面做左右对比）。
     * 只读 patch 本身，不读工作目录：patch 记的是"这条任务当时改了什么"，
     * 目录之后可能又被你自己动过，读实时目录会把两件事混成一件。
     */
    /**
     * 回看这一轮贴给 Agent 的图（第八十批）：noteAttachments 落库时已把每张原图写进任务档案
     * attachments/，但一直没有出口，界面上「问完以后图片就没法看了」。这里按 key 原样吐字节：
     * key 是纯数字时按「第 N 张」在档案里找 N.*（会话消息里只留了张数，没留扩展名）；
     * 否则按精确文件名找（时间线那条 attachments 事件里带的是精确名）。
     * 围栏三道：taskId 只认档案名集合里的字符；key 不许带路径分隔符与 ..；resolve 后必须真落在
     * attachments/ 里且是普通文件——图是只读档案，越界一律 404，不回错误体。
     */
    @GetMapping("/api/tasks/{id}/img/{key}")
    ResponseEntity<byte[]> taskImage(@PathVariable String id, @PathVariable String key) throws Exception {
        if (!id.matches("[0-9A-Za-z_-]{1,80}") || !key.matches("[0-9A-Za-z._-]{1,80}") || key.contains(".."))
            return ResponseEntity.badRequest().build();
        Path dir = cfg.taskArchive(id).resolve("attachments").toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) return ResponseEntity.notFound().build();
        Path f;
        if (key.matches("\\d+")) {
            try (Stream<Path> s = Files.list(dir)) {
                f = s.filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith(key + ".") && n.substring(key.length() + 1).matches("[A-Za-z0-9]+");
                }).sorted().findFirst().orElse(null);
            }
            if (f == null) return ResponseEntity.notFound().build();
        } else {
            f = dir.resolve(key).toAbsolutePath().normalize();
            if (!f.startsWith(dir) || !Files.isRegularFile(f)) return ResponseEntity.notFound().build();
        }
        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
        MediaType mt = n.endsWith(".png") ? MediaType.IMAGE_PNG
            : n.endsWith(".jpg") || n.endsWith(".jpeg") ? MediaType.IMAGE_JPEG
            : n.endsWith(".gif") ? MediaType.IMAGE_GIF
            : n.endsWith(".webp") ? MediaType.parseMediaType("image/webp")
            : MediaType.APPLICATION_OCTET_STREAM;
        return ResponseEntity.ok().contentType(mt).body(Files.readAllBytes(f));
    }

    @GetMapping("/api/tasks/{id}/files")
    Map<String, Object> taskFiles(@PathVariable String id) throws Exception {
        Task t = db.getTask(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", id);
        if (t == null) return Map.of("error", "任务不存在: " + id);
        m.put("workdir", t.workdir);
        m.put("state", t.state.name());
        if (t.patchFile == null || !Files.isRegularFile(Path.of(t.patchFile))) {
            m.put("files", List.of());
            if (t.patchFile != null) {
                m.put("note", "patch 文件已不存在（可能随任务删除或批量清理一起删了）：" + t.patchFile);
                return m;
            }
            List<String> why = notesOf(id);
            if (!why.isEmpty()) {
                m.put("note", String.join("；", why));
                m.put("repos", reposOf(id));
            } else {
                m.put("note", "这条任务没有交付物 patch：这个工作目录里没有可比对的版本库（git/svn），"
                    + "而且改动也不是平台动手写的（平台写的才会留改前底本）；"
                    + "只读档（没勾「允许改文件」）与跑在失败之前的任务同样没有。"
                    + "要改动清单：要么在 git/svn 仓库（或装着仓库的目录）里跑，要么让平台自己写文件。");
            }
            return m;
        }
        List<String> lines = Files.readAllLines(Path.of(t.patchFile), StandardCharsets.UTF_8);
        // 老 patch（修解码之前存的）的诚实口径：路径已经回位过没有、正文里还剩几行是当时存坏的。
        // 这两串数字只从这份文件本身算，不另存状态，也不拿"看起来修好了"当证据。
        long corrupt = lines.stream().filter(l -> !isPatchHeader(l) && l.indexOf('\uFFFD') >= 0).count();
        if (corrupt > 0) m.put("patchCorruptLines", corrupt);
        // 回位没命中的那些坏路径也得说：只报「正文还剩几行坏」会把「文件名还是乱的」这层藏起来。
        long badPaths = lines.stream().filter(l -> isPatchHeader(l) && l.indexOf('\uFFFD') >= 0).count();
        if (badPaths > 0) m.put("patchBadPaths", badPaths);
        if (Files.isRegularFile(Path.of(t.patchFile).getParent().resolve("pre-repair")
            .resolve(Path.of(t.patchFile).getFileName().toString())))
            m.put("patchRepaired", true);
        List<Map<String, Object>> files = new ArrayList<>();
        for (PatchView.File f : PatchView.parse(lines)) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("path", f.path()); fm.put("oldPath", f.oldPath()); fm.put("kind", f.kind());
            fm.put("adds", f.adds()); fm.put("dels", f.dels());
            fm.put("generated", PatchView.generated(f.path() == null ? f.oldPath() : f.path()));
            fm.put("hunks", hunksJson(f));
            files.add(fm);
        }
        m.put("files", files);
        attachVcsState(t.workdir, files);
        m.put("patchFile", t.patchFile);
        m.put("truncated", lines.size() >= 20000);
        m.put("repos", reposOf(id));
        List<String> notes = notesOf(id);
        if (!notes.isEmpty()) m.put("notes", notes);
        log.info("任务 {} 的改动文件清单：{} 个文件（patch={}）", id, files.size(), t.patchFile);
        return m;
    }

    /**
     * 头部路径行——与 {@code PatchRepair.isHeader} 同一个口径：那一边只修这些行，
     * 所以这一边的「还剩几行坏」也必须把它们排除掉，否则修完路径还会报「正文有坏行」。
     */
    private static boolean isPatchHeader(String raw) {
        return raw.startsWith("diff --git ") || raw.startsWith("--- ") || raw.startsWith("+++ ")
            || raw.startsWith("rename from ") || raw.startsWith("rename to ");
    }

    /**
     * 交付物里这一份文件归哪个仓库管、在那个仓库里的路径是什么、该跟哪个基线比。
     * 归属是从交付物事件里记的那份仓库清单推出来的——一个工作目录装着好几个仓库时，
     * 只有问对仓库才有「已提交版本」可问，问错地方就是拿 A 仓库的版本去比 B 仓库的文件。
     */
    private record Owner(String root, String relInRepo, String kind, String baseline, String display, String label) {}

    /** 在交付物事件记下的仓库清单里给 patch 路径找归属仓库：取能罩住它的那个「最长 rel」。
     *  rel 为 "." 表示仓库根就是工作目录本身（容器目录那种），这时 patch 路径直接当仓库内路径用。
     *  kind=none 的条目跳过——没有基线可比；一条都对不上回 null，调用方退回「跟本轮改前比」的旧口径，
     *  绝不拿 A 仓库的已提交版本去比 B 仓库的文件。 */
    private Owner ownerOf(String taskId, String workdir, String patchPath) {
        if (workdir == null || patchPath == null) return null;
        String best = null;
        Map<String, Object> bestMap = null;
        for (Map<String, Object> r : reposOf(taskId)) {
            Object relO = r.get("rel"), kindO = r.get("kind");
            if (relO == null || kindO == null || "none".equals(kindO)) continue;
            String rel = String.valueOf(relO);
            String rest = null;
            if (".".equals(rel)) rest = patchPath;
            else if (patchPath.startsWith(rel + "/")) rest = patchPath.substring(rel.length() + 1);
            if (rest == null) continue;
            if (best == null || rel.length() > best.length()) { best = rel; bestMap = r; bestMap.put("_rest", rest); }
        }
        if (bestMap == null) return null;
        Object b = bestMap.get("baseline");
        Object label = bestMap.get("label");
        return new Owner(String.valueOf(bestMap.get("root")), String.valueOf(bestMap.get("_rest")),
            String.valueOf(bestMap.get("kind")), b == null ? null : String.valueOf(b), best,
            label == null ? best : String.valueOf(label));
    }

    /** 交付物事件里那份仓库清单；老任务只有 baseline 一个字段时返回空表（调用方退回旧口径）。 */
    private List<Map<String, Object>> reposOf(String taskId) {
        String data = lastArtifactData(taskId);
        if (data == null) return List.of();
        try {
            JsonNode arr = om.readTree(data).path("repos");
            List<Map<String, Object>> out = new ArrayList<>();
            if (!arr.isArray()) return out;
            for (JsonNode n : arr) {
                Map<String, Object> m = new LinkedHashMap<>();
                n.fieldNames().forEachRemaining(k -> m.put(k, n.get(k).isNull() ? null : n.get(k).asText()));
                out.add(m);
            }
            return out;
        } catch (Exception e) { return List.of(); }
    }

    /**
     * 给改动清单里每一份文件补上<b>磁盘此刻</b>的版本状态：{@code vcsStatus}/{@code vcsBucket}/
     * {@code vcsReason}/{@code vcsRepo}，界面据此把「还没加入版本管理」的那几份单独标色、给出「加入 VCS」这一步。
     * <p>patch 记的是「这一轮改了什么」，它不知道这份文件后来有没有被 add 进 git/svn——所以这里必须实问一次，
     * 不能拿 patch 的 kind（新增/修改）当版本状态：那是「任务动过它」，不是「版本库认得它」。
     * <p>分组口径与 {@code /api/vcs/plan}、{@code /api/vcs/add}、{@code /api/vcs/commit} 完全一致（都走
     * {@link #groupByRepo}），保证清单上标的颜色跟用户点「提交」后逐条报的原因对得上。
     * 每个仓库只问一次状态，问不动的那些逐条带原因，绝不静默当成「干净」。
     */
    private void attachVcsState(String workdir, List<Map<String, Object>> files) {
        if (files.isEmpty()) return;
        if (workdir == null || workdir.isBlank()) {
            for (Map<String, Object> fm : files) {
                fm.put("vcsBucket", Git.BUCKET_SKIP);
                fm.put("vcsReason", "这条任务没有工作目录，问不了磁盘上的版本状态");
            }
            return;
        }
        String wd = PathKey.of(workdir, cfg.root);
        List<String> abs = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> fm : files) {
            Object p = fm.get("path") == null ? fm.get("oldPath") : fm.get("path");
            String rel = p == null ? "" : String.valueOf(p).trim();
            String k = "";
            if (!rel.isEmpty()) {
                try {
                    String a = Path.of(wd, rel.replace('/', File.separatorChar))
                        .toAbsolutePath().normalize().toString();
                    abs.add(a);
                    k = a.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
                } catch (Exception e) { /* 落不进工作目录的畸形路径：下面按「算不出绝对路径」报 */ }
            }
            keys.add(k);
        }
        Grouped g = groupByRepo(abs);
        Map<String, Git.PathState> states = new LinkedHashMap<>();
        Map<String, String> reposByKey = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : g.byRepo().entrySet()) {
            for (Git.PathState st : Git.inspectPaths(e.getKey(), new ArrayList<>(e.getValue()))) {
                String k = Path.of(e.getKey(), st.rel()).toAbsolutePath().normalize().toString()
                    .replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
                states.put(k, st);
                reposByKey.put(k, e.getKey());
            }
        }
        Map<String, String> noRepo = new LinkedHashMap<>();
        for (Map<String, Object> s : g.skipped()) {
            Object p = s.get("path"), r = s.get("reason");
            if (p != null) noRepo.put(String.valueOf(p).replace('\\', '/').toLowerCase(java.util.Locale.ROOT),
                r == null ? "不在 git / svn 仓库里" : String.valueOf(r));
        }
        for (int i = 0; i < files.size(); i++) {
            Map<String, Object> fm = files.get(i);
            String k = keys.get(i);
            Git.PathState st = k.isEmpty() ? null : states.get(k);
            fm.put("vcsRepo", st == null ? null : reposByKey.get(k));
            if (st != null) {
                fm.put("vcsStatus", st.status());
                fm.put("vcsBucket", st.bucket());
                fm.put("vcsReason", st.reason());
            } else if (!k.isEmpty() && noRepo.containsKey(k)) {
                fm.put("vcsBucket", Git.BUCKET_SKIP);
                fm.put("vcsReason", noRepo.get(k));
            } else if (!k.isEmpty()) {
                fm.put("vcsBucket", Git.BUCKET_SKIP);
                fm.put("vcsReason", "版本库没有回这一条的状态（路径落在仓库里但命令没报它），不能当成「没有改动」");
            } else {
                fm.put("vcsBucket", Git.BUCKET_SKIP);
                fm.put("vcsReason", fm.get("path") == null && fm.get("oldPath") == null
                    ? "交付物里这份没有可读的路径，问不了版本状态" : "工作目录下的绝对路径算不出来，问不了版本状态");
            }
        }
    }

    /** 交付物事件里那份「这一轮为什么没出 patch / 哪些文件被跳过」的人话说明。     *  老任务没这个字段、JSON 读坏，一律回空表不抛——提示是加分项，不能把详情页带崩。 */
    private List<String> notesOf(String taskId) {
        String data = lastArtifactData(taskId);
        if (data == null) return List.of();
        try {
            JsonNode arr = om.readTree(data).path("notes");
            List<String> out = new ArrayList<>();
            if (arr.isArray()) arr.forEach(n -> { String s = n.asText(""); if (!s.isBlank()) out.add(s); });
            return out;
        } catch (Exception e) { return List.of(); }
    }

    /** 交付物那一条事件的 data：有 patch 记在 artifact，没 patch 记在 artifact_none（原因同样要能读到）。 */
    private String lastArtifactData(String taskId) {
        String d = db.lastEventData(taskId, "artifact");
        return d != null && !d.isBlank() ? d : db.lastEventData(taskId, "artifact_none");
    }

    /**
     * 打开整份文件做左右对比。
     * 改前从 git 的版本库里取（基线 commit 记在交付物事件里），改后由 patch 的改动块在内存里重建，
     * 两边都不读工作目录：磁盘可能后来又被你自己动过，那是另一件事，这里只核对它一次（diskDiffers）。
     * path 只认 patch 里记着的那几个，所以这个接口读不到改动清单之外的任何文件。
     */
    @GetMapping("/api/tasks/{id}/files/full")
    Map<String, Object> taskFileFull(@PathVariable String id, @RequestParam String path) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", id); m.put("path", path);
        Task t = db.getTask(id);
        if (t == null) return Map.of("error", "任务不存在: " + id);
        m.put("workdir", t.workdir);
        if (t.patchFile == null || !Files.isRegularFile(Path.of(t.patchFile))) {
            return Map.of("error", "这条任务没有交付物 patch，没有可比对的改动。", "taskId", id, "path", path);
        }
        PatchView.File f = null;
        for (PatchView.File x : PatchView.parse(Files.readAllLines(Path.of(t.patchFile), StandardCharsets.UTF_8))) {
            if (path.equals(x.path()) || path.equals(x.oldPath())) { f = x; break; }
        }
        if (f == null) {
            return Map.of("error", "这个文件不在这条任务的改动清单里（全文对比只开放 patch 记着的那些路径）：" + path,
                "taskId", id, "path", path);
        }
        m.put("kind", f.kind()); m.put("oldPath", f.oldPath());
        m.put("adds", f.adds()); m.put("dels", f.dels());
        String wd = t.workdir == null || t.workdir.isBlank() ? null : PathKey.of(t.workdir, cfg.root);
        String baseline = baselineOf(id);
        Owner owner = ownerOf(id, wd, f.path() == null ? f.oldPath() : f.path());
        // 界面上念的是这一份文件自己的基线口径（哪个仓库、HEAD 还是 BASE），不是整条任务第一个仓库那一串
        m.put("repo", owner == null ? null : owner.display());
        m.put("repoKind", owner == null ? null : owner.kind());
        if (owner != null) {
            m.put("baseline", owner.label());
        } else if (!reposOf(id).isEmpty()) {
            // 采集时明明认到过仓库，这一份却不在任何仓库里（没进版本管理）。
            // 这时候把第一个仓库的 HEAD 写上来是假基线：那份提交跟这个文件一点关系都没有。
            m.put("baseline", null);
            m.put("baselineNote", "这份文件不在采集到的任何一个仓库里，没有已提交版本可比——"
                + "改前正文只能用平台动手写它之前留的那份底。");
        } else {
            m.put("baseline", baseline);      // 老任务只记了一个 baseline，照旧念它
        }

        List<String> before;
        String beforeSource;
        if (f.emptyBefore()) {
            before = List.of();
            beforeSource = "这条任务新建的文件，基线里没有它";
        } else {
            String rel = f.oldPath() != null && !f.oldPath().isBlank() ? f.oldPath() : f.path();
            Git.ApplyResult byRev;
            String txt;
            if (owner == null) {
                // 老任务只记了一个 baseline，或这份文件压根不在仓库里：按旧口径在工作目录自己问 git
                byRev = Git.showFileRaw(wd, baseline, rel);
                txt = byRev.ok() ? byRev.out() : null;
                beforeSource = txt != null ? "git show " + baseline + ":" + rel : null;
            } else if ("svn".equals(owner.kind())) {
                byRev = Git.svnCatBase(owner.root(), owner.relInRepo());
                txt = byRev.ok() ? byRev.out() : null;
                beforeSource = txt != null ? "svn cat -r BASE " + owner.relInRepo()
                    + "（仓库 " + owner.display() + "，BASE＝上次 update 下来那份）" : null;
            } else {
                byRev = Git.showFileRaw(owner.root(), owner.baseline(), owner.relInRepo());
                txt = byRev.ok() ? byRev.out() : null;
                beforeSource = txt != null ? "git show " + owner.baseline() + ":" + owner.relInRepo()
                    + "（仓库 " + owner.display() + "）" : null;
            }
            if (txt == null && owner != null && "git".equals(owner.kind()) && f.preBlob() != null) {
                // 基线那条腿走不通时，命令的原话要留在日志里：这一轮就是靠它对上「路径带 a/ 前缀」这个真 bug 的。
                log.warn("任务 {} 全文对比 {}：在仓库 {} 里 git show {}:{} 取不到（exit={}，{}），改试 patch 里记的改前对象 {}",
                    id, rel, owner.root(), owner.baseline(), owner.relInRepo(), byRev.exit(),
                    byRev.err().isBlank() ? "无报错输出" : byRev.err().trim(), f.preBlob());
                txt = Git.showBlob(owner.root(), f.preBlob());     // 基线 commit 找不回来时按 patch 记的改前对象取
                beforeSource = txt != null ? "git show " + f.preBlob() + "（patch 里记的改前对象）" : null;
            }
            if (txt == null) {
                // 规则②：没进版本管理、由平台动手写的文件，改前只有那份写前留底
                String snap = com.agenthub.artifact.LocalSnap.beforeOf(cfg.taskArchive(id), rel);
                if (snap != null) {
                    txt = snap;
                    beforeSource = "平台写这份文件之前留的底（它不在任何 git/svn 仓库里，没有已提交版本可比）";
                }
            }
            if (txt == null) {
                m.put("error", wd == null ? "这条任务没有工作目录，取不到改前正文。"
                    : owner == null && baseline == null
                        ? "这条任务没有记下基线（老任务或事件已清理），这份文件又不在任何仓库里，也没有平台的写前留底，取不到改前正文。"
                    : "在 " + (owner == null ? wd : owner.root()) + " 里用"
                        + (owner == null ? "基线 " + baseline : owner.label())
                        + " 取不到 " + (owner == null ? rel : owner.relInRepo()) + " 的改前正文。"
                        + "可能那个版本里没有这个文件、也可能这个仓库后来被清理过。")
                    ;
                m.put("filesNote", "改动块对比不依赖 git，仍然完整可看。");
                return m;
            }
            before = splitLines(txt);
        }
        PatchView.Full full = PatchView.compare(before, f);
        if (full.rows().isEmpty()) {
            m.put("note", "这份文件超过全文对比上限 " + UiLimits.diffMaxLabel()
                + "，两栏读不动；请退回上面的改动块对比，那份是完整的。"
                + "（上限写在 config/agenthub.yaml 的 ui.full-diff-max-lines，改成 0 就是不限。）");
            m.put("beforeLines", before.size());
            return m;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (PatchView.Row r : full.rows()) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("kind", r.kind());
            putSide(rm, "o", r.old());
            putSide(rm, "n", r.nw());
            rows.add(rm);
        }
        m.put("rows", rows);
        m.put("beforeLines", before.size());
        m.put("afterLines", full.after().size());
        m.put("beforeSource", beforeSource);
        m.put("contextMismatch", full.mismatch());
        if (full.mismatch() > 0) {
            m.put("note", "patch 里有 " + full.mismatch() + " 行上下文和这份改前正文对不上——"
                + "这条任务当时是在比这个基线更新的版本上跑的。左栏按 patch 自己记的那一行显示。");
        }
        // 只核对，不参与重建：磁盘现在是什么，是「你现在手里有什么」，与「这条任务改成了什么」分开说。
        String diskNote = null;
        boolean diskDiffers = false;
        if (wd == null) diskNote = "这条任务没有工作目录，没有可核对的磁盘文件。";
        else {
            Map<String, Object> d = fs.read(Path.of(wd, f.path().replace('/', File.separatorChar)).toString(),
                readFences());
            if (d.get("error") != null) {
                diskNote = "磁盘上这个文件读不了：" + d.get("error")
                    + "（也可能是这条任务把它删了或改名了）。";
            } else {
                if (Boolean.TRUE.equals(d.get("truncated"))) {
                    diskNote = "磁盘文件超过界面读取上限，这次没核对出结果。";
                } else {
                    String now = String.join("\n", splitLines(String.valueOf(d.getOrDefault("content", ""))));
                    diskDiffers = !now.equals(String.join("\n", full.after()));
                    if (diskDiffers) diskNote = "磁盘当前内容与这条任务重建出来的改后正文不一致"
                        + "：你后来可能又改过这个文件、删了它或换到别的分支，也可能只是编码与换行符的差异。";
                }
            }
        }
        m.put("diskDiffers", diskDiffers);
        if (diskNote != null) m.put("diskNote", diskNote);
        log.info("任务 {} 全文对比 {}：改前取 {}（{} 行），重建改后 {} 行，与磁盘{}一致，上下文对不上 {} 行",
            id, f.path(), beforeSource, before.size(), full.after().size(),
            diskDiffers ? "不" : "", full.mismatch());
        return m;
    }

    /** 并排的一格：行号、正文、行内改动区间（只有 chg 行才有区间）。 */
    private static void putSide(Map<String, Object> to, String key, PatchView.Side s) {
        if (s == null) { to.put(key, null); return; }
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("no", s.no()); sm.put("text", s.text());
        sm.put("hi", s.hiFrom() < 0 ? List.of() : List.of(s.hiFrom(), s.hiTo()));
        to.put(key, sm);
    }

    /** 交付物生成那一刻记下的基线 commit（只存在 artifact 事件的 data 里；实时 HEAD 会读错）。 */
    private String baselineOf(String taskId) {
        String data = db.lastEventData(taskId, "artifact");
        if (data == null || data.isBlank()) return null;
        try {
            String v = om.readTree(data).path("baseline").asText(null);
            return v == null || v.isBlank() ? null : v;
        } catch (Exception e) { return null; }
    }

    /** 按行切开：去掉行尾 \r、丢掉正文末尾那个空尾巴，patch 侧与 git 侧才对齐得起来。 */
    private static List<String> splitLines(String s) {
        if (s == null || s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(Arrays.asList(s.split("\r?\n", -1)));
        if (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }

    /** patch 里的改动块摊成前端 hunkSide() 认的形状：行号空着就是不占那一侧（新增行没有旧号）。 */
    private static List<Map<String, Object>> hunksJson(PatchView.File f) {
        List<Map<String, Object>> hs = new ArrayList<>();
        for (PatchView.Hunk h : f.hunks()) {
            Map<String, Object> hm = new LinkedHashMap<>();
            hm.put("oldStart", h.oldStart());
            hm.put("newStart", h.newStart());
            List<Map<String, Object>> ls = new ArrayList<>();
            for (PatchView.Line l : h.lines()) {
                Map<String, Object> lm = new LinkedHashMap<>();
                lm.put("kind", l.kind());
                lm.put("old", l.oldNo() == null ? "" : String.valueOf(l.oldNo()));
                lm.put("new", l.newNo() == null ? "" : String.valueOf(l.newNo()));
                lm.put("text", l.text());
                ls.add(lm);
            }
            hm.put("lines", ls);
            hs.add(hm);
        }
        return hs;
    }

    /** 给界面摆的长文本（命令输出、错误正文）截断：省略号后面必须带上原文长度，「只给前一段」不许被读成「就这么长」。 */
    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…（共 " + s.length() + " 字符，只显示前 " + max + "）";
    }

    /**
     * 采纳交付物：把这条任务的 patch 落回它自己的工作目录（06 的 W1）。
     * 不带 confirm 或 confirm=false ＝只做 `git apply --check` 预检，一个字都不写；
     * confirm=true 才真写。写进去的只有 patch 里那几个文件，不 add、不 commit。
     */
    @PostMapping("/api/tasks/{id}/apply")
    Map<String, Object> applyPatch(@PathVariable String id,
                                   @RequestBody(required = false) Map<String, Object> body,
                                   HttpServletRequest req) {
        boolean confirm = body != null && Boolean.TRUE.equals(body.get("confirm"));
        if (confirm && !HighRiskAudit.confirmed(req, "tasks.apply"))
            return HighRiskAudit.confirmRequired("tasks.apply", "落地交付物");
        if (confirm) HighRiskAudit.recordConfirmed(cfg, req, "tasks.apply", "落地交付物");
        Map<String, Object> m = tasks.applyPatch(id, confirm);
        log.info("交付物{} 任务 {}：stage={} ok={}",
            confirm ? "落地" : "预检", id, m.getOrDefault("stage", "-"), m.getOrDefault("ok", false));
        return m;
    }

    /**
     * 整轮回退（第六十五批，借鉴 Cursor/Windsurf 的 Checkpoints，用户点单）：把这条任务的交付物 patch
     * <b>反向应用</b>，这一轮落在盘上的全部改动一次性撤回。不带 confirm ＝只跑
     * {@code git apply --check --reverse} 预演（一个字节都不写）；confirm=true 才真退。
     * 两道门（预演 + 路径围栏）与判定口径见 {@link TaskService#revertPatch}——预演不过整仓不动。
     */
    @PostMapping("/api/tasks/{id}/revert")
    Map<String, Object> revertPatch(@PathVariable String id,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest req) {
        boolean confirm = body != null && Boolean.TRUE.equals(body.get("confirm"));
        if (confirm && !HighRiskAudit.confirmed(req, "tasks.revert"))
            return HighRiskAudit.confirmRequired("tasks.revert", "整轮回退交付物");
        if (confirm) HighRiskAudit.recordConfirmed(cfg, req, "tasks.revert", "整轮回退交付物");
        Map<String, Object> m = tasks.revertPatch(id, confirm);
        log.info("交付物{}（整轮回退）任务 {}：stage={} ok={}",
            confirm ? "回退" : "预演", id, m.getOrDefault("stage", "-"), m.getOrDefault("ok", false));
        return m;
    }

    // ---------- 指令分析（第六十五批补：自动总结模板候选 + 写作习惯 md，全部只读） ----------
    // 数据源就是 tasks 表里的 prompt 原文（你每一条下发指令的原文都落了盘），不需要新查询。
    // 归一化模板化：数字→N、带盘符或含斜杠的 token→P、引号/书名号包裹→X、连续空白→一个空格、
    // 英文转小写——变量归一后重复≥2 的句式就是「模板候选」。分析在前端弹层展示，
    // 「存为模板」把候选写进 localStorage 的模板库（ah.promptTpls），与手存模板同一份。

    /** 模板化归一：把指令里的变量位（数字/路径/引号内容）换成占位符，剩下的骨架就是「句式」。 */
    private static String normPrompt(String s) {
        if (s == null) return "";
        String x = s.replaceAll("\\s+", " ").trim();
        x = x.replaceAll("\"[^\"]*\"", "X").replaceAll("“[^”]*”", "X").replaceAll("「[^」]*」", "X");
        x = x.replaceAll("\\d+(\\.\\d+)?", "N");
        StringBuilder sb = new StringBuilder();
        for (String tk : x.split(" ")) {
            if (tk.matches(".*\\\\.*") || (tk.matches(".*/.*") && tk.length() > 3)) sb.append("P ");
            else sb.append(tk.toLowerCase()).append(' ');
        }
        return sb.toString().trim();
    }

    /** 最近 cap 条「没有父任务」的任务指令（父任务的子席 prompt 与父相同，计进去会把赛马翻倍）。 */
    private List<String> recentPrompts(int cap) {
        List<String> out = new ArrayList<>();
        for (Task t : db.listTasks(cap, null)) {
            if (t.parentId != null && !t.parentId.isBlank()) continue;
            String p = t.prompt == null ? "" : t.prompt.replaceAll("\\s+", " ").trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    /** 常用指令候选：模板化归一后出现 ≥minCount 次的句式，每条带最多 3 条代表原话。 */
    @GetMapping("/api/prompts/analyze")
    Map<String, Object> promptsAnalyze(@RequestParam(defaultValue = "2") int minCount) {
        List<String> prompts = recentPrompts(800);
        Map<String, Integer> byNorm = new LinkedHashMap<>();
        Map<String, List<String>> examples = new LinkedHashMap<>();
        for (String p : prompts) {
            String n = normPrompt(p);
            if (n.length() < 6) continue;                 // 太短（“继续”“好的”）不成句式
            byNorm.merge(n, 1, Integer::sum);
            List<String> ex = examples.computeIfAbsent(n, k -> new ArrayList<>());
            if (ex.size() < 3 && ex.stream().noneMatch(e -> e.equals(p))) ex.add(p);
        }
        List<Map<String, Object>> clusters = new ArrayList<>();
        byNorm.entrySet().stream()
            .filter(e -> e.getValue() >= Math.max(2, minCount))
            .sorted((a, b) -> b.getValue() - a.getValue())
            .limit(15)
            .forEach(e -> {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("norm", e.getKey());
                c.put("count", e.getValue());
                c.put("examples", examples.getOrDefault(e.getKey(), List.of()));
                clusters.add(c);
            });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sample", prompts.size());
        m.put("clusters", clusters);
        return m;
    }

    /** 关键词→任务类型：按指令文本里的命中归类（一条指令可命中多类），只统计真命中的。 */
    private static final Map<String, List<String>> KIND_WORDS = Map.of(
        "注释", List.of("注释"),
        "评审/审查", List.of("评审", "审查", "review", "校验该校验"),
        "SQL/库表", List.of("sql", "库表", "建表", "索引", "mybatis"),
        "配置", List.of("配置", "config", "yaml", "参数"),
        "文档", List.of("文档", "md", "设计文档", "说明书"),
        "异常/容错", List.of("异常", "容错", "报错", "try", "catch"),
        "日志", List.of("日志", "log"),
        "重构/整理", List.of("重构", "整理", "合并", "拆分", "统一"));

    /** 写作习惯画像（第六十五批补）：从指令原文归纳「最常做的事 / 指令风格 / 约束词 / 通道与工作区」，
     *  直接拼好一份简洁 md 返回——口径在文首写明：依据是指令文本统计，不是对代码本身的静态分析。 */
    @GetMapping("/api/prompts/habits")
    Map<String, Object> promptsHabits() {
        List<Task> ts = new ArrayList<>();
        for (Task t : db.listTasks(800, null)) {
            if (t.parentId != null && !t.parentId.isBlank()) continue;
            if (t.prompt != null && !t.prompt.isBlank()) ts.add(t);
        }
        int n = ts.size();
        Map<String, Integer> kinds = new LinkedHashMap<>();
        Map<String, Integer> agents = new LinkedHashMap<>();
        Map<String, Integer> ws = new LinkedHashMap<>();
        int shortLen = 0, midLen = 0, longLen = 0;
        Map<String, Integer> words = new LinkedHashMap<>();
        for (String w : List.of("不要", "必须", "统一", "顺便", "尽量", "直接", "全部", "禁止", "别")) words.put(w, 0);
        for (Task t : ts) {
            String p = t.prompt.replaceAll("\\s+", " ");
            int len = p.length();
            if (len < 20) shortLen++; else if (len <= 100) midLen++; else longLen++;
            for (var e : KIND_WORDS.entrySet()) {
                for (String w : e.getValue()) {
                    if (p.toLowerCase().contains(w)) { kinds.merge(e.getKey(), 1, Integer::sum); break; }
                }
            }
            for (String w : words.keySet()) if (p.contains(w)) words.merge(w, 1, Integer::sum);
            if (t.agentId != null && !t.agentId.isBlank()) agents.merge(t.agentId, 1, Integer::sum);
            if (t.workdir != null && !t.workdir.isBlank()) ws.merge(t.workdir, 1, Integer::sum);
        }
        StringBuilder md = new StringBuilder();
        md.append("# 代码写作习惯画像（依据指令归纳）\n\n")
          .append("> 口径说明：这份画像从平台记录的 **").append(n)
          .append(" 条下发指令原文**统计而来（词频、句式、约束词、通道与工作区分布），\n")
          .append("> 不是对代码本身的静态分析。生成时间：")
          .append(java.time.LocalDateTime.now().withNano(0)).append("，随时可重新生成。\n\n");
        md.append("## 最常做的事\n");
        kinds.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(6)
            .forEach(e -> md.append("- ").append(e.getKey()).append("：").append(e.getValue())
                .append(" 次（约 ").append(n > 0 ? Math.round(e.getValue() * 100.0 / n) : 0).append("% 的指令涉及）\n"));
        if (kinds.isEmpty()) md.append("-（样本里没有命中已知类型的指令）\n");
        md.append("\n## 指令风格\n")
          .append("- 短指令（<20 字）：").append(shortLen).append(" 条；中等（20~100 字）：").append(midLen)
          .append(" 条；长指令（>100 字）：").append(longLen).append(" 条\n");
        words.entrySet().stream().filter(e -> e.getValue() > 0)
            .forEach(e -> md.append("- 「").append(e.getKey()).append("」出现 ").append(e.getValue()).append(" 次\n"));
        md.append("\n## 高频句式（模板化归一后重复 ≥2 次）\n");
        Map<String, Integer> byNorm = new LinkedHashMap<>();
        for (Task t : ts) {
            String k = normPrompt(t.prompt);
            if (k.length() >= 6) byNorm.merge(k, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> top = byNorm.entrySet().stream()
            .filter(e -> e.getValue() >= 2).sorted((a, b) -> b.getValue() - a.getValue()).limit(8).toList();
        if (top.isEmpty()) md.append("-（没有重复 ≥2 次的句式）\n");
        int i = 1;
        for (var e : top) {
            // 长句式截断到 60 字：整篇文档当指令发的那种（实测出现过 ×2 的千字长指令）会把 md 撑爆；
            // 归一化文本已经把变量挖掉了，前 60 字足够认出是哪个句式。
            String head = e.getKey().length() > 60 ? e.getKey().substring(0, 60) + "…" : e.getKey();
            md.append(i++).append(". 「").append(head).append("」× ").append(e.getValue()).append('\n');
        }
        md.append("\n## 通道与工作区\n");
        agents.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(5)
            .forEach(e -> md.append("- 通道 ").append(e.getKey()).append("：").append(e.getValue()).append(" 轮\n"));
        ws.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(5)
            .forEach(e -> md.append("- 工作区 ").append(baseNameOf(e.getKey())).append("：").append(e.getValue()).append(" 轮\n"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sample", n);
        m.put("md", md.toString());
        return m;
    }

    /** 把前端传来的习惯 md 落盘到平台数据目录（analysis/代码写作习惯.md），返回路径供「打开」。 */
    @PostMapping("/api/prompts/habits/save")
    Map<String, Object> promptsHabitsSave(@RequestBody Map<String, Object> body) {
        Object raw = body.get("md");
        // 键存在但值为 null 时 String.valueOf 会得到字面量 "null" 落成文件（审查修复）——显式判掉；
        // 再给一个 1MB 的体量上限：这份是给人看的摘要文档，不是转储出口。
        String md = raw == null ? "" : String.valueOf(raw);
        if (md.isBlank() || "null".equals(md)) return Map.of("error", "md 不能为空（先在分析里生成）");
        if (md.length() > 1_000_000) return Map.of("error", "md 超过 1MB，不是摘要文档该有的体量，拒绝落盘");
        try {
            java.nio.file.Path dir = cfg.dataDir.resolve("analysis");
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Path f = dir.resolve("代码写作习惯.md");
            java.nio.file.Files.writeString(f, md, java.nio.charset.StandardCharsets.UTF_8);
            log.info("写作习惯画像已落盘 {}", f);
            return Map.of("ok", true, "path", f.toString(), "bytes", md.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        } catch (Exception e) {
            return Map.of("error", "落盘失败：" + e.getMessage());
        }
    }

    /**
     * 删除单条任务（含赛马子任务、事件、指标、审批、运行档案目录与 patch 文件）。
     * 只动本工具自己的记录与档案，工作区里 Agent 已写下的代码不回滚。
     */
    @DeleteMapping("/api/tasks/{id}")
    Map<String, Object> deleteTask(@PathVariable String id) {
        int n = tasks.deleteTask(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", n > 0);
        m.put("deleted", n);
        if (n == 0) m.put("error", "任务不存在或已被删除: " + id);
        return m;
    }

    /** 批量清理：只删终态任务（成功/失败/已取消）；执行中与待审批的一条都不碰。 */
    @PostMapping("/api/tasks/purge")
    Map<String, Object> purgeTasks(@RequestBody(required = false) Map<String, Object> body,
                                   HttpServletRequest req) {
        if (body == null || !Boolean.TRUE.equals(body.get("confirm"))) {
            return Map.of("error", "需要 confirm:true 才会真的删除（这是不可恢复的操作）",
                "willDelete", db.taskIdsByState(java.util.EnumSet.of(
                    Models.TaskState.succeeded, Models.TaskState.failed, Models.TaskState.cancelled)).size());
        }
        if (!HighRiskAudit.confirmed(req, "tasks.purge"))
            return HighRiskAudit.confirmRequired("tasks.purge", "批量清理已结束任务");
        HighRiskAudit.recordConfirmed(cfg, req, "tasks.purge", "批量清理已结束任务");
        int n = tasks.purgeFinished();
        log.info("批量清理任务 {} 条（界面请求）", n);
        return Map.of("ok", true, "deleted", n);
    }

    /** after = 客户端已渲染到的事件序号；否则详情接口拉到的事件会被 SSE 再放一遍。 */
    @GetMapping("/api/tasks/{id}/stream")
    SseEmitter stream(@PathVariable String id, @RequestParam(defaultValue = "0") long after) {
        SseEmitter em = new SseEmitter(600_000L);
        Thread.ofVirtual().start(() -> {
            long cursor = after;
            try {
                while (true) {
                    var events = db.eventsAfter(id, cursor, 200);
                    for (var e : events) {
                        cursor = e.seq();
                        em.send(SseEmitter.event().name(e.type()).data(om.writeValueAsString(e)));
                    }
                    // 只查 state 一列（原来每 400ms 把整行含 result 读一遍）；间隔放到 800ms，
                    // 推送的是增量事件，慢半拍不影响体感，但 DB 查询与 SSE 线程唤醒直接减半。
                    String st = db.taskState(id);
                    if (st != null && Models.TaskState.valueOf(st).terminal()
                        && db.eventsAfter(id, cursor, 5).isEmpty()) {
                        em.send(SseEmitter.event().name("done").data("{}"));
                        break;
                    }
                    Thread.sleep(800);
                }
                em.complete();
            } catch (Exception ignore) { em.complete(); }
        });
        return em;
    }

    /**
     * 通道清单：配置里每一家都回出来，health 是当场探出来的，不是照抄配置。
     * 三种探法分开——OPENAI_COMPAT 看网关健康检查；CLI_HEADLESS 与 ACP 先看 command 是不是一个
     * 存在的文件，再退回 PATH 上找（Integrations.which）。探不到写 "MISSING:命令"，
     * 不能只回一个布尔：界面得告诉用户缺的是哪个命令，他才有得可补。
     * 能不能按任务点名模型、只读档是否强制、能不能参赛（赛马资格与原因）都在这里一次给齐：
     * 判定口径只有一处（AgentProfile 与 Router），界面不许自己再算一套——赛马当年就吃过「两个口径」的亏。
     */
    @GetMapping("/api/agents")
    List<Map<String, Object>> agentList() {
        List<Map<String, Object>> out = new ArrayList<>();
        String gw = gatewayHealth();
        for (AgentProfile p : cfg.agents.values()) {
            String health;
            switch (p.kind()) {
                case OPENAI_COMPAT -> {
                    var prov = cfg.providerFor(p.id());
                    // 第七十批：绑了模型平台的通道，健康值问那个平台的 /models；没绑＝legacy 网关体检
                    health = prov == null ? gw
                        : (prov.enabled() ? providerHealth(prov) : "OFF");
                }
                case CLI_HEADLESS, ACP -> health =
                    new File(p.command()).exists() || Integrations.which(p.command()) != null
                    ? "UP" : "MISSING:" + p.command();
                default -> throw new IllegalStateException("不认识的通道 kind: " + p.kind());
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", p.id()); row.put("name", p.name()); row.put("kind", p.kind().name());
            row.put("costTier", p.costTier()); row.put("capabilities", p.capabilities());
            row.put("enabled", p.enabled()); row.put("priority", p.priority()); row.put("health", health);
            row.put("fileAccess", p.fileAccess()); row.put("writer", p.writer());
            row.put("agentLoop", p.agentLoop());
            row.put("readOnlyEnforced", !p.readArgs().isEmpty() || p.kind() == Kind.ACP);
            // 模型能不能按任务点名：界面据此决定「模型」下拉是可选还是灰掉
            row.put("modelSelectable", p.modelSelectable());
            row.put("modelArgs", p.modelArgs());
            row.put("configModels", p.models());
            // 支不支持「关联模型平台的模型」（platform / cli / none）与理由只有 AgentModels.support 一处判，
            // 界面照抄：这一列回答「哪些 Agent 能配自定义大模型」，不自己按 kind 再猜一套
            com.agenthub.cfg.AgentModels.Support sup = com.agenthub.cfg.AgentModels.support(p);
            row.put("customModel", sup.kind());
            row.put("customModelWhy", sup.why());
            row.put("boundModels", cfg.agentModels.of(p.id()).stream()
                .map(b -> b.model() + "@" + b.provider()).toList());
            row.put("parallelSafe", p.parallelSafe());
            // 能力评估（第九十七批）：没评过的给 null，界面显示「还没评估」而不是五条 0 分
            com.agenthub.cfg.AgentCaps.Cap cap = cfg.agentCaps.of(p.id());
            if (cap != null) {
                Map<String, Object> c = new LinkedHashMap<>();
                for (String d : com.agenthub.cfg.AgentCaps.DIMS.keySet()) {
                    if (cap.scores().containsKey(d)) c.put(d, cap.scores().get(d));
                }
                row.put("caps", c);
                row.put("capsBest", cap.best()); row.put("capsSummary", cap.summary());
                row.put("capsCaveats", cap.caveats()); row.put("capsEvidence", cap.evidence());
                row.put("capsScored", cap.scored());
            } else row.put("caps", null);
            // 带图能力（第四十四批）：原样带注册表里那份逐家实测的声明，界面不许自己按 kind 猜一套。
            // imageInput 为空＝这家还没验过传图，前端就该在贴图那一刻说清楚，而不是等下发报错。
            // imageMax 给的是"这一家实际能吃几张"（与全局上限取小），和后端闸门 imageGate 同一个算法。
            row.put("imageInput", p.imageInput() == null ? "" : p.imageInput());
            row.put("imageTakes", p.takesImages());
            row.put("imageMax", p.imageMax() > 0 ? Math.min(p.imageMax(), cfg.visionMaxImages) : cfg.visionMaxImages);
            // 带图时后端会不会要求点名视觉模型——判据是「这张图最终由哪台模型读」(imageLandsOnGatewayModel)，
            // 不是传输路的名字：codex-gateway 走 argv-file 递进去、真正读图的还是 8317 那台被点名的模型。
            // 界面原样用这个数，别再按 imageInput=='gateway' 自己算一套，否则界面说「吃图」、下发却被闸门拒。
            row.put("imageNeedsVisionModel", p.imageLandsOnGatewayModel());
            // 赛马资格与「为什么不能参赛」由 Router 一处判定，界面原样显示，不再自己另算一套
            row.put("fanoutBlock", Router.fanoutBlock(p));
            row.put("fanoutEligible", Router.fanoutBlock(p) == null);
            out.add(row);
        }
        return out;
    }

    /* ================= Agent ← 模型平台 的手动关联（Agent 列表「关联模型」） ================= */

    /**
     * 关联弹层一次要的全部数据：每家 Agent 支不支持注入（与理由）、已关联了哪些；以及可供挑选的模型来源——
     * 本机 8317 网关的实时清单 + 「模型平台」页各启用平台登记的静态名单。只读，不带任何 key。
     */
    @GetMapping("/api/agent-models")
    Map<String, Object> agentModelsView() {
        List<Map<String, Object>> ags = new ArrayList<>();
        for (AgentProfile p : cfg.agents.values()) {
            var sup = com.agenthub.cfg.AgentModels.support(p);
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("id", p.id()); a.put("name", p.name()); a.put("kind", p.kind().name());
            a.put("support", sup.kind()); a.put("why", sup.why());
            a.put("bound", cfg.agentModels.of(p.id()).stream().map(b -> Map.of("model", b.model(), "provider", b.provider())).toList());
            ags.add(a);
        }
        List<Map<String, Object>> plats = new ArrayList<>();
        ModelCatalog.Catalog gw = models.gatewayModels(false);
        plats.add(platformSource("default", "本机 8317 网关", true,
            gw.models() == null ? List.of() : gw.models(), gw.reason()));
        for (var pv : cfg.providers.values()) {
            List<ModelCatalog.Model> ms = new ArrayList<>();
            for (String id : pv.models()) ms.add(new ModelCatalog.Model(id, id, "paid", "「模型平台」页登记的模型", true, "", null));
            plats.add(platformSource(pv.id(), pv.name(), pv.enabled(), ms,
                "「模型平台」页登记的静态名单（" + pv.models().size() + " 个）" + (pv.enabled() ? "" : "；这个平台已停用")));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agents", ags);
        out.put("platforms", plats);
        out.put("file", cfg.root.resolve("config/agent-models.yaml").toString());
        return out;
    }

    private static Map<String, Object> platformSource(String id, String name, boolean enabled,
                                                     List<ModelCatalog.Model> ms, String note) {
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (ModelCatalog.Model m : ms) {
            // 同一个平台拉回来的名单偶尔有重复项，去重后再给界面勾
            if (m.id() == null || m.id().isBlank() || !seen.add(m.id())) continue;
            list.add(Map.of("id", m.id(), "label", m.label() == null ? m.id() : m.label()));
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id); p.put("name", name); p.put("enabled", enabled); p.put("note", note);
        p.put("models", list);
        return p;
    }

    /**
     * 整份替换某一家的关联名单（界面上勾完点保存）。校验、备份、原子落盘、热加载都在
     * {@link com.agenthub.cfg.AgentModels#replace} 里；保存后这家缓存里的名单不用动——
     * 注入是在每次读名单时现并的（ModelCatalog.inject）。
     */
    @PostMapping("/api/agent-models/{agentId}")
    Map<String, Object> agentModelsBind(@PathVariable String agentId, @RequestBody Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            List<com.agenthub.cfg.AgentModels.Bound> next = new ArrayList<>();
            if (body.get("models") instanceof List<?> ls) for (Object o : ls) {
                if (!(o instanceof Map<?, ?> m)) continue;
                next.add(new com.agenthub.cfg.AgentModels.Bound(
                    strOrNull(m.get("model")) == null ? "" : String.valueOf(m.get("model")),
                    m.get("provider") == null ? "default" : String.valueOf(m.get("provider"))));
            }
            List<com.agenthub.cfg.AgentModels.Bound> saved = cfg.agentModels.replace(agentId, next, cfg);
            out.put("ok", true);
            out.put("count", saved.size());
            out.put("bound", saved.stream().map(b -> Map.of("model", b.model(), "provider", b.provider())).toList());
            out.put("note", saved.isEmpty() ? "已取消这一家的全部关联" : "已关联 " + saved.size() + " 个模型");
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", TaskService.rootMsg(ex));
        }
        return out;
    }

    /* ================= 集成中心（06 的 Z2）：市面 ACP Agent 目录 + 本机探测 + 接入草稿 ================= */

    /**
     * 目录 + 每条的本机探测结果 + 能不能一键接入 + 有没有新版可装。
     * 名单是打进 jar 的静态数据（catalog/integrations.yaml），本机探测只起子进程读版本号。
     * refresh=true 强制重探（默认 60 秒缓存，因为读一次版本号要起一个子进程）。
     *
     * <p>「有没有新版」这一项是这一页唯一会往外发请求的事，但它<b>不在本次响应之路上</b>：
     * {@code view()} 只把过期的包排进后台队列，当场回的状态是「检测中」。
     * 这样镜像源不通时这一页照样秒开，也不会因为刷新页面就去撞公网。
     */
    @GetMapping("/api/integrations")
    Map<String, Object> integrations(@RequestParam(defaultValue = "false") boolean refresh) {
        return integrations.view(cfg, refresh, updates);
    }

    /**
     * 立刻重新问一遍更新源（界面上的「查更新」）。
     * 异步发起、当场返回当前已知结论：公网慢或不通都不该把这一页卡住。
     * 只发 {@code GET <更新源>/<包名>/latest} 这一种请求，读回来的只有 version 一个字段。
     */
    @PostMapping("/api/integrations/update-check")
    Map<String, Object> updateCheck() {
        updates.forceRefresh();
        Map<String, Object> out = new LinkedHashMap<>(updates.status());
        out.put("started", true);
        out.put("note", "已经在后台逐个问更新源了（每个登记过的包一个 GET，只问版本号，不下载不安装）。"
            + "有新版时卡片里会出现「执行更新」按钮，点一下才按登记过的更新命令跑一次，输出直接显示在卡片里。");
        return out;
    }

    /**
     * 集成卡片里的「执行更新」：用户点了按钮才跑，按目录里登记过的 update.cmd 执行一次并同步返回输出。
     * 请求只认 id（命令不接受前端传入）；同一家同时只允许一条；执行完立刻后台重问更新源，
     * 界面刷新时会重新探测本机版本。超时按 {@link Integrations#updateTimeoutSec()}（默认 30 分钟，
     * 几家同时点会排队、排队也算在内），输出截尾最多 2 万字。
     */
    @PostMapping("/api/integrations/update-run")
    Map<String, Object> integrationUpdateRun(@RequestBody Map<String, Object> body) {
        Integrations.Entry e = null;
        try {
            e = entryOr404(strOrNull(body.get("id")));
            if (e.update().cmd().isBlank() || e.update().pkg().isBlank()) {
                throw new IllegalStateException("这一条没登记完整的更新命令（update.pkg 与 update.cmd 都要有），平台不猜着跑。");
            }
            Integrations.Probe p = integrations.probe(e);
            Map<String, Object> r = integrations.runUpdate(e, p, Integrations.updateTimeoutSec());
            updates.forceRefresh();
            return r;
        } catch (Exception ex) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            if (e != null) out.put("id", e.id());
            out.put("error", TaskService.rootMsg(ex));
            return out;
        }
    }

    /** 只生成草稿、不碰磁盘：界面上先让人看清要往 config/agents.yaml 写哪几行。 */
    @PostMapping("/api/integrations/draft")
    Map<String, Object> integrationDraft(@RequestBody Map<String, Object> body) {
        try {
            Integrations.Entry e = entryOr404(strOrNull(body.get("id")));
            return Map.of("id", e.id(), "yaml",
                integrations.draft(e, integrations.probe(e), strOrNull(body.get("command")), strListOrEmpty(body.get("args"))));
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /**
     * 把草稿追加进 config/agents.yaml 并热加载注册表（不用重启服务）。
     * 三道闸：有任务在跑就拒绝（写配置与跑任务同时发生，前后两批任务用的注册表会不一样）；
     * 踩红线的条目拒绝；解析失败由 Integrations.apply 退回原文。原文件先备份进 runtime/data/integrations/。
     */
    @PostMapping("/api/integrations/apply")
    Map<String, Object> integrationApply(@RequestBody Map<String, Object> body) {
        try {
            Integrations.Entry e = entryOr404(strOrNull(body.get("id")));
            List<String> busy = db.taskIdsByState(EnumSet.of(TaskState.queued, TaskState.running,
                TaskState.awaiting_approval, TaskState.routed, TaskState.draft));
            if (!busy.isEmpty()) {
                throw new IllegalStateException("现在有 " + busy.size() + " 条任务没结束（"
                    + String.join("、", busy.subList(0, Math.min(3, busy.size()))) + "…），"
                    + "改注册表会让同一批任务用到两套通道名单。等它们跑完再接。");
            }
            Map<String, Object> r = integrations.apply(cfg, e, strOrNull(body.get("command")), strListOrEmpty(body.get("args")));
            log.info("集成中心接入 {} → 注册表现有 {} 家（备份 {}）", e.id(), r.get("agentCount"), r.get("backup"));
            return r;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    private Integrations.Entry entryOr404(String id) {
        if (id == null) throw new IllegalStateException("请求里没带集成目录的 id");
        for (Integrations.Entry e : integrations.entries()) if (e.id().equals(id)) return e;
        throw new IllegalStateException("集成目录里没有这一条：" + id + "（名单核对日期 "
            + integrations.catalogVersion() + "，可能它本来就不在 ACP 名单里）");
    }

    /* ================= 模型平台（第七十批）：llmGateway 之外的 OpenAI 兼容平台注册表 ================= */

    /** 平台 key 的读取口（纯文本 key-file 缓存在这个实例里，与适配器那边的实例互不影响）。 */
    private final com.agenthub.authz.Secrets secrets = new com.agenthub.authz.Secrets();
    /** 每个平台的健康缓存：值 + 时刻。与 gatewayHealth 同一套口径（过期用旧值 + 后台虚拟线程重问）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> pvHealth = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> pvHealthAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 平台名册：默认平台（gateway.*）永远第一条，其后是 config/providers.yaml 里的额外平台。
     * 每条带：绑定它的通道 id 清单（来自 agents.yaml 的 provider: 绑定）、key 的脱敏形（永不回原文）、
     * 健康值（绑定通道的列表页也要用，所以放响应里现算——过期用旧值，不占请求线程）。
     */
    @GetMapping("/api/providers")
    Map<String, Object> providers() {
        List<Map<String, Object>> list = new ArrayList<>();
        // 默认平台：不是注册表条目，是 agenthub.yaml 的 gateway.* 四条配置的化身（第七十一批起默认平台可切换，
        // "default" 行只是默认平台之一——根级 defaultProviderId 说了现在谁是默认）
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", "default");
        d.put("name", "本机 llmGateway");
        d.put("baseUrl", cfg.gatewayBaseUrl);
        d.put("keyMask", com.agenthub.authz.Secrets.mask(secrets.gatewayKey(cfg.gatewayKeyFile)));
        d.put("hasKey", !secrets.gatewayKey(cfg.gatewayKeyFile).isEmpty());
        d.put("keyFile", cfg.gatewayKeyFile);
        d.put("models", List.of());
        d.put("model", cfg.gatewayModel);
        d.put("enabled", true);
        d.put("default", "default".equals(cfg.defaultProviderId));
        d.put("builtin", true);
        d.put("note", "内置平台，由 config/agenthub.yaml 的 gateway.* 定义（base-url / key-file / model），"
            + "名单实时读自它的 /api/overview。它只是可选平台之一：部署到别处时 8317 不一定在，"
            + "把常用平台登记在下面并在「模型平台」页设为默认即可不依赖它。");
        d.put("channels", channelsOf("default"));
        d.put("health", gatewayHealth());
        list.add(d);
        for (var p : cfg.providers.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id()); m.put("name", p.name()); m.put("baseUrl", p.baseUrl());
            String key = p.resolvedKey(secrets);
            m.put("keyMask", com.agenthub.authz.Secrets.mask(key));
            m.put("hasKey", !key.isEmpty());
            m.put("keyFile", p.keyFile());
            m.put("inlineKey", p.key() != null && !p.key().isBlank());
            m.put("models", p.models());
            m.put("model", p.model());
            m.put("enabled", p.enabled());
            m.put("default", p.id().equals(cfg.defaultProviderId));
            m.put("note", p.note());
            m.put("channels", channelsOf(p.id()));
            m.put("health", p.enabled() ? providerHealth(p) : "OFF");
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providers", list);
        out.put("defaultProviderId", cfg.defaultProviderId);
        out.put("file", cfg.root.resolve("config/providers.yaml").toString());
        return out;
    }

    /**
     * 切换默认平台（第七十一批）。id 只能是 "default"（内置本机网关）或注册表里已启用的平台；
     * 不点名模型时的平台级默认、未绑通道的网关类通道都认它。写盘带根键 default:，当场热加载。
     */
    @PostMapping("/api/providers/default")
    Map<String, Object> setDefaultProvider(@RequestBody Map<String, Object> body) {
        try {
            String id = String.valueOf(body.getOrDefault("id", "")).strip();
            if (!"default".equals(id)) {
                var p = cfg.providers.get(id);
                if (p == null) throw new IllegalStateException("默认平台只能是 default（本机 llmGateway）或已登记的平台，"
                    + "现在给的「" + id + "」两边都不是（现有："
                    + (cfg.providers.isEmpty() ? "一份都没配" : String.join("、", cfg.providers.keySet())) + "）");
                if (!p.enabled()) throw new IllegalStateException("平台「" + p.name() + "」是停用状态，"
                    + "停用的平台当不了默认——先启用它");
            }
            Path f = cfg.root.resolve("config/providers.yaml");
            backup(f);
            com.agenthub.cfg.Providers.save(f, cfg.providers, id);
            cfg.reloadProviders();
            log.info("默认模型平台已切到 {}（providers.yaml 根键 default）", cfg.defaultProviderId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("defaultProviderId", cfg.defaultProviderId);
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** 绑到某个平台上的通道 id（agents.yaml 的 provider: 绑定；default 展示没绑的 OPENAI_COMPAT 通道）。 */
    private List<String> channelsOf(String providerId) {
        List<String> out = new ArrayList<>();
        if ("default".equals(providerId)) {
            for (var p : cfg.agents.values())
                if (p.kind() == com.agenthub.core.Models.Kind.OPENAI_COMPAT
                    && cfg.providerFor(p.id()) == null) out.add(p.id());
        } else {
            for (var e : cfg.agentProvider.entrySet()) if (e.getValue().equals(providerId)) out.add(e.getKey());
        }
        return out;
    }

    /** 平台健康：3 秒一次 GET /models 的可行性（只看 HTTP 状态，不解析清单）。60 秒缓存 + 后台重问。 */
    private String providerHealth(com.agenthub.cfg.Providers.Provider p) {
        Long at = pvHealthAt.get(p.id());
        if (at != null) {
            if (System.currentTimeMillis() - at >= 60_000) {
                Thread.ofVirtual().name("pv-health-" + p.id()).start(() -> probeHealth(p));
            }
            return pvHealth.getOrDefault(p.id(), "DOWN");
        }
        return probeHealth(p);
    }

    private String probeHealth(com.agenthub.cfg.Providers.Provider p) {
        String res;
        try {
            var req = java.net.http.HttpRequest.newBuilder(URI.create(p.baseUrl() + "/models"))
                .timeout(Duration.ofSeconds(3)).GET()
                .header("Authorization", "Bearer " + p.resolvedKey(secrets)).build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            res = resp.statusCode() == 200 ? "UP" : "HTTP " + resp.statusCode();
        } catch (Exception e) {
            res = "DOWN";
        }
        pvHealth.put(p.id(), res);
        pvHealthAt.put(p.id(), System.currentTimeMillis());
        return res;
    }

    /** 新增 / 更新一个平台。写 config/providers.yaml（先备份进 runtime/data/integrations/），当场热加载。 */
    @PostMapping("/api/providers")
    Map<String, Object> saveProvider(@RequestBody Map<String, Object> body) {
        try {
            String id = strOrNull(body.get("id"));
            String name = strOrNull(body.get("name"));
            String baseUrl = strOrNull(body.get("baseUrl"));
            String key = strOrNull(body.get("key"));
            String keyFile = strOrNull(body.get("keyFile"));
            String model = strOrNull(body.get("model"));
            String note = strOrNull(body.get("note"));
            boolean enabled = !Boolean.FALSE.equals(body.get("enabled"));
            List<String> models = strListOrEmpty(body.get("models"));
            boolean creating = id == null || id.isBlank();
            Map<String, com.agenthub.cfg.Providers.Provider> next = new LinkedHashMap<>(cfg.providers);
            if (creating) {
                id = String.valueOf(body.getOrDefault("newId", "")).strip().toLowerCase(java.util.Locale.ROOT);
                if (id.isEmpty()) throw new IllegalStateException("新平台要有个 id（小写字母/数字/短横线）");
            }
            if (!id.matches("[a-z0-9][a-z0-9-]*") || "default".equals(id)) {
                throw new IllegalStateException("id 只能是小写字母/数字/短横线（以字母或数字开头），且不能叫 default"
                    + "（default 永远是本机 llmGateway）");
            }
            if (baseUrl == null || baseUrl.isBlank()) throw new IllegalStateException("base-url 要写完整地址，一般以 /v1 结尾");
            baseUrl = baseUrl.strip();
            if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            if ((key == null || key.isBlank()) && (keyFile == null || keyFile.isBlank())
                && (creating || !cfg.providers.containsKey(id))) {
                // 更新时 key 留空＋文件里原有内联 key：下面回填旧值；这里拦的是「新平台一个凭证都没有」
                if (!cfg.providers.containsKey(id) || cfg.providers.get(id).key() == null || cfg.providers.get(id).key().isBlank()) {
                    throw new IllegalStateException("key 和 key-file 至少配一个，否则调用一定 401");
                }
            }
            if (key == null || key.isBlank()) {
                var old = cfg.providers.get(id);
                key = old == null ? "" : old.key();     // 编辑时留空＝保留旧内联 key，不是清空
            }
            // models 支持字符串（换行/逗号分隔）与数组两种形状
            if (models.isEmpty() && body.get("models") instanceof String s && !s.isBlank()) {
                for (String one : s.split("[,;，\\n]+")) {
                    String t = one.strip();
                    if (!t.isEmpty()) models.add(t);
                }
            }
            var np = new com.agenthub.cfg.Providers.Provider(id,
                name == null || name.isBlank() ? id : name.strip(),
                baseUrl, key == null ? "" : key.strip(), keyFile == null ? "" : keyFile.strip(),
                List.copyOf(models), model == null ? "" : model.strip(), enabled, note == null ? "" : note.strip());
            if (id.equals(cfg.defaultProviderId) && !enabled) throw new IllegalStateException(
                "「" + np.name() + "」是当前默认平台（不点名模型时都打向它），停用它等于每条默认请求都发不出去。"
                    + "先把默认平台换成别家（「设为默认」），再回来停用");
            next.put(id, np);
            Path f = cfg.root.resolve("config/providers.yaml");
            backup(f);
            com.agenthub.cfg.Providers.save(f, next, cfg.defaultProviderId);
            int n = cfg.reloadProviders();
            log.info("模型平台 {}（{}）已保存 → 现有 {} 家额外平台", id, baseUrl, n);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("id", id); out.put("count", n);
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    @DeleteMapping("/api/providers/{id}")
    Map<String, Object> deleteProvider(@PathVariable String id) {
        try {
            if ("default".equals(id)) throw new IllegalStateException("default 是本机 llmGateway（gateway.*），不在注册表里，删不了");
            if (!cfg.providers.containsKey(id)) throw new IllegalStateException("模型平台注册表里没有这一条：" + id);
            if (id.equals(cfg.defaultProviderId)) throw new IllegalStateException(
                "「" + cfg.providers.get(id).name() + "」(" + id + ") 现在是默认平台（不点名模型时都打向它），删了它默认平台就悬空了。"
                    + "先把默认平台换成别家（「设为默认」），再回来删");
            for (var e : cfg.agentProvider.entrySet()) {
                if (e.getValue().equals(id)) {
                    throw new IllegalStateException("通道 " + e.getKey() + " 还绑着平台 " + id
                        + "。先到 config/agents.yaml 把 provider: " + id + " 解绑（或改绑别的平台），再回来删。");
                }
            }
            Map<String, com.agenthub.cfg.Providers.Provider> next = new LinkedHashMap<>(cfg.providers);
            next.remove(id);
            Path f = cfg.root.resolve("config/providers.yaml");
            backup(f);
            com.agenthub.cfg.Providers.save(f, next, cfg.defaultProviderId);
            int n = cfg.reloadProviders();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("count", n);
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** 从平台拉一份模型清单（GET {base}/models）。只读不改盘；回填由前端拿着结果显式调 save。 */
    @PostMapping("/api/providers/{id}/probe")
    Map<String, Object> probeProvider(@PathVariable String id,
                                      @RequestParam(defaultValue = "false") boolean save) {
        try {
            String baseUrl; String key;
            if ("default".equals(id)) {
                baseUrl = cfg.gatewayBaseUrl; key = secrets.gatewayKey(cfg.gatewayKeyFile);
            } else {
                var p = cfg.providers.get(id);
                if (p == null) throw new IllegalStateException("模型平台注册表里没有这一条：" + id);
                baseUrl = p.baseUrl(); key = p.resolvedKey(secrets);
            }
            List<String> list = com.agenthub.cfg.Providers.probe(baseUrl, key, 15);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("models", list); out.put("count", list.size());
            if (save) {
                if ("default".equals(id)) throw new IllegalStateException("默认平台的名单实时读自网关 overview，不用回填");
                var old = cfg.providers.get(id);
                Map<String, com.agenthub.cfg.Providers.Provider> next = new LinkedHashMap<>(cfg.providers);
                next.put(id, new com.agenthub.cfg.Providers.Provider(id, old.name(), old.baseUrl(),
                    old.key(), old.keyFile(), List.copyOf(list), old.model(), old.enabled(), old.note()));
                Path f = cfg.root.resolve("config/providers.yaml");
                backup(f);
                com.agenthub.cfg.Providers.save(f, next, cfg.defaultProviderId);
                cfg.reloadProviders();
                out.put("saved", true);
            }
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** 给平台生成一条 OPENAI_COMPAT 对话通道（追加进 config/agents.yaml 并热加载），从会话页下拉就能选。 */
    @PostMapping("/api/providers/{id}/create-channel")
    Map<String, Object> createChannel(@PathVariable String id) {
        try {
            var p = cfg.providers.get(id);
            if (p == null) throw new IllegalStateException("模型平台注册表里没有这一条：" + id);
            String chId = p.id() + "-chat";
            if (cfg.agents.containsKey(chId)) throw new IllegalStateException("注册表里已经有 id=" + chId
                + " 的通道（之前生成过），一条平台不必接两遍；想改名去 config/agents.yaml 手改");
            List<String> busy = db.taskIdsByState(EnumSet.of(TaskState.queued, TaskState.running,
                TaskState.awaiting_approval, TaskState.routed, TaskState.draft));
            if (!busy.isEmpty()) throw new IllegalStateException("现在有 " + busy.size() + " 条任务没结束，"
                + "改注册表会让同一批任务用到两套通道名单。等它们跑完再接。");
            StringBuilder sb = new StringBuilder();
            sb.append("  # ↓ 「模型平台」").append(java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
              .append(" 写入：").append(p.name()).append(" · OpenAI 兼容对话通道（纯问答，不碰盘）\n");
            sb.append("  - id: ").append(chId).append('\n');
            sb.append("    name: ").append(yamlScalar(p.name() + " 对话")).append('\n');
            sb.append("    kind: OPENAI_COMPAT\n");
            sb.append("    provider: ").append(p.id()).append('\n');
            sb.append("    capabilities: [research, review]\n");
            sb.append("    streaming: true\n");
            sb.append("    costTier: paid      # 按这个平台自己的计费走，平台不代付也不代估\n");
            sb.append("    latencyClass: medium\n");
            sb.append("    fileAccess: false\n");
            sb.append("    parallelSafe: true\n");
            sb.append("    priority: 30\n");
            sb.append("    enabled: true\n");
            Path agents = cfg.root.resolve("config/agents.yaml");
            String text = Files.readString(agents, StandardCharsets.UTF_8);
            backup(agents);
            String merged = (text.endsWith("\n") ? text : text + "\n") + "\n" + sb;
            Files.writeString(agents, merged, StandardCharsets.UTF_8);
            int n;
            try {
                n = cfg.reloadAgents();
            } catch (Exception ex) {
                Files.writeString(agents, text, StandardCharsets.UTF_8);
                throw new IllegalStateException("新写入的通道没能解析，已退回原文：" + ex.getMessage(), ex);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true); out.put("channelId", chId); out.put("agentCount", n);
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** 写注册表文件前的整份备份（与集成中心同一目录：runtime/data/integrations/，围栏覆盖得到）。
     *  源文件不存在（providers.yaml 第一次保存）就没什么可备，直接跳过。 */
    private void backup(Path file) throws java.io.IOException {
        if (!Files.isRegularFile(file)) return;
        Path dir = cfg.dataDir.resolve("integrations");
        Files.createDirectories(dir);
        Files.copy(file, dir.resolve(file.getFileName() + "-"
            + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            + ".bak"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** agents.yaml 条目里的 yaml 标量：带特殊字符就加引号（与 Integrations.yamlScalar 同一套保守写法）。 */
    private static String yamlScalar(String s) {
        if (s == null) return "";
        if (s.matches("[A-Za-z0-9_\\-\\u4e00-\\u9fa5（）·（）/ ]+")) return s;
        return "'" + s.replace("'", "''") + "'";
    }


    /**
     * 移除通道前的预演：把「会从 config/agents.yaml 砍掉哪几行」原样摊出来。
     * 与真删共用 Integrations 的同一套行切法与同一份拒绝条件——预演说能删、点下去却被拒是最差体验。
     */
    @GetMapping("/api/agents/{id}/remove-preview")
    Map<String, Object> agentRemovePreview(@PathVariable String id) {
        try {
            return integrations.removePreview(cfg, id);
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /**
     * 从注册表里摘掉一家通道（界面上的「移除」）。删的是条目，不是本机那个 CLI。
     * 两道闸：有任务**点名要用这一家**就拒绝（跑到一半发现点名的那家没了）；confirm=false 只回预演不动盘。
     * 闸门只认「跟这一家有关的任务」——无关任务在跑不该挡住删除，否则界面上永远删不动。
     */
    @DeleteMapping("/api/agents/{id}")
    Map<String, Object> removeAgent(@PathVariable String id,
                                    @RequestParam(defaultValue = "false") boolean confirm) {
        try {
            List<String> busy = db.busyTaskIdsUsingAgent(EnumSet.of(TaskState.queued, TaskState.running,
                TaskState.awaiting_approval, TaskState.routed, TaskState.draft), id);
            if (!busy.isEmpty()) {
                return errorJson("有 " + busy.size() + " 条没结束的任务点名要用「" + id + "」（"
                    + String.join("、", busy.subList(0, Math.min(3, busy.size())))
                    + "）。它们跑到一半会发现这一家没了，所以先等这几条结束；别的通道在跑不挡这件事。");
            }
            if (!confirm) {
                Map<String, Object> m = new LinkedHashMap<>(integrations.removePreview(cfg, id));
                m.put("ok", false);
                m.put("needConfirm", true);
                m.put("error", "这一步会改 config/agents.yaml（写之前整份备份）：确认后重来一次");
                return m;
            }
            Map<String, Object> r = integrations.remove(cfg, id);
            log.info("注册表移除 {} → 现有 {} 家（备份 {}）", id, r.get("agentCount"), r.get("backup"));
            return r;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /**
     * 停用/启用一家通道（界面上「移除」旁边那一枚）。改的只有 config/agents.yaml 里这一条的 enabled 那一行，
     * 条目、其余字段、本机 CLI、历史任务一概不碰——用户要的是"暂时不用"，不是"删掉"。
     * confirm=false 只回预演（改哪一行、从什么改成什么）不动盘，与「移除」同一套规矩：
     * 那句话由后端 {@code Integrations.enabledPreview} 一处算，界面不许自己拼一份"我猜会改成什么"。
     */
    @GetMapping("/api/agents/{id}/enabled-preview")
    Map<String, Object> enabledPreview(@PathVariable String id,
                                       @RequestParam(defaultValue = "true") boolean on) {
        try {
            return integrations.enabledPreview(cfg, id, on);
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** @param on true＝启用，false＝停用。confirm=false 只回预演（含 needConfirm），不写盘。 */
    @PostMapping("/api/agents/{id}/enabled")
    Map<String, Object> setEnabled(@PathVariable String id,
                                   @RequestParam boolean on,
                                   @RequestParam(defaultValue = "false") boolean confirm) {
        try {
            if (!confirm) {
                Map<String, Object> m = new LinkedHashMap<>(integrations.enabledPreview(cfg, id, on));
                m.put("ok", false);
                m.put("needConfirm", true);
                m.put("error", "这一步会改 config/agents.yaml 的" + m.get("lineNo") + " 行（写之前整份备份）：确认后重来一次");
                return m;
            }
            Map<String, Object> r = integrations.setEnabled(cfg, id, on);
            log.info("通道{} {} → 注册表 {} 家（备份 {}）", on ? "启用" : "停用", id, r.get("agentCount"), r.get("backup"));
            return r;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /** 待办问卷默认只看 pending；state=all 时回最近 80 条（含已答的，用来对账「当时问了什么、答了什么」）。
     *  八个字段是按 Db.approvalsWhere 那套定长数组的槽位顺序改的名，只改名不改序。
     *  注意 decision 与 resolvedAt 的「没有」长得不一样：没处置时前者是 null、后者是字符串 "0"
     *  （long 读不出来就是 0）——界面不许把 "0" 当成 1970 年时间显示。 */
    @GetMapping("/api/approvals")
    List<Map<String, Object>> approvalsList(@RequestParam(defaultValue = "pending") String state) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String[]> rows = state.equals("all") ? db.recentApprovals(80) : db.pendingApprovals();
        for (String[] a : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a[0]); m.put("taskId", a[1]); m.put("title", a[2]); m.put("options", a[3]);
            m.put("state", a[4]); m.put("createdAt", a[5]); m.put("decision", a[6]);
            m.put("resolvedAt", a[7]);
            out.add(m);
        }
        return out;
    }

    /** 用户作答问卷。ok=false＝这道题早就不在等待中了（已被答过、超时、或任务已收尾），不是接口出错。
     *  「始终允许」这一档由 ApprovalService 降级成 allow_once 再回给 Agent，授权只记平台这一份；
     *  「我自己写」那一档的原文走 text 字段，怎么回同样归 ApprovalService 定；
     *  这里只负责把 body 原样递进去，不重复那套逻辑，也不许在这儿改写 optionId。 */
    @PostMapping("/api/approvals/{id}")
    Map<String, Object> decide(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Object text = body.get("text");
        return Map.of("ok", approvals.decide(id, String.valueOf(body.get("optionId")),
            text == null ? null : String.valueOf(text)));
    }

    // ---- 「始终允许」授权缓存 ----
    /** 已记住的授权：谁、在哪个目录、哪个工具、命中了几次。用户看得见才敢让它自动放行。 */
    @GetMapping("/api/grants")
    List<Map<String, Object>> grants() { return approvals.grants(); }

    /** 撤掉一条「始终允许」。ok=false＝这条早就不在了（别的窗口撤过），不是失败。
     *  撤销之后这类操作回到「逐条问用户」——授权是加法，撤回也必须是加法能撤得干净。 */
    @DeleteMapping("/api/grants/{id}")
    Map<String, Object> revokeGrant(@PathVariable long id) {
        boolean ok = approvals.revokeGrant(id);
        log.info("撤销授权 grant#{} → {}", id, ok ? "已删除，这条以后重新问用户" : "没找到这条");
        return Map.of("ok", ok);
    }

    /** 清空全部「始终允许」＝把自动放行整个收回、改成逐条人工审批。
     *  cleared 是实际删掉的条数，0 是正常结果（本来就没记过），不许界面把 0 报成失败。 */
    @DeleteMapping("/api/grants")
    Map<String, Object> clearGrants() {
        int n = approvals.clearGrants();
        log.info("清空「始终允许」授权缓存：删掉 {} 条，之后所有敏感操作回到逐条人工审批", n);
        return Map.of("ok", true, "cleared", n);
    }

    // ---- 桌面通知（W4）----
    @GetMapping("/api/notify/status")
    Map<String, Object> notifyStatus() { return notifyJson(); }

    /**
     * 真发一条：按钮点下去就是要看见桌面弹窗，不是返回一个"应该成功"。
     * body 带 {@code forceFail:true} 时走同一条链路但回执注定失败——验收「通知失败不影响任务」用的探针，
     * 桌面上不会出现弹窗。
     */
    @PostMapping("/api/notify/test")
    Map<String, Object> notifyTest(@RequestBody(required = false) Map<String, Object> body) {
        boolean forceFail = body != null && Boolean.TRUE.equals(body.get("forceFail"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("detail", notifier.test(forceFail));
        // 投递是异步的，等一秒把最终结果带回去，界面就能直接说"通了/没通"。
        try { Thread.sleep(1200); } catch (InterruptedException ignore) { }
        m.put("status", notifyJson());
        return m;
    }

    /** 通知的可查状态：通道、开关、发成功/失败计数、最后一次结果。界面与 /api/overview 共用这一处口径。 */
    private Map<String, Object> notifyJson() {
        var s = notifier.status();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", s.mode());
        m.put("modeText", switch (s.mode()) {
            case "disabled" -> "已关闭（notify.enabled=false）";
            case "unsupported-not-windows" -> "本机不是 Windows，不发桌面通知（任务照常）";
            case "awt-tray" -> "JDK 自带系统托盘气泡（java.awt.SystemTray，不起外部进程、无新依赖）";
            case "no-channel" -> "没有可用通道：PowerShell 被本机策略拒绝，系统托盘也不可用（任务照常）";
            default -> "Windows 桌面通知（系统自带 PowerShell，无新依赖）";
        });
        // 界面只认这一个字段说"到底拿什么发的"，不再自己拼
        m.put("exec", switch (s.mode()) {
            case "awt-tray" -> "JVM 内直接弹托盘气泡（不调用外部进程）";
            case "powershell-toast" -> "外部进程：" + s.shell();
            default -> "不调用外部进程";
        });
        m.put("delivers", com.agenthub.notify.Notifier.delivers(s.mode()));
        m.put("note", s.note());
        m.put("enabled", s.enabled());
        m.put("onFinish", s.onFinish());
        m.put("onApproval", s.onApproval());
        m.put("leadSec", s.leadSec());
        m.put("timeoutSec", s.timeoutSec());
        m.put("remindAfterSec", Math.max(1, s.timeoutSec() - s.leadSec()));
        m.put("ok", s.ok());
        m.put("failed", s.failed());
        m.put("lastResult", s.lastResult());
        m.put("lastAt", s.lastAtMs());
        m.put("lastError", s.lastError());
        m.put("shell", s.shell());
        return m;
    }

    // ---- 项目说明注入（W5）----
    /**
     * 「这次到底会注入什么」的可查入口：给 workdir 就现场探一遍，
     * 返回状态（关着 / 没选目录 / 目录不存在 / 目录里没这些文件 / 会注入）、
     * 每个来源文件的原文字符数与这次会带的字符数、有没有截断。
     * 界面顶栏那条恒显文案就是读它，不自己算第二套口径。
     */
    @GetMapping("/api/project-brief")
    Map<String, Object> projectBrief(@RequestParam(required = false) String workdir,
                                     @RequestParam(required = false) Boolean enabled) {
        return briefJson(workdir, enabled);
    }

    /** 注入的可查状态：配置口径 + 针对某个目录的现场探测。界面与 /api/overview 共用这一处。 */
    private Map<String, Object> briefJson(String workdir, Boolean enabledOverride) {
        var r = com.agenthub.workspace.ProjectBrief.build(
            workdir == null || workdir.isBlank() ? null : workdir,
            enabledOverride == null ? cfg.projectBriefEnabled : enabledOverride,
            cfg.projectBriefFiles, cfg.projectBriefMaxChars);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", cfg.projectBriefEnabled);
        m.put("files", cfg.projectBriefFiles);
        m.put("maxChars", cfg.projectBriefMaxChars);
        // 这次探测用的是哪一档：点名传了就以点名为准，界面据此说明「下面是按注入算出来的预览」
        m.put("probeEnabled", enabledOverride == null ? cfg.projectBriefEnabled : enabledOverride);
        m.put("workdir", workdir == null ? "" : workdir);
        m.put("state", r.state());
        m.put("stateText", r.stateText());
        m.put("reason", r.reason());
        m.put("injectedChars", r.injectedChars());
        m.put("hits", r.hits().stream().map(h -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("name", h.name()); e.put("path", h.path()); e.put("chars", h.chars());
            e.put("injected", h.injected()); e.put("truncated", h.truncated()); e.put("note", h.note());
            return e;
        }).toList());
        return m;
    }

    // ---- 工作目录浏览（下发前先选目录） ----
    /** files=true 才连文件一起列（工作区文件树用）；默认只列目录，保持目录选择器原样。 */
    @GetMapping("/api/fs/list")
    Map<String, Object> fsList(@RequestParam(required = false) String path,
                               @RequestParam(defaultValue = "false") boolean files,
                               @RequestParam(defaultValue = "false") boolean fresh) {
        freshDrop(fresh);
        // 包文件与包内伪路径（第八十二批）：jar/war/ear 的展开走 JarLens——包内虚拟树与磁盘目录树
        // 同一套载荷形状，前端展开机制零分叉；围栏在 JarLens 里照旧过一遍。
        if (isPkgPath(path)) {
            Map<String, Object> r = com.agenthub.workspace.JarLens.listEntries(path, readFences());
            if (r.containsKey("error")) log.warn("fs/list(jar) {} → {}", path, r.get("error"));
            else log.info("fs/list(jar) {} → {} 目录 / {} 文件", path, r.get("dirCount"), r.get("fileCount"));
            return r;
        }
        // Maven 工程的 pom.xml（第八十三批）：点开 = 问 mvn 要 classpath，把依赖 jar 列成一层虚拟目录——
        // 像 IDEA 的 External Libraries：依赖行是本地仓库里的 jar，往下点开复用包展开（JarLens.listEntries）
        // 与 class 反编译那整条链，零新读路径；清单在 Maven.deps 里按 pom 修改时间缓存。
        if (isPomXmlPath(path)) {
            Map<String, Object> r = mavenDepsLayer(path);
            if (r.containsKey("error")) log.warn("fs/list(mvn-deps) {} → {}", path, r.get("error"));
            else log.info("fs/list(mvn-deps) {} → {} 个依赖 jar · {} 毫秒", path, r.get("fileCount"), r.get("ms"));
            return r;
        }
        Map<String, Object> r = fs.list(path, files);
        if (r.containsKey("error")) log.warn("fs/list {} → {}", path, r.get("error"));
        return r;
    }

    /** path 是不是磁盘上一个叫 pom.xml 的文件：坏路径不抛，当普通路径交给磁盘列表。 */
    private static boolean isPomXmlPath(String p) {
        if (p == null || p.isBlank() || p.contains("!/")) return false;
        try {
            java.nio.file.Path f = java.nio.file.Paths.get(p.trim());
            return f.getFileName() != null && "pom.xml".equalsIgnoreCase(f.getFileName().toString())
                && java.nio.file.Files.isRegularFile(f);
        } catch (Exception e) { return false; }
    }

    /**
     * pom.xml 的「Maven 依赖」那一层：载荷与 {@code FsBrowser.list} 同形（前端同一套展开机制），
     * entries 是依赖 jar 的文件行（path＝本地仓库绝对路径，前端按 jar 文件名给行挂展开箭头）。
     * 失败（没有 mvn / 解析不出 / 超时）回 error：树里展开那一层会把原因原样显示出来，不猜、不静默。
     */
    private Map<String, Object> mavenDepsLayer(String path) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        long t0 = System.currentTimeMillis();
        Maven.Deps d = Maven.deps(path, Maven.DEPS_TIMEOUT_SEC, cfg.dataDir);
        if (!d.ok()) {
            out.put("error", "Maven 依赖解析失败：" + d.note());
            out.put("ms", d.ms());
            return out;
        }
        List<Map<String, Object>> entries = new java.util.ArrayList<>();
        boolean truncated = false;
        for (String jar : d.jars()) {
            if (entries.size() >= com.agenthub.workspace.FsBrowser.MAX_ENTRIES) { truncated = true; break; }
            java.nio.file.Path jp = java.nio.file.Path.of(jar);
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("name", jp.getFileName().toString());
            m.put("path", jar);
            m.put("directory", false);
            m.put("readable", true);
            m.put("size", safeSize(jp));
            m.put("status", "");
            entries.add(m);
        }
        out.put("path", path);
        out.put("parent", "");
        out.put("entries", entries);
        out.put("fileCount", entries.size());
        out.put("dirCount", 0);
        out.put("withFiles", true);
        out.put("truncated", truncated);
        out.put("note", "Maven 依赖 · " + entries.size() + " 个 jar（问 mvn 要的 classpath，含 test 范围）："
            + "点 ▸ 或双击展开 jar 看包内条目，class 点开自动反编译。清单按 pom 修改时间缓存约 10 分钟"
            + (d.note() == null ? "" : "。" + d.note()));
        if (d.note() != null) out.put("depNote", d.note());
        out.put("ms", System.currentTimeMillis() - t0);
        return out;
    }

    private static long safeSize(java.nio.file.Path p) {
        try { return java.nio.file.Files.size(p); } catch (Exception e) { return -1L; }
    }

    /**
     * 路径是不是「包」：包内伪路径（含 {@code !/}）直接算，盘上路径看文件名是不是 jar/war/ear。
     * 路径写坏（Windows 认不了的字符）不抛——当普通路径交给磁盘列表，让那边把原因说清楚。
     */
    private static boolean isPkgPath(String p) {
        if (p == null || p.isBlank()) return false;
        if (p.contains("!/")) return true;
        try {
            java.nio.file.Path f = java.nio.file.Paths.get(p.trim()).getFileName();
            return f != null && com.agenthub.workspace.JarLens.isJarName(
                f.toString().toLowerCase(java.util.Locale.ROOT));
        } catch (Exception e) { return false; }
    }

    /**
     * 「刷新」那一枚按钮带 {@code fresh=1}：整仓状态快照本来要留 120 秒（见 {@link Git#dropStatusCache()} 那段），
     * 逐级展开靠它才能十几毫秒一层；但按钮上写着刷新，点下去就必须真问一次版本状态，
     * 不能还画两分钟前那几档颜色。清一次缓存就够了——这一次请求自己就是冷的。
     */
    private static void freshDrop(boolean fresh) {
        if (fresh) Git.dropStatusCache();
    }

    @GetMapping("/api/fs/stat")
    Map<String, Object> fsStat(@RequestParam String path,
                               @RequestParam(defaultValue = "false") boolean fresh) {
        freshDrop(fresh);
        return withWorktree(fs.stat(path), path);
    }

    /**
     * 在系统资源管理器里打开一个目录（文件目录树里点「git 仓库 / svn 仓库」标签或那枚小按钮都走这里）。
     * 只起一个 {@code explorer.exe 目录}，不读不写文件正文；路径不存在或后缀不是本机认识的就直接把原因回给界面。
     */
    @PostMapping("/api/fs/reveal")
    Map<String, Object> fsReveal(@RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("path");
        String path = raw instanceof String ? ((String) raw).trim() : null;
        Map<String, Object> r = fs.revealDir(path);
        if (r.containsKey("error")) log.warn("fs/reveal {} → {}", path, r.get("error"));
        else log.info("fs/reveal {} → 已在资源管理器打开 {}", path, r.get("path"));
        return r;
    }

    /**
     * 「改动清单」这一份视图：把整个工作区下面每个仓库此刻未提交的改动摊平，界面上整组勾选。
     * 只读——一个仓库一条 status 命令，不读文件正文，也不写任何东西。
     */
    @GetMapping("/api/fs/changes")
    Map<String, Object> fsChanges(@RequestParam(required = false) String path,
                                  @RequestParam(defaultValue = "false") boolean fresh) {
        freshDrop(fresh);
        Map<String, Object> r = fs.changes(path);
        if (r.containsKey("error")) { log.warn("fs/changes {} → {}", path, r.get("error")); return r; }
        // 耗时写进日志（runtime\logs）：这一份清单的「点了半天」是这一批要优化的对象，
        // 没有改前／改后的同一条记录，界面上那句「用了多少毫秒」就没人能复核。
        log.info("fs/changes {} → {} 个仓库 · {} 个改动文件 · {} 毫秒（找仓库 {} / 问每个仓库 {}）",
            path, r.get("repoCount"), r.get("total"), r.get("ms"), r.get("scanMs"), r.get("statusMs"));
        return r;
    }

    /**
     * 读一个文件的正文给界面看（结果里写出的 .md 报告、文件树里点开的源码都走这里）。
     * 围栏只在后端这一处：平台配置目录、网关 key 所在目录、各家 CLI 自己那个「同文件里就有 apiKey」
     * 的 settings.json——这些只回路径不回内容。日志里同样只记路径。
     */
    @GetMapping("/api/fs/read")
    Map<String, Object> fsRead(@RequestParam String path) {
        // jar 包条目（第七十二批）：搜索/找定义交回的 包!/条目 伪路径——条目正文给不出可写载荷，
        // class 条目走反编译产物（与 .class 同一套引擎与缓存），文本条目原样只读。
        // 围栏在 JarLens 里照旧过一遍：jar 本体落在平台配置/凭据目录里的一样拒读。
        if (path != null && path.contains("!/")) {
            Map<String, Object> r = com.agenthub.workspace.JarLens.readEntry(path,
                cfg.decompileEngine, cfg.decompileToolJar,
                cfg.dataDir.resolve(".decompiled"), cfg.dataDir.resolve(".decompiled").resolve("jars"),
                readFences());
            if (r.containsKey("error")) log.warn("fs/read(jar) {} → {}", path, r.get("error"));
            else log.info("fs/read(jar) {} → {} 字符", path, r.get("chars"));
            return r;
        }
        Map<String, Object> r = fs.read(path, readFences());
        // .class 字节码文件（第五十七批）：fs/read 按二进制拒，这里改交反编译产物——
        // 编辑器里直接看到重建的 Java（只读），引擎走 config 的 decompile.engine。
        // 反编译没跑成时把引擎侧原因并进原报错，不让用户只看到「二进制」三个字。
        if (Boolean.TRUE.equals(r.get("binary")) && Boolean.TRUE.equals(r.get("classFile"))) {
            Map<String, Object> d;
            try {
                d = com.agenthub.workspace.Decompiler.decompile(
                    java.nio.file.Paths.get(path).toAbsolutePath().normalize(),
                    cfg.decompileEngine, cfg.decompileToolJar,
                    cfg.dataDir.resolve(".decompiled"), readFences());
            } catch (Exception e) {
                d = Map.of("error", "反编译没跑成：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            if (!d.containsKey("error")) {
                log.info("fs/read {} → 反编译产物 {} 字符（引擎 {}，缓存 {}）",
                        path, d.get("chars"), d.get("engine"), d.get("cached"));
                return d;
            }
            r.put("error", String.valueOf(r.get("error")) + "（这是 Java class 文件；自动反编译没跑成："
                + d.get("error") + "）");
            return r;
        }
        if (r.containsKey("error")) log.warn("fs/read {} → {}", path, r.get("error"));
        return r;
    }

    /**
     * .class 的反编译产物（第五十七批）：/api/fs/read 的 .class 分支走的就是这同一个引擎；
     * {@code engine} 参数给界面上那颗「字节码档」切换钮用（auto / fernflower / javap，缺省＝config 的档）。
     * 只读：响应里恒带 {@code editable:false}，fs/save 对 .class 一律拒写。
     */
    @GetMapping("/api/fs/decompile")
    Map<String, Object> fsDecompile(@RequestParam String path,
                                    @RequestParam(defaultValue = "") String engine) {
        Map<String, Object> r;
        try {
            r = com.agenthub.workspace.Decompiler.decompile(
                java.nio.file.Paths.get(path).toAbsolutePath().normalize(),
                engine == null || engine.isBlank() ? cfg.decompileEngine : engine,
                cfg.decompileToolJar, cfg.dataDir.resolve(".decompiled"), readFences());
        } catch (Exception e) {
            r = Map.of("error", "反编译没跑成：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (r.containsKey("error")) log.warn("fs/decompile {} [{}] → {}", path, engine, r.get("error"));
        return r;
    }

    // ===== Java 编辑器语义服务（路线 B：后端 javac，诊断 / 成员补全 / 悬停） =====

    /**
     * Java 语义 / 语法检查：把编辑器里的正文（不必先保存）交给 javac 分析，回诊断列表。
     * body：{@code path} 文件路径、{@code text} 当前正文、{@code caretLine} 可选（1 基；自动检查时传光标行，
     * 只报光标行之前的错误，当前行及之后暂缓；0/不传＝全报）。
     */
    @PostMapping("/api/java/lint")
    Map<String, Object> javaLint(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        String text = body.get("text") == null ? null : String.valueOf(body.get("text"));
        Integer caret = intOrNull(body.get("caretLine"));
        Map<String, Object> r;
        try {
            r = com.agenthub.workspace.JavaSem.lint(path, text, caret == null ? 0 : caret, cfg.dataDir);
        } catch (Throwable e) {
            r = Map.of("error", "语义检查失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (r.containsKey("error")) log.warn("java/lint {} → {}", path, r.get("error"));
        else if (!Boolean.TRUE.equals(r.get("skipped"))) {
            log.info("java/lint {} → {} 错误 / {} 警告 · {} 毫秒", path, r.get("errorCount"),
                r.get("warningCount"), r.get("ms"));
        }
        return r;
    }

    /**
     * 「对象.」成员补全：body：{@code path}、{@code text}、{@code offset}（0 基字符下标）。
     * 走的是与 /api/java/lint 同一个 javac 语义服务；返回 items（label/kind/detail）与替换区间。
     */
    @PostMapping("/api/java/complete")
    Map<String, Object> javaComplete(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        String text = body.get("text") == null ? null : String.valueOf(body.get("text"));
        Integer off = intOrNull(body.get("offset"));
        Map<String, Object> r;
        try {
            r = com.agenthub.workspace.JavaSem.complete(path, text, off == null ? 0 : off, cfg.dataDir);
        } catch (Throwable e) {
            r = Map.of("error", "补全失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (r.containsKey("error")) log.warn("java/complete {} @{} → {}", path, off, r.get("error"));
        return r;
    }

    /**
     * 标识符悬停信息：body：{@code path}、{@code text}、{@code offset}（0 基字符下标）。
     * 回签名、所属类与 Javadoc；没命中回 found:false，不猜。
     */
    @PostMapping("/api/java/hover")
    Map<String, Object> javaHover(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        String text = body.get("text") == null ? null : String.valueOf(body.get("text"));
        Integer off = intOrNull(body.get("offset"));
        Map<String, Object> r;
        try {
            r = com.agenthub.workspace.JavaSem.hover(path, text, off == null ? 0 : off, cfg.dataDir);
        } catch (Throwable e) {
            r = Map.of("error", "悬停查询失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        if (r.containsKey("error")) log.warn("java/hover {} @{} → {}", path, off, r.get("error"));
        return r;
    }

    /**
     * 在工作区里搜一个关键字（可能是文件名，也可能是文件里的内容）。
     *
     * <p>两档代价分开走：{@code mode=name} 只走一趟目录，{@code mode=text} 才读正文
     * （并行读、单文件 1 MB 封顶、开头有 0x00 的不读、读取围栏里的不读）。范围只有 {@code path}
     * 那一棵目录树，内置排除「. 开头的目录与文件、target/build/out/dist/node_modules/__pycache__/docs、
     * .py .log 等扩展名」，这套口径与每一条「没扫全」都写在 notes 里恒显。
     */
    @GetMapping("/api/fs/search")
    Map<String, Object> fsSearch(@RequestParam String path, @RequestParam String q,
                                 @RequestParam(defaultValue = "both") String mode,
                                 @RequestParam(defaultValue = "") String exclude,
                                 @RequestParam(defaultValue = "") String include,
                                 @RequestParam(defaultValue = "") String scope) {
        Map<String, Object> r = com.agenthub.workspace.FsSearch.search(path, q, mode, exclude, include, scope, readFences());
        if (r.containsKey("error")) log.warn("fs/search {} [{}] {} 范围{} → {}", path, mode, q,
            scope.isBlank() ? "整棵" : scope, r.get("error"));
        return r;
    }

    /**
     * 按名字找一个符号的定义（界面上 Ctrl+悬停那一档）。只读：走查与读正文的上限、排除口径、
     * 读取围栏、{@code scope} 多选都跟 {@code /api/fs/search} 同一套，不新建第二套规则。
     *
     * <p><b>不是 LSP</b>：类型靠同名源文件，方法/字段靠声明行的形状，调用点认出接收者类型时再按
     * 「对象.方法」把候选排到前面。命中的口径与「为什么没有」全写在 notes 里回给界面恒显，
     * 多条候选由用户点，后端不替他挑。
     */
    @GetMapping("/api/fs/definition")
    Map<String, Object> fsDefinition(@RequestParam String path, @RequestParam String symbol,
                                     @RequestParam(defaultValue = "") String from,
                                     @RequestParam(defaultValue = "") String exclude,
                                     @RequestParam(defaultValue = "") String scope) {
        Map<String, Object> r = com.agenthub.workspace.FsSearch.definition(path, from, symbol, exclude, scope, readFences());
        if (r.containsKey("error")) log.warn("fs/definition {} [{}] ← {} 范围{} → {}", path, symbol, from,
            scope.isBlank() ? "整棵" : scope, r.get("error"));
        return r;
    }

    /**
     * 搜索「范围」多选框的候选：工作区下面<b>一级</b>子目录。用的就是 {@link com.agenthub.workspace.FsSearch}
     * 走查那同一张排除表，所以前端不必、也不许自己再编一套「哪些目录不该搜」。
     * 只读这一级，不往下走、不读任何正文。
     */
    @GetMapping("/api/fs/scopes")
    Map<String, Object> fsScopes(@RequestParam(required = false) String path) {
        String p = strOrNull(path);
        if (p == null || p.isBlank()) return Map.of("error", "path 不能为空：范围是相对于工作区根来列的");
        Map<String, Object> r = com.agenthub.workspace.FsSearch.scopeDirs(p);
        if (r.containsKey("error")) log.warn("fs/scopes {} → {}", p, r.get("error"));
        return r;
    }

    /**
     * 「这个接口/方法有多少实现、多少调用」（编辑器声明行尾那一枚徽标，第四十六批）。
     *
     * <p>口径与代价全在 {@link com.agenthub.workspace.FsSearch#lens} 里：一趟走查 + 并行读源码，
     * 一个正则把这一页所有声明的名字一起数出来；按「声明清单 + 文件修改时间」缓存两分钟，
     * 保存任何文件会整体作废（见 {@code fsSave}）。这里只换形状、写日志。
     *
     * <p>symbols 由编辑器按语法树取（{@code AHCM.decls}），后端不拿正则猜名字——
     * 猜错的后果是拿一个不存在的名字去扫全仓，然后把「0 处」当成事实交给用户。
     */
    @PostMapping("/api/fs/lens")
    Map<String, Object> fsLens(@RequestBody Map<String, Object> body) {
        String p = strOrNull(body.get("path"));
        if (p == null) return Map.of("error", "path 不能为空：要统计的是这个工作区里的文件");
        List<Map<String, Object>> syms = new ArrayList<>();
        if (body.get("symbols") instanceof List<?> l) {
            for (Object o : l) if (o instanceof Map<?, ?> m) syms.add(strKeyed(m));
        }
        Map<String, Object> r = com.agenthub.workspace.FsSearch.lens(p, strOrNull(body.get("file")), syms,
            strOrNull(body.get("exclude")), strOrNull(body.get("scope")), readFences());
        if (r.containsKey("error")) log.warn("fs/lens {} → {}", p, r.get("error"));
        return r;
    }

    /** JSON 里的对象键是 String，泛型擦完是 Map<?,?>；转一下，避免每个取键的地方都要强转。 */
    private static Map<String, Object> strKeyed(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> { if (k != null) out.put(String.valueOf(k), v); });
        return out;
    }

    /**
     * 界面里改完存盘。<b>按原编码、原 BOM、原行尾写回去</b>（口径见 {@link FsBrowser#save}）。
     *
     * <p>{@code baseMtime} 是前端读到时拿到的修改时间：盘上这份在这之后动过就拒写，
     * 把两边时间念出来、让用户刚敲的正文留在编辑框里（重读磁盘版 / 另存为新文件两条出路给他）。
     * 不在任何 git/svn 仓库里的文件写前先备份到 {@code runtime/data/backups/<时间戳>/}，路径回给前端。
     * content 不走 {@link #strOrNull}：那会把正文首尾的空白与结尾换行 trim 掉，存回去就是改了文件。
     */
    @PostMapping("/api/fs/save")
    Map<String, Object> fsSave(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        Object c = body.get("content");
        if (path == null) return Map.of("error", "path 不能为空");
        if (c == null) return Map.of("error", "content 不能缺（真要存空文件也得给一个空串）");
        // .class 是字节码（第五十七批）：编辑器里的文本一旦写回去就是一次文件破坏。
        // 反编译产物是只读的，这条闸是它的物理边界；改名/别处生成不归这条管。
        try {
            if (com.agenthub.workspace.Decompiler.isClassPath(
                java.nio.file.Paths.get(path).toAbsolutePath().normalize()))
                return Map.of("error", "这是 .class 字节码文件，不能从编辑器把文本写回去（会把字节码毁掉）。"
                    + "反编译产物是只读的；要改请改 .java 源码后重新编译。");
        } catch (Exception ignore) {
            // 路径写坏交给 save 自己的报错路径，这里不抢
        }
        Long base = body.get("baseMtime") instanceof Number n ? n.longValue() : null;
        boolean saveAs = "true".equalsIgnoreCase(String.valueOf(body.getOrDefault("saveAs", "")));
        String ws = strOrNull(body.get("workspace"));
        // 写之前先记下「这个路径上原本有没有文件」：只是改内容不动「目录里有哪些文件」，
        // 那一档决定了搜索的目录走查快照要不要作废（见 FsSearch.invalidateFile）。判不出来就按新的算（保守＝老口径）。
        boolean existedBefore;
        try {
            existedBefore = java.nio.file.Files.isRegularFile(
                java.nio.file.Paths.get(path).toAbsolutePath().normalize());
        } catch (Exception e) { existedBefore = false; }
        Map<String, Object> r = fs.save(path, String.valueOf(c), base, saveAs, ws,
            readFences(), cfg.dataDir.resolve("backups"));
        if (r.containsKey("error")) log.warn("fs/save {} → {}", path, r.get("error"));
        else {
            // 刚写完盘：目录树的颜色不许再拿「写之前」那份快照，下一次展开重新问 git。
            // 与三条通道「平台替 agent 落盘」共用同一个作废口：只清这一个文件所属仓库的那一份快照
            // 和它自己的正文缓存。整表清会把别的仓库刚焐热的状态、整仓走查（约 2.0 秒）与整批正文
            // （约 4.8 秒）一起洗掉，连存几个文件就洗几次——用户报的「有时很慢」有一半是这个。
            com.agenthub.workspace.FsBrowser.afterDiskWrite(savedPath(r, path), !existedBefore);
            log.info("fs/save {} → {} 字节 · {}{} · 行尾 {}", path, r.get("bytes"), r.get("charset"),
                Boolean.TRUE.equals(r.get("bom")) ? "（带 BOM）" : "", r.get("eol"));
        }
        return r;
    }

    /**
     * 跨文件批量替换（第七十一批）：编辑器「查找与替换」弹层里「跨文件」那一档的后端。
     * 两段式：{@code mode=scan} 只数不写（回可替换文件清单、处数、以及每份替换不了的原因）；
     * {@code mode=apply} 才落盘，每一份都走 {@link FsBrowser#save} 的四道门（围栏、工作区前缀、
     * mtime 冲突、原编码原样写回 + 不在版本库的先备份），写完走 afterDiskWrite 作废该文件的缓存。
     * {@code exclude} 是「编辑器里开着且有未保存改动」的页签路径：界面端着新草稿的文件，盘上这版不能碰。
     */
    @PostMapping("/api/fs/replace")
    Map<String, Object> fsReplace(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String dir = strOrNull(body.get("dir"));
        String find = strOrNull(body.get("find"));
        if (dir == null) return Map.of("error", "dir 不能为空（替换范围＝选定的工作区目录）");
        if (find == null || find.isEmpty()) return Map.of("error", "要查找的字不能是空");
        // 替换为空串是合法操作（＝把那个字删掉），只有键缺失才按空串算
        String repl = body.get("replace") == null ? "" : String.valueOf(body.get("replace"));
        boolean cs = "true".equalsIgnoreCase(String.valueOf(body.getOrDefault("caseSensitive", "")));
        boolean apply = "apply".equalsIgnoreCase(String.valueOf(body.getOrDefault("mode", "scan")));
        List<String> excl = body.get("exclude") instanceof List<?> l
            ? l.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList() : List.of();
        if (apply) {
            if (!HighRiskAudit.confirmed(req, "fs.replace"))
                return HighRiskAudit.confirmRequired("fs.replace", "跨文件批量替换");
            HighRiskAudit.recordConfirmed(cfg, req, "fs.replace", "跨文件批量替换");
        }
        Map<String, Object> r = com.agenthub.workspace.FsSearch.replaceAll(dir, find, repl, cs, apply, excl,
            readFences(), fs, cfg.dataDir.resolve("backups"));
        if (r.containsKey("error")) log.warn("fs/replace {} [{}] {} → {}", dir, find, apply ? "apply" : "scan", r.get("error"));
        else if (apply) log.info("fs/replace {} [{}] → 改 {} 份 · 败 {} · 跳 {} · {} ms", dir, find,
            r.get("changedN"), r.get("failedN"), r.get("skippedN"), r.get("ms"));
        else log.info("fs/replace {} [{}] scan → {} 份 {} 处 · {} ms", dir, find,
            r.get("totalFiles"), r.get("totalHits"), r.get("ms"));
        return r;
    }

    /**
     * 图片等文件的原样输出（第六十五批）：编辑器图片视图的 &lt;img&gt; 直接指到这里。
     * 读围栏与 fsRead 同一套（凭据文件、平台配置目录、.git 内部拒，30MB 上限）；
     * Content-Type 按扩展名给白名单，没在名单里的一律 application/octet-stream。
     * 拒绝/超限/不存在统一 404，不回原因——不公网探测者递情报。
     */
    @GetMapping("/api/fs/raw")
    org.springframework.http.ResponseEntity<byte[]> fsRaw(@RequestParam String path) {
        byte[] b = fs.readRaw(path, readFences());
        if (b == null) return org.springframework.http.ResponseEntity.notFound().build();
        String ln = path.toLowerCase();
        String ct = "application/octet-stream";
        if (ln.endsWith(".png")) ct = "image/png";
        else if (ln.endsWith(".jpg") || ln.endsWith(".jpeg")) ct = "image/jpeg";
        else if (ln.endsWith(".gif")) ct = "image/gif";
        else if (ln.endsWith(".webp")) ct = "image/webp";
        else if (ln.endsWith(".bmp")) ct = "image/bmp";
        else if (ln.endsWith(".ico")) ct = "image/x-icon";
        return org.springframework.http.ResponseEntity.ok()
            .header("Content-Type", ct)
            .header("Cache-Control", "no-store")
            .body(b);
    }

    /** 存完的那个路径：以 {@code FsBrowser.save} 回的那份为准（它才是解析过相对路径的口径），拿不到就退回原话。 */
    private static java.nio.file.Path savedPath(Map<String, Object> r, String raw) {
        Object p = r.get("path");
        try {
            if (p instanceof String s && !s.isBlank()) return java.nio.file.Paths.get(s).toAbsolutePath().normalize();
            return java.nio.file.Paths.get(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 树里右键那一步「重命名」：只改名字，不改正文，也不跨目录搬（闸在 {@link FsBrowser#rename}）。
     *
     * <p>改完两侧都要作废：旧名字那一头的目录走查快照里还挂着它，新名字那一头的目录快照里没有它——
     * 只清一边，界面就会同时念出「已经删掉的文件」和漏掉的新文件。{@code listingChanged=true} 是因为
     * 改名确实改变了「这一层有哪些文件」，与只改内容不一样。
     */
    @PostMapping("/api/fs/rename")
    Map<String, Object> fsRename(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        String to = strOrNull(body.get("to"));
        if (path == null) return Map.of("error", "path 不能为空");
        if (to == null) return Map.of("error", "to（新名字）不能为空");
        Map<String, Object> r = fs.rename(path, to, readFences());
        if (r.containsKey("error")) {
            log.warn("fs/rename {} → {}", path, r.get("error"));
            return r;
        }
        com.agenthub.workspace.FsBrowser.afterDiskWrite(java.nio.file.Paths.get(path), true);
        Object np = r.get("to");
        if (np instanceof String s && !s.isBlank()) {
            com.agenthub.workspace.FsBrowser.afterDiskWrite(java.nio.file.Paths.get(s), true);
        }
        log.info("fs/rename {} → {} · {}", path, r.get("to"), r.get("note"));
        return r;
    }

    /**
     * 树里右键那一步「删除」：<b>任何文件都能删</b>（第六十四批补，用户点单）——不再只限「未纳管」。
     * 闸在 {@link FsBrowser#deleteFile}：写围栏（平台配置目录、密钥名、.git 内部拒）＋只收普通文件，
     * 整棵目录不在这一步。已纳管的删完版本库记成「已删除未提交」（右键「还原到已提交版本」随时找回），
     * 未纳管的删了就是没了——两种下场在确认弹层里都写明。删的对象在版本库之外，这里不发任何 git 命令。
     * 删完三处缓存一起清（FsBrowser 目录快照、Git 状态快照、搜索与找定义）：界面当场按删后的样子重问，
     * 已纳管那一行立刻从「有修改」翻成「已删除未提交」，而不是等缓存过点才翻。
     */
    @PostMapping("/api/fs/delete")
    Map<String, Object> fsDelete(@RequestBody Map<String, Object> body) {
        List<String> paths = new ArrayList<>();
        Object raw = body.get("paths");
        if (raw instanceof List<?> l) {
            for (Object o : l) { String s = strOrNull(o); if (s != null && !s.isBlank()) paths.add(s); }
        } else {
            String s = strOrNull(body.get("path"));
            if (s != null && !s.isBlank()) paths.add(s);
        }
        if (paths.isEmpty()) return Map.of("error", "path（或 paths）不能为空");
        List<Map<String, Object>> results = new ArrayList<>();
        int done = 0;
        for (String path : paths) {
            Map<String, Object> r = fs.deleteFile(path, readFences());
            if (r.containsKey("error")) {
                log.warn("fs/delete {} · {}", path, r.get("error"));
            } else {
                com.agenthub.workspace.FsBrowser.afterDiskWrite(java.nio.file.Paths.get(path), true);
                done++;
                log.info("fs/delete {} · {}", path, r.get("note"));
            }
            results.add(r);
        }
        // 一次删了 N 个，缓存清一次就够：三处快照（FsBrowser 目录、Git 状态、搜索与找定义）都按「现在的盘」重问
        if (done > 0) {
            com.agenthub.artifact.Git.dropStatusCache();
            com.agenthub.workspace.FsSearch.invalidateCaches();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", done > 0 && done == paths.size());
        out.put("results", results);
        out.put("done", done);
        return out;
    }

    /**
     * 树里右键那一步「粘贴到这里」：把先前「复制」的那份文件或整个文件夹<b>拷</b>进 {@code to} 这个目录
     * （闸在 {@link FsBrowser#copyTo}：源、目标目录、落点三处各过一遍围栏，同名不覆盖，不许粘进自己肚子里）。
     *
     * <p>成功后只作废目标那一头：这是复制，原件一个字节没动，源所在那层的目录清单还是对的。
     */
    @PostMapping("/api/fs/paste")
    Map<String, Object> fsPaste(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        String to = strOrNull(body.get("to"));
        if (path == null) return Map.of("error", "path（要粘的那一份）不能为空");
        if (to == null) return Map.of("error", "to（目标目录）不能为空");
        Map<String, Object> r = fs.copyTo(path, to, readFences());
        if (r.containsKey("error")) {
            log.warn("fs/paste {} → {}：{}", path, to, r.get("error"));
            return r;
        }
        com.agenthub.workspace.FsBrowser.afterDiskWrite(java.nio.file.Paths.get(String.valueOf(r.get("to"))), true);
        log.info("fs/paste {} → {} · {}", path, r.get("to"), r.get("note"));
        return r;
    }

    /**
     * 一次粘贴多份（Ctrl+V / 批量复制）：前端把系统剪贴板或内部剪贴板里的路径一起交过来。
     * {@code onExists} 决定同名怎么办：{@code ask} 先回 conflicts 让界面问「覆盖还是重新生成」，
     * {@code overwrite} 覆盖/合并，{@code rename} 自动副本。围栏与体积上限都在 {@link FsBrowser#pasteMany}。
     */
    @PostMapping("/api/fs/paste-many")
    Map<String, Object> fsPasteMany(@RequestBody Map<String, Object> body) {
        List<String> paths = new ArrayList<>();
        Object raw = body.get("paths");
        if (raw instanceof List<?> l) {
            for (Object o : l) { String s = strOrNull(o); if (s != null && !s.isBlank()) paths.add(s); }
        } else {
            String s = strOrNull(body.get("path"));
            if (s != null && !s.isBlank()) paths.add(s);
        }
        String to = strOrNull(body.get("to"));
        if (paths.isEmpty()) return Map.of("error", "paths（要粘的那几份）不能为空");
        if (to == null) return Map.of("error", "to（目标目录）不能为空");
        String onExists = strOrNull(body.get("onExists"));
        // 冲突弹层里的手工名字（第七十四批）：键＝源绝对路径，值＝用户改的新名字；只对 rename 档生效。
        // 注意：@RequestBody Map<String,Object> 里嵌套 JSON 对象是 LinkedHashMap 不是 JsonNode（吃过一回亏）
        final Map<String, String> renames;
        if (body.get("renames") instanceof Map<?, ?> rm && !rm.isEmpty()) {
            Map<String, String> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : rm.entrySet()) {
                String v = strOrNull(e.getValue());
                if (e.getKey() != null && v != null && !v.isBlank()) m.put(String.valueOf(e.getKey()), v);
            }
            renames = m.isEmpty() ? null : m;
        } else {
            renames = null;
        }
        Map<String, Object> r = fs.pasteMany(paths, to, onExists, renames, readFences());
        if (r.containsKey("pending")) {
            log.info("fs/paste-many → {} 份同名，等界面选择覆盖/重新生成", ((List<?>) r.get("conflicts")).size());
            return r;
        }
        if (r.containsKey("error")) {
            log.warn("fs/paste-many {} → {}：{}", paths.size(), to, r.get("error"));
            return r;
        }
        Object results = r.get("results");
        if (results instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("ok"))) {
                    Object tp = m.get("to");
                    if (tp instanceof String s && !s.isBlank()) {
                        com.agenthub.workspace.FsBrowser.afterDiskWrite(java.nio.file.Paths.get(s), true);
                    }
                }
            }
        }
        com.agenthub.artifact.Git.dropStatusCache();
        com.agenthub.workspace.FsSearch.invalidateCaches();
        log.info("fs/paste-many {} 份 → {} · 成功 {}", paths.size(), to, r.get("done"));
        return r;
    }

    /** 设置编码格式：预演（只读）。单文件回一段按源编码解出来的样例；文件夹递归列出可转换/跳过的清单。 */
    @PostMapping("/api/fs/encoding/preview")
    Map<String, Object> fsEncodingPreview(@RequestBody Map<String, Object> body) {
        String path = strOrNull(body.get("path"));
        if (path == null) return Map.of("error", "path 不能为空");
        Map<String, Object> r = fs.encodingPreview(path, strOrNull(body.get("target")),
            strOrNull(body.get("source")), strOrNull(body.get("workspace")), readFences());
        if (r.containsKey("error")) log.warn("fs/encoding/preview {} → {}", path, r.get("error"));
        else log.info("fs/encoding/preview {} → {} · 可转换 {}/{}", path, r.get("target"),
            r.get("convertible"), r.get("total"));
        return r;
    }

    /** 设置编码格式：确认转换（写盘）。items 是预演里 action=convert 的那些（path + 预演时 mtime）。 */
    @PostMapping("/api/fs/encoding/apply")
    Map<String, Object> fsEncodingApply(@RequestBody Map<String, Object> body) {
        List<Map<String, Object>> items = new ArrayList<>();
        Object raw = body.get("items");
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Map<String, Object> one = new LinkedHashMap<>();
                Object p = m.get("path");
                if (p != null) one.put("path", String.valueOf(p));
                Object mt = m.get("mtime");
                if (mt instanceof Number n) one.put("mtime", n.longValue());
                items.add(one);
            }
        }
        if (items.isEmpty()) return Map.of("error", "items 不能为空：先预演，再把要转换的那几份交过来");
        Map<String, Object> r = fs.encodingApply(items, strOrNull(body.get("target")),
            strOrNull(body.get("source")), strOrNull(body.get("workspace")), readFences(),
            cfg.dataDir.resolve("backups"));
        if (r.containsKey("error")) log.warn("fs/encoding/apply → {}", r.get("error"));
        else {
            com.agenthub.artifact.Git.dropStatusCache();
            com.agenthub.workspace.FsSearch.invalidateCaches();
            log.info("fs/encoding/apply {} 份 → {} · 成功 {} / 失败 {}", items.size(), r.get("target"),
                r.get("done"), r.get("failed"));
        }
        return r;
    }


    /** 读系统剪贴板里的文件列表：Ctrl+V 粘贴从资源管理器复制过来的文件时用（只回路径，不读正文）。 */
    @GetMapping("/api/fs/clipboard-files")
    Map<String, Object> fsClipboardFiles() {
        Map<String, Object> r = fs.systemClipboardFiles(readFences());
        if (r.containsKey("error")) log.warn("fs/clipboard-files → {}", r.get("error"));
        return r;
    }

    /**
     * 把一份文件／目录放上系统剪贴板（第五十八批）：资源管理器里 Ctrl+V 可粘到平台之外的任何目录
     * （Windows 走 CF_HDROP，目录连内容一起粘）。围栏照旧；前端「复制这一份」在记内部文件剪贴板的同时
     * 调这一个口——两条剪贴板并行：平台内粘贴走内部剪贴板，粘出平台走系统剪贴板。
     * 传 {@code paths} 数组时一次放多份（批量复制）。
     */
    @PostMapping("/api/fs/clipboard-file")
    Map<String, Object> fsClipboardFile(@RequestBody Map<String, Object> body) {
        List<String> paths = new ArrayList<>();
        Object raw = body.get("paths");
        if (raw instanceof List<?> l) {
            for (Object o : l) { String s = strOrNull(o); if (s != null && !s.isBlank()) paths.add(s); }
        }
        if (paths.isEmpty()) {
            String path = strOrNull(body.get("path"));
            if (path != null) paths.add(path);
        }
        if (paths.isEmpty()) return Map.of("error", "path（或 paths）不能为空");
        Map<String, Object> r = fs.systemClipboardCopyMany(paths, readFences());
        if (r.containsKey("error")) log.warn("fs/clipboard-file {} 份 → {}", paths.size(), r.get("error"));
        else log.info("fs/clipboard-file → 系统剪贴板（{} 份）", paths.size());
        return r;
    }

    /**
     * HTTP 接口自测（第五十九批）：方法/URL/头/body 都由界面给，后端代理发出。
     * 目标只放行本机/内网（DevTools.httpTargetBlocked）——这是给"自测自家服务"用的，
     * 平台不做公网出口，也不当跳板。
     */
    @PostMapping("/api/tools/http")
    Map<String, Object> toolsHttp(@RequestBody Map<String, Object> body) {
        String url = strOrNull(body.get("url"));
        String method = strOrNull(body.get("method"));
        String bodyText = strOrNull(body.get("body"));
        Map<String, String> headers = new LinkedHashMap<>();
        Object h = body.get("headers");
        if (h instanceof Map<?, ?> hm) {
            for (Map.Entry<?, ?> en : hm.entrySet()) {
                if (en.getKey() == null || en.getValue() == null) continue;
                headers.put(String.valueOf(en.getKey()), String.valueOf(en.getValue()));
            }
        }
        Map<String, Object> r = com.agenthub.workspace.DevTools.httpCall(method, url, headers, bodyText);
        String safeUrl = logUrl(url);
        if (r.containsKey("error")) log.warn("tools/http {} {} → {}", method, safeUrl, r.get("error"));
        else log.info("tools/http {} {} → {}（{}ms）", method, safeUrl, r.get("status"), r.get("ms"));
        return r;
    }

    /**
     * 任意两文件对比（第五十九批）：两份都过读取围栏后交 DevTools.diffRows 做行级对比，
     * 返回形状与 /api/fs/diff、/api/tasks/{id}/files/full 一致，前端全文对比弹层直接复用。
     * .class 文件照第五十七批的口径走反编译产物；截断档（超读取上限）如实在 note 里说明。
     */
    @PostMapping("/api/fs/compare-two")
    Map<String, Object> fsCompareTwo(@RequestBody Map<String, Object> body) {
        String a = strOrNull(body.get("a")), b = strOrNull(body.get("b"));
        if (a == null || b == null) return Map.of("error", "a、b 两个文件路径都要给");
        Map<String, Object> ra = readForCompare(a);
        if (ra.containsKey("error")) return ra;
        Map<String, Object> rb = readForCompare(b);
        if (rb.containsKey("error")) return rb;
        String ta = String.valueOf(ra.get("content")), tb = String.valueOf(rb.get("content"));
        List<Map<String, Object>> rows = com.agenthub.workspace.DevTools.diffRows(ta, tb);
        long adds = rows.stream().filter(x -> "add".equals(x.get("kind"))).count();
        long dels = rows.stream().filter(x -> "del".equals(x.get("kind"))).count();
        long chgs = rows.stream().filter(x -> "chg".equals(x.get("kind"))).count();
        log.info("fs/compare-two {} vs {} → +{} -{} ~{}（{} 行）", a, b, adds, dels, chgs, rows.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("aLines", ta.split("\r?\n", -1).length);
        out.put("bLines", tb.split("\r?\n", -1).length);
        out.put("adds", adds);
        out.put("dels", dels);
        out.put("path", a + " ↔ " + b);
        if (ra.containsKey("note")) out.put("noteA", ra.get("note"));
        if (rb.containsKey("note")) out.put("noteB", rb.get("note"));
        return out;
    }

    /** compare-two 的单侧读取：围栏内读正文；.class 走反编译产物；二进制拒。 */
    private Map<String, Object> readForCompare(String raw) {
        Map<String, Object> r = fs.read(raw, readFences());
        if (Boolean.TRUE.equals(r.get("binary")) && Boolean.TRUE.equals(r.get("classFile"))) {
            try {
                Map<String, Object> d = com.agenthub.workspace.Decompiler.decompile(
                    java.nio.file.Paths.get(raw).toAbsolutePath().normalize(),
                    cfg.decompileEngine, cfg.decompileToolJar, cfg.dataDir.resolve(".decompiled"), readFences());
                if (!d.containsKey("error")) {
                    r.put("content", String.valueOf(d.get("content")));
                    r.put("binary", false);
                    r.put("note", "这是 .class 文件，对比用的是反编译产物（引擎 " + d.get("engine") + "）。");
                } else {
                    return Map.of("error", "这是 .class 文件，反编译没跑成：" + d.get("error"));
                }
            } catch (Exception e) {
                return Map.of("error", "反编译没跑成：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        return r;
    }

    /**
     * 一次性命令运行（第五十九批）：与 Maven run 同一信任档（用户在界面上点按钮发起，非 Agent 通道），
     * 限时 600 秒、输出 400k 截断、超时整树收。服务型常驻进程请走「命令与服务」卡（start/stop/日志）。
     */
    @PostMapping("/api/tools/run")
    Map<String, Object> toolsRun(@RequestBody Map<String, Object> body) {
        String ws = strOrNull(body.get("ws"));
        String cmd = strOrNull(body.get("cmd"));
        if (cmd == null || cmd.isBlank()) return Map.of("error", "cmd 不能为空");
        Map<String, Object> r = com.agenthub.workspace.DevTools.runOne(ws, cmd, 600);
        if (r.containsKey("error")) log.warn("tools/run [{}] → {}", cmd, r.get("error"));
        else log.info("tools/run [{}] → 退出码 {}（{}ms，{} 字符）", cmd, r.get("exit"), r.get("ms"),
            String.valueOf(r.get("output")).length());
        return r;
    }

    // ---- 服务进程管理（第五十九批）：预设按工作区存 services/<sha16(ws)>.json，启动只认预设里存过的命令 ----

    /** 整表保存一个工作区的服务预设（名字去重、20 条封顶，形状校验不过整表拒）。 */
    @PostMapping("/api/svc/save")
    Map<String, Object> svcSave(@RequestBody Map<String, Object> body) {
        String ws = strOrNull(body.get("ws"));
        if (ws == null || ws.isBlank()) return Map.of("error", "ws 不能为空");
        List<Map<String, String>> services = new ArrayList<>();
        Object list = body.get("services");
        if (list instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, String> s = new LinkedHashMap<>();
                    s.put("name", m.get("name") == null ? "" : String.valueOf(m.get("name")));
                    s.put("cmd", m.get("cmd") == null ? "" : String.valueOf(m.get("cmd")));
                    services.add(s);
                }
            }
        }
        Map<String, Object> r = com.agenthub.workspace.DevTools.svcSavePresets(cfg.dataDir, ws, services);
        if (r.containsKey("error")) log.warn("svc/save {} → {}", ws, r.get("error"));
        else log.info("svc/save {} → {} 条", ws, r.get("count"));
        return r;
    }

    /** 一个工作区的服务清单（预设 + 运行态）。 */
    @GetMapping("/api/svc/list")
    Map<String, Object> svcList(@RequestParam String ws) {
        return com.agenthub.workspace.DevTools.svcList(cfg.dataDir, ws);
    }

    /** 启动一条<b>已保存</b>的服务（界面上传来的只有名字，命令本体从预设文件取）。 */
    @PostMapping("/api/svc/start")
    Map<String, Object> svcStart(@RequestBody Map<String, Object> body) {
        String ws = strOrNull(body.get("ws")), name = strOrNull(body.get("name"));
        if (ws == null || name == null) return Map.of("error", "ws/name 都要给");
        Map<String, Object> r = com.agenthub.workspace.DevTools.svcStart(cfg.dataDir, ws, name);
        if (r.containsKey("error")) log.warn("svc/start {}/{} → {}", ws, name, r.get("error"));
        return r;
    }

    /** 停止一条平台上登记的服务（整树收，同 Maven cancel 口径）。 */
    @PostMapping("/api/svc/stop")
    Map<String, Object> svcStop(@RequestBody Map<String, Object> body) {
        String ws = strOrNull(body.get("ws")), name = strOrNull(body.get("name"));
        if (ws == null || name == null) return Map.of("error", "ws/name 都要给");
        return com.agenthub.workspace.DevTools.svcStop(ws, name);
    }

    /** 一条服务的日志：在跑的取内存环形缓冲，停了的取最近一份落盘尾巴。 */
    @PostMapping("/api/svc/log")
    Map<String, Object> svcLog(@RequestBody Map<String, Object> body) {
        String ws = strOrNull(body.get("ws")), name = strOrNull(body.get("name"));
        if (ws == null || name == null) return Map.of("error", "ws/name 都要给");
        return com.agenthub.workspace.DevTools.svcLog(cfg.dataDir, ws, name);
    }

    /**
     * MCP 接入卡的数据（第六十批补）：桥脚本随平台发布（deploy/mcp/agenthub-mcp.mjs），
     * 但运行根路径带空格时（如 "D:\ai study\agent dev"），部分 MCP 客户端把 command+args
     * 拼成一行执行、不加引号——进程断在第一段（"Cannot find module 'D:\ai'"），界面上就是
     * 「MCP 进程启动失败」（实测踩过）。所以 build.bat 把对外副本固定同步到无空格路径
     * （盘根 + ah_tools，与 JDK/Maven 同一层级），这里优先推荐那个；它不在（还没跑过新构建）
     * 就退回平台目录那份并如实提示风险。
     */
    @GetMapping("/api/mcp/config")
    Map<String, Object> mcpConfig() {
        Path repoCopy = cfg.root.resolve("deploy").resolve("mcp").resolve("agenthub-mcp.mjs");
        Path published = repoCopy.getRoot().resolve("ah_tools").resolve("agenthub-mcp.mjs");
        Path script;
        String note;
        if (Files.isRegularFile(published)) {
            script = published;
            note = null;
        } else if (Files.isRegularFile(repoCopy)) {
            script = repoCopy;
            note = "无空格对外副本（" + published + "）还没有生成：跑一次 deploy\\bin\\build.bat 会自动同步过去。"
                + "现在配置里这份在带空格的路径上，部分客户端会报「MCP 进程启动失败」。";
        } else {
            return Map.of("error", "桥脚本不在（deploy/mcp/agenthub-mcp.mjs 缺失）");
        }
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("command", "node");
        server.put("args", List.of(script.toString()));
        Map<String, Object> cfgMap = new LinkedHashMap<>();
        cfgMap.put("mcpServers", Map.of("agenthub", server));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("script", script.toString());
        out.put("note", note);
        out.put("config", cfgMap);
        return out;
    }

    // ---- MCP 管理（第六十一批）：平台作为 client 把第三方 MCP server 集中登记、下发到多家 CLI 配置 ----

    /** 登记清单 + 各下发目标的现状（路径、支持与否、现存哪些 server）。 */
    @GetMapping("/api/mcp/registry")
    Map<String, Object> mcpRegistry() {
        return com.agenthub.cfg.McpManager.registry(cfg);
    }

    /** 登记/更新一条 MCP server（oldName 给了＝改名替换；name 是它在目标配置里的键）。 */
    @PostMapping("/api/mcp/save")
    Map<String, Object> mcpSave(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name")), oldName = strOrNull(body.get("oldName"));
        String command = strOrNull(body.get("command")), note = strOrNull(body.get("note"));
        List<String> args = new ArrayList<>();
        if (body.get("args") instanceof List<?> l) for (Object o : l) args.add(String.valueOf(o));
        return com.agenthub.cfg.McpManager.save(cfg, oldName, name, command, args, note);
    }

    /** 删除一条登记（只删平台登记；要从各家 CLI 配置里移除走 deploy 的 remove）。 */
    @PostMapping("/api/mcp/remove")
    Map<String, Object> mcpRemove(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        return com.agenthub.cfg.McpManager.remove(cfg, name);
    }

    /** JSON 导入（第六十一批补）：贴各家 CLI 配置文件原样的 mcpServers、裸 Map 或登记数组，逐条登记。 */
    @PostMapping("/api/mcp/import")
    Map<String, Object> mcpImport(@RequestBody Map<String, Object> body) {
        String json = strOrNull(body.get("json"));
        if (json == null) return Map.of("error", "json 不能为空");
        Map<String, Object> r = com.agenthub.cfg.McpManager.importJson(cfg, json);
        log.info("mcp/import → {} 条，{} 个错误", ((List<?>) r.getOrDefault("added", List.of())).size(),
            ((List<?>) r.getOrDefault("errors", List.of())).size());
        return r;
    }

    /**
     * 手机/局域网访问的信息（第六十二批）：开关状态、本机局域网 IP 清单、完整地址。
     * 令牌与完整 URL <b>只对本机来源返回</b>——「本机」双重判定：remoteAddr 回环
     * <b>且</b> Host 头是回环名。后者不可省：Cloudflare Tunnel 的源站转发从本机发起，
     * 经隧道的公网请求 remoteAddr 恒为回环，只看 remoteAddr 会把令牌漏给公网来源（实测被击穿过）。
    /* ================= 手机访问密码（用户点单「访问时让我输密码 / 在工具箱里维护密码」） ================= */

    /**
     * 设置或清除手机访问密码——<b>只认本机来源</b>（回环地址 + 回环 Host，与 lan/info 给令牌同一把判尺）：
     * 密码闸是用来挡外面来的请求的，维护它的口子本身不能对外面开。
     * password 留空＝清除（回到只靠令牌的老口径）；设了之后已发的会话全部作废。
     */
    @PostMapping("/api/lan/pass")
    Map<String, Object> lanPassSet(@RequestBody Map<String, Object> body, jakarta.servlet.http.HttpServletRequest h) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean local = isLoopbackRemote(h) && com.agenthub.api.HttpBoundary.isLoopbackHost(h.getHeader("Host"));
        if (!local) return errorJson("设置手机访问密码只能在电脑本机操作（工具箱 → 手机访问）。");
        String pw = strOrNull(body.get("password"));
        try {
            if (pw == null || pw.isEmpty()) {
                lanAuth.clearPassword();
                out.put("ok", true); out.put("passSet", false);
                out.put("note", "已清除密码：手机访问回到只靠地址令牌的口径");
            } else {
                lanAuth.setPassword(pw);
                out.put("ok", true); out.put("passSet", true);
                out.put("note", "密码已保存：手机打开地址先输密码（设之前登录过的会话已全部失效）");
            }
            out.put("passAt", lanAuth.updatedAt());
            return out;
        } catch (Exception ex) {
            return errorJson(TaskService.rootMsg(ex));
        }
    }

    /**
     * 手机登录：输密码换会话。开着局域网访问且设了密码时可用；HttpBoundary 对这一条路径免闸（它就是用来换会话的）。
     * 成功回会话令牌并顺手种 Cookie（HttpOnly）——页面那边同时存进 sessionStorage、之后走请求头，不依赖 Cookie。
     * 60 秒内连错 8 次锁 60 秒。
     */
    @PostMapping("/api/lan/login")
    Map<String, Object> lanLogin(@RequestBody Map<String, Object> body, jakarta.servlet.http.HttpServletResponse res) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!cfg.lanAccess) return errorJson("这台电脑没开局域网/远程访问（config/agenthub.yaml 的 network.lan-access）。");
        if (!lanAuth.configured()) return errorJson("这台电脑没有设手机访问密码——用工具箱「手机访问」里带的完整地址打开即可。");
        if (lanAuth.locked()) {
            out.put("ok", false); out.put("error", "试错次数太多，请一分钟后再试。"); out.put("retryLater", true);
            return out;
        }
        String pw = strOrNull(body.get("password"));
        String session = lanAuth.login(pw);
        if (session == null) {
            out.put("ok", false);
            out.put("error", lanAuth.locked() ? "密码不对，且试错次数太多——请一分钟后再试。" : "密码不对。");
            return out;
        }
        jakarta.servlet.http.Cookie c = new jakarta.servlet.http.Cookie("ah_s", session);
        c.setPath("/"); c.setHttpOnly(true); c.setMaxAge((int) (com.agenthub.authz.LanAuth.SESSION_MS / 1000));
        res.addCookie(c);
        out.put("ok", true); out.put("session", session);
        out.put("note", "已登录：12 小时内不用再输（每次使用顺延）");
        return out;
    }

    /**
     * 手机/局域网访问的信息（第六十二批）：开关状态、本机局域网 IP 清单、完整地址。
     * 令牌与完整 URL <b>只对本机来源返回</b>——「本机」双重判定：remoteAddr 回环
     * <b>且</b> Host 头是回环名。后者不可省：Cloudflare Tunnel 的源站转发从本机发起，
     * 经隧道的公网请求 remoteAddr 恒为回环，只看 remoteAddr 会把令牌漏给公网来源（实测被击穿过）。
     */
    @GetMapping("/api/lan/info")
    Map<String, Object> lanInfo(jakarta.servlet.http.HttpServletRequest h) {
        boolean local = isLoopbackRemote(h)
            && com.agenthub.api.HttpBoundary.isLoopbackHost(h.getHeader("Host"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", cfg.lanAccess);
        out.put("ips", lanIps());
        // 端口用请求实际到达的本地端口（h.getLocalPort()），不读 cfg.serverPort：
        // 平台模式下 AgentHub 的 config/agenthub.yaml 里 server.port 还是独立运行时的 8321，
        // 但真正监听的是 platform.yaml 的 8317——读配置那个会给出一个没人监听的死端口。
        out.put("port", h.getLocalPort());
        // 前端拼手机地址要用：平台模式下界面在 /hub/ 下，不在根 /。
        out.put("pathPrefix", cfg.pathPrefix);
        // 密码闸状态对任何来源都说（只是「设没设」这一个布尔值，不泄露任何秘密）；
        // 设置时间只给本机看
        out.put("passSet", lanAuth.configured());
        if (local) out.put("passAt", lanAuth.updatedAt());
        if (local && lanAuth.configured()) out.put("passFile", cfg.dataDir.resolve("lan-pass.json").toString());
        if (local && cfg.lanAccess && !cfg.lanToken.isBlank()) {
            out.put("token", cfg.lanToken);
            out.put("tokenFile", cfg.dataDir.resolve("lan-token.txt").toString());
            out.put("tunnel", tunnelUrl());
        }
        if (local && !cfg.lanAccess) {
            out.put("howto", "config\\agenthub.yaml 加一条 network.lan-access: true 后重启服务，这里就会给出"
                + "手机可用的完整地址（令牌自动生成在 runtime\\data\\lan-token.txt）。");
        }
        return out;
    }

    /**
     * Cloudflare Quick Tunnel 的当前公网地址（第六十二批补）：从隧道进程写的日志里抓最新一条
     * trycloudflare URL。地址随隧道进程/电脑重启会变，卡里显示实时值——用户复制到的永远是能用的那个。
     * 路径是第六十二批的安装约定（无空格目录），文件不在/没有 URL 都如实回空，前端显示「隧道未启动」。
     *
     * <p>两条口径（第八十二批修，用户实报「手机地址打不开」）：
     * <ol>
     * <li><b>只认快速隧道的域名形态</b>：真实地址是至少两段词用连字符连着（xx-yy-zz.trycloudflare.com）。
     *     {@code api.trycloudflare.com} 这类单词域是 Cloudflare 自家的 API 地址，隧道<b>建不起来</b>时
     *     失败日志的错误信息里就有它——老正则把它当隧道地址抓走，卡里显示「隧道运行中」+ 一条
     *     根本不是隧道的地址，手机打开自然不通。要求带连字符后这类域天然被排除；</li>
     * <li><b>取最后一条而不是第一条</b>：日志是追加式的，隧道重启后新地址写在尾部——
     *     此前实现抓第一条，注释里「最新一条」从来没兑现过。</li>
     * </ol>
     */
    private static String tunnelUrl() {
        Path f = java.nio.file.Paths.get("D:\\ah_tools\\cloudflared\\tunnel.log");
        try {
            if (!Files.isRegularFile(f)) return "";
            // 用 ISO_8859_1 宽松读：cloudflared 的日志里可能混着非 UTF-8 字节（Windows 控制台输出），
            // 严格 UTF-8 解码会整份抛异常。要抓的 URL 是纯 ASCII，宽松解码不影响。
            String t = new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.ISO_8859_1);
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https://[a-z0-9]+(?:-[a-z0-9]+)+\\.trycloudflare\\.com").matcher(t);
            String url = "";
            while (m.find()) url = m.group();
            return url;
        } catch (Exception e) { return ""; }
    }

    /** 本机所有非回环 IPv4（局域网访问地址就从这里面挑一个）。
     *  Tailscale（第六十二批补，外网访问方案）的虚拟 IP 在 100.64.0.0/10（CGNAT 段）——
     *  Java 的 isSiteLocalAddress 不认这个段，单独加判定，工具箱卡才能给出 Tailscale 地址。
     *
     *  <p>排序（第八十二批修）：192.168.* / 10.* 这类常规私网排前，172.16/12 与 CGNAT 靠后——
     *  手机访问几乎总是走 192.168 的 WiFi 段；172.16/12 是 WSL/Hyper-V 虚拟交换机的常见落点
     *  （Java 的 isVirtual() 在 Windows 上认不出它们，实测 172.16.20.170 排到了真 WiFi 地址前面），
     *  手机在同一 WiFi 里根本连不上那串 IP。排序而不是过滤：172 段也可能是真网卡，放后面不误伤。 */
    private static List<String> lanIps() {
        List<String> common = new ArrayList<>(), other = new ArrayList<>();
        try {
            for (java.net.NetworkInterface ni : Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                for (java.net.InetAddress a : Collections.list(ni.getInetAddresses())) {
                    boolean v4 = a instanceof java.net.Inet4Address;
                    if (!v4 || !(a.isSiteLocalAddress() || isCgnat(a))) continue;
                    String ip = a.getHostAddress();
                    if (common.contains(ip) || other.contains(ip)) continue;
                    byte[] b = a.getAddress();
                    int b1 = b[1] & 0xFF;
                    boolean home = ((b[0] & 0xFF) == 192 && b1 == 168) || (b[0] & 0xFF) == 10;
                    (home ? common : other).add(ip);
                }
            }
        } catch (Exception ignored) { }
        common.addAll(other);
        return common;
    }

    /** 100.64.0.0/10（CGNAT 段）：Tailscale 等虚拟组网工具给设备分配的地址就落在这里。 */
    private static boolean isCgnat(java.net.InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xFF) >= 64 && (b[1] & 0xFF) <= 127;
    }

    /** 请求是不是从本机回环来的（令牌这类敏感值只发给本机来源）。 */
    private static boolean isLoopbackRemote(jakarta.servlet.http.HttpServletRequest h) {
        try {
            java.net.InetAddress a = java.net.InetAddress.getByName(h.getRemoteAddr());
            return a.isLoopbackAddress();
        } catch (Exception e) { return false; }
    }

    /** 探测：把一条登记的命令按参数列表拉起走 MCP 握手，报它给得出哪些工具。 */
    @PostMapping("/api/mcp/probe")
    Map<String, Object> mcpProbe(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        String command = strOrNull(body.get("command"));
        List<String> args = new ArrayList<>();
        if (body.get("args") instanceof List<?> l) for (Object o : l) args.add(String.valueOf(o));
        // name 给了＝按登记探测（界面上每条登记一颗钮）；直接给 command/args 也可以
        if (name != null) {
            Map<String, Object> reg = com.agenthub.cfg.McpManager.load(cfg).stream()
                .filter(s -> name.equals(s.get("name"))).findFirst().orElse(null);
            if (reg == null) return Map.of("error", "登记里没有这条：" + name);
            command = String.valueOf(reg.get("command"));
            args = (List<String>) reg.get("args");
        }
        Map<String, Object> r = com.agenthub.cfg.McpManager.probe(command, args);
        if (r.containsKey("error")) log.warn("mcp/probe {} → {}", name != null ? name : command, r.get("error"));
        else log.info("mcp/probe {} → {} 个工具（{}ms）", name != null ? name : command,
            ((List<?>) r.getOrDefault("tools", List.of())).size(), r.get("ms"));
        return r;
    }

    /**
     * 下发：把一条登记 upsert/移除 到勾选的目标 CLI 配置里（写入前备份、临时文件原子替换）。
     * 这是改用户 CLI 配置的动作——前端先列清单确认再发。
     */
    @PostMapping("/api/mcp/deploy")
    Map<String, Object> mcpDeploy(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        boolean remove = Boolean.TRUE.equals(body.get("remove"));
        if (name == null) return Map.of("error", "name 不能为空");
        List<String> targets = new ArrayList<>();
        if (body.get("targets") instanceof List<?> l) for (Object o : l) targets.add(String.valueOf(o));
        if (targets.isEmpty() && !remove) return Map.of("error", "至少勾一个下发目标");
        Map<String, Object> r = com.agenthub.cfg.McpManager.deploy(cfg, name, targets, remove);
        log.info("mcp/deploy {} → {}（{}）", name, targets, remove ? "移除" : "upsert");
        return r;
    }

    /**
     * 连接器页（第七批）：登记清单 + 各自运行时。运行时由 {@link com.agenthub.cfg.ConnectorHub}
     * 托管进程；这里只摆形状。「统一入口桥」的配置与各家 CLI 现状一并带上，页面不用再拼。
     */
    @GetMapping("/api/connectors")
    Map<String, Object> connectorsList() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> raw : com.agenthub.cfg.McpManager.load(cfg)) {
            String name = String.valueOf(raw.get("name"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("command", raw.get("command"));
            m.put("args", raw.get("args") instanceof List<?> l ? l : List.of());
            m.put("note", raw.get("note") == null ? "" : raw.get("note"));
            m.put("enabled", !Boolean.FALSE.equals(raw.get("enabled")));
            m.put("write", Boolean.TRUE.equals(raw.get("write")));
            m.put("env", raw.get("env") instanceof Map<?, ?> ? raw.get("env") : Map.of());
            if (raw.get("cwd") != null) m.put("cwd", raw.get("cwd"));
            m.put("system", com.agenthub.cfg.ConnectorHub.SYSTEM.equals(name));
            m.put("runtime", connectors.runtime(name));
            list.add(m);
        }
        Map<String, Object> reg = com.agenthub.cfg.McpManager.registry(cfg);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connectors", list);
        out.put("bridge", mcpConfig());
        out.put("targets", reg.get("targets"));
        out.put("regFile", reg.get("regFile"));
        return out;
    }

    /**
     * 登记/更新一条连接器（连接器页）。args 一行一个、env 是 KEY→VALUE；
     * 「允许写工具」默认关（只放行声明只读的工具），「启用」默认开。
     * 保存后旧进程立刻停掉，新命令后台起来读工具——不留「界面写的是新命令、跑的还是旧进程」。
     */
    @PostMapping("/api/connectors/save")
    Map<String, Object> connectorSave(@RequestBody Map<String, Object> body) {
        String oldName = strOrNull(body.get("oldName"));
        String name = strOrNull(body.get("name"));
        if (com.agenthub.cfg.ConnectorHub.SYSTEM.equals(name) || com.agenthub.cfg.ConnectorHub.SYSTEM.equals(oldName))
            return Map.of("error", "「" + com.agenthub.cfg.ConnectorHub.SYSTEM + "」是平台内置的统一入口桥，不在这里改（工具箱 → MCP 接入卡里看它的配置）");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.put("command", body.get("command"));
        List<String> args = new ArrayList<>();
        if (body.get("args") instanceof List<?> l) for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) args.add(String.valueOf(o));
        fields.put("args", args);
        fields.put("note", strOrNull(body.get("note")) == null ? "" : strOrNull(body.get("note")));
        fields.put("enabled", !Boolean.FALSE.equals(body.get("enabled")));
        fields.put("write", Boolean.TRUE.equals(body.get("write")));
        if (body.get("env") instanceof Map<?, ?> em) {
            Map<String, String> env = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : em.entrySet()) {
                String k = String.valueOf(en.getKey()).strip();
                if (!k.matches("[A-Za-z_][A-Za-z0-9_]*"))
                    return Map.of("error", "环境变量名不合法：" + k + "（只认字母/数字/下划线，且不以数字开头）");
                env.put(k, en.getValue() == null ? "" : String.valueOf(en.getValue()));
            }
            if (!env.isEmpty()) fields.put("env", env);
        }
        String cwd = strOrNull(body.get("cwd"));
        if (cwd != null) fields.put("cwd", cwd);
        Map<String, Object> r = com.agenthub.cfg.McpManager.saveRaw(cfg, oldName, fields);
        if (r.containsKey("error")) return r;
        String key = oldName == null || oldName.isBlank() ? name : oldName;
        connectors.stop(key);
        if (Boolean.TRUE.equals(fields.get("enabled"))) connectors.startAsync(name);
        log.info("连接器保存 {}（enabled={} write={}）", name, fields.get("enabled"), fields.get("write"));
        return Map.of("ok", true, "runtime", connectors.runtime(name));
    }

    /** 删除一条连接器登记（先停进程；统一入口桥不许删）。 */
    @PostMapping("/api/connectors/remove")
    Map<String, Object> connectorRemove(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        if (com.agenthub.cfg.ConnectorHub.SYSTEM.equals(name))
            return Map.of("error", "「" + com.agenthub.cfg.ConnectorHub.SYSTEM + "」是平台内置的统一入口桥，不能删");
        connectors.stop(name);
        return com.agenthub.cfg.McpManager.remove(cfg, name);
    }

    /** 启动/复用一条连接器并刷新工具清单（页面「启动并读工具」「刷新工具」同一口）。 */
    @PostMapping("/api/connectors/start")
    Map<String, Object> connectorStart(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        return connectors.start(name);
    }

    /** 停一条连接器进程（工具目录保留，下次调用再起）。 */
    @PostMapping("/api/connectors/stop")
    Map<String, Object> connectorStop(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        return connectors.stop(name);
    }

    /**
     * 统一入口的工具清单（给 deploy/mcp/agenthub-mcp.mjs 桥用）。
     * 工具名已带连接器前缀；「只读」策略下写工具在这里就不出现。
     */
    @GetMapping("/api/connectors/tools")
    Map<String, Object> connectorTools() {
        return connectors.bridgeTools();
    }

    /**
     * 连接器市场：目录（config/connector-catalog.yaml）+ 本机 Claude Code / Qoder / ZCode 里
     * 已配的 stdio server。env 的值不下发到浏览器，只有键名与个数。
     */
    @GetMapping("/api/connectors/catalog")
    Map<String, Object> connectorCatalog() {
        return connectors.market();
    }

    /** 一键添加目录里的一条（命令、参数、env 都由服务端从目录读，页面只报名字）。 */
    @PostMapping("/api/connectors/add-preset")
    Map<String, Object> connectorAddPreset(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        return connectors.addPreset(name);
    }

    /** 把本机某家 CLI 配置里的一条 stdio server 原样搬进平台（凭据由服务端读配置落表，不经过浏览器）。 */
    @PostMapping("/api/connectors/add-local")
    Map<String, Object> connectorAddLocal(@RequestBody Map<String, Object> body) {
        String source = strOrNull(body.get("source"));
        String name = strOrNull(body.get("name"));
        if (source == null || name == null) return Map.of("error", "source / name 都不能为空");
        return connectors.addLocal(source, name);
    }

    /** 统一入口转发一次工具调用（桥只转发，策略/进程/审计都在平台）。 */
    @PostMapping("/api/connectors/call")
    @SuppressWarnings("unchecked")
    Map<String, Object> connectorCall(@RequestBody Map<String, Object> body) {
        String name = strOrNull(body.get("name"));
        if (name == null) return Map.of("error", "name 不能为空");
        Map<String, Object> args = body.get("arguments") instanceof Map<?, ?> m
            ? (Map<String, Object>) m : Map.of();
        return connectors.call(name, args);
    }

    /**
     * 文件树里点开一个文件看「还没提交的改动」。基线是它所在仓库已提交的那一份（git HEAD / svn BASE），
     * 不是某条任务的改前——文件树问的是「你现在磁盘上还有什么没提交」，与任务交付物是两件事。
     * 返回形状跟 /api/tasks/{id}/files/full 对齐，前端那个全文对比弹层可以直接复用。
     */
    @GetMapping("/api/fs/diff")
    Map<String, Object> fsDiff(@RequestParam String path) {
        String refused = diffRefuse(path);
        if (refused != null) return Map.of("error", refused, "path", path);
        Git.FileDiff d = Git.diffOf(path);
        if (d == null) return Map.of("error", "这个文件路径读不出来：" + path, "path", path);
        return diffJson(d);
    }

    /**
     * 单文件的未提交改动行号（第七十五批）：给编辑器逐行刷底色用，是 {@code /api/fs/diff} 的轻量兄弟。
     *
     * <p>只要行号段，不要两栏正文——省掉取改前正文那一路进程（git show / svn cat），
     * 并复用 {@link Git#diffOf} 现成的 30 秒结果缓存与围栏：编辑器每开一页、每存一次盘问一遍都不贵。
     *
     * <p>{@code ranges} 按<b>当前文件</b>的行号给三类段：{@code a}＝纯新增、{@code m}＝有删有增的修改、
     * {@code d}＝纯删除的边界行（删掉的内容落在这一行的上方，界面画一道红杠）。
     * 不在仓库／未纳管／二进制都如实声明，前端拿到就什么也不画。
     */
    @GetMapping("/api/fs/diff-lines")
    Map<String, Object> fsDiffLines(@RequestParam String path) {
        // jar 伪路径没有「盘上文件 vs 已提交版本」这一说，直接按不在仓库回，不起任何进程
        if (path != null && path.contains("!/")) return Map.of("path", path, "inRepo", false);
        String refused = diffRefuse(path);
        if (refused != null) return Map.of("error", refused, "path", path);
        Git.FileDiff d = Git.diffOf(path);
        if (d == null) return Map.of("error", "这个文件路径读不出来：" + path, "path", path);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        if (d.repo() == null) { m.put("inRepo", false); return m; }
        m.put("inRepo", true);
        m.put("kind", d.kind() == Git.Kind.SVN ? "svn" : "git");
        m.put("status", d.status());
        if (d.untracked()) { m.put("untracked", true); return m; }
        if (d.binary()) { m.put("binary", true); return m; }
        List<Map<String, Object>> ranges = new ArrayList<>();
        List<PatchView.File> fs = PatchView.parse(d.patch() == null || d.patch().isEmpty()
            ? List.of() : Arrays.asList(d.patch().replace("\r\n", "\n").split("\n", -1)));
        if (!fs.isEmpty()) changeRanges(fs.get(0), ranges);
        m.put("ranges", ranges);
        return m;
    }

    /**
     * unified diff 的块 → 编辑器行号段。连续的增行并成一段；一段里既有删又有增按「修改」算；
     * 纯删除没有对应的现存行，边界落在其后第一行上下文（后面没有就用其前一行的行号），只标一行。
     */
    static void changeRanges(PatchView.File f, List<Map<String, Object>> out) {
        for (PatchView.Hunk h : f.hunks()) {
            List<PatchView.Line> ls = h.lines();
            int i = 0;
            while (i < ls.size()) {
                String k0 = ls.get(i).kind();
                if (!"add".equals(k0) && !"del".equals(k0)) { i++; continue; }
                int j = i;
                boolean hasDel = false;
                List<Integer> addNos = new ArrayList<>();
                while (j < ls.size()) {
                    String k = ls.get(j).kind();
                    if ("add".equals(k)) { if (ls.get(j).newNo() != null) addNos.add(ls.get(j).newNo()); }
                    else if ("del".equals(k)) hasDel = true;
                    else break;
                    j++;
                }
                if (!addNos.isEmpty()) {
                    String ty = hasDel ? "m" : "a";
                    int from = -1, prev = -1;
                    for (int no : addNos) {
                        if (no != prev + 1) { if (prev > 0) out.add(rangeSeg(from, prev, ty)); from = no; }
                        prev = no;
                    }
                    if (prev > 0) out.add(rangeSeg(from, prev, ty));
                } else {
                    Integer pos = j < ls.size() ? ls.get(j).newNo() : null;
                    if (pos == null || pos <= 0) {
                        for (int b = i - 1; b >= 0; b--) {
                            Integer n = ls.get(b).newNo();
                            if (n != null && n > 0) { pos = n; break; }
                        }
                    }
                    if (pos != null && pos > 0) out.add(rangeSeg(pos, pos, "d"));
                }
                i = j;
            }
        }
    }

    private static Map<String, Object> rangeSeg(int from, int to, String type) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("from", from);
        r.put("to", to);
        r.put("type", type);
        return r;
    }

    private String diffRefuse(String path) {
        try {
            Path p = Path.of(path).toAbsolutePath().normalize();
            return com.agenthub.workspace.FsBrowser.refuseAbs(p, readFences(), false);
        } catch (Exception e) {
            return "这个文件路径不合法：" + e.getMessage();
        }
    }

    /**
     * 全文对比里「这一段取左边／取右边」那颗按钮的落盘（{@code /api/fs/save} 的按段替换版）。
     *
     * <p>为什么不图省事让前端把整份正文按对比表重建一遍再交出去（前端那样做代码最少）：对比表里<b>改动之外</b>
     * 的每一行都是从版本库或 patch 读的，不是从盘上读的。盘上这一份在你看对比这段时间里被别处动过时，
     * 整份重建会把那些动过的行按对比表抄平——用户点的是「这一段」，丢的是别处的改动。所以前端只交
     * 「盘上第几行到第几行＋那一段现在该是什么＋换成什么」，正文由这里现读盘上那一份、逐行核过那一段，再就地替换。
     *
     * <p>四道拒绝，每一道都比「先写下去再说」安全：
     * <ol>
     *   <li>盘上那一段与界面画的这一栏逐行不等＝这一段已经不在你以为的那几个行号上（文件在别处动过、
     *       或两侧行号早就岔开），一个字节都不写，并把第一处不同念出来；</li>
     *   <li>那一段本来就等于要换成的内容＝白写（比如未提交对比里「取右边」，右边那栏本来就是磁盘），直说没写；</li>
     *   <li>超过界面读取上限的那一份只有开头一段，按段替换会把后头截掉，拒写；</li>
     *   <li>围栏、编码、BOM、行尾、非版本库文件的写前备份、同目录临时文件＋原子替换，全部走
     *       {@link FsBrowser#save} 那几道现成的门——这个口不另立一套写盘，也不减任何一道。</li>
     * </ol>
     *
     * <p>{@code from}/{@code to} 是盘上那份的 1 基闭区间；{@code to == from - 1} 表示那一段在盘上还不存在
     * （纯插入，把 {@code newLines} 插在 {@code from} 那一行前面）。结尾有没有换行按盘上那份判，不猜。
     */
    @PostMapping("/api/fs/diff/apply")
    Map<String, Object> fsDiffApply(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) return Map.of("error", "请求体是空的：这一段要写盘得给 path、from、to、oldLines、newLines。");
        String path = strOrNull(body.get("path"));
        if (path == null) return Map.of("error", "path（写到哪一份文件）不能为空");
        Integer from = intOrNull(body.get("from")), to = intOrNull(body.get("to"));
        if (from == null || to == null) return Map.of("error", "from / to（盘上被替换的那一段行号，1 基）缺不得");
        if (from < 1 || to < from - 1) {
            return Map.of("error", "行号区间不合法：from=" + from + "、to=" + to
                + "。要的是 1 基闭区间（from 到 to），纯插入时 to＝from−1。");
        }
        LinesRead oldRead = rawLines(body.get("oldLines"), "oldLines");
        LinesRead newRead = rawLines(body.get("newLines"), "newLines");
        if (oldRead.bad()) return Map.of("error", oldRead.error());
        if (newRead.bad()) return Map.of("error", newRead.error());
        List<String> oldLines = oldRead.lines(), newLines = newRead.lines();
        if (oldLines.size() != to - from + 1) {
            return Map.of("error", "这一段的行数对不上：说好的区间是第 " + from + " 到 " + to + " 行（"
                + (to - from + 1) + " 行），带来的「现在该是什么」是 " + oldLines.size() + " 行。区间没动，一个字都没写。");
        }
        Map<String, Object> d = fs.read(path, readFences());
        if (d.get("error") != null) {
            return Map.of("error", "盘上这一份读不出来，没写任何东西：" + d.get("error"));
        }
        if (Boolean.TRUE.equals(d.get("truncated"))) {
            return Map.of("error", "这个文件超过界面读取上限，刚读到的只有开头一段，按段替换会把后头丢掉——"
                + "所以这一段不在界面里写。要改它请用系统编辑器（路径在这一行的悬停里）。");
        }
        Object mt = d.get("mtime");
        if (!(mt instanceof Number)) {
            return Map.of("error", "读不到这个文件的修改时间（" + d.getOrDefault("mtimeNote", "没说明原因")
                + "）。写口要拿它确认「我刚读的和我刚写的之间没人动过」，所以这一步没有写任何东西。");
        }
        String content = String.valueOf(d.getOrDefault("content", ""));
        List<String> disk = splitLines(content);
        if (to > disk.size()) {
            return Map.of("error", "盘上这一份只有 " + disk.size() + " 行，" + segWhere(from, to)
                + "已经超出它的行数了——这一段在你看对比的这段时间里被动过。一个字都没写。");
        }
        List<String> seg = disk.subList(from - 1, to);
        for (int i = 0; i < seg.size(); i++) {
            if (!seg.get(i).equals(oldLines.get(i))) {
                return Map.of("error", "盘上第 " + (from + i) + " 行和界面这一栏对不上，所以没有写任何东西："
                    + "界面是「" + clip(oldLines.get(i), 120) + "」，盘上是「" + clip(seg.get(i), 120) + "」。"
                    + "这一段已经不在你以为的行号上了——关掉这页重新打开一次，让它按盘上现在的样子再比一遍。");
            }
        }
        if (seg.equals(newLines)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("noop", true);
            m.put("note", "盘上" + segWhere(from, to) + "本来就已经是这一栏的样子（" + newLines.size() + " 行），"
                + "写下去只是把同样的内容再抄一遍、还把修改时间挪了，所以没有写任何东西。");
            log.info("fs/diff/apply {} 第 {}-{} 行 → 无变化，跳过写盘", path, from, to);
            return m;
        }
        List<String> outLines = new ArrayList<>(disk.subList(0, from - 1));
        outLines.addAll(newLines);
        outLines.addAll(disk.subList(to, disk.size()));
        String text = String.join("\n", outLines) + (content.endsWith("\n") && !outLines.isEmpty() ? "\n" : "");
        Map<String, Object> r = fs.save(path, text, ((Number) mt).longValue(), false,
            strOrNull(body.get("workspace")), readFences(), cfg.dataDir.resolve("backups"));
        if (r.containsKey("error")) {
            log.warn("fs/diff/apply {} 第 {}-{} 行 → {}", path, from, to, r.get("error"));
            return r;
        }
        com.agenthub.workspace.FsBrowser.afterDiskWrite(savedPath(r, path), false);
        r.put("from", from);
        r.put("to", to);
        r.put("lines", newLines.size());
        r.put("note", segDone(from, to, newLines.size()) + " · " + r.getOrDefault("note", ""));
        log.info("fs/diff/apply {} 第 {}-{} 行 → 换成 {} 行（{} · 行尾 {}）", path, from, to, newLines.size(),
            r.get("charset"), r.get("eol"));
        return r;
    }

    /** 落点的中文说法：区间为空（＝在这一行前面插一段）说「第 N 行前面」，其余说「第 X 到 Y 行」。
     *  「第 3 到 2 行」这种写法人读了只会以为程序算错了，而这正是纯插入时 from/to 的真实形态。 */
    private static String segWhere(int from, int to) {
        return to >= from ? "第 " + from + " 到 " + to + " 行" : "第 " + from + " 行前面";
    }

    /** 写完这一句怎么说：换内容／插一段／删一段三种各有各的说法，都带上盘上的落点，不让人去猜行数。 */
    private static String segDone(int from, int to, int newCount) {
        if (newCount == 0) return "已删掉盘上" + segWhere(from, to) + "（这一段现在一行不留）";
        if (to < from) return "已在盘上" + segWhere(from, to) + "插入 " + newCount + " 行";
        return "已把盘上" + segWhere(from, to) + "换成这一栏（现在 " + newCount + " 行）";
    }

    /** 按段替换里的一个行号；非整数、缺失都回 null（调用方把「没有」说清，不按 0 猜）。 */
    private static Integer intOrNull(Object o) {
        if (o instanceof Number n) return n.intValue();
        String s = strOrNull(o);
        if (s == null) return null;
        try { return Integer.valueOf(s); } catch (NumberFormatException e) { return null; }
    }

    /** oldLines / newLines 读出来的结果：读对了给正文，读不对给一句中文。分开是因为「一段一行都没有」是合法值，
     *  不能拿空列表兼作「没读到」——那会把「这一段是纯删除」读成「前端没发正文」，反过来也一样。 */
    private record LinesRead(List<String> lines, String error) {
        boolean bad() { return error != null; }
    }

    /**
     * oldLines / newLines 的原样读取：<b>一行都不 trim、一行都不丢</b>——{@link #strListOrEmpty} 会把空行删掉，
     * 而「空行」在这里是一行正文（少了它就是把文件里一个空行悄悄吃掉）。带进 \r 或 \n 的项直接判非法：
     * 那说明前端把多行当成一行发过来了，段边界就不成立了。
     */
    private static LinesRead rawLines(Object o, String key) {
        if (o == null) return new LinesRead(null, key + " 缺不得（那是这一段的正文，空数组＝这一段一行都没有）");
        if (!(o instanceof List<?> l)) {
            return new LinesRead(null, key + " 必须是字符串数组（一行一个），这次发的是 " + o.getClass().getSimpleName());
        }
        List<String> out = new ArrayList<>();
        for (Object x : l) {
            if (x == null) {
                return new LinesRead(null, key + " 里有一项是 null：那一行界面没画出来，不能当空行写进文件");
            }
            String s = String.valueOf(x);
            if (s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
                return new LinesRead(null, key + " 里有一项带着换行符（" + clip(s, 60) + "）：那不是一个合法的段边界");
            }
            out.add(s);
        }
        return new LinesRead(out, null);
    }

    /**
     * 目录树里 pom.xml 那一行的「跑 Maven」——先看工具链（只读，一个字节都不写）：
     * 这台电脑上会拿哪一把 mvn、哪一把 JDK，以及可跑的目标白名单。
     * 用的是<b>系统环境</b>（见 {@link Maven}）：PATH 上的 mvn + 系统 JAVA_HOME，与用户在终端里敲 mvn 是同一套；
     * 不碰平台自带的那份 maven / JDK——那套是为平台自己跑在 21 上准备的，拿它编译老工程只会多出一堆离题的报错。
     * settings.xml 平台不指定，交给 maven 用自己默认的 ~/.m2/settings.xml。缺什么就把「怎么补」写进 note，不空着。
     */
    @GetMapping("/api/mvn/info")
    Map<String, Object> mvnInfo(@RequestParam String path) {
        Maven.Info i = Maven.info(path, cfg.buildTimeoutSec);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", i.mvn() != null && i.mvn().path() != null
            && i.javaHome() != null && i.javaHome().path() != null);
        m.put("pom", i.pom());
        m.put("projectDir", i.projectDir());
        m.put("mvn", toolJson(i.mvn()));
        m.put("javaHome", toolJson(i.javaHome()));
        m.put("invoke", i.mvn() != null && i.mvn().path() != null && i.pom() != null
            ? Maven.invoke(i.mvn(), java.nio.file.Path.of(i.pom())) : List.of());
        m.put("hasJavac", i.hasJavac());
        m.put("note", i.note());
        m.put("timeoutSec", i.timeoutSec());
        List<Map<String, Object>> gs = new ArrayList<>();
        for (Maven.Goal g : i.goals()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", g.id());
            one.put("label", g.label());
            one.put("desc", g.desc());
            gs.add(one);
        }
        m.put("goals", gs);
        log.info("mvn/info {} → mvn={} jdk={}", i.pom(),
            i.mvn() == null ? null : i.mvn().path(), i.javaHome() == null ? null : i.javaHome().path());
        return m;
    }

    private static Map<String, Object> toolJson(Maven.Tool t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", t == null ? null : t.path());
        m.put("source", t == null ? null : t.source());
        return m;
    }

    /**
     * 真的跑一次。这一层<b>会写盘</b>：Maven 往工程的 target/ 和本地仓库 ~/.m2 里写，所以只在用户点「执行」时进来。
     * 目标只认白名单（clean/compile/package/install…），路径必须叫 pom.xml——这个端点不是「随便跑条命令」的口子。
     * 回执原样带回命令、输出、退出码、耗时：平台不改写、不重试，失败原因就在原话里。
     */
    @PostMapping("/api/mvn/run")
    Map<String, Object> mvnRun(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null) return Map.of("ok", false, "note", "请求体是空的：至少要给 path 与 goals。");
        String path = strOrNull(body.get("path"));
        List<String> goals = new ArrayList<>();
        if (body.get("goals") instanceof List<?> l) {
            for (Object o : l) if (o != null && strOrNull(o) != null) goals.add(strOrNull(o));
        }
        boolean skipTests = Boolean.parseBoolean(String.valueOf(body.getOrDefault("skipTests", "false")));
        String jdk = strOrNull(body.get("javaHome"));
        String runId = strOrNull(body.get("runId"));
        Maven.Run r = Maven.run(path, goals, skipTests, jdk, runId, cfg.buildTimeoutSec);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", r.ok());
        m.put("canceled", r.canceled());
        m.put("timeout", r.timeout());
        m.put("exit", r.exit());
        m.put("command", r.command());
        m.put("out", r.out());
        m.put("err", r.err());
        m.put("ms", r.ms());
        m.put("note", r.note());
        log.info("mvn/run {} [{}]{} → ok={} exit={} {}ms{}", path, String.join(" ", goals),
            skipTests ? "（跳过测试）" : "", r.ok(), r.exit(), r.ms(),
            r.timeout() ? " · 超时" : r.canceled() ? " · 用户取消" : "");
        return m;
    }

    /** 取消一次正在跑的 mvn：整棵进程树收掉（mvn.cmd 是 cmd.exe 包的，只杀包装层会留下真在跑的 java）。 */
    @PostMapping("/api/mvn/cancel")
    Map<String, Object> mvnCancel(@RequestBody(required = false) Map<String, Object> body) {
        String runId = body == null ? null : strOrNull(body.get("runId"));
        String note = Maven.cancel(runId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("note", note);
        log.info("mvn/cancel {} → {}", runId, note);
        return m;
    }

    /**
     * 历史小弹屏里点一条记录：这次提交改了哪些文件（只读）。
     * files 为空时 note 说清是「空提交 / 合并提交」还是「版本号不合法」——界面原话念出来，不摆一张空表。
     */
    @GetMapping("/api/vcs/commit")
    Map<String, Object> vcsCommit(@RequestParam(required = false) String path,
                                  @RequestParam(required = false) String rev) {
        Git.CommitDetail c = Git.commitOf(path, rev);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", c.repo() != null && !c.files().isEmpty());
        m.put("repo", c.repo());
        m.put("repoName", c.repo() == null ? null : repoName(c.repo()));
        m.put("kind", c.kind() == null ? null : (c.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("target", c.target());
        m.put("rev", c.rev());
        m.put("author", c.author());
        m.put("when", c.when());
        m.put("subject", c.subject());
        List<Map<String, Object>> files = new ArrayList<>();
        for (Git.CommitFile f : c.files()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("rel", f.rel());
            fm.put("abs", f.abs());
            if (f.oldRel() != null) fm.put("oldRel", f.oldRel());
            fm.put("status", f.status());
            // 数不出来（svn、二进制）就不放这两个键：放 0 会被界面显示成「一行都没改」
            if (f.adds() != null) fm.put("adds", f.adds());
            if (f.dels() != null) fm.put("dels", f.dels());
            if (f.binary()) fm.put("binary", true);
            files.add(fm);
        }
        m.put("files", files);
        if (c.note() != null) m.put("note", c.note());
        log.info("vcs/commit {} rev={} → {} 个文件{}", path, rev, files.size(),
            c.note() == null ? "" : " · " + c.note());
        return m;
    }

    /** 这次提交里单个文件的两栏对比：形状与 /api/fs/diff 一致，界面复用同一个全文对比弹层。只读。
     *  {@code from} 非空＝累计口径：左＝from 这次提交之前那一版，右＝rev 这一版（跨提交文件汇总点进来走这一支）；
     *  不传时与原来完全一致（看单次提交）。 */
    /**
     * 单文件的历史版本对比。{@code from} 为空＝看单次提交（左＝上一版）；{@code from} 给了＝区间对比，
     * {@code exact=true} 时左端就是 from 版本身（「任意两版」精确对比，第六十批），否则左端是 from 的
     * 上一版（跨提交汇总的累计口径，原语义不变）。
     */
    @GetMapping("/api/vcs/commit/diff")
    Map<String, Object> vcsCommitDiff(@RequestParam String path, @RequestParam String rev,
                                      @RequestParam(required = false) String from,
                                      @RequestParam(defaultValue = "false") boolean exact) {
        String refused = diffRefuse(path);
        if (refused != null) return Map.of("error", refused, "path", path);
        boolean hasFrom = from != null && !from.isBlank();
        Git.FileDiff d = Git.commitDiffOf(path, rev, from, exact);
        if (d == null) return Map.of("error", "这个文件路径读不出来：" + path, "path", path);
        Map<String, Object> m = diffJson(d, true);
        m.put("rev", rev);
        if (hasFrom) m.put("from", from);
        if (hasFrom && exact) m.put("pair", true);
        if (m.containsKey("error")) log.warn("vcs/commit/diff {} @{}{}{} → {}", path, rev,
            hasFrom ? " 起点 " + from : "", exact && hasFrom ? "（精确两版）" : "", m.get("error"));
        else log.info("vcs/commit/diff {} @{}{}{} → {} 行改前 / {} 行改后", path, rev,
            hasFrom ? " 起点 " + from : "", exact && hasFrom ? "（精确两版）" : "",
            m.get("beforeLines"), m.get("afterLines"));
        return m;
    }

    /** 单文件对比的 JSON 形状：文件树「未提交对比」与「某次提交里的对比」共用这一份。 */
    private Map<String, Object> diffJson(Git.FileDiff d) {
        return diffJson(d, false);
    }

    /** commitView＝这次对比的两边都是历史版本（不是「和已提交版本比」，也不是「任务改前/改后」），说法跟着换。 */
    private Map<String, Object> diffJson(Git.FileDiff d, boolean commitView) {
        String path = d.path();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("repo", d.repo());
        m.put("repoKind", d.kind() == null ? null : (d.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("repoName", d.repo() == null ? null
            : (Path.of(d.repo()).getFileName() == null ? d.repo() : Path.of(d.repo()).getFileName().toString()));
        m.put("rel", d.rel());
        m.put("status", d.status());
        m.put("untracked", d.untracked());
        m.put("binary", d.binary());
        m.put("baseline", d.baseline());
        m.put("beforeSource", d.beforeSource());
        if (!d.notes().isEmpty()) m.put("notes", d.notes());
        if (d.repo() == null) {
            m.put("error", d.notes().isEmpty()
                ? "这个文件不在 git / svn 版本库里，没有已提交版本可比。" : String.join("；", d.notes()));
            return m;
        }
        List<PatchView.File> fs = PatchView.parse(d.patch() == null || d.patch().isEmpty() ? List.of()
            : Arrays.asList(d.patch().replace("\r\n", "\n").split("\n", -1)));
        if (fs.isEmpty()) {
            m.put("note", d.binary() ? "这是二进制文件，diff 装不下正文；请在该仓库里自己看。"
                : d.untracked() ? "这个新文件是空的，没有内容可看。"
                : commitView ? "这次提交里这个文件没有正文改动（可能只是权限/属性改动，或它是一次合并提交）。"
                : "这个文件和已提交版本一致，没有可看的改动。");
            return m;
        }
        PatchView.File f = fs.get(0);
        m.put("kind", f.kind());
        m.put("oldPath", f.oldPath());
        m.put("adds", f.adds());
        m.put("dels", f.dels());
        m.put("hunks", hunksJson(f));
        List<String> before;
        if (f.emptyBefore()) {
            before = List.of();
            if (d.beforeSource() == null) m.put("beforeSource",
                commitView ? "这次提交新建了这份文件，上一版里没有它" : "工作目录里的新文件，版本库里还没有它");
        } else if (d.before() == null) {
            m.put("note", commitView ? "取不到这份文件在上一版里的正文，只能看下面的改动块对比。"
                : "取不到这份文件在已提交版本里的正文，只能看下面的改动块对比。");
            return m;
        } else {
            before = splitLines(d.before());
        }
        PatchView.Full full = PatchView.compare(before, f);
        if (full.rows().isEmpty()) {
            m.put("note", "这份文件超过全文对比上限 " + UiLimits.diffMaxLabel()
                + "，两栏读不动；请退回上面的改动块对比，那份是完整的。"
                + "（上限写在 config/agenthub.yaml 的 ui.full-diff-max-lines，改成 0 就是不限。）");
            m.put("beforeLines", before.size());
            return m;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (PatchView.Row r : full.rows()) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("kind", r.kind());
            putSide(rm, "o", r.old());
            putSide(rm, "n", r.nw());
            rows.add(rm);
        }
        m.put("rows", rows);
        m.put("beforeLines", before.size());
        m.put("afterLines", full.after().size());
        m.put("contextMismatch", full.mismatch());
        if (full.mismatch() > 0) {
            m.put("note", "patch 里有 " + full.mismatch() + " 行上下文和已提交版本的正文对不上——"
                + "这个仓库在工作期间被别处改过。左栏按 patch 自己记的那一行显示。");
        }
        log.info("文件对比 {}（{} {}，状态 {}）：{} 行改前 / {} 行改后", d.path(),
            d.kind() == Git.Kind.SVN ? "svn" : "git", d.repo(), d.status(), before.size(), full.after().size());
        return m;
    }

    /**
     * 提交弹窗打开时的预检：按归属仓库分组，每组带回仓库事实（分支/上游/远端/领先落后）
     * 和每个文件的逐条状态（要先加入 VCS、可以提交、这一步轮不到）。
     * 这一步只读，一个字节都不写——用户看完分组再决定点哪一步。
     */
    @PostMapping("/api/vcs/plan")
    Map<String, Object> vcsPlan(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Object rawRepos = body == null ? null : body.get("repos");
        List<?> paths = rawPaths instanceof List<?> l ? l : List.of();
        List<?> reps = rawRepos instanceof List<?> l ? l : List.of();
        if (paths.isEmpty() && reps.isEmpty()) {
            return Map.of("ok", false, "error", "没有勾选任何文件，也没有给出仓库。");
        }
        if (paths.size() > 500) return Map.of("ok", false, "error", "一次最多 500 个文件，请分批。");
        Grouped g = paths.isEmpty()
            ? new Grouped(new LinkedHashMap<>(), new ArrayList<>()) : groupByRepo(paths);
        Map<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>(g.byRepo());
        List<Map<String, Object>> skipped = new ArrayList<>(g.skipped());
        // 仓库也可以单独给（「只提交了没推送」那条路）：没有文件可勾时仍然要能看到哪个仓库领先几个提交。
        for (Object o : reps) addRepoRoot(byRepo, skipped, o);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, LinkedHashSet<String>> e : byRepo.entrySet()) {
            List<String> rels = new ArrayList<>(e.getValue());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("repo", e.getKey());
            one.put("repoName", repoName(e.getKey()));
            Git.RepoInfo i = Git.info(e.getKey());
            one.put("kind", i.kind() == null ? null : (i.kind() == Git.Kind.SVN ? "svn" : "git"));
            one.put("info", infoJson(i));
            List<Map<String, Object>> files = new ArrayList<>();
            if (!rels.isEmpty()) for (Git.PathState p : Git.inspectPaths(e.getKey(), rels)) files.add(stateJson(p));
            one.put("files", files);
            groups.add(one);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", !groups.isEmpty());
        m.put("groups", groups);
        m.put("skipped", skipped);
        if (groups.isEmpty() && skipped.isEmpty()) m.put("error", "没有勾选任何文件，也没有给出仓库。");
        log.info("提交预检：{} 个仓库（其中 {} 个只按仓库问）、{} 个轮不到的路径",
            groups.size(), reps.size(), skipped.size());
        return m;
    }

    /**
     * 把「仓库根」这一种入参收进分组表：只认真的落在 git / svn 仓库根上的目录。
     * 这一条给「只提交了、还没推送」补推用——那条路没有文件可勾，不能再拿相对路径套一遍。
     */
    private void addRepoRoot(Map<String, LinkedHashSet<String>> byRepo, List<Map<String, Object>> skipped,
                             Object raw) {
        String p = raw == null ? "" : String.valueOf(raw).trim();
        if (p.isEmpty()) return;
        Path abs;
        try { abs = Path.of(p).toAbsolutePath().normalize(); }
        catch (Exception e) { skipped.add(Map.of("path", p, "reason", "路径不合法")); return; }
        if (!Files.isDirectory(abs)) {
            skipped.add(Map.of("path", p, "reason", "目录不存在或不是目录"));
            return;
        }
        if (Git.kindOf(abs.toString()) == null) {
            skipped.add(Map.of("path", p, "reason", "不是 git / svn 仓库根（子目录不算，请输入仓库根）"));
            return;
        }
        String secret = secretInRepo(abs);
        if (secret != null) { skipped.add(Map.of("path", p, "reason", secret)); return; }
        byRepo.computeIfAbsent(abs.toString(), x -> new LinkedHashSet<>());
    }

    /**
     * 「加入 VCS」这一步：只把勾选里还没纳入版本管理的文件登记进 git/svn（本地 {@code git add} / {@code svn add --parents}），
     * 不提交、不推送、不改忽略规则。这是用户点出来的一步，平台不再在提交时偷偷替他 add。
     */
    @PostMapping("/api/vcs/add")
    Map<String, Object> vcsAdd(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Map<String, Object> bad = pathsError(rawPaths);
        if (bad != null) return bad;
        Grouped g = groupByRepo((List<?>) rawPaths);
        if (g.byRepo().isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "勾选的文件没有一个落在 git / svn 仓库里，没有可加入版本管理的。");
            m.put("skipped", g.skipped());
            return m;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        int done = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : g.byRepo().entrySet()) {
            Git.VcsOp r = Git.add(e.getKey(), new ArrayList<>(e.getValue()));
            ops.add(opJson(r));
            done += r.done().size();
        }
        Git.dropStatusCache();      // 未跟踪 → 新增，目录树的颜色要重问
        return opEnvelope(ops, done, g.skipped(), "加入版本管理");
    }

    /**
     * 提交勾选的文件。按文件所属仓库分组，每个仓库跑一次 commit，互相不影响。
     * <b>只提交「已经在版本管理里、且相对已提交版本有改动」的那些</b>：还没加入 VCS 的文件不会被顺手 add，
     * 逐条列在 blocked 里说明为什么（那是「加入 VCS」那一步的事）。
     * 这一步不 push（推送是下一步、另一个按钮），也不改 user.name/email——身份没配就把命令原话交回去。
     * 提交说明必填，空说明不能提交。
     */
    @PostMapping("/api/vcs/commit")
    Map<String, Object> vcsCommit(@RequestBody(required = false) Map<String, Object> body) {
        Object rawMsg = body == null ? null : body.get("message");
        String msg = rawMsg == null ? "" : String.valueOf(rawMsg).trim();
        if (msg.isEmpty()) return Map.of("ok", false, "error", "提交说明不能为空：写清这次提交了什么再点确认。");
        if (msg.length() > 4000) return Map.of("ok", false,
            "error", "提交说明太长（" + msg.length() + " 字符），最多 4000。");
        Object rawPaths = body == null ? null : body.get("paths");
        Map<String, Object> bad = pathsError(rawPaths);
        if (bad != null) return bad;
        Grouped g = groupByRepo((List<?>) rawPaths);
        if (g.byRepo().isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "勾选的文件没有一个落在 git / svn 仓库里，没有可提交的。");
            m.put("skipped", g.skipped());
            return m;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        int committed = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : g.byRepo().entrySet()) {
            Git.VcsOp r = Git.commit(e.getKey(), new ArrayList<>(e.getValue()), msg);
            ops.add(opJson(r));
            committed += r.done().size();
        }
        Git.dropStatusCache();      // 提交后这些改动的状态归零，目录树不能还挂着改前那份快照
        return opEnvelope(ops, committed, g.skipped(), "提交");
    }

    /**
     * 推送：对勾选文件所属的每个 git 仓库，把当前分支推到<b>它自己配置的上游</b>。
     * 没配上游就不推，原话回「分支 X 没有配好上游……平台不会替你猜远端地址」；
     * svn 提交即入库、没有推送这一步，同样把这句原话回出去，不只进日志。
     * 不加 --force、不加 --set-upstream、不改任何配置；远端地址带账号段的先抹成 *** 再回（stdout/stderr 也抹）。
     */
    @PostMapping("/api/vcs/push")
    Map<String, Object> vcsPush(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Object rawRepos = body == null ? null : body.get("repos");
        List<?> paths = rawPaths instanceof List<?> l ? l : List.of();
        List<?> reps = rawRepos instanceof List<?> l ? l : List.of();
        if (paths.isEmpty() && reps.isEmpty()) {
            return Map.of("ok", false, "error", "没有勾选任何文件，也没有给出仓库，没有可推送的。");
        }
        if (paths.size() > 500) return Map.of("ok", false, "error", "一次最多 500 个文件，请分批。");
        Grouped g = paths.isEmpty()
            ? new Grouped(new LinkedHashMap<>(), new ArrayList<>()) : groupByRepo(paths);
        Map<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>(g.byRepo());
        List<Map<String, Object>> skipped = new ArrayList<>(g.skipped());
        // 「只提交了没推送」：没有文件可勾时按仓库直接推，不必撤销提交再重来。
        for (Object o : reps) addRepoRoot(byRepo, skipped, o);
        if (byRepo.isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "没有可推送的 git / svn 仓库（勾选的文件与给出的仓库都没落在仓库根上）。");
            m.put("skipped", skipped);
            return m;
        }
        List<Map<String, Object>> pushes = new ArrayList<>();
        int pushed = 0;
        for (String repo : byRepo.keySet()) {
            Git.PushResult r = Git.push(repo);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("repo", repo);
            c.put("repoName", repoName(repo));
            c.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
            c.put("branch", r.branch());
            c.put("remote", r.remote());
            c.put("target", r.target());
            c.put("command", r.command());
            c.put("ok", r.ok());
            c.put("exit", r.exit());
            c.put("out", clip(r.out(), 4000));
            c.put("err", clip(r.err(), 4000));
            c.put("info", infoJson(Git.info(repo)));
            pushes.add(c);
            if (r.ok()) {
                pushed++;
                // 推成功后本地跟踪引用跟着前进，状态头里的 [ahead N] 已经不是旧值：
                // 只作废这一个仓库的展示快照，改动清单下次就能把「未推送」收掉。
                Git.dropStatusCacheFor(Path.of(repo));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", pushed == pushes.size());
        m.put("groups", pushes);
        m.put("done", pushed);
        m.put("skipped", skipped);
        log.info("推送请求：{} 个仓库（成功 {} 个）", pushes.size(), pushed);
        return m;
    }

    /**
     * 取消本地「已提交、还没推送」的提交：对每个仓库跑 {@code git reset --soft <上游>}。
     *
     * <p>只碰 {@code upstream..HEAD} 这一段——已经推上去的提交不在范围内，也不会动别人的提交。
     * {@code --soft} 不改工作区：撤下来的改动全部留在暂存区，文件一个都不丢，改说明可以重提。
     * 没有上游、领先数读不出来、领先 0 个的仓库不跑命令，原话回原因（不当成「撤销成功」）。
     * 这一步是写本地历史，界面必须先让用户确认；接口本身不替调用方做二次确认。
     */
    @PostMapping("/api/vcs/undo-commit")
    Map<String, Object> vcsUndoCommit(@RequestBody(required = false) Map<String, Object> body) {
        Object rawRepos = body == null ? null : body.get("repos");
        List<?> reps = rawRepos instanceof List<?> l ? l : List.of();
        if (reps.isEmpty()) return Map.of("ok", false, "error", "要取消哪个仓库的提交？缺 repos。");
        List<Map<String, Object>> skipped = new ArrayList<>();
        Map<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>();
        for (Object o : reps) addRepoRoot(byRepo, skipped, o);
        if (byRepo.isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "给出的路径都不在 git / svn 仓库根上，没有可取消的提交。");
            m.put("skipped", skipped);
            return m;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        int done = 0;
        for (String repo : byRepo.keySet()) {
            Git.UndoResult r = Git.undoCommit(repo);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("repo", repo);
            c.put("repoName", repoName(repo));
            c.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
            c.put("branch", r.branch());
            c.put("upstream", r.upstream());
            c.put("commits", r.commits());
            c.put("command", r.command());
            c.put("ok", r.ok());
            c.put("exit", r.exit());
            c.put("out", clip(r.out(), 4000));
            c.put("err", clip(r.err(), 4000));
            c.put("info", infoJson(Git.info(repo)));
            ops.add(c);
            if (r.ok()) {
                done++;
                // 提交没了、改动退回暂存区：这个仓库的展示快照必须作废，清单才会从「未推送」变成「有改动」。
                Git.dropStatusCacheFor(Path.of(repo));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", done == ops.size());
        m.put("groups", ops);
        m.put("done", done);
        m.put("skipped", skipped);
        log.info("取消提交请求：{} 个仓库（成功 {} 个）", ops.size(), done);
        return m;
    }

    /**
     * 一个节点自己的提交历史（只读，一个字节都不写）。{@code path} 可以是仓库根、仓库里的目录，也可以是单个文件：
     * 目录树每一行那枚「历史」小图标点的就是它自己这一条路径。
     *
     * <p>{@code limit} 夹在 1～50、{@code skip} 从 0 起，两者一起构成翻页；{@code more} 说的是「后面还有下一条」，
     * 由后端多取一条判出来——前端不拿 {@code entries.length === limit} 猜，否则历史正好 10 条时会摆一个
     * 点下去没反应的「更多」。读不到时 {@code entries} 为空、{@code note} 写清原因（不在仓库里 / 还没有提交 /
     * 命令没跑成），界面念「读不到」而不是「这个节点没提交过」——几件事不能长成同一个样子。
     *
     * <p>{@code q} 非空＝只列<b>说明里含这一段文字</b>的提交（界面「按提交内容过滤」），翻页与 {@code more}
     * 都是过滤之后的口径。过滤在 VCS 那一侧做，不是把整仓拉回来前端挑：这一屏只取一页，前端挑出来的
     * 「没匹配」是假的。git 只比对说明，svn 的 {@code --search} 连作者、日期、版本号一起比对（两家口径的这点
     * 差异写在界面那行悬停里）。
     */
    @GetMapping("/api/vcs/log")
    Map<String, Object> vcsLog(@RequestParam(required = false) String path,
                               @RequestParam(required = false, defaultValue = "10") int limit,
                               @RequestParam(required = false, defaultValue = "0") int skip,
                               @RequestParam(required = false) String q) {
        String p = strOrNull(path);
        if (p == null) return Map.of("ok", false, "error", "path 不能为空");
        int s = Math.max(0, skip);
        Git.HistoryPage r = Git.historyOf(p, limit, s, q);

        List<Map<String, Object>> es = new ArrayList<>();
        for (Git.LogEntry e : r.entries()) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("rev", e.rev());
            j.put("author", e.author());
            j.put("when", e.when());
            j.put("subject", e.subject());
            es.add(j);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", !es.isEmpty());
        m.put("repo", r.repo());
        m.put("repoName", r.repo() == null ? null : repoName(r.repo()));
        m.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("target", r.target());
        m.put("skip", s);
        m.put("more", r.more());
        m.put("entries", es);
        if (r.note() != null) m.put("note", r.note());
        log.info("vcs/log {} skip={}{} → {} 条 more={}{}", r.repo() == null ? p : r.repo(), s,
            q == null || q.isBlank() ? "" : " 过滤「" + q.strip().replace('\n', ' ') + "」", es.size(), r.more(),
            r.note() == null ? "" : "（" + r.note() + "）");
        return m;
    }

    /**
     * 跨提交按文件汇总（只读，一个字节都不写）：把匹配过滤词的提交一次读完，按文件去重，每个文件只留
     * 最新那次命中的状态与版本号，另记最早那次命中（累计对比的左端）与命中次数。同一个需求分几次提交、
     * 同一个文件反复出现时，这一份回答的是「这个需求一共动了哪些文件」。
     *
     * <p>汇总的是<b>匹配到的全部提交</b>（封顶 200 次，{@code limit} 可调到 500），不是界面当前那一页；
     * 超了 {@code truncated=true}，{@code note} 里说清只算了最近这些。{@code q} 的口径与 /api/vcs/log 一致
     * （git 只比对说明，svn 的 --search 连作者、日期、版本号一起比对）。
     *
     * <p>命令条数与文件数无关：git 一条 {@code log --raw --numstat}、svn 一条 {@code log --xml -v}，
     * 不是每个提交各问一次明细——几百个文件也只起一个进程。
     */
    @GetMapping("/api/vcs/log/files")
    Map<String, Object> vcsLogFiles(@RequestParam(required = false) String path,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(required = false, defaultValue = "200") int limit) {
        String p = strOrNull(path);
        if (p == null) return Map.of("ok", false, "error", "path 不能为空");
        Git.HistoryFiles r = Git.historyFilesOf(p, q, limit);
        List<Map<String, Object>> fs = new ArrayList<>();
        for (Git.FileHit f : r.files()) {
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("rel", f.rel());
            j.put("abs", f.abs());
            if (f.oldRel() != null) j.put("oldRel", f.oldRel());
            j.put("status", f.status());
            j.put("hits", f.hits());
            j.put("latestRev", f.latestRev());
            j.put("latestWhen", f.latestWhen());
            j.put("latestAuthor", f.latestAuthor());
            j.put("latestSubject", f.latestSubject());
            j.put("firstRev", f.firstRev());
            if (f.adds() != null) j.put("adds", f.adds());
            if (f.dels() != null) j.put("dels", f.dels());
            if (f.binary()) j.put("binary", true);
            fs.add(j);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", !fs.isEmpty());
        m.put("repo", r.repo());
        m.put("repoName", r.repo() == null ? null : repoName(r.repo()));
        m.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("target", r.target());
        m.put("q", r.query());
        m.put("commits", r.commits());
        m.put("truncated", r.truncated());
        m.put("files", fs);
        if (r.note() != null) m.put("note", r.note());
        log.info("vcs/log/files {}{} → {} 次提交 / {} 个文件{}", r.repo() == null ? p : r.repo(),
            q == null || q.isBlank() ? "" : " 过滤「" + q.strip().replace('\n', ' ') + "」",
            r.commits(), fs.size(), r.note() == null ? "" : "（" + r.note() + "）");
        return m;
    }

    /**
     * 「把服务器最新的拿下来」：对每条路径所属的目标各拉一次
     * （git 只跑 {@code pull --ff-only}，svn 跑 {@code svn --non-interactive update}）。
     * 路径既可以是仓库里的文件（提交弹窗），也可以直接是仓库目录（目录树那一行的更新图标）——见 {@link #updateTargets}：
     * <b>svn 那一枚更的就是点的那个目录</b>（工作副本里每个已纳管目录各挂一枚），git 那一枚跑的是所属仓库的整仓拉取，
     * 实际范围由每组回执里的 {@code scope} 恒显。
     *
     * <p>这一步<b>确实会改工作区里的文件</b>，所以它是用户自己点出来的一个按钮，不在提交那一步顺手做；
     * 分叉合不上、没配上游、游离 HEAD 都不硬来（不 rebase、不 --force、不 --set-upstream、不改配置），
     * 把工具原话与跑过的命令一起回出去。svn 拉下来带冲突时 {@code ok} 仍按命令是否跑成分开算，
     * 冲突行单列在 {@code conflicts} 里——「命令成功了」不等于「没有冲突要处理」。
     */
    @PostMapping("/api/vcs/update")
    Map<String, Object> vcsUpdate(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Map<String, Object> bad = pathsError(rawPaths);
        if (bad != null) return bad;
        List<Map<String, Object>> skipped = new ArrayList<>();
        LinkedHashSet<String> repos = updateTargets((List<?>) rawPaths, skipped);
        if (repos.isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "勾选的路径没有一个落在 git / svn 仓库里（既不是仓库目录，也不是仓库里的文件），没有可拉取的仓库。");
            m.put("skipped", skipped);
            return m;
        }
        List<Map<String, Object>> ups = new ArrayList<>();
        int clean = 0, conflicted = 0;
        for (String target : repos) {
            Git.UpdateResult r = Git.update(target);
            String repo = r.repo() == null ? target : r.repo();
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("repo", repo);
            c.put("repoName", repoName(repo));
            c.put("target", target);
            c.put("targetName", repoName(target));
            c.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
            c.put("branch", r.branch());
            c.put("command", r.command());
            c.put("scope", r.scope());
            c.put("ok", r.ok());
            c.put("exit", r.exit());
            c.put("out", clip(r.out(), 4000));
            c.put("err", clip(r.err(), 4000));
            c.put("conflicts", r.conflicts());
            c.put("note", r.note());
            c.put("info", infoJson(Git.info(repo)));
            ups.add(c);
            if (r.ok() && r.conflicts().isEmpty()) clean++;
            if (!r.conflicts().isEmpty()) conflicted++;
        }
        Git.dropStatusCache();      // 拉取会改工作区里的文件，树上的颜色重新问
        // 走查快照留 30 秒，拉下来的新文件不能还按旧快照念；读过的正文同理
        com.agenthub.workspace.FsSearch.invalidateCaches();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", clean == ups.size());
        m.put("groups", ups);
        m.put("done", clean);
        m.put("conflictRepos", conflicted);
        m.put("skipped", skipped);
        log.info("拉取更新：{} 个仓库（干净拉下来 {} 个，带冲突 {} 个）", ups.size(), clean, conflicted);
        return m;
    }

    /**
     * 一个目录所属仓库的<b>本地</b>分支清单（只读，一次 {@code git branch --list}）。
     * 文件抽屉里那一颗「切分支」点开来问的就是这一条；svn 与「不在仓库里」都回原话，不回一张空表。
     */
    @GetMapping("/api/vcs/branches")
    Map<String, Object> vcsBranches(@RequestParam(required = false) String path) {
        String p = strOrNull(path);
        if (p == null) return Map.of("ok", false, "error", "path 不能为空");
        Git.BranchInfo r = Git.branches(p);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", !r.branches().isEmpty());
        m.put("dir", p);
        m.put("repo", r.repo());
        m.put("repoName", repoName(r.repo()));
        m.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("head", r.head());
        m.put("detached", r.detached());
        m.put("branches", r.branches());
        m.put("remoteBranches", r.remotes());
        m.put("dirtyCount", r.dirtyCount());
        m.put("dirtySample", r.dirtySample());
        m.put("untrackedCount", r.untrackedCount());
        m.put("untrackedSample", r.untrackedSample());
        if (r.note() != null && !r.note().isBlank()) m.put("note", r.note());
        log.info("vcs/branches {} → 仓库 {} · {} 条本地分支 · {} 条远端跟踪分支 · 已纳管改动 {} 个 · 未纳管 {} 个{}", p, r.repo(),
            r.branches().size(), r.remotes().size(), r.dirtyCount(), r.untrackedCount(),
            r.note() == null || r.note().isBlank() ? "" : "（" + r.note() + "）");
        return m;
    }

    /**
     * 切分支（<b>写操作</b>：真的动工作树）。边界都钉在 {@link Git#checkout} 里——
     * 本地分支只认本地清单；远端跟踪分支只认已 fetch 的 refs/remotes 快照，切过去会建一条同名本地跟踪分支
     * （{@code -b X --track 远端/X}，本地已有同名分支时不重建）；脏就先拦、不 fetch、不 {@code --force}、
     * 不 stash、不 rebase、不改配置，svn 没有这一步。命令原话与退出码一起回出去，切完再报一次新的分支清单。
     */
    @PostMapping("/api/vcs/checkout")
    Map<String, Object> vcsCheckout(@RequestBody(required = false) Map<String, Object> body) {
        String p = body == null ? null : strOrNull(body.get("path"));
        String b = body == null ? null : strOrNull(body.get("branch"));
        boolean fromRemote = body != null && Boolean.TRUE.equals(body.get("fromRemote"));
        if (p == null) return Map.of("ok", false, "error", "path 不能为空");
        Git.CheckoutResult r = Git.checkout(p, b, fromRemote);
        Git.dropStatusCache();      // 切分支会换掉整棵工作树，旧快照（含分支名）一律作废
        // 树都换了：搜索/找定义的走查快照与读过的正文正文必须一起作废，否则切完还按旧分支的文件清单答
        com.agenthub.workspace.FsSearch.invalidateCaches();
        // Git.checkout 的口径：note 非空＝这一条命令根本没跑（拦下来了）。
        // command 必须跟着这个口径，否则被拒的那次也带着一句「git checkout xxx」，界面与日志都会读成「切过了」。
        boolean ran = r.note() == null || r.note().isBlank();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", r.ok());
        m.put("repo", r.repo());
        m.put("repoName", repoName(r.repo()));
        m.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("from", r.from());
        m.put("to", r.to());
        m.put("exit", r.exit());
        m.put("out", clip(r.out(), 4000));
        m.put("err", clip(r.err(), 4000));
        m.put("command", ran ? r.command() : "");
        m.put("note", r.note());
        m.put("blockedTracked", r.blockedTracked());
        m.put("blockedUntracked", r.blockedUntracked());
        if (r.ok() && ran) m.put("after", branchesJson(Git.branches(r.repo())));
        log.info("切分支：{} → {}（{}）{}{}；git 点名的挡路文件：已纳管 {} 个 / 未纳管 {} 个", r.repo(), b, r.from(),
            ran ? "已执行" : "没有执行", r.note() == null || r.note().isBlank() ? "" : "：" + r.note(),
            r.blockedTracked().size(), r.blockedUntracked().size());
        return m;
    }

    /**
     * 删除「还没纳入版本管理」的文件（<b>写操作</b>：真的从磁盘删掉）。
     * 这是用户在改动清单里逐条勾选、再在确认弹层里点过之后才走的一步；边界全在
     * {@link Git#deleteUntracked}：只收此刻仍是 {@code ??} 的逐个文件，目录、已纳管、已被忽略的一律不动。
     * 删完清一次状态缓存，目录树的颜色与「改动清单」立刻按删后的状态重问。
     */
    @PostMapping("/api/vcs/delete-untracked")
    Map<String, Object> vcsDeleteUntracked(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Map<String, Object> bad = pathsError(rawPaths);
        if (bad != null) return bad;
        Grouped g = groupByRepo((List<?>) rawPaths);
        if (g.byRepo().isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "勾选的文件没有一个落在 git / svn 仓库里，没有可删的未纳管文件。");
            m.put("skipped", g.skipped());
            return m;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        int done = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : g.byRepo().entrySet()) {
            Git.VcsOp r = Git.deleteUntracked(e.getKey(), new ArrayList<>(e.getValue()));
            ops.add(opJson(r));
            done += r.done().size();
        }
        Git.dropStatusCache();
        // 文件真的从磁盘上没了：目录树、搜索与找定义的快照都不能再摆着它们
        com.agenthub.workspace.FsSearch.invalidateCaches();
        return opEnvelope(ops, done, g.skipped(), "删除未纳管文件");
    }

    /**
     * 放弃勾选的「已纳管本地改动」，恢复到当前分支已提交的那一版（{@code git checkout HEAD --} / {@code svn revert}）。
     * 这是切分支被挡时用户在弹层里逐个确认过的动作；只收 modified / deleted，未纳管、已加入待提交、冲突、
     * 改名一律拒绝并逐条说明（见 {@link Git#discardTracked}）——「放弃」不能变成「悄悄删掉一个新文件」。
     */
    @PostMapping("/api/vcs/discard")
    Map<String, Object> vcsDiscard(@RequestBody(required = false) Map<String, Object> body) {
        Object rawPaths = body == null ? null : body.get("paths");
        Map<String, Object> bad = pathsError(rawPaths);
        if (bad != null) return bad;
        Grouped g = groupByRepo((List<?>) rawPaths);
        if (g.byRepo().isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("error", "勾选的文件没有一个落在 git / svn 仓库里，没有可放弃的本地改动。");
            m.put("skipped", g.skipped());
            return m;
        }
        List<Map<String, Object>> ops = new ArrayList<>();
        int done = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : g.byRepo().entrySet()) {
            Git.VcsOp r = Git.discardTracked(e.getKey(), new ArrayList<>(e.getValue()));
            ops.add(opJson(r));
            done += r.done().size();
        }
        Git.dropStatusCache();
        // 放弃改动会把文件内容回退到已提交那一版，缓存里的旧正文不能继续拿来搜
        com.agenthub.workspace.FsSearch.invalidateCaches();
        return opEnvelope(ops, done, g.skipped(), "放弃本地改动");
    }

    /** 分支清单的界面形状（切完回一份新的，前端不用再问一次，也不会显示成切之前那一档）。 */
    private static Map<String, Object> branchesJson(Git.BranchInfo r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("repo", r.repo());
        m.put("head", r.head());
        m.put("detached", r.detached());
        m.put("branches", r.branches());
        m.put("remoteBranches", r.remotes());
        m.put("dirtyCount", r.dirtyCount());
        return m;
    }

    /** 勾选清单的公共校验：空与超上限各回一条原话；合法回 null 继续往下走。 */
    private static Map<String, Object> pathsError(Object rawPaths) {
        if (!(rawPaths instanceof List<?> list) || list.isEmpty()) {
            return Map.of("ok", false, "error", "没有勾选任何文件。");
        }
        if (list.size() > 500) return Map.of("ok", false, "error", "一次最多 500 个文件，请分批。");
        return null;
    }

    /** 勾选路径按归属仓库分组的结果。skipped 是连仓库都落不上的那些，逐条带原因。 */
    private record Grouped(Map<String, LinkedHashSet<String>> byRepo, List<Map<String, Object>> skipped) {}

    /**
     * 绝对路径 → 仓库根 + 仓库内相对路径；分组由这一步做，Git 那边只管一个仓库。
     *
     * <p>它是预检／加入 VCS／提交／回退共同的入口，所以「这一条不许进版本库」也在这里判一次就够
     * （见 {@link #secretInRepo}）：落在名单里的进 {@code skipped} 并带原因，界面上照常逐条念出来。
     */
    private Grouped groupByRepo(List<?> paths) {
        Map<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Object o : paths) {
            String p = o == null ? "" : String.valueOf(o).trim();
            if (p.isEmpty()) continue;
            Path abs;
            try { abs = Path.of(p).toAbsolutePath().normalize(); } catch (Exception e) {
                skipped.add(Map.of("path", p, "reason", "路径不合法"));
                continue;
            }
            String secret = secretInRepo(abs);
            if (secret != null) {
                skipped.add(Map.of("path", p, "reason", secret));
                continue;
            }
            String repo = Git.repoOf(abs.toString());
            if (repo == null) {
                skipped.add(Map.of("path", p, "reason", "不在 git / svn 仓库里"));
                continue;
            }
            String rel;
            try { rel = Path.of(repo).toAbsolutePath().normalize().relativize(abs).toString().replace('\\', '/'); }
            catch (Exception e) {
                skipped.add(Map.of("path", p, "reason", "算不出它在仓库里的相对路径"));
                continue;
            }
            if (rel.isBlank() || rel.startsWith("../") || rel.equals("..")) {
                skipped.add(Map.of("path", p, "reason", "越出了仓库范围"));
                continue;
            }
            byRepo.computeIfAbsent(repo, x -> new LinkedHashSet<>()).add(rel);
        }
        return new Grouped(byRepo, skipped);
    }

    /**
     * 「拉取更新」要找的那些目标：一条路径<b>可以就是一个仓库目录</b>（目录树里那一行点更新图标），
     * 也可以是仓库里的一个文件（提交弹窗那种，落到它所属的仓库）。
     *
     * <p>这一条与 {@link #groupByRepo} 分开是有原因的：分组那边算的是「文件在仓库里的相对路径」，
     * 仓库根自己 relativize 出来是空串，会被当成「越出了仓库范围」丢掉——拉取不用相对路径，
     * 所以它按仓库收，不按文件收。
     *
     * <p>两家不一样，这里不替用户抹平：<b>svn 的更新本来就按目录走</b>（{@code svn update <目录>} 只更这一片），
     * 所以工作副本里点哪个目录就更新哪个目录；git 没有这一级，点在仓库里的目录上，
     * {@link Git#update} 会自己回到所属仓库根跑整仓 {@code pull}，并在回执的 {@code scope} 里
     * 写明「点的是目录、拉的是整仓」——这句恒显，比在这里悄悄折叠掉更诚实。文件路径两家都落所属仓库（提交弹窗的老口径，一条没减）。
     *
     * <p>同一个仓库只跑一次：用户既点了工作副本根又点了里面的模块时，留下<b>更靠根</b>的那一条
     * （整副本本来就把那个目录带上），不然一条 {@code svn update} 会连着跑两遍。
     */
    private static LinkedHashSet<String> updateTargets(List<?> paths, List<Map<String, Object>> skipped) {
        LinkedHashMap<String, LinkedHashSet<String>> byRepo = new LinkedHashMap<>();   // 归属仓库 -> 这一次要点的那几片
        for (Object o : paths) {
            String p = o == null ? "" : String.valueOf(o).trim();
            if (p.isEmpty()) continue;
            Path abs;
            try { abs = Path.of(p).toAbsolutePath().normalize(); } catch (Exception e) {
                skipped.add(Map.of("path", p, "reason", "路径不合法"));
                continue;
            }
            String target = abs.toString();
            String repo = Git.kindOf(target) != null ? target : Git.repoOf(target);
            if (repo == null) {
                skipped.add(Map.of("path", target, "reason", skipReason(abs)));
                continue;
            }
            // 目录保它自己（svn 由此只更这一片，git 由 Git.update 回到仓库根并在 scope 里说明）。
            // 文件（第七十八批，用户点单「svn 要能更新单个文件」）：svn 也保它自己——svn update <文件>
            // 是官方支持的文件粒度更新，只拉这一个文件的最新版；git 的 pull 只有仓库粒度，文件仍回归根。
            boolean svnRepo = Git.kindOf(repo) == Git.Kind.SVN;
            byRepo.computeIfAbsent(repo, x -> new LinkedHashSet<>())
                .add(Files.isDirectory(abs) || svnRepo ? target : repo);
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, LinkedHashSet<String>> en : byRepo.entrySet()) {
            Set<String> parts = en.getValue();
            if (parts.stream().anyMatch(t -> sameRepoPath(t, en.getKey()))) { out.add(en.getKey()); continue; }
            for (String t : parts) {
                boolean covered = parts.stream().anyMatch(o2 -> !sameRepoPath(o2, t) && underDir(o2, t));
                if (!covered) out.add(t);
            }
        }
        return out;
    }

    /** 两条路径是不是同一个地方（Windows 上大小写与分隔符都不算差别）。 */
    private static boolean sameRepoPath(String a, String b) {
        return normPath(a).equals(normPath(b));
    }

    /** child 是否落在 parent 目录里面（parent 自己不算）。整副本已经在待更列表里时，里面某个模块就不必再单独跑一遍。 */
    private static boolean underDir(String parent, String child) {
        String pp = normPath(parent), cc = normPath(child);
        return cc.length() > pp.length() && cc.startsWith(pp + "/");
    }

    private static String normPath(String p) {
        try {
            return Path.of(p).toAbsolutePath().normalize().toString().replace('\\', '/')
                .toLowerCase(java.util.Locale.ROOT);
        } catch (Exception e) {
            return String.valueOf(p);
        }
    }

    /**
     * 一个路径落不到仓库时给界面的原因。
     *
     * <p>三种口径分开说，不能含糊：文件／普通目录只说「不在仓库里」；<b>下面第一层挂着仓库的容器目录</b>
     * 要说「点下面那一行」—— svn 工作副本根和 git 仓库根都是那一行自己带图标，容器目录这一行没有可点的东西，
     * 不指路用户只会以为按钮坏了。是否真有子仓库只看第一层有没有 {@code .git}/{@code .svn}，
     * 不起进程问（一次 {@code Files.list} 的事，别让报错文案把接口拖慢）。
     */
    private static String skipReason(Path abs) {
        if (!Files.isDirectory(abs)) return "不在 git / svn 仓库里";
        boolean kidRepo = false;
        try (Stream<Path> s = Files.list(abs)) {
            kidRepo = s.filter(Files::isDirectory).limit(200)
                .anyMatch(k -> Files.exists(k.resolve(".git")) || Files.exists(k.resolve(".svn")));
        } catch (Exception e) {
            // 列不出来就退回通用文案：不能因为「问不出有没有子仓库」编一句指路的话。
        }
        return kidRepo
            ? "这个目录本身不是 git / svn 仓库根（它下面第一层有仓库：要拉哪个，点下面那一行的更新图标）"
            : "这个目录不在 git / svn 仓库里（它自己也不是仓库根），没有可拉取的目标";
    }

    /** 仓库根最后一段：弹窗标题与结果行念名字用。 */
    private static String repoName(String repo) {
        Path rp = Path.of(repo);
        return rp.getFileName() == null ? repo : rp.getFileName().toString();
    }

    /** 「一次动作」的公共信封：每组结果 + 成功组数 + 连仓库都落不上的路径。 */
    private static Map<String, Object> opEnvelope(List<Map<String, Object>> groups, int done,
                                                  List<Map<String, Object>> skipped, String action) {
        boolean allOk = !groups.isEmpty() && groups.stream().allMatch(c -> Boolean.TRUE.equals(c.get("ok")));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", allOk);
        m.put("groups", groups);
        m.put("done", done);
        m.put("skipped", skipped);
        log.info("{}：{} 组（成功 {} 组），动了 {} 个文件", action, groups.size(),
            groups.stream().filter(c -> Boolean.TRUE.equals(c.get("ok"))).count(), done);
        return m;
    }

    /** 一次 add/commit 的结果 → 界面形状：done 给绝对路径（前端按它清勾选），blocked 逐条带原因。 */
    private static Map<String, Object> opJson(Git.VcsOp r) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("repo", r.repo());
        c.put("repoName", repoName(r.repo()));
        c.put("kind", r.kind() == null ? null : (r.kind() == Git.Kind.SVN ? "svn" : "git"));
        c.put("ok", r.ok());
        c.put("exit", r.exit());
        c.put("out", clip(r.out(), 4000));
        c.put("err", clip(r.err(), 4000));
        c.put("done", r.done().stream().map(rel -> Path.of(r.repo(), rel).toString()).toList());
        List<Map<String, Object>> blocked = new ArrayList<>();
        for (Git.PathState p : r.blocked()) blocked.add(stateJson(p));
        c.put("blocked", blocked);
        c.put("info", infoJson(Git.info(r.repo())));
        return c;
    }

    /** 一条勾选路径的状态 → 界面形状。 */
    private static Map<String, Object> stateJson(Git.PathState p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rel", p.rel());
        m.put("abs", p.abs());
        m.put("status", p.status());
        m.put("bucket", p.bucket());
        m.put("reason", p.reason());
        return m;
    }

    /** 仓库事实 → 界面形状：ahead/behind 读不到就是 null，界面念「未上报」，不许填 0 糊过去。 */
    private static Map<String, Object> infoJson(Git.RepoInfo i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", i.kind() == null ? null : (i.kind() == Git.Kind.SVN ? "svn" : "git"));
        m.put("branch", i.branch());
        m.put("upstream", i.upstream());
        m.put("remote", i.remote());
        m.put("remoteUrl", i.remoteUrl());
        m.put("ahead", i.ahead());
        m.put("behind", i.behind());
        m.put("url", i.url());
        m.put("revision", i.revision());
        m.put("note", i.note());
        // 已提交、还没推送的提交逐条给界面（最多 20 条）。空表不代表「没有」，见 pendingMore + ahead。
        List<Map<String, Object>> pending = new ArrayList<>();
        for (Git.LogEntry e : i.pending()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("rev", e.rev());
            c.put("author", e.author());
            c.put("when", e.when());
            c.put("subject", e.subject());
            pending.add(c);
        }
        m.put("pending", pending);
        // 领先数比列出来的多，界面要写「还有 N 个没列」而不是假装全在这儿。
        m.put("pendingMore", i.ahead() == null || i.ahead() <= pending.size() ? 0 : i.ahead() - pending.size());
        return m;
    }

    /** 新增凭据类文件只改这一处，前端与日志都不碰内容。 */
    private List<Path> readFences() {
        List<Path> f = new ArrayList<>();
        f.add(cfg.root.resolve("config"));
        addFence(f, cfg.gatewayKeyFile, true);
        String home = System.getProperty("user.home", ".");
        addFence(f, home + "/.qoder/settings.json", false);
        addFence(f, home + "/.qoder/machine-id", false);
        addFence(f, home + "/.codex/auth.json", false);
        addFence(f, home + "/.openclaw/openclaw.json", false);
        return f;
    }

    /** 往 /api/fs/read 的围栏里加一条：值为空直接跳过（不占位），路径写坏了也跳过而不是抛——
     *  一条坏配置不该把整个读接口带 500。围栏按「路径前缀」判（见 FsBrowser.refuse），
     *  所以传文件只挡这一个文件；alsoParentDir 是把它所在的目录连子目录一起挡——
     *  目前只有网关密钥文件用这一档，其余各家 CLI 的 settings.json 按单文件挡就够。 */
    private static void addFence(List<Path> f, String raw, boolean alsoParentDir) {
        if (raw == null || raw.isBlank()) return;
        try {
            Path p = Path.of(raw).toAbsolutePath().normalize();
            f.add(p);
            if (alsoParentDir && p.getParent() != null) f.add(p.getParent());
        } catch (Exception ignore) { }
    }

    /**
     * 这一条该不该被挡在「进版本库」之外：命中回一句中文原因，没命中回 null。
     *
     * <p>为什么要有这一条：目录树里现在每行都挂了「加入 VCS」那颗图标（文件与目录都有），一次点击就会真的
     * 跑 {@code git add}／{@code svn add}。工作区如果正好套着一层仓库，而仓库里放着平台自己的 config 目录
     * 或某家 CLI 的设置文件，那一下会把密钥连同别的文件一起登记进版本库——文件以后就算删掉，
     * 对象还留在历史里。读取口早就按 {@link #readFences()} 挡住了这些路径，纳管口以前只能靠
     * 用户在文件列表里自己避开，图标铺开后这条路变得太顺，所以补上这一道。
     *
     * <p>只挡两类，比读取口的 {@code FsBrowser.refuse} 窄：<b>围栏路径下面的一切</b>和<b>路径里有一段
     * {@code .git} 的</b>。名单里的 {@code .env}／{@code *.pem} 那种「文件名像密钥」的黑名单这一条不用——
     * 那套是为「不给正文」设计的，用户把 {@code .env} 纳入自己仓库是正当操作，不能因为界面读不到正文
     * 就把这一步也收走。{@code cfg.root/config} 这条围栏跟着实际配置目录走，改配置不用改这里。
     */
    private String secretInRepo(Path abs) {
        for (Path fence : readFences()) {
            if (fence != null && (abs.startsWith(fence) || fence.startsWith(abs))) {
                return "这一条在平台的密钥围栏里（配置目录或某家 CLI 的凭据文件），不纳入版本管理——"
                    + "提交上去就算以后删掉，内容还留在历史里。";
            }
        }
        for (Path seg : abs) {
            if (seg.toString().equalsIgnoreCase(".git")) {
                return "这一条在 .git 目录内部，那是版本库自己的对象与配置，不作为文件纳入管理。";
            }
        }
        return null;
    }

    /**
     * 这个目录能不能开独立工作树（W2）：结论由后端一处给出，界面只负责显示，
     * 免得前端按自己那套猜——赛马资格就吃过"两个口径"的亏。
     */
    private Map<String, Object> withWorktree(Map<String, Object> s, String path) {
        Map<String, Object> m = new LinkedHashMap<>(s);
        m.put("worktreeMode", cfg.worktreeMode);
        m.put("worktreeKeep", cfg.worktreeKeep);
        m.put("worktreeBlock", tasks.isolateBlock(path));
        return m;
    }

    // ---- 工作区：用户登记过的工程目录（界面上的「项目列表」） ----
    /**
     * 默认只回库里的行（快）；?stat=true 才附带实时体检（git 分支/未提交数/条目数/隔离能力）。
     * 体检要为每个目录起一次 git，串行＝目录数 × 单次耗时（本机四个目录实测 8.8 秒），
     * 这里按目录并行，整体只慢不过最慢的那一个。界面已经不用等这个接口了（卡片先出、体检后补），
     * 但命令行/脚本要用时，也不该被串行拖住。
     */
    @GetMapping("/api/workspaces")
    List<Map<String, Object>> workspaces(@RequestParam(defaultValue = "false") boolean stat) {
        List<Models.Workspace> rows = db.listWorkspaces();
        java.util.function.Function<Models.Workspace, Map<String, Object>> toRow = w -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", w.id()); m.put("name", w.name()); m.put("path", w.path());
            m.put("note", w.note()); m.put("memory", w.memory()); m.put("addedAt", w.addedAt());
            m.put("lastUsedAt", w.lastUsedAt()); m.put("useCount", w.useCount());
            m.put("hidden", w.hidden());
            if (stat) {
                Map<String, Object> s = fs.stat(w.path());
                m.put("exists", s.getOrDefault("exists", false));
                m.put("writable", s.get("writable"));
                m.put("git", s.get("git"));
                m.put("branch", s.get("branch"));
                m.put("dirty", s.get("dirty"));
                m.put("changedCount", s.get("changedCount"));
                m.put("itemCount", s.get("entries"));
                m.put("worktreeBlock", tasks.isolateBlock(w.path()));
            }
            return m;
        };
        // 并行只用来跑磁盘探测；parallel stream 的 mapToObj 仍按遭遇顺序收集，名单次序与库里一致
        if (!stat) {
            List<Map<String, Object>> out = new ArrayList<>(rows.size());
            for (Models.Workspace w : rows) out.add(toRow.apply(w));
            return out;
        }
        return java.util.stream.IntStream.range(0, rows.size()).parallel()
                .mapToObj(i -> toRow.apply(rows.get(i)))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 登记一个工作区。path 先过 PathKey.of（与任务 workdir 同一套写法）再落库，
     * 否则「用过的工作区」按路径匹配不上、同一个目录会被登记成两条。
     * 目录不存在（或不是目录）直接回 error，不建空记录——登记了也跑不了。
     * name 没填就取路径最后一段；取不到（根目录）用整个路径，不留空名。
     * note 空串落 null：「没写备注」与「备注是空的」在库里要能分开。
     */
    @PostMapping("/api/workspaces")
    Map<String, Object> addWorkspace(@RequestBody Map<String, Object> body) {
        String path = String.valueOf(body.getOrDefault("path", "")).trim();
        if (path.isEmpty() || path.equals("null")) return Map.of("error", "path 不能为空");
        // 与任务 workdir 同一套写法，否则「用过的工作区」匹配不上、同目录还会登记两条
        path = com.agenthub.core.PathKey.of(path, cfg.root);
        Map<String, Object> s = fs.stat(path);
        if (Boolean.FALSE.equals(s.get("exists"))) return Map.of("error", "目录不存在或不是目录：" + path);
        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty() || name.equals("null")) {
            Path p = Path.of(path).toAbsolutePath().normalize();
            name = p.getFileName() == null ? p.toString() : p.getFileName().toString();
        }
        String note = String.valueOf(body.getOrDefault("note", "")).trim();
        Models.Workspace w = db.upsertWorkspace(name, path, note.isEmpty() ? null : note);
        log.info("登记工作区 #{} {} → {}", w.id(), w.name(), w.path());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", w.id()); m.put("name", w.name()); m.put("path", w.path());
        m.put("note", w.note()); m.put("addedAt", w.addedAt());
        m.put("lastUsedAt", w.lastUsedAt()); m.put("useCount", w.useCount());
        return m;
    }

    /**
     * 新建目录（第九十四批，「添加工作区」时顺手建）：只建目录、不写任何文件。
     * 过同一套写围栏（平台配置目录、密钥名、.git 一条都不减）；路径必须是绝对的、不能是盘符根；
     * 已经是目录就什么都不做（幂等），是文件就拒绝。
     */
    @PostMapping("/api/fs/mkdir")
    Map<String, Object> fsMkdir(@RequestBody Map<String, Object> body) {
        String raw = strOrNull(body.get("path"));
        if (raw == null || raw.isBlank()) return Map.of("error", "path 不能为空");
        Path p = Path.of(raw.trim()).toAbsolutePath().normalize();
        if (p.getParent() == null) return Map.of("error", "不能是盘符根目录：" + p);
        try {
            String why = FsBrowser.refuseAbs(p, readFences(), false);
            if (why != null) return Map.of("error", why);
            if (Files.exists(p) && !Files.isDirectory(p)) return Map.of("error", "这个路径已经是一个文件，不是目录：" + p);
            Files.createDirectories(p);
        } catch (Exception e) { return Map.of("error", "目录建不出来：" + e.getMessage()); }
        log.info("界面新建目录 {}", p);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true); m.put("path", p.toString());
        return m;
    }

    /**
     * 把 Git / SVN 签出到一个目录（第九十四批）：异步起任务、立刻回任务号，界面轮询 {@code /api/vcs/clone/{id}}。
     * （{@code /api/vcs/checkout} 这个名字早被「切分支」占了，所以这里叫 clone：git clone / svn checkout 都是它。）
     * 命令形状与输入白名单只有 {@link com.agenthub.workspace.Checkout} 一处；这里只负责围栏与转交。
     */
    @PostMapping("/api/vcs/clone")
    Map<String, Object> vcsClone(@RequestBody Map<String, Object> body) {
        String raw = strOrNull(body.get("dir"));
        if (raw == null || raw.isBlank()) return Map.of("error", "dir 不能为空");
        Path p;
        try { p = Path.of(raw.trim()).toAbsolutePath().normalize(); }
        catch (Exception e) { return Map.of("error", "目录路径不合法：" + raw); }
        if (p.getParent() == null) return Map.of("error", "不能是盘符根目录：" + p);
        try {
            String why = FsBrowser.refuseAbs(p, readFences(), false);
            if (why != null) return Map.of("error", why);
        } catch (Exception e) { return Map.of("error", "这个目录路径过不了围栏检查：" + e.getMessage()); }
        int depth = 0;
        try { depth = body.get("depth") == null || String.valueOf(body.get("depth")).isBlank() ? 0
            : Integer.parseInt(String.valueOf(body.get("depth")).trim()); }
        catch (NumberFormatException ignore) { return Map.of("error", "浅克隆深度要填一个正整数（留空＝完整克隆）"); }
        try {
            return com.agenthub.workspace.Checkout.start(strOrNull(body.get("kind")), p,
                strOrNull(body.get("url")), strOrNull(body.get("branch")), strOrNull(body.get("revision")), depth);
        } catch (com.agenthub.workspace.Checkout.Refused e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("error", e.getMessage()); m.put("state", "refused");
            return m;
        }
    }

    /** 签出任务的状态（running / ok / failed）与输出尾巴。任务号不认识回 error，不回 404。 */
    @GetMapping("/api/vcs/clone/{id}")
    Map<String, Object> vcsCloneGet(@PathVariable String id) {
        Map<String, Object> m = com.agenthub.workspace.Checkout.get(id);
        return m == null ? Map.of("error", "没有这个签出任务（平台重启过，或任务号不对）") : m;
    }

    /** 删工作区的预演：这个目录下跑出来的任务与档案清单（工作区自己的工程目录不在里面，也删不到）。 */
    @GetMapping("/api/workspaces/{id}/purge-preview")
    Map<String, Object> workspacePurgePreview(@PathVariable long id) {
        Models.Workspace w = db.wsById(id);
        if (w == null) return Map.of("error", "工作区不存在: " + id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspaceId", id); m.put("path", w.path());
        m.put("preview", purge.workspacePlan(w.path()).json());
        return m;
    }

    /**
     * 删工作区登记。默认只删登记行；{@code purge=true} 连带删它名下跑出来的任务记录与磁盘档案，
     * 并删掉该目录下的会话，必须同时 {@code confirm=true}。
     * **用户的工程目录本身永远不动**：它不在平台目录围栏里，删除代码走不到它。
     */
    @DeleteMapping("/api/workspaces/{id}")
    Map<String, Object> removeWorkspace(@PathVariable long id,
                                        @RequestParam(defaultValue = "false") boolean purgeFiles,
                                        @RequestParam(defaultValue = "false") boolean confirm) {
        if (purgeFiles && !confirm) {
            Models.Workspace w = db.wsById(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("needConfirm", true);
            m.put("error", "连带删除磁盘文件是不可恢复的操作：请先取预演，再带 confirm=true 重来一次");
            if (w != null) m.put("preview", purge.workspacePlan(w.path()).json());
            return m;
        }
        return purge.workspace(id, purgeFiles);
    }

    /**
     * 「未登记目录」的删除预演：侧栏只要某个目录下跑过对话就会长出这么一组，workspaces 表里没有它，
     * 所以 {@code /api/workspaces/{id}} 那两条按 id 的接口对它无效——这就是界面上"删不掉"的原因。
     */
    @GetMapping("/api/workspaces/by-path/preview")
    Map<String, Object> workspaceByPathPreview(@RequestParam String path) {
        Models.Workspace w = db.wsByPath(path);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("registered", w != null);
        if (w != null) m.put("workspaceId", w.id());
        m.put("plan", purge.workspacePlan(path).json());
        m.put("note", w != null
            ? "这个目录登记过工作区，走 /api/workspaces/{id} 那条（可以先只删登记、不动文件）。"
            : "这个目录没登记成工作区：删它＝删掉它名下的会话与轮次（连运行档案），工程目录本身不动。");
        return m;
    }

    /**
     * 删「未登记目录」这一组：只能连带删它名下的会话与轮次（没有登记行可单独删），
     * 所以必须 confirm=true；预演清单先返回给界面摊开。工程目录本身永远不动。
     */
    @DeleteMapping("/api/workspaces/by-path")
    Map<String, Object> removeWorkspaceByPath(@RequestParam String path,
                                              @RequestParam(defaultValue = "false") boolean confirm) {
        if (!confirm) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("needConfirm", true);
            m.put("error", "这个目录没登记成工作区，删它＝删掉它名下的会话与轮次（连运行档案），不可恢复："
                + "请先看预演，再带 confirm=true 重来一次");
            m.put("plan", purge.workspacePlan(path).json());
            return m;
        }
        log.info("删除未登记目录分组 path={}（用户从侧栏发起）", path);
        return purge.workspaceByPath(path, true);
    }

    /**
     * 工作区长期记忆：用户自己写的约定/常用命令/坑，平台在该工作区的每次任务里原文注入。
     * 只有这个接口会改它——自动摘要永远不碰工作区记忆（用户要求「记忆不能被我看不见地改掉」）。
     */
    @PutMapping("/api/workspaces/{id}/memory")
    Map<String, Object> setWorkspaceMemory(@PathVariable long id, @RequestBody Map<String, Object> body) {
        String memory = String.valueOf(body.getOrDefault("memory", "")).trim();
        db.setWorkspaceMemory(id, memory.isEmpty() ? null : memory);
        log.info("工作区 #{} 记忆更新为 {} 字符（用户手写）", id, memory.length());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("chars", memory.length());
        return m;
    }

    /**
     * 隐藏 / 恢复显示一个工作区（第五十二批）。<b>只改 workspaces.hidden 这一列</b>：登记行、记忆、
     * 名下会话与任务一律不动——所以恢复显示后原来那些会话照旧回到侧栏，这条接口跟「移除登记」不是一回事
     * （那条删行，要先预演）。隐藏后的效果：会话页的工作区下拉与侧栏分组都不再列它，
     * 连它名下已有的会话一起收掉；「工作区」页仍然看得见（灰显、沉到最后），那里就是恢复的入口。
     */
    @PutMapping("/api/workspaces/{id}/hidden")
    Map<String, Object> setWorkspaceHidden(@PathVariable long id, @RequestBody Map<String, Object> body) {
        if (!body.containsKey("hidden")) return Map.of("error", "hidden 不能少（true=隐藏 / false=恢复显示）");
        boolean hidden = Boolean.parseBoolean(String.valueOf(body.get("hidden")));
        Models.Workspace w = db.wsById(id);
        if (w == null) return Map.of("error", "工作区不存在: " + id);
        if (!db.setWorkspaceHidden(id, hidden)) return Map.of("error", "没改到这一行: " + id);
        log.info("工作区 #{} {} → {}", id, hidden ? "隐藏（登记与会话都留着）" : "恢复显示", w.path());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("id", id); m.put("path", w.path()); m.put("hidden", hidden);
        return m;
    }

    // ---- 全局记忆（跨工作区的公约数）：写、读、从本机文件导入 ----
    /**
     * 概念层级是「工作区 › 会话 › 轮次（任务）」，全局记忆在这一层之外：
     * 它是你在别的工具里也认的那份规范，导进来之后每条任务都带上，且带多少、截没截都看得见。
     */
    @GetMapping("/api/memory/global")
    Map<String, Object> globalMemory() {
        SessionService.GlobalMem g = sessions.globalMem();
        Map<String, Object> m = new LinkedHashMap();
        m.put("state", g.state());
        m.put("stateText", g.stateText());
        m.put("reason", g.reason());
        m.put("chars", g.chars());
        m.put("injected", g.injected());
        m.put("truncated", g.truncated());
        m.put("budget", cfg.globalMemoryMaxChars);
        m.put("content", db.getGlobalMemory());
        m.put("updatedAt", db.getGlobalMemoryUpdatedAt());
        return m;
    }

    /** 覆盖式保存全局规范（跨工作区的公约数）。传空＝清空：Db.setGlobalMemory 会删掉那一行，
     *  回到「没有全局记忆」——不是存一个空串。
     *  返回的 chars 是用户写的原文长度，不是注入时的长度：预算截断发生在下发那一刻，别在这里提前算。 */
    @PutMapping("/api/memory/global")
    Map<String, Object> setGlobalMemory(@RequestBody Map<String, Object> body) {
        String memory = String.valueOf(body.getOrDefault("memory", "")).trim();
        db.setGlobalMemory(memory.isEmpty() ? null : memory);
        log.info("全局记忆更新为 {} 字符（用户手写/导入）", memory.length());
        Map<String, Object> m = new LinkedHashMap();
        m.put("ok", true);
        m.put("chars", memory.length());
        return m;
    }

    /**
     * 从本机一个文本文件读进全局记忆（"从其它工具导进来"）。
     * 只读不写：内容回到界面填进编辑框，用户看过再点保存——导入不该是个不可回退的动作。
     * 编码兜底复用 ProjectBrief.read（UTF-8 优先，退回本机 ANSI），超大文件与读不出都直说。
     */
    @PostMapping("/api/memory/global/import")
    Map<String, Object> importGlobalMemory(@RequestBody Map<String, Object> body) {
        String raw = String.valueOf(body.getOrDefault("path", "")).trim();
        if (raw.isEmpty() || raw.equals("null")) return errorJson("要导入的文件路径为空");
        java.nio.file.Path f;
        try {
            f = java.nio.file.Path.of(raw);
        } catch (Exception e) {
            return errorJson("路径写法不对：" + e.getMessage());
        }
        if (!java.nio.file.Files.isRegularFile(f)) return errorJson("这不是一个存在的文件：" + f);
        // 这一条原来没有：这个口收的是任意绝对路径，只判「是普通文件、不超 1MB」，
        // 于是它绕开了 /api/fs/read 那套读取围栏——把 path 写成 ~/.codex/auth.json，
        // 密钥就整段回显在这个「导入预览」的 content 字段里（docs/10 §6.1-S2）。
        // 现在走同一个判定：命中围栏只给路径、不给正文，并说清为什么。
        String fenced = com.agenthub.workspace.FsBrowser.refuseAbs(f, readFences());
        if (fenced != null) {
            log.warn("全局记忆导入被围栏挡住：{}", f);
            Map<String, Object> out = new LinkedHashMap();
            out.put("ok", false);
            out.put("refused", true);
            out.put("path", f.toString());
            out.put("error", "这个文件不让从界面里读正文：" + fenced);
            return out;
        }
        long size;
        try { size = java.nio.file.Files.size(f); } catch (Exception e) { size = -1; }
        if (size > 1_048_576L) {
            return errorJson("文件 " + size + " 字节，超过 1 MB，不像一份规范；先手工裁一下再导入");
        }
        String text = com.agenthub.workspace.ProjectBrief.read(f);
        if (text == null) return errorJson("读不出来（权限或编码问题）：" + f);
        text = text.trim();
        log.info("全局记忆导入预览 {}（{} 字节 / {} 字符）", f, size, text.length());
        Map<String, Object> m = new LinkedHashMap();
        m.put("ok", true);
        m.put("path", f.toString());
        m.put("chars", text.length());
        m.put("content", text);
        m.put("budget", cfg.globalMemoryMaxChars);
        m.put("overBudget", text.length() > cfg.globalMemoryMaxChars);
        return m;
    }

    // ---- 技能库（第六十二批）：平台级 SKILL.md，与具体 Agent 无关 ----
    /**
     * 存取与目录层构建都在 SkillManager（正文 runtime/data/skills/<名字>/SKILL.md，登记 config/skills.yaml）。
     * 交付口径与 MCP 那套分开：技能不下发到各家 CLI 的配置文件——它是纯提示词注入，
     * 天然 agent 无关；要补的只有读文件那一环（skills 根目录并入附加可读目录链路）。
     */
    @GetMapping("/api/skills")
    Map<String, Object> skills() {
        Map<String, Object> m = new LinkedHashMap();
        m.put("skills", com.agenthub.cfg.SkillManager.list(cfg));
        m.put("budget", cfg.skillsMaxChars);
        // 点名技能的全文预算（第六十三批）：界面「本次必带全文」那一栏据此提示，超了会截断/跳过。
        m.put("pinnedBudget", cfg.skillsPinnedMaxChars);
        m.put("dir", com.agenthub.cfg.SkillManager.skillsRoot(cfg).toString());
        return m;
    }

    /** 单条读出（编辑框用）：正文剥掉 front-matter，描述从 front-matter 来。 */
    @GetMapping("/api/skills/item")
    Map<String, Object> skillItem(@RequestParam String name) {
        try {
            Map<String, Object> r = com.agenthub.cfg.SkillManager.readBody(cfg, name);
            if (!r.containsKey("error")) r.put("budget", cfg.skillsMaxChars);
            return r;
        } catch (Exception e) {
            return errorJson("读不出来：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /** 新建/更新（oldName 给了＝改名）。content 里自带 front-matter 也认（剥掉、描述当兜底）。 */
    @PostMapping("/api/skills")
    Map<String, Object> saveSkill(@RequestBody Map<String, Object> body) {
        String name = String.valueOf(body.getOrDefault("name", "")).strip();
        String oldName = String.valueOf(body.getOrDefault("oldName", "")).strip();
        if (oldName.equals("null")) oldName = "";
        String description = String.valueOf(body.getOrDefault("description", "")).strip();
        if (description.equals("null")) description = "";
        String content = String.valueOf(body.getOrDefault("content", ""));
        boolean enabled = !body.containsKey("enabled") || Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        String scope = String.valueOf(body.getOrDefault("scope", "global")).strip();
        List<String> ws = new ArrayList<>();
        if (body.get("workspaces") instanceof List<?> l) {
            for (Object x : l) ws.add(String.valueOf(x));
        }
        Map<String, Object> r = com.agenthub.cfg.SkillManager.save(cfg, oldName, name, description, content,
            enabled, scope, ws);
        if (r.containsKey("error")) return r;
        log.info("技能 {} 已保存（界面）", name);
        return r;
    }

    @PostMapping("/api/skills/toggle")
    Map<String, Object> toggleSkill(@RequestBody Map<String, Object> body) {
        String name = String.valueOf(body.getOrDefault("name", "")).strip();
        boolean enabled = Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        return com.agenthub.cfg.SkillManager.setEnabled(cfg, name, enabled);
    }

    @PostMapping("/api/skills/remove")
    Map<String, Object> removeSkill(@RequestBody Map<String, Object> body) {
        String name = String.valueOf(body.getOrDefault("name", "")).strip();
        if (name.isEmpty()) return errorJson("要删的技能名为空");
        return com.agenthub.cfg.SkillManager.remove(cfg, name);
    }

    /**
     * 从本机一个 SKILL.md/文本文件读进来（"把别处现成的技能导进来"）。只读不写：内容回界面填进编辑框，
     * 看过再点保存——与全局记忆导入同一个口径。围栏与 1MB 上限同 global/import（docs/10 §6.1-S2 的教训）。
     */
    @PostMapping("/api/skills/import")
    Map<String, Object> importSkill(@RequestBody Map<String, Object> body) {
        String raw = String.valueOf(body.getOrDefault("path", "")).trim();
        if (raw.isEmpty() || raw.equals("null")) return errorJson("要导入的文件路径为空");
        java.nio.file.Path f;
        try { f = java.nio.file.Path.of(raw); }
        catch (Exception e) { return errorJson("路径写法不对：" + e.getMessage()); }
        if (!java.nio.file.Files.isRegularFile(f)) return errorJson("这不是一个存在的文件：" + f);
        String fenced = com.agenthub.workspace.FsBrowser.refuseAbs(f, readFences());
        if (fenced != null) {
            log.warn("技能导入被围栏挡住：{}", f);
            Map<String, Object> out = new LinkedHashMap();
            out.put("ok", false);
            out.put("refused", true);
            out.put("path", f.toString());
            out.put("error", "这个文件不让从界面里读正文：" + fenced);
            return out;
        }
        long size;
        try { size = java.nio.file.Files.size(f); } catch (Exception e) { size = -1; }
        if (size > 1_048_576L) {
            return errorJson("文件 " + size + " 字节，超过 1 MB，不像一份技能说明；先手工裁一下再导入");
        }
        String text = com.agenthub.workspace.ProjectBrief.read(f);
        if (text == null) return errorJson("读不出来（权限或编码问题）：" + f);
        // 自带 front-matter 就把 name/description 顺出来填进编辑框（保存时 SkillManager 还会再剥一遍，双保险）
        String[] fb = com.agenthub.cfg.SkillManager.splitFront(text);
        Map<String, Object> m = new LinkedHashMap();
        m.put("ok", true);
        m.put("path", f.toString());
        m.put("chars", text.length());
        m.put("content", text);
        m.put("description", fb[0] == null ? "" : com.agenthub.cfg.SkillManager.frontDescription(fb[0]));
        m.put("name", fb[0] == null ? "" : com.agenthub.cfg.SkillManager.frontName(fb[0]));
        return m;
    }

    // ---- 技能市场（第六十六批）：第三方 GitHub 技能仓库的浏览与安装 ----
    /**
     * 仓库名单与元数据归 SkillMarket（内置精选 + config/skills-market.yaml + GitHub API 缓存）。
     * 浏览＝git 浅克隆到 runtime/data/skills-market/repos/ 再扫含 SKILL.md 的目录；
     * 安装＝勾选的目录整棵复制进技能库（SkillManager.installFromDir）。平台只复制文件，
     * 不执行仓库里的任何脚本——装进来的技能跟手写的同一待遇。
     */
    @GetMapping("/api/skills/market")
    Map<String, Object> marketList() {
        return com.agenthub.cfg.SkillMarket.catalog(cfg);
    }

    @PostMapping("/api/skills/market/repos")
    Map<String, Object> marketAddRepo(@RequestBody Map<String, Object> body) {
        String repo = String.valueOf(body.getOrDefault("repo", "")).strip();
        return com.agenthub.cfg.SkillMarket.addRepo(cfg, repo);
    }

    @PostMapping("/api/skills/market/repos/remove")
    Map<String, Object> marketRemoveRepo(@RequestBody Map<String, Object> body) {
        String repo = String.valueOf(body.getOrDefault("repo", "")).strip();
        return com.agenthub.cfg.SkillMarket.removeRepo(cfg, repo);
    }

    @PostMapping("/api/skills/market/refresh")
    Map<String, Object> marketRefresh() {
        return com.agenthub.cfg.SkillMarket.refreshMeta(cfg);
    }

    @PostMapping("/api/skills/market/browse")
    Map<String, Object> marketBrowse(@RequestBody Map<String, Object> body) {
        String repo = String.valueOf(body.getOrDefault("repo", "")).strip();
        boolean force = Boolean.parseBoolean(String.valueOf(body.getOrDefault("force", "false")));
        return com.agenthub.cfg.SkillMarket.browse(cfg, repo, force);
    }

    @PostMapping("/api/skills/market/install")
    Map<String, Object> marketInstall(@RequestBody Map<String, Object> body) {
        String repo = String.valueOf(body.getOrDefault("repo", "")).strip();
        List<String> names = new ArrayList<>();
        if (body.get("names") instanceof List<?> l) for (Object x : l) names.add(String.valueOf(x));
        String scope = String.valueOf(body.getOrDefault("scope", "global")).strip();
        List<String> ws = new ArrayList<>();
        if (body.get("workspaces") instanceof List<?> l) for (Object x : l) ws.add(String.valueOf(x));
        boolean overwrite = Boolean.parseBoolean(String.valueOf(body.getOrDefault("overwrite", "false")));
        Map<String, Object> r = com.agenthub.cfg.SkillMarket.install(cfg, repo, names, true, scope, ws, overwrite);
        if (r.containsKey("ok") && Boolean.TRUE.equals(r.get("ok")))
            log.info("技能市场安装完成：{} 从 {}，成功 {} 条", names, repo, r.get("installed"));
        return r;
    }

    // ---- 附加可读目录（工作区之外、用户点名允许 Agent 读的目录，第四十五批） ----
    /**
     * 这一份名单是**全局**的：登记一次，之后每条任务（无论哪个工作区、哪条会话）都带上。
     * 之所以不做成"每次任务单独勾"：用户要的是「F 盘那份需求文档随时能读」，而不是每问一次重选一遍。
     * 只放宽读：写文件仍然只在任务工作区内——两件事分开，才不会变成"登记一个目录就能往那儿写"。
     * <p>supported 列出真正认这一项（agents.yaml 里配了 extraDirArgs）的通道：界面上要把这件事写出来，
     * 否则用户登记完、换成 ACP 通道问，又会得到一句"读不到"却不知道为什么。
     */
    @GetMapping("/api/read-dirs")
    Map<String, Object> readDirs() {
        List<Map<String, Object>> dirs = new ArrayList<>();
        for (var r : db.listReadDirs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("path", r.path());
            m.put("addedAt", r.addedAt());
            // 登记之后目录可能被删/改名：这里如实报，不替用户猜一个新路径
            m.put("exists", java.nio.file.Files.isDirectory(java.nio.file.Path.of(r.path())));
            dirs.add(m);
        }
        List<Map<String, Object>> supported = new ArrayList<>();
        for (AgentProfile p : cfg.agents.values()) {
            if (!p.enabled() || !p.takesExtraDirs()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("name", p.name());
            supported.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dirs", dirs);
        out.put("supported", supported);
        return out;
    }

    /**
     * 登记一个附加可读目录。只收绝对路径：相对路径按服务进程的当前目录解析，用户根本不知道那是哪儿，
     * 登记出来的东西和他以为的绝不是同一个。目录必须真实存在——登记一个不存在的路径只会让之后每条任务
     * 多一行"它不在了"，不如现在直说。
     */
    @PostMapping("/api/read-dirs")
    Map<String, Object> addReadDir(@RequestBody Map<String, Object> body) {
        String raw = String.valueOf(body.getOrDefault("path", "")).trim();
        if (raw.isEmpty() || raw.equals("null")) return errorJson("path 不能为空");
        java.nio.file.Path p;
        try {
            p = java.nio.file.Path.of(raw);
        } catch (Exception e) {
            return errorJson("路径写法不对：" + e.getMessage());
        }
        if (!p.isAbsolute()) {
            return errorJson("请给绝对路径（例：F:\\company_project\\netinfo\\招商）：相对路径会按服务进程的当前目录解析，"
                + "那多半不是你想要的目录");
        }
        String key = PathKey.of(raw);
        if (!java.nio.file.Files.isDirectory(java.nio.file.Path.of(key))) {
            return errorJson(java.nio.file.Files.exists(java.nio.file.Path.of(key))
                ? "这个路径是个文件，不是目录：" + key + "（要读文件的话，登记它所在的目录）"
                : "目录不存在：" + key);
        }
        var dir = db.addReadDir(key);
        log.info("登记附加可读目录 #{} {}", dir.id(), dir.path());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("dir", Map.of("id", dir.id(), "path", dir.path()));
        m.put("dirs", readDirs().get("dirs"));
        return m;
    }

    /** 摘掉一条附加目录登记。只删这一行：之前读过的记录、任务时间线一律不动。 */
    @DeleteMapping("/api/read-dirs/{id}")
    Map<String, Object> removeReadDir(@PathVariable long id) {
        boolean ok = db.removeReadDir(id);
        log.info("删除附加可读目录 #{} → {}", id, ok ? "已删除" : "本来就不在");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("dirs", readDirs().get("dirs"));
        return m;
    }

    // ---- 会话：一个工作区下的一串连续提问（带记忆，能接着上次问） ----
    /**
     * 侧栏结构：工作区 → 它下面的会话。
     * 名单＝**登记过的工作区 ∪ 有过会话的目录**：只登记、还没开过会话的工作区也要出现在树里，
     * 否则从「工作区」点「去会话」过来左边根本没有它，第一条会话开不出去。
     * 分组键走 PathKey 归一：会话里存的写法可能和登记表差个斜杠或结尾分隔符，不归一会出现同目录两组。
     * 隐藏档（第五十二批）：登记过且被用户隐藏的工作区，<b>连它名下已有的会话一起不列</b>——
     * 这是「会话页太多了」那一刀的效果。没登记过的目录（下面那半份名单）没有隐藏这一说，照旧列出来；
     * 库里一行都没删，在「工作区」页点「恢复显示」，这一组会话当场回来。
     */
    @GetMapping("/api/sessions/tree")
    List<Map<String, Object>> sessionTree() {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> hiddenWs = new java.util.HashSet<>();
        LinkedHashMap<String, List<Models.Session>> byWs = new LinkedHashMap<>();
        for (Models.Workspace w : db.listWorkspaces()) {
            String k = PathKey.of(w.path());
            if (k == null) continue;
            names.put(k, w.name());
            if (w.hidden()) hiddenWs.add(k);
            byWs.putIfAbsent(k, new ArrayList<>());
        }
        for (String raw : db.sessionsWorkspacePaths().keySet()) {
            String k = (raw == null || raw.isBlank()) ? "" : PathKey.of(raw);
            if (k == null) k = "";
            byWs.computeIfAbsent(k, x -> new ArrayList<>()).addAll(db.sessionsByWorkspace(raw));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (var en : byWs.entrySet()) {
            if (hiddenWs.contains(en.getKey())) continue;
            String key = en.getKey();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", key);
            m.put("name", key.isEmpty() ? "（不绑定目录的会话）"
                : names.getOrDefault(key, baseNameOf(key)));
            m.put("registered", names.containsKey(key));
            Models.Workspace w = key.isEmpty() ? null : db.wsByPath(key);
            m.put("memory", w == null ? null : w.memory());
            // 侧栏那一组的「删」按钮要分清两条路：登记过的走 /api/workspaces/{id}（可以先只删登记），
            // 没登记的只能按路径删名下会话与轮次。所以这里必须把登记号带下去，不然前端只能猜。
            m.put("workspaceId", w == null ? null : w.id());
            m.put("sessions", en.getValue().stream().map(this::sessionJson).toList());
            m.put("msgTotal", en.getValue().stream().mapToInt(Models.Session::msgCount).sum());
            m.put("lastActive", en.getValue().stream().mapToLong(Models.Session::updatedAt).max().orElse(0L));
            out.add(m);
        }
        out.sort((a, b) -> Long.compare((Long) b.get("lastActive"), (Long) a.get("lastActive")));
        return out;
    }
    /** 取路径最后一段当显示名（Windows 与 POSIX 分隔符都认，结尾多带的斜杠先剥掉）。
     *  纯字符串活，不碰文件系统——根目录、还没建的目录也要能给个名字，所以这里不许加 exists 判断。 */
    private static String baseNameOf(String p) {
        String s = p.replaceAll("[\\\\/]+$", "");
        int i = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return i < 0 ? s : s.substring(i + 1);
    }

    /** 会话列表。workspace 是可选过滤（按工作区路径），不传＝全部；
     *  每条只做 sessionJson 那层包装，正文不在这里出——列表要的是标题和时间。 */
    @GetMapping("/api/sessions")
    List<Map<String, Object>> sessionList(@RequestParam(required = false) String workspace) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Models.Session s : sessions.list(workspace)) out.add(sessionJson(s));
        return out;
    }

    /**
     * 会话详情：会话行 + 最近 200 条消息 + 记忆各层的当前状态。
     * 消息每条带 ctx 标记：false＝这句不喂给下一轮（失败回复、分类器标签），界面上必须标出来——
     * 用户得看得见「这条没答上」，否则他会以为模型记住了一个根本没进上下文的答案。
     * 会话不存在回 error 字段（不是 HTTP 404）：前端统一按返回体里的 error 键判。
     */
    @GetMapping("/api/sessions/{id}")
    Map<String, Object> sessionDetail(@PathVariable String id) {
        Models.Session s = sessions.get(id);
        if (s == null) return Map.of("error", "会话不存在: " + id);
        Map<String, Object> m = sessionJson(s);
        m.put("messages", messageJson(sessions.messages(id, 200)));
        m.put("memoryLayers", sessions.memoryLayers(id, ""));
        return m;
    }

    /** 全历史搜索用户指令。普通详情仍只取最近 200 条；只有搜索才一次读全会话并在内存分轮。
     *  最多回 100 个命中轮，但 totalMatches 是真实总数，界面必须把截断说清楚。 */
    @GetMapping("/api/sessions/{id}/round-search")
    Map<String, Object> sessionRoundSearch(@PathVariable String id, @RequestParam(defaultValue = "") String q) {
        if (sessions.get(id) == null) return Map.of("error", "会话不存在: " + id);
        SessionService.RoundSearchResult r = sessions.searchRounds(id, q);
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (SessionService.RoundHit hit : r.rounds()) {
            Map<String, Object> jr = new LinkedHashMap<>();
            jr.put("roundNo", hit.roundNo());
            jr.put("items", messageJson(hit.items()));
            rounds.add(jr);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalRounds", r.totalRounds());
        out.put("totalMatches", r.totalMatches());
        out.put("truncated", r.truncated());
        out.put("rounds", rounds);
        return out;
    }

    /** 会话导出成 Markdown（W9）：正文回在 JSON 里由浏览器下载，平台不落盘、不替用户选目录。
     *  文件名里的会话标题只留字母数字与汉字，其余一律换成下划线——标题是用户随手的输入，
     *  不能让它带着路径分隔符或控制字符进下载文件名。 */
    @GetMapping("/api/sessions/{id}/export")
    Map<String, Object> sessionExport(@PathVariable String id) {
        Models.Session s = sessions.get(id);
        if (s == null) return Map.of("error", "会话不存在: " + id);
        SessionService.SessionExport e = sessions.exportMarkdown(id);
        String title = s.title() == null ? "" : s.title();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < title.length() && i < 40; i++) {
            char c = title.charAt(i);
            sb.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        String name = sb.toString().replaceAll("_+", "_").replaceAll("^_|_$", "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("markdown", e.markdown());
        out.put("rounds", e.rounds());
        out.put("messages", e.messages());
        out.put("filename", (name.isEmpty() ? "会话" : name) + "-" + id + ".md");
        return out;
    }

    private static List<Map<String, Object>> messageJson(List<Models.Message> messages) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        for (Models.Message msg : messages) {
            Map<String, Object> jm = new LinkedHashMap<>();
            jm.put("id", msg.id()); jm.put("role", msg.role()); jm.put("taskId", msg.taskId());
            jm.put("content", msg.content()); jm.put("ts", msg.ts());
            jm.put("ctx", msg.ctx());     // false＝这句不喂给下一轮（失败/未通过体检），界面上要标出来
            msgs.add(jm);
        }
        return msgs;
    }

    /** 读布尔档：body 里没这个键＝用旧值（会话的执行档是"改哪档写哪档"，不是整表覆盖）。 */
    private static boolean flag(Map<String, Object> body, String key, boolean cur) {
        return body.containsKey(key) ? Boolean.TRUE.equals(body.get(key)) : cur;
    }

    /** 读名单：键缺席＝沿用这一条会话原来的赛马名单；给了空数组＝明确清空。 */
    @SuppressWarnings("unchecked")
    private static List<String> strList(Map<String, Object> body, String key, List<String> cur) {
        if (!body.containsKey(key)) return cur == null ? List.of() : cur;
        Object v = body.get(key);
        if (!(v instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : list) if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
        return out;
    }

    /** 新建会话（先在会话页建好、再发问的那条路）。执行档在这里定一次：
     *  budgetZero / allowWrite / fanout / chain 都用 Boolean.TRUE.equals——没带键就是 false。
     *  这一点与 PATCH 那个接口相反（那边「没带键＝沿用旧值」，见 flag/strList），别把两边的读法抄混。 */
    @PostMapping("/api/sessions")
    Map<String, Object> createSession(@RequestBody Map<String, Object> body) {
        try {
            Models.Session s = sessions.create(
                strOrNull(body.get("workspace")), strOrNull(body.get("title")),
                strOrNull(body.get("agent")), strOrNull(body.get("model")),
                Boolean.TRUE.equals(body.get("budgetZero")),
                Boolean.TRUE.equals(body.get("allowWrite")),
                Boolean.TRUE.equals(body.get("fanout")), strList(body, "fanoutAgents", null),
                Boolean.TRUE.equals(body.get("chain")), strOrNull(body.get("reviewer")));
            return sessionJson(s);
        } catch (RuntimeException e) {
            log.warn("创建会话失败 body={}: {}", body, e.toString());
            return errorJson(TaskService.rootMsg(e));
        }
    }

    /** 改会话的执行档（通道/模型/免费档/写档/赛马名单/串联）与标题；不碰记忆。缺席的键沿用原值。 */
    @PatchMapping("/api/sessions/{id}")
    Map<String, Object> patchSession(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Models.Session s = sessions.get(id);
        if (s == null) return Map.of("error", "会话不存在: " + id);
        sessions.updateConfig(id,
            body.containsKey("title") ? strOrNull(body.get("title")) : s.title(),
            body.containsKey("agent") ? strOrNull(body.get("agent")) : s.agentId(),
            body.containsKey("model") ? strOrNull(body.get("model")) : s.model(),
            // mode 的「没带键＝不动」与 model 不同：updateConfig 里 null 是哨兵（不动）、空串才是清空，
            // 所以这里不许再用 strOrNull（它把 "" 折成 null，界面就永远清不掉点名、回不到通道默认）。
            body.containsKey("mode") ? (body.get("mode") == null ? "" : String.valueOf(body.get("mode"))) : null,
            flag(body, "budgetZero", s.budgetZero()), flag(body, "allowWrite", s.allowWrite()),
            flag(body, "fanout", s.fanout()), strList(body, "fanoutAgents", s.fanoutAgents()),
            flag(body, "chain", s.chain()),
            body.containsKey("reviewer") ? strOrNull(body.get("reviewer")) : s.reviewAgent());
        // 「方案 → 实现」偏好存在自己的小表里（不动 sessions 表）：带了哪个键就改哪个
        if (body.containsKey("plan") || body.containsKey("planner") || body.containsKey("plannerModel")) {
            com.agenthub.orchest.ChainPrefs.Plan cur = chainPrefs.get(id);
            chainPrefs.set(id,
                body.containsKey("plan") ? Boolean.TRUE.equals(body.get("plan")) : cur.plan(),
                body.containsKey("planner") ? strOrNull(body.get("planner")) : cur.planner(),
                body.containsKey("plannerModel") ? strOrNull(body.get("plannerModel")) : cur.plannerModel());
        }
        return sessionJson(sessions.get(id));
    }

    /** 在会话里提问：平台自动把工作区记忆 + 会话摘要 + 前面的原文一起带上；body 里可带 attachments 贴图。 */
    @PostMapping("/api/sessions/{id}/ask")
    Map<String, Object> askSession(@PathVariable String id, @RequestBody Map<String, Object> body) {
        try {
            // agent / model 是「这一次用」那一栏点名的（第五十六批①）：只有这一条跟着它们走，
            // 会话自己绑的那一对不改；不传＝跟随会话。空串按不传处理，别把「没点」当成「点了一家空的」。
            Task t = sessions.ask(id, String.valueOf(body.getOrDefault("prompt", "")),
                imagesFrom(body.get("attachments")), strOrNull(body.get("agent")), strOrNull(body.get("model")),
                strOrNull(body.get("mode")));
            return taskJson(t);
        } catch (RuntimeException e) {
            log.warn("会话 {} 提问失败: {}", id, e.toString());
            return errorJson(TaskService.rootMsg(e));
        }
    }

    /** 会话里排着队的问句（上一轮没跑完时先排这里；点「提问」返回的 state=queued 就是排上了）。 */
    @GetMapping("/api/sessions/{id}/queue")
    Map<String, Object> sessionQueue(@PathVariable String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("session", id);
        m.put("items", sessions.queued(id));
        return m;
    }

    /** 撤掉一条还没发出去的排队问句；已经开始跑的会返回 ok=false（那要去任务里取消）。 */
    @DeleteMapping("/api/sessions/{id}/queue/{qid}")
    Map<String, Object> cancelQueued(@PathVariable String id, @PathVariable String qid) {
        boolean ok = sessions.cancelQueued(id, qid);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("remaining", sessions.queued(id).size());
        if (!ok) m.put("error", "这条已经轮到了或不在队列里；要停它请到任务里取消");
        return m;
    }

    /** 记忆面板：这次会注入哪几层、各多少字符（用户要能看见"它到底记住了什么"）。 */
    @GetMapping("/api/sessions/{id}/memory")
    Map<String, Object> sessionMemory(@PathVariable String id,
                                      @RequestParam(required = false) String prompt) {
        Map<String, Object> m = new LinkedHashMap<>();
        Models.Session s = sessions.get(id);
        if (s == null) return Map.of("error", "会话不存在: " + id);
        m.put("summary", s.memory());
        m.put("sumUpto", s.sumUpto());
        m.put("layers", sessions.memoryLayers(id, prompt == null ? "" : prompt));
        return m;
    }

    /** 用户手动改写会话摘要（平台压得不准时可以直接改）。 */
    @PutMapping("/api/sessions/{id}/memory")
    Map<String, Object> putSessionMemory(@PathVariable String id, @RequestBody Map<String, Object> body) {
        try {
            sessions.setMemory(id, String.valueOf(body.getOrDefault("memory", "")));
            return Map.of("ok", true);
        } catch (RuntimeException e) { return errorJson(TaskService.rootMsg(e)); }
    }

    /**
     * 删会话的**预演**：这条会话名下的任务、档案目录、patch、工作树各是什么、一共多大。
     * 只读，一个字都不删——界面上先把清单摊开，用户勾选后才走 DELETE。
     */
    @GetMapping("/api/sessions/{id}/purge-preview")
    Map<String, Object> sessionPurgePreview(@PathVariable String id) {
        if (db.getSession(id) == null) return Map.of("error", "会话不存在: " + id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", id);
        m.put("preview", purge.sessionPlan(id).json());
        return m;
    }

    /**
     * 删会话。默认只删记录（消息与会话行），任务记录与磁盘档案留着——那是运行留痕。
     * {@code purge=true} 才连带删磁盘，且必须同时 {@code confirm=true}（两段式，跟交付物落地一个口径）。
     * 无论怎么勾，**围栏外的东西一律不碰**：工作区指向的工程目录永远不在平台目录清单里。
     */
    @DeleteMapping("/api/sessions/{id}")
    Map<String, Object> deleteSession(@PathVariable String id,
                                      @RequestParam(defaultValue = "false") boolean purgeFiles,
                                      @RequestParam(defaultValue = "false") boolean confirm) {
        if (purgeFiles && !confirm) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", false);
            m.put("needConfirm", true);
            m.put("error", "连带删除磁盘文件是不可恢复的操作：请先取预演，再带 confirm=true 重来一次");
            m.put("preview", purge.sessionPlan(id).json());
            return m;
        }
        // 会话都没了，还排着的问句不能留给下一次同号会话冒出来。
        sessions.clearQueue(id);
        return purge.session(id, purgeFiles);
    }

    /** 会话行的对外形状（列表、详情、新建、改档都走它，字段一处改处处一致）。
     *  只出会话自己的设置与计数，不出正文，正文在 sessionDetail 的 messages 里。
     *  memory 与 sumUpto 一起出：前者是摘要文本，后者是「摘要已经吃到第几条消息」的游标，
     *  界面拿这两个值判「哪一段历史被压缩掉了、哪一段还是原文」。 */
    Map<String, Object> sessionJson(Models.Session s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id()); m.put("workspace", s.workspacePath()); m.put("title", s.title());
        m.put("agentId", s.agentId()); m.put("model", s.model()); m.put("mode", s.mode());
        m.put("memory", s.memory()); m.put("sumUpto", s.sumUpto());
        m.put("budgetZero", s.budgetZero()); m.put("allowWrite", s.allowWrite());
        m.put("fanout", s.fanout()); m.put("fanoutAgents", s.fanoutAgents());
        m.put("chain", s.chain()); m.put("reviewAgent", s.reviewAgent());
        if (chainPrefs != null) {   // 「方案 → 实现」偏好：没装配（极早期启动）时当没勾
            com.agenthub.orchest.ChainPrefs.Plan p = chainPrefs.get(s.id());
            m.put("plan", p.plan()); m.put("planner", p.planner()); m.put("plannerModel", p.plannerModel());
        }
        m.put("msgCount", s.msgCount()); m.put("createdAt", s.createdAt()); m.put("updatedAt", s.updatedAt());
        return m;
    }

    // ---- 模型候选：选执行 Agent 时能点名用它自带的免费模型 ----
    /**
     * refresh=true（界面上的「立即重读」）：把这一家排进后台重读队列，本次照样先回手上的名单。
     * 读名单一律不在这个请求线程上做——过去冷缓存时点一下要现场等 3 秒，几家一起点还会把 ACP 握手挤超时。
     */
    @GetMapping("/api/agents/{id}/models")
    Map<String, Object> agentModels(@PathVariable String id,
                                    @RequestParam(defaultValue = "false") boolean refresh) {
        ModelCatalog.Catalog c = models.forAgent(id, refresh);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("agentId", c.agentId());
        m.put("selectable", c.selectable());
        m.put("source", c.source());
        m.put("reason", c.reason());
        // 名单是哪一刻读到的、是否已过期、是否正在后台重读：界面拿这三个数显示"名单读于 3 分钟前"，
        // 而不是让用户在"只有默认项"的半截名单前自己猜是不是没加载完。
        m.put("at", c.at());
        m.put("stale", c.stale());
        m.put("refreshing", c.refreshing());
        // 默认模型由各来源自己给真相（网关=平台配的 model，ACP=session/new 回读的 currentValue），
        // 不知道就是 null——界面显示"通道/网关自己的默认"，不拿名单第一项冒充。
        m.put("defaultModel", c.defaultModel());
        // 会话模式候选（第七十九批）：ACP 探测成功那轮顺手落盘（dataDir/modelprobe/<id>/modes.json）；
        // 没这份文件＝这家从没报过模式，界面把「模式」下拉藏起来，而不是摆一个空的。
        try {
            java.nio.file.Path mf = cfg.dataDir.resolve("modelprobe").resolve(id).resolve("modes.json");
            if (java.nio.file.Files.exists(mf)) {
                m.put("modes", new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(mf.toFile(), java.util.List.class));
            }
        } catch (Exception ignore) { /* 读不到就当没报，绝不为下拉编模式名 */ }
        List<Map<String, Object>> list = new ArrayList<>();
        // 分组信息（第七十一批）：group 空＝老口径平铺；"default"＝8317，其余＝模型平台 id。
        // groups 供前端拼 optgroup 标题（default→llmGateway (8317)，平台 id→平台名），顺序按名单里首次出现排。
        List<Map<String, Object>> groups = new ArrayList<>();
        java.util.Set<String> seenGroups = new java.util.LinkedHashSet<>();
        for (ModelCatalog.Model x : c.models()) {
            Map<String, Object> jm = new LinkedHashMap<>();
            jm.put("id", x.id()); jm.put("label", x.label());
            jm.put("costTier", x.costTier()); jm.put("note", x.note());
            // 费率原话（只有部分 ACP 通道在握手回包里给）；空串＝这一家没上报，界面要显示成"未上报"，不能显示成免费。
            jm.put("price", x.price());
            // usable=false＝看得见但点不了名（Qoder 桌面版配的自定义模型，这一家 CLI 不认）。
            // 名单原样带给界面，是为了让「为什么不能选」有得看，而不是悄悄不给看。
            jm.put("usable", x.usable());
            jm.put("group", x.group());
            if (x.group() != null && !x.group().isEmpty() && seenGroups.add(x.group())) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("id", x.group());
                g.put("name", "default".equals(x.group()) ? "llmGateway (8317)" : groupName(x.group()));
                groups.add(g);
            }
            list.add(jm);
        }
        // 这一家带图时要点名视觉模型、而它自己的名单里一个视觉款都没有 → 把网关的视觉款补进下拉（第四十四批⑪）。
        // 判据与下发闸门同源（Config.imageNamedModelRequired → imageLandsOnGatewayModel）：带图通道的图最终都由
        // 8317 那台被点名的模型读，所以补的是**裸网关名单**（gatewayModels，不带 @平台后缀）——
        // composite id 混进 CLI 通道的参数里就是一场必炸的点名。剥后缀判重与判视觉，防的是名单里已带后缀的项。
        // 补进来的只是**可点名的名字**，不改变任何判定：能不能发仍由 imageGate 按同一份特征词判。
        if (cfg.imageNamedModelRequired(id)) {
            boolean hasVision = list.stream().anyMatch(x ->
                cfg.visionNameMatched(com.agenthub.core.Models.bareModelName(String.valueOf(x.get("id")))));
            if (!hasVision) {
                for (ModelCatalog.Model gm : models.gatewayModels(false).models()) {
                    if (!cfg.visionNameMatched(gm.id())) continue;
                    boolean dup = list.stream().anyMatch(x ->
                        gm.id().equals(com.agenthub.core.Models.bareModelName(String.valueOf(x.get("id")))));
                    if (dup) continue;
                    Map<String, Object> jm = new LinkedHashMap<>();
                    jm.put("id", gm.id()); jm.put("label", gm.label());
                    jm.put("costTier", gm.costTier());
                    jm.put("note", "本机网关的视觉模型：这一家的图最终由网关读，带图时点名这一款（它不在 "
                        + id + " 自报的名单里，能不能真落到模型上由下发闸门与网关说了算）");
                    jm.put("price", gm.price());
                    jm.put("usable", true);
                    list.add(jm);
                }
            }
        }
        m.put("models", list);
        m.put("groups", groups);
        return m;
    }

    /** 平台 id → 平台名（分组标题用）；查不到原样回 id，不编名字。 */
    private String groupName(String pid) {
        var p = cfg.providers.get(pid);
        return p == null ? pid : p.name();
    }

    // ---- 运行指标 ----
    @GetMapping("/api/metrics/summary")
    Map<String, Object> metricsSummary(@RequestParam(defaultValue = "200") int window) {
        Map<String, Object> m = new LinkedHashMap<>(db.metricsSummary(window));
        List<Map<String, Object>> kinds = new ArrayList<>();
        for (Map<String, Object> e : (List<Map<String, Object>>) m.getOrDefault("errorKinds", List.of())) {
            Map<String, Object> copy = new LinkedHashMap<>(e);
            Errors.Classified c = Errors.classify(String.valueOf(e.get("kind")));
            copy.put("title", c.title());
            copy.put("advice", c.advice());
            kinds.add(copy);
        }
        m.put("errorKinds", kinds);
        // 按工具：每任务存的是一行 {"工具名":[次,成,败]}，SQL 聚合不了 JSON，取原文在内存里按名字累加。
        // 编排父任务那份已经在 Db.toolsJsonIn 里排除掉了，不然一次调用会被数成两次。
        Map<String, long[]> byTool = new LinkedHashMap<>();
        for (String raw : db.toolsJsonIn(window)) {
            try {
                var fields = om.readTree(raw).fields();
                while (fields.hasNext()) {
                    var en = fields.next();
                    long[] a = byTool.computeIfAbsent(en.getKey(), k -> new long[3]);
                    var v = en.getValue();
                    a[0] += v.path(0).asLong(0); a[1] += v.path(1).asLong(0); a[2] += v.path(2).asLong(0);
                }
            } catch (Exception ignore) {}
        }
        List<Map<String, Object>> perTool = new ArrayList<>();
        byTool.entrySet().stream()
            .sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]))
            .limit(30).forEach(en -> {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("tool", en.getKey()); t.put("calls", en.getValue()[0]);
                t.put("ok", en.getValue()[1]); t.put("fail", en.getValue()[2]);
                perTool.add(t);
            });
        m.put("perTool", perTool);
        m.put("archiveDir", cfg.archiveDir.toString());
        m.put("logFile", cfg.logDir.resolve("agenthub.log").toString());
        return m;
    }

    @GetMapping("/api/metrics/{id}")
    Map<String, Object> metricFor(@PathVariable String id) { return db.metricFor(id); }

    /** 供 stop.bat 优雅停服（仅监听 127.0.0.1，无外部暴露面）。
     *  平台模式下返回 ok=false 并说明原因，不退出——这个 JVM 里还有网关和测试系统。
     *  <p>现在必须带 {@code {"confirm":"shutdown"}} 才肯关机（docs/10 §6.1-S5）。理由：这一条原来谁 POST 一下
     *  整个平台就退出，而浏览器里一行没有 body 的 form 就能 POST 过来——它不属于「本机自己人」那种请求。
     *  加了 confirm 之后，误触与跨站表单都停在门口；stop.bat 带这个词照旧一条命令停服，没多任何步骤。 */
    @PostMapping("/api/shutdown")
    Map<String, Object> shutdown(@RequestBody(required = false) Map<String, Object> body) {
        if (!allowShutdown) {
            return Map.of("ok", false, "error", "平台模式下不提供单应用关机（agenthub.allow-shutdown=false）");
        }
        String confirm = body == null ? "" : String.valueOf(body.getOrDefault("confirm", "")).trim();
        if (!"shutdown".equals(confirm)) {
            return Map.of("ok", false, "error",
                "关机要明白地带 confirm=shutdown：这一条会带走整个平台进程。"
                    + "日常停服请跑 deploy\\bin\\stop.bat（它已经带上这个词），"
                    + "手工调用就是 curl -X POST http://127.0.0.1:" + cfg.serverPort
                    + "/api/shutdown -H \"Content-Type: application/json\" -d \"{\\\"confirm\\\":\\\"shutdown\\\"}\"");
        }
        log.warn("收到带确认的关机请求（confirm=shutdown），300 毫秒后退出进程");
        new Thread(() -> { try { Thread.sleep(300); } catch (Exception ignore) {} System.exit(0); }, "shutdown").start();
        return Map.of("ok", true, "msg", "agenthub 正在退出");
    }

    // ---- 操作手册与截图（文档在运行根的 docs/ 里，界面直接读磁盘，不再复制进 jar） ----
    @GetMapping(value = "/manual", produces = "text/html;charset=UTF-8")
    ResponseEntity<byte[]> manual() throws Exception {
        Path p = cfg.root.resolve("docs").resolve("05-操作手册.html");
        if (!Files.isRegularFile(p)) {
            log.warn("手册缺失 {}", p);
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Files.readAllBytes(p));
    }

    /** 手册里的图片是相对路径 screenshots/xxx.png，从 /manual 打开时会请求到这里。文件名白名单，防目录穿越。 */
    @GetMapping("/screenshots/{name}")
    ResponseEntity<byte[]> screenshot(@PathVariable String name) throws Exception {
        if (!name.matches("[0-9A-Za-z._-]{1,80}\\.png")) return ResponseEntity.badRequest().build();
        Path dir = cfg.root.resolve("docs").resolve("screenshots").toAbsolutePath().normalize();
        Path f = dir.resolve(name).toAbsolutePath().normalize();
        if (!f.startsWith(dir) || !Files.isRegularFile(f)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(Files.readAllBytes(f));
    }

    /** 帮助页的目录布局：现场扫运行根，避免文档写的和磁盘上的不一致。 */
    @GetMapping("/api/layout")
    Map<String, Object> layout() {
        List<String> lines = new ArrayList<>();
        lines.add(cfg.root.toString());
        tree(cfg.root, "  ", 2, lines);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("root", cfg.root.toString());
        m.put("project", cfg.root.resolve("agenthub").toString());
        m.put("lines", lines);
        m.put("truncated", lines.size() >= MAX_LAYOUT_LINES);
        m.putAll(com.agenthub.workspace.Storage.report(cfg));
        return m;
    }

    private static final int MAX_LAYOUT_LINES = 200;
    private static final Set<String> SKIP_DIRS = Set.of("target", "node_modules", ".git");

    /** 递归摆一份目录骨架给「项目结构」那一栏看：目录排在前、按名字不区分大小写排序。
     *  两道硬闸：depth 减到 0 就停、攒够 MAX_LAYOUT_LINES(200) 行立刻返回——大仓库整棵树能出几万行，
     *  这一栏只是给人看个形状，不是文件索引。
     *  target / node_modules / .git 不进递归，但要在原地留一行「（编译产物，已省略）」——
     *  静默消失会让人以为目录里没有。列目录失败（没权限、边写边读）静默返回，这一栏不该把接口带崩。 */
    private void tree(Path dir, String indent, int depth, List<String> out) {
        if (depth == 0 || out.size() >= MAX_LAYOUT_LINES) return;
        List<Path> kids;
        try (Stream<Path> s = Files.list(dir)) {
            kids = s.sorted(Comparator
                    .comparing((Path p) -> !Files.isDirectory(p))
                    .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                .toList();
        } catch (Exception e) { return; }
        for (Path k : kids) {
            if (out.size() >= MAX_LAYOUT_LINES) return;
            boolean isDir = Files.isDirectory(k);
            String name = k.getFileName().toString();
            if (isDir && SKIP_DIRS.contains(name.toLowerCase(Locale.ROOT))) {
                out.add(indent + name + "/（编译产物，已省略）");
                continue;
            }
            out.add(indent + name + (isDir ? "/" : ""));
            if (isDir) tree(k, indent + "  ", depth - 1, out);
        }
    }

    // ---- helpers ----
    Map<String, Object> taskJson(Task t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id); m.put("parentId", t.parentId); m.put("sessionId", t.sessionId);
        m.put("prompt", t.prompt);
        m.put("agentId", t.agentId); m.put("model", t.model); m.put("mode", t.mode); m.put("workdir", t.workdir); m.put("state", t.state.name());
        m.put("runDir", t.runDir); m.put("isolated", t.runDir != null); m.put("stage", t.stage);
        m.put("reviewAgent", t.reviewAgent);
        m.put("injectBrief", t.injectBrief);
        // 这条任务点名的技能（第六十三批）：重试/续轮会原样继承，界面也能看出「这一遍按哪几条技能跑」。
        m.put("skills", t.skills == null ? java.util.List.of() : t.skills);
        m.put("budgetZero", t.budgetZero); m.put("allowWrite", t.allowWrite);
        m.put("result", t.result); m.put("error", t.error);
        m.put("errorKind", t.errorKind);
        if (t.errorKind != null || t.error != null) {
            Errors.Classified c = Errors.classify(t.error);
            m.put("errorTitle", c.title());
            m.put("errorAdvice", c.advice());
        }
        m.put("costUsd", t.costUsd); m.put("tokensIn", t.tokensIn); m.put("tokensOut", t.tokensOut);
        m.put("createdAt", t.createdAt); m.put("startedAt", t.startedAt); m.put("finishedAt", t.finishedAt);
        m.put("patchFile", t.patchFile);
        return m;
    }

    private volatile String gwCache;
    private volatile long gwCacheAt;
    /** 同一时刻只让一个后台线程去问网关，别的请求直接拿现有结论走。 */
    private final java.util.concurrent.atomic.AtomicBoolean gwProbing = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 网关体检：界面每次画通道列表都要读它，所以它<b>不许占着请求线程等公网</b>。
     * 口径改成"过期就用旧值 + 另起一条虚拟线程去问"：顶栏每 10 秒重画一次，旧值最多错 15 秒，
     * 但 8317 挂了的时候网页不会再每 15 秒卡 3 秒（实测网关不通时这条能把首页拖慢到肉眼可见）。
     * 只有"这条服务刚起来、一次都没问到过"才肯同步等一次——那时没有旧值可给，宁可等也不能编。
     */
    String gatewayHealth() {
        Long at = gwCache == null ? null : gwCacheAt;
        if (at != null) {
            if (System.currentTimeMillis() - at >= 15_000 && gwProbing.compareAndSet(false, true)) {
                Thread.ofVirtual().name("gw-health").start(() -> {
                    try { probeGateway(); } finally { gwProbing.set(false); }
                });
            }
            return gwCache;
        }
        return probeGateway();
    }

    /** 真去问一次网关（3 秒超时），结果连时间戳一起写进 gwCache。
     *  UP 后面括号里是网关自己报的分流策略，它没报就只写 "UP"——编一个策略名会把「没报」读成「报的是默认」。
     *  连不上、非 200、正文不是 JSON 一律算 DOWN，且照样写缓存：这条是给顶栏反复读的，失败也得有个值可回。
     *  这里不许往外抛：gatewayHealth 在「一次都没问到过」时是同步等它的，一抛首页就 500。 */
    private String probeGateway() {
        String res = "DOWN";
        try {
            var req = HttpRequest.newBuilder(URI.create(cfg.gatewayOverviewUrl)).timeout(Duration.ofSeconds(3)).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                res = "UP";
                try {
                    var j = om.readTree(resp.body());
                    String strategy = j.path("strategy").asText("");
                    if (!strategy.isEmpty()) res = "UP(" + strategy + ")";
                } catch (Exception ignore) {}
            }
        } catch (Exception ignore) {}
        gwCache = res; gwCacheAt = System.currentTimeMillis();
        return res;
    }
}
