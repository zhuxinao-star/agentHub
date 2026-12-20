package com.agenthub.core;

import java.util.List;

/** 统一领域模型（详细设计 §3/§6）。core 不依赖任何协议。 */
public final class Models {
    private Models() {}

    /**
     * 协议族——只有这三种，`adapter/` 按它选实现（一处分支，见 router 与 TaskService 的取适配器处）。
     * OPENAI_COMPAT＝平台自己发 HTTP 请求问网关（没有子进程）；CLI_HEADLESS＝起子进程读它吐的 JSON 流；
     * ACP＝起子进程走 JSON-RPC 双向握手（要 initialize / session/new）。
     * 新增一家 Agent 时先判它属于哪族，而不是新加一个枚举值——协议差异只允许停在 adapter 层。
     */
    public enum Kind { OPENAI_COMPAT, CLI_HEADLESS, ACP }

    /**
     * 允许的图 MIME → 落盘扩展名。上传口只认这张表里的类型，不用「看起来像图片」这种猜法当校验；
     * 回读时按扩展名反查 MIME，所以这张表也是「存档目录里哪些文件算图」。
     * <p>放 core 是因为两边都要读它且不许各写一遍：编排层（{@code TaskService.noteAttachments}
     * 落盘、{@code loadAttachments} 回读）按它存，适配层（{@code AgentAdapter.attachmentFiles}）按它
     * 把命令行里的图路径拼回来。两处各拼一次的结果是「存档里叫 1.jpg、发给 CLI 的是 1.jpeg」——
     * 文件不存在，CLI 只会说一句找不到图，用户看到的是"图没发出去"，根因却在两个字符串常量上。
     */
    public static final java.util.Map<String, String> VISION_MIME_EXT = java.util.Map.of(
        "image/png", "png", "image/jpeg", "jpg", "image/webp", "webp",
        "image/gif", "gif", "image/bmp", "bmp");

    /** 带图的原始字节落在运行档案的这个子目录里（编排层存、适配层按路径取，两边都指这一个名字）。 */
    public static final String ATTACH_DIR = "attachments";

    /** 第 index 张（从 0 数）图在运行档案 attachments/ 目录里的文件名；MIME 认不出来回 null＝这张没落盘。 */
    public static String attachFileName(int index, String mime) {
        String ext = VISION_MIME_EXT.get(mime == null ? "" : mime);
        return ext == null ? null : (index + 1) + "." + ext;
    }

    /**
     * 剥掉 composite 模型 id 的 @平台后缀（第七十一批）：{@code qwen3@siliconflow → qwen3}，
     * {@code free-fast@default → free-fast}。没有后缀原样回。
     * 与 GatewayChat.select 的解析口径一致：认**最后一个** @（模型 id 本身含 @ 的情况按同样规则切，
     * 后缀不像平台 id 时调用方自会原样回退，这里只管剥，不判对错）。
     */
    public static String bareModelName(String model) {
        if (model == null) return model;
        int at = model.lastIndexOf('@');
        return at <= 0 ? model : model.substring(0, at);
    }

    /**
     * 任务状态机。{@link #terminal()} 为真的那三个才是终态，落库与通知都按它判。
     * 正常路径是 draft→routed→queued→running；排队中被取消直接落 cancelled（不经过 running），
     * 已在跑的取消由 {@code TaskService.cancel} 先置标志、终态仍由工作线程写。
     * <p><b>awaiting_approval 目前没有任何代码往里写</b>：任务等用户点审批时它的 state 依然是 running，
     * 界面上那颗「等待审批」徽标是按 approvals 表里有没有待处置单算出来的（app.js 的 waitingAp），
     * 不是读这个状态值。留着它是因为过滤下拉框与样式表都有这一档，要用就得先让审批链路真的写它。
     */
    public enum TaskState {
        draft, routed, queued, running, awaiting_approval,
        succeeded, failed, cancelled;
        public boolean terminal() { return this == succeeded || this == failed || this == cancelled; }
    }

    /**
     * Agent 注册表条目。
     * readArgs/writeArgs：只读档与写档各自追加的 CLI 参数（写在 agents.yaml，代码不认具体厂商）。
     * fileAccess：该通道是否有真实文件能力（网关纯对话为 false，界面对「允许改文件」给出准确说明）。
     * writer：true＝"平台执行器"通道。模型本身碰不到磁盘，只按约定格式输出编辑块，
     *        由 AgentHub 校验路径围栏后落盘（见 adapter/GatewayWriterAdapter）。
     * models：界面上可指定的模型候选（配置里写死的静态名单）。
     * modelArgs：把所选模型传给 CLI 的参数模板，含 {model} 占位（如 ["-m","{model}"]）；
     *            空＝该通道不支持按任务指定模型（网关类走请求体 model 字段，见 GatewayChat）。
     * modelProbe：现场探测模型名单要追加的参数（如 ["--list-models"]）；空＝不探测，只用 models 名单。
     * promptVia：提示词怎么送进子进程。argv＝当位置参数（默认）；stdin＝写标准输入后立刻关（EOF）。
     *   Windows 上 command 是 .cmd/.bat 时，进程实际是 cmd.exe /d /c 该脚本，而 cmd 把命令行里的
     *   换行当成分条命令来读——多行提示词会被从第一个换行处截断（实测：只收到首行 / 完全收不到）。
     *   所以凡走 .cmd 包一层、且提示词可能带换行的通道，都必须用 stdin。
     */
    public record AgentProfile(
        String id, String name, Kind kind,
        String command, List<String> args, String streamFormat,   // CLI_HEADLESS / ACP
        List<String> capabilities, String costTier,               // free | quota | paid
        boolean streaming, boolean longRunning, boolean parallelSafe,
        String latencyClass, boolean enabled, int priority,
        List<String> readArgs, List<String> writeArgs, boolean fileAccess,
        boolean writer, List<String> models, List<String> modelArgs, List<String> modelProbe,
        String promptVia,
        /** agent＝"平台自研 Agent"通道（见 adapter/GatewayAgentAdapter）：kind 仍是 OPENAI_COMPAT，
         *  但循环在平台手里——模型自己决定 list/read/grep/write/run_command，工具由平台代办。
         *  与 writer（平台执行器：一次性出编辑块）互不覆盖，两条通道并存供用户挑。 */
        boolean agentLoop,
        /**
         * imageInput＝这一家怎么把用户贴的图送进去（第四十四批）。取值见 {@link #IMAGE_MODES}，
         * 不配＝没验过它吃图，带图下发当场拒并说清原因（第三十五批的写法是按 kind 一刀切，
         * 把「子通道不可能吃图」当成了事实，实测三家 ACP 自报 {@code promptCapabilities.image=true}、
         * qodercli 自带 {@code --attachment}、codex 自带 {@code -i/--image}，全部被误拒）。
         * 这是**逐家量出来的能力声明**，不是配置者想不想开的问题：没测过的通道留空就是留空。
         */
        String imageInput,
        /**
         * 带图时要追加的参数模板，{@code {image}} 换成图落盘后的绝对路径。
         * <ul>
         *   <li>{@code argv-file}：这一组按**每张图重复一次**（{@code ["--attachment","{image}"]}、
         *       {@code ["-i","{image}"]}）；</li>
         *   <li>{@code stdin-json}：这一组只在带图时追加一次，模板里不该有 {@code {image}}
         *       （claude 用 {@code ["--input-format","stream-json"]}）。</li>
         * </ul>
         */
        List<String> imageArgs,
        /** imageMax＝这一家一次最多吃几张图；0/不配＝跟随全局 vision.max-images。超过就当场拒，绝不静默只发第一张。 */
        int imageMax,
        /**
         * imageUpstream＝这张图<b>最终落到哪台模型上被读</b>（第四十四批⑩）。
         * 只有 {@code cli}（默认，图由那家 CLI 自己交给它上游的模型）与 {@code gateway}
         * （图绕一圈还是要回到本机 llmGateway 点名）两个值。
         * <p>为什么不能拿 {@code imageInput} 那条传输路当判据：传输路只说「图怎么递出去」，
         * 不说「谁来读」。codex-gateway 走的是 {@code argv-file}（CLI 收路径），可它把路径交给 codex 之后，
         * codex 按<b>自己名单</b>判这台模型吃不吃图——判「不吃」就不发字节、改成三行占位文字（2026-10-28 抓包实测），
         * 转发口再把原图接回、按点名的模型打 8317。于是「这一发能不能真读出图」最终取决于<b>网关那侧的模型名</b>，
         * 与传输路叫什么无关。这一项就是把这个信息摊开写：标成 gateway 的通道，带图时照样要点名视觉模型。
         */
        String imageUpstream,
        /**
         * 附加可读目录的参数模板（第四十五批）：工作区之外、用户点名要 Agent 也能读的目录
         * （界面上的「附加可读目录」那一排芯片，跨工作区持久保存）。
         * <p>两种占位，按 CLI 自己的参数形状选，不许写别的东西：
         * <ul>
         *   <li>{@code {dir}}：整组模板<b>按每个目录重复一次</b>
         *       （qoder-cli / codex 的 {@code ["--add-dir","{dir}"]} → 每个目录一对）；</li>
         *   <li>{@code {dirs}}：占一个 argv 位，<b>所有目录在此一次展开</b>
         *       （claude-code 的 {@code ["--add-dir","{dirs}"]} → {@code --add-dir d1 d2}）。</li>
         * </ul>
         * 不配＝这一家没有「把工作区外的目录并进来」的办法。登记了目录也不会被静默吞掉：
         * 下发时平台会在时间线上说明「这家通道不认附加可读目录」。
         */
        List<String> extraDirArgs,
        /**
         * 自定义模型放行名单（A+B 方案）：只登记经实测该 CLI 无头模式 -m 能认的自定义模型名
         * （例：qoder-cli 的 free-fast、deepseek/deepseek-v4.1-flash-1017-free）。
         * ModelCatalog 从桌面版配置读到的自定义 provider 只有名字在这里登记过才 usable=true、前端才可选；
         * 没登记的仍灰着不可选，防止「选了用不了」。
         */
        List<String> customModels,
        /**
         * 静态名单的显示名映射（可空）：models 里的模型 id → 下拉里给人看的名字
         * （例：qoder-cli 的 qmodel_latest → Qwen4-Max）。查不到就原样显示 id；
         * 只影响界面文案，传给 CLI 的仍是 id。
         */
        java.util.Map<String, String> modelLabels
    ) {
        /** 这个名字是不是已在 config/agents.yaml 的 customModels 里登记放行。 */
        public boolean customModelAllowed(String model) {
            return model != null && customModels != null && customModels.contains(model.trim());
        }
        /** 提示词走标准输入（不进命令行参数）。 */
        public boolean promptViaStdin() {
            return "stdin".equalsIgnoreCase(promptVia == null ? "argv" : promptVia.trim());
        }
        /** 该命令是否要靠 cmd.exe 起（.cmd/.bat 包装脚本）。 */
        public boolean viaCmdShim() {
            String c = command == null ? "" : command.toLowerCase();
            return c.endsWith(".cmd") || c.endsWith(".bat");
        }
        /** 勾选「允许改文件」= false 时走只读档；true 走写档（没配 writeArgs 的通道靠审批兜底）。 */
        public List<String> policyArgs(boolean allowWrite) {
            return allowWrite ? (writeArgs == null ? List.of() : writeArgs)
                              : (readArgs == null ? List.of() : readArgs);
        }
        /**
         * 这个通道能不能按任务换模型：网关走请求体 model 字段，CLI 靠 modelArgs 模板，
         * ACP 靠 session/set_config_option（模型名单由它自己在 session/new 的 configOptions 里给）。
         */
        public boolean modelSelectable() {
            return kind == Kind.OPENAI_COMPAT || kind == Kind.ACP
                || (modelArgs != null && !modelArgs.isEmpty());
        }
        /**
         * 把所选模型拼成 CLI 参数：modelArgs 里的 {model} 换成模型名（如 ["-m","{model}"] → ["-m","qwen3-max"]）。
         * 没指定模型或没配模板＝返回空（用该 CLI 自己的默认模型）。
         */
        public List<String> modelArgsFor(String model) {
            if (model == null || model.isBlank() || modelArgs == null || modelArgs.isEmpty()) return List.of();
            List<String> out = new java.util.ArrayList<>();
            for (String a : modelArgs) out.add(a.replace("{model}", model));
            return out;
        }
        /**
         * 同上，但"指定了模型却传不出去"直接抛错：静默改用默认模型是最难查的偏差
         * （界面显示用了 A，实际跑的是 B）。
         */
        public List<String> modelArgsOrThrow(String model) {
            List<String> args = modelArgsFor(model);
            if (model != null && !model.isBlank() && args.isEmpty()) {
                throw new IllegalStateException("通道 " + id + " 不支持指定模型（config/agents.yaml 未配 modelArgs），"
                    + "请把模型留空用它的默认模型。");
            }
            return args;
        }

        /**
         * 带图的四条传输路（agents.yaml 的 imageInput 只能写这几个词）。每个值都对应一次实测：
         * {@code gateway}=OpenAI 兼容口 image_url、{@code argv-file}=命令行传图文件路径、
         * {@code stdin-json}=标准输入喂一条 stream-json 用户消息、{@code acp-block}=ACP prompt 里的 image 内容块。
         */
        public static final java.util.Set<String> IMAGE_MODES = java.util.Set.of(
            "gateway", "argv-file", "stdin-json", "acp-block");

        /** 归一化后的传输路；没配或配了不认的词回 null＝这一家按「没验过吃图」处理。 */
        public String imageMode() {
            String v = imageInput == null ? "" : imageInput.trim().toLowerCase(java.util.Locale.ROOT);
            return IMAGE_MODES.contains(v) ? v : null;
        }

        /** 这一家吃不吃图（闸门与界面共用同一个判据，不许两处各写一遍）。 */
        public boolean takesImages() { return imageMode() != null; }

        /** {@link #imageUpstream} 只认这两个词（配错启动就报错，见 cfg/Config）。 */
        public static final java.util.Set<String> IMAGE_UPSTREAMS = java.util.Set.of("cli", "gateway");

        /**
         * 这张图最终是不是落在<b>本机 llmGateway 点名的那台模型</b>上被读。
         * {@code imageInput: gateway} 自己就是网关，所以也算；其余只有显式标了 {@code imageUpstream: gateway}
         * 才算——判据只在这一处算，闸门与界面都调它（同一件事不许两处各写一遍）。
         */
        public boolean imageLandsOnGatewayModel() {
            String mode = imageMode();
            if ("gateway".equals(mode)) return true;
            String up = imageUpstream == null ? "" : imageUpstream.trim().toLowerCase(java.util.Locale.ROOT);
            return "gateway".equals(up);
        }

        /** 只有 {@code argv-file} 这一条要把图落成文件再传路径；stdin-json、acp-block、gateway 都不落。 */
        public boolean imageNeedsFile() { return "argv-file".equals(imageMode()); }

        /**
         * 拼带图参数：{@code argv-file} 把整组模板按每张图重复一次（{@code {image}} 换成该图落盘的路径）；
         * {@code stdin-json} 只在带图时追加一次原模板（模板里出现 {@code {image}} 是配置写错，直接抛，
         * 不把它当字面量塞进命令行）；其余模式回空表。
         * <p>「这次有没有带图」与「图落在哪几个路径」是两件事，必须分开传：stdin-json 的图从标准输入里的
         * base64 进，压根不需要文件路径，若只按路径表是否为空来判带图，它就会在没档案时静默丢掉
         * {@code --input-format stream-json}——命令行退回纯文本口，标准输入里那条 JSONL 会被当成提示词原文。
         */
        public List<String> imageArgsFor(boolean hasImages, List<String> imagePaths) {
            List<String> tpl = imageArgs == null ? List.of() : imageArgs;
            String mode = imageMode();
            if (mode == null || !hasImages || tpl.isEmpty()) return List.of();
            List<String> out = new java.util.ArrayList<>();
            if (mode.equals("stdin-json")) {
                for (String a : tpl) {
                    if (a.contains("{image}")) {
                        throw new IllegalStateException("通道 " + id + " 的 imageInput 是 stdin-json，"
                            + "图从标准输入进，imageArgs 模板里不该有 {image}：" + a);
                    }
                    out.add(a);
                }
                return out;
            }
            if (!mode.equals("argv-file")) return List.of();   // gateway / acp-block 的图不进命令行
            if (imagePaths == null || imagePaths.isEmpty()) {
                throw new IllegalStateException("通道 " + id + " 声明了 argv-file（图按文件路径传），"
                    + "这一轮带了图却一个路径都没有：宁可当场失败，也不把一条没有图的命令发出去、"
                    + "让用户以为 agent 看了图");
            }
            for (String path : imagePaths) {
                for (String a : tpl) out.add(a.replace("{image}", path));
            }
            return out;
        }

        /** 附加可读目录模板里允许出现的两个占位（配错启动就报错，见 cfg/Config）。 */
        public static final String DIR_ONE = "{dir}", DIR_ALL = "{dirs}";

        /** 这一家认不认附加可读目录（注册表里配了 extraDirArgs 才算数）。 */
        public boolean takesExtraDirs() { return extraDirArgs != null && !extraDirArgs.isEmpty(); }

        /**
         * 把登记好的附加目录拼成 CLI 参数：{@code {dir}} 模板按目录逐个重复，
         * {@code {dirs}} 模板在所有目录的位置一次展开。没配模板或没目录＝空表（调用方负责说清原因）。
         */
        public List<String> extraDirArgsFor(List<String> dirs) {
            if (!takesExtraDirs() || dirs == null || dirs.isEmpty()) return List.of();
            List<String> out = new java.util.ArrayList<>();
            boolean variadic = extraDirArgs.stream().anyMatch(a -> a.contains(DIR_ALL));
            if (variadic) {
                for (String a : extraDirArgs) {
                    if (a.contains(DIR_ALL)) out.addAll(dirs);
                    else out.add(a);
                }
                return out;
            }
            for (String dir : dirs) {
                for (String a : extraDirArgs) out.add(a.replace(DIR_ONE, dir));
            }
            return out;
        }
    }

    /**
     * routes.yaml 里的一条规则。匹配口径只在 {@code router/Router.route} 一处实现，别处不许再算一遍。
     * 判命中是三档（自上而下 first-match）：{@code isDefault} 那条不看关键词直接算中；
     * keyword 非空则<b>命中任一</b>子串即中（任一侧大小写折过一次，YAML 是人手写的）；
     * keyword 为空又不是兜底＝这条永远不命中，写规则时别指望它"匹配所有"。
     * prefer 是候选通道 id，取第一个「注册表里有 + 启用 + 过当前闸门」的，顺序就是优先级。
     * budgetZero 为真表示这条规则<b>只在任务勾了免费档时才参与匹配</b>（不是"命中后强制免费"）。
     * 名单为空＝不追加限制，不是"名单里有一个空字符串"。
     */
    public record RouteRule(String name, boolean budgetZero, List<String> keyword,
                            boolean isDefault, List<String> prefer) {}

    /** 适配器发出的事件；text 对 message/thought 增量做聚合。 */
    public record AgentEvent(long seq, String taskId, String type, String text, String data, long ts) {}

    /**
     * 工作区＝用户登记过的工程目录（不是临时翻文件夹翻到的路径）。
     * 下发任务时从这份列表里选，路径命中时会更新 lastUsedAt/useCount。
     * memory：用户自己写的「项目长期记忆」（约定、常用命令、坑），平台在该工作区的每次任务里原文注入，
     *         不自动改写——只有用户点保存才变。
     * hidden：第五十二批的「隐藏」档。登记一条没删、会话一条没动，只是不再摆到会话页的下拉与侧栏里；
     *         在「工作区」页仍然看得见（灰显、沉到最后），点「恢复显示」就回来。
     *         库里没这一列的老行读出来是 0＝不隐藏，隐藏是用户后加的意愿，不能默认替他隐。
     */
    public record Workspace(long id, String name, String path, String note, String memory,
                            long addedAt, long lastUsedAt, int useCount, boolean hidden) {}

    /**
     * 一条会话：同一个工作区下的一串连续提问。
     * 执行档（通道/模型/免费档/写档/赛马名单/串联）全部记在会话上，因为这一层的口径是「这条会话怎么跑」：
     * 续问不用再选一遍，侧栏点开就是那套档。fanoutAgents 空＝没勾赛马；
     * reviewAgent null＝用配置里的 chain.reviewer（不是"没有审查者"）。
     * <p>记忆分两层：memory＝会话的滚动摘要（平台用免费网关压缩出来的要点，不是原始记录）；
     * sumUpto＝已经并进摘要的最后一条消息 id，它之后的消息按原文注入（摘要不覆盖近期对话）。
     * 原文始终存在 messages 表里——摘要是加速手段，不是唯一真相，摘要失败也不丢历史。
     */
    public record Session(String id, String workspacePath, String title, String agentId, String model,
                          /** 会话级 ACP 会话模式（第七十九批，deveco 的 build/plan/goal 那一档）；
                           *  null＝不点名，用通道自己的默认。只对报 configOptions[id=mode] 的通道有意义。 */
                          String mode,
                          String memory, long sumUpto, boolean budgetZero, boolean allowWrite,
                          boolean fanout, List<String> fanoutAgents, boolean chain, String reviewAgent,
                          int msgCount, long createdAt, long updatedAt) {
        /** 只换标题，其余（执行档、记忆、水位）原样：首问给会话起名用。 */
        public Session withTitle(String newTitle) {
            return new Session(id, workspacePath, newTitle, agentId, model, mode, memory, sumUpto,
                budgetZero, allowWrite, fanout, fanoutAgents, chain, reviewAgent, msgCount, createdAt, updatedAt);
        }
    }

    /**
     * 一条会话消息。taskId 指向产生它的那条任务（可空：系统提示/占位）。
     * ctx＝这条要不要作为历史原文喂给下一轮：
     * 失败回复与分类器标签都是 ctx=0——界面上照常显示（用户要看得见失败），
     * 但绝不能再被当成"上次就是这么答的"喂给模型（实测 t-6ddd1a6b 就是把
     * 「User Safety: safe」和一条 429 报错当历史发回去，模型回"没看到任务描述"）。
     */
    public record Message(long id, String sessionId, String role, String taskId, String content, long ts, boolean ctx) {}

    /**
     * 一条任务的可变载体——与上面那些 record 相反，编排链路要边跑边改（状态、用量、交付物路径），
     * 所以用公有字段而不是构造器全参。
     * 只有 {@code TaskService} 与 {@code store/Db} 该改它；适配器通过 {@code RunContext.Sink} 回报，
     * 不直接持有 Task，免得协议层绕过状态机去写终态。
     * <p>null 与"没有"要分开看：sessionId null＝一次性任务（不是会话编号为空）；model null＝用通道默认模型；
     * runDir null＝就在 workdir 里跑；stage null＝普通任务；{@code injectBrief} 是 Boolean，
     * null＝跟随配置，true/false 才是这一条点名（详见该字段注释）。
     * <p>costUsd / tokensIn / tokensOut 是<b>累计值</b>：{@code Db.updateTaskState} 用 MAX(库里, 传进来的)
     * 只往上抬，具体数字由 {@code Db.writeMetrics} 写；所以走状态更新时传 0 等于"不动已累计的数字"，
     * 不许把它读成"这次花了 0"。
     */
    public static final class Task {
        public String id;
        public String parentId;          // fanout/编排子任务
        public String sessionId;         // 属于哪个会话（null＝一次性任务）
        public String prompt;
        public String agentId;
        public String model;             // 用户指定的模型（null＝用通道默认）
        public String mode;              // 用户指定的 ACP 会话模式（null＝通道默认；第七十九批）
        public String workdir;
        /** 本次真正执行用的目录：独立工作树（W2）时与工作区不同；null＝就在 workdir 里跑。 */
        public String runDir;
        /** 串联（W3）里的段名：dev / review；null＝普通任务。 */
        public String stage;
        /** 串联父任务上记录的「审查段实际用哪家」（点名为 null 时＝用配置 chain.reviewer 的解析结果）。 */
        public String reviewAgent;
        public TaskState state = TaskState.draft;
        public boolean budgetZero;
        public boolean allowWrite;       // 分级权限：false=只读通道
        /**
         * 项目说明注入（W5）：null＝跟随 config 的 project-brief.enabled；
         * true/false＝这一条任务点名要/不要注入。「没配」和「配成不注入」是两件事，所以用 Boolean 而不是 boolean。
         */
        public Boolean injectBrief;
        /** 本条任务点名要求全文注入的技能名（第四批）；null/空＝没点名。 */
        public List<String> skills;
        public String result;
        public String error;
        public String errorKind;         // 错误分类码，见 core/Errors
        public double costUsd;
        public long tokensIn, tokensOut;
        public long createdAt, startedAt, finishedAt;
        public String patchFile;
    }
}
