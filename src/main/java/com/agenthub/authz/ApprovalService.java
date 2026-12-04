package com.agenthub.authz;

import com.agenthub.adapter.AgentAdapter;
import com.agenthub.cfg.Config;
import com.agenthub.notify.Notifier;
import com.agenthub.store.Db;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 审批中心：DB 留痕 + 内存 future 唤醒；UI 轮询 pending 列表并 POST 决定。
 *
 * 桌面通知（W4）挂在这里，因为「错过审批」的根因就是这段有限时的等待（秒数取
 * config/agenthub.yaml 的 approvals.timeout-seconds）：
 * 请求一到就弹一条，剩余 notify.approval-lead-seconds 秒时再追一条（写明还剩几秒），
 * 到点自动拒绝也补一条——用户回来时不必猜是谁按下的拒绝。
 * 提醒的取消走 decide()，用户点了就不再追第二条。
 */
public final class ApprovalService implements AgentAdapter.ApprovalPort {
    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private final Db db;
    private final Config cfg;
    private final Notifier notifier;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<String, CompletableFuture<String>> waiting = new ConcurrentHashMap<>();
    /** approvalId → 这条请求的上下文（agent、目录、工具名、写档），处置时才用它来记「始终允许」。 */
    private final Map<String, AgentAdapter.ApprovalPort.Ask> asks = new ConcurrentHashMap<>();
    /**
     * ACP 的 PermissionOption.kind 里，这一档表示「以后都按这个来」。
     * 只认 kind 不认 optionId：各家报的 id 不一样（实测 CodeBuddy 报 allow_always、opencode 也叫 allow_always，
     * 但 name 一个是 "Always Allow" 一个是 "Always allow"），kind 才是协议里定死的判别字段。
     */
    private static final String KIND_ALWAYS = "allow_always";
    /**
     * 「就这一次」那一档。凡是 agent 收到 always 的地方都改成回它（用户刚点的、命中授权自动回的都一样）：
     * 记忆只留平台这一份账本。回 always 会让 agent 自己也记一条规则，而它记的那份平台看不见、
     * 撤销也不生效，更会在同一轮里把下一条请求就地消化掉——实测 t-61811704：用户 09:40:46.684 点了
     * 「始终允许」，opencode 09:40:46.711 落盘自己的 external_directory 规则，09:40:46.720 的下一条请求
     * 被它自答，平台 8ms 后把答复转回去时那条已经不存在，整轮以 PermissionNotFoundError 断掉。
     */
    private static final String KIND_ONCE = "allow_once";
    /**
     * 「我自己写」这一档：审批中心给这档配了输入框，用户敲的原文才是答案。
     * 只有代收外部 Agent 问卷那条会挂它（那些题目本来就是让人作答的，不是放行/拒绝）。
     */
    private static final String KIND_FREE = "free_text";

    /** approvalId → 那条「还剩 N 秒」的定时提醒；处置或超时时必须取消，不然会追一条没意义的提醒。 */
    private final Map<String, ScheduledFuture<?>> reminders = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agenthub-approval-reminder");
            t.setDaemon(true);
            return t;
        });

    public ApprovalService(Db db, Config cfg, Notifier notifier) {
        this.db = db; this.cfg = cfg; this.notifier = notifier;
    }

    /**
     * 接口要求的最简入口。主链路（ACP、平台 Agent）都走下面那条带 {@code Ask} 的，这条只留给
     * 不认识授权缓存的实现兜底，所以它的后果要写清楚：agentId、目录、工具名三项都是 null，
     * 授权键凑不齐——{@code Db.findGrants} 对空键直接回空表，于是既不会命中「始终允许」，
     * 用户真点了「始终允许」也记不下来（{@link #remember} 那行 log 就是为此存在的）。
     * 换句话说：走这条的请求一定弹给用户，不存在静默放行。
     * allowWrite 硬编成 true 是这个兜底入口里唯一的一处猜测；由于另外三个键都是空的，
     * 这一档既进不了 {@code findGrants} 的查询条件，也进不了 {@code upsertGrant}，实际不起作用。
     * 要给带上下文的新调用点，请用 {@code Ask} 那条并把写档如实传进来。
     */
    @Override
    public Decision request(String taskId, String title, List<Map<String, Object>> options) {
        return request(new AgentAdapter.ApprovalPort.Ask(taskId, title, options, null, null, null, true, null));
    }

    /**
     * 审批入口。「始终允许」缓存在这里生效，原因是 agent 自己记的那份活不过一条任务：
     * 实测 9 条 CodeBuddy 审批散在 7 个任务里、每个任务一个新进程一个新 agent 侧 session，
     * 用户点过一次 allow_always 之后下一条任务照样从头问（runtime/data/tmp/ap-always.txt）。
     * 命中缓存时不再打扰用户，但仍然落一行 state=auto 的审批记录——放行痕迹必须能对账，
     * 不能悄悄放行完什么都不留。回给 agent 的档位见 {@link #KIND_ONCE}：只认这一次，不让它替自己记以后。
     */
    @Override
    public Decision request(AgentAdapter.ApprovalPort.Ask ask) {
        String dir = grantDir(ask.workdir());
        // 比对用的是路径本身（不是它所在的目录）：授权范围现在是工作目录，
        // 拿目录去比会把「文件在工作目录里、但范围记的是它上级目录」这种老行判不中。
        String path = absResource(ask.resource(), ask.workdir());
        String[] hit = findGrantHit(ask, dir, path);
        // 命中之外的第二道校验：这一轮 agent 报上来的选项里真的有当初记下的那个 optionId。
        // 少了这道，agent 换个选项集（比如不再给 allow_always）就会被平台替它作答。
        if (hit != null && !offers(ask.options(), hit[1])) hit = null;
        // 第三道：工作区<b>之外</b>的路径得是真的，现编出来的外部路径不放行。
        // 工作区之内的不算现编：用户点「始终允许」交出的本就是整个工作区的写权限（见 {@link #grantScope}），
        // 起项目先建目录再写文件是常态，拿「文件和父目录都还不存在」去否掉已记住的授权，
        // 结果就是每进一个新目录都重弹一次（实测 s-0838a2d0：用户点足了「始终允许」，14 分钟里仍弹了 13 次）。
        if (hit != null && !realPath(path) && !underWorkspace(path, ask.workdir())) {
            log.info("[{}] 审批「{}」命中了已记住的授权，但 Agent 报上来的路径在工作区之外且磁盘上不存在（{}），"
                + "不按授权自动放行，改为弹给用户看", ask.taskId(), ask.title(), path);
            hit = null;
        }
        if (hit != null) {
            String send = onceOption(ask.options(), hit[1]);
            String id = newId();
            try {
                db.insertApproval(id, ask.taskId(), ask.title(), om.writeValueAsString(ask.options()), "auto", send);
            } catch (Exception e) { return new Decision(null, "unavailable"); }
            db.touchGrant(hit[0]);
            log.info("[{}] 审批「{}」命中已记住的授权（agent={} 目录={} 范围={} 工具={} 写档={}），自动回 {}"
                    + "（记住的是 {}；不回 always 是不让 agent 自己也记一份，见 KIND_ONCE 注释），不弹给用户",
                ask.taskId(), ask.title(), ask.agentId(), dir, path == null ? "无路径" : path,
                ask.toolName(), ask.allowWrite(), send, hit[1]);
            return Decision.granted(send);
        }

        String id = newId();
        try {
            db.insertApproval(id, ask.taskId(), ask.title(), om.writeValueAsString(ask.options()));
        } catch (Exception e) { return new Decision(null, "unavailable"); }
        CompletableFuture<String> f = new CompletableFuture<>();
        waiting.put(id, f);
        asks.put(id, ask);
        notifier.approvalPending(ask.taskId(), ask.title(), cfg.approvalTimeoutSec);
        int lead = Math.max(1, cfg.notifyApprovalLeadSec);
        long delaySec = Math.max(1L, cfg.approvalTimeoutSec - lead);
        long openedAt = System.currentTimeMillis();
        ScheduledFuture<?> reminder = scheduler.schedule(() -> {
            long used = (System.currentTimeMillis() - openedAt) / 1000;
            notifier.approvalReminder(ask.taskId(), (int) Math.max(0, cfg.approvalTimeoutSec - used));
        }, delaySec, TimeUnit.SECONDS);
        reminders.put(id, reminder);
        try {
            return Decision.selected(f.get(cfg.approvalTimeoutSec, TimeUnit.SECONDS));
        } catch (java.util.concurrent.TimeoutException timedOut) {
            // 真的等到超时：这条必须与「任务先被取消」分开记，界面才说得清「不是你点的取消」。
            // resolveApproval 是单次 CAS：用户恰好同时点了就直接采用他的选择，不再补一条 expired。
            if (!db.resolveApproval(id, null, "expired")) return awaitDecision(f);
            notifier.approvalExpired(ask.taskId());
            return Decision.expired();
        } catch (Exception other) {
            // 等待被打断（任务被取消等）：收尾同样按「未处置作废」记，但不弹「超时自动拒绝」——
            // 那条文案会把没到点的中止说成到点了，界面与桌面通知都得说实话。
            if (!db.resolveApproval(id, null, "expired")) return awaitDecision(f);
            return Decision.interrupted();
        } finally {
            waiting.remove(id);
            asks.remove(id);
            ScheduledFuture<?> r = reminders.remove(id);
            if (r != null) r.cancel(false);
        }
    }

    /** 超时线程发现审批已被用户先处置：等他完成应答（极短窗口），拿不到就按中断收，
     *  绝不把用户已作的选择再改写成 expired。 */
    private Decision awaitDecision(CompletableFuture<String> f) {
        try {
            return Decision.selected(f.get(1, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.interrupted();
        } catch (Exception e) {
            return Decision.interrupted();
        }
    }

    /**
     * 用户在 UI 上点选。
     *
     * 点「始终允许」＝平台记下这条授权，但回给 agent 的是「这一次允许」那一档。
     * 让 agent 也跟着记一份，正是 t-61811704 那次崩的根因：它记的那份平台看不见、审批中心撤销管不到，
     * 而且同一轮里下一条请求会被它就地自答，平台再把答复转回去就撞成 Permission request not found。
     * 记忆只留平台这一份，用户要的「以后别问我」照样兑现——见 {@link #request(Ask)} 的命中分支。
     * 除这一档之外，用户点什么就回什么：拒绝、以及问卷里的「选方案 3」都不许被改写。
     */
    public boolean decide(String id, String optionId) {
        return decide(id, optionId, null);
    }

    /**
     * 带自由作答的那一条。
     *
     * @param text 用户在「我自己写」输入框里敲的原文。只有点的是 {@code kind=free_text} 那一档才认它，
     *             其余档一律忽略——否则一个误传就能把「允许」改写成一句随意文字回给 Agent。
     *             认下之后回给等待方的仍然是 {@code optionId} 那一位，放的是<b>用户写的那句话本身</b>：
     *             {@code Decision} 这个记录已经服务了三处协议出口（ACP 权限答复、平台 Agent、审批 REST），
     *             为自由作答再加一个字段要把它们全改一遍；等待方手里有自己的选项 id 名单，
     *             名单里没有就等于「这是用户自己写的」，判得干净，也不动别人的形状。
     */
    public boolean decide(String id, String optionId, String text) {
        CompletableFuture<String> f = waiting.get(id);
        if (f == null) return false;
        AgentAdapter.ApprovalPort.Ask ask = asks.get(id);
        List<Map<String, Object>> opts = ask == null ? null : ask.options();
        String typed = text == null ? null : text.strip();
        boolean freeText = KIND_FREE.equals(kindOf(opts, optionId));
        // 「我自己写」这一档不许空着交：空正文若照原路走下去，回出去的是这一档的 id 本身，
        // 而等待方手里没有这个 id——它会按「名单里没有＝用户自己写的」把档位 id 读成答案，
        // 平台等于替用户编了一句答案。所以直接拒收，这条审批留在待处置，重写再交即可。
        if (freeText && (typed == null || typed.isEmpty())) {
            log.info("审批 {}：交来的是「我自己写」那一档，但正文是空的——平台不代收，也不替它编一句答案", id);
            return false;
        }
        // 降级只针对用户点的是「始终允许」那一档。以前这里对任何点选都返回第一个 allow_once 选项，
        // 于是点「拒绝」也会被回成 allow_once（ACP 那边等于替 CLI 放行了它不该放的操作），
        // 一条请求里如果有多个 allow_once（问卷 ask_user 就是每档一个方案）更是直接把用户的选择
        // 改写成了第一个方案。选项语义由点选决定，只有 always→once 这一种改写。
        String send = freeText ? clip(typed, 500)
            : ask != null && KIND_ALWAYS.equals(kindOf(opts, optionId)) ? onceOption(opts, optionId) : optionId;
        if (!db.resolveApproval(id, send, "resolved")) {
            // 超时/取消已经先一步把这条结掉：不能再记授权、也不能把用户这次点选当成有效答复。
            log.info("审批 {} 已经被另一端处置（超时或取消），这次点选不生效", id);
            return false;
        }
        // 记授权必须在唤醒等待线程之前：f.complete() 一执行，request() 的 finally 就可能把这条上下文收走，
        // 之后再取就拿到 null，用户明明点了「始终允许」却什么都没记下。
        remember(id, optionId);
        if (freeText) {
            // 这一档没有「授权」可记，回的也不是档位 id：日志要写清，否则翻账本的人会以为用户点了某个选项。
            log.info("审批 {}：用户走「我自己写」，回给等待的是这句原文（{}字）", id, send.length());
        } else if (!java.util.Objects.equals(send, optionId)) {
            log.info("审批 {}：用户点的是 {}（已记进授权表），回给 Agent 的是 {}——记忆只留平台这一份，"
                + "不让 Agent 自己再记一条", id, optionId, send);
        }
        f.complete(send);
        return true;
    }

    /**
     * 记下这一条「始终允许」。只有 kind=allow_always 的档会变成授权，拒绝和「这一次允许」都不会；
     * 键取自这条请求自己的上下文，所以「哪个 agent、哪个目录、哪个工具、是不是写档任务」四项都对得上
     * 才会复用，不会把 A 项目的放行带到 B 项目。
     * 范围＝这条任务的工作目录（见 {@link #grantScope}）：点一次「始终允许」＝这个工作区里这个工具别再问我，
     * 换个目录不该再弹。范围之外那条防线由 {@link #realPath} 守着——路径是现编的就照旧弹给人看。
     */
    private void remember(String approvalId, String optionId) {
        AgentAdapter.ApprovalPort.Ask ask = asks.get(approvalId);
        if (ask == null || optionId == null) return;
        if (!KIND_ALWAYS.equals(kindOf(ask.options(), optionId))) return;
        String dir = grantDir(ask.workdir());
        if (isBlank(ask.agentId()) || isBlank(dir) || isBlank(ask.toolName())) {
            log.info("审批 {} 点了「始终允许」，但这条请求凑不齐键（agent={} 目录={}〔任务给的 {}〕 工具={}），"
                + "平台记不了，只能由 agent 自己记（它记的那份随进程结束就没了）",
                approvalId, ask.agentId(), dir, ask.workdir(), ask.toolName());
            return;
        }
        String scope = grantScope(ask.resource(), ask.workdir());
        db.upsertGrant(ask.agentId(), dir, ask.toolName(), optionId, ask.allowWrite(), scope == null ? "" : scope);
        log.info("已记住：agent={} 目录={} 范围={} 工具={} 写档={} → 以后这个范围内的这类操作平台直接放行"
            + "（但每一轮只回「这一次允许」，agent 那边不留底），来自审批 {}",
            ask.agentId(), dir, scope == null ? "整个工作区（这条请求没报路径，如命令类工具）" : scope,
            ask.toolName(), ask.allowWrite(), approvalId);
    }

    /**
     * 授权键里的目录写法。两步归一，缺一不可：
     * ① {@link com.agenthub.core.PathKey#of} 统一反斜杠/结尾分隔符/相对路径，
     *    否则同一个目录换个写法就成两条互不相认的授权；
     * ② 勾了「独立工作树」的任务跑在 worktree 里，那是个每次新建的临时路径，
     *    按它记等于记在一条用完就删的目录上——必须映射回所属主仓库，
     *    「这个工作区的这个工具以后放行」才是用户当初点下「始终允许」时的意思。
     */
    private String grantDir(String workdir) {
        String w = com.agenthub.core.PathKey.of(workdir, cfg.root);
        if (w == null) return null;
        String repo = com.agenthub.artifact.Worktrees.repoOf(java.nio.file.Paths.get(w));
        return isBlank(repo) ? w : com.agenthub.core.PathKey.of(repo, cfg.root);
    }

    /**
     * Agent 报上来的资源路径 → 绝对化。
     *
     * <p>相对路径按<b>这条任务的工作目录</b>解，不能按平台根解：Agent 的 cwd 就是任务工作目录，
     * 按平台根解出来的绝对路径既不落在工作目录里，存进授权表也是一条永远命不中的死范围
     * （实测授权表里就躺着一条 {@code D:\d\git\cms-zhaoshang\…}——那是把 {@code d:/git/…}
     * 按 {@code D:\} 解出来的）。
     */
    private String absResource(String resource, String workdir) {
        if (isBlank(resource)) return null;
        java.nio.file.Path base = cfg.root;
        String wd = com.agenthub.core.PathKey.of(workdir, cfg.root);
        if (wd != null) base = java.nio.file.Paths.get(wd);
        return com.agenthub.core.PathKey.of(resource, base);
    }

    /**
     * 授权范围＝这条任务的工作目录。
     *
     * <p>用户点「始终允许」时心里想的是「这个工作区里这个工具以后别再问我」，
     * 不是「刚才那个文件旁边这一个目录」。按文件所在目录记，就会一份工作区里换个目录再弹一次：
     * 实测 s-44cf42a3，用户连点 5 次「始终允许」，Agent 那 5 个文件分在 5 个兄弟目录上，
     * 于是弹了 5 次（授权表里留下 5 条互不相认的窄范围）。
     *
     * <p>只有 Agent 碰的路径在工作目录<b>之外</b>时才退回按那个路径所在目录记：
     * 工作区外的路径是用户单独点过同意的那一条，不能顺手扩成整个工作区。
     */
    private String grantScope(String resource, String workdir) {
        String abs = absResource(resource, workdir);
        if (abs == null) return null;
        String wd = com.agenthub.core.PathKey.of(workdir, cfg.root);
        if (wd != null && com.agenthub.core.PathKey.isUnder(wd, abs)) return wd;
        java.nio.file.Path parent = java.nio.file.Paths.get(abs).getParent();
        return parent == null ? null : com.agenthub.core.PathKey.of(parent.toString());
    }

    /**
     * 自动放行前的一道真伪检查：Agent 报上来的路径得是真的——
     * 文件本身存在，或者它要新建的那个文件的上级目录存在（新建文件是常态，不能因此一直弹）。
     *
     * <p>两者都不成立＝这个路径是现编的（t-61811704：模型现编的一个不存在的路径被放行过一次），
     * 这种不能靠「已记住的授权」自动放行，要弹给人看。命令类工具没有路径，不适用这道检查。
     *
     * <p>这道检查<b>只守工作区之外</b>（见调用处）：工作区之内的新建路径由「整个工作区」授权罩着，
     * 不该再拿存在性去否掉用户点过的「始终允许」。
     */
    private static boolean realPath(String abs) {
        if (abs == null) return true;
        java.nio.file.Path p = java.nio.file.Paths.get(abs);
        if (java.nio.file.Files.exists(p)) return true;
        java.nio.file.Path parent = p.getParent();
        return parent != null && java.nio.file.Files.isDirectory(parent);
    }

    /**
     * 这条请求的资源路径是否落在任务工作目录之内——也就是「始终允许＝整个工作区」覆盖的范围。
     * 工作区内的新建路径（新目录、新文件）不再算「现编」；工作区外的现编路径仍照旧弹给人看。
     */
    private boolean underWorkspace(String abs, String workdir) {
        if (abs == null) return false;
        String wd = com.agenthub.core.PathKey.of(workdir, cfg.root);
        return wd != null && com.agenthub.core.PathKey.isUnder(wd, abs);
    }

    /**
     * 这一条请求命中同键下的哪条授权。同键（agent+目录+工具；写档按 {@code >=} 非对称覆盖，
     * 见 {@link Db#findGrants}）下可以有多条，各管一个资源范围：
     * ① 授权行 resource 为空＝整个工作区（命令类工具没有路径，落的就是这一档）；
     * ② 非空＝只覆盖那个目录及其子目录，落在外面的请求照样弹给用户；
     * ③ 都命中时取范围写得最具体的那条，别让一条宽授权把窄授权盖掉。
     *
     * @param path 这条请求报上来的资源路径（已绝对化）；null＝命令类工具，本来就没有路径，
     *             「没路径」不能读成「任何路径」，所以它只配命中 resource 为空那一档。
     */
    private String[] findGrantHit(AgentAdapter.ApprovalPort.Ask ask, String dir, String path) {
        String[] best = null;
        int bestLen = -1;
        for (String[] g : db.findGrants(ask.agentId(), dir, ask.toolName(), ask.allowWrite())) {
            String res = g[2] == null ? "" : g[2].trim();
            if (!res.isEmpty() && (path == null || !com.agenthub.core.PathKey.isUnder(res, path))) continue;
            if (res.length() > bestLen) { bestLen = res.length(); best = g; }
        }
        return best;
    }

    /**
     * 命中授权时实际回给 agent 的档位：优先这一轮选项里的 {@link #KIND_ONCE}，
     * 没有 once 档才退回当初记住的那个 id（宁可回 always 让这一轮过去，也不要把已经答过的操作改成拒绝）。
     */
    private static String onceOption(List<Map<String, Object>> options, String remembered) {
        if (options != null) {
            for (Map<String, Object> o : options) {
                if (KIND_ONCE.equals(String.valueOf(o.get("kind")))) {
                    String id = String.valueOf(o.get("optionId"));
                    if (!id.isBlank() && !"null".equals(id)) return id;
                }
            }
        }
        return remembered;
    }

    /** 审批中心「已记住的始终允许」列表：界面上要能看见、能撤销。 */
    public List<Map<String, Object>> grants() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String[] g : db.listGrants()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", g[0]); m.put("agentId", g[1]); m.put("workdir", g[2]); m.put("tool", g[3]);
            m.put("optionId", g[4]); m.put("allowWrite", "1".equals(g[5])); m.put("createdAt", g[6]);
            m.put("lastUsedAt", g[7]); m.put("hits", g[8]); m.put("resource", g[9]);
            out.add(m);
        }
        return out;
    }

    public boolean revokeGrant(long id) { return db.deleteGrant(id) > 0; }

    public int clearGrants() { return db.clearGrants(); }

    private String newId() { return "ap-" + UUID.randomUUID().toString().substring(0, 8); }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    /** 这一轮选项里是否有这个 optionId（命中缓存的前置校验）。 */
    private static boolean offers(List<Map<String, Object>> options, String optionId) {
        return kindOf(options, optionId) != null;
    }

    /** 留痕与回传都别被一段超长输入顶爆：截到 n 字并写明截过。 */
    private static String clip(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…（已截到 " + n + " 字）";
    }

    /**
     * 按 optionId 回这一档的 kind；<b>只有这一轮选项里没这个 id 才回 null</b>——
     * {@link #offers} 判「命中缓存的前置校验」就靠这个 null，绝不能把它和下面那种情况混成一个值。
     * 选项存在但自己没写 kind 时，{@code String.valueOf} 给的是字符串 "null"（不是 null 引用），
     * 于是 {@code KIND_ALWAYS.equals(...)} 为假：认不出档位就一律原样回给 Agent，
     * 不做 always→once 的改写，也不替用户判定成「以后都按这个来」。
     */
    private static String kindOf(List<Map<String, Object>> options, String optionId) {
        if (options == null || optionId == null) return null;
        for (Map<String, Object> o : options) {
            if (optionId.equals(String.valueOf(o.get("optionId")))) return String.valueOf(o.get("kind"));
        }
        return null;
    }
}
