package com.agenthub.adapter;

import com.agenthub.core.ProcTree;
import com.agenthub.observe.TaskArchive;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * CLI 无头适配器：spawn 各家 Agent CLI 的非交互模式（qodercli/claude 的 -p stream-json）。
 * 关键环境处理：剥离 SDK 入口变量，避免子进程误入 Agent-SDK 模式（实测：QODER_AGENT_SDK_ENTRYPOINT 会改变参数契约与鉴权路径）。
 * 全部输入输出可追溯：argv/环境变量处置/prompt 原文/每行 stdout+stderr/退出码 → 日志 + 运行档案。
 */
public final class CliHeadlessAdapter implements AgentAdapter {
    private static final Logger log = LoggerFactory.getLogger(CliHeadlessAdapter.class);
    /** 无正文帧多久聚成一条「执行心跳」事件。5 秒：比界面那条静默告警（45 秒）密得多，又不至于刷上百条。 */
    private static final long HEARTBEAT_MS = 5_000L;
    /**
     * 会让子进程改参数契约的 Agent-SDK 入口变量（实测：设了 QODER_AGENT_SDK_ENTRYPOINT 就要求
     * --print --input-format stream-json --output-format stream-json 全套）。
     * spawn 与模型探测都用这一份名单，避免两处各写一遍再各漏一个。
     */
    public static final List<String> SDK_ENV = List.of(
        "QODER_AGENT_SDK_ENTRYPOINT", "QODER_AGENT_SDK_VERSION", "QODER_SDK_AUTH_PAYLOAD_FILE");

    private final ObjectMapper om = new ObjectMapper();
    /** 平台配置（第九十批）：关联模型注入要查登记表与平台注册表。 */
    private final com.agenthub.cfg.Config cfg;

    public CliHeadlessAdapter(com.agenthub.cfg.Config cfg) { this.cfg = cfg; }

    /**
     * spawn 一家 CLI 的非交互模式并收完整轮输出。四件事决定了这套写法，谁都不许绕过：
     * ① RUNNING.put 必须先于读流——取消是靠 AgentAdapter.RUNNING 查到进程再去收树的；另外单开一条只盯
     *    取消的线程（300ms 一轮），因为下面的循环只在"又进来一行"时才判取消，而 CLI 的子孙会替它握住管道
     *    （实测 codex 0.163.0 另起一个 git fetch，turn 都跑完了还不退出），只靠读流任务永远停在 running。
     * ② stdin 写完立刻关，走位置参数的通道也一样要关：Java 给的是根"没人写也没人关"的管道，
     *    会等输入的 CLI 就挂到人工取消为止（qoder-cli 实测 37 分钟零输出）。
     * ③ 帧形三族：stream-json（system/assistant/user/result）、codex-json（thread/item/turn 事件名）、
     *    以及非 JSON 尾行；退出只等 60 秒，仍在跑就记 exit=-1 并在失败原因里写「等待退出超时」——
     *    这个 -1 是"平台没等到"，不是进程的真实退出码。
     * ④ 失败抛 IllegalStateException 时必须同时带上 stderr 尾巴和 CLI 在帧里自报的那句：
     *    未登录那次实测 stderr 只有句废话，401 和出错的地址全在帧里。
     * 三态口径：channel_ready 里钩子/技能/插件带 *_reported 布尔，没报就写「未上报」；
     * 斜杠命令与子 Agent 没这份标记、缺字段落 0，两种 0 不能混读。usage 帧只在 result / turn.completed 真到过时
     * 才发，没到＝Sink 落 NULL；但帧里的 cache_read_tokens 与 cost_usd 是无条件补 0 再发的，
     * 所以这一家会把「没报缓存/没报金额」记成「报了 0」——三态只到"有没有发帧"那一层。
     * result 帧只带最后一句答复，整轮正文靠 AgentAdapter.chooseResult 换回 sink.assistantText()。
     */
    @Override
    public void execute(RunContext ctx) throws Exception {
        TaskArchive ar = ctx.archive();
        long t0 = System.currentTimeMillis();
        File cwd = resolveWorkdir(ctx);
        List<String> cmd = new ArrayList<>();
        String exe = ctx.profile().command();
        if (exe.toLowerCase().endsWith(".cmd") || exe.toLowerCase().endsWith(".bat")) {
            cmd.add("cmd.exe"); cmd.add("/d"); cmd.add("/c"); cmd.add(exe);
        } else cmd.add(exe);
        // 相对脚本路径按 hub 根解析（和 ACP 通道同一份口径）：子进程 cwd 是任务目录，
        // 不这样处理，自检用的假 CLI 换个 workspace 下发就「找不到模块」。
        List<String> args = new ArrayList<>();
        for (String a : ctx.profile().args()) args.add(AgentAdapter.againstHubRoot(a, cwd, ctx.hubRoot()));
        boolean viaStdin = ctx.profile().promptViaStdin();
        // 关联模型注入（第九十批）：点名带 @平台 后缀、或按名字命中 Agent 关联登记表 → 端点/key/model
        // 注入子进程环境；有 modelArgs 的通道再把裸模型名按模板拼进 argv，没有的靠环境变量做默认模型。
        AgentAdapter.ModelInject inject = cfg == null ? null
            : AgentAdapter.resolveInjected(cfg, ctx, new GatewayChat(cfg, new com.agenthub.authz.Secrets()));
        // 配置挂载先于拼 argv：qoder 这家点名的模型 id 必须带 providerKey 前缀（裸名匹配不到
        // 自定义条目会回落官方 remoteChat，403 pricingUrl 实测），挂载器返回的 altId 就是下发的名字。
        String modelArgValue = null;
        if (inject != null && inject.present()) {
            CliModelConfig.Result mr = CliModelConfig.merge(ctx.profile().id(), ctx.profile().command(), inject.target(), inject.bare());
            if (mr != null) ctx.sink().emit("status", mr.note(), null);
            if (mr != null && mr.altId() != null) modelArgValue = mr.altId();
        }
        cmd.addAll(splice(args, ctx.prompt(), extraArgs(ctx, inject != null && inject.present(), modelArgValue), viaStdin));
        // 位置参数模式 + cmd.exe 包装 + 多行提示词＝cmd 从第一个换行处把命令行截断，
        // 后半截（往往正是【新的问题】）根本到不了 CLI。这一档不许静默发生。
        if (!viaStdin && ctx.profile().viaCmdShim() && ctx.prompt() != null && ctx.prompt().indexOf('\n') >= 0) {
            String warn = "提示词有 " + (ctx.prompt().split("\n", -1).length) + " 行且经 cmd.exe 以位置参数传入："
                + "cmd 会把换行当成分条命令，第一个换行之后的内容到不了 CLI（历史上就是「会话上下文接不上」的根因）。"
                + "请在 config/agents.yaml 给该通道加 promptVia: stdin 后重启。";
            log.warn("[{}] {}", ctx.taskId(), warn);
            ctx.sink().emit("prompt_transport_warn", null,
                om.createObjectNode().put("note", warn).put("lines", ctx.prompt().split("\n", -1).length).toString());
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd);
        pb.redirectErrorStream(false);
        Map<String, String> env = pb.environment();
        Map<String, String> envNotes = new LinkedHashMap<>();
        for (String k : SDK_ENV) if (env.remove(k) != null) envNotes.put(k, "已剥离（避免子进程进入 Agent-SDK 模式）");
        envNotes.put("PATH", env.get("PATH") == null ? "(未设置)" : "透传（" + env.get("PATH").length() + " 字符，不打印明细）");
        envNotes.putAll(AgentAdapter.injectModelEnv(inject, pb));

        String argvLine = String.join(" ", cmd);
        String transport = viaStdin
            ? "提示词走 stdin（" + (ctx.prompt() == null ? 0 : ctx.prompt().length()) + " 字符 / "
                + (ctx.prompt() == null ? 0 : ctx.prompt().split("\n", -1).length) + " 行，不进命令行）"
            : "提示词走位置参数";
        if (ctx.hasImages()) {
            transport += "；带图 " + ctx.images().size() + " 张，传输路=" + ctx.profile().imageMode();
        }
        ar.argv("CLI headless spawn（allowWrite=" + ctx.allowWrite() + "，" + transport + "）",
            cmd, cwd.getAbsolutePath(), envNotes);
        ar.prompt(ctx.prompt());
        log.info("[{}] spawn agent={} allowWrite={} cwd={}\n  argv: {}\n  env: {}",
            ctx.taskId(), ctx.profile().id(), ctx.allowWrite(), cwd, argvLine, envNotes);
        log.debug("[{}] prompt 全文:\n{}", ctx.taskId(), ctx.prompt());

        ctx.sink().emit("run_started", null, om.createObjectNode()
            .put("cmd", argvLine).put("cwd", cwd.getAbsolutePath())
            .put("allowWrite", ctx.allowWrite()).put("via", "CLI_HEADLESS")
            .put("modelInject", inject == null || !inject.present() ? ""
                : inject.bare() + "@" + inject.providerId() + "（端点已注入子进程环境，端点=" + inject.target().baseUrl() + "）")
            .toString());

        Process p;
        try {
            p = pb.start();
        } catch (Exception e) {
            log.error("[{}] spawn 失败: {} | argv={}", ctx.taskId(), e.getMessage(), argvLine);
            ar.stderr("[spawn failed] " + e.getMessage());
            throw new IllegalStateException("Agent 命令无法启动（Cannot run program）: " + e.getMessage(), e);
        }
        ProcTree tree = ProcTree.watch(p);
        RUNNING.put(ctx.taskId(), new Running(p, tree));
        // 抢占窗口：取消可能正好落在 spawn 与登记之间——那一刻 killTree 查不到这一条，标志置了却没人收进程。
        // 所以登记完立刻回看一眼：已经有人取消过就当场收树，不干等下面那圈读流。
        if (ctx.sink().cancelled()) {
            String r = AgentAdapter.killTree(ctx.taskId());
            log.warn("[{}] 起跑登记前就已收到取消，进程树当场回收：{}", ctx.taskId(), r);
            throw new InterruptedException("cancelled");
        }
        // 提示词走 stdin 的通道：写完立刻关＝EOF（CLI 把整段标准输入当提示词）。
        // 提示词走位置参数的通道：Java 给的 stdin 是一根"没人写也没人关"的管道，任何会等输入的
        // CLI 就挂到被人工取消为止（qoder-cli 曾因此 37 分钟零输出），所以同样要立刻关掉。
        //
        // 这一整段必须在<b>另一根线程</b>里跑。以前它是同步的：写 stdin 的那圈还没结束，下面读 stdout 的
        // 循环就还没起跑——而 Windows 的匿名管道只有 4KB 缓冲。实测（2026-10-28，t-145abe25）：带图的一条
        // stream-json 消息 21886 字节，CLI 读走前 4KB 就开始往 stdout 吐帧，那边 stdout 管道一满它就停在写帧上，
        // 这边还停在 write(stdin) 等它把剩下的 17KB 吃下去——两头互等，7 分钟零事件，直到人工取消才当场报
        // 「stdin 处理失败：管道已结束」。同一条通道 4156 字的纯文字提示词一次就写完，所以不复发：
        // 这就是「截图提问一直没响应」的机制，跟哪家模型吃不吃图无关（图超过 3KB 基本就超缓冲了）。
        final boolean jsonlStdin = ctx.hasImages() && "stdin-json".equals(ctx.profile().imageMode());
        if (viaStdin) {
            Thread.ofVirtual().name("cli-stdin-" + ctx.taskId()).start(() -> {
                byte[] pb1;
                try {
                    pb1 = stdinPayload(ctx);
                } catch (Exception e) {
                    log.warn("[{}] 标准输入的内容没组出来（这一发大概要失败）: {}", ctx.taskId(), e.toString());
                    ar.stderr("[stdin] 内容组失败：" + e.getMessage());
                    try { p.getOutputStream().close(); } catch (Exception ignore) { }
                    return;
                }
                try (OutputStream os = p.getOutputStream()) {
                    os.write(pb1);
                    os.flush();
                } catch (Exception e) {
                    // 取消/收树时管道先断，属于正常收尾，不升成 WARN。
                    log.debug("[{}] stdin 处理失败（不影响执行）: {}", ctx.taskId(), e.toString());
                    return;
                }
                ar.stderr("[stdin] " + (jsonlStdin
                    ? "一条 stream-json 用户消息已写入标准输入并关闭（EOF）：正文 "
                        + (ctx.prompt() == null ? 0 : ctx.prompt().length()) + " 字 + "
                        + ctx.images().size() + " 张图的 base64；命令行里不含提示词"
                    : "提示词 " + pb1.length + " 字节已写入标准输入并关闭（EOF）；命令行里不含提示词"));
                log.info("[{}] 提示词经 stdin 送出：{} 字节 / {} 行（argv 内不含提示词，见 prompt.txt；带图={} {}）",
                    ctx.taskId(), pb1.length, (ctx.prompt() == null ? 0 : ctx.prompt().split("\n", -1).length),
                    ctx.hasImages() ? ctx.images().size() : 0, jsonlStdin ? "stream-json" : "纯文本");
            });
        } else {
            try {
                p.getOutputStream().close();
            } catch (Exception e) {
                log.debug("[{}] stdin 关闭失败（不影响执行）: {}", ctx.taskId(), e.toString());
            }
        }

        long[] errBytes = new long[1];
        // 取消要真能掐断：下面读 stdout 的循环只在"又进来一行"时才检查取消标志，而 CLI 的子孙会替它
        // 握住这根管道（实测 codex 0.163.0 另起一个 git fetch 同步插件市场，父进程 turn 都跑完了还不退出，
        // stdout 一个字都不再出），于是任务永远 running、人工取消点多少次都没用。
        // 所以单开一个只盯取消的线程：标志一置起来就把整棵进程树收掉，让 readLine 当场拿到 EOF。
        Thread.ofVirtual().name("cli-cancel-" + ctx.taskId()).start(() -> {
            // 循环条件不能只问包装层：取消自己就把 cmd.exe 杀了，那一刻 isAlive() 变 false，
            // 只盯包装层的看门狗等于在取消生效时退休——实测它一整天一次都没开火，正因此才暴露出
            // 「杀了包装层、子孙还握着管道」这条路。现在包装层没了而名单里还有活的，就继续盯。
            while (!tree.isReaped() && (p.isAlive() || tree.hasLiveKin())) {
                if (ctx.sink().cancelled()) {
                    String r = tree.reap();
                    log.warn("[{}] 收到取消，主动回收进程树：{}", ctx.taskId(), r);
                    return;
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        StringBuilder errTail = new StringBuilder();
        Thread errReader = new Thread(() -> {
            // stderr 不是协议帧，是 CLI 写给控制台的人话：中文 Windows 上那句「'D:/nodejs/claude.cmd' 不是内部
            // 或外部命令」是 GBK 的，按 UTF-8 直读进档案后界面只剩一排方块——而这一次运行里唯一那条失败原因
            // 就是它。逐行过 ProcOut（先 UTF-8 严格、解不动退本机 ANSI），协议帧那两处仍按 UTF-8 不动。
            try (java.io.InputStream es = p.getErrorStream()) {
                com.agenthub.core.ProcOut.pipeLines(es, l -> {
                    errBytes[0] += (l.length() + 1L);
                    ctx.sink().addMetric("stderr_bytes", l.length() + 1L);
                    ar.stderr(l);
                    if (errTail.length() < 8000) errTail.append(l).append('\n');
                    log.debug("[{}] stderr | {}", ctx.taskId(), l);
                });
            } catch (Exception e) { log.debug("[{}] stderr 读取结束: {}", ctx.taskId(), e.toString()); }
        }, "cli-stderr-" + ctx.taskId());
        errReader.start();

        boolean streamJson = "stream-json".equals(ctx.profile().streamFormat());
        // codex 的 --json 是另一套事件名（thread.started / item.completed / turn.completed），
        // 帧形和 Claude/Qoder 的 stream-json 完全不同族，只能单开一路解析——硬套会把每帧都当成未知尾行。
        boolean codexJson = "codex-json".equals(ctx.profile().streamFormat());
        // CLI 在帧里自己报的最后一句错（不是 stderr）：exit=1 时 stderr 经常是废话，
        // 真正的原因只在帧里——留着它才能把失败原因写成人看得懂的一句话。
        String cliErr = null;
        StringBuilder textAcc = new StringBuilder();
        String finalResult = null;
        boolean isError = false;
        long outBytes = 0;
        long lineCount = 0;
        // 无正文帧（thinking_tokens 计数、hook 进度）以前整帧丢掉：实测一条 claude-code 任务 155 帧里
        // 149 帧是这种，界面就跟着空白 29.8 秒，只剩「执行中」。现在按最小间隔聚合成一条心跳，
        // 既不刷出上百条事件，也让「还在动」这件事看得见。
        // lastBeatMs 从 spawn 那一刻算起，不是从 0 算起——心跳的语义是"已经等了 5 秒还没正文"；
        // 从 0 算会让第一个 hook 帧（spawn 后 0.1 秒）立刻抢在「通道就绪」前面发一条，顺序就反了。
        long quietFrames = 0, lastBeatMs = t0;
        boolean readyEmitted = false;
        // 工具回执只带 tool_use_id，不带工具名；要按「哪个工具用了几次、成几次」统计就得自己记住发起时的名字
        Map<String, String> toolIdToName = new LinkedHashMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                lineCount++;
                outBytes += line.length() + 1L;
                ctx.sink().addMetric("stdout_bytes", line.length() + 1L);
                ar.stdout(line);
                if (ctx.sink().cancelled()) {
                    // 同样收整棵树：只 destroy 包装层时子孙还握着这根管道，下面的 waitFor 会干等 60 秒
                    AgentAdapter.killTree(ctx.taskId());
                    break;
                }
                if (line.isBlank()) continue;
                if (codexJson) {
                    if (!line.startsWith("{")) {
                        // 实测 codex 的 stdout 只有一族形状：JSONL。混进来的别的东西（进度条、告警行）
                        // 不能当正文累加，否则最终答案里会夹进无关字符；单列一条状态事件，档案里也留着原文。
                        ctx.sink().emit("status", "codex 输出的一行非 JSON 文本：" + oneLine(line), null);
                        continue;
                    }
                    ar.frame("cli→hub", line);
                    ctx.sink().addMetric("frames", 1);
                    JsonNode ev;
                    try { ev = om.readTree(line); }
                    catch (Exception e) { ctx.sink().emit("status", "JSON 解析失败：" + oneLine(line), null); continue; }
                    String t = ev.path("type").asText("");
                    JsonNode item = ev.path("item");
                    String kind = item.path("type").asText("");
                    if ("thread.started".equals(t)) {
                        // 这一帧＝"CLI 真的起来了"的凭据。注意它不带模型名：exec 的 JSONL 里没有任何一帧
                        // 报本轮用的是哪个模型，所以这里只报会话号，模型那一栏留空＝未上报（不拿配置里的默认顶上）。
                        ctx.sink().emit("channel_ready", "CLI 已就绪 · codex 会话号 " + ev.path("thread_id").asText("（没给）"),
                            om.createObjectNode().put("cli_session_id", ev.path("thread_id").asText("")).toString());
                    } else if ("item.started".equals(t) && "command_execution".equals(kind)) {
                        ctx.sink().tool("call", "shell", null);
                        ctx.sink().emit("tool_call", "shell",
                            om.createObjectNode().put("command", item.path("command").asText("")).toString());
                    } else if ("item.completed".equals(t)) {
                        switch (kind) {
                            case "agent_message" -> {
                                String txt = item.path("text").asText("");
                                if (!txt.isEmpty()) { textAcc.append(txt); ctx.sink().delta("message", txt); }
                            }
                            case "reasoning" -> ctx.sink().emit("thought", item.path("text").asText(""), null);
                            case "command_execution" -> {
                                boolean ok = item.path("exit_code").asInt(-1) == 0
                                    && "completed".equals(item.path("status").asText(""));
                                ctx.sink().tool("result", "shell", ok ? "completed" : "failed");
                                ctx.sink().emit("tool_result", ok ? null : "shell 执行失败",
                                    om.createObjectNode()
                                        .put("command", item.path("command").asText(""))
                                        .put("exit_code", item.path("exit_code").asInt(-1))
                                        .put("status", item.path("status").asText(""))
                                        .put("output", item.path("aggregated_output").asText("")).toString());
                            }
                            // error 这一类实测是配置告警（"disable_response_storage is ignored"），
                            // 不是任务失败：记成状态，别染成时间线上的红色错误。
                            case "error" -> ctx.sink().emit("status", "codex 自报：" + item.path("message").asText(""), null);
                            // 其余 item（file_change / mcp_tool_call / web_search / todo_list…）本机沙箱跑不出来，
                            // 字段名没实测过就不按猜的解析：整帧原样进事件，界面按未知帧显示，档案里也查得到。
                            default -> ctx.sink().emit("status", "codex 帧 item." + (kind.isEmpty() ? "?" : kind)
                                + "：" + item.toString(), null);
                        }
                    } else if ("turn.completed".equals(t)) {
                        JsonNode u = ev.path("usage");
                        var d = om.createObjectNode();
                        d.put("input_tokens", u.path("input_tokens").asLong(0));
                        d.put("output_tokens", u.path("output_tokens").asLong(0));
                        // codex 的缓存命中叫 cached_input_tokens，落库口径和 Anthropic 家统一叫 cache_read_tokens
                        d.put("cache_read_tokens", u.path("cached_input_tokens").asLong(0));
                        d.put("reasoning_output_tokens", u.path("reasoning_output_tokens").asLong(0));
                        d.put("cost_usd", 0);   // 它不给钱数，只给 token——留 0 并说明见下
                        ctx.sink().emit("usage", "codex 用量（它只报 token，没报金额）", d.toString());
                    } else if ("turn.failed".equals(t) || "error".equals(t)) {
                        isError = true;
                        String why = ev.path("error").path("message").asText(ev.path("message").asText(oneLine(line)));
                        cliErr = why;
                        ctx.sink().emit("error", "codex 报错：" + why, null);
                    }
                    continue;
                }
                if (streamJson && line.startsWith("{")) {
                    ar.frame("cli→hub", line);
                    ctx.sink().addMetric("frames", 1);
                    JsonNode ev;
                    try { ev = om.readTree(line); } catch (Exception e) { ctx.sink().delta("message", line); continue; }
                    String type = ev.path("type").asText("");
                    // 子 Agent（CLI 用 Task 这类工具派出去的下一级）的帧带 parent_tool_use_id；
                    // 前缀进事件文字，时间线上就能分清"主 Agent 自己在动"和"它派出去的那一路在动"。
                    String who = ev.path("parent_tool_use_id").asText("").isEmpty()
                        ? "" : "子 Agent·";
                    log.debug("[{}] stream-json type={} keys={}", ctx.taskId(), type, fieldNames(ev));
                    switch (type) {
                        case "system" -> {
                            String sub = ev.path("subtype").asText("");
                            if ("init".equals(sub) && !readyEmitted) {
                                // 第一帧＝"这家 CLI 真的起来了"的凭据：模型、工具数、它自带多少个 MCP 与钩子。
                                // 没有这条，"执行中"和"CLI 压根没启动"在界面上长得一样；而钩子会往模型上下文里
                                // 塞它自己的话，是"答非所问"最常见的来源，所以把它自带了多少外挂一并显示出来。
                                // 技能/插件/子 Agent 一并列上：用户问「桌面端装的技能、插件、skills，平台用
                                // CLI 时能不能用上」，这一帧就是凭据——它们全是 CLI 自己从用户级目录发现的，
                                // 平台一行都没注入，也没加 --strict-mcp-config 之类的开关去屏蔽。
                                // 缺字段一律写「未上报」，不能报 0：0 会被读成「确实一个都没有」。
                                readyEmitted = true;
                                String model = ev.path("model").asText(
                                    ev.path("qodercli_version").asText("（未报模型名）"));
                                int tools = ev.path("tools").size(), mcp = ev.path("mcp_servers").size();
                                int hooks = ev.path("hooks").size(), slash = ev.path("slash_commands").size();
                                boolean toolsKnown = ev.path("tools").isArray();
                                boolean mcpKnown = ev.path("mcp_servers").isArray();
                                boolean hooksKnown = ev.path("hooks").isArray();
                                boolean slashKnown = ev.path("slash_commands").isArray();
                                boolean agentsKnown = ev.path("agents").isArray();
                                boolean skillsKnown = ev.path("skills").isArray();
                                int skills = ev.path("skills").size();
                                boolean pluginsKnown = ev.path("plugins").isArray();
                                int plugins = ev.path("plugins").size(), agents = ev.path("agents").size();
                                var pn = om.createArrayNode();
                                ev.path("plugins").forEach(x -> pn.add(x.path("name").asText("")));
                                var d = om.createObjectNode();
                                d.put("model", model);
                                d.put("cwd", ev.path("cwd").asText(""));
                                d.put("cli_session_id", ev.path("session_id").asText(""));
                                d.put("permission_mode", ev.path("permissionMode").asText(""));
                                d.set("tools", toolsKnown ? ev.path("tools").deepCopy() : om.createArrayNode());
                                d.put("tools_reported", toolsKnown);
                                d.set("mcp_servers", mcpKnown ? ev.path("mcp_servers").deepCopy() : om.createArrayNode());
                                d.put("mcp_reported", mcpKnown);
                                d.set("skills", skillsKnown ? ev.path("skills").deepCopy() : om.createArrayNode());
                                d.put("skills_reported", skillsKnown);
                                d.put("hooks_reported", hooksKnown);
                                d.set("plugins", pluginsKnown ? pn : om.createArrayNode());
                                d.put("plugins_reported", pluginsKnown);
                                d.put("agents", agents);
                                d.put("agents_reported", agentsKnown);
                                d.put("slash_commands", slash);
                                d.put("slash_reported", slashKnown);
                                ctx.sink().emit("channel_ready",
                                    "CLI 已就绪 · 模型 " + model
                                        + " · " + (toolsKnown ? "工具 " + tools : "工具未上报")
                                        + " · " + (mcpKnown ? "MCP " + mcp : "MCP 未上报")
                                        + " · " + (hooksKnown ? "钩子 " + hooks : "钩子未上报")
                                        + " · " + (slashKnown ? "斜杠命令 " + slash : "斜杠命令未上报")
                                        + " · " + (skillsKnown ? "技能 " + skills : "技能未上报")
                                        + " · " + (pluginsKnown ? "插件 " + plugins : "插件未上报")
                                        + " · " + (agentsKnown ? "子 Agent " + agents : "子 Agent 未上报"),
                                    d.toString());
                                log.info("[{}] 通道就绪 model={} tools={} mcp={} hooks={} slash={} skills={} plugins={} agents={} cwd={}",
                                    ctx.taskId(), model, tools, mcp, hooks, slash, skills, plugins, agents,
                                    ev.path("cwd").asText(""));
                            } else {
                                quietFrames++;
                                ctx.sink().addMetric("quiet_frames", 1);
                                long now = System.currentTimeMillis();
                                if (now - lastBeatMs >= HEARTBEAT_MS) {
                                    lastBeatMs = now;
                                    String extra = ev.path("estimated_tokens").isMissingNode()
                                        ? "" : "，估算已产出 " + ev.path("estimated_tokens").asLong() + " token";
                                    var d = om.createObjectNode();
                                    d.put("subtype", sub);
                                    d.put("quiet_frames", quietFrames);
                                    if (ev.hasNonNull("hook_name")) d.put("hook_name", ev.path("hook_name").asText(""));
                                    ctx.sink().emit("progress",
                                        "仍在执行 · 已收到 " + quietFrames + " 帧无正文输出（最近 " + sub + extra
                                            + "）· 这条只作心跳，不代表进度",
                                        d.toString());
                                }
                            }
                        }
                        case "assistant" -> {
                            for (JsonNode blk : ev.path("message").path("content")) {
                                String t = blk.path("type").asText();
                                if (t.equals("text")) { textAcc.append(blk.path("text").asText()); ctx.sink().delta("message", blk.path("text").asText()); }
                                else if (t.equals("thinking")) ctx.sink().emit("thought", blk.path("thinking").asText(""), null);
                                else if (t.equals("tool_use")) {
                                    String tn = blk.path("name").asText("工具");
                                    // 记 id→名字：回执只带 tool_use_id，不记就统计不出「哪个工具用了几次」
                                    if (blk.hasNonNull("id")) toolIdToName.put(blk.path("id").asText(), tn);
                                    ctx.sink().tool("call", tn, null);
                                    ctx.sink().emit("tool_call", who + tn, blk.path("input").toString());
                                }
                            }
                        }
                        case "user" -> {
                            for (JsonNode blk : ev.path("message").path("content")) {
                                if (blk.path("type").asText().equals("tool_result")) {
                                    String tn = toolIdToName.get(blk.path("tool_use_id").asText(""));
                                    ctx.sink().tool("result", tn,
                                        blk.path("is_error").asBoolean(false) ? "failed" : "completed");
                                    // 主 Agent 的结果保持老口径（text=null，界面按工具调用配对显示）；
                                    // 只有子 Agent 那一层才标出来，免得时间线看不出是谁跑的。
                                    ctx.sink().emit("tool_result",
                                        who.isEmpty() ? null : who + "工具结果", blk.path("content").toString());
                                    // 第四十五批：无头权限档把「需要审批」的调用直接当成拒绝回给模型，
                                    // 原文形如「Error: Allow reading F:\...?」。以前这条只是工具结果里的一行，
                                    // 用户能看到的只有模型自己在答复里道歉（s-44cf42a3 就是这样）。
                                    // 这里认出来单独发一条事件，界面才能当场说清「是被谁拦的、怎么放行」。
                                    String denied = denialLine(contentText(blk.path("content")));
                                    if (denied != null) {
                                        var d = om.createObjectNode();
                                        d.put("tool", tn == null ? "" : tn);
                                        d.put("raw", denied);
                                        d.put("advice", "这是 CLI 自己的权限档拦的，不是平台拦的。"
                                            + "要让它读工作区外的目录，在界面「附加可读目录」里登记那个目录"
                                            + "（qoder-cli / claude-code / codex 认这一项），下一问就会带上；"
                                            + "这一问不用重发。");
                                        ctx.sink().emit("permission_denied",
                                            "CLI 按权限档拒绝了这次调用，没有执行：" + denied + "（工具 " 
                                                + (tn == null || tn.isBlank() ? "未报" : tn) + "）",
                                            d.toString());
                                    }
                                }
                            }
                        }
                        case "result" -> {
                            finalResult = ev.path("result").asText(textAcc.toString());
                            isError = ev.path("is_error").asBoolean(false);
                            var data = om.createObjectNode();
                            data.put("input_tokens", ev.path("usage").path("input_tokens").asLong(0));
                            data.put("output_tokens", ev.path("usage").path("output_tokens").asLong(0));
                            // 缓存命中：Anthropic 口径的 usage 把重复的上下文算在 cache_read 里，
                            // 不读它就会把「实际新算的 token」报大成全价 token（长会话尤其明显）。
                            data.put("cache_read_tokens", ev.path("usage").path("cache_read_input_tokens").asLong(0));
                            data.put("cache_write_tokens", ev.path("usage").path("cache_creation_input_tokens").asLong(0));
                            data.put("cost_usd", ev.path("total_cost_usd").asDouble(0));
                            data.put("duration_ms", ev.path("duration_ms").asLong(0));
                            data.put("session_id", ev.path("session_id").asText(""));
                            data.put("num_turns", ev.path("num_turns").asLong(0));
                            data.put("result", finalResult);
                            ctx.sink().emit("usage", null, data.toString());
                            log.info("[{}] result 事件 is_error={} duration_ms={} turns={} in={} out={} cache_read={} cache_write={} cost={}",
                                ctx.taskId(), isError, data.path("duration_ms").asLong(), data.path("num_turns").asLong(),
                                data.path("input_tokens").asLong(), data.path("output_tokens").asLong(),
                                data.path("cache_read_tokens").asLong(), data.path("cache_write_tokens").asLong(),
                                data.path("cost_usd").asDouble());
                        }
                        default -> ctx.sink().delta("message", line);
                    }
                } else {
                    textAcc.append(line).append('\n');
                    ctx.sink().delta("message", line + "\n");
                }
            }
        }
        boolean finished = p.waitFor(60, TimeUnit.SECONDS);
        // 回收整棵进程树：.cmd 启动器由 cmd.exe 包一层，真跑 CLI 的是它的子孙，
        // 只 destroy 包装层的话子孙会活到系统重启为止（见 core/ProcTree）。
        String reaped = tree.reap();
        // 登记表不留死条目：留着的话这条任务被再点一次取消时，cancel 会「收到一个进程」而以为
        // 还有活的东西在收尾，于是它自己不再落终态——界面就永远停在执行中。
        RUNNING.remove(ctx.taskId());
        int exit = p.isAlive() ? -1 : p.exitValue();
        log.info("[{}] CLI 进程树回收：{}", ctx.taskId(), reaped);
        ar.stderr("[进程树] " + reaped);
        ctx.sink().flushDeltas();
        errReader.join(2000);
        ctx.sink().metric("exit_code", exit);
        long runMs = System.currentTimeMillis() - t0;
        log.info("[{}] 子进程结束 exit={} stdout行数={} stdout字节={} stderr字节={} 用时={}ms 结果文本={} 字符",
            ctx.taskId(), exit, lineCount, outBytes, errBytes[0], runMs,
            finalResult == null ? textAcc.length() : finalResult.length());

        if (ctx.sink().cancelled()) throw new InterruptedException("cancelled");
        if (isError || (finalResult == null && (streamJson || exit != 0))) {
            String err = (errTail.isEmpty() ? "" : errTail.toString().substring(0, Math.min(1200, errTail.length())))
                + (finalResult != null && errTail.isEmpty() ? finalResult : "");
            // 未登录那次实测：stderr 只有 "Reading prompt from stdin..."，401 与出错的地址全在帧里。
            // 只把 stderr 端上来，用户看到的就是句废话，所以 CLI 自报的那一句要单独带进失败原因。
            String tail = cliErr == null || cliErr.isBlank() || err.contains(cliErr)
                ? "" : " 该 CLI 自报：" + oneLine(cliErr);
            log.error("[{}] Agent 进程失败 exit={} is_error={} stderr={} CLI自报={} 档案={}",
                ctx.taskId(), exit, isError, oneLine(err), oneLine(cliErr == null ? "" : cliErr), ar.dir());
            throw new IllegalStateException("Agent 进程失败: exit=" + exit
                + (finished ? "" : " (等待退出超时)") + " stderr=" + oneLine(err) + tail);
        }
        String out = finalResult != null ? finalResult : textAcc.toString();
        // 和 ACP 同一个坑的另一家：CLI 自己那条 result 帧只带最后一句答复，
        // 回答跨了好几条 assistant 消息时（中间还夹着工具调用），光看它会剩个尾巴。
        // 判据在 AgentAdapter.chooseResult 里（和 Sink 写事件行用的是同一份口径）。
        String full = AgentAdapter.chooseResult(out, ctx.sink().assistantText());
        if (!full.equals(out)) {
            log.info("[{}] CLI 的 result 帧只有 {} 字符，是整轮正文（{} 字符）的尾巴，改用整轮正文",
                ctx.taskId(), out.length(), full.length());
            out = full;
        }
        ar.result(out);
        ctx.sink().emit("result", out, null);
    }

    /**
     * 权限档参数 + 模型参数 + 带图参数 + 附加可读目录，一起插到 {prompt} 之前。
     * 指定了模型但该通道没配 modelArgs＝界面不该给这个选项（modelSelectable=false）；
     * 真走到了这里（比如带 model 的旧任务重试）就明确报错，而不是静默用默认模型。
     * <p>带图这一段（第四十四批）只在注册表声明了 {@code imageInput: argv-file} 时才出参数：
     * 模板整组按每张图重复一次（{@code ["--attachment","{image}"]} → 每张图一对）。
     * 图路径取的是运行档案里已经落盘的那份（{@link AgentAdapter#attachmentFiles}）——
     * 路径不存在当场抛，绝不把一根空路径塞进命令行让 CLI 自己去报"文件不存在"。
     */
    static List<String> extraArgs(RunContext ctx, boolean modelInjected, String modelArgValue) {
        List<String> out = new ArrayList<>(ctx.profile().policyArgs(ctx.allowWrite()));
        String bare = ctx.modelBare();
        boolean hasArgs = !ctx.profile().modelArgs().isEmpty();
        if (!bare.isBlank() && hasArgs) {
            // 挂载器给了带前缀的点名的（qoder＝<providerKey>/<model>）用它，否则按裸名拼模板
            out.addAll(ctx.profile().modelArgsFor(modelArgValue != null ? modelArgValue : bare));
        } else if (!bare.isBlank() && !hasArgs && !modelInjected) {
            // 没配 modelArgs、也没注入端点＝这条通道没法按任务点名模型，明确报错（老规矩）
            throw new IllegalStateException("通道 " + ctx.profile().id() + " 不支持指定模型（config/agents.yaml 未配 modelArgs），"
                + "请把模型留空用它的默认模型。");
        }
        // 剩下那档：没配 modelArgs 但注入了端点 —— argv 不传模型，OPENAI_MODEL/ANTHROPIC_MODEL 环境变量
        // 会把它的默认模型切到关联模型上（认这些变量的 CLI 直接生效）。
        List<String> paths = new ArrayList<>();
        // 只有按文件路径传图那一条口（argv-file）才去档案里要路径。stdin-json 的图从内存里的 base64 进
        // 标准输入、gateway/acp-block 根本不走这个适配器：对它们调 attachmentFiles 会凭空多一道
        // 「档案目录必须有这张图」的要求——存盘失败时本该照发的 stdin 那条路也会被一起拦掉。
        if (ctx.hasImages() && ctx.profile().imageNeedsFile()) {
            for (java.nio.file.Path p : AgentAdapter.attachmentFiles(ctx)) paths.add(p.toString());
        }
        out.addAll(ctx.profile().imageArgsFor(ctx.hasImages(), paths));
        // 附加可读目录（第四十五批）：按该通道在 agents.yaml 里声明的模板拼（qoder-cli / codex 是
        // ["--add-dir","{dir}"]，claude-code 是 ["--add-dir","{dirs}"]）。没声明模板的通道拿到空表——
        // 「登记了却没生效」由编排层在时间线上说明，不在这一层静默吃掉。
        out.addAll(ctx.profile().extraDirArgsFor(ctx.extraDirs()));
        return out;
    }

    /**
     * 提示词走 stdin 的通道，这一轮标准输入里到底写什么（第四十四批）。
     * <p>没带图＝原样一条提示词（改造前那个字节序，一个字都不多）。
     * <p>{@code imageInput: stdin-json} 且带了图＝改成一行 stream-json 用户消息：
     * 这种 CLI 的提示词口只有一个（标准输入），要么收纯文本、要么收一条 JSONL 消息，
     * 没有第三种能把图递进去的姿势。JSON 形状按它上游那套消息格式：
     * {@code {type:user, message:{role:user, content:[{type:text},{type:image,source:{type:base64,…}}]}}}，
     * 文字块在前、图块按带的顺序跟在后面——与网关那条 multimodal 数组同一个读法。
     * <p>这条路只在带图时才改形状：纯文字仍走裸提示词，免得一次"支持带图"把已有全绿的文本链路换掉。
     */
    static byte[] stdinPayload(RunContext ctx) throws Exception {
        String prompt = ctx.prompt() == null ? "" : ctx.prompt();
        if (!ctx.hasImages() || !"stdin-json".equals(ctx.profile().imageMode())) {
            return prompt.getBytes(StandardCharsets.UTF_8);
        }
        ObjectMapper m = new ObjectMapper();
        var msg = m.createObjectNode();
        msg.put("type", "user");
        var inner = msg.putObject("message");
        inner.put("role", "user");
        var parts = inner.putArray("content");
        parts.addObject().put("type", "text").put("text", prompt);
        for (AgentAdapter.Image im : ctx.images()) {
            int comma = im.dataUrl() == null ? -1 : im.dataUrl().indexOf(',');
            if (comma < 0) throw new IllegalStateException("带图的一整条消息没法组：这张图的 data URL 里没有 base64 段");
            parts.addObject().put("type", "image")
                .putObject("source").put("type", "base64")
                .put("media_type", im.mime()).put("data", im.dataUrl().substring(comma + 1));
        }
        return (m.writeValueAsString(msg) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 把 writePolicy 的参数插到 {prompt} 之前：多数 CLI 把提示词当结尾位置参数，
     * 标志放最后会被当作提示词的一部分。
     * viaStdin＝提示词不进命令行：{prompt} 这个占位直接删掉，权限/模型参数照常插在它原来的位置。
     */
    static List<String> splice(List<String> template, String prompt, List<String> policy) {
        return splice(template, prompt, policy, false);
    }

    /**
     * 拼装的正主，规则只有三条：只替换**第一个** {prompt}（模板里再出现就当字面量留着），
     * policy 参数插在它之前（多数 CLI 把提示词当结尾位置参数，标志放最后会被算进提示词），
     * 模板压根没有占位时把参数追加到结尾（至少还跑得起，只是权限参数落到了最后）。
     * viaStdin=true 时只删占位、不追加提示词本体，argv 里因此绝不出现提示词原文——长度与内容都不进命令行。
     */
    static List<String> splice(List<String> template, String prompt, List<String> policy, boolean viaStdin) {
        List<String> out = new ArrayList<>();
        boolean inserted = false;
        for (String a : template) {
            if (!inserted && a.equals("{prompt}")) {
                out.addAll(policy);
                if (!viaStdin) out.add(prompt);
                inserted = true;
            } else out.add(a);
        }
        if (!inserted) { out.addAll(policy); if (!viaStdin) out.add(prompt); }
        return out;
    }

    /**
     * 只喂 DEBUG 日志：列出这一帧顶层有哪几个键名，用来对账"CLI 换版本后改了字段名"。
     * 不递归、不排序、不看值，也绝不参与任何解析判断——界面与档案都不吃它。
     */
    private static String fieldNames(JsonNode n) {
        List<String> ks = new ArrayList<>();
        n.fieldNames().forEachRemaining(ks::add);
        return ks.toString();
    }

    /**
     * 折成一行：连续空白压成一个空格，null 当空串。
     * 与同名的另两家不是一个实现——AcpAdapter 那个截到 400 字、TaskService 那个只折换行并截 600 字且空输入回
     * 固定话；这一家**不截长度**，所以别拿它包可能很长的正文，要看全文去运行档案。
     */
    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }

    /**
     * 把 tool_result 的 content 摊成纯文字（第四十五批判权限拒绝用）。
     * 这一字段各家形状不同：有的是字符串，有的是 {@code [{type:text,text:…}]} 数组，
     * 还有的干脆是别的东西。只取文字，拿不到就退回原样 JSON——判据只认那两句固定句式，不会误伤。
     */
    static String contentText(JsonNode c) {
        if (c == null || c.isMissingNode() || c.isNull()) return "";
        if (c.isTextual()) return c.asText();
        if (c.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode one : c) {
                if (one.isTextual()) sb.append(one.asText()).append('\n');
                else if (one.has("text")) sb.append(one.path("text").asText("")).append('\n');
            }
            return sb.toString();
        }
        return c.toString();
    }

    /**
     * 认「CLI 自己按权限档拒了」的那一行，返回那一行原文；不是这种就回 null。
     * 实测（2026-10-28，qoder-cli 1.1.80，{@code --permission-mode default}）的原文只有两种形状：
     * {@code Error: Allow reading F:\...?} 与 {@code Error: Allow Bash to run: ls ...?}。
     * 判据只认 {@code Error: Allow …?} 这一句式（首尾都在），不靠猜"读不到/没权限"这类词——
     * 模型自己解释权限时也会说这些话，扫进来就成了假告警。
     */
    static String denialLine(String text) {
        if (text == null || text.isBlank()) return null;
        for (String line : text.split("\n")) {
            String t = line.trim();
            String low = t.toLowerCase(java.util.Locale.ROOT);
            if (low.startsWith("error: allow ") && t.endsWith("?")) return t;
        }
        return null;
    }

    /**
     * 工作目录为空、路径不存在或根本不是目录时，退回本进程的 user.dir 而不报错——任务跑得起来优先。
     * 于是 run_started 里的 cwd 是**退回之后的真值**，跟用户在界面选的目录可能不是同一个，对账以它为准。
     * 连带一条：TaskService 收集交付物用的是任务原本的 workdir，那一项为空就直接返回，
     * 所以这种任务"没有交付物"只说明没处收集，不等于 CLI 没改文件。
     */
    private File resolveWorkdir(RunContext ctx) {
        String wd = ctx.workdir();
        if (wd != null && !wd.isBlank() && new File(wd).isDirectory()) return new File(wd);
        return new File(System.getProperty("user.dir"));
    }
}
