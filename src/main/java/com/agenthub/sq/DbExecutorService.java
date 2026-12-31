package com.agenthub.sq;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * DB 执行器（免启动直测）：参数绑定执行 SQL 模板 / 存储过程。
 * 保护机制：语句黑名单、超时、行数上限、默认事务回滚（提交需显式确认 + 审计）。
 */
public class DbExecutorService {
    /** 单次执行最多回这么多行（第 56 轮 SQL 台沿用同一口径，界面上截断要恒显） */
    public static final int MAX_ROWS = 500;
    /** 送进库的语句跑这么久就掐（两条通道同一个值）；界面要说上限就只能从这里取，别自己抄一个 10 */
    public static final int QUERY_TIMEOUT_SEC = 10;
    private final CryptoService crypto;
    private final SqJdbc jdbc;
    private final SqlConsoleService console;
    public DbExecutorService(CryptoService crypto, SqJdbc jdbc, SqlConsoleService console) {
        this.crypto = crypto;
        this.jdbc = jdbc;
        this.console = console;
    }
    public record DbResult(boolean ok, String error, List<String> columns, List<List<Object>> rows,
                           int updateCount, boolean committed, long latencyMs, String notice,
                           List<Cursor> outCursors, Diag diag,
                           List<SqlConsoleService.ColumnNote> columnNotes, Map<String, Object> hazard) {
        /** 没有出参游标的常规通道（钩子 SQL、用例执行、断言）仍按 8 参调用，不必各自补一个空列表 */
        public DbResult(boolean ok, String error, List<String> columns, List<List<Object>> rows,
                        int updateCount, boolean committed, long latencyMs, String notice) {
            this(ok, error, columns, rows, updateCount, committed, latencyMs, notice, List.of(), Diag.NONE,
                    List.of(), null);
        }
        /** 老的两件扩展（游标 + 报错链）调用方不必再补注释与危险两项 */
        public DbResult(boolean ok, String error, List<String> columns, List<List<Object>> rows,
                        int updateCount, boolean committed, long latencyMs, String notice,
                        List<Cursor> outCursors, Diag diag) {
            this(ok, error, columns, rows, updateCount, committed, latencyMs, notice, outCursors, diag,
                    List.of(), null);
        }
    }
    /**
     * 报错诊断（第 23b 轮）：驱动愿意给多少就收多少，一条都不编。
     * chain 是完整消息链（主错 + 后续每条），frames 是从里解析出的库内栈帧。
     * 成因：Oracle/达梦把 PL/SQL 调用栈放在 {@code SQLException.getNextException()} 里，
     * 老代码只顺 Java 的 cause 链走，行号全被丢了，界面上就只剩一句"存储过程返回的报错原因"。
     */
    public record Diag(List<String> chain, List<Frame> frames) {
        public static final Diag NONE = new Diag(List.of(), List.of());
    }
    /**
     * 一个位置事实，两档 scope 绝不混说：
     * {@link #SCOPE_OBJECT}＝库内那个对象自己源码的第 N 行（能向库里补发一条只读查询取原文）；
     * {@link #SCOPE_STATEMENT}＝这次送进库的那条语句自己的第 N 行（原文就在用户框里，库里没有这么一个对象可查）。
     * 第五十八轮实测到的达梦原话「第3 行附近出现错误:」属于后一种：老代码只认 Oracle 那两种形状，
     * 结果达梦明说了的行号整条被丢掉，界面上只剩一句报错原因（本轮就是为这件事补的）。
     */
    public record Frame(String path, int line, String raw, String scope) {
        public static final String SCOPE_OBJECT = "object";
        public static final String SCOPE_STATEMENT = "statement";
    }
    /** 存储过程回传的游标出参：一个出参一张表（主结果集放不下多份列名，硬塞成一列字符串就是上一轮那个报错的成因） */
    public record Cursor(String name, int slot, List<String> columns, List<List<Object>> rows) {}
    /** 出参声明：第 slot 个 {@code ?} 是出参，type 为占位符自己写的 jdbcType 名（CURSOR / VARCHAR / …）。
     *  来源是 db_objects.dynamic_body 读取期派生，不是让人在界面上手填类型。 */
    public record OutParam(int slot, String name, String type) {}
    /** 认得出的 jdbcType → java.sql.Types。认不出的直接拒绝执行并说清是哪一位——不猜类型。 */
    private static final Map<String, Integer> JDBC_TYPES = Map.ofEntries(
            Map.entry("CURSOR", Types.REF_CURSOR), Map.entry("REF_CURSOR", Types.REF_CURSOR),
            Map.entry("VARCHAR", Types.VARCHAR), Map.entry("NVARCHAR", Types.NVARCHAR),
            Map.entry("CHAR", Types.CHAR), Map.entry("CLOB", Types.CLOB),
            Map.entry("INTEGER", Types.INTEGER), Map.entry("INT", Types.INTEGER),
            Map.entry("BIGINT", Types.BIGINT), Map.entry("SMALLINT", Types.SMALLINT),
            Map.entry("DECIMAL", Types.DECIMAL), Map.entry("NUMERIC", Types.NUMERIC),
            Map.entry("FLOAT", Types.FLOAT), Map.entry("DOUBLE", Types.DOUBLE),
            Map.entry("DATE", Types.DATE), Map.entry("TIME", Types.TIME), Map.entry("TIMESTAMP", Types.TIMESTAMP),
            Map.entry("BOOLEAN", Types.BOOLEAN), Map.entry("BINARY", Types.BINARY),
            Map.entry("VARBINARY", Types.VARBINARY), Map.entry("BLOB", Types.BLOB));
    /** {@link #JDBC_TYPES} 认得的那些名字，按界面下拉的次序摆一份出来（第 56 轮 SQL 台的出参类型下拉用）。
     *  这份清单只有一个用途：让界面别自己抄一份——抄了就迟早和上面那张表对不上。 */
    public static final List<String> OUT_TYPE_NAMES = List.of(
            "VARCHAR", "NVARCHAR", "CHAR", "CLOB",
            "INTEGER", "INT", "BIGINT", "SMALLINT", "DECIMAL", "NUMERIC", "FLOAT", "DOUBLE",
            "DATE", "TIME", "TIMESTAMP", "BOOLEAN", "BINARY", "VARBINARY", "BLOB",
            "CURSOR", "REF_CURSOR");
    /** 六库 DDL 行为矩阵（04-补齐 §3.1）：DDL 是否可回滚；TiDB 无存储过程。SQL 台的能力说明读这一份。 */
    public static final Map<String, Boolean> DDL_ROLLBACKABLE = Map.of(
            "mysql", false, "tidb", false, "oracle", false, "dm", false,
            "sqlserver", true, "opengauss", true, "gauss-mysql", false,
            // 第 56 轮实测补的：SQLite 3.46 的 DDL 在事务里，回滚后表还在（DROP 被撤销，不是永久生效）
            "sqlite", true);
    /** 库类型识别（定位器与执行器共用一份，两处各写一遍迟早会分叉） */
    public static String typeOf(String url) {
        if (url == null) return null;
        String u = url.toLowerCase();
        if (u.startsWith("jdbc:dm")) return "dm";
        if (u.startsWith("jdbc:oracle")) return "oracle";
        if (u.startsWith("jdbc:sqlserver")) return "sqlserver";
        if (u.startsWith("jdbc:opengauss") || u.startsWith("jdbc:postgresql")
                || u.startsWith("jdbc:tdsql-pg") || u.startsWith("jdbc:tdsqlpg")) return "opengauss";
        if (u.startsWith("jdbc:mysql")) return "mysql";
        return null;
    }
    /** 环境连接直测 SQL。params 为按顺序的绑定值；allowCommit=true 时不回滚（需页面二次确认）。 */
    public DbResult runSql(long envId, String sql, List<Object> params, boolean allowCommit, boolean isProcedure) {
        return runSql(envId, sql, params, allowCommit, isProcedure, List.of());
    }
    /** outParams：这一批 ? 里哪几位是出参（存储过程的 REF CURSOR 等）。不声明就全按入参绑定——那正是达梦
     *  在游标位上 setObject(null) 抛 {@code paramDesc.cursorStmt is null} 的成因。 */
    public DbResult runSql(long envId, String sql, List<Object> params, boolean allowCommit, boolean isProcedure,
                           List<OutParam> outParams) {
        return runSql(envId, sql, params, allowCommit, isProcedure, outParams, false, false);
    }
    /**
     * 第五十六轮 SQL 台的完整通道。两件都是纯加法，老调用方走上面的重载、行为一字不变：
     * <ul>
     *   <li>{@code wantNotes}：执行完在**同一条连接**上按解析出的表一趟查字典视图，把结果列的中文注释带回
     *       （{@link DbResult#columnNotes()}）；取不到注释的列逐条带原因。</li>
     *   <li>{@code hazardAck}：危险语句（DROP/TRUNCATE/GRANT/REVOKE，以及走提交通道的无 WHERE 整表
     *       UPDATE/DELETE）默认拒绝并回一份确认材料（{@link DbResult#hazard()}，含只读影响行数预估）；
     *       界面把语句全文给用户看过、他点了确认，才带着 {@code hazardAck=true} 再发一次。</li>
     * </ul>
     */
    public DbResult runSql(long envId, String sql, List<Object> params, boolean allowCommit, boolean isProcedure,
                           List<OutParam> outParams, boolean wantNotes, boolean hazardAck) {
        // 结尾那颗分号是客户端的语句分隔符，不属于 SQL：不脱掉，Oracle／达梦在 prepare 这一步就报错，
        // 而多语句通路切开时已经不带它——两条路必须在这一点上同源。整条是 PL/SQL 块时那一颗是块的收尾，
        // 不能脱（该不该脱的判据只有一份，见 SqlConsoleService.stripTrailingDelimiter）
        sql = SqlConsoleService.stripTrailingDelimiter(sql);
        if (sql == null || sql.isBlank()) {
            return new DbResult(false, "SQL 为空", null, null, 0, false, 0, null);
        }
        EnvRef er = envRef(envId);
        if (er.error() != null) {
            return new DbResult(false, er.error(), null, null, 0, false, 0, null);
        }
        Map<String, Object> env = er.env();
        String dbUrl = (String) env.get("db_url");
        String user = (String) env.get("db_user");
        String pass = er.password();
        // 危险语句的认定只有一份实现（SqlConsoleService）：黑名单关键字与 P1-10 全表护栏都从那里出
        SqlConsoleService.Hazard hazard = console.hazardOf(sql, isProcedure);
        long begin = System.currentTimeMillis();
        // 第 67 轮：这条要不要确认只问一处（ackGate），执行通道与整批预检同一条闸。
        // 闸挪到建连接之前：确认材料是纯形状判断就能给的，不该先摸一次库才告诉用户「这条要你看清」
        Ack ack = ackGate(hazard, env, sql, allowCommit, hazardAck);
        if (ack != null) {
            Map<String, Object> hz = ack.hazard();
            if ("full-table-dml".equals(hz.get("kind"))) {
                // 这一档的确认材料要在库上只读数一次行数；数不到就照实说数不到，不猜
                try (Connection est = DriverManager.getConnection(dbUrl, user, pass)) {
                    hz.putAll(console.estimateRows(est, sql));
                } catch (Exception e) {
                    hz.put("estimatedRows", null);
                    hz.put("estimateNote", "影响行数没取到：连不上这条数据源（" + rootMessage(e)
                            + "）——不猜，确认后仍按这条语句本身判断");
                }
            }
            return new DbResult(false, ack.message(), null, null, 0, false,
                    System.currentTimeMillis() - begin, null, List.of(), Diag.NONE, List.of(), hz);
        }
        // 报错要分清是「送进库之前停住」还是「库执行时库给的」。第五十八轮探针实测：绑定阶段停下时驱动回的是
        // 它自己的管道话（"Index 0 out of bounds for length 0"），界面上跟库里报错长得一样，用户会以为库答了这句。
        String stoppedBeforeDb = null;
        try (Connection conn = DriverManager.getConnection(dbUrl, user, pass)) {
            DdlFacts df = ddlFacts(env, sql);
            String dbType = df.dbType();
            String notice = null;
            if (df.isDdl()) {
                if (df.rollbackable()) {
                    // 可回滚库（sqlite/sqlserver/opengauss）：老路不变——勾提交就提交，不勾走事务真回滚
                    conn.setAutoCommit(allowCommit);
                    notice = allowCommit ? "DDL 已提交" : "DDL 在事务中执行，结束时回滚";
                } else if (df.envDisposable() && !hazardAck) {
                    // 环境已标记可弃库（allow_ddl_commit=1）：第 56 轮的直通路保留，不收走
                    conn.setAutoCommit(true);
                    notice = allowCommit ? "DDL 已提交，永久生效（不可回滚；本环境已标记可弃库）"
                            : "DDL 已提交，永久生效（不可回滚）——本环境已标记可弃库，勾不勾【提交更改】都一样："
                              + "Oracle／达梦的 DDL 会隐式提交，事务里的「结束时回滚」对它无效";
                } else if (df.envDisposable()) {
                    conn.setAutoCommit(true);
                    notice = "DDL 已提交，永久生效（不可回滚）——本次过了确认弹屏，本环境已标记可弃库";
                } else {
                    // 不可回滚库 + 未标可弃库：没过闸的在上一步 ackGate 就停下了，走到这里必然是确认过的
                    conn.setAutoCommit(true);
                    notice = "DDL 已提交，永久生效（不可回滚）——本次过了确认弹屏";
                }
            } else {
                conn.setAutoCommit(allowCommit);
            }
            List<String> columns = new ArrayList<>();
            List<List<Object>> rows = new ArrayList<>();
            int[] bigCells = new int[1];   // 主结果集与出参游标共用一个计数：界面只能说"这次一共转了几格"
            int updateCount = -1;
            List<Cursor> outCursors = new ArrayList<>();
            List<String> unread = new ArrayList<>();
            boolean truncated = false;
            if (isProcedure) {
                Map<Integer, OutParam> outs = new TreeMap<>();
                String outErr = collectOuts(outParams, params, outs);
                if (outErr != null) {
                    return new DbResult(false, outErr, null, null, 0, false,
                            System.currentTimeMillis() - begin, null);
                }
                stoppedBeforeDb = "准备这条语句";
                try (CallableStatement cs = conn.prepareCall(sql)) {
                    stoppedBeforeDb = "绑定参数";
                    int n = 1;
                    for (Object p : params) {
                        stoppedBeforeDb = "绑定第 " + n + " 位";
                        OutParam o = outs.get(n);
                        if (o == null) {
                            cs.setObject(n, p);
                        } else {
                            if (isCursor(o.type())) registerCursor(cs, n);
                            else cs.registerOutParameter(n, JDBC_TYPES.get(o.type()));
                            // 出参位还带了标量值 = INOUT，注册之后仍要把值送进去
                            if (p != null && !(p instanceof Map<?, ?>) && !isCursor(o.type())) cs.setObject(n, p);
                        }
                        n++;
                    }
                    stoppedBeforeDb = "设置查询超时";
                    cs.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    stoppedBeforeDb = null;
                    boolean hasRs = cs.execute();
                    if (hasRs) {
                        try (ResultSet rs = cs.getResultSet()) {
                            truncated = readResultSet(rs, columns, rows, bigCells);
                        }
                    } else {
                        updateCount = cs.getUpdateCount();
                    }
                    for (OutParam o : outs.values()) {
                        if (isCursor(o.type())) {
                            List<String> cc = new ArrayList<>();
                            List<List<Object>> rr = new ArrayList<>();
                            try (ResultSet rs = cursorOf(cs, o.slot())) {
                                if (rs == null) unread.add(o.name());
                                else readResultSet(rs, cc, rr, bigCells);
                            }
                            outCursors.add(new Cursor(o.name(), o.slot(), cc, rr));
                        } else {
                            columns.add("OUT#" + o.slot());
                            List<Object> row = new ArrayList<>();
                            // 真 NULL 就回 null：早先 String.valueOf(...) 会把「库里这个出参是 NULL」显示成字符串 "null"
                            JdbcCell.Cell oc = JdbcCell.of(cs.getObject(o.slot()));
                            if (oc.bigField()) bigCells[0]++;
                            row.add(oc.value() == null ? null : String.valueOf(oc.value()));
                            rows.add(row);
                        }
                    }
                    if (!outCursors.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (Cursor c0 : outCursors) {
                            if (sb.length() > 0) sb.append("、");
                            sb.append(c0.name()).append(" ").append(c0.rows().size()).append(" 行");
                        }
                        notice = (notice == null ? "" : notice + "；") + "出参游标已回读：" + sb;
                        // 0 行有两种可能：库里真没数据、驱动压根没给回结果集。分不清就必须说出来。
                        if (!unread.isEmpty()) {
                            notice += "；其中 " + String.join("、", unread)
                                    + " 没回读到结果集（该驱动的游标回读入口不可用），不代表库里没有数据";
                        }
                    }
                }
            } else {
                stoppedBeforeDb = "准备这条语句";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    ps.setMaxRows(MAX_ROWS);
                    stoppedBeforeDb = "绑定参数";
                    int n = 1;
                    for (Object p : params) {
                        stoppedBeforeDb = "绑定第 " + n + " 位";
                        ps.setObject(n++, p);
                    }
                    stoppedBeforeDb = null;
                    boolean hasRs = ps.execute();
                    if (hasRs) {
                        try (ResultSet rs = ps.getResultSet()) {
                            truncated = readResultSet(rs, columns, rows, bigCells);
                        }
                    } else {
                        updateCount = ps.getUpdateCount();
                    }
                }
            }
            // 列注释要在收尾之前取：这条连接还开着，字典视图与刚才那次执行同库同账号
            List<SqlConsoleService.ColumnNote> columnNotes = List.of();
            if (wantNotes && !columns.isEmpty()) {
                try {
                    SqlConsoleService.Notes n = console.notesOn(conn, dbType, sql, columns);
                    columnNotes = n.notes();
                    notice = mergeNotice(notice, n.summary());
                } catch (Exception e) {
                    notice = mergeNotice(notice, "列注释没取到：" + rootMessage(e));
                }
            }
            if (truncated) {
                notice = mergeNotice(notice, "⚠ 结果超过 " + MAX_ROWS + " 行，这里只回了前 "
                        + MAX_ROWS + " 行（要全量请自己加 WHERE 或用导出）");
            }
            if (bigCells[0] > 0) {
                notice = mergeNotice(notice, "有 " + bigCells[0] + " 个大字段格（CLOB/BLOB/二进制/数组/驱动对象）"
                        + "按安全口径回显：文本只回前 " + JdbcCell.MAX_CHARS + " 字并带总长度，二进制只报字节数不回显；"
                        + "要看全文自己加 SUBSTR(列, 起点, 长度) 或 DBMS_LOB.SUBSTR 分段取");
            }
            // 仅在事务内做回滚/提交（DDL 自动提交模式下无需收尾）
            if (!conn.getAutoCommit()) {
                if (allowCommit) {
                    conn.commit();
                } else {
                    conn.rollback();
                }
                conn.setAutoCommit(true);
            }
            long latency = System.currentTimeMillis() - begin;
            if (hazard != null && "full-table-dml".equals(hazard.kind())) {
                notice = mergeNotice(notice, "⚠ 全表语句（无 WHERE 的 UPDATE/DELETE），本次"
                        + (allowCommit ? "已提交落库" : "已回滚未落库"));
            }
            // 隐式提交库的 DDL 早已永久生效：committed 按事实回 true，不然界面上「已回滚（库里不留痕）」是句谎话
            boolean committed = allowCommit || (df.isDdl() && !df.rollbackable());
            return new DbResult(true, null, columns, rows, updateCount, committed, latency, notice,
                    outCursors, Diag.NONE, columnNotes, null);
        } catch (Exception e) {
            Diag diag = collectDiag(e);
            String msg = rootMessage(e);
            String dbUrlLower = dbUrl == null ? "" : dbUrl.toLowerCase();
            if (msg != null && msg.contains("No suitable driver")) {
                if (dbUrlLower.startsWith("jdbc:dm")) {
                    msg = "达梦驱动未安装：请将 DmJdbcDriver18 jar 放入部署包 lib/ 目录后重启（驱动不在 Maven 中央仓库）";
                } else {
                    msg = "未找到对应数据库驱动，请确认部署包 lib/ 中包含该库的 JDBC 驱动";
                }
            }
            return new DbResult(false, bindStageNote(stoppedBeforeDb, readableDriverError(msg, e)), null, null, 0, false,
                    System.currentTimeMillis() - begin, null, List.of(), diag);
        }
    }

    // ---------------------------------------------------------------- 执行计划（第八十七批）
    /** 计划最多回这么多行：大计划的算子行数远多于普通查询结果，500 会把树尾截掉 */
    public static final int PLAN_MAX_ROWS = 2000;
    /** 只放行查询形状：计划本身不执行语句，但 INSERT/UPDATE/DELETE 前面加 EXPLAIN 在各家库上行为不一
     *  （有的只是不执行、有的照样跑），这里一律不放行，界面照实说。 */
    private static final java.util.Set<String> PLAN_HEADS = java.util.Set.of("SELECT", "WITH", "EXPLAIN");
    /** 各库型「在这条语句前面加什么」才回执行计划。SQL Server 不走前缀（见 explain 里单独那一步）。 */
    private static final Map<String, String> PLAN_PREFIX = Map.of(
            "oracle", "EXPLAIN PLAN FOR ",
            "dm", "EXPLAIN ",
            "mysql", "EXPLAIN ", "tidb", "EXPLAIN ", "gauss-mysql", "EXPLAIN ",
            "opengauss", "EXPLAIN ",
            "sqlite", "EXPLAIN QUERY PLAN ",
            "sqlserver", "");
    /** Oracle 的 EXPLAIN PLAN 只是把计划写进本会话的 PLAN_TABLE，正文要再读一次才看得见（固定语句，不含任何外部输入）。 */
    private static final String ORACLE_PLAN_READ =
            "SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY(NULL, NULL, 'TYPICAL'))";
    /** 达梦：EXPLAIN 的结果集里不回行，计划落在 SYSDBA.##PLAN_TABLE；取本会话里最新那一份（固定语句，不含任何外部输入）。 */
    private static final String DM_PLAN_READ = "SELECT LEVEL_ID, OPERATION, TAB_NAME, IDX_NAME, SCAN_TYPE, SCAN_RANGE,"
            + " ROW_NUMS, COST, FILTER, JOIN_COND FROM SYSDBA.##PLAN_TABLE"
            + " WHERE PLAN_ID = (SELECT MAX(PLAN_ID) FROM SYSDBA.##PLAN_TABLE) ORDER BY LEVEL_ID";

    /** 取一条查询的执行计划：只读、不执行语句、收尾必回滚。
     *  绑定值按 ? 位原样绑进去（和执行走同一份绑定表），Oracle 那一步写 PLAN_TABLE 的动作随事务一起回滚。 */
    public DbResult explain(long envId, String sql, List<Object> params) {
        long begin = System.currentTimeMillis();
        sql = SqlConsoleService.stripTrailingDelimiter(sql);
        if (sql == null || sql.isBlank()) {
            return new DbResult(false, "语句为空，没向库发任何东西", null, null, 0, false, 0, null);
        }
        String kw = LEAD_BLANK.matcher(sql).replaceFirst("").toUpperCase(java.util.Locale.ROOT)
                .split("[\\s(]", 2)[0];
        if (!PLAN_HEADS.contains(kw)) {
            return new DbResult(false, "执行计划只看 SELECT／WITH 开头的查询（这一条以「" + kw + "」开头）："
                    + "计划不执行语句，但增删改前面加 EXPLAIN 各家库行为不一，这里不放行", null, null, 0, false, 0, null);
        }
        EnvRef er = envRef(envId);
        if (er.error() != null) {
            return new DbResult(false, er.error(), null, null, 0, false, System.currentTimeMillis() - begin, null);
        }
        Map<String, Object> env = er.env();
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        if (dbType == null || !PLAN_PREFIX.containsKey(dbType)) {
            return new DbResult(false, "这家库（" + (dbType == null ? "未识别库类型" : dbType)
                    + "）还没接执行计划的写法：目前认 oracle、dm、mysql、tidb、gauss-mysql、opengauss、sqlserver、sqlite",
                    null, null, 0, false, System.currentTimeMillis() - begin, null);
        }
        String prefix = PLAN_PREFIX.get(dbType);
        // 前缀是按库型写死的常量，后面跟的就是你选中的那条语句本身
        String sent = prefix + sql;
        String stoppedBeforeDb = null;
        try (Connection conn = DriverManager.getConnection(dbUrl, (String) env.get("db_user"), er.password())) {
            conn.setAutoCommit(false);
            // Oracle 的 EXPLAIN PLAN 要往 PLAN_TABLE 写一行，只读事务会直接报 ORA-01456；达梦不设（实测它的计划走驱动
            // 专用通道）。语句形状已经在进门时卡成查询，这两家不开只读开关也落不下任何写操作。
            if (!"oracle".equals(dbType) && !"dm".equals(dbType)) {
                try { conn.setReadOnly(true); } catch (Exception ignore) { /* 这家库不认只读开关：语句形状已经卡成查询了 */ }
            }
            List<String> columns = new ArrayList<>();
            List<List<Object>> rows = new ArrayList<>();
            int[] bigCells = new int[1];
            boolean truncated = false;
            String dmNote = null;   // 达梦这一趟实际从哪拿到计划（结果集／消息链／计划表），取不到时照实说
            if ("oracle".equals(dbType)) {
                stoppedBeforeDb = "把计划写进 PLAN_TABLE";
                try (PreparedStatement ps = conn.prepareStatement(sent)) {
                    bind(ps, params);
                    ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    ps.execute();
                }
                stoppedBeforeDb = "读 PLAN_TABLE 里的计划正文";
                try (ResultSet rs = conn.createStatement().executeQuery(ORACLE_PLAN_READ)) {
                    truncated = readResultSet(rs, columns, rows, bigCells);
                }
            } else {
                if ("sqlserver".equals(dbType)) {
                    // SQL Server 没有 EXPLAIN 前缀：开关一开，下一条语句不执行、只回计划
                    stoppedBeforeDb = "打开 SHOWPLAN 开关";
                    try (var st = conn.createStatement()) { st.execute("SET SHOWPLAN_ALL ON"); }
                }
                // 达梦的 EXPLAIN 不走预编译通道（实测「执行未准备SQL语句」）：没有绑定值就用普通语句对象发；
                // 发完结果集里没回行时，再从它自己的计划表读这一份（固定语句，不含任何外部输入）
                if ("dm".equals(dbType) && params.isEmpty()) {
                    stoppedBeforeDb = "准备这条语句";
                    String dmHow = null;
                    try (var st = conn.createStatement()) {
                        st.setQueryTimeout(QUERY_TIMEOUT_SEC);
                        stoppedBeforeDb = null;
                        st.execute(sent);
                        // 达梦的计划正文不走结果集：驱动自己的 DmdbStatement.getExplain() 才拿得到（驱动是运行时
                        // 动态加载的 jar，不在编译类路径上，只能反射调）；取不到再退到消息链
                        String text = dmExplainText(st);
                        if (text != null && !text.isBlank()) {
                            columns.add("PLAN");
                            for (String line : text.split("\\r?\\n")) rows.add(new ArrayList<>(List.of(line)));
                        }
                        if (rows.isEmpty()) {
                            java.sql.SQLWarning w = st.getWarnings();
                            for (int wn = 0; w != null && wn < PLAN_MAX_ROWS; w = w.getNextWarning(), wn++) {
                                if (columns.isEmpty()) columns.add("PLAN");
                                rows.add(new ArrayList<>(List.of(w.getMessage())));
                            }
                        }
                    }
                    if (rows.isEmpty()) {
                        // 驱动方法也没给：再试它自己的计划表（不同账号对它的可见性不一样，读不到不算失败）
                        try (var st = conn.createStatement(); ResultSet rs = st.executeQuery(DM_PLAN_READ)) {
                            truncated = readResultSet(rs, columns, rows, bigCells);
                        } catch (Exception e) {
                            dmHow = "计划表没读到（" + rootMessage(e) + "）";
                        }
                    }
                    if (dmHow != null) dmNote = dmHow;
                } else {
                stoppedBeforeDb = "准备这条语句";
                try (PreparedStatement ps = conn.prepareStatement(sent)) {
                    ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    ps.setMaxRows(PLAN_MAX_ROWS);
                    bind(ps, params);
                    stoppedBeforeDb = null;
                    boolean hasRs = ps.execute();
                    if (hasRs) {
                        try (ResultSet rs = ps.getResultSet()) {
                            truncated = readResultSet(rs, columns, rows, bigCells);
                        }
                    }
                }
                }
            }
            conn.rollback();
            long latency = System.currentTimeMillis() - begin;
            String notice = truncated ? "⚠ 计划超过 " + PLAN_MAX_ROWS + " 行，这里只回了前 " + PLAN_MAX_ROWS + " 行"
                    : rows.isEmpty() ? "库没有回计划行（语句本身没报错）" : null;
            if (dmNote != null) notice = mergeNotice(notice, dmNote);
            return new DbResult(true, null, columns, rows, -1, false, latency, notice, List.of(), Diag.NONE);
        } catch (Exception e) {
            String msg = bindStageNote(stoppedBeforeDb, readableDriverError(rootMessage(e), e));
            if ("dm".equals(dbType) && params != null && !params.isEmpty()) {
                msg += "（达梦的 EXPLAIN 不认 ? 绑定位：先把值写进语句里再看计划）";
            }
            return new DbResult(false, msg,
                    null, null, 0, false, System.currentTimeMillis() - begin, null, List.of(), collectDiag(e));
        }
    }

    private static void bind(PreparedStatement ps, List<Object> params) throws java.sql.SQLException {
        int n = 1;
        for (Object p : params) ps.setObject(n++, p);
    }

    /** 达梦驱动的 getExplain()：不在编译类路径上，反射调；驱动没有这个方法、或它自己出错，都回 null（调用处照实说取不到）。 */
    private static String dmExplainText(java.sql.Statement st) {
        try {
            Object text = st.getClass().getMethod("getExplain").invoke(st);
            return text == null ? null : String.valueOf(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** 一条数据源在「发进库之前」要用的三件事实：环境行、解密后的口令、或一句人话的不可用原因。 */
    private record EnvRef(Map<String, Object> env, String password, String error) {}
    private EnvRef envRef(long envId) {
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return new EnvRef(null, null, "环境不存在");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) {
            return new EnvRef(null, null, "环境未配置数据库连接（db_url）");
        }
        // 解密单独兜一次：主密钥与存凭据时不是同一份时，CryptoService 抛的是 IllegalStateException，
        // 原来它在 try 之外，界面收到的是裸 500（一句人话都没有），而不是这条能看懂的失败结果
        try {
            return new EnvRef(env, crypto.decrypt((String) env.get("db_password_enc")), null);
        } catch (Exception e) {
            String why = rootMessage(e);
            return new EnvRef(null, null, "这条数据源的口令解密失败："
                    + (why == null || why.isBlank() ? e.getClass().getSimpleName() : why)
                    + "（多半是换了 data/master.key 或 PREFLIGHT_MASTER_KEY；请到「数据源与 SQL 台」重新录入这条连接的密码）");
        }
    }
    /**
     * DDL 在这条数据源上的四件事实：是不是 DDL、库类型、这类库的 DDL 能不能回滚、这条环境有没有标可弃库。
     * 「走不走 DDL 闸」「提示怎么说」「收尾报不报已提交」三处都从这里取，别各抄一份。
     */
    private record DdlFacts(boolean isDdl, String dbType, boolean rollbackable, boolean envDisposable) {}
    private DdlFacts ddlFacts(Map<String, Object> env, String sql) {
        String dbType = SqlConsoleService.dbTypeOf(env);
        return new DdlFacts(console.ddlStatement(sql), dbType,
                dbType == null || DDL_ROLLBACKABLE.getOrDefault(dbType, false),
                env.get("allow_ddl_commit") != null
                        && ((Number) env.get("allow_ddl_commit")).intValue() == 1);
    }
    /** 确认闸的判定结果：非 {@code null} ＝这条要用户逐字看过语句全文才放行。 */
    private record Ack(Map<String, Object> hazard, String message) {}
    /**
     * 第六十七轮把「这条要不要确认」收成一条闸：关键字级危险、提交通道下的整表 UPDATE/DELETE、
     * 以及第 66 轮那档「不可回滚库又没标可弃库的 DDL」都在这一处判。
     *
     * <p>执行通道与整批预检问同一个方法——两处各写一遍迟早对不上（第 64 轮「单条带分号报错、多条却正常」
     * 就是这么来的）。纯形状与环境属性判断，不开连接；影响行数预估要连接，由调用方按 {@code kind} 自己补。
     */
    private Ack ackGate(SqlConsoleService.Hazard hazard, Map<String, Object> env, String sql,
                        boolean allowCommit, boolean hazardAck) {
        if (hazardAck) return null;                 // 确认过的不再拦：语句全文已在弹屏上逐字摆给用户看过
        if (console.ackRequired(hazard, allowCommit)) {
            Map<String, Object> hz = new LinkedHashMap<>();
            hz.put("kind", hazard.kind());
            hz.put("detail", hazard.detail());
            hz.put("keywords", hazard.keywords());
            hz.put("statement", sql);
            hz.put("allowCommit", allowCommit);
            return new Ack(hz, "危险语句未确认，没有执行：" + hazard.detail());
        }
        DdlFacts df = ddlFacts(env, sql);
        if (df.isDdl() && !df.rollbackable() && !df.envDisposable()) {
            Map<String, Object> hz = new LinkedHashMap<>();
            hz.put("kind", "ddl-commit");
            hz.put("detail", "库类型 " + (df.dbType() == null ? "未知" : df.dbType())
                    + " 的 DDL 会隐式提交、永久生效且不可回滚（勾不勾【提交更改】都一样）");
            hz.put("keywords", List.of());
            hz.put("persisting", true);
            hz.put("statement", sql);
            return new Ack(hz, "DDL 未确认，没有执行：这类语句会隐式提交、永久生效。"
                    + "看过语句全文并确认后才会发进库");
        }
        return null;
    }
    /**
     * 第 67 轮整批预检：逐条回答「这条要不要用户确认」，一条都不执行——批量改表时界面据此摆**一颗**
     * 覆盖整批的确认弹屏，而不是像第 59 轮那样每条各弹一次、弹完还只补发那一条。
     *
     * <p>判定与执行通道是同一条闸（{@link #ackGate}），所以预检点名要确认的那几条，带
     * {@code hazardAck=true} 重发必放行；预检说不要的仍按原样发（绝不替用户确认他没看清的语句）。
     * 只有「无 WHERE 整表 UPDATE/DELETE」那档要为影响行数连一次库数 COUNT，且批次里真有它才连（只读）。
     */
    public Map<String, Object> checkHazards(long envId, List<String> stmts, boolean allowCommit, boolean isProcedure) {
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        EnvRef er = envRef(envId);
        if (er.error() != null) {
            out.put("ok", false);
            out.put("error", er.error());
            return out;
        }
        out.put("ok", true);
        Connection est = null;
        String estErr = null;
        try {
            for (int i = 0; i < stmts.size(); i++) {
                String sql = SqlConsoleService.stripTrailingDelimiter(stmts.get(i));
                Ack ack = ackGate(console.hazardOf(sql, isProcedure), er.env(), sql, allowCommit, false);
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("i", i);
                it.put("sql", sql);
                it.put("needAck", ack != null);
                if (ack != null) {
                    it.put("message", ack.message());
                    if ("full-table-dml".equals(ack.hazard().get("kind"))) {
                        if (est == null && estErr == null) {
                            try {
                                est = DriverManager.getConnection((String) er.env().get("db_url"),
                                        (String) er.env().get("db_user"), er.password());
                            } catch (Exception e) {
                                estErr = rootMessage(e);
                            }
                        }
                        if (est != null) ack.hazard().putAll(console.estimateRows(est, sql));
                        else {
                            ack.hazard().put("estimatedRows", null);
                            ack.hazard().put("estimateNote",
                                    "影响行数没取到：连不上这条数据源（" + estErr + "）——不猜");
                        }
                    }
                    it.put("hazard", ack.hazard());
                }
                items.add(it);
            }
        } finally {
            if (est != null) {
                try {
                    est.close();
                } catch (Exception ignored) {
                    // 只读预估连接的收尾：关不掉也不影响已经拿到的判定
                }
            }
        }
        return out;
    }
    /**
     * 停在送进库之前时，先给这一句事实，再原样引那一步回传的话。
     * 「这句是谁说的」不能一刀切写成"驱动的话"：准备阶段库自己就会回编译错
     * （实测达梦「无效的表或视图名[X]」是库在准备时回的），而绑定阶段那句 Index out of bounds 才是驱动自己的。
     * 所以这里只报认得清的事实——停在哪儿、没执行成（因此没动过库里数据）；归因留给原话本身，
     * 只有绑定那一档的「? 位数对不上」是这一步特有的成因，才照实提示。
     */
    private static String bindStageNote(String stoppedBeforeDb, String raw) {
        if (stoppedBeforeDb == null) return raw;
        String note = "这条停在「" + stoppedBeforeDb + "」，没执行成（也就没动过库里的数据）——"
                + "下面那句是这一步原样回传的话，本系统不改写它：";
        return stoppedBeforeDb.startsWith("绑定")
                ? note + raw + "。这一档最常见的原因是语句里 ? 的位数和送进来的值个数对不上（出参位也算一位）。"
                : note + raw;
    }
    /** 报错链的两个独立上限：最多翻 60 个异常对象、界面最多铺 40 行原话。 */
    private static final int MAX_WALK = 60;
    private static final int MAX_LINES = 40;
    /**
     * 「库内对象里的第 N 行」：{@code ORA-06512: at "SCOTT.PKG_X.FUNC_Y", line 12}，
     * 带引号与裸标识符两种写法都认。这一形状各家都写成 at + 对象 + line，所以只按形状匹配，不认库名。
     */
    private static final Pattern FRAME = Pattern.compile(
            "(?i)\\bat\\s+(?:\"([^\"]+)\"|([A-Za-z][\\w$#.]*))\\s*,?\\s*line\\s+(\\d+)");
    /**
     * 「本次送进库这条语句自己的第 N 行」的形状表。第五十八轮把原来写死的 {@code ^ORA-06550:} 换成一张表：
     * 判据只问"这串消息长得像不像一句行号"，绝不在这里 switch 库类型——同一族消息在不同家写法不同，
     * 但都长成「第 N 行 / LINE N: / line N」这一副样子。
     * 逐条实测来源：达梦那条是 172.16.7.131 真库跑出来的原话（见 docs/06 §58），其余三条按各家文档形状认。
     */
    private static final List<Pattern> STATEMENT_LINE = List.of(
            Pattern.compile("(?i)第\\s*(\\d{1,7})\\s*行"),                        // 达梦实测：「第3 行附近出现错误:」
            Pattern.compile("(?i)^ORA-06550:\\s*line\\s+(\\d{1,7})"),             // Oracle：顶层这句的第 N 行
            Pattern.compile("(?i)\\bLINE\\s+(\\d{1,7})\\s*[::]"),                  // PG 系（openGauss）：LINE 3: …
            Pattern.compile("(?i)\\bAT LINE\\s+(\\d{1,7})\\b"));                   // MySQL：… near 'x' at line 3
    /**
     * 收集完整报错链：Java cause 与 {@code SQLException.getNextException()} 一起走（后者才是 PL/SQL 栈帧的住处），
     * 逐行拆开、去掉驱动的堆栈行与重复消息，再从消息里解析库内行号。
     * 包级可见只为一次性验证脚本能直接喂异常，业务调用方仍然只有 runSql。
     */
    static Diag collectDiag(Exception e) {
        List<String> chain = new ArrayList<>();
        List<Frame> frames = new ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        // 按对象身份记账：next 链偶尔成环（A→B→A），靠消息去重挡不住，会一直转下去
        java.util.Set<Throwable> queued = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.Deque<Throwable> todo = new java.util.ArrayDeque<>();
        queued.add(e);
        todo.add(e);
        int walked = 0;
        // 两个上限各管各的：MAX_WALK 管"最多翻多少个异常对象"，MAX_LINES 管"界面最多铺几行"。
        // 早先拿同一个计数器管两件事，结果 300 条的 next 链刚走完入队就被判定超预算，一条都没收上。
        while (!todo.isEmpty() && walked < MAX_WALK && chain.size() < MAX_LINES) {
            Throwable t = todo.poll();
            walked++;
            if (t.getCause() != null && todo.size() < MAX_WALK && queued.add(t.getCause())) todo.add(t.getCause());
            if (t instanceof java.sql.SQLException sq) {
                for (java.sql.SQLException nx = sq.getNextException(); nx != null && todo.size() < MAX_WALK;
                        nx = nx.getNextException()) {
                    if (!queued.add(nx)) break;   // 已经见过 = 成环，就地停
                    todo.add(nx);
                }
            }
            String msg = t.getMessage() == null || t.getMessage().isBlank() ? t.getClass().getSimpleName() : t.getMessage();
            for (String rawLine : msg.split("\\R")) {
                String s = rawLine.trim();
                // 驱动有时把整个 Java 栈打进来，那些行对定位库里的报错没用，留着只会盖住消息
                if (s.isEmpty() || seen.contains(s) || s.startsWith("at ") || s.startsWith("Caused by:")) continue;
                seen.add(s);
                if (chain.size() < MAX_LINES) chain.add(s.length() > 600 ? s.substring(0, 600) + "…" : s);
                Matcher m = FRAME.matcher(s);
                boolean gotObject = false;
                while (m.find() && frames.size() < 20) {
                    String path = m.group(1) != null ? m.group(1) : m.group(2);
                    addFrame(frames, new Frame(path, number(m.group(3)), s, Frame.SCOPE_OBJECT));
                    gotObject = true;
                }
                // 同一行里对象形状优先：认到了 "at 对象, line N" 就不再按"本条语句的第 N 行"重报一遍
                if (!gotObject) {
                    for (Pattern p : STATEMENT_LINE) {
                        Matcher c = p.matcher(s);
                        if (c.find()) {
                            addFrame(frames, new Frame(null, number(c.group(1)), s, Frame.SCOPE_STATEMENT));
                            break;
                        }
                    }
                }
            }
        }
        return new Diag(chain, frames);
    }
    /**
     * 位置只记一次：同一条消息常被驱动的 next 链重复带到两趟（早先界面会连着摆两行一模一样的），
     * 而 scope 不同的两处即便行号相同也是两件事实（库里那个对象的第 12 行 ≠ 用户框里这条的第 12 行），不合并。
     */
    private static void addFrame(List<Frame> frames, Frame f) {
        if (frames.size() >= 20) return;
        for (Frame x : frames) {
            if (x.line() == f.line() && x.scope().equals(f.scope())
                    && java.util.Objects.equals(x.path(), f.path())) return;
        }
        frames.add(f);
    }
    private static int number(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
    /** 语句开头（跳过前导空白与注释）——补取全文只放行查询，判据是形状不是库名。 */
    private static final Pattern LEAD_BLANK = Pattern.compile("^(?:\\s|--[^\\n]*\\n?|/\\*.*?\\*/)+");
    /**
     * 补取「屏幕上这一格」的全文（第 58 轮：结果格里 CLOB/BLOB 只回了前 {@link JdbcCell#MAX_CHARS} 字，
     * 用户点【取这一格全文】才发这一趟）。三条硬口径：
     * <ul>
     *   <li><b>只放行 SELECT/WITH 开头的查询。</b>补取靠重跑同一条语句，过程/写入语句重跑可能改库里的数据——
     *       本系统绝不替用户向目标库写任何东西，所以这一档直接拒绝，不做「大概不会写吧」的猜测。</li>
     *   <li><b>只读 + 收尾必回滚。</b>{@code setReadOnly(true)} 之外再开事务、结束时 rollback，
     *       哪怕这家库不认 setReadOnly 也落不下去。</li>
     *   <li><b>行序不保证要说破。</b>语句里没有 ORDER BY 时，同一句重跑两趟的行序不是承诺，
     *       所以拿界面那份开头文本核一次，核不上就明说，绝不装作一定是同一行。</li>
     * </ul>
     * 出参游标里的一格本轮不支持（与第 57 轮 N84 同一档未实测，界面会照实说）。
     */
    public Map<String, Object> cellFullText(long envId, String sql, List<Object> params, String column,
                                            int row, String charset, String shown) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        long begin = System.currentTimeMillis();
        // 补取全文重跑的是界面那一条原文，结尾分号同样要脱——不然「执行得通、点格子取全文就报错」
        sql = SqlConsoleService.stripTrailingDelimiter(sql);
        if (sql == null || sql.isBlank()) return cellFail(out, "语句为空，没向库发任何东西");
        if (column == null || column.isBlank()) return cellFail(out, "没带列名，不知道要取哪一格");
        if (row < 1) return cellFail(out, "行号要从 1 开始（界面「行」列的第一行就是 1）");
        String head = LEAD_BLANK.matcher(sql).replaceFirst("").toUpperCase(java.util.Locale.ROOT);
        if (!head.startsWith("SELECT") && !head.startsWith("WITH")) {
            return cellFail(out, "补取全文只支持 SELECT／WITH 开头的查询：这条不是查询，重跑一次就可能改写库里的数据。"
                    + "要取内容请自己把那一列 SELECT 出来（存储过程出参游标里的一格本轮还不支持，界面会说明）");
        }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return cellFail(out, "环境 #" + envId + " 不存在，没查库");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return cellFail(out, "这条数据源没配 db_url，取不了全文");
        String pass;
        try {
            pass = crypto.decrypt((String) env.get("db_password_enc"));
        } catch (Exception e) {
            String why = rootMessage(e);
            return cellFail(out, "这条数据源的口令解密失败："
                    + (why == null || why.isBlank() ? e.getClass().getSimpleName() : why)
                    + "（多半是换了 data/master.key 或 PREFLIGHT_MASTER_KEY；请到「数据源与 SQL 台」重新录入这条连接的密码）");
        }
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"), pass)) {
            conn.setAutoCommit(false);      // 只读标记挡不住不认它的驱动，事务 + 收尾回滚是第二道锁
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                int n = 1;
                for (Object p : params == null ? List.of() : params) ps.setObject(n++, p);
                try (ResultSet rs = ps.executeQuery()) {
                    int idx = columnIndex(rs.getMetaData(), column);
                    if (idx == 0) {
                        conn.rollback();
                        return cellFail(out, "这一趟的结果里没有名为 " + column + " 的列（库里回回来的列是："
                                + columnLabels(rs.getMetaData()) + "）——列名按界面表头那一份原样给");
                    }
                    Object raw = null;
                    int seen = 0;
                    while (rs.next()) {
                        seen++;
                        if (seen == row) raw = rs.getObject(idx);
                        else if (seen > row) break;
                    }
                    conn.rollback();
                    if (seen == 0) return cellFail(out, "这一趟库里没回任何行，没有第 " + row + " 行");
                    if (seen < row) {
                        return cellFail(out, "这一趟库里只回了 " + seen + " 行，取不到第 " + row
                                + " 行（屏幕上那一屏可能是别的条件下跑出来的，先按现在这条重查一次）");
                    }
                    JdbcCell.Full f = JdbcCell.full(raw, charset, JdbcCell.MAX_FULL_CHARS);
                    out.put("ok", true);
                    out.put("dbType", SqlConsoleService.dbTypeOf(env));
                    out.put("column", column);
                    out.put("row", row);
                    out.put("kind", f.kind());
                    out.put("text", f.text());
                    out.put("total", f.total());
                    out.put("totalIsChars", f.totalIsChars());
                    out.put("overCap", f.overCap());
                    out.put("cap", JdbcCell.MAX_FULL_CHARS);
                    out.put("note", f.note());
                    out.put("orderCaveat", head.contains("ORDER BY") ? null
                            : "这条语句里没有 ORDER BY：库里同一句跑两趟，行的先后不是承诺，"
                                    + "所以「第 " + row + " 行」只能按这次重跑的顺序数。要锁死同一行，加个 ORDER BY 主键再取。");
                    cellCheck(out, f.text(), shown);
                    out.put("latencyMs", System.currentTimeMillis() - begin);
                    return out;
                }
            }
        } catch (Exception e) {
            Diag d = collectDiag(e);
            return cellFail(out, "补取这一格失败：" + (d.chain().isEmpty() ? rootMessage(e) : d.chain().get(0)));
        }
    }
    /** 列名定位：先按原样等值，认不出再忽略大小写；同名多列不猜，说清第几列可选。 */
    private static int columnIndex(ResultSetMetaData md, String column) throws java.sql.SQLException {
        int count = md.getColumnCount();
        for (int i = 1; i <= count; i++) if (column.equals(md.getColumnLabel(i))) return i;
        for (int i = 1; i <= count; i++) if (column.equalsIgnoreCase(md.getColumnLabel(i))) return i;
        return 0;
    }
    private static String columnLabels(ResultSetMetaData md) {
        List<String> ls = new ArrayList<>();
        try {
            for (int i = 1; i <= md.getColumnCount() && ls.size() < 30; i++) ls.add(md.getColumnLabel(i));
        } catch (Exception ignored) {
            // 拿不到列名就当没拿到，前面的话已经说了"这一趟没有这一列"
        }
        return ls.isEmpty() ? "读不到" : String.join("、", ls);
    }
    /**
     * 界面那份开头文本与本次取到的对一次，三态：matched / mismatch / unknown。
     * 屏幕上大字段那格前面挂着「【CLOB 全 N 字…】」这段口径话，比对前先剔掉它（只剔行首那一段），
     * 否则永远是 mismatch——这是同一份口径的两个出口，不是两套判据。
     */
    private static void cellCheck(Map<String, Object> out, String text, String shown) {
        String s = shown == null ? "" : shown.strip();
        int br = s.indexOf('】');
        if (br >= 0 && br <= 200) s = s.substring(br + 1);
        if (s.isBlank()) {
            out.put("rowCheck", "unknown");
            out.put("rowCheckNote", "屏幕上这一格本来就没回内容（二进制那档只报类型与字节数），没有可比对的开头，"
                    + "所以是不是同一行没法核对——以本次取到的为准。");
            return;
        }
        String probe = s.length() > 40 ? s.substring(0, 40) : s;
        boolean hit = text != null && text.startsWith(probe);
        out.put("rowCheck", hit ? "matched" : "mismatch");
        out.put("rowCheckNote", hit
                ? "已核对：本次取到的开头 " + probe.length() + " 字与屏幕上那格一致。"
                : "对不上：本次取到的开头和屏幕上那格不一样——这一趟重跑时库里给的行序变了（语句没有 ORDER BY 时不保证）。"
                        + "内容按本次取到的给，要锁定同一行请加 ORDER BY 主键后再取一次。");
    }
    private static Map<String, Object> cellFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        return out;
    }
    /** 出参声明归一：槽位 → 声明。老通道（values 里塞 {"dir":"out","type":"varchar"}）继续可用。
     *  返回中文说明即拒绝执行：位序越界或类型认不出都不猜。 */
    private static String collectOuts(List<OutParam> outParams, List<Object> params, Map<Integer, OutParam> outs) {
        for (OutParam o : outParams == null ? List.<OutParam>of() : outParams) {
            if (o == null) continue;
            if (o.slot() < 1 || o.slot() > params.size()) {
                return "出参声明越界：第 " + o.slot() + " 位，但这条语句只有 " + params.size()
                        + " 个绑定值——SQL 被改过就不再带出参，请回 ③ 面板重新【🧩 按参数拼装】";
            }
            String t = o.type() == null ? "" : o.type().trim().toUpperCase();
            if (!JDBC_TYPES.containsKey(t)) return unknownOutType(o.name(), o.slot(), t);
            outs.put(o.slot(), new OutParam(o.slot(), o.name() == null || o.name().isBlank() ? "#" + o.slot() : o.name(), t));
        }
        for (int i = 0; i < params.size(); i++) {
            if (!(params.get(i) instanceof Map<?, ?> m) || !"out".equalsIgnoreCase(String.valueOf(m.get("dir")))) continue;
            int slot = i + 1;
            if (outs.containsKey(slot)) continue;
            String t = m.get("type") == null ? "VARCHAR" : String.valueOf(m.get("type")).trim().toUpperCase();
            if (!JDBC_TYPES.containsKey(t)) return unknownOutType("第 " + slot + " 位", slot, t);
            outs.put(slot, new OutParam(slot, m.get("name") == null ? "#" + slot : String.valueOf(m.get("name")), t));
        }
        return null;
    }
    private static String unknownOutType(String name, int slot, String type) {
        return "出参「" + name + "」（第 " + slot + " 位）声明的类型 " + (type.isEmpty() ? "（空）" : type)
                + " 无法识别，未执行——不猜类型。可识别：CURSOR / VARCHAR / CHAR / CLOB / INTEGER / INT / BIGINT /"
                + " SMALLINT / DECIMAL / NUMERIC / FLOAT / DOUBLE / DATE / TIME / TIMESTAMP / BOOLEAN / BINARY /"
                + " VARBINARY / BLOB";
    }
    private static boolean isCursor(String type) {
        return type.startsWith("CURSOR") || type.startsWith("REF");
    }
    // 调试通道（第 95 轮）只借用能力表，不另抄一份：出参类型码、游标判定、游标注册都从这一处走。
    // 包内可见即可——DbDebugService 与执行器同包。
    static Integer jdbcTypeCode(String type) {
        return type == null ? null : JDBC_TYPES.get(type.trim().toUpperCase(java.util.Locale.ROOT));
    }
    static boolean isCursorType(String type) {
        return type != null && isCursor(type.trim().toUpperCase(java.util.Locale.ROOT));
    }
    static void registerCursorOut(CallableStatement cs, int n) throws java.sql.SQLException {
        registerCursor(cs, n);
    }
    /** 哪个驱动认哪种游标注册码不一样：JDBC 标准是 {@code Types.REF_CURSOR}(2012)，Oracle 系的老写法是
     *  {@code OracleTypes.CURSOR}(-10)。先按标准注册，驱动不认再按 -10 试一次；成功的值按驱动类名记住，
     *  同一驱动不再反复试错。这是能力探测，不是猜数据。 */
    private static final Map<String, Integer> CURSOR_CODES = new java.util.concurrent.ConcurrentHashMap<>();
    private static void registerCursor(CallableStatement cs, int n) throws java.sql.SQLException {
        String key = cs.getClass().getName();
        Integer known = CURSOR_CODES.get(key);
        if (known != null) {
            cs.registerOutParameter(n, known);
            return;
        }
        try {
            cs.registerOutParameter(n, Types.REF_CURSOR);
            CURSOR_CODES.put(key, Types.REF_CURSOR);
        } catch (java.sql.SQLException first) {
            try {
                cs.registerOutParameter(n, -10);
                CURSOR_CODES.put(key, -10);
            } catch (java.sql.SQLException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }
    /** 游标出参回读：Oracle 系与达门的 getObject 直接给 ResultSet；个别驱动只有 getCursor(int)，反射兜一次 */
    /** 游标出参回读：Oracle 系与达梦的 getObject 直接给 ResultSet；个别驱动只有 getCursor(int)（JDBC 接口上没有），反射兜一次 */
    private static ResultSet cursorOf(CallableStatement cs, int idx) throws java.sql.SQLException {
        try {
            Object o = cs.getObject(idx);
            if (o instanceof ResultSet rs) return rs;
            if (o != null) return null;
        } catch (java.sql.SQLException ignored) {
            // 有的驱动不支持对 CURSOR 位 getObject，转下面的 getCursor
        }
        try {
            Object r = cs.getClass().getMethod("getCursor", int.class).invoke(cs, idx);
            return r instanceof ResultSet rs ? rs : null;
        } catch (java.lang.reflect.InvocationTargetException e) {
            // 驱动在 getCursor 里抛的 SQL 错误要如实传出去，别当成"没有游标"
            if (e.getCause() instanceof java.sql.SQLException se) throw se;
            return null;
        } catch (ReflectiveOperationException e) {
            return null; // 这个驱动根本没有 getCursor 方法
        }
    }
    /** 库驱动的内部话（空指针字段名之类）翻成人话，原文仍带在括号里不藏。 */
    private static String readableDriverError(String msg, Exception e) {
        String raw = msg == null ? (e.getClass().getSimpleName()) : msg;
        boolean internal = e instanceof NullPointerException
                || raw.contains("paramDesc") || raw.contains("cursorStmt")
                || raw.contains("Cannot read field") || raw.contains("null pointer");
        if (!internal) return raw;
        return "库驱动在这条语句的参数位上出了内部错误（驱动原文：" + raw + "）。"
                + "最常见的原因：存储过程的出参（REF CURSOR）被当成普通入参发送了。"
                + "这条语句没带出参声明——选一张有 dynamic_body 的 SQL 卡，在 ③ 面板点【🧩 按参数拼装】后执行，"
                + "出参会自动按游标注册并把返回的数据集单独列表；手写/改过的语句识别不出出参，只能自己按库的要求补。";
    }
    /** 连接体检：连通性 + 只读权限提示 */
    public Map<String, Object> check(long envId) {
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return Map.of("ok", false, "error", "环境不存在");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return Map.of("ok", false, "error", "未配置 db_url");
        try (Connection conn = DriverManager.getConnection(dbUrl,
                (String) env.get("db_user"), crypto.decrypt((String) env.get("db_password_enc")))) {
            var md = conn.getMetaData();
            String productName = md.getDatabaseProductName() + " " + md.getDatabaseProductVersion();
            boolean readOnly = conn.isReadOnly();
            return Map.of("ok", true, "product", productName, "readOnly", readOnly,
                    "note", readOnly ? "连接为只读，可安全直测" : "连接可写：直测默认回滚，提交需显式确认");
        } catch (Exception e) {
            return Map.of("ok", false, "error", rootMessage(e));
        }
    }
    /**
     * 读结果集，最多 {@value #MAX_ROWS} 行；返回是否被行数上限截断（多读一行来判断，不外泄）。
     * 每一格都过 {@link JdbcCell}：达梦/Oracle 的 CLOB/BLOB 取回来是挂着连接的驱动对象，原样放进
     * rows 就会被 Jackson 展开成整个 bean graph（实测把库的明文口令发进浏览器，且写出非法 JSON 让前端报错）。
     * {@code bigCells} 累计本次转过的大字段格，用于在结果顶部恒显口径。
     */
    private boolean readResultSet(ResultSet rs, List<String> columns, List<List<Object>> rows, int[] bigCells) throws Exception {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        for (int i = 1; i <= n; i++) columns.add(md.getColumnLabel(i));
        while (rs.next() && rows.size() < MAX_ROWS) {
            List<Object> row = new ArrayList<>();
            for (int i = 1; i <= n; i++) {
                JdbcCell.Cell cell = JdbcCell.of(rs.getObject(i));
                if (cell.bigField()) bigCells[0]++;
                row.add(cell.value());
            }
            rows.add(row);
        }
        return rows.size() >= MAX_ROWS && rs.next();
    }
    /** notice 是一句接一句往上叠的：空的时候不留分隔符 */
    private static String mergeNotice(String notice, String add) {
        if (add == null || add.isBlank()) return notice;
        return notice == null || notice.isBlank() ? add : notice + "；" + add;
    }
    private String rootMessage(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null) c = c.getCause();
        return c.getMessage();
    }
}
