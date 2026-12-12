package com.agenthub.cfg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 连接器宿主（第七批，对应用户与上一轮讨论的定案）：平台不再只当「配置分发器」，而是当 MCP 网关。
 *
 * <ul>
 * <li>连接器登记仍在 {@code config/mcp-servers.yaml}（{@link McpManager} 是唯一读写口），新增可选字段：
 *     {@code enabled}（默认 true）、{@code write}（默认 false＝只放行声明只读的工具）、
 *     {@code env}/{@code cwd}/{@code timeout}（原样保留）。</li>
 * <li>进程由平台托管：懒启动（首次列工具或调工具时拉起）、stdio JSON-RPC 长连接、崩溃后下次使用再起，
 *     空闲 30 分钟回收（回收后工具清单仍记得，下次调用再起）。</li>
 * <li>工具统一命名 {@code 连接器__工具}（前缀取连接器名里的 ASCII 安全字符；重名按名字排序加序号），
 *     对所有走统一桥的 Agent 是同一份清单——连接器不再绑定某一家 CLI。</li>
 * <li>策略闸：连接器 {@code write=false} 时只暴露 MCP 标注 {@code readOnlyHint=true} 的工具，
 *     调用时再校验一次；写工具要用户在这一页显式打开。审批挂起/任务级白名单/远程 OAuth 不在本期。</li>
 * <li>名字叫 {@code agenthub} 的那条是平台自己的统一入口桥（deploy/mcp/agenthub-mcp.mjs），
 *     不在这里托管——否则桥去连自己，递归。</li>
 * </ul>
 */
public final class ConnectorHub {
    private static final Logger log = LoggerFactory.getLogger(ConnectorHub.class);
    private static final ObjectMapper OM = new ObjectMapper();
    /** 平台自己的统一入口桥，登记名固定；不是可托管的连接器。 */
    public static final String SYSTEM = "agenthub";
    private static final long INIT_MS = 20_000;
    private static final long LIST_MS = 20_000;
    private static final long CALL_MS = 120_000;
    private static final long IDLE_MS = 30 * 60_000L;
    private static final int ERR_TAIL = 8192;

    private final Config cfg;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** 最近一次启动失败的原因（进程在跑＝忽略它；失败后下次 start 再试）。 */
    private final Map<String, Failure> failures = new ConcurrentHashMap<>();
    /** 工具目录缓存：进程被空闲回收后仍然记得它有哪些工具，Agent 的 tools/list 不会随进程消失而抖。 */
    private final Map<String, List<Map<String, Object>>> catalog = new ConcurrentHashMap<>();
    private final Object lifecycle = new Object();
    private final ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "agenthub-connectors-janitor");
        t.setDaemon(true);
        return t;
    });

    public ConnectorHub(Config cfg) {
        this.cfg = cfg;
        janitor.scheduleWithFixedDelay(this::reapIdle, 60, 60, TimeUnit.SECONDS);
    }

    // ---------- 登记读取 ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> entryOf(Map<String, Object> raw) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", String.valueOf(raw.get("name")));
        e.put("command", String.valueOf(raw.get("command")));
        e.put("args", raw.get("args") instanceof List<?> l ? new ArrayList<>(l) : List.of());
        e.put("note", raw.get("note") == null ? "" : String.valueOf(raw.get("note")));
        e.put("enabled", !Boolean.FALSE.equals(raw.get("enabled")));
        e.put("write", Boolean.TRUE.equals(raw.get("write")));
        if (raw.get("env") instanceof Map<?, ?> m) {
            Map<String, String> env = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : m.entrySet()) env.put(String.valueOf(en.getKey()), String.valueOf(en.getValue()));
            e.put("env", env);
        }
        if (raw.get("cwd") != null) e.put("cwd", String.valueOf(raw.get("cwd")));
        if (raw.get("timeout") != null) e.put("timeout", raw.get("timeout"));
        return e;
    }

    private Map<String, Object> entry(String name) {
        for (Map<String, Object> raw : McpManager.load(cfg)) {
            if (name.equals(String.valueOf(raw.get("name")))) return entryOf(raw);
        }
        return null;
    }

    private List<String> connectorNames() {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> raw : McpManager.load(cfg)) {
            String n = String.valueOf(raw.get("name"));
            if (!SYSTEM.equals(n)) out.add(n);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    // ---------- 对外：启动 / 停止 / 状态 ----------

    /** 启动（或复用已在跑的）一条连接器，走完握手并刷新工具目录。 */
    public Map<String, Object> start(String name) {
        Map<String, Object> e = entry(name);
        if (e == null) return Map.of("error", "没有这条登记：" + name);
        if (SYSTEM.equals(name)) return Map.of("error", "「" + SYSTEM + "」是统一入口桥本身，不在这里托管（会让桥连自己）");
        if (!Boolean.TRUE.equals(e.get("enabled"))) return Map.of("error", "这条连接器已停用：" + name);
        synchronized (lifecycle) {
            Session s = sessions.get(name);
            if (s == null || !s.process.isAlive()) {
                if (s != null) kill(s);
                sessions.remove(name);
                try {
                    s = spawn(name, e);
                    sessions.put(name, s);
                    handshake(s);
                    failures.remove(name);
                    log.info("连接器 {} 已启动（pid={}，{} 个工具）", name, s.process.pid(), toolsRaw(s).size());
                } catch (Exception ex) {
                    if (s != null) kill(s);
                    sessions.remove(name);
                    String why = msg(ex) + sTail(s);
                    failures.put(name, new Failure(why, System.currentTimeMillis()));
                    log.warn("连接器 {} 启动失败：{}", name, why);
                    return Map.of("error", "启动失败：" + why);
                }
            } else {
                try { refreshTools(s); }
                catch (Exception ex) {
                    String why = msg(ex) + sTail(s);
                    failures.put(name, new Failure(why, System.currentTimeMillis()));
                    return Map.of("error", "已在运行，但重新读工具失败：" + why);
                }
            }
            s.lastUsed = System.currentTimeMillis();
            return Map.of("ok", true, "runtime", runtime(name));
        }
    }

    /** 停止一条连接器进程（工具目录保留，下次调用再起）。 */
    public Map<String, Object> stop(String name) {
        Session s = sessions.remove(name);
        if (s != null) kill(s);
        // 正常停止不是失败：把这条连接器上一次的失败记录也清掉，页面状态回到「未启动」
        failures.remove(name);
        return Map.of("ok", true, "runtime", runtime(name));
    }

    /** 后台预热：开机后把所有启用连接器拉起来，Agent 的 tools/list 就不用等冷启动。 */
    public void warmAsync() {
        Thread.ofVirtual().name("agenthub-connectors-warm").start(() -> {
            for (String n : connectorNames()) {
                Map<String, Object> e = entry(n);
                if (e == null || !Boolean.TRUE.equals(e.get("enabled"))) continue;
                try { start(n); } catch (Exception ex) { log.warn("连接器预热 {} 失败：{}", n, msg(ex)); }
            }
        });
    }

    /** 后台启动一条（保存后立即预热，不阻塞保存请求）。 */
    public void startAsync(String name) {
        Thread.ofVirtual().name("agenthub-connector-" + name).start(() -> {
            try { start(name); } catch (Exception ex) { log.warn("连接器 {} 后台启动失败：{}", name, msg(ex)); }
        });
    }

    /** 页面的一条卡片运行时：状态、工具（含被策略隐藏的）、最近一次调用。 */
    public Map<String, Object> runtime(String name) {
        Session s = sessions.get(name);
        Failure f = failures.get(name);
        boolean alive = s != null && s.process.isAlive();
        List<Map<String, Object>> tools = s != null ? toolsRaw(s) : catalog.getOrDefault(name, List.of());
        boolean write = Boolean.TRUE.equals(entryOfSafe(name).get("write"));
        List<Map<String, Object>> exposed = new ArrayList<>();
        int hidden = 0;
        for (Map<String, Object> t : tools) {
            boolean ro = readOnly(t);
            boolean visible = write || ro;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", String.valueOf(t.get("name")));
            one.put("description", t.get("description") == null ? "" : String.valueOf(t.get("description")));
            one.put("readOnly", ro);
            one.put("exposed", visible);
            exposed.add(one);
            if (!visible) hidden++;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", alive ? "running" : (f != null ? "error" : "stopped"));
        m.put("pid", alive ? s.process.pid() : null);
        m.put("tools", exposed);
        m.put("toolsTotal", tools.size());
        m.put("hidden", hidden);
        m.put("error", alive ? null : (f != null ? f.why() : null));
        m.put("errorAt", alive || f == null ? null : f.at());
        // 会话没了（从未启动 / 已停）就如实给 null。别写成 `alive ? s.calls : (s==null?null:s.calls)`：
        // 外层分支一边是 long 一边是 Long，条件表达式会被提成 long，s==null 时把 null 拆箱 → NPE。
        m.put("calls", s == null ? null : s.calls);
        m.put("lastTool", s == null ? null : s.lastTool);
        m.put("lastCallAt", s == null ? null : s.lastCallAt);
        m.put("lastCallOk", s == null ? null : s.lastCallOk);
        m.put("lastCallMs", s == null ? null : s.lastCallMs);
        return m;
    }

    private Map<String, Object> entryOfSafe(String name) {
        Map<String, Object> e = entry(name);
        return e == null ? Map.of() : e;
    }

    // ---------- 对外：统一入口的工具清单与调用 ----------

    /**
     * 给统一桥的工具清单。只列启用连接器；目录里没有的尝试冷启动一次（最多 10 秒）。
     * 返回 {@code {tools:[{name,description,inputSchema,annotations}]}}，名字已带连接器前缀。
     */
    public Map<String, Object> bridgeTools() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> names = connectorNames();
        int skipped = 0;
        for (String name : names) {
            Map<String, Object> e = entry(name);
            if (e == null || !Boolean.TRUE.equals(e.get("enabled"))) { skipped++; continue; }
            List<Map<String, Object>> raw = catalog.get(name);
            if (raw == null) {
                // 冷启动：桥第一次列工具时把没预热的连接器拉起来；失败就跳过并在 stderr 留痕，不带假工具
                try { start(name); raw = catalog.get(name); }
                catch (Exception ex) { log.warn("连接器 {} 冷启动失败，本次不上架它的工具：{}", name, msg(ex)); }
            }
            if (raw == null || raw.isEmpty()) continue;
            boolean write = Boolean.TRUE.equals(e.get("write"));
            int n = 0;
            for (Map<String, Object> t : raw) {
                boolean ro = readOnly(t);
                if (!write && !ro) continue;
                String ns = nsName(name, String.valueOf(t.get("name")), names);
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", ns);
                one.put("description", clipStr(t.get("description"), 1200));
                one.put("inputSchema", t.get("inputSchema") instanceof Map ? t.get("inputSchema") : Map.of("type", "object"));
                Map<String, Object> ann = new LinkedHashMap<>();
                ann.put("title", "连接器 " + name + " · " + String.valueOf(t.get("name")));
                ann.put("readOnlyHint", ro);
                one.put("annotations", ann);
                out.add(one);
                n++;
            }
            if (n > 0) log.debug("统一入口上架连接器 {} 的 {} 个工具（write={}）", name, n, write);
        }
        log.debug("统一入口工具清单：{} 个（连接器 {} 条，跳过 {} 条）", out.size(), names.size(), skipped);
        return Map.of("tools", out);
    }

    /**
     * 统一桥转发一次 tools/call。name 必须是 {@link #bridgeTools()} 里给出的前缀名。
     * 返回 {@code {result: <MCP tools/call 的 result>}}；策略拒绝/传输失败回 {@code {error}}。
     */
    public Map<String, Object> call(String nsName, Map<String, Object> args) {
        return call(nsName, args, false);
    }

    private Map<String, Object> call(String nsName, Map<String, Object> args, boolean retried) {
        if (nsName == null || nsName.isBlank()) return Map.of("error", "name 不能为空");
        List<String> names = connectorNames();
        Map<String, Object> hit = null;
        String hitConnector = null;
        String hitOriginal = null;
        for (String name : names) {
            Map<String, Object> e = entry(name);
            if (e == null || !Boolean.TRUE.equals(e.get("enabled"))) continue;
            List<Map<String, Object>> raw = catalog.get(name);
            if (raw == null) continue;
            for (Map<String, Object> t : raw) {
                if (nsName.equals(nsName(name, String.valueOf(t.get("name")), names))) {
                    hit = t; hitConnector = name; hitOriginal = String.valueOf(t.get("name"));
                    break;
                }
            }
            if (hit != null) break;
        }
        if (hit == null) {
            if (retried) return Map.of("error", "统一入口里没有这个工具：" + nsName + "（连接器可能刚被停用，让 Agent 重新列一遍工具）");
            // 目录可能还没预热：补一次启用连接器的启动，再找一遍（只在这一条请求里等）
            for (String name : names) {
                Map<String, Object> e = entry(name);
                if (e == null || !Boolean.TRUE.equals(e.get("enabled"))) continue;
                if (catalog.containsKey(name)) continue;
                try { start(name); } catch (Exception ignored) { }
            }
            return call(nsName, args, true);
        }
        boolean write = Boolean.TRUE.equals(entry(hitConnector).get("write"));
        boolean ro = readOnly(hit);
        if (!write && !ro) {
            return Map.of("error", "连接器「" + hitConnector + "」的工具 " + hitOriginal
                + " 会改外部数据，而这条连接器现在是「只读」策略。要用它请到「连接器」页给这条连接器打开「允许写工具」。");
        }
        Session s = sessions.get(hitConnector);
        if (s == null || !s.process.isAlive()) {
            Map<String, Object> r = start(hitConnector);
            if (r.containsKey("error")) return r;
            s = sessions.get(hitConnector);
            if (s == null) return Map.of("error", "连接器没起来：" + hitConnector);
        }
        long t0 = System.currentTimeMillis();
        try {
            Object result = rpc(s, "tools/call", Map.of("name", hitOriginal, "arguments", args == null ? Map.of() : args), CALL_MS);
            long ms = System.currentTimeMillis() - t0;
            s.calls++;
            s.lastTool = hitConnector + "/" + hitOriginal;
            s.lastCallAt = System.currentTimeMillis();
            s.lastCallOk = true;
            s.lastCallMs = ms;
            s.lastUsed = System.currentTimeMillis();
            log.info("连接器调用 {}/{} → ok（{}ms）", hitConnector, hitOriginal, ms);
            return Map.of("result", result == null ? Map.of() : result);
        } catch (Exception ex) {
            long ms = System.currentTimeMillis() - t0;
            s.calls++;
            s.lastTool = hitConnector + "/" + hitOriginal;
            s.lastCallAt = System.currentTimeMillis();
            s.lastCallOk = false;
            s.lastCallMs = ms;
            log.warn("连接器调用 {}/{} 失败（{}ms）：{}", hitConnector, hitOriginal, ms, msg(ex));
            return Map.of("error", msg(ex));
        }
    }

    /** 工具名：连接器前缀 + __ + 工具名，只用 MCP 客户端普遍接受的 ASCII 安全字符。 */
    static String nsName(String connector, String tool, List<String> allNames) {
        StringBuilder p = new StringBuilder();
        for (char c : connector.toCharArray()) {
            p.append(Character.isLetterOrDigit(c) && c < 128 || c == '_' || c == '-' ? c : '_');
        }
        if (p.length() == 0 || p.charAt(0) == '-') p.insert(0, 'c');
        // 前缀撞车（两个中文名清洗后一样）：按排序序号区分，重启后不变
        int idx = allNames.indexOf(connector);
        if (idx > 0) {
            int same = 0;
            for (int i = 0; i < idx; i++) if (prefixOnly(allNames.get(i)).equals(p.toString())) same++;
            if (same > 0) p.append('_').append(same + 1);
        }
        StringBuilder t = new StringBuilder();
        for (char c : tool.toCharArray()) {
            t.append(Character.isLetterOrDigit(c) && c < 128 || c == '_' || c == '-' || c == '.' ? c : '_');
        }
        return p + "__" + t;
    }

    private static String prefixOnly(String connector) {
        StringBuilder p = new StringBuilder();
        for (char c : connector.toCharArray()) {
            p.append(Character.isLetterOrDigit(c) && c < 128 || c == '_' || c == '-' ? c : '_');
        }
        if (p.length() == 0 || p.charAt(0) == '-') p.insert(0, 'c');
        return p.toString();
    }

    // ---------- 进程会话 ----------

    static final class Session {
        final String name;
        final Process process;
        final BufferedWriter stdin;
        final Map<Long, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        final AtomicLong nextId = new AtomicLong(1);
        final Object writeLock = new Object();
        final Object toolLock = new Object();
        final StringBuilder err = new StringBuilder();
        volatile List<Map<String, Object>> tools = List.of();
        /** 是不是平台自己关的（停止 / 删除 / 空闲回收 / 应用退出）。自关不算「启动失败」：
         *  stdout 通道收尾时不再往 failures 里记一笔，否则下一次 runtime 会把「正常停止」显示成「启动失败」。 */
        volatile boolean closed;
        volatile long lastUsed = System.currentTimeMillis();
        volatile long calls;
        volatile String lastTool;
        volatile long lastCallAt;
        volatile Boolean lastCallOk;
        volatile long lastCallMs;

        Session(String name, Process process, BufferedWriter stdin) {
            this.name = name;
            this.process = process;
            this.stdin = stdin;
        }
    }

    private record Failure(String why, long at) { }

    private Session spawn(String name, Map<String, Object> e) throws IOException {
        List<String> argv = new ArrayList<>();
        argv.add(String.valueOf(e.get("command")));
        if (e.get("args") instanceof List<?> l) for (Object a : l) argv.add(String.valueOf(a));
        ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(false);
        if (e.get("env") instanceof Map<?, ?> m) {
            Map<String, String> env = pb.environment();
            for (Map.Entry<?, ?> en : m.entrySet()) env.put(String.valueOf(en.getKey()), String.valueOf(en.getValue()));
        }
        if (e.get("cwd") instanceof String cwd && !cwd.isBlank()) pb.directory(new java.io.File(cwd));
        Process p = pb.start();
        Session s = new Session(name, p,
            new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8)));
        Thread.ofVirtual().name("conn-" + name + "-out").start(() -> pump(s));
        Thread.ofVirtual().name("conn-" + name + "-err").start(() -> drainErr(s));
        return s;
    }

    private void pump(Session s) {
        String why;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(s.process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                Map<String, Object> m = parse(line);
                if (m == null) continue;
                Object id = m.get("id");
                if (id instanceof Number n) {
                    CompletableFuture<Map<String, Object>> f = s.pending.remove(n.longValue());
                    if (f != null) f.complete(m);
                } else if ("notifications/tools/list_changed".equals(m.get("method"))) {
                    Thread.ofVirtual().start(() -> {
                        try { refreshTools(s); } catch (Exception ignored) { }
                    });
                }
            }
            why = s.process.isAlive() ? "stdout 断了" : "进程退出（exit " + exitOf(s.process) + "）";
        } catch (Exception ex) {
            why = "读取 stdout 失败：" + msg(ex);
        }
        for (CompletableFuture<Map<String, Object>> f : s.pending.values()) {
            f.completeExceptionally(new IOException(why));
        }
        s.pending.clear();
        sessions.remove(s.name, s);
        if (!s.closed && !s.process.isAlive()) failures.put(s.name, new Failure(why + sTail(s), System.currentTimeMillis()));
        log.debug("连接器 {} 输出通道结束：{}", s.name, why);
    }

    private void drainErr(Session s) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(s.process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                synchronized (s.err) {
                    s.err.append(line).append('\n');
                    if (s.err.length() > ERR_TAIL) s.err.delete(0, s.err.length() - ERR_TAIL);
                }
            }
        } catch (Exception ignored) { }
    }

    private void handshake(Session s) throws Exception {
        Object init = rpc(s, "initialize", Map.of(
            "protocolVersion", "2025-06-18",
            "capabilities", Map.of(),
            "clientInfo", Map.of("name", "agenthub-hub", "version", "1")), INIT_MS);
        if (!(init instanceof Map)) throw new IOException("initialize 返回不是对象");
        notify(s, "notifications/initialized", Map.of());
        refreshTools(s);
    }

    private void refreshTools(Session s) throws Exception {
        Object res = rpc(s, "tools/list", Map.of(), LIST_MS);
        List<Map<String, Object>> tools = new ArrayList<>();
        if (res instanceof Map<?, ?> m && m.get("tools") instanceof List<?> l) {
            for (Object x : l) {
                if (x instanceof Map<?, ?> tm && tm.get("name") != null) tools.add(new LinkedHashMap<>((Map<String, Object>) tm));
            }
        }
        synchronized (s.toolLock) { s.tools = tools; }
        catalog.put(s.name, tools);
        failures.remove(s.name);
    }

    private List<Map<String, Object>> toolsRaw(Session s) {
        synchronized (s.toolLock) { return s.tools; }
    }

    private Object rpc(Session s, String method, Map<String, Object> params, long timeoutMs) throws Exception {
        long id = s.nextId.getAndIncrement();
        CompletableFuture<Map<String, Object>> f = new CompletableFuture<>();
        s.pending.put(id, f);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("method", method);
        msg.put("params", params == null ? Map.of() : params);
        write(s, msg);
        Map<String, Object> resp;
        try {
            resp = f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            s.pending.remove(id);
            throw new IOException(method + " " + (timeoutMs / 1000) + " 秒内没有回应");
        } catch (ExecutionException ee) {
            throw new IOException(msg(ee.getCause()));
        }
        Object err = resp.get("error");
        if (err instanceof Map<?, ?> em) {
            String text = em.get("message") == null ? String.valueOf(em) : String.valueOf(em.get("message"));
            throw new IOException(method + " 被连接器拒绝：" + text);
        }
        return resp.get("result");
    }

    private void notify(Session s, String method, Map<String, Object> params) throws IOException {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params == null ? Map.of() : params);
        write(s, msg);
    }

    private void write(Session s, Map<String, Object> msg) throws IOException {
        String line;
        try { line = OM.writeValueAsString(msg); }
        catch (Exception e) { throw new IOException("拼 JSON 失败：" + msg(e)); }
        synchronized (s.writeLock) {
            s.stdin.write(line);
            s.stdin.newLine();
            s.stdin.flush();
        }
    }

    private void reapIdle() {
        long now = System.currentTimeMillis();
        for (Session s : sessions.values()) {
            if (now - s.lastUsed < IDLE_MS) continue;
            int pending;
            synchronized (s.writeLock) { pending = s.pending.size(); }
            if (pending > 0) continue;
            sessions.remove(s.name, s);
            kill(s);
            log.info("连接器 {} 空闲 {} 分钟，已回收进程（工具目录保留，下次调用再起）", s.name, IDLE_MS / 60000);
        }
    }

    private void kill(Session s) {
        s.closed = true;
        try { s.stdin.close(); } catch (Exception ignored) { }
        try {
            s.process.descendants().forEach(ProcessHandle::destroyForcibly);
            s.process.destroyForcibly();
        } catch (Exception ignored) { }
        for (CompletableFuture<Map<String, Object>> f : s.pending.values()) {
            f.completeExceptionally(new IOException("连接器已停止"));
        }
        s.pending.clear();
    }

    /** 应用停止时收掉整棵进程树（Bean destroyMethod）。 */
    public void stopAll() {
        janitor.shutdownNow();
        for (Session s : new ArrayList<>(sessions.values())) {
            sessions.remove(s.name);
            kill(s);
        }
        log.info("连接器宿主已停止（registry={}）", cfg.root.resolve("config/mcp-servers.yaml"));
    }

    // ---------- 连接器市场（内置目录 + 本机发现） ----------

    /** 目录文件：一行一个可一键接入的 stdio MCP server。人可以直接改，页面点刷新就生效。 */
    public static final String CATALOG_FILE = "config/connector-catalog.yaml";
    /** 应用市场文件：只列还没接进来的 SaaS 应用与对接步骤，不启动任何东西。 */
    public static final String MARKET_FILE = "config/connector-market.yaml";

    /**
     * 市场页要的两摞东西：
     * <ul>
     * <li>{@code presets}：目录里写好的连接器（命令/参数预填，点 + 即登记并启动）；</li>
     * <li>{@code local}：本机 Claude Code / Qoder CLI / ZCode 配置里已有的 stdio server，
     *     点 + 原样搬进平台托管。env 的值<b>一律不出平台</b>——只报有几个键，
     *     真正的值在 add-local 里由服务端从配置文件读出来直接落登记表。</li>
     * </ul>
     * 远程（http/sse）MCP 不在这里冒充：本版网关只托管本机 stdio 进程，个数如实报在 skippedRemote。
     */
    public Map<String, Object> market() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("presets", presets());
        Map<String, Object> local = localServers();
        out.put("local", local.get("servers"));
        out.put("skippedRemote", local.get("skippedRemote"));
        out.put("pending", pending());
        out.put("catalogFile", CATALOG_FILE);
        out.put("marketFile", MARKET_FILE);
        return out;
    }

    /** 一键添加目录里的一条：命令/参数原样，env 取目录里写的（通常只有键、值是空的等用户补）。 */
    public synchronized Map<String, Object> addPreset(String name) {
        Map<String, Object> raw = catalogRaw(name);
        if (raw == null) return Map.of("error", "目录里没有这条：" + name);
        String command = str(raw.get("command")).strip();
        if (command.isBlank()) return Map.of("error", "目录里这条没写启动命令：" + name);
        if (registryHas(name)) return Map.of("error", "已有同名登记：" + name);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.put("command", token(command));
        List<String> args = new ArrayList<>();
        if (raw.get("args") instanceof List<?> l) for (Object a : l) args.add(token(String.valueOf(a)));
        fields.put("args", args);
        fields.put("note", str(raw.get("desc")).isBlank() ? "连接器市场" : str(raw.get("desc")));
        fields.put("enabled", true);
        fields.put("write", false);
        if (raw.get("env") instanceof Map<?, ?> em && !em.isEmpty()) {
            Map<String, String> env = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : em.entrySet()) env.put(String.valueOf(en.getKey()), String.valueOf(en.getValue()));
            fields.put("env", env);
        }
        if (!str(raw.get("cwd")).isBlank()) fields.put("cwd", token(str(raw.get("cwd"))));
        Map<String, Object> r = McpManager.saveRaw(cfg, null, fields);
        if (r.containsKey("error")) return r;
        startAsync(name);
        log.info("连接器市场：一键添加 {}（{}）", name, command);
        return Map.of("ok", true, "runtime", runtime(name));
    }

    /**
     * 把本机某家 CLI 配置里的一条 stdio server 原样搬进平台：命令、参数、env（含凭据）都按配置抄，
     * 启用、只读策略。同名已登记就拒绝，让用户先决定是覆盖还是改名。
     */
    public synchronized Map<String, Object> addLocal(String sourceId, String name) {
        LocalSource src = localSources().stream().filter(s -> s.id().equals(sourceId)).findFirst().orElse(null);
        if (src == null) return Map.of("error", "不认识的本机来源：" + sourceId);
        JsonNode root;
        try { root = OM.readTree(src.file().toFile()); }
        catch (Exception e) { return Map.of("error", "读不到 " + src.file() + "：" + msg(e)); }
        JsonNode map = nodeAt(root, src.path());
        JsonNode v = map == null ? null : map.get(name);
        if (v == null || !v.isObject()) return Map.of("error", "配置文件里已经没有这条：" + name);
        String type = v.path("type").asText("stdio");
        if (!"stdio".equalsIgnoreCase(type)) return Map.of("error", "这条是 " + type + " 远程 MCP，本版网关只托管本机 stdio 进程");
        String command = v.path("command").asText("");
        if (command.isBlank()) return Map.of("error", "这条没有 command");
        String regName = registryName(name);
        if (registryHas(regName)) return Map.of("error", "已有同名登记：" + regName + "（先删掉旧的或改个名再搬）");
        List<String> args = new ArrayList<>();
        if (v.path("args").isArray()) for (JsonNode a : v.path("args")) args.add(a.asText());
        Map<String, String> env = new LinkedHashMap<>();
        JsonNode envNode = v.path("env");
        if (envNode.isObject()) envNode.fields().forEachRemaining(en -> env.put(en.getKey(), en.getValue().asText()));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", regName);
        fields.put("command", command);
        fields.put("args", args);
        if (!env.isEmpty()) fields.put("env", env);
        fields.put("note", "本机发现：来自 " + src.label() + " 的 mcpServers");
        fields.put("enabled", true);
        fields.put("write", false);
        Map<String, Object> r = McpManager.saveRaw(cfg, null, fields);
        if (r.containsKey("error")) return r;
        startAsync(regName);
        log.info("连接器市场：从 {} 搬入 {}（env {} 项）", src.label(), regName, env.size());
        return Map.of("ok", true, "runtime", runtime(regName));
    }

    private boolean registryHas(String name) {
        for (Map<String, Object> raw : McpManager.load(cfg)) {
            if (name.equals(String.valueOf(raw.get("name")))) return true;
        }
        return false;
    }

    /** 目录里的一条原样（不脱敏，这个只给服务端自己的 addPreset 用）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> catalogRaw(String name) {
        Path f = cfg.root.resolve(CATALOG_FILE);
        if (!Files.isRegularFile(f)) return null;
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map<?, ?> m) || !(m.get("connectors") instanceof List<?> l)) return null;
            for (Object x : l) {
                if (x instanceof Map<?, ?> e && name.equals(str(e.get("name")).strip())) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> en : e.entrySet()) out.put(String.valueOf(en.getKey()), en.getValue());
                    return out;
                }
            }
        } catch (Exception ex) {
            log.warn("连接器目录 {} 解析失败：{}", f, ex.toString());
        }
        return null;
    }

    /** 目录给界面看的形状：不出 env 的值，只说有几个键、要不要先配置。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> presets() {
        Path f = cfg.root.resolve(CATALOG_FILE);
        if (!Files.isRegularFile(f)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map<?, ?> m) || !(m.get("connectors") instanceof List<?> l)) return List.of();
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> e)) continue;
                String name = str(e.get("name")).strip();
                String command = str(e.get("command")).strip();
                // 没写启动命令的目录条目摆出来只会点一下失败，干脆不上架。
                if (name.isBlank() || command.isBlank()) continue;
                List<String> args = new ArrayList<>();
                if (e.get("args") instanceof List<?> al) for (Object a : al) args.add(String.valueOf(a));
                List<String> envKeys = new ArrayList<>();
                if (e.get("env") instanceof Map<?, ?> em) for (Object k : em.keySet()) envKeys.add(String.valueOf(k));
                List<String> tags = new ArrayList<>();
                if (e.get("tags") instanceof List<?> tl) for (Object t : tl) tags.add(String.valueOf(t));
                String title = str(e.get("title")).isBlank() ? name : str(e.get("title"));
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("key", "preset:" + name);
                one.put("kind", "preset");
                one.put("name", name);
                one.put("regName", name);
                one.put("title", title);
                one.put("desc", str(e.get("desc")));
                one.put("icon", str(e.get("icon")).isBlank() ? iconOf(title) : str(e.get("icon")));
                one.put("color", str(e.get("color")).isBlank() ? colorOf(name) : str(e.get("color")));
                one.put("command", command);
                one.put("args", args);
                one.put("envKeys", envKeys);
                one.put("needsSetup", !envKeys.isEmpty());
                one.put("tags", tags);
                out.add(one);
            }
        } catch (Exception ex) {
            log.warn("连接器目录 {} 解析失败（市场先空着）：{}", f, ex.toString());
            return List.of();
        }
        return out;
    }

    /**
     * 应用连接器市场：只读 {@code config/connector-market.yaml}，把每条 SaaS 应用的对接步骤摆出来。
     * 不启动进程、不碰外部网络。已登记 / 本机 CLI 里已配的会标出来，前端据此显示「已接入 / 本机已配置」。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pending() {
        Path f = cfg.root.resolve(MARKET_FILE);
        if (!Files.isRegularFile(f)) return List.of();
        List<Map<String, Object>> regs = McpManager.load(cfg);
        Map<String, Object> lv = localServers();
        List<Map<String, Object>> locals = (List<Map<String, Object>>) lv.get("servers");
        List<Map<String, Object>> out = new ArrayList<>();
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map<?, ?> m) || !(m.get("apps") instanceof List<?> l)) return List.of();
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> e)) continue;
                String name = str(e.get("name")).strip();
                if (name.isBlank()) continue;
                String hitReg = null, hitLocal = null, hitSource = null;
                for (String t : strs(e.get("match"))) {
                    String needle = t.toLowerCase(java.util.Locale.ROOT);
                    if (needle.isBlank()) continue;
                    for (Map<String, Object> raw : regs) {
                        String rn = str(raw.get("name"));
                        if (rn.equalsIgnoreCase(t) || matchText(raw).contains(needle)) {
                            hitReg = rn;
                            break;
                        }
                    }
                    if (hitReg != null) break;
                    for (Map<String, Object> lo : locals) {
                        String ln = str(lo.get("name"));
                        if (ln.equalsIgnoreCase(t) || matchText(lo).contains(needle)) {
                            hitLocal = str(lo.get("regName"));
                            hitSource = str(lo.get("sourceId"));
                            break;
                        }
                    }
                    if (hitLocal != null) break;
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("key", "app:" + name);
                one.put("name", name);
                one.put("title", str(e.get("title")).isBlank() ? name : str(e.get("title")));
                one.put("vendor", str(e.get("vendor")));
                one.put("category", str(e.get("category")).isBlank() ? "其他" : str(e.get("category")));
                one.put("desc", str(e.get("desc")));
                one.put("icon", str(e.get("icon")).isBlank() ? iconOf(name) : str(e.get("icon")));
                one.put("color", str(e.get("color")).isBlank() ? colorOf(name) : str(e.get("color")));
                one.put("auth", str(e.get("auth")));
                one.put("transport", str(e.get("transport")).isBlank() ? "stdio" : str(e.get("transport")));
                one.put("status", str(e.get("status")).isBlank() ? "remote" : str(e.get("status")));
                one.put("docs", str(e.get("docs")));
                one.put("command", str(e.get("command")));
                one.put("args", strs(e.get("args")));
                one.put("envKeys", strs(e.get("envKeys")));
                one.put("steps", strs(e.get("steps")));
                one.put("scopes", strs(e.get("scopes")));
                one.put("integrated", hitReg != null);
                one.put("integratedName", hitReg == null ? "" : hitReg);
                one.put("localName", hitLocal == null ? "" : hitLocal);
                one.put("localSource", hitSource == null ? "" : hitSource);
                out.add(one);
            }
        } catch (Exception ex) {
            log.warn("应用市场 {} 解析失败（这一区先空着）：{}", f, ex.toString());
            return List.of();
        }
        return out;
    }

    private static List<String> strs(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) for (Object x : l) out.add(String.valueOf(x));
        else if (v != null && !str(v).isBlank()) out.add(str(v));
        return out;
    }

    /**
     * 判断「这条应用是不是已经接过」时用的文本：名字 + 启动命令 + 参数，但参数里带 URL 的整段丢掉。
     * 否则本机 serena 的 {@code --from git+https://github.com/oraios/serena} 会让 GitHub 那张卡假装已配置。
     */
    private static String matchText(Map<String, Object> raw) {
        StringBuilder sb = new StringBuilder(str(raw.get("name"))).append(' ').append(str(raw.get("command")));
        if (raw.get("args") instanceof List<?> l) {
            for (Object a : l) {
                String s = String.valueOf(a);
                if (!s.contains("://")) sb.append(' ').append(s);
            }
        }
        return sb.toString().toLowerCase(java.util.Locale.ROOT);
    }

    private record LocalSource(String id, String label, Path file, String path) { }

    private static List<LocalSource> localSources() {
        Path home = Path.of(System.getProperty("user.home", "."));
        return List.of(
            new LocalSource("claude", "Claude Code", home.resolve(".claude.json"), "mcpServers"),
            new LocalSource("qoder", "Qoder CLI", home.resolve(".qoder/mcp.json"), "mcpServers"),
            new LocalSource("zcode", "ZCode", home.resolve(".zcode/cli/config.json"), "mcp.servers"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> localServers() {
        List<Map<String, Object>> servers = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        int skippedRemote = 0;
        for (LocalSource src : localSources()) {
            if (!Files.isRegularFile(src.file())) continue;
            JsonNode root;
            try { root = OM.readTree(src.file().toFile()); }
            catch (Exception e) { log.debug("本机 MCP 配置 {} 读不出来：{}", src.file(), msg(e)); continue; }
            JsonNode map = nodeAt(root, src.path());
            if (map == null || !map.isObject()) continue;
            Iterator<Map.Entry<String, JsonNode>> it = map.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> en = it.next();
                String rawName = en.getKey();
                JsonNode v = en.getValue();
                if (!v.isObject()) continue;
                String type = v.path("type").asText("stdio");
                if (!"stdio".equalsIgnoreCase(type)) { skippedRemote++; continue; }
                if (v.path("command").asText("").isBlank()) continue;
                if (SYSTEM.equals(rawName)) continue;   // 平台自己的桥，不是可搬的连接器
                String regName = registryName(rawName);
                Integer prev = seen.get(regName);
                if (prev != null) {
                    // 多家 CLI 配了同一条：只摆一张卡，来源列全
                    Object srcs = servers.get(prev).get("sources");
                    if (srcs instanceof List<?> l0 && !l0.contains(src.label())) {
                        List<Object> merged = new ArrayList<>(l0);
                        merged.add(src.label());
                        servers.get(prev).put("sources", merged);
                    }
                    continue;
                }
                List<String> args = new ArrayList<>();
                if (v.path("args").isArray()) for (JsonNode a : v.path("args")) args.add(a.asText());
                List<String> envKeys = new ArrayList<>();
                JsonNode env = v.path("env");
                if (env.isObject()) env.fields().forEachRemaining(e2 -> envKeys.add(e2.getKey()));
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("key", "local:" + src.id() + ":" + rawName);
                one.put("kind", "local");
                one.put("sourceId", src.id());
                one.put("source", src.label());
                one.put("sources", new ArrayList<>(List.of(src.label())));
                one.put("name", rawName);
                one.put("regName", regName);
                one.put("title", rawName);
                one.put("desc", "本机 " + src.label() + " 里已配置的 MCP server，命令原样搬进平台托管。");
                one.put("icon", iconOf(rawName));
                one.put("color", colorOf(rawName));
                one.put("command", v.path("command").asText());
                one.put("args", args);
                one.put("envKeys", envKeys);
                one.put("needsSetup", false);
                one.put("tags", List.of("本机发现", src.label()));
                seen.put(regName, servers.size());
                servers.add(one);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("servers", servers);
        out.put("skippedRemote", skippedRemote);
        return out;
    }

    private static JsonNode nodeAt(JsonNode root, String dotted) {
        JsonNode cur = root;
        for (String part : dotted.split("\\.")) {
            if (cur == null || !cur.isObject()) return null;
            cur = cur.get(part);
        }
        return cur;
    }

    /** 登记表里的键只认字母/数字/_-./中文；本机配置里像 upstash/context7 这种名字换成下划线。 */
    private static String registryName(String raw) {
        String t = raw == null ? "" : raw.strip().replaceAll("[^A-Za-z0-9_\\-.\\u4e00-\\u9fa5]", "_");
        if (t.isBlank()) t = "connector";
        return t.length() > 60 ? t.substring(0, 60) : t;
    }

    /** 目录里支持的占位：{root}=运行根，{home}=用户目录。只在这两种，不解释执行任何东西。 */
    private String token(String s) {
        return s.replace("{root}", cfg.root.toString()).replace("{home}", System.getProperty("user.home", ""));
    }

    private static String str(Object v) { return v == null ? "" : String.valueOf(v); }

    private static String iconOf(String s) {
        String t = s == null ? "" : s.strip();
        return t.isEmpty() ? "?" : t.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
    }

    private static final String[] PALETTE = {
        "#3b82f6", "#8b5cf6", "#10b981", "#f59e0b", "#ef4444", "#06b6d4", "#ec4899", "#6366f1"
    };

    private static String colorOf(String s) {
        int h = Math.abs(String.valueOf(s).hashCode());
        return PALETTE[h % PALETTE.length];
    }

    // ---------- 小工具 ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String line) {
        String t = line == null ? "" : line.strip();
        if (!t.startsWith("{")) return null;
        try { return OM.readValue(t, LinkedHashMap.class); } catch (Exception e) { return null; }
    }

    private static boolean readOnly(Map<String, Object> tool) {
        Object a = tool.get("annotations");
        return a instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("readOnlyHint"));
    }

    private static String msg(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    private String sTail(Session s) {
        if (s == null) return "";
        String t;
        synchronized (s.err) { t = s.err.toString().strip(); }
        return t.isEmpty() ? "" : " · stderr: " + clipStr(t.replace('\n', ' '), 200);
    }

    private static String clipStr(Object v, int max) {
        String t = v == null ? "" : String.valueOf(v).strip();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    private static int exitOf(Process p) {
        try { return p.exitValue(); } catch (Exception e) { return -1; }
    }
}
