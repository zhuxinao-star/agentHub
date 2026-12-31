package com.agenthub.adapter;

import com.agenthub.core.ProcTree;
import com.agenthub.observe.TaskArchive;
import com.agenthub.store.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * ACP 客户端适配器（详细设计 §4/D1）：stdio 上换行分隔 JSON-RPC 2.0。
 * initialize → session/new → session/prompt；session/update 通知归一为统一事件；
 * 服务端 session/request_permission 走审批中心；fs/read_text_file 始终提供，
 * fs/write_text_file 仅在任务勾选「允许改文件」时提供（且路径必须落在工作目录内）。
 *
 * 每次 execute 用一个独立的 Session 对象：连接句柄、请求 id 表都是每进程的，
 * 不能放在适配器实例上（多个 ACP 任务会并行跑）。
 */
public final class AcpAdapter implements AgentAdapter {
    private static final Logger log = LoggerFactory.getLogger(AcpAdapter.class);

    /** 超时三档从配置读（acp.*）。以前是构造函数里写死的 480 秒，长任务被误掐过，见 Config 的注释。 */
    private final com.agenthub.cfg.Config cfg;
    /** 存 agent 侧会话号用的（跨轮复用）。为 null 时（探测路径）一律按新会话起。 */
    private final com.agenthub.store.Db db;

    public AcpAdapter(com.agenthub.cfg.Config cfg, com.agenthub.store.Db db) {
        this.cfg = cfg; this.db = db;
    }

    /**
     * 一次 execute ＝ 一个子进程 ＝ 一轮对话：Session 里的 writer、请求 id 表、自增 id 都是每进程的，
     * 挂到适配器实例上，并行的两个 ACP 任务就会互抢同一条 stdin/stdout。
     * 这里不接异常：静默超时、运行上限、stopReason 非 end_turn 都原样抛给 TaskService 去定状态。
     */
    @Override
    public void execute(RunContext ctx) throws Exception {
        new Session(ctx, cfg, db).run();
    }

    /**
     * 模型候选探测的产物：起一次真握手（initialize + session/new）读回它自己声明的 configOptions，
     * 立刻销毁进程——不发提示词、不落结果、不占额度。
     * current＝它现在用的默认模型（不给就空串）；models＝名单里可选项的原样信息（解析不出＝空，绝不现编模型名）；
     * configIds＝它给出的全部可选项（供界面说明"这个通道能配的是这几样"）。
     */
    public record ModelProbe(String current, List<ModelOpt> models, List<String> configIds, String source,
                             /** 会话模式候选（第七十九批）：configOptions[id=mode] 的 options；这家没报就是空表。 */
                             List<ModeOpt> modes) {}

    /** 一个模式候选：value＝发给它的原样值（build/plan/goal）、name＝人话名、desc＝它自己写的一句说明。 */
    public record ModeOpt(String value, String name, String desc) {}

    /**
     * 一个候选模型自报的三样：value＝能用来点名的值（要原样发给它）、name＝它给的人话名字、
     * price＝它自己写的那句费率（实测 codebuddy 给 "x0.29 credits"）。
     * price 只有在那句话长得像价格时才留下，它没给就是空串——界面显示成"未上报"，不是"免费"。
     */
    public record ModelOpt(String value, String name, String price) {}

    /**
     * 判定一句 description 是不是真在报价格：只认「乘数 / 带货币符号或计费单位的数字」这两种形状，
     * 其余（能力说明、上下文长度、纯文案）一律返回空串。宁可少显示，不能把「0.2M 上下文」这类数字当价格显示。
     */
    static String priceOf(JsonNode o) {
        String d = o.path("description").asText("").trim();
        if (d.isEmpty() || d.length() > 40) return "";
        if (!d.matches(".*\\d.*")) return "";
        boolean rate = d.matches("(?i).*x\\s*\\d+(\\.\\d+)?.*")      // x0.29 / 0.8x 里的前一种
            || d.matches("(?i).*\\d(\\.\\d+)?\\s*x.*");               // 0.8x
        boolean money = d.matches(".*[$€¥£].*\\d.*")
            || d.matches("(?i).*(credit|token|price|rate|元|角|分|每千|每百万|折|费率).*");
        return rate || money ? d : "";
    }

    /**
     * 起一次真握手（initialize + session/new）把它自报的模型候选读回来，随即收进程：不发提示词、不落结果。
     * 用 25 秒那一档短超时，且 db 传 null——探测永远按新会话起，也不该往会话号表里写东西。
     * 两代字段都认：先读新式 configOptions[id=model].options，那一处真没给名单才退到老式顶层 models
     * （trae-cli 0.121.3 两处都给，但 configOptions 的 model 是空名单、真名单在 models 里；只认前者会把
     * "它其实报了名单"读成"这个通道没有名单"）。回落判据与 {@link Session#applyModel} 同一口径。
     * source 为空串＝两处都没给出名单，不是"读名单出了错"；current 为空串＝它没自报默认模型，
     * 界面要写"未上报"而不是"免费"或第一个候选。
     * session/new 没回包（子进程早退）直接抛，绝不回一份空的 ModelProbe——那会被读成"这个通道不能换模型"。
     */
    public static ModelProbe probeModels(RunContext ctx) throws Exception {
        Session s = new Session(ctx, 25);
        s.run();
        JsonNode sess = s.sessionNewResult;
        if (sess == null) throw new IllegalStateException("ACP 握手没拿到 session/new 回包（子进程可能早退）");
        List<ModelOpt> models = List.of();
        List<String> configIds = new ArrayList<>();
        List<ModeOpt> modes = new ArrayList<>();
        String current = "", source = "";
        for (JsonNode c : sess.path("configOptions")) {
            String cid = c.path("id").asText(c.path("configId").asText(""));
            if (cid.isEmpty()) continue;
            configIds.add(cid + "=" + c.path("currentValue").asText(""));
            if (cid.equals("mode")) {
                // 模式名单（第七十九批）：deveco 报 build/goal/plan，界面照着摆；它没报这一段就是空表
                for (JsonNode o : c.path("options")) {
                    String v = o.path("value").asText("");
                    if (!v.isEmpty()) modes.add(new ModeOpt(v, o.path("name").asText(v), o.path("description").asText("")));
                }
            }
            if (!cid.equals("model")) continue;
            current = c.path("currentValue").asText("");
            List<ModelOpt> vs = new ArrayList<>();
            for (JsonNode o : c.path("options")) {
                String v = o.path("value").asText(o.path("id").asText(""));
                if (!v.isEmpty()) vs.add(new ModelOpt(v, o.path("name").asText(""), priceOf(o)));
            }
            models = List.copyOf(vs);
            source = "configOptions.model";
        }
        if (models.isEmpty()) {
            // ACP 有两代写法：新的是 configOptions[id=model]，老的是顶层 models.availableModels
            // （trae-cli 0.121.3 走后者）。只认前者会把「它其实报了名单」看成「没有名单」。
            JsonNode ms = sess.path("models");
            if (ms.isObject()) {
                current = ms.path("currentModelId").asText("");
                List<ModelOpt> vs = new ArrayList<>();
                for (JsonNode o : ms.path("availableModels")) {
                    String v = modelIdOf(o);
                    if (!v.isEmpty()) vs.add(new ModelOpt(v, o.path("name").asText(""), priceOf(o)));
                }
                models = List.copyOf(vs);
                configIds.add("models=" + (ms.hasNonNull("availableModels") ? vs.size() + "个" : "未给出"));
                if (!models.isEmpty()) source = "models.availableModels";
            }
        }
        return new ModelProbe(current, models, configIds, source, List.copyOf(modes));
    }

    /** 一个模型选项能用来点名的值：ACP 各实现给过 modelId / id / name 三种字段名，按这个顺序取第一个非空。 */
    private static String modelIdOf(JsonNode o) {
        return o.path("modelId").asText(o.path("id").asText(o.path("name").asText("")));
    }

    /** 一次 ACP 会话：一个子进程 + 一套 JSON-RPC 状态。 */
    private static final class Session {
        private final ObjectMapper om = new ObjectMapper();
        private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final RunContext ctx;
        private final TaskArchive ar;
        private final List<String> errTail = new ArrayList<>();
        private volatile Integer exitCode;
        private int nextId = 1;
        private BufferedWriter out;
        private long frames;
        /** tool_call_update 只带 toolCallId，要按工具名统计成败就得记住发起时那一次的名字。 */
        private final Map<String, String> toolNames = new java.util.HashMap<>();
        /** 正在跑的工具自己声明的超时（toolCallId → 毫秒）。见 {@link AcpToolBudget}：两档预算取更晚的那档。 */
        private final Map<String, Long> toolDeclaredMs = new ConcurrentHashMap<>();
        /** 同上的人话名字（"shell：Set-Location …"），超时文案要点名停在哪个工具上。 */
        private final Map<String, String> toolLabels = new ConcurrentHashMap<>();
        /** 探候选用：只握手两次就收工，把 session/new 的原始回包留给调用方读。 */
        private final boolean probeOnly;
        /** 握手类请求（initialize / session/new / 设模型）的超时：这些不该长，探测也用它。 */
        private final int handshakeSec;
        /** 一轮里连续多少秒不出声才判卡死（acp.idle-timeout-seconds）。 */
        private final int idleSec;
        /** 工具自报 timeout 时，在它自己的时限之上再多等多少秒（acp.tool-timeout-grace-seconds）。 */
        private final int toolGraceSec;
        /** 一轮最长跑多久（acp.max-runtime-seconds），0＝不限。 */
        private final int maxSec;
        /** 最后一次看到子进程出声（stdout 任意一行）的时刻，静默判定就按它算。 */
        private volatile long lastFrameAt = System.currentTimeMillis();
        private volatile JsonNode sessionNewResult;
        private final com.agenthub.store.Db db;
        /** 平台配置（第六十二批）：文件桥放行 skills 根目录（技能库的 SKILL.md 都在这里）要用 dataDir；
         *  探测路径（Session(ctx, sec)）没有它，保持 null＝只认工作目录与登记的附加可读目录。 */
        private com.agenthub.cfg.Config cfg;
        /** session/load 会把 agent 那边整段历史重放成 session/update：这期间来的更新只计数、不进时间线。 */
        private volatile boolean replaying;
        private volatile int replayedUpdates;
        /** 同时在等人处置的审批条数：审批异步等之后可能不止一条，「等的是哪一步」只在归零时才清。 */
        private final java.util.concurrent.atomic.AtomicInteger pendingApprovals = new java.util.concurrent.atomic.AtomicInteger();
        /** 关联模型注入（第九十批）：点名带 @平台 后缀或命中 Agent 关联登记表时非 null，spawn 前注入环境变量。 */
        private AgentAdapter.ModelInject inject;
        /** 配置挂载器给的备选点名 id（opencode 系要 provider/模型 前缀）；裸名 set 失败时自动换它再试。 */
        private volatile String modelAltId;
        /** 网关解析（懒建）：探测用的 Session 没有 cfg，永远用不上它。 */
        private GatewayChat chat;

        private GatewayChat chat() {
            if (chat == null) chat = new GatewayChat(cfg, new com.agenthub.authz.Secrets());
            return chat;
        }

        /** 真任务：三档超时都从配置来，外加那座存 agent 会话号的库。 */
        Session(RunContext ctx, com.agenthub.cfg.Config cfg, com.agenthub.store.Db db) {
            this(ctx, false, cfg.acpHandshakeTimeoutSec, cfg.acpIdleTimeoutSec, cfg.acpMaxRuntimeSec,
                cfg.acpToolTimeoutGraceSec, db);
            this.cfg = cfg;
        }
        /** 探测：只握手，三档统一给一个短数就够（也用不上会话号库）。 */
        Session(RunContext ctx, int sec) { this(ctx, true, sec, sec, sec, 0, null); }
        private Session(RunContext ctx, boolean probeOnly, int handshakeSec, int idleSec, int maxSec,
                        int toolGraceSec, com.agenthub.store.Db db) {
            this.ctx = ctx; this.ar = ctx.archive(); this.db = db;
            this.probeOnly = probeOnly; this.handshakeSec = handshakeSec;
            this.idleSec = idleSec; this.maxSec = maxSec; this.toolGraceSec = toolGraceSec;
        }

        /**
         * 一轮 ACP 的全生命周期：起进程 → initialize → 会话开场 → 设模型 → session/prompt 收流 → 回收进程树。
         * 三条虚拟线程（读 stdout / 排 stderr / 等退出）必须先于任何请求启动：ACP 全靠管道，没人读 stdout
         * 子进程就把缓冲区写满、连协议一起堵死，看上去像 agent 卡住，其实是本平台没掏管道。
         * 会话开场四选一：探测、这个通道上没存过会话号、换了目录、续会话。换目录必须新起——agent 那边的
         * 会话不属于这个目录，接过来等于把别处的现场当成本目录的。
         * 续会话前先置 replaying 再发请求：session/load 会把 agent 侧的历史整段重放成 session/update，
         * 这些是本轮已经看过的内容，既不进时间线（同一步画两遍、字数翻倍）更不能进正文（result 会把历史
         * 那篇当成这次的回答），只累计 replayedUpdates，条数由 acp_session 那一行向用户交代。
         * 点了名的模型若在续上的会话里核不到候选名单，宁可新起一轮会话，也绝不发一个没核对过的模型名。
         * stopReason 只认 end_turn；cancelled 分两种且必须分开——人在界面上点过取消（sink.cancelled）才走
         * InterruptedException→「任务被手动取消」，只有 Agent 自己报 cancelled 时记 agent_cancelled，
         * 说是谁收的口才算数；其余一律判失败——
         * "没说完"和"说完了"在界面上绝不能长一样。正文取 sink.assistantText() 拼回的全文，不是最后一次 flush 那段。
         * finally 里 exit_code 只在真观测到进程退出（非 null）时才报：超时收口时进程还活着，
         * 顺手补个 0 会被读成"正常退出"；本通道一个 usage 帧都不发，token 那几列本就该是 NULL，别再补数。
         */
        void run() throws Exception {
            long t0 = System.currentTimeMillis();
            File cwd = new File(ctx.workdir() == null || ctx.workdir().isBlank()
                ? System.getProperty("user.dir") : ctx.workdir());
            List<String> cmd = spawnCommand(ctx, cwd);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd);
            // 关联模型注入（第九十批）：会话点名带 @平台 后缀、或按名字命中 Agent 关联登记表
            // → 把那家的 base-url/key/model 注入子进程环境（OPENAI_* 与 ANTHROPIC_* 双族），
            // CLI 不需要自己先配过这个模型也能用平台关联的模型。探测路径没有 cfg，跳过。
            if (cfg != null) {
                inject = AgentAdapter.resolveInjected(cfg, ctx, chat());
            }
            java.util.LinkedHashMap<String, String> injNotes = AgentAdapter.injectModelEnv(inject, pb);
            // qwen/qoder/deveco 这类 CLI 的模型注册表在它们自己的配置文件里，光注入环境变量它们校验不过
            // （实测 Model not found for authType 'openai'）：spawn 前把关联模型合并进各自的注册表。
            if (inject != null && inject.present()) {
                CliModelConfig.Result mr = CliModelConfig.merge(ctx.profile().id(), ctx.profile().command(), inject.target(), inject.bare());
                if (mr != null) {
                    ctx.sink().emit("status", mr.note(), null);
                    modelAltId = mr.altId();   // opencode 系（deveco）点名要带 provider 前缀
                }
            }
            ar.argv(injNotes.isEmpty()
                ? "ACP spawn（allowWrite=" + ctx.allowWrite() + "）"
                : "ACP spawn（allowWrite=" + ctx.allowWrite() + "；已注入关联模型环境变量 " + injNotes.keySet() + "）",
                cmd, cwd.getAbsolutePath(), injNotes);
            ar.prompt(ctx.prompt());
            log.info("[{}] ACP spawn {} cwd={} 写权限={}", ctx.taskId(), String.join(" ", cmd),
                cwd.getAbsolutePath(), ctx.allowWrite());

            Process p = pb.start();
            ProcTree tree = ProcTree.watch(p);
            RUNNING.put(ctx.taskId(), new Running(p, tree));
            out = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
            Thread reader = Thread.ofVirtual().start(() -> readLoop(p));
            Thread errDrain = Thread.ofVirtual().start(() -> drainStderr(p));
            // 子进程一退出就把手上没回料的请求全部判失败：否则对端永远收不到响应，任务会挂到 8 分钟超时。
            Thread watchdog = Thread.ofVirtual().start(() -> {
                int code = -1;
                try { code = p.waitFor(); } catch (InterruptedException e) { return; }
                exitCode = code;
                // 模型探测每 15 分钟挨个起一次 CLI，失败的（cursor 没登录、deveco 没装）以前每轮都刷一条 WARN，
                // 日志累计 3 万行；探测的失败原因在 ModelCatalog 那条 warn 里已经写清，这里降成 debug。
                if (ctx.taskId().startsWith("modelprobe-"))
                    log.debug("[{}] ACP 子进程退出 exit={} 未决请求={} 个", ctx.taskId(), code, pending.size());
                else
                    log.warn("[{}] ACP 子进程退出 exit={} 未决请求={} 个", ctx.taskId(), code, pending.size());
                String msg = "ACP 子进程已退出 exit=" + code + " stderr=" + oneLine(tailErr());
                pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException(msg)));
                pending.clear();
            });
            ctx.sink().emit("run_started", null, om.createObjectNode()
                .put("protocol", "acp").put("cmd", String.join(" ", cmd))
                .put("allowWrite", ctx.allowWrite())
                .put("modelInject", inject == null ? "" : inject.bare() + "@" + inject.providerId()
                    + "（端点已注入子进程环境：OPENAI/ANTHROPIC 双族，端点=" + inject.target().baseUrl() + "）")
                .toString());

            try {
                boolean fsWrite = ctx.allowWrite();
                JsonNode init = request("initialize", om.createObjectNode()
                    .put("protocolVersion", 1)
                    .set("clientCapabilities", om.createObjectNode()
                        /**
                         * 客户端能力的三样各有口径：readTextFile 恒开（不随写权限变，老式 agent 靠它把内容
                         * 递到自己手里）；terminal 恒关，因为我们不实现 terminal 那套通知；
                         * writeTextFile 才跟任务的 allowWrite 走。
                         * 声明了能力只是第一道门：真到 fs/write_text_file 时还会再判一次 ctx.allowWrite()，
                         * 且两条 fs 方法都要过 insideWorkspace 的围栏——能力位绝不等于放行。
                         */
                        .<ObjectNode>set("fs", om.createObjectNode().put("readTextFile", true).put("writeTextFile", fsWrite))
                        .put("terminal", false)));
                ctx.sink().emit("status", "ACP 握手成功 protocolVersion=" + init.path("protocolVersion").asText(
                    init.path("protocol_version").asText("1")), null);
                log.info("[{}] ACP initialize 完成 agent={} fs.writeTextFile={}",
                    ctx.taskId(), init.path("agentInfo").path("name").asText("?"), fsWrite);

                // 会话续用：同一条平台会话 + 同一个通道 + 同一个目录 → 把 agent 侧那个会话号续上。
                // 每轮 session/new 等于让它把仓库重新读一遍：断点层（SessionService）只能补回它说过的话，
                // 它读过哪些文件、跑过哪些命令那种现场，只有续上它自己的会话才保得住。
                Db.AcpSessionRef ref = (!probeOnly && db != null
                    && ctx.sessionId() != null && !ctx.sessionId().isBlank())
                    ? db.getAcpSession(ctx.sessionId(), ctx.profile().id()) : null;
                JsonNode sess = null;
                boolean reused = false;
                String why;
                if (probeOnly) {
                    sess = newSession(cwd);
                    why = "探测模式：只握手，不续会话";
                } else if (ref == null) {
                    sess = newSession(cwd);
                    why = "新会话（这条平台会话在这个通道上第一次跑，还没有可续的 agent 会话号）";
                } else if (!cwd.getAbsolutePath().equals(ref.cwd())) {
                    sess = newSession(cwd);
                    why = "新会话（换目录了：上一轮是 " + ref.cwd() + "，这轮是 " + cwd.getAbsolutePath()
                        + "。agent 那边的会话不属于这个目录，接过来等于把别处的现场当成本目录的）";
                } else {
                    JsonNode caps = init.path("agentCapabilities");
                    boolean canResume = caps.path("sessionCapabilities").path("resume").asBoolean(false);
                    boolean canLoad = caps.path("loadSession").asBoolean(false);
                    String method = canResume ? "session/resume" : canLoad ? "session/load" : null;
                    if (method == null) {
                        sess = newSession(cwd);
                        why = "新会话（这个 agent 自报不能恢复会话：initialize 里 loadSession／resume 都没给）";
                    } else {
                        replaying = true;
                        try {
                            sess = request(method, om.createObjectNode()
                                .put("sessionId", ref.acpSessionId())
                                .put("cwd", cwd.getAbsolutePath())
                                .set("mcpServers", om.createArrayNode()), true);
                            reused = true;
                            why = "已续上 agent 侧的会话（" + method + "）";
                        } catch (Exception e) {
                            sess = newSession(cwd);
                            why = "续会话没成（" + method + "：" + oneLine(e.toString()) + "），这轮按新会话起";
                        } finally {
                            replaying = false;
                        }
                    }
                }
                String sessionId = reused && sess.path("sessionId").asText("").isEmpty()
                    ? ref.acpSessionId() : sess.path("sessionId").asText(sess.path("session_id").asText(""));
                log.info("[{}] ACP 会话开场 reused={} sessionId={} 回放={}",
                    ctx.taskId(), reused, sessionId, replayedUpdates);
                // 模型候选名单只有 session/new 的回包里有；续上的会话回包通常是空的，
                // 就用第一轮存下来的那份核对（同一个 agent、同一个通道，名单不会自己变）。
                JsonNode cand = sess;
                if (!hasModelChoices(cand) && ref != null && ref.newSessionReply() != null) {
                    try {
                        JsonNode cached = om.readTree(ref.newSessionReply());
                        if (hasModelChoices(cached)) cand = cached;
                    } catch (Exception ignore) { /* 存的那份读不回，就按没名单处理 */ }
                }
                if (ctx.model() != null && !ctx.model().isBlank() && !hasModelChoices(cand)) {
                    // 点了名的模型没处核对候选：宁可新起一轮会话，也绝不把一个没核对过的模型名发过去
                    sess = newSession(cwd);
                    sessionId = sess.path("sessionId").asText(sess.path("session_id").asText(""));
                    cand = sess;
                    reused = false;
                    why = why + "；这轮点名的模型在续上的会话里没有可核对的候选名单，按新会话起（不现编模型名）";
                }
                sessionNewResult = sess;
                if (probeOnly) {
                    log.info("[{}] ACP 探测模式：只做 initialize + session/new，不发提示词", ctx.taskId());
                    return;
                }
                ctx.sink().emit("acp_session", why + "（agent 会话号 " + sessionId
                        + (replayedUpdates > 0 ? "；它重放了 " + replayedUpdates + " 条历史更新，已折叠不重复画" : "")
                        + "）",
                    om.createObjectNode().put("reused", reused).put("acpSessionId", sessionId)
                        .put("cwd", cwd.getAbsolutePath()).put("replayedUpdates", replayedUpdates).toString());
                if (db != null && ctx.sessionId() != null && !ctx.sessionId().isBlank() && !sessionId.isEmpty()) {
                    db.putAcpSession(ctx.sessionId(), ctx.profile().id(), sessionId,
                        cwd.getAbsolutePath(), cand.toString());
                }

                applyModel(cand, sessionId, ctx.model());
                applyMode(cand, sessionId, ctx.mode());

                ObjectNode promptReq = om.createObjectNode().put("sessionId", sessionId);
                var arr = promptReq.putArray("prompt");
                arr.addObject().put("type", "text").put("text", ctx.prompt());
                if (ctx.hasImages()) {
                    // 注册表里声明了 acp-block 才走到这条适配器分支；这里再看它**这一轮**initialize 的自报。
                    // 两处都判是刻意的（与 fs.writeTextFile 同一套口径）：配置里写的是"接进去那天量到的能力"，
                    // agent 换版本可能把这项能力收回，自报是假的那就发不出去——当场失败并念出它自己的原话，
                    // 绝不把图静默丢掉、让用户以为 agent 看了图却答得不对。
                    boolean canImage = init.path("agentCapabilities")
                        .path("promptCapabilities").path("image").asBoolean(false);
                    if (!canImage) {
                        String caps = init.path("agentCapabilities").path("promptCapabilities").toString();
                        ctx.sink().emit("attachments", "带图 " + ctx.images().size()
                            + " 张没能发出：" + ctx.profile().name()
                            + " 这一轮 initialize 自报的 promptCapabilities 里没有 image，收不了图块",
                            om.createObjectNode().put("sent", 0).put("declared", ctx.images().size())
                                .put("promptCapabilities", caps).toString());
                        throw new IllegalStateException("ACP 这一家（" + ctx.profile().name() + "）这轮 initialize 没自报 "
                            + "promptCapabilities.image=true，图块发不出去（它报的是 "
                            + (caps.isEmpty() ? "没有 promptCapabilities 这一段" : caps)
                            + "）。注册表里给它声明的是 acp-block，说明接入那天它报过 true——现在换成不报了。"
                            + "这次请改用吃得下图的那家，或把图里的内容写成文字");
                    }
                    for (AgentAdapter.Image im : ctx.images()) {
                        int comma = im.dataUrl() == null ? -1 : im.dataUrl().indexOf(',');
                        if (comma < 0) throw new IllegalStateException("图块组不起来：这张图的 data URL 里没有 base64 段");
                        arr.addObject().put("type", "image")
                            .put("mimeType", im.mime())
                            .put("data", im.dataUrl().substring(comma + 1));
                    }
                    ctx.sink().emit("attachments", "随这一条 prompt 一起发出 " + ctx.images().size()
                        + " 个 image 内容块（ACP 的图走 prompt 数组，不落文件路径）",
                        om.createObjectNode().put("sent", ctx.images().size())
                            .put("via", "acp-block").toString());
                }
                /*
                 * 空轮（第七十七批）：Agent 回 stopReason=end_turn，可这一轮一个字新内容都没有。
                 * 实测 deveco-code 在华为内置模型服务过载时就是这个形状：end_turn、usage 0/0/0、正文空，
                 * 真正的报错被它写进自己的日志（"Built-in model service is currently overloaded."），
                 * ACP 帧里一句都不给。以前这里当成功写库，界面上就是「成功但什么都没有」，用户根本看不出是上游挂了。
                 * 口径（第七十八批，用户点单「我要的就是平台能用这条通道干活」）：
                 * ① 同模型自动重发两次（5s、15s——过载多是临时的）；
                 * ② 还空就换模型：从这条会话自报的候选名单里挑别的（同名优先、其次异厂商），各再试一次。
                 *    实测华为内置哑的时候，同一条 deveco 通道换到自定义 amd 模型立刻正常；
                 * ③ 换无可换才判失败，报错写明试过的每一档。
                 */
                final int[] retryWaits = {5000, 15000};
                JsonNode resp = null;
                String stop = "end_turn";
                String text = "";
                String curModel = ctx.model() == null || ctx.model().isBlank() ? currentModelOf(cand) : ctx.model();
                List<String> alts = List.of();
                List<String> tried = new ArrayList<>();
                tried.add(curModel);
                int attempt = 0;
                Exception promptError = null;
                while (true) {
                    boolean promptThrew = false;
                    try {
                        resp = request("session/prompt", promptReq, true);
                    } catch (Exception pe) {
                        // 回合中段 Agent 自己的服务崩了（实测 deveco-code 二次提问 -32603 "DevEco Code
                        // service failure"）：正文若已到（增量先于崩溃落 sink），按成功收口——答案齐了就
                        // 不该因为收尾崩溃把整轮判死；正文空则原样抛，维持老口径。
                        promptThrew = true;
                        promptError = pe;
                    }
                    ctx.sink().flushDeltas();
                    if (promptThrew) {
                        text = ctx.sink().assistantText();
                        if (text != null && !text.isBlank()) {
                            ctx.sink().emit("status", "Agent 在回合收尾时报错（" + oneLine(promptError.toString())
                                + "），但这一轮的正文已经完整送达，按成功收口", null);
                            log.warn("[{}] ACP prompt 中段报错但正文已到（{} 字符），按成功收口", ctx.taskId(), text.length());
                            stop = "end_turn";
                            break;
                        }
                        throw promptError;
                    }
                    stop = resp.path("stopReason").asText(resp.path("stop_reason").asText("end_turn"));
                    log.info("[{}] ACP session/prompt 结束 stopReason={} 用时={}ms 帧数={}（模型={}，第{}次尝试）",
                        ctx.taskId(), stop, System.currentTimeMillis() - t0, frames, curModel, attempt + 1);
                    if (ctx.sink().cancelled()) throw new InterruptedException("cancelled");
                    if (stop.equals("cancelled")) {
                        // 它自报的 cancelled 和「有人在界面上点了取消」不是一件事，绝不能走同一条路：
                        // 点了取消的唯一入口是 sink.cancelled（上面那条已经判过），到这儿还报 cancelled
                        // 就是 Agent 自己结束了这一轮。实测三家跑同一句「弹个问卷给我」，opencode 的
                        // question 工具没人应答、它当场收口，平台却把三轮都写成「任务被手动取消」。
                        ctx.sink().markAbort("agent_cancelled");
                        throw new IllegalStateException("ACP stopReason=cancelled（agent 自行中止这一轮，平台没有点过取消）");
                    }
                    if (!stop.equals("end_turn")) throw new IllegalStateException("ACP stopReason=" + stop);
                    // 整轮正文：message 增量在 sink 里是按段落盘的（界面要边跑边看），这里必须拿拼回来的全文。
                    // 以前拿的是「最后一次 flush 的那一段」，一次长回答切成几十段后 result 就只剩几十个字。
                    text = ctx.sink().assistantText();
                    if (text != null && !text.isBlank()) break;
                    if (attempt < retryWaits.length) {
                        long wait = retryWaits[attempt];
                        ctx.sink().emit("empty_turn", "这一轮 Agent 一句话都没回（模型=" + curModel
                                + "，end_turn、token 计数 0），" + (wait / 1000) + " 秒后自动重发（同模型重试上限 "
                                + retryWaits.length + " 次，之后自动换模型）",
                            "{\"attempt\":" + (attempt + 1) + ",\"waitMs\":" + wait + ",\"model\":\"" + curModel + "\"}");
                        log.warn("[{}] ACP 空轮：end_turn 但正文为空，{}ms 后重发（第 {}/{} 次）",
                            ctx.taskId(), wait, attempt + 1, retryWaits.length);
                        long till = System.currentTimeMillis() + wait;
                        while (System.currentTimeMillis() < till) {
                            if (ctx.sink().cancelled()) throw new InterruptedException("cancelled");
                            try {
                                Thread.sleep(Math.max(1, Math.min(250, till - System.currentTimeMillis())));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedException("cancelled");
                            }
                        }
                        attempt++;
                        continue;
                    }
                    // 同模型重发已用尽 → 换候选模型。名单取会话自报的（没自报就换无可换，绝不现编模型名）。
                    if (alts.isEmpty()) alts = altModels(cand, tried);
                    if (alts.isEmpty()) break;
                    String alt = alts.get(0);
                    alts = alts.subList(1, alts.size());
                    tried.add(alt);
                    attempt = 0;
                    ctx.sink().emit("model_fallback", "模型「" + curModel + "」连着 " + (retryWaits.length + 1)
                            + " 次都是空轮，自动换「" + alt + "」接着跑这一轮",
                        "{\"from\":\"" + curModel + "\",\"to\":\"" + alt + "\"}");
                    log.warn("[{}] ACP 空轮换模型：{} → {}", ctx.taskId(), curModel, alt);
                    try {
                        applyModel(cand, sessionId, alt);
                        curModel = alt;
                    } catch (Exception me) {
                        // 这一档换不上（通道不认、回读不一致）就接着试下一档，别把换模型的小失败顶掉整轮
                        log.warn("[{}] ACP 换模型 {} 没成（{}），试下一档", ctx.taskId(), alt, oneLine(me.toString()));
                        tried.add(alt + "(没设上)");
                    }
                }
                if (text == null || text.isBlank()) {
                    long tin = resp.path("usage").path("inputTokens").asLong(0);
                    long tout = resp.path("usage").path("outputTokens").asLong(0);
                    throw new IllegalStateException("ACP 空轮：Agent 回的是 stopReason=end_turn，但这一轮一句新内容都没有"
                        + "（token in/out=" + tin + "/" + tout + "）。已自动重试并换过模型，试过的依次是："
                        + String.join(" → ", tried) + "，全是空。"
                        + "最常见的原因是上游模型服务整体不可用（实测华为 deveco 这时只在自己的日志里写 "
                        + "\"Built-in model service is currently overloaded\"（~/.local/share/deveco/log/deveco.log），"
                        + "ACP 帧里一句都不给）；其次是会话上下文太大、被它自己的精简逻辑削没了。"
                        + "处理：过一会儿重试；或把这一轮拆小、换个通道。");
                }
                ar.result(text);
                ctx.sink().emit("result", text, "{\"stopReason\":\"" + stop + "\"}");
            } finally {
                ctx.sink().metric("acp_frames", frames);
                if (exitCode != null) ctx.sink().metric("exit_code", exitCode);
                String reaped = tree.reap();
                RUNNING.remove(ctx.taskId());
                reader.join(2000);
                errDrain.join(2000);
                watchdog.join(2000);
                // 回收结果必须留下话：只杀到包装层时界面看着"任务结束了"，机器上其实还挂着
                // 一个继续往盘上写的 ACP 服务进程（接入 codebuddy 实测到的就是这个）。
                log.info("[{}] ACP 进程树回收：{}", ctx.taskId(), reaped);
                ar.stderr("[进程树] " + reaped);
            }
        }

        /** 起一个 agent 侧新会话（原逻辑：每轮都是它）。 */
        private JsonNode newSession(File cwd) throws Exception {
            JsonNode s = request("session/new", om.createObjectNode()
                .put("cwd", cwd.getAbsolutePath()).set("mcpServers", om.createArrayNode()));
            log.info("[{}] ACP session/new sessionId={}", ctx.taskId(),
                s.path("sessionId").asText(s.path("session_id").asText("")));
            return s;
        }

        /** 这份回包能不能核对模型候选：新式 configOptions[id=model] 或老式 models 字段，有一处带名单就算。 */
        private static boolean hasModelChoices(JsonNode sess) {
            if (sess == null || sess.isNull()) return false;
            if (sess.path("models").isObject()) return true;
            for (JsonNode c : sess.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.equals("model") && c.path("options").size() > 0) return true;
            }
            return false;
        }

        /**
         * 按任务指定模型：ACP 不靠命令行参数，只能用它自己声明的 configOptions。
         * 两道校验，为的是「界面说用了 A，实际跑的不是 A」这种最难查的偏差不发生：
         * ① 用户点名的模型必须在 session/new 给的名单里（不在就报出名单终止任务，绝不现编一个名字发给它）；
         * ② 设完再读回 currentValue，跟所请求的不一致也判失败（它不认这个值时不能装作成功）。
         * 它没回 currentValue 时不算失败——按「已请求」记录，界面上话说清楚。
         */
        private void applyModel(JsonNode sess, String sessionId, String model) throws Exception {
            if (model == null || model.isBlank()) return;
            JsonNode opt = null;
            List<String> ids = new ArrayList<>();
            for (JsonNode c : sess.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.isEmpty()) continue;
                ids.add(cid + "=" + c.path("currentValue").asText(""));
                if (opt == null && cid.equals("model")) opt = c;
            }
            List<String> byOption = new ArrayList<>();
            if (opt != null) {
                for (JsonNode o : opt.path("options")) {
                    String v = o.path("value").asText(o.path("id").asText(""));
                    if (!v.isEmpty()) byOption.add(v);
                }
            }
            // ACP 有两代写法：新的是 configOptions[id=model].options，老的是顶层 models.availableModels
            // （trae-cli 0.121.3 两处都给了，但 configOptions 那项是空名单，真名单在 models）。
            // 口径和 probeModels 保持一致：哪一处真带着名单，就走那一处的设定方法。
            JsonNode legacyNode = sess.path("models");
            List<String> byModels = new ArrayList<>();
            if (legacyNode.isObject()) {
                for (JsonNode o : legacyNode.path("availableModels")) {
                    String v = modelIdOf(o);
                    if (!v.isEmpty()) byModels.add(v);
                }
            }
            boolean legacy = byOption.isEmpty()
                && (!byModels.isEmpty() || (opt == null && legacyNode.isObject()));
            if (opt == null && !legacyNode.isObject()) {
                throw new IllegalStateException("该 ACP 通道既没在 session/new 里给出 id=model 的 configOptions，"
                    + "也没给出 models 字段（它给出的可选项是："
                    + (ids.isEmpty() ? "一个都没有" : String.join("、", ids))
                    + "），所以没法按任务换模型。请把模型留空，用它自己的默认模型。"
                    + "若这个通道要登录才有模型（如 trae-cli），先在本机终端登录并选一次模型。");
            }
            List<String> allowed = legacy ? byModels : byOption;
            // 点名剥掉 @平台 后缀：后缀是平台界面的表达法，发给 CLI 的名字永远不带它
            String bare = ctx.modelBare();
            // qwen-code 系的值带认证档后缀（回读 deepseek-flash(openai)、名单 qwen4-max(qwen-subscription)）：
            // 比对一律剥掉括号尾缀再比，事件里仍报原样值。
            String bareNorm = stripAuth(bare);
            boolean listed = allowed.stream().anyMatch(a -> stripAuth(a).equals(bareNorm));
            boolean injected = inject != null && inject.present();
            // ① 通道默认已经就是这个名字（环境注入生效、或它自己配置里默认就是）：不用设定，直接确认。
            //    这是关联模型在「认 OPENAI_*/ANTHROPIC_* 环境变量」的 CLI 上生效的主路径。
            String cur = currentModelOf(sess);
            if (stripAuth(cur).equals(bareNorm)) {
                ctx.sink().metric("model_set_ms", 0);
                ctx.sink().emit("model_set", "模型=" + bare + "（通道默认就是它" + (injected ? "，端点已随环境变量注入" : "") + "）",
                    om.createObjectNode().put("model", bare).put("currentValue", cur)
                        .put("method", "default").put("listed", listed)
                        .put("injected", injected).toString());
                log.info("[{}] ACP 模型=通道默认 {}（名单={}个 注入={}）", ctx.taskId(), bare, allowed.size(), injected);
                return;
            }
            // ② 名单里没有、又没有注入目标：老规矩当场终止（绝不把没核对过的名字发给它）
            if (!listed && !injected) {
                throw new IllegalStateException("模型「" + bare + "」不在 " + ctx.profile().id()
                    + " 自己给的名单里（可选：" + String.join(" / ", allowed) + "）。不现编模型名，任务终止。");
            }
            String method = legacy ? "session/set_model" : "session/set_config_option";
            long t0 = System.currentTimeMillis();
            // 点名候选：裸名先试；deveco 这类 opencode 系要 provider/模型 前缀——挂载器给了 altId 就补一个，
            // 裸名被拒/回读对不上时自动换它再试（两次都是它自己的注册表里挂过的名字，不是现编）。
            List<String> cands = new ArrayList<>(List.of(bare));
            if (injected && modelAltId != null && !modelAltId.isBlank() && !modelAltId.equals(bare)) cands.add(modelAltId);
            String used = null, now = "";
            String lastErr = "";
            for (String cand : cands) {
                try {
                    JsonNode r = legacy
                        ? request("session/set_model", om.createObjectNode().put("sessionId", sessionId).put("modelId", cand))
                        /**
                         * 新式那一代：configOptions[id=model].options 的名单配 session/set_config_option
                         * （configId="model" + value），回读看 currentValue。与老式的 session/set_model(modelId) +
                         * models.currentModelId 不通用，方法发错对端只会当没听见；走哪条由上面的 legacy 决定，
                         * 判据与 probeModels 完全同一口径：新式名单真空且老式给了 models 对象才算老式。
                         */
                        : request("session/set_config_option", om.createObjectNode()
                            .put("sessionId", sessionId).put("configId", "model").put("value", cand));
                    now = legacy ? r.path("models").path("currentModelId").asText("") : readBackModel(r);
                    if (now.isEmpty() || stripAuth(now).equals(stripAuth(cand)) || stripAuth(now).equals(bareNorm)) {
                        used = cand; break;
                    }
                    lastErr = "回读 currentValue=" + now;
                } catch (Exception e) {
                    lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
                }
            }
            if (used == null) {
                throw new IllegalStateException("已请求把模型设为 " + bare + "，但通道没接受（" + lastErr + "）"
                    + (injected
                        ? "。平台已把关联模型的端点注入子进程环境变量、并把它挂进这个通道自己的模型配置，"
                          + "但它的进程可能早于这次挂载就缓存了旧名单——请再发一次任务；仍不行就改用它名单里的模型。"
                        : "（不能当成用了 " + bare + "）"));
            }
            ctx.sink().metric("model_set_ms", System.currentTimeMillis() - t0);
            ctx.sink().emit("model_set", "模型=" + used + (now.isEmpty() ? "（已请求，通道没回读值）" : "（通道回读确认： " + now + "）"),
                om.createObjectNode().put("model", used).put("requested", bare).put("currentValue", now).put("method", method)
                    .put("listed", listed)
                    .put("injected", injected)
                    .put("elapsed_ms", System.currentTimeMillis() - t0).toString());
            log.info("[{}] ACP 模型设定 {} → 回读 {} 名单={}个 注入={} 走={} 用时={}ms",
                ctx.taskId(), used, now.isEmpty() ? "(无)" : now, allowed.size(), injected, method, System.currentTimeMillis() - t0);
        }

        /** 从 set_config_option 的回包里找 model 这一项的当前值；它不给就返回空串（不猜）。 */
        private static String readBackModel(JsonNode r) {
            for (JsonNode c : r.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.equals("model")) return c.path("currentValue").asText("");
            }
            JsonNode one = r.path("configOption");
            if (one.isObject()) return one.path("currentValue").asText("");
            return r.path("currentValue").asText("");
        }

        /** 模型值剥掉尾部认证档括号（deepseek-flash(openai) → deepseek-flash）；没有括号原样回。 */
        private static String stripAuth(String v) {
            String s = v == null ? "" : v.strip();
            int i = s.indexOf('(');
            return i > 0 ? s.substring(0, i).strip() : s;
        }

        /** 会话回包里 model 这一项当前用着的值（新式 configOptions 或老式 models 字段）；读不到给空串。 */
        private static String currentModelOf(JsonNode sess) {
            for (JsonNode c : sess.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.equals("model")) return c.path("currentValue").asText("");
            }
            return sess.path("models").path("currentModelId").asText("");
        }

        /**
         * 点名会话模式（第七十九批，deveco 的 build/plan/goal）：只发它自己报过的值——
         * 名单里没有就当场抛错并念出它报的有哪几档，绝不把没核对过的模式名发过去（与 applyModel 同一纪律）。
         * 这家压根没报 id=mode 选项：用户点了名就说清「这一家不认模式」，没点名就什么都不做。
         */
        private void applyMode(JsonNode sess, String sessionId, String mode) throws Exception {
            if (mode == null || mode.isBlank()) return;
            JsonNode opt = null;
            for (JsonNode c : sess.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.equals("mode")) { opt = c; break; }
            }
            if (opt == null) throw new IllegalStateException("已请求把会话模式设为「" + mode + "」，但 "
                + ctx.profile().id() + " 没在 session 回包里报 id=mode 的可选项——这一家不认模式这一档，"
                + "把界面顶栏的模式下拉留空（通道默认）再发。");
            List<String> allowed = new ArrayList<>();
            for (JsonNode o : opt.path("options")) {
                String v = o.path("value").asText("");
                if (!v.isEmpty()) allowed.add(v);
            }
            if (!allowed.isEmpty() && !allowed.contains(mode)) {
                throw new IllegalStateException("模式「" + mode + "」不在 " + ctx.profile().id()
                    + " 自报的名单里（它报的是：" + String.join("、", allowed) + "）");
            }
            long t0 = System.currentTimeMillis();
            JsonNode r = request("session/set_config_option", om.createObjectNode()
                .put("sessionId", sessionId).put("configId", "mode").put("value", mode));
            String now = "";
            for (JsonNode c : r.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (cid.equals("mode")) now = c.path("currentValue").asText("");
            }
            if (now.isEmpty()) {
                JsonNode one = r.path("configOption");
                if (one.isObject()) now = one.path("currentValue").asText("");
            }
            if (!now.isEmpty() && !now.equals(mode)) {
                throw new IllegalStateException("已请求把模式设为「" + mode + "」，但通道回读 currentValue=" + now
                    + "（两者不一致，不能当成用了 " + mode + "）");
            }
            ctx.sink().emit("mode_set", "会话模式=" + mode
                    + (now.isEmpty() ? "（已请求，通道没回读值）" : "（通道回读确认）"),
                om.createObjectNode().put("mode", mode).put("currentValue", now).toString());
            log.info("[{}] ACP 模式设定 {} 回读={} 用时={}ms", ctx.taskId(), mode, now.isEmpty() ? "(无)" : now,
                System.currentTimeMillis() - t0);
        }

        /**
         * 空轮换模型兜底的候选：会话自报的模型名单里，除去已试过的，按「和当前模型像不像」排序——
         * 名字归一化后完全相同的最先（deveco/DeepSeek-V4.1-Flash-1017 → amd/DeepSeek-V4.1-Flash），
         * 互相包含的其次，其余按名单原序。绝不现编名单外的模型名；最多给 3 个，别把额度试穿。
         */
        private static List<String> altModels(JsonNode sess, List<String> tried) {
            List<String> all = new ArrayList<>();
            for (JsonNode c : sess.path("configOptions")) {
                String cid = c.path("id").asText(c.path("configId").asText(""));
                if (!cid.equals("model")) continue;
                for (JsonNode o : c.path("options")) {
                    String v = o.path("value").asText("");
                    if (!v.isEmpty()) all.add(v);
                }
            }
            if (all.isEmpty()) {
                for (JsonNode o : sess.path("models").path("availableModels")) {
                    String v = modelIdOf(o);
                    if (!v.isEmpty()) all.add(v);
                }
            }
            String base = normModel(tried.get(0));
            List<String> same = new ArrayList<>(), part = new ArrayList<>(), rest = new ArrayList<>();
            for (String v : all) {
                if (tried.contains(v)) continue;
                String nv = normModel(v);
                if (!base.isEmpty() && nv.equals(base)) same.add(v);
                else if (!base.isEmpty() && (nv.contains(base) || base.contains(nv))) part.add(v);
                else rest.add(v);
            }
            List<String> out = new ArrayList<>(same);
            out.addAll(part);
            out.addAll(rest);
            return out.size() > 3 ? out.subList(0, 3) : out;
        }

        /** 模型名归一化：去 provider 前缀、转小写、只留字母数字点划，砍掉 -1017 这类纯数字尾缀。 */
        private static String normModel(String v) {
            String s = v == null ? "" : v;
            int slash = s.indexOf('/');
            if (slash >= 0) s = s.substring(slash + 1);
            s = s.toLowerCase().replaceAll("[^a-z0-9.\\-]", "");
            return s.replaceAll("(\\.\\d+)?$", "");
        }

        /**
         * 组装 argv：agents.yaml 里的相对脚本路径按 AgentHub 根目录解析。
         * 子进程的 cwd 会被切到用户的 workdir，若照原样传相对路径就会出现「Cannot find module」。
         */
        static List<String> spawnCommand(RunContext ctx, File cwd) {
            List<String> cmd = new ArrayList<>();
            String exe = ctx.profile().command();
            if (exe.toLowerCase().endsWith(".cmd") || exe.toLowerCase().endsWith(".bat")) {
                cmd.add("cmd.exe"); cmd.add("/d"); cmd.add("/c"); cmd.add(exe);
            } else cmd.add(exe);
            for (String arg : ctx.profile().args()) cmd.add(AgentAdapter.againstHubRoot(arg, cwd, ctx.hubRoot()));
            return cmd;
        }

        /**
         * 单独一条线程排 stderr：ACP 的协议走 stdout，stderr 是 agent 自己写的日志与报错，
         * 没人排就会把管道写满、连 stdout 一起顶死（看着又像 agent 卡住）。
         * stderr_bytes 按行累加 length()+1（补上那个换行），跟 readLoop 那侧的 stdout_bytes 同一算法；
         * 它衡量的是"agent 啰不啰嗦"，跟有没有出错无关，别拿它当健康度判据。
         */
        private void drainStderr(Process p) {
            // 同 CliHeadlessAdapter 那侧：stderr 是 agent 自己写的人话，没有编码规定，中文 Windows 上是 GBK。
            // 协议帧（stdout）仍按 UTF-8 直读，那是 JSON-RPC 定死的，两处不能混成一个口径。
            try (java.io.InputStream es = p.getErrorStream()) {
                com.agenthub.core.ProcOut.pipeLines(es, line -> {
                    ctx.sink().addMetric("stderr_bytes", line.length() + 1L);
                    ar.stderr(line);
                    rememberErr(line);
                    log.debug("[{}] stderr | {}", ctx.taskId(), line);
                });
            } catch (IOException e) { log.debug("[{}] stderr 读取结束: {}", ctx.taskId(), e.toString()); }
        }

        /** stderr 只留最后 40 行在内存里，用于「子进程早退」时把原因带进错误信息。 */
        private synchronized void rememberErr(String line) {
            errTail.add(line);
            if (errTail.size() > 40) errTail.remove(0);
        }

        /**
         * 内存那 40 行里取最后 5 行，用 " / " 连成一句。一行都没有时回 "(无 stderr)" 而不是空串——
         * 空串拼进"子进程已退出 stderr=" 就成了读不出的话，读者分不清是 agent 真没报错还是根本没读到。
         * synchronized 是因为 errTail 由 stderr 线程追加、这里和看门狗线程读。
         */
        private synchronized String tailErr() {
            return errTail.isEmpty() ? "(无 stderr)"
                : String.join(" / ", errTail.subList(Math.max(0, errTail.size() - 5), errTail.size()));
        }

        /**
         * 把任意多行折成一行（所有空白连续段压成一个空格）并截到 400 字符，超长补省略号；null 当空串。
         * 只是给日志与异常文案用的，档案里的原文不受它影响，别拿它当"留痕"。
         * 同名方法在 TaskService 里是另一套口径（600 字、空白只折换行、空输入回 "(git 没有输出)"），
         * 两处不是一个上限，改一处不会带着另一处。
         */
        private static String oneLine(String s) {
            String x = (s == null ? "" : s).replaceAll("\\s+", " ").trim();
            return x.length() > 400 ? x.substring(0, 400) + "…" : x;
        }

        /**
         * 写一行 JSON-RPC 并立刻 flush：协议就是换行分隔，攒在 BufferedWriter 里对端永远读不到。
         * 必须 synchronized——工作线程在发请求，readLoop 线程在回审批与 fs 响应，两条线程共用同一个 writer，
         * 交错写会把两行拼成一行坏 JSON。档案里留的是完整原文，日志只截 600 字符（跟 oneLine 的 400 无关）。
         */
        private synchronized void send(ObjectNode msg) throws IOException {
            String raw = om.writeValueAsString(msg);
            ar.frame("hub→agent", raw);
            log.debug("[{}] → {}", ctx.taskId(), raw.length() > 600 ? raw.substring(0, 600) + "…" : raw);
            out.write(raw);
            out.write("\n");
            out.flush();
        }

        /**
         * 握手类请求的默认写法（live=false）：initialize / session/new / 设模型都按 handshakeSec 掐整表，
         * 到点算超时。session/prompt 与续会话必须显式走三参版，否则一轮正常的长回答会被当成卡死掐掉。
         */
        private JsonNode request(String method, ObjectNode params) throws Exception {
            return request(method, params, false);
        }

        /**
         * 发一个 JSON-RPC 请求并等回包，两种等法：
         * ① 握手类（live=false）：initialize / session/new / 设模型，本来就该秒级回，到点算超时；
         * ② session/prompt（live=true）：一轮跑十几分钟很正常，**不能按整轮钟点掐**——
         *    判"卡死"只看它还在不出声（每读到子进程一行 stdout 就把静默计时清零，见 readLoop），
         *    maxSec 那道上限只在用户显式配了才生效，专门兜"跑飞了往死里烧额度"。
         *    两种到点的异常文案分开写，界面上要能说出是 agent 不动了还是平台按上限收的口。
         */
        private JsonNode request(String method, ObjectNode params, boolean live) throws Exception {
            int id = nextId++;
            ObjectNode req = om.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
            req.set("params", params);
            CompletableFuture<JsonNode> f = new CompletableFuture<>();
            pending.put(id, f);
            long startAt = System.currentTimeMillis();
            lastFrameAt = startAt;
            send(req);
            try {
                if (!live) return f.get(handshakeSec, TimeUnit.SECONDS);
                return awaitLive(f, method, startAt);
            } catch (TimeoutException e) {
                throw new IllegalStateException("ACP 握手超时（" + handshakeSec + " 秒没回包）: " + method, e);
            } finally {
                // 成功时 readLoop 已经摘过了；失败/超时/中断这些路径必须在这儿摘干净，
                // 否则子进程退出时那条「未决请求 N 个」的日志会虚报，看的人以为还有活儿在等。
                pending.remove(id);
            }
        }

        /**
         * 按"有没有出声"等 session/prompt 的回包；每 5 秒醒一次重算静默与上限，谁先到点抛谁。
         * 静默预算有两档（见 {@link AcpToolBudget}）：基础档 acp.idle-timeout-seconds，以及
         * 「正在跑的工具自己写了 timeout」那一档（自报时长＋宽限），取更晚的那档。
         * ACP 的工具只在完成时回帧，跑一个七分钟的命令平台就该等七分钟；两档都到点还跑穿，
         * 那才是真卡住（或它自报的时长也不够），文案必须把这两档的账摊出来。
         */
        private JsonNode awaitLive(CompletableFuture<JsonNode> f, String method, long startAt) throws Exception {
            while (true) {
                long now = System.currentTimeMillis();
                long declared = maxToolDeclaredMs();
                long budgetMs = AcpToolBudget.silenceBudgetMs(idleSec, declared, toolGraceSec);
                long idleLeftMs = lastFrameAt + budgetMs - now;
                long maxLeftMs = maxSec <= 0 ? Long.MAX_VALUE : maxSec * 1000L - (now - startAt);
                if (idleLeftMs <= 0) {
                    throw new AcpIdleTimeout("ACP 静默超时：" + method + " 发出后连续 "
                        + ((now - lastFrameAt) / 1000) + " 秒子进程的标准输出一个字节都没出（此前累计 " + frames
                        + " 帧），静默预算 " + AcpToolBudget.ceilSec(budgetMs) + " 秒被判跑穿。"
                        + AcpToolBudget.explain(idleSec, toolInFlightLabel(), declared, toolGraceSec));
                }
                if (maxLeftMs <= 0) {
                    throw new AcpMaxRuntime("ACP 运行上限：这一轮跑满 " + maxSec + " 秒被平台收口（累计 "
                        + frames + " 帧，收口前 " + ((now - lastFrameAt) / 1000) + " 秒内还在出帧），"
                        + "acp.max-runtime-seconds=" + maxSec + "；配成 0 就没有这道上限");
                }
                long stepMs = Math.min(Math.min(idleLeftMs, maxLeftMs), 5000L);
                try {
                    return f.get(stepMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException stillWaiting) {
                    // 没到点：多半是刚来了帧把静默计时清零了，下一轮重新量
                }
            }
        }

        /** 正在跑的工具里，自己声明过的最大时长（毫秒）；没有就 0＝按基础档。 */
        private long maxToolDeclaredMs() {
            long max = 0;
            for (long v : toolDeclaredMs.values()) max = Math.max(max, v);
            return max;
        }

        /** 报名字时挑"声明得最久"的那个：它就是这一轮沉默的解释。 */
        private String toolInFlightLabel() {
            long max = -1;
            String best = "";
            for (var e : toolDeclaredMs.entrySet()) {
                if (e.getValue() > max) { max = e.getValue(); best = toolLabels.getOrDefault(e.getKey(), ""); }
            }
            return best;
        }

        /**
         * 记下这条工具自己声明的时长；工具一收尾就摘掉——上一条的预算不许替下一条撑静默。
         * 认的是 {@code rawInput.timeout}（多数 ACP 实现在 tool_call_update 里才带它），读不懂就当没说。
         */
        private void noteToolBudget(JsonNode u) {
            String id = u.path("toolCallId").asText("");
            if (id.isEmpty()) return;
            String st = u.path("status").asText("");
            boolean running = st.isEmpty() || st.equals("pending") || st.equals("in_progress");
            if (!running) {
                toolDeclaredMs.remove(id);
                toolLabels.remove(id);
                return;
            }
            long declared = AcpToolBudget.declaredMs(u.path("rawInput"));
            if (declared <= 0) return;
            toolDeclaredMs.put(id, declared);
            String tn = u.path("kind").asText("");
            if (tn.isEmpty()) tn = toolNames.getOrDefault(id, "工具");
            String title = u.path("title").asText("");
            toolLabels.put(id, title.isEmpty() ? tn : tn + "：" + AcpToolBudget.oneLine(title));
            if (AcpToolBudget.toolTierWins(idleSec, declared, toolGraceSec)) {
                log.info("[{}] 工具自报 timeout={} 秒：这一轮静默预算放宽到 {} 秒（基础档 {} 秒、宽限 {} 秒，仍受 max-runtime 兜底）",
                    ctx.taskId(), AcpToolBudget.ceilSec(declared),
                    AcpToolBudget.ceilSec(AcpToolBudget.silenceBudgetMs(idleSec, declared, toolGraceSec)),
                    idleSec, toolGraceSec);
            }
        }

        /** agent 不出声：这是真的卡住了。 */
        static final class AcpIdleTimeout extends IllegalStateException {
            AcpIdleTimeout(String msg) { super(msg); }
        }

        /** 平台按配置上限收口：agent 当时还在正常干活，这个责任在平台，别写成 agent 失败。 */
        static final class AcpMaxRuntime extends IllegalStateException {
            AcpMaxRuntime(String msg) { super(msg); }
        }

        /**
         * 唯一的 stdout 读者。读到**任何一行**就把 lastFrameAt 清零——这是静默超时的唯一清零点，
         * 不看内容是不是 JSON（心跳、空行也是"还活着"的证据）。然后按形状分流：
         * 有 id 又有 method 是服务端请求（审批／fs），只有 method 是 session/update 通知，只有 id 是回包。
         * 空行、不以 { 开头、解析不了的行一律静默跳过：这里抛不得，一旦抛出去这条线程就没了，
         * 之后没人读 stdout，任务会一路挂到静默超时被误判成"agent 卡住"。分流里真抛出 RuntimeException
         * 也记日志后跳过这一帧继续读；审批那种要等人的请求已经改成异步，不占这条线程。
         * 只有回写响应失败（IOException）才 return，进程正常退出也 return——两种都由主线程那边的等待收口。
         * frames 只数解析成功的那几条，所以它跟 stdout_bytes 不成比例是正常现象。
         */
        private void readLoop(Process p) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    // 静默计时的清零点：读到**任何一行** stdout 就算"它还活着"，不看内容是不是 JSON。
                    // 有的 agent 会在长思考期间往 stdout 塞心跳或空行，那些也是"没卡死"的证据。
                    lastFrameAt = System.currentTimeMillis();
                    ctx.sink().addMetric("stdout_bytes", line.length() + 1L);
                    ar.stdout(line);
                    if (line.isBlank() || !line.startsWith("{")) continue;
                    JsonNode msg;
                    try { msg = om.readTree(line); } catch (Exception e) { continue; }
                    frames++;
                    ctx.sink().addMetric("frames", 1);
                    ar.frame("agent→hub", line);
                    log.debug("[{}] ← {}", ctx.taskId(), line.length() > 600 ? line.substring(0, 600) + "…" : line);
                    try {
                        if (msg.has("id") && msg.has("method")) handleServerRequest(msg);
                        else if (msg.has("method")) handleUpdate(msg);
                        else if (msg.has("id")) {
                            var f = pending.remove(msg.path("id").asInt());
                            if (f != null) {
                                if (msg.has("error")) f.completeExceptionally(new IllegalStateException(msg.path("error").toString()));
                                else f.complete(msg.path("result"));
                            }
                        }
                    } catch (IOException e) {
                        // 回写失败（管道断了/被关）：对端已经收不到任何响应，继续挂着只会拖到 900 秒静默超时
                        // 被写成「agent 卡住」。当场把未决请求判失败，把真实原因留给任务收口。
                        log.warn("[{}] 回写 ACP 响应失败: {}", ctx.taskId(), e.toString());
                        failPending("ACP 回写响应失败（子进程 stdin 管道已断）", e);
                        return;
                    } catch (RuntimeException e) {
                        // 这条线程是唯一的 stdout 读者，绝不能因为某一帧处理不下去就没了：
                        // 跳过这一帧继续读，否则没人掏管道，整轮会挂到静默超时被误判成「agent 卡住」。
                        // 但如果坏的是服务端请求，必须回一个 JSON-RPC error，不然对端会永远等这条响应。
                        log.error("[{}] 处理 ACP 帧异常，跳过这一帧继续读: {}", ctx.taskId(), e.toString(), e);
                        if (msg.has("id") && msg.has("method")) {
                            try {
                                ObjectNode err = om.createObjectNode().put("jsonrpc", "2.0");
                                err.set("id", msg.get("id"));
                                err.set("error", om.createObjectNode().put("code", -32603)
                                    .put("message", "hub 处理请求失败: " + e.getMessage()));
                                send(err);
                            } catch (Exception ignored) { /* 回写也失败就交给下面管道中断那一支 */ }
                        }
                    }
                }
            } catch (IOException e) {
                // stdout 读失败/关闭：不会再有任何回包，未决请求必须立刻失败而不是等静默超时
                log.warn("[{}] ACP stdout 读循环结束: {}", ctx.taskId(), e.toString());
                failPending("ACP stdout 读循环中断", e);
            }
        }

        /** 读线程/回写故障时把未决请求一次性判失败：让任务立刻带真实原因收口，而不是挂到静默超时。 */
        private void failPending(String why, Throwable e) {
            if (pending.isEmpty()) return;
            String msg = why + (e == null ? "" : "：" + e) + "；stderr=" + oneLine(tailErr());
            pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException(msg)));
            pending.clear();
        }

        /**
         * session/update 归一：正文与思考走 delta（要按段聚合，也拼进 result 全文），
         * 工具、计划这类"一次一件事"走 emit 落成整行。
         * 非 session/update 的方法名直接忽略——各家会往里塞私有通知，判失败等于把正常任务打死；
         * switch 的 default 同理，读不懂的形状宁可界面上少一条，也不能当正文喂进时间线。
         * replaying 为真时只计数、两处都不进：那是 session/load 重放的历史，见 run()。
         * 工具名分两处取：tool_call 用 kind（各家 ACP 里最稳的"工具名"，没有才退 title）并记进 toolNames，
         * tool_call_update 只带 toolCallId，必须回查那份名字，否则按工具名统计的成败流水全空着。
         */
        private void handleUpdate(JsonNode msg) {
            if (!msg.path("method").asText().equals("session/update")) return;
            // 续会话时 agent 会把上一轮到这一轮之间的历史整段重放一遍（session/load 的规矩）。
            // 这些是「已经看过」的内容：既不能进本轮时间线（同一步画两遍、字数翻倍），
            // 更不能混进本轮正文（result 会把历史那篇当成这次的回答）。只计数，条数交给界面那一行说清楚。
            if (replaying) { replayedUpdates++; return; }
            JsonNode u = msg.path("params").path("update");
            String kind = u.path("sessionUpdate").asText();
            switch (kind) {
                case "agent_message_chunk" -> ctx.sink().delta("message", u.path("content").path("text").asText(""));
                case "agent_thought_chunk" -> ctx.sink().delta("thought", u.path("content").path("text").asText(""));
                case "tool_call" -> {
                    // kind＝read/execute/search… 是各家 ACP 里最稳定的「工具名」；没有才退回 title（一句描述）
                    String id = u.path("toolCallId").asText("");
                    String tn = u.path("kind").asText("");
                    if (tn.isEmpty()) tn = u.path("title").asText("");
                    if (tn.isEmpty()) tn = "工具";
                    if (!id.isEmpty()) toolNames.put(id, tn);
                    noteToolBudget(u);
                    String st = u.path("status").asText("");
                    ctx.sink().tool("call", tn, st.isEmpty() ? null : st);
                    ctx.sink().emit("tool_call", u.path("title").asText(""), u.toString());
                }
                case "tool_call_update" -> {
                    String id = u.path("toolCallId").asText("");
                    String st = u.path("status").asText("");
                    String tn = u.path("kind").asText("");
                    if (tn.isEmpty()) tn = toolNames.getOrDefault(id, "");
                    noteToolBudget(u);
                    ctx.sink().tool("result", tn, st);
                    ctx.sink().emit("tool_result", st, u.toString());
                }
                case "plan" -> ctx.sink().emit("plan_update", null, u.toString());
                default -> { }
            }
        }

        /**
         * 服务端主动来的请求就三种：审批、读文件、写文件；其余一律回 -32601 method not found。
         * 每条出口都必须有人回响应——JSON-RPC 不该有请求没响应，对端会一直等。
         * 审批是唯一会「等人」的请求，单独走 {@link #handleApproval}：它绝不能占着 readLoop。
         * 两个 fs handler 自己把异常收成 JSON-RPC error 回给对端、从不外抛，就是为这条读线程不能死。
         */
        private void handleServerRequest(JsonNode msg) throws IOException {
            String method = msg.path("method").asText();
            if (method.equals("session/request_permission")) { handleApproval(msg); return; }
            // JSON-RPC 规定响应 id 必须与请求 id 完全一致；原样回显（数字/字符串都保留），
            // 以前用 asInt() 重新构造，对端若发的是字符串 id 会永远匹配不上回包。
            ObjectNode resp = om.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", msg.get("id"));
            switch (method) {
                case "fs/read_text_file" -> readTextFile(msg, resp);
                case "fs/write_text_file" -> writeTextFile(msg, resp);
                default -> resp.set("error", om.createObjectNode().put("code", -32601).put("message", "method not found: " + method));
            }
            send(resp);
        }

        /**
         * 审批异步等：readLoop 是唯一的 stdout 读者，等人处置的这十几秒里它必须继续掏管道。
         * 同步等的那版实测把对端憋死——等人 13 秒里 OS 管道写满，DevEco 的 bash 工具从 574ms
         * 被拖到 12460ms、正好在答复那一刻才完成，而 glob 那条授权答复此后再没被处理，
         * 整轮永久失联直到 900 秒静默超时（t-eff0d5fa / t-15292c5b / t-a199d452 三次复现；
         * 同一场景命中已记住的授权、readLoop 不阻塞时一次就过）。
         * 回写走 send()，它本来就 synchronized，工作线程与多条审批线程共用同一个 writer 是安全的。
         * 审批那一档超时仍须明显小于 acp.idle-timeout-seconds：没人点的审批要先被记成
         * approval_expired，而不是被误判成「agent 卡死」。
         */
        private void handleApproval(JsonNode msg) {
            JsonNode params = msg.path("params");
            List<Map<String, Object>> opts = new ArrayList<>();
            for (JsonNode o : params.path("options")) {
                opts.add(Map.of("optionId", o.path("optionId").asText(o.path("option_id").asText("")),
                                "name", o.path("name").asText(), "kind", o.path("kind").asText()));
            }
            Perm p = permission(params.path("toolCall"));
            long aw0 = System.currentTimeMillis();
            ObjectNode resp = om.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", msg.get("id"));
            // 等人处置期间把「等的是哪一步」记在流水上：超时收尾那句要念得出这一步（见 Sink.pendingApproval）
            if (pendingApprovals.incrementAndGet() == 1) ctx.sink().notePendingApproval(p.title());
            Thread.ofVirtual().start(() -> {
                AgentAdapter.ApprovalPort.Decision dec = null;
                try {
                    dec = ctx.approvals().request(new AgentAdapter.ApprovalPort.Ask(
                        ctx.taskId(), p.title(), opts,
                        ctx.profile() == null ? null : ctx.profile().id(),
                        ctx.workdir(), p.tool(), ctx.allowWrite(), p.resource()));
                    String chosen = dec.optionId();
                    if (chosen == null) {
                        // 没拿到答复分两种：等到超时（平台按规则中止，用户没点过取消）/ 任务先被收掉。
                        // 只有前者要记 abortReason——它决定界面上写「审批超时中止」还是「用户取消」。
                        if ("expired".equals(dec.reason())) ctx.sink().markAbort("approval_expired");
                        resp.set("result", om.createObjectNode().set("outcome", om.createObjectNode().put("outcome", "cancelled")));
                    } else {
                        // ACP 的 RequestPermissionOutcome 是平铺判别式：{outcome:"selected", optionId}
                        // 或 {outcome:"cancelled"}。曾经写成嵌套的 {outcome:{selected:{optionId}}}——
                        // 平台自己的假 agent 照抄了这个错形状所以自检全绿，真实 agent 一律判成"没授权"：
                        // 实测 t-1cc7e6f6 用户点了「Always Allow」，CodeBuddy 回
                        // errorMessage=Permission denied for tool(s): unknown、stopReason=cancelled。
                        var outcome = om.createObjectNode().put("outcome", "selected").put("optionId", chosen);
                        resp.set("result", om.createObjectNode().set("outcome", outcome));
                    }
                    // 事件文本要分清三种结局：用户刚点的 / 平台按已记住的授权自动放的 / 没人处置。
                    // 全写成 selected:xxx 的话，时间线上看不出这次没等人。
                    String verdict = chosen == null ? "timeout/cancelled"
                        : "grant".equals(dec.reason()) ? "auto:" + chosen : "selected:" + chosen;
                    ctx.sink().emit("approval", verdict, params.toString());
                    log.info("[{}] 审批 {} 结果={}（{}）等待={}ms", ctx.taskId(), p.title(), chosen,
                        chosen == null ? dec.reason() : "grant".equals(dec.reason()) ? "命中已记住的授权" : "用户点选",
                        System.currentTimeMillis() - aw0);
                    send(resp);
                } catch (IOException e) {
                    log.warn("[{}] 回写审批响应失败: {}", ctx.taskId(), e.toString());
                } catch (RuntimeException e) {
                    // 审批这一步自己坏了也不能把对端晾着：按取消回一条，让它自己收口。
                    log.error("[{}] 审批处理异常，按取消回给 Agent: {}", ctx.taskId(), e.toString(), e);
                    try {
                        resp.set("result", om.createObjectNode().set("outcome", om.createObjectNode().put("outcome", "cancelled")));
                        send(resp);
                    } catch (IOException io) {
                        log.warn("[{}] 回写审批响应失败: {}", ctx.taskId(), io.toString());
                    }
                } finally {
                    ctx.sink().addMetric("approval_wait_ms", System.currentTimeMillis() - aw0);
                    // 超时那条要把「等的是哪一步」留给收尾文案，所以只有非超时才清；
                    // 并发审批时还得等最后一条也处置完，不然会把别人正在等的那一步抹掉。
                    boolean expired = dec != null && "expired".equals(dec.reason());
                    if (pendingApprovals.decrementAndGet() == 0 && !expired) ctx.sink().notePendingApproval(null);
                }
            });
        }

        /**
         * 一次权限请求的「看得懂的标题」＋「工具名」＋「真正碰到的资源路径」。
         * 工具名与入参摘要必须单独拿出来：标题给人看，工具名给「始终允许」缓存当键。
         * 资源路径同样单独拿：只有它能回答「这次放行到底放的是哪个文件」，
         * 光看标题会把「读 README.md」的放行记成「读这个工作区里任何文件」的放行。
         */
        private record Perm(String title, String tool, String resource) { }

        /**
         * 标题按三层取：agent 自己给的 {@code toolCall.title} 最好；没有就从
         * {@code _meta} 里找以 toolName 结尾的字段（实测 CodeBuddy 报的是 {@code codebuddy.ai/toolName}），
         * 再用 {@code rawInput} 里最能说明意图的一项拼成「Bash：cat -A ../test.txt」。
         * 原来只读 title——CodeBuddy 的 toolCall 只有 toolCallId/rawInput/_meta 三个键，压根没 title，
         * 于是所有审批都显示同一句「Agent 请求执行操作」，读文件和跑命令长得一模一样，
         * 用户看不出这条和上一条有什么区别，只觉得"为什么又让我审批"。
         */
        private static Perm permission(JsonNode tc) {
            String tool = "";
            JsonNode meta = tc.path("_meta");
            if (meta.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = meta.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (e.getKey().endsWith("toolName") && e.getValue().isTextual()) {
                        tool = e.getValue().asText();
                        break;
                    }
                }
            }
            if (tool.isBlank()) tool = firstText(tc, "name", "toolName", "kind");
            String title = tc.path("title").asText("");
            if (title.isBlank()) {
                String brief = argsBrief(tc.path("rawInput"));
                title = tool.isBlank() && brief.isBlank() ? "Agent 请求执行操作"
                    : (tool.isBlank() ? "Agent 请求执行操作" : tool)
                      + (brief.isBlank() ? "" : "：" + brief);
            }
            // 资源路径：ACP 把它放在 toolCall.locations[].path，各家也常在 rawInput 里带 path/file_path。
            // 命令类工具（Bash 等）两处都没有，返回 null＝「问不出路径」，不是「任何路径」。
            String resource = "";
            for (JsonNode loc : tc.path("locations")) {
                String s = loc.path("path").asText("");
                if (!s.isBlank()) { resource = s; break; }
            }
            if (resource.isBlank()) resource = firstText(tc.path("rawInput"), "path", "file_path", "filePath");
            return new Perm(title, tool, resource.isBlank() ? null : resource);
        }

        /**
         * 入参摘要：命令优先（这是最常被问的一类），其次文件路径，再次描述，
         * 都没有就取第一个短字符串值。压成一行、截到 96 字，标题才不会被一条长命令撑爆。
         */
        private static String argsBrief(JsonNode raw) {
            if (!raw.isObject()) return "";
            String v = firstText(raw, "command", "cmd", "file_path", "filePath", "path", "description");
            if (v.isBlank()) {
                Iterator<String> it = raw.fieldNames();
                while (it.hasNext()) {
                    JsonNode n = raw.get(it.next());
                    if (n.isTextual() && !n.asText().isBlank()) { v = n.asText(); break; }
                }
            }
            v = v.replaceAll("\\s+", " ").trim();
            return v.length() > 96 ? v.substring(0, 96) + "…" : v;
        }

        /**
         * 按给定顺序取第一个非空白的文本字段，全都没值时回空串而不是 null——调用方直接把它拼进标题和
         * 审批文案，回 null 会拼出字面量 "null"。"字段存在但是空白"与"字段不存在"在这里是同一个结果。
         */
        private static String firstText(JsonNode n, String... keys) {
            for (String k : keys) {
                String s = n.path(k).asText("");
                if (!s.isBlank()) return s;
            }
            return "";
        }

        /**
         * 替 agent 读工作目录内的一个文件：line 从 1 数起（小于 1 按 1 处理），limit 没给就读到末尾，
         * 行号超出总行数只回空 content 而不报错（对端把它读成"这文件没这么多行"）。
         * 越围栏、文件不存在、读不动这些异常一律收成 -32000 回给对端，绝不外抛——抛出这条读线程就死了。
         * fs_read 里的 bytes 是**字符数**（sb.length()，UTF-8 解出来的），不是字节数，别拿它跟 stdout_bytes 对账；
         * 读到的全文还会随这条响应原样进 frames.jsonl，档案体积因此会明显大于对话本身。
         */
        private void readTextFile(JsonNode msg, ObjectNode resp) {
            JsonNode params = msg.path("params");
            String target = params.path("path").asText("");
            try {
                Path f = insideReadScope(target);
                // SQL 等历史脚本常是 GBK/GB18030：严格 UTF-8 解会出现 MalformedInputException
                //（对端记成 "Input length = 1"，那次 Read 直接失败）。先按严格 UTF-8 解，
                // 解不动再按 GB18030 解——两种编码在项目里都实际存在。
                byte[] bytes = Files.readAllBytes(f);
                String all;
                try {
                    all = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
                } catch (CharacterCodingException notUtf8) {
                    all = new String(bytes, Charset.forName("GB18030"));
                }
                List<String> lines = new ArrayList<>();
                try (BufferedReader br = new BufferedReader(new StringReader(all))) {
                    String l;
                    while ((l = br.readLine()) != null) lines.add(l);
                }
                int line = Math.max(1, params.path("line").asInt(1));
                int limit = params.path("limit").asInt(lines.size());
                StringBuilder sb = new StringBuilder();
                for (int i = line - 1; i < Math.min(lines.size(), line - 1 + Math.max(0, limit)); i++) sb.append(lines.get(i)).append('\n');
                resp.set("result", om.createObjectNode().put("content", sb.toString()));
                try {
                    ctx.sink().emit("fs_read", target, "{\"bytes\":" + sb.length() + "}");
                } catch (Exception emitErr) {
                    // 事件落盘失败绝不能挡住给对端回包，否则 agent 会永远等这条 fs 响应
                    log.warn("[{}] fs_read 事件落盘失败（响应照发）: {}", ctx.taskId(), emitErr.toString());
                }
                log.info("[{}] fs/read_text_file {} → {} 字符", ctx.taskId(), f, sb.length());
            } catch (Exception e) {
                resp.set("error", om.createObjectNode().put("code", -32000).put("message", String.valueOf(e.getMessage())));
                log.warn("[{}] fs/read_text_file 失败 {}: {}", ctx.taskId(), target, e.toString());
            }
        }

        /**
         * 替 agent 落盘。allowWrite 在这里再判一次才算数——initialize 里声明的 writeTextFile 只是能力位，
         * 任务没勾「允许改文件」就回 -32001 并发一条 fs_write_denied，让时间线说得出"是平台拦的"
         * 而不是"agent 没写"。
         * 写之前必须先 LocalSnap.beforeWrite 留改前快照：这一步过了就没第二次机会，
         * 没进版本管理的文件只有此刻还读得到原文。
         * content 字段缺失按空串处理，等价于整篇清空覆写（对端真要写空文件也是同一条路，无从区分）。
         * fs_write 的 bytes 与 fs_read 同口径，是**字符数**不是字节数（两个平台自研通道里同名字段装的是真字节数）；
         * files_written 每次成功写盘 +1，同一个文件写两遍就记 2，跟改了几行无关。失败同样收成 -32000 不外抛。
         */
        private void writeTextFile(JsonNode msg, ObjectNode resp) {
            JsonNode params = msg.path("params");
            String target = params.path("path").asText("");
            if (!ctx.allowWrite()) {
                resp.set("error", om.createObjectNode().put("code", -32001)
                    .put("message", "写文件未授权：本任务未勾选「允许改文件」"));
                ctx.sink().emit("fs_write_denied", target, "{\"reason\":\"allowWrite=false\"}");
                log.warn("[{}] 拒绝 fs/write_text_file {}（任务未放开写权限）", ctx.taskId(), target);
                return;
            }
            try {
                Path f = insideWorkspace(target);
                String content = params.path("content").asText("");
                // 这一步是平台替 Agent CLI 落盘的，所以「没进版本管理的文件」这一轮的改前只有现在抄得到
                com.agenthub.artifact.LocalSnap.beforeWrite(ctx.archiveDir(), ctx.workdir(), f);
                if (f.getParent() != null) Files.createDirectories(f.getParent());
                boolean isNew = !Files.exists(f);
                Files.writeString(f, content, StandardCharsets.UTF_8);
                // 这一趟是平台替 Agent CLI 落盘的：刚写完盘就不许再拿写之前那份整仓状态快照，
                // 否则界面上「改动清单／目录树的颜色」会停在改前。作废口径三条通道与界面保存共用一条：
                // 一个文件只动它自己那个仓库，就只作废那个仓库的那一份快照与它自己的正文缓存
                // （整表清会把别的仓库刚焐热的状态一起洗掉，本机单仓库冷跑 2~7.7 秒）。
                com.agenthub.workspace.FsBrowser.afterDiskWrite(f, isNew);
                resp.set("result", om.createObjectNode());
                try {
                    ctx.sink().emit("fs_write", target, "{\"bytes\":" + content.length() + "}");
                } catch (Exception emitErr) {
                    log.warn("[{}] fs_write 事件落盘失败（响应照发）: {}", ctx.taskId(), emitErr.toString());
                }
                ctx.sink().addMetric("files_written", 1);
                log.info("[{}] fs/write_text_file {} ← {} 字符", ctx.taskId(), f, content.length());
            } catch (Exception e) {
                resp.set("error", om.createObjectNode().put("code", -32000).put("message", String.valueOf(e.getMessage())));
                log.warn("[{}] fs/write_text_file 失败 {}: {}", ctx.taskId(), target, e.toString());
            }
        }

        /** 路径围栏：只允许读写工作目录内的文件；没给工作目录就一律拒绝（没有该写的地方）。 */
        private Path insideWorkspace(String target) throws IOException {
            return com.agenthub.core.PathKey.inside(ctx.workdir(), target);
        }

        /**
         * 读操作的围栏：工作目录之外，已登记的「附加可读目录」（read_dirs，界面芯片那一排）也放行。
         * ACP 这条通道里平台就是文件桥（fs/read_text_file 由平台代读），CLI 通道靠 --add-dir 并进来的
         * 目录在这里必须同样并进来，否则同一条登记在 CLI 通道有效、在 ACP 通道形同虚设——
         * 实测 t-1ab8ec0f：用户对读 F 盘需求文档点了「始终允许」，审批这关过了，
         * 这道围栏接着回「越界路径」，agent 只能回一句「被会话权限拦截」。
         * 只放宽读：{@link #writeTextFile} 仍走 {@link #insideWorkspace}，写永远只在任务工作区内。
         * 登记名单按每轮会话开场快照一份（与 CLI 通道下发时拼参数同一口径，中途登记的下轮生效）。
         */
        private Path insideReadScope(String target) throws IOException {
            try {
                return insideWorkspace(target);
            } catch (IOException inWorkspaceMiss) {
                for (String dir : extraReadDirs()) {
                    try { return com.agenthub.core.PathKey.inside(dir, target); }
                    catch (IOException ignore) { /* 不在这个登记目录里，试下一条 */ }
                }
                throw inWorkspaceMiss;
            }
        }

        /** 本轮可放行的附加可读目录（绝对路径）；探测会话没有 DB，给空表＝围栏退回只认工作目录。 */
        private List<String> extraReadDirs() {
            if (readDirsSnapshot != null) return readDirsSnapshot;
            List<String> l = new ArrayList<>();
            if (db != null) {
                for (Db.ReadDir r : db.listReadDirs()) {
                    try {
                        java.nio.file.Path d = java.nio.file.Path.of(r.path());
                        if (java.nio.file.Files.isDirectory(d)) l.add(d.toAbsolutePath().normalize().toString());
                    } catch (Exception ignore) { /* 登记坏了的路径不放进围栏，TaskService 下发时会点名 */ }
                }
            }
            // 技能库根目录（第六十二批）：目录层注入的 SKILL.md 路径都在 dataDir/skills 下，属工作区之外——
            // 文件桥不放行的话，agent 按目录提示去读只会得到一句「越界路径」。有启用中的技能才放行。
            if (cfg != null) {
                try {
                    java.nio.file.Path sk = cfg.dataDir.resolve("skills");
                    if (com.agenthub.cfg.SkillManager.hasEnabled(cfg) && java.nio.file.Files.isDirectory(sk))
                        l.add(sk.toAbsolutePath().normalize().toString());
                } catch (Exception ignore) { /* 读不了就不放行：目录层还在，agent 会明说读不到 */ }
            }
            readDirsSnapshot = List.copyOf(l);
            return readDirsSnapshot;
        }

        /** 附加可读目录的本轮快照；null＝还没取过（懒加载，第一次读到工作目录外的文件才算）。 */
        private List<String> readDirsSnapshot;
    }
}
