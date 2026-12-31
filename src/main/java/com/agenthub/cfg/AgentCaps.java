package com.agenthub.cfg;

import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 能力评估（第九十七批）：每家 Agent 在五个维度上的 0~5 分，连同结论、限制、依据。
 *
 * <p>来源是 jar 里的 {@code catalog/agent-capabilities.yaml}；config/ 下放一个同名文件可按 id 整条覆盖
 * （与 integrations / agent-capabilities 之外那几张表同一个规矩）。评分是人工评估的结论，不是实时算的——
 * 库里的轮次统计只作依据写在 evidence 里，界面另从 /api/agents 的实时统计去看成功率。
 * 这里只做「读出来、按 id 取、按设计分排序推荐方案 Agent」，不含任何判定逻辑。
 */
public final class AgentCaps {

    /** 维度的展示顺序与中文名；顺序就是界面画评分条的顺序。 */
    public static final Map<String, String> DIMS = new LinkedHashMap<>();
    static {
        DIMS.put("design", "设计方案");
        DIMS.put("coding", "编码实现");
        DIMS.put("review", "审查评审");
        DIMS.put("docs", "文档处理");
        DIMS.put("debug", "排查定位");
    }

    /**
     * 一家的评估。{@code scores} 按 {@link #DIMS} 顺序；没评的维度不在里面。
     * {@code best} 是最适合的角色（方案 / 实现 / 审查 / 文档），{@code scored} 为 false 表示样本太少、分数只是预判。
     */
    public record Cap(String id, Map<String, Double> scores, String best, String summary,
                      String caveats, String evidence, boolean scored) {
        public double score(String dim) {
            Double v = scores.get(dim);
            return v == null ? 0 : v;
        }
        public boolean writes() { return !"文档".equals(best); }
    }

    private final Map<String, Cap> caps = new LinkedHashMap<>();

    public AgentCaps(File configDir) {
        Map<String, Cap> all = new LinkedHashMap<>();
        for (String loc : new String[] { "bundled", "config" }) {
            try {
                Map<String, Object> root;
                if ("bundled".equals(loc)) {
                    try (InputStream in = AgentCaps.class.getResourceAsStream("/catalog/agent-capabilities.yaml")) {
                        if (in == null) continue;
                        root = new Yaml().load(in);
                    }
                } else {
                    File f = new File(configDir, "agent-capabilities.yaml");
                    if (!f.isFile()) continue;
                    try (InputStream in = Files.newInputStream(f.toPath())) {
                        root = new Yaml().load(in);
                    }
                }
                if (root == null) continue;
                Object agents = root.get("agents");
                if (!(agents instanceof Map<?, ?> m)) continue;
                for (var e : m.entrySet()) {
                    Cap c = parse(String.valueOf(e.getKey()), e.getValue());
                    if (c != null) all.put(c.id(), c);
                }
            } catch (Exception ex) {
                System.err.println("[agent-caps] " + loc + " 读不出来，按已有的算: " + ex);
            }
        }
        caps.putAll(all);
    }

    @SuppressWarnings("unchecked")
    private static Cap parse(String id, Object raw) {
        if (!(raw instanceof Map<?, ?> m)) return null;
        Map<String, Double> scores = new LinkedHashMap<>();
        for (String d : DIMS.keySet()) {
            Object v = ((Map<String, Object>) m).get(d);
            if (v instanceof Number n) scores.put(d, Math.max(0, Math.min(5, n.doubleValue())));
            else if (v instanceof String s && !s.isBlank()) {
                try { scores.put(d, Math.max(0, Math.min(5, Double.parseDouble(s.trim())))); } catch (NumberFormatException ignore) { }
            }
        }
        String best = str(m.get("best"));
        return new Cap(id, scores, best == null ? "" : best,
            str(m.get("summary")), str(m.get("caveats")), str(m.get("evidence")),
            Boolean.TRUE.equals(m.get("scored")));
    }

    private static String str(Object o) {
        if (o == null) return "";
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? "" : s;
    }

    /** 没评过的返回 null——界面据此显示「还没评估」而不是画五条 0 分。 */
    public Cap of(String agentId) { return caps.get(agentId); }

    public boolean has(String agentId) { return caps.containsKey(agentId); }

    /**
     * 「方案 → 实现」默认用哪家：设计分最高的那家；同分时 {@code best} 为「方案」的优先。
     * 候选为空返回 null，由调用方退回 config 的 chain.planner。
     */
    public String bestPlanner(List<String> candidates) {
        Cap best = null;
        for (String id : candidates) {
            Cap c = caps.get(id);
            if (c == null) continue;
            if (best == null || c.score("design") > best.score("design")
                || (c.score("design") == best.score("design") && "方案".equals(c.best()) && !"方案".equals(best.best()))) {
                best = c;
            }
        }
        return best == null ? null : best.id();
    }

    /** 按设计分从高到低排，没评过的排在后面；用于方案 Agent 下拉。 */
    public List<String> byDesign(List<String> ids) {
        List<String> out = new ArrayList<>(ids);
        out.sort((a, b) -> Double.compare(score(b, "design"), score(a, "design")));
        return out;
    }

    private double score(String id, String dim) {
        Cap c = caps.get(id);
        return c == null ? -1 : c.score(dim);
    }
}
