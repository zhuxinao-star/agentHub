package com.agenthub.api;

import com.agenthub.adapter.AgentAdapter;
import com.agenthub.adapter.GatewayChat;
import com.agenthub.cfg.Config;
import com.agenthub.core.Models;
import com.agenthub.observe.TaskArchive;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Responses→Chat 转发口（第三十八批）：让<b>只吃 OpenAI Responses 协议的子进程 CLI</b>也能吃到本机的
 * llmGateway，而不必去改网关、也不必将就一个更老的 Codex。判据是实测的：Codex CLI 0.164 收到
 * {@code wire_api = "chat"} 直接拒绝启动并回一句「is no longer supported」，而 8317 只到
 * {@code /v1/chat/completions}——两边都不肯让，中间这一跳只能平台来转。
 *
 * <p><b>为什么是平台转一跳，而不是网关加一个 /v1/responses</b>：网关那句 404 是它自己的边界
 * （2026-10-25 实测 {@code POST /v1/responses} → 404，源码里也没有 responses 这条路由），
 * 而这一发只是「某个 CLI 想进来」——把它关在平台侧，用户不用重编 8317 那份 jar，
 * 网关对外的口径也一个字节都没变。
 *
 * <p><b>转的只有文字</b>：codex 一份请求体里带着 9 个工具定义（exec_command / write_stdin / view_image
 * 那一路，实测数出来的），这一层<b>原样不收、也不代跑</b>——工具的落地执行归各通道自己与审批中心管（见
 * {@link com.agenthub.adapter.GatewayAgentAdapter} 的围栏口径），转发口没有任务号、没有审批人，
 * 一旦在这儿答应跑命令就成了「谁都没批过」的口子。所以这条路<b>是问答与出方案的路，不是执行器的路</b>：
 * 挂上它的那条通道因此标成 fileAccess:false，界面名字里也写明白「只问答」。
 * 上游模型真要调工具（我们没把 tools 发过去，正常不会发生）走 {@link MarkupScrub}：那一块标记不吃进正文，
 * 换成一句「转发口吃掉了它想调的 X」的说明，日志同样留一行——绝不静默，也绝不把标记当答复端给用户。
 *
 * <p><b>只出流式</b>：{@code stream:false} 当场 400 回一句中文，不猜调用方想要什么副形状。
 * 思考流（{@code delta.reasoning_content}）在这一层丢掉：Responses 的思考是独立的 reasoning 条目，
 * 凭空造 {@code response.reasoning_summary_text.delta} 而前面没有对应的 output_item，
 * 是一条不合规的流——宁可不显示思考，也不发一份 codex 可能判成协议错的流。
 *
 * <p><b>没有任务号就没有档案</b>：{@link TaskArchive#quiet()} 静默档复用同一条网关客户端
 * （{@link GatewayChat#exchange}，含它那套「同一份请求体重发三次」与 SSE 解析），
 * 但不往 {@code runtime/data/tasks/} 造没主的目录。协议细节进服务日志。
 */
@RestController
public class CodexTransit {
    private static final Logger log = LoggerFactory.getLogger(CodexTransit.class);

    /**
     * 调用方在自己的配置里把 base_url 写成 {@code http://127.0.0.1:8321/proxy/gw/v1}，
     * 客户端再拼上 {@code /responses} 打过来——所以这一条是整个映射，不是前缀。
     */
    public static final String RESPONSES_PATH = "/proxy/gw/v1/responses";

    /**
     * codex 判定「这个模型不吃图」时<b>不发字节</b>，改发三行文字（2026-10-28 抓包实测的原形状，
     * 见 runtime/data/tmp/v45_capture_reqs/req_19_raw.json）：
     * <pre>
     *   {"type":"input_text","text":"&lt;image name=[Image #1] path=\"D:/.../attachments/1.png\"&gt;"}
     *   {"type":"input_text","text":"image content omitted because you do not support image input"}
     *   {"type":"input_text","text":"&lt;/image&gt;"}
     * </pre>
     * 它问的是<b>它自己名单里的这个模型</b>吃不吃图，而我们这条通道真正的上游是本机 8317 的视觉模型——
     * 名单里没有这个名字很正常（{@code -m} 允许点名单外的模型）。照原样转出去就是
     * 「一份只有文字的请求 + 一个成功的任务 + 模型回一句读不出图」：图静默没了，界面上还全绿
     * （t-bd836374 实测：35 秒成功，答复是「图片内容无法读取，我无法辨认其中的 CODE 标签」）。
     * 所以这一层认这三行，按占位里那个路径把原图接回来。
     */
    private static final String OMIT_NOTE = "image content omitted because you do not support image input";
    /** 占位的第一行：只有 `path="…"` 里那个路径是我们要的。 */
    private static final java.util.regex.Pattern OMIT_OPEN =
        java.util.regex.Pattern.compile("^<image name=\\[Image #\\d+\\] path=\"(.+)\">$");
    /** 占位的第三行，与第一行配对；中间那句是 {@link #OMIT_NOTE}。 */
    private static final String OMIT_CLOSE = "</image>";

    /** 档案里的图按扩展名回推 MIME（{@link Models#VISION_MIME_EXT} 的反向表，别再手写一份常量）。 */
    private static final Map<String, String> MIME_BY_EXT = Models.VISION_MIME_EXT.entrySet().stream()
        .collect(java.util.stream.Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey));

    private final Config cfg;
    private final GatewayChat chat;
    private final ObjectMapper om = new ObjectMapper();

    /** 网关客户端自己new（三条网关适配器都是这个写法）：转发口不额外要一个 Spring bean，
     *  Key 仍旧由 {@link com.agenthub.authz.Secrets} 现读现用，不落盘不打印。 */
    public CodexTransit(Config cfg, com.agenthub.authz.Secrets secrets) {
        this.cfg = cfg;
        this.chat = new GatewayChat(cfg, secrets);
    }

    @PostMapping(RESPONSES_PATH)
    public void responses(@RequestBody String raw, HttpServletRequest h, HttpServletResponse res)
        throws IOException {
        String who = callerId(h);
        JsonNode body;
        try {
            body = om.readTree(raw);
        } catch (Exception e) {
            reject(res, 400, "请求体不是合法 JSON，转发口不猜：" + e.getClass().getSimpleName()
                + "：" + brief(e.getMessage()));
            return;
        }
        if (!body.path("stream").asBoolean(false)) {
            reject(res, 400, "这个转发口只出流式：请求体里的 stream 必须是 true"
                + "（各家 Responses 客户端默认都带；不带说明这一发想要的副形状这里没有）");
            return;
        }
        String model = body.path("model").asText("").trim();
        List<String> omitted = omittedImagePaths(body);
        List<String> lost = new ArrayList<>();
        for (String p : omitted) if (recoverImage(p) == null) lost.add(p);
        if (!lost.isEmpty()) {
            reject(res, 400, "这一发带图，但 codex 把图换成了「image content omitted because you do not "
                + "support image input」的占位文字（它按自己名单里 \"" + model + "\" 这个模型判的），"
                + "转发口想按占位里的路径把原图接回来，接不回来：" + String.join("、", lost)
                + "——不是平台任务档案 attachments/ 里的图，或文件已经不在了，或超过了 vision.max-image-kb="
                + cfg.visionMaxImageKb + "KB。这一转发出去就是一句「读不出图」的答复配一个绿色的成功，"
                + "平台不发这种：换一条实测吃图的通道（网关那两条 / ACP 那几家），或把图里的内容写成文字。");
            return;
        }
        if (!omitted.isEmpty()) {
            log.info("[transit {}] codex 把 {} 张图写成了「不支持图像输入」的占位文字，转发口按档案路径把原图接回："
                + "{}", who, omitted.size(), omitted);
        }
        ArrayNode msgs = toChatMessages(om, body, this::recoverImage);
        if (msgs.isEmpty()) {
            reject(res, 400, "input 里转不出一句可发给网关的话：没有 message 项，或它们的正文全是空的"
                + "（工具回执、reasoning 这类条目这里不代发）");
            return;
        }
        Map<String, Integer> dropped = droppedTypes(body);
        int tools = body.path("tools").isArray() ? body.path("tools").size() : 0;
        List<String> wanted = new ArrayList<>();
        for (JsonNode t : body.path("tools")) {
            String n = t.path("name").asText("");
            if (!n.isEmpty() && wanted.size() < 12) wanted.add(n);
        }
        log.info("[transit {}] codex→网关 model={}（空则用配置默认 {}）messages={} 条 跳过项={} "
                + "工具={} 个不代跑{} input={} 字节",
            who, model.isEmpty() ? "(默认)" : model, cfg.gatewayModel, msgs.size(), dropped, tools,
            wanted.isEmpty() ? "" : "（" + String.join(",", wanted) + "）", raw.length());
        addNoToolsNote(msgs, tools);

        Sse sse = new Sse(res, om, "resp_" + who, model.isEmpty() ? cfg.gatewayModel : model);
        MarkupScrub scrub = new MarkupScrub();
        StringBuilder thought = new StringBuilder();
        AgentAdapter.EventSink sink = new AgentAdapter.EventSink() {
            @Override public long emit(String type, String text, String dataJson) { return 0; }
            @Override public void delta(String type, String chunk) {
                if ("message".equals(type)) {
                    String safe = scrub.feed(chunk);
                    if (!safe.isEmpty()) sse.delta(safe);
                } else if ("thought".equals(type)) thought.append(chunk);   // 见类注释：这一层不发思考条目
            }
            @Override public void flushDeltas() { sse.flush(); }
            @Override public boolean cancelled() { return sse.broken(); }
        };
        GatewayChat.ChatResult r;
        try {
            r = chat.exchange("transit-" + who, model, msgs, null, sink, TaskArchive.quiet(), "转发");
        } catch (Exception e) {
            String why = rootMsg(e);
            log.warn("[transit {}] 网关这一发没成：{}", who, why);
            if (!sse.started()) {
                reject(res, 502, "网关这一发没成（转发口没发出过一个字节，可直接重发）：" + why);
            } else {
                sse.fail(why);   // 头已经发出去了，只能把这条流判失败，不能假装还在
            }
            return;
        }
        String tail = scrub.finish();
        if (!tail.isEmpty()) sse.delta(tail);
        if (!r.tools().isEmpty()) {
            log.warn("[transit {}] 上游回了 {} 个工具调用，转发口不代跑，已按文字丢弃：{}",
                who, r.tools().size(), r.tools().stream().map(GatewayChat.ToolUse::name).toList());
        }
        if (thought.length() > 0) log.info("[transit {}] 思考流 {} 字符按口径丢弃（不发 reasoning 条目）",
            who, thought.length());
        if (scrub.swallowed() > 0 || scrub.neutralised() > 0) {
            log.warn("[transit {}] 上游把工具调用演成了正文：摘掉 {} 字符标记块（它想调：{}）、"
                    + "另把 {} 枚没配对的协议形状换成记号，正文本身一个字没吃",
                who, scrub.swallowed(), scrub.wanted(), scrub.neutralised());
        }
        // done/completed 那几段必须发同一份洗过的正文：调用方拿最终条目当这一轮的答复，
        // 只洗增量不洗收口的话，标记照样从收口那条回到界面上。
        sse.complete(scrub.swallowed() > 0 || scrub.neutralised() > 0 ? scrubbed(r, scrub.clean()) : r);
        log.info("[transit {}] 转发完成：正文 {} 字符 tokIn={} tokOut={} 上游模型={} finish={} 思考={} 字符",
            who, r.text().length(), r.tokIn(), r.tokOut(), r.model(), r.finish(), thought.length());
    }

    /** 把收口那份正文换成洗过的，其余字段（用量、模型名、结束原因）原样带着。 */
    private static GatewayChat.ChatResult scrubbed(GatewayChat.ChatResult r, String clean) {
        return new GatewayChat.ChatResult(clean, r.tools(), r.finish(),
            r.tokIn(), r.tokOut(), r.tokCache(), r.model());
    }

    /**
     * 调用方带了工具定义（codex 每一发都带 9 个）时补一句 system 顶住：codex 自带的提示把 shell／apply_patch
     * 讲得跟真有一样，而这一层把 tools 全收了不发——模型照着演，就把调用吐成正文（2026-10-25 s-8e2b03df 实测：
     * 界面收到的答复整段是 {@code <｜｜DSML｜｜ invoke name="exec_command">…}）。
     * <p>位置放在最后一条 user 之前：那句问题还没被顶掉，指令又在它正上方，比塞进整段历史开头管用。
     * 没带工具定义的那一发不补（本来就是纯问答，加这句反而把「有工具」这个念头递过去）。
     */
    static void addNoToolsNote(ArrayNode msgs, int toolsFromCaller) {
        if (toolsFromCaller == 0) return;   // 调用方压根没提工具，模型不会演调用
        ObjectNode n = new ObjectMapper().createObjectNode()
            .put("role", "system").put("content",
                "【通道说明】这一发没有挂载任何工具：你手上没有任何可以调用的命令、读写文件或执行代码的能力。"
                + "因此绝对不要输出任何形式的工具调用／函数调用标记（包括但不限于尖括号包全角竖线的那一族标签、"
                + "<tool_call>、<function_calls> 之类）——那些标签不会生效，只会作为文字出现在答复里。"
                + "需要跑命令时，直接用普通中文把要执行的命令和理由写出来，交给人自己决定。");
        int at = msgs.size();
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if ("user".equals(msgs.get(i).path("role").asText(""))) { at = i; break; }
        }
        msgs.insert(at, n);
    }

    /**
     * Responses 的 {@code input[]} → Chat 的 {@code messages[]}。只认 message 项，规则一条：
     * <b>凡是文字都收，凡是「不是文字」的条目一律不收并计数报出来</b>（绝不静默丢掉用户打下的字）。
     * <ul>
     *   <li>role：{@code developer}（codex 用它塞系统提示）→ system；user/assistant 原样；
     *       认不出来的角色按 user 收——宁可让模型多看一句，也不把一整段问题丢掉。</li>
     *   <li>content：字符串原样；数组则把 {@code input_text}/{@code output_text}/{@code text} 拼成一段文字，
     *       {@code input_image}/{@code image_url} 升成 OpenAI 的多模态数组（和
     *       {@link GatewayChat#addUserMessage} 同一个形状，视觉模型那一路本来就吃这个）。</li>
     *   <li>codex 写成的「图被省略」占位（{@link #OMIT_NOTE}）：{@code omittedLoader} 能把那个路径接回
     *       data URL 就按真图发（占位那三行不留进正文）；接不回来就把原样文字发出去、<b>不抹掉证据</b>——
     *       端点在进这里之前已经先拒过一次，走到这条分支说明那是份不该转的请求，宁可让模型看见那句原话。</li>
     *   <li>顶层 {@code instructions}（Responses 允许把系统提示单放这儿）非空就先占第一条 system。</li>
     * </ul>
     * 静态＋把 {@link ObjectMapper} 收进来是为了让纯函数门禁直接调得动它，不必起一个 Spring 上下文；
     * {@code omittedLoader} 同理是参数进来的，门禁给它一个假的就能验补图这条路。
     */
    static ArrayNode toChatMessages(ObjectMapper om, JsonNode body) {
        return toChatMessages(om, body, null);
    }

    /** 见 {@link #toChatMessages(ObjectMapper, JsonNode)}；{@code omittedLoader}＝把档案里的图路径换成 data URL，接不回来回 null。 */
    static ArrayNode toChatMessages(ObjectMapper om, JsonNode body,
                                    java.util.function.Function<String, String> omittedLoader) {
        ArrayNode out = om.createArrayNode();
        String instructions = body.path("instructions").asText("").trim();
        if (!instructions.isEmpty()) {
            out.addObject().put("role", "system").put("content", instructions);
        }
        for (JsonNode item : body.path("input")) {
            if (!"message".equals(item.path("type").asText(""))) continue;
            String role = item.path("role").asText("user").trim();
            List<String> omitted = omittedPathsOf(item);
            String text = textOf(item.path("content"));
            List<String> images = imagesOf(item.path("content"));
            if (!omitted.isEmpty() && omittedLoader != null) {
                List<String> recovered = new ArrayList<>();
                for (String p : omitted) {
                    String url = omittedLoader.apply(p);
                    if (url == null || url.isEmpty()) { recovered = null; break; }
                    recovered.add(url);
                }
                if (recovered != null) {                 // 一张都接得回来才改口径，半张都不许凑
                    text = textWithoutPlaceholder(item.path("content"));
                    images.addAll(recovered);
                }
            }
            // 判「有没有内容」用 isBlank 不用 isEmpty：一串空格发出去，网关照收、模型只会回一句
            // 「请问您想问什么」——白等一轮还占 token。写出去的正文保持原样，不 trim（代码块的首行缩进是内容）。
            if (images.isEmpty()) {
                if (!text.isBlank()) out.addObject().put("role", chatRole(role)).put("content", text);
                continue;
            }
            ObjectNode m = out.addObject();
            m.put("role", chatRole(role));
            ArrayNode parts = m.putArray("content");
            if (!text.isBlank()) parts.addObject().put("type", "text").put("text", text);
            for (String url : images) parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
        }
        return out;
    }

    /** developer→system，user/assistant 原样，别的按 user 收（见 {@link #toChatMessages}）。 */
    private static String chatRole(String raw) {
        String r = raw.toLowerCase(java.util.Locale.ROOT);
        if (r.equals("developer") || r.equals("system")) return "system";
        return r.equals("assistant") ? "assistant" : "user";
    }

    /** 一个 message 项里的全部文字（字符串与数组两种副形状都吃），按出现顺序拼回一段。 */
    private static String textOf(JsonNode content) {
        if (content.isTextual()) return content.asText("");
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : content) {
            String t = p.path("text").asText(p.path("content").isTextual() ? p.path("content").asText("") : "");
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
        }
        return sb.toString();
    }

    /** 图片项的 url：{@code image_url} 既可能是字符串也可能是对象，两种都认；data URL 与 http(s) 都原样带过。 */
    private static List<String> imagesOf(JsonNode content) {
        List<String> urls = new ArrayList<>();
        for (JsonNode p : content) {
            JsonNode u = p.path("image_url");
            String url = u.isObject() ? u.path("url").asText("") : u.asText("");
            if (!url.isEmpty()) urls.add(url);
        }
        return urls;
    }

    /** input 里被跳过的条目按 type 计数（日志与门禁都看这一份，判的是「没静默吞掉东西」）。 */
    static Map<String, Integer> droppedTypes(JsonNode body) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (JsonNode item : body.path("input")) {
            String type = item.path("type").asText("(无 type)");
            if (type.equals("message")) continue;
            m.merge(type, 1, Integer::sum);
        }
        return m;
    }

    /**
     * 这一个 message 项里被 codex 占位掉的照片路径（按出现顺序）。
     * <p>要<b>同一项里既有 {@code path="…"} 那行、又有 {@link #OMIT_NOTE} 那句原话</b>才算：
     * 只看第一行会把用户在正文里抄的一行 {@code <image …>} 也当成图（那是他打下的字，不是协议）。
     */
    static List<String> omittedPathsOf(JsonNode item) {
        List<String> out = new ArrayList<>();
        JsonNode content = item.path("content");
        if (!content.isArray()) return out;
        boolean note = false;
        for (JsonNode p : content) {
            if (OMIT_NOTE.equals(p.path("text").asText("").trim())) { note = true; break; }
        }
        if (!note) return out;
        for (JsonNode p : content) {
            java.util.regex.Matcher m = OMIT_OPEN.matcher(p.path("text").asText("").trim());
            if (m.matches()) out.add(m.group(1));
        }
        return out;
    }

    /** 整份请求体里被占位掉的全部路径——端点先进这里判「接不接得回来」，接不回来就别把这份发出去。 */
    static List<String> omittedImagePaths(JsonNode body) {
        List<String> all = new ArrayList<>();
        for (JsonNode item : body.path("input")) all.addAll(omittedPathsOf(item));
        return all;
    }

    /** 剥掉占位那三行之后的正文（其余各行原样、顺序不动）；真图已经补进多模态数组时才用得上。 */
    private static String textWithoutPlaceholder(JsonNode content) {
        if (content.isTextual()) return content.asText("");
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : content) {
            String t = p.path("text").asText(p.path("content").isTextual() ? p.path("content").asText("") : "");
            if (t == null || t.isEmpty()) continue;
            String trim = t.trim();
            if (OMIT_NOTE.equals(trim) || OMIT_CLOSE.equals(trim) || OMIT_OPEN.matcher(trim).matches()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        return sb.toString();
    }

    /**
     * 把占位里那个路径的原图读回来，升成 {@code data:<mime>;base64,…}；接不回来回 null。
     * <p>只认<b>平台自己发出去的那几张图</b>：归一（{@code NOFOLLOW_LINKS}，符号链接不算，与第三十四批
     * FsBrowser 围栏同一条口径）之后必须落在 {@code runtime/data/tasks/<id>/attachments/} 里，
     * 字节数还得上 {@code vision.max-image-kb} 这道表——这条规则让「读任意文件」这个口子压根不存在：
     * 转发口没有任务号、没有审批人（见类注释），能替它读的就只有它自己刚存进档案的图。
     */
    private String recoverImage(String rawPath) {
        try {
            Path p = Paths.get(rawPath).toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path fence = cfg.archiveDir.toFile().exists() ? cfg.archiveDir.toRealPath(LinkOption.NOFOLLOW_LINKS) : cfg.archiveDir;
            if (!p.startsWith(fence)) return null;
            // 形状钉死成 <档案根>/<任务 id>/attachments/<文件名>：多一层少一层都不算平台发的图
            if (fence.relativize(p).getNameCount() != 3) return null;
            Path parent = p.getParent();
            if (parent == null || !Models.ATTACH_DIR.equals(String.valueOf(parent.getFileName()))) return null;
            long bytes = Files.size(p);
            if (bytes <= 0 || bytes > cfg.visionMaxImageKb * 1024L) return null;
            int dot = p.getFileName().toString().lastIndexOf('.');
            String mime = dot < 0 ? null : MIME_BY_EXT.get(p.getFileName().toString().substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
            if (mime == null) return null;
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(p));
        } catch (Exception e) {
            return null;    // 路径读不出来＝接不回来，由调用方那句中文报错顶上去，这里不藏
        }
    }

    /** 拒绝回执走网关那个形状（{@code {"error":{...}}}），好让调用方的 CLI 把这句话原样念给用户。 */
    private void reject(HttpServletResponse res, int status, String why) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        ObjectNode n = om.createObjectNode();
        n.putObject("error").put("message", why).put("type", "invalid_request_error");
        res.getOutputStream().write(om.writeValueAsBytes(n));
        res.getOutputStream().flush();
    }

    /** 调用方自带的请求 id（codex 发 x-client-request-id），没有就现编一枚短的。 */
    private static String callerId(HttpServletRequest h) {
        String id = h.getHeader("x-client-request-id");
        if (id == null || id.isBlank()) id = h.getHeader("session-id");
        if (id == null || id.isBlank()) id = Long.toHexString(System.nanoTime());
        return id.length() > 24 ? id.substring(0, 24) : id;
    }

    private static String brief(String s) {
        if (s == null) return "(无消息)";
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    /** 剥掉一层层的包装，取最里面那句人话——与 {@link com.agenthub.orchest.TaskService} 的口径一致。 */
    private static String rootMsg(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        return (m == null || m.isBlank() ? t.getClass().getSimpleName() : brief(m));
    }

    /**
     * 工具调用标记的流式屏蔽器：模型把「调用」当正文吐出来时，那一块不吃进答复，换成一句人话。
     *
     * <p>为什么要它：这一层把 codex 带来的 tools 全收了不发（见类注释），可 codex 自带提示把 shell
     * 工具讲得跟真有一样，DeepSeek 系就按自家协议把调用演成正文——实测形状是
     * {@code <｜｜DSML｜｜ calls>} / {@code <｜｜DSML｜｜ invoke name="exec_command">} /
     * {@code <｜｜DSML｜｜ parameter name="cmd" string="true">…}，分隔符是<b>两枚全角竖线</b>（U+FF5C），
     * 按 ASCII 管道去找永远找不到（2026-10-25 s-8e2b03df：这一坨直接成了界面上的答复）。
     *
     * <p>口径三条，宁可漏也不吞正文：
     * <ol>
     *   <li><b>坐实才算块</b>：{@code <｜｜DSML｜｜} 后面紧跟 calls / invoke / parameter 之一才算工具调用；
     *       正文里提一嘴这个前缀（审查段就干过这事）原样发出去，看不够字符数就等下一段增量；</li>
     *   <li><b>按标签配对收口</b>：块里参数值带着 {@code >}（shell 重定向）不算结束，
     *       要扫到与最外层标签配对的那枚闭标签才算，配上了整块摘掉换成一句说明；</li>
     *   <li><b>配不上对的不吃正文</b>：到流尾都没配对的（正文里抄了一段完整标签就是这种），
     *       整段当正文发回去，只把协议形状那几枚标记换成 {@code 〔DSML〕} 记号——
     *       摘掉整段等于把用户的答复截掉大半，比留个记号严重得多（见 {@link #release}）。</li>
     * </ol>
     * 吃掉的字符数、换成记号的标记枚数与它想调的工具名都报给调用方（日志一行 WARN），绝不静默消失。
     */
    static final class MarkupScrub {
        /** DSML 的分隔符：两枚全角竖线 U+FF5C。 */
        private static final String BAR = "\uFF5C\uFF5C";
        private static final String OPEN = "<" + BAR + "DSML" + BAR;
        private static final String CLOSER = "</" + BAR + "DSML" + BAR;
        private static final String[] CALL_TAGS = {"calls", "invoke", "parameter"};
        /** 前缀之后还要看清这么多字符才敢定性（够拼出最长的参数标签名＋引号）。 */
        private static final int LOOKAHEAD = 16;
        private static final java.util.regex.Pattern INVOKE_NAME =
            java.util.regex.Pattern.compile("invoke\\s+name=\"([^\"]{1,60})\"");

        private final StringBuilder buf = new StringBuilder();
        private final StringBuilder clean = new StringBuilder();
        private final List<String> wanted = new ArrayList<>();
        /** buf 的开头正是一块扣着没扫完的工具调用标记。 */
        private boolean inBlock;
        private int swallowCount;
        private int neutralCount;

        /** 收到一段增量：返回现在可以安全发给调用方的那段（可能为空串）。 */
        String feed(String chunk) {
            if (chunk == null || chunk.isEmpty()) return "";
            buf.append(chunk);
            StringBuilder emit = new StringBuilder();
            if (inBlock) {
                int end = blockEnd(0);
                if (end < 0) return "";            // 还没配对：整块继续扣着，一个字都不发
                emit.append(swallow(end));
                inBlock = false;
            }
            while (buf.length() > 0) {
                int at = buf.indexOf(OPEN);
                if (at < 0) {
                    // 增量正好切在标记中间时（buf 尾巴是 <｜｜DSM），这半截既不是 OPEN 也还不是正文：
                    // 发出去就漏竖线。扣住能拼成前缀的那几枚，等下一段增量再定。
                    int keep = partialOpenTail();
                    int safe = buf.length() - keep;
                    if (safe > 0) {
                        emit.append(buf, 0, safe);
                        buf.delete(0, safe);
                    }
                    break;
                }
                emit.append(buf, 0, at);
                buf.delete(0, at);                  // buf 现在从这枚前缀的 < 开始
                if (buf.length() < OPEN.length() + LOOKAHEAD) break;   // 看不够，等下一段增量
                if (!isCallTag()) {                 // 只是正文里写到这个前缀：原样发过去
                    emit.append(buf, 0, OPEN.length());
                    buf.delete(0, OPEN.length());
                    continue;
                }
                int end = blockEnd(0);
                if (end < 0) { inBlock = true; break; }
                emit.append(swallow(end));
            }
            String s = emit.toString();
            clean.append(s);
            return s;
        }

        /** 收流：扣着的块到流尾还没配对，也要给个结局——但结局不是把正文吃掉。 */
        String finish() {
            String s = release();
            clean.append(s);
            return s;
        }

        /** 这一路真正发出去过的正文（done/completed 那几段要用它，不能带出原始标记）。 */
        String clean() { return clean.toString(); }
        /** 吃掉的标记字符数；0＝这条答复没有被摘掉整块。 */
        int swallowed() { return swallowCount; }
        /** 换成记号却没被吃掉的标记枚数（正文照旧发，只把协议形状盖掉）；0＝一个字没改。 */
        int neutralised() { return neutralCount; }
        /** 它想调的工具名（去重后最多 3 个），给日志那一行用。 */
        String wanted() { return wanted.isEmpty() ? "(没报出工具名)" : String.join("、", wanted); }

        /**
         * 流到尾仍没配对的整段发回正文：一个字都不吃，只把「协议形状」（前缀后紧跟标签名）换成记号。
         *
         * <p>为什么不能像 {@link #swallow} 那样整段吃掉：真调用块一定有闭标签，配不上对的大多是正文里
         * 引用了一段完整标记（库里那条审查答复 id=617 就这么干过——它在代码块里抄了一遍
         * {@code <｜｜DSML｜｜ calls>} 给自己当证据）。按老口径一路吃到流尾，等于把这条答复 88% 的正文
         * 弄没（2026-10-25 门禁实测：5890 字符只剩 794）。「宁可漏也不吞正文」在这里落地成：
         * 正文留着，标记换成 {@code 〔DSML〕} 这种看得懂的记号，界面上照旧不会出现协议形状。
         */
        private String release() {
            inBlock = false;
            String held = buf.toString();
            buf.setLength(0);
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < held.length()) {
                int at = nextMarker(held, i);
                if (at < 0) { sb.append(held, i, held.length()); break; }
                boolean closing = held.startsWith(CLOSER, at);
                int len = closing ? CLOSER.length() : OPEN.length();
                sb.append(held, i, at);
                if (tagShapeAt(held, at + len)) {      // 完整标签形状：换成记号，别原样发给用户
                    sb.append("〔").append(closing ? "/DSML" : "DSML").append("〕");
                    neutralCount++;
                } else sb.append(held, at, at + len);  // 只是正文里引了一枚裸前缀：原样
                i = at + len;
            }
            return sb.toString();
        }

        /** 从 from 起的下一枚标记（开或闭）下标，没有回 -1。 */
        private static int nextMarker(String s, int from) {
            int a = s.indexOf(OPEN, from);
            int b = s.indexOf(CLOSER, from);
            if (a < 0) return b;
            if (b < 0) return a;
            return Math.min(a, b);
        }

        private String swallow(int end) {
            String block = buf.substring(0, end);
            buf.delete(0, end);                     // 只摘这一块，块后面的正文要留着继续扫
            swallowCount += block.length();
            List<String> names = new ArrayList<>();
            java.util.regex.Matcher m = INVOKE_NAME.matcher(block);
            while (m.find() && names.size() < 3) {
                String n = m.group(1);
                if (!names.contains(n) && !wanted.contains(n) && wanted.size() < 3) wanted.add(n);
                if (!names.contains(n)) names.add(n);
            }
            StringBuilder sb = new StringBuilder("〔转发口吃掉了一块工具调用标记");
            if (!names.isEmpty()) sb.append("，它想调 ").append(String.join("、", names));
            sb.append("；这一条通道没有挂载任何工具，调用不会生效，也不会有回执回来〕");
            return sb.toString();
        }

        /** buf 尾巴上「还可能是半枚前缀」的那几枚字符数（0 表示尾巴肯定是正文，可以放心发）。 */
        private int partialOpenTail() {
            int max = Math.min(OPEN.length() - 1, buf.length());
            for (int l = max; l > 0; l--) {
                if (regionMatchesOpen(buf.length() - l, l)) return l;
            }
            return 0;
        }

        /** buf 从 off 起的 len 个字符是否等于 OPEN 的头 len 枚（{@link #partialOpenTail} 的下标换算）。 */
        private boolean regionMatchesOpen(int off, int len) {
            for (int i = 0; i < len; i++) if (buf.charAt(off + i) != OPEN.charAt(i)) return false;
            return true;
        }

        /** 前缀后面紧跟 calls／invoke／parameter 才算真在演调用。 */
        private boolean isCallTag() {
            return tagShapeAt(buf, OPEN.length());
        }

        /** s 里 under 这个位置（标记本体之后）是否紧跟标签名——即「协议形状」；{@link #isCallTag} 与 {@link #release} 共用。 */
        private static boolean tagShapeAt(CharSequence s, int under) {
            int i = under;
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            String rest = s.subSequence(i, Math.min(s.length(), i + LOOKAHEAD)).toString();
            for (String t : CALL_TAGS) if (rest.startsWith(t)) return true;
            return false;
        }

        /** 从 buf 的 from 那枚标签起按配对扫到整块结束之后的下标；还没扫完回 -1。 */
        private int blockEnd(int from) {
            int depth = 0, i = from;
            while (i >= 0) {
                int gt = buf.indexOf(">", i);
                if (gt < 0 || i + 1 >= buf.length()) return -1;
                depth += buf.charAt(i + 1) == '/' ? -1 : 1;
                i = gt + 1;
                if (depth <= 0) return i;
                i = nextTag(i);
            }
            return -1;
        }

        private int nextTag(int from) {
            int a = buf.indexOf(OPEN, from);
            int b = buf.indexOf(CLOSER, from);
            if (a < 0) return b;
            if (b < 0) return a;
            return Math.min(a, b);
        }
    }

    /**
     * 一路 Responses SSE。事件顺序照 OpenAI 的文档走
     * （created → in_progress → output_item.added → content_part.added → output_text.delta* →
     * output_text.done → content_part.done → output_item.done → completed）。
     * <p><b>开流是懒的</b>：第一枚增量到来之前一个字节都不发。这样网关那边 401/404/连不上时，
     * 外面看到的还是一个干净的 502＋一句中文，而不是「200 之后流到一半断了」——后者调用方只能判协议错，
     * 用户什么也读不到。
     * <p><b>写不动就收手</b>：调用方把 CLI 进程杀了（用户点停止），这里连着写失败就置 broken；
     * {@link AgentAdapter.EventSink#cancelled()} 随即回 true，网关那条流被读循环自己掐掉——
     * 不替一个已经不存在的读者攒正文。
     */
    static final class Sse {
        private final OutputStream out;
        private final ObjectMapper om;
        private final String id;
        private final String model;
        private boolean opened;
        private boolean broken;
        private int seq;

        Sse(HttpServletResponse res, ObjectMapper om, String id, String model) throws IOException {
            this.om = om;
            this.id = id;
            this.model = model;
            res.setStatus(HttpServletResponse.SC_OK);
            res.setContentType("text/event-stream;charset=UTF-8");
            res.setHeader("Cache-Control", "no-cache");
            this.out = res.getOutputStream();
        }

        /** 有没有真发出去过一个字节（决定失败回执走干净 502，还是走「把这条流判失败」）。 */
        boolean started() { return opened; }
        boolean broken() { return broken; }

        void delta(String d) {
            ensureOpen();
            ev("response.output_text.delta", base("response.output_text.delta")
                .put("item_id", "msg_1").put("output_index", 0).put("content_index", 0).put("delta", d));
        }

        void flush() {
            try { out.flush(); } catch (IOException e) { broken = true; }
        }

        /** 收口：正文攒全后按 done → part.done → item.done → completed 四段发完。 */
        void complete(GatewayChat.ChatResult r) {
            ensureOpen();
            String full = r.text() == null ? "" : r.text();
            ev("response.output_text.done", base("response.output_text.done")
                .put("item_id", "msg_1").put("output_index", 0).put("content_index", 0).put("text", full));
            ev("response.content_part.done", base("response.content_part.done")
                .put("item_id", "msg_1").put("output_index", 0).put("content_index", 0)
                .set("part", textPart(full)));
            ev("response.output_item.done", base("response.output_item.done")
                .put("output_index", 0).set("item", messageItem(full)));
            ObjectNode n = base("response.completed");
            ObjectNode resp = n.putObject("response");
            resp.put("id", id).put("object", "response").put("status", "completed")
                .put("model", r.model().isBlank() ? model : r.model())
                .set("output", om.createArrayNode().add(messageItem(full)));
            ObjectNode usage = resp.putObject("usage");
            usage.put("input_tokens", r.tokIn()).put("output_tokens", r.tokOut())
                .put("total_tokens", r.tokIn() + r.tokOut());
            usage.putObject("input_tokens_details").put("cached_tokens", r.tokCache());
            ev("response.completed", n);
        }

        /** 头已发出后才发现上游炸了：把这条流判失败，别让调用方等一个不来的收口。 */
        void fail(String why) {
            ensureOpen();
            ev("error", base("error").put("message", why).put("type", "server_error"));
            ObjectNode n = base("response.failed");
            n.putObject("response").put("id", id).put("object", "response").put("status", "failed")
                .put("model", model).putObject("error").put("message", why).put("type", "server_error");
            ev("response.failed", n);
        }

        private ObjectNode base(String type) {
            return om.createObjectNode().put("type", type).put("sequence_number", seq++);
        }

        private void ensureOpen() {
            if (opened) return;
            opened = true;
            ev("response.created", base("response.created").set("response", envelope("in_progress")));
            ev("response.in_progress", base("response.in_progress").set("response", envelope("in_progress")));
            ev("response.output_item.added", base("response.output_item.added")
                .put("output_index", 0).set("item", messageItem(null)));
            ev("response.content_part.added", base("response.content_part.added")
                .put("item_id", "msg_1").put("output_index", 0).put("content_index", 0)
                .set("part", textPart("")));
        }

        private ObjectNode envelope(String status) {
            return om.createObjectNode().put("id", id).put("object", "response")
                .put("status", status).put("model", model).set("output", om.createArrayNode());
        }

        private ObjectNode textPart(String text) {
            return om.createObjectNode().put("type", "output_text").put("text", text)
                .set("annotations", om.createArrayNode());
        }

        /** item 的 in_progress 档不带 content（{@code full==null}），收口那一发才把正文挂上。 */
        private ObjectNode messageItem(String full) {
            ObjectNode item = om.createObjectNode().put("id", "msg_1").put("type", "message")
                .put("role", "assistant").put("status", full == null ? "in_progress" : "completed");
            ArrayNode content = item.putArray("content");
            if (full != null) content.add(textPart(full));
            return item;
        }

        private void ev(String name, JsonNode data) {
            if (broken) return;
            try {
                out.write(("event: " + name + "\ndata: " + om.writeValueAsString(data) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                broken = true;   // 读者走了就收手，剩下的正文没人要
            }
        }
    }
}
