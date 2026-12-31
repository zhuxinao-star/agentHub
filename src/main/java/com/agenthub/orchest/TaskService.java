package com.agenthub.orchest;

import com.agenthub.adapter.*;
import com.agenthub.artifact.Git;
import com.agenthub.artifact.LocalSnap;
import com.agenthub.authz.ApprovalService;
import com.agenthub.authz.Secrets;
import com.agenthub.cfg.Config;
import com.agenthub.core.Errors;
import com.agenthub.core.Models;
import com.agenthub.core.Models.*;
import com.agenthub.observe.TaskArchive;
import com.agenthub.router.Router;
import com.agenthub.store.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 编排核心：状态机驱动（详细设计 §5）+ fanout 赛马（竞品 Crystal/vibe-kanban 融合，结束后自动汇总）
 * + Artifact 挂接 + 运行档案与指标落盘。
 */
public final class TaskService {
    private static final Logger log = LoggerFactory.getLogger(TaskService.class);
    /** tool_* 事件 data 落库上限（字符）：界面原始折叠只显示 4000 字，留 16KB 足够排查，再多只是重复放大。 */
    private static final int EV_DATA_MAX = 16 * 1024;

    private final Config cfg;
    private final Db db;
    private final Router router;
    private final ApprovalService approvals;
    /** 独立工作树（W2）：并发写任务各用一棵，跑完回收；非 git 目录退回直写。 */
    private final com.agenthub.artifact.Worktrees worktrees;
    private final Map<Kind, AgentAdapter> adapters = new EnumMap<>(Kind.class);
    /** 「平台执行器」通道：kind 仍是 OPENAI_COMPAT，靠 profile.writer() 认，不能塞进 kind 表。 */
    private final AgentAdapter writerAdapter;
    /** 「平台 Agent」通道：同上，靠 profile.agentLoop() 认。工具循环在平台手里，不启动任何 CLI。 */
    private final AgentAdapter agentAdapter;
    /**
     * 会话服务（字段注入，不用构造注入：TaskService 与 SessionService 互相需要对方，
     * 构造期成环会直接起不来）。未注入时＝没启用会话能力，任务链路照旧。
     */
    private SessionService sessionService;
    /**
     * 需求台的收尾钩子：按 task_id 认领，把调研/查证结果落成落地卡。
     * 与会话写回一样走终态统一出口，不另挂执行线程——加一个模块不该多一种收尾路径。
     */
    private java.util.function.Consumer<String> requirementHook;
    /** 本次启动清扫掉的遗留任务 id，等 {@link #setSessionService} 被调到时补写回会话（写完清空）。 */
    private List<String> orphanIds = List.of();

    public void setRequirementHook(java.util.function.Consumer<String> hook) {
        this.requirementHook = hook;
    }
    /** 装配顺序决定的 setter：`api/Beans` 先建任务服务、后建会话服务，所以启动清扫只能把孤儿 id 先攒着，等这里被调到再补写回会话。 */
    public void setSessionService(SessionService s) {
        this.sessionService = s;
        // 启动清扫跑在构造里，那时会话服务还没建起来（两个 bean 互相依赖，见 api/Beans）。
        // 这里补一次写回：服务重启打断的那一轮也是用户问过的一轮，不补的话它在会话里就只剩用户那一问，
        // 连刷新都刷不出来——和「跑完了但这里没结果」是同一个洞的第三种形态（另两种：单任务收尾、父任务汇总）。
        if (s != null && !orphanIds.isEmpty()) {
            for (String id : orphanIds) {
                try { s.onTaskDone(id, false); }
                catch (Exception e) { log.warn("启动清扫补写会话失败 {}：{}", id, e.toString()); }
            }
            log.info("启动清扫：{} 个遗留轮的结果已补写回各自会话", orphanIds.size());
            orphanIds = List.of();
        }
    }
    private final Map<String, Sink> liveSinks = new ConcurrentHashMap<>();
    private final ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots;
    private final ObjectMapper om = new ObjectMapper();
    /** 桌面通知（W4）：只在顶层任务到终态时弹一条，旁路组件，坏了也不影响任务。 */
    private final com.agenthub.notify.Notifier notifier;

    public TaskService(Config cfg, Db db, Router router, ApprovalService approvals, Secrets secrets,
                       com.agenthub.notify.Notifier notifier) {
        // 不带 Spring 的调用点（CliRunner / 纯 main 测试）没有连接器宿主 bean：这里自己起一个，
        // 行为与 Web 端一致（懒启动、跨任务复用），只是不参与 warmAsync 预热。
        this(cfg, db, router, approvals, secrets, notifier, new com.agenthub.cfg.ConnectorHub(cfg));
    }

    /**
     * Web 端用这条：连接器宿主是 {@link Beans} 里的单例（warmAsync/stopAll 生命周期归 Spring），
     * 平台自研 Agent 的连接器工具与连接器页共用同一个进程池，不再各起一份 stdio 会话。
     */
    public TaskService(Config cfg, Db db, Router router, ApprovalService approvals, Secrets secrets,
                       com.agenthub.notify.Notifier notifier, com.agenthub.cfg.ConnectorHub hub) {
        this.cfg = cfg; this.db = db; this.router = router; this.approvals = approvals;
        this.notifier = notifier;
        this.worktrees = new com.agenthub.artifact.Worktrees(cfg);
        this.slots = new Semaphore(cfg.maxRunning);
        adapters.put(Kind.OPENAI_COMPAT, new GatewayAdapter(cfg, secrets));
        adapters.put(Kind.CLI_HEADLESS, new CliHeadlessAdapter(cfg));
        adapters.put(Kind.ACP, new AcpAdapter(cfg, db));
        writerAdapter = new GatewayWriterAdapter(cfg, secrets);
        agentAdapter = new GatewayAgentAdapter(cfg, secrets, hub);
        // 上一代服务留下的「执行中」任务不可能自己结束，启动时一次清扫，界面就不会永久转圈。
        this.orphanIds = db.sweepOrphans(
            "服务在本任务执行期间重启过，子进程随旧服务一起退出了；这条记录是遗留状态，重发一次即可（原始输入见运行档案）。");
        List<String> orphans = this.orphanIds;
        if (!orphans.isEmpty()) log.warn("启动清扫：{} 个遗留非终态任务已标为 failed/interrupted: {}", orphans.size(), orphans);
        int wt = worktrees.recoverOrphans();
        log.info("工作树：mode={} keep=false 目录={} 启动清扫回收 {} 棵遗留工作树",
            cfg.worktreeMode, cfg.worktreeDir, wt);
    }

    /** 这次执行要不要开独立工作树（不开的原因要能说出来，界面与日志共用这一处判定）。 */
    public boolean isolateFor(boolean allowWrite, boolean fanout, String workdir) {
        return worktrees.wanted(allowWrite, fanout) && worktrees.block(workdir) == null;
    }

    /** 开不了工作树时的人话原因；null＝开得出来。 */
    public String isolateBlock(String workdir) { return worktrees.block(workdir); }

    /**
     * 新建任务请求。
     * prompt＝用户真正敲的那句话（入库、界面显示、会话记录都用它）；
     * context＝实际发给 Agent 的文字（会话任务＝工作区记忆+会话摘要+最近原文+新问题）。
     * 两者分开是刻意的：留痕必须能看出"用户问了什么"，而"喂给模型什么"是另一回事。
     * null/空 context＝就用 prompt。
     */
    public record NewTask(String prompt, String agent, String workdir, boolean budgetZero,
                          boolean fanout, List<String> fanoutAgents, boolean allowWrite,
                          String model, String sessionId, String context,
                          /** 串联（W3）：true＝先「开发段」跑完，再由审查段复核，两段在同一条时间线上。 */
                          boolean chain,
                          /** 本条链的审查段用哪家（null＝用 config 的 chain.reviewer）。 */
                          String reviewer,
                          /** 项目说明注入（W5）：null＝跟随 config 的 project-brief.enabled；true/false＝这条任务点名。 */
                          Boolean injectBrief,
                          /** 随这条指令一起发出的图（第三十五批）。null/空＝没带图，与改造前完全同一条路。
                           *  它只活在"这一条任务的这一次下发"里：不进会话历史、不拼进上下文，所以续轮拿不到它。
                           *  但每条任务都会把它原样存进自己的运行档案（{@code attachments/}），
                           *  于是重试、赛马子任务、串联两段都能按各自的档案把它读回来——
                           *  第四十四批前"重发一律不带图"就是因为这句注释被当成了事实。 */
                          List<AgentAdapter.Image> attachments,
                          /** 这条任务点名要带的技能（第六十三批）：技能库里的名字，运行时把 SKILL.md 全文
                           *  在预算内注入；null/空＝只带技能目录（老行为）。它会随任务落库、随重试/续轮/
                           *  赛马子任务/串联两段一起传递，所以「重跑一遍」与「当初那一遍」是同一套点名。 */
                          List<String> skills,
                          /** ACP 会话模式点名（第七十九批，deveco 的 build/plan/goal）：null/空＝通道默认。
                           *  只有自报 configOptions[id=mode] 的 ACP 通道认它，其余通道带着会在下发处明说被忽略。 */
                          String mode,
                          /** 方案段（第九十七批）：null＝不出方案直接做；给了＝先由这一家（{@code 出方案}）只读出实施方案，
                           *  实施方案连同原指令再交给执行者落地。可与 {@code chain} 叠加成「方案 → 实现 → 审查」三段。 */
                          String planner,
                          /** 方案段点名的模型（第九十七批）：null/空＝方案段用那家通道自己的默认模型。
                           *  与 {@code model}（开发段/实现段的模型）分开，两家可以是不同通道、不同模型。 */
                          String plannerModel) {

        /** 还没接「方案段模型」的老调用点：plannerModel 空，方案段用通道默认。 */
        public NewTask(String prompt, String agent, String workdir, boolean budgetZero,
                       boolean fanout, List<String> fanoutAgents, boolean allowWrite,
                       String model, String sessionId, String context, boolean chain,
                       String reviewer, Boolean injectBrief, List<AgentAdapter.Image> attachments,
                       List<String> skills, String mode, String planner) {
            this(prompt, agent, workdir, budgetZero, fanout, fanoutAgents, allowWrite, model,
                sessionId, context, chain, reviewer, injectBrief, attachments, skills, mode, planner, null);
        }

        /** 老调用点（还没接方案段的）：planner 一律空，行为完全一致。 */
        public NewTask(String prompt, String agent, String workdir, boolean budgetZero,
                       boolean fanout, List<String> fanoutAgents, boolean allowWrite,
                       String model, String sessionId, String context, boolean chain,
                       String reviewer, Boolean injectBrief, List<AgentAdapter.Image> attachments,
                       List<String> skills, String mode) {
            this(prompt, agent, workdir, budgetZero, fanout, fanoutAgents, allowWrite, model,
                sessionId, context, chain, reviewer, injectBrief, attachments, skills, mode, null, null);
        }

        /** 更老的调用点（还没接技能点名的）：skills 一律空表。 */
        public NewTask(String prompt, String agent, String workdir, boolean budgetZero,
                       boolean fanout, List<String> fanoutAgents, boolean allowWrite,
                       String model, String sessionId, String context, boolean chain,
                       String reviewer, Boolean injectBrief, List<AgentAdapter.Image> attachments) {
            this(prompt, agent, workdir, budgetZero, fanout, fanoutAgents, allowWrite, model,
                sessionId, context, chain, reviewer, injectBrief, attachments, List.of(), null, null, null);
        }
    }

    /** 创建并启动任务；fanout=true 时返回父任务，子任务并行赛马。allowWrite=false 时全链路只读。 */
    public Task createAndStart(NewTask req) {
        String prompt = req.prompt();
        String workdir = req.workdir();
        String agent = req.agent();
        boolean budgetZero = req.budgetZero();
        boolean allowWrite = req.allowWrite();
        String base = req.context() == null || req.context().isBlank() ? prompt : req.context();
        List<AgentAdapter.Image> imgs = req.attachments() == null ? List.of() : req.attachments();

        // 带图的下发口径（第四十四批改的）：图是这条指令的一部分，指令走到哪一段/哪一家，图就跟到哪一段。
        // 第三十五批按「没验过」把赛马与串联整条拒掉，那是当时的事实，不是这条链的本性——
        // 现在每家通道吃不吃图写在注册表的 imageInput 上（逐家量出来的），赛马要求参赛席全部吃图、
        // 串联要求两段都吃图；有一家不吃就当场拒，绝不发出去之后再悄悄少一段少一家。
        // 形态判据也不看通道，所以放在最前面：坏图一律在下发前就拦掉，不留一条永远不到终态的任务
        String shape = attachmentProblem(imgs);
        if (shape != null) throw new IllegalArgumentException("带的图不能用：" + shape);

        Task parent = new Task();
        parent.id = "t-" + UUID.randomUUID().toString().substring(0, 8);
        parent.prompt = prompt; parent.workdir = normalizeDir(workdir); parent.budgetZero = budgetZero;
        parent.allowWrite = allowWrite; parent.model = blankToNull(req.model());
        parent.mode = blankToNull(req.mode());
        parent.sessionId = blankToNull(req.sessionId());
        parent.createdAt = System.currentTimeMillis();
        parent.injectBrief = req.injectBrief();
        // 点名技能（第六十三批）：去掉空串/首尾空白并去重，落库的与实际注入的是同一份名单。
        // 空表＝这一条没点名，跟以前一样只带技能目录。
        List<String> pinnedSkills = normalizeSkills(req.skills());
        parent.skills = pinnedSkills;
        db.touchWorkspace(parent.workdir);   // 用过的工作区排到最前（未登记过则什么都不做）

        // 项目说明注入（W5）：唯一入口就这一处，单发/赛马/串联开发段共用同一个口径。
        // effective 定在这里就不再改写：它要被下面的并行 lambda 捕获，Java 只允许捕获最终变量。
        boolean pbEnabled = parent.injectBrief == null ? cfg.projectBriefEnabled : parent.injectBrief;
        com.agenthub.workspace.ProjectBrief.Result brief =
            com.agenthub.workspace.ProjectBrief.build(parent.workdir, pbEnabled,
                cfg.projectBriefFiles, cfg.projectBriefMaxChars);
        // 全局规范（跨工作区的公约数）排在项目说明之前：越通用的越先说，各工作区自己的规矩压在后头。
        SessionService.GlobalMem gm = sessionService == null
            ? new SessionService.GlobalMem("none", "没写过", "", 0, 0, false, "")
            : sessionService.globalMem();
        // 技能目录（第六十二批）：平台技能库的「可用技能」名单，排在全局规范之后、项目说明之前。
        // 只带目录不带全文（agent 按需读 SKILL.md，skills 根目录已并入附加可读目录链路）。
        com.agenthub.cfg.SkillManager.Catalog sk = com.agenthub.cfg.SkillManager.catalogFor(cfg, parent.workdir);
        // 点名技能（第六十三批）：日记里点过的几条直接把 SKILL.md 全文放进上下文，紧跟在目录之后；
        // 找不到/停用/超预算的每一条都会在时间线上说明，不会悄悄当成带上。
        com.agenthub.cfg.SkillManager.Pinned pinned =
            com.agenthub.cfg.SkillManager.pinnedForTask(cfg, pinnedSkills, cfg.skillsPinnedMaxChars);
        final String effective = gm.block() + sk.block() + pinned.block() + brief.block() + base;

        log.info("新任务 {} prompt={}字 agent={} model={} fanout={} workdir={} budgetZero={} allowWrite={} session={} 实发上下文={}字 项目说明={}({}字) 全局规范={}({}字) 技能目录={}({}条,{}字) 点名技能={}({}条,{}字) 带图={}张",
            parent.id, prompt.length(), agent == null ? "(自动路由)" : agent,
            parent.model == null ? "(通道默认)" : parent.model, req.fanout(), parent.workdir, budgetZero, allowWrite,
            parent.sessionId, effective.length(), brief.state(), brief.injectedChars(), gm.state(), gm.injected(),
            sk.state(), sk.count(), sk.injected(), pinned.state(), pinned.count(), pinned.injected(), imgs.size());

        // 串联的两种形状（第九十七批加了前一种）：
        //   方案 → 实现（可再接审查）：擅长出方案的那家先只读写实施方案，方案连同原指令交给执行者落地；
        //   开发 → 审查（原来的 W3）：执行者先做，再由审查者只读复核。
        boolean planFirst = blankToNull(req.planner()) != null;
        if (req.chain() || planFirst) {
            if (req.fanout()) {
                throw new IllegalArgumentException("串联（方案→实现 / 开发→审查）与赛马不能同时勾：赛马是同一条指令多家并跑对比，"
                    + "串联是一家做完再交给下一段。要么取消赛马只留一家进串联，要么这次先不串联。");
            }
            String devAgent = req.agent() == null ? router.route(null, prompt, budgetZero).agentId() : req.agent();
            AgentProfile dp = cfg.agents.get(devAgent);
            if (dp == null || !dp.enabled()) {
                throw new IllegalStateException("串联的实现段那家在注册表里不存在或已停用：" + devAgent
                    + "（整条链重发时按上一轮那家点名，换成别家或把它启用后再试）");
            }
            // 点名走的是这条分支，不经过 Router.route——闸门必须在这里当场判一次，
            // 否则勾了 budget-zero 仍能借串联起付费通道（审查段那边由 reviewerFor→route 已经过闸门，只有实现段漏了）。
            String devGate = Router.freeGateBlock(budgetZero, dp);
            if (devGate != null) {
                throw new IllegalStateException("串联的实现段" + devAgent + "用不了：" + devGate
                    + "（整条链都不能用付费通道；取消 budget-zero 或换一家免费的）");
            }
            String plannerAgent = null;
            // 方案段点名的模型（第九十七批）：单独一路，缺省＝方案段那家通道自己的默认，绝不沿用开发段的模型名
            String plannerModel = planFirst ? blankToNull(req.plannerModel()) : null;
            if (planFirst) {
                // 方案段点名「auto」或空＝让平台路由现选一家；否则必须是注册表里启用着的那家
                plannerAgent = req.planner().trim();
                if (plannerAgent.isEmpty() || "auto".equalsIgnoreCase(plannerAgent)) {
                    // auto：先按能力评估里设计分最高的启用家选（不与实现段撞同一家），没评估再让路由现选
                    plannerAgent = autoPlanner(devAgent, budgetZero);
                    if (plannerAgent == null) plannerAgent = router.route(null, prompt, budgetZero).agentId();
                }
                AgentProfile pp = cfg.agents.get(plannerAgent);
                if (pp == null || !pp.enabled()) {
                    throw new IllegalStateException("方案段那家在注册表里不存在或已停用：" + plannerAgent
                        + "（换成别家或把它启用后再试）");
                }
                String pGate = Router.freeGateBlock(budgetZero, pp);
                if (pGate != null) {
                    throw new IllegalStateException("方案段" + plannerAgent + "用不了：" + pGate
                        + "（整条链都不能用付费通道；取消 budget-zero 或换一家免费的）");
                }
            }
            String[] rv = req.chain() ? reviewerFor(req.reviewer(), devAgent, prompt, budgetZero) : new String[]{null, null};
            String reviewer = rv[0];
            // 带图＝每一段都要拿到同一批图（做事的看图做事，后面几段拿同一张图对着看）。
            // 任何一段那家吃不下图就在落库前拒：起了一半才发现某段没图，等于用户收到一份没人对着图看过的产出。
            if (!imgs.isEmpty()) {
                List<String[]> segs = new ArrayList<>();
                if (planFirst) segs.add(new String[]{"方案段", plannerAgent, plannerModel});
                segs.add(new String[]{planFirst ? "实现段" : "开发段", devAgent, parent.model});
                if (req.chain()) segs.add(new String[]{"审查段", reviewer, parent.model});
                for (String[] seg : segs) {
                    String gate = imageGate(cfg, seg[1], seg[2], imgs);
                    if (gate != null) {
                        throw new IllegalArgumentException("带图的串联发不出去：" + seg[0] + "那家 " + seg[1]
                            + " " + gate);
                    }
                }
            }
            parent.agentId = chainParentId(planFirst, req.chain());
            db.insertTask(parent);
            // 图存进父任务的运行档案：各段各自从这里回读（startStage 走 loadAttachments(parent.id)），
            // 整条链的「这次发了什么图」也只有一份记录，不会几段各念一遍数字对不上。
            noteAttachments(parent.id, imgs);
            noteBrief(parent.id, brief, pbEnabled);
            noteGlobal(parent.id, gm);
            noteSkills(parent.id, sk);
            notePinnedSkills(parent.id, pinned);
            // 审查段那家一旦定下来就写进父任务：实现段跑完是在另一个线程里接手的，
            // 不写就只能重新按配置解析一次，界面上说的那家和真正跑的那家可能对不上。
            if (req.chain()) db.setTaskReviewAgent(parent.id, reviewer);
            setStatus(parent.id, TaskState.routed, null, null);
            Map<String, Object> head = new LinkedHashMap<>();
            head.put("dev", devAgent); head.put("planner", plannerAgent == null ? "" : plannerAgent);
            head.put("plannerModel", plannerModel == null ? "" : plannerModel);
            head.put("reviewer", reviewer == null ? "" : reviewer); head.put("fallback", rv[1] == null ? "" : rv[1]);
            db.appendEvent(parent.id, "chain", chainOpenText(planFirst, req.chain(), plannerAgent, devAgent, reviewer),
                omString(head));
            if (rv[1] != null) db.appendEvent(parent.id, "chain", "审查段换人说明：" + rv[1], null);
            log.info("[{}] 串联开工 方案={}({}) 实现={}({}) 审查={} 退回={}", parent.id, plannerAgent,
                plannerModel == null ? "通道默认" : plannerModel, devAgent,
                parent.model == null ? "通道默认" : parent.model, reviewer, rv[1]);
            // 方案段只读：只出方案，不动文件；模型用 plannerModel（缺省＝那家通道自己的默认，不沿用开发段的 model）
            if (planFirst) startStage(parent, "plan", plannerAgent, PLAN_HEAD + effective, false, plannerModel);
            else startStage(parent, "dev", devAgent, effective, allowWrite, parent.model);
            return parent;
        }

        if (!req.fanout()) {
            Router.Decision d = router.route(agent, prompt, budgetZero);
            // 带图的通道/模型闸门要等路由定了那家才能判（路由本身可能换一家），所以只能压在这之后、
            // 落库之前：判不过就一条任务都不留，不像「先建再退」那样留下一条永远不到终态的记录。
            String imgGate = imageGate(cfg, d.agentId(), parent.model, imgs);
            if (imgGate != null) {
                throw new IllegalArgumentException("这次带的图发不出去：" + imgGate
                    + "（路由这次选的是 " + d.agentId() + "）");
            }
            parent.agentId = d.agentId();
            db.insertTask(parent);
            noteAttachments(parent.id, imgs);
            setStatus(parent.id, TaskState.routed, null, null);
            noteBrief(parent.id, brief, pbEnabled);
            noteGlobal(parent.id, gm);
            noteSkills(parent.id, sk);
            notePinnedSkills(parent.id, pinned);
            db.appendEvent(parent.id, "status", "路由决策[" + d.rule() + "]: → " + d.agentId() + "（" + d.reason() + "）", null);
            boolean iso = isolateFor(allowWrite, false, parent.workdir);
            if (allowWrite && !iso && worktrees.wanted(allowWrite, false)) {
                // 配置说「要隔离」但实际开不出来：必须留在时间线上，不能只写在服务日志里
                db.appendEvent(parent.id, "worktree",
                    "想要独立工作树但开不出来：" + worktrees.block(parent.workdir) + "。本次改动会直接落在 " + parent.workdir,
                    omString(Map.of("isolated", false, "reason", String.valueOf(worktrees.block(parent.workdir)))));
                log.info("[{}] 想隔离但开不出来：{}（退回同目录直写）", parent.id, worktrees.block(parent.workdir));
            }
            exec.submit(() -> runTask(parent.id, parent.agentId, effective, parent.workdir,
                budgetZero, allowWrite, parent.model, iso, imgs));
            return parent;
        }

        // 先定参赛席再落库：路由在这里抛错时不该留下一条永远不到终态的父任务
        List<String> picked = router.fanoutAgents(req.fanoutAgents(), budgetZero);
        // 带图赛马（第四十四批）：参赛席必须家家都吃图。少一家带图＝那一家拿到的是一道没图的题，
        // 而界面上几家并排对比，用户看不出哪一家的回答其实少了半道题，这种对比不能要。
        if (!imgs.isEmpty()) {
            for (String aid : picked) {
                String gate = imageGate(cfg, aid, parent.model, imgs);
                if (gate != null) {
                    throw new IllegalArgumentException("带图的赛马发不出去：参赛席 " + aid + " " + gate
                        + "（把它取消勾选，或取消赛马只发吃得下图的那一家）");
                }
            }
        }
        boolean iso = isolateFor(allowWrite, true, parent.workdir);
        if (allowWrite && !iso && !cfg.fanoutAllowWrite) {
            throw new IllegalStateException("赛马与写权限冲突：" + picked.size()
                + " 家 Agent 会并行写同一个工作区并互相覆盖，而这次开不了独立工作树（"
                + worktrees.block(parent.workdir) + "）。请取消「允许改文件」只出方案，或关掉赛马只选一家执行"
                + "（确实要在同一目录裸并发就把 config/agenthub.yaml 的 fanout.allow-write 设为 true）。");
        }
        parent.agentId = "orchestrator:fanout";
        db.insertTask(parent);
        noteAttachments(parent.id, imgs);
        setStatus(parent.id, TaskState.routed, null, null);
        noteBrief(parent.id, brief, pbEnabled);
        noteGlobal(parent.id, gm);
        noteSkills(parent.id, sk);
        notePinnedSkills(parent.id, pinned);
        db.appendEvent(parent.id, "status", "fanout 赛马: " + String.join(" vs ", picked), null);
        if (iso) {
            db.appendEvent(parent.id, "worktree", "并发写已隔离：每家各用一棵 git 工作树（跑完自动回收），"
                + "改动不落在你的目录里，以 patch 交付，可在「运行档案」里一键采纳",
                omString(Map.of("mode", cfg.worktreeMode, "repo", parent.workdir == null ? "" : parent.workdir)));
            log.info("[{}] 赛马写权限已放开（独立工作树隔离 {} 家）", parent.id, picked.size());
        } else if (allowWrite) {
            // 放行的是「裸并发」：必须让时间线说清这次没有隔离，出了覆盖别找不到原因
            db.appendEvent(parent.id, "worktree", "并发写未隔离：" + worktrees.block(parent.workdir)
                + "，" + picked.size() + " 家会直接改同一个目录（fanout.allow-write=true 放行），覆盖风险由配置者承担",
                omString(Map.of("isolated", false, "reason", String.valueOf(worktrees.block(parent.workdir)),
                    "repo", parent.workdir == null ? "" : parent.workdir)));
        }
        for (String aid : picked) {
            Task child = new Task();
            child.id = parent.id + "-" + aid;
            child.parentId = parent.id;
            child.sessionId = parent.sessionId;
            child.prompt = prompt; child.workdir = parent.workdir; child.budgetZero = budgetZero;
            child.allowWrite = allowWrite; child.model = parent.model; child.mode = parent.mode;
            child.injectBrief = parent.injectBrief;
            child.skills = parent.skills;   // 点名技能跟着子任务落库：重发/回看都能看出这一遍按哪几条跑
            child.agentId = aid; child.createdAt = System.currentTimeMillis();
            db.insertTask(child);
            // 每家一份自己的档案副本：子任务单独重发时按它自己的 id 回读（attachmentsForRetry），
            // 只存父档案会让子任务的重发悄悄变成一道没图的题。
            noteAttachments(child.id, imgs);
            exec.submit(() -> runTask(child.id, aid, effective, parent.workdir,
                budgetZero, allowWrite, parent.model, iso, imgs));
        }
        return parent;
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }

    /**
     * 全局规范留痕：界面读这条事件显示"这次带了多少字、为什么没带全"，不重新算一遍口径。
     * 与 {@link #noteBrief} 同一套设计——写了什么、截没截、为什么，都必须能在时间线上看到。
     * state 只有四档（none＝从没写过 / empty＝写过又清空 / injected / truncated），
     * none 与 empty 分开是刻意的：「没配过」和「配了又清掉」用户要的是不同的下一步。
     */
    private void noteGlobal(String taskId, SessionService.GlobalMem g) {
        db.appendEvent(taskId, "global_memory",
            "全局规范：" + g.stateText() + " · " + g.reason()
                + "（库里原文 " + g.chars() + " 字，这次带 " + g.injected() + " 字，预算 "
                + cfg.globalMemoryMaxChars + " 字）",
            omString(Map.of("state", g.state(), "chars", g.chars(), "injected", g.injected(),
                "budget", cfg.globalMemoryMaxChars, "truncated", g.truncated())));
        log.info("[{}] 全局规范 {} 原文{}字 带{}字", taskId, g.state(), g.chars(), g.injected());
    }

    /**
     * 技能目录留痕（第六十二批）：与 {@link #noteGlobal} 同一套设计——带了什么、截没截、为什么，
     * 都要在时间线上看得见。一条可带的技能都没有时不发事件：技能库空着是常态，每轮都刷一条空话反而淹掉真信息。
     */
    private void noteSkills(String taskId, com.agenthub.cfg.SkillManager.Catalog sk) {
        if ("none".equals(sk.state())) return;
        db.appendEvent(taskId, "skill_catalog",
            "技能目录：" + sk.stateText() + " · " + sk.reason()
                + "（适用 " + sk.count() + " 条，这次带 " + sk.injected() + " 字，预算 "
                + cfg.skillsMaxChars + " 字）",
            omString(Map.of("state", sk.state(), "count", sk.count(), "chars", sk.chars(),
                "injected", sk.injected(), "budget", cfg.skillsMaxChars, "truncated", sk.truncated())));
        log.info("[{}] 技能目录 {} {}条 带{}字", taskId, sk.state(), sk.count(), sk.injected());
    }

    /**
     * 点名技能留痕（第六十三批）：与 {@link #noteSkills} 同一套口径——点了哪几条、哪几条没注入、
     * 为什么、截没截，全在时间线上。没点名就完全静默（大多数人属于这一档，不该多刷一条空话）。
     * items 原样带上，界面可以按名字逐条显示「已注入 / 已停用 / 不存在 / 缺文件 / 超预算」。
     */
    private void notePinnedSkills(String taskId, com.agenthub.cfg.SkillManager.Pinned p) {
        if ("none".equals(p.state())) return;
        db.appendEvent(taskId, "skill_pinned",
            "点名技能：" + p.stateText() + " · " + p.reason()
                + "（点名 " + p.requested() + " 条，注入 " + p.count() + " 条，" + p.injected()
                + " 字，预算 " + cfg.skillsPinnedMaxChars + " 字）",
            omString(Map.of("state", p.state(), "requested", p.requested(), "count", p.count(),
                "chars", p.chars(), "injected", p.injected(), "truncated", p.truncated(),
                "budget", cfg.skillsPinnedMaxChars, "items", p.items())));
        log.info("[{}] 点名技能 {} 点名{}条 注入{}条 带{}字", taskId, p.state(), p.requested(), p.count(), p.injected());
    }

    /** 点名技能名单标准化：去空、去首尾空白、去重保序；null/空 → 空表。 */
    static List<String> normalizeSkills(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : raw) {
            String t = s == null ? "" : s.strip();
            if (!t.isEmpty()) out.add(t);
        }
        return List.copyOf(out);
    }

    /**
     * 把这次注入的判定与来源写进时间线（W5「来源可查」），记成一条 project_brief 事件。
     * 五种状态各说各的话：关着 / 没选目录 / 目录不存在 / 目录里确实没文件 / 真的注入了——
     * 尤其是第四种，必须和第一种分清，不然用户会以为是自己把开关关了。
     * enabled 是这条任务自己的判定（点过名就按点名的，没点名跟全局配置），必须和 r.state 一起记：
     * 只记 state 会把它读成「配置没生效」，其实是用户在这条任务上手动关掉的。
     * files 里每个文件都带 chars / injected / truncated / note，界面据此分开
     * 「工作区里根本没有这个文件」与「有，但被预算截了」——这两种在数字上长得一样。
     */
    private void noteBrief(String taskId, com.agenthub.workspace.ProjectBrief.Result r, boolean enabled) {
        db.appendEvent(taskId, "project_brief",
            "项目说明注入：" + r.stateText() + "（本条判定＝" + (enabled ? "注入" : "不注入") + "）· "
                + com.agenthub.workspace.ProjectBrief.describe(r),
            omString(Map.of("state", r.state(), "enabled", enabled, "budget", r.budget(),
                "injectedChars", r.injectedChars(), "files", r.hits().stream().map(h -> Map.of(
                    "name", h.name(), "path", h.path(), "chars", h.chars(),
                    "injected", h.injected(), "truncated", h.truncated(), "note", h.note())).toList())));
        log.info("[{}] 项目说明 {}：{}", taskId, r.state(), com.agenthub.workspace.ProjectBrief.describe(r));
    }

    /**
     * 段重跑时按这条链当前的口径重算一遍注入（三态判定与首轮同源），并在父任务上补一条留痕。
     * 审查段刻意不再带：首轮也没带，重跑必须与首轮一致。
     */
    private String briefForRerun(Task parent, String text) {
        boolean enabled = parent.injectBrief == null ? cfg.projectBriefEnabled : parent.injectBrief;
        com.agenthub.workspace.ProjectBrief.Result r = com.agenthub.workspace.ProjectBrief.build(
            parent.workdir, enabled, cfg.projectBriefFiles, cfg.projectBriefMaxChars);
        noteBrief(parent.id, r, enabled);
        return r.block().isEmpty() ? text : r.block() + text;
    }

    // ---- 串联（W3）：开发段 → 审查段，只做这两段，不做通用 DAG ----
    /** 段行 id 固定为 父id-dev / 父id-review：重跑复用同一行，时间线才接得上。
     *  {@code model} 是这一段点名的模型（null＝那一段所用通道自己的默认）：方案段与实现/开发段可以不是同一个模型。 */
    private Task startStage(Task parent, String stage, String agentId, String context, boolean allowWrite, String model) {
        String id = parent.id + "-" + stage;
        Task c = db.getTask(id);
        if (c == null) {
            c = new Task();
            c.id = id; c.parentId = parent.id; c.sessionId = parent.sessionId; c.stage = stage;
            c.prompt = parent.prompt; c.workdir = parent.workdir; c.budgetZero = parent.budgetZero;
            c.allowWrite = allowWrite; c.agentId = agentId; c.model = blankToNull(model); c.mode = parent.mode;
            c.injectBrief = parent.injectBrief;
            c.skills = parent.skills;   // 分段也带着点名技能：时间线/重跑都按同一份硬要求
            c.createdAt = System.currentTimeMillis();
            db.insertTask(c);
        } else {
            db.resetStageRun(id, agentId, allowWrite);
            c = db.getTask(id);      // 重跑返回的是「清过本轮产出」的那一行，不能把上一轮的 error/result 原样带回去
        }
        boolean iso = isolateFor(allowWrite, false, parent.workdir);
        // 父任务跟着段一起进「执行中」：不然界面上它一直停在「已路由」，既看不出在跑，也没有取消按钮
        Task fresh = db.getTask(parent.id);
        if (fresh != null && !fresh.state.terminal() && fresh.state != TaskState.running) {
            setStatus(parent.id, TaskState.running, null, null);
        }
        final Task row = c;
        // 串联两段各拿一次父任务档案里的那批图（第四十四批）：没带图时父档案里没有 attachments/，
        // loadAttachments 回空表，与改造前那条纯文字的路一个字节都不差。
        List<AgentAdapter.Image> stageImgs = loadAttachments(parent.id);
        if (!stageImgs.isEmpty()) noteAttachments(row.id, stageImgs);
        exec.submit(() -> runTask(row.id, agentId, context, parent.workdir,
            row.budgetZero, allowWrite, row.model, iso, stageImgs));
        return c;
    }

    /**
     * 审查段用哪家：请求里点名 > config 的 chain.reviewer > 开发段那家。
     * 退回必须说得出原因并写进时间线——界面不能显示一家其实没被用到的 Agent。
     */
    private String[] reviewerFor(String requested, String devAgent, String prompt, boolean budgetZero) {
        String want = blankToNull(requested) != null ? requested.trim() : blankToNull(cfg.chainReviewer);
        if (want == null) return new String[]{devAgent, "配置里没指定 chain.reviewer，审查段沿用开发段那家（" + devAgent + "）"};
        if (want.equals(devAgent)) return new String[]{devAgent, "chain.reviewer 与开发段是同一家（" + devAgent + "），审查段就用它"};
        AgentProfile p = cfg.agents.get(want);
        if (p == null || !p.enabled()) {
            return new String[]{devAgent, "chain.reviewer=" + want + " 在注册表里不存在或已停用，审查段退回开发段那家（" + devAgent + "）"};
        }
        try {
            return new String[]{router.route(want, prompt, budgetZero).agentId(), null};
        } catch (RuntimeException e) {
            return new String[]{devAgent, "chain.reviewer=" + want + " 这次不可用（" + rootMsg(e) + "），审查段退回开发段那家（" + devAgent + "）"};
        }
    }

    /** 喂给审查段的简报：原指令 + 开发段产出 + diff，都按预算截断并写明截了多少。 */
    private String reviewBrief(String prompt, Task dev) {
        String patch = "";
        if (dev.patchFile != null) {
            try { patch = java.nio.file.Files.readString(java.nio.file.Path.of(dev.patchFile)); }
            catch (Exception e) { patch = "（diff 文件读不出来：" + rootMsg(e) + "）"; }
        }
        if (patch.isBlank()) patch = "（这一段没有产出 diff——可能没改文件，或改动直接落在你的目录里没形成 patch）";
        return "【审查段】你是审查者。下面是同一条指令的开发段产出与它的 diff，请只做判断，不要再修改任何文件。\n"
            + "用中文按三段输出：\n"
            + "1) 结论：可采纳 / 需修改 / 不可用（三选一，并给理由）\n"
            + "2) 具体问题：逐条列出，能定位就写 文件:行 或引用原片段，按严重程度排序\n"
            + "3) 修改建议：可直接执行的步骤（没有就写「无」）\n\n"
            + "【原始指令】\n" + prompt + "\n\n"
            + "【开发段产出】（执行者 " + dev.agentId + "，状态 " + dev.state + "）\n"
            + cap(dev.result, cfg.chainReviewChars, "开发段产出") + "\n\n"
            + "【交付物 diff】\n" + cap(patch, cfg.chainReviewChars, "diff");
    }

    /** 截断要看得见：审查者拿到的是被截过的内容时，必须知道截掉了多少，否则它会把半份产出当全份评。 */
    private static String cap(String s, int limit, String what) {
        if (s == null) return "（无）";
        if (s.length() <= limit) return s;
        return s.substring(0, limit) + "\n…（" + what + "共 " + s.length() + " 字符，只带前 " + limit
            + " 字符，截掉了 " + (s.length() - limit) + " 字符；要全文看运行档案/patch 原文）";
    }

    /**
     * 串联推进，靠 stage 字段区分，三种形状各走各的：
     *   方案 → 实现：方案段成功→拿方案起实现段（实现段才允许改文件）；
     *   实现/开发段成功：这条链带审查（plan-review / chain）→起审查段；不带（plan）→收尾；
     *   任一段没成→就地收尾并说明「只重跑这一段」的路。
     * 挂在每个任务结束的收尾处，和赛马汇总同一位置。
     */
    private void maybeContinueChain(String childId) {
        Task c = db.getTask(childId);
        if (c == null || c.stage == null || c.parentId == null) return;
        Task parent = db.getTask(c.parentId);
        if (!isChainParent(parent)) return;
        boolean planKind = parent.agentId.startsWith("orchestrator:plan");
        boolean withReview = !CHAIN_PLAN.equals(parent.agentId);
        if (planKind && "plan".equals(c.stage)) {
            if (c.state == TaskState.succeeded) {
                Task d = startStage(parent, "dev", chainDevAgent(parent), implementBrief(parent.prompt, c), parent.allowWrite, parent.model);
                db.appendEvent(parent.id, "chain", "方案段已完成（" + c.agentId + "），实现段已起：" + d.agentId
                    + "（拿到的是方案 + 原始指令；改文件从这一段开始）",
                    omString(Map.of("dev", d.agentId, "planner", c.agentId)));
                log.info("[{}] 串联推进 方案段→实现段 {}", parent.id, d.agentId);
            } else {
                finishChain(parent);
            }
            return;
        }
        if ("dev".equals(c.stage)) {
            if (c.state == TaskState.succeeded && withReview) {
                // 审查段那家在开工时就定下并写进父任务了，这里照它起，不能各自再解析一遍
                String[] rv = reviewerFor(parent.reviewAgent, c.agentId, parent.prompt, parent.budgetZero);
                Task r = startStage(parent, "review", rv[0], reviewBrief(parent.prompt, c), false, parent.model);
                db.appendEvent(parent.id, "chain", devLabel(planKind) + "已完成（" + c.agentId + "），审查段已起：" + r.agentId
                    + "（只读复核，不再改文件；结论会写进本任务结果）",
                    omString(Map.of("reviewer", r.agentId, "fallback", rv[1] == null ? "" : rv[1])));
                if (rv[1] != null) db.appendEvent(parent.id, "chain", "审查段换人说明：" + rv[1], null);
                log.info("[{}] 串联推进 {}→审查段 {}", parent.id, devLabel(planKind), r.agentId);
            } else {
                finishChain(parent);
            }
            return;
        }
        finishChain(parent);
    }

    // ---- 串联的形状与段名（只有这一处口径） ----
    static final String CHAIN = "orchestrator:chain";
    /** 方案 → 实现（不带审查）。 */
    static final String CHAIN_PLAN = "orchestrator:plan";
    /** 方案 → 实现 → 审查。 */
    static final String CHAIN_PLAN_REVIEW = "orchestrator:plan-review";
    static String chainParentId(boolean planFirst, boolean withReview) {
        if (planFirst) return withReview ? CHAIN_PLAN_REVIEW : CHAIN_PLAN;
        return CHAIN;
    }
    static boolean isChainParent(Task t) {
        return t != null && t.agentId != null && (t.agentId.equals(CHAIN)
            || t.agentId.equals(CHAIN_PLAN) || t.agentId.equals(CHAIN_PLAN_REVIEW));
    }
    /** 带方案段的链里做事的那一段叫「实现段」，原来的两段链仍叫「开发段」。 */
    private static String devLabel(boolean planKind) { return planKind ? "实现段" : "开发段"; }
    private static String stageLabel(Task parent, String stage) {
        if ("plan".equals(stage)) return "方案段";
        if ("review".equals(stage)) return "审查段";
        return parent != null && parent.agentId != null && parent.agentId.startsWith("orchestrator:plan") ? "实现段" : "开发段";
    }
    /** 方案段 auto：能力评估里设计分最高、启用着、过得了零预算闸门、又不是实现段那家的；都没有返回 null。 */
    private String autoPlanner(String devAgent, boolean budgetZero) {
        java.util.List<String> cands = new java.util.ArrayList<>();
        for (AgentProfile p : cfg.agents.values()) {
            if (!p.enabled() || p.id().equals(devAgent) || !cfg.agentCaps.has(p.id())) continue;
            if (Router.freeGateBlock(budgetZero, p) != null) continue;
            cands.add(p.id());
        }
        return cfg.agentCaps.bestPlanner(cands);
    }

    private static String chainOpenText(boolean planFirst, boolean withReview, String planner, String dev, String reviewer) {
        if (planFirst) return withReview
            ? "三段串联开工：方案段=" + planner + " → 实现段=" + dev + " → 审查段=" + reviewer
                + "（方案段与审查段固定只读；改文件只在实现段）"
            : "两段串联开工：方案段=" + planner + " → 实现段=" + dev + "（方案段固定只读，只出方案；改文件只在实现段）";
        return "两段串联开工：开发段=" + dev + " → 审查段=" + reviewer + "（审查段固定只读，只出问题清单，不再改文件）";
    }
    /** 开工时记在父任务第一条 chain 事件里的执行者：实现段是在另一个线程里接着起的，只能从留痕里读回来。 */
    private String chainDevAgent(Task parent) {
        for (var e : db.eventsAfter(parent.id, 0, 50)) {
            if (!"chain".equals(e.type()) || e.data() == null) continue;
            try {
                String dev = om.readTree(e.data()).path("dev").asText("");
                if (!dev.isEmpty()) return dev;
            } catch (Exception ignore) { }
        }
        // 留痕读不到（极老的任务）：退回用审查者那家——总得有一家来做
        return parent.reviewAgent == null ? "gateway" : parent.reviewAgent;
    }

    /** 方案段的开场白：只读、只出方案，写给「拿不到思考过程、只拿得到这份文字」的执行者看。 */
    private static final String PLAN_HEAD = """
        【方案段】你这一段只出方案，不改任何文件（工作目录对你只读）。先读懂下面的需求与现有代码，再用中文输出一份可以直接交给执行者落地的实施方案：
        1) 目标与范围：做什么、明确不做什么
        2) 现状：涉及的模块 / 类 / 表 / 接口各是干什么的（能定位就写 文件:行）
        3) 改动清单：逐项写清改哪里、怎么改、是新增 / 修改 / 删除
        4) 实施顺序与前后依赖
        5) 风险与兼容：对现有功能、数据、配置的影响
        6) 需要用户拍板的问题（没有就写「无」）

        执行者拿不到你的思考过程，只拿得到这份文字——写成不看过程也能照着做的样子。
        不要在这一段动手实现，不要输出大段完整代码；把「怎么改」说清楚即可。

        """;

    /** 喂给实现段的简报：原指令 + 方案（按预算截断并写明截了多少）。 */
    private String implementBrief(String prompt, Task plan) {
        return "【实现段】出方案的那一位（" + plan.agentId + "）已经给出了下面的实施方案。你是执行者：按方案落地，不要另起一套方案。\n"
            + "方案里有含糊、与代码现状对不上、或需要用户拍板的地方：在结果里单列「与方案的出入」，说明你实际怎么做的、为什么。\n"
            + "方案段只读没有改文件，改文件从你这一段开始。\n\n"
            + "【原始指令】\n" + prompt + "\n\n"
            + "【实施方案】（出自 " + plan.agentId + "，状态 " + plan.state + "）\n"
            + cap(plan.result, cfg.chainPlanChars, "方案");
    }

    /** 各段并成父任务的最终结果：方案、审查结论都要落在界面上，不是只在日志里。 */
    private void finishChain(Task parent) {
        boolean planKind = parent.agentId.startsWith("orchestrator:plan");
        boolean withReview = !CHAIN_PLAN.equals(parent.agentId);
        Task plan = planKind ? db.getTask(parent.id + "-plan") : null;
        Task dev = db.getTask(parent.id + "-dev");
        Task review = withReview ? db.getTask(parent.id + "-review") : null;
        if (dev == null && plan == null) return;
        boolean cancelledParent = parent.state == TaskState.cancelled;
        boolean anyCancelled = cancelledParent
            || (plan != null && plan.state == TaskState.cancelled)
            || (dev != null && dev.state == TaskState.cancelled)
            || (review != null && review.state == TaskState.cancelled);
        boolean allOk = (plan == null || plan.state == TaskState.succeeded)
            && dev != null && dev.state == TaskState.succeeded
            && (review == null || review.state == TaskState.succeeded);
        TaskState st = anyCancelled ? TaskState.cancelled : allOk ? TaskState.succeeded : TaskState.failed;
        String error = null;
        if (st == TaskState.failed) {
            if (plan != null && plan.state != TaskState.succeeded) {
                error = "方案段没有成功（分类 " + plan.errorKind + "），实现段没有起来。只重跑方案段即可，整条链没报废。";
            } else if (dev == null || dev.state != TaskState.succeeded) {
                error = devLabel(planKind) + "没有成功（分类 " + (dev == null ? "未启动" : dev.errorKind) + "），"
                    + (withReview ? "审查段没有起来。只重跑" + devLabel(planKind) + "即可，整条链没报废。" : "整条链没跑完。只重跑这一段即可。");
            } else {
                error = "审查段没有成功（分类 " + review.errorKind + "）。前面的产出与 patch 都还在——只重跑审查段即可，不必整链重来。";
            }
        } else if (st == TaskState.cancelled) {
            String where = plan != null && plan.state == TaskState.cancelled ? "方案段"
                : dev != null && dev.state == TaskState.cancelled ? devLabel(planKind) : "审查段";
            error = "串联已取消（" + where + "被取消）。已跑完的段与产出都保留。";
        }

        StringBuilder sb = new StringBuilder();
        if (plan != null) {
            sb.append("## 方案段 · ").append(plan.agentId).append("（").append(plan.state).append("）\n\n")
              .append(plan.result == null ? "（无方案）" : plan.result).append("\n\n");
        }
        if (dev != null) {
            sb.append("## ").append(devLabel(planKind)).append(" · ").append(dev.agentId).append("（").append(dev.state).append("）\n\n")
              .append(dev.result == null ? "（无产出）" : dev.result).append("\n\n");
            if (dev.patchFile != null) {
                sb.append("交付物 patch：").append(dev.patchFile)
                  .append("（在这一段的子任务详情页可「一键采纳」落回你的目录）\n\n");
            }
        }
        if (review != null) {
            sb.append("## 审查段 · ").append(review.agentId).append("（").append(review.state).append("）\n\n")
              .append(review.result == null ? "（无结论）" : review.result);
        } else if (withReview && st != TaskState.succeeded) {
            sb.append("## 审查段\n\n（未起来：前面的段没成功就不会进入审查。修好那一段后单独重跑，链会自动接着走审查。）");
        }
        double pc = 0; long pi = 0, po = 0;
        List<Task> stages = db.children(parent.id);
        for (Task s : stages) { pc += s.costUsd; pi += s.tokensIn; po += s.tokensOut; }
        // 走状态出口而不是直接改库：父任务这一轮的答复要由它写回会话（串联合并后的整份结果才是答复）
        setStatus(parent.id, st, sb.toString(), error, pc, pi, po);
        // 重跑成功的一轮不能继续挂着上一轮的「已取消/失败」文案：updateTaskState 里 error 是 COALESCE，
        // 传 null 等于「不动」，所以成功要显式清一次。
        if (st == TaskState.succeeded) db.clearTaskError(parent.id);
        // 结论同时作为一条 result 事件进时间线：界面主区展示的是事件流，只写 result 字段等于把结论藏进库里
        db.appendEvent(parent.id, "result", sb.toString(), omString(Map.of(
            "dev", dev == null ? "not_started" : dev.state.name(),
            "review", review == null ? "not_started" : review.state.name())));
        db.appendEvent(parent.id, "chain", "串联收尾：" + (plan == null ? "" : plan.agentId + " 方案段=" + plan.state + "，")
            + (dev == null ? devLabel(planKind) + "=未启动" : dev.agentId + " " + devLabel(planKind) + "=" + dev.state)
            + (review == null ? "" : "，" + review.agentId + " 审查段=" + review.state) + " → 父任务 " + st,
            omString(Map.of("state", st.name())));
        try {
            Task last = review != null ? review : dev != null ? dev : plan;
            upsertParentMetric(parent, stages, st.name(),
                st == TaskState.failed ? (last == null || last.errorKind == null ? "agent_failed" : last.errorKind)
                    : (st == TaskState.cancelled ? "cancelled" : null),
                System.currentTimeMillis() - parent.createdAt);
        } catch (Exception e) { log.warn("[{}] 串联父任务指标写入失败: {}", parent.id, e.toString()); }
        log.info("[{}] 串联结束 父={} 方案={} {}={} 审查={}", parent.id, st, plan == null ? "-" : plan.state,
            devLabel(planKind), dev == null ? "-" : dev.state, review == null ? "-" : review.state);
    }

    /** 某一段单独重跑：清掉这一段的本轮产出，别的段与整条时间线原样保留。 */
    public Task retryStage(String taskId) {
        Task old = db.getTask(taskId);
        if (old == null || old.stage == null || old.parentId == null) {
            throw new IllegalArgumentException("只有串联（方案→实现 / 开发→审查）的分段任务能单独重跑");
        }
        Task parent = db.getTask(old.parentId);
        if (!isChainParent(parent)) {
            throw new IllegalStateException("这条任务不是串联分段（父任务不是编排任务）");
        }
        if (!old.state.terminal()) throw new IllegalStateException("这一段还在执行中，先取消再重跑");
        boolean planKind = parent.agentId.startsWith("orchestrator:plan");
        String label = stageLabel(parent, old.stage);
        db.appendEvent(old.id, "retry", "这一段单独重跑（段行原地复用：上一轮的事件与运行档案都保留，"
            + "本轮会覆盖这一段的产出/用量计数）",
            omString(Map.of("stage", old.stage, "agentId", old.agentId,
                "skills", parent.skills == null ? List.of() : parent.skills)));
        String sideNote = "plan".equals(old.stage)
            ? "（方案变了，实现段会按新方案重跑一遍；审查段也跟着重评）" : "（另一段的结果不动）";
        db.appendEvent(parent.id, "chain", label + "单独重跑：" + old.agentId + sideNote, null);
        // 整条链此前可能已按「取消/失败」收过口；重跑是用户的明确动作，父任务必须回到执行中，
        // 否则 finishChain 会一直沿用上一轮的终态，把跑成功的那轮也标成旧的取消/失败。
        if (parent.state.terminal()) {
            // 重跑是用户明确动作：先把终态显式打开，再走统一状态出口；
            // 不能由通用 updateTaskState 顺手覆盖终态（那会让取消/失败也被后台线程改回去）。
            db.reopenTask(parent.id);
            setStatus(parent.id, TaskState.running, null, null);
        }
        Task dev = db.getTask(parent.id + "-dev");
        if ("plan".equals(old.stage)) {
            // 重跑方案段：之后实现段会由 maybeContinueChain 自动重起（startStage 对已有的段行走 resetStageRun）
            return startStage(parent, "plan", old.agentId,
                pinnedBlockFor(parent) + PLAN_HEAD + briefForRerun(parent, parent.prompt), false, old.model);
        }
        if (old.stage.equals("dev")) {
            // 做事的那一段重跑必须把项目说明再算一遍：首轮带了、重跑不带，等于同一条指令两次喂给模型的东西不一样
            Task plan = planKind ? db.getTask(parent.id + "-plan") : null;
            return startStage(parent, "dev", old.agentId,
                pinnedBlockFor(parent) + (plan == null ? briefForRerun(parent, parent.prompt) : implementBrief(parent.prompt, plan)),
                old.allowWrite, old.model);
        }
        // 重跑审查段：用当前实现/开发段的结果重新组简报，评的是最新那份产出而不是历史快照
        return startStage(parent, "review", old.agentId,
            pinnedBlockFor(parent) + reviewBrief(parent.prompt, dev), false, old.model);
    }

    /**
     * 分段重跑时要补回的点名技能全文（第六十三批）：首轮的 effective 里带了，分段重跑走的是
     * 另一条组上下文的捷径（briefForRerun / reviewBrief），不补这一步「重跑同一段」就悄悄少了一条硬要求。
     * 没点名就回空串，与改造前一个字节都不差。
     */
    private String pinnedBlockFor(Task parent) {
        List<String> skills = parent.skills == null ? List.of() : parent.skills;
        if (skills.isEmpty()) return "";
        return com.agenthub.cfg.SkillManager
            .pinnedForTask(cfg, skills, cfg.skillsPinnedMaxChars).block();
    }

    /** 重试：同指令、同 Agent、同目录、同权限档、同模型，另起一个新任务（旧任务与其档案保持原样）。 */
    public Task retry(String taskId) { return retry(taskId, null, null); }

    /**
     * 重试，并允许换一家／换一个模型再跑。
     *
     * <p>为什么要能换：失败常常是那一家那一刻的事（网关抽中被拒、CLI 登录态过期、模型额度用完），
     * 原样重发只会再失败一次，用户只能回首页重新一项项填。指令、目录、权限档、会话归属仍跟着原任务走，
     * 变的只有这两项，且新任务的时间线里会留一条"是按哪条任务重发的、换了什么"。
     *
     * @param pickAgent  null＝沿用原任务那家；空串＝改成由平台路由；其余＝换成这一家（必须是注册表里启用着的）
     * @param pickModel  null＝沿用原任务点名的模型；空串＝不点名，用新通道自己的默认
     */
    public Task retry(String taskId, String pickAgent, String pickModel) {
        Task old = db.getTask(taskId);
        if (old == null) throw new IllegalArgumentException("任务不存在: " + taskId);
        String agent = pickAgent == null ? old.agentId : blankToNull(pickAgent);
        String model = pickModel == null ? old.model : blankToNull(pickModel);
        boolean modelChanged = pickModel != null && !Objects.equals(old.model, model);
        if (agent != null && !cfg.agents.containsKey(agent)) {
            throw new IllegalArgumentException("要换成的通道不在注册表里：" + agent + "（先在集成中心接入，或改回原通道）");
        }
        // 串联的分段：在原段行上重跑，不另起任务——否则时间线就断了（详见 retryStage）
        if (old.stage != null && old.parentId != null) {
            if (pickAgent != null && !Objects.equals(agent, old.agentId)) {
                throw new IllegalArgumentException("串联的分段只在这条时间线上原地重跑，换通道请用整条链的重试（开发段那家会换成你选的）："
                    + old.stage + " 段原本是 " + old.agentId);
            }
            return retryStage(old.id);
        }
        if (old.parentId != null) throw new IllegalStateException("子任务不能单独重试，请重试赛马父任务");
        if (isChainParent(old)) {
            // 整条链重发：各段各自按上一轮实际用到的那家，才算"同指令同 Agent 再跑一遍"
            Task prevPlan = old.agentId.startsWith("orchestrator:plan") ? db.getTask(old.id + "-plan") : null;
            Task prevDev = db.getTask(old.id + "-dev");
            Task prevReview = CHAIN_PLAN.equals(old.agentId) ? null : db.getTask(old.id + "-review");
            // 没点名换通道＝沿用上一轮实现/开发段那家；点了"由平台路由"（空串）＝让 createAndStart 现场选一家
            String dev = pickAgent == null ? (prevDev == null ? null : prevDev.agentId) : agent;
            // 上一轮的图带回来：各段各自都靠父档案那一份（startStage 里回读），重发同样要每段都有图。
            AttachRead chainCarry = attachmentsForRetry(old);
            Task chain = createAndStart(new NewTask(old.prompt, dev, old.workdir, old.budgetZero,
                false, null, old.allowWrite, model, null, null, prevReview != null || CHAIN.equals(old.agentId),
                prevReview == null ? (CHAIN.equals(old.agentId) ? old.reviewAgent : null) : prevReview.agentId,
                old.injectBrief, chainCarry.images(), old.skills, old.mode,
                prevPlan == null ? null : prevPlan.agentId, prevPlan == null ? null : prevPlan.model));
            if (chainCarry.shortfall() != null) {
                db.appendEvent(chain.id, "attachments", "图没能全带过来：" + chainCarry.shortfall()
                    + "。这一轮实发 " + chainCarry.images().size() + " 张，跟上一轮不是同一道题了——"
                    + "要让模型看全，请回首页把图重新贴一次再发（串联是两段共用这一份，少一张两段都少）",
                    omString(Map.of("declared", chainCarry.declared(), "sent", chainCarry.images().size(),
                        "from", old.id)));
            }
            if (pickAgent != null || modelChanged) {
                String what = switchText(prevDev == null ? old.agentId : prevDev.agentId, dev, old.model, model);
                if (!what.isEmpty()) {
                    db.appendEvent(chain.id, "chain", "这条链是按 " + old.id + " 重发的，开发段换了：" + what
                        + "（审查段仍是上一轮那家 " + (prevReview == null ? "配置里指定的" : prevReview.agentId)
                        + "；指令、目录、权限档跟着原任务）", null);
                }
            }
            return chain;
        }
        if (old.agentId.startsWith("orchestrator:")) {
            if (pickAgent != null && agent != null) {
                throw new IllegalArgumentException("赛马父任务重发＝按上一轮那几家并跑；只想换一家就别赛马，"
                    + "从首页用那一家单独下发一次（父任务原本是 " + old.agentId + "）");
            }
            // 上一轮的图跟着重发一起带回（第四十四批改的）：第三十五批在这里写死 List.of()，理由是
            // 「带图的赛马/串联根本进不来，不可能有图可回读」——那句话当时是真话，现在不是了：
            // 赛马与串联都要求各家吃过图，落库时也真的往父档案与每个子档案各存了一份。
            // 写死空表的后果是「重发＝一道悄悄少了图的题」，而且只在上一轮成功过的情形下才看得见。
            // （orchestrator:chain 走上面那条分支，到这儿只剩赛马父任务；链上各段的重发在 retryStage。）
            AttachRead carry = attachmentsForRetry(old);
            Task t = createAndStart(new NewTask(old.prompt, null, old.workdir, old.budgetZero,
                true, null, old.allowWrite, model, null, null,
                false, null, old.injectBrief, carry.images(), old.skills, old.mode));
            if (carry.shortfall() != null) {
                db.appendEvent(t.id, "attachments", "图没能全带过来：" + carry.shortfall()
                    + "。这一轮实发 " + carry.images().size() + " 张，跟上一轮不是同一道题了——"
                    + "要让模型看全，请回首页把图重新贴一次再发（赛马是每家一份档案，少一张就是家家都少）",
                    omString(Map.of("declared", carry.declared(), "sent", carry.images().size(),
                        "from", old.id)));
            }
            return t;
        }
        // 会话里的任务：重新按当前会话记忆组上下文，等于"带着最新记忆再问一遍"
        String context = null;
        if (old.sessionId != null && sessionService != null) context = sessionService.contextFor(old.sessionId, old.prompt);
        // 上一轮那批图从它的运行档案里读回来再发一次：重发＝同一条指令再来一遍，悄悄少了图等于换了道题。
        AttachRead carry = attachmentsForRetry(old);
        Task t = createAndStart(new NewTask(old.prompt, agent, old.workdir, old.budgetZero,
            false, null, old.allowWrite, model, old.sessionId, context, false, null, old.injectBrief, carry.images(), old.skills, old.mode));
        if (carry.shortfall() != null) {
            db.appendEvent(t.id, "attachments", "图没能全带过来：" + carry.shortfall()
                + "。这一轮实发 " + carry.images().size() + " 张，跟上一轮不是同一道题了——"
                + "要让模型看全，请回首页把图重新贴一次再发",
                omString(Map.of("declared", carry.declared(), "sent", carry.images().size(),
                    "from", old.id)));
        }
        if (pickAgent != null || modelChanged) {
            String what = switchText(old.agentId, agent, old.model, model);
            if (!what.isEmpty()) {
                db.appendEvent(t.id, "retry", "这条是按 " + old.id + " 重发的，下发时改过：" + what
                    + "（指令、目录 " + old.workdir + "、权限档「" + (old.allowWrite ? "允许改文件" : "只读")
                    + "」都跟着原任务）",
                    omString(Map.of("from", old.id, "agent", String.valueOf(agent), "model", String.valueOf(model))));
            }
        }
        return t;
    }

    /** 换了什么，写成一句中文（两边都写"原本是→换成"，没变的那项就不提）。 */
    private static String switchText(String oldAgent, String newAgent, String oldModel, String newModel) {
        List<String> parts = new ArrayList<>();
        if (!Objects.equals(oldAgent, newAgent)) {
            parts.add("通道 " + (oldAgent == null ? "（平台路由）" : oldAgent) + " → "
                + (newAgent == null ? "（平台路由）" : newAgent));
        }
        if (!Objects.equals(oldModel, newModel)) {
            parts.add("模型 " + (oldModel == null ? "（通道默认）" : oldModel) + " → "
                + (newModel == null ? "（通道默认）" : newModel));
        }
        return String.join("；", parts);
    }

    /**
     * 抢到并发槽之后要不要放弃执行（docs/10 §6.2-B1）。抽出来只为了能直测：
     * 「取消」和「起进程」之间隔着等槽那几秒，检查与行动没有原子性，就得在行动前再确认一次。
     * 两条任一成立就不许往下走——库内已是终态（排队时被取消），或本轮的取消标志已经立起来。
     * {@code dbState} 为 null 是「库里查不到这条」，不当终态：那种情况由后面的落库自己报错，
     * 不能在这里悄悄替用户判一条「其实没被取消」的任务已取消。
     */
    static boolean skipAfterSlot(boolean cancelledFlag, TaskState dbState) {
        return cancelledFlag || (dbState != null && dbState.terminal());
    }

    /** 带图的原始字节落在运行档案的这个子目录里（重试与"这一条到底发了什么图"都从这儿回查）。 */
    static final String ATTACH_DIR = Models.ATTACH_DIR;

    /** 见 {@link Models#VISION_MIME_EXT}：存盘、回读、按路径发给 CLI 三处共用这一张表。 */
    static final Map<String, String> VISION_MIME_EXT = Models.VISION_MIME_EXT;

    /**
     * 带图下发的闸门。返回 null＝放行，否则是一句给用户看的话。
     * <p><b>没带图就一律放行，这是这条闸门的第一条判据</b>：它判的是「这次带的图能不能发出去」，
     * 图都没带就没什么可判。第三十五批漏了这一条，把「路由到子进程通道」本身当成了错，
     * 于是 2026-10-25 14:53 起 <b>纯文字提问凡落到 CLI/ACP 那几家就当场被拒</b>，报错还写着
     * 「这次带的图发不出去」——日志里那两条 <code>带图=0张</code> 紧跟这条报错就是证据
     * （s-9853e3cb 连着五问全废）。界面永远看不出这一条：它长得像"带图功能的正常拦截"。
     * <p><b>判「这家吃不吃图」读的是注册表里逐家量出来的 {@code imageInput} 声明，不是按 kind 猜</b>
     * （第四十四批）。第三十五批那句「CLI/ACP 各有各的协议，这一批没做」当时是真话，但写成代码
     * 就成了一个永久的错误前提：实测 qodercli 自带 {@code --attachment}、codex 自带 {@code -i}、
     * claude 认 {@code --input-format stream-json}、三家 ACP 在 initialize 里自报
     * {@code promptCapabilities.image=true}，全被一刀切误拒。现在没声明＝没验过，照样拒，
     * 但报错念的是「这一家还没实测过传图」，不再念「子进程通道不可能吃图」。
     * <p>四条判据一律「宁可当场拒，也不替你猜」：
     * ① 通道：{@code imageInput} 声明了传输路才放行（gateway / argv-file / stdin-json / acp-block）。
     * ② 张数：取「这一家的 {@code imageMax}」与「全局 {@code vision.max-images}」里更小的那个；
     *    超了当场拒，绝不静默只发前几张——用户看到的是一道少了半道题的题。
     * ③ 模型：图<b>最终落在网关点名的那台模型</b>上时才要点名（判据是 {@code imageLandsOnGatewayModel()}，
     *    第四十四批⑩：不再看传输路叫什么）；名字要命中 {@code vision.model-hints}。不点名就把模型
     *    交给网关组名，落到哪一家不可知——平台绝不替你"换一个也许能看图的"，那是静默改用户的选择。
     *    {@code argv-file}/{@code stdin-json}/{@code acp-block} 且上游是那家 CLI 自己的模型的，不吃这条：
     *    模型是它内部的事，它自报的 {@code --attachment} 就是它自己的传图口。
     * ④ 形态：张数、单张字节、MIME 在 {@link #attachmentProblem} 那一处判，与通道无关。
     * <p>静态＋把 {@link Config} 当参数收进来是为了让纯函数门禁调得动它：建一个真的 TaskService
     * 会连带跑启动清扫（{@code db.sweepOrphans}），拿它测一条判据等于去动用户的任务表。
     */
    static String imageGate(Config cfg, String agentId, String model, List<AgentAdapter.Image> imgs) {
        if (imgs == null || imgs.isEmpty()) return null;
        AgentProfile p = cfg.agents.get(agentId);
        if (p == null) return "通道 " + agentId + " 不在注册表里，带图下发没法判它吃不吃图";
        String mode = p.imageMode();
        if (mode == null) {
            return "通道 " + agentId + "（" + p.name() + "）还没实测过传图，带图发不出去。"
                + "换成吃得下图的那家，或把图里的内容写成文字"
                + "（确实是它支持的能力，在 config/agents.yaml 给它补 imageInput 后重启：可选 "
                + String.join(" / ", AgentProfile.IMAGE_MODES) + "）";
        }
        int cap = p.imageMax() > 0 ? Math.min(p.imageMax(), cfg.visionMaxImages) : cfg.visionMaxImages;
        if (imgs.size() > cap) {
            return agentId + " 一次最多吃 " + cap + " 张图（这一家 imageMax=" + p.imageMax()
                + "，全局 vision.max-images=" + cfg.visionMaxImages + "，取更小的那个），这次带了 "
                + imgs.size() + " 张——多出来的不会被悄悄丢掉，整条不发";
        }
        if (!p.imageLandsOnGatewayModel()) return null;
        boolean viaCli = !mode.equals("gateway");
        if (model == null || model.isBlank()) {
            return "带图必须点名一个视觉模型（不点名就交给网关组名 " + cfg.gatewayModel
                + "，这一发落到哪一家不可知，平台不替你猜）。模型下拉里挑一个名字带 "
                + String.join("/", cfg.visionModelHints) + " 的"
                + (viaCli ? "；这一家（" + mode + "）虽然按命令行收图，但图绕一圈最后还是 8317 那台模型在读" : "");
        }
        // composite 模型 id（第七十一批）带 @平台后缀，视觉特征词判的是模型名本身——先剥再判
        if (cfg.visionNameMatched(Models.bareModelName(model))) return null;
        return "模型 " + model + " 的名字里没有视觉特征词（" + String.join("/", cfg.visionModelHints)
            + "），平台不保证它吃得下图。换一个视觉模型点名（改 config 的 vision.model-hints 可以加特征词）"
            + (viaCli ? "——" + agentId + " 的图按「" + mode + "」递进去，但真正读图的是网关那台被点名的模型："
                + "2026-10-28 实测过它把图换成一句「不支持图像输入」的占位文字发出去，答复看着成功、其实没看图" : "");
    }

    /**
     * 图的形态校验（不需要知道通道，所以赛马/串联那两条分支在落库之前也能先判一遍）。
     * 返回 null＝这一批图本身没问题。字节数按 base64 反推，不信前端自己报的 size。
     */
    private String attachmentProblem(List<AgentAdapter.Image> imgs) {
        if (imgs == null || imgs.isEmpty()) return null;
        if (imgs.size() > cfg.visionMaxImages) {
            return "一条指令最多带 " + cfg.visionMaxImages + " 张图，这次带了 " + imgs.size()
                + " 张（改 config 的 vision.max-images 可以放宽）";
        }
        long maxBytes = cfg.visionMaxImageKb * 1024L;
        for (int i = 0; i < imgs.size(); i++) {
            AgentAdapter.Image im = imgs.get(i);
            String tag = "第 " + (i + 1) + " 张";
            if (im == null || im.dataUrl() == null || im.dataUrl().isBlank()) return tag + "是空的";
            if (!im.dataUrl().startsWith("data:")) return tag + "不是 data URL（平台只收前端读出来的 data:image/...;base64,...）";
            if (!VISION_MIME_EXT.containsKey(im.mime())) {
                return tag + "的类型是 " + (im.mime().isEmpty() ? "(读不出来)" : im.mime())
                    + "，只收 " + String.join("/", VISION_MIME_EXT.keySet());
            }
            int b = im.bytes();
            if (b <= 0) return tag + "的 base64 解不出字节数";
            if (b > maxBytes) {
                return tag + "有 " + (b / 1024) + "KB，超过单张 " + cfg.visionMaxImageKb
                    + "KB 的上限（先裁一下或降低截图分辨率；改 config 的 vision.max-image-kb 可以放宽）";
            }
        }
        return null;
    }

    /** data URL 里那段 base64 解成真字节；解不动回 null（调用方按「这张图坏了」处理，不硬发）。 */
    static byte[] decodeDataUrl(String dataUrl) {
        int comma = dataUrl == null ? -1 : dataUrl.indexOf(',');
        if (comma < 0) return null;
        try {
            return java.util.Base64.getDecoder().decode(dataUrl.substring(comma + 1).replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 把这次带的图原样存进这条任务的运行档案（attachments/1.png…），并在时间线上留一条事件。
     * 为什么要落盘：界面上「这一轮发了什么图」得能看到真东西，光记一个文件名等于没记；
     * 重试也要靠它把同一批图再发一次（不然第二次跑就悄悄少了图）。
     * 存不下（磁盘/权限）不拦这次下发——图已经在请求体里了，但必须把「没存成」写在时间线上。
     */
    private void noteAttachments(String taskId, List<AgentAdapter.Image> imgs) {
        if (imgs == null || imgs.isEmpty()) return;
        List<Map<String, Object>> rows = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < imgs.size(); i++) {
            AgentAdapter.Image im = imgs.get(i);
            String ext = VISION_MIME_EXT.getOrDefault(im.mime(), "bin");
            byte[] raw = decodeDataUrl(im.dataUrl());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", im.name() == null || im.name().isBlank() ? "图" + (i + 1) : im.name());
            row.put("mime", im.mime());
            row.put("bytes", raw == null ? 0 : raw.length);
            row.put("file", ATTACH_DIR + "/" + (i + 1) + "." + ext);
            row.put("saved", false);
            if (raw != null) {
                try {
                    java.nio.file.Path dir = cfg.taskArchive(taskId).resolve(ATTACH_DIR);
                    Files.createDirectories(dir);
                    Files.write(dir.resolve((i + 1) + "." + ext), raw);
                    row.put("saved", true);
                    total += raw.length;
                } catch (java.io.IOException e) {
                    row.put("note", "存进档案失败：" + e.getMessage());
                    log.warn("[{}] 带图存档失败 第{}张: {}", taskId, i + 1, e.toString());
                }
            } else {
                row.put("note", "base64 解不动，这张没发出去");
            }
            rows.add(row);
        }
        db.appendEvent(taskId, "attachments",
            "本次带图 " + imgs.size() + " 张（共 " + (total / 1024) + "KB）：原样存在运行档案的 "
                + ATTACH_DIR + "/ 里，只随这一条指令发一次，不进后续历史",
            omString(Map.of("count", imgs.size(), "images", rows)));
    }

    /**
     * 重试时把上一轮那批图从它的运行档案里读回来（第三十五批）。
     * 这里只负责「能找到几张算几张」，判「该有几张」交给 {@link #attachmentsForRetry}——
     * 空表既可能是「上一轮压根没带图」也可能是「带了但档案没了」，这两种在下游必须分开。
     */
    private List<AgentAdapter.Image> loadAttachments(String taskId) {
        List<AgentAdapter.Image> out = new ArrayList<>();
        java.nio.file.Path dir = cfg.taskArchive(taskId).resolve(ATTACH_DIR);
        if (!Files.isDirectory(dir)) return out;
        try (var s = Files.list(dir)) {
            List<java.nio.file.Path> files = s.filter(Files::isRegularFile).sorted().toList();
            for (java.nio.file.Path f : files) {
                String n = f.getFileName().toString();
                int dot = n.lastIndexOf('.');
                String ext = dot < 0 ? "" : n.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                String mime = VISION_MIME_EXT.entrySet().stream()
                    .filter(e -> e.getValue().equals(ext)).map(Map.Entry::getKey).findFirst().orElse(null);
                if (mime == null) continue;
                byte[] raw = Files.readAllBytes(f);
                out.add(new AgentAdapter.Image(n, "data:" + mime + ";base64,"
                    + java.util.Base64.getEncoder().encodeToString(raw)));
            }
        } catch (java.io.IOException e) {
            log.warn("[{}] 回读带图失败: {}", taskId, e.toString());
        }
        return out;
    }

    /**
     * 重试带回的图，连同「上一轮报过几张」的对照。
     * declared 与 images 的数量差就是丢图量——这两个值必须一起在类型里带着走：
     * 只返回一个列表，下游会把「找回 0 张」当成「上一轮没带图」，于是重试悄悄变成了一道少了图的题。
     * shortfall 为 null＝没丢（包括两轮都没图）；不为 null 时是一句能直接进时间线的话。
     */
    private record AttachRead(List<AgentAdapter.Image> images, int declared, String shortfall) {}

    /**
     * 上一轮到底带过几张，问它自己的时间线：{@link #noteAttachments} 落库时就写了一条 attachments 事件，
     * 里面带 count。事件是任务开头几条之一，所以从头取 500 条一定扫得到（详情页同一口径）。
     * 事件正文坏了就按「没报数」判，不影响已经找回来的那几张。
     */
    private AttachRead attachmentsForRetry(Task old) {
        List<AgentAdapter.Image> imgs = loadAttachments(old.id);
        int declared = 0;
        for (AgentEvent e : db.eventsAfter(old.id, 0, 500)) {
            if (!"attachments".equals(e.type())) continue;
            try {
                JsonNode n = om.readTree(e.data() == null ? "{}" : e.data());
                declared = Math.max(declared, n.path("count").asInt(0));
            } catch (Exception ignore) {
                // 事件正文解不动：宁可少判一次丢图，也不因为一条历史记录把重试整条卡死
            }
        }
        if (declared <= imgs.size()) return new AttachRead(imgs, declared, null);
        boolean dirGone = !Files.isDirectory(cfg.taskArchive(old.id).resolve(ATTACH_DIR));
        return new AttachRead(imgs, declared, "上一轮带过 " + declared + " 张，运行档案里只剩 "
            + imgs.size() + " 张" + (dirGone ? "（attachments/ 目录已经不在了，多半被清理过）"
                : "（能认出的文件少了对不上数，存的时候可能就有张没落盘）"));
    }

    /**
     * 工作线程里真正跑一个任务的地方（submit 排进池子后由它执行），顺序是固定的：
     * 登记 sink 与运行档案 → 复查终态 → 抢并发槽 → 再复查一次取消（{@link #skipAfterSlot}）
     * → 置 queued/running → （可选）开独立工作树 →
     * 适配器收流 → 采交付物 → 落终态 → 还工作树与槽。改动这段时别调换顺序：
     * 档案必须在抢槽之前就登记好，排队期间被取消的任务才不会留下一个没有档案的任务；
     * 终态、槽位和档案三者也互相指着对方的前置状态。
     * budgetZero / allowWrite / isolate / model 都是「这一条任务的写法」，一路透传给通道与工作树，
     * 不是全局开关——同一次会话里两条任务可以完全不同。
     * images＝这一条指令带的图（第三十五批）：由 createAndStart 过完闸门那一次透传进来，
     * 上下文里不拼（图不是文字），但会随这条任务落进运行档案。所以赛马的每家、串联的每一段、
     * 以及重试都各有自己的取图路子：父任务下发前把同一批图也存进子/段档案（{@link #noteAttachments}），
     * 串联的两段则从父档案回读（{@link #startStage} → {@link #loadAttachments}）；只有会话续轮不带——
     * 那一问是新问题，把上一问的图重发一遍是白烧 token。
     * queueWaitMs（等槽）与 runMs（真跑）分开记：用户问「怎么这么久」时得能答出卡在哪一段。
     */
    private void runTask(String taskId, String agentId, String prompt, String workdir,
                         boolean budgetZero, boolean allowWrite, String model, boolean isolate,
                         List<AgentAdapter.Image> images) {
        long submitAt = System.currentTimeMillis();
        Sink sink = new Sink(taskId);
        liveSinks.put(taskId, sink);
        TaskArchive ar = new TaskArchive(cfg.taskArchive(taskId), cfg.verbose);
        archives.put(taskId, ar);
        Task t = db.getTask(taskId);
        AgentProfile p = cfg.agents.get(agentId);
        long queueWaitMs = 0, runMs = 0;
        String errorKind = null;
        String runDir = workdir;
        com.agenthub.artifact.Worktrees.Iso iso = null;
        try {
            // 排队中被取消的任务已经被置成终态；这里必须先看一眼再抢槽，
            // 否则「取消」只是改了改界面状态，进程照样起来、工作树照样开、文件照样写。
            Task already = db.getTask(taskId);
            if (already != null && already.state.terminal()) {
                log.info("[{}] 已是终态 {}（多半是排队时被取消），本次不执行", taskId, already.state);
                return;
            }
            slots.acquire();
            queueWaitMs = System.currentTimeMillis() - submitAt;
            long queueInMs = System.currentTimeMillis();
            try {
                // 抢到槽之后还要再看一眼（docs/10 §6.2-B1）：上面那次复查发生在抢槽之前，而等槽这几秒
                // 正是漏的那一截——用户在这期间点的取消写进库里是终态，紧接着的两行 setStatus 又把它盖回
                // queued/running，于是「已取消」的任务照样起进程、照样开工作树、照样写文件、照样烧额度，
                // 界面上的状态还从「已取消」翻回「执行中」。检查与行动之间没有原子性，就得在行动前再确认一次。
                Task late = db.getTask(taskId);
                if (skipAfterSlot(sink.cancelled.get(), late == null ? null : late.state)) {
                    log.info("[{}] 排队期间被取消（库内状态 {}），抢到槽也不执行", taskId,
                        late == null ? "未知" : late.state);
                    if (late == null || !late.state.terminal()) {
                        setStatus(taskId, TaskState.cancelled,
                            salvagePartial(sink, Errors.classify("用户取消")), "用户取消");
                    }
                    db.appendEvent(taskId, "status",
                        "抢到并发槽时这条已经是取消态：没有起进程、没有开工作树、没有改任何文件", null);
                    errorKind = "cancelled";
                    return;
                }
                setStatus(taskId, TaskState.queued, null, null);
                setStatus(taskId, TaskState.running, null, null);
                // 平台拆解只给「用户直接问的那一轮」（没有父任务）：赛马/串联的分段由父行按真实分段报状态，
                // 再拆一遍就成了两层计划对不上。拆的是用户原话（t.prompt），不是注入了全局规范/技能目录的
                // context——那份 context 会把「记忆里的规矩」拆成步骤，实测跑出来八步全是记忆条目，跟这一问无关。
                if (t != null && t.parentId == null) startStepsPlanner(taskId, t.prompt, sink);
                if (isolate) {
                    iso = worktrees.create(taskId, workdir);
                    runDir = iso.runDir();
                    db.setTaskRunDir(taskId, runDir);
                    db.appendEvent(taskId, "worktree", "已开独立工作树 " + runDir
                        + "（基线 " + iso.baseline() + "；你工作区里的未提交改动不在里面）",
                        omString(Map.of("repo", workdir, "path", runDir, "baseline", iso.baseline())));
                }
                sink.runStartMs = System.currentTimeMillis();
                AgentAdapter adapter = p.agentLoop() ? agentAdapter
                    : p.writer() ? writerAdapter : adapters.get(p.kind());
                // composite 模型 id（第七十一批，model@平台）只有 OPENAI_COMPAT 通道认——@后缀是平台层的表达法；
                // 赛马把同一个名字发给所有参赛席，CLI/ACP 的模型是它自己生态的名字，@后缀混进 CLI 参数就是一场必炸的点名
                String useModel = p.kind() == Kind.OPENAI_COMPAT ? model : Models.bareModelName(model);
                List<String> extraDirs = extraDirsForTask(taskId, p, sink);
                adapter.execute(new AgentAdapter.RunContext(
                    taskId, p, prompt, runDir, budgetZero, allowWrite, sink, approvals, ar, cfg.root, useModel,
                    t == null ? null : t.mode,
                    t == null ? null : t.sessionId,
                    images == null ? List.of() : images,
                    extraDirs));
                collectArtifact(taskId, runDir, sink);
                // 点「取消」的那一轮同样要保住已流出来的正文：用户说的「断开后从断点继续」，
                // 最常见的断开就是他自己按了停止。以前这里一律落 null，于是下一轮看不到任何断点，只能从头重做。
                if (sink.cancelled.get()) {
                    setStatus(taskId, TaskState.cancelled,
                        salvagePartial(sink, Errors.classify("用户取消")), "用户取消");
                } else if (sink.aborted()) {
                    // 适配器正常返回也可能是平台按规则中止（审批超时 / Agent 自报取消）：
                    // 这时绝不能落 succeeded，否则界面会显示「成功」，而实际那一步没人处置。
                    errorKind = finishAborted(taskId, sink, null);
                } else setStatus(taskId, TaskState.succeeded, sink.resultText, null);
            } finally {
                if (iso != null) {
                    String note = worktrees.release(iso);
                    db.appendEvent(taskId, "worktree_released", note,
                        omString(Map.of("path", iso.runDir(), "kept", cfg.worktreeKeep)));
                }
                slots.release();
                runMs = System.currentTimeMillis() - queueInMs;
            }
        } catch (InterruptedException e) {
            errorKind = finishAborted(taskId, sink, e);
        } catch (Exception e) {
            // 取消是把子进程杀掉的，适配器必然报「进程异常退出」；那时任务是「用户取消」而不是失败，
            // 否则界面上会出现「我点了取消，它记成 agent_failed」这种说不清的状态。
            if (sink.abortReason != null) {
                errorKind = finishAborted(taskId, sink, e);
            } else if (sink.cancelled.get()) {
                errorKind = "cancelled";
                log.info("[{}] 任务在取消中结束（取消把子进程杀了，原始报错留在档案里）：{}", taskId, rootMsg(e));
                setStatus(taskId, TaskState.cancelled, salvagePartial(sink, Errors.classify("用户取消")), "用户取消");
                db.appendEvent(taskId, "status", "cancelled（取消过程中进程退出：" + rootMsg(e) + "）", null);
            } else {
                String raw = rootMsg(e);
                Errors.Classified c = Errors.classify(raw);
                errorKind = c.kind();
                log.error("[{}] 任务失败 kind={} : {}", taskId, c.kind(), raw, e);
                setStatus(taskId, TaskState.failed, salvagePartial(sink, c), raw);
                db.setTaskErrorKind(taskId, c.kind());
                db.appendEvent(taskId, "error", raw, omString(Map.of(
                    "kind", c.kind(), "title", c.title(), "advice", c.advice())));
            }
        } finally {
            // 终态已落库：先把平台拆解的最后一份步态写进去（档案还开着，SSE 也还能把它送到界面），
            // 再收 sink 与档案——否则「任务已结束」和「步骤还停在第二步行进中」会同时挂在界面上。
            StepsPlanner planner = planners.remove(taskId);
            if (planner != null) planner.finishNow();
            liveSinks.remove(taskId);
            archives.remove(taskId);
            writeMetrics(taskId, p, sink, queueWaitMs, runMs, errorKind, ar);
            ar.meta(metaOf(taskId, sink, queueWaitMs, runMs, errorKind, allowWrite));
            ar.close();
            maybeAggregateParent(taskId);
            maybeContinueChain(taskId);
        }
    }

    /**
     * 这一轮真正要带上的附加可读目录（第四十五批）。
     * 三条判断只在这一处做完，界面上的芯片与真正发出去的命令不会各说一套：
     * ① 登记过、目录还在 → 带上；
     * ② 登记过、目录已经没了或变成了文件 → 不带，并在时间线上点名是哪一条
     *    （否则模型只会回一句「读不到」，用户还得自己猜是路径变了还是权限问题）；
     * ③ 这家通道没配 extraDirArgs（ACP / 纯网关 / 平台自研 Agent）→ 不假装带上，同样在时间线上说明，
     *    并给出能用的替代（换 CLI 通道，或把文件放进工作区）。
     * 一条都没登记就完全静默：大多数任务属于这一档，不该凭空多一行噪声。
     */
    private List<String> extraDirsForTask(String taskId, AgentProfile p, Sink sink) {
        var rows = db.listReadDirs();
        List<String> live = new ArrayList<>(), gone = new ArrayList<>();
        for (var r : rows) {
            java.nio.file.Path path = null;
            try { path = java.nio.file.Path.of(r.path()); } catch (Exception ignore) { }
            if (path != null && java.nio.file.Files.isDirectory(path)) live.add(path.toString());
            else gone.add(r.path());
        }
        // 技能库根目录（第六十二批）并入同一条链路：目录层注入的 SKILL.md 路径都在这里，
        // CLI 通道靠 --add-dir 带上、ACP 通道由文件桥放行（AcpAdapter.extraReadDirs 也并了同一处）。
        // 有启用中的技能才带：全停用就不占 --add-dir 参数、不发通知。
        String skRoot = com.agenthub.cfg.SkillManager.readRootForAgent(cfg);
        if (skRoot != null) live.add(skRoot);
        if (!gone.isEmpty()) {
            String note = "这些附加可读目录已经不存在或是文件，本轮不带：" + String.join("；", gone)
                + "。要去掉这几条登记，在界面「附加可读目录」那一排点 ×（登记还在，换路径请先删再加）。";
            log.warn("[{}] {}", taskId, note);
            sink.emit("status", note, null);
        }
        if (live.isEmpty()) return List.of();
        if (p.kind() == com.agenthub.core.Models.Kind.ACP) {
            // ACP 的文件桥在平台手里（fs/read_text_file 由平台代读），登记目录在读取侧放行，
            // 不需要 CLI 那种 --add-dir 参数——这句必须说成「已生效」，否则用户会把能读的当成读不了。
            String note = "附加可读目录 " + live.size() + " 个已生效：" + String.join("；", live)
                + "。这家通道读工作区外文件由平台文件桥代读，读取时按登记放行；写文件仍只在任务工作区内。";
            log.info("[{}] {}", taskId, note);
            sink.emit("status", note, null);
            return List.of();
        }
        if (p.agentLoop()) {
            // 平台自研 Agent（第六十三批）：读工具由平台代办，extraDirs 直接进 RunContext，
            // list_dir/read_file/grep/glob/find_definition 会先在工作区找、再到这些目录找；
            // 写文件/命令仍然只在任务工作区内。这里必须说「已生效」，否则用户会以为只能把文件搬进工作区。
            String note = "附加可读目录 " + live.size() + " 个已生效：" + String.join("；", live)
                + "。平台自研 Agent 的读工具会先在工作区找、再到这些目录里找（越界路径与 .git 仍拒绝）；"
                + "写文件与跑命令仍只在任务工作区内。";
            log.info("[{}] {}", taskId, note);
            sink.emit("status", note, null);
            return live;
        }
        if (!p.takesExtraDirs()) {
            String note = "这一家通道（" + p.name() + "）没有把工作区外目录并进来的办法：本轮没有带上已登记的 "
                + live.size() + " 个附加可读目录（" + String.join("；", live) + "）。"
                + "要读这些目录里的文件，请改用 qoder-cli / claude-code / codex 这类 CLI 通道，"
                + "或把文件复制进当前工作区。";
            log.info("[{}] {}", taskId, note);
            sink.emit("status", note, null);
            return List.of();
        }
        // 带了哪几个也写进时间线：登记完最想知道的就是「这一问到底带没带上」，
        // 只落日志的话，界面上仍旧只能靠猜。
        String note = "附加可读目录 " + live.size() + " 个已带上：" + String.join("；", live)
            + "。只放宽读，写文件仍只在任务工作区内。";
        log.info("[{}] {}", taskId, note);
        sink.emit("status", note, null);
        return live;
    }

    /** 「这条结果没跑完」的标记，写在结果列第一行；界面、会话气泡和赛马汇总都按这一行识别。 */
    static final String PARTIAL_MARK = "【部分结果：这一轮没有跑完】";

    /**
     * 任务被掐掉时把已经流出来的正文保住。
     * 以前失败一律把结果列写成空，于是 ACP 那条跑了八分钟、帧一直在出的任务，产出只剩
     * stdout.log 与 frames.jsonl 里的原始记录，详情页/会话气泡/赛马汇总读到的都是「没有结果」——
     * 用户只能整轮重跑。这里从 sink 取回**整轮聚合正文**（成功路径用的就是同一份），
     * 加一行标记落进结果列：状态照旧记 failed，一个字都不假装成功，但字留着。
     *
     * @return 带标记的部分产出；一条正文都没跑出来时返回 null（结果列保持为空）
     */
    private String salvagePartial(Sink sink, Errors.Classified c) {
        try {
            sink.flushDeltas();          // 增量还压在 buf 里没并进整轮正文，先冲干净再取
            String text = sink.assistantText();
            if (text == null || text.isBlank()) return null;
            String body = "结束原因：" + (c == null ? "未分类" : c.title()) + "\n\n" + text;
            String out = PARTIAL_MARK + "\n" + body;
            log.info("[{}] 已保住部分产出 {} 字符（任务状态仍记 failed）", sink.taskId, text.length());
            // 时间线上也要有一条：任务详情页看的是事件流，只写结果列的话人在这儿只看到报错行，
            // 以为这一轮一个字都没产出。事件正文不带 PARTIAL_MARK——那一行的类型标签已经写着
            // 「部分结果（这一轮没跑完）」，再重复一遍就成了界面自己念两遍（结果列仍带标记，
            // 会话气泡靠它判断这是被中断的产出，不是成功结果）。
            sink.emit("partial_result", body, omString(Map.of("chars", text.length())));
            return out;
        } catch (Exception e) {
            // 保产出是旁路动作，它自己出问题时绝不能盖掉真正的失败原因
            log.warn("[{}] 保留部分产出失败（结果列留空，原始报错不受影响）：{}", sink.taskId, e.toString());
            return null;
        }
    }

    /**
     * 收尾一条「不是用户点取消」的中止。目前有两条：审批等到超时（平台按规则收口）、
     * Agent 自报 stopReason=cancelled（它自己收口，平台一次取消动作都没发生）。
     * 状态仍然记 cancelled（它确实没跑完），但错误文案与分类要说清是谁收的口——
     * 实测发生过：用户看到「已取消」以为自己误按，实际是审批 30 秒没人应答被自动中止；
     * 同一句「弹个问卷给我」在 opencode 上连错三轮，都是它自己的工具调用没人应答、它当场结束这一轮。
     *
     * <p>新增一种中止只需在这里加一句文案：调用方一律走 {@code sink.markAbort(码)}，
     * 别在适配器里自己拼「已取消」——那种字符串以后没人分得清是谁说的。
     *
     * @return 落库的 errorKind
     */
    private String finishAborted(String taskId, Sink sink, Throwable cause) {
        String reason = sink.abortReason;
        boolean approvalTimeout = "approval_expired".equals(reason);
        if (!approvalTimeout && !"agent_cancelled".equals(reason)) {
            setStatus(taskId, TaskState.cancelled, salvagePartial(sink, Errors.classify("已取消")), "已取消");
            return "cancelled";
        }
        String msg = abortMessage(reason, sink.relayedQuestions, sink.pendingApproval, cfg.approvalTimeoutSec);
        Errors.Classified c = Errors.classify(msg);
        log.info("[{}] {}（原始中止原因：{}）", taskId, msg, cause == null ? "-" : rootMsg(cause));
        setStatus(taskId, TaskState.cancelled, salvagePartial(sink, c), msg);
        db.setTaskErrorKind(taskId, c.kind());
        // 走 sink 而不是 db.appendEvent：档案里的 events.jsonl 只镜像 sink 发的事件，
        // 直接写库会让「审批超时中止」这条只出现在界面时间线上，翻运行档案的人看不到原因。
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kind", c.kind());
        data.put("title", c.title());
        data.put("advice", c.advice());
        data.put("abortReason", reason);
        if (approvalTimeout) data.put("timeoutSec", cfg.approvalTimeoutSec);
        if (sink.relayedQuestions > 0) data.put("relayedQuestions", sink.relayedQuestions);
        sink.emit("error", msg, omString(data));
        return c.kind();
    }

    /**
     * 「这一轮不是用户点掉的」那句收尾文案：代收中、审批没人处置、它自己收口——三种说法不能混，
     * 混了用户就去找自己根本没做过的操作（实测问过两次「我没取消啊，为什么停了」）。
     *
     * <p>抽成入参为字段值的静态纯函数，而不是继续写在 {@code finishAborted} 里：Sink 是内部类，
     * 构造它得起一个真任务，那种代价不适合拿来做每条文案的回归断言。等的是哪一步（pendingApproval）
     * 由适配器在挂审批时记下，这里只读——带图问 CodeBuddy 时卡住的那一步就是「允许它看这张图」，
     * 不写出这一步，用户只知道「有个审批没人点」，不知道去哪儿点。
     */
    static String abortMessage(String abortReason, int relayedQuestions, String pendingApproval, int approvalTimeoutSec) {
        if (relayedQuestions > 0) {
            // 同一次 stopReason=cancelled，但题目已经挂在审批中心等人答——这一句必须与「白问一场」分开，
            // 否则用户看到「它自己收掉了这一轮」，不会想到去审批中心作答，也就等不到自动续的那一轮。
            return "Agent 在等你作答：它这一轮调了问用户的工具，平台已代收这份问卷（"
                + relayedQuestions + " 题挂在审批中心），答完会在同一个会话自动发下一轮。"
                + "这一轮本身由它自己收口（stopReason=cancelled，ACP 那一侧没有回答案的入口），不是你点的取消。";
        }
        if ("approval_expired".equals(abortReason)) {
            String base = "审批超时中止：Agent 请求的那一步在 " + approvalTimeoutSec
                + " 秒内没人处置，平台按规则中止了这一轮（不是你点的「取消」，你从没点过）";
            if (pendingApproval == null || pendingApproval.isBlank()) return base;
            String one = pendingApproval.strip().replaceAll("\\s+", " ");
            return base + "。此刻挂在审批中心等处置的是：" + (one.length() > 300 ? one.substring(0, 300) + "…" : one);
        }
        if ("agent_cancelled".equals(abortReason)) {
            return "Agent 自行中止：它在 session/prompt 的回包里报 stopReason=cancelled（agent 自行中止这一轮，平台没有点过取消）";
        }
        return "已取消";
    }

    /** 一份交付物 patch 的正文上限：超了只留前半并写明（不让一个巨型改动把整份交付物顶爆）。 */
    private static final int MAX_PATCH_CHARS = 2_000_000;

    // ---------- 代收外部 Agent 的问卷 ----------

    /** 一次最多替 Agent 问几题、每题最多列几个选项。多出来的不截半句、原样写在事件里说明。 */
    private static final int RELAY_MAX_QUESTIONS = 6;
    private static final int RELAY_MAX_OPTIONS = 6;
    /** 审批选项里这一档＝「用户在输入框里自己写」，回给代收线程时 optionId 位置就是那句话本身。 */
    private static final String RELAY_TYPED = "typed";
    /** 这一档＝用户明确表示这题不答。它和「没人处置」都算没拿到答案，绝不能当成选了某一项。 */
    private static final String RELAY_SKIP = "skip";

    /**
     * 替外部 Agent 把它的问题帧收进审批中心，逐题等用户答，答完在同一会话自动续一轮。
     *
     * <p>为什么要平台代收：各家 CLI 的「问用户」走的是自己内部的工具总线，ACP 侧根本没有回答案的
     * 入口（实测 opencode v2.0.20 的 ACP 方法表只有 new/load/set_mode/set_config_option/prompt/cancel/
     * request_permission/update…，没有 question 那一类）。于是它自己那一路没人接、秒判
     * {@code The user dismissed this question}，紧接着回包报 {@code stopReason=cancelled}
     * （s-f112f8bf 连着三轮，界面全被念成「任务被手动取消」）。题目正文其实原样发到了我们这里，
     * 所以能代收——但只能「代收＋续一轮」，做不到在它那一轮里原地接着跑。
     *
     * <p>按形状认不按名字认：只要帧里 {@code rawInput.questions[]} 有题目就收，
     * 这样任何一家的问卷都走同一条管线；解析不出题目（只有工具名没有内容）就什么都不做，
     * 也不替它编题——编出来的题目看着完整，实际是平台在替用户决定该问什么。
     *
     * <p>线程：这条跑在专用虚拟线程上，绝不能占 ACP 的读帧线程（那一卡整条流就停了）。
     * 挂的审批行属于这一轮的 taskId，但答复可以在这一轮收口之后再点——审批中心那条不受轮次结束影响
     * （{@link #finishAborted} 因此把这种轮次念成「在等你作答」而不是「它自己收了口」）。
     */
    private void relayQuestions(Sink sink, String taskId, JsonNode u) {
        JsonNode qs = u.path("rawInput").path("questions");
        if (!qs.isArray() || qs.isEmpty()) return;
        Task t = db.getTask(taskId);
        if (t == null || t.parentId != null) return;   // 赛马/串联的分段不代续：那一轮归父任务
        String agentName = t.agentId;
        List<String> answers = new ArrayList<>();
        int shown = Math.min(qs.size(), RELAY_MAX_QUESTIONS);
        // 先立这一记，收尾文案才会在「用户还没答、轮次已经收口」时说得出「在等你作答」。
        sink.relayedQuestions = qs.size();
        for (int i = 0; i < shown; i++) {
            JsonNode q = qs.get(i);
            String head = q.path("header").asText("").strip();
            String text = q.path("question").asText("").strip();
            if (text.isEmpty()) text = head;
            if (text.isEmpty()) {   // 这一题连问句都没有：不编题，直接按「没拿到答复」收口
                sink.emit("relay_question", "代收失败：第 " + (i + 1) + " 题没有问句正文，平台不替它编题，这一份问卷作废",
                    omString(Map.of("questionIndex", i + 1, "reason", "没问句")));
                return;
            }
            List<Map<String, Object>> opts = new ArrayList<>();
            Map<String, String> byLabel = new LinkedHashMap<>();
            JsonNode oa = q.path("options");
            int n = 0;
            for (JsonNode o : oa) {
                String label = o.path("label").asText("").strip();
                if (label.isEmpty() || n >= RELAY_MAX_OPTIONS) continue;
                String desc = o.path("description").asText("").strip();
                String id = "q" + (++n);
                byLabel.put(id, label);
                opts.add(Map.of("optionId", id, "kind", "allow_once",
                    "name", clip(desc.isEmpty() ? label : label + "——" + desc, 240)));
            }
            // 一个选项都没给也不算坏：那就只剩自由作答——硬凑几个选项才是平台替它编内容。
            opts.add(Map.of("optionId", RELAY_TYPED, "kind", "free_text", "name", "我自己写"));
            opts.add(Map.of("optionId", RELAY_SKIP, "kind", "reject_once", "name", "这题先不答（别按我的选择往下做）"));
            String title = "代收问卷 " + (i + 1) + "/" + shown + "：" + agentName
                + (head.isEmpty() || head.equals(text) ? "" : "｜" + clip(head, 30)) + "——" + clip(text, 300)
                // 审批中心一次只能点一项，多选的题得靠「我自己写」把几项都写进去。这句话恒显，不藏在悬停里。
                + (q.path("multiple").asBoolean(false) && n > 0
                    ? "（它允许多选：要选几项就点「我自己写」一起写进来）" : "");
            AgentAdapter.ApprovalPort.Decision d;
            try {
                d = approvals.request(new AgentAdapter.ApprovalPort.Ask(taskId, title, opts,
                    agentName, t.workdir, "agent_question", false, null));
            } catch (Exception e) {
                sink.emit("relay_question", "代收失败：这份问卷挂不上审批中心（" + clip(e.toString(), 200) + "）", null);
                return;
            }
            String picked = d.optionId();
            if (picked == null || RELAY_SKIP.equals(picked)) {
                String why = picked == null
                    ? ("expired".equals(d.reason()) ? "等到超时没人处置" : "这一轮结束时还没人处置")
                    : "用户点了「这题先不答」";
                sink.emit("relay_question", "代收的问卷没收齐（第 " + (i + 1) + " 题：" + why + "），"
                    + "平台不会替你挑一个答案，也不会自动续下一轮",
                    omString(Map.of("questionIndex", i + 1, "reason", why, "answered", answers.size())));
                return;
            }
            // byLabel 里没有＝用户在输入框里自己写的那句话（ApprovalService 原样回传，见 decide 的注释）。
            String ans = byLabel.getOrDefault(picked, picked);
            answers.add("第 " + (i + 1) + " 题「" + clip(text, 160) + "」→ 答：" + clip(ans, 400));
            sink.emit("relay_question", "用户答了第 " + (i + 1) + "/" + shown + " 题：" + clip(ans, 200),
                omString(Map.of("questionIndex", i + 1, "questions", shown,
                    "question", clip(text, 300), "answer", clip(ans, 400),
                    "optionId", picked, "freeText", byLabel.get(picked) == null)));
        }
        if (qs.size() > shown) {
            sink.emit("relay_question", "它一次问了 " + qs.size() + " 题，平台只代收前 " + shown
                + " 题（剩下的不猜、也不合并）；要接着答就在会话里再问一句", null);
        }
        relayContinue(sink, t, answers);
    }

    /**
     * 答案攒齐后在同一会话发下一轮。复用 {@link #retry} 那一套（同 agent／同模型／同目录／同权限档，
     * 会话记忆按 {@code contextFor} 重新组），差别只在正文换成用户作答原文。
     * 不在会话里的任务发不了「下一轮」——那需要一条新任务，而新任务等于重开一个话题，
     * 所以只把答案留在时间线上并写明怎么办，不偷偷替用户改话题。
     */
    private void relayContinue(Sink sink, Task old, List<String> answers) {
        String body = "上一轮你问的这几件事，用户已经答了：\n" + String.join("\n", answers)
            + "\n请按这些答案继续做下去，同一件事不要重新再问一遍。"
            + "\n（这一轮由平台在用户答完后自动发出，正文就是用户的作答原文。"
            + "上一轮是你自己收的口，不是用户点了取消。）";
        if (old.sessionId == null || sessionService == null) {
            sink.emit("relay_question", "问卷答完了，但这条任务不在会话里，平台没法替它续下一轮"
                + "（续一轮＝同一会话再发一条，另起一条新任务等于换话题）。答案已经留在这一行，"
                + "把上面「用户答了」那几条贴回会话里再问一次即可",
                omString(Map.of("answers", answers.size(), "sessionId", "无")));
            return;
        }
        String context = sessionService.contextFor(old.sessionId, body);
        // 代收问卷的续轮不带图（第三十五批）：图只随用户敲的那一条指令发一次，这是设计口径，
        // 但上一轮确实带过的话必须在时间线上说清，不能让用户以为模型还看着那张图作答。
        AttachRead had = attachmentsForRetry(old);
        Task next = createAndStart(new NewTask(body, old.agentId, old.workdir, old.budgetZero,
            false, null, old.allowWrite, old.model, old.sessionId, context, false, null, old.injectBrief, List.of(), old.skills, old.mode));
        sink.emit("relay_question", "问卷收齐（" + answers.size() + " 题），已按你的答案在同一会话自动发出下一轮 "
            + next.id + "（同通道同模型同目录，权限档跟着上一轮）"
            + (had.declared() > 0 ? "。注意：上一轮带过 " + had.declared() + " 张图，这一轮不带图——"
                + "图只随原指令发一次，要让它再看一遍就回会话里重新贴一次再问" : ""),
            omString(Map.of("answers", answers.size(), "nextTask", next.id,
                "sessionId", String.valueOf(old.sessionId),
                "imagesCarried", 0, "imagesLastRound", had.declared())));
        log.info("[{}] 代收问卷收齐 {} 题，自动续轮 {}（会话 {}）", old.id, answers.size(), next.id, old.sessionId);
    }

    /** 事件文案用的软截断：只保证不长，不标原文长度——这类文案说的是「大概是什么」，全文在各那条运行档案里。 */
    private static String clip(String s, int n) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }


    /**
     * 交付物（口径由用户定的两条规则）：
     * ① 文件在 git/svn 里有已提交版本 → 每一轮都跟那份比（git 比 HEAD、svn 比 BASE），不管改了几次、
     *    只要没提交就一直比到那份为止；一个工作目录里装着好几个仓库时，每个仓库各出一份、合成一份 patch，
     *    路径带上仓库前缀，用户一眼能看出这个文件归哪个仓库。
     * ② 文件没进版本管理 → 只能跟「本轮改动前」比，而那份改前正文只有平台自己在写入之前才留得住（见 LocalSnap）。
     *
     * <p>这一条链路过去只认「工作目录自己是不是 git 仓库」：容器目录（D:\git\cms-zhaoshang 那种装着 11 个子仓库
     * 的目录）因此整条交付物直接不产出，用户看到的就是「明明改了文件，却没有文件对比」。
     */
    private void collectArtifact(String taskId, String workdir, Sink sink) {
        if (workdir == null || workdir.isBlank()) return;
        // 本轮时间窗：起跑那一刻到此刻。没进版本管理的那些文件只有落在这个窗里才算这一轮写的（判据与理由见 Git.Window）。
        // 上沿给两秒余量：写盘和取这个时刻都在同一台机器上，只差几毫秒，但 NTFS 的 mtime 精度与
        // System.currentTimeMillis 不同源，宁可宽两秒，也别把刚写完的那份当成"不是这轮的"。
        Git.Window win = new Git.Window(sink.runStartMs, System.currentTimeMillis() + 2000);
        Git.Scan scan = Git.scan(workdir, Git.REPO_CAP);
        List<String> notes = new ArrayList<>(scan.notes());
        StringBuilder merged = new StringBuilder();
        List<Map<String, Object>> repoInfo = new ArrayList<>();
        boolean truncated = false;
        for (Git.Root r : scan.roots()) {
            String body = Git.section(r, notes, win);
            if (body == null || body.isBlank()) continue;
            if (merged.length() + body.length() > MAX_PATCH_CHARS) {
                truncated = true;
                notes.add("交付物正文超过上限 " + MAX_PATCH_CHARS + " 字符，仓库 " + r.display()
                    + " 及其后的改动没有并进这份 patch，请在那个目录里自己看 diff");
                break;
            }
            merged.append(body);
            Map<String, Object> ri = new LinkedHashMap<>();
            ri.put("rel", r.display()); ri.put("root", r.path());
            ri.put("kind", r.kind() == Git.Kind.GIT ? "git" : "svn");
            ri.put("baseline", r.baseline()); ri.put("label", r.label());
            // 工作目录是仓库里的子目录时，仓库根在上一层，patch 里的路径也就按仓库根记——界面得说明白，
            // 不然用户看到的 `sub/dir/x.txt` 会以为是「工作目录下面还有个 sub」
            if (!r.path().equals(workdir) && r.prefix().isEmpty()) ri.put("above", true);
            repoInfo.add(ri);
        }
        // 规则 ② 的另一半：没版本管理的文件由平台在写入前留底，这里据此补出「跟本轮改动前比」的那几段
        Path snapRepo = cfg.patchDir.resolve(taskId + ".snap");
        try {
            LocalSnap.appendTo(cfg.taskArchive(taskId), workdir, merged, notes, repoInfo, snapRepo);
        } finally {
            deleteDir(snapRepo);          // 临时 git 仓库是平台自己造的，用完就收，不留在盘上
        }
        String text = merged.toString();
        if (truncated) text = text.substring(0, Math.min(text.length(), MAX_PATCH_CHARS)) + "\n...[truncated]";
        String patch = null;
        if (!text.isBlank()) {
            Path pf = cfg.patchDir.resolve(taskId + ".diff");
            try {
                java.nio.file.Files.createDirectories(pf.getParent());
                java.nio.file.Files.writeString(pf, text, java.nio.charset.StandardCharsets.UTF_8);
                patch = pf.toString();
            } catch (Exception e) {
                notes.add("patch 写盘失败，这条任务没有交付物文件：" + e);
                log.warn("[{}] patch 写盘失败: {}", taskId, e.toString());
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        // 单仓库时 baseline 还是原来那个口径（旧界面与旧任务读得到）；多仓库时它是第一个仓库的，
        // 逐文件的取数一律按 repos 里的归属来，不靠这个字段
        data.put("baseline", repoInfo.isEmpty() ? Git.head(workdir) : repoInfo.get(0).get("baseline"));
        data.put("repos", repoInfo);
        data.put("notes", notes);
        // 这份 patch 的落脚点： normally 就是工作目录；工作目录在仓库里面时是那个仓库根（路径口径跟着它走）
        data.put("applyDir", scan.applyDirOr(workdir));
        if (patch != null) {
            sink.resultPatch = patch;
            db.appendEvent(taskId, "artifact", patch, omString(data));
            db.updateTaskState(taskId, TaskState.running, null, null, sink.cost, sink.tokIn, sink.tokOut, patch);
            log.info("[{}] 生成 patch {}（{} 个仓库）", taskId, patch, repoInfo.size());
        } else if (!notes.isEmpty()) {
            // 一个字的交付物都没有时，原因必须留痕：否则界面只剩「没有文件对比」，没人知道是容器目录、
            // 是没提交过，还是 svn 命令压根没跑成
            db.appendEvent(taskId, "artifact_none", String.join("；", notes), omString(data));
            log.info("[{}] 没有生成 patch：{}", taskId, notes);
        }
        List<String> changed = Git.changedFiles(scan.roots());
        if (!changed.isEmpty()) {
            sink.filesChanged = changed.size();
            db.appendEvent(taskId, "changed_files", String.join("\n", changed),
                omString(Map.of("count", changed.size())));
            log.info("[{}] 工作目录变更文件 {} 个: {}", taskId, changed.size(), changed);
        }
    }

    /**
     * 把这一轮的所有数字落到 metrics 表：概览页、任务详情和父任务汇总都只认这张表，
     * 这里少写一个字段，界面上就是一片空白或一个骗人的 0。
     * 三态口径在这方法里定死（详见下面的注释）：通道没报的数落 NULL，报了 0 才落 0 并附
     * tokens_reported_zero 标记；工具三项要么一起有、要么整组 NULL。
     * 结尾的 catch 不许省：指标写失败绝不能把已经跑完的任务带成 failed，但必须同时在时间线上
     * 留一条事件——只写 WARN 日志等于把「概览少一条合计」这件事藏起来。
     * 任务行是这里重新从库里取的，不复用调用方开头那份 Task：收流期间用户可能点取消，
     * 指标里的 state 必须是落库后的那一份。
     */
    private void writeMetrics(String taskId, AgentProfile p, Sink sink,
                              long queueWaitMs, long runMs, String errorKind, TaskArchive ar) {
        Map<String, Long> m = sink.metrics;
        Task t = db.getTask(taskId);
        if (t == null || p == null) return;
        try {
            Db.MetricRow r = new Db.MetricRow(taskId);
            r.agentId = p.id(); r.state = t.state.name(); r.errorKind = errorKind;
            r.queueWaitMs = queueWaitMs; r.runMs = runMs; r.firstOutputMs = nz(m.get("first_output_ms"));
            // token 与成本三态：没收到 usage 帧＝NULL（界面写「未采集：这个通道不发用量帧」），
            // 收到了但报的全是 0＝落 0 并附一句 tokens_reported_zero（实测 qoder-cli 的免费档每一帧
            // input/output/cache 都报 0）。以前两种都落 0，界面就只剩「怎么都是 0」这一个没法回答的问题。
            r.tokIn = sink.usageReported ? sink.tokIn : null;
            r.tokOut = sink.usageReported ? sink.tokOut : null;
            r.costUsd = sink.usageReported ? sink.cost : null;
            // 缓存命中/工具流水都可能是「这个通道压根没报」——那样必须落 NULL，
            // 落 0 会让概览读成「一次工具都没用、一次缓存都没命中」。
            r.tokCache = sink.cacheReported ? sink.tokCache : null;
            r.exitCode = nz(m.get("exit_code")); r.httpStatus = nz(m.get("http_status"));
            r.stdoutBytes = nz(m.get("stdout_bytes")); r.stderrBytes = nz(m.get("stderr_bytes"));
            r.frames = nz(m.get("frames")); r.events = sink.eventCount.get();
            r.approvalWaitMs = nz(m.get("approval_wait_ms"));
            r.allowWrite = t.allowWrite; r.archive = ar.broken() ? null : ar.dir().toString();
            r.model = sink.modelUsed;
            boolean toolsSeen = sink.toolCalls > 0 || !sink.toolStats.isEmpty();
            r.toolCalls = toolsSeen ? sink.toolCalls : null;
            r.toolOk = toolsSeen ? sink.toolOk : null;
            r.toolFail = toolsSeen ? sink.toolFail : null;
            r.toolsJson = toolsJson(sink.toolStats);
            r.extraJson = extraMetrics(m, tokenNotes(sink));
            db.upsertMetric(r);
            log.info("[{}] 指标落盘 queueWait={}ms run={}ms exit={} http={} stdout={}B stderr={}B frames={} events={} "
                    + "in={} out={} cache={}{} model={}{} 工具={}次(成{}/败{})",
                taskId, queueWaitMs, runMs, m.get("exit_code"), m.get("http_status"),
                m.get("stdout_bytes"), m.get("stderr_bytes"), m.get("frames"), sink.eventCount.get(),
                sink.tokIn, sink.tokOut, sink.tokCache, sink.cacheReported ? "" : "(未报)",
                sink.modelUsed == null ? "(未报)" : sink.modelUsed, toolsSeen ? "" : "未采",
                sink.toolCalls, sink.toolOk, sink.toolFail);
        } catch (Exception e) {
            log.warn("[{}] 指标写入失败: {}", taskId, e.toString());
            // 只写 WARN 日志等于让"指标整列缺失"这件事对用户不可见（概览会少一条而没人知道为什么）：
            // 同一件事也要在该任务的时间线上留一条，看得见才有得修。
            try {
                db.appendEvent(taskId, "metric",
                    "这一轮运行指标没能落库（这条不会出现在概览的合计里）：" + e, null);
            } catch (Exception ignore) {}
        }
    }

    /** 父任务（赛马 / 串联）的指标行。父任务自己不调模型、不跑工具，它这一行只是各家之和：
     *  概览的成本/token/工具口径只统计子任务行（agent_id NOT LIKE 'orchestrator:%'），
     *  所以这里汇总一份是给父任务详情页看的，不会重复计入。
     *
     *  <p>token 与成本<b>只从各子任务的指标行汇总，不再读 tasks 表那两个原始列</b>：那里分不清
     *  「这一家根本没报」和「它报了 0」（ACP 那几家实测一条 usage 帧都不发，tasks 列永远是 0）。
     *  只要有一段没有这个数，父行就整格落 NULL——宁缺勿错，拿报了的那几段编一个看着完整的总数，
     *  概览与详情页就都会把它当成实测值。 */
    private void upsertParentMetric(Task parent, List<Task> sibs, String state, String errorKind, long runMs) {
        Db.MetricRow r = new Db.MetricRow(parent.id);
        r.agentId = parent.agentId; r.state = state; r.errorKind = errorKind;
        r.runMs = runMs;
        r.allowWrite = parent.allowWrite;
        Map<String, long[]> merged = new LinkedHashMap<>();
        long cache = 0, calls = 0, ok = 0, fail = 0, ti = 0, to = 0;
        double co = 0;
        int missCache = 0, missTool = 0, missTok = 0, missCost = 0, rows = 0, zeroRows = 0, tokRows = 0;
        for (Task s : sibs) {
            Map<String, Object> mm = db.metricFor(s.id);
            if (mm.isEmpty()) { missCache++; missTool++; missTok++; missCost++; continue; }
            rows++;
            Long c = asLong(mm.get("tokens_cache"));
            if (c == null) missCache++; else cache += c;
            Long tin = asLong(mm.get("tokens_in")), tout = asLong(mm.get("tokens_out"));
            if (tin == null || tout == null) missTok++;
            else { tokRows++; ti += tin; to += tout; if (extraFlag(mm, "tokens_reported_zero")) zeroRows++; }
            Double cd = asDouble(mm.get("cost_usd"));
            if (cd == null) missCost++; else co += cd;
            Long tc = asLong(mm.get("tool_calls"));
            Long tko = asLong(mm.get("tool_ok"));
            Long tkf = asLong(mm.get("tool_fail"));
            if (tc == null || tko == null || tkf == null) missTool++;
            else { calls += tc; ok += tko; fail += tkf; }
            mergeToolsJson(merged, mm.get("tools"));
        }
        if (rows == 0) return;
        // 「某一段没回报」不等于「那一段是 0」：只要有一段缺这个数，父行的合计就是不知道的，
        // 落 NULL 让详情页显示「未采集」，不能拿已报的那几段编一个看起来完整的总数。
        r.tokCache = missCache == 0 ? cache : null;
        r.tokIn = missTok == 0 ? ti : null;
        r.tokOut = missTok == 0 ? to : null;
        r.costUsd = missCost == 0 ? co : null;
        // 报了数的那几段自己就是 0（有的 CLI 免费模型把 token 写成 0）——父行合计确实是 0，
        // 但要带上同一枚标记，详情页才会写「这一家自己报的是 0」而不是「未采集」。
        r.extraJson = extraMetrics(Map.of(), zeroRows > 0 && tokRows == zeroRows && ti == 0 && to == 0
            ? Map.of("tokens_reported_zero", 1) : Map.of());
        r.toolCalls = missTool == 0 ? calls : null;
        r.toolOk = missTool == 0 ? ok : null;
        r.toolFail = missTool == 0 ? fail : null;
        r.toolsJson = missTool == 0 ? toolsJson(merged) : null;
        db.upsertMetric(r);
        log.info("[{}] 父任务指标汇总 子任务={}（有指标={}）in={} out={}{} cache={}{} 成本={}{} 工具={}次(成{}/败{}){} 工具明细={}项",
            parent.id, sibs.size(), rows, r.tokIn, r.tokOut, missTok > 0 ? "(有" + missTok + "段没报用量帧)" : "",
            r.tokCache, missCache > 0 ? "(有" + missCache + "段没回报)" : "",
            r.costUsd, missCost > 0 ? "(有" + missCost + "段没报成本)" : "",
            r.toolCalls, r.toolOk, r.toolFail, missTool > 0 ? "(有" + missTool + "段未采集)" : "",
            merged.size());
        if (missCache > 0 || missTool > 0 || missTok > 0 || missCost > 0) {
            try {
                db.appendEvent(parent.id, "metric",
                    "父任务这一行的合计只覆盖报了数的段落："
                        + (missTok > 0 ? "输入/输出 token 有 " + missTok + " 段没报用量帧，整格留空；" : "")
                        + (missCost > 0 ? "成本有 " + missCost + " 段没报，整格留空；" : "")
                        + (missCache > 0 ? "缓存命中 token 有 " + missCache + " 段没回报，整格留空；" : "")
                        + (missTool > 0 ? "工具调用有 " + missTool + " 段没采到，整格留空。" : "")
                        + "各段自己的数字在那一段的详情页里看。", null);
            } catch (Exception ignore) {}
        }
    }

    /** 指标里的数字取自各家通道的 JSON，同一个键可能是 int、double，也可能是字符串（甚至 "1e3"）。
     *  读不动一律回 null＝「这个数没有」，绝不回 0——回 0 会被父任务汇总当成实测值加进合计。 */
    private static Long asLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception e) { return null; }
    }

    /** 同 {@link #asLong}，给 cost_usd 这类小数用；null 与 0.0 的分别同样不许糊。 */
    private static Double asDouble(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return null; }
    }

    /** metrics.extra 里那个标记位读法：读不动（不是 JSON、没这个键）一律算「没这回事」，不当成 0 的相反面。 */
    private boolean extraFlag(Map<String, Object> metricRow, String key) {
        Object raw = metricRow.get("extra");
        if (!(raw instanceof String s) || s.isBlank()) return false;
        try { return om.readTree(s).path(key).asInt(0) != 0; } catch (Exception e) { return false; }
    }

    /** 把一行的 tools JSON（{"工具名":[次,成,败]}）并进累计表。读不动就当没有——宁缺勿错。 */
    private void mergeToolsJson(Map<String, long[]> into, Object raw) {
        if (!(raw instanceof String s) || s.isBlank()) return;
        try {
            var n = om.readTree(s);
            var it = n.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                long[] a = into.computeIfAbsent(e.getKey(), k -> new long[3]);
                JsonNode v = e.getValue();
                a[0] += v.path(0).asLong(0); a[1] += v.path(1).asLong(0); a[2] += v.path(2).asLong(0);
            }
        } catch (Exception ignore) {}
    }

    /** metrics 表里已经有专用列的那些键——它们不再重复进 extra，
     *  否则同一件事在概览里有两种读法，改口径时必然只改到一处。 */
    private static final Set<String> MAPPED_METRICS = Set.of(
        "first_output_ms", "exit_code", "http_status", "stdout_bytes", "stderr_bytes",
        "frames", "approval_wait_ms");

    /**
     * 通道自报口径里没有专用列的那些（轮数、写了几次文件、跑了几条命令…），摊平成 JSON 进 metrics.extra。
     * 这些键以前在 addMetric 里 Accumulate 得好好的，到 writeMetrics 建 MetricRow 时被逐字段丢弃，
     * 界面读出来就是 None——用户以为是「这个通道没干这些活」，其实是平台没落盘。
     *
     * @param more 由 Sink 的状态推出来的补充口径（比如「这一家报了用量但全是 0」）——类型不受 Map&lt;String,Long&gt; 限制
     */
    private String extraMetrics(Map<String, Long> m, Map<String, Object> more) {
        Map<String, Object> extra = new TreeMap<>();
        if (m != null) {
            for (Map.Entry<String, Long> e : m.entrySet()) {
                if (MAPPED_METRICS.contains(e.getKey()) || e.getValue() == null) continue;
                extra.put(e.getKey(), e.getValue());
            }
        }
        if (more != null) extra.putAll(more);
        if (extra.isEmpty()) return null;
        try { return om.writeValueAsString(extra); } catch (Exception e) { return null; }
    }

    /**
     * token 这一栏的"为什么是 0"：通道发了 usage 帧、但三个数和金额全是 0，就落一个标记，
     * 界面据此写「这一家自己把 token 报成 0」而不是「未采集」。它自报的上下文占用比例也一并带上
     * （qodercli 免费档不给 token 数、只给这个数，实测 0.047534——原样透传，不乘成 token 也不换成钱）。
     */
    private static Map<String, Object> tokenNotes(Sink sink) {
        Map<String, Object> n = new LinkedHashMap<>();
        if (sink.usageReported && sink.tokIn == 0 && sink.tokOut == 0 && sink.tokCache == 0
            && sink.cost == 0) n.put("tokens_reported_zero", 1);
        if (sink.contextRatioReported) n.put("context_usage_ratio", sink.contextRatio);
        return n;
    }

    /** {"工具名":[次,成,败]}；按调用数从多到少排，界面直接吃这份 JSON。 */
    private String toolsJson(Map<String, long[]> stats) {
        if (stats == null || stats.isEmpty()) return null;
        try {
            List<Map.Entry<String, long[]>> es = new ArrayList<>(stats.entrySet());
            es.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
            Map<String, long[]> ordered = new LinkedHashMap<>();
            for (Map.Entry<String, long[]> e : es) ordered.put(e.getKey(), e.getValue());
            return om.writeValueAsString(ordered);
        } catch (Exception e) { return null; }
    }

    /** 运行档案里那份 meta.json 的字段表：把任务行、时间口径、用量和交付物位置打成一份能独立阅读的档案。
     *  isolated 认的是 runDir 到底有没有值（开过独立工作树才非空），不是配置里的开关；
     *  每个 `t == null` 的分支都写 null 而不是猜一个——档案里一旦混进猜的值，事后就不能当证据用了。 */
    private Map<String, Object> metaOf(String taskId, Sink sink, long queueWaitMs, long runMs,
                                       String errorKind, boolean allowWrite) {
        Task t = db.getTask(taskId);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("taskId", taskId);
        meta.put("agent", t == null ? null : t.agentId);
        meta.put("model", t == null ? null : t.model);   // 这条任务点名的模型（null＝用通道默认）；ACP 的回读确认在 events.jsonl 的 model_set 里
        meta.put("state", t == null ? null : t.state.name());
        meta.put("errorKind", errorKind);
        meta.put("error", t == null ? null : t.error);
        meta.put("workdir", t == null ? null : t.workdir);
        meta.put("runDir", t == null ? null : t.runDir);
        meta.put("isolated", t != null && t.runDir != null);
        meta.put("budgetZero", t != null && t.budgetZero);
        meta.put("allowWrite", allowWrite);
        meta.put("queueWaitMs", queueWaitMs);
        meta.put("runMs", runMs);
        meta.put("tokensIn", sink.tokIn);
        meta.put("tokensOut", sink.tokOut);
        meta.put("costUsd", sink.cost);
        meta.put("metrics", new TreeMap<>(sink.metrics));
        meta.put("patchFile", t == null ? null : t.patchFile);
        meta.put("finishedAt", System.currentTimeMillis());
        return meta;
    }

    private static long nz(Long v) { return v == null ? 0L : v; }

    /** 事件 data 列的 JSON。序列化失败回 "{}"：附属数据不该把收流线程带崩，
     *  但也不能图省事写半截 JSON——库里读出半个对象比读出空对象更难解释。 */
    private String omString(Map<String, ?> map) {
        try { return om.writeValueAsString(map); } catch (Exception e) { return "{}"; }
    }

    /** 相对路径按项目根解析，避免服务进程 CWD 与界面显示不一致。 */
    private String normalizeDir(String workdir) {
        return com.agenthub.core.PathKey.of(workdir, cfg.root);
    }

    /**
     * 改任务状态并在时间线上留一条 status 事件，是状态变动的唯一出口。
     * 传进去的那串 0/null 是「这一路不动数字」：Db.updateTaskState 对 cost/token 取 MAX、
     * 对 result/error/patch 取 COALESCE，所以用量只能由 writeMetrics 写，从这里走永远盖不掉已计的数。
     * 通知只在终态发（running 也走这个方法，不然每来一段进度就弹一次系统通知）；
     * queued→running 连着调两次是刻意的——时间线上要有这两条，才看得出任务真起跑过。
     */
    private void setStatus(String taskId, TaskState st, String result, String error) {
        setStatus(taskId, st, result, error, 0, 0, 0);
    }

    /**
     * 带用量合计的状态出口：赛马／串联的父任务自己不跑，用量是从各子任务加出来的，
     * 只能在这一笔里写进去（单任务那条路的用量仍由 writeMetrics 落，两者不冲突——cost/token 取 MAX）。
     */
    private void setStatus(String taskId, TaskState st, String result, String error,
                           double cost, long tokIn, long tokOut) {
        if (!db.updateTaskState(taskId, st, result, error, cost, tokIn, tokOut, null)) {
            // 已终态的行不再被第二个收口线程覆盖：取消、审批、赛马/串联汇总可能同时到，
            // 谁先写谁算数，后到的既不重写状态，也不发第二条 status 事件和通知。
            log.info("[{}] 状态 {} 未写入（任务已是终态或行已不存在）", taskId, st);
            return;
        }
        db.appendEvent(taskId, "status", st.name(), null);
        if (st.terminal()) afterTerminal(taskId);
    }

    /**
     * 落到终态之后的两件收尾，所有终态都必须走：发系统通知、把这一轮的结果写回会话。
     * 以前只有单任务执行线程的 finally 会写会话，赛马与串联的父任务是从汇总里直接收口的，
     * 于是父任务明明有汇总结果，会话里却永远只有用户那一问，界面刷出来才有（s-5e29c8a2 的 C 组实测）。
     */
    private void afterTerminal(String taskId) {
        Task t = db.getTask(taskId);
        if (t != null) notifier.taskFinished(t);
        if (sessionService != null) sessionService.onTaskDone(taskId);
        if (requirementHook != null) {
            // 旁路组件：需求台坏了不许影响任务收尾，和通知同一个口径。
            try { requirementHook.accept(taskId); }
            catch (Exception e) { log.warn("需求台收尾失败 {}：{}", taskId, e.toString()); }
        }
    }

    /**
     * 赛马收尾：全部子任务终态后，先用免费网关出一份"结论/分歧/推荐"的汇总，再写回父任务。
     * 汇总失败不影响父任务终态（退化为各 Agent 状态清单）。
     */
    private void maybeAggregateParent(String childId) {
        Task t = db.getTask(childId);
        if (t == null || t.parentId == null) return;
        // 串联分段由 maybeContinueChain 收尾，不能让赛马汇总抢先盖掉父任务状态
        if (t.stage != null) return;
        List<Task> sibs = db.children(t.parentId);
        boolean allDone = sibs.stream().allMatch(s -> s.state.terminal());
        if (!allDone) return;
        boolean anyOk = sibs.stream().anyMatch(s -> s.state == TaskState.succeeded);
        boolean allCancelled = sibs.stream().allMatch(s -> s.state == TaskState.cancelled);
        String states = sibs.stream().map(s -> s.agentId + "=" + s.state.name()).reduce("", (a, b) -> a.isEmpty() ? b : a + ", " + b);
        Task parent = db.getTask(t.parentId);
        double pc = 0; long pi = 0, po = 0;
        for (Task s : sibs) { pc += s.costUsd; pi += s.tokensIn; po += s.tokensOut; }

        String summary = null;
        if (cfg.fanoutSummary && anyOk && sibs.size() > 1) summary = summarize(parent, sibs);
        // 汇总要现跑一次网关，十几秒到几十秒；这期间用户完全可能点了取消。终态必须按落库这一刻
        // 库里的父任务状态判，不能沿用上面那份快照——实测取消写在 23:03:12、汇总 23:03:16 落库，
        // 用旧快照就把「已取消」盖成了「成功」，用户那条重试入口也跟着没了。
        Task now = db.getTask(t.parentId);
        if (now != null) parent = now;
        // 取消是用户的动作，汇总不能把它改写掉：整组取消、或父任务已被取消时保持「已取消」，
        // 否则有任一 seat 成功算成功，全败才算失败（旧写法会把「全员取消」显示成「全部子任务失败」）。
        boolean cancelledFinal = allCancelled || parent.state == TaskState.cancelled;
        parent.state = cancelledFinal ? TaskState.cancelled : anyOk ? TaskState.succeeded : TaskState.failed;
        String error = cancelledFinal ? (anyOk ? null : "赛马已取消（各座状态见结果栏）") : (anyOk ? null : "全部子任务失败");
        // 走状态出口（带用量合计的那一档）：状态、时间线、通知、写回会话都在这一个出口里，
        // 赛马的答复就是父任务这一行的 result——子任务不单独入会话，见 SessionService.onTaskDone。
        setStatus(parent.id, parent.state, summary != null ? summary : states, error, pc, pi, po);
        db.appendEvent(parent.id, "status", "赛马完成: " + states, null);
        if (summary != null) db.appendEvent(parent.id, "summary", summary, omString(Map.of("costUsdTotal", pc)));
        try {
            upsertParentMetric(parent, sibs, parent.state.name(),
                cancelledFinal ? "cancelled" : (anyOk ? null : "agent_failed"),
                System.currentTimeMillis() - parent.createdAt);
        } catch (Exception e) { log.warn("[{}] 父任务指标写入失败: {}", parent.id, e.toString()); }
        log.info("[{}] 赛马结束 {} 个子任务，汇总={} 字符", parent.id, sibs.size(),
            summary == null ? 0 : summary.length());
    }

    /** 用网关（免费通道）对各家产出做结构化汇总。 */
    private String summarize(Task parent, List<Task> sibs) {
        StringBuilder sb = new StringBuilder();
        sb.append("下面是同一条指令分别交给多个 Agent 执行的产出，请用中文给出三段式汇总：\n")
          .append("1) 共识结论（各家一致的要点）\n2) 分歧点（说法不同处，指出更可信的一方及理由）\n")
          .append("3) 推荐（该按哪一家的做法落地，以及注意事项）。\n")
          .append("指令原文：").append(parent.prompt).append("\n\n");
        for (Task s : sibs) {
            String body = s.result != null ? s.result : (s.error != null ? "（失败：" + s.error + "）" : "（无产出）");
            if (body.length() > 3000) body = body.substring(0, 3000) + "\n…[截断]";
            sb.append("=== Agent: ").append(s.agentId).append("（").append(s.state.name())
              .append("，耗时 ").append(s.finishedAt - s.startedAt).append("ms）===\n")
              .append(body).append("\n\n");
        }
        return askFree(parent.id + ".summary", sb.toString());
    }

    /**
     * 「后台润色类」的免费网关调用（赛马汇总、会话摘要共用一条路径）：
     * 固定走 gateway 纯对话通道、budgetZero、只读、不建任务记录，只在档案里留痕。
     * 失败返回 null，由调用方退化处理——这类调用绝不该把用户的主流程拖下水。
     */
    public String askFree(String archiveTag, String prompt) {
        try {
            AgentProfile gw = cfg.agents.get("gateway");
            if (gw == null) return null;
            Collector col = new Collector();
            // 后台润色类档案（*.summarize / *.plan / *.planjudge）同一个 tag 会被反复用到：
            // TaskArchive 是纯追加，不清掉旧目录就会无限涨（实测 summarize 一个目录几十 MB）。
            // 这里只留最近一次，删的是平台自己的档案目录，不碰工作区。
            wipeArchiveDir(cfg.taskArchive(archiveTag));
            TaskArchive ar = new TaskArchive(cfg.taskArchive(archiveTag), cfg.verbose);
            adapters.get(Kind.OPENAI_COMPAT).execute(new AgentAdapter.RunContext(
                archiveTag, gw, prompt, null, true, false, col, approvals, ar, cfg.root, null, null, null,
                // 后台润色（赛马汇总、会话摘要）永远不带图：它读的是已经落成文字的轮次
                List.of(),
                // 也不带附加可读目录：这条通道没有文件工具，登记了也用不上
                List.of()));
            ar.close();
            return col.text().isBlank() ? null : col.text();
        } catch (Exception e) {
            log.warn("[{}] 免费网关后台生成失败（调用方自行退化）: {}", archiveTag, e.toString());
            return null;
        }
    }

    /** 只删平台自己的一个档案目录（空目录也删）；删不掉就跳过，绝不让清理影响主流程。 */
    private static void wipeArchiveDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignore) { }
            });
        } catch (Exception ignore) { }
    }

    /* ================= 平台拆解：这一问分几步、现在到第几步 =================
       用户要的是「第一步干什么、第二步干什么」，Bash/Grep 那些是执行细节，不该当结论摆。
       通道自己回传计划（ACP plan）时那份最准：拆解器一看到就让位，绝不拿猜的步态盖掉它。
       没有计划时由平台按「最近的真实动作」判断走到哪一步，界面标明这是近似判断；
       拆解与判断都走免费网关后台通道，失败只如实写一条，任务照跑、绝不阻塞下发。 */

    /** 拆解器线程表：任务收尾时从这里拿一份，终态一落就补最后一份步态（别等下一次 15 秒轮询）。 */
    private final Map<String, StepsPlanner> planners = new ConcurrentHashMap<>();

    private void startStepsPlanner(String taskId, String prompt, Sink sink) {
        if (!cfg.planSteps) return;
        try {
            StepsPlanner p = new StepsPlanner(taskId, prompt, sink);
            planners.put(taskId, p);
            Thread.ofVirtual().name("plan-" + taskId).start(p::run);
        } catch (Exception e) {
            log.warn("[{}] 平台拆解线程没起来（任务照跑，进度按真实动作显示）：{}", taskId, e.toString());
        }
    }

    /**
     * 拆解器：完整状态都在这一份里，跟着任务收走。
     * 帧格式与 ACP plan 同形（entries[].content/status），只多 source=platform / approximate / outcome，
     * 界面据此区分「平台拆的」与「通道自己给的」，不会把两边混成一份。
     */
    private final class StepsPlanner {
        static final int MAX_STEPS = 8, JUDGE_MAX = 24, JUDGE_EVERY_MS = 15_000;
        final String taskId, prompt;
        final Sink sink;
        final List<String> steps = new ArrayList<>();
        final Set<Integer> done = new HashSet<>();
        int cur;                       // 1 起；0＝没有在做的（未开始 / 判断不了 / 全部完成）
        boolean tookOver;              // 通道自己回传了计划：让位
        boolean paintedFinal;
        long seqFloor;                 // 已读事件的上界；每次回看尾巴一小段（增量行会被原地改写）
        String lastPaint = "";

        StepsPlanner(String taskId, String prompt, Sink sink) {
            this.taskId = taskId; this.prompt = prompt; this.sink = sink;
        }

        void run() {
            emitFrame("{\"source\":\"platform\",\"state\":\"working\"}");
            List<String> parsed = parseSteps(askFree(taskId + ".plan", planPrompt()));
            if (parsed == null) {
                emitFrame("{\"source\":\"platform\",\"error\":\"拆解没做成（免费网关没回可用步骤），下面的动作照旧是真实的\"}");
                return;
            }
            if (parsed.size() < 2) {
                emitFrame("{\"source\":\"platform\",\"skip\":\"这条指令拆不出多步（一句话能说清），不硬拆\"}");
                return;
            }
            steps.addAll(parsed);
            cur = 1;
            Task at = db.getTask(taskId);
            // 拆得比这一轮跑完还慢（短问答常见）：不发一份「事后计划」——用户已经拿到结果了，
            // 再补一列步骤只会让人以为这是下一步要干的。
            if (at == null || at.state.terminal()) return;
            paint(false, null);
            long deadline = System.currentTimeMillis() + 30 * 60_000L;
            try {
                for (int n = 0; n < JUDGE_MAX; n++) {
                    Thread.sleep(n == 0 ? 6000 : JUDGE_EVERY_MS);
                    if (tookOver || paintedFinal) return;
                    if (sink.agentPlanSeen) { tookOver = true; return; }
                    if (sink.cancelled.get()) return;
                    Task now = db.getTask(taskId);
                    if (now == null || now.state.terminal()) break;
                    judgeOnce();
                    if (System.currentTimeMillis() > deadline) break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            finishNow();
        }

        /** 任务收尾线程也会调这里：终态已落库时补最后一份步态；仍在跑就什么都不发。 */
        synchronized void finishNow() {
            if (tookOver || paintedFinal || steps.isEmpty()) return;
            Task now = db.getTask(taskId);
            if (now == null || !now.state.terminal()) return;
            paintedFinal = true;
            String outcome = String.valueOf(now.state);
            if (now.state == TaskState.succeeded) {
                // 成功收尾：整条计划按序走完。平台没法逐步确认的，就按「任务已交付」算全部完成——
                // 这一点在界面上标的是近似（approximate=true），不假装每一步都有独立证据。
                done.clear();
                for (int i = 0; i < steps.size(); i++) done.add(i);
                cur = 0;
            }
            paint(true, outcome);
        }

        private void emitFrame(String json) { sink.emit("plan_update", null, json); }

        private synchronized void paint(boolean last, String outcome) {
            ObjectNode root = om.createObjectNode();
            root.put("source", "platform");
            root.put("approximate", true);
            ArrayNode arr = root.putArray("entries");
            boolean failed = last && "failed".equalsIgnoreCase(outcome);
            for (int i = 0; i < steps.size(); i++) {
                ObjectNode e = arr.addObject();
                e.put("content", steps.get(i));
                e.put("status", done.contains(i) ? "completed"
                    : (i + 1 == cur ? (failed ? "failed" : "in_progress") : "pending"));
                e.put("priority", "medium");
            }
            if (last) { root.put("final", true); root.put("outcome", outcome); }
            String s = root.toString();
            if (s.equals(lastPaint)) return;
            lastPaint = s;
            sink.emit("plan_update", null, s);
        }

        /** 一次判断：把「步骤 + 最近真实动作」交给免费网关，只收 done/current 两个字段。 */
        private void judgeOnce() {
            String evidence = evidence();
            if (evidence == null) return;
            StringBuilder sb = new StringBuilder();
            sb.append("你在为一个执行中的任务判断进度。下面是任务步骤与它最近的真实动作（工具调用／写文件／回复片段）。\n")
              .append("判断哪些步骤已经做完、当前正在做第几步。只输出 JSON：{\"done\":[已完成的步骤编号],\"current\":当前步骤编号}。\n")
              .append("编号从 1 开始；没做完的不许写进 done；全部做完 current 填 0；拿不准就输出 {\"done\":[],\"current\":0}。\n\n步骤：\n");
            for (int i = 0; i < steps.size(); i++) sb.append(i + 1).append(". ").append(steps.get(i)).append('\n');
            sb.append("\n最近动作：\n").append(evidence);
            JsonNode j = jsonOf(askFree(taskId + ".planjudge", sb.toString()));
            if (j == null) return;
            boolean changed = false;
            JsonNode dn = j.path("done");
            if (dn.isArray()) {
                for (JsonNode x : dn) {
                    int k = x.asInt(0);
                    if (k >= 1 && k <= steps.size() && done.add(k - 1)) changed = true;
                }
            }
            int c = j.path("current").asInt(0);
            if (c < 0 || c > steps.size()) c = 0;
            if (c >= 1 && done.contains(c - 1)) c = nextPending();   // 「当前」又说已完成＝自相矛盾，按完成算
            if (c != cur) { cur = c; changed = true; }
            if (changed) paint(false, null);
        }

        private int nextPending() {
            for (int i = 0; i < steps.size(); i++) if (!done.contains(i)) return i + 1;
            return 0;
        }

        /**
         * 最近真实动作（不是原始帧）：工具名＋标题、写文件、回复/思考片段、状态行。
         * 从「上次上界往前回看 80 条」而不是只取增量：增量消息行会被原地改写，
         * 只看新行会漏掉刚被补全的那一段。
         */
        private String evidence() {
            List<AgentEvent> evs;
            try { evs = db.eventsAfter(taskId, Math.max(0, seqFloor - 80), 300); }
            catch (Exception e) { return null; }
            if (evs.isEmpty()) return null;
            List<String> lines = new ArrayList<>();
            for (AgentEvent e : evs) {
                seqFloor = Math.max(seqFloor, e.seq());
                String type = e.type() == null ? "" : e.type();
                String line = switch (type) {
                    case "tool_call", "tool_result" -> {
                        String name = e.text() == null ? "" : e.text().strip();
                        String brief = toolTitleOf(e.data());
                        yield "工具 " + name + (brief.isBlank() || brief.equals(name) ? "" : "：" + brief);
                    }
                    case "fs_write" -> "写文件：" + clip(e.text(), 120);
                    case "message" -> "回复：" + clip(e.text(), 120);
                    case "thought" -> "思考：" + clip(e.text(), 120);
                    case "status", "error", "result", "partial_result", "chain", "approval" ->
                        "状态：" + clip(e.text() == null ? type : e.text(), 120);
                    default -> null;
                };
                if (line != null && !line.isBlank()) lines.add(line);
            }
            if (lines.isEmpty()) return null;
            int n = Math.min(lines.size(), 16);
            return String.join("\n", lines.subList(lines.size() - n, lines.size()));
        }

        private String toolTitleOf(String dataJson) {
            if (dataJson == null || dataJson.isBlank()) return "";
            try {
                JsonNode j = om.readTree(dataJson);
                String t = j.path("title").asText("");
                if (t.isBlank()) t = j.path("description").asText("");
                return clip(t.strip(), 90);
            } catch (Exception e) { return ""; }
        }

        private String planPrompt() {
            String q = prompt == null ? "" : prompt.strip();
            if (q.length() > 4000) q = q.substring(0, 4000) + "\n…（这条指令太长，只带了前 4000 字）";
            return "你是任务拆解器。把下面这条指令拆成按真实执行顺序排列的 3 到 8 个步骤。\n"
                + "每步一句中文短句（不超过 24 个字），说「做什么」，不要写工具名、不要换行。\n"
                + "只输出 JSON，形如 {\"steps\":[\"读现有代码\",\"改配置\",\"验证结果\"]}，不要编号、不要解释。\n\n"
                + "指令：\n" + q;
        }

        private List<String> parseSteps(String text) {
            JsonNode j = jsonOf(text);
            if (j == null) return null;
            JsonNode arr = j.path("steps");
            if (!arr.isArray()) arr = j.path("plan");
            if (!arr.isArray()) return null;
            List<String> out = new ArrayList<>();
            for (JsonNode x : arr) {
                String s = tidyStep(x.isTextual() ? x.asText() : x.path("content").asText(""));
                if (!s.isBlank() && !out.contains(s)) out.add(s);
                if (out.size() >= MAX_STEPS) break;
            }
            return out.isEmpty() ? null : out;
        }

        private String tidyStep(String s) {
            if (s == null) return "";
            s = s.strip().replaceFirst("^(第)?\\s*\\d+\\s*[.、)）:：]?\\s*(步)?\\s*", "");
            s = s.replaceAll("^[\"'“”‘’]+|[\"'“”‘’]+$", "");
            return clip(s.strip(), 60);
        }

        private JsonNode jsonOf(String text) {
            if (text == null) return null;
            String s = text.strip();
            int a = s.indexOf('{'), b = s.lastIndexOf('}');
            if (a < 0 || b <= a) return null;
            try { return om.readTree(s.substring(a, b + 1)); }
            catch (Exception e) { return null; }
        }
    }

    /**
     * 删除任务记录（界面「删除」按钮）。执行中的任务先取消再删，避免留下无人认领的子进程。
     * 连带删：events / metrics / approvals / 赛马子任务 / 运行档案目录 / patch 文件。
     * 工作区里 Agent 已经写下的代码**不回滚**——那是用户的工程，不是本工具的记录。
     * @return 删掉的 tasks 行数（含子任务）；0＝任务不存在
     */
    public int deleteTask(String taskId) {
        Task t = db.getTask(taskId);
        if (t == null) return 0;
        if (!t.state.terminal()) {
            cancel(taskId);
            log.info("[{}] 删除前先取消（原状态 {}）", taskId, t.state);
        }
        // 先收工作树再删档案：git 认得的工作树要用 git 收，否则主仓库里留一条死登记
        for (String id : cascadeIdsOf(taskId)) worktrees.removeForDelete(id);
        int n = db.deleteTaskCascade(taskId);
        // 删的是分段时父行可能就此没人收尾（父行自己不跑模型）——见那个方法里的窄口径
        if (n > 0 && t.parentId != null) finalizeParentAfterChildDelete(t.parentId, taskId);
        // 档案目录要按**整个级联**删：赛马子任务与后台汇总各自都建了目录，
        // 只删父任务那一个就是「记录删了、磁盘没瘦」（用户报的正是这个）。
        int dirs = 0;
        for (String id : cascadeIdsOf(taskId)) if (deleteDir(cfg.taskArchive(id))) dirs++;
        if (t.patchFile != null) {
            Path pf = Path.of(t.patchFile);
            // patch 路径来自数据库里的一行，删之前照样过围栏：库里的值不算可信输入
            if (!cfg.insideOwned(pf)) {
                log.warn("[{}] 拒绝删除越围栏的 patch：{}（围栏={}）", taskId, pf, cfg.ownedDirs());
            } else {
                try { java.nio.file.Files.deleteIfExists(pf); }
                catch (Exception e) { log.warn("[{}] patch 删除失败: {}", taskId, e.toString()); }
            }
        }
        log.info("删除任务 {}（连带 {} 行，含赛马子任务；{} 个档案目录已清理；工作区文件未动）", taskId, n, dirs);
        return n;
    }

    /**
     * 一条任务名下所有会落盘的档案名：它自己、它的赛马/串联子任务，以及每个的「.summary」
     * （后台汇总结论走 askFree，档案挂在 "&lt;id&gt;.summary" 上，不在 tasks 表里，只能按命名规则补）。
     * 删除与预演共用这一处——两处各列一遍迟早不一致。
     */
    public List<String> cascadeIdsOf(String taskId) {
        List<String> out = new ArrayList<>();
        out.add(taskId);
        out.add(taskId + ".summary");
        // 平台拆解与步态判断也各有档案（askFree 的 tag 命名规则，见 StepsPlanner）
        out.add(taskId + ".plan");
        out.add(taskId + ".planjudge");
        for (Task c : db.children(taskId)) {
            if (!out.contains(c.id)) {
                out.add(c.id); out.add(c.id + ".summary");
                out.add(c.id + ".plan"); out.add(c.id + ".planjudge");
            }
        }
        return out;
    }

    /** 批量清理：只删终态任务（成功/失败/已取消），执行中与待审批的一律不碰。 */
    public int purgeFinished() {
        List<String> ids = db.taskIdsByState(EnumSet.of(TaskState.succeeded, TaskState.failed, TaskState.cancelled));
        int n = 0;
        for (String id : ids) n += deleteTask(id);
        log.info("批量清理完成：{} 条终态任务及其档案已删除", n);
        return n;
    }

    /**
     * 一键采纳交付物（06 的 W1）：把这条任务生成的 patch 落回它自己的工作目录。
     * 两道门：① confirm=false 只跑 `git apply --check`（预检，一个字都不写）；② confirm=true 才真写。
     * 真写之前还要过路径围栏——patch 里的每个目标路径都必须落在工作目录内且不碰 .git，
     * 因为 patch 正文是模型输出间接产出的东西，不能当成可信输入。
     * 只 apply，不 add、不 commit：之后的处置（要不要提交）仍然是用户的 git。
     */
    public Map<String, Object> applyPatch(String taskId, boolean confirm) {
        Task t = db.getTask(taskId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", taskId);
        if (t == null) return fail(m, "任务不存在: " + taskId);
        if (t.patchFile == null) return fail(m, "这条任务没有交付物 patch（这轮没产出文件改动，或任务失败在跑改动之前）");
        Path patchFile = Path.of(t.patchFile);
        if (!java.nio.file.Files.isRegularFile(patchFile)) return fail(m, "patch 文件已不存在（可能被删除任务或清理时一起删了）: " + patchFile);
        if (t.workdir == null || t.workdir.isBlank()) return fail(m, "这条任务没有工作目录，无处可落");
        String wd = com.agenthub.core.PathKey.of(t.workdir, cfg.root);
        if (!java.nio.file.Files.isDirectory(Path.of(wd))) return fail(m, "工作目录已不存在: " + wd);
        // 快照（审查修复）：围栏、预检、落地全程用同一份定格的 patch——并发重跑重写 <taskId>.diff
        // 时不会出现「验证的是 A 版、落地的可能是 B 版」的 TOCTOU。
        Path patch;
        try { patch = snapshotPatch(taskId, "apply", patchFile); }
        catch (Exception e) { return fail(m, "patch 快照失败：" + e.getMessage()); }
        try {
        // git apply 不要求工作目录自己就是仓库（实测：装着子仓库的容器目录、纯文本目录都落得下去），
        // 它要求的是目标路径别越出当前目录——那条围栏在下面逐条路径过，比"是不是仓库"这个门槛管用。
        m.put("workdir", wd);
        m.put("patch", patch.toString());
        m.put("branch", Git.branch(wd));
        Git.Scan scan = Git.scan(wd, Git.REPO_CAP);
        // 每个仓库问一次分支都要起一次 git，串行就是仓库数乘以一次进程启动；并行按索引跑、仍按遭遇顺序收集
        List<Git.Root> rs = scan.roots();
        List<Map<String, Object>> repos = java.util.stream.IntStream.range(0, rs.size()).parallel()
            .mapToObj(i -> {
                Git.Root r = rs.get(i);
                Map<String, Object> ri = new LinkedHashMap<>();
                ri.put("rel", r.display());
                ri.put("kind", r.kind() == Git.Kind.GIT ? "git" : "svn");
                ri.put("label", r.label());
                ri.put("branch", r.kind() == Git.Kind.GIT ? Git.branch(r.path()) : null);
                return ri;
            }).collect(java.util.stream.Collectors.toList());
        m.put("repos", repos);
        // patch 里路径的落脚点：工作目录自己在仓库里面时，diff 记的是仓库根口径的路径，
        // 那就得在仓库根落地（实测：在子目录里 apply 那种路径找不到文件）
        String applyAt = scan.applyDirOr(wd);
        m.put("applyDir", applyAt);
        if (!applyAt.equals(wd)) m.put("applyDirNote", "这份交付物的路径按仓库根记（" + applyAt
            + "），落地也在那里，不在工作目录 " + wd + " 下面。");
        // 隔离跑出来的 patch 基线是那次检出时的 HEAD，不含你工作区里未提交的改动——预检失败时这句话就是原因
        if (t.runDir != null) m.put("isolated", true);

        List<Target> targets = patchTargets(patch, applyAt, wd);
        List<String> outside = targets.stream().filter(x -> !x.inside()).map(Target::rel).toList();
        if (!outside.isEmpty()) {
            m.put("ok", false);
            m.put("stage", "fenced");
            return fail(m, "patch 里有越界、碰 .git 或落到任务工作目录之外的目标路径，已拒绝落地: "
                + String.join("、", outside));
        }
        m.put("files", targets.stream().map(Target::rel).toList());

        Git.ApplyResult chk = Git.checkApply(applyAt, patch);
        m.put("check", Map.of("ok", chk.ok(), "exit", chk.exit(),
            "out", trimOut(chk.out()), "err", trimOut(chk.err())));
        if (!chk.ok()) {
            m.put("ok", false);
            m.put("stage", "check");
            m.put("error", "预检没通过（工作区一个字都没改）：" + oneLine(chk.err()));
            if (t.runDir != null) m.put("note", "这条任务是在独立工作树里跑的（" + t.runDir + "，跑完已回收）："
                + "它看到的基线是你那次任务时的 HEAD，不含你工作区里的未提交改动——对不上就是预检失败的首要原因。");
            m.put("errorKind", "apply_failed");
            m.put("errorTitle", Errors.byKind("apply_failed").title());
            m.put("advice", Errors.byKind("apply_failed").advice());
            log.warn("[{}] patch 预检失败: {}", taskId, oneLine(chk.err()));
            return m;
        }
        if (!confirm) {
            m.put("ok", true);
            m.put("stage", "precheck");
            m.put("message", "预检通过：这份交付物现在能干净落地（工作区还没被改动）。要真的写入请再点一次「确认落地」。");
            return m;
        }
        Git.ApplyResult ap = Git.apply(applyAt, patch);
        m.put("apply", Map.of("ok", ap.ok(), "exit", ap.exit(),
            "out", trimOut(ap.out()), "err", trimOut(ap.err())));
        m.put("ok", ap.ok());
        m.put("stage", "applied");
        if (!ap.ok()) {
            m.put("error", "git apply 失败（git 是原子的，所以工作区仍是原样）：" + oneLine(ap.err()));
            m.put("errorKind", "apply_failed");
            m.put("errorTitle", Errors.byKind("apply_failed").title());
            m.put("advice", Errors.byKind("apply_failed").advice());
            db.appendEvent(taskId, "apply_failed", oneLine(ap.err()), omString(Map.of("stage", "apply", "exit", ap.exit())));
            log.warn("[{}] patch 落地失败: {}", taskId, oneLine(ap.err()));
            return m;
        }
        List<String> now = Git.changedFiles(scan.roots());
        try {
            db.appendEvent(taskId, "applied", "已把交付物落进 " + applyAt + "（git apply，未 add、未 commit）",
                omString(Map.of("files", m.getOrDefault("files", List.of()), "changedNow", now.size())));
        } catch (Exception e) {
            // 盘上已经落了，事件落库失败不能再把「已生效的落地」报成失败（审查修复）
            m.put("eventNote", "落地已生效，但结果事件没写进任务时间线：" + e.getMessage());
            log.warn("[{}] 落地事件落库失败: {}", taskId, e.toString());
        }
        m.put("changedFiles", now);
        log.info("[{}] 交付物已落地：{}（{} 个文件）", taskId, applyAt, ((List<?>) m.getOrDefault("files", List.of())).size());
        return m;
        } finally {
            try { Files.deleteIfExists(patch); } catch (Exception ignore) { }
        }
    }

    /**
     * 整轮回退（第六十五批，借鉴 Cursor/Windsurf 的 Checkpoints，用户点单）：把这一轮交付物 patch
     * <b>反向应用</b>（git apply --reverse），把这一轮落在盘上的全部改动一次性撤回。
     *
     * <p>边界与口径（第六十六批审查修正，以这里为准）：
     * <ul>
     * <li><b>已纳管文件回到「已提交基线」</b>——不是「本轮开始前」：patch 用 git diff HEAD 生成，
     *     用户本轮之前就有的未提交改动也在 patch 里，回退会把它们一起退回 HEAD。预演与确认提示都按这个口径说。</li>
     * <li><b>未纳管文件删除前先留底</b>：未纳管文件没有版本历史，反向应用会整文件删除——
     *     确认后、动手前，把全部涉及文件备份到任务档案 revert-backup/（保留相对结构，总量上限 50MB），
     *     误删也能从那里找回。</li>
     * <li>预演/确认两道门 + 路径围栏与 {@link #applyPatch} 同一套；只退盘，不碰版本库历史。</li>
     * </ul>
     */
    public Map<String, Object> revertPatch(String taskId, boolean confirm) {
        Task t = db.getTask(taskId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("taskId", taskId);
        m.put("revert", true);
        if (t == null) return fail(m, "任务不存在: " + taskId);
        if (t.patchFile == null) return fail(m, "这条任务没有交付物 patch（这轮没产出文件改动，或任务失败在跑改动之前），没有可回退的东西");
        Path patchFile = Path.of(t.patchFile);
        if (!java.nio.file.Files.isRegularFile(patchFile)) return fail(m, "patch 文件已不存在（可能被删除任务或清理时一起删了）: " + patchFile);
        if (t.workdir == null || t.workdir.isBlank()) return fail(m, "这条任务没有工作目录，无处可退");
        String wd = com.agenthub.core.PathKey.of(t.workdir, cfg.root);
        if (!java.nio.file.Files.isDirectory(Path.of(wd))) return fail(m, "工作目录已不存在: " + wd);
        m.put("workdir", wd);
        // 快照（审查修复）：预演/执行各自把 patch 字节定格一份，围栏、预检、回退全用这一份——
        // 并发重跑重写 <taskId>.diff 时，验证与落地不会用两个版本（TOCTOU）。
        Path patch;
        try { patch = snapshotPatch(taskId, "revert", patchFile); }
        catch (Exception e) { return fail(m, "patch 快照失败：" + e.getMessage()); }
        try {
            m.put("workdir", wd);
            m.put("patch", patch.toString());
            Git.Scan scan = Git.scan(wd, Git.REPO_CAP);
            String applyAt = scan.applyDirOr(wd);
            m.put("applyDir", applyAt);
            if (!applyAt.equals(wd)) m.put("applyDirNote", "这份交付物的路径按仓库根记（" + applyAt
                + "），回退也在那里做，不在工作目录 " + wd + " 下面。");
            List<Target> targets = patchTargets(patch, applyAt, wd);
            List<String> outside = targets.stream().filter(x -> !x.inside()).map(Target::rel).toList();
            if (!outside.isEmpty()) {
                m.put("ok", false);
                m.put("stage", "fenced");
                return fail(m, "patch 里有越界、碰 .git 或落到任务工作目录之外的目标路径，已拒绝回退: "
                    + String.join("、", outside));
            }
            m.put("files", targets.stream().map(Target::rel).toList());

            Git.ApplyResult chk = Git.checkApplyReverse(applyAt, patch);
            m.put("check", Map.of("ok", chk.ok(), "exit", chk.exit(),
                "out", trimOut(chk.out()), "err", trimOut(chk.err())));
            if (!chk.ok()) {
                m.put("ok", false);
                m.put("stage", "check");
                m.put("error", "回退预检没通过（工作区一个字都没改）：反向应用对不上现在的盘。最常见的两种原因："
                    + "①这一轮之后这些文件又被（你/别的轮/IDE）改过；②这一轮的改动已经提交过（提交后盘上已是提交后的样子）。"
                    + "逐条原因：" + oneLine(chk.err()));
                Errors.Classified c = Errors.byKind("apply_failed");
                m.put("errorKind", c.kind());
                m.put("errorTitle", "整轮回退预检失败");
                m.put("advice", c.advice());
                log.warn("[{}] 整轮回退预检失败: {}", taskId, oneLine(chk.err()));
                return m;
            }
            if (!confirm) {
                m.put("ok", true);
                m.put("stage", "precheck");
                m.put("message", "回退预演通过：这一轮的 " + targets.size()
                    + " 个文件现在能干净退回（工作区还没被改动）。确认后平台会先把涉及文件备份到任务档案，"
                    + "再执行 git apply --reverse：已纳管文件回到已提交基线，未纳管文件删除（删除前已留底）。");
                return m;
            }
            // 未纳管文件备份（审查修复）：未纳管文件没有版本历史，反向应用整文件删除——
            // 全部涉及文件（含已纳管的，一起兜底）留底到任务档案，误删也能找回。50MB 总量上限。
            // 这里必须 fail closed：任何一份留底没做成，就不能动盘；以前只记 backupSkip 然后照样回退，
            // 结果是「提示里说没备份，文件却已经被删了」。
            final long BACKUP_CAP = 50L << 20;
            java.nio.file.Path backupRoot;
            try {
                java.nio.file.Path archive = cfg.taskArchive(taskId);
                Files.createDirectories(archive);
                // 每次回退一个独立目录，不覆盖上一次的回退底稿。
                backupRoot = Files.createTempDirectory(archive, "revert-backup-");
            } catch (Exception e) {
                return fail(m, "回退前留底失败（没有改动工作区）：建不了备份目录：" + e.getMessage());
            }
            m.put("backupDir", backupRoot.toString());
            List<Target> toBackup = new ArrayList<>();
            long total = 0;
            for (Target tg : targets) {
                java.nio.file.Path src = Path.of(applyAt).resolve(tg.rel()).normalize();
                if (!Files.isRegularFile(src)) continue;      // 删除段：盘上本来就没有，无内容可留底
                try {
                    long sz = Files.size(src);
                    if (total + sz > BACKUP_CAP) {
                        return fail(m, "回退前留底失败（没有改动工作区）：涉及文件总量超过 50MB 上限，"
                            + "已停在 " + tg.rel() + "。请先手动备份这些文件再回退。");
                    }
                    total += sz;
                    toBackup.add(tg);
                } catch (Exception e) {
                    return fail(m, "回退前留底失败（没有改动工作区）：读不了 " + tg.rel() + "：" + e.getMessage());
                }
            }
            List<String> backed = new ArrayList<>();
            for (Target tg : toBackup) {
                java.nio.file.Path src = Path.of(applyAt).resolve(tg.rel()).normalize();
                java.nio.file.Path dst = backupRoot.resolve(tg.rel()).normalize();
                try {
                    if (!dst.startsWith(backupRoot)) throw new java.io.IOException("备份落点越界：" + dst);
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst);
                    backed.add(tg.rel());
                } catch (Exception e) {
                    return fail(m, "回退前留底失败（没有改动工作区）：" + tg.rel() + " 没备份成：" + e.getMessage());
                }
            }
            m.put("backedCount", backed.size());

            Git.ApplyResult ap = Git.applyReverse(applyAt, patch);
            m.put("apply", Map.of("ok", ap.ok(), "exit", ap.exit(),
                "out", trimOut(ap.out()), "err", trimOut(ap.err())));
            m.put("ok", ap.ok());
            m.put("stage", "reverted");
            if (!ap.ok()) {
                m.put("error", "git apply --reverse 失败（git 是原子的，所以工作区仍是原样）：" + oneLine(ap.err()));
                m.put("errorKind", "apply_failed");
                m.put("errorTitle", "整轮回退失败");
                log.warn("[{}] 整轮回退失败: {}", taskId, oneLine(ap.err()));
                return m;
            }
            List<String> now = Git.changedFiles(scan.roots());
            try {
                db.appendEvent(taskId, "reverted", "已整轮回退 " + applyAt + "（git apply --reverse）",
                    omString(Map.of("files", m.getOrDefault("files", List.of()), "changedNow", now.size())));
            } catch (Exception e) {
                // 盘上已经退了，事件落库失败不能再把「已生效的回退」报成失败（审查修复）
                m.put("eventNote", "回退已生效，但结果事件没写进任务时间线：" + e.getMessage());
                log.warn("[{}] 回退事件落库失败: {}", taskId, e.toString());
            }
            m.put("changedFiles", now);
            log.info("[{}] 整轮回退完成：{}（{} 个文件，备份 {} 个）", taskId, applyAt, targets.size(), backed.size());
            return m;
        } finally {
            try { Files.deleteIfExists(patch); } catch (Exception ignore) { }
        }
    }

    /** patch 快照（审查修复）：把 patch 原文件定格一份到数据目录 tmp/ 下，围栏、预检、落地/回退
     *  全程用这一份——否则并发重跑重写同一个 &lt;taskId&gt;.diff 时，验证的是 A 版、落地的可能是 B 版。 */
    private Path snapshotPatch(String taskId, String tag, Path src) throws Exception {
        Path dir = cfg.dataDir.resolve("tmp");
        Files.createDirectories(dir);
        // 每次快照一个新文件名：同一任务并发跑 apply/revert（或用户连点两次）时，
        // 固定 <taskId>.<tag>.patch 会互相覆盖，最后落地用的可能是另一条线程的快照。
        Path dst = Files.createTempFile(dir, taskId + "." + tag + "-", ".patch");
        Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return dst;
    }

    /** 预检与落地共用的失败返回：除了 ok=false，一定再配一份分类（errorKind / errorTitle / advice）。
     *  界面不许自己猜原因——猜出来的中文提示和真因不一样，用户就照着错的提示去改环境。 */
    private Map<String, Object> fail(Map<String, Object> m, String why) {
        m.put("ok", false);
        m.put("error", why);
        Errors.Classified c = Errors.classify(why);
        m.put("errorKind", c.kind());
        m.put("errorTitle", c.title());
        m.put("advice", c.advice());
        return m;
    }

    /** git 的报错压成一行放进事件文本（换行全折掉），超 600 字截断加省略号。
     *  完整正文在运行档案里，这一行的职责是「时间线上看得见」，不是给人读全文；
     *  git 没输出也要写一句「(git 没有输出)」——空字符串在界面上会被读成「没执行这条命令」。 */
    private static String oneLine(String s) {
        if (s == null || s.isBlank()) return "(git 没有输出)";
        String x = s.replaceAll("\r?\n+", " ").trim();
        return x.length() > 600 ? x.substring(0, 600) + "…" : x;
    }

    /** 命令输出上界面的上限：超 4000 字裁掉并补一句「…(截断)」。
     *  裁剪必须留痕——不留这行，读者会以为 git 真的只说了这么多。全文在事件对应的档案文件里。 */
    private static String trimOut(String s) {
        if (s == null) return "";
        return s.length() > 4000 ? s.substring(0, 4000) + "\n…(截断)" : s;
    }

    /** patch 里的一个改动目标：inside=false 表示路径围栏不放（越界或碰 .git）。 */
    private record Target(String rel, boolean inside) {}

    /**
     * 从 patch 里抽出每个改动的目标文件，并用路径围栏验一遍。
     * 目标取自 diff 头（`--- a/x` / `+++ b/x` / 新文件的 `GIT NEW FILE:` / `diff --git a/x b/y`），
     * 因为 patch 是文本，谁都能手写一条把 ../../ 塞进去。
     */
    private List<Target> patchTargets(Path patch, String applyAt, String taskWd) {
        List<Target> out = new ArrayList<>();
        try {
            for (String line : java.nio.file.Files.readAllLines(patch, java.nio.charset.StandardCharsets.UTF_8)) {
                String rel = null;
                if (line.startsWith("GIT NEW FILE:")) rel = line.substring("GIT NEW FILE:".length()).trim();
                else if (line.startsWith("diff --git ")) {
                    // 带空格的路名 git 在这一行里不加引号，所以不能按空白切；取 " b/" 之后的那半，
                    // 否则 "b/my file.txt" 会被切成 "b/my"，围栏里多出一条根本不存在的目标。
                    String spec = line.substring("diff --git ".length()).trim();
                    int sp = spec.indexOf(" b/");
                    rel = stripPrefix(unquote(sp > 0 ? spec.substring(sp + 3) : spec));
                } else if (line.startsWith("+++ ") || line.startsWith("--- ")) {
                    String v = line.substring(4).trim();
                    if (!v.equals("/dev/null")) rel = stripPrefix(unquote(v));
                }
                if (rel == null || rel.isBlank() || rel.equals("null")) continue;
                final String key = rel.replace('\\', '/');
                if (out.stream().anyMatch(x -> x.rel().equals(key))) continue;
                boolean ok;
                try {
                    // 两道围栏都要过：① 相对 patch 实际落地目录不越界；② 落点仍在任务选定的工作目录内。
                    // applyAt 可能是仓库根（比工作目录高一层），只按它验会放行工作目录之外的仓库文件。
                    com.agenthub.core.PathKey.inside(applyAt, key);
                    Path actual = Path.of(applyAt).resolve(key).normalize();
                    com.agenthub.core.PathKey.inside(taskWd, actual.toString());
                    String norm = key.toLowerCase(java.util.Locale.ROOT);
                    ok = !(norm.equals(".git") || norm.startsWith(".git/") || norm.contains("/.git/") || norm.endsWith("/.git"));
                } catch (Exception e) {
                    ok = false;
                }
                out.add(new Target(key, ok));
            }
        } catch (Exception e) {
            log.warn("读取 patch 失败 {}: {}", patch, e.toString());
        }
        return out;
    }

    /** diff 头里的 a/ b/ 前缀只是 git 的记法，去掉才是工作区里的真路径。
     *  不带这两个前缀的原样返回，不猜——svn 的 patch 就没有前缀，硬剥会吃掉文件名头两个字符。 */
    private static String stripPrefix(String p) {
        if (p.startsWith("a/") || p.startsWith("b/")) return p.substring(2);
        return p;
    }

    /** git 给特殊字符加的双引号剥掉；没引号原样返回。 */
    private static String unquote(String p) {
        if (p.length() >= 2 && p.startsWith("\"") && p.endsWith("\"")) return p.substring(1, p.length() - 1);
        return p;
    }

    /** @return 真的删掉了东西才 true——越围栏与「本来就不存在」都算 false，调用方要能分开这两种。 */
    private boolean deleteDir(Path dir) {
        if (dir == null || !java.nio.file.Files.exists(dir)) return false;
        // 只删本工具自己建的档案目录，且必须在 owned 目录之下——路径围栏，防止把用户工程删了
        if (!cfg.insideOwned(dir)) {
            log.warn("拒绝删除档案目录（不在平台目录围栏内）：{}（围栏={}）", dir, cfg.ownedDirs());
            return false;
        }
        try (var s = java.nio.file.Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { java.nio.file.Files.delete(p); } catch (Exception ignore) { }
            });
        } catch (Exception e) { log.warn("档案目录删除失败 {}: {}", dir, e.toString()); }
        return true;
    }

    /**
     * 用户点取消：先置 sink 的 cancelled 标志（正在收流的线程下一个事件就看到它），再收掉这条任务
     * 登记的<b>整棵进程树</b>（{@link AgentAdapter#killTree}），最后才改状态。
     * <p>为什么是「整棵树」而不是 {@code Process.destroy()}：Windows 上 .cmd 启动器由 cmd.exe 包一层，
     * 真在跑协议的子孙才握着标准输出；只杀包装层时读流线程等不到 EOF，任务永远停在「执行中」，
     * 用户连点几次取消一次回应都没有（2026-10-25 实测 codex-openai 一轮：432 156 毫秒后才自己收口）。
     * <p>已经起跑的任务这里不写终态——由工作线程收尾（它要把半段正文救回来落 cancelled，
     * 见 runTask 里的 salvagePartial）；抢着写会把真实结果盖成「用户取消」，断点也就没了。
     * 只有还没起跑的（queued / routed / draft）才直接落 cancelled。
     * <p>父任务被取消时连带取消全部子任务；子任务被取消不动父任务（父任务自己会汇总收尾）。
     * 唯一例外是 {@link #finalizeOrphanCancel}：这一行底下既没有工作线程也没有存活进程、子任务又都
     * 已终态时，没人会替它写终态，就地落 cancelled——否则「执行中」是一行永远点不掉的死字。
     */
    public boolean cancel(String taskId) {
        Task t = db.getTask(taskId);
        if (t == null || t.state.terminal()) return false;
        Sink s = liveSinks.get(taskId);
        if (s != null) s.cancelled.set(true);
        String reaped = AgentAdapter.cancelAll(taskId);
        if (reaped != null) log.info("[{}] 取消：进程/后台任务回收——{}", taskId, reaped);
        boolean notStarted = t.state == TaskState.queued || t.state == TaskState.routed
            || t.state == TaskState.draft;
        if (notStarted) setStatus(taskId, TaskState.cancelled, null, "用户取消");
        List<Task> kids = t.parentId == null ? db.children(taskId) : List.of();
        for (Task c : kids) cancel(c.id);
        if (!notStarted && s == null && reaped == null) finalizeOrphanCancel(taskId, kids,
            kids.isEmpty()
                ? "用户取消（这一行没有正在执行的工作线程，多半是服务重启前留下的「执行中」，已就地落终态）"
                : "用户取消（各分段已各自收尾，详见下面的分段行；父行按已取消落终态，不再等一个不会来的汇总）");
        return true;
    }

    /**
     * 取消落在一个「底下再没有活的东西」的非终态行上时替它收尾。
     * <p>这种行只可能是：服务重启前留下的「执行中」（工作线程跟旧进程一起没了）、或父行自己不跑模型
     * 而汇总它的子任务又全都终态了（子任务是在别的轮次里收的口）。它没有 sink、没有登记进程，
     * 于是取消走到这里就断档——界面上一切照旧，用户以为按钮坏了。
     * <p>这里不叫现成的汇总器（{@code maybeAggregateParent} 会现场跑一次网关，几十秒）：
     * 取消必须立刻有回应，各分段的状态与产出本来就各自在库里，父行只需要老实写「已取消」并指一句人话。
     * <p>结果列传 null：{@code updateTaskState} 对 result 取 COALESCE，上一轮已经并好的正文不会被这句取消抹掉。
     */
    private void finalizeOrphanCancel(String taskId, List<Task> kids, String why) {
        Task now = db.getTask(taskId);
        if (now == null || now.state.terminal()) return;
        setStatus(taskId, TaskState.cancelled, null, why);
        db.appendEvent(taskId, "status",
            "取消时这一行下面已无存活线程/进程（原状态 " + now.state + "），就地落终态", null);
        log.info("[{}] 取消孤儿行：原状态={} 子任务={} 个", taskId, now.state, kids.size());
    }

    /**
     * 删掉一个分段之后替父行收尾：父行自己不跑模型，它的终态原本挂在「最后一段工作线程收尾时汇总」上；
     * 那一段被删了（或它本来就是重启留下的孤儿），父行就永远停在「执行中」。
     * <p>窄口径：只在父行和它名下所有分段<b>都不再有活着的线程/进程</b>时才动手。还有兄弟在跑就收手——
     * 那一条收尾时会自己把父行带走，这里抢着写等于把一次正常执行盖成「已取消」。
     */
    private void finalizeParentAfterChildDelete(String parentId, String deletedId) {
        Task p = db.getTask(parentId);
        if (p == null || p.state.terminal()) return;
        List<Task> rest = db.children(parentId);
        boolean anythingLive = isLive(parentId) || rest.stream().anyMatch(c -> isLive(c.id));
        if (anythingLive) return;
        for (Task c : rest) if (!c.state.terminal()) cancel(c.id);
        Task now = db.getTask(parentId);
        if (now == null || now.state.terminal()) return;
        finalizeOrphanCancel(parentId, db.children(parentId),
            "分段 " + deletedId + " 已被删除，父行再没有可汇总的分段，按已取消落终态（其余分段与产出原样保留）");
        log.info("[{}] 分段 {} 被删后父行无人汇总，已就地收尾", parentId, deletedId);
    }

    /** 这一行名下还有没有「会替自己写终态」的东西：在跑的工作线程，或还没收掉的子进程。 */
    private boolean isLive(String taskId) {
        return liveSinks.containsKey(taskId) || AgentAdapter.RUNNING.containsKey(taskId);
    }

    /** 取最里层 cause 的消息：Spring、IOException 会把真因裹两三层面，最外层永远是 "failed to start"
     *  这种没用的话。截到 500 字；最里层连消息都没有就用类名兜底——绝不回空串，
     *  空串会让界面的错误行变成一片空白，用户以为没报错。 */
    public static String rootMsg(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String m = c.getMessage();
        return m == null ? c.getClass().getSimpleName() : m.substring(0, Math.min(500, m.length()));
    }

    /** 事件接收器：message/thought 增量聚合，usage/result 解析入字段，指标累计在本任务上。 */
    final class Sink implements AgentAdapter.EventSink {
        final String taskId;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final StringBuilder buf = new StringBuilder();
        final Map<String, Long> metrics = new ConcurrentHashMap<>();
        final AtomicLong eventCount = new AtomicLong();
        long openSeq;
        long runStartMs;
        String openType;
        long lastFlush;
        volatile String resultText, resultPatch;
        /**
         * 这一轮的完整 assistant 正文（各通道都往这里并）。
         * 为什么要有它：界面要边跑边看，message 增量每满 160 字符或 400ms 就落一条事件，
         * 一次长回答会被切成十几段，中间还夹着思考和工具调用。以前 result 兜底取的是「最后一次 flush
         * 的那一段」，ACP 又只认这个兜底值——实测几百字的回答在会话气泡里只剩 44 个字。
         * 现在按段拼回来：连着 flush 的消息段直接相接（它们是同一段被切断的），
         * 只要中间出现过非正文事件（thought / tool_call / status / approval…）就插一个空行，
         * 保住模型原本的分段，不会把两段黏成一句读不通的话。
         */
        final StringBuilder turnText = new StringBuilder();
        boolean gapSinceMessage;
        volatile int filesChanged;
        double cost; long tokIn, tokOut, tokCache;
        /** 这次真正用的模型名：各通道把它写在 usage / 通道就绪 / model_set 事件的结构化数据里，这里只读不改写。 */
        volatile String modelUsed;
        /** 通道这次到底有没有回报缓存命中字段。没有＝null（未采集），有但为 0＝真的没命中，两者不能混成一个数。 */
        volatile boolean cacheReported;
        /**
         * 这一轮有没有收到过 usage 帧。<b>这是 token 三态的关键</b>：
         * ACP 那几家（实测 opencode / codebuddy / cursor）一个 usage 帧都不发，Sink 里的 tokIn 就一直是默认 0，
         * 以前直接落库，界面读出来是「输入 token 0」——用户以为跑了个免费模型，其实是根本没采到。
         * 没收到过就该落 NULL 让界面写「未采集」；收到了但报 0（实测 qoder-cli 的免费档每一帧
         * input/output/cache 全报 0，t-c9334f53 的 28 帧如此）才是真的 0。
         */
        volatile boolean usageReported;
        /** 有的通道不给 token 数、只给上下文占用比例（qodercli 的 usage.context_usage_ratio，实测 0.0475）。原样留着，不换算。 */
        volatile double contextRatio;
        volatile boolean contextRatioReported;
        /** 工具流水：工具名 → [发起次数, 成功回执, 失败回执]。 */
        final Map<String, long[]> toolStats = new ConcurrentHashMap<>();
        volatile long toolCalls, toolOk, toolFail;
        /**
         * 这一轮不是被用户点掉的，而是被平台按规则中止的原因（approval_expired＝审批没人处置，
         * agent_cancelled＝Agent 自己在回包里报 stopReason=cancelled）。
         * 界面必须能分清「我点了取消」「审批没人应答」「它自己收了这一轮」——三者都记成「已取消」
         * 会让人以为自己误操作，实测发生过两回：用户问「我没有取消啊，为什么停了」。
         */
        volatile String abortReason;
        /**
         * 这一轮的通道自己回传过计划（ACP 的 plan_update，不带 source=platform）。
         * 平台拆解器据此让位：它按真实动作猜出来的步态不该盖掉通道自己给的那份计划。
         */
        volatile boolean agentPlanSeen;
        /**
         * 这一轮替 Agent 代收了几道问卷题（0＝没收）。收尾文案靠它把「在等你作答」
         * 与「它自己无声无息收了口」分开——两者回包长得一模一样（stopReason=cancelled）。
         */
        volatile int relayedQuestions;
        /**
         * 此刻正挂在审批中心等人处置的那一步是什么（处置完或没人应答时被写死在这里）。
         * 「审批超时中止」只说没人处置，不说等的是哪一步——用户看了只能满处找；
         * 带上这一句才知道去审批中心点哪一枚（带图问 codebuddy 时卡的就是「允许它看这张图」）。
         */
        volatile String pendingApproval;
        /** 同一次工具调用会连着来好几帧（pending／in_progress／failed），题目只在第一次挂卷。 */
        final Set<String> relaySeen = ConcurrentHashMap.newKeySet();

        Sink(String taskId) { this.taskId = taskId; }

        /**
         * 从一帧工具事件里认问卷。按形状认（{@code rawInput.questions[]} 是数组且非空），
         * 不硬编某一家 CLI 的工具名——各家把它叫 question／AskUserQuestion／elicit 都行，
         * 只要题目真发过来了就收；只给了工具名没给题目的收不了，也不替它编。
         */
        private void relayToolQuestion(String dataJson) {
            JsonNode u;
            try {
                u = om.readTree(dataJson);
            } catch (Exception ignore) {
                return;   // 一帧读不懂不能打断收流
            }
            JsonNode qs = u.path("rawInput").path("questions");
            if (!qs.isArray() || qs.isEmpty()) return;
            String id = u.path("toolCallId").asText("");
            if (!relaySeen.add(id.isEmpty() ? "frame:" + dataJson.hashCode() : id)) return;
            Thread.ofVirtual().name("relay-q-" + taskId).start(() -> {
                try {
                    relayQuestions(this, taskId, u);
                } catch (Exception e) {
                    log.warn("[{}] 代收问卷的线程异常退出：{}", taskId, e.toString());
                }
            });
        }

        /** 先到先记：审批超时那一条一定比「它自报 cancelled」早发生，不能被后者的收尾覆盖掉。 */
        @Override
        public void markAbort(String reason) {
            if (this.abortReason == null) this.abortReason = reason;
        }

        @Override
        public boolean aborted() { return abortReason != null; }

        /**
         * 记下/抹掉「现在等人处置的是哪一步」。传 null 就是这一步已经有结局（放行、拒绝、或答完），
         * 别让上一条挂在文案里——文案要说的是此刻还在等的那一条。
         * 由适配器在 approvals().request() 前后各调一次；收尾时 {@code finishAborted} 只读，不改。
         */
        public void notePendingApproval(String title) { this.pendingApproval = title; }

        /**
         * 通道发来一个完整事件：先把缓冲里压着的半段正文落库（顺序不能反），再解析 usage／实际模型，
         * 然后写数据库并镜像进运行档案，返回这条事件的序号——续跑要拿它当游标，别改成 void。
         * usage 解析失败静默跳过：用量是加分项，一条畸形 JSON 不能中断整轮收流。
         * result 帧的正文用整轮文本裁（AgentAdapter.chooseResult）：ACP 根本没有 result 帧，
         * 那帧只是正文的尾巴，事件行、档案和 tasks.result 必须同一个口径，
         * 否则时间线显示几十个字、会话气泡却是全文。
         *
         * <p>方法带 {@code synchronized}：代收问卷那条虚拟线程可能在读帧线程还在收流时就插事件进来
         * （用户手快，问题帧刚到就答完）。{@code buf}/{@code openSeq}/{@code turnText} 都不是线程安全的，
         * 两个线程同时动会把正文截断错位。锁序永远是「先这把锁→再 SQLite 写锁」，反向没有调用，不会绕环。
         */
        @Override
        public synchronized long emit(String type, String text, String dataJson) {
            eventCount.incrementAndGet();
            // 缓冲里可能还压着半段正文：任何非增量的事件先到这一步都先把它落进整轮文本，
            // 否则「先到的半段」会被挤到后写的段落后面去，拼出来的顺序就反了。
            flushBuf();
            if ("message".equals(type)) appendTurn(text); else markGap();
            if ("usage".equals(type) && dataJson != null) {
                try {
                    var n = om.readTree(dataJson);
                    tokIn = n.path("input_tokens").asLong(tokIn);
                    tokOut = n.path("output_tokens").asLong(tokOut);
                    tokCache = n.path("cache_read_tokens").asLong(tokCache);
                    cost = n.path("cost_usd").asDouble(cost);
                    // 「通道报了 0」和「通道压根没报这一项」是两回事，只有前者才允许落一个 0
                    if (n.has("cache_read_tokens")) cacheReported = true;
                    usageReported = true;
                    if (n.path("context_usage_ratio").isNumber()) {
                        contextRatio = n.path("context_usage_ratio").asDouble();
                        contextRatioReported = true;
                    }
                } catch (Exception ignore) {}
            }
            // 这次真用了哪个模型：CLI 写在通道就绪帧里，ACP 写在 model_set 的回读里，网关写在 usage 里。
            // 点名（t.model）和实际执行的不一定是一个——组名派发会抽中别的模型，所以这一列记的是实际值。
            if (("usage".equals(type) || "channel_ready".equals(type) || "model_set".equals(type))
                && dataJson != null && modelUsed == null) {
                try {
                    String mm = om.readTree(dataJson).path("model").asText("");
                    if (!mm.isBlank()) modelUsed = mm;
                } catch (Exception ignore) {}
            }
            String evText = text;
            if ("result".equals(type)) {
                // 通道这帧可能只是整轮正文的尾巴（ACP 压根没有 result 帧）。事件行、运行档案和
                // tasks.result 必须同一个口径，否则时间线里那行显示几十个字，会话气泡却是全文。
                // 上面已经把缓冲里的最后一段并进整轮正文了，这里直接拿它裁。
                evText = AgentAdapter.chooseResult(text, fullTurn());
            }
            // tool_call/tool_result 的 data 是通道原包（可能带整个文件内容/diff，实测单条 1.5MB）。
            // 界面的「原始」折叠最多显示 4000 字，库里留 16KB 已足够排查；再大只会在 DB、SSE、
            // 前端 JSON.parse 三处重复放大（原来 events 表 256MB，其中 tool_result 占 200MB）。
            String evData = dataJson;
            if (evData != null && evData.length() > EV_DATA_MAX && type.startsWith("tool_")) {
                evData = evData.substring(0, EV_DATA_MAX) + "…[已截断 原 " + evData.length() + " 字符]";
            }
            long seq = db.appendEvent(taskId, type, evText, evData);
            TaskArchive ar = archives.get(taskId);
            if (ar != null) ar.event(type, evText, evData);
            // 这一支只在轮次收口之后才走到：档案对象跟着那一轮一起收走了，而代收问卷的答复行偏偏是这时写的
            // （问题帧一到这一轮就结束，用户往往几十秒后才点）。以前这种行只进库，事后翻 events.jsonl
            // 看不到用户答了什么——档案缺一段比界面多一行更难查，所以就地补一行，写完立刻关句柄。
            else TaskArchive.lateEvent(cfg.taskArchive(taskId), cfg.verbose, type, evText, evData);
            // 外部 Agent 的问卷只可能从这一条路进来（帧里 rawInput.questions[]）。
            // 收到就另起一条虚拟线程去逐题代收——绝不能在本线程等用户：那是 ACP 的读帧线程，
            // 一卡住整条流都不再被读，后面正文与收尾帧全丢，界面会停在「执行中」不动。
            // 通道自己回传的计划（ACP plan）比平台猜的准：平台拆解器看到这一条就让位，不再覆盖它。
            if ("plan_update".equals(type) && dataJson != null
                && !dataJson.contains("\"source\":\"platform\"")) agentPlanSeen = true;
            if (type.startsWith("tool_") && dataJson != null) relayToolQuestion(dataJson);
            if ("result".equals(type)) {
                resultText = evText;
                db.updateTaskState(taskId, TaskState.running, resultText, null, cost, tokIn, tokOut, resultPatch);
            }
            return seq;
        }

        /**
         * 增量流：同一段（同一个 type）先攒在 buf，攒够 160 字或距上次落库超 400ms 才写一行——
         * 每个 token 都 appendEvent 会把 SQLite 打成瓶颈，时间线也会刷成一屏碎片。
         * type 一变就先 flush，所以换段不会把上一段的尾巴接进下一段。
         * first_output_ms 只在第一个增量上记一次：从起跑（runStartMs）到「屏幕上开始出字」的等待，
         * 这是用户感知「卡住了没有」的那个数，别的指标都在它后面。
         */
        @Override
        public synchronized void delta(String type, String chunk) {
            if (chunk.isEmpty()) return;
            if (runStartMs > 0 && !metrics.containsKey("first_output_ms"))
                metrics.put("first_output_ms", System.currentTimeMillis() - runStartMs);
            if (openSeq != 0 && !type.equals(openType)) flushBuf();
            if (openSeq == 0) {
                eventCount.incrementAndGet();
                openSeq = db.appendEvent(taskId, type, chunk, null); openType = type;
                buf.setLength(0); buf.append(chunk); lastFlush = System.currentTimeMillis();
            }
            else { buf.append(chunk); }
            if (buf.length() >= 160 || System.currentTimeMillis() - lastFlush > 400) flushBuf();
        }

        /** 把开放中的那段落成一条完整事件（就地改写那条增量行），并同步镜像进运行档案。
         *  没有开放段时什么都不做——幂等，emit 每条事件都先调它，所以缓冲里的半段永远不会跑到
         *  后写的段落后面去。写完顺手把 openSeq 归零：它是「有没有开放段」的判据，不是游标。 */
        private void flushBuf() {
            if (openSeq != 0) {
                String seg = buf.toString();
                db.updateEventText(openSeq, seg);
                // 增量段也照一条进运行档案：以前只有 emit 的事件写档案，事后翻 events.jsonl
                // 看不到模型到底答了什么，正文只活在数据库里。emit 会先 flush，所以顺序不会颠倒。
                TaskArchive ar = archives.get(taskId);
                if (ar != null) ar.event(openType, seg, null);
                if ("message".equals(openType)) appendTurn(seg); else markGap();
            }
            openSeq = 0; openType = null; buf.setLength(0);
        }

        /** 把一段正文并进整轮文本：连着的两段直接相接（同一段被切断的），断过才补空行。 */
        private void appendTurn(String seg) {
            if (seg == null || seg.isEmpty()) return;
            if (turnText.length() > 0 && gapSinceMessage) turnText.append("\n\n");
            turnText.append(seg);
            gapSinceMessage = false;
        }

        /** 思考 / 工具 / 状态这类不是回复正文的事件：只登记「中间断过」，下一段正文之前补一个空行。 */
        private void markGap() { if (turnText.length() > 0) gapSinceMessage = true; }

        /** 整轮正文；一个字都没有时返回 null（跟「通道报了空字符串」区分开，调用方靠 null 决定兜底）。 */
        String fullTurn() { return turnText.length() == 0 ? null : turnText.toString(); }

        @Override
        public void flushDeltas() { flushBuf(); }

        @Override
        public boolean cancelled() { return cancelled.get(); }

        @Override
        public void metric(String name, long value) { metrics.put(name, value); }

        @Override
        public void addMetric(String name, long delta) { metrics.merge(name, delta, Long::sum); }

        /**
         * 工具流水。三条口径写死在这里，免得各家通道各算各的：
         * 1) 只有终态回执（completed/failed）才计入成败；in_progress/pending 这类中间态一条都不算——
         *    ACP 一次调用会推好几条 update，全算就把一次数成三次。
         * 2) 发起时就直接是终态的（有的 ACP 只推一条 tool_call 就完事），当场既算一次调用也算一次回执。
         * 3) 回执多于调用时（各家乱序推 update）用调用数封顶，界面上不会出现「成功 5 / 发起 3」。
         */
        @Override
        public void tool(String phase, String name, String status) {
            String key = name == null || name.isBlank() ? "（未署名）"
                : (name.length() > 40 ? name.substring(0, 40) : name);
            long[] a = toolStats.computeIfAbsent(key, k -> new long[3]);
            synchronized (a) {
                if ("call".equals(phase)) {
                    a[0]++;
                    toolCalls++;
                    if (isTerminal(status)) tally(a, status, true);
                    return;
                }
                tally(a, status, toolOk + toolFail < toolCalls);
            }
        }

        /** 终局判定只认这两个字面值（忽略大小写）：in_progress / pending / running 都不算，
         *  否则 {@link #tool} 的第 1 条口径就废了——中间态被计一次，一次调用就变成好几次成败。 */
        private static boolean isTerminal(String status) {
            return "completed".equalsIgnoreCase(status) || "failed".equalsIgnoreCase(status);
        }
        /** 落一次终局计数：a[0]＝发起次数、a[1]＝成功、a[2]＝失败（按工具名分开存）。
         *  countIt 就是 {@link #tool} 的第 3 条口径（回执多于调用时封顶），这里不再自己判断。 */
        private void tally(long[] a, String status, boolean countIt) {
            if (!countIt || !isTerminal(status)) return;
            if ("completed".equalsIgnoreCase(status)) { a[1]++; toolOk++; }
            else { a[2]++; toolFail++; }
        }

        @Override
        public String assistantText() { return fullTurn(); }
    }

    /** 事件镜像用的档案登记表：taskId → 该任务的 TaskArchive（Sink.emit 要把事件也写进 events.jsonl）。 */
    private final Map<String, TaskArchive> archives = new ConcurrentHashMap<>();

    /** 汇总用的极简 sink：只收文本增量。 */
    static final class Collector implements AgentAdapter.EventSink {
        private final StringBuilder sb = new StringBuilder();
        String text() { return sb.toString(); }
        @Override public long emit(String type, String text, String dataJson) { return 0; }
        @Override public void delta(String type, String chunk) { if ("message".equals(type)) sb.append(chunk); }
        @Override public void flushDeltas() { }
        @Override public boolean cancelled() { return false; }
    }
}
