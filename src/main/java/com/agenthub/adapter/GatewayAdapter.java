package com.agenthub.adapter;

import com.agenthub.authz.Secrets;
import com.agenthub.cfg.Config;
import com.agenthub.observe.TaskArchive;
import com.agenthub.workspace.WorkspaceBrief;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * OpenAI 兼容通道：唯一实现指向自研 llmGateway:8317（D7，模型层路由不重造）。
 * 只读——碰不到磁盘上的写，但**会看目录**：问了项目就得先给它目录树和相关文件，
 * 不然模型只能凭工作区名字瞎编（这就是「介绍一下 X 项目」回一句分类标签之外的另一半病根）。
 */
public final class GatewayAdapter implements AgentAdapter {

    private final GatewayChat chat;
    private final Config cfg;
    private final ObjectMapper om = new ObjectMapper();

    public GatewayAdapter(Config cfg, Secrets secrets) {
        this.cfg = cfg;
        this.chat = new GatewayChat(cfg, secrets);
    }

    /**
     * 纯对话通道的一轮：一次问一次答，没有工具循环，也碰不到磁盘——run_started 里 fileAccess 恒写 false
     * 就是这个意思（readAccess 说的是另一件事：这次到底有没有真带上目录，别混读）。
     * 上下文在发问前一次组好，且与 workspace_context 事件同源（都取自 {@link #buildContext} 的返回值），
     * 界面显示的与实际发给模型的是同一份；分两次组就无从核对。
     * run_started / workspace_context / usage / result 四帧由本方法发，GatewayChat 只推正文增量——
     * usage 必须由通道发：TaskService.Sink 靠「有没有收到过 usage 帧」区分「没采到」与「报了 0」，
     * 让传输层代发就丢掉这层区分。
     * cost_usd 写死 0 是免费网关的真值而非缺测，而 usage 帧照发，所以这一轮会被记成「报了 0」——
     * 别把它当成缺数据去补默认值，也别干脆不发。
     * ask 的 model 传 ctx.model() 原值（null 才由 GatewayChat 退到 gateway.model）、system 传 null＝只发 user 一条；
     * images 传 ctx.images()：没贴图就是空表，GatewayChat 仍走那条字符串 content，与改造前逐字节一样；
     * 贴了图才把这条 user 换成多模态数组（通道与模型的闸门在 TaskService，能走到这儿说明已经放行了）。
     * run_started 里的 model 只是发问前的配置值预判，网关回包自报模型名时以 usage 帧里的为准。
     * 这条通道还被 TaskService.askFree（赛马汇总、会话摘要）复用，那里的 sink 只吃 delta、emit 一律回 0，
     * 所以任何结论都不许写在 emit 的返回值上。
     */
    @Override
    public void execute(RunContext ctx) throws Exception {
        TaskArchive ar = ctx.archive();
        // 第七十一批：模型可带 @平台后缀跨平台点名（@default=本机网关，@<id>=登记平台）；
        // 没后缀就按通道绑定解析（没绑＝默认 llmGateway）。sel.model() 是剥好后缀的裸模型名。
        GatewayChat.Selection sel = chat.select(ctx.profile().id(), ctx.model());
        GatewayChat.Target tg = sel.target();
        String model = ctx.modelOr(sel.model());

        Context c = buildContext(ctx);
        ctx.sink().emit("run_started", null, om.createObjectNode()
            .put("model", model).put("via", tg.label()).put("baseUrl", tg.baseUrl())
            .put("fileAccess", false).put("readAccess", c.base() != null)
            .put("workdir", c.base() == null ? "" : c.base().toString())
            .toString());
        ctx.sink().emit("workspace_context", c.summary(), om.createObjectNode()
            .put("workdir", c.base() == null ? "" : c.base().toString())
            .put("treeEntries", c.treeEntries())
            .put("files", c.fileCount())
            .put("chars", c.contextChars())
            .put("state", c.state())
            .toString());

        GatewayChat.Reply r = chat.ask(ctx.taskId(), sel.model(), null, c.prompt(),
            ctx.images(), ctx.sink(), ar, "", tg);

        ObjectNode data = om.createObjectNode();
        data.put("input_tokens", r.tokIn()).put("output_tokens", r.tokOut())
            .put("cache_read_tokens", r.tokCache()).put("cost_usd", 0);
        data.put("model", r.model().isEmpty() ? model : r.model());
        data.put("result", r.text());
        ctx.sink().emit("usage", null, data.toString());
        ar.result(r.text());
        ctx.sink().emit("result", r.text(), null);
    }

    /** 实发上下文（目录上下文 + 用户指令）与一份给界面看的说明——两者必须同源，别各说各话。 */
    record Context(String prompt, Path base, String summary, int treeEntries, int fileCount,
                   int contextChars, String state) {}

    /**
     * 工作目录没选 / 关掉开关 / 目录不存在时，退回"裸提问"，并把原因写在 summary 里恒显出来，
     * 让用户一眼看出这次到底带没带目录（不带的答复自然就"没根据"）。
     */
    private Context buildContext(RunContext ctx) {
        String ask = ctx.prompt();
        String workdir = ctx.workdir();
        if (!cfg.chatContextEnabled) {
            return new Context(ask, null, "本次未带目录上下文（chat-context.enabled=false）",
                0, 0, 0, "off");
        }
        if (workdir == null || workdir.isBlank()) {
            return new Context(ask, null, "本次未带目录上下文：任务没关联工作区（先在「工作区」里选一个目录）",
                0, 0, 0, "no_workdir");
        }
        Path base = Path.of(workdir).toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            return new Context(ask, base, "本次未带目录上下文：工作目录不存在 " + base,
                0, 0, 0, "missing");
        }
        List<String> tree = WorkspaceBrief.tree(base, cfg.chatContextEntries, cfg.chatContextDepth);
        // 点名的子目录深挖一份包地图：全量树只有 3 层，Java 源码在 5~7 层深，不带就等于没看见
        List<String> deep = WorkspaceBrief.focus(base, ask, cfg.chatContextEntries, cfg.chatContextBudget);
        List<String> cand = new ArrayList<>(new LinkedHashSet<>(tree));
        for (String d : deep) if (!cand.contains(d)) cand.add(d);

        StringBuilder up = new StringBuilder();
        up.append("【工作目录】").append(base).append('\n');
        up.append("\n【目录树】\n");
        for (String t : tree) up.append(t).append('\n');
        if (!deep.isEmpty()) {
            up.append("\n【指令点名目录内的结构（目录/文件，可能已截断）】\n");
            for (String d : deep) up.append(d).append('\n');
        }
        int tc = tree.size() + deep.size();
        up.append("\n【相关文件当前内容】\n");
        List<String> names = new ArrayList<>();
        List<WorkspaceBrief.Slice> slices =
            WorkspaceBrief.files(base, cand, ask, cfg.chatContextPerFile, cfg.chatContextBudget);
        for (WorkspaceBrief.Slice s : slices) {
            up.append("=== ").append(s.rel()).append(" (").append(s.size()).append(" 字节")
                .append(s.truncated() ? "，已截断" : "").append(") ===\n")
                .append(s.content()).append("\n\n");
            names.add(s.rel());
        }
        String body = up + "\n【用户问题】\n" + ask + '\n';
        int chars = up.length();
        String summary = "目录上下文：" + tree.size() + " 条树目 + " + deep.size() + " 条点名目录文件，"
            + "带出 " + names.size() + " 个文件正文（" + chars + " 字符）"
            + (names.isEmpty() ? "" : "：" + String.join("、", names));
        return new Context(body, base, summary, tc, names.size(), chars, "on");
    }
}
