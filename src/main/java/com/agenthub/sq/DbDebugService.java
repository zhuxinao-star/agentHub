package com.agenthub.sq;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 存储过程／函数调试（第 95 轮）。
 *
 * <p>两档能力，按库如实分开说，绝不拿「跟踪」冒充「单步」：
 * <ul>
 *   <li><b>单步</b>：只对 Oracle／达梦。走服务端 {@code DBMS_DEBUG}（Probe）的双会话协议——
 *       一条目标会话执行过程，另一条调试会话 ATTACH 上去，SYNCHRONIZE／CONTINUE 到行事件，
 *       可设断点、单步、步入、跳出。库里没这个包、没给权限、对象没带调试信息，就照实回原因。</li>
 *   <li><b>跟踪</b>：六种库都有。真调用一次，抓 DBMS_OUTPUT（Oracle／达梦）、
 *       SHOW WARNINGS／驱动 warning（MySQL 系／openGauss）和结果集；调用后回滚。</li>
 * </ul>
 *
 * <p>会话生命周期：目标会话与调试会话都在内存里登记 token，跑完保留结果 10 分钟；30 分钟无操作回收。
 * 关对话框时前端会显式 stop；stop 在「暂停」时发 abort_execution，在「运行中」时直接 abort 目标连接。
 * 这里只读数据字典＋执行用户自己点的那一个对象，不往库里装包、不改结构。
 */
public class DbDebugService {

    private static final Logger LOG = LoggerFactory.getLogger(DbDebugService.class);

    /** 调试会话上限：一次网页会话不会同时开几十个；到了上限就把最老的那条收掉。 */
    private static final int MAX_SESSIONS = 8;
    /** 结果在内存里留这么久（关掉对话框也还能回来看一眼） */
    private static final long KEEP_DONE_MS = TimeUnit.MINUTES.toMillis(10);
    /** 多久没碰就整条收掉（含跑飞了没人管的） */
    private static final long IDLE_MS = TimeUnit.MINUTES.toMillis(30);
    /** 调试时目标过程的超时：调试要人点，不能按 10 秒掐 */
    private static final int DEBUG_TARGET_TIMEOUT_SEC = 1800;
    /** 跟踪执行的上限 */
    private static final int TRACE_TIMEOUT_SEC = 600;
    private static final int TRACE_ROWS = 500;

    // ---- DBMS_DEBUG 常量（Oracle 官方包规范；达梦同源）
    private static final int NS_PKG_BODY = 2;
    private static final int NS_TOPLEVEL = 1;
    private static final int INFO_STACK = 2;
    private static final int INFO_BREAKPOINT = 4;
    private static final int INFO_LINE = 8;
    private static final int INFO_ALL = INFO_STACK | INFO_BREAKPOINT | INFO_LINE;
    private static final int FLAG_STEP_OVER = 32;     // break_next_line
    private static final int FLAG_STEP_INTO = 12;     // break_any_call
    private static final int FLAG_STEP_OUT = 512;     // break_any_return
    private static final int FLAG_ABORT = 8192;       // abort_execution

    private final SqJdbc jdbc;
    private final CryptoService crypto;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public DbDebugService(SqJdbc jdbc, CryptoService crypto) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        Thread.ofVirtual().name("dbg-sweeper").start(this::sweepLoop);
    }

    // ---------------------------------------------------------------- 能力的唯一出口

    /** 一条数据源的连接四件事：地址、账号、口令、库型。 */
    private record Env(String url, String user, String pass, String dbType) { }

    /** 取数据源；取不到返回 null 并把原因写进 out（与 SourceLocator 同一套写法，不另造错误格式）。 */
    private Env envOf(long envId, Map<String, Object> out) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "环境 #" + envId + " 不存在，没连库");
            return null;
        }
        String dbUrl = (String) row.get("db_url");
        String dbType = canonical(SqlConsoleService.dbTypeOf(row));
        out.put("dbType", dbType);
        if (dbUrl == null || dbUrl.isBlank()) {
            out.put("ok", false);
            out.put("error", "这条数据源没配 db_url：不知道连谁，调试发不出去");
            return null;
        }
        return new Env(dbUrl, (String) row.get("db_user"),
                crypto.decrypt((String) row.get("db_password_enc")), dbType);
    }

    /** 库型只留一套写法：达梦两个名字合成 dm，其余照 SqlConsoleService 的原名。 */
    private static String canonical(String t) {
        String s = t == null ? "" : t.trim().toLowerCase(Locale.ROOT);
        return "dameng".equals(s) ? "dm" : s;
    }

    static String engineName(String t) {
        return switch (t == null ? "" : t) {
            case "oracle" -> "Oracle";
            case "dm" -> "达梦 DM";
            case "mysql" -> "MySQL";
            case "tidb" -> "TDSQL / TiDB（MySQL 协议）";
            case "gauss-mysql" -> "GaussDB(for MySQL)";
            case "opengauss" -> "openGauss / GaussDB";
            case "sqlserver" -> "SQL Server";
            default -> t == null || t.isBlank() ? "库类型未识别" : t;
        };
    }

    private static boolean stepEngine(String t) {
        return "oracle".equals(t) || "dm".equals(t);
    }

    private static String traceChannel(String t) {
        return switch (t == null ? "" : t) {
            case "oracle", "dm" -> "DBMS_OUTPUT + 驱动 warning";
            case "mysql", "tidb", "gauss-mysql" -> "SHOW WARNINGS + 驱动 warning";
            case "opengauss" -> "驱动 warning（PostgreSQL NOTICE）";
            default -> "驱动 warning";
        };
    }

    /**
     * 能力探测：单步这一档当场试一把 INITIALIZE＋PROBE_VERSION（不执行任何用户对象）；
     * 失败就把库的原话带回来——没装包／没权限／驱动不认，三种原因界面都能照读。
     */
    public Map<String, Object> caps(long envId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        Env e = envOf(envId, out);
        if (e == null) return out;
        out.put("engine", engineName(e.dbType));
        Map<String, Object> step = new LinkedHashMap<>();
        if (!stepEngine(e.dbType)) {
            step.put("ok", false);
            step.put("reason", "这家库的服务端没有 DBMS_DEBUG 这类单步协议，本版不假造单步；"
                    + "可以走【跟踪执行】真跑一次，抓结果与告警。");
        } else {
            try (Connection c = DriverManager.getConnection(e.url, e.user, e.pass)) {
                String sid = initialize(c);
                String version = "";
                try { version = probeVersion(c); } catch (SQLException ignore) { /* 版本读不到不影响能不能调 */ }
                try { debugOff(c); } catch (SQLException ignore) { }
                step.put("ok", true);
                step.put("debugId", sid == null ? "" : "已分配");
                step.put("version", version);
                step.put("how", "DBMS_DEBUG（目标会话＋调试会话，两连接）");
            } catch (SQLException ex) {
                step.put("ok", false);
                step.put("reason", stepReason(e.dbType, ex));
            } catch (RuntimeException ex) {
                step.put("ok", false);
                step.put("reason", "单步通道没起来：" + firstLine(ex));
            }
        }
        out.put("step", step);
        Map<String, Object> vars = new LinkedHashMap<>();
        boolean orc = "oracle".equals(e.dbType);
        vars.put("ok", orc);
        vars.put("reason", orc ? "" : "变量读取只接了 Oracle 的 DBMS_DEBUG.GET_VALUE；"
                + ("dm".equals(e.dbType) ? "实测达梦这个包里没有 GET_VALUE／SET_VALUE。" : "这家库没有调试变量接口。"));
        out.put("variables", vars);
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("ok", true);
        trace.put("channel", traceChannel(e.dbType));
        trace.put("note", stepEngine(e.dbType)
                ? "跟踪执行会真调用一次并抓 DBMS_OUTPUT；不设断点、不暂停。"
                : "跟踪执行会真调用一次，抓驱动告警与结果；调用后回滚（过程内部自己 COMMIT 的挡不住）。");
        out.put("trace", trace);
        out.put("limits", List.of(
                "单步按行暂停；断点只认源码里的行号",
                "一次调试最长 30 分钟无操作自动回收",
                "跟踪执行最多回 " + TRACE_ROWS + " 行；出参游标最多回 100 行",
                "调用后回滚；对象内部的 COMMIT 平台挡不住"));
        return out;
    }

    private static String stepReason(String dbType, SQLException ex) {
        // 这一处要的是「库的原话」，不能像 toast 那样只留第一行（达梦的说明常在换行后面，截掉只剩半句）
        String msg = chainFull(ex);
        if (msg.length() > 400) msg = msg.substring(0, 400) + "…";
        String lower = msg.toLowerCase(Locale.ROOT);
        String hint;
        if (lower.contains("dbms_debug") && (lower.contains("无效") || lower.contains("不存在")
                || lower.contains("does not exist") || lower.contains("invalid identifier") || lower.contains("未找到"))) {
            hint = "库里没有 DBMS_DEBUG 包（达梦默认不装；Oracle 一般自带）。这一档不替你往库里装包。";
        } else if (lower.contains("ora-01031") || lower.contains("权限") || lower.contains("privilege")) {
            hint = "账号没有调试权限：Oracle 需要 DEBUG CONNECT SESSION 与 DEBUG ANY PROCEDURE（或对象上的 DEBUG）。";
        } else if (lower.contains("ora-0131") || lower.contains("debug connect session")) {
            hint = "账号缺 DEBUG CONNECT SESSION 权限，需要 DBA 授予后重连。";
        } else {
            hint = "以库的原话为准（没有往库里装包、也没改任何结构）。";
        }
        return engineName(dbType) + " 单步没起来：" + msg + " —— " + hint;
    }

    // ---------------------------------------------------------------- 源码（断点要行号）

    /**
     * 断点用的源码：Oracle／达梦读 ALL_SOURCE；包里的子程序读整个包体（断点行就是包体行号）。
     *
     * <p>{@code frame=true} 是另一档：栈上某一帧（RUNTIME_INFO 的 Program.Owner／Name）所在的那一段。
     * 运行中步入别的函数／包时，Program.Name 是那一段自己的单元名、Line# 是那一段自己的行号，
     * 不能拿它往正在显示的这份源码上画（否则包体第 6 行会被标成函数第 6 行——用户看到的「乱跳」）。
     */
    public Map<String, Object> source(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        long envId = lng(body.get("envId"), -1);
        Env e = envOf(envId, out);
        if (e == null) return out;
        boolean frame = Boolean.TRUE.equals(body.get("frame")) || "true".equalsIgnoreCase(str(body.get("frame")));
        String rawOwner = str(body.get("owner")).trim();
        String rawName = str(body.get("name")).trim();
        String owner = ident(body.get("owner"));
        String pkg = ident(body.get("pkg"));
        String name = ident(body.get("name"));
        String kind = ident(body.get("kind"));
        if (frame && name == null && !rawName.isEmpty()
                && rawName.length() <= 200 && rawName.indexOf('\n') < 0 && rawName.indexOf('\r') < 0) {
            // 帧名是库自己报回来的（引用过的标识符可能带小写／空格），按原样作参数绑定查，不拼 SQL
            name = rawName;
        }
        if (name == null) {
            out.put("ok", false);
            out.put("error", "对象名不合规格，没查库");
            return out;
        }
        if (!stepEngine(e.dbType)) {
            out.put("ok", false);
            out.put("error", "源码面板只给能单步的 Oracle／达梦；这家走跟踪执行，不看源码行号。");
            return out;
        }
        String srcName = pkg != null ? pkg : name;
        String srcType = pkg != null ? "PACKAGE BODY" : ("FUNCTION".equals(kind) ? "FUNCTION" : "PROCEDURE");
        String sql = "SELECT LINE, TEXT FROM ALL_SOURCE WHERE OWNER = ? AND NAME = ? AND TYPE = ? ORDER BY LINE";
        try (Connection c = DriverManager.getConnection(e.url, e.user, e.pass)) {
            String own = owner == null || owner.isBlank() ? e.user.toUpperCase(Locale.ROOT) : owner;
            if (frame) return frameSource(c, out, rawOwner, rawName, name, e.user);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, own);
                ps.setString(2, srcName);
                ps.setString(3, srcType);
                ps.setQueryTimeout(10);
                List<Map<String, Object>> lines = new ArrayList<>();
                boolean noLineNo = false;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Object no = rs.getObject(1);
                        String text = rs.getString(2);
                        if (text == null) text = "";
                        if (no instanceof Number n) {
                            Map<String, Object> l = new LinkedHashMap<>();
                            l.put("line", n.intValue());
                            l.put("text", text);
                            lines.add(l);
                        } else {
                            noLineNo = true;
                            // 达梦 ALL_SOURCE 实测把整段原文挤在一行、LINE 列回空：按原文里的换行顺序编号，
                            // 并把这件事明说——编号可能与编译器行号对不上，界面上不能装作是库给的行号。
                            String[] parts = text.split("\\r?\\n", -1);
                            for (int i = 0; i < parts.length; i++) {
                                Map<String, Object> l = new LinkedHashMap<>();
                                l.put("line", i + 1);
                                l.put("text", parts[i]);
                                lines.add(l);
                            }
                        }
                    }
                }
                out.put("owner", own);
                out.put("pkg", pkg);
                out.put("name", name);
                out.put("sourceName", srcName);
                out.put("sourceType", srcType);
                out.put("namespace", pkg != null ? NS_PKG_BODY : NS_TOPLEVEL);
                out.put("lines", lines);
                out.put("lineCount", lines.size());
                if (lines.isEmpty()) {
                    out.put("ok", false);
                    out.put("error", "ALL_SOURCE 里没读到 " + (owner == null ? "" : owner + ".")
                            + srcName + " 的 " + srcType + " 原文——没有行号就设不了断点");
                } else if (noLineNo) {
                    out.put("lineNote", "库里没给行号（达梦把原文放在一行里），上面是按原文换行顺序编的号；"
                            + "断点行可能和运行时行号对不上，以单步停下的实际行为准");
                }
            }
        } catch (SQLException ex) {
            out.put("ok", false);
            out.put("error", "读源码没成：" + chain(ex));
        }
        return out;
    }

    /**
     * 按「栈上这一帧」读源码。RUNTIME_INFO 的 Program.Owner／Name 说的是运行中那个程序单元：
     * 包体里的过程回的是包名（Namespace=包体），函数回函数名；Line# 与 ALL_SOURCE.LINE 同一口径。
     * 同名在 ALL_SOURCE 里可能有包规范＋包体两份，正在跑的只可能在包体里，所以包体优先。
     */
    private Map<String, Object> frameSource(Connection c, Map<String, Object> out, String rawOwner,
                                            String rawName, String name, String defaultOwner) throws SQLException {
        out.put("frame", true);
        List<String> owners = new ArrayList<>();
        if (rawOwner != null && !rawOwner.isBlank()) {
            String up = ident(rawOwner);
            if (up != null) owners.add(up);
            if (!rawOwner.equals(up)) owners.add(rawOwner);
        } else if (defaultOwner != null && !defaultOwner.isBlank()) {
            owners.add(defaultOwner.toUpperCase(Locale.ROOT));
        }
        if (owners.isEmpty()) owners.add(null);
        List<String> names = new ArrayList<>();
        names.add(name);
        if (!rawName.isEmpty() && !rawName.equals(name)) names.add(rawName);

        List<Map<String, Object>> rows = new ArrayList<>();
        String gotName = name;
        String gotOwner = owners.get(0);
        outer:
        for (String own : owners) {
            for (String nm : names) {
                rows = allSourceRows(c, nm, own);
                if (!rows.isEmpty()) { gotName = nm; gotOwner = own; break outer; }
            }
        }
        if (rows.isEmpty()) {
            out.put("ok", false);
            out.put("owner", gotOwner == null ? "" : gotOwner);
            out.put("sourceName", gotName);
            out.put("error", "栈上的这段（" + (gotOwner == null ? "" : gotOwner + ".") + gotName
                    + "）在 ALL_SOURCE 里没读到源码：可能是系统包／别的库的对象／没带调试源码。"
                    + "行号是那一段自己的，断点仍只能设在调试对象上。");
            return out;
        }
        // 同名可能有多份（包规范＋包体）：分组后挑「正在跑的」那份
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            groups.computeIfAbsent(str(r.get("type")), k -> new ArrayList<>()).add(r);
        }
        String best = "";
        int bestScore = -1;
        for (String type : groups.keySet()) {
            int score = frameTypeScore(type);
            if (score > bestScore) { bestScore = score; best = type; }
        }
        List<Map<String, Object>> picked = groups.get(best);
        List<Map<String, Object>> lines = new ArrayList<>();
        boolean noLineNo = false;
        int last = 0;
        for (Map<String, Object> r : picked) {
            Object no = r.get("line");
            String text = str(r.get("text"));
            if (no instanceof Number n) {
                Map<String, Object> l = new LinkedHashMap<>();
                l.put("line", n.intValue());
                l.put("text", text);
                lines.add(l);
                last = n.intValue();
            } else {
                noLineNo = true;
                String[] parts = text.split("\\r?\\n", -1);
                int len = parts.length;
                // 达梦每格原文自带收尾换行：最后那个空串是行终止符，不是空行（否则行距翻倍）
                if (len > 1 && parts[len - 1].isEmpty()) len--;
                int base = last > 0 ? last + 1 : 1;
                for (int i = 0; i < len; i++) {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("line", base + i);
                    l.put("text", parts[i]);
                    lines.add(l);
                }
                last = base + len - 1;
            }
        }
        Map<String, Object> first = picked.get(0);
        String realOwner = str(first.get("owner"));
        if (realOwner.isEmpty()) realOwner = gotOwner == null ? "" : gotOwner;
        String realName = str(first.get("name"));
        if (realName.isEmpty()) realName = gotName;
        out.put("owner", realOwner);
        out.put("name", realName);
        out.put("sourceName", realName);
        out.put("sourceType", best);
        out.put("namespace", String.valueOf(best).toUpperCase(Locale.ROOT).contains("BODY") ? NS_PKG_BODY : NS_TOPLEVEL);
        out.put("lines", lines);
        out.put("lineCount", lines.size());
        if (lines.isEmpty()) {
            out.put("ok", false);
            out.put("error", "栈上的这段（" + (realOwner.isEmpty() ? "" : realOwner + ".") + realName
                    + "）在 ALL_SOURCE 里只有空行，没有源码行号可对");
        } else if (noLineNo) {
            out.put("lineNote", "库里没给行号（达梦把原文放在一行里），上面是按原文换行顺序编的号；"
                    + "跟运行时的行号可能对不上，以单步停下的实际行为准");
        }
        return out;
    }

    /** 同一名字的几份原文里挑「运行中那一段」：包体／类型体在前，其次函数、过程，包规范只是声明不会在跑。 */
    private static int frameTypeScore(String type) {
        String t = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        if (t.contains("BODY")) return 100;
        if (t.contains("FUNCTION") || t.equals("FUNC")) return 80;
        if (t.contains("PROCEDURE") || t.equals("PROC")) return 70;
        if (t.contains("TRIGGER") || t.equals("TRIG")) return 60;
        if (t.contains("PACKAGE") || t.contains("SPEC")) return 50;
        if (t.equals("TYPE")) return 40;
        return 10;
    }

    /** 按名字（＋可空属主）取 ALL_SOURCE 原行；名字／属主都走参数绑定。 */
    private static List<Map<String, Object>> allSourceRows(Connection c, String name, String owner) throws SQLException {
        String sql = "SELECT OWNER, NAME, TYPE, LINE, TEXT FROM ALL_SOURCE WHERE NAME = ?"
                + (owner == null ? "" : " AND OWNER = ?") + " ORDER BY TYPE, LINE";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, name);
            if (owner != null) ps.setString(2, owner);
            ps.setQueryTimeout(10);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("owner", rs.getString(1));
                    m.put("name", rs.getString(2));
                    m.put("type", rs.getString(3));
                    m.put("line", rs.getObject(4));
                    m.put("text", rs.getString(5));
                    rows.add(m);
                }
            }
        }
        return rows;
    }

    // ---------------------------------------------------------------- 单步：开始／控制／状态／停

    public Map<String, Object> start(Map<String, Object> body) {
        long envId = lng(body.get("envId"), -1);
        String sql = str(body.get("sql")).trim();
        List<Object> values = list(body.get("values"));
        List<DbExecutorService.OutParam> outs = outs(body.get("outParams"), values.size());
        List<Integer> breaks = ints(body.get("breaks"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        Env e = envOf(envId, out);
        if (e == null) return out;
        if (!stepEngine(e.dbType)) {
            out.put("ok", false);
            out.put("error", engineName(e.dbType) + " 没有服务端单步协议——请用【跟踪执行】。");
            return out;
        }
        if (sql.isEmpty()) {
            out.put("ok", false);
            out.put("error", "没有最终语句，调试发不出去");
            return out;
        }
        if (sessions.size() >= MAX_SESSIONS) evictOldest();
        Map<?, ?> prog = body.get("program") instanceof Map<?, ?> pm ? pm : Map.of();
        String owner = ident(prog.get("owner"));
        String pkg = ident(prog.get("pkg"));
        String name = ident(prog.get("name"));
        String kind = str(prog.get("kind")).trim().toUpperCase(Locale.ROOT);
        if (owner == null && e.user != null && !e.user.isBlank()) owner = e.user.toUpperCase(Locale.ROOT);

        // 对象编译时没带调试信息（PLSQL_DEBUG=FALSE）就先拦下来：这种对象 DBMS_DEBUG 只回
        // 「解释器启动」，一步下去找不到进入/行事件，整段直接跑完——用户看到的就是「点开始调试直接就过去了」。
        // 只读查数据字典，不碰目标对象；命中直接把情况和补救命令一起回给前端（等用户点，绝不自动重编译）。
        if ("oracle".equals(e.dbType)) {
            Map<String, Object> nb = noDebugInfo(e, owner, pkg, name, kind);
            if (nb != null) {
                out.putAll(nb);
                return out;
            }
        }

        Session s = new Session(UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                envId, e.dbType, sql, values, outs, owner, pkg, name);
        try {
            s.target = DriverManager.getConnection(e.url, e.user, e.pass);
            s.target.setAutoCommit(false);
            // 输出窗口要在 DEBUG_ON 之前打开：DEBUG_ON 之后目标会话里任何一条 PL/SQL
            // （包括 DBMS_OUTPUT.ENABLE 自己的匿名块）都会变成调试事件。
            enableOutput(s.target);
            String sid = initialize(s.target);
            debugOn(s.target);
            s.client = DriverManager.getConnection(e.url, e.user, e.pass);
            attachSession(s.client, sid);
            // SET_TIMEOUT 是函数（回新值），不能当过程调——按过程调实测 PLS-00221，
            // 一旦被吞掉，后面 CONTINUE 就没有等待上限，界面会一直停在「正在挂上…」。
            try {
                setTimeout(s.client, 10);
            } catch (SQLException ex) {
                s.notes.add("没设上调试超时（CONTINUE 可能等很久才回来）：" + firstLine(ex));
            }
            sessions.put(s.token, s);
            s.runner = Thread.ofVirtual().name("dbg-target-" + s.token).start(() -> runTarget(s));
            // 解释器启动会先停一次：这时程序已经加载，断点才认得准（提前设只会 deferred）。
            Map<String, Object> ri = synchronize(s.client);
            s.clientLock.lock();
            try {
                applyRuntime(s, ri, true);
                for (int line : breaks) {
                    Map<String, Object> br = setBreakLocked(s, line);
                    if (!Boolean.TRUE.equals(br.get("ok")))
                        s.notes.add("第 " + line + " 行断点没设上：" + str(br.get("error")));
                }
                // 第一个事件是「解释器启动」，库里不给行号（实测 env 11 就是这样）；
                // 再走一步落到第一条可执行行，否则界面上当前行与断点都无处可落。
                // 这一步必须「步入」：目标语句是 `{? = call F(...)}` 的匿名块，越过等于把整个调用跑完，
                // 实测直接 terminated、一行都停不到；步入才会停在用户程序的第一行。
                if (paused(s) && s.line == null) {
                    long t0 = System.currentTimeMillis();
                    try {
                        Map<String, Object> ri2 = continueCall(s.client, FLAG_STEP_INTO, INFO_ALL, 20);
                        applyRuntime(s, ri2, false);
                        LOG.info("dbg autostep env={} {}ms rc={} line={} reason={} terminated={}",
                                envId, System.currentTimeMillis() - t0,
                                ri2.get("rc"), s.line, s.reason, ri2.get("terminated"));
                    } catch (SQLException ex) {
                        s.notes.add("从解释器启动走到第一行没成：" + firstLine(ex));
                        LOG.info("dbg autostep env={} failed after {}ms: {}",
                                envId, System.currentTimeMillis() - t0, firstLine(ex));
                    }
                }
            } finally {
                s.clientLock.unlock();
            }
            out.put("token", s.token);
            out.putAll(stateMap(s));
        } catch (SQLException | RuntimeException ex) {
            closeSession(s);
            out.put("ok", false);
            out.put("error", "调试会话没起来：" + firstLine(ex));
            LOG.warn("dbg start failed env={} sql={}: {}", envId, sql, firstLine(ex));
        }
        return out;
    }

    /**
     * 只读确认目标对象编译时带没带调试信息。命中 PLSQL_DEBUG=FALSE 就回一段结构化说明＋
     * 一条能直接执行的 ALTER ... COMPILE DEBUG；没命中／查不到就返回 null（照常调试，不误拦）。
     *
     * <p>为什么不用 DBMS_DEBUG.GET_LINE_MAP 判：实测没带调试信息的对象它照样回 rc=0、
     * 还给一份 linemap，拿它当判据会把 FALSE 当 TRUE。唯一的判据是 ALL_PLSQL_OBJECT_SETTINGS.PLSQL_DEBUG。
     * 包里的子程序看包体的开关（TYPE='PACKAGE BODY'），包规范只是声明。
     */
    private Map<String, Object> noDebugInfo(Env e, String owner, String pkg, String name, String kind) {
        if (owner == null || name == null) return null;
        String type = debugFlagType(pkg, kind);
        if (type == null) return null;
        String unit = pkg != null ? pkg : name;
        String flag;
        try (Connection c = DriverManager.getConnection(e.url, e.user, e.pass)) {
            flag = plsqlDebugFlag(c, owner, unit, type);
        } catch (SQLException ex) {
            // 查不动数据字典不挡调试：宁可照常开一次，也不拿读不到当 FALSE 误拦。
            LOG.info("dbg 前置检查没查成（不挡调试）owner={} name={} type={}: {}", owner, unit, type, firstLine(ex));
            return null;
        }
        if (!"FALSE".equalsIgnoreCase(flag)) return null;
        String ddl = compileDebugDdl(type, owner, unit);
        if (ddl == null) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("noDebugInfo", true);
        out.put("dbType", "oracle");
        out.put("plsqlDebug", flag);
        out.put("ddl", ddl);
        Map<String, Object> pg = new LinkedHashMap<>();
        pg.put("owner", owner);
        pg.put("pkg", pkg == null ? "" : pkg);
        pg.put("name", name);
        pg.put("kind", kind);
        pg.put("type", type);
        out.put("program", pg);
        out.put("error", "这个 " + type + "（" + owner + "." + unit + "）编译时没带调试信息"
                + "（数据字典 PLSQL_DEBUG=FALSE）。Oracle 调试器只会停在「解释器启动」，"
                + "再走一步找不到进入/行事件，整段直接跑完——所以看起来是「点开始调试直接就过去了」。"
                + "先把它重编译成调试版（不改源码，只加调试信息）：" + ddl);
        LOG.info("dbg 前置检查：env {} {}.{} ({}) PLSQL_DEBUG=FALSE，未打开调试会话", e.dbType, owner, unit, type);
        return out;
    }

    /** 顶层对象按 kind 定 TYPE；包里的子程序一律看包体（包规范只是声明，没有可停在的行）。 */
    private static String debugFlagType(String pkg, String kind) {
        if (pkg != null) return "PACKAGE BODY";
        return switch (kind == null ? "" : kind) {
            case "FUNCTION", "FUNC" -> "FUNCTION";
            case "PROCEDURE", "PROC" -> "PROCEDURE";
            case "TRIGGER", "TRIG" -> "TRIGGER";
            case "TYPE", "TYPE BODY" -> "TYPE BODY";
            default -> null;
        };
    }

    /** 数据字典里这一个单元的 PLSQL_DEBUG（TRUE/FALSE）；查不到这一行回 null。名字走绑定，不拼串。 */
    private static String plsqlDebugFlag(Connection c, String owner, String name, String type) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT PLSQL_DEBUG FROM ALL_PLSQL_OBJECT_SETTINGS WHERE OWNER=? AND NAME=? AND TYPE=?")) {
            ps.setString(1, owner);
            ps.setString(2, name);
            ps.setString(3, type);
            ps.setQueryTimeout(10);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** 对象类型 → 对应的 ALTER ... COMPILE DEBUG（属主／名字已过 ident 白名单，外加引号）。 */
    private static String compileDebugDdl(String type, String owner, String name) {
        String q = "\"" + owner + "\".\"" + name + "\"";
        return switch (type) {
            case "PACKAGE BODY" -> "ALTER PACKAGE " + q + " COMPILE DEBUG BODY";
            case "FUNCTION" -> "ALTER FUNCTION " + q + " COMPILE DEBUG";
            case "PROCEDURE" -> "ALTER PROCEDURE " + q + " COMPILE DEBUG";
            case "TRIGGER" -> "ALTER TRIGGER " + q + " COMPILE DEBUG";
            case "TYPE BODY" -> "ALTER TYPE " + q + " COMPILE DEBUG BODY";
            default -> null;
        };
    }

    /**
     * 「编译调试版并重试」：只重编译用户点的这一个对象（ALTER ... COMPILE DEBUG），不改源码、不执行对象。
     * 前端只有用户显式点按钮才会调到这里；start 里绝不偷偷做这一步。权限/编译报错照实回。
     */
    public Map<String, Object> compileDebug(Map<String, Object> body) {
        long envId = lng(body.get("envId"), -1);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        Env e = envOf(envId, out);
        if (e == null) return out;
        if (!"oracle".equals(e.dbType)) {
            out.put("ok", false);
            out.put("error", engineName(e.dbType) + " 没有 PLSQL_DEBUG 这个编译开关，既不需要、也做不了「编译调试版」。");
            return out;
        }
        Map<?, ?> prog = body.get("program") instanceof Map<?, ?> pm ? pm : Map.of();
        String owner = ident(prog.get("owner"));
        String pkg = ident(prog.get("pkg"));
        String name = ident(prog.get("name"));
        String kind = str(prog.get("kind")).trim().toUpperCase(Locale.ROOT);
        if (owner == null && e.user != null && !e.user.isBlank()) owner = e.user.toUpperCase(Locale.ROOT);
        if (owner == null || name == null) {
            out.put("ok", false);
            out.put("error", "没说清是哪个对象（属主／名字认不出来），不替你猜");
            return out;
        }
        String type = debugFlagType(pkg, kind);
        String unit = pkg != null ? pkg : name;
        String ddl = type == null ? null : compileDebugDdl(type, owner, unit);
        if (ddl == null) {
            out.put("ok", false);
            out.put("error", "认不出这个对象类型（kind=" + (kind.isEmpty() ? "空" : kind)
                    + "），不知道用哪条 ALTER ... COMPILE DEBUG");
            return out;
        }
        out.put("ddl", ddl);
        try (Connection c = DriverManager.getConnection(e.url, e.user, e.pass)) {
            c.setAutoCommit(true);
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                st.execute(ddl);
            }
            // 执行完回读一次：真的变成 TRUE 才算成（ALTER 在某些状态下会「成功但没生效」）。
            String now = plsqlDebugFlag(c, owner, unit, type);
            out.put("plsqlDebug", now);
            if ("TRUE".equalsIgnoreCase(now)) {
                out.put("note", "已编译成调试版（数据字典回读 PLSQL_DEBUG=TRUE）；现在重新开始调试。");
            } else {
                out.put("ok", false);
                out.put("error", "重编译命令执行了，但数据字典回读 PLSQL_DEBUG="
                        + (now == null ? "（查不到这一行）" : now)
                        + "，还不是 TRUE：可能没权限改这个对象，或对象刚被别的会话替换。请人工确认后再试。");
            }
            LOG.info("dbg compile-debug env={} {} -> PLSQL_DEBUG={}", envId, ddl, now);
        } catch (SQLException ex) {
            out.put("ok", false);
            out.put("error", "重编译成调试版没成：" + chain(ex));
            LOG.warn("dbg compile-debug env={} {} failed: {}", envId, ddl, chain(ex));
        }
        return out;
    }

    /**
     * 控制：continue／step（单步越过）／into（步入）／out（跳出）／break（加断点）／unbreak（删断点）。
     * 断点只能在暂停时改；运行中改断点没有可靠语义，直接拒绝而不是假装设置成功。
     */
    public Map<String, Object> control(Map<String, Object> body) {
        Session s = sessions.get(str(body.get("token")));
        if (s == null) return gone();
        String cmd = str(body.get("cmd")).toLowerCase(Locale.ROOT);
        int line = (int) lng(body.get("line"), 0);
        Map<String, Object> out = new LinkedHashMap<>();
        switch (cmd) {
            case "break" -> {
                s.clientLock.lock();
                try {
                    if (!paused(s)) return notPaused(s);
                    out.putAll(setBreakLocked(s, line));
                } finally {
                    s.clientLock.unlock();
                }
            }
            case "unbreak" -> {
                s.clientLock.lock();
                try {
                    if (!paused(s)) return notPaused(s);
                    Integer bp = s.lineToBp.remove(line);
                    if (bp == null) {
                        out.put("ok", true);
                        out.put("note", "第 " + line + " 行本来没设断点");
                    } else {
                        try {
                            int rc = deleteBreak(s.client, bp);
                            if (rc != 0 && rc != 13 && rc != 15) {
                                out.put("ok", false);
                                out.put("error", dbgErr(rc));
                            } else {
                                out.put("ok", true);
                            }
                        } catch (SQLException ex) {
                            out.put("ok", false);
                            out.put("error", "删断点没成：" + firstLine(ex));
                        }
                    }
                    out.putAll(stateMap(s));
                } finally {
                    s.clientLock.unlock();
                }
            }
            case "continue", "step", "into", "out" -> {
                int flags = switch (cmd) {
                    case "step" -> FLAG_STEP_OVER;
                    case "into" -> FLAG_STEP_INTO;
                    case "out" -> FLAG_STEP_OUT;
                    default -> 0;   // 继续到下一个断点（0 也可能被「有趣事件」打断，由库决定）
                };
                out.putAll(advance(s, flags));
            }
            default -> {
                out.put("ok", false);
                out.put("error", "认不得的控制指令：" + cmd);
            }
        }
        return out;
    }

    /** 状态：暂停时直接回内存里的；运行中如果没人在等（上一次 CONTINUE 已超时返回）就再 SYNCHRONIZE 一次。 */
    public Map<String, Object> state(String token) {
        Session s = sessions.get(token);
        if (s == null) return gone();
        s.touched = System.currentTimeMillis();
        if (paused(s) || terminal(s)) return stateMap(s);
        if (!s.clientLock.tryLock()) return stateMap(s);   // 正有人在 CONTINUE 里等：如实回「运行中」
        try {
            if (!"running".equals(s.state)) return stateMap(s);
            Map<String, Object> ri = synchronize(s.client);
            applyRuntime(s, ri, false);
            return stateMap(s);
        } catch (SQLException ex) {
            s.state = "error";
            s.error = "取调试状态没成：" + firstLine(ex);
            return stateMap(s);
        } finally {
            s.clientLock.unlock();
        }
    }

    /**
     * 停止：暂停时就发 abort_execution；运行中就 abort 目标连接（Oracle 的 abort 专为打断执行设计）。
     * 两条路最后都收连接、留一句「已停止」。
     */
    public Map<String, Object> stop(String token) {
        Session s = sessions.get(token);
        if (s == null) return gone();
        s.stopRequested = true;
        s.touched = System.currentTimeMillis();
        if (paused(s)) {
            s.clientLock.lock();
            try {
                if (paused(s)) {
                    try { continueCall(s.client, FLAG_ABORT, INFO_ALL); } catch (SQLException ignore) { }
                }
            } finally {
                s.clientLock.unlock();
            }
        } else if (!terminal(s)) {
            // 在 CONTINUE 里等或目标还在排队：直接打断目标连接，让阻塞的调用立刻回来
            abortTarget(s);
        }
        if (!terminal(s)) s.state = "stopped";
        captureTail(s);
        closeSession(s);
        return stateMap(s);
    }

    /** 读一个变量（只有 Oracle 接了 GET_VALUE；暂停在帧上时才有意义）。 */
    public Map<String, Object> value(Map<String, Object> body) {
        Session s = sessions.get(str(body.get("token")));
        if (s == null) return gone();
        Map<String, Object> out = new LinkedHashMap<>();
        String name = str(body.get("name")).trim();
        if (name.isEmpty()) {
            out.put("ok", false);
            out.put("error", "变量名是空的");
            return out;
        }
        if (!"oracle".equals(s.dbType)) {
            out.put("ok", false);
            out.put("error", engineName(s.dbType) + " 没接调试变量读取（达梦的 DBMS_DEBUG 没有 GET_VALUE）");
            return out;
        }
        if (!paused(s)) return notPaused(s);
        s.clientLock.lock();
        try {
            String block = "DECLARE sv VARCHAR2(32767); rc BINARY_INTEGER; BEGIN "
                    + "rc := DBMS_DEBUG.GET_VALUE(?, 0, sv, NULL); ? := rc; ? := sv; END;";
            try (CallableStatement cs = s.client.prepareCall(block)) {
                cs.setString(1, name);
                cs.registerOutParameter(2, Types.INTEGER);
                cs.registerOutParameter(3, Types.VARCHAR);
                cs.execute();
                int rc = cs.getInt(2);
                out.put("ok", rc == 0);
                out.put("value", cs.getString(3));
                if (rc != 0) out.put("error", valueErr(rc));
            }
        } catch (SQLException ex) {
            out.put("ok", false);
            out.put("error", "读变量没成：" + firstLine(ex));
        } finally {
            s.clientLock.unlock();
        }
        return out;
    }

    // ---------------------------------------------------------------- 跟踪（六库共用）

    /** 跟踪执行：真调用一次、抓输出／告警／结果，调用后回滚。不暂停、不设断点。 */
    public Map<String, Object> trace(Map<String, Object> body) {
        long envId = lng(body.get("envId"), -1);
        String sql = str(body.get("sql")).trim();
        List<Object> values = list(body.get("values"));
        List<DbExecutorService.OutParam> outs = outs(body.get("outParams"), values.size());
        boolean isProc = !Boolean.FALSE.equals(body.get("isProcedure"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        Env e = envOf(envId, out);
        if (e == null) return out;
        out.put("engine", engineName(e.dbType));
        out.put("channel", traceChannel(e.dbType));
        if (sql.isEmpty()) {
            out.put("ok", false);
            out.put("error", "没有最终语句，跟踪发不出去");
            return out;
        }
        boolean dbmsOut = stepEngine(e.dbType);
        long t0 = System.currentTimeMillis();
        List<String> warnings = new ArrayList<>();
        List<String> backtrace = new ArrayList<>();
        List<String> columns = new ArrayList<>();
        List<List<Object>> rows = new ArrayList<>();
        List<DbExecutorService.Cursor> cursors = new ArrayList<>();
        int updateCount = -1;
        String error = null;
        try (Connection conn = DriverManager.getConnection(e.url, e.user, e.pass)) {
            conn.setAutoCommit(false);
            if (dbmsOut) enableOutput(conn);
            try {
                PreparedStatement ps = isProc || !outs.isEmpty()
                        ? conn.prepareCall(sql) : conn.prepareStatement(sql);
                try (ps) {
                    if (ps instanceof CallableStatement cs) bindCall(cs, values, outs);
                    else bindPlain(ps, values);
                    ps.setQueryTimeout(TRACE_TIMEOUT_SEC);
                    boolean hasRs = ps.execute();
                    if (hasRs) {
                        try (ResultSet rs = ps.getResultSet()) { readRs(rs, columns, rows, TRACE_ROWS); }
                    } else {
                        updateCount = ps.getUpdateCount();
                    }
                    if (ps instanceof CallableStatement cs) readOuts(cs, outs, columns, rows, cursors);
                    warnings.addAll(warningsOf(ps.getWarnings()));
                }
            } catch (SQLException ex) {
                error = chain(ex);
                if ("oracle".equals(e.dbType) || "dm".equals(e.dbType)) backtrace.addAll(backtraceOf(conn, e.dbType));
            }
            try { conn.rollback(); } catch (SQLException ignore) { }
            if (dbmsOut) {
                List<String> lines = readDbmsOutput(conn);
                out.put("output", lines);
                if (!lines.isEmpty()) out.put("notice", "DBMS_OUTPUT 抓了 " + lines.size() + " 行（调用后已回滚）");
            }
            if (List.of("mysql", "tidb", "gauss-mysql").contains(e.dbType)) {
                warnings.addAll(showWarnings(conn));
            }
        } catch (SQLException ex) {
            error = "连库或收尾没成：" + chain(ex);
        }
        out.put("ok", error == null);
        out.put("error", error);
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("updateCount", updateCount);
        out.put("outCursors", cursorMaps(cursors));
        out.put("warnings", warnings);
        out.put("backtrace", backtrace);
        out.put("latencyMs", System.currentTimeMillis() - t0);
        return out;
    }

    // ---------------------------------------------------------------- 目标会话执行

    private void runTarget(Session s) {
        long t0 = System.currentTimeMillis();
        try {
            PreparedStatement ps = s.sql.trim().startsWith("{") || !s.outs.isEmpty()
                    ? s.target.prepareCall(s.sql) : s.target.prepareStatement(s.sql);
            try (ps) {
                if (ps instanceof CallableStatement cs) bindCall(cs, s.values, s.outs);
                else bindPlain(ps, s.values);
                ps.setQueryTimeout(DEBUG_TARGET_TIMEOUT_SEC);
                boolean hasRs = ps.execute();
                if (hasRs) {
                    try (ResultSet rs = ps.getResultSet()) {
                        s.columns = new ArrayList<>();
                        s.rows = new ArrayList<>();
                        readRs(rs, s.columns, s.rows, TRACE_ROWS);
                    }
                } else {
                    s.updateCount = ps.getUpdateCount();
                }
                if (ps instanceof CallableStatement cs) {
                    List<DbExecutorService.Cursor> cs0 = new ArrayList<>();
                    List<String> cc = new ArrayList<>();
                    List<List<Object>> rr = new ArrayList<>();
                    readOuts(cs, s.outs, cc, rr, cs0);
                    s.columns.addAll(cc);
                    s.rows.addAll(rr);
                    s.outCursors = cs0;
                }
                s.warnings = warningsOf(ps.getWarnings());
            }
            s.callFinishedAt = System.currentTimeMillis() - t0;
            if (!paused(s) && !"stopped".equals(s.state)) s.state = "done";
        } catch (SQLException | RuntimeException ex) {
            if (!s.stopRequested) {
                s.state = "error";
                s.error = "执行这个对象没成："
                        + (ex instanceof SQLException se ? chain(se) : firstLine(ex));
            }
        } finally {
            s.callDone = true;
        }
    }

    /** 发一次 CONTINUE／单步，回来按运行时信息落状态。 */
    private Map<String, Object> advance(Session s, int flags) {
        if (terminal(s)) {
            Map<String, Object> out = stateMap(s);
            out.put("note", "这一趟已经结束（" + s.state + "），不能再走");
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        s.clientLock.lock();
        try {
            if (terminal(s)) return stateMap(s);
            s.state = "running";
            s.touched = System.currentTimeMillis();
            Map<String, Object> ri = continueCall(s.client, flags, INFO_ALL);
            applyRuntime(s, ri, false);
        } catch (SQLException ex) {
            s.state = "error";
            s.error = "单步没走成：" + firstLine(ex);
        } finally {
            s.clientLock.unlock();
        }
        out.putAll(stateMap(s));
        return out;
    }

    /** 把 RUNTIME_INFO 落到会话：terminated＝结束；否则按 Reason 说清停在哪。 */
    private void applyRuntime(Session s, Map<String, Object> ri, boolean atStart) throws SQLException {
        int rc = num(ri.get("rc"), -1);
        if (rc == 31) {                    // error_timeout：目标在跑，下一次 SYNCHRONIZE 接着等
            s.state = "running";
            if (atStart) s.notes.add("目标还没停到第一个事件（解释器启动等待超时），可以再点一次继续或单步");
            return;
        }
        if (rc != 0) {
            s.state = "error";
            s.error = dbgErr(rc);
            return;
        }
        s.line = num(ri.get("line"), 0) > 0 ? num(ri.get("line"), 0) : null;
        s.breakpoint = num(ri.get("breakpoint"), 0);
        s.stackDepth = num(ri.get("stackDepth"), 0);
        s.reason = num(ri.get("reason"), 0);
        s.curOwner = str(ri.get("owner"));
        s.curName = str(ri.get("name"));
        int terminated = num(ri.get("terminated"), 0);
        if (terminated != 0) {
            s.state = "done";
            captureTail(s);
            return;
        }
        s.state = "paused";
        // 开头的「解释器启动」本来就不带行号（紧接着会被自动走到第一行），不留这句误导；
        // 之后如果再遇到不带行号的事件才照实记一句。
        if (s.line == null && !atStart) s.notes.add("库里没回行号（这个事件不带行信息）");
    }

    /**
     * 程序结束后收两样东西：DBMS_OUTPUT 与事务回滚。
     * 顺序有讲究：先在「调试会话还挂着」的时候把 DEBUG_OFF 放行完（见 {@link #turnDebugOff}），
     * 再 DETACH_SESSION，最后 GET_LINE；全程失败都不影响已经拿到的结果。
     */
    private void captureTail(Session s) {
        if (s.tailCaptured) return;
        // 可能有人正在 CONTINUE 里等：等它回来再动调试连接（abort 之后最多一个超时周期）。
        s.clientLock.lock();
        try {
            if (s.tailCaptured) return;
            s.tailCaptured = true;
            if (s.client != null && s.target != null) {
                // runTarget 可能还在读 OUT 参数／游标：同一个 JDBC 连接不能两个线程同时用。
                // 实测不等会死锁——一边在 fetch 里等驱动的连接锁，另一边 DEBUG_OFF 占着锁等回包。
                if (!awaitTargetIdle(s, 10_000)) {
                    s.notes.add("目标线程 10 秒还没读完结果，先把目标连接 abort 了；这次的回滚／输出可能不完整");
                    abortTarget(s);
                    awaitTargetIdle(s, 3_000);
                }
                turnDebugOff(s);
            }
            if (s.client != null) {
                try { detachSession(s.client); } catch (SQLException | RuntimeException ignore) { }
            }
            if (s.target != null) {
                try { s.target.rollback(); } catch (SQLException | RuntimeException ignore) { }
                s.output = new ArrayList<>(readDbmsOutput(s.target));
            }
        } finally {
            s.clientLock.unlock();
        }
    }

    /**
     * 把目标会话的调试关掉。
     * Oracle 文档明说 DEBUG_OFF「不被特殊处理，它会把这个入口点也当成调试对象」——
     * 所以 DEBUG_OFF 自己也是一条 PL/SQL，会发出「解释器启动」事件并等调试会话回话；
     * 如果先 DETACH 再调，没人放行，目标连接就永远卡在 DEBUG_OFF 里（实测线程堆栈正是如此）。
     * 做法：目标连接上另起线程发 DEBUG_OFF，调试连接这边接事件并 CONTINUE 放行，结束后才 DETACH。
     */
    private void turnDebugOff(Session s) {
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread t = Thread.ofVirtual().name("dbg-off-" + s.token).start(() -> {
            try {
                debugOff(s.target);
            } catch (Throwable ignore) {
                // 连接已 abort／已断：没有可关的调试，交给后面的回滚与输出去如实收尾
            }
            done.set(true);
        });
        try {
            long end = System.currentTimeMillis() + 8_000;
            for (int i = 0; i < 4 && !done.get() && System.currentTimeMillis() < end; i++) {
                // SYNCHRONIZE 会等到 DEBUG_OFF 这个块真正开跑（或按 10 秒超时回来）
                Map<String, Object> ri = synchronize(s.client);
                int rc = num(ri.get("rc"), -1);
                if (rc == 31) continue;           // 还没开跑：再等一次
                if (rc != 0) break;
                if (num(ri.get("terminated"), 0) != 0) break;   // DEBUG_OFF 已经跑完
                continueCall(s.client, 0, INFO_ALL);            // 放行 DEBUG_OFF 这个匿名块
            }
            t.join(Math.max(200, end - System.currentTimeMillis()));
        } catch (Throwable ex) {
            s.notes.add("关调试没关干净（后面仍会尽量收输出）：" + firstLine(ex));
        }
        if (!done.get()) {
            s.notes.add("DEBUG_OFF 没在 8 秒内回来，先把目标连接 abort 掉，避免一直挂着");
            abortTarget(s);
        }
    }

    private Map<String, Object> setBreakLocked(Session s, int line) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (line <= 0) {
            out.put("ok", false);
            out.put("error", "断点行号要大于 0");
            return out;
        }
        Integer old = s.lineToBp.get(line);
        if (old != null) {
            out.put("ok", true);
            out.putAll(stateMap(s));
            return out;
        }
        int ns = s.pkg != null ? NS_PKG_BODY : NS_TOPLEVEL;
        String name = s.pkg != null ? s.pkg : s.name;
        try {
            int[] rcBp = setBreak(s.client, ns, name, s.owner, line);
            if (rcBp[0] != 0 && "dm".equals(s.dbType)) {
                // 达梦的文档里 PROGRAM_INFO 只接受 NULL（当前程序）；命名设失败时退回当前程序再试一次
                rcBp = setBreak(s.client, -1, null, null, line);
            }
            if (rcBp[0] == 0) {
                s.lineToBp.put(line, rcBp[1]);
                out.put("ok", true);
            } else {
                out.put("ok", false);
                out.put("error", dbgErr(rcBp[0]) + "（第 " + line + " 行）");
            }
        } catch (SQLException ex) {
            out.put("ok", false);
            out.put("error", "设断点没成：" + firstLine(ex));
        }
        out.putAll(stateMap(s));
        return out;
    }

    // ---------------------------------------------------------------- 状态与清理

    private static boolean paused(Session s) {
        return "paused".equals(s.state);
    }

    private static boolean terminal(Session s) {
        return "done".equals(s.state) || "error".equals(s.state) || "stopped".equals(s.state);
    }

    private Map<String, Object> stateMap(Session s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("token", s.token);
        out.put("state", s.state);
        out.put("engine", engineName(s.dbType));
        out.put("line", s.line);
        out.put("reason", s.reason);
        out.put("reasonText", reasonText(s.reason));
        out.put("breakpoint", s.breakpoint > 0 ? s.breakpoint : null);
        out.put("stackDepth", s.stackDepth);
        if (s.curOwner != null || s.curName != null) {
            out.put("program", Map.of("owner", s.curOwner == null ? "" : s.curOwner,
                    "name", s.curName == null ? "" : s.curName));
        }
        List<Map<String, Object>> bps = new ArrayList<>();
        new TreeMap<>(s.lineToBp).forEach((line, bp) -> bps.add(Map.of("line", line, "bp", bp)));
        out.put("breakpoints", bps);
        out.put("notes", new ArrayList<>(s.notes));
        out.put("error", s.error);
        out.put("output", s.output == null ? List.of() : new ArrayList<>(s.output));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("columns", s.columns == null ? List.of() : s.columns);
        res.put("rows", s.rows == null ? List.of() : s.rows);
        res.put("updateCount", s.updateCount);
        res.put("outCursors", cursorMaps(s.outCursors));
        res.put("warnings", s.warnings == null ? List.of() : s.warnings);
        out.put("result", res);
        boolean fin = terminal(s);
        out.put("finished", fin);
        if (fin && s.callFinishedAt != null) out.put("latencyMs", s.callFinishedAt);
        return out;
    }

    private Map<String, Object> notPaused(Session s) {
        Map<String, Object> out = stateMap(s);
        out.put("ok", false);
        out.put("error", "这一趟不在暂停态（当前 " + s.state + "），这项操作只在停在某一行时可用");
        return out;
    }

    private Map<String, Object> gone() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("state", "gone");
        out.put("error", "这条调试会话已经不在了（跑完 10 分钟后回收，或服务重启过）；重新开一次。");
        return out;
    }

    private void abortTarget(Session s) {
        try {
            s.target.abort(Runnable::run);
        } catch (Throwable t) {
            try { s.target.close(); } catch (Throwable ignore) { }
        }
    }

    private void closeSession(Session s) {
        if (s == null || !s.closed.compareAndSet(false, true)) return;
        if (s.client != null) {
            try { detachSession(s.client); } catch (Throwable ignore) { }
            try { s.client.close(); } catch (Throwable ignore) { }
        }
        if (s.target != null) {
            // 同一个连接不能边执行边回滚／关：等目标线程收工，实在等不到就 abort 把它打断。
            if (!awaitTargetIdle(s, 5_000)) abortTarget(s);
            try { s.target.rollback(); } catch (Throwable ignore) { }
            try { s.target.close(); } catch (Throwable ignore) { }
        }
    }

    /**
     * 等目标线程把这次调用在 JDBC 上的活干完。
     * 目标连接只有一个，runTarget 在 execute／读游标时别的线程碰它会出「等驱动锁 ↔ 等回包」的死锁。
     */
    private static boolean awaitTargetIdle(Session s, long ms) {
        if (s.runner == null || s.callDone) return true;
        long end = System.currentTimeMillis() + ms;
        while (!s.callDone) {
            if (System.currentTimeMillis() >= end) return false;
            try {
                Thread.sleep(20);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private void evictOldest() {
        Session oldest = null;
        for (Session s : sessions.values()) {
            if (oldest == null || s.touched < oldest.touched) oldest = s;
        }
        if (oldest != null) {
            closeSession(oldest);
            sessions.remove(oldest.token);
        }
    }

    private void sweepLoop() {
        while (true) {
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(60));
                long now = System.currentTimeMillis();
                for (Session s : sessions.values()) {
                    boolean idle = now - s.touched > IDLE_MS;
                    boolean doneOld = terminal(s) && now - s.touched > KEEP_DONE_MS;
                    if (idle || doneOld) {
                        closeSession(s);
                        sessions.remove(s.token);
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                LOG.debug("dbg sweep: {}", firstLine(t));
            }
        }
    }

    // ---------------------------------------------------------------- 绑定与读结果（与执行器同一张类型表）

    private static void bindCall(CallableStatement cs, List<Object> values, List<DbExecutorService.OutParam> outs)
            throws SQLException {
        Map<Integer, DbExecutorService.OutParam> bySlot = new TreeMap<>();
        for (DbExecutorService.OutParam o : outs) bySlot.put(o.slot(), o);
        for (int i = 1; i <= values.size(); i++) {
            DbExecutorService.OutParam o = bySlot.get(i);
            Object p = values.get(i - 1);
            if (o == null) {
                cs.setObject(i, p);
                continue;
            }
            boolean cursor = DbExecutorService.isCursorType(o.type());
            if (cursor) {
                DbExecutorService.registerCursorOut(cs, i);
            } else {
                Integer code = DbExecutorService.jdbcTypeCode(o.type());
                if (code == null) throw new SQLException("出参「" + o.name() + "」第 " + i + " 位类型 "
                        + o.type() + " 认不得，未执行（不猜类型）");
                cs.registerOutParameter(i, code);
            }
            if (p != null && !cursor) cs.setObject(i, p);   // INOUT：注册之后仍要送进去
        }
    }

    private static void bindPlain(PreparedStatement ps, List<Object> values) throws SQLException {
        for (int i = 1; i <= values.size(); i++) ps.setObject(i, values.get(i - 1));
    }

    private static void readOuts(CallableStatement cs, List<DbExecutorService.OutParam> outs,
                                 List<String> columns, List<List<Object>> rows,
                                 List<DbExecutorService.Cursor> cursors) throws SQLException {
        for (DbExecutorService.OutParam o : outs) {
            if (DbExecutorService.isCursorType(o.type())) {
                List<String> cc = new ArrayList<>();
                List<List<Object>> rr = new ArrayList<>();
                try {
                    Object got = cs.getObject(o.slot());
                    if (got instanceof ResultSet rs) {
                        try (rs) { readRs(rs, cc, rr, 100); }
                        cursors.add(new DbExecutorService.Cursor(o.name(), o.slot(), cc, rr));
                    } else {
                        cursors.add(new DbExecutorService.Cursor(o.name(), o.slot(), List.of(),
                                List.of(List.of("这个驱动没把游标出参回成结果集"))));
                    }
                } catch (SQLException ex) {
                    cursors.add(new DbExecutorService.Cursor(o.name(), o.slot(), List.of(),
                            List.of(List.of("游标回读失败：" + firstLine(ex)))));
                }
            } else {
                columns.add("OUT#" + o.slot());
                JdbcCell.Cell cell = JdbcCell.of(cs.getObject(o.slot()));
                rows.add(List.of(cell.value() == null ? "NULL" : String.valueOf(cell.value())));
            }
        }
    }

    private static void readRs(ResultSet rs, List<String> columns, List<List<Object>> rows, int max)
            throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        for (int i = 1; i <= n; i++) columns.add(md.getColumnLabel(i));
        while (rs.next() && rows.size() < max) {
            List<Object> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) {
                JdbcCell.Cell cell = JdbcCell.of(rs.getObject(i));
                Object v = cell.value();
                row.add(v == null ? null : String.valueOf(v));
            }
            rows.add(row);
        }
    }

    private static List<Map<String, Object>> cursorMaps(List<DbExecutorService.Cursor> cursors) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (cursors == null) return out;
        for (DbExecutorService.Cursor c : cursors) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", c.name());
            m.put("slot", c.slot());
            m.put("columns", c.columns());
            m.put("rows", c.rows());
            out.add(m);
        }
        return out;
    }

    // ---------------------------------------------------------------- DBMS_DEBUG 调用

    private static String initialize(Connection c) throws SQLException {
        try (CallableStatement cs = c.prepareCall("BEGIN ? := DBMS_DEBUG.INITIALIZE(NULL, 0); END;")) {
            cs.registerOutParameter(1, Types.VARCHAR);
            cs.execute();
            return cs.getString(1);
        }
    }

    private static String probeVersion(Connection c) throws SQLException {
        try (CallableStatement cs = c.prepareCall("BEGIN DBMS_DEBUG.PROBE_VERSION(?, ?); END;")) {
            cs.registerOutParameter(1, Types.INTEGER);
            cs.registerOutParameter(2, Types.INTEGER);
            cs.execute();
            return cs.getInt(1) + "." + cs.getInt(2);
        }
    }

    private static void debugOn(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) { st.execute("BEGIN DBMS_DEBUG.DEBUG_ON(TRUE, FALSE); END;"); }
    }

    private static void debugOff(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) { st.execute("BEGIN DBMS_DEBUG.DEBUG_OFF; END;"); }
    }

    private static void attachSession(Connection c, String sid) throws SQLException {
        if (sid == null || sid.isBlank()) throw new SQLException("DBMS_DEBUG.INITIALIZE 没回调试会话号");
        try (CallableStatement cs = c.prepareCall("BEGIN DBMS_DEBUG.ATTACH_SESSION(?, 0); END;")) {
            cs.setString(1, sid);
            cs.execute();
        }
    }

    private static void detachSession(Connection c) throws SQLException {
        try (Statement st = c.createStatement()) { st.execute("BEGIN DBMS_DEBUG.DETACH_SESSION; END;"); }
    }

    private static void setTimeout(Connection c, int sec) throws SQLException {
        try (CallableStatement cs = c.prepareCall("BEGIN ? := DBMS_DEBUG.SET_TIMEOUT(?); END;")) {
            cs.registerOutParameter(1, Types.INTEGER);
            cs.setInt(2, sec);
            cs.execute();
        }
    }

    /** RUNTIME_INFO 的字段在 PL/SQL 匿名块里直接读：{@code ri.Line#} 这类是合法标识符，绑 OUT 取回来。 */
    private static Map<String, Object> synchronize(Connection c) throws SQLException {
        String block = "DECLARE ri DBMS_DEBUG.RUNTIME_INFO; rc BINARY_INTEGER; BEGIN "
                + "rc := DBMS_DEBUG.SYNCHRONIZE(ri, ?); "
                + "? := rc; ? := ri.Line#; ? := ri.Terminated; ? := ri.Breakpoint; ? := ri.StackDepth; "
                + "? := ri.Reason; ? := ri.Program.Owner; ? := ri.Program.Name; END;";
        try (CallableStatement cs = c.prepareCall(block)) {
            cs.setInt(1, INFO_ALL);
            for (int i = 2; i <= 7; i++) cs.registerOutParameter(i, Types.INTEGER);
            cs.registerOutParameter(8, Types.VARCHAR);
            cs.registerOutParameter(9, Types.VARCHAR);
            cs.execute();
            return runtimeMap(cs, 2);
        }
    }

    private static Map<String, Object> continueCall(Connection c, int flags, int info) throws SQLException {
        return continueCall(c, flags, info, 0);
    }

    /** queryTimeoutSec>0 只给「自动走到第一行」这类内部调用兜底；用户自己点的继续不设上限。 */
    private static Map<String, Object> continueCall(Connection c, int flags, int info, int queryTimeoutSec)
            throws SQLException {
        String block = "DECLARE ri DBMS_DEBUG.RUNTIME_INFO; rc BINARY_INTEGER; BEGIN "
                + "rc := DBMS_DEBUG.CONTINUE(ri, ?, ?); "
                + "? := rc; ? := ri.Line#; ? := ri.Terminated; ? := ri.Breakpoint; ? := ri.StackDepth; "
                + "? := ri.Reason; ? := ri.Program.Owner; ? := ri.Program.Name; END;";
        try (CallableStatement cs = c.prepareCall(block)) {
            cs.setInt(1, flags);
            cs.setInt(2, info);
            for (int i = 3; i <= 8; i++) cs.registerOutParameter(i, Types.INTEGER);
            cs.registerOutParameter(9, Types.VARCHAR);
            cs.registerOutParameter(10, Types.VARCHAR);
            if (queryTimeoutSec > 0) cs.setQueryTimeout(queryTimeoutSec);
            cs.execute();
            return runtimeMap(cs, 3);
        }
    }

    /** base＝rc 的占位序号；SYNCHRONIZE 从 2 起，CONTINUE 从 3 起。 */
    private static Map<String, Object> runtimeMap(CallableStatement cs, int base) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rc", cs.getInt(base));
        m.put("line", cs.getInt(base + 1));
        m.put("terminated", cs.getInt(base + 2));
        m.put("breakpoint", cs.getInt(base + 3));
        m.put("stackDepth", cs.getInt(base + 4));
        m.put("reason", cs.getInt(base + 5));
        m.put("owner", cs.getString(base + 6));
        m.put("name", cs.getString(base + 7));
        return m;
    }

    /** 设断点：回 [rc, bp]。ns<0 表示 PROGRAM_INFO 全空（达梦只接受「当前程序」）。 */
    private static int[] setBreak(Connection c, int ns, String name, String owner, int line) throws SQLException {
        String block = "DECLARE pi DBMS_DEBUG.PROGRAM_INFO; bp BINARY_INTEGER; rc BINARY_INTEGER; BEGIN "
                + "pi.Namespace := ?; pi.Name := ?; pi.Owner := ?; "
                + "rc := DBMS_DEBUG.SET_BREAKPOINT(pi, ?, bp); ? := rc; ? := bp; END;";
        try (CallableStatement cs = c.prepareCall(block)) {
            if (ns < 0) {
                cs.setNull(1, Types.INTEGER);
                cs.setNull(2, Types.VARCHAR);
                cs.setNull(3, Types.VARCHAR);
            } else {
                cs.setInt(1, ns);
                if (name == null) cs.setNull(2, Types.VARCHAR); else cs.setString(2, name);
                if (owner == null) cs.setNull(3, Types.VARCHAR); else cs.setString(3, owner);
            }
            cs.setInt(4, line);
            cs.registerOutParameter(5, Types.INTEGER);
            cs.registerOutParameter(6, Types.INTEGER);
            cs.execute();
            return new int[]{cs.getInt(5), cs.getInt(6)};
        }
    }

    private static int deleteBreak(Connection c, int bp) throws SQLException {
        try (CallableStatement cs = c.prepareCall(
                "DECLARE rc BINARY_INTEGER; BEGIN rc := DBMS_DEBUG.DELETE_BREAKPOINT(?); ? := rc; END;")) {
            cs.setInt(1, bp);
            cs.registerOutParameter(2, Types.INTEGER);
            cs.execute();
            return cs.getInt(2);
        }
    }

    private static String valueErr(int rc) {
        return switch (rc) {
            case 3 -> "没有这个名字的变量（用当前帧里看得见的参数／局部变量名）";
            case 2 -> "这个对象没带调试信息，读不了变量（要 COMPILE DEBUG 重编译）";
            case 32 -> "值太大或取不出来（GET_VALUE 回 error_nullvalue）";
            default -> "DBMS_DEBUG 回错码 " + rc;
        };
    }

    private static String dbgErr(int rc) {
        return switch (rc) {
            case 1 -> "调试会话句柄不对（error_bad_handle）";
            case 2 -> "这个对象没带调试信息：要带 DEBUG 重编译（PLSQL_DEBUG／COMPILE DEBUG），本版不动库";
            case 3 -> "没有这个变量";
            case 4 -> "当前不在调试态（error_not_debugged）";
            case 5 -> "没有可用的调试信息（error_no_debug_info）";
            case 12 -> "这一行不是可执行行（error_illegal_line）";
            case 13 -> "没有这个断点（error_no_such_breakpt）";
            case 14 -> "这个断点当前不生效（error_idle_breakpt）";
            case 15 -> "断点已过期（error_stale_breakpt）";
            case 16 -> "调试句柄无效（error_bad_handle）";
            case 31 -> "等待目标事件超时（error_timeout）";
            default -> "DBMS_DEBUG 回错码 " + rc;
        };
    }

    private static String reasonText(int reason) {
        return switch (reason) {
            case 2 -> "解释器启动";
            case 3 -> "断点";
            case 6 -> "进入子程序";
            case 7 -> "子程序返回";
            case 8 -> "完成";
            case 9 -> "走到下一行";
            case 11 -> "异常";
            case 15 -> "退出程序";
            case 17 -> "等待超时";
            case 21 -> "被中止";
            default -> reason == 0 ? "" : "事件 " + reason;
        };
    }

    // ---------------------------------------------------------------- 输出与告警

    private static void enableOutput(Connection c) {
        try (Statement st = c.createStatement()) {
            try {
                st.execute("BEGIN DBMS_OUTPUT.ENABLE(NULL); END;");
            } catch (SQLException first) {
                // 达梦的 ENABLE 对 NULL 不耐烦时用固定上限再试一次；两条都不成就不抓输出，
                // 不让「输出窗口打不开」挡住调试本身。
                st.execute("BEGIN DBMS_OUTPUT.ENABLE(1000000); END;");
            }
        } catch (SQLException | RuntimeException ignore) { }
    }

    private static List<String> readDbmsOutput(Connection c) {
        List<String> lines = new ArrayList<>();
        if (c == null) return lines;
        try (CallableStatement cs = c.prepareCall("BEGIN DBMS_OUTPUT.GET_LINE(?, ?); END;")) {
            // GET_LINE 也是 PL/SQL：万一调试还没关干净，它同样会变成事件卡住。给个上限，
            // 宁可少抓几行输出，也不能让收尾把整个请求挂死。
            try { cs.setQueryTimeout(5); } catch (SQLException ignore) { }
            for (int i = 0; i < 2000; i++) {
                cs.registerOutParameter(1, Types.VARCHAR);
                cs.registerOutParameter(2, Types.INTEGER);
                cs.execute();
                int status = cs.getInt(2);
                if (status != 0) break;             // 1 ＝ 没有更多行
                String line = cs.getString(1);
                if (line == null) break;
                lines.add(line);
            }
        } catch (SQLException | RuntimeException ignore) {
            // 这家库没装 DBMS_OUTPUT 或连接已断：输出这一栏就是空的，不编
        }
        return lines;
    }

    private static List<String> warningsOf(SQLWarning w) {
        List<String> out = new ArrayList<>();
        for (SQLWarning cur = w; cur != null && out.size() < 200; cur = cur.getNextWarning()) {
            out.add((cur.getSQLState() == null ? "" : "[" + cur.getSQLState() + "] ") + cur.getMessage());
        }
        return out;
    }

    private static List<String> showWarnings(Connection c) {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SHOW WARNINGS")) {
            while (rs.next() && out.size() < 200) {
                out.add(rs.getString(1) + " " + rs.getString(2) + "：" + rs.getString(3));
            }
        } catch (SQLException | RuntimeException ignore) { }
        return out;
    }

    private static List<String> backtraceOf(Connection c, String dbType) {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DBMS_UTILITY.FORMAT_ERROR_BACKTRACE FROM dual")) {
            if (rs.next()) {
                String s = rs.getString(1);
                if (s != null) for (String l : s.split("\\r?\\n")) if (!l.isBlank()) out.add(l.trim());
            }
        } catch (SQLException | RuntimeException ignore) {
            // 有的库不认这条；没有就没有，不编
        }
        return out;
    }

    // ---------------------------------------------------------------- 入参解析（与控制器同一套宽松度）

    private static long lng(Object v, long def) {
        if (v instanceof Number n) return n.longValue();
        try { return v == null ? def : Long.parseLong(String.valueOf(v)); } catch (Exception e) { return def; }
    }

    private static int num(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try { return v == null ? def : Integer.parseInt(String.valueOf(v)); } catch (Exception e) { return def; }
    }

    private static String str(Object v) { return v == null ? "" : String.valueOf(v); }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object v) {
        return v instanceof List<?> l ? new ArrayList<>((List<Object>) l) : new ArrayList<>();
    }

    private static List<Integer> ints(Object v) {
        List<Integer> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object o : l) {
                int n = num(o, 0);
                if (n > 0 && out.size() < 200) out.add(n);
            }
        }
        return out;
    }

    /** 出参声明：只认清单里已有的 JDBC 类型名（与执行器同一张表），不给就空。 */
    private static List<DbExecutorService.OutParam> outs(Object raw, int valueCount) {
        List<DbExecutorService.OutParam> out = new ArrayList<>();
        if (!(raw instanceof List<?> l)) return out;
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m)) continue;
            int slot = num(m.get("slot"), 0);
            if (slot <= 0 || slot > valueCount || slot > 64) continue;
            String type = str(m.get("type")).trim().toUpperCase(Locale.ROOT);
            if (type.isEmpty()) continue;
            out.add(new DbExecutorService.OutParam(slot,
                    m.get("name") == null ? "#" + slot : String.valueOf(m.get("name")), type));
        }
        return out;
    }

    /** 标识符白名单：拼进数据字典查询之前先过这一关，引号与点号根本进不来。 */
    private static String ident(Object v) {
        String s = str(v).trim();
        if (s.isEmpty()) return null;
        return s.matches("[A-Za-z_][A-Za-z0-9_$#]{0,127}") ? s.toUpperCase(Locale.ROOT) : null;
    }

    private static String firstLine(Throwable t) {
        String m = t == null ? "" : String.valueOf(t.getMessage());
        int i = m.indexOf('\n');
        return i >= 0 ? m.substring(0, i) : m;
    }

    private static String chain(SQLException ex) {
        StringBuilder sb = new StringBuilder();
        for (SQLException e = ex; e != null; e = e.getNextException()) {
            if (sb.length() > 0) sb.append(" ｜ ");
            sb.append(firstLine(e));
        }
        return sb.length() == 0 ? firstLine(ex) : sb.toString();
    }

    /** 跟 {@link #chain} 一样串异常链，但每一条压成一行、不砍内容——能力探测要照库的原话给原因。 */
    private static String chainFull(SQLException ex) {
        StringBuilder sb = new StringBuilder();
        for (SQLException e = ex; e != null; e = e.getNextException()) {
            String m = e.getMessage() == null ? "" : e.getMessage().replaceAll("\\s*\\r?\\n\\s*", " ").trim();
            if (m.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" ｜ ");
            sb.append(m);
        }
        return sb.length() == 0 ? firstLine(ex) : sb.toString();
    }

    // ---------------------------------------------------------------- 会话

    /**
     * 一条调试会话：目标连接（执行对象）＋调试连接（ATTACH／CONTINUE），
     * 外加最后一次暂停的位置、源码身份、断点表、结果与输出。
     * clientLock 只保护「调试连接上的调用」，stop 在运行中不走锁、直接 abort 目标，避免互相等死。
     */
    private static final class Session {
        final String token;
        final long envId;
        final String dbType;
        final String sql;
        final List<Object> values;
        final List<DbExecutorService.OutParam> outs;
        final String owner;
        final String pkg;
        final String name;
        final ReentrantLock clientLock = new ReentrantLock();
        final Map<Integer, Integer> lineToBp = new ConcurrentHashMap<>();
        final List<String> notes = java.util.Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        Connection target;
        Connection client;
        Thread runner;
        volatile String state = "starting";
        volatile String error;
        volatile Integer line;
        volatile int breakpoint;
        volatile int reason;
        volatile int stackDepth;
        volatile String curOwner;
        volatile String curName;
        volatile List<String> columns = new ArrayList<>();
        volatile List<List<Object>> rows = new ArrayList<>();
        volatile int updateCount = -1;
        volatile List<DbExecutorService.Cursor> outCursors = List.of();
        volatile List<String> warnings = List.of();
        volatile List<String> output = List.of();
        volatile boolean stopRequested;
        volatile boolean callDone;
        volatile boolean tailCaptured;
        volatile Long callFinishedAt;
        volatile long touched = System.currentTimeMillis();

        Session(String token, long envId, String dbType, String sql, List<Object> values,
                List<DbExecutorService.OutParam> outs, String owner, String pkg, String name) {
            this.token = token;
            this.envId = envId;
            this.dbType = dbType;
            this.sql = sql;
            this.values = values;
            this.outs = outs;
            // 调用语句里自带对象全名；这一份只为断点的 PROGRAM_INFO（源码行与包体身份）。
            this.owner = owner;
            this.pkg = pkg;
            this.name = name;
        }
    }
}
