package com.agenthub.adapter;

import com.agenthub.authz.Secrets;
import com.agenthub.cfg.Config;
import com.agenthub.core.ModelSanity;
import com.agenthub.observe.TaskArchive;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 与 llmGateway 的一次流式对话（GatewayAdapter 与 GatewayWriterAdapter 共用，避免两套 SSE 解析各说各话）。
 * 只负责"发出去、收回来、把增量推给界面"；run_started / usage / result 这些**任务级事件由调用方发**，
 * 因为多轮改写时 usage 会被后一轮覆盖（见 TaskService.Sink），必须由调用方汇总后再发一次。
 * 一轮问不成就按同一份请求体重发（见 {@link #HTTP_ATTEMPTS}）：网关在多条免费上游之间派发，
 * 抽到哪一条、哪一条今天挑刺，都不是平台能预判的；发出去的第一个字节都还没有时重发是安全的。
 */
public final class GatewayChat {
    private static final Logger log = LoggerFactory.getLogger(GatewayChat.class);

    /**
     * {@link #ask} 的一轮结局。text 恒不为 null（一路没正文就是空串，调用方别拿 null 判失败）。
     * 三个 token 数是 usage 帧里的原样数字，上游整轮都没带就是 0——这一层不记「有没有报」，
     * 三态（没采到／报了 0）由 TaskService.Sink 凭收到过 usage 事件与否判定，别在这儿补默认值。
     * model 为空串＝网关没在回包里自报模型名，退不退配置值由调用方自己决定。
     */
    public record Reply(String text, long tokIn, long tokOut, long tokCache, String model) {}

    /**
     * 模型这一轮发起的一次工具调用（OpenAI 形 delta.tool_calls 拼出来的结果）。
     * argsJson 是模型现编的参数原文——工具执行前必须由调用方校验（路径围栏、审批），这里不做任何判断。
     */
    public record ToolUse(String id, String name, String argsJson) {}

    /** 一轮网关对话的完整结局：正文 + 工具调用 + 结束原因。tools 为空就是普通问答。 */
    public record ChatResult(String text, List<ToolUse> tools, String finish,
                             long tokIn, long tokOut, long tokCache, String model) {}

    private final Config cfg;
    private final Secrets secrets;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15)).build();

    /**
     * 一轮对话打向哪里（第七十批）：base-url + 解析好的 key + 默认模型。
     * null 平台＝默认平台（agenthub.yaml 的 gateway.*，本机 llmGateway）；非 null＝config/providers.yaml 里绑定的那家。
     * label 只用于日志与档案（"llmGateway" / 平台 name），不参与请求。
     */
    public record Target(String baseUrl, String key, String defaultModel, String label) {}

    /**
     * 按通道解析目标：绑了 provider 就用那个平台的 base-url/key/默认模型，否则走 legacy 的 gateway.*。
     * key 在这里解析（Secrets 缓存），并在档案里只留脱敏形。
     * 默认模型缺位不在这里抛——纯问答可以不点名（模型字段还是得有），真正要发的那一刻才有上下文说清。
     */
    public Target targetFor(String agentId) {
        var p = cfg.providerFor(agentId);
        if (p == null) return legacyTarget();
        String key = p.resolvedKey(secrets);
        TaskArchive.registerSecret(key, Secrets.mask(key));
        return new Target(p.baseUrl(), key, p.defaultModel(), p.name());
    }

    /** 内置默认平台（agenthub.yaml 的 gateway.*，本机 llmGateway）。providers.yaml 的 default: 也可以指向它。 */
    public Target legacyTarget() {
        return new Target(cfg.gatewayBaseUrl, secrets.gatewayKey(cfg.gatewayKeyFile),
            cfg.gatewayModel, "llmGateway");
    }

    /**
     * 跨平台点名的解析结果（第七十一批）：这一轮打向哪个平台 + 点的裸模型名。
     * model 可能是 null/空＝不点名（用 target 的默认模型）；也可能带着 @后缀进来，这里剥干净——
     * 出了这一层，任何人都只该看到裸模型名，@后缀是界面与 API 的表达法，不是 HTTP 请求体里的东西。
     */
    public record Selection(Target target, String model) {}

    /**
     * 把「模型名（可带 @平台后缀）」解析成一次真实的目标选择。
     * <ul>
     *   <li>没后缀（或后缀不像平台 id）＝按通道绑定走 {@link #targetFor}——模型名原样（老任务零迁移）；</li>
     *   <li>{@code @default} ＝内置本机网关（gateway.*），不管这条通道绑的是哪家；</li>
     *   <li>{@code @<平台id>} 命中已启用的登记平台 ＝那家的 base-url/key，模型剥成裸名；</li>
     *   <li>后缀没命中任何平台（不存在／已停用）＝不猜，按通道绑定原样发——composite 名单是界面现给的，
     *       没命中多半是老任务里的普通 @、或平台刚被停用；悄悄改道发去别家反而难查，
     *       真点名失败时日志里 model 带着原样后缀，一眼看得出是哪来的。</li>
     * </ul>
     */
    public Selection select(String agentId, String model) {
        String m = model == null ? "" : model.strip();
        int at = m.lastIndexOf('@');
        if (at <= 0) return new Selection(targetFor(agentId), m.isEmpty() ? null : m);
        String bare = m.substring(0, at).strip();
        String pid = m.substring(at + 1).strip();
        if (bare.isEmpty() || !pid.matches("[a-z0-9][a-z0-9-]*")) return new Selection(targetFor(agentId), m);
        if ("default".equals(pid)) return new Selection(legacyTarget(), bare);
        var p = cfg.providers.get(pid);
        if (p == null || !p.enabled()) return new Selection(targetFor(agentId), m);
        String key = p.resolvedKey(secrets);
        TaskArchive.registerSecret(key, Secrets.mask(key));
        return new Selection(new Target(p.baseUrl(), key, p.defaultModel(), p.name()), bare);
    }

    /**
     * 严格解析「名字@平台」→ 目标端点；解析不了返回 null（绝不回退到别家）。
     * 给 CLI/ACP 通道的关联模型注入用：那些通道点名失败要给出明确原因，
     * select() 的「没命中就按通道绑定原样发」回退在这里是错的——注入错了端点比不注入更难查。
     */
    public Target resolveStrict(String model) {
        String m = model == null ? "" : model.strip();
        int at = m.lastIndexOf('@');
        if (at <= 0) return null;
        String bare = m.substring(0, at).strip();
        String pid = m.substring(at + 1).strip();
        if (bare.isEmpty() || !pid.matches("[a-z0-9][a-z0-9-]*")) return null;
        if ("default".equals(pid)) return legacyTarget();
        var p = cfg.providers.get(pid);
        if (p == null || !p.enabled()) return null;
        String key = p.resolvedKey(secrets);
        TaskArchive.registerSecret(key, Secrets.mask(key));
        return new Target(p.baseUrl(), key, p.defaultModel(), p.name());
    }

    /** 一轮网关对话最多发几次（同一份请求体）。3 次实测能把 ~4% 的单次随机 400 消化掉，再多就是白等。 */
    static final int HTTP_ATTEMPTS = 3;

    public GatewayChat(Config cfg, Secrets secrets) { this.cfg = cfg; this.secrets = secrets; }

    /**
     * 哪些状态值得把同一份请求体再发一次：400（上游抽到一条拒收合法请求体的通道）、
     * 408/429（超时与限流）、5xx（上游自己炸了）。
     * 401/403/404 不重发——那是 Key 或模型名不对，重发三遍只是让界面多转三秒。
     */
    static boolean retryable(int status) {
        return status == 400 || status == 408 || status == 429 || status >= 500;
    }

    /** 重发前等一下：网关换一路上游要时间，紧接着打同一扇门容易再抽中同一条。 */
    private static void backoff(String taskId, String roundTag, int attempt) {
        long ms = 800L * attempt;
        log.warn("[{}] {} 第{}次尝试没过，{} 毫秒后按同一份请求体重发", taskId, roundTag, attempt, ms);
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /**
     * system 为空时只发 user 消息。model 为空（null/blank）时用 config 的 gateway.model 默认值——
     * 用户在界面指定的模型名原样进请求体 model 字段，网关自己认组名或具体模型。
     */
    public Reply ask(String taskId, String model, String system, String userPrompt,
                     AgentAdapter.EventSink sink, TaskArchive ar, String roundTag) throws Exception {
        return ask(taskId, model, system, userPrompt, List.of(), sink, ar, roundTag, null);
    }

    /** 同上，多带一个 target（第七十批）：null＝默认平台（gateway.*），非 null＝绑定的模型平台。 */
    public Reply ask(String taskId, String model, String system, String userPrompt,
                     List<AgentAdapter.Image> images, AgentAdapter.EventSink sink,
                     TaskArchive ar, String roundTag, Target target) throws Exception {
        ArrayNode msgs = om.createArrayNode();
        if (system != null && !system.isBlank()) {
            msgs.addObject().put("role", "system").put("content", system);
        }
        addUserMessage(msgs, userPrompt, images);
        ChatResult r = exchange(taskId, model, msgs, null, sink, ar, roundTag, target);
        return new Reply(r.text(), r.tokIn(), r.tokOut(), r.tokCache(), r.model());
    }

    /**
     * 往 messages 尾部攒一条 user 消息——两条网关通道共用这一处，图的形状只在这儿拼一次。
     * 没贴图时 content 仍是那个字符串（不能把老链路换成数组副形状）；贴了图才升成 OpenAI 的多模态数组
     * {@code [{type:text},{type:image_url,image_url:{url}}]}。
     * 固定「先文字后图」：模型先读到问题再看见图，跟用户在界面上的读法一致；
     * 实测（v35_vision_probe.py A/B 两条）两种顺序上游都吃，带 tools 也不退化。
     */
    static void addUserMessage(ArrayNode messages, String text, List<AgentAdapter.Image> images) {
        ObjectNode m = messages.addObject();
        m.put("role", "user");
        if (images == null || images.isEmpty()) {
            m.put("content", text == null ? "" : text);
            return;
        }
        ArrayNode parts = m.putArray("content");
        parts.addObject().put("type", "text").put("text", text == null ? "" : text);
        for (AgentAdapter.Image im : images) {
            parts.addObject().put("type", "image_url").putObject("image_url").put("url", im.dataUrl());
        }
    }

    /**
     * 带工具的一轮：messages 由调用方攒（含上一条 assistant 的 tool_calls 与随后的 tool 回执），
     * tools 是 OpenAI 形工具目录（null/空＝纯问答，与 {@link #ask} 同一条路）。
     * 这里只负责「问」和「把模型要调工具的原话拼回来」，绝不替调用方执行任何工具——
     * 围栏与审批在调用方（{@link GatewayAgentAdapter}），两处都判才不会出"网关答应了、平台没答应"。
     * target 为 null＝默认平台（gateway.* 的 base-url/key/model），第七十批起的兼容口径。
     */
    public ChatResult exchange(String taskId, String model, ArrayNode messages, JsonNode tools,
                     AgentAdapter.EventSink sink, TaskArchive ar, String roundTag) throws Exception {
        return exchange(taskId, model, messages, tools, sink, ar, roundTag, null);
    }

    public ChatResult exchange(String taskId, String model, ArrayNode messages, JsonNode tools,
                     AgentAdapter.EventSink sink, TaskArchive ar, String roundTag, Target t) throws Exception {
        Target tg = t == null ? targetFor(null) : t;
        if (tg.defaultModel() == null || tg.defaultModel().isBlank())
            throw new IllegalStateException("模型平台「" + tg.label() + "」没有默认模型（config/providers.yaml 的 model 与 "
                + "models 都没给），这条请求拼不出 model 字段——在「模型平台」页给它配一个默认模型，"
                + "或下发时点名一个它名单里的模型");
        long t0 = System.currentTimeMillis();
        String useModel = model == null || model.isBlank() ? tg.defaultModel() : model;
        String key = tg.key();
        String base = tg.baseUrl();
        if (key.isEmpty()) throw new IllegalStateException("模型平台「" + tg.label() + "」没有可用的 Key"
            + "（config/providers.yaml 的 key / key-file 都没配或读不到）");
        if (model != null && !model.isBlank() && !useModel.equals(model)) {
            // 理论上走不到（targetFor 已把默认解析好）；真到了说明默认解析出了空值，如实报，不悄悄换名字
            throw new IllegalStateException("模型平台「" + tg.label() + "」的默认模型解析为空，无法回退");
        }

        ObjectNode body = om.createObjectNode();
        body.put("model", useModel);
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        body.set("messages", messages);
        boolean wantsTools = tools != null && tools.isArray() && !tools.isEmpty();
        if (wantsTools) body.set("tools", tools);
        String json = om.writeValueAsString(body);

        ar.argv("HTTP POST " + base + "/chat/completions " + roundTag,
            java.util.List.of("POST", base + "/chat/completions",
                "Authorization: Bearer " + Secrets.mask(key), "Content-Type: application/json"),
            cfg.root.toString(), java.util.Map.of("model", useModel, "stream", "true"));
        ar.prompt(roundTag.isBlank() ? lastText(messages) : roundTag + "\n\n" + lastText(messages));
        log.info("[{}] {} → 平台「{}」 {} 请求体={} 字节 model={}（默认={}）key={} messages={} 条 tools={} 个",
            taskId, roundTag, tg.label(), base + "/chat/completions", json.length(), useModel,
            tg.defaultModel(), Secrets.mask(key), messages.size(), wantsTools ? tools.size() : 0);
        log.debug("[{}] {} 请求体全文: {}", taskId, roundTag, json);

        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
            .timeout(Duration.ofMinutes(10))
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();

                // 同一份请求体重发（不改一个字段）：网关按 free-only 在多路上游之间派发，其中一路会拒收合法请求体。
        // 2026-10-20 实测：把 t-458b9653 第2轮被拒的那份请求体原样重放 23 次，22 次 200、1 次 400；
        // 把 ask_user 从 tools 里去掉再打 8 次，同样抽到 1 次 400——400 落在哪一路是随机的，
        // 不是这份 body 有问题（不同变体合计 48 次里 3 次 400，约 6%）。
        // 以前一次 400 就把整个任务判死，用户看到的是话说到一半的失败，而同一份 body 再发一次就过去了。
        for (int attempt = 1; ; attempt++) {
            boolean canRetry = attempt < HTTP_ATTEMPTS;
            HttpResponse<InputStream> resp;
            try {
                resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (java.io.IOException e) {
                log.error("[{}] {} 第{}次尝试 平台「{}」不可达 {}: {}", taskId, roundTag, attempt,
                    tg.label(), base, e.toString());
                if (!canRetry) throw new IllegalStateException("模型平台「" + tg.label() + "」不可达（Connection refused）: "
                    + base + " — " + e.getMessage()
                    + "（同一份请求体发 " + attempt + " 次都连不上）", e);
                backoff(taskId, roundTag, attempt);
                continue;
            }
            sink.metric("gateway_attempts", attempt);
            sink.metric("http_status", resp.statusCode());
            log.info("[{}] {} 第{}/{}次尝试 ← 平台「{}」HTTP {} contentLength={}", taskId, roundTag, attempt,
                HTTP_ATTEMPTS, tg.label(), resp.statusCode(), resp.headers().firstValue("content-length").orElse("-"));
            ar.http("HTTP " + resp.statusCode() + " " + roundTag + (attempt > 1 ? " 第" + attempt + "次尝试" : ""));

            if (resp.statusCode() != 200) {
                String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                ar.http("错误响应体: " + err);
                // 请求体只在 DEBUG 日志里，事后翻不到；留进任务档案才对账得上。只在第一次留，
                // 同一份 body 重发三次不必占三份档案。
                if (attempt == 1) ar.frame("平台Agent→" + tg.label() + " " + roundTag + " 被拒的请求体 HTTP " + resp.statusCode(),
                    json.length() > 200_000 ? json.substring(0, 200_000) + "\n…[请求体超长已截断]" : json);
                log.error("[{}] {} 第{}次尝试 平台「{}」返回 {}: {}", taskId, roundTag, attempt, tg.label(),
                    resp.statusCode(), err.substring(0, Math.min(500, err.length())));
                if (canRetry && retryable(resp.statusCode())) { backoff(taskId, roundTag, attempt); continue; }
                throw new IllegalStateException("平台「" + tg.label() + "」HTTP " + resp.statusCode() + ": "
                    + err.substring(0, Math.min(300, err.length()))
                    + (attempt > 1 ? "（同一份请求体连发 " + attempt + " 次都被拒绝）" : ""));
            }
            return readStream(taskId, roundTag, attempt, resp, t0, sink, ar);
        }
    }

    /**
     * 读一路 SSE：把增量推给界面、拼出正文/思考/工具调用，并对回包做体检。
     * 只有一路上游真的把流交出来才会走到这里（HTTP 200），所以这里的失败都是"内容不行"，
     * 不做重试——正文已经按段落推给界面了，重发一遍会在时间线上出现两段一样的话。
     */
    private ChatResult readStream(String taskId, String roundTag, int attempt,
                                  HttpResponse<InputStream> resp, long t0,
                                  AgentAdapter.EventSink sink, TaskArchive ar) throws Exception {
        String tag = roundTag + (attempt > 1 ? " 第" + attempt + "次尝试" : "");
        StringBuilder full = new StringBuilder();
        StringBuilder thought = new StringBuilder();
        long[] usage = new long[3];   // [0]＝输入 [1]＝输出 [2]＝命中缓存的输入（不单独记会把长会话的 token 报大成全价）
        String respModel = "";
        String finish = "";
        List<String[]> tbuf = new ArrayList<>();   // 每个待调工具：{id, name, arguments}，按 index 拼增量
        int chunks = 0, sseLines = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sseLines++;
                sink.addMetric("sse_lines", 1);
                if (sink.cancelled()) break;
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).trim();
                if (payload.equals("[DONE]")) break;
                JsonNode chunk;
                try { chunk = om.readTree(payload); } catch (Exception ignore) { continue; }
                chunks++;
                sink.addMetric("sse_chunks", 1);
                ar.frame("gateway→hub " + tag, payload);
                if (respModel.isEmpty()) respModel = chunk.path("model").asText("");
                JsonNode u = chunk.path("usage");
                if (!u.isMissingNode() && !u.isNull()) {
                    usage[0] = u.path("prompt_tokens").asLong(usage[0]);
                    usage[1] = u.path("completion_tokens").asLong(usage[1]);
                    // 两种口径都认：OpenAI 的 prompt_tokens_details.cached_tokens 与 Anthropic 的 cache_read_input_tokens
                    usage[2] = Math.max(usage[2],
                        Math.max(u.path("prompt_tokens_details").path("cached_tokens").asLong(0),
                            u.path("cache_read_input_tokens").asLong(0)));
                }
                for (JsonNode ch : chunk.path("choices")) {
                    String d = ch.path("delta").path("content").asText("");
                    if (!d.isEmpty()) {
                        if (full.length() == 0) sink.metric("first_output_ms", System.currentTimeMillis() - t0);
                        full.append(d);
                        sink.delta("message", d);
                    }
                    // 思考流：网关把它放在 delta.reasoning / reasoning_content / reasoning_details[].text，
                    // 以前直接丢掉，于是"在想"的十几秒界面一个字都没有，看着像卡死（和 ACP 通道同一口径推给界面）。
                    // 2026-10-18 实测补 reasoning_content：deepseek 系走 OpenAI 兼容口时用的是这个键名，
                    // 只认前两个的代价是「SSE 帧一直在出（chunk=7395）但界面与日志都记 思考=0 字符」——
                    // 一条跑了 193 秒的任务在界面上等于一片空白，这正是用户报的"卡死"观感。
                    String th = ch.path("delta").path("reasoning").asText("");
                    if (th.isEmpty()) th = ch.path("delta").path("reasoning_content").asText("");
                    if (th.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (JsonNode rd : ch.path("delta").path("reasoning_details")) {
                            String t = rd.path("text").asText("");
                            if (!t.isEmpty()) sb.append(t);
                        }
                        th = sb.toString();
                    }
                    if (!th.isEmpty()) {
                        if (thought.length() == 0) sink.metric("first_output_ms", System.currentTimeMillis() - t0);
                        thought.append(th);
                        sink.delta("thought", th);
                    }
                    // 工具调用增量：各家把一次调用切成多条 delta 下发，靠 index 归并；
                    // id/name/arguments 都可能是首块给全、也可能逐块追加，所以 name 与 arguments 一律拼接。
                    for (JsonNode tc : ch.path("delta").path("tool_calls")) {
                        int ix = tc.path("index").asInt(tbuf.size());
                        while (tbuf.size() <= ix) tbuf.add(new String[] {"", "", ""});
                        String[] b = tbuf.get(ix);
                        String cid = tc.path("id").asText("");
                        if (!cid.isEmpty()) b[0] = cid;
                        JsonNode fn = tc.path("function");
                        b[1] += fn.path("name").asText("");
                        b[2] += fn.path("arguments").asText("");
                    }
                    String fr = ch.path("finish_reason").asText("");
                    if (!fr.isEmpty()) finish = fr;
                }
            }
        }
        sink.flushDeltas();
        sink.metric("thought_chars", thought.length());
        List<ToolUse> calls = new ArrayList<>();
        for (String[] b : tbuf) {
            if (b[1].isEmpty()) continue;   // 只有 arguments 没有名字的碎片不是独立调用
            calls.add(new ToolUse(b[0].isEmpty() ? "call_" + (calls.size() + 1) : b[0], b[1], b[2]));
        }
        log.info("[{}] {} 网关完成 模型={} in={} out={} cache={} 字符={} 思考={} 字符 工具调用={} 次 finish={} SSE行={} chunk={} 用时={}ms",
            taskId, tag, respModel, usage[0], usage[1], usage[2], full.length(), thought.length(),
            calls.size(), finish.isBlank() ? "—" : finish, sseLines, chunks, System.currentTimeMillis() - t0);
        // 回包体检（X1）：组名派发时网关可能抽中一个非对话模型，回一句分类标签也算"成功"。
        // 拦下来让它变成可见的失败，而不是把「User Safety: safe」当成答案落进 result。
        // 这一轮模型要是发起了工具，正文空是正常形状，不能用「只回了思考」那条判它失败。
        if (calls.isEmpty() && full.length() == 0 && !sink.cancelled() && thought.length() > 0) {
            throw new IllegalStateException("网关这次只回了思考流、正文为空（模型=" + respModel
                + "，思考 " + thought.length() + " 字符），没有可交付的答案，任务按失败处理。");
        }
        if (calls.isEmpty()) {
            ModelSanity.Verdict v = ModelSanity.check(respModel, full.toString(), cfg.gatewayNotChatMarkers);
            if (!v.ok()) {
                ar.frame("体检→hub " + tag, "model=" + respModel + " verdict=" + v.why());
                log.warn("[{}] {} 回包体检未通过：{}（模型={}）", taskId, tag, v.why(), respModel);
                throw new IllegalStateException("回包体检未通过：" + v.why() + "。网关这次给的模型是「"
                    + (respModel.isEmpty() ? "(未回报模型名)" : respModel) + "」，不是对话模型，"
                    + "这次的回复不算答案。");
            }
        }
        return new ChatResult(full.toString(), calls, finish, usage[0], usage[1], usage[2], respModel);
    }

    /** 档案里贴的那段提问：取消息数组最后一条文本（多轮工具循环时最后一块才是这一轮新加的）。
     *  content 是数组（带图那一副）时把其中的文字片段拼起来，并如实写出这一条挂了几张图——
     *  图不进这段正文（它是二进制，原始字节由 TaskService 另存在运行档案的 attachments/ 里），
     *  但档案里必须看得见「这一条其实带过图」，不然回看时会把一道有图的题读成一道没图的题。 */
    private static String lastText(ArrayNode messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode c = messages.get(i).path("content");
            if (c.isTextual() && !c.asText().isBlank()) return c.asText();
            if (c.isArray()) {
                StringBuilder sb = new StringBuilder();
                int imgs = 0;
                for (JsonNode p : c) {
                    String t = p.path("type").asText("");
                    if ("text".equals(t)) sb.append(p.path("text").asText(""));
                    else if ("image_url".equals(t)) imgs++;
                }
                if (sb.length() > 0 || imgs > 0) {
                    return sb + (imgs > 0 ? "\n〔这一条另带 " + imgs
                        + " 张图，原始字节在运行档案的 attachments/ 里〕" : "");
                }
            }
        }
        return "";
    }
}
