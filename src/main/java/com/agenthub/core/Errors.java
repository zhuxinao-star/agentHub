package com.agenthub.core;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 报错分类（用户要求：报错要能直接知道怎么处理）。
 * 分类依据是错误文本里的稳定特征（各家 CLI 的原始报错串），命中即给出中文处置建议；
 * 认不出来一律归 unknown，并把原文留在详情页，绝不吞掉线索。
 *
 * 落库的只有 kind（分类码），展示文案由这里现取，所以 classify 必须先认自己的码：
 * 指标面板、CLI、任务详情传进来的常常就是 "not_logged_in" 这种码而不是原始文本。
 */
public final class Errors {
    /** 类里的分类表全在 static 初始化里建好，实例化拿不到第二套账，也不带来任何状态——所以不开这条路。 */
    private Errors() {}

    /**
     * 一次分类的产物，三件套一起给：kind 是唯一落库的那一列，title/advice 只在展示时现取。
     * kind 是稳定的机器码（小写下划线），改它等于改历史数据的读法；两句中文可以随时改措辞。
     * 「这一轮压根没分类」和「分类了但没认出来」要分开：前者调用方手里是 null（任务成功、没写码），
     * 后者是 {@link #UNKNOWN}（kind=unknown）——{@link #classify} 永远不返回 null，
     * 所以不许拿 unknown 当 null 判，也不许让这两个状态共用一句人话。
     */
    public record Classified(String kind, String title, String advice) {}

    public static final Classified UNKNOWN =
        new Classified("unknown", "未分类错误", "看下方原始报错与运行档案（runtime/data/tasks/任务id/），仍无法定位就把这几处发给维护者。");
    static final Classified NOT_LOGGED_IN =
        new Classified("not_logged_in", "Agent 自身未登录（不是本系统的问题）",
            "这个 Agent 的登录态存在它自己的配置里，本程序不会代你登录。处理：在它自己的终端里跑一次交互模式（Qoder CLI 输 qodercli 后执行 /login；Claude Code 输 claude 后执行 /login），登录成功再回这里重发任务。若只是想先要个答案，可把执行 Agent 改成 llmGateway（走本机 8317 免费通道，不需要登录）。");
    static final Classified COMMAND_NOT_FOUND =
        new Classified("command_not_found", "找不到 Agent 可执行文件",
            "处理：打开 config/agents.yaml，把该 Agent 的 command 改成绝对路径（例如 C:/Users/你的用户名/.qoder/bin/qodercli/qodercli.exe），再跑 deploy\\bin\\doctor.bat 看「命令=找到」。"
                + "若 stderr 是 Cannot find module：说明 command/args 里写的是相对路径脚本，AgentHub 会按运行根解析它，但任务一旦指定了工作目录就请以绝对路径填写。");
    static final Classified GATEWAY_UNREACHABLE =
        new Classified("gateway_unreachable", "模型网关不可达",
            "处理：确认 llmGateway 在 127.0.0.1:8317 已启动（它的 scripts\\status.bat），或把该任务路由到 CLI 类 Agent。本系统只调用你自研网关，不内置任何云端 Key。");
    static final Classified GATEWAY_HTTP =
        new Classified("gateway_http", "网关返回错误状态码",
            "处理：把错误里的状态码和 message 与 config/agenthub.yaml 的 gateway.model 对照（网关 model 字段必填，可填组名 free-fast 或 /v1/models 里的模型 id）。网关侧日志是它的 runtime 目录。");
    static final Classified CREDENTIAL_MISSING =
        new Classified("credential_missing", "网关 Key 没读到",
            "处理：检查 config/agenthub.yaml 的 gateway.key-file 指向网关自己的 config.yaml，且该文件里有 gateway-keys 列表；Key 只现读脱敏使用，不会落盘也不会打印。");
    static final Classified INTERRUPTED =
        new Classified("interrupted", "任务被服务重启打断（遗留状态）",
            "处理：这条记录属于上一代服务（子进程已随旧服务退出），不是 Agent 报错。直接点「重试」或在「新任务」里重发同一条指令即可；"
                + "以后服务重启时，启动日志会打印「启动清扫：N 个遗留非终态任务」。");
    static final Classified TIMEOUT =
        new Classified("timeout", "执行超时或被强制结束",
            "处理：长任务（写代码/大仓库检索）容易超时，可缩小指令范围或指定目录；也可去 runtime/data/tasks/任务id/stdout.log 看它实际跑到哪一步。");
    /**
     * ACP 通道的两种「时间到」必须分开：一件是 agent 自己不动了，一件是平台按上限收的口。
     * 都叫"执行超时"就没人知道该动哪一处配置——前者要管的是那个 Agent，后者只需要把 acp.max-runtime-seconds 放宽。
     */
    static final Classified ACP_IDLE_TIMEOUT =
        new Classified("acp_idle_timeout", "Agent 卡住不动（连续一段时间一个字节都没回）",
            "处理：这条按「静默」判定，不是按整轮时长掐的——它一直在出帧就不会报这一类。先读这条报错自己写的那句账："
                + "①若写着「当时正在跑的工具 X 自报 timeout=N 秒」——它自己说了要跑这么久，平台已经按"
                + "「自报时长＋宽限」与基础档里更晚的那一档等过它了；还跑穿就说明它自报的也不够，或它真卡住了，"
                + "去看 runtime/data/tasks/任务id/frames.jsonl 的最后几帧和 stderr.log（登录、额度、二次确认这类提示不走 ACP 帧）。"
                + "②若写着「没有正在跑的工具自报时长」——这条通道不说自己要跑多久，只能按基础档等："
                + "要容忍更长的静默就把 config/agenthub.yaml 的 acp.idle-timeout-seconds 改大。"
                + "已经跑出来的正文不会丢：详情页「结果」里留着标了「部分结果」的那一段。");
    static final Classified ACP_MAX_RUNTIME =
        new Classified("acp_max_runtime", "跑满平台设的时长上限（Agent 当时还在正常出帧）",
            "处理：这是 config/agenthub.yaml 的 acp.max-runtime-seconds 到点，责任在平台的闸门，不是 Agent 出错——"
                + "报错里的帧数与「收口前多少秒还在出帧」就是证据。这一项默认 0＝不限长，只有你显式配了才会撞到。"
                + "要么改回 0，要么把它配得比这条任务实际要跑的时间长；缩小指令范围也能少烧时间。"
                + "已跑出来的正文留在详情页「结果」里，标着「部分结果」。");
    static final Classified APPROVAL_REJECTED =
        new Classified("approval_rejected", "审批没在时限内被处置（不是你点的取消）",
            "这一轮是平台按规则收的口，不是有人在界面上点了「取消」。处理：①想多点时间答复，把 config/agenthub.yaml 的 "
                + "approvals.timeout-seconds 改大（它同时决定审批中心的倒计时与桌面提醒的提前量）；②这类操作本来就不必问，"
                + "给该通道/任务勾「允许改文件」或换只读档，Agent 就不会再来要这一步的许可；③要立刻接着跑，点「重试」，"
                + "同指令同目录再开一轮，本轮记录与档案都保留。");
    /**
     * 这一类必须与「审批超时」分开：那条是没人点，这条是用户点了、而且点的是「始终允许」。
     * 撞车的原因是两边各记了一份授权（实测 t-61811704）：Agent 收到 always 后自己也落盘一条规则，
     * 同一轮的下一条请求被它就地自答，平台再把答复转回去时它那边已经没有这条待决请求了。
     */
    static final Classified PERMISSION_LOST =
        new Classified("agent_permission_lost", "审批答复撞上 Agent 自己记的那份授权（Agent 侧的竞态，不是你拒的）",
            "你点的是「始终允许」，于是 Agent 自己也记了一条规则，同一轮里的下一条请求被它就地放行；"
                + "平台把这个答复转回去时，它那边已经没有这条待决请求（opencode 报 Permission request not found），整轮断在这里。\n"
                + "处理：①v0.9.3 起平台一律只回「这一次允许」，「始终允许」只记在审批中心那张表里，"
                + "Agent 那边不再各记一份，这条竞态从根上不再发生；\n"
                + "②已经跑出来的正文不丢，点「重试」或在会话里说「继续」即可（实测同指令重跑就成功了）；\n"
                + "③Agent 自己那份规则存在它自己的库里（opencode 是 C:/Users/你的用户名/.local/share/opencode/opencode.db "
                + "的 permission 表），平台看不见也撤不掉，它会从此静默自答这类请求——要清理由你自己决定；\n"
                + "④升级前点过「始终允许」留下的授权仍在审批中心，可以逐条撤销。");
    static final Classified BUDGET_BLOCKED =
        new Classified("budget_blocked", "预算闸门拦截（只允许免费通道）",
            "处理：勾选了 budget-zero 时路由只会选免费通道。想用付费/额度通道就取消勾选，或改 config/routes.yaml 的 budget-zero 规则。");
    static final Classified AGENT_FAILED =
        new Classified("agent_failed", "Agent 进程执行失败",
            "处理：优先看详情页的原始报错与 runtime/data/tasks/任务id/ 里的 argv.txt、stderr.log（那里是子进程真实输出）。多数是登录态、模型额度或指令过长。");
    /**
     * 空轮：Agent 回 stopReason=end_turn，可这一轮一个字新内容都没有（usage 也常是 0/0/0）。
     * 必须与 agent_failed 分开——进程没失败、退出码 0、帧数上千，真正哑掉的是上游模型调用：
     * 实测华为 deveco 在内置模型服务过载时就这样收口，报错只写进它自己的 deveco.log，
     * ACP 帧里一句都不给。混进 agent_failed，用户会去查进程和登录，方向全错。
     */
    static final Classified EMPTY_TURN =
        new Classified("empty_turn", "Agent 这一轮一句话都没回（上游模型调用哑了，不是进程失败）",
            "这一轮 Agent 正常收口（stopReason=end_turn、退出码 0），但正文是空的、token 计数 0——平台已自动重发过两次仍是空。"
                + "最常见原因是上游模型服务过载/限流：华为 deveco 这时只在自己的日志里写 "
                + "\"Built-in model service is currently overloaded\"（~/.local/share/deveco/log/deveco.log），"
                + "ACP 帧里不报。处理：①过几分钟重发这一轮（过载是临时的）；②把这一轮拆小，别让它一次回放整段历史；"
                + "③换一家通道先把活干了。");
    static final Classified ROUTING_FAILED =
        new Classified("routing_failed", "路由找不到可用 Agent",
            "处理：检查 config/agents.yaml 里 enabled: true，以及 config/routes.yaml 的规则是否覆盖当前组合；界面上下发时也可直接指定 Agent 绕过规则。"
                + "如果报的是「已停用」，那是你在「Agents」页＝Agent 注册表点过那一行的「停用」：回到同一行点「启用」即可（改的就是 enabled 那一行，不用手工编辑，也不用重启）。");
    static final Classified WORKSPACE_REQUIRED =
        new Classified("workspace_required", "平台执行器没有工作目录可落盘",
            "处理：这条通道由模型出编辑块、AgentHub 代为写盘，所以必须先在「工作区」里选一个目录（或登记一个项目再选它）。"
                + "只想看方案就保持不选目录去问 llmGateway；要落盘就选目录并勾选「允许改文件」后重发。");
    static final Classified FANOUT_WRITE =
        new Classified("fanout_write", "赛马与「允许改文件」冲突，已拦住",
            "处理：默认只有「独立工作树」能解开这个组合（每家各开一棵工作树，跑完自动回收，改动以 patch 交付、可一键采纳）。"
                + "被拦住说明这次开不了工作树，看错误里那句原因：①目录不是 git 仓库→先 git init 或改成单家执行；"
                + "②config/agenthub.yaml 的 worktree.mode 是 never→改成 fanout 或 always；"
                + "③没选工作目录→赛马写文件本来就没地方写。"
                + "确实要在同一个目录里裸并发（你自己承担合并风险），把 fanout.allow-write 设为 true。");
    static final Classified WORKTREE_FAILED =
        new Classified("worktree_failed", "独立工作树没能开出来或没收回",
            "处理：①「git worktree add 失败」最常见的原因是仓库一次提交都还没有（空仓库没有 HEAD 可检）——先提交一次再跑；"
                + "其次是工作树目录被占用（有编辑器/终端停在里面）或磁盘路径不可写，原始 git 输出就在下面。"
                + "②「没收回干净」＝工作树目录还留在 runtime/data/worktrees/ 下，服务下次启动会自动清扫；"
                + "要立刻收掉就手工执行报错里那条 git worktree remove。"
                + "隔离失败时平台不会偷偷改成直写你的目录——那正是它要防的互相覆盖。");
    static final Classified APPLY_FAILED =
        new Classified("apply_failed", "交付物没能落到工作区",
            "处理：先分清是哪一步。①「没有交付物 patch」＝这条任务本来就没产生 git 改动（只读档、非 git 目录，或失败在改动之前），没有东西可落；"
                + "②「预检没通过」＝工作区自那次任务之后又变过，patch 的上下文对不上了（git apply --check 报的就是哪个文件哪一行）——"
                + "自己按 git 处置冲突，或重发一次任务让它对着当前内容重新改；③「越界或碰 .git」＝patch 里有要写到工作目录外面的路径，已被路径围栏拒掉，这是设计不是故障；"
                + "④ 预检通过但落地失败＝极少见（并发改动），再看一次预检。落地只是 git apply：不会 add、不会 commit，要不要提交由你自己的 git 说了算。");
    static final Classified CANCELLED =
        new Classified("cancelled", "任务被手动取消",
            "处理：这是你在界面上点「取消」的结果，不算失败。要重跑就点「重试」（同指令、同 Agent、同目录、同权限档再开一条），原记录与档案都保留。");
    /**
     * Agent 在 {@code session/prompt} 的回包里自报 {@code stopReason=cancelled}，而平台上一次取消动作都没发生。
     * 这一类以前被并进 {@link #CANCELLED}：ACP 适配器把「它报 cancelled」和「人点了取消」当同一件事，
     * 于是界面上写着「任务被手动取消」，而人从没点过（s-f112f8bf 的 t-14586dc5 / t-25665bee / t-72afbdc8 三轮全中，
     * 触发点是它自己的 question 工具调用没人应答、它当场把这一轮收掉）。
     * 单独立一类不是为了多一个码，是为了「谁收的口」这句话说得准。
     */
    static final Classified AGENT_CANCELLED =
        new Classified("agent_cancelled", "它自己收掉了这一轮（不是你在界面上点的取消）",
            "处理：结束原因来自 Agent 的回包（stopReason=cancelled），平台上没有过取消动作，也不是这条通道不通——"
                + "握手、模型回读、正文增量在之前那条时间线上都留了记录。最常见的触发点是它调了一个要界面回答的工具"
                + "（问卷／确认类）而这一路平台接不到答复：看时间线上最后一条工具调用是不是 failed，"
                + "它自带的报错原文会写明它自己认为发生了什么。要接着做有两条路：点「重试」（同指令同目录再开一条）；"
                + "或者换「平台执行器」通道——只有这一路会把提问弹到审批中心并原地等你的答案，各家 CLI 自带的提问工具"
                + "走 ACP 时平台收不到，界面上没法替它弹。");
    /**
     * 这一轮同样是 Agent 自报中止，但平台已经从它的问题帧里读到题目、替它把问卷挂进了审批中心。
     * 与 {@link #AGENT_CANCELLED} 的差别只有一句话要说清：这一份有去处了——答完平台会在同一个会话自动续一轮。
     * 单独占一个 kind 而不是复用 agent_cancelled 再加后缀，是因为界面与档案都按 kind 取文案，
     * 混用的话「等你作答」的轮次会被念成「没人接、白问」，用户就不知道该去审批中心点什么。
     */
    static final Classified AGENT_AWAITING_USER =
        new Classified("agent_awaiting_user", "它在等你作答（平台已代收这份问卷，挂在审批中心）",
            "处理：这一轮停住的原因在时间线上一条工具调用——它想问你几件事。各家 CLI 走 ACP 时没有回答案的入口"
                + "（实测 opencode v2.0.20 的 ACP 方法表里只有 new/load/prompt/cancel/request_permission/update），"
                + "所以它自己把这次调用判成「没人答」并收掉了这一轮；平台照它原话把问卷代收进审批中心。"
                + "去审批中心逐题作答，答完平台会用同一个会话自动发下一轮，正文就是你的答案，它会接着做。"
                + "不答也没关系：到审批超时上限这条问卷自动作废，平台绝不替你挑一个答案。"
                + "要中途改主意，直接在会话里再问一句即可。");
    static final Classified ORCHESTRATION_CONFLICT =
        new Classified("orchestration_conflict", "编排选项互相冲突，已拦住",
            "处理：赛马（同一条指令多家并跑对比）与串联（一家的产出交给第二段复核）是两种编排，一次只能选一种。"
                + "要对比就取消「开发完自动审查」；要开发→审查就取消「多 Agent 赛马对比」，执行 Agent 留空或只选一家。"
                + "两者都不是故障，改勾选后重发即可。");

    static final Classified MODEL_NOT_CHAT =
        new Classified("model_not_chat", "网关这次给的是分类模型，不是对话模型（回包体检拦下的）",
            "处理：请求体里的 model 可以填网关的组名（如 free-fast），组内由网关任选一家，而免费组里混着内容安全分类器"
                + "（实测 nvidia/nemotron-3.5-content-safety:free 只会回一行「User Safety: safe」）。三条路：\n"
                + "① 换具体对话模型：下发时在「模型」下拉里点一个（如 deepseek-v4-flash / glm-4-flash），或把 config/agenthub.yaml 的 gateway.model 从组名改成具体模型 id；\n"
                + "② 换一家执行 Agent（CLI 类不走这个组）；\n"
                + "③ 认为判错了：把详情页「实际模型」那一行连同运行档案 frames.jsonl 一起看，特征串名单在 gateway.not-chat-markers，可自己调。\n"
                + "平台不会替你偷偷换一个模型再跑一遍——那等于把额度花在你没点名的模型上。");

    private static final Classified[] ALL = {
        NOT_LOGGED_IN, COMMAND_NOT_FOUND, GATEWAY_UNREACHABLE, GATEWAY_HTTP, CREDENTIAL_MISSING,
        INTERRUPTED, TIMEOUT, ACP_IDLE_TIMEOUT, ACP_MAX_RUNTIME, APPROVAL_REJECTED,
        BUDGET_BLOCKED, AGENT_FAILED, ROUTING_FAILED,
        CANCELLED, AGENT_CANCELLED, AGENT_AWAITING_USER, WORKSPACE_REQUIRED, FANOUT_WRITE, WORKTREE_FAILED, APPLY_FAILED,
        ORCHESTRATION_CONFLICT, MODEL_NOT_CHAT, PERMISSION_LOST, UNKNOWN };

    private static final Map<String, Classified> BY_KIND = new LinkedHashMap<>();
    static { for (Classified c : ALL) BY_KIND.put(c.kind(), c); }

    /** 分类码 → 文案（指标面板、CLI 只有码）。找不到码时返回 null，交给文本规则。 */
    public static Classified byKind(String kind) {
        return kind == null ? null : BY_KIND.get(kind.trim().toLowerCase(Locale.ROOT));
    }

    /** 全部已知分类（帮助与自检用）。 */
    public static java.util.List<Classified> kinds() { return java.util.List.of(ALL); }

    /** 按错误文本归类；raw 可以是原始报错，也可以是已经落库的分类码。 */
    public static Classified classify(String raw) {
        String s = (raw == null ? "" : raw).toLowerCase(Locale.ROOT);

        Classified code = BY_KIND.get(s.trim());
        if (code != null) return code;

        if (contains(s, "not logged in", "please run /login", "authentication_failed", "unauthorized: please log in", "未登录"))
            return NOT_LOGGED_IN;
        if (contains(s, "cannot run program", "error=2", "no such file or directory",
                "not recognized as an internal or external", "cannot find module", "命令找不"))
            return COMMAND_NOT_FOUND;
        if (contains(s, "connection refused", "connect timed out", "unknownhost", "no route to host", "unreachable"))
            return GATEWAY_UNREACHABLE;
        if (contains(s, "gateway http 4", "gateway http 5", "model 字段缺失", "invalid_request"))
            return GATEWAY_HTTP;
        if (contains(s, "未找到网关 key", "key-file"))
            return CREDENTIAL_MISSING;
        if (contains(s, "interrupted", "服务在本任务执行期间重启"))
            return INTERRUPTED;
        // Agent 自己记的授权与平台账本撞车（实测 t-61811704）。必须排在「审批」规则之前：
        // 抢先把这条归成 approval_rejected，就等于把 agent 侧的竞态说成「没人点按钮」，用户会去查自己没查对的地方。
        if (contains(s, "permissionnotfounderror", "permission request not found"))
            return PERMISSION_LOST;
        // 必须排在「审批」与「stopreason= → agent_failed」与裸「取消」之前：Agent 自报 stopReason=cancelled
        // 时平台一次取消动作都没发生，晚一步就会被 CANCELLED 抢走，界面于是把它的中止说成用户误按。
        // 代收问卷那一条更要排在它前面：那种轮次的文案同时含「自行中止」的意思，
        // 归成 agent_cancelled 就把「有题目挂在审批中心等你答」说成「白问」，人不知道该去哪儿作答。
        if (contains(s, "代收这份问卷"))
            return AGENT_AWAITING_USER;
        if (contains(s, "自行中止", "stopreason=cancelled"))
            return AGENT_CANCELLED;
        // 审批必须排在通用「超时」之前：审批超时的文案里必然带"超时"两个字，
        // 先撞上 TIMEOUT 就看不出是审批这一步没人处置了（那是安全闸门的行为，不是执行超时）。
        if (contains(s, "审批", "approval", "permission rejected", "request_permission"))
            return APPROVAL_REJECTED;
        // 这两条必须排在通用「超时」之前：它们的文案里都带"超时/上限"，先撞 TIMEOUT 就说不清是谁的问题了
        // ——静默超时＝agent 不出声（要治它），运行上限＝平台按 acp.max-runtime-seconds 收口（要改配置）。
        if (contains(s, "静默超时", "idle-timeout-seconds", "一个字节都没出"))
            return ACP_IDLE_TIMEOUT;
        if (contains(s, "运行上限", "max-runtime-seconds", "跑满"))
            return ACP_MAX_RUNTIME;
        if (contains(s, "timeout", "timed out", "超时"))
            return TIMEOUT;
        if (contains(s, "budget", "免费通道", "预算"))
            return BUDGET_BLOCKED;
        // 回包体检是我们自己抛的，文案里带"模型"两字，必须排在通用规则之前免得被归成 gateway_http/agent_failed
        if (contains(s, "回包体检未通过", "不是对话模型"))
            return MODEL_NOT_CHAT;
        // 必须排在下面「stopreason= → agent_failed」之前：空轮的回包里就是 stopReason=end_turn，
        // 晚一步就被归成「进程失败」，用户会去查进程和登录，而真正哑掉的是上游模型调用。
        if (contains(s, "空轮", "一句新内容都没有"))
            return EMPTY_TURN;
        if (contains(s, "exit=", "进程失败", "stoppedreason=", "stopreason=", "exit code"))
            return AGENT_FAILED;
        if (contains(s, "fanout 候选全部不可用", "无可用 agent", "已停用", "已禁用", "未知 agent"))
            return ROUTING_FAILED;
        // 排在通用 agent_failed 之前：这句是我们自己抛的配置级报错，别被"进程失败"抢走
        if (contains(s, "赛马与写权限冲突"))
            return FANOUT_WRITE;
        // 也要排在 apply_failed 之前：工作树失败里常有"不是 git 仓库"字样，但那跟落地交付物不是一回事
        if (contains(s, "worktree add 失败", "开不了工作树", "工作树"))
            return WORKTREE_FAILED;
        if (contains(s, "平台执行器必须选工作区", "平台 Agent 必须选工作区", "工作目录不存在", "任务未指定工作目录", "拒绝文件访问"))
            return WORKSPACE_REQUIRED;
        // 落地交付物是"写用户工程"的动作，报错必须单独一类：混进 agent_failed 就看不出是哪一步了
        if (contains(s, "交付物 patch", "git apply", "预检没通过", "越界或碰 .git", "工作目录已不存在", "不是 git 仓库"))
            return APPLY_FAILED;
        // 编排勾选冲突是自己抛的校验文案，必须排在"已取消"之前："取消赛马只留一家"这类建议里全是"取消"
        if (contains(s, "不能同时勾"))
            return ORCHESTRATION_CONFLICT;
        // 只认「真的是一次取消动作」的说法：advice 与规则文案里满是"取消勾选""取消赛马"，
        // 拿裸的"取消"当特征会把用户没取消过的任务标成"已取消"。
        if (contains(s, "cancel", "用户取消", "已取消"))
            return CANCELLED;
        return UNKNOWN;
    }

    /** 命中任意一个特征串就算真（它们是「或」的关系，不要求同时出现）。
     *  本方法不折叠大小写：进来的 s 一定是 classify 里 toLowerCase(Locale.ROOT) 过的那一份，
     *  所以新增特征串一律得写小写——写成带大写的形态，代码里看着对、跑起来永远命不中。 */
    private static boolean contains(String s, String... needles) {
        for (String n : needles) if (s.contains(n)) return true;
        return false;
    }
}
