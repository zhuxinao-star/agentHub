package com.agenthub.sq;

import org.springframework.web.bind.annotation.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SQL 台的接口层：数据源维护（挂在「工具箱」下也用这一份）、执行、危险预检、源码/参数/单格全文。
 *
 * <p>执行仍只有一条通道 {@code POST /api/db-test}（→ {@link DbExecutorService#runSql}），
 * 界面上的手写执行、批量执行、骨架试跑、编译定位都走它，闸门/超时/行数上限只有一份。
 * 数据源从测试平台的「环境」收窄成 SQL 台自己的 {@code sq_environments}：没有项目归属，
 * 密码用 {@link CryptoService} 加密落盘。
 */
@RestController
public class SqController {

    private static final Logger LOG = LoggerFactory.getLogger(SqController.class);

    private final SqJdbc jdbc;
    private final CryptoService crypto;
    private final DbExecutorService dbExecutor;
    private final SourceLocatorService sourceLocator;
    private final DbDebugService dbDebug;

    public SqController(SqJdbc jdbc, CryptoService crypto, DbExecutorService dbExecutor,
                        SourceLocatorService sourceLocator, DbDebugService dbDebug) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.dbExecutor = dbExecutor;
        this.sourceLocator = sourceLocator;
        this.dbDebug = dbDebug;
    }

    // ---------------------------------------------------------------- 数据源

    @GetMapping("/api/sq/datasources")
    public Map<String, Object> datasources() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, name, db_url, db_user, db_type, allow_ddl_commit FROM sq_environments ORDER BY id");
            for (Map<String, Object> r : rows) r.put("db_type_eff", SqlConsoleService.dbTypeOf(r));
            return Map.of("ok", true, "environments", rows);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/sq/datasources")
    public Map<String, Object> saveDatasource(@RequestBody Map<String, Object> body) {
        Long id = body.get("id") instanceof Number n ? n.longValue() : null;
        String name = body.get("name") == null ? null : String.valueOf(body.get("name")).trim();
        String dbUrl = body.get("dbUrl") == null ? null : String.valueOf(body.get("dbUrl")).trim();
        String dbUser = body.get("dbUser") == null ? null : String.valueOf(body.get("dbUser")).trim();
        String dbPass = body.get("dbPassword") == null ? null : String.valueOf(body.get("dbPassword"));
        String dbType = body.get("dbType") == null ? "" : String.valueOf(body.get("dbType")).trim();
        boolean allowDdl = Boolean.TRUE.equals(body.get("allowDdlCommit"));
        String bad = checkShape(name, dbUrl, dbType);
        if (bad != null) return Map.of("ok", false, "error", bad);
        try {
            if (id == null) {
                String dup = duplicateName(name, null);
                if (dup != null) return Map.of("ok", false, "error", dup);
                long now = System.currentTimeMillis();
                jdbc.update("INSERT INTO sq_environments(name, db_url, db_user, db_password_enc, db_type, "
                                + "allow_ddl_commit, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)",
                        name, dbUrl, dbUser, crypto.encrypt(dbPass), dbType, allowDdl ? 1 : 0, now, now);
                return Map.of("ok", true);
            }
            List<Map<String, Object>> cur = jdbc.queryForList("SELECT id FROM sq_environments WHERE id=?", id);
            if (cur.isEmpty()) return Map.of("ok", false, "error", "数据源不存在（可能已被删掉了），请刷新列表重试");
            String dup = duplicateName(name, id);
            if (dup != null) return Map.of("ok", false, "error", dup);
            List<Object> args = new ArrayList<>();
            StringBuilder sql = new StringBuilder("UPDATE sq_environments SET name=?, db_url=?, db_user=?");
            args.add(name); args.add(dbUrl); args.add(dbUser);
            // 口令留空＝不修改（界面不会回显旧口令）：这是「没传新值」而不是「把口令清空」。
            if (dbPass != null && !dbPass.isBlank()) {
                sql.append(", db_password_enc=?");
                args.add(crypto.encrypt(dbPass));
            }
            sql.append(", db_type=?, allow_ddl_commit=?, updated_at=? WHERE id=?");
            args.add(dbType); args.add(allowDdl ? 1 : 0); args.add(System.currentTimeMillis()); args.add(id);
            jdbc.update(sql.toString(), args.toArray());
            return Map.of("ok", true, "id", id);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @DeleteMapping("/api/sq/datasources/{id}")
    public Map<String, Object> deleteDatasource(@PathVariable long id) {
        try {
            jdbc.update("DELETE FROM sq_column_cache WHERE env_id=?", id);
            jdbc.update("DELETE FROM sq_routine_cache WHERE env_id=?", id);
            jdbc.update("DELETE FROM sq_environments WHERE id=?", id);
            return Map.of("ok", true);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/sq/datasources/{id}/check")
    public Map<String, Object> checkDatasource(@PathVariable long id) {
        try {
            return dbExecutor.check(id);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    /** 只拦真会坏事的两条：名称必填、URL 必须是 JDBC 串；其余按用户填的原样存。 */
    private static String checkShape(String name, String dbUrl, String dbType) {
        if (name == null || name.isBlank()) return "名称不能为空";
        if (dbUrl == null || dbUrl.isBlank()) return "数据库 URL 不能为空（例：jdbc:dm://主机:5236）";
        if (!dbUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:"))
            return "数据库 URL 要写成 JDBC 串（例：jdbc:dm://主机:5236、jdbc:oracle:thin:@主机:1521/服务名）；"
                    + "现在填的是「" + dbUrl + "」，不是 jdbc: 开头";
        if (!dbType.isBlank() && !SqlConsoleService.DB_TYPES.contains(dbType))
            return "库类型「" + dbType + "」不在本平台认得的那几家（"
                    + String.join("、", SqlConsoleService.DB_TYPES) + "）里——先选一家，或留空按 JDBC 串自动认";
        return null;
    }

    private String duplicateName(String name, Long excludeId) throws Exception {
        List<Map<String, Object>> hit = jdbc.queryForList(
                "SELECT id FROM sq_environments WHERE name=? AND id<>?", name, excludeId == null ? -1L : excludeId);
        return hit.isEmpty() ? null : "已有一个同名的数据源「" + name + "」，改个名或直接用那一个";
    }

    // ---------------------------------------------------------------- 执行

    @PostMapping("/api/db-test")
    @SuppressWarnings("unchecked")
    public Map<String, Object> dbTest(@RequestBody Map<String, Object> body) {
        long envId;
        try {
            envId = ((Number) body.get("envId")).longValue();
        } catch (Exception e) {
            return Map.of("ok", false, "error", "没带 envId（先在上面选一条数据源）");
        }
        String sql = body.get("sql") == null ? null : String.valueOf(body.get("sql"));
        List<Object> values = body.get("values") instanceof List<?> l ? (List<Object>) l : List.of();
        boolean allowCommit = Boolean.TRUE.equals(body.get("allowCommit"));
        boolean isProcedure = Boolean.TRUE.equals(body.get("isProcedure"));
        boolean wantNotes = Boolean.TRUE.equals(body.get("wantNotes"));
        boolean hazardAck = Boolean.TRUE.equals(body.get("hazardAck"));
        DbExecutorService.DbResult r = dbExecutor.runSql(envId, sql, values, allowCommit, isProcedure,
                outParamsOf(body.get("outParams")), wantNotes, hazardAck);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("error", r.error());
        out.put("diag", diagOf(r.diag()));
        out.put("notice", r.notice());
        out.put("columns", r.columns() == null ? List.of() : r.columns());
        out.put("rows", r.rows() == null ? List.of() : r.rows());
        out.put("updateCount", r.updateCount());
        out.put("committed", r.committed());
        out.put("latencyMs", r.latencyMs());
        out.put("outCursors", cursorSets(r, false));
        out.put("columnNotes", columnNotesJson(r));
        out.put("hazard", r.hazard());

        // 库执行成功 ≠ 过程成功：按可配白名单认错误码列，命中后做一次只读定位（不重跑、不写目标库）。
        java.util.Set<String> bizCols = BizErrorScanner.whitelistFrom(jdbc);
        List<BizErrorScanner.Hit> biz = r.ok() ? BizErrorScanner.scanRun(r, bizCols) : List.of();
        out.put("bizErrors", BizErrorScanner.toJson(biz));
        out.put("bizWhitelist", new ArrayList<>(bizCols));
        Map<String, Object> locate = null;
        if (!biz.isEmpty()) {
            List<String> texts = new ArrayList<>();
            for (var h : biz) if (h.message() != null) texts.add(h.message());
            texts.addAll(r.diag().chain());
            try {
                locate = sourceLocator.locate(envId, sql, texts, r.diag().frames());
            } catch (Exception e) {
                locate = Map.of("ok", false, "note", "定位这一步自己出错了：" + e);
            }
        }
        out.put("locate", locate);

        // 执行留痕（只留哪条数据源、语句、成没成、几毫秒、几行），供结果区「最近执行」回看。
        long runId = 0;
        try {
            jdbc.update("INSERT INTO sq_runs(env_id, sql, ok, rows, latency_ms, error, created_at) VALUES (?,?,?,?,?,?,?)",
                    envId, sql, r.ok() ? 1 : 0, r.rows() == null ? 0 : r.rows().size(),
                    r.latencyMs(), errorForRun(r), System.currentTimeMillis());
            runId = jdbc.queryForObject("SELECT MAX(id) FROM sq_runs", Long.class);
        } catch (Exception e) {
            // 留痕失败不改执行结果：执行本身已经发生，界面不该因为平台库写不进去就说语句没跑。
            // 但不能只当没发生——上一次这里的异常被静默吞掉，结果区的「全部直测记录」入口一直不出现。
            LOG.warn("SQL 台执行留痕没写成（执行结果照常返回）：{}", String.valueOf(e));
        }
        out.put("runId", runId);
        return out;
    }

    /** 执行计划（第八十七批，用户点单）：只读、不执行语句。回包沿用 /api/db-test 的形状（ok/error/diag/columns/rows/latencyMs），
     *  结果区照旧能画；多带 plan/dbType/sent——界面上要说清「实际发进库的是哪一句」。不留 sq_runs 痕（它不是一次执行）。 */
    @PostMapping("/api/db-explain")
    public Map<String, Object> dbExplain(@RequestBody Map<String, Object> body) {
        long envId;
        try {
            envId = ((Number) body.get("envId")).longValue();
        } catch (Exception e) {
            return Map.of("ok", false, "error", "没带 envId（先在上面选一条数据源）");
        }
        String sql = body.get("sql") == null ? null : String.valueOf(body.get("sql"));
        List<Object> values;
        try {
            @SuppressWarnings("unchecked")
            List<Object> v = body.get("values") instanceof List<?> l ? (List<Object>) l : List.of();
            values = v;
        } catch (ClassCastException e) {
            values = List.of();
        }
        DbExecutorService.DbResult r = dbExecutor.explain(envId, sql, values);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("error", r.error());
        out.put("diag", diagOf(r.diag()));
        out.put("notice", r.notice());
        out.put("columns", r.columns() == null ? List.of() : r.columns());
        out.put("rows", r.rows() == null ? List.of() : r.rows());
        out.put("latencyMs", r.latencyMs());
        out.put("plan", true);
        out.put("envId", envId);
        return out;
    }

    /** 留痕里的报错要带完整驱动报错链：只存主错，事后回看又回到「只知道存储过程报错了」。 */
    private static String errorForRun(DbExecutorService.DbResult r) {
        String err = r.error();
        if (err != null && r.diag() != null && r.diag().chain().size() >= 2)
            err = err + "\n—— 驱动回传的完整报错链 ——\n" + String.join("\n", r.diag().chain());
        return err;
    }

    @GetMapping("/api/sq/runs")
    public Map<String, Object> runs(@RequestParam(defaultValue = "20") int limit) {
        try {
            int cap = Math.max(1, Math.min(limit, 200));
            return Map.of("ok", true, "runs", jdbc.queryForList(
                    "SELECT id, env_id, sql, ok, rows, latency_ms, error, created_at FROM sq_runs "
                            + "ORDER BY id DESC LIMIT ?", cap));
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * 业务错误码列名（全局一条，不是每条数据源各一份）：
     * 没写过这一行＝从没定制过（走默认词），写过但留空＝用户主动关掉判定——这两种必须分得开。
     * 原来在测试平台的「系统设置」页里，迁进来后挂在「工具箱 → 数据源维护」这张卡上。
     */
    @GetMapping("/api/sq/biz-columns")
    public Map<String, Object> bizColumns() {
        try {
            List<String> got = jdbc.queryForList(
                    "SELECT value FROM sq_settings WHERE key=?", String.class, BizErrorScanner.SETTINGS_KEY);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("customized", !got.isEmpty());
            m.put("value", got.isEmpty() ? null : got.get(0));
            m.put("effective", new ArrayList<>(BizErrorScanner.whitelistFrom(jdbc)));
            m.put("defaults", BizErrorScanner.DEFAULT_WHITELIST);
            return m;
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/sq/biz-columns")
    public Map<String, Object> saveBizColumns(@RequestBody Map<String, Object> body) {
        try {
            boolean reset = Boolean.TRUE.equals(body.get("reset"));
            if (reset) {
                jdbc.update("DELETE FROM sq_settings WHERE key=?", BizErrorScanner.SETTINGS_KEY);
            } else {
                String v = body.get("value") == null ? "" : String.valueOf(body.get("value")).trim();
                jdbc.update("INSERT INTO sq_settings(key, value) VALUES(?, ?) "
                        + "ON CONFLICT(key) DO UPDATE SET value=excluded.value", BizErrorScanner.SETTINGS_KEY, v);
            }
            return bizColumns();
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    /** 整批预检：各问一遍「这条要不要用户逐字看过才放行」，一条都不执行。 */
    @PostMapping("/api/db-hazard-check")
    public Map<String, Object> dbHazardCheck(@RequestBody Map<String, Object> body) {
        Object envRaw = body.get("envId");
        if (!(envRaw instanceof Number n)) {
            return Map.of("ok", false, "error", "没带 envId（这条数据源都没选，预检无从判起）", "items", List.of());
        }
        List<String> stmts = new ArrayList<>();
        if (body.get("stmts") instanceof List<?> raw) {
            for (Object o : raw) if (o != null) stmts.add(String.valueOf(o));
        }
        if (stmts.isEmpty()) {
            return Map.of("ok", false, "error", "一条语句都没带过来，预检没向库发任何东西", "items", List.of());
        }
        boolean allowCommit = Boolean.TRUE.equals(body.get("allowCommit"));
        boolean isProcedure = Boolean.TRUE.equals(body.get("isProcedure"));
        try {
            return dbExecutor.checkHazards(n.longValue(), stmts, allowCommit, isProcedure);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()), "items", List.of());
        }
    }

    @GetMapping("/api/db-proc-source")
    public Map<String, Object> dbProcSource(@RequestParam long envId, @RequestParam String path, @RequestParam int line) {
        try {
            return sourceLocator.sourceWindow(envId, path, line);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-object-source")
    public Map<String, Object> dbObjectSource(@RequestBody Map<String, Object> body) {
        long envId = ((Number) body.getOrDefault("envId", 0)).longValue();
        Object p = body.get("path"), s = body.get("sql"), hl = body.get("hitLine");
        boolean wantErrors = Boolean.TRUE.equals(body.get("wantErrors"));
        try {
            return sourceLocator.objectSource(envId, p == null ? null : String.valueOf(p),
                    s == null ? null : String.valueOf(s), hl instanceof Number n ? n.intValue() : 0, wantErrors);
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-proc-params")
    public Map<String, Object> dbProcParams(@RequestBody Map<String, Object> body) {
        long envId = ((Number) body.getOrDefault("envId", 0)).longValue();
        Object p = body.get("path"), s = body.get("sql");
        try {
            return sourceLocator.procParams(envId, p == null ? null : String.valueOf(p),
                    s == null ? null : String.valueOf(s));
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()), "params", List.of());
        }
    }

    @PostMapping("/api/db-cell-full")
    @SuppressWarnings("unchecked")
    public Map<String, Object> dbCellFull(@RequestBody Map<String, Object> body) {
        long envId = ((Number) body.getOrDefault("envId", 0)).longValue();
        String sql = body.get("sql") == null ? null : String.valueOf(body.get("sql"));
        List<Object> values = body.get("values") instanceof List<?> l ? (List<Object>) l : List.of();
        Object col = body.get("column"), row = body.get("row"), cs = body.get("charset"), sh = body.get("shown");
        if (!(row instanceof Number n)) {
            return Map.of("ok", false, "error", "没带行号（要界面这一行的序号，从 1 开始），没向库发任何东西");
        }
        try {
            return dbExecutor.cellFullText(envId, sql, values, col == null ? null : String.valueOf(col),
                    n.intValue(), cs == null ? null : String.valueOf(cs), sh == null ? null : String.valueOf(sh));
        } catch (Exception e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        }
    }

    // ---------------------------------------------------------------- 调试（第 95 轮）

    /**
     * 调试通道：能力探测、源码、单步生命周期、跟踪执行。
     * 单步只对 Oracle／达梦放行（服务端 DBMS_DEBUG）；六种库都能走 {@code /api/db-debug/trace}。
     */
    @GetMapping("/api/db-debug/caps")
    public Map<String, Object> dbDebugCaps(@RequestParam long envId) {
        try {
            return dbDebug.caps(envId);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "能力探测没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/source")
    public Map<String, Object> dbDebugSource(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.source(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "读源码没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/start")
    public Map<String, Object> dbDebugStart(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.start(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "调试会话没起来：" + String.valueOf(e.getMessage()));
        }
    }

    /**
     * 把一个 Oracle 对象重编译成调试版（ALTER ... COMPILE DEBUG）。只在前端「编译调试版并重试」
     * 按钮被用户点击时调用；start 里绝不自动发这条 DDL。
     */
    @PostMapping("/api/db-debug/compile-debug")
    public Map<String, Object> dbDebugCompileDebug(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.compileDebug(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "编译调试版没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/control")
    public Map<String, Object> dbDebugControl(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.control(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "调试控制没成：" + String.valueOf(e.getMessage()));
        }
    }

    @GetMapping("/api/db-debug/state")
    public Map<String, Object> dbDebugState(@RequestParam String token) {
        try {
            return dbDebug.state(token);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "取调试状态没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/stop")
    public Map<String, Object> dbDebugStop(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.stop(body.get("token") == null ? null : String.valueOf(body.get("token")));
        } catch (Exception e) {
            return Map.of("ok", false, "error", "停调试没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/value")
    public Map<String, Object> dbDebugValue(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.value(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "读变量没成：" + String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/db-debug/trace")
    public Map<String, Object> dbDebugTrace(@RequestBody Map<String, Object> body) {
        try {
            return dbDebug.trace(body);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "跟踪执行没成：" + String.valueOf(e.getMessage()));
        }
    }

    // ---------------------------------------------------------------- 响应整形

    private static List<Map<String, Object>> columnNotesJson(DbExecutorService.DbResult r) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var n : r.columnNotes()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", n.label());
            m.put("comment", n.comment());
            m.put("table", n.table());
            m.put("column", n.column());
            m.put("reason", n.reason());
            m.put("type", n.type());
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> diagOf(DbExecutorService.Diag d) {
        List<Map<String, Object>> frames = new ArrayList<>();
        if (d != null) for (DbExecutorService.Frame f : d.frames()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", f.path());
            m.put("line", f.line());
            m.put("raw", f.raw());
            m.put("scope", f.scope());
            frames.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("chain", d == null ? List.of() : d.chain());
        out.put("frames", frames);
        return out;
    }

    private static List<DbExecutorService.OutParam> outParamsOf(Object raw) {
        List<DbExecutorService.OutParam> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return out;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Object slot = m.get("slot");
            if (!(slot instanceof Number n)) continue;
            out.add(new DbExecutorService.OutParam(n.intValue(),
                    m.get("name") == null ? null : String.valueOf(m.get("name")),
                    m.get("type") == null ? null : String.valueOf(m.get("type"))));
        }
        return out;
    }

    private static List<Map<String, Object>> cursorSets(DbExecutorService.DbResult r, boolean forSnapshot) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var c : r.outCursors()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", c.name());
            m.put("slot", c.slot());
            m.put("columns", c.columns());
            m.put("rowCount", c.rows().size());
            m.put("rows", forSnapshot ? c.rows().stream().limit(20).toList() : c.rows());
            out.add(m);
        }
        return out;
    }
}
