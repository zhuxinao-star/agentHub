package com.agenthub.adapter;

import com.agenthub.authz.Secrets;
import com.agenthub.artifact.LocalSnap;
import com.agenthub.cfg.Config;
import com.agenthub.core.PathKey;
import com.agenthub.observe.TaskArchive;
import com.agenthub.workspace.WorkspaceBrief;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 「平台执行器」通道：模型只会说话，落盘由 AgentHub 做。
 *
 * 为什么需要它：llmGateway 是纯对话路由，free 通道一个文件都碰不到；而用户要的是"能改文件、能写代码"。
 * 出路不必依赖任何外部 CLI 的登录态——按 Aider 的思路让模型输出**编辑块**，
 * 平台侧做三件事：路径围栏、SEARCH 逐字唯一性校验、失败回灌自修（最多 {@link #MAX_ROUNDS} 轮）。
 *
 * 安全边界（不可让）：
 * 1. 只允许写任务工作目录内、且不在 .git 里的路径（{@link PathKey#inside}）；
 * 2. 未勾选「允许改文件」时只出方案不落盘，逐个发 fs_write_denied；
 * 3. 校验不过的编辑块一律不写——宁可少改，不可瞎改（改坏了界面看不见）。
 * 4. 行尾风格保持原文件（CRLF 的文件不会被整篇换成 LF，否则 git diff 会显示全文件改动）。
 */
public final class GatewayWriterAdapter implements AgentAdapter {
    static final Logger log = LoggerFactory.getLogger(GatewayWriterAdapter.class);

    static final int MAX_ROUNDS = 2;
    static final int MAX_EDITS = 20;
    static final int MAX_CONTENT_CHARS = 200_000;
    static final int MAX_TARGET_BYTES = 512_000;
    static final int TREE_ENTRIES = 400, TREE_DEPTH = 6;
    static final int PER_FILE_CHARS = 6_000, CONTEXT_BUDGET = 42_000;

    private final GatewayChat chat;
    private final ObjectMapper om = new ObjectMapper();

    public GatewayWriterAdapter(Config cfg, Secrets secrets) {
        this.chat = new GatewayChat(cfg, secrets);
    }

    /** 一条编辑块（模型侧语法的解析结果）。 */
    static final class Edit {
        String rel;
        String mode = "patch";          // patch | create | whole | delete
        String search = "";
        String replace = "";
        String body = "";               // whole/create 模式的全文
        int line;                       // 在模型回复里的行号，报错时指得准
    }

    /** 校验后的落盘动作；ok=false 时 reason 会回灌给模型自修。newContent 已是最终要写的文本（行尾已还原）。 */
    record Plan(Edit edit, Path target, String newContent, boolean ok, String reason) {}

    /**
     * 两轮定死的改写循环：第 1 轮出方案，第 2 轮只重出校验没过的那些块（NEEDFILE 索取到的正文一并贴回）。
     * 与 CLI/ACP 那两家的根本区别是驱动者——模型不碰磁盘，落盘由本平台做，所以路径围栏、SEARCH 逐字唯一、
     * 行尾还原都发生在这里，而不是某个 CLI 的进程内。
     * 通过的块**当场落盘**：下一轮只重出失败项，攒到循环后再写就会把已经改好的文件再改一遍。
     * 工作目录是硬要求（缺了直接抛，不像 CLI 通道那样退回 user.dir）——模型只出编辑块，落盘总得有个地方。
     * 未勾选「允许改文件」时走 denyAll：校验照做、一个字节不写，通过的方案以 fs_write_denied 留痕。
     * 各上限（MAX_ROUNDS / MAX_EDITS / MAX_CONTENT_CHARS / MAX_TARGET_BYTES）是给免费通道兜底的，
     * 撞上它们说明方案本身太大，该缩小指令，不是把上限调高。
     * 这条通道没有外部 CLI 的工具帧，工具流水由本方法自己造：每轮一条 tool_call（解析出几个块）＋
     * 一次「编辑块校验」的 result；token 是各轮累加的，usage 帧统一交给 finish 发。
     */
    @Override
    public void execute(RunContext ctx) throws Exception {
        TaskArchive ar = ctx.archive();
        String workdir = ctx.workdir();
        if (workdir == null || workdir.isBlank()) {
            throw new IllegalStateException("平台执行器必须选工作区目录：模型只出编辑块，落盘要有地方落（先在「工作区」里选一个目录）");
        }
        Path base = Path.of(workdir).toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) throw new IllegalStateException("工作目录不存在: " + base);

        // 第七十一批：模型可带 @平台后缀跨平台点名；没后缀按通道绑定解析（没绑＝默认 llmGateway）。
        GatewayChat.Selection sel = chat.select(ctx.profile().id(), ctx.model());
        GatewayChat.Target tg = sel.target();

        ctx.sink().emit("run_started", null, om.createObjectNode()
            .put("model", ctx.modelOr(sel.model())).put("via", tg.label() + "+平台执行器")
            .put("baseUrl", tg.baseUrl()).put("workdir", base.toString())
            .put("fileAccess", true).put("allowWrite", ctx.allowWrite()).toString());

        List<String> tree = WorkspaceBrief.tree(base, TREE_ENTRIES, TREE_DEPTH);
        // 指令点名的子目录单独深挖一份包地图并进 candidates——大工作区里"要改的那个模块"的源码
        // 在全量 6 层树里常被别的目录挤掉名额，不带上就只能凭文件名猜路径（编辑块因此老写错目标文件）
        List<String> deep = WorkspaceBrief.focus(base, ctx.prompt(), TREE_ENTRIES, CONTEXT_BUDGET / 2);
        List<String> cand = new ArrayList<>(new java.util.LinkedHashSet<>(tree));
        for (String d : deep) if (!cand.contains(d)) cand.add(d);
        StringBuilder up = new StringBuilder();
        up.append("【工作目录】").append(base).append("\n\n【目录树】\n");
        for (String t : tree) up.append(t).append('\n');
        if (!deep.isEmpty()) {
            up.append("\n【指令点名目录内的结构（目录/文件，可能已截断）】\n");
            for (String d : deep) up.append(d).append('\n');
        }
        up.append("\n【相关文件当前内容】\n");
        for (WorkspaceBrief.Slice s : WorkspaceBrief.files(base, cand, ctx.prompt(), PER_FILE_CHARS, CONTEXT_BUDGET)) {
            up.append("=== ").append(s.rel()).append(" (").append(s.size()).append(" 字节")
                .append(s.truncated() ? "，已截断" : "").append(") ===\n").append(lf(s.content())).append("\n\n");
        }
        up.append("【用户指令】\n").append(ctx.prompt()).append('\n');

        long tokIn = 0, tokOut = 0, tokCache = 0;
        String model = "";
        List<Plan> applied = new ArrayList<>();      // 已落盘的
        List<Plan> denied = new ArrayList<>();       // 未勾选「允许改文件」时通过的方案
        List<String> failures = List.of();
        List<String> needs = List.of();
        String lastRaw = "";

        for (int round = 1; round <= MAX_ROUNDS; round++) {
            String tag = "第" + round + "轮·" + (round == 1 ? "出方案" : "自修");
            String ask = round == 1 ? up.toString()
                : up + repairNote(failures) + extraFiles(base, needs);
            // 每一轮都带 ctx.images()：这个循环的每一发都是重新组装的完整请求（messages 不跨轮累积），
            // 而【用户指令】在每一轮里都原样带着——第二轮只带文字等于让模型对着"你没看到的图"改它上一版的错。
            // 与网关问答那条「图只随这一条指令发一次、不进历史」不冲突：那里历史是攒出来的，这里是重发的。
            GatewayChat.Reply r = chat.ask(ctx.taskId(), sel.model(), SYSTEM_PROMPT, ask,
                ctx.images(), ctx.sink(), ar, tag, tg);
            tokIn += r.tokIn();
            tokOut += r.tokOut();
            tokCache += r.tokCache();
            if (model.isEmpty()) model = r.model();
            lastRaw = r.text();

            List<String> want = new ArrayList<>();
            List<Edit> edits = parse(r.text(), want);
            needs = want;
            ctx.sink().addMetric("writer_rounds", 1);
            ctx.sink().emit("tool_call", "解析编辑块 " + edits.size() + " 个（" + tag + "）",
                "{\"round\":" + round + ",\"edits\":" + edits.size() + ",\"needFiles\":" + want.size() + "}");

            if (edits.isEmpty()) {
                // 只要了文件没给块：还有轮次就补内容再问一次
                if (want.isEmpty() || round == MAX_ROUNDS) { failures = List.of(); break; }
                failures = List.of();
                continue;
            }
            List<Plan> plans = validate(base, edits);
            List<Plan> ok = plans.stream().filter(Plan::ok).toList();
            failures = plans.stream().filter(p -> !p.ok()).map(Plan::reason).toList();
            // 平台执行器没有外部 CLI 的工具帧，工具流水就记在「校验＋落盘」这一步上：
            // 一次校验算一次调用，通过的算成功、没过 SEARCH 逐字校验的算失败，指标面板才不至于把这条通道显示成零工具调用。
            ctx.sink().tool("result", "编辑块校验", failures.isEmpty() ? "completed" : "failed");
            // 通过的块当场执行：下一轮只重出失败项，绝不能把已改好的文件再改一遍
            if (ctx.allowWrite()) applied.addAll(apply(ctx, base, ok));
            else denied.addAll(denyAll(ctx, base, ok));
            if (failures.isEmpty()) break;
        }

        finish(ctx, ar, tg, model, tokIn, tokOut, tokCache, applied, denied, failures, lastRaw);
    }

    /**
     * 校验：路径围栏 + SEARCH 逐字唯一 + 各类上限。全部通过才允许落盘。
     * 同一文件在一轮里被多个块改动时必须"接力"（后一个块基于前一个块的结果），
     * 否则两次改动各算各的原文，后写的会把先写的覆盖掉——界面还显示成两个都成功。
     */
    static List<Plan> validate(Path base, List<Edit> edits) {
        List<Plan> out = new ArrayList<>();
        if (edits.size() > MAX_EDITS) {
            out.add(new Plan(edits.get(0), null, null, false,
                "编辑块超过 " + MAX_EDITS + " 个（本次 " + edits.size() + " 个），请一次只改必要的文件"));
            return out;
        }
        Map<String, String> staged = new LinkedHashMap<>();
        java.util.Set<String> deleted = new java.util.HashSet<>();
        for (Edit e : edits) {
            Path target;
            try {
                target = PathKey.inside(base.toString(), e.rel);
            } catch (IOException ex) {
                out.add(new Plan(e, null, null, false, "第 " + e.line + " 行的 FILE 路径不合法：" + ex.getMessage()));
                continue;
            }
            String rel = base.relativize(target).toString().replace('\\', '/');
            String key = target.toString();
            boolean onDisk = !deleted.contains(key) && Files.isRegularFile(target);
            boolean already = staged.containsKey(key);
            boolean exists = already || onDisk;
            String raw = "";
            if (exists) {
                if (already) raw = staged.get(key);
                else {
                    try {
                        if (Files.size(target) > MAX_TARGET_BYTES) {
                            out.add(new Plan(e, target, null, false, rel + " 超过 " + (MAX_TARGET_BYTES / 1024)
                                + "KB，执行器不做整读整写（请改小文件，或换用能自己读文件的 Agent）"));
                            continue;
                        }
                        raw = Files.readString(target, StandardCharsets.UTF_8);
                    } catch (IOException ex) {
                        out.add(new Plan(e, target, null, false, rel + " 读取失败：" + ex.getMessage()));
                        continue;
                    }
                }
            }
            switch (e.mode) {
                case "delete" -> {
                    if (!exists) out.add(new Plan(e, target, null, false, rel + " 不存在，无需删除"));
                    else {
                        deleted.add(key);
                        staged.remove(key);
                        out.add(new Plan(e, target, null, true, null));
                    }
                }
                case "create", "whole" -> {
                    String body = e.body.isBlank() ? e.replace : e.body;
                    if (body.isBlank()) out.add(new Plan(e, target, null, false, rel + " 的 " + e.mode + " 正文为空"));
                    else if (body.length() > MAX_CONTENT_CHARS) {
                        out.add(new Plan(e, target, null, false, rel + " 新内容 " + body.length() + " 字符，超过上限 " + MAX_CONTENT_CHARS));
                    } else if (already) {
                        out.add(new Plan(e, target, null, false, rel + " 本轮已被另一个 " + e.mode + " 块整写过，请把两次改动合成一块"));
                    } else if ("create".equals(e.mode) && !raw.isBlank()) {
                        out.add(new Plan(e, target, null, false, rel + " 已存在且有内容，新建请换路径，覆盖请用 @@@ MODE: whole"));
                    } else {
                        staged.put(key, keepEol(raw, lf(body)));
                        out.add(new Plan(e, target, staged.get(key), true, null));
                    }
                }
                default -> {
                    if (!exists) {
                        out.add(new Plan(e, target, null, false, rel + " 不存在，patch 无法定位 SEARCH（新建文件请用 @@@ MODE: create）"));
                        continue;
                    }
                    String cur = lf(raw);
                    String s = lf(e.search);
                    if (s.isBlank()) {
                        out.add(new Plan(e, target, null, false, rel + " 的 SEARCH 段为空（patch 必须给出被替换的原文）"));
                    } else {
                        Hit hit = locate(cur, s);
                        if (hit.idx() < 0) {
                            out.add(new Plan(e, target, null, false, rel + " 的 SEARCH 段没找到逐字一致的原文——请从上面贴出的当前文件内容里原样复制，包含缩进"));
                        } else if (hit.multi()) {
                            out.add(new Plan(e, target, null, false, rel + " 的 SEARCH 段命中多次，无法唯一定位——请多带几行上下文"));
                        } else {
                            String next = cur.substring(0, hit.idx()) + lf(e.replace)
                                + cur.substring(hit.idx() + hit.len());
                            staged.put(key, keepEol(raw, next));
                            out.add(new Plan(e, target, staged.get(key), true, null));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 同一文件可能有多个块接力，只有最后一次结果需要真正写盘（内容已含前面所有改动）。 */
    private static List<Plan> lastPerTarget(List<Plan> plans) {
        Map<Path, Plan> last = new LinkedHashMap<>();
        for (Plan p : plans) last.put(p.target(), p);
        return new ArrayList<>(last.values());
    }

    /** 只读档：一个字节都不写，把通过的方案作为 fs_write_denied 留痕。 */
    private List<Plan> denyAll(RunContext ctx, Path base, List<Plan> ok) {
        List<Plan> finals = lastPerTarget(ok);
        for (Plan p : finals) {
            String rel = base.relativize(p.target()).toString().replace('\\', '/');
            ctx.sink().emit("fs_write_denied", rel, "{\"reason\":\"allowWrite=false\"}");
        }
        return finals;
    }

    /** 落盘。返回真正执行过的计划，用于生成结果说明。 */
    private List<Plan> apply(RunContext ctx, Path base, List<Plan> ok) {
        List<Plan> done = new ArrayList<>();
        for (Plan p : lastPerTarget(ok)) {
            String rel = base.relativize(p.target()).toString().replace('\\', '/');
            try {
                LocalSnap.beforeWrite(ctx.archiveDir(), base.toString(), p.target());
                boolean listing = "delete".equals(p.edit().mode) || !Files.isRegularFile(p.target());
                if ("delete".equals(p.edit().mode)) {
                    Files.delete(p.target());
                    ctx.sink().emit("fs_write", "删除 " + rel, "{\"bytes\":0,\"mode\":\"delete\"}");
                } else {
                    if (p.target().getParent() != null) Files.createDirectories(p.target().getParent());
                    Files.writeString(p.target(), p.newContent(), StandardCharsets.UTF_8);
                    ctx.sink().emit("fs_write", rel + " ← " + p.newContent().length() + " 字符",
                        "{\"bytes\":" + p.newContent().getBytes(StandardCharsets.UTF_8).length
                            + ",\"mode\":\"" + p.edit().mode + "\"}");
                }
                // 执行器落盘也接同一个作废口（过去这一条谁都不清：任务明明写了文件，清单与树照旧是改前那份）
                com.agenthub.workspace.FsBrowser.afterDiskWrite(p.target(), listing);
                ctx.sink().addMetric("files_written", 1);
                log.info("[{}] 执行器落盘 {} mode={}", ctx.taskId(), rel, p.edit().mode);
                done.add(p);
            } catch (IOException e) {
                log.warn("[{}] 执行器写盘失败 {}: {}", ctx.taskId(), rel, e.toString());
            }
        }
        return done;
    }

    /**
     * 收口：先 flushDeltas（否则最后一段正文只活在内存里），再发 usage 帧与 result，一条任务只在这里结束一次。
     * result 文案按优先级取**第一档成立的**：已落盘 > 校验通过但没放写 > 校验没过 > 一个块都没出
     * （最后一档把模型原文附上，否则用户只看到"没给出编辑块"，无从知道它其实答成了散文）。
     * 四档互斥，别改成并列：已落盘时再列失败项，"改了 3 个文件"和"没改成"会同时出现在一句话里。
     * 三个 token 是各轮累加后的总数；cost_usd 恒 0 而 usage 帧照发＝Sink 那侧读成「报了 0」，
     * 这是免费网关的真值不是「没采到」。model 为空串时退配置 gateway.model——这一家把"网关没自报模型名"
     * 退成默认值，跟 CLI 通道"没报就留空＝未上报"是两种口径，别互相修正。
     */
    private void finish(RunContext ctx, TaskArchive ar, GatewayChat.Target tg, String model, long tokIn, long tokOut, long tokCache,
                        List<Plan> applied, List<Plan> ok, List<String> failures, String lastRaw) throws Exception {
        ctx.sink().flushDeltas();
        ObjectNode data = om.createObjectNode();
        data.put("input_tokens", tokIn).put("output_tokens", tokOut)
            .put("cache_read_tokens", tokCache).put("cost_usd", 0);
        data.put("model", model == null || model.isEmpty()
            ? String.valueOf(tg.defaultModel() == null ? "" : tg.defaultModel()) : model);
        ctx.sink().emit("usage", null, data.toString());

        StringBuilder sb = new StringBuilder();
        if (!applied.isEmpty()) {
            sb.append("已改动 ").append(applied.size()).append(" 个文件：\n");
            for (Plan p : applied) sb.append("- ").append(p.edit().mode).append("  ").append(relOf(ctx, p)).append('\n');
            sb.append("\n改动已生成在「交付物 diff」里；不满意就在该工作目录执行 git checkout -- <文件> 回退。");
        } else if (!ok.isEmpty()) {
            sb.append("未勾选「允许改文件」，下面只是校验通过的方案，一个字节都没写：\n");
            for (Plan p : ok) sb.append("- ").append(p.edit().mode).append("  ").append(relOf(ctx, p)).append('\n');
            sb.append("\n要落盘：勾选「允许改文件」后重试这条任务。");
        } else if (!failures.isEmpty()) {
            sb.append("编辑块没通过平台校验，未改动任何文件：\n");
            for (String f : failures) sb.append("- ").append(f).append('\n');
            sb.append("\n可以缩小指令范围（一次改 1~2 个文件）或换一条更明确的说法再试。");
        } else {
            sb.append(lastRaw == null || lastRaw.isBlank() ? "模型没有给出编辑块。" : "模型没有给出编辑块，它的回答如下：\n" + lastRaw);
        }
        String result = sb.toString();
        ar.result(result);
        ctx.sink().emit("result", result, null);
    }

    /**
     * 给 result 文案看的相对路径：按 ctx.workdir() 现算（execute 里的 base 是局部变量，这里拿不到），
     * 所以只能在 execute 那道"工作目录必须存在"的校验之后调用。
     * 反斜杠一律换成斜杠，跟 validate/apply 里事件文案同一写法——界面上同一个文件不该出现两个长相。
     */
    private String relOf(RunContext ctx, Plan p) {
        return Path.of(ctx.workdir()).toAbsolutePath().normalize().relativize(p.target()).toString().replace('\\', '/');
    }

    /** 自修轮的失败清单回灌：让模型重出没通过的块，而不是平台替它编一个值。 */
    private String repairNote(List<String> failures) {
        if (failures.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n【平台校验结果】\n以下编辑块被拒绝，未写入任何文件：\n");
        for (String f : failures) sb.append("- ").append(f).append('\n');
        sb.append("请只重新输出这些失败项的编辑块（格式不变），SEARCH 段必须逐字来自上面给出的当前文件内容。\n");
        return sb.toString();
    }

    /** 模型点名的文件（@@@ NEEDFILE:），把真实内容贴回下一轮；越界或超大一律不贴。 */
    private String extraFiles(Path base, List<String> needs) {
        if (needs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n【你索取的文件，当前内容】\n");
        for (String rel : needs) {
            try {
                Path p = PathKey.inside(base.toString(), rel);
                if (!Files.isRegularFile(p) || Files.size(p) > MAX_TARGET_BYTES) {
                    sb.append("=== ").append(rel).append(" === （不存在或超过大小上限，没有内容）\n");
                    continue;
                }
                String c = lf(Files.readString(p, StandardCharsets.UTF_8));
                sb.append("=== ").append(rel).append(" ===\n")
                    .append(c.length() > PER_FILE_CHARS ? c.substring(0, PER_FILE_CHARS) + "\n…[截断]" : c)
                    .append('\n');
            } catch (Exception e) {
                sb.append("=== ").append(rel).append(" === （读不到：").append(e.getMessage()).append("）\n");
            }
        }
        return sb.toString();
    }

    // ===== 文本工具 =====

    /** 统一按 LF 比较；写回前用 keepEol 还原原文件行尾。 */
    static String lf(String s) {
        return s == null ? "" : s.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 原文件是 CRLF 就把新内容换回 CRLF；原本没有结尾换行就别硬加。 */
    static String keepEol(String original, String rebuilt) {
        boolean crlf = original.contains("\r\n");
        String out = crlf ? rebuilt.replace("\n", "\r\n") : rebuilt;
        if (!original.isEmpty() && !original.endsWith("\n") && !original.endsWith("\r\n") && out.endsWith("\n")) {
            out = out.substring(0, out.length() - 1);
            if (crlf && out.endsWith("\r")) out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    /**
     * 一次定位的结果。{@code idx} 是命中下标（没找到 -1，命中多次 {@link Hit#MULTI} 哨兵，两种失败分开报）；
     * {@code len} 是**真正匹配上的那段有多长**——调用方切串必须用它，不能用 search 自己的长度：
     * 走到「剥掉末尾一个换行再找」那条退路时，两个数差 1，按 search 长度切会静默多吞原文一个字符
     * （docs/10 §6.2-B2：这是本清单里唯一真正损坏用户文件、而且一声不响的一条）。
     */
    record Hit(int idx, int len) {
        static final int MULTI = 1_000_000;
        static final Hit NOT_FOUND = new Hit(-1, 0);
        static final Hit MULTIPLE = new Hit(MULTI, 0);
        boolean found() { return idx >= 0 && idx < MULTI; }
        boolean multi() { return idx == MULTI; }
    }

    /** 找唯一命中：下标与命中长度都回；没找到回 {@link Hit#NOT_FOUND}，命中多次回 {@link Hit#MULTIPLE}。 */
    static Hit locate(String cur, String search) {
        int first = cur.indexOf(search);
        if (first >= 0) {
            return cur.indexOf(search, first + 1) >= 0 ? Hit.MULTIPLE : new Hit(first, search.length());
        }
        String t = trimTrailingNewline(search);
        if (t.isEmpty() || t.equals(search)) return Hit.NOT_FOUND;   // 剥完就空了，或末尾本来没有换行：退路没东西可找
        int at = cur.indexOf(t);
        if (at < 0) return Hit.NOT_FOUND;
        // 退路这一条原来「只判命中不判唯一」：多处命中会静默取第一处，替错地方也不报。
        // 现在跟主路径同口径——判唯一，而且把剥完之后真实匹配上的长度带回去给调用方切串。
        return cur.indexOf(t, at + 1) >= 0 ? Hit.MULTIPLE : new Hit(at, t.length());
    }

    /**
     * 只去掉**末尾一个**换行：SEARCH 末尾多带一个 \n 是模型最常见的写法（它按行复制，行尾自然带上了），
     * 逐字比对会因为原文件到行尾就断而判成"没找到"。除了这一种退路，别指望它还兜首行空行或行内空格。
     * <p>原来这条退路有两处代价（剥了长度却按未剥的长度切串 → 多吞一个字符；命中贴着无尾换行的文件末尾
     * → substring 越界），第三十四批起由 {@link #locate} 把命中长度一起带回，两条都收口了。
     */
    private static String trimTrailingNewline(String s) {
        return s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
    }

    // ===== 编辑块解析：只认约定语法，其它文字一律当说明 =====

    /**
     * 解析模型回复里的编辑块，同时收集 {@code @@@ NEEDFILE: path}（模型缺上下文时的索取）。
     * 容忍整块被 ``` 围栏包起来、行首多余空格，以及 aider 的 &lt;&lt;&lt;&lt;&lt;&lt; / ======= / &gt;&gt;&gt;&gt;&gt;&gt; 写法。
     */
    static List<Edit> parse(String text, List<String> needFiles) {
        List<Edit> edits = new ArrayList<>();
        if (text == null || text.isBlank()) return edits;
        String[] lines = lf(text).split("\n", -1);
        Edit cur = null;
        String section = null;                       // search | replace | body
        StringBuilder acc = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String m = marker(raw.strip());
            if (m == null) {
                if (section != null) acc.append(raw).append('\n');
                else if (cur != null && ("whole".equals(cur.mode) || "create".equals(cur.mode))) {
                    section = "body";                       // create/whole 常省略 @@@ BODY，正文照收
                    acc.append(raw).append('\n');
                }
                continue;
            }
            String u = m.toUpperCase(Locale.ROOT);
            if (u.startsWith("FILE:")) {
                closeSection(cur, acc, section);
                cur = new Edit();
                cur.rel = m.substring(5).trim();
                cur.line = i + 1;
                edits.add(cur);
                section = null;
                acc.setLength(0);
            } else if (cur == null) {
                if (u.startsWith("NEEDFILE:")) needFiles.add(m.substring(9).trim());
            } else if (u.startsWith("MODE:")) {
                closeSection(cur, acc, section);
                section = null;
                acc.setLength(0);
                String v = m.substring(5).trim().toLowerCase(Locale.ROOT);
                cur.mode = switch (v) {
                    case "create", "new" -> "create";
                    case "delete", "remove", "rm" -> "delete";
                    case "whole", "full", "overwrite" -> "whole";
                    default -> "patch";
                };
            } else if (u.startsWith("SEARCH") || u.equals("<<<")) {
                closeSection(cur, acc, section);
                section = "search";
                acc.setLength(0);
            } else if (u.startsWith("REPLACE") && "search".equals(section)) {
                cur.search = dropFence(acc.toString());
                section = "replace";
                acc.setLength(0);
            } else if (u.startsWith("ENDREP")) {
                closeSection(cur, acc, section);            // aider 的 >>>>>>> REPLACE：收掉 replace 段并结束块
                section = null;
                acc.setLength(0);
                cur = null;
            } else if (u.startsWith("END") || u.startsWith("DELETE")) {
                if (u.startsWith("DELETE")) cur.mode = "delete";
                closeSection(cur, acc, section);
                section = null;
                acc.setLength(0);
                cur = null;
            } else if (u.startsWith("BODY") || u.startsWith("BEGIN")
                || (("whole".equals(cur.mode) || "create".equals(cur.mode)) && section == null)) {
                closeSection(cur, acc, section);
                section = "body";
                acc.setLength(0);
            } else if (section != null) {
                acc.append(raw).append('\n');
            }
        }
        if (cur != null) closeSection(cur, acc, section);
        edits.removeIf(e -> e.rel == null || e.rel.isBlank());
        return edits;
    }

    /**
     * 把攒着的段落落到当前块对应字段上：cur 或 section 任一为 null 就直接返回——
     * 没有当前块、或还没进任何段，那些行本来就只该当说明丢掉，不该报错。
     * 除 search / replace 之外的段名一律算 body：解析器只会置这三种段，不存在第四种需要 default 分支的形状。
     * 每次落字段都走 dropFence，段与段靠 marker 切，正文里的裸 ``` 必须原样留着（见那里的实测教训）。
     */
    private static void closeSection(Edit cur, StringBuilder acc, String section) {
        if (cur == null || section == null) return;
        String v = dropFence(acc.toString());
        if ("search".equals(section)) cur.search = v;
        else if ("replace".equals(section)) cur.replace = v;
        else cur.body = v;
    }

    /** 行首的 @@@（或 aider 的三个标记）才算控制行；正文里的普通 ``` 与文字原样保留。 */
    private static String marker(String line) {
        if (line.startsWith("@@@")) {
            String rest = line.substring(3).trim();
            return rest.isEmpty() ? null : rest;
        }
        if (line.startsWith("<<<<<<<")) return "SEARCH";
        if (line.startsWith(">>>>>>>")) return "ENDREP";
        if (line.startsWith("=======")) return "REPLACE";
        return null;
    }

    /**
     * 块内容的两处容错：首尾空行一定是包裹产物（去掉）；围栏只有在"带语言标记 + 末尾裸 ```"时才是装饰（去掉）。
     * 裸 ``` 开头的一律当正文——Markdown 文件自己的代码块就是裸围栏，
     * 早期版本无条件剥首尾围栏，把用户文档里的代码块吞掉了闭合行（实测 t-1a586cec）。
     */
    private static String dropFence(String s) {
        String[] lines = s.split("\n", -1);
        int a = 0, b = lines.length;
        while (a < b && lines[a].isBlank()) a++;
        while (b > a && lines[b - 1].isBlank()) b--;
        String first = a < b ? lines[a].strip() : "";
        String last = b > a ? lines[b - 1].strip() : "";
        if (first.length() > 3 && first.startsWith("```") && last.equals("```") && b - a > 2) { a++; b--; }
        StringBuilder sb = new StringBuilder();
        for (int i = a; i < b; i++) sb.append(lines[i]).append('\n');
        return sb.toString();
    }

    // ===== 提示词 =====

    static final String SYSTEM_PROMPT = """
你是代码改写引擎，运行在 AgentHub 的「平台执行器」里。你自己碰不到磁盘：
你输出的编辑块由平台校验（路径必须在工作目录内、SEARCH 必须逐字命中且唯一），通过后平台落盘。

只输出下列约定语法（可以夹一两句说明，但编辑块必须严格按格式）：

修改已有文件（patch，最常用）：
@@@ FILE: src/main/java/App.java
@@@ SEARCH
被替换的原文：逐字复制当前文件内容，连续一段，且在文件里只出现一次
@@@ REPLACE
替换成的新内容
@@@ END

新建文件：
@@@ FILE: src/main/java/New.java
@@@ MODE: create
@@@ BODY
新文件的完整内容
@@@ END

整文件重写：
@@@ FILE: src/main/java/App.java
@@@ MODE: whole
@@@ BODY
整个新文件内容
@@@ END

删除文件：
@@@ FILE: src/main/java/Old.java
@@@ MODE: delete
@@@ END

硬性规则：
1. FILE 一律是相对工作目录的路径，不能越界、不能碰 .git。
2. SEARCH 必须能在给出的「当前文件内容」里逐字找到且只匹配一次；宁可多带几行边界。
3. 没给出内容的文件不能凭空改。缺上下文就单独输出 @@@ NEEDFILE: 相对路径（一行一个），本轮只提需求，平台会把内容贴给你再让你出块。
4. 一次尽量少改：优先 1~5 个文件，只动与指令直接相关的行，保持原文件缩进与风格。
5. SEARCH / REPLACE / BODY 里的内容会被原样写进文件：不要用 ``` 把整段再包一层（那种围栏会被当成正文），要改 Markdown 里已有的代码块时才照原样带上 ```。
6. 要落盘就直接给编辑块，不要把改动写成自然语言描述或普通代码片段。
""";
}
