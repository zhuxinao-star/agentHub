package com.agenthub.adapter;

import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.ProcTree;
import com.agenthub.observe.TaskArchive;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 统一 Agent 抽象（详细设计 §3）：submit → 事件流。协议差异止步于本包。 */
public interface AgentAdapter {

    /**
     * agents.yaml 里写的相对脚本路径按「运行根」（hubRoot）解析，不按任务工作目录解析——
     * 子进程的 cwd 会被切到用户的 workdir，直接用相对路径就会「找不到模块」。
     * CLI_HEADLESS 与 ACP 两条通道共用这一份口径（原先只有 ACP 侧有，CLI 侧是同一个坑的漏网之鱼）。
     * 只改「确实是个相对路径、且在任务目录里不存在、在 hubRoot 下存在」的入参，开关和提示词一律原样返回。
     */
    static String againstHubRoot(String arg, java.io.File cwd, java.nio.file.Path hubRoot) {
        if (arg == null || arg.isBlank() || hubRoot == null) return arg;
        if (arg.startsWith("/") || arg.matches("^[A-Za-z]:[\\\\/].*")) return arg;   // 已是绝对路径
        if (!arg.contains("/") && !arg.contains("\\")) return arg;                   // 是开关或提示词，不是路径
        if (new java.io.File(cwd, arg).exists()) return arg;                         // 任务目录里就有，按任务目录
        java.io.File inRoot = hubRoot.resolve(arg).toFile();
        return inRoot.exists() ? inRoot.getAbsolutePath() : arg;
    }

    /**
     * 通道给的 result 帧与「拼回来的整轮正文」取哪一个当最终结果。三条通道共用这一份口径
     * （原先 CLI 与 Sink 各写一遍，改口径要改两处）。
     * 只在「整轮正文更长、而且正是以这帧为结尾」时才换成全文——这两个条件就是「帧只剩最后一句」
     * 这个 bug 的指纹；网关那类由平台自己拼出来的结论不带指纹，不会被误换。
     * 返回 null 的情形也分开：整轮正文没东西＝沿用帧，帧没东西＝用整轮正文。
     */
    static String chooseResult(String channelResult, String fullTurn) {
        if (fullTurn == null || fullTurn.isEmpty()) return channelResult;
        if (channelResult == null || channelResult.isEmpty()) return fullTurn;
        String j = fullTurn.strip(), o = channelResult.strip();
        return (j.length() > o.length() + 200 && j.endsWith(o)) ? fullTurn : channelResult;
    }

    /** 阻塞执行直到任务终态；期间通过 sink 发事件。异常=失败。 */
    void execute(RunContext ctx) throws Exception;

    /**
     * allowWrite=false 时适配器必须给子进程挂上只读档参数（agents.yaml 的 writePolicy.readArgs），
     * 网关这类没有文件能力的通道则忽略该开关。archive 是运行档案目录，适配器把原始 I/O 写进去。
     * hubRoot 是 AgentHub 自己的安装根目录：子进程的工作目录会被切到用户的 workdir，
     * 所以 agents.yaml 里写的相对脚本路径必须按 hubRoot 解析，否则会「找不到模块」。
     * model＝用户在界面上为该任务指定的模型；null/空＝用通道默认（网关走 gateway.model，CLI 不追加参数）。
     */
    record RunContext(
        String taskId, AgentProfile profile, String prompt, String workdir,
        boolean budgetZero, boolean allowWrite, EventSink sink, ApprovalPort approvals,
        TaskArchive archive, java.nio.file.Path hubRoot, String model,
        /** ACP 会话模式点名（第七十九批）：用户在界面上给这条任务点的 mode（deveco 的 build/plan/goal），
         *  null/空＝不点名，用通道自报的默认。只有 configOptions 里报了 id=mode 的通道认它。 */
        String mode,
        /** 这条任务属于哪条平台会话（不在会话里就为 null）。ACP 通道用它把 agent 侧那个会话号
         *  跨轮续上——没有它，每轮都是 session/new，Agent 每次都要从读仓库第一步重来。 */
        String sessionId,
        /** 随这条指令一起发出的一张张图（第三十五批）。空＝这次没带图，走原来的纯文字那条路。
         *  只进这一轮的用户消息，不进历史——下一轮问的是工具回执，把图重发一遍是白烧 token。 */
        List<Image> images,
        /** 这一轮额外并进「可读范围」的目录（第四十五批，工作区之外、用户在界面上点名登记的）。
         *  只放宽读：写文件仍然只在任务工作区内。目录已经不存在的那几条由编排层剔除并在时间线上写明，
         *  适配器只管把拿到的这些按该通道的模板拼成参数；这一家不认附加目录时，同样由编排层说清，
         *  绝不静默丢掉。 */
        List<String> extraDirs
    ) {
        /** 本次实际要用的模型名；没指定就返回 null，由各通道自己取默认。 */
        String modelOr(String def) { return model == null || model.isBlank() ? def : model; }

        /** 点名模型去掉 @平台 后缀的裸名：@后缀是平台界面的表达法，发给 CLI/ACP 的名字永远不带它。 */
        public String modelBare() {
            String m = model == null ? "" : model.strip();
            int at = m.lastIndexOf('@');
            return at <= 0 ? m : m.substring(0, at).strip();
        }

        /** 这条任务的运行档案目录。平台代写的文件在落盘前靠它抄一份改前正文（交付物规则②）。 */
        java.nio.file.Path archiveDir() { return archive == null ? null : archive.dir(); }

        /** 这次带没带图。null 与空表一视同仁：老通道没这个概念，构造时传 null 也不该炸。 */
        boolean hasImages() { return images != null && !images.isEmpty(); }

        /** 这次有没有附加可读目录。null 与空表一视同仁（同上）。 */
        boolean hasExtraDirs() { return extraDirs != null && !extraDirs.isEmpty(); }
    }

    /**
     * 关联模型注入的解析结果（给 CLI / ACP 通道 spawn 时用）：端点 + key + 交给 CLI 的裸名。
     * null（没有解析出目标）＝这次点名按老规矩走，不注入任何东西。
     */
    record ModelInject(GatewayChat.Target target, String bare, String providerId) {
        /** 环境变量要不要注入的判据就一处。 */
        boolean present() { return target != null && bare != null && !bare.isBlank(); }
    }

    /**
     * 解析「平台关联模型」的注入目标：
     * <ul>
     *   <li>点名带 @平台 后缀 → 直接按后缀严格解析（解析不了返回 null，不回退别家）；</li>
     *   <li>裸名 → 查 Agent 关联登记表（config/agent-models.yaml，Agent 列表「关联模型」存的），
     *       同名关联按它登记的平台解析端点。</li>
     * </ul>
     * 解析成功＝平台把这个模型的 base-url/key 通过环境变量（OPENAI_* 与 ANTHROPIC_* 双族）喂给子进程，
     * CLI/ACP 不需要自己先配过这个模型。这一层不判「CLI 认不认这些变量」——认不认由下发后的回读与报错说清。
     */
    static ModelInject resolveInjected(com.agenthub.cfg.Config cfg, RunContext ctx, GatewayChat chat) {
        String m = ctx.model() == null ? "" : ctx.model().strip();
        if (m.isEmpty()) return null;
        String bare = ctx.modelBare();
        GatewayChat.Target t = chat.resolveStrict(m);
        if (t != null) return new ModelInject(t, bare, m.substring(m.lastIndexOf('@') + 1).strip());
        var bound = cfg.agentModels == null
            ? java.util.List.<com.agenthub.cfg.AgentModels.Bound>of() : cfg.agentModels.of(ctx.profile().id());
        for (var b : bound) {
            if (b.model().equalsIgnoreCase(bare)) {
                GatewayChat.Target t2 = chat.resolveStrict(bare + "@" + b.provider());
                if (t2 != null) return new ModelInject(t2, bare, b.provider());
            }
        }
        return null;
    }

    /**
     * 把解析出的关联模型注入子进程环境（两族变量一起给，认哪族由 CLI 自己挑）：
     * OPENAI_BASE_URL/OPENAI_API_KEY/OPENAI_MODEL —— qwen-code 等 OpenAI 兼容系；
     * ANTHROPIC_BASE_URL/ANTHROPIC_AUTH_TOKEN/ANTHROPIC_MODEL —— claude-code 系。
     * 返回给档案/事件看的注入说明（key 一律脱敏形，明文只进环境变量）。
     */
    static java.util.LinkedHashMap<String, String> injectModelEnv(ModelInject inj, ProcessBuilder pb) {
        java.util.LinkedHashMap<String, String> notes = new java.util.LinkedHashMap<>();
        if (inj == null || !inj.present() || pb == null) return notes;
        Map<String, String> env = pb.environment();
        env.put("OPENAI_BASE_URL", inj.target().baseUrl());
        env.put("OPENAI_API_KEY", inj.target().key());
        env.put("OPENAI_MODEL", inj.bare());
        env.put("ANTHROPIC_BASE_URL", inj.target().baseUrl());
        env.put("ANTHROPIC_AUTH_TOKEN", inj.target().key());
        env.put("ANTHROPIC_MODEL", inj.bare());
        notes.put("OPENAI_BASE_URL", inj.target().baseUrl());
        notes.put("OPENAI_MODEL", inj.bare());
        notes.put("OPENAI_API_KEY", "已注入（" + com.agenthub.authz.Secrets.mask(inj.target().key()) + "）");
        notes.put("ANTHROPIC_BASE_URL", inj.target().baseUrl());
        notes.put("ANTHROPIC_MODEL", inj.bare());
        notes.put("ANTHROPIC_AUTH_TOKEN", "已注入（" + com.agenthub.authz.Secrets.mask(inj.target().key()) + "）");
        return notes;
    }

    /**
     * 一条指令带上的一张图。{@code dataUrl} 是 {@code data:image/png;base64,...} 原样，
     * 拼请求时不再解一遍——OpenAI 兼容口要的就是这个形状，多解一次只是给自己找解码 bug。
     * 图会随这条指令的原样存进这条任务的运行档案（{@code attachments/1.png…}，见
     * {@code TaskService.noteAttachments}），重试时再从那儿读回来（{@code attachmentsForRetry}）；
     * 但它**只随这一条指令发一次**，不进会话的后续历史（否则每一轮都要重付一次图的 token）。
     * {@code name} 只给界面和时间线看（「截图.png 1.2MB」），绝不参与拼请求。
     */
    record Image(String name, String dataUrl) {
        /** 解码后的字节数（不是 base64 字符串长度）：界面上报大小、闸门判上限都用这个。 */
        public int bytes() {
            int comma = dataUrl == null ? -1 : dataUrl.indexOf(',');
            if (comma < 0 || dataUrl == null) return 0;
            String b64 = dataUrl.substring(comma + 1);
            int pad = b64.endsWith("==") ? 2 : b64.endsWith("=") ? 1 : 0;
            return Math.max(0, b64.length() / 4 * 3 - pad);
        }

        /** data URL 前缀里声明的 MIME（image/png、image/jpeg…）；读不出来回空串。 */
        public String mime() {
            String s = dataUrl == null ? "" : dataUrl;
            int colon = s.indexOf(':'), semi = s.indexOf(';');
            return colon >= 0 && semi > colon ? s.substring(colon + 1, semi) : "";
        }
    }

    /**
     * 这一批图在运行档案 {@code attachments/} 目录里对应的绝对路径（第四十四批，CLI 通道按文件路径传图用）。
     * <p>顺序与 {@code ctx.images()} 一一对应：第 i 张就是档案里的 {@code (i+1).<ext>}，
     * 文件名口径来自 {@link com.agenthub.core.Models#attachFileName}，与落盘那处共用一份映射表。
     * <p>路径不存在＝当场抛错，不发一个「找不到图」的命令行出去。为什么会不存在：
     * {@code TaskService.noteAttachments} 存盘失败（磁盘满/权限）只在时间线上记一句、不拦下发，
     * 图仍在内存里能走网关；但 argv 传路径这条路把坏路径交给 CLI，CLI 报的是它自己的"文件不存在"，
     * 用户看不出那其实是平台没存下盘——所以这里必须把真实原因说清楚。
     * <p>MIME 认不出来（附件表里没有这一型）同样抛：闸门 {@code attachmentProblem} 已经拦过一遍，
     * 走到这里还不认识，说明上下游对"什么算图"的理解分了家，宁可炸也不猜一个扩展名。
     */
    static List<java.nio.file.Path> attachmentFiles(RunContext ctx) {
        List<AgentAdapter.Image> imgs = ctx.images();
        if (imgs == null || imgs.isEmpty()) return List.of();
        // 档案对象在、但它指向的目录可以是 null（TaskArchive.quiet()＝不碰磁盘那一档）：
        // 两种「没有目录」都要落到下面那句人话，不能后一种炸成空指针——那等于把根因换成一条栈。
        java.nio.file.Path archiveDir = ctx.archive() == null ? null : ctx.archive().dir();
        java.nio.file.Path dir = archiveDir == null ? null : archiveDir.resolve(com.agenthub.core.Models.ATTACH_DIR);
        if (dir == null) {
            throw new IllegalStateException("带图但没有运行档案目录，图没法按文件路径发给 " + ctx.profile().id());
        }
        List<java.nio.file.Path> out = new java.util.ArrayList<>();
        for (int i = 0; i < imgs.size(); i++) {
            String name = com.agenthub.core.Models.attachFileName(i, imgs.get(i).mime());
            if (name == null) {
                throw new IllegalStateException("第 " + (i + 1) + " 张图的类型是 "
                    + (imgs.get(i).mime().isEmpty() ? "(读不出来)" : imgs.get(i).mime())
                    + "，平台的存档口径里没有这一型，没法按路径发给 " + ctx.profile().id());
            }
            java.nio.file.Path f = dir.resolve(name);
            if (!java.nio.file.Files.isRegularFile(f)) {
                throw new IllegalStateException("第 " + (i + 1) + " 张图没能落进运行档案（" + f
                    + "）：存盘那一步失败了（看这一轮 attachments 事件里的原因），按文件路径传图的通道发不出这种图");
            }
            out.add(f.toAbsolutePath().normalize());
        }
        return out;
    }

    /** 事件接收器：delta 自动聚合，emit 直接成行。 */
    interface EventSink {
        /**
         * 立刻落成一条完整事件，返回库里的 event 序号——它是 SSE 续播的游标，实现方不许改成 void，
         * 调用方也不许拿它判成败。不进 delta 的缓冲区，所以 usage / tool_call / approval / result
         * 这类「一次一件事」的结构化事件都走这条。dataJson 由实现方原样入库，这一层不校验形状。
         */
        long emit(String type, String text, String dataJson);
        /**
         * 正文与思考的增量：同一个 type 连着来的先攒着，到实现方定的阈值才落一行，
         * 否则每个 token 写一次库会把 SQLite 打成瓶颈，时间线也刷成一屏碎片。
         * type 一变实现方会先把上一段落盘，所以一段正文绝不会接到下一段后面。
         */
        void delta(String type, String chunk);
        /**
         * 收流收尾用：把缓冲区里压着的最后一段落成事件。
         * 「再也不会来事件了」这种情形只有通道自己知道（ACP 的 session/prompt 返回、CLI 的进程退出），
         * 不调这一次，最后那不足一个聚合窗口的正文就只活在内存里、界面与档案都读不到。
         */
        void flushDeltas();
        /** 用户是否已点取消。收流循环每读到一行、以及每一次工具调用之前都要问，否则任务会停在 running。 */
        boolean cancelled();

        /** 覆盖式指标（exit_code / http_status / first_output_ms）。 */
        default void metric(String name, long value) { }
        /** 累加式指标（stdout_bytes / stderr_bytes / frames / sse_chunks）。 */
        default void addMetric(String name, long delta) { }

        /**
         * 这一轮拼回来的完整 assistant 正文。收尾时该拿它当结果，而不是拿「最后一次 flush 的那一段增量」——
         * 界面要边跑边看，正文是按段落盘的，一次长回答会被切成几十段，中间还夹着工具调用。
         * 通道自己不往 sink 里发正文增量时拿不到东西，默认返回 null，调用方就该沿用它自己已有的结果文本。
         */
        default String assistantText() { return null; }

        /** 记下「这一轮是被平台按规则中止的，不是用户点的取消」，reason 说明是哪条规则
         *  （approval_expired＝审批没人处置，agent_cancelled＝Agent 自己报 stopReason=cancelled）。
         *  后到的不覆盖先到的：两句都成立时，留着更早那一句——它离真正的触发点更近。
         *  适配器只能报到这里——它不认识 TaskService.Sink，所以用默认方法而不是直接给字段赋值。
         */
        default void markAbort(String reason) { }

        /** 适配器轮询用：平台规则中止（审批超时、Agent 自报取消）后不应再发起下一轮。 */
        default boolean aborted() { return false; }

        /** 挂审批时记下「等的到底是哪一步」（传 null＝这一步已有结局，抹掉）。
         *  收尾那句「审批超时中止」靠它说得出用户该去点什么；适配器不认识 TaskService.Sink，同样走默认方法。 */
        default void notePendingApproval(String title) { }

        /**
         * 工具调用流水（指标面板的「哪个工具用了几次、成/失败各几次」）。
         * 由各通道在解析协议帧时显式上报，不让统计侧去猜事件文本——各家格式不一样，猜必错。
         *
         * @param phase  "call"＝发起了一次工具调用；"result"＝收到这一次的回执
         * @param name   工具名（CLI 用它自己的 name；ACP 用 kind，没有 kind 才退回 title）
         * @param status 回执状态：completed / failed；不知道就传 null（算「未回收」，不算成功也不算失败）
         */
        default void tool(String phase, String name, String status) { }
    }

    /** 审批出口（详细设计 §9）：Agent 请求敏感操作时挂起等待用户。 */
    interface ApprovalPort {
        /**
         * 审批结局。optionId＝用户点选的那项；null＝没拿到答复，此时 reason 说明是哪种「没答复」：
         * expired＝等到超时（没人应答，平台按规则收口），interrupted＝任务先被取消/结束。
         * 这个区分是必须的：把超时也说成「已取消」，用户就会以为是自己点错了（实测发生过）。
         */
        record Decision(String optionId, String reason) {
            public static Decision selected(String id) { return new Decision(id, null); }
            /** 按已记住的「始终允许」自动放行：optionId 有值，reason 固定是 grant，
             *  调用方靠它把这条与「用户刚点的」分开记，界面才不会谎报有人按过按钮。 */
            public static Decision granted(String id) { return new Decision(id, "grant"); }
            public static Decision expired() { return new Decision(null, "expired"); }
            public static Decision interrupted() { return new Decision(null, "interrupted"); }
        }

        /**
         * 一次审批请求的完整上下文。后四个字段只服务「始终允许」缓存：
         * agent 自己记的授权活不过一个子进程（实测每个任务新起一个进程、agent 侧 sessionId 也换新的），
         * 所以只能平台来记——而记的键必须包含「谁问的、在哪个目录问的、问的是哪个工具、当时允不允许写」，
         * 少一项就会把 A 工作区的放行套到 B 工作区、把只读任务的放行套到写任务。
         *
         * @param resource 这次操作真正碰到的资源路径（文件类工具取 {@code toolCall.locations} 或
         *                 {@code rawInput.path}）。命令类工具本来没有路径，留 null——null 只表示
         *                 「问不出路径」，不等于「任何路径」，所以它不参与按目录收窄的那类匹配。
         */
        record Ask(String taskId, String title, List<Map<String, Object>> options,
                   String agentId, String workdir, String toolName, boolean allowWrite,
                   String resource) { }

        /** 阻塞直到用户决定或超时。 */
        Decision request(String taskId, String title, List<Map<String, Object>> options);

        /** 带上下文的版本；不认识缓存的通道实现沿用上面那条即可。 */
        default Decision request(Ask ask) {
            return request(ask.taskId(), ask.title(), ask.options());
        }
    }

    /**
     * 运行中的子进程登记表，供取消。
     * 值不是裸进程而是「这一发要怎么收掉」：Windows 上 .cmd 启动器由 cmd.exe 包一层，真在跑协议的
     * 是它的子孙，而 {@link Process#destroy()} 只杀得到包装层——握着标准输出的恰恰是那些子孙。
     * 实测（2026-10-25，codex-openai 一轮）：取消只 destroy 了 cmd.exe，codex.exe/node.exe 还活着
     * 并继续握住管道，读流的线程等不到 EOF，任务停在「执行中」，用户连点五次取消一次效果都没有，
     * 最后是该 CLI 自己 432 156 毫秒后退出才收口。所以取消必须走整棵树，见 {@link #killTree}。
     */
    Map<String, Running> RUNNING = new ConcurrentHashMap<>();

    /** 一条在跑的任务登记的收口手段：包装层进程 + 它的进程树快照（tree＝null 表示这条没登记树）。 */
    record Running(Process proc, ProcTree tree) { }

    /**
     * 取消用：把这条任务名下登记的进程连同 {@link ProcTree} 验证过的子孙一起收掉。
     * 返回一句可直接进日志的回收结论；这条任务没登记过进程就回 <b>null</b>——
     * 调用方要拿这个 null 去判「这一行下面压根没有活的东西」，别把「没进程」读成「回收失败」。
     * 登记表里的条目一并摘掉：各适配器正常收尾时那次 reap 用的是自己手里的局部变量，不依赖这张表。
     */
    static String killTree(String taskId) {
        Running r = RUNNING.remove(taskId);
        if (r == null) return null;
        if (r.tree() != null) return r.tree().reap();
        r.proc().destroy();
        return "只杀到包装层（这一条登记时没带进程树）";
    }

    /** 取消时额外的收口钩子（例如平台 Agent 的后台命令登记处）：按任务号登记，随取消/收尾摘掉。 */
    Map<String, List<Runnable>> CANCEL_HOOKS = new ConcurrentHashMap<>();

    static void addCancelHook(String taskId, Runnable hook) {
        if (taskId == null || hook == null) return;
        CANCEL_HOOKS.computeIfAbsent(taskId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(hook);
    }

    static void removeCancelHook(String taskId, Runnable hook) {
        if (taskId == null) return;
        List<Runnable> l = CANCEL_HOOKS.get(taskId);
        if (l == null) return;
        l.remove(hook);
        if (l.isEmpty()) CANCEL_HOOKS.remove(taskId, l);
    }

    /** 用户取消一整条任务：除前台登记的进程树外，连同后台命令等额外钩子一起收掉。 */
    static String cancelAll(String taskId) {
        List<Runnable> hooks = CANCEL_HOOKS.remove(taskId);
        if (hooks != null) for (Runnable h : hooks) {
            try { h.run(); } catch (Exception ignore) { }
        }
        String k = killTree(taskId);
        if (k != null) return k;
        return hooks == null || hooks.isEmpty() ? null : "后台任务已随取消终止";
    }
}
