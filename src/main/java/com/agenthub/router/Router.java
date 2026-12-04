package com.agenthub.router;

import com.agenthub.cfg.Config;
import com.agenthub.core.Models.AgentProfile;
import com.agenthub.core.Models.RouteRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 规则路由（详细设计 §7.1）：first-match；prefer 内取第一个"存在且启用"的 Agent。决策必须留痕。 */
public final class Router {
    private static final Logger log = LoggerFactory.getLogger(Router.class);

    private final Config cfg;

    public Router(Config cfg) { this.cfg = cfg; }

    /**
     * 一次路由的结论：agentId＝真要去执行的那家；rule＝凭什么（"explicit"＝用户点名，其余是 routes.yaml 里那条规则的名字）；
     * reason＝给人看的那句依据。三个字段都会被拼进任务时间线（「路由决策[rule]: → agentId（reason）」），
     * rule 与 reason 一省，界面就只剩一个「不知道为什么是它」。
     */
    public record Decision(String agentId, String rule, String reason) {}

    /**
     * 定这次由哪家执行，两条路：用户点名＝只验「注册表里有、启用、过得了免费闸门」；
     * 没点名＝按 routes.yaml 自上而下 first-match，命中那条规则后在 prefer 里取第一个可用（存在+启用+过闸门）的。
     * 闸门是先于「下一家候选」判的：被闸门挡掉的那家就地往下走，跳过了谁不会留在 Decision 里，只在异常消息里说。
     * prompt=null 等同于空串——关键词谁都命不中，这时只有 default 规则还接得住。
     * 这些失败路径抛出去的消息是 {@link com.agenthub.core.Errors} 认得出的特征串：
     * 不带 budget-zero 的那句归 routing_failed，带 budget-zero 的那句先撞上「免费通道/预算」归 budget_blocked。
     * 点名那家不存在／已停用的两句也归 routing_failed（特征串是「未知 agent」「已停用」）：「停用」是
     * 「Agents」页（Agent 注册表）那枚按钮的日常产物，归成未知类别就等于用户在详情页看不到「去哪儿把它开回来」。
     * 改文案请把这些词留着，否则详情页只剩一句光秃秃的报错、给不出处置建议；闸门那句的措辞只在
     * {@link #freeGateBlock} 里写一份，这里和 {@link #fanoutAgents}、串联开发段读的都是同一句。
     */
    public Decision route(String requestedAgent, String prompt, boolean budgetZero) {
        if (requestedAgent != null && !requestedAgent.isBlank()) {
            AgentProfile p = cfg.agents.get(requestedAgent);
            if (p == null) throw new IllegalArgumentException("未知 Agent: " + requestedAgent);
            if (!p.enabled()) throw new IllegalStateException("Agent 已停用: " + requestedAgent
                + "（这一家在「Agents」页＝Agent 注册表里被点了「停用」；点同一行的「启用」就回来，不用改文件、不用重启）");
            String gate = freeGateBlock(budgetZero, p);
            if (gate != null) throw new IllegalStateException(gate + "（这一家是你点名的）");
            return new Decision(requestedAgent, "explicit", "用户显式指定");
        }
        String lower = prompt == null ? "" : prompt.toLowerCase(Locale.ROOT);
        for (RouteRule r : cfg.rules) {
            if (r.budgetZero() && !budgetZero) continue;
            if (r.isDefault()) {
                // 兜底规则直接匹配
            } else if (!r.keyword().isEmpty()) {
                if (!anyKeywordHit(r, lower)) continue;
            } else continue;
            for (String cand : r.prefer()) {
                AgentProfile p = cfg.agents.get(cand);
                if (p != null && p.enabled() && freeOnly(budgetZero, p)) {
                    return new Decision(cand, r.name(),
                        (budgetZero ? "budget-zero→免费通道; " : "") + "规则[" + r.name() + "]命中, 首选可用 " + cand);
                }
            }
        }
        throw new IllegalStateException(budgetZero
            ? "budget-zero（只用免费通道）下无可用 Agent：注册表里没有 enabled 且 costTier=free 的通道，或它们的规则都未命中"
            : "无可用 Agent（检查 agents.yaml enabled）");
    }

    /**
     * budget-zero 硬闸门的唯一判据与唯一措辞：返回 null＝放行，否则＝「为什么拦下」的人话。
     * 只放行 costTier=free 的通道，quota/paid 一律排除。
     * 做成公开判定而不是私有布尔，是因为闸门要能被路由以外的入口用到（串联的开发段就是漏掉这一处的例子：
     * 它绕过了 {@link #route}，直接拿注册表里那家起进程，勾了 budget-zero 也能把付费通道跑起来）。
     * 措辞里的「budget-zero」「免费通道」「预算」是 {@link com.agenthub.core.Errors} 认的特征词，
     * 改成别的说法详情页就归不到 budget_blocked，给不出处置建议。
     */
    public static String freeGateBlock(boolean budgetZero, AgentProfile p) {
        if (!budgetZero) return null;
        if (p == null) return "通道不存在";
        if ("free".equalsIgnoreCase(p.costTier())) return null;
        return "budget-zero（只用免费通道）是硬闸门：" + p.id() + " 是 " + p.costTier()
            + " 通道，已过滤。取消勾选才能用它。";
    }

    /** 闸门放行与否：判据与措辞都在 {@link #freeGateBlock}，这里只做布尔转换，不再自己比 costTier。 */
    private static boolean freeOnly(boolean budgetZero, AgentProfile p) {
        return freeGateBlock(budgetZero, p) == null;
    }

    /** 这条规则的关键词命中了没有：命中任意一个就算（any，不是要求全中）。
     *  两侧大小写各折一次是刻意的——prompt 由 {@link #route} 折过，规则里的关键词在这里再折一次：
     *  routes.yaml 是人手写的、可能带大写，少折任何一侧那条规则就永远命中不了，而且查不出来。 */
    private static boolean anyKeywordHit(RouteRule r, String lower) {
        return r.keyword().stream().anyMatch(k -> lower.contains(k.toLowerCase(Locale.ROOT)));
    }

    /**
     * 赛马资格的唯一判据：返回 null＝可以参赛，否则返回「为什么不能」——界面直接把这句显示出来，
     * 不再自己另算一套（以前前端按 parallelSafe、后端按 enabled，两个口径导致默认名单对不上）。
     */
    public static String fanoutBlock(AgentProfile p) {
        if (p == null) return "通道不存在";
        if (!p.enabled()) return "该通道已停用（agents.yaml 里这条 enabled=false）——在「Agents」页＝Agent 注册表点同一行的「启用」就回来";
        if (!p.parallelSafe()) return "该通道不是并行安全的（parallelSafe=false），两家同时跑会互相干扰";
        return null;
    }

    /**
     * 定赛马这几席给谁：名单没点名就用 config 的 fanoutDefaults，点了名就照名单走。
     * 逐家过的判据与界面同源（{@link #fanoutBlock} + budget-zero 闸门），两边各算一套导致名单对不上号的旧账断在这里。
     * 被刷掉的那些不进返回值（调用方拿到的就是「能参赛的名单」），只写服务日志；
     * 一家都不剩时抛的异常把逐家原因拼全，那句会被 {@link com.agenthub.core.Errors} 归成 routing_failed，别咽掉。
     * 顺序按名单原样保留、不去重——调用方按它一家一席建子任务行。
     */
    public List<String> fanoutAgents(List<String> specified, boolean budgetZero) {
        List<String> src = (specified == null || specified.isEmpty()) ? cfg.fanoutDefaults : specified;
        List<String> ok = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (String id : src) {
            AgentProfile p = cfg.agents.get(id);
            String block = fanoutBlock(p);
            if (block != null) { skipped.add(id + "（" + block + "）"); continue; }
            String gate = freeGateBlock(budgetZero, p);
            if (gate != null) { skipped.add(gate); continue; }
            ok.add(id);
        }
        if (ok.isEmpty()) {
            throw new IllegalStateException("fanout 参赛席被过滤空了：候选 " + src + " 全部不可用。逐个原因 → "
                + String.join("；", skipped));
        }
        if (!skipped.isEmpty()) log.info("fanout 跳过 {} 席：{}", skipped.size(), String.join("；", skipped));
        return ok;
    }
}
