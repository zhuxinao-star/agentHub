package com.agenthub.cfg;

import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.Models.Kind;
import com.agenthub.core.Models.RouteRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 加载 config/ 下四个 YAML：agenthub.yaml · agents.yaml · routes.yaml（application.yaml 由 Spring 处理）。
 * 目录约定也在这里落地：src 只放源码，deploy/{bin,lib} 放脚本与产物，runtime/{data,logs} 放运行状态。
 */
public final class Config {
    private static final Logger log = LoggerFactory.getLogger(Config.class);
    public final Path root;
    public final Path runtimeDir, dataDir, logDir, patchDir, archiveDir, tmpDir;
    public final Map<String, Object> main;
    /**
     * Agent 注册表。**不是 final**：「集成中心」往 config/agents.yaml 写完一家后要走 reloadAgents()
     * 换掉整张表，否则用户装完就得重启一次服务。热加载换的是「引用」而不是原地 clear——
     * 正在遍历 cfg.agents.values() 的读方（界面刷新、路由）拿到的仍是旧快照，不会读到一半被清空。
     */
    public volatile Map<String, AgentProfile> agents = new LinkedHashMap<>();
    /**
     * 「模型平台」注册表（第七十批）：config/providers.yaml，默认之外的额外大模型平台。
     * volatile + reloadProviders()：界面上增删改平台后当场换引用，不用重启（与 agents 同一套口径）。
     */
    public volatile Map<String, Providers.Provider> providers = new LinkedHashMap<>();
    /** 通道 → 平台的绑定（agents.yaml 里 OPENAI_COMPAT 条目的 provider: <id>）。没绑 = 走默认平台（gateway.*）。 */
    public volatile Map<String, String> agentProvider = new LinkedHashMap<>();
    /**
     * 默认平台 id（第七十一批，providers.yaml 的根键 default:）。"default"＝内置那家
     * （agenthub.yaml 的 gateway.*，本机 llmGateway）；否则是 providers 里登记的某家。
     * 两个消费口：① 未绑通道的 OPENAI_COMPAT 通道默认打向哪家；② 不点名模型时（CompositeId 没有 @后缀）
     * 各平台自己的 model 字段已经说了用哪个，这里只决定「平台」这一级。
     */
    public volatile String defaultProviderId = "default";
    /** Agent ← 模型平台 的手动关联登记表（config/agent-models.yaml）：Agent 列表「关联模型」写的就是这一份。 */
    public final AgentModels agentModels;
    /** Agent 能力评估（第九十七批）：五维评分与结论，没评过的 of() 返回 null。 */
    public final AgentCaps agentCaps;
    public final List<RouteRule> rules = new ArrayList<>();
    public List<String> fanoutDefaults = List.of();

    public String gatewayBaseUrl, gatewayOverviewUrl, gatewayKeyFile, gatewayModel;
    public int serverPort = 8321, maxRunning = 3, approvalTimeoutSec = 30;
    /** 浏览器/通知里使用的对外基址（含平台模式 /hub 前缀）。独立运行时等于 http://127.0.0.1:serverPort。 */
    public String publicBaseUrl;
    /** 平台模式路径前缀（如 /hub）；独立运行时为空。服务端内部 forward 与前端拼地址都要带上它。 */
    public String pathPrefix;
    public boolean openBrowser = true;
    /**
     * net.allow-non-loopback：false（默认）＝启动时代码把监听地址按回环钉死，哪怕 config/application.yaml
     * 的 {@code server.address} 漏写或被改成 0.0.0.0。理由见 docs/10 §6.1-S6：「只绑 127.0.0.1」原来只写在
     * 配置文件里，一条笔误就把 72 个无认证端点摊到局域网。true＝你明确要对外提供服务，此时 Host 白名单
     * 也一并放开到本机地址（见 {@link com.agenthub.api.HttpBoundary}）——两个口子必须一起动，不能只改一半。
     */
    public boolean allowNonLoopback = false;
    /** net.allowed-hosts：除回环之外还认哪些 Host/Origin（本机名、自定义端口前的域名）。默认空＝只认回环。 */
    public List<String> allowedHosts = List.of();
    /**
     * network.lan-access（第六十一批补，手机访问）：true＝服务对局域网开放——手机/平板用
     * 「http://电脑局域网IP:8321/?t=令牌」进来看工作区、会话并发指令。
     * 与 net.allow-non-loopback 的分工：那条按 Host/Origin 白名单放行（本机的其它名字）；
     * 这条给<b>持有令牌的局域网来宾</b>——Beans 把监听放开到 0.0.0.0，HttpBoundary 对非白名单来源
     * 校验令牌（URL ?t= / Cookie ah_t / 头 X-AgentHub-Token 任一命中即放行，令牌就是唯一闸门），
     * 所以只建议在家里/可信网络开。false（默认）＝监听钉回环，一切照旧，非本机来源一律 403。
     */
    public boolean lanAccess = false;
    /** network.lan-token：局域网访问令牌。配置里留空（默认）且 lan-access=true 时，
     *  自动生成一份落在 runtime/data/lan-token.txt（重启不变，手机的会话不因此断）；也允许自己在配置里写死。 */
    public String lanToken = "";
    /**
     * logging.verbose：把每条输入输出（argv/prompt/HTTP 体/协议帧/stdout/stderr）完整打日志与建档。
     */
    public boolean verbose = true;
    /** fanout.summary：赛马结束后用免费网关做一次汇总结论。 */
    public boolean fanoutSummary = true;
    /**
     * plan.enabled：下发后由平台把指令拆成「第一步/第二步…」，边跑边按真实事件更新步态（第九十批）。
     * 拆解与步态判断都走免费网关后台通道；关了它就退回「只列真实动作」，任务链路不受影响。
     */
    public boolean planSteps = true;
    /**
     * fanout.allow-write：赛马时是否允许各 Agent 并发写同一个工作区。默认 false＝拦住：
     * 多家同时改同一批文件会互相覆盖，且 diff 分不清是谁写的（要并发写请自己配 worktree 隔离）。
     */
    public boolean fanoutAllowWrite = false;
    /**
     * worktree.mode：带写权限的任务要不要在独立工作树里跑（06 的 W2）。
     * fanout（默认）＝只有赛马的并发写任务各开一棵；always＝任何写任务都隔离；never＝退回同目录直写。
     * 隔离跑出来的改动不落在用户目录里，而是以 patch 交付，用 W1 的一键采纳落回去。
     */
    public String worktreeMode = "fanout";
    /** worktree.keep：true＝跑完不回收，留着那棵工作树人工排查（默认 false，终态即回收，不留悬空工作树/分支）。 */
    public boolean worktreeKeep = false;
    public Path worktreeDir;
    /**
     * chain.reviewer（06 的 W3）：「开发 → 审查」串联里审查段用哪家。默认走网关（免费、且审查只需要读与判断）。
     * 填了不存在的 id 不会让任务起不来，会退回开发段那一家并把退回原因写进时间线。
     */
    public String chainReviewer = "gateway";
    /** chain.review-chars：审查段的简报里最多带多少字符的开发段产出/ diff，超了截断并在简报里写明截了多少。 */
    public int chainReviewChars = 6000;
    /** chain.planner（第九十七批）：「方案 → 实现」串联里方案段默认用哪家；auto＝每次由平台路由现选。 */
    public String chainPlanner = "auto";
    /** chain.plan-chars：实现段拿到的方案最多多少字符，超了截断并在简报里写明截了多少（方案通常比 diff 长）。 */
    public int chainPlanChars = 12000;
    /**
     * decompile.engine（第五十七批）：.class 在编辑器里点开时的反编译引擎档。
     * auto（默认）＝找得到 Fernflower 系 jar 就源码级，否则 javap 字节码档；fernflower/javap＝钉死一档。
     * 引擎进程内跑（URLClassLoader 加载反编译 jar / ToolProvider 跑 javap），不起子进程、不经过 shell；
     * 在线反编译刻意没有——公司代码不出机器。
     */
    public String decompileEngine = "auto";
    /**
     * decompile.tool-jar：Fernflower 系反编译 jar 的路径（IDEA CE 自带
     * {@code plugins/java-decompiler/lib/java-decompiler.jar}，Apache-2.0，在许可证白名单内）。
     * 空＝按常见安装位自动探测（只找本机盘，不联网）；配置了但文件不在＝运行时退回 javap 并如实说明。
     */
    public String decompileToolJar = "";
    /**
     * acp.handshake-timeout-seconds：initialize / session/new / 设模型这类握手请求的超时。
     * 这些不该长（探测候选模型也走这条），所以单独一档，跟"整轮能跑多久"彻底分开。
     */
    public int acpHandshakeTimeoutSec = 60;
    /**
     * acp.idle-timeout-seconds：一轮里 agent 连续多少秒**标准输出一个字节都不出**才判它卡死。
     * 这是替代原来那个写死的 480 秒整轮墙钟的：实测会话 s-5fb01bf3 的 t-d91ec6ba 在正常流式
     * 出帧（每分钟 8~254 帧、掐掉前 0.3 秒还在发）的情况下被 480 秒硬掐，八分钟的产出全丢。
     * 只要还在出帧就不该算超时——所以这一档按"活动"判定，而不是按"整轮跑了多久"。
     * 这是**基础档**：它没说自己在跑什么、要跑多久时的默认口径。正在跑的工具若自己声明了
     * {@code rawInput.timeout}，这一轮改用「自报时长＋宽限」与它取更晚的那档（见 AcpToolBudget）。
     * 默认 900 而不是 300：实测 t-2e187c8a 跑一条要七分钟的静默下载，第 300 秒就被按静默收口，
     * 比它自己的时限还早 120 秒。误杀在干活的进程比晚几分钟收口一个真卡死的进程贵得多；
     * 真卡住时用户随时可以点「取消」，那是立即生效的。
     */
    public int acpIdleTimeoutSec = 900;
    /**
     * acp.tool-timeout-grace-seconds：工具自报 timeout 时，在它自己的时限之上再宽限多少秒。
     * 宽限是留给它「timeout 到点、把超时报成工具结果」的那一下；没有宽限，平台会在它正要开口的
     * 同一秒先把它掐掉。只放宽不收紧：自报得比基础档短时，仍按基础档等。
     */
    public int acpToolTimeoutGraceSec = 60;
    /** acp.max-runtime-seconds：一轮最长跑多久，0＝不限（默认）。留着是给"跑飞了往死里烧额度"兜底的。 */
    public int acpMaxRuntimeSec = 0;

    /**
     * build.timeout-seconds：目录树里点 pom.xml 跑 Maven 的硬上限（默认 600）。
     * 到点连整棵进程树一起收——mvn.cmd 是 cmd.exe 包的，只杀包装层会把真在跑测试的 java 留在机器上。
     * 首次构建要从远端仓库下依赖，塞满本地仓库可能十几分钟，所以这一档比普通命令宽；嫌短就调大。
     */
    public int buildTimeoutSec = 600;

    // ===== agent.*：平台自研 Agent 工具循环的上限（默认值与旧常量一致，配了就以配置为准）=====
    /** 一轮任务最多几轮模型请求（撞上限时按同样一档自动续期一次）。 */
    public int agentMaxRounds = 48;
    /** 一轮任务最多几次工具调用（同上，撞上限自动续期一次）。 */
    public int agentMaxToolCalls = 160;
    /** 单条工具回执回灌给模型的最大字符数，超出截断。 */
    public int agentMaxToolResultChars = 12_000;
    /** 累计上下文超过此字符数触发折叠压缩。 */
    public int agentMaxContextChars = 400_000;
    /** 压缩时把上下文折叠到上限的这个比例为止。 */
    public double agentCompactRatio = 0.6;
    /** 同工具同参数重复调用撞到第几次后拦住（第 limit+1 次起不再执行）。 */
    public int agentRepeatLimit = 3;
    /** run_command 默认超时（秒）。 */
    public int agentCommandTimeoutSec = 120;
    /** run_command 单次允许申请的最大超时（秒），模型传 timeout_sec 超出按此封顶。 */
    public int agentCommandMaxTimeoutSec = 900;
    /** 一轮任务里最多同时保留几个后台命令（run_command background:true）。 */
    public int agentBackgroundMax = 4;
    /** grep 上下文最多带几行（before/after/context 统一封顶）。 */
    public int agentGrepContextMax = 8;
    /** 每次压缩注入 system 的结构化摘要最大字符数。 */
    public int agentSummaryMaxChars = 2400;

    /**
     * models.cache-ttl-seconds：模型候选名单算"还新"的时限（默认 900＝15 分钟）。
     * 过期的名单照样先给界面用，只是同时排一次后台重读——点下拉干等十秒的体验就是这么来的：
     * 原来只有 60 秒缓存，界面每 10 秒重画一次，等于每隔一分钟必有一个请求现场去起 CLI 探测或做 ACP 握手。
     */
    public int modelCacheTtlSec = 900;
    /** models.refresh-minutes：后台定时预取每一家的间隔（默认 15 分钟）。0＝只按界面点击被动重读。 */
    public int modelRefreshMinutes = 15;
    /** models.probe-timeout-seconds：单次列模型命令的硬上限（到点强杀进程树，不再等它自己退）。 */
    public int modelProbeTimeoutSec = 20;

    /**
     * notify.*（06 的 W4）：Windows 桌面通知。走系统自带的 PowerShell（WinRT Toast，失败退回气泡），
     * 不引任何新依赖。enabled＝总开关；on-finish＝任务到终态提醒；on-approval＝审批待办提醒；
     * approval-lead-seconds＝审批还剩这么多秒时再追一条（必须早于 approvals.timeout-seconds）。
     */
    public boolean notifyEnabled = true, notifyOnFinish = true, notifyOnApproval = true;
    public int notifyApprovalLeadSec = 10;

    /**
     * project-brief.*（06 的 W5）：把所选工作目录里的项目说明（AGENTS.md 一类）自动带进 prompt。
     * 各家 CLI 自己都会读规则文件，平台层不读就会出现「同一个目录里，你知道的规矩模型不知道」。
     * enabled＝全局开关（默认开）；files＝按顺序找哪些文件名；max-chars＝一次注入的总预算，
     * 超了就截断，而且**把"截掉了多少、全文在哪"写进简报正文**，不静默丢内容。
     */
    public boolean projectBriefEnabled = true;
    public List<String> projectBriefFiles = List.of("AGENTS.md", "CLAUDE.md", "qoder.md");
    public int projectBriefMaxChars = 4000;

    /**
     * memory.global-max-chars：全局记忆（跨工作区的公约数）一次注入的预算。
     * 它排在最前面，所以预算必须比项目说明小——不然一条全局规范就能把项目规矩挤掉。
     */
    public int globalMemoryMaxChars = 4000;

    /**
     * skills.max-chars：技能目录一次注入的预算（第六十二批）。只卡技能行本身，目录层标题与
     * 「先读 SKILL.md 再动手」那条规则行不算——跟 global-max-chars 只卡正文的口径一致。
     */
    public int skillsMaxChars = 800;

    /**
     * skills.pinned-max-chars：用户按任务点名技能时，把点名的 SKILL.md 全文注入的预算（第四批技能强制加载）。
     * 默认 12000 字；只卡点名技能正文本身，超了截断并在正文里写明被截的是哪一条。
     */
    public int skillsPinnedMaxChars = 12_000;

    // ===== web.*：平台自研 Agent 的 WebFetch / WebSearch（第四批，默认关闭）=====
    /** web.fetch-enabled：true 才向模型暴露 web_fetch（默认 false，不主动外发任何请求）。 */
    public boolean webFetchEnabled = false;
    /** web.search.enabled：true 且配齐 provider/base-url/key 才暴露 web_search（默认 false）。 */
    public boolean webSearchEnabled = false;
    /** web.search.provider：tavily / brave / serper；没配或认不出＝明确不可用，不编造结果。 */
    public String webSearchProvider = "";
    /** web.search.base-url：搜索服务基址（必填；空＝明确回不可用，不替你猜地址）。 */
    public String webSearchBaseUrl = "";
    /** web.search.api-key / api-key-file / 环境变量 AGENTHUB_WEB_SEARCH_API_KEY 三选一。 */
    public String webSearchApiKey = "";
    public String webSearchApiKeyFile = "";
    /** web.search.engine：可选，透传给搜索服务的引擎/市场参数（空＝服务默认）。 */
    public String webSearchEngine = "";
    /** web.max-bytes：单次 WebFetch 读取响应的字节上限（默认 200KB）。 */
    public int webMaxBytes = 200_000;
    /** web.timeout-seconds：WebFetch / WebSearch 单次连接与读取超时（秒）。 */
    public int webTimeoutSec = 20;
    /** web.max-redirects：WebFetch 最多跟随几次重定向（每一跳都重新做 URL/IP 校验）。 */
    public int webMaxRedirects = 3;
    /** web.search.max-results：WebSearch 单次最多返回几条结果。 */
    public int webSearchMaxResults = 5;

    /**
     * gateway.not-chat-markers（X1）：网关按组名派发时，可能这一发抽中的根本不是对话模型
     * （实测 free-fast 组里有内容安全分类器，回一句「User Safety: safe」就被当成任务成功）。
     * 响应 model 字段命中其中任一片段＝判定"这不是对话模型"，任务直接失败并把原因写进时间线，
     * 平台不会偷偷换一个模型再跑一遍。
     */
    public List<String> gatewayNotChatMarkers = List.of(
        "safety", "moderation", "classifier", "classify", "embedding", "embed",
        "rerank", "guard", "whisper", "tts", "image", "label");

    /**
     * vision.model-hints（第三十五批「发送指令带图片」）：带图下发时，用它判「点名的这个模型
     * 像不像能吃图的」。上游没有能力自报口（网关 /api/overview 不标 vision），
     * 所以只能按模型名的特征词判——这也是为什么平台宁可当场拒，也不会替你换一个"也许支持"的模型。
     * 判错了怎么办：真发过去上游会回 400，那条错会原样进时间线，不会被平台圆掉。
     */
    public List<String> visionModelHints = List.of("vision", "multimodal", "-vl", "vl-", "ocr", "4o");

    /** vision.max-images / vision.max-image-kb：一条指令最多带几张、单张解码后最大多少 KB。 */
    public int visionMaxImages = 4;
    public int visionMaxImageKb = 4000;

    /**
     * ui.*（第三十九批）：界面这条路上「读多少文件、两栏重建多少行」的两条上限。
     * 落地在 {@link UiLimits} 一处，打开文件、搜正文、看定义、全文对比、写盘前留底五条路共用同一个数
     * ——原来各写各的常量（1024 KB / 512 KB / 4000 行），改一处其余不动，用户想开个大的包体文件就四处碰壁。
     * <b>0 是有含义的值＝不限</b>，不是「没配」；默认 32 MB / 行数不限，够装一份攒了很多年的存储过程包体。
     */
    public long uiFileReadMaxKb = 32768;
    public int uiFullDiffMaxLines = 0;

    /**
     * chat-context.*（X1）：纯对话通道（不写盘那家）也要先看目录再答题。
     * 之前只有「平台执行器」带了目录上下文，普通提问等于让模型凭项目名瞎编。
     * enabled＝总开关；其余四档是预算：树条数、树深度、单文件字符、总上下文字符。
     */
    public boolean chatContextEnabled = true;
    public int chatContextEntries = 300, chatContextDepth = 3, chatContextPerFile = 2500, chatContextBudget = 12000;

    /**
     * update-check.*（06 的 Z3）：「集成中心」查已接入 CLI 有没有新版本。
     * enabled＝总开关；interval-minutes＝自动问一次更新源的间隔；timeout-seconds＝单次请求超时；
     * registry＝更新源根地址，<b>留空＝跟着 npm 自己的口径来</b>（先看 ~/.npmrc 里的 registry=，
     * 再退回 https://registry.npmjs.org）——这一条是必须的：本机 npm 配的是 registry.npmmirror.com，
     * 拿另一个源比出来的"最新版"和用户真装到手的可能不是同一个数。
     * 只发一个 GET 请求问版本号，不下载、不执行任何安装命令（那是平台红线）。
     */
    public boolean updateCheckEnabled = true;
    public int updateCheckIntervalMin = 720, updateCheckTimeoutSec = 8;
    public String updateCheckRegistry = "";

    /**
     * 唯一的入口：读 config/ 下本类自己那三份（agenthub.yaml · agents.yaml · routes.yaml），
     * 每一项取完就地校验，所以从这里拿到的 Config 各字段一定自洽（例如 notify.approval-lead-seconds 必然落在
     * approvals.timeout-seconds 之内）——配错了宁可拒绝启动，也不带着一个自相矛盾的运行时跑起来。
     * root 必须是<b>运行根</b>（{@link com.agenthub.cfg.Home#resolve()} 给的那个），不是源码工程根：
     * 工程根下面没有 config/agenthub.yaml，这里会在读第一份 YAML 时就抛 IOException，
     * 不留「拿默认值起一个实例、数据落在看不见的目录里」这条路。
     * @throws IOException 三份 YAML 里任何一份打不开（不存在、没权限）；语法坏掉是 SnakeYAML 的
     *                     运行时异常，同样让启动失败，这里不兜。
     */
    public static Config load(Path root) throws IOException {
        return new Config(root);
    }

    private Config(Path root) throws IOException {
        this.root = root;
        this.main = yaml(root.resolve("config/agenthub.yaml"));

        this.runtimeDir = root.resolve(str(main, "paths.runtime-dir", "runtime")).normalize();
        this.dataDir = root.resolve(str(main, "paths.data-dir", "runtime/data")).normalize();
        this.logDir = root.resolve(System.getProperty("agenthub.logs-dir",
                str(main, "paths.logs-dir", "runtime/logs"))).normalize();
        this.patchDir = dataDir.resolve("patches");
        this.archiveDir = dataDir.resolve("tasks");
        // Agent ← 模型平台 的关联登记表（配置在 config/ 下，改前备份落数据目录 agent-models/）
        this.agentModels = new AgentModels(root.resolve("config/agent-models.yaml"), dataDir.resolve("agent-models"));
        // 能力评估（第九十七批）：jar 内 catalog/agent-capabilities.yaml，config/ 同名文件可覆盖；读不了按空表走
        this.agentCaps = new AgentCaps(root.resolve("config").toFile());
        // 子进程要落临时回执的地方（通知通道的 stdout/stderr）。以前用 File.createTempFile
        // → 落在 %TEMP%（C 盘），跟「所有东西都在运行目录」这条要求相反，而且删不掉时就在 C 盘攒垃圾。
        this.tmpDir = dataDir.resolve("tmp");
        // worktree.dir 与 paths.* 同一套口径：相对运行根（给绝对路径也认），别拿 dataDir 再套一层
        this.worktreeDir = root.resolve(str(main, "worktree.dir", "runtime/data/worktrees")).normalize();

        gatewayBaseUrl = str(main, "gateway.base-url", "http://127.0.0.1:8317/v1");
        gatewayOverviewUrl = str(main, "gateway.overview-url", "http://127.0.0.1:8317/api/overview");
        gatewayKeyFile = str(main, "gateway.key-file", "");
        gatewayModel = str(main, "gateway.model", "free-fast");
        serverPort = Integer.parseInt(str(main, "server.port", "8321"));
        // 平台模式由启动参数 -Dagenthub.public-base-url=http://127.0.0.1:8317/hub 注入；
        // 独立运行时系统属性不存在，落回 http://127.0.0.1:<serverPort>，与原来拼出来的地址一致。
        publicBaseUrl = System.getProperty("agenthub.public-base-url",
                str(main, "server.public-base-url", "http://127.0.0.1:" + serverPort)).replaceAll("/+$", "");
        // 平台模式由 -Dagenthub.path-prefix=/hub 注入；独立运行时为空，所有内部路径与原来一致。
        pathPrefix = System.getProperty("agenthub.path-prefix",
                str(main, "server.path-prefix", "")).replaceAll("/+$", "");
        openBrowser = Boolean.parseBoolean(str(main, "server.open-browser", "true"));
        allowNonLoopback = Boolean.parseBoolean(str(main, "net.allow-non-loopback", "false"));
        List<String> hs = new ArrayList<>();
        for (String h : listAt(main, "net.allowed-hosts")) {
            String t = h.trim().toLowerCase(Locale.ROOT);
            // 名单里只许写主机名（可带 :端口）：带 scheme 或路径分隔符就是配置写错了，
            // 而 Host 判定一旦被写成「拿用户给的串去比」，等于把这道闸的钥匙交给请求方。
            if (t.isEmpty() || t.contains("/") || t.contains("://")) {
                throw new IllegalStateException("config/agenthub.yaml 的 net.allowed-hosts 只能写主机名"
                    + "（可带 :端口，不带 http:// 与路径），当前有一条是：" + h);
            }
            hs.add(t);
        }
        allowedHosts = List.copyOf(hs);
        if (!allowNonLoopback && !allowedHosts.isEmpty()) {
            // 允许别的主机名进来、却仍然只绑回环＝这两条互相矛盾（外部根本连不上）。拒绝启动比让它困惑好。
            throw new IllegalStateException("config/agenthub.yaml 写了 net.allowed-hosts，但 net.allow-non-loopback"
                + " 还是 false：只绑回环时加主机名没有意义，要么两条一起改");
        }
        // LAN 访问（第六十一批补）：开关打开时令牌必须有——配置里写了就用配置的，没写就自动生成一份
        // 落在 runtime/data/lan-token.txt（重启不变，手机的会话不因此断）。生成失败＝令牌为空＝
        // HttpBoundary 的令牌校验永远不过——LAN 实际等于关着（安全方向的失败，不是敞开）。
        lanAccess = Boolean.parseBoolean(str(main, "network.lan-access", "false"));
        if (lanAccess) {
            lanToken = str(main, "network.lan-token", "").strip();
            if (lanToken.isEmpty()) {
                Path tf = dataDir.resolve("lan-token.txt");
                try {
                    if (Files.isRegularFile(tf)) lanToken = Files.readString(tf).strip();
                    if (lanToken.isEmpty()) {
                        byte[] raw = new byte[16];
                        new java.security.SecureRandom().nextBytes(raw);
                        lanToken = HexFormat.of().formatHex(raw);
                        Files.createDirectories(tf.getParent());
                        Files.writeString(tf, lanToken);
                        log.info("LAN 访问令牌已生成：{}（工具箱「手机访问」卡里可复制完整地址）", tf);
                    }
                } catch (IOException e) {
                    log.warn("LAN 令牌生成/读取失败（{}），局域网访问将全部拒绝——开关等于没开", e.toString());
                    lanToken = "";
                }
            }
        }
        maxRunning = Integer.parseInt(str(main, "concurrency.max-running", "3"));
        approvalTimeoutSec = Integer.parseInt(str(main, "approvals.timeout-seconds", "30"));
        verbose = Boolean.parseBoolean(str(main, "logging.verbose", "true"));
        fanoutSummary = Boolean.parseBoolean(str(main, "fanout.summary", "true"));
        planSteps = Boolean.parseBoolean(str(main, "plan.enabled", "true"));
        fanoutAllowWrite = Boolean.parseBoolean(str(main, "fanout.allow-write", "false"));
        worktreeMode = str(main, "worktree.mode", "fanout").trim().toLowerCase(Locale.ROOT);
        if (!List.of("fanout", "always", "never").contains(worktreeMode)) {
            throw new IllegalStateException("config/agenthub.yaml 的 worktree.mode 只能是 fanout / always / never，当前是：" + worktreeMode);
        }
        worktreeKeep = Boolean.parseBoolean(str(main, "worktree.keep", "false"));
        chainReviewer = str(main, "chain.reviewer", "gateway").trim();
        chainReviewChars = Integer.parseInt(str(main, "chain.review-chars", "6000"));
        if (chainReviewChars < 500) {
            throw new IllegalStateException("config/agenthub.yaml 的 chain.review-chars 至少 500（再小就只剩截断标记了），当前是：" + chainReviewChars);
        }
        chainPlanner = str(main, "chain.planner", "auto").trim();
        if (chainPlanner.isEmpty()) chainPlanner = "auto";
        chainPlanChars = Integer.parseInt(str(main, "chain.plan-chars", "12000"));
        if (chainPlanChars < chainReviewChars) chainPlanChars = chainReviewChars;   // 方案不该比 diff 带得更少

        acpHandshakeTimeoutSec = Integer.parseInt(str(main, "acp.handshake-timeout-seconds", "60"));
        acpIdleTimeoutSec = Integer.parseInt(str(main, "acp.idle-timeout-seconds", "900"));
        acpToolTimeoutGraceSec = Integer.parseInt(str(main, "acp.tool-timeout-grace-seconds", "60"));
        acpMaxRuntimeSec = Integer.parseInt(str(main, "acp.max-runtime-seconds", "0"));
        modelCacheTtlSec = Integer.parseInt(str(main, "models.cache-ttl-seconds", "900"));
        modelRefreshMinutes = Integer.parseInt(str(main, "models.refresh-minutes", "15"));
        modelProbeTimeoutSec = Integer.parseInt(str(main, "models.probe-timeout-seconds", "20"));
        if (modelCacheTtlSec < 30 || modelRefreshMinutes < 0 || modelProbeTimeoutSec < 3) {
            throw new IllegalStateException("config/agenthub.yaml 的 models.* 配错了：cache-ttl-seconds 要 >=30"
                + "（比它小就等于每次点下拉都现场探测），refresh-minutes 要 >=0（0＝不定时预取），"
                + "probe-timeout-seconds 要 >=3（列模型命令本身就要一两秒）。当前是 "
                + modelCacheTtlSec + " / " + modelRefreshMinutes + " / " + modelProbeTimeoutSec);
        }
        // 三档都是"配错了就等着出怪事"的数：握手配成 1 秒＝每次 ACP 都握手超时；
        // 静默配成 3 秒＝模型想久一点就被掐。宁可拒绝启动，也不要运行时才看出来。
        if (acpHandshakeTimeoutSec < 5) {
            throw new IllegalStateException("config/agenthub.yaml 的 acp.handshake-timeout-seconds 至少 5 秒"
                + "（agent 起进程 + 回握手就要好几秒），当前是：" + acpHandshakeTimeoutSec);
        }
        if (acpIdleTimeoutSec < 10) {
            throw new IllegalStateException("config/agenthub.yaml 的 acp.idle-timeout-seconds 至少 10 秒"
                + "（模型读一个大文件、想一段长推理时本来就会安静几十秒），当前是：" + acpIdleTimeoutSec);
        }
        if (acpMaxRuntimeSec < 0) {
            throw new IllegalStateException("config/agenthub.yaml 的 acp.max-runtime-seconds 要 >=0（0＝不限时长），当前是：" + acpMaxRuntimeSec);
        }
        if (acpToolTimeoutGraceSec < 0 || acpToolTimeoutGraceSec > 600) {
            throw new IllegalStateException("config/agenthub.yaml 的 acp.tool-timeout-grace-seconds 要在 0~600 秒之间"
                + "（它只是给对端「超时到点、把超时报成结果」留的余量；再大就等于把静默看门狗关掉了），当前是："
                + acpToolTimeoutGraceSec);
        }

        notifyEnabled = Boolean.parseBoolean(str(main, "notify.enabled", "true"));
        notifyOnFinish = Boolean.parseBoolean(str(main, "notify.on-finish", "true"));
        notifyOnApproval = Boolean.parseBoolean(str(main, "notify.on-approval", "true"));
        notifyApprovalLeadSec = Integer.parseInt(str(main, "notify.approval-lead-seconds", "10"));
        // 「提前到」是这块的全部意义：lead 必须落在 (0, timeout) 里。
        // 配成 0 或负数＝等超时才提醒，配成 ≥timeout＝永远来不及，两种都不如直接拒绝启动。
        if (notifyApprovalLeadSec < 1 || notifyApprovalLeadSec >= approvalTimeoutSec) {
            throw new IllegalStateException("config/agenthub.yaml 的 notify.approval-lead-seconds 要在 1 ~ "
                + (approvalTimeoutSec - 1) + " 之间（必须早于 approvals.timeout-seconds=" + approvalTimeoutSec
                + " 才能提前提醒），当前是：" + notifyApprovalLeadSec);
        }

        projectBriefEnabled = Boolean.parseBoolean(str(main, "project-brief.enabled", "true"));
        List<String> pbFiles = listAt(main, "project-brief.files");
        if (!pbFiles.isEmpty()) projectBriefFiles = pbFiles;
        projectBriefMaxChars = Integer.parseInt(str(main, "project-brief.max-chars", "4000"));
        if (projectBriefMaxChars < 200) {
            throw new IllegalStateException("config/agenthub.yaml 的 project-brief.max-chars 至少 200"
                + "（再小就只剩截断标记，注入等于没注入），当前是：" + projectBriefMaxChars);
        }
        for (String f : projectBriefFiles) {
            // 名单里只允许文件名：带路径分隔符或 .. 等于让配置变成路径穿越的入口
            if (f.contains("/") || f.contains("\\") || f.contains("..")) {
                throw new IllegalStateException("config/agenthub.yaml 的 project-brief.files 只能写文件名"
                    + "（不带路径、不带 ..），当前有一条是：" + f);
            }
        }

        // decompile.*（第五十七批）：.class 文件在编辑器里点开时的反编译引擎。
        // auto（默认）＝找得到 Fernflower 系 jar 就源码级，否则退回 javap 字节码档；
        // fernflower＝只用 jar（找不到如实报错，不悄悄降级）；javap＝只用字节码档。
        // 在线反编译刻意没有：公司代码不出机器。引擎全部进程内跑（不起子进程、不经过 shell）。
        decompileEngine = str(main, "decompile.engine", "auto").strip().toLowerCase(Locale.ROOT);
        if (!List.of("auto", "fernflower", "javap").contains(decompileEngine)) {
            throw new IllegalStateException("config/agenthub.yaml 的 decompile.engine 只认 auto / fernflower / javap，"
                + "当前是：" + decompileEngine);
        }
        decompileToolJar = str(main, "decompile.tool-jar", "").strip();
        if (!decompileToolJar.isBlank() && !decompileToolJar.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw new IllegalStateException("config/agenthub.yaml 的 decompile.tool-jar 必须指向一个 .jar 文件"
                + "（IDEA CE 自带 plugins/java-decompiler/lib/java-decompiler.jar），当前是：" + decompileToolJar);
        }

        globalMemoryMaxChars = Integer.parseInt(str(main, "memory.global-max-chars", "4000"));
        if (globalMemoryMaxChars < 200) {
            throw new IllegalStateException("config/agenthub.yaml 的 memory.global-max-chars 至少 200"
                + "（再小就只剩截断标记，等于没有全局记忆），当前是：" + globalMemoryMaxChars);
        }

        skillsMaxChars = Integer.parseInt(str(main, "skills.max-chars", "800"));
        if (skillsMaxChars < 200) {
            throw new IllegalStateException("config/agenthub.yaml 的 skills.max-chars 至少 200"
                + "（再小装不下一行「名字 + 描述 + 路径」，技能目录就名存实亡），当前是：" + skillsMaxChars);
        }

        skillsPinnedMaxChars = Integer.parseInt(str(main, "skills.pinned-max-chars", "12000"));
        if (skillsPinnedMaxChars < 500 || skillsPinnedMaxChars > 100_000) {
            throw new IllegalStateException("config/agenthub.yaml 的 skills.pinned-max-chars 要在 500 ~ 100000 之间，当前是：" + skillsPinnedMaxChars);
        }

        webFetchEnabled = Boolean.parseBoolean(str(main, "web.fetch-enabled", "false"));
        webSearchEnabled = Boolean.parseBoolean(str(main, "web.search.enabled", "false"));
        webSearchProvider = str(main, "web.search.provider", "").trim().toLowerCase(Locale.ROOT);
        webSearchBaseUrl = str(main, "web.search.base-url", "").trim();
        webSearchApiKey = str(main, "web.search.api-key", "").trim();
        webSearchApiKeyFile = str(main, "web.search.api-key-file", "").trim();
        webSearchEngine = str(main, "web.search.engine", "").trim();
        webMaxBytes = Integer.parseInt(str(main, "web.max-bytes", "200000"));
        webTimeoutSec = Integer.parseInt(str(main, "web.timeout-seconds", "20"));
        webMaxRedirects = Integer.parseInt(str(main, "web.max-redirects", "3"));
        webSearchMaxResults = Integer.parseInt(str(main, "web.search.max-results", "5"));
        if (webMaxBytes < 5_000 || webMaxBytes > 2_000_000) {
            throw new IllegalStateException("config/agenthub.yaml 的 web.max-bytes 要在 5000 ~ 2000000 之间，当前是：" + webMaxBytes);
        }
        if (webTimeoutSec < 3 || webTimeoutSec > 120) {
            throw new IllegalStateException("config/agenthub.yaml 的 web.timeout-seconds 要在 3 ~ 120 之间，当前是：" + webTimeoutSec);
        }
        if (webMaxRedirects < 0 || webMaxRedirects > 5) {
            throw new IllegalStateException("config/agenthub.yaml 的 web.max-redirects 要在 0 ~ 5 之间，当前是：" + webMaxRedirects);
        }
        if (webSearchMaxResults < 1 || webSearchMaxResults > 10) {
            throw new IllegalStateException("config/agenthub.yaml 的 web.search.max-results 要在 1 ~ 10 之间，当前是：" + webSearchMaxResults);
        }

        List<String> ncm = listAt(main, "gateway.not-chat-markers");
        if (!ncm.isEmpty()) gatewayNotChatMarkers = ncm;
        for (String k : gatewayNotChatMarkers) {
            if (k == null || k.isBlank()) {
                throw new IllegalStateException("config/agenthub.yaml 的 gateway.not-chat-markers 里有空条目"
                    + "（空串会命中所有模型名，等于把每次请求都判成非对话模型）");
            }
        }

        List<String> vh = listAt(main, "vision.model-hints");
        if (!vh.isEmpty()) visionModelHints = vh;
        for (String k : visionModelHints) {
            if (k == null || k.isBlank()) {
                throw new IllegalStateException("config/agenthub.yaml 的 vision.model-hints 里有空条目"
                    + "（空串会命中所有模型名，等于任何模型都被当成能吃图的）");
            }
        }
        visionMaxImages = Integer.parseInt(str(main, "vision.max-images", "4"));
        visionMaxImageKb = Integer.parseInt(str(main, "vision.max-image-kb", "4000"));
        if (visionMaxImages < 1 || visionMaxImageKb < 1) {
            throw new IllegalStateException("config/agenthub.yaml 的 vision.max-images / vision.max-image-kb 至少 1"
                + "（配成 0 或负数会让任何一张图都发不出去，而界面上看不出为什么），当前是："
                + visionMaxImages + " / " + visionMaxImageKb);
        }

        // ui.*：界面读文件／全文对比的上限。0 在这里是有含义的值（＝不限），所以只拦负数——
        // 负数会让每一个文件都判成超限，那等于把「不想读」说成了「不限」，宁可拒绝启动。
        uiFileReadMaxKb = Long.parseLong(str(main, "ui.file-read-max-kb", "32768"));
        uiFullDiffMaxLines = Integer.parseInt(str(main, "ui.full-diff-max-lines", "0"));
        if (uiFileReadMaxKb < 0 || uiFullDiffMaxLines < 0) {
            throw new IllegalStateException("config/agenthub.yaml 的 ui.file-read-max-kb / ui.full-diff-max-lines "
                + "要么写正数、要么写 0（0＝明确不限），负数会让所有文件都被判成超限：当前是 "
                + uiFileReadMaxKb + " / " + uiFullDiffMaxLines);
        }
        UiLimits.set(uiFileReadMaxKb * 1024, uiFullDiffMaxLines);

        chatContextEnabled = Boolean.parseBoolean(str(main, "chat-context.enabled", "true"));
        chatContextEntries = Integer.parseInt(str(main, "chat-context.tree-entries", "300"));
        chatContextDepth = Integer.parseInt(str(main, "chat-context.tree-depth", "3"));
        chatContextPerFile = Integer.parseInt(str(main, "chat-context.per-file-chars", "2500"));
        chatContextBudget = Integer.parseInt(str(main, "chat-context.budget-chars", "12000"));
        if (chatContextEntries < 1 || chatContextDepth < 1 || chatContextPerFile < 100 || chatContextBudget < 400) {
            throw new IllegalStateException("config/agenthub.yaml 的 chat-context.* 预算太小或为 0"
                + "（tree-entries/tree-depth ≥1、per-file-chars ≥100、budget-chars ≥400 才带得出内容），当前是："
                + chatContextEntries + "/" + chatContextDepth + "/" + chatContextPerFile + "/" + chatContextBudget);
        }

        buildTimeoutSec = Integer.parseInt(str(main, "build.timeout-seconds", "600"));
        // 小于 30 秒连 mvn 自己启动都跑不完；配 0 会让每一次构建当场被收掉，而界面上只会说「超时」。
        if (buildTimeoutSec < 30 || buildTimeoutSec > 7200) {
            throw new IllegalStateException("config/agenthub.yaml 的 build.timeout-seconds 要在 30 ~ 7200 秒之间"
                + "（点 pom.xml 跑 mvn 的硬上限，太短会把正常构建当成超时收掉），当前是：" + buildTimeoutSec);
        }

        agentMaxRounds = Integer.parseInt(str(main, "agent.max-rounds", "48"));
        agentMaxToolCalls = Integer.parseInt(str(main, "agent.max-tool-calls", "160"));
        agentMaxToolResultChars = Integer.parseInt(str(main, "agent.max-tool-result-chars", "12000"));
        agentMaxContextChars = Integer.parseInt(str(main, "agent.max-context-chars", "400000"));
        agentCompactRatio = Double.parseDouble(str(main, "agent.compact-ratio", "0.6"));
        agentRepeatLimit = Integer.parseInt(str(main, "agent.repeat-limit", "3"));
        agentCommandTimeoutSec = Integer.parseInt(str(main, "agent.command-timeout-seconds", "120"));
        agentCommandMaxTimeoutSec = Integer.parseInt(str(main, "agent.command-max-timeout-seconds", "900"));
        agentBackgroundMax = Integer.parseInt(str(main, "agent.background-max", "4"));
        agentGrepContextMax = Integer.parseInt(str(main, "agent.grep-context-max", "8"));
        agentSummaryMaxChars = Integer.parseInt(str(main, "agent.summary-max-chars", "2400"));
        if (agentMaxRounds < 1 || agentMaxRounds > 500) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.max-rounds 要在 1 ~ 500 之间，当前是：" + agentMaxRounds);
        }
        if (agentMaxToolCalls < 1 || agentMaxToolCalls > 5000) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.max-tool-calls 要在 1 ~ 5000 之间，当前是：" + agentMaxToolCalls);
        }
        if (agentMaxToolResultChars < 500 || agentMaxToolResultChars > 200_000) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.max-tool-result-chars 要在 500 ~ 200000 之间，当前是：" + agentMaxToolResultChars);
        }
        if (agentMaxContextChars < 4000 || agentMaxContextChars > 5_000_000) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.max-context-chars 要在 4000 ~ 5000000 之间，当前是：" + agentMaxContextChars);
        }
        if (!(agentCompactRatio > 0.2 && agentCompactRatio < 0.95)) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.compact-ratio 要在 0.2 ~ 0.95 之间（不含端点），当前是：" + agentCompactRatio);
        }
        if (agentRepeatLimit < 1 || agentRepeatLimit > 20) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.repeat-limit 要在 1 ~ 20 之间，当前是：" + agentRepeatLimit);
        }
        if (agentCommandTimeoutSec < 1 || agentCommandTimeoutSec > 3600) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.command-timeout-seconds 要在 1 ~ 3600 之间，当前是：" + agentCommandTimeoutSec);
        }
        if (agentCommandMaxTimeoutSec < agentCommandTimeoutSec || agentCommandMaxTimeoutSec > 7200) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.command-max-timeout-seconds 要在 command-timeout-seconds("
                + agentCommandTimeoutSec + ") ~ 7200 之间，当前是：" + agentCommandMaxTimeoutSec);
        }
        if (agentBackgroundMax < 1 || agentBackgroundMax > 16) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.background-max 要在 1 ~ 16 之间，当前是：" + agentBackgroundMax);
        }
        if (agentGrepContextMax < 0 || agentGrepContextMax > 20) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.grep-context-max 要在 0 ~ 20 之间，当前是：" + agentGrepContextMax);
        }
        if (agentSummaryMaxChars < 500 || agentSummaryMaxChars > 20_000) {
            throw new IllegalStateException("config/agenthub.yaml 的 agent.summary-max-chars 要在 500 ~ 20000 之间，当前是：" + agentSummaryMaxChars);
        }

        updateCheckEnabled = Boolean.parseBoolean(str(main, "update-check.enabled", "true"));
        updateCheckIntervalMin = Integer.parseInt(str(main, "update-check.interval-minutes", "720"));
        updateCheckTimeoutSec = Integer.parseInt(str(main, "update-check.timeout-seconds", "8"));
        updateCheckRegistry = str(main, "update-check.registry", "").trim();
        // 这一档是"每 N 分钟向公网发几个 GET"，配小了等于拿平台的进程去压别人的 registry；
        // 超时配 0 会让每次查更新都当场失败。两种都不如拒绝启动。
        if (updateCheckIntervalMin < 10) {
            throw new IllegalStateException("config/agenthub.yaml 的 update-check.interval-minutes 至少 10 分钟"
                + "（查更新是给公网发请求，太密等于拿平台去压镜像源），当前是：" + updateCheckIntervalMin);
        }
        if (updateCheckTimeoutSec < 2 || updateCheckTimeoutSec > 30) {
            throw new IllegalStateException("config/agenthub.yaml 的 update-check.timeout-seconds 要在 2 ~ 30 之间，当前是："
                + updateCheckTimeoutSec);
        }
        if (!updateCheckRegistry.isEmpty()
            && !(updateCheckRegistry.startsWith("http://") || updateCheckRegistry.startsWith("https://"))) {
            throw new IllegalStateException("config/agenthub.yaml 的 update-check.registry 要写成完整地址"
                + "（http:// 或 https:// 开头，不带包名），当前是：" + updateCheckRegistry);
        }

        // 模型平台注册表先于 agents 解析：agents.yaml 的 provider: <id> 绑定要在校验时能查到它
        Providers.Registry reg = Providers.load(root.resolve("config/providers.yaml"));
        this.providers = reg.map();
        this.defaultProviderId = reg.defaultId();
        if (!this.providers.isEmpty()) {
            log.info("模型平台注册表：{} 家额外平台，默认平台={} ← config/providers.yaml（{}）", this.providers.size(),
                this.defaultProviderId,
                this.providers.keySet().stream().map(k -> k + "=" + this.providers.get(k).name())
                    .reduce((a, b) -> a + "、" + b).orElse(""));
        }

        Map<String, String> bindings = new LinkedHashMap<>();
        this.agents = parseAgents(root.resolve("config/agents.yaml"), bindings);
        // 绑定指向不存在的平台＝下发那一刻才会炸的配置错，启动时就说清（配错宁可拒绝启动）
        for (Map.Entry<String, String> b : bindings.entrySet()) {
            if (!this.providers.containsKey(b.getValue())) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + b.getKey() + " 绑了 provider="
                    + b.getValue() + "，但 config/providers.yaml 里没有这个平台（现有："
                    + (this.providers.isEmpty() ? "一份都没配" : String.join("、", this.providers.keySet())) + "）");
            }
        }
        this.agentProvider = Map.copyOf(bindings);

        // 关联登记表：读不了不拦启动（只影响下拉里多几个选项），AgentModels.load 里记错误后按空表走
        this.agentModels.load();

        for (Map<String, Object> r : listOf(yaml(root.resolve("config/routes.yaml")), "rules")) {
            Map<String, Object> when = asMap(r.get("when"));
            rules.add(new RouteRule(s(r, "name", "rule"),
                Boolean.parseBoolean(str(when, "budgetZero", "false")),
                strList(when.get("keyword")),
                Boolean.parseBoolean(str(when, "default", "false")),
                strList(r.get("prefer"))));
        }
        fanoutDefaults = strList(yaml(root.resolve("config/routes.yaml")).get("fanout-defaults"));
    }

    /** 单个任务的运行档案目录：runtime/data/tasks/&lt;taskId&gt;/。 */
    public Path taskArchive(String taskId) { return archiveDir.resolve(taskId); }

    /**
     * 「平台自己写的东西」的目录清单——删除连带磁盘文件时唯一允许动手的范围。
     * 为什么不是一个 dataDir 就够：paths.* 与 worktree.dir 各自都可以指到别处，
     * 拿 dataDir 当围栏会漏掉工作树，拿 worktreeDir 单独判又会漏掉档案；
     * 反过来，**工作区路径永远不在这张表里**——那是用户的工程，本工具一个字都不该删。
     */
    public List<Path> ownedDirs() { return List.of(dataDir, archiveDir, patchDir, tmpDir, worktreeDir); }

    /** 围栏判定：目标必须严格落在 ownedDirs 某一项**里面**（不等于它本身——整个库目录不能被一次删除带走）。 */
    public boolean insideOwned(Path p) {
        if (p == null) return false;
        Path t = p.toAbsolutePath().normalize();
        for (Path own : ownedDirs()) {
            Path base = own.toAbsolutePath().normalize();
            if (t.startsWith(base) && !t.equals(base)) return true;
        }
        return false;
    }

    /**
     * 点名的这个模型像不像吃得下图：命中 {@code vision.model-hints} 任一子串算像。
     * 空/null 返回 false——「没点名」是另一句话，由调用方自己判，别把它混成「点名了一个不像的」。
     * 第四十四批⑪：闸门（TaskService.imageGate）、接口下拉（ApiController.agentModels）、界面（app.js 的 visionModelGuess）
     * 三处都要问同一件事，判据写在这里一份，避免各处各算一套。
     */
    public boolean visionNameMatched(String model) {
        if (model == null || model.isBlank()) return false;
        String low = model.toLowerCase(java.util.Locale.ROOT);
        for (String hint : visionModelHints) {
            if (hint != null && !hint.isBlank() && low.contains(hint.toLowerCase(java.util.Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * 这一家带图时，后端闸门会不会要求点名视觉模型（第四十四批⑪）。
     * 界面必须用同一个判据：它原先按传输路的名字（{@code imageInput=='gateway'}）自己判，
     * 于是 codex-gateway（argv-file 递进去、图最终由 8317 那台模型读）在界面上说「这一家吃图」、
     * 点下发却被闸门拒——两套规矩就是那个「截图提问总是不支持」的真根因之一。
     * profile 取不到（通道不在注册表里／名字写错）返回 false：那时由别的口径说话，这里不冒充「要点名」。
     */
    public boolean imageNamedModelRequired(String agentId) {
        if (agentId == null) return false;
        AgentProfile p = agents.get(agentId);
        return p != null && p.imageLandsOnGatewayModel();
    }

    /**
     * 解析 config/agents.yaml 成注册表。启动时和「集成中心」热加载走**同一个方法**——
     * 两处各写一份解析规则的话，热加载进来的那家会和重启后的不一样，这种差异最难查。
     */
    static Map<String, AgentProfile> parseAgents(Path file, Map<String, String> bindings) throws IOException {
        Map<String, AgentProfile> out = new LinkedHashMap<>();
        for (Map<String, Object> a : listOf(yaml(file), "agents")) {
            String id = s(a, "id");
            // 通道 → 模型平台绑定（第七十批）：只有 OPENAI_COMPAT 通道认这个键——CLI/ACP 起子进程，
            // 模型是它自己生态里的名字，绑本平台的平台没有意义，写了就当场拦。
            String prov = s(a, "provider", "").strip();
            if (!prov.isEmpty()) {
                Kind k0;
                try { k0 = Kind.valueOf(s(a, "kind")); } catch (IllegalArgumentException ignore) { k0 = null; }
                if (k0 != null && k0 != Kind.OPENAI_COMPAT) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 kind=" + k0
                        + " 配了 provider=" + prov + "：只有 OPENAI_COMPAT 通道（平台自己发 HTTP）认模型平台绑定，"
                        + "子进程通道的模型是它自己生态里的名字，这条绑定永远不会生效");
                }
                bindings.put(id, prov);
            }
            Map<String, Object> policy = asMap(a.get("writePolicy"));
            Kind kind;
            try {
                kind = Kind.valueOf(s(a, "kind"));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 kind 不认识："
                    + s(a, "kind") + "（只能是 OPENAI_COMPAT / CLI_HEADLESS / ACP）", e);
            }
            String imgMode = s(a, "imageInput", "").trim().toLowerCase(java.util.Locale.ROOT);
            if (!imgMode.isEmpty() && !AgentProfile.IMAGE_MODES.contains(imgMode)) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 imageInput 不认识："
                    + imgMode + "（只能是 " + String.join(" / ", AgentProfile.IMAGE_MODES)
                    + "；写错一个字母不会报错，只会让这条通道永远发不出图，所以在这里当场拦）");
            }
            int imgMax = Integer.parseInt(s(a, "imageMax", "0"));
            if (imgMax < 0) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 imageMax 是负数：" + imgMax
                    + "（0＝跟随全局 vision.max-images，负数没有任何含义）");
            }
            String imgUp = s(a, "imageUpstream", "cli").trim().toLowerCase(java.util.Locale.ROOT);
            if (!AgentProfile.IMAGE_UPSTREAMS.contains(imgUp)) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 imageUpstream 不认识："
                    + imgUp + "（只能是 " + String.join(" / ", AgentProfile.IMAGE_UPSTREAMS)
                    + "；它决定带图时要不要点名视觉模型，写成别的词等于悄悄放弃这道判据，所以在这里当场拦）");
            }
            List<String> imgArgs = strList(a.get("imageArgs"));
            String promptVia = s(a, "promptVia", "argv");
            // 声明与实现必须对得上：这几条判的都是「配了却永远不会生效」——那种错不会报错，
            // 只会让用户每次带图都收到一句"这家吃不下图"，或者更坏：发出去了其实没带图。
            if (!imgMode.isEmpty()) {
                boolean kindOk = switch (imgMode) {
                    case "gateway" -> kind == Kind.OPENAI_COMPAT;
                    case "acp-block" -> kind == Kind.ACP;
                    default -> kind == Kind.CLI_HEADLESS;   // argv-file / stdin-json 都在 CLI 适配器里
                };
                if (!kindOk) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 imageInput=" + imgMode
                        + " 用在 kind=" + kind + " 上没有任何含义（这一条传输路只有 "
                        + ("gateway".equals(imgMode) ? "OPENAI_COMPAT" : "acp-block".equals(imgMode) ? "ACP" : "CLI_HEADLESS")
                        + " 那族适配器会实现；配错了它永远走不到发图那一步，所以在这里当场拦）");
                }
            }
            if (imgMode.equals("stdin-json")) {
                if (!"stdin".equalsIgnoreCase(promptVia.trim())) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 imageInput=stdin-json，"
                        + "但 promptVia=" + promptVia + "：这一条是把图塞进标准输入那条 stream-json 消息里的，"
                        + "提示词不走 stdin 就没人读那条消息（给它加 promptVia: stdin，或改回 argv-file）");
                }
                for (String one : imgArgs) {
                    if (one.contains("{image}")) {
                        throw new IllegalStateException("config/agents.yaml 里 id=" + id
                            + " 的 imageInput=stdin-json，图从标准输入进，imageArgs 模板里不该有 {image}：" + one);
                    }
                }
            }
            if (imgMode.equals("argv-file")) {
                boolean hasPlaceholder = imgArgs.stream().anyMatch(one -> one.contains("{image}"));
                if (imgArgs.isEmpty() || !hasPlaceholder) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 声明了 imageInput=argv-file，"
                        + "但 imageArgs " + (imgArgs.isEmpty() ? "是空的" : "里没有 {image} 占位")
                        + "：" + imgArgs + "。这一条靠把图文件路径拼进命令行才发得出图，没占位＝声明了能力却发不出，"
                        + "所以在这里当场拦（例：imageArgs: [\"--attachment\", \"{image}\"]）");
                }
            }
            List<String> extraDirs = strList(a.get("extraDirArgs"));
            if (!extraDirs.isEmpty()) {
                // 与 imageInput 同一条道理：这些错都不会在运行时报错，只会让「登记了目录却读不到」，
                // 而且看起来像模型自己不肯读，所以一律在这里当场拦。
                if (kind != Kind.CLI_HEADLESS) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 配了 extraDirArgs，"
                        + "但 kind=" + kind + "：目前只有 CLI_HEADLESS 那族适配器会把附加目录拼进命令行，"
                        + "配在别处等于写了一条永远不生效的设置，所以在这里当场拦");
                }
                boolean one = extraDirs.stream().anyMatch(x -> x.contains(AgentProfile.DIR_ONE));
                boolean all = extraDirs.stream().anyMatch(x -> x.contains(AgentProfile.DIR_ALL));
                if (!one && !all) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 extraDirArgs " + extraDirs
                        + " 里没有 " + AgentProfile.DIR_ONE + " 或 " + AgentProfile.DIR_ALL + " 占位，"
                        + "等于声明了能力却发不出去（例：[\"--add-dir\", \"" + AgentProfile.DIR_ONE + "\"]）");
                }
                if (one && all) {
                    throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 extraDirArgs 同时用了 "
                        + AgentProfile.DIR_ONE + " 与 " + AgentProfile.DIR_ALL + "：" + extraDirs
                        + "。前者是按目录重复整组模板、后者是一次展开所有目录，两种语义叠在一起没法判断谁先谁后");
                }
                if (all) {
                    // 只查「装着 {dirs} 的那个参数位」：同一组模板里必然还有开关本身（--add-dir），
                    // 它不含占位，不能被这条判据连坐。
                    for (String x : extraDirs) {
                        if (x.contains(AgentProfile.DIR_ALL) && !x.equals(AgentProfile.DIR_ALL)) {
                            throw new IllegalStateException("config/agents.yaml 里 id=" + id + " 的 extraDirArgs 用了 "
                                + AgentProfile.DIR_ALL + "，它必须单独占一个参数位（写 \"" + AgentProfile.DIR_ALL
                                + "\"），不能和别的字符拼在一起：" + x);
                        }
                    }
                }
            }
            out.put(id, new AgentProfile(id, s(a, "name", id), kind,
                s(a, "command", ""), strList(a.get("args")), s(a, "streamFormat", "text"),
                strList(a.get("capabilities")), s(a, "costTier", "paid"),
                Boolean.parseBoolean(s(a, "streaming", "true")),
                Boolean.parseBoolean(s(a, "longRunning", "false")),
                Boolean.parseBoolean(s(a, "parallelSafe", "false")),
                s(a, "latencyClass", "medium"),
                Boolean.parseBoolean(s(a, "enabled", "true")),
                Integer.parseInt(s(a, "priority", "10")),
                strList(policy.get("readArgs")), strList(policy.get("writeArgs")),
                Boolean.parseBoolean(s(a, "fileAccess", "true")),
                Boolean.parseBoolean(s(a, "writer", "false")),
                strList(a.get("models")), strList(a.get("modelArgs")), strList(a.get("modelProbe")),
                promptVia,
                Boolean.parseBoolean(s(a, "agent", "false")),
                imgMode, imgArgs, imgMax, imgUp,
                extraDirs, strList(a.get("customModels")), strMap(a.get("modelLabels"))));
        }
        return out;
    }

    /**
     * 热加载注册表：集成中心刚写入一家新通道后不必重启服务。
     * 解析失败或解析出空表就原样退回旧表（把原因抛给调用方），绝不会让一次坏写入把已有通道全弄没。
     * @return 新注册表的家数
     */
    public int reloadAgents() throws IOException {
        Map<String, String> bindings = new LinkedHashMap<>();
        Map<String, AgentProfile> next = parseAgents(root.resolve("config/agents.yaml"), bindings);
        if (next.isEmpty()) {
            throw new IllegalStateException("config/agents.yaml 解析出来一条通道都没有，拒绝热加载（保持原注册表 "
                + agents.size() + " 家）");
        }
        for (Map.Entry<String, String> b : bindings.entrySet()) {
            if (!providers.containsKey(b.getValue())) {
                throw new IllegalStateException("config/agents.yaml 里 id=" + b.getKey() + " 绑了 provider="
                    + b.getValue() + "，但模型平台注册表里没有这个平台（现有："
                    + (providers.isEmpty() ? "一份都没配" : String.join("、", providers.keySet())) + "）");
            }
        }
        this.agents = next;
        this.agentProvider = Map.copyOf(bindings);
        return next.size();
    }

    /**
     * 热加载模型平台注册表（界面上增删改平台后调用，不用重启）。失败原样退回旧表。
     * 只换 platforms 这张表；通道绑定不在这里动——绑定跟着 agents.yaml 走（reloadAgents 管）。
     * @return 现在的平台家数
     */
    public int reloadProviders() throws IOException {
        Providers.Registry reg = Providers.load(root.resolve("config/providers.yaml"));
        Map<String, Providers.Provider> next = reg.map();
        // 有通道绑着要被删掉的平台＝这个绑定当场变悬空，先把话说清再换表
        for (Map.Entry<String, String> b : agentProvider.entrySet()) {
            if (!next.containsKey(b.getValue())) {
                throw new IllegalStateException("通道 " + b.getKey() + " 还绑着平台 " + b.getValue()
                    + "，删掉它会让这条通道没有平台可用（先去 config/agents.yaml 解绑，或先别删）");
            }
        }
        this.providers = next;
        this.defaultProviderId = reg.defaultId();
        return next.size();
    }

    /**
     * 这条通道绑的是哪个「模型平台」。没绑（或绑的名字已不在表里）＝null＝走默认平台
     * （agenthub.yaml 的 gateway.*，即本机 llmGateway）。返回 null 不是错误，
     * 是「绝大多数通道的常态」——默认平台不在这份注册表里。
     */
    public Providers.Provider providerFor(String agentId) {
        if (agentId == null) return null;
        String b = agentProvider.get(agentId);
        return b == null ? null : providers.get(b);
    }

    /**
     * 只建这三份：dataDir（库、档案、patch 都挂在它下面）、logDir、tmpDir（通知通道落回执的地方）。
     * dataDir 必须在这儿就有：Db 是照着 dataDir/agenthub.db 直接连的，SQLite 不会替你把父目录建出来。
     * patchDir / archiveDir / worktreeDir 不在这里建——它们各自的使用方在真要写的时候才建
     * （TaskArchive、collectArtifact、Worktrees），启动就在盘上摊三个空壳目录是最没人管的脏东西。
     */
    public void ensureDirs() throws IOException {
        Files.createDirectories(dataDir);
        Files.createDirectories(logDir);
        Files.createDirectories(tmpDir);
    }

    /**
     * 读一份 YAML 成映射。文件打不开就往上抛 IOException——agenthub.yaml 缺了等于运行参数全是猜的，
     * 在这里兜一张空表就是把「配置没加载」变成「配置全默认」。
     * 空文件（SnakeYAML 读出 null）才回<b>空表</b>：那是合法的「文件在，但什么都没写」，
     * 于是每一项都落到 {@link #str} 的默认值上。「打不开」与「是空的」必须是两种结果，
     * 兜成一样就再没人答得出「配置到底加载了没有」。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> yaml(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            Object o = new Yaml().load(in);
            return o == null ? Map.of() : (Map<String, Object>) o;
        }
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return o == null ? Map.of() : (Map<String, Object>) o; }
    /** 取一个「列表的列表」字段（routes.yaml 的 rules、agents.yaml 的 agents）。缺这个键回空表。
     *  元素类型不在这里验（泛型被擦除）：YAML 少缩进一层时，是调用方遍历到那一条才抛 ClassCastException，
     *  报出来的是配置文件的形状问题而不是本方法的空指针，这个顺序是刻意的。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Map<String, Object> m, String key) {
        Object o = m.get(key);
        return o == null ? List.of() : (List<Map<String, Object>>) o;
    }
    /** 列表转字符串列表；传进来的不是列表（写成标量、写成映射、干脆没写）一律回<b>空表</b>，不抛。
     *  不 trim、不丢空串：这些串会原样进 ProcessBuilder 的参数表，空串是一个有意义的参数位，
     *  在这里"顺手清理"等于改命令行。 */
    @SuppressWarnings("unchecked")
    private static List<String> strList(Object o) {
        if (o instanceof List<?> l) { List<String> r = new ArrayList<>(); for (Object x : l) r.add(String.valueOf(x)); return r; }
        return List.of();
    }
    /** 映射转字符串映射（models 的显示名用）；不是映射就回空表，不抛。 */
    @SuppressWarnings("unchecked")
    private static Map<String, String> strMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, String> r = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) r.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            return r;
        }
        return Map.of();
    }
    private static String s(Map<String, Object> m, String k) { return String.valueOf(m.get(k)); }
    private static String s(Map<String, Object> m, String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }
    /**
     * 按点号路径读一项，统一回字符串，数字与布尔由调用方自己 {@code Integer.parseInt} /
     * {@code Boolean.parseBoolean}——配置的形态由 SnakeYAML 决定，这里不猜。
     * 三种「取不到」在这里合成一个结果，都回 {@code d}：中途某段不是映射（把 gateway 下面写成了列表）、
     * 段缺失、值真是 null。所以每个 d 都得是「不配也安全」的那个值——
     * fanout.allow-write 的默认就是按这条写的：默认 false＝拦住并发写，宁可少给权限。
     * 值是空串时原样回空串、不折成默认值：update-check.registry 拿到的一直是 ""，
     * 而这里的 "" 有确定含义「不写死，跟着 ~/.npmrc 走」（要彻底关掉查更新是 notify 那样的 enabled=false，不是留空）。
     */
    @SuppressWarnings("unchecked")
    private static String str(Map<String, Object> m, String dotted, String d) {
        Object cur = m;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map)) return d;
            cur = ((Map<String, Object>) cur).get(part);
        }
        return cur == null ? d : String.valueOf(cur);
    }
    /** 走同一套点号路径取一条列表配置（如 project-brief.files）；取不到就给空表。 */
    @SuppressWarnings("unchecked")
    private static List<String> listAt(Map<String, Object> m, String dotted) {
        Object cur = m;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map)) return List.of();
            cur = ((Map<String, Object>) cur).get(part);
        }
        return strList(cur);
    }
}
