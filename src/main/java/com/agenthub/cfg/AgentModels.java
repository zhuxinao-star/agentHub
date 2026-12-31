package com.agenthub.cfg;

import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.Models;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Agent ← 模型平台 的<b>手动关联</b>登记表（config/agent-models.yaml，界面上在 Agent 列表「关联模型」里写）。
 *
 * <p>要解决的事：平台「模型平台」页登记的模型（本机 8317 网关 + 各家 OpenAI 兼容平台）与各家 Agent
 * 之间原来是两套互不相干的名单——网关类通道能选平台模型，CLI 类通道只能用它自己生态里的名字。
 * 这份登记表让用户把某个平台上的某几个模型<b>手动</b>挂到某一家 Agent 的模型下拉里（「注入」）。
 *
 * <p>什么渠道认哪一种，只在这里判一处（{@link #support}）：
 * <ul>
 *   <li>{@code platform}：OPENAI_COMPAT 通道——请求由平台自己发，平台上的模型本来就都能按
 *       「模型@平台」点名；对它来说关联＝把这几个模型在那家的下拉里<b>置顶</b>并标「已关联」；</li>
 *   <li>{@code cli}：CLI_HEADLESS 通道——配了 modelArgs 的按模板把裸模型名传给 CLI；没配的靠环境变量。
 *       同时平台会把关联平台的端点/密钥注入子进程环境（OPENAI_* 与 ANTHROPIC_* 双族）：
 *       认这些变量的 CLI 直接可用，不认的需在它自己配置里挂同名模型；</li>
 *   <li>{@code acp}：ACP 通道——平台注入端点环境变量，并按裸模型名向它请求切模型（它自报的
 *       set_model／set_config_option）：它名单里有、或认环境变量，就能用；两者都不认会明确报错。</li>
 * </ul>
 *
 * <p>落盘纪律与 McpManager 同一套：写之前把原文件备份进数据目录、临时文件 + 原子替换、解析失败不换表。
 * 这个文件<b>只存模型名与平台 id</b>，不含任何 key——key 在 providers.yaml / agenthub.yaml 里，这里不碰。
 */
public final class AgentModels {
    private static final Logger log = LoggerFactory.getLogger(AgentModels.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 一家最多关联多少个模型：下拉不是模型仓库，撞了就拒绝并说清。 */
    private static final int MAX_PER_AGENT = 300;
    private static final int MAX_MODEL_LEN = 200;

    /** 一条关联：哪个平台（"default"＝本机 8317 网关）上的哪个模型。 */
    public record Bound(String model, String provider) { }

    /** 这一家对「自定义模型」的口径：kind＝platform / cli / none；why 是给界面念的那一句。 */
    public record Support(String kind, String why) {
        public boolean supported() { return !"none".equals(kind); }
    }

    private final Path file;
    private final Path backupDir;
    private volatile Map<String, List<Bound>> table = Map.of();

    public AgentModels(Path file, Path backupDir) {
        this.file = file;
        this.backupDir = backupDir;
    }

    /** 启动时读一次。文件不在＝一份关联都没有（不是错误）；读坏了<b>不拦启动</b>，记一行错误、按空表走——
     *  关联只影响下拉里多几个选项，为它拒绝启动不值当，但错误必须在日志里说出口。 */
    public void load() {
        try {
            this.table = read();
        } catch (Exception e) {
            log.error("关联登记表读不了，这次按「没有关联」处理：{}（{}）", file, e.getMessage());
            this.table = Map.of();
        }
    }

    /** 某一家已关联的名单（不可变；没关联过＝空表）。 */
    public List<Bound> of(String agentId) {
        List<Bound> l = agentId == null ? null : table.get(agentId);
        return l == null ? List.of() : l;
    }

    public Map<String, List<Bound>> all() { return table; }

    /**
     * 整份替换某一家的关联（界面上「保存」）。校验一条不少：通道得存在且支持注入、平台得在表里、
     * 模型名非空且像样、去重、限量；任何一条不过就一个字都不写。
     *
     * @return 保存后的名单
     */
    public synchronized List<Bound> replace(String agentId, List<Bound> next, Config cfg) throws IOException {
        AgentProfile p = agentId == null ? null : cfg.agents.get(agentId);
        if (p == null) throw new IllegalStateException("没有 id=" + agentId + " 这条通道");
        Support s = support(p);
        if (!s.supported()) throw new IllegalStateException("「" + p.name() + "」不支持关联模型：" + s.why());
        List<Bound> clean = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Bound b : next == null ? List.<Bound>of() : next) {
            if (b == null) continue;
            String m = b.model() == null ? "" : b.model().strip();
            String prov = b.provider() == null ? "default" : b.provider().strip();
            if (m.isEmpty()) throw new IllegalStateException("有一条关联没写模型名");
            if (m.length() > MAX_MODEL_LEN || m.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalStateException("模型名太长或带控制字符：" + clip(m));
            }
            if (!"default".equals(prov) && !cfg.providers.containsKey(prov)) {
                throw new IllegalStateException("平台「" + prov + "」不在「模型平台」里（现有："
                    + (cfg.providers.isEmpty() ? "只有本机网关 default" : String.join("、", cfg.providers.keySet())) + "）");
            }
            if (seen.add(prov + "\u0001" + m)) clean.add(new Bound(m, prov));
        }
        if (clean.size() > MAX_PER_AGENT) {
            throw new IllegalStateException("一家最多关联 " + MAX_PER_AGENT + " 个模型，这次有 " + clean.size() + " 个");
        }
        Map<String, List<Bound>> n = new LinkedHashMap<>(table);
        if (clean.isEmpty()) n.remove(agentId); else n.put(agentId, List.copyOf(clean));
        Path tmp = Files.createTempFile(file.getParent(), ".agent-models.", ".tmp");
        try {
            Files.writeString(tmp, render(n), StandardCharsets.UTF_8);
            if (Files.isRegularFile(file)) {
                Files.createDirectories(backupDir);
                // REPLACE_EXISTING：同一秒内连续保存两家的关联时备份名会撞（异常消息就是那条路径，
                // 整表替换被中断），实测吃过一次；备份本来就是滚动留底，覆盖上一份没有信息损失。
                Files.copy(file, backupDir.resolve("agent-models-" + LocalDateTime.now().format(STAMP) + ".yaml"),
                    StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignore) { /* 没搬走的那份临时文件，留着也无害 */ }
        }
        // 写完按盘上那份重读一遍再换表：落盘的内容与内存里的内容永远以文件为准
        this.table = read();
        log.info("Agent「{}」关联模型已保存 → {}（{} 个）", agentId, file, clean.size());
        return of(agentId);
    }

    /** 这一家支不支持注入、为什么。判据只有这一处，接口与界面都照抄。 */
    public static Support support(AgentProfile p) {
        if (p.kind() == Models.Kind.OPENAI_COMPAT) {
            return new Support("platform", "请求由平台自己发，「模型平台」上的模型都能按「模型@平台」点名；"
                + "关联＝把选中的模型在这家的模型下拉里置顶并标「已关联」。");
        }
        if (p.kind() == Models.Kind.CLI_HEADLESS && !p.modelArgs().isEmpty()) {
            return new Support("cli", "模型名按 modelArgs（" + String.join(" ", p.modelArgs()) + "）原样传给它的 CLI；"
                + "下发时平台还会把关联平台的端点/密钥注入子进程环境变量（OPENAI_* 与 ANTHROPIC_* 双族）——"
                + "认这些变量的 CLI 直接可用，不认的需在它自己配置里挂同名模型。");
        }
        if (p.kind() == Models.Kind.CLI_HEADLESS) {
            return new Support("cli", "这条通道没配 modelArgs：argv 不传模型，平台把关联平台的端点/密钥/模型名"
                + "注入子进程环境变量（OPENAI_* 与 ANTHROPIC_* 双族），认这些变量的 CLI 会把默认模型切过去；"
                + "不认的 CLI 用不了关联模型，需在它自己的配置里挂。");
        }
        if (p.kind() == Models.Kind.ACP) {
            return new Support("acp", "下发时平台把关联平台的端点/密钥注入子进程环境变量（OPENAI_* 与 ANTHROPIC_* 双族），"
                + "并按裸模型名向它请求切模型：它自报名单里有、或认这些环境变量，就能用；"
                + "两者都不认的通道会在任务里明确报错（不会静默用别的模型）。");
        }
        String why = "这条通道没配 modelArgs（怎么把模型传给它），不能按任务点名模型。";
        return new Support("none", why);
    }

    /* ================= 读与写 ================= */

    private Map<String, List<Bound>> read() throws IOException {
        if (!Files.isRegularFile(file)) return Map.of();
        Object root;
        try (var in = Files.newInputStream(file)) { root = new Yaml().load(in); }
        if (root == null) return Map.of();
        if (!(root instanceof Map<?, ?> m)) throw new IllegalStateException("文件顶层应当是一个映射");
        Object agents = m.get("agents");
        if (agents == null) return Map.of();
        if (!(agents instanceof Map<?, ?> am)) throw new IllegalStateException("agents 应当是一个映射：通道 id → 关联名单");
        Map<String, List<Bound>> out = new LinkedHashMap<>();
        for (var en : am.entrySet()) {
            Object v = en.getValue();
            if (!(v instanceof List<?> ls)) throw new IllegalStateException("通道 " + en.getKey() + " 的关联名单应当是一个列表");
            List<Bound> l = new ArrayList<>();
            for (Object o : ls) {
                if (o instanceof Map<?, ?> raw) {
                    @SuppressWarnings("unchecked") Map<String, Object> mm = (Map<String, Object>) raw;
                    String model = String.valueOf(mm.getOrDefault("model", "")).strip();
                    String prov = String.valueOf(mm.getOrDefault("provider", "default")).strip();
                    if (!model.isEmpty()) l.add(new Bound(model, prov.isEmpty() ? "default" : prov));
                } else if (o != null) {
                    String s = String.valueOf(o).strip();       // 也认「模型@平台」这种简写
                    int at = s.lastIndexOf('@');
                    l.add(at > 0 ? new Bound(s.substring(0, at), s.substring(at + 1)) : new Bound(s, "default"));
                }
            }
            if (!l.isEmpty()) out.put(String.valueOf(en.getKey()), List.copyOf(l));
        }
        return Map.copyOf(out);
    }

    private static String render(Map<String, List<Bound>> n) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Agent ← 模型平台 的手动关联：在 Agent 列表点某一行的「关联模型」写进来的。\n");
        sb.append("# 只存模型名与平台 id，不含任何 key。改完热加载，不用重启；整份替换前原文件备份在数据目录 agent-models/ 下。\n");
        sb.append("# provider: default = 本机 8317 网关（agenthub.yaml 的 gateway.*），其余 = providers.yaml 里的平台 id。\n");
        sb.append("agents:\n");
        for (var en : n.entrySet()) {
            sb.append("  ").append(yq(en.getKey())).append(":\n");
            for (Bound b : en.getValue()) {
                sb.append("    - { model: ").append(yq(b.model())).append(", provider: ").append(yq(b.provider())).append(" }\n");
            }
        }
        return sb.toString();
    }

    /** YAML 双引号字符串：模型名里带 / : . 这类字符很常见，一律加引号并转义反斜杠与引号。 */
    private static String yq(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String clip(String s) { return s.length() > 60 ? s.substring(0, 60) + "…" : s; }
}
