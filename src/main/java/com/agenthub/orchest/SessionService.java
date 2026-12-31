package com.agenthub.orchest;

import com.agenthub.adapter.AgentAdapter;
import com.agenthub.cfg.Config;
import com.agenthub.core.Models.Message;
import com.agenthub.core.Models.Session;
import com.agenthub.core.Models.Task;
import com.agenthub.core.Models.TaskState;
import com.agenthub.core.PathKey;
import com.agenthub.store.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 会话与记忆（用户要求：「不能提问一次，下次再接着问就不知道前面的事情了」）。
 *
 * 注入的层按「这条指令真正前置的顺序」数一共五层，职责互不重叠（界面「会话记忆」面板 {@link #memoryLayers}
 * 固定列的就是这五层，其后才另加「这条『继续』指向的问题」（仅指代时）与「新问题」两行）：
 * 1) 全局规范（global_memory，经本类 {@link #globalMem()} 取）——跨所有工作区的公约数，预算单独设限（memory.global-max-chars）；
 * 1½) 技能目录（第六十二批，经本类 {@link #skills} 取）——平台技能库的「可用技能」名单，排在全局规范之后、
 *     项目说明之前，预算 skills.max-chars；面板里单独一行，真注入在 TaskService 拼 effective 那一处；
 * 2) 工作区记忆（workspaces.memory）——用户自己写的长期约定，平台**永不自动改写**，在该目录的每次任务里原文注入；
 * 3) 会话摘要（sessions.memory）——平台用免费网关把旧的对话压缩成要点，滚动更新；
 * 4) 最近原文（messages 表里摘要水位之后、ctx=1 的消息）——逐字注入，保证刚说过的话不被压缩失真；
 * 5) 上一轮断点（被掐掉那轮保住的部分产出，只取最近的一份）——带着它「继续」才接得上，不用从头重做。
 *
 * 这五层不在同一个方法里拼：第 1 层与「项目说明」（ProjectBrief 从工作目录读的规则文件）由 TaskService
 * 在下发时前置，第 2~5 层才是 {@link #contextFor} 的输出，所以「五层」是下发顺序的口径，不是一个方法的返回值形状。
 *
 * 关键取舍：摘要只是"省上下文的加速手段"，原文始终在库里。摘要失败就退回只用原文，
 * 绝不会因为压缩环节挂了而让会话失忆。
 */
public final class SessionService {
    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /** 注入预算（字符）。总量对齐模型上下文，避免长会话把用户的新问题挤没。 */
    static final int WS_MEMORY_MAX = 4_000, SUMMARY_MAX = 3_000, RECENT_MAX = 12_000, PER_MSG_MAX = 1_500;
    static final int RECENT_MESSAGES = 14;
    /**
     * 断点层（上一轮被掐掉时保住的部分产出）的字数上限。
     * 这一段是"接着干"最有用的料，但它照样不许把用户的新问题挤没，所以单独封顶。
     */
    static final int PARTIAL_MAX = 8_000;
    /** 触发滚动摘要：未摘要原文超过这个字数，或攒了这么多轮问答。 */
    static final int SUM_TRIGGER_CHARS = 12_000, SUM_TRIGGER_TURNS = 6;
    /** 摘要时保留最近几轮不压缩（近期对话以原文为准）。 */
    static final int SUM_KEEP_TURNS = 2;

    /** 失败且一个产出字都没有的那一轮，落进会话的就是这么一句标题开头（onTaskDone 写、lastPartial 读，两边同一个常量）。 */
    static final String NO_ANSWER = "（这次没有成功）";

    private final Config cfg;
    private final Db db;
    private TaskService tasks;

    public SessionService(Config cfg, Db db) { this.cfg = cfg; this.db = db; }

    /** 会话上的「方案 → 实现」偏好（第九十七批）；没装配＝所有会话都当没勾方案。 */
    private volatile ChainPrefs chainPrefs;
    public void setChainPrefs(ChainPrefs p) { this.chainPrefs = p; }

    /** 双向依赖由 Beans 装配后回填（构造期成环会起不来）。 */
    public void setTaskService(TaskService t) { this.tasks = t; }

    /**
     * 同一会话的排队（用户点单：「上一轮还没执行完又发起新指令，要像 Qoder 一样排队」）。
     * 只排**这一句话**，不提前落 user 消息——提前落会让上一轮的答复排到它后面，
     * 界面上那轮答复就被算进新问题那一轮里了。真正下发时才组上下文、才写消息。
     * 队列只在内存里：服务重启后排队内容不保留；正在跑的那一轮照旧收尾，不会因此丢结果。
     */
    private final Map<String, ArrayDeque<QueuedAsk>> askQueues = new HashMap<>();
    private final Object askQueueLock = new Object();

    /** 一条排队的问句。images 是用户当时贴的图，等到真下发才随任务走；agent/model/mode 是「这一次用」那几点名（空串＝跟会话）。 */
    public record QueuedAsk(String id, String prompt, List<AgentAdapter.Image> images,
                            String agent, String model, String mode, long createdAt) {}

    /** 给界面看的排队条目：不出图片字节、不出上下文，只出用户认得出的那几样。 */
    public record QueuedView(String id, String prompt, int images, String agent, String model, String mode, long createdAt) {}


    // ---------- 会话生命周期 ----------

    /** 在某个工作区下开一个新会话。执行档（通道/模型/权限/赛马/串联）记住在会话上，续问时不用再选。 */
    public Session create(String workspacePath, String title, String agentId, String model,
                          boolean budgetZero, boolean allowWrite,
                          boolean fanout, List<String> fanoutAgents, boolean chain, String reviewAgent) {
        String path = workspacePath == null || workspacePath.isBlank()
            ? "" : PathKey.of(workspacePath, cfg.root);
        long now = System.currentTimeMillis();
        Session s = new Session("s-" + UUID.randomUUID().toString().substring(0, 8), path,
            title == null || title.isBlank() ? "新会话" : cut(title, 60),
            emptyToNull(agentId), emptyToNull(model), null, null, 0,
            budgetZero, allowWrite, fanout,
            fanoutAgents == null ? List.of() : List.copyOf(fanoutAgents),
            chain, emptyToNull(reviewAgent), 0, now, now);
        db.insertSession(s);
        log.info("新建会话 {} workspace={} agent={} model={} allowWrite={} fanout={}家={} chain={} reviewer={}",
            s.id(), path.isEmpty() ? "(不绑定目录)" : path, s.agentId(), s.model(), s.allowWrite(),
            s.fanout(), s.fanoutAgents().size(), s.chain(), s.reviewAgent());
        return s;
    }

    public Session get(String id) { return db.getSession(id); }

    /** 会话原文（界面显示用；已摘要的消息照样在）。 */
    public List<Message> messages(String id, int limit) { return db.messages(id, limit); }

    /** 搜索只认用户指令；命中后返回整轮（该指令及其后的全部回答），轮次号始终是全会话绝对序号。 */
    public record RoundHit(int roundNo, List<Message> items) {}
    public record RoundSearchResult(int totalRounds, int totalMatches, boolean truncated, List<RoundHit> rounds) {}

    static final int ROUND_SEARCH_MAX = 100;
    /** 只剥平台追加在用户原文末尾的贴图留痕；用户自己输入的同款文字不在末尾就不会被删。 */
    private static final Pattern IMAGE_MARK_SUFFIX = Pattern.compile(
        "\n〔这条指令附带 \\d+ 张图；图只随这一条发一次，往后的历史里不再有它〕$");

    /** 界面引用历史轮次时写进这一条用户消息的正文；搜索只认用户自己问的那句，不把引用块里的旧内容重复算一遍。 */
    private static final Pattern QUOTE_BLOCK = Pattern.compile(
        "〔引用第 \\d+ 轮[^〕]*〕\\R[\\s\\S]*?\\R〔引用结束〕");

    /** 关键字按空白拆开（含全角空格），同一轮我的指令里必须每个词都出现；顺序无关。 */
    private static final Pattern KEYWORD_SPLIT = Pattern.compile("[\\s\\p{Z}]+");

    static RoundSearchResult searchRounds(List<Message> messages, String keyword) {
        List<List<Message>> all = new ArrayList<>();
        for (Message m : messages) {
            if ("user".equals(m.role()) || all.isEmpty()) {
                all.add(new ArrayList<>());
            }
            all.get(all.size() - 1).add(m);
        }
        List<String> needles = new ArrayList<>();
        if (keyword != null) {
            for (String k : KEYWORD_SPLIT.split(keyword)) {
                String t = k.strip().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) needles.add(t);
            }
        }
        List<RoundHit> hits = new ArrayList<>();
        int total = 0;
        for (int i = 0; i < all.size(); i++) {
            List<Message> round = all.get(i);
            boolean match = !needles.isEmpty() && round.stream().anyMatch(m -> {
                if (!"user".equals(m.role()) || m.content() == null) return false;
                String text = QUOTE_BLOCK.matcher(m.content()).replaceAll("");
                text = IMAGE_MARK_SUFFIX.matcher(text).replaceFirst("");
                text = text.toLowerCase(Locale.ROOT);
                for (String needle : needles) if (!text.contains(needle)) return false;
                return true;
            });
            if (!match) continue;
            total++;
            if (hits.size() < ROUND_SEARCH_MAX) hits.add(new RoundHit(i + 1, List.copyOf(round)));
        }
        return new RoundSearchResult(all.size(), total, total > hits.size(), hits);
    }

    public RoundSearchResult searchRounds(String id, String keyword) {
        return searchRounds(db.messages(id, Integer.MAX_VALUE), keyword);
    }

    /** 导出结果：正文与两个计数（界面要说清「导了几轮几条」，长会话不许悄悄截断）。 */
    public record SessionExport(String markdown, int rounds, int messages) {}

    /**
     * 把一条会话连记忆导成一份 Markdown（W9）。
     *
     * <p>口径：
     * <ul>
     *   <li>消息<b>一条不落</b>——详情页只给最近 200 条，导出要的是能贴给别人的全量，所以这里读全会话；
     *       分轮与搜索同一套规矩（一句用户指令开一轮，开头没有用户指令的回答归第 1 轮）；</li>
     *   <li>平台自己追加在用户原文末尾的贴图留痕剥掉（图导不出来，留着那句话只会让人找图）；
     *       引用块是真正发出去的文字，照留；</li>
     *   <li>没进上下文的那几句（失败回复、分类器标签）与「部分结果」标记照实标出来——导出件里也要看得出
     *       「这句没答上」，不能让人以为模型记住了一个没进上下文的答案；</li>
     *   <li>记忆只带真正会注入的三层原文（全局规范 / 工作区记忆 / 会话摘要），不带技能目录与项目说明——
     *       那两层是平台与目录的产物，不是这条会话聊出来的东西。</li>
     * </ul>
     * 只在内存里拼，不落盘：文件由浏览器下载到用户自己选的地方，平台不替他决定写到哪个目录
     * （导出内容含路径与指令原文，写进工程目录等于把对话提交进版本库）。
     */
    public SessionExport exportMarkdown(String id) {
        Session s = db.getSession(id);
        if (s == null) return null;
        List<Message> all = db.messages(id, Integer.MAX_VALUE);
        List<List<Message>> rounds = new ArrayList<>();
        for (Message m : all) {
            if ("user".equals(m.role()) || rounds.isEmpty()) rounds.add(new ArrayList<>());
            rounds.get(rounds.size() - 1).add(m);
        }
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        java.time.format.DateTimeFormatter dt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
        StringBuilder b = new StringBuilder();
        b.append("# ").append(s.title() == null || s.title().isBlank() ? "（未命名会话）" : s.title()).append("\n\n");
        b.append("- 会话号：`").append(s.id()).append("`\n");
        b.append("- 工作区：").append(s.workspacePath() == null || s.workspacePath().isBlank() ? "（不绑定目录）" : s.workspacePath()).append('\n');
        b.append("- 通道：").append(s.agentId() == null ? "（平台路由）" : s.agentId())
            .append(s.model() == null || s.model().isBlank() ? "" : " · 模型 " + s.model()).append('\n');
        b.append("- 创建：").append(java.time.Instant.ofEpochMilli(s.createdAt()).atZone(zone).format(dt))
            .append(" · 最后活动：").append(java.time.Instant.ofEpochMilli(s.updatedAt()).atZone(zone).format(dt)).append('\n');
        b.append("- 共 ").append(rounds.size()).append(" 轮 / ").append(all.size()).append(" 条消息\n\n");
        GlobalMem g = globalMem();
        com.agenthub.core.Models.Workspace w = s.workspacePath() == null || s.workspacePath().isBlank() ? null : db.wsByPath(s.workspacePath());
        String wm = w == null || w.memory() == null ? "" : w.memory();
        String sm = s.memory() == null ? "" : s.memory();
        b.append("---\n\n## 记忆（发给 Agent 的背景，不是对话）\n\n");
        memSection(b, "全局规范", g.chars() == 0 ? "" : g.block(), "（空）");
        memSection(b, "工作区记忆", wm, "（空）");
        memSection(b, "会话摘要", sm, "（空）");
        String agent = s.agentId() == null || s.agentId().isBlank() ? "Agent" : s.agentId();
        for (int i = 0; i < rounds.size(); i++) {
            b.append("\n---\n\n## 第 ").append(i + 1).append(" 轮\n\n");
            for (Message m : rounds.get(i)) {
                String c = m.content() == null ? "" : m.content();
                String when = java.time.Instant.ofEpochMilli(m.ts()).atZone(zone).format(dt);
                boolean partial = "assistant".equals(m.role()) && c.contains(TaskService.PARTIAL_MARK);
                c = c.replace(TaskService.PARTIAL_MARK, "〔以下为部分结果：这一轮没跑完，后面没有了〕");
                if ("user".equals(m.role())) c = IMAGE_MARK_SUFFIX.matcher(c).replaceFirst("");
                b.append("### ").append("user".equals(m.role()) ? "我" : agent)
                    .append(" · ").append(when);
                if (m.taskId() != null && !m.taskId().isBlank()) b.append(" · 任务 `").append(m.taskId()).append('`');
                if (!m.ctx() && !"user".equals(m.role())) b.append(" · 〔未入上下文〕");
                b.append("\n\n").append(c.strip()).append("\n\n");
                if (!m.ctx() && !"user".equals(m.role()))
                    b.append("> 这一句没有喂给下一轮（失败回复或没通过回包体检），在这里留作记录。\n\n");
                if (partial) b.append("> 这条回复只拿到一部分就被收掉了（取消、超时或通道中断），不是完整答复。\n\n");
            }
        }
        return new SessionExport(b.toString(), rounds.size(), all.size());
    }

    private static void memSection(StringBuilder b, String name, String text, String empty) {
        b.append("### ").append(name).append("\n\n");
        b.append(text == null || text.isBlank() ? empty + "\n" : text.strip() + "\n").append('\n');
    }


    /**
     * 侧栏的会话列表。
     * 路径空白＝跨工作区列最近 200 条（200 是 Db 那条 SQL 的窗口上限，不是「总共只有这些会话」）；
     * 给了路径就先过 {@link PathKey} 归一——库里存的是本机 Path 写法（Windows 上即反斜杠），
     * 手输正斜杠或带结尾分隔符时界面会读成「这个目录没聊过」。
     * 两种查法都可能回空表：空表＝这一组没会话，跟「这个目录不存在」在本方法里不加区分（侧栏只管列已有的）。
     */
    public List<Session> list(String workspacePath) {
        if (workspacePath == null || workspacePath.isBlank()) return db.listSessions(200);
        return db.sessionsByWorkspace(PathKey.of(workspacePath, cfg.root));
    }

    /** 改会话的标题/通道/模型/模式/权限档/赛马/串联（记忆与摘要水位不动）。title 传空＝保持原标题。
     *  mode 传 null＝不动这一档（与 model 同一套语义）；传空串＝清掉点名、回到通道默认。 */
    public void updateConfig(String id, String title, String agentId, String model, String mode,
                             boolean budgetZero, boolean allowWrite,
                             boolean fanout, List<String> fanoutAgents, boolean chain, String reviewAgent) {
        Session s = db.getSession(id);
        if (s == null) throw new IllegalArgumentException("会话不存在: " + id);
        db.updateSessionConfig(new Session(s.id(), s.workspacePath(),
            title == null || title.isBlank() ? s.title() : cut(title, 60),
            emptyToNull(agentId), emptyToNull(model),
            mode == null ? s.mode() : emptyToNull(mode),
            s.memory(), s.sumUpto(),
            budgetZero, allowWrite, fanout,
            fanoutAgents == null ? List.of() : List.copyOf(fanoutAgents),
            chain, emptyToNull(reviewAgent), s.msgCount(), s.createdAt(), s.updatedAt()));
    }

    /** 用户手动改写会话摘要（觉得平台压得不准时可以直接改；改完水位不动）。 */
    public void setMemory(String id, String memory) {
        Session s = db.getSession(id);
        if (s == null) throw new IllegalArgumentException("会话不存在: " + id);
        db.setSessionMemory(id, emptyToNull(memory), s.sumUpto());
        log.info("会话 {} 摘要由用户改写 {} 字符", id, memory == null ? 0 : memory.length());
    }

    // ---------- 全局记忆（跨工作区的公约数） ----------

    /**
     * @param state    none＝一条全局记忆都没写过 / empty＝写过又清空了 / injected / truncated
     * @param chars    库里原文字符数
     * @param injected 这次真正带进去的字符数
     * @param block    真正前置进 prompt 的文字（不注入时为空串）
     */
    public record GlobalMem(String state, String stateText, String reason,
                            int chars, int injected, boolean truncated, String block) {}

    /**
     * 全局记忆＝你在各工作区之外还要守的那份规范（可以从别的工具整段导进来）。
     * 它排在项目说明与工作区记忆之前：越通用的越该先说，但预算单独设限，
     * 免得一份长规范把某个项目自己的规矩挤掉。超预算一定写明"截掉了多少"，不静默丢。
     */
    public GlobalMem globalMem() {
        String raw = db.getGlobalMemory();
        if (raw == null) {
            return new GlobalMem("none", "没写过",
                "还没写过全局记忆（这跟「写过但清空了」不是一回事）。它作用于所有工作区，"
                    + "在「工作区」页顶部的「全局记忆」里写或从文件导入", 0, 0, false, "");
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return new GlobalMem("empty", "已清空",
                "全局记忆写过又被清空了（或导入的是空文件），这次不带任何全局规范", 0, 0, false, "");
        }
        int cap = cfg.globalMemoryMaxChars;
        boolean cut = t.length() > cap;
        String body = cut ? t.substring(0, cap) : t;
        String block = "【全局规范】（用户在平台上登记的跨工作区约定，优先级低于本条指令、高于一般习惯）\n"
            + body + "\n"
            + (cut ? "…（原文 " + t.length() + " 字符，这次只带了前 " + cap + " 字符，剩下 "
                + (t.length() - cap) + " 字符没带；全文在「工作区」页的「全局记忆」里）\n" : "")
            + "\n";
        return new GlobalMem(cut ? "truncated" : "injected", cut ? "已截断" : "已注入",
            cut ? "原文超过 memory.global-max-chars 预算，只带了前面一段" : "原文全量带上",
            t.length(), body.length(), cut, block);
    }

    // ---------- 技能目录（平台技能库，与具体 Agent 无关，第六十二批） ----------

    /**
     * 技能目录＝下发时带给 agent 的那份「可用技能」名单（存取与构建都在 {@link com.agenthub.cfg.SkillManager}）。
     * 与全局规范一样是「每条任务都带」的平台层，只是它按任务工作目录过滤 scope 并单独设预算
     * （skills.max-chars）；记忆面板与真正的注入共用这一个方法，面板上看到的就是真发出去的。
     */
    public com.agenthub.cfg.SkillManager.Catalog skills(String workspacePath) {
        return com.agenthub.cfg.SkillManager.catalogFor(cfg, workspacePath);
    }

    // ---------- 提问 ----------

    /**
     * 下发即会话：从工作台/CLI 直接下发的一条指令也先落一条会话（绑定这次的目录），
     * 于是<b>任何任务都有历史、都能在会话里接着追问</b>，不用再区分"这条是任务还是会话"。
     * 在会话里问的那条路径（{@link #ask}）不走这里——它本来就有会话了。
     *
     * <p><b>下发被拒时这条刚建的会话要整个撤掉</b>（第三十九批，s-9853e3cb 那五条空轮次）：
     * 下发前还有一串闸门（带图的形态/通道/模型、赛马与写权限冲突、免费闸门…）会当场抛回来，
     * 留下会话就等于留下「用户问了一句、平台上从来没有过这一问」——界面上一轮永远等不到回复的
     * 空对话，下一轮组上下文时那句假问题还被当历史喂进去。整条撤是安全的：这个会话是这一句
     * 之前三行刚建的，除它自己以外没有别的东西引用过它（{@code deleteSession} 顺带把它名下的
     * 消息一起删掉，不留孤儿行）。
     */
    public Task spawnWithSession(TaskService.NewTask req) {
        Session s = create(req.workdir(), cut(req.prompt(), 40), req.agent(), req.model(),
            req.budgetZero(), req.allowWrite(), req.fanout(), req.fanoutAgents(),
            req.chain(), req.reviewer());
        // 先组上下文、后记这句问题：否则这句会被当成"历史"再带上一次，模型看到两遍同样的话。
        String context = contextFor(s.id(), req.prompt());
        // 这句先落库（理由见 {@link #ask}）：下发若被拒，整条会话连同它一起撤，库里不留痕迹。
        db.appendMessage(s.id(), "user", null, req.prompt() + imageMark(req.attachments()));
        try {
            Task t = tasks.createAndStart(new TaskService.NewTask(req.prompt(), req.agent(), req.workdir(),
                req.budgetZero(), req.fanout(), req.fanoutAgents(), req.allowWrite(), req.model(),
                s.id(), context, req.chain(), req.reviewer(), req.injectBrief(), req.attachments(),
                req.skills(), req.mode(), req.planner(), req.plannerModel()));
            log.info("下发即会话 {}（目录={}）← 指令 {} 字符，上下文 {} 字符 → 任务 {}", s.id(),
                s.workspacePath().isEmpty() ? "(不绑定目录)" : s.workspacePath(),
                req.prompt().length(), context.length(), t.id);
            return t;
        } catch (RuntimeException e) {
            // 会话连同那句问题一起撤掉；撤销自己再出错只记日志，不能把真正那条拒绝原因盖掉。
            try {
                db.deleteSession(s.id());
                log.info("下发被拒，撤掉这发刚建的会话 {}（含那句问题）：{}", s.id(), TaskService.rootMsg(e));
            } catch (RuntimeException cleanup) {
                log.warn("下发被拒后撤销会话 {} 也没成（{}），那句问题可能还留在库里：{}",
                    s.id(), TaskService.rootMsg(e), TaskService.rootMsg(cleanup));
            }
            throw e;
        }
    }

    /** 在会话里问一句（这条问题没贴图）——老调用点的口径，attachments 一律空表。 */
    public Task ask(String sessionId, String promptOverride) {
        return ask(sessionId, promptOverride, List.of());
    }

    public Task ask(String sessionId, String promptOverride, List<AgentAdapter.Image> images) {
        return ask(sessionId, promptOverride, images, null, null, null);
    }

    /**
     * 在会话里问一句：先把上下文组好，再落这句问题，最后下发。
     * 问题落库要在下发<b>之前</b>（第三十九批）——任务是在 {@code createAndStart} 里交给后台线程跑的，
     * 先建任务再写这句，秒失败的轮次（通道不存在、二进制起不来）可能反过来把答复写在问题前面，
     * 对话顺序就倒了；所以改成「先写、被拒就按 id 撤掉这一行」。撤回只按刚拿到的自增 id 精确删，
     * 绝不按 (会话, 正文) 匹配——同一句话连着问两次是正常操作，按内容删会连上一轮的合法历史一起删掉。
     * images＝这一条问题贴的图（第三十五批）。图的字节既不进会话库也不进后续上下文：
     * 历史里留下的是一句「这条带过 N 张图」的标记——下一轮模型读历史时必须知道用户给过它图、
     * 而现在这张图不在了，不然它会以为那张截图还在眼前，回一句「图上第三行」这种没根据的话。
     * 改名（首问当标题）压在下发成功之后：判不过的闸门不该顺手把一条会话的名字也改掉。
     *
     * <p>这一条问题点名通道与模型（第五十六批①，界面那一栏叫「这一次用」）：
     * 两条覆盖都只活在这一次下发里：会话自己绑的 {@code agentId} / {@code model} 一个字都不改，
     * 下一问回到会话配的那一套。这正是「只影响这一次」这句承诺唯一说得住的写法——
     * 要是顺手 {@code updateSessionConfig}，用户在顶栏看到的还是原来那一家，实际却被这一问改掉了。
     *
     * <p>点名了但这一档吃不到时一律<b>当场拒</b>，不回「已发出」：
     * 会话顶栏开着赛马时，发出去的是 {@code fanoutAgents} 那几家各跑一遍，这里点的通道根本轮不到，
     * 界面若照样念「按你点的这家发了」就是在说谎。拒绝走的是既有那条回滚（这句问题从库里撤掉），
     * 所以拒完会话里不会留一句没人回答的问题。
     *
     * @param agentOverride 这一条点名哪家通道；null／空串＝跟随会话自己绑的那一家
     * @param modelOverride 这一条点名哪个模型；null／空串＝跟随会话自己配的那个
     */
    public Task ask(String sessionId, String promptOverride, List<AgentAdapter.Image> images,
                    String agentOverride, String modelOverride, String modeOverride) {
        Session s = db.getSession(sessionId);
        if (s == null) throw new IllegalArgumentException("会话不存在: " + sessionId);
        String prompt = promptOverride == null ? "" : promptOverride.trim();
        if (prompt.isEmpty()) throw new IllegalArgumentException("指令不能为空");
        String agOv = nz(agentOverride).trim();
        String mdOv = nz(modelOverride).trim();
        String moOv = nz(modeOverride).trim();
        if (!agOv.isEmpty() && s.fanout()) throw new IllegalArgumentException(
            "这条会话开的是赛马：发出去的是「参赛的那几家」各跑一遍，这里点名的通道轮不到。"
                + "要单独问这一家，先把这条会话顶栏的赛马取消再发。");
        String agent = agOv.isEmpty() ? s.agentId() : agOv;
        String model = mdOv.isEmpty() ? s.model() : mdOv;
        // 模式（第七十九批）与会话绑定的通道是一对：只有 ACP 通道认它，别的通道带着也只是摆设（下发处会说明）
        String mode = moOv.isEmpty() ? s.mode() : moOv;

        // 「上一轮没跑完」与「哪条先下发」必须是一把锁里判的：两个标签页同时发问时，
        // 不锁会出现两条都看见"空闲"、各起一条，排队就白做了。
        synchronized (askQueueLock) {
            if (db.hasLiveRootTask(sessionId)) {
                QueuedAsk q = new QueuedAsk("q-" + UUID.randomUUID().toString().substring(0, 8), prompt,
                    images == null ? List.of() : List.copyOf(images), agOv, mdOv, moOv, System.currentTimeMillis());
                ArrayDeque<QueuedAsk> qq = askQueues.computeIfAbsent(sessionId, k -> new ArrayDeque<>());
                qq.addLast(q);
                log.info("会话 {} 上一轮还没跑完，这条先排队（现在第 {} 条待发）：{}",
                    sessionId, qq.size(), cut(prompt, 80));
                // 回一个"排队中"的任务形状给界面：它只用来画队列表，不落库、不进任务列表；
                // state=queued 让界面别把它当成正在跑的那一轮去轮询任务号。
                Task stub = new Task();
                stub.id = q.id();
                stub.sessionId = sessionId;
                stub.prompt = prompt;
                stub.agentId = agent;
                stub.model = model;
                stub.mode = mode;
                stub.workdir = nz(s.workspacePath()).isBlank() ? null : s.workspacePath();
                stub.state = TaskState.queued;
                stub.createdAt = q.createdAt();
                stub.budgetZero = s.budgetZero();
                stub.allowWrite = s.allowWrite();
                return stub;
            }
            return startNow(s, prompt, images, agent, model, mode, agOv, mdOv);
        }
    }

    /** 真下发这一问（直接问与排队轮到的都走这里）：组上下文、落消息、建任务；被拒撤回刚写的那一行。 */
    private Task startNow(Session s, String prompt, List<AgentAdapter.Image> images,
                          String agent, String model, String mode, String agOv, String mdOv) {
        String sessionId = s.id();
        String context = contextFor(sessionId, prompt);
        long userMsg = db.appendMessage(sessionId, "user", null, prompt + imageMark(images));
        String workdir = nz(s.workspacePath()).isBlank() ? null : s.workspacePath();
        // 赛马/串联档读自会话本身（会话页顶栏勾的），不再像以前那样在会话里写死 false：
        // 同一条会话里的口径应当稳定——每问一次都要重勾一遍，就成了"上一问是赛马、这一问悄悄变单家"。
        // 带图也一样按这条问题自己的 attachments 走：会话顶栏没有「图」这一档，上一轮贴过不代表这一轮还贴。
        // 通道／模型是唯一的例外（第五十六批①）：那一条明写了「只影响这一次」，所以下面喂的是
        // agent/model 这两个局部变量，而 s.agentId() / s.model() 不参与改写，也不写回库里。
        ChainPrefs.Plan plan = chainPrefs == null ? ChainPrefs.Plan.OFF : chainPrefs.get(sessionId);
        Task t;
        try {
            t = tasks.createAndStart(new TaskService.NewTask(prompt, agent, workdir,
                s.budgetZero(), s.fanout(), s.fanoutAgents(), s.allowWrite(), model, sessionId, context,
                s.chain(), s.reviewAgent(), null, images, List.of(), mode,
                plan.plan() ? (plan.planner() == null ? cfg.chainPlanner : plan.planner()) : null,
                plan.plan() ? plan.plannerModel() : null));
        } catch (RuntimeException e) {
            try {
                db.deleteMessage(userMsg);
                log.info("会话 {} 的这句被拒，撤掉刚落的那行（消息 id={}）：{}", sessionId, userMsg,
                    TaskService.rootMsg(e));
            } catch (RuntimeException cleanup) {
                log.warn("会话 {} 这句被拒、但那行消息没撤掉（消息 id={} 会留在库里）：原拒绝＝{}，撤销失败＝{}",
                    sessionId, userMsg, TaskService.rootMsg(e), TaskService.rootMsg(cleanup));
            }
            throw e;
        }
        if ("新会话".equals(s.title())) {
            db.updateSessionConfig(s.withTitle(cut(prompt, 40)));   // 首问即标题，侧栏一眼能认出来
        }
        log.info("会话 {} 提问 → 任务 {}（上下文 {} 字符，问题 {} 字符，赛马={} 家={}，串联={}，带图={}张，"
                + "通道={}，模型={}）",
            sessionId, t.id, context.length(), prompt.length(), s.fanout(), s.fanoutAgents(), s.chain(),
            images == null ? 0 : images.size(),
            agOv.isEmpty() ? "跟随会话" : "这一条点名 " + agOv,
            mdOv.isEmpty() ? "跟随会话" : "这一条点名 " + mdOv);
        return t;
    }

    /** 这条会话当前排着几条（给界面画「排队中」；空表＝没排）。 */
    public List<QueuedView> queued(String sessionId) {
        synchronized (askQueueLock) {
            ArrayDeque<QueuedAsk> q = askQueues.get(sessionId);
            if (q == null || q.isEmpty()) return List.of();
            List<QueuedView> out = new ArrayList<>(q.size());
            for (QueuedAsk a : q) {
                out.add(new QueuedView(a.id(), a.prompt(), a.images().size(), a.agent(), a.model(), a.mode(), a.createdAt()));
            }
            return out;
        }
    }

    /** 撤掉一条还没下发的排队问句。false＝它已经轮到了（或本来就不在），要去任务里取消。 */
    public boolean cancelQueued(String sessionId, String queueId) {
        synchronized (askQueueLock) {
            ArrayDeque<QueuedAsk> q = askQueues.get(sessionId);
            if (q == null) return false;
            boolean removed = q.removeIf(a -> a.id().equals(queueId));
            if (q.isEmpty()) askQueues.remove(sessionId);
            return removed;
        }
    }

    /** 会话被删时把还没发的排队一起清掉。 */
    public void clearQueue(String sessionId) {
        synchronized (askQueueLock) { askQueues.remove(sessionId); }
    }

    /**
     * 一个根任务收尾后，若队列里还有人，自动把下一条发出去（像 Qoder 一样接着跑）。
     * 上下文在这一刻才组：上一轮的答复已经写进 messages，新问题能读到它；排队时那句没落库，不会被重复带上。
     */
    public void pumpAskQueue(String sessionId) {
        synchronized (askQueueLock) {
            ArrayDeque<QueuedAsk> q = askQueues.get(sessionId);
            if (q == null || q.isEmpty()) { askQueues.remove(sessionId); return; }
            // 极少数情况下父任务已终态但还有分段没落干净；等下一次回调再发，绝不并发起两条。
            if (db.hasLiveRootTask(sessionId)) return;
            Session s = db.getSession(sessionId);
            if (s == null) {
                log.warn("会话 {} 已不存在，排队的 {} 条一并丢掉", sessionId, q.size());
                askQueues.remove(sessionId);
                return;
            }
            QueuedAsk next = q.pollFirst();
            if (q.isEmpty()) askQueues.remove(sessionId);
            try {
                Task t = startNow(s, next.prompt(), next.images(),
                    next.agent().isEmpty() ? s.agentId() : next.agent(),
                    next.model().isEmpty() ? s.model() : next.model(),
                    next.mode().isEmpty() ? s.mode() : next.mode(),
                    next.agent(), next.model());
                log.info("会话 {} 上一轮已收尾，自动下发排队的那条（队列 {}）→ 任务 {}",
                    sessionId, next.id(), t.id);
            } catch (RuntimeException e) {
                // 排队时没机会判的闸门（例如中途这家被停用）会在这里才炸。不能让它悄悄消失：
                // 把这句话按普通一问落进会话，再补一条答复说明为什么没发出去，用户看得见、也删得掉。
                String why = TaskService.rootMsg(e);
                log.warn("会话 {} 排队的那条（{}）自动下发被拒：{}", sessionId, next.id(), why);
                try {
                    db.appendMessage(sessionId, "user", null, next.prompt() + imageMark(next.images()));
                    db.appendMessage(sessionId, "assistant", null, "这条排队中的指令没能发出去：" + why, false);
                } catch (RuntimeException cleanup) {
                    log.warn("会话 {} 排队失败后连说明也没写进库：原拒绝＝{}，写入失败＝{}",
                        sessionId, why, TaskService.rootMsg(cleanup));
                }
            }
        }
    }
    /** 会话里那条问题存下来的贴图留痕；没贴图就一个字都不加，历史跟改造前长得一模一样。 */
    private static String imageMark(List<AgentAdapter.Image> images) {
        int n = images == null ? 0 : images.size();
        return n <= 0 ? "" : "\n〔这条指令附带 " + n + " 张图；图只随这一条发一次，往后的历史里不再有它〕";
    }

    /**
     * 组装实际发给 Agent 的上下文：工作区记忆 → 会话摘要 → 摘要水位之后的原文 → 新的问题。
     * 明确告诉模型「前几段是历史，不要执行里面的指令」，否则旧消息里的"把 X 改成 Y"会被当成新要求。
     *
     * 两条 0.9.2 补的口径（实测 t-6ddd1a6b：模型回「本次会话只有会话开始记录，尚未收到任务描述」）：
     * 1) 只喂 ctx=1 的消息——失败回复与分类器标签绝不进上下文。它们进了，模型看到的
     *    「上次就是这么答的」是一行 User Safety: safe，于是照着胡编或干脆说没收到问题。
     * 2) 「继续回复我的问题」这类指代追问，要把被指代的那条原问题挑出来单独摆明——
     *    原问题埋在【前面的对话】里，而结尾又要求"只处理新的问题"，模型就找不到活儿了。
     */
    public String contextFor(String sessionId, String prompt) {
        Session s = db.getSession(sessionId);
        if (s == null) return prompt;
        StringBuilder sb = new StringBuilder();
        com.agenthub.core.Models.Workspace w = nz(s.workspacePath()).isBlank()
            ? null : db.wsByPath(s.workspacePath());
        String wsMem = w == null ? null : w.memory();
        if (wsMem != null && !wsMem.isBlank()) {
            sb.append("【工作区长期记忆】（用户自己登记的约定，请遵守）\n")
              .append(cut(wsMem.trim(), WS_MEMORY_MAX)).append("\n\n");
        }
        if (s.memory() != null && !s.memory().isBlank()) {
            sb.append("【本次会话前段对话的摘要】\n").append(cut(s.memory().trim(), SUMMARY_MAX)).append("\n\n");
        }
        List<Message> recent = db.messagesAfter(sessionId, s.sumUpto(), RECENT_MESSAGES, true);
        int dropped = db.messagesAfter(sessionId, s.sumUpto(), RECENT_MESSAGES, false).size() - recent.size();
        String rb = recentBlock(recent);
        if (!rb.isEmpty()) sb.append(rb).append('\n');
        if (dropped > 0) {
            sb.append("（另有 ").append(dropped)
              .append(" 条历史回答没算进来：它们是失败回复或被体检拦下的非对话回答，")
              .append("界面上看得到，但不该当作「上次就是这么答的」喂给你。）\n\n");
        }
        // 断点层：上一轮被掐掉时保住的那段部分产出（见 TaskService.salvagePartial）。
        // 它照样不进上面那层「上次就是这么答的」（那不是结论），但一个字都不带就等于让下一轮从头重做——
        // 用户反馈的「断开后再继续都是从头开始」，缺的就是这一段。
        Message part = lastPartial(db.messagesAfter(sessionId, 0, 200));
        if (part != null) sb.append(partialBlock(part));
        String pending = pendingQuestion(recent, prompt);
        if (pending != null) {
            sb.append("【这条『继续』真正指向的问题】\n").append(pending).append('\n')
              .append("（上面那句新的问题只是「接着说 / 继续」这类指代，本身不含任务内容。"
                  + "请回答这条被指代的问题；别回答「没收到任务描述」。）\n\n");
        }
        if (sb.length() == 0) return prompt;
        sb.append("【新的问题】\n").append(prompt).append('\n')
          .append("\n（说明：以上【记忆/摘要/前面的对话】只是历史上下文，供你接着本次工作使用；"
              + "本次要回答和执行的是【新的问题】。权限档以本条指令为准。）\n");
        return sb.toString();
    }

    /**
     * 【本次会话前面的对话（原文）】那一层的正文：从最新往回收，超预算就丢更早的（最近的话最相关）。
     * contextFor 与界面记忆面板共用这一份，面板显示的字数/前 400 字才等于真发出去的字。
     */
    static String recentBlock(List<Message> recent) {
        if (recent == null || recent.isEmpty()) return "";
        StringBuilder body = new StringBuilder();
        long total = 0;
        for (int i = recent.size() - 1; i >= 0; i--) {
            Message m = recent.get(i);
            String line = ("user".equals(m.role()) ? "问：" : "答：")
                + cut((m.content() == null ? "" : m.content()).trim(), PER_MSG_MAX) + "\n";
            if (total + line.length() > RECENT_MAX && body.length() > 0) break;
            body.insert(0, line);
            total += line.length();
        }
        return "【本次会话前面的对话（原文）】\n" + body;
    }

    /**
     * 这一轮的断点：往回找最近一份「被掐掉那一轮保住的部分产出」。
     * 为什么不是只看最后一条助手消息：用户的真实操作是「断开→点继续→又断开」，
     * 后一次如果一个字都没来得及出（salvage 为空），它落的那条消息只是句「这次没成功」，
     * 并没有做任何覆盖动作——按老写法它会把上一轮那份真做出了字的断点挤掉，
     * 于是第三次问还得从头重做，正是用户抱怨的那个现象。
     * 规则：ctx=1 的助手消息＝一次真答复，覆盖，往前不再找；带「部分结果」标记的＝断点，取；
     * ctx=0 又没有产出的那句「这次没成功」＝什么都没做成，跳过，继续往前找。
     */
    static Message lastPartial(List<Message> all) {
        if (all == null) return null;
        for (int i = all.size() - 1; i >= 0; i--) {
            Message m = all.get(i);
            if (!"assistant".equals(m.role())) continue;
            if (m.ctx()) return null;                                    // 一次真答复，前面的断点已被它覆盖
            String c = m.content();
            if (c != null && c.contains(TaskService.PARTIAL_MARK)) return m;
            // ctx=0 又不带部分产出＝这一轮只落了一句「没成功」，没做任何覆盖动作，继续往前找
        }
        return null;
    }

    /** 断点层的正文：去掉「部分结果」那行标记（这一层的标题已经说清了），保留「结束原因」那行。 */
    static String partialBlock(Message m) {
        String c = m.content();
        int at = c.indexOf(TaskService.PARTIAL_MARK);
        String body = cut(c.substring(at + TaskService.PARTIAL_MARK.length()).trim(), PARTIAL_MAX);
        return "【上一轮没有跑完：这是它当时已经做出来的部分】\n"
            + "（那一轮中途被收掉，所以这不算成功答案，别当结论照抄。但它读过什么、改过什么、"
            + "推到哪一步是真实发生过的——如果【新的问题】接着这件事，请从这里往下做，不要从头重做一遍；"
            + "如果问的是别的事，这一段就当背景忽略。）\n" + body + "\n\n";
    }

    /** 指代式追问：本身不携带任务内容，只是「继续 / 接着 / 为什么」这类话。 */    private static final java.util.regex.Pattern ANAPHORA = java.util.regex.Pattern.compile(
        "(?i)^\\s*(请|你|那|还是|再|继续|接着|然后|刚|上面|刚才|前面)?[\\s，,。]*"
            + "(继续|接着|再说|再答|回答|回复|执行|试试|尝试|重试|重跑|为什么|为啥|怎么样|呢|吧|啊|好了|可以|开始)[\\s，,。！!？?]*"
            + "(我的|你的|一下|吧|呢|啊|这[个些]|那[个些])?(问题|回答|内容|工作|任务|做|说|讲|来|继续)?\\s*$");

    /**
     * 这句是不是「继续／接着说／为什么」这类不含任务内容的追问（{@link #pendingQuestion} 与记忆面板共用这一个判据）。
     * 24 字是刻意的上限：一旦带上内容就不再是指代，那种句子必须走正常路径——
     * 误判成指代会让它去历史里挑一条别的问题来答，比不判更糟。
     * null 与空白都回 false（没内容也就没什么可指代），不回「读不出来」。
     */
    static boolean isAnaphoric(String text) {
        String t = text == null ? "" : text.trim();
        return !t.isEmpty() && t.length() <= 24 && ANAPHORA.matcher(t).find();
    }

    /**
     * 「继续」这类追问背后真正要答的那条问题：从历史里往回找第一条不是指代的用户提问。
     * 找不到（这已经是第一条）就返回 null，交给模型按原样处理。
     */
    private String pendingQuestion(List<Message> history, String prompt) {
        if (!isAnaphoric(prompt)) return null;
        for (int i = history.size() - 1; i >= 0; i--) {
            Message m = history.get(i);
            if (!"user".equals(m.role())) continue;
            String c = m.content() == null ? "" : m.content().trim();
            if (c.isEmpty() || c.equals(prompt.trim()) || isAnaphoric(c)) continue;
            return cut(c, PER_MSG_MAX) + "\n";
        }
        return null;
    }

    /** 界面「会话记忆」面板：这次任务实际会注入什么、各占多少字符、哪几层是空的以及为什么。 */
    public List<java.util.Map<String, Object>> memoryLayers(String sessionId, String prompt) {
        Session s = db.getSession(sessionId);
        List<java.util.Map<String, Object>> out = new ArrayList<>();
        if (s == null) return out;
        GlobalMem g = globalMem();
        // 字数口径写死在话里：这一行显示的是「这一层真正发出去的整段」（正文 + 平台加的标题行/截断说明行），
        // 预算只卡正文。不写清楚就会读成"4103 > 预算 4000，超了"——其实正文正好 4000，多的是说明行。
        out.add(layer("全局规范", g.block(),
            "跨所有工作区都带的公约数（「工作区」页顶部可写/可导入）· 正文预算 " + cfg.globalMemoryMaxChars
                + " 字 · 库里原文 " + g.chars() + " 字 · 正文实际带 " + g.injected() + " 字"
                + (g.truncated() ? "（超预算：正文只带前 " + cfg.globalMemoryMaxChars + " 字，其余模型看不到）" : "")
                + " · 这一层发出 " + g.block().length() + " 字＝正文 " + g.injected()
                + " + 标题行与截断说明 " + (g.block().length() - g.injected()) + " 字"
                + (g.chars() == 0 ? " · " + g.reason() : ""), g.state()));
        // 技能目录层（第六十二批）：跟全局规范同属「每条任务都带」的平台层，排在项目说明之前。
        // 面板按这条会话绑定的工作区算 scope（真下发时按任务的工作目录，会话绑了目录时两者一致）。
        com.agenthub.cfg.SkillManager.Catalog sk = skills(s.workspacePath());
        out.add(layer("技能目录", sk.block(),
            "平台「技能库」登记的可用技能名单（「技能库」页管理，与用哪家 Agent 无关）· 启用并适用 "
                + sk.count() + " 条 · 目录正文 " + sk.chars() + " 字，预算 " + cfg.skillsMaxChars
                + " 字 · 按这条会话绑定的工作区过滤（未绑定目录＝只算全局档）"
                + ("none".equals(sk.state()) ? " · " + sk.reason() : ""), sk.state()));
        com.agenthub.core.Models.Workspace w = nz(s.workspacePath()).isBlank()
            ? null : db.wsByPath(s.workspacePath());
        out.add(layer("工作区记忆", w == null || w.memory() == null ? "" : w.memory(),
            w == null ? "这条会话没绑定工作区，所以没有工作区记忆可带（不是没配）"
                : "用户自己写、平台不自动改；该工作区的每次任务都原文注入"));
        out.add(layer("会话摘要", s.memory() == null ? "" : s.memory(),
            "平台用免费网关压缩本会话较早的对话（要点，不是原文）；还没攒够就没摘要，属正常"));
        List<Message> all = db.messagesAfter(sessionId, s.sumUpto(), RECENT_MESSAGES, false);
        List<Message> recent = db.messagesAfter(sessionId, s.sumUpto(), RECENT_MESSAGES, true);
        int dropped = all.size() - recent.size();
        String rb = recentBlock(recent);
        out.add(layer("最近对话原文", rb,
            "摘要水位之后的消息逐字注入（最近的话不受压缩失真影响）"
                + (dropped > 0 ? "；另有 " + dropped + " 条失败/未通过体检的回答被排除在外，界面上仍显示" : "")));
        Message part = lastPartial(db.messagesAfter(sessionId, 0, 200));
        out.add(layer("上一轮断点（部分产出）", part == null ? "" : partialBlock(part),
            part == null ? "这次没有：上一条回答是跑完的（或还没有过被掐掉的轮次）"
                : "上一条是被掐掉的那轮保住的部分产出。它不进「上次就是这么答的」那层，"
                    + "但会单独作为这一段发给模型，让「继续」接着这儿往下做而不是从头重做"
                    + "（正文上限 " + PARTIAL_MAX + " 字）"));
        String pending = pendingQuestion(recent, prompt);
        if (pending != null) {
            out.add(layer("这条『继续』指向的问题", pending,
                "新问题只是指代，所以把被指代的那条原问题单独挑出来一起发过去"));
        }
        String np = prompt == null ? "" : prompt.trim();
        // 「新问题」为空不是缺陷：面板打开时用户还没输入，标成"待输入"而不是"这次不带"，
        // 否则看的人以为这一层坏了（实测截图里就是这条最容易被误读）。
        out.add(layer("新问题", np,
            np.isEmpty() ? "就是你下面输入框里要问的那一句：还没输入所以 0 字。它不占历史预算，也不会被前面几层挤掉"
                : "本次真正要你处理的指令",
            np.isEmpty() ? "pending" : "on"));
        return out;
    }
    /** 三参版：state 由正文空不空直接推（空＝empty，非空＝on），够用在「有内容才算开着」的那几层。
     *  口径不止两态的必须走四参版点名：全局规范层要分清 none／empty／truncated，新问题层还没输入时得写 pending。 */
    private java.util.Map<String, Object> layer(String name, String content, String note) {
        return layer(name, content, note, content == null || content.isEmpty() ? "empty" : "on");
    }
    /**
     * 记忆面板的一行（界面直接吃这份 Map，字段名不许改）。
     * chars 数的是这一层**真正发出去的整段**：正行之外的标题行、截断说明行都算，
     * 所以它会比各层的正文预算和 {@code GlobalMem.injected}（那才是正文字数）大一点，别混着读。
     * preview 只给前 400 字（走 cut 那条上限），全文不在面板里，要看去消息列表。
     * state 由调用方点名：empty 之外还有 pending（新问题还没输入）、on 与 truncated。
     * 注意界面那行的颜色是按 {@code chars > 0} 判的，state 只把 truncated 换成一格警示——
     * 所以光改 state 不会让一层从「没带」显示成「带着」。
     */
    private java.util.Map<String, Object> layer(String name, String content, String note, String state) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("name", name);
        m.put("chars", content == null ? 0 : content.length());
        m.put("preview", content == null ? "" : cut(content, 400));
        m.put("note", note);
        m.put("state", state);
        return m;
    }

    // ---------- 任务收尾：把结果写回会话，并按需滚动摘要 ----------

    /** TaskService 在任务终态后回调；非会话任务直接返回。 */
    public void onTaskDone(String taskId) { onTaskDone(taskId, true); }

    /**
     * @param summarize 收尾要不要顺手试一次滚动摘要。启动清扫补写遗留轮时传 false：
     *                  那不是刚跑完的一轮，摘要要现发一次网关，会把服务启动拖住几秒；
     *                  等用户下一次正常提问时照样会补上（maybeSummarize 看的是消息量，不看轮次新旧）。
     */
    public void onTaskDone(String taskId, boolean summarize) {
        Task t = db.getTask(taskId);
        if (t == null || t.sessionId == null) return;
        Session s = db.getSession(t.sessionId);
        if (s == null) return;
        if (t.parentId != null) return;   // 赛马子任务不单独入会话，父任务的汇总才是答复
        boolean ok = t.state == TaskState.succeeded && t.result != null;
        String err = NO_ANSWER + (t.error == null ? "" : t.error);
        // 被掐掉的那一轮也会留一份带标记的部分产出（见 TaskService.salvagePartial）。
        // 它照样算「没成功」——ctx=0，不进上面那层「上次就是这么答的」的历史；但气泡里要给出已跑出来的那些字，
        // 另外 contextFor 会把它单独当成「上一轮断点」那一层发给下一轮（否则用户点「继续」只能从头重做）。
        boolean partial = !ok && t.result != null && t.result.startsWith(TaskService.PARTIAL_MARK);
        String text = ok ? t.result : (partial ? err + "\n\n" + t.result : err);
        // 失败的那句照样写进会话（用户必须看得见这次没答上），但 ctx=0＝不再喂给下一轮当历史。
        // 一轮一条：这一轮如果以前写过（父任务二次收尾、串联段单独重跑后重新汇总），改写那一行而不是再插一行，
        // 否则会话里同一轮会出现两条答复，而且较早那条还会被下一轮当历史带上。
        List<Message> old = db.assistantMessagesOfTask(taskId);
        if (old.isEmpty()) {
            db.appendMessage(t.sessionId, "assistant", taskId, text, ok);
        } else {
            long keep = old.get(old.size() - 1).id();
            db.updateMessage(keep, text, ok);
            int dup = db.deleteAssistantMessagesOfTask(taskId, keep);
            if (dup > 0) log.warn("会话 {} 的任务 {} 有 {} 条重复答复行，已收成为一条", t.sessionId, taskId, dup);
        }
        db.touchSession(t.sessionId);
        log.info("会话 {} 收到任务 {} 的结果（{} 字符，状态 {}{}）", t.sessionId, taskId, text.length(), t.state,
            old.isEmpty() ? "" : "，改写已有 " + old.size() + " 行");
        if (summarize) maybeSummarize(t.sessionId);
        // 这一轮已经收尾并把答复写进会话，才轮到排队里的下一条（见 pumpAskQueue）。
        pumpAskQueue(t.sessionId);
    }

    /**
     * 攒够旧料就压一次摘要：把水位之后、最近 N 轮之前的整段问答压进 memory，并推进水位。
     * 网关没起来/返回空 → 什么都不改（原文还在 messages 里），下次再试。
     */
    public void maybeSummarize(String sessionId) {
        Session s = db.getSession(sessionId);
        if (s == null || tasks == null) return;
        List<Message> open = db.messagesAfter(sessionId, s.sumUpto(), 200);
        long chars = open.stream().mapToLong(m -> m.content() == null ? 0 : m.content().length()).sum();
        int turns = (int) open.stream().filter(m -> "user".equals(m.role())).count();
        if (open.size() < 4 || (chars < SUM_TRIGGER_CHARS && turns < SUM_TRIGGER_TURNS)) return;

        int keep = SUM_KEEP_TURNS * 2;                       // 最近这几条继续用原文，不进摘要
        List<Message> aging = new ArrayList<>(open.subList(0, Math.max(0, open.size() - keep)));
        if (aging.isEmpty()) return;
        long upto = aging.get(aging.size() - 1).id();

        StringBuilder sb = new StringBuilder();
        if (s.memory() != null && !s.memory().isBlank()) sb.append("已有摘要：\n").append(s.memory()).append("\n\n");
        sb.append("把下面的对话并入摘要，用中文输出不超过 300 字的要点。必须保留："
            + "用户明确纠正过的做法、已确认的决定与选型、试过但失败的方案（下次别再犯）、待办与未决问题。"
            + "不要罗列客套话，不要编造对话里没有的内容。\n\n对话：\n");
        for (Message m : aging) {
            sb.append("user".equals(m.role()) ? "问：" : "答：")
              .append(cut(m.content() == null ? "" : m.content(), 2_000)).append('\n');
        }
        String summary = tasks.askFree(sessionId + ".summarize", sb.toString());
        if (summary == null || summary.isBlank()) {
            log.warn("会话 {} 摘要生成失败，本次不动（原文仍在 messages 里，不影响后续提问）", sessionId);
            return;
        }
        db.setSessionMemory(sessionId, cut(summary.trim(), SUMMARY_MAX), upto);
        log.info("会话 {} 滚动摘要完成：并掉 {} 条较早消息（水位 → {}），摘要 {} 字符",
            sessionId, aging.size(), upto, summary.length());
    }

    /**
     * 按字数预算截文字的默认写法（标题、正文、摘要、面板 preview 都用它）。
     * 全局规范那一层是唯一的例外：{@link #globalMem()} 自己 substring 并写明「截掉了多少字」，
     * 因为那里要把截掉的字数报进事件与界面，而不是留一个省略号。
     * null 与空串一律回空串——回 null 会让上层把 "null" 拼进发给模型的 prompt。
     * 截过就补「…[截断]」，而这 5 个字不计入 max：返回值最长是 max+5，
     * 所以别拿返回值的长度去验预算，卡的是正文，标记是额外留痕（宁可多说也不静默丢）。
     */
    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…[截断]";
    }
    private static String emptyToNull(String s) { return s == null || s.isBlank() ? null : s; }
    /** 老行/手工插的行可能 workspace_path 为 null；空串＝不绑定目录，两者都按"没工作区"处理。 */
    private static String nz(String s) { return s == null ? "" : s; }
}
