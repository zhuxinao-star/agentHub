package com.agenthub.api;

import com.agenthub.cfg.Config;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 高危写操作的二次确认 ＋ 审计留痕。
 *
 * <p>哪些接口算高危写死在一张规则表里（删文件、批量替换落盘、git 提交/推送/撤销提交/拉取/切分支/
 * 删除未纳管/放弃改动、删任务/会话/工作区/授权/平台等）——这些操作不可恢复或影响历史，光有前端
 * confirm 不够：直接 curl、脚本误调、页面里一段旧代码都能绕过界面点一下。现在必须带
 * {@code X-AH-Confirm: <scope>} 请求头（scope 就是下面每条规则的短名）；不带就回
 * {@code {ok:false,code:"confirm_required",error:"…",scope:"…"}}，前端照常显示中文原因。
 *
 * <p>每次命中（放行或拦下）都往 {@code runtime/data/audit.log} 追加一行 JSON，并写一条 [高危审计] 日志；
 * 放行后的结果由端点自己写常规日志。文件按行追加、只留用于核对的最小字段（时间/来源/方法/路径/动作/结局）。
 * 这样「谁在什么时候确认了什么」不依赖浏览器，也不依赖内存里的环形缓冲。
 */
public final class HighRiskAudit implements Filter {
    private static final Logger log = LoggerFactory.getLogger(HighRiskAudit.class);
    public static final String CONFIRM_HEADER = "X-AH-Confirm";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Rule(String method, Pattern path, String scope, String label) {}

    /** 规则表：只收「真会删/改盘上内容或改版本历史」的写操作。GET/预演/普通保存不在里面（保存已有冲突与备份闸）。 */
    private static final List<Rule> RULES = List.of(
        rule("POST", "^/api/fs/delete$", "fs.delete", "删除文件"),
        rule("POST", "^/api/fs/rename$", "fs.rename", "重命名文件"),
        rule("POST", "^/api/fs/paste$", "fs.paste", "粘贴文件"),
        rule("POST", "^/api/fs/paste-many$", "fs.paste", "批量粘贴文件"),
        rule("POST", "^/api/fs/encoding/apply$", "fs.encoding", "批量转换文件编码"),
        rule("POST", "^/api/fs/diff/apply$", "fs.diff-apply", "按段写盘"),
        rule("POST", "^/api/vcs/add$", "vcs.add", "加入版本管理"),
        rule("POST", "^/api/vcs/commit$", "vcs.commit", "提交到版本库"),
        rule("POST", "^/api/vcs/push$", "vcs.push", "推送到远端"),
        rule("POST", "^/api/vcs/undo-commit$", "vcs.undo-commit", "取消本地提交"),
        rule("POST", "^/api/vcs/update$", "vcs.update", "拉取更新"),
        rule("POST", "^/api/vcs/checkout$", "vcs.checkout", "切换分支"),
        rule("POST", "^/api/vcs/delete-untracked$", "vcs.delete-untracked", "删除未纳管文件"),
        rule("POST", "^/api/vcs/discard$", "vcs.discard", "放弃本地改动"),
        rule("DELETE", "^/api/tasks/[^/]+$", "tasks.delete", "删除任务记录"),
        rule("DELETE", "^/api/grants/[^/]+$", "grants.revoke", "撤销始终允许授权"),
        rule("DELETE", "^/api/grants$", "grants.clear", "清空始终允许授权"),
        rule("DELETE", "^/api/sessions/[^/]+$", "sessions.delete", "删除会话"),
        rule("DELETE", "^/api/workspaces/[^/]+$", "workspaces.delete", "删除工作区"),
        rule("DELETE", "^/api/workspaces/by-path$", "workspaces.delete", "删除工作区"),
        rule("DELETE", "^/api/providers/[^/]+$", "providers.delete", "删除模型平台"),
        rule("POST", "^/api/providers/default$", "providers.default", "设默认模型平台"),
        rule("DELETE", "^/api/agents/[^/]+$", "agents.remove", "移除 Agent"),
        rule("POST", "^/api/agents/[^/]+/enabled$", "agents.enabled", "启用/停用 Agent"),
        rule("POST", "^/api/mcp/remove$", "mcp.remove", "移除 MCP 登记"),
        rule("POST", "^/api/mcp/deploy$", "mcp.deploy", "写入 CLI 配置")
    );

    private static Rule rule(String method, String regex, String scope, String label) {
        return new Rule(method, Pattern.compile(regex), scope, label);
    }

    private final Config cfg;

    public HighRiskAudit(Config cfg) { this.cfg = cfg; }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
        throws IOException, ServletException {
        if (!(req instanceof HttpServletRequest h) || !(res instanceof HttpServletResponse r)) {
            chain.doFilter(req, res);
            return;
        }
        String path = apiPath(h);
        Rule hit = match(h.getMethod(), path);
        if (hit == null) {
            chain.doFilter(req, res);
            return;
        }
        if (!scopeOk(h, hit.scope)) {
            record(cfg, h, hit.scope, hit.label, "denied");
            Map<String, Object> body = Map.of("ok", false, "code", "confirm_required", "scope", hit.scope,
                "error", "高危操作「" + hit.label + "」需要二次确认：界面会在你点确定后自发确认头；"
                    + "命令行请加请求头 -H \"" + CONFIRM_HEADER + ": " + hit.scope + "\" 再发一次。");
            r.setStatus(428);
            r.setContentType("application/json;charset=UTF-8");
            r.getWriter().write(JSON.writeValueAsString(body));
            return;
        }
        record(cfg, h, hit.scope, hit.label, "confirmed");
        chain.doFilter(req, res);
    }

    /** 取 /api 开头的路径：平台模式下可能是 /hub/api/...，把网关前缀剥掉再匹配规则。 */
    private static String apiPath(HttpServletRequest h) {
        String uri = h.getRequestURI();
        if (uri == null) return "";
        int i = uri.indexOf("/api/");
        if (i > 0) return uri.substring(i);
        return uri;
    }

    private static Rule match(String method, String path) {
        String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
        for (Rule r : RULES) if (r.method.equals(m) && r.path.matcher(path).matches()) return r;
        return null;
    }

    private static boolean scopeOk(HttpServletRequest h, String scope) {
        String v = h.getHeader(CONFIRM_HEADER);
        return v != null && scope.equals(v.trim());
    }

    /** 条件型高危端点（带 confirm 参数才写盘的那些）在控制器里用这一句判确认头。 */
    public static boolean confirmed(HttpServletRequest h, String scope) {
        return h != null && scopeOk(h, scope);
    }

    /** 条件型高危机端点确认通过后补一条审计（过滤器没覆盖到它们）。 */
    public static void recordConfirmed(Config cfg, HttpServletRequest h, String scope, String label) {
        record(cfg, h, scope, label, "confirmed");
    }

    /** 统一回执：前端照常按 r.error 显示，命令行看 ok/scope。 */
    public static Map<String, Object> confirmRequired(String scope, String label) {
        return Map.of("ok", false, "code", "confirm_required", "scope", scope,
            "error", "高危操作「" + label + "」需要二次确认：界面会在你点确定后自发确认头；"
                + "命令行请加请求头 -H \"" + CONFIRM_HEADER + ": " + scope + "\" 再发一次。");
    }

    private static final Object AUDIT_LOCK = new Object();

    private static void record(Config cfg, HttpServletRequest h, String scope, String label, String result) {
        try {
            ObjectNode n = JSON.createObjectNode();
            n.put("ts", System.currentTimeMillis());
            n.put("at", Instant.now().toString());
            n.put("remote", h.getRemoteAddr() == null ? "" : h.getRemoteAddr());
            n.put("method", h.getMethod());
            n.put("path", apiPath(h));
            n.put("scope", scope);
            n.put("label", label);
            n.put("result", result);
            String ua = h.getHeader("User-Agent");
            n.put("ua", ua == null ? "" : ua.length() > 120 ? ua.substring(0, 120) : ua);
            String line = JSON.writeValueAsString(n) + "\n";
            Path file = cfg.dataDir.resolve("audit.log");
            synchronized (AUDIT_LOCK) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            if ("confirmed".equals(result)) log.info("[高危审计] 已确认 {}（{}）{} {}", label, scope, h.getMethod(), apiPath(h));
            else log.warn("[高危审计] 已拦截 {}（{}）{} {}：缺少确认头", label, scope, h.getMethod(), apiPath(h));
        } catch (Exception e) {
            log.warn("高危审计写盘失败（不拦业务）：{}", e.getMessage());
        }
    }

    /**
     * 非 HTTP 过滤器来源的统一审计写入（如平台 Agent 的 WebFetch/WebSearch 外发、连接器写工具调用）。
     * 与过滤器同一份 audit.log 格式，便于 /api/audit/high-risk 一并读回。
     */
    public static void audit(Config cfg, String scope, String label, String result, String detail) {
        try {
            ObjectNode n = JSON.createObjectNode();
            n.put("ts", System.currentTimeMillis());
            n.put("at", Instant.now().toString());
            n.put("remote", "local-tool");
            n.put("method", "TOOL");
            n.put("path", "agent-tool");
            n.put("scope", scope);
            n.put("label", label);
            n.put("result", result);
            n.put("detail", detail == null ? "" : (detail.length() > 500 ? detail.substring(0, 500) : detail));
            String line = JSON.writeValueAsString(n) + "\n";
            Path file = cfg.dataDir.resolve("audit.log");
            synchronized (AUDIT_LOCK) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            log.info("[工具审计] {}（{}）{} {}", label, scope, result, detail == null ? "" : detail);
        } catch (Exception e) {
            log.warn("工具审计写盘失败（不拦业务）：{}", e.getMessage());
        }
    }

    /** 给界面/核对用：读回最近 limit 条审计（新的在前）。文件不存在回空表，不是错误。 */
    public static Map<String, Object> recent(Path dataDir, int limit) {
        Path file = dataDir.resolve("audit.log");
        List<JsonNode> entries = new ArrayList<>();
        try {
            if (Files.isRegularFile(file)) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = lines.size() - 1; i >= 0 && entries.size() < limit; i--) {
                    String s = lines.get(i);
                    if (s == null || s.isBlank()) continue;
                    try { JsonNode n = JSON.readTree(s); if (n != null) entries.add(n); } catch (Exception ignore) { }
                }
            }
        } catch (Exception e) {
            return Map.of("error", "审计文件读不出来：" + e.getMessage());
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("file", file.toString());
        out.put("entries", entries);
        return out;
    }
}
