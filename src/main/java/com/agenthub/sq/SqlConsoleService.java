package com.agenthub.sq;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
/**
 * 第五十六轮：SQL 台的底层事实，全系统只有这一份实现（①②③ 是第五十六轮的三件，④ 是第六十四轮补的，⑤ 是第六十五轮补的，⑥⑦ 是第六十八轮补的，⑧⑨ 是第 70 轮补的，⑩ 是第 71 轮补的，⑪ 是第 72 轮补的，⑫ 是第 73 轮补的）。
 *
 * <p>① 六库字典视图（列注释/类型/长度）——原先长在 {@code DbMetadataController} 的私有方法里，
 * 新菜单要在**执行那条连接上**顺手取注释，复制一份就等于埋下两套口径，所以整块搬到这里，
 * 元数据缓存那条路（{@code /api/db-metadata}）改为委托调用。
 * ② 危险语句判定（DROP/TRUNCATE/GRANT/REVOKE、无 WHERE 的 UPDATE/DELETE）——从
 * {@code DbExecutorService} 的黑名单与全表护栏收过来，两处闸门不会再各改各的。
 * ③ 库类型能力矩阵（DDL 可否回滚、有没有存储过程、支持哪几种注释通路）——界面下拉与骨架读这一份。
 * ④ {@link #stripTrailingDelimiter(String)}：送进驱动的那一条语句文本（结尾那颗语句分隔符不属于 SQL）。
 * ⑤ {@link #objectsOn}：一个用户能看见的对象名清单（表名提示用）。
 * ⑥ {@link #tableShapeOn}：一张表的完整结构（属主/列/主键/唯一约束/索引/外键两个方向/检查约束）。
 * ⑦ {@link #openReadOnly}：上面这些只读字典通路<b>唯一</b>的开连接出口——只读这件事在各家库里落法不同，
 * 分成八处各写一遍必然写出两套口径（第 68 轮就是这么撞上的）。
 * ⑧ {@link #routinesOn}：函数／过程清单（第 70 轮：写语句时连库里的函数一起提示）。
 * ⑨ {@link #columnHints}：列的那一份行（第 70 轮：{@code 别名.} 提示字段、平台库列缓存与表结构屏同源）。
 * ⑩ {@link #systemOwnerFilter}：提示与缓存「只要业务对象」那一条口径（第 71 轮：系统属主挤爆名单是
 * 「库里明明有过程却不提示」的真因，所以对象名清单与函数清单共用一条谓词，不各写一套）。
 * ⑪ {@link #tableDdlOn}：一张表的建表语句（第 72 轮：看结构时顺带读回库里那句 CREATE TABLE——库里给得出原文的
 * 照抄并标「库里原文」，给不出的那一段按字典拼且标死「这是拼的」，两种来源在类型里就分开，不靠文案猜）。
 *
 * <p>注释一律**不编**：取不到就把原因原样写进 {@link ColumnNote#reason()}，界面上恒显「无注释（原因）」。
 */
public class SqlConsoleService {
    /** 一趟最多查这么多张表的字典：超过说明调用方在拿控制台灌库 */
    public static final int MAX_TABLES_PER_BATCH = 16;
    /** 字典视图与影响行数预估的查询超时（秒） */
    private static final int META_TIMEOUT_SEC = 15;
    /** 表名白名单（拼进 IN 之前必须过这一关）：{@code 表} / {@code 属主.表} / {@code 库.属主.表} */
    private static final Pattern TABLE =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]*(\\.[A-Za-z_][A-Za-z0-9_$#]*){0,2}");
    /** 灾难级关键字（原 DbExecutorService 黑名单）：这些语句在多数库里隐式提交，回滚模式也挡不住 */
    private static final Pattern KEYWORD = Pattern.compile("(?is)\\b(DROP|TRUNCATE|GRANT|REVOKE)\\b");
    private static final Pattern HAS_WHERE = Pattern.compile("(?is).*\\bwhere\\b.*");
    /**
     * 只读字典通路<b>唯一</b>的开连接出口（列注释、对象名清单、表结构、候选值、报错定位、单格全文都走这里）。
     *
     * <p>第 68 轮实测把这件事收成一个出口的原因：各处原本写着 {@code getConnection} 后紧跟
     * {@code conn.setReadOnly(true)}，而 sqlite-jdbc 3.46 在连接建立之后再调这个方法<b>一律抛</b>
     * 「Cannot change read-only flag after establishing a connection」——sqlite 数据源上那几条只读通路
     * 一条都开不起来。这一家的只读必须在<b>开连接之前</b>按它的 {@code open_mode} 属性定死：
     * 实测（同一份 jar、同一个库文件，逐档试过）——
     * <ul>
     *   <li>{@code open_mode=1}（SQLITE_OPEN_READONLY，属性与 URL 查询串两种给法都试了）：读得动，
     *       写语句回 {@code [SQLITE_READONLY] Attempt to write a readonly database}，{@code isReadOnly()} 为真；</li>
     *   <li>{@code open_mode=2} 是 {@code READWRITE} 不是只读（第 68 轮前一轮把它当成只读试过，
     *       得出「URL 那条走不通、属性是假只读」的错误结论，实为取值取错）；</li>
     *   <li>组合值 {@code 5}/{@code 21} 直接 {@code [SQLITE_MISUSE] bad parameter}，所以只传 1；</li>
     *   <li>只读打开一个<b>不存在</b>的文件回 {@code [SQLITE_CANTOPEN] Unable to open the database file}，
     *       不会静默建库——这一条要原样透给用户，别包装成「连不上」。</li>
     * </ul>
     * 其余各家照旧用驱动的 {@code setReadOnly} 标记；不认这个标记的库让调用方看见原话，不静默降级。
     */
    public static Connection openReadOnly(String dbUrl, String user, String pass) throws SQLException {
        if (dbUrl == null || dbUrl.isBlank()) throw new SQLException("这条数据源没配数据库 URL");
        if (dbUrl.startsWith("jdbc:sqlite:")) {
            java.util.Properties ro = new java.util.Properties();
            ro.setProperty("open_mode", "1");           // 这一家是文件库，用户名/口令不参与开库
            return DriverManager.getConnection(dbUrl, ro);
        }
        Connection conn = DriverManager.getConnection(dbUrl, user, pass);
        try {
            conn.setReadOnly(true);
        } catch (SQLException | RuntimeException e) {
            conn.close();
            throw e;                                    // 别的库认这个标记；不认就让调用方看见原话，不静默降级
        }
        return conn;
    }
    // ---------------------------------------------------------------- ② 危险语句
    /**
     * 危险语句的认定结果。{@code kind} 只有两种，界面对它们做不同的确认文案：
     * {@code keyword}=语句里有灾难级关键字（多数库隐式提交，勾了回滚也拦不住）；
     * {@code full-table-dml}=无 WHERE 的 UPDATE/DELETE（只在提交通道要确认，回滚模式照旧放行并留警示）。
     */
    public record Hazard(String kind, String detail, List<String> keywords, boolean persisting) {}
    /** 这条语句危不危险；不危险返回 null。纯字符串/解析判断，不开连接。 */
    public Hazard hazardOf(String sql, boolean isProcedure) {
        if (sql == null || sql.isBlank()) return null;
        java.util.Set<String> hit = new LinkedHashSet<>();
        var m = KEYWORD.matcher(sql);
        while (m.find()) hit.add(m.group(1).toUpperCase(Locale.ROOT));
        if (!hit.isEmpty()) {
            return new Hazard("keyword",
                    "语句里有 " + String.join("、", hit) + "：这类语句在 Oracle／达梦／MySQL／TiDB 里隐式提交，"
                            + "即使不勾【提交更改】也可能永久生效，且不可回滚",
                    new ArrayList<>(hit), true);
        }
        if (isProcedure) return null;          // 过程体里的语句不在这里判（调用形状本身看不出改了哪张表）
        String t = sql.trim().toLowerCase(Locale.ROOT);
        if ((t.startsWith("update") || t.startsWith("delete")) && !HAS_WHERE.matcher(t).matches()) {
            return new Hazard("full-table-dml",
                    "无 WHERE 的 " + t.substring(0, 6).toUpperCase(Locale.ROOT) + "：影响整张表，"
                            + "提交通道会真的整表落库且不可回滚",
                    List.of(), false);
        }
        return null;
    }
    /** 危险语句要不要用户确认：关键字级任何时候都要，整表 DML 只在提交通道要 */
    public boolean ackRequired(Hazard h, boolean allowCommit) {
        return h != null && ("keyword".equals(h.kind()) || allowCommit);
    }
    /** 语句首词是不是 DDL：执行器判「走不走 DDL 闸门、要不要发 DDL 提示」只认这一份，别再抄一份两个词的判断 */
    public boolean ddlStatement(String sql) {
        if (sql == null) return false;
        String t = sql.trim();
        int space = t.indexOf(' ');
        String head = (space < 0 ? t : t.substring(0, space)).toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
        return switch (head) {
            case "CREATE", "ALTER", "DROP", "TRUNCATE", "GRANT", "REVOKE", "COMMENT" -> true;
            default -> false;
        };
    }
    /**
     * 第四件底层事实：送进驱动的那一条语句文本，全系统只在这里脱一次。
     *
     * <p>分号是客户端的<b>语句分隔符</b>，不是 SQL 的一部分：Oracle／达梦的
     * {@code prepareStatement}/{@code prepareCall} 见到结尾分号直接回 ORA-00933／语法错，
     * 而多语句通路本来就是按分号切开、每条各发一趟（切开时结尾分号已经掉了）——
     * 同一件事不能两套口径，否则「一条带分号跑不了、三条一起跑得了」。
     *
     * <p>只摘结尾的分号与空白，连着几个也摘干净；语句中间和字符串里的分号一字不动。
     *
     * <p><b>但整条就是一个 PL/SQL 块时不摘</b>（{@link #isPlSqlBlock}）：匿名块
     * {@code BEGIN … END;} 与 {@code CREATE PROCEDURE … END;} 结尾那颗分号是这一块自己的收尾，
     * 属于语法。第六十四轮在真 Oracle 上实测过：摘掉后同一句回
     * {@code ORA-06550: 第 1 行, 第 15 列 … PLS-00103: 出现 "end-of-file" 而要的是 ";"}，
     * 也就是「脱分号」把匿名块那条改坏了——所以必须按语句形状分档，不能一刀切。
     */
    public static String stripTrailingDelimiter(String sql) {
        if (sql == null) return null;
        String s = sql.strip();
        if (isPlSqlBlock(s)) return s;
        while (s.endsWith(";")) s = s.substring(0, s.length() - 1).strip();
        return s;
    }
    /** 认得这一块的对象类型关键字：{@code CREATE [OR REPLACE] <这里>} 起头的才算块。 */
    private static final List<String> BLOCK_OBJECTS =
            List.of("PROCEDURE", "FUNCTION", "PACKAGE", "TRIGGER", "TYPE", "PACKAGEBODY", "TYPEBODY");
    /**
     * 这一整条是不是一个 PL/SQL 块——只认第一个实义词：{@code BEGIN}／{@code DECLARE} 起头是匿名块，
     * {@code CREATE [OR REPLACE]} 后面跟 {@link #BLOCK_OBJECTS} 里那几个是对象块。
     *
     * <p>判据与界面 {@code csWholeIsBlock} 同一条（那边决定「整块按一条发、不拆」，这边决定「别把收尾摘了」，
     * 两处必须认同一个形状，否则前端按一条发、后端按普通语句脱，正好把块弄坏）。
     * 块首词之外还挂着别的语句时不认——那种由界面拦下，不进这一档。
     */
    public static boolean isPlSqlBlock(String sql) {
        if (sql == null || sql.isBlank()) return false;
        List<String> w = sigWords(sql, 6);
        if (w.isEmpty()) return false;
        String head = w.get(0);
        if (head.equals("BEGIN") || head.equals("DECLARE")) return true;
        if (!head.equals("CREATE")) return false;
        int i = w.size() > 2 && w.get(1).equals("OR") && w.get(2).equals("REPLACE") ? 3 : 1;
        return i < w.size() && BLOCK_OBJECTS.contains(w.get(i));
    }
    /**
     * 取语句里的实义词（跳过字符串与 {@code --}／{@code /* *\/} 注释、全大写），够 {@code max} 个就停：
     * 块源码最长能到几十万行，认形状只看开头几个词，不必整份扫完。
     */
    private static List<String> sigWords(String sql, int max) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inStr = false, inLine = false, inBlock = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            char nx = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
            if (inLine) { if (ch == '\n') inLine = false; continue; }
            if (inBlock) { if (ch == '*' && nx == '/') { inBlock = false; i++; } continue; }
            if (inStr) { if (ch == '\'') { if (nx == '\'') i++; else inStr = false; } continue; }
            if (ch == '\'') { inStr = true; continue; }
            if (ch == '-' && nx == '-') { inLine = true; i++; continue; }
            if (ch == '/' && nx == '*') { inBlock = true; i++; continue; }
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '#') {
                cur.append(Character.toUpperCase(ch));
            } else if (cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
                if (out.size() >= max) return out;
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }
    /**
     * 只读影响行数预估：把 {@code UPDATE/DELETE t ... [WHERE ...]} 换成 {@code SELECT COUNT(*) FROM t [WHERE ...]}
     * 在同一连接上跑一次。只在「无 WHERE 的整表 DML」这条路上要——DROP/TRUNCATE 的"影响行数"不是用户要的数。
     * 取不到就返回原因，绝不给一个猜出来的数。
     */
    public Map<String, Object> estimateRows(Connection conn, String sql) {
        Map<String, Object> out = new LinkedHashMap<>();
        String count = countShape(sql);
        if (count == null) {
            out.put("estimatedRows", null);
            out.put("estimateNote", "这条语句解析不出单表，给不了影响行数预估（不猜）");
            return out;
        }
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(META_TIMEOUT_SEC);
            st.setMaxRows(1);
            try (ResultSet rs = st.executeQuery(count)) {
                out.put("estimatedRows", rs.next() ? rs.getLong(1) : null);
                out.put("estimateSql", count);
                out.put("estimateNote", "预估来自这条只读 COUNT（与执行时看到的行数可能不同：别人正在改这张表）");
            }
        } catch (Exception e) {
            out.put("estimatedRows", null);
            out.put("estimateNote", "影响行数没取到：" + String.valueOf(e.getMessage()).split("\\R")[0]
                    + "（不猜，确认后就按这条语句本身判断）");
        }
        return out;
    }
    /**
     * 用 jsqlparser 把单表 UPDATE/DELETE 改写成 COUNT；解析不出或多表带不出来都不给。
     * 没 WHERE 那条照数——整表行数正是用户要在确认弹屏上看到的数。只用来数行数，不改写原语句。
     */
    private String countShape(String sql) {
        try {
            var st = net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql);
            net.sf.jsqlparser.schema.Table table = null;
            net.sf.jsqlparser.expression.Expression where = null;
            if (st instanceof net.sf.jsqlparser.statement.delete.Delete d) {
                table = d.getTable();
                where = d.getWhere();
            } else if (st instanceof net.sf.jsqlparser.statement.update.Update u) {
                table = u.getTable();
                where = u.getWhere();
            }
            if (table == null) return null;
            String from = table.getFullyQualifiedName();
            if (from == null || !TABLE.matcher(unquote(from)).matches()) return null;
            return "SELECT COUNT(*) FROM " + unquote(from) + (where == null ? "" : " WHERE " + where);
        } catch (Exception e) {
            return null;
        }
    }
    // ---------------------------------------------------------------- ① 字典视图
    /** 一条结果列的注释。{@code comment} 为空就是库里真没写，{@code reason} 说清为什么没有。 */
    public record ColumnNote(String label, String comment, String table, String column, String reason, String type) {}
    /** 一批列的注释 + 这一趟的总体说法（界面上恒显，不用逐列点） */
    public record Notes(List<ColumnNote> notes, String summary) {}
    /**
     * 在执行语句的那条连接上取结果列注释：解析 SQL 得到涉及的表 → 按库型一条字典视图 SELECT 用 IN 批量查完
     * → 再按结果列名对上。拿不到注释的列逐条给原因。任何异常都吞成一句说明，不因此让本次执行失败。
     */
    public Notes notesOn(Connection conn, String dbType, String sql, List<String> labels) {
        List<ColumnNote> notes = new ArrayList<>();
        if (labels == null || labels.isEmpty()) return new Notes(notes, null);
        if (dbType == null || !dialect(dbType)) {
            String why = dbType == null ? "没识别出库类型（环境里 db_type 空着、JDBC 串也不常见）"
                    : "库类型 " + dbType + " 没有现成的字典视图注释通路";
            for (String l : labels) notes.add(new ColumnNote(l, null, null, null, why, null));
            return new Notes(notes, "列注释：没取（" + why + "）");
        }
        // 解析用的文本与送进驱动的文本走同一份脱分号判据（④）：两套口径迟早会漂，注释与执行不能各自认一条语句
        String one = stripTrailingDelimiter(sql);
        SqlAnalyzer.SqlInfo info = SqlAnalyzer.analyze(one == null ? "" : one);
        List<String> tables = new ArrayList<>();
        for (String raw : info.tables()) {
            String t = unquote(raw);
            if (t.isEmpty() || tables.size() >= MAX_TABLES_PER_BATCH) continue;
            if (!TABLE.matcher(t).matches() || tables.contains(t)) continue;
            tables.add(t);
        }
        if (tables.isEmpty()) {
            String why = info.error() == null
                    ? "这条语句里解析不出表名（存储过程/函数调用、或本解析器不认的方言写法）"
                    : "这条语句 jsqlparser 解析不过：" + firstLine(info.error());
            for (String l : labels) notes.add(new ColumnNote(l, null, null, null, why, null));
            return new Notes(notes, "列注释：没取（" + why + "）");
        }
        Map<String, List<Map<String, Object>>> dict;
        try {
            dict = columnsOn(conn, dbType, tables);
        } catch (Exception e) {
            String why = "查字典视图失败：" + firstLine(String.valueOf(e.getMessage()));
            for (String l : labels) notes.add(new ColumnNote(l, null, null, null, why, null));
            return new Notes(notes, "列注释：没取（" + why + "）");
        }
        Map<String, List<String[]>> byColumn = new LinkedHashMap<>();   // 列名小写 → [表名, 注释, 类型]
        int dictCols = 0;
        for (var t : dict.entrySet()) {
            for (Map<String, Object> c : t.getValue()) {
                Object n = c.get("name");
                if (n == null) continue;
                dictCols++;
                byColumn.computeIfAbsent(String.valueOf(n).toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(new String[]{t.getKey(), c.get("comment") == null ? null : String.valueOf(c.get("comment")), colType(c)});
            }
        }
        int matched = 0, commented = 0;
        for (String label : labels) {
            String col = unquote(label.contains(".") ? label.substring(label.lastIndexOf('.') + 1) : label)
                    .toLowerCase(Locale.ROOT);
            List<String[]> cands = byColumn.get(col);
            if (cands == null || cands.isEmpty()) {
                notes.add(new ColumnNote(label, null, null, null,
                        dictCols == 0 ? "字典视图在这几张表里一列都没回（表名可能带错属主，或这个账号看不见它）"
                                : "结果列「" + label + "」不是 " + String.join("、", bareNames(tables))
                                  + " 的字段（别名、表达式或跨库列），字典视图里没有它", null));
                continue;
            }
            matched++;
            String table = cands.get(0)[0];
            String comment = cands.get(0)[1];
            String type = cands.get(0)[2];
            for (String[] c : cands) if (c[1] != null && !c[1].isBlank()) { table = c[0]; comment = c[1]; type = c[2]; break; }
            if (comment == null || comment.isBlank()) {
                notes.add(new ColumnNote(label, null, table, col, "库里 " + table + "." + col + " 这一列没写注释", type));
                continue;
            }
            commented++;
            String extra = cands.size() > 1
                    ? "（这几张表里都有同名列，取的是 " + table + " 的）" : "";
            notes.add(new ColumnNote(label, comment, table, col, extra.isEmpty() ? null : extra, type));
        }
        return new Notes(notes, "列注释：从字典视图取，一趟查了 " + dict.size() + " 张表、"
                + labels.size() + " 个结果列里 " + matched + " 个对上、" + commented + " 个真有注释"
                + (tables.size() < info.tables().size() ? "（解析出的表名有 " + (info.tables().size() - tables.size())
                  + " 个不合标识符规则或超出单趟 " + MAX_TABLES_PER_BATCH + " 张，没发给库）" : ""));
    }
    /**
     * 一批表 → 各自的列清单，键为**小写裸表名**（字典视图回什么形状各家不同，只认裸名）。
     * 连接由调用方给并负责走 {@link #openReadOnly}：这条元数据通路天生只读，写不出别的东西。
     */
    public Map<String, List<Map<String, Object>>> columnsOn(Connection conn, String dbType, List<String> tables)
            throws Exception {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        if (tables == null || tables.isEmpty()) return out;
        if ("sqlite".equals(dbType)) {                    // pragma 天生一表一查，就按表循环
            for (String t : tables) {
                // "notnull" 必须带双引号：它是 SQLite 的保留字（X NOTNULL），裸写整条 pragma 直接语法报错
                out.put(bare(t), run(conn, "SELECT name AS column_name, type AS data_type,"
                        + " '' AS character_maximum_length,"
                        + " CASE WHEN \"notnull\"=1 THEN 'NO' ELSE 'YES' END AS is_nullable,"
                        + " '' AS column_comment FROM pragma_table_info('" + bare(t) + "')", false));
            }
            return out;
        }
        Map<String, List<Map<String, Object>>> byTable = group(run(conn, metaSql(dbType, tables), true));
        for (String t : tables) out.put(bare(t), byTable.getOrDefault(bare(t), List.of()));
        return out;
    }
    /** 字典行 → 展示类型串：DATA_TYPE + 长度（VARCHAR2(64) / NUMBER / DATE）。字典没有的（如 NUMBER 精度）不猜。 */
    private static String colType(Map<String, Object> c) {
        Object dt = c.get("data_type");
        if (dt == null) return null;
        String t = String.valueOf(dt);
        Object len = c.get("character_maximum_length");
        if (len == null) len = c.get("char_length");
        String l = len == null ? "" : String.valueOf(len).replaceAll("\\.0+$", "");
        if (l.isBlank() || "0".equals(l) || "-1".equals(l)) return t;
        return t + "(" + l + ")";
    }
    /** 这个库型有没有现成的注释通路（sqlite 走 pragma，也算通路） */
    public boolean dialect(String dbType) {
        return switch (dbType == null ? "" : dbType) {
            case "mysql", "tidb", "gauss-mysql", "oracle", "dm", "sqlserver", "opengauss", "sqlite" -> true;
            default -> false;
        };
    }
    /** 按字典视图自己回的表名分桶（比按入参猜准：入参可能大小写、属主都写错）；单表语句没这一列时全进 "" */
    private Map<String, List<Map<String, Object>>> group(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Object t = r.remove("table_of");
            by.computeIfAbsent(t == null ? "" : String.valueOf(t), k -> new ArrayList<>()).add(r);
        }
        return by;
    }
    /** 一条字典视图 SELECT：多张表用 IN 一次取回，并带回 pf_table 供分桶 */
    private String metaSql(String dbType, List<String> tables) {
        return switch (dbType == null ? "" : dbType) {
            case "mysql", "tidb", "gauss-mysql" ->      // Q1 拍板：GaussDB(for MySQL) 走 MySQL 协议，字典视图同款
                    "SELECT TABLE_NAME AS pf_table, COLUMN_NAME, DATA_TYPE, CHARACTER_MAXIMUM_LENGTH, IS_NULLABLE,"
                    + " COLUMN_COMMENT FROM information_schema.COLUMNS WHERE "
                    + cond(tables, "TABLE_SCHEMA", "TABLE_NAME", false)
                    + " ORDER BY TABLE_NAME, ORDINAL_POSITION";
            case "oracle", "dm" ->
                    // 注释一律 LEFT JOIN 取，绝不写"逐列相关子查询"：真实 Oracle 上同一张表实测
                    // 子查询 9.9s / JOIN 0.1s（三张表 38.8s，正好被 15 秒超时掐死 —— ORA-01013）。
                    // ALL_COL_COMMENTS 与 ALL_TAB_COLUMNS 同属主同名，JOIN 键就是字典视图自己的三件套。
                    "SELECT c.TABLE_NAME AS pf_table, c.COLUMN_NAME, c.DATA_TYPE, c.CHAR_LENGTH, c.NULLABLE,"
                    + " cc.COMMENTS AS COLUMN_COMMENT"
                    + " FROM ALL_TAB_COLUMNS c LEFT JOIN ALL_COL_COMMENTS cc"
                    + " ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME AND cc.COLUMN_NAME=c.COLUMN_NAME"
                    + " WHERE " + cond(tables, "c.OWNER", "c.TABLE_NAME", true)
                    + " ORDER BY c.TABLE_NAME, c.COLUMN_ID";
            case "sqlserver" ->
                    // 同款改造：扩展属性用 JOIN 拿，别在 SELECT 列表里逐行 OBJECT_ID 子查询
                    "SELECT c.TABLE_NAME AS pf_table, c.COLUMN_NAME, c.DATA_TYPE, c.CHARACTER_MAXIMUM_LENGTH,"
                    + " c.IS_NULLABLE, CAST(ep.value AS VARCHAR(200)) AS COLUMN_COMMENT"
                    + " FROM INFORMATION_SCHEMA.COLUMNS c"
                    + " LEFT JOIN sys.columns sc ON sc.object_id=OBJECT_ID(c.TABLE_SCHEMA + '.' + c.TABLE_NAME)"
                    + " AND sc.name=c.COLUMN_NAME"
                    + " LEFT JOIN sys.extended_properties ep ON ep.major_id=sc.object_id"
                    + " AND ep.minor_id=sc.column_id AND ep.name='MS_Description'"
                    + " WHERE " + cond(tables, "c.TABLE_SCHEMA", "c.TABLE_NAME", true)
                    + " ORDER BY c.TABLE_NAME, c.ORDINAL_POSITION";
            case "opengauss" ->                         // Q1 拍板：openGauss / GaussDB(中心化,PG系) 统一按 PG 系适配
                    "SELECT c.table_name AS pf_table, c.column_name, c.data_type,"
                    + " COALESCE(c.character_maximum_length::text, '') AS character_maximum_length, c.is_nullable,"
                    + " obj_description(d.coid, 'pg_class') AS table_comment,"
                    + " col_description(d.coid, d.attnum) AS column_comment"
                    + " FROM information_schema.columns c"
                    + " LEFT JOIN (SELECT a.attrelid AS coid, a.attnum, n.nspname, cl.relname"
                    + " FROM pg_attribute a JOIN pg_class cl ON cl.oid=a.attrelid"
                    + " JOIN pg_namespace n ON n.oid=cl.relnamespace)"
                    + " d ON d.nspname=c.table_schema AND d.relname=c.table_name AND d.attnum=c.ordinal_position"
                    + " WHERE " + cond(tables, "c.table_schema", "c.table_name", false)
                    + " ORDER BY c.table_name, c.ordinal_position";
            default -> throw new IllegalArgumentException(
                    "暂不支持该库类型的元数据拉取（" + dbType + "），可先按代码侧解析使用");
        };
    }
    /**
     * 过滤条件：带属主/库前缀的表按 {@code (属主='X' AND 表名 IN (…))} 分组、组间 OR、整块加括号。
     * {@code upper} 那一家（oracle／dm／sqlserver 的字典视图存大写）把名字统一成大写再拼。
     * 每个名字都过了 {@link #TABLE} 白名单，单引号在 {@link #bare} 之后仍会被再摘一次，拼不出逃逸。
     */
    private String cond(List<String> tables, String ownerCol, String nameCol, boolean upper) {
        Map<String, List<String>> byOwner = new LinkedHashMap<>();
        for (String t : tables) {
            String s = t.trim();
            int dot = s.lastIndexOf('.');
            String owner = dot > 0 ? s.substring(0, dot).replace("'", "") : "";
            byOwner.computeIfAbsent(upper ? owner.toUpperCase(Locale.ROOT) : owner, k -> new ArrayList<>())
                    .add("'" + clean(s, upper) + "'");
        }
        List<String> groups = new ArrayList<>();
        for (var e : byOwner.entrySet()) {
            String names = "(" + String.join(",", e.getValue()) + ")";
            groups.add(e.getKey().isEmpty() ? nameCol + " IN " + names
                    : "(" + ownerCol + "='" + e.getKey() + "' AND " + nameCol + " IN " + names + ")");
        }
        return "(" + String.join(" OR ", groups) + ")";
    }
    /** 进 IN 列表的那一项：只留裸表名（属主单列过滤），并按这家库的大小写口径归一 */
    private String clean(String table, boolean upper) {
        String b = bare(table).replace("'", "");
        return upper ? b.toUpperCase(Locale.ROOT) : b;
    }
    /** 裸表名（小写）：{@code table_meta} 的键、返回值的分组键都只用这一个口径 */
    public static String bare(String table) {
        String t = unquote(table.trim()).toLowerCase(Locale.ROOT);
        int dot = t.lastIndexOf('.');
        return dot > 0 ? t.substring(dot + 1) : t;
    }
    /**
     * 属主那一段（第 70 轮）：只摘引用符和尾点，<b>大小写照库里原样留着</b>。
     * 表名可以小写（字典查询两边都 {@code UPPER}），属主不行——它同时是平台库缓存行的键的一部分，
     * 小写化会把「KDBASE 的这张表」和「kdbase 的这张表」拆成两行，显式带属主的那一趟永远命不中自动定属主那一趟存下的缓存。
     */
    public static String bareOwner(String owner) {
        if (owner == null) return "";
        String o = unquote(owner.trim());
        while (o.endsWith(".")) o = o.substring(0, o.length() - 1);
        int dot = o.lastIndexOf('.');
        return dot > 0 ? o.substring(dot + 1) : o;
    }
    /** 表名合法性（拼进字典视图前的一关）；合法返回 null，非法返回中文原因 */
    public String illegalTable(String table) {
        if (table == null || table.isBlank()) return "表名不能为空";
        if (!TABLE.matcher(unquote(table.trim())).matches()) return "表名「" + table + "」含非法字符或形状不对";
        return null;
    }
    /** 摘掉各家方言的引用符：Oracle/DM 的双引号、MySQL 的反引号、SQL Server 的方括号 */
    private static String unquote(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '`' || c == '[' || c == ']') continue;
            b.append(c);
        }
        return b.toString().trim();
    }
    private static String bareNames(List<String> tables) {
        List<String> out = new ArrayList<>();
        for (String t : tables) out.add(bare(t));
        return String.join("、", out);
    }
    private static String firstLine(String s) {
        if (s == null) return "";
        String one = s.split("\\R")[0].trim();
        return one.length() > 300 ? one.substring(0, 300) + "…" : one;
    }
    /** 跑一条元数据 SELECT；带 pf_table 时把它另存成 table_of，交给 {@link #group} 分桶 */
    private List<Map<String, Object>> run(Connection conn, String sql, boolean withTable) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(META_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> col = new LinkedHashMap<>();
                    String comment = null;
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        String label = md.getColumnLabel(i).toLowerCase(Locale.ROOT);
                        Object v = JdbcCell.of(rs.getObject(i)).value();   // 元数据也走同一出口：字典视图回驱动对象时不能原样进 JSON
                        if (label.equals("pf_table")) {
                            if (withTable) col.put("table_of", v == null ? "" : String.valueOf(v).toLowerCase(Locale.ROOT));
                            continue;
                        }
                        if (label.equals("table_comment")) continue;      // 表注释别盖掉列注释（旧口径同样是列注释优先）
                        if (label.contains("comment")) { comment = v == null ? null : String.valueOf(v); continue; }
                        col.put(label.contains("name") ? "name" : label, v);
                    }
                    col.put("comment", comment);
                    out.add(col);
                }
            }
        }
        return out;
    }
    /**
     * 库类型识别（元数据通路用）：先走执行器那一份 {@link DbExecutorService#typeOf}，
     * 再补它没管的 SQLite；都认不出返回 null（不是"当成某种库"）。
     */
    public static String detectType(String url) {
        String t = DbExecutorService.typeOf(url);
        if (t != null) return t;
        if (url != null && url.toLowerCase(Locale.ROOT).startsWith("jdbc:sqlite")) return "sqlite";
        return null;
    }
    /** 环境行上的库类型：db_type 优先，空着按 JDBC 串认 */
    public static String dbTypeOf(Map<String, Object> env) {
        String url = env.get("db_url") == null ? null : String.valueOf(env.get("db_url"));
        // TDSQL-PG（jdbc:tdsql-pg:）是 PostgreSQL 系协议：按 URL 强制认成 opengauss 适配器，
        // 老数据源里若误选成 tidb（MySQL 协议）也不至于一路连错——URL 前缀是确定的，优先于旧库类型
        if (url != null && url.toLowerCase(Locale.ROOT).startsWith("jdbc:tdsql")) return "opengauss";
        String t = env.get("db_type") == null ? null : String.valueOf(env.get("db_type"));
        return t == null || t.isBlank() ? detectType(url) : t;
    }
    // ---------------------------------------------------------------- ⑤ 对象名清单（第 65 轮：⑥ 台写语句时的表名提示）
    /**
     * 一次最多回这么多对象名：再多就不是「提示」而是把整张字典灌进浏览器。
     * 超了会照实回 {@code truncated}，界面恒显「只缓存了前 N 张」并留【按前缀查库】这一条手动路（不收走能力）。
     */
    public static final int MAX_OBJECT_NAMES = 5000;
    /** 按前缀查库那一档的上限：用户主动点一颗按钮、发一条 LIKE，不做每敲一个字问一次库 */
    public static final int MAX_PREFIX_HITS = 200;
    /** 对象名前缀白名单：拼进 LIKE 之前先过这一关，引号与 {@code %}／{@code _} 通配符根本进不来 */
    private static final Pattern NAME_PREFIX = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]{0,63}");
    /** 一份清单 + 有没有被上限截断 + 实际发给库的那条语句（界面出问题时能照读，不靠猜）+ 系统属主按哪一版剔的（第 71 轮恒显） */
    public record ObjectNames(List<Map<String, Object>> items, boolean truncated, String sql, String sysRule) {}
    /**
     * 这条连接上这个账号看得见的表／视图／同义词名单。与 {@link #metaSql} 同一家族：六库差异只在这里
     * 各写一条<b>写死的只读 SELECT</b>，带 {@code META_TIMEOUT_SEC} 超时，列名统一成
     * {@code pf_owner/pf_name/pf_type/pf_own}，上层不需要知道各家字典视图叫什么。
     * 认不出的库类型直接抛中文原因——取不到就说取不到，绝不回一份编出来的名单。
     *
     * <p>第 71 轮：名单按 {@link #systemOwnerFilter} 剔掉库自己的系统对象。Oracle 先按库自己声明的
     * {@code ORACLE_MAINTAINED} 问；<b>这一列不存在</b>（12cR1 及更早）时库里会原话点出这个列名，此时回落到
     * 写死名单<b>重问一趟</b>，并把「实际用的是哪一版」写进 {@link ObjectNames#sysRule()} 让界面照读——
     * 别的错误（超时、没权限、连不上）不回落，直接原样抛，绝不把「取不到」伪装成「按名单取到了」。
     *
     * @param prefix   给了就按前缀查库（上限 {@link #MAX_PREFIX_HITS}，调用方不缓存这一档）
     * @param ownOwner 这个数据源账号自己的模式名：只有它底下的对象<b>不打属主也能直接用</b>，所以排最前；认不出可空
     */
    public ObjectNames objectsOn(Connection conn, String dbType, String prefix, String ownOwner) throws Exception {
        String p = prefix == null ? "" : prefix.trim();
        if (!p.isEmpty() && !NAME_PREFIX.matcher(unquote(p)).matches())
            throw new IllegalArgumentException("前缀「" + p + "」不是合法的对象名形状：只能有字母、数字、下划线、$ 与 #");
        int cap = p.isEmpty() ? MAX_OBJECT_NAMES : MAX_PREFIX_HITS;
        String mode = "oracle".equals(dbType) ? "col" : "list";      // 多取一条只为判断「被上限截断了」，不外泄
        String sql = objectSql(dbType, p, ownOwner, cap + 1, mode);
        List<Map<String, Object>> out;
        try {
            out = dictRows(conn, sql, cap, "pf_type", "type");
        } catch (SQLException e) {
            if (!"col".equals(mode) || !mentionsMaintainedCol(e)) throw e;
            mode = "list";
            sql = objectSql(dbType, p, ownOwner, cap + 1, mode);
            out = dictRows(conn, sql, cap, "pf_type", "type");
        }
        boolean truncated = out.size() > cap;
        if (truncated) out = new ArrayList<>(out.subList(0, cap));
        return new ObjectNames(out, truncated, sql, systemOwnerRuleText(dbType, mode));
    }
    /** 六库各一条写死的 SELECT；前缀一律两边转大写比（用户拍板：表名提示不区分大小写） */
    private String objectSql(String dbType, String prefix, String ownOwner, int cap, String mode) {
        if (!dialect(dbType)) throw unsupported(dbType);
        String like = prefix.isEmpty() ? "" : " AND UPPER(" + nameCol(dbType) + ") LIKE '"
                + prefix.toUpperCase(Locale.ROOT) + "%'";
        String sysOwn = systemOwnerSql(dbType, ownOwner, mode);
        return switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" ->
                    // ALL_OBJECTS 一张视图把表／视图／同义词都装进去了，所以不必三家 UNION；
                    // 排序用经典的内层 ORDER BY + 外层 ROWNUM：本账号同名模式排最前
                    "SELECT * FROM (SELECT OWNER AS pf_owner, OBJECT_NAME AS pf_name, OBJECT_TYPE AS pf_type,"
                    + " CASE WHEN UPPER(OWNER)='" + safeOwner(ownOwner) + "' THEN 1 ELSE 0 END AS pf_own"
                    + " FROM ALL_OBJECTS WHERE OBJECT_TYPE IN ('TABLE','VIEW','SYNONYM')" + like + sysOwn
                    + " ORDER BY pf_own DESC, pf_owner, pf_name) WHERE ROWNUM <= " + cap;
            case "sqlserver" ->
                    // sys.objects 是当前库范围的，正好：不会把实例上别的库的对象名也捞进来
                    "SELECT TOP " + cap + " s.name AS pf_owner, o.name AS pf_name,"
                    + " CASE o.type WHEN 'V' THEN 'VIEW' WHEN 'SN' THEN 'SYNONYM' ELSE 'TABLE' END AS pf_type,"
                    + " CASE WHEN s.name=SCHEMA_NAME() THEN 1 ELSE 0 END AS pf_own"
                    + " FROM sys.objects o JOIN sys.schemas s ON s.schema_id=o.schema_id"
                    + " WHERE o.type IN ('U','V','SN')" + like + sysOwn
                    + " ORDER BY pf_own DESC, s.name, o.name";
            case "mysql", "tidb", "gauss-mysql" ->
                    // 只列基表与视图：MySQL 系没有同义词对象；'SYSTEM VIEW' 是 information_schema 自己的管道，
                    // 列出来只会把提示挤满（这一条是本工程有据可依的口径，界面上照实说「表＋视图」）
                    "SELECT * FROM (SELECT TABLE_SCHEMA AS pf_owner, TABLE_NAME AS pf_name,"
                    + " CASE WHEN TABLE_TYPE='VIEW' THEN 'VIEW' ELSE 'TABLE' END AS pf_type,"
                    + " CASE WHEN TABLE_SCHEMA=DATABASE() THEN 1 ELSE 0 END AS pf_own"
                    + " FROM information_schema.TABLES WHERE TABLE_TYPE IN ('BASE TABLE','VIEW')" + like + sysOwn
                    + " ORDER BY pf_own DESC, pf_owner, pf_name) t LIMIT " + cap;
            case "opengauss" ->
                    "SELECT * FROM (SELECT table_schema AS pf_owner, table_name AS pf_name,"
                    + " table_type AS pf_type,"
                    + " CASE WHEN table_schema=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                    + " FROM information_schema.tables WHERE table_type IN ('BASE TABLE','VIEW','FOREIGN TABLE')"
                    + like + sysOwn
                    + " ORDER BY pf_own DESC, pf_owner, pf_name) t LIMIT " + cap;
            case "sqlite" ->
                    "SELECT '' AS pf_owner, name AS pf_name, CASE type WHEN 'view' THEN 'VIEW' ELSE 'TABLE' END AS pf_type,"
                    + " 1 AS pf_own FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%'"
                    + like + " ORDER BY pf_name LIMIT " + cap;
            default -> throw unsupported(dbType);
        };
    }
    /** 把 {@link #systemOwnerFilter} 那一截按各家「属主那一列」的写法接进来；这一家没这维度时回空串（一条都不剔，照旧） */
    private static String systemOwnerSql(String dbType, String ownOwner, String mode) {
        String ownerCol = switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> "OWNER";
            case "sqlserver" -> "s.name";
            case "mysql", "tidb", "gauss-mysql" -> "TABLE_SCHEMA";
            case "opengauss" -> "table_schema";
            default -> null;
        };
        return systemOwnerSqlOn(dbType, ownerCol, ownOwner, mode);
    }
    /** 同一颗谓词但属主列由调用方给：对象浏览里一张字典视图的属主列不一定叫 TABLE_SCHEMA（ROUTINES 叫 ROUTINE_SCHEMA） */
    private static String systemOwnerSqlOn(String dbType, String ownerCol, String ownOwner, String mode) {
        if (ownerCol == null) return "";
        String f = systemOwnerFilter(dbType, ownerCol, ownExpr(dbType, ownerCol, ownOwner), mode);
        return f == null ? "" : " AND " + f;
    }
    /** 认不出的库类型：说清「提示这一家没做」，同时讲明手写语句不受影响（这条清单只服务提示，不服务执行） */
    private static IllegalArgumentException unsupported(String dbType) {
        return new IllegalArgumentException("暂不支持该库类型的对象名清单（" + dbType
                + "）：表名提示这一家没做，手写语句照常执行、不受影响");
    }
    /** 前缀过滤挂在哪一列上（各家字典视图的名字列不同名；这一列与 {@link #objectSql} 的 SELECT 列表同源） */
    private static String nameCol(String dbType) {
        return switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> "OBJECT_NAME";
            case "mysql", "tidb", "gauss-mysql" -> "TABLE_NAME";
            case "sqlserver" -> "o.name";
            case "opengauss" -> "table_name";
            case "sqlite" -> "name";
            default -> throw new IllegalArgumentException("暂不支持该库类型的对象名清单（" + dbType + "）");
        };
    }
    /** 模式名比较值：摘掉引用符与单引号（拼进常量位置用），空就当「认不出」，比较永假、不报错 */
    private static String safeOwner(String owner) {
        return unquote(owner == null ? "" : owner).replace("'", "").toUpperCase(Locale.ROOT);
    }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }
    // ---------------------------------------------------------------- ⑩ 系统属主剔除口径（第 71 轮：提示与缓存只要业务对象）
    /**
     * Oracle 自己声明「这一档账号是库自带的」用的那一列。实测（当前这条 Oracle 19c 数据源）：
     * {@code ALL_USERS} 与 {@code ALL_OBJECTS} 上都有它，12cR2 起才引入——<b>达梦没有</b>，
     * 库里原话是「无效的列名[ORACLE_MAINTAINED]」，所以 {@code dm} 这一家只走 {@link #SYSTEM_OWNERS_DM} 名单，
     * 老版本 Oracle 也只能走名单（走法见 {@link #objectsOn}：按这一列问失败时回落，并把实际用的口径带回界面）。
     */
    private static final String ORACLE_MAINTAINED_COL = "ORACLE_MAINTAINED";
    /**
     * Oracle 系统账号名单（写死）：库里没有 {@code ORACLE_MAINTAINED} 那一列时用它。
     * 名单不是抄的——第 71 轮在当前这条 19c 上 {@code ORACLE_MAINTAINED='Y'} 的<b>全部 35 档</b>逐条数出来的
     * （函数最多的三档：SYS 374／MDSYS 275／CTXSYS 82）。多出的档（如 23ai 新增）落进名单外只会让清单多几条，
     * 不会把业务对象挤掉：业务属主排在名单档之前。
     */
    public static final List<String> SYSTEM_OWNERS_ORACLE = List.of(
            "ANONYMOUS", "APPQOSSYS", "AUDSYS", "DBSFWUSER", "DBSNMP", "DIP", "DVF", "GGSYS",
            "GSMADMIN_INTERNAL", "GSMCATUSER", "GSMUSER", "LBACSYS", "MDDATA", "MDSYS", "OJVMSYS",
            "OLAPSYS", "ORDDATA", "ORDPLUGINS", "ORDSYS", "ORACLE_OCM", "OUTLN", "REMOTE_SCHEDULER_AGENT",
            "SI_INFORMTN_SCHEMA", "SYS", "SYS$UMF", "SYSBACKUP", "SYSDG", "SYSKM", "SYSMAN", "SYSRAC",
            "SYSTEM", "WMSYS", "XDB", "XS$NULL");
    /** 达梦系统账号名单：实测（这条 DM8 上 {@code ALL_OBJECTS} 里除业务档之外只有这几档）＋这一家固定的那三档安全审计账号 */
    public static final List<String> SYSTEM_OWNERS_DM = List.of("SYS", "SYSDBA", "SYSSSO", "SYSAUDITOR", "CTISYS", "SYSJOB");
    /** MySQL 系（含 TiDB／GaussDB(for MySQL)）：这几套库不是「用户建的库」，是引擎自己的管道 */
    public static final List<String> SYSTEM_OWNERS_MYSQL = List.of("information_schema", "mysql", "performance_schema", "sys");
    /** SQL Server：固定的系统架构 */
    public static final List<String> SYSTEM_OWNERS_MSSQL = List.of("sys", "information_schema", "guest");
    /** openGauss：系统 schema（{@code pg_catalog} 里那几百个内建函数原先就在函数清单里剔掉了，第 70 轮那条并入这一颗单点） */
    public static final List<String> SYSTEM_OWNERS_GAUSS = List.of("pg_catalog", "information_schema", "pg_toast");
    /** 这一家有没有「属主／架构」这个维度；没有（sqlite）就没什么可剔 */
    private static List<String> systemOwnerList(String dbType, String mode) {
        return switch (dbType == null ? "" : dbType) {
            case "oracle" -> "col".equals(mode) ? null : SYSTEM_OWNERS_ORACLE;   // 列在的时候由库自己声明，名单只当回落
            case "dm" -> SYSTEM_OWNERS_DM;
            case "mysql", "tidb", "gauss-mysql" -> SYSTEM_OWNERS_MYSQL;
            case "sqlserver" -> SYSTEM_OWNERS_MSSQL;
            case "opengauss" -> SYSTEM_OWNERS_GAUSS;
            default -> null;
        };
    }
    /**
     * 剔掉「库自己的」那些属主的一截谓词（自带括号，调用方前面自己接 {@code AND}）——第 71 轮把这件事收成一条口径：
     * 对象名清单与函数／过程清单各写一套必然对不齐（与 {@link #openReadOnly} 同一条理由）。
     *
     * <p>三条通用规则，不是按库特判：
     * <b>①</b> 这一家没有属主维度（sqlite）或库类型没登记 → 回 {@code null}，一条都不剔，行为照旧；
     * <b>②</b> <b>连接账号自己那一档永远留着</b>（{@code ownExpr} 那一截 {@code OR}）——用 DBA 账号
     * （SYSTEM／SYSDBA）连的时候按名单剔会把自己名下的对象全剔光，提示变空等于收走能力；
     * <b>③</b> Oracle 的公共同义词 {@code PUBLIC} 一起剔：实测这一档有 <b>11845</b> 条同义词，全部指向数据字典，
     * 留着就是把 5000 上限挤爆的那颗石头。{@code DUAL} 这类常用名改由前端内建名单给（0 请求、不进缓存）。
     *
     * @param ownerExpr 这一家字典里「属主」那一列怎么写（{@code OWNER}／{@code TABLE_SCHEMA}／{@code s.name}／...）
     * @param ownExpr   这一家「是不是这个账号自己的」怎么比（各家函数不同名，见各调用点）
     * @param mode      {@code "col"}＝让 Oracle 按库自己声明的那一列判；其余一律按名单
     */
    static String systemOwnerFilter(String dbType, String ownerExpr, String ownExpr, String mode) {
        List<String> list = systemOwnerList(dbType, mode);
        boolean oracleCol = "col".equals(mode) && "oracle".equals(dbType);
        if (list == null && !oracleCol) return null;
        StringBuilder sb = new StringBuilder("(");
        if (oracleCol) {
            sb.append(ownerExpr).append(" NOT IN (SELECT USERNAME FROM ALL_USERS WHERE ")
              .append(ORACLE_MAINTAINED_COL).append("='Y')");
        } else {
            sb.append("UPPER(").append(ownerExpr).append(") NOT IN (");
            for (int i = 0; i < list.size(); i++) sb.append(i > 0 ? "," : "").append('\'').append(list.get(i)).append('\'');
            sb.append(")");
        }
        sb.append(" OR ").append(ownExpr).append(")");
        if ("oracle".equals(dbType)) sb.append(" AND UPPER(").append(ownerExpr).append(") <> 'PUBLIC'");
        return sb.toString();
    }
    /** 这一家「是不是这个账号自己的」怎么比（对象名清单与函数清单同一份，不各写一遍） */
    private static String ownExpr(String dbType, String ownerExpr, String ownOwner) {
        return switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> "UPPER(" + ownerExpr + ")='" + safeOwner(ownOwner) + "'";
            case "sqlserver" -> ownerExpr + "=SCHEMA_NAME()";
            case "mysql", "tidb", "gauss-mysql" -> ownerExpr + "=DATABASE()";
            case "opengauss" -> ownerExpr + "=CURRENT_SCHEMA";
            default -> ownerExpr + "=" + ownerExpr;
        };
    }
    /** 这一条口径实际按哪一版生效（界面状态行照读这一句，不各写一遍；也是 {@code env_routine_cache.sys_rule} 里存的那一份） */
    public static String systemOwnerRuleText(String dbType, String mode) {
        return switch (dbType == null ? "" : dbType) {
            case "oracle" -> "col".equals(mode)
                    ? "系统对象已剔除：按库自己声明的 " + ORACLE_MAINTAINED_COL + " 认（这一版 Oracle 有这一列），"
                      + "另加 PUBLIC 公共同义词；这个账号自己名下的不剔"
                    : "系统对象已剔除：这一版 Oracle 没有 " + ORACLE_MAINTAINED_COL + " 那一列，"
                      + "改用写死的 " + SYSTEM_OWNERS_ORACLE.size() + " 档名单，另加 PUBLIC 公共同义词；这个账号自己名下的不剔";
            case "dm" -> "系统对象已剔除：按写死的达梦名单（" + String.join("／", SYSTEM_OWNERS_DM)
                    + "）；这个账号自己名下的不剔";
            case "mysql", "tidb", "gauss-mysql" -> "系统库已剔除：按写死的名单（" + String.join("／", SYSTEM_OWNERS_MYSQL)
                    + "）；当前库不剔";
            case "sqlserver" -> "系统架构已剔除：按写死的名单（" + String.join("／", SYSTEM_OWNERS_MSSQL) + "）；当前架构不剔";
            case "opengauss" -> "系统 schema 已剔除：按写死的名单（" + String.join("／", SYSTEM_OWNERS_GAUSS) + "）；当前 schema 不剔";
            case "sqlite" -> "sqlite 一个文件就是一套表，没有系统属主这一档（只剔掉 sqlite_ 开头的内部表）";
            default -> "";
        };
    }
    /**
     * 这一档属主是不是库自己的系统账号（{@link #systemOwnerFilter} 的名单在 Java 这一侧的同一份，不另抄一遍）。
     * 第 71 轮用它挡「系统表的列不进平台库缓存」：Oracle 走 {@code ORACLE_MAINTAINED} 那一列时这一颗只认名单，
     * 认出<b>少</b>认不出多不认（多缓存一张系统表的列是旧行为，不算谎话），所以只在确实认得出时说「不缓存」。
     */
    public static boolean isSystemOwner(String dbType, String owner) {
        String o = unquote(owner == null ? "" : owner).trim().toUpperCase(Locale.ROOT);
        if (o.isEmpty()) return false;
        if ("oracle".equals(dbType) && "PUBLIC".equals(o)) return true;
        List<String> list = systemOwnerList(dbType, "list");
        if (list == null) return false;
        for (String s : list) if (s.toUpperCase(Locale.ROOT).equals(o)) return true;
        return false;
    }
    /** 库里原话是不是「没有 {@code ORACLE_MAINTAINED} 这一列」——只有这一种失败才值得回落到名单重问一趟 */
    private static boolean mentionsMaintainedCol(SQLException e) {
        for (SQLException s = e; s != null; s = s.getNextException()) {
            String m = s.getMessage();
            if (m != null && m.toUpperCase(Locale.ROOT).contains(ORACLE_MAINTAINED_COL)) return true;
        }
        return false;
    }
    /**
     * 两份清单共用的取行出口：一条写死的只读 SELECT，带超时与「多取一条只为判断截断」的行数上限。
     * 列名各家不同但都在这里统一成 {@code pf_owner/pf_name/pf_*／pf_own}，上层不需要知道各家字典叫什么；
     * 回给界面的键用 {@code outKey}（对象清单＝type、函数清单＝kind，都沿用第 65／70 轮已有的那份行形状）。
     */
    private static List<Map<String, Object>> dictRows(Connection conn, String sql, int cap,
                                                      String dictCol, String outKey) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(META_TIMEOUT_SEC);
            st.setMaxRows(cap + 1);
            try (ResultSet rs = st.executeQuery(sql)) {
                // pf_status 只在「能问到编译状态」的那几家（Oracle／达梦对象清单）里有；没有就不写这个键，
                // 界面据此区分「VALID」与「这家库根本没这一列」，不把「没有」读成「有效」。
                java.util.Set<String> cols = new java.util.HashSet<>();
                java.sql.ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnLabel(i).toUpperCase(Locale.ROOT));
                boolean hasStatus = cols.contains("PF_STATUS");
                while (rs.next()) {
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("owner", str(JdbcCell.of(rs.getObject("pf_owner")).value()));
                    o.put("name", str(JdbcCell.of(rs.getObject("pf_name")).value()));
                    o.put(outKey, str(JdbcCell.of(rs.getObject(dictCol)).value()));
                    Object own = JdbcCell.of(rs.getObject("pf_own")).value();
                    o.put("own", own != null && !"0".equals(String.valueOf(own)));
                    if (hasStatus) {
                        String sv = str(JdbcCell.of(rs.getObject("pf_status")).value());
                        if (sv != null) o.put("status", sv.toUpperCase(Locale.ROOT));
                    }
                    out.add(o);
                }
            }
        }
        return out;
    }
    // ---------------------------------------------------------------- ⑧ 函数／过程清单（第 70 轮：写语句时也提示库里的函数）
    /**
     * 一趟最多回这么多函数／过程名：再多就不是「提示」而是灌浏览器（与 {@link #MAX_OBJECT_NAMES} 同一条理由）。
     * 只回名字、属主与种类，<b>不带参数签名</b>：签名要把每家字典再聚合一趟（LISTAGG／STRING_AGG 各一套、
     * 还有 4000 字节上限），第 59 轮那条【📡 读签名】已经把「一个对象的参数」这条事实收好了，不在这里重复。
     */
    public static final int MAX_ROUTINE_NAMES = 2000;
    /** 只读字典缓存的能力版本：字典语句或上限一改就升一档，旧缓存不能冒充新结论（与 {@code column_value_cache.cap_ver} 同一条铁律）。
     *  第 71 轮 1→2：两份清单加上「剔掉库自己的系统对象」这一条，第 70 轮那份被 SYS／MDSYS 挤满的缓存不能再顶 24 小时。 */
    public static final int META_CAP_VER = 2;
    /** 一份函数／过程清单 + 有没有被上限截断 + 实际发给库的那条写死 SELECT（取不到时界面能照读，不靠猜）+ 系统属主按哪一版剔的 */
    public record Routines(List<Map<String, Object>> items, boolean truncated, String sql, String sysRule) {}
    /** 这一家库没有「函数／过程」这种独立对象时的一句人话（{@code null}＝有通路，照常问库）；不是「没取到」，是「这一家没这东西」 */
    public static String routineNaReason(String dbType) {
        return "sqlite".equals(dbType)
                ? "sqlite 没有独立的函数／过程对象：一个文件就是一套表和视图（不是没取到，是这一家没这东西）" : null;
    }
    /**
     * 这个账号看得见的函数／过程名单。与 {@link #objectsOn}、{@link #tableShapeOn} 同一家族：每家库一条
     * <b>写死的只读 SELECT</b>，带 {@code META_TIMEOUT_SEC} 超时，列名统一成 {@code pf_owner/pf_name/pf_kind/pf_own}。
     * 自己的模式排最前（与对象名清单同一口径），界面上按属主念出来，绝不静默把两个用户的同名函数并成一条。
     */
    public Routines routinesOn(Connection conn, String dbType, String ownOwner) throws Exception {
        String na = routineNaReason(dbType);
        if (na != null) throw new IllegalArgumentException(na);
        int cap = MAX_ROUTINE_NAMES;
        String mode = "oracle".equals(dbType) ? "col" : "list";      // 多取一条只为判断「被上限截断了」，不外泄
        String sql = routineSql(dbType, ownOwner, cap + 1, mode);
        List<Map<String, Object>> out;
        try {
            out = dictRows(conn, sql, cap, "pf_kind", "kind");
        } catch (SQLException e) {
            // 与对象名清单同一颗回落：库里点名说没有 ORACLE_MAINTAINED 这一列才换名单，别的原因原样抛
            if (!"col".equals(mode) || !mentionsMaintainedCol(e)) throw e;
            mode = "list";
            sql = routineSql(dbType, ownOwner, cap + 1, mode);
            out = dictRows(conn, sql, cap, "pf_kind", "kind");
        }
        boolean truncated = out.size() > cap;
        if (truncated) out = new ArrayList<>(out.subList(0, cap));
        return new Routines(out, truncated, sql, systemOwnerRuleText(dbType, mode));
    }
    /** 六库各一条写死的 SELECT：函数／过程（Oracle／达梦连包一起列，包里的过程在 ALL_PROCEDURES 里，本轮没做那一条） */
    private String routineSql(String dbType, String ownOwner, int cap, String mode) {
        if (!dialect(dbType)) {
            throw new IllegalArgumentException("暂不支持该库类型的函数／过程清单（" + dbType
                    + "）：函数提示这一家没做，手写语句与表名提示都不受影响");
        }
        String sysOwn = systemOwnerSql(dbType, ownOwner, mode);
        return switch (dbType) {
            case "oracle", "dm" ->
                    "SELECT * FROM (SELECT OWNER AS pf_owner, OBJECT_NAME AS pf_name, OBJECT_TYPE AS pf_kind,"
                    + " CASE WHEN UPPER(OWNER)='" + safeOwner(ownOwner) + "' THEN 1 ELSE 0 END AS pf_own"
                    + " FROM ALL_OBJECTS WHERE OBJECT_TYPE IN ('FUNCTION','PROCEDURE','PACKAGE')" + sysOwn
                    + " ORDER BY pf_own DESC, pf_owner, pf_name) WHERE ROWNUM <= " + cap;
            case "sqlserver" ->
                    "SELECT TOP " + cap + " s.name AS pf_owner, o.name AS pf_name,"
                    + " CASE o.type WHEN 'P' THEN 'PROCEDURE' WHEN 'FN' THEN 'FUNCTION'"
                    + " WHEN 'IF' THEN 'FUNCTION' WHEN 'TF' THEN 'FUNCTION' WHEN 'AF' THEN 'FUNCTION'"
                    + " ELSE o.type END AS pf_kind,"
                    + " CASE WHEN s.name=SCHEMA_NAME() THEN 1 ELSE 0 END AS pf_own"
                    + " FROM sys.objects o JOIN sys.schemas s ON s.schema_id=o.schema_id"
                    + " WHERE o.type IN ('P','FN','IF','TF','AF')" + sysOwn
                    + " ORDER BY pf_own DESC, s.name, o.name";
            case "mysql", "tidb", "gauss-mysql" ->
                    "SELECT ROUTINE_SCHEMA AS pf_owner, ROUTINE_NAME AS pf_name, ROUTINE_TYPE AS pf_kind,"
                    + " CASE WHEN ROUTINE_SCHEMA=DATABASE() THEN 1 ELSE 0 END AS pf_own"
                    + " FROM information_schema.ROUTINES"
                    + " WHERE 1=1" + routineSysSql(dbType, ownOwner, mode)
                    + " ORDER BY pf_own DESC, pf_owner, pf_name LIMIT " + cap;
            case "opengauss" ->
                    // 只列用户自己模式里的：pg_catalog 里那几百个内建函数会把提示挤满——第 70 轮这一条写死在语句里，
                    // 第 71 轮并入 {@link #systemOwnerFilter} 这一颗单点（与对象名清单同一个口径）
                    "SELECT n.nspname AS pf_owner, p.proname AS pf_name,"
                    + " CASE WHEN p.prokind='p' THEN 'PROCEDURE' ELSE 'FUNCTION' END AS pf_kind,"
                    + " CASE WHEN n.nspname=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                    + " FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace"
                    + " WHERE 1=1" + routineSysSql(dbType, ownOwner, mode)
                    + " ORDER BY pf_own DESC, n.nspname, p.proname LIMIT " + cap;
            default -> throw new IllegalArgumentException("暂不支持该库类型的函数／过程清单（" + dbType + "）");
        };
    }
    /** 函数清单那一侧的同一颗谓词：属主列在 MySQL 系叫 {@code ROUTINE_SCHEMA}、在 openGauss 叫 {@code n.nspname}，与对象名清单不同名 */
    private static String routineSysSql(String dbType, String ownOwner, String mode) {
        String ownerCol = switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> "OWNER";
            case "sqlserver" -> "s.name";
            case "mysql", "tidb", "gauss-mysql" -> "ROUTINE_SCHEMA";
            case "opengauss" -> "n.nspname";
            default -> null;
        };
        if (ownerCol == null) return "";
        String f = systemOwnerFilter(dbType, ownerCol, ownExpr(dbType, ownerCol, ownOwner), mode);
        return f == null ? "" : " AND " + f;
    }
    // ---------------------------------------------------------------- ⑬ 对象浏览（第 76 轮：按类型看库里业务对象）
    /** 一个类别最多回这么多条名：再多就不是「浏览」而是灌浏览器（与 {@link #MAX_OBJECT_NAMES} 同一条理由）。
     *  界面按类别加载，同义词几千条也只顶这一档，别的类别不受影响。 */
    public static final int MAX_CATALOG_HITS = 5000;
    /**
     * 对象浏览里的一个类别。能不能用、有没有源码原文、能不能看结构，都按这一家库写在这里，
     * 界面只照读，不自己再抄一份库名判断（与能力矩阵同一条理由）。
     *
     * @param na     这一家没有这个类别的原话（{@code null}＝有通路，照常向库问）；「没有这种东西」不是「没取到」
     * @param source 这个类别的对象有源码原文（走 {@code /api/db-object-source}，只读 ALL_SOURCE／ROUTINES／pg_proc）
     * @param shape  这个类别的对象能读表结构（走 {@code /api/db-metadata/table-shape}）
     */
    public record CatalogKind(String key, String label, String na, boolean source, boolean shape) {}

    /**
     * 对象浏览的类别表：固定顺序（表／视图／物化视图／过程／函数／包头／包体／触发器／作业／序列／同义词／类型）。
     * 每一条的 {@code na} 都是<b>这一家库的事实</b>（MySQL 没有序列、sqlite 没有过程），不是「本轮没做」的统称——
     * 两者在界面上必须分开说，否则用户会去手工查一个根本不存在的东西。
     */
    public static List<CatalogKind> catalogKinds(String dbType) {
        String t = dbType == null ? "" : dbType;
        boolean o = "oracle".equals(t) || "dm".equals(t);
        boolean my = "mysql".equals(t) || "tidb".equals(t) || "gauss-mysql".equals(t);
        boolean ms = "sqlserver".equals(t);
        boolean pg = "opengauss".equals(t);
        boolean lite = "sqlite".equals(t);
        List<CatalogKind> out = new ArrayList<>();
        if (!(o || my || ms || pg || lite)) {
            out.add(new CatalogKind("TABLE", "表", "认不出的库类型（" + t + "）：对象浏览这一档没做，手写语句不受影响", false, false));
            return out;
        }
        String noFn = lite ? "sqlite 没有独立的函数／过程对象：一个文件就是一套表和视图（不是没取到，是这一家没这东西）" : null;
        String noPkg = my ? "MySQL 系没有「包」这种对象：过程与函数直接挂在库里"
                : ms ? "SQL Server 没有 Oracle 那种「包」：过程与函数直接挂在库里"
                : pg ? "openGauss／PG 没有 Oracle 那种「包」：过程与函数直接挂在库里"
                : "sqlite 没有函数／过程，更没有「包」";
        out.add(new CatalogKind("TABLE", "表", null, false, true));
        out.add(new CatalogKind("VIEW", "视图", null, o, true));
        out.add(new CatalogKind("MATERIALIZED_VIEW", "物化视图",
                o || pg ? null : my ? "MySQL 系没有物化视图这种对象（视图每次都从基表取）"
                        : ms ? "SQL Server 的索引视图不是一个独立类别：上面「视图」那一档里就有"
                        : "sqlite 没有物化视图", false, o || pg));
        out.add(new CatalogKind("PROCEDURE", "存储过程", noFn, !lite, false));
        out.add(new CatalogKind("FUNCTION", "函数", noFn, !lite, false));
        out.add(new CatalogKind("PACKAGE", "包头", o ? null : noPkg, o, false));
        out.add(new CatalogKind("PACKAGE_BODY", "包体", o ? null : noPkg, o, false));
        out.add(new CatalogKind("TRIGGER", "触发器", null, o, false));
        out.add(new CatalogKind("JOB", "作业（DBMS_JOB）", "oracle".equals(t) ? null
                : "dm".equals(t) ? "达梦没有 Oracle 那种 ALL_JOBS 作业视图（实测这一条库上「无效的表或视图名[ALL_JOBS]」）："
                        + "作业定义在系统账号 SYSJOB 的 SYSJOBS 里，按本页「只看业务对象」的口径不列"
                : my ? "MySQL 的定时任务叫 EVENT，本页这一版没做（作业这一档先做 Oracle 的 DBMS_JOB）"
                : ms ? "SQL Server 的 SQL Agent 作业在 msdb 里，本系统连的不是它"
                : pg ? "openGauss／PG 没有 Oracle 的 DBMS_JOB 作业这一档"
                : "sqlite 没有作业这种对象", false, false));
        out.add(new CatalogKind("SEQUENCE", "序列", o || ms || pg ? null
                : my ? "MySQL 没有独立的序列对象：自增值挂在表的 AUTO_INCREMENT 上"
                : "sqlite 没有独立的序列对象：自增走 INTEGER PRIMARY KEY AUTOINCREMENT", false, false));
        out.add(new CatalogKind("SYNONYM", "同义词", o || ms ? null
                : my ? "MySQL 没有同义词对象"
                : pg ? "openGauss／PG 没有 Oracle 那种同义词对象"
                : "sqlite 没有同义词对象", false, false));
        out.add(new CatalogKind("TYPE", "类型", o ? null
                : "只有 Oracle／达梦有独立的类型对象；这一家没有（各家的类型用法不同，本页不硬凑）", o, false));
        return out;
    }

    /** 对象浏览一趟的结果：类别名清单 + 有没有被上限截断 + 实际发给库的那条写死 SELECT + 剔除口径 */
    public record Catalog(List<Map<String, Object>> items, boolean truncated, String sql, String sysRule) {}

    /** 一次「重新编译」的回话：实际发给库的那句 + 编译后 ALL_OBJECTS.STATUS + 库里报的原话（没有就是 null） */
    public record Recompile(String sql, String status, String error) {}

    /** 标识符规则与 SourceLocatorService 那一颗同一口径：不合规则就不拼进 SQL。 */
    private static final Pattern RECOMPILE_IDENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]{0,63}");

    /**
     * 第 81 轮：对象浏览里那一颗 ⟳（原来红 ✕ 的位置）——把 INVALID 的过程／函数／包重新编译一次。
     * 只做 Oracle／达梦：这两家的 {@code ALL_OBJECTS.STATUS} 才是「编译过没过」的事实，别家没有这一列。
     * 语句是写死的 {@code ALTER <类型> <属主>.<名字> COMPILE}（包体多一个 {@code BODY}），标识符按项目
     * 同一颗规则校验，不合规则就<b>不拼、不向库发任何东西</b>。ALTER … COMPILE 是元数据操作，不碰对象里的数据。
     *
     * <p>编译失败通常不抛异常（错误进 {@code USER_ERRORS}），状态仍是 INVALID；达梦实战也会直接抛错，
     * 两种情况都统一在编译后回库读一次 STATUS——界面只认这一列，不猜「这次一定好了」。
     */
    public Recompile recompileOn(Connection conn, String dbType, String kind, String owner, String name) throws Exception {
        if (!("oracle".equals(dbType) || "dm".equals(dbType)))
            throw new IllegalArgumentException("「重新编译」只支持 Oracle／达梦（ALL_OBJECTS.STATUS 才有编译状态）："
                    + (dbType == null || dbType.isBlank() ? "这家库类型没认出来" : dbType) + " 这一家没有这一档");
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        String kw, objType;
        boolean body = false;
        switch (k) {
            case "PROCEDURE" -> { kw = "PROCEDURE"; objType = "PROCEDURE"; }
            case "FUNCTION" -> { kw = "FUNCTION"; objType = "FUNCTION"; }
            case "PACKAGE" -> { kw = "PACKAGE"; objType = "PACKAGE"; }
            case "PACKAGE_BODY" -> { kw = "PACKAGE"; objType = "PACKAGE BODY"; body = true; }
            default -> throw new IllegalArgumentException("这一类对象没有「重新编译」：只做过程／函数／包头／包体（传进来的是 "
                    + (kind == null ? "空" : kind) + "）");
        }
        String o = owner == null ? "" : owner.trim();
        String n = name == null ? "" : name.trim();
        if (!RECOMPILE_IDENT.matcher(n).matches() || (!o.isEmpty() && !RECOMPILE_IDENT.matcher(o).matches()))
            throw new IllegalArgumentException("对象名不合标识符规则，没向库发任何东西：" + (o.isEmpty() ? "" : o + ".") + n);
        String sql = "ALTER " + kw + " " + (o.isEmpty() ? n : o + "." + n) + " COMPILE" + (body ? " BODY" : "");
        String error = null;
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
        } catch (SQLException e) {
            String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            error = m.length() > 300 ? m.substring(0, 300) + "…" : m;
        }
        String status = null;
        try (java.sql.PreparedStatement ps = conn.prepareStatement(
                "SELECT STATUS FROM ALL_OBJECTS WHERE OBJECT_NAME=? AND OBJECT_TYPE=?"
                        + (o.isEmpty() ? "" : " AND OWNER=?") + " AND ROWNUM=1")) {
            ps.setString(1, n);
            ps.setString(2, objType);
            if (!o.isEmpty()) ps.setString(3, o);
            try (ResultSet rs = ps.executeQuery()) { if (rs.next()) status = rs.getString(1); }
        } catch (SQLException e) {
            if (error == null) {
                String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
                error = "编译后没读到 STATUS：" + (m.length() > 300 ? m.substring(0, 300) + "…" : m);
            }
        }
        return new Recompile(sql, status == null ? "" : status.toUpperCase(Locale.ROOT), error);
    }

    /**
     * 这一类别在这个账号眼里看得见的业务对象。与 {@link #objectsOn}／{@link #routinesOn} 同一家族：
     * 每家库一条<b>写死的只读 SELECT</b>、带 {@code META_TIMEOUT_SEC}、统一列名 {@code pf_owner/pf_name/pf_type/pf_own}，
     * 系统属主走 {@link #systemOwnerFilter} 同一颗谓词（不再各写一套）。
     * 作业这一档多两列：{@code body}（ALL_JOBS.WHAT，点一下就能发进语句框看）与 {@code broken}。
     */
    public Catalog catalogOn(Connection conn, String dbType, String kind, String ownOwner) throws Exception {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        CatalogKind ck = null;
        for (CatalogKind x : catalogKinds(dbType)) if (x.key().equals(k)) { ck = x; break; }
        if (ck == null) throw new IllegalArgumentException("不认识的类别「" + kind + "」");
        if (ck.na() != null) return new Catalog(List.of(), false, null, systemOwnerRuleText(dbType, "list"));
        int cap = MAX_CATALOG_HITS;
        String mode = "oracle".equals(dbType) ? "col" : "list";      // 多取一条只为判断「被上限截断了」，不外泄
        String sql = catalogSql(dbType, k, ownOwner, cap + 1, mode);
        List<Map<String, Object>> out;
        try {
            out = "JOB".equals(k) ? catalogJobRows(conn, sql, cap) : dictRows(conn, sql, cap, "pf_type", "type");
        } catch (SQLException e) {
            if (!"col".equals(mode) || !mentionsMaintainedCol(e)) throw e;
            mode = "list";
            sql = catalogSql(dbType, k, ownOwner, cap + 1, mode);
            out = "JOB".equals(k) ? catalogJobRows(conn, sql, cap) : dictRows(conn, sql, cap, "pf_type", "type");
        }
        boolean truncated = out.size() > cap;
        if (truncated) out = new ArrayList<>(out.subList(0, cap));
        return new Catalog(out, truncated, sql, systemOwnerRuleText(dbType, mode));
    }

    /** 六库各一写死的 SELECT；类别由 {@link #catalogKinds} 先把没有这一档的库挡掉，这里只拼真有的那几种。 */
    private String catalogSql(String dbType, String kind, String ownOwner, int cap, String mode) {
        String own = safeOwner(ownOwner);
        if ("oracle".equals(dbType) || "dm".equals(dbType)) {
            if ("JOB".equals(kind)) {
                String f = systemOwnerSqlOn(dbType, "SCHEMA_USER", ownOwner, mode);
                return "SELECT * FROM (SELECT SCHEMA_USER AS pf_owner, TO_CHAR(JOB) AS pf_name, 'JOB' AS pf_type,"
                        + " CASE WHEN UPPER(SCHEMA_USER)='" + own + "' THEN 1 ELSE 0 END AS pf_own,"
                        + " SUBSTR(WHAT,1,4000) AS pf_body, BROKEN AS pf_broken"
                        + " FROM ALL_JOBS WHERE 1=1" + f
                        + " ORDER BY pf_own DESC, SCHEMA_USER, JOB) WHERE ROWNUM <= " + cap;
            }
            String type = switch (kind) {
                case "TABLE" -> "TABLE";
                case "VIEW" -> "VIEW";
                case "MATERIALIZED_VIEW" -> "MATERIALIZED VIEW";
                case "PROCEDURE" -> "PROCEDURE";
                case "FUNCTION" -> "FUNCTION";
                case "PACKAGE" -> "PACKAGE";
                case "PACKAGE_BODY" -> "PACKAGE BODY";
                case "TRIGGER" -> "TRIGGER";
                case "SEQUENCE" -> "SEQUENCE";
                case "SYNONYM" -> "SYNONYM";
                default -> "TYPE";
            };
            String f = systemOwnerSqlOn(dbType, "OWNER", ownOwner, mode);
            // STATUS：Oracle／达梦 ALL_OBJECTS 自带 VALID／INVALID。界面上把 INVALID 的名字标红底，
            // 并在那一行给一颗 ⟳ 重新编译（第 81 轮起不再画 ✕）；其它库没有这一列，读不到就不标（不猜）。
            return "SELECT * FROM (SELECT OWNER AS pf_owner, OBJECT_NAME AS pf_name, OBJECT_TYPE AS pf_type,"
                    + " CASE WHEN UPPER(OWNER)='" + own + "' THEN 1 ELSE 0 END AS pf_own,"
                    + " STATUS AS pf_status"
                    + " FROM ALL_OBJECTS WHERE OBJECT_TYPE='" + type + "'" + f
                    + " ORDER BY pf_own DESC, OWNER, OBJECT_NAME) WHERE ROWNUM <= " + cap;
        }
        switch (dbType == null ? "" : dbType) {
            case "mysql", "tidb", "gauss-mysql" -> {
                switch (kind) {
                    case "TABLE", "VIEW": {
                        String f = systemOwnerSqlOn(dbType, "TABLE_SCHEMA", ownOwner, mode);
                        return "SELECT * FROM (SELECT TABLE_SCHEMA AS pf_owner, TABLE_NAME AS pf_name,"
                                + " CASE WHEN TABLE_TYPE='VIEW' THEN 'VIEW' ELSE 'TABLE' END AS pf_type,"
                                + " CASE WHEN TABLE_SCHEMA=DATABASE() THEN 1 ELSE 0 END AS pf_own"
                                + " FROM information_schema.TABLES WHERE TABLE_TYPE='"
                                + ("VIEW".equals(kind) ? "VIEW" : "BASE TABLE") + "'"
                                + f
                                + " ORDER BY pf_own DESC, TABLE_SCHEMA, TABLE_NAME) t LIMIT " + cap;
                    }
                    case "PROCEDURE", "FUNCTION": {
                        String f = systemOwnerSqlOn(dbType, "ROUTINE_SCHEMA", ownOwner, mode);
                        return "SELECT ROUTINE_SCHEMA AS pf_owner, ROUTINE_NAME AS pf_name, ROUTINE_TYPE AS pf_type,"
                                + " CASE WHEN ROUTINE_SCHEMA=DATABASE() THEN 1 ELSE 0 END AS pf_own"
                                + " FROM information_schema.ROUTINES WHERE ROUTINE_TYPE='" + kind + "'"
                                + f
                                + " ORDER BY pf_own DESC, ROUTINE_SCHEMA, ROUTINE_NAME LIMIT " + cap;
                    }
                    case "TRIGGER": {
                        String f = systemOwnerSqlOn(dbType, "TRIGGER_SCHEMA", ownOwner, mode);
                        return "SELECT * FROM (SELECT TRIGGER_SCHEMA AS pf_owner, TRIGGER_NAME AS pf_name,"
                                + " 'TRIGGER' AS pf_type,"
                                + " CASE WHEN TRIGGER_SCHEMA=DATABASE() THEN 1 ELSE 0 END AS pf_own"
                                + " FROM information_schema.TRIGGERS WHERE 1=1" + f
                                + " ORDER BY pf_own DESC, TRIGGER_SCHEMA, TRIGGER_NAME) t LIMIT " + cap;
                    }
                    default: throw new IllegalArgumentException("MySQL 系没有「" + kind + "」这一档对象");
                }
            }
            case "sqlserver" -> {
                if ("SEQUENCE".equals(kind)) {
                    String f = systemOwnerSqlOn(dbType, "sc.name", ownOwner, mode);
                    return "SELECT TOP " + cap + " sc.name AS pf_owner, q.name AS pf_name, 'SEQUENCE' AS pf_type,"
                            + " CASE WHEN sc.name=SCHEMA_NAME() THEN 1 ELSE 0 END AS pf_own"
                            + " FROM sys.sequences q JOIN sys.schemas sc ON sc.schema_id=q.schema_id WHERE 1=1"
                            + f + " ORDER BY pf_own DESC, sc.name, q.name";
                }
                String cond = switch (kind) {
                    case "TABLE" -> "o.type='U'";
                    case "VIEW" -> "o.type='V'";
                    case "SYNONYM" -> "o.type='SN'";
                    case "PROCEDURE" -> "o.type='P'";
                    case "FUNCTION" -> "o.type IN ('FN','IF','TF','AF')";
                    case "TRIGGER" -> "o.type='TR'";
                    default -> throw new IllegalArgumentException("SQL Server 没有「" + kind + "」这一档对象");
                };
                String f = systemOwnerSqlOn(dbType, "s.name", ownOwner, mode);
                return "SELECT TOP " + cap + " s.name AS pf_owner, o.name AS pf_name,"
                        + " CASE o.type WHEN 'V' THEN 'VIEW' WHEN 'SN' THEN 'SYNONYM' WHEN 'P' THEN 'PROCEDURE'"
                        + " WHEN 'TR' THEN 'TRIGGER' WHEN 'U' THEN 'TABLE' ELSE 'FUNCTION' END AS pf_type,"
                        + " CASE WHEN s.name=SCHEMA_NAME() THEN 1 ELSE 0 END AS pf_own"
                        + " FROM sys.objects o JOIN sys.schemas s ON s.schema_id=o.schema_id"
                        + " WHERE " + cond + f
                        + " ORDER BY pf_own DESC, s.name, o.name";
            }
            case "opengauss" -> {
                switch (kind) {
                    case "TABLE", "VIEW": {
                        String f = systemOwnerSqlOn(dbType, "table_schema", ownOwner, mode);
                        return "SELECT * FROM (SELECT table_schema AS pf_owner, table_name AS pf_name,"
                                + " CASE WHEN table_type='VIEW' THEN 'VIEW' ELSE 'TABLE' END AS pf_type,"
                                + " CASE WHEN table_schema=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                                + " FROM information_schema.tables WHERE table_type IN ('BASE TABLE','FOREIGN TABLE','VIEW')"
                                + ("VIEW".equals(kind) ? " AND table_type='VIEW'" : " AND table_type<>'VIEW'")
                                + f
                                + " ORDER BY pf_own DESC, table_schema, table_name) t LIMIT " + cap;
                    }
                    case "MATERIALIZED_VIEW": {
                        String f = systemOwnerSqlOn(dbType, "schemaname", ownOwner, mode);
                        return "SELECT * FROM (SELECT schemaname AS pf_owner, matviewname AS pf_name,"
                                + " 'MATERIALIZED VIEW' AS pf_type,"
                                + " CASE WHEN schemaname=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                                + " FROM pg_matviews WHERE 1=1" + f
                                + " ORDER BY pf_own DESC, schemaname, matviewname) t LIMIT " + cap;
                    }
                    case "PROCEDURE", "FUNCTION": {
                        String f = systemOwnerSqlOn(dbType, "n.nspname", ownOwner, mode);
                        return "SELECT * FROM (SELECT DISTINCT n.nspname AS pf_owner, p.proname AS pf_name,"
                                + " CASE WHEN p.prokind='p' THEN 'PROCEDURE' ELSE 'FUNCTION' END AS pf_type,"
                                + " CASE WHEN n.nspname=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                                + " FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace"
                                + " WHERE " + ("PROCEDURE".equals(kind) ? "p.prokind='p'" : "p.prokind<>'p'")
                                + f
                                + " ORDER BY pf_own DESC, n.nspname, p.proname) t LIMIT " + cap;
                    }
                    case "TRIGGER": {
                        String f = systemOwnerSqlOn(dbType, "n.nspname", ownOwner, mode);
                        return "SELECT * FROM (SELECT n.nspname AS pf_owner, t.tgname AS pf_name, 'TRIGGER' AS pf_type,"
                                + " CASE WHEN n.nspname=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                                + " FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid"
                                + " JOIN pg_namespace n ON n.oid=c.relnamespace WHERE NOT t.tgisinternal"
                                + f
                                + " ORDER BY pf_own DESC, n.nspname, t.tgname) t LIMIT " + cap;
                    }
                    case "SEQUENCE": {
                        String f = systemOwnerSqlOn(dbType, "n.nspname", ownOwner, mode);
                        return "SELECT * FROM (SELECT n.nspname AS pf_owner, c.relname AS pf_name, 'SEQUENCE' AS pf_type,"
                                + " CASE WHEN n.nspname=CURRENT_SCHEMA THEN 1 ELSE 0 END AS pf_own"
                                + " FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace"
                                + " WHERE c.relkind='S'" + f
                                + " ORDER BY pf_own DESC, n.nspname, c.relname) t LIMIT " + cap;
                    }
                    default: throw new IllegalArgumentException("openGauss 没有「" + kind + "」这一档对象");
                }
            }
            case "sqlite" -> {
                String ty = switch (kind) {
                    case "TABLE" -> "table";
                    case "VIEW" -> "view";
                    case "TRIGGER" -> "trigger";
                    default -> throw new IllegalArgumentException("sqlite 没有「" + kind + "」这一档对象");
                };
                return "SELECT '' AS pf_owner, name AS pf_name, UPPER('" + ty + "') AS pf_type, 1 AS pf_own"
                        + " FROM sqlite_master WHERE type='" + ty + "'"
                        + ("table".equals(ty) ? " AND name NOT LIKE 'sqlite_%'" : "")
                        + " ORDER BY name LIMIT " + cap;
            }
            default -> throw new IllegalArgumentException("暂不支持该库类型的对象浏览（" + dbType + "）");
        }
    }

    /** 作业那一档的取行：多带 body（ALL_JOBS.WHAT，最多 4000 字）与 broken；SQL 已按 ROWNUM 封顶。 */
    private List<Map<String, Object>> catalogJobRows(Connection conn, String sql, int cap) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : runRaw(conn, sql)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("owner", str(r.get("pf_owner")));
            row.put("name", str(r.get("pf_name")));
            row.put("type", "JOB");
            row.put("own", !"0".equals(String.valueOf(r.get("pf_own"))));
            row.put("body", str(r.get("pf_body")));
            row.put("broken", "Y".equalsIgnoreCase(str(r.get("pf_broken"))));
            out.add(row);
            if (out.size() > cap) break;
        }
        return out;
    }
    // ---------------------------------------------------------------- ⑨ 列提示那一份行（第 70 轮：别名. 提示字段）
    /**
     * {@link #columnsOn} 的列本体 → 提示与缓存共用的那一份行（列名／展示类型／可空／注释；默认值不在这一份，
     * 那是表结构那一趟的另一条语句并进去的）。
     *
     * <p>第 70 轮把这段映射从 {@code shapeOracleish}／{@code shapeMysqlish} 里摘出来当<b>唯一出口</b>：
     * 平台库缓存里存的、{@code 别名.} 提示里摆的、表结构屏上画的是同一份形状，改一处不会留下另一处。
     */
    public List<Map<String, Object>> columnHints(Connection conn, String dbType, String table) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : columnsOn(conn, dbType, List.of(table)).getOrDefault(bare(table), List.of())) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", str(c.get("name")));
            row.put("type", colType(c) == null ? "" : colType(c));
            row.put("nullable", nullableOf(c));
            row.put("defaultValue", null);
            row.put("comment", c.get("comment"));
            out.add(row);
        }
        return out;
    }
    // ---------------------------------------------------------------- ⑥ 表结构（第 68 轮：点表名看主键／索引／外键）
    /** 一档最多摆这么多条（检查约束在 Oracle 里连 NOT NULL 都算，一张宽表能回上百条） */
    public static final int MAX_SHAPE_ROWS = 100;
    /**
     * 表结构面板上的一档。{@code status} 只有四态，界面按它画不同的字：
     * {@code ok}+有行＝库里真有几条；{@code ok}+空＝库里这一档真没有（例如这张表没建索引）；
     * {@code failed}＝这一档<b>没取到</b>，{@code reason} 就是库里的原话；
     * {@code na}＝<b>这一家库没有这个维度</b>（如 sqlite 不分属主），既不是「没有」也不是「没取到」。
     * 「没有」「没取到」「这一家没这维度」是三种不同的事实，绝不能合成一张空表。
     *
     * @param headers 表头（键＋中文列名），行数据按同样的键取；界面对它做通用渲染，各家库多一列少一列不用改前端
     */
    public record ShapeSection(String key, String title, String status, List<String[]> headers,
                               List<Map<String, Object>> rows, String note, String reason) {
        static ShapeSection ok(String key, String title, List<String[]> headers, List<Map<String, Object>> rows) {
            return new ShapeSection(key, title, "ok", headers, rows, null, null);
        }
        static ShapeSection ok(String key, String title, List<String[]> headers, List<Map<String, Object>> rows, String note) {
            return new ShapeSection(key, title, "ok", headers, rows, note, null);
        }
        static ShapeSection failed(String key, String title, String reason) {
            return new ShapeSection(key, title, "failed", List.of(), List.of(), null, reason);
        }
        static ShapeSection na(String key, String title, String why) {
            return new ShapeSection(key, title, "na", List.of(), List.of(), null, why);
        }
    }
    /**
     * 一张表的结构 + 实际发给库的那几条只读语句（出问题时界面能照读，不靠猜）+ 耗时。
     *
     * <p>后三个字段是第 69 轮补的「这张表到底是哪个用户的」那份事实：{@code owners} 是库里命中的每一个属主
     * （含对象类型与表级注释），{@code owner} 是下面七档实际摆的那一份，{@code dbUser} 是这条数据源配的账号。
     * 七档的 WHERE 已按 {@code owner} 过滤——同名不同属主的表不再静默并成一套。
     */
    public record TableShape(List<ShapeSection> sections, List<String> dictSqls, long latencyMs,
                             String owner, List<Map<String, Object>> owners, String dbUser) {}
    /** 这一家本轮有没有表结构通路（SQL Server／openGauss 的字典视图形状另成一套，第 68 轮拍板先不做） */
    private static boolean hasShape(String dbType) {
        return switch (dbType == null ? "" : dbType) {
            case "oracle", "dm", "mysql", "tidb", "gauss-mysql", "sqlite" -> true;
            default -> false;
        };
    }
    /** 结构面板各档的表头（一处定义，界面上列名与后端字段名同一份，不各写一遍） */
    private static final List<String[]> H_OWNER =
            List.of(new String[]{"owner", "属主（用户／模式）"}, new String[]{"kind", "对象类型"},
                    new String[]{"comment", "表级注释"}, new String[]{"mine", "是不是这个账号自己的"});
    private static final List<String[]> H_COLUMNS =
            List.of(new String[]{"name", "列名"}, new String[]{"type", "类型"}, new String[]{"nullable", "可空"},
                    new String[]{"defaultValue", "默认值"}, new String[]{"comment", "库里的中文注释"});
    private static final List<String[]> H_CONS =
            List.of(new String[]{"name", "约束名"}, new String[]{"columns", "列（按顺序）"}, new String[]{"state", "状态"});
    private static final List<String[]> H_INDEX =
            List.of(new String[]{"name", "索引名"}, new String[]{"columns", "列（按顺序）"},
                    new String[]{"unique", "唯一性"}, new String[]{"type", "索引类型"}, new String[]{"state", "状态"});
    private static final List<String[]> H_FK_OUT =
            List.of(new String[]{"name", "约束名"}, new String[]{"columns", "本表的列"},
                    new String[]{"refTable", "指向的表"}, new String[]{"refColumns", "被指向的列"},
                    new String[]{"onDelete", "它删了本表怎么办"});
    private static final List<String[]> H_FK_IN =
            List.of(new String[]{"fromTable", "那张表"}, new String[]{"name", "约束名"},
                    new String[]{"columns", "它的列"}, new String[]{"refColumns", "本表被指的列"});
    private static final List<String[]> H_CHECK =
            List.of(new String[]{"name", "约束名"}, new String[]{"state", "状态"}, new String[]{"condition", "条件原文"});
    /**
     * 一张表的完整结构：属主／用户（含对象类型与表级注释）、列（含默认值）／主键／唯一约束／索引／外键两个方向／检查约束。
     * 与 {@link #columnsOn}、{@link #objectsOn} 同一家族——每家库各写<b>写死的只读 SELECT</b>，
     * 带 {@code META_TIMEOUT_SEC} 超时，连接由调用方走 {@link #openReadOnly} 建好。
     *
     * <p>第 69 轮补的「属主」不是一列显示，而是一条口径：表名不带前缀时（{@code select * from T_DXMB}），
     * {@link #cond} 只按表名过滤，{@code ALL_*} 里凡是这个账号看得见的<b>同名表会并成一套档</b>——两个用户的
     * 列、索引、外键叠在同一屏上，看着像一张表。所以先问一趟「这个名字在库里命中哪几个用户」，定下一个属主后
     * 把名字拼成 {@code OWNER.TABLE} 再往下走七档（七档一行判据不用改，{@link #cond} 本来就认点分形式）。
     *
     * @param owner 界面点定的那一个属主；空＝后端自己定（命中 1 个直接用，命中多个取这个账号自己的那份，其余进候选）
     * @param dbUser 这条数据源配的账号，只用来判断「哪一份是它自己的」，不参与拼语句
     *
     * <p>每一档独立成败：某一家库少一列字典（比如没有删除规则）只会让那一档回 {@code failed} 并带库里那句原话，
     * 别的档照画。绝不因为一档取不到就整屏报错，也绝不把取不到画成「没有」。
     */
    public TableShape tableShapeOn(Connection conn, String dbType, String table,
                                   String owner, String dbUser) {
        long t0 = System.currentTimeMillis();
        List<String> sqls = new ArrayList<>();
        List<ShapeSection> out = new ArrayList<>();
        if (!hasShape(dbType)) {
            String why = dbType == null ? "没识别出库类型（环境里 db_type 空着、JDBC 串也不常见）"
                    : "这一家（" + dbType + "）本轮没做表结构通路：它的字典视图形状另成一套";
            out.add(ShapeSection.failed("shape", "表结构",
                    why + "——列注释、表名提示与手写语句都不受这条影响"));
            return new TableShape(out, sqls, System.currentTimeMillis() - t0, null, List.of(), dbUser);
        }
        List<Map<String, Object>> owners = ownerRows(conn, dbType, table, dbUser, sqls, out);
        String chosen = pickOwner(owner, owners, dbUser);
        String qualified = qualify(chosen, table);
        switch (dbType) {
            case "oracle", "dm" -> shapeOracleish(conn, dbType, out, sqls, qualified);
            case "mysql", "tidb", "gauss-mysql" -> shapeMysqlish(conn, dbType, out, sqls, qualified);
            default -> shapeSqlite(conn, out, sqls, qualified);
        }
        return new TableShape(out, sqls, System.currentTimeMillis() - t0, chosen, owners, dbUser);
    }
    /**
     * 第 0 档那条只读语句（这个名字在库里命中哪些用户）：表结构屏与第 70 轮的列提示定属主共用同一颗，
     * 两条路不会再各按各的大小写找属主。
     */
    public String ownerSql(String dbType, String table) {
        if ("oracle".equals(dbType) || "dm".equals(dbType)) {
            return "SELECT c.OWNER AS pf_owner, c.TABLE_TYPE AS pf_kind, c.COMMENTS AS pf_comment"
                    + " FROM ALL_TAB_COMMENTS c WHERE " + cond(List.of(table), "c.OWNER", "c.TABLE_NAME", true)
                    + " ORDER BY c.OWNER";
        }
        return "SELECT t.TABLE_SCHEMA AS pf_owner, t.TABLE_TYPE AS pf_kind, t.TABLE_COMMENT AS pf_comment"
                + " FROM information_schema.TABLES t WHERE " + cond(List.of(table), "t.TABLE_SCHEMA", "t.TABLE_NAME", false)
                + " ORDER BY t.TABLE_SCHEMA";
    }
    /**
     * 那条语句的回行（统一成 {@code owner／kind／comment／mine}）。取不到<b>照原话抛</b>，由调用方决定是画成
     * {@code failed} 还是回一句错误——本方法不替它编一个属主。sqlite 没有属主这个维度，回空表（不是失败）。
     */
    public List<Map<String, Object>> ownerRowsOn(Connection conn, String dbType, String table, String dbUser)
            throws Exception {
        if ("sqlite".equals(dbType)) return List.of();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : runRaw(conn, ownerSql(dbType, table))) {
            Map<String, Object> row = new LinkedHashMap<>();
            String o = str(r.get("pf_owner"));
            row.put("owner", o);
            row.put("kind", kindOf(str(r.get("pf_kind"))));
            row.put("comment", str(r.get("pf_comment")));
            row.put("mine", mineOf(o, dbUser));
            rows.add(row);
        }
        return rows;
    }
    /**
     * 第 0 档：这个名字在库里命中哪些用户。取回的行同时当候选给界面（点一个换一份七档）。
     * 取不到就把这一档画成 {@code failed} 并让七档退回「不带属主」的老写法——属主问不着不等于这张表读不了，
     * 但绝不能因此静默合并：这一档的失败原因会一直摆在屏上。
     */
    private List<Map<String, Object>> ownerRows(Connection conn, String dbType, String table,
                                                String dbUser, List<String> sqls, List<ShapeSection> out) {
        if ("sqlite".equals(dbType)) {
            out.add(ShapeSection.na("owner", "属主／用户",
                    "sqlite 没有用户／属主这个维度：一个文件就是一套表，不分属主（不是没取到，是这一家没这东西）"));
            return List.of();
        }
        sqls.add(ownerSql(dbType, table));
        List<Map<String, Object>> rows;
        try {
            rows = ownerRowsOn(conn, dbType, table, dbUser);
        } catch (Exception e) {
            out.add(ShapeSection.failed("owner", "属主／用户",
                    "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()))
                            + "（下面七档退回「只按表名过滤」，同名不同属主的表会并在一起，看到几档对不上就是这个原因）"));
            return List.of();
        }
        if (rows.isEmpty()) {
            out.add(ShapeSection.ok("owner", "属主／用户", H_OWNER, rows,
                    "库里没有这个名字的表或视图（这个账号看得见的字典视图里没有）——所以下面每一档都是空的，不是这张表没列"));
        } else {
            String chosen = pickOwner(null, rows, dbUser);
            out.add(ShapeSection.ok("owner", "属主／用户", H_OWNER, rows, rows.size() > 1
                    ? "这个名字在库里命中 " + rows.size() + " 个用户，下面七档摆的是 " + chosen
                            + " 那一份（默认取这个账号自己的；点上面那一行别的用户可换过去）"
                    : null));
        }
        return rows;
    }
    /** 定下摆哪一份：界面点定的 > 命中一个就用它 > 这个账号自己的 > 库里回的第一个。空属主（sqlite／没取到）返回 null＝退回不带前缀的老写法 */
    public static String pickOwner(String owner, List<Map<String, Object>> owners, String dbUser) {
        if (owner != null && !owner.isBlank()) return owner.trim();
        if (owners.isEmpty()) return null;
        if (owners.size() == 1) return str(owners.get(0).get("owner"));
        for (Map<String, Object> o : owners) {
            if ("是".equals(o.get("mine"))) return str(o.get("owner"));
        }
        return str(owners.get(0).get("owner"));
    }
    /** 把属主拼回表名：已经带前缀的原样用（{@link #cond} 认点分形式，不能拼成 {@code A.B.C}）；没属主也原样用 */
    public static String qualify(String owner, String table) {
        String t = table == null ? "" : table.trim();
        if (owner == null || owner.isBlank() || t.contains(".")) return t;
        return unquote(owner) + "." + bare(t);
    }
    /** 字典里的对象类型念成人话：Oracle/达梦回 TABLE／VIEW，MySQL 系回 BASE TABLE／VIEW */
    private static String kindOf(String k) {
        String s = unquote(k).toUpperCase(Locale.ROOT);
        if (s.isEmpty()) return "—";
        if (s.contains("VIEW")) return "视图";
        if (s.contains("TABLE")) return "表";
        return k;
    }
    /** 「是不是这个账号自己的」：拿数据源配的用户名比（与 {@link #objectsOn} 排前那份同一口径），比不了就说比不了 */
    private static String mineOf(String owner, String dbUser) {
        if (dbUser == null || dbUser.isBlank()) return "认不出（这条数据源没配用户名）";
        return owner.equalsIgnoreCase(unquote(dbUser).trim()) ? "是" : "否";
    }
    /** 一档的取数：SQL 先记进 {@code sqls}（成了、失败都要让界面看见发的是哪条），再跑；异常按原话收成 failed */
    private void one(Connection conn, List<ShapeSection> out, List<String> sqls,
                     String key, String title, String sql, java.util.function.Function<List<Map<String, Object>>,
                     List<Map<String, Object>>> build) {
        sqls.add(sql);
        ShapeSection s;
        try {
            List<Map<String, Object>> rows = build.apply(runRaw(conn, sql));
            String note = null;
            if (rows.size() > MAX_SHAPE_ROWS) {
                note = "这一档共 " + rows.size() + " 条，只摆前 " + MAX_SHAPE_ROWS + " 条（再多就不是看结构而是灌页面了）";
                rows = new ArrayList<>(rows.subList(0, MAX_SHAPE_ROWS));
            }
            s = ShapeSection.ok(key, title, headersOf(key), rows, note);
        } catch (Exception e) {
            s = ShapeSection.failed(key, title, "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage())));
        }
        out.add(s);
    }
    private List<String[]> headersOf(String key) {
        return switch (key) {
            case "primary", "unique" -> H_CONS;
            case "indexes" -> H_INDEX;
            case "fkOut" -> H_FK_OUT;
            case "fkIn" -> H_FK_IN;
            case "checks" -> H_CHECK;
            default -> H_COLUMNS;
        };
    }
    /** 结构面板专用的取数：列名原样小写留着。{@link #run} 会把带 name 的列折成 name、带 comment 的折成 comment，
     *  这一档一条语句里同时有 INDEX_NAME／TABLE_NAME／COLUMN_NAME，折了就分不出谁是谁。 */
    private List<Map<String, Object>> runRaw(Connection conn, String sql) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(META_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= n; i++) {
                        // LONG 列（Oracle 的 SEARCH_CONDITION／DATA_DEFAULT）也只能走 JdbcCell：驱动对象原样进 JSON 就是第 57 轮那个形状
                        row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), JdbcCell.of(rs.getObject(i)).value());
                    }
                    out.add(row);
                }
            }
        }
        return out;
    }
    /**
     * 「列」这一档的三态落点：{@code colErr} 非空＝整档没取到；{@code defNote} 非空＝列本体取到了、
     * 只有默认值那条语句挂了（默认值空着 ≠ 库里没默认值，这一条要在 note 里恒显说清）。
     */
    private static void addColSection(List<ShapeSection> out, String colErr, String defNote,
                                      List<Map<String, Object>> colRows) {
        if (colErr != null) {
            out.add(ShapeSection.failed("columns", "列", colErr));
            return;
        }
        out.add(new ShapeSection("columns", "列", "ok", H_COLUMNS, colRows, defNote, null));
    }
    /** Oracle／达梦：同一套 ALL_* 视图。过滤条件与 {@link #metaSql} 共用 {@link #cond}，属主大小写口径也就同一份。 */
    private void shapeOracleish(Connection conn, String dbType, List<ShapeSection> out,
                                List<String> sqls, String table) {
        String w = cond(List.of(table), "c.OWNER", "c.TABLE_NAME", true);
        // ① 列（含默认值）：列本体走 columnHints（里面就是 columnsOn 那一份），默认值另取一条再并进去——一条事实只有一个出口
        List<Map<String, Object>> colRows;
        String colErr = null;
        try {
            colRows = columnHints(conn, dbType, table);
        } catch (Exception e) {
            colRows = List.of();
            colErr = "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()));
        }
        String defSql = "SELECT c.COLUMN_NAME AS pf_col, c.DATA_DEFAULT AS pf_def FROM ALL_TAB_COLUMNS c"
                + " WHERE " + w + " ORDER BY c.COLUMN_ID";
        sqls.add(defSql);
        Map<String, String> defs = new LinkedHashMap<>();
        String defNote = null;
        try {
            for (Map<String, Object> r : runRaw(conn, defSql))
                defs.put(str(r.get("pf_col")).toLowerCase(Locale.ROOT), str(r.get("pf_def")));
        } catch (Exception e) {
            defNote = "默认值这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage())) + "（列名与注释照原样摆）";
        }
        for (Map<String, Object> row : colRows) {
            Object n = row.get("name");
            if (n != null) row.put("defaultValue", defs.get(String.valueOf(n).toLowerCase(Locale.ROOT)));
        }
        addColSection(out, colErr, defNote, colRows);
        one(conn, out, sqls, "primary", "主键",
                "SELECT c.CONSTRAINT_NAME AS pf_name, cc.COLUMN_NAME AS pf_col, c.STATUS AS pf_state"
                + " FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc"
                + " ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " WHERE c.CONSTRAINT_TYPE='P' AND " + w + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION",
                rows -> consWithState(rows));
        one(conn, out, sqls, "unique", "唯一约束",
                "SELECT c.CONSTRAINT_NAME AS pf_name, cc.COLUMN_NAME AS pf_col, c.STATUS AS pf_state"
                + " FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc"
                + " ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " WHERE c.CONSTRAINT_TYPE='U' AND " + w + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION",
                rows -> consWithState(rows));
        one(conn, out, sqls, "indexes", "索引",
                "SELECT i.INDEX_NAME AS pf_name, ic.COLUMN_NAME AS pf_col, i.UNIQUENESS AS pf_uniq,"
                + " i.INDEX_TYPE AS pf_itype, i.STATUS AS pf_state"
                + " FROM ALL_IND_COLUMNS ic JOIN ALL_INDEXES i"
                + " ON i.OWNER=ic.INDEX_OWNER AND i.INDEX_NAME=ic.INDEX_NAME"
                + " WHERE " + cond(List.of(table), "ic.TABLE_OWNER", "ic.TABLE_NAME", true)
                + " ORDER BY i.INDEX_NAME, ic.COLUMN_POSITION",
                rows -> indexesOf(rows));
        one(conn, out, sqls, "fkOut", "外键 · 本表指向谁",
                "SELECT c.CONSTRAINT_NAME AS pf_name, cc.COLUMN_NAME AS pf_col, c.DELETE_RULE AS pf_ondel,"
                + " r.TABLE_NAME AS pf_rtable, rcc.COLUMN_NAME AS pf_rcol"
                + " FROM ALL_CONSTRAINTS c"
                + " JOIN ALL_CONS_COLUMNS cc ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME"
                + "   AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " JOIN ALL_CONSTRAINTS r ON r.OWNER=c.R_OWNER AND r.CONSTRAINT_NAME=c.R_CONSTRAINT_NAME"
                + " JOIN ALL_CONS_COLUMNS rcc ON rcc.OWNER=r.OWNER AND rcc.CONSTRAINT_NAME=r.CONSTRAINT_NAME"
                + "   AND rcc.POSITION=cc.POSITION"
                + " WHERE c.CONSTRAINT_TYPE='R' AND " + w + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION",
                rows -> fkOutOf(rows));
        one(conn, out, sqls, "fkIn", "外键 · 谁指向本表",
                "SELECT c.TABLE_NAME AS pf_ftable, c.CONSTRAINT_NAME AS pf_name,"
                + " cc.COLUMN_NAME AS pf_col, rcc.COLUMN_NAME AS pf_rcol"
                + " FROM ALL_CONSTRAINTS c"
                + " JOIN ALL_CONS_COLUMNS cc ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME"
                + "   AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " JOIN ALL_CONSTRAINTS r ON r.OWNER=c.R_OWNER AND r.CONSTRAINT_NAME=c.R_CONSTRAINT_NAME"
                + " JOIN ALL_CONS_COLUMNS rcc ON rcc.OWNER=r.OWNER AND rcc.CONSTRAINT_NAME=r.CONSTRAINT_NAME"
                + "   AND rcc.POSITION=cc.POSITION"
                + " WHERE c.CONSTRAINT_TYPE='R' AND " + cond(List.of(table), "r.OWNER", "r.TABLE_NAME", true)
                + " ORDER BY c.OWNER, c.TABLE_NAME, c.CONSTRAINT_NAME, cc.POSITION",
                rows -> fkInOf(rows));
        one(conn, out, sqls, "checks", "检查约束",
                "SELECT c.CONSTRAINT_NAME AS pf_name, c.STATUS AS pf_state, c.SEARCH_CONDITION AS pf_cond"
                + " FROM ALL_CONSTRAINTS c WHERE c.CONSTRAINT_TYPE='C' AND " + w + " ORDER BY c.CONSTRAINT_NAME",
                rows -> {
                    List<Map<String, Object>> out2 = new ArrayList<>();
                    for (Map<String, Object> r : rows) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("name", str(r.get("pf_name")));
                        row.put("state", stateOf(r.get("pf_state")));
                        row.put("condition", str(r.get("pf_cond")).replaceAll("\\s+", " "));
                        out2.add(row);
                    }
                    return out2;
                });
    }
    /** 列的可空性：字典视图各家列名不同，这里只认 columnsOn 统一后的那两三种形状 */
    private static String nullableOf(Map<String, Object> c) {
        Object v = c.get("nullable") != null ? c.get("nullable") : c.get("is_nullable");
        String s = str(v).toUpperCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        return ("NO".equals(s) || "N".equals(s)) ? "否" : "是";
    }
    private static String stateOf(Object v) {
        String s = str(v).toUpperCase(Locale.ROOT);
        return switch (s) {
            case "" -> "";
            case "ENABLED" -> "启用";
            case "DISABLED" -> "已禁用";
            case "VALIDATED", "VALID" -> "有效";
            case "UNUSABLE" -> "不可用";
            default -> s;
        };
    }
    /** 约束行 → 「约束名／列（按顺序）／状态」：状态取<b>这一组自己的第一行</b>，不是全局第一行 */
    private List<Map<String, Object>> consWithState(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String name = str(r.get("pf_name"));
            by.computeIfAbsent(name.isEmpty() ? "（字典没回约束名）" : name, k -> new ArrayList<>()).add(r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : by.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            List<String> cols = new ArrayList<>();
            for (Map<String, Object> r : e.getValue()) {
                String c = str(r.get("pf_col"));
                if (!c.isEmpty()) cols.add(c);
            }
            row.put("name", e.getKey());
            row.put("columns", String.join("、", cols));
            row.put("state", stateOf(e.getValue().get(0).get("pf_state")));
            out.add(row);
        }
        return out;
    }
    private List<Map<String, Object>> indexesOf(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        for (Map<String, Object> r : rows)
            by.computeIfAbsent(str(r.get("pf_name")), k -> new ArrayList<>()).add(r);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : by.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            List<String> cols = new ArrayList<>();
            for (Map<String, Object> r : e.getValue()) {
                String c = str(r.get("pf_col"));
                if (!c.isEmpty()) cols.add(c);
            }
            String uniq = str(e.getValue().get(0).get("pf_uniq")).toUpperCase(Locale.ROOT);
            row.put("name", e.getKey());
            row.put("columns", String.join("、", cols));
            // 只认归一化后的 UNIQUE／NONUNIQUE 两个值（各家库在各自的取数语句里先归一，见 shapeOracleish／shapeMysqlish／shapeSqlite）。
            // 第 68 轮真 Oracle 实测抓到两件事：① 早先按 contains("UNIQUE") 判，把 NONUNIQUE 也读成了「唯一」；
            // ② 同一个 0/1 在 MySQL 是 NON_UNIQUE（1＝不唯一）、在 sqlite 是 unique（1＝唯一），意义正相反，
            //   所以绝不能用一份数字判据糊过去——认不出的值原样摆出来，不替它编一个结论。
            row.put("unique", switch (uniq) {
                case "" -> "";
                case "UNIQUE", "Y", "YES", "TRUE" -> "唯一";
                case "NONUNIQUE", "N", "NO", "FALSE" -> "非唯一";
                default -> uniq;
            });
            row.put("type", str(e.getValue().get(0).get("pf_itype")));
            row.put("state", stateOf(e.getValue().get(0).get("pf_state")));
            out.add(row);
        }
        return out;
    }
    private List<Map<String, Object>> fkOutOf(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        for (Map<String, Object> r : rows)
            by.computeIfAbsent(str(r.get("pf_name")), k -> new ArrayList<>()).add(r);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : by.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            List<String> cols = new ArrayList<>(), rc = new ArrayList<>();
            for (Map<String, Object> r : e.getValue()) {
                cols.add(str(r.get("pf_col")));
                rc.add(str(r.get("pf_rcol")));
            }
            row.put("name", e.getKey());
            row.put("columns", String.join("、", cols));
            row.put("refTable", str(e.getValue().get(0).get("pf_rtable")));
            row.put("refColumns", String.join("、", rc));
            row.put("onDelete", str(e.getValue().get(0).get("pf_ondel")));
            out.add(row);
        }
        return out;
    }
    private List<Map<String, Object>> fkInOf(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> by = new LinkedHashMap<>();
        for (Map<String, Object> r : rows)
            by.computeIfAbsent(str(r.get("pf_ftable")) + "\u0000" + str(r.get("pf_name")), k -> new ArrayList<>()).add(r);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : by.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            List<String> cols = new ArrayList<>(), rc = new ArrayList<>();
            for (Map<String, Object> r : e.getValue()) {
                cols.add(str(r.get("pf_col")));
                rc.add(str(r.get("pf_rcol")));
            }
            row.put("fromTable", str(e.getValue().get(0).get("pf_ftable")));
            row.put("name", str(e.getValue().get(0).get("pf_name")));
            row.put("columns", String.join("、", cols));
            row.put("refColumns", String.join("、", rc));
            out.add(row);
        }
        return out;
    }
    /** MySQL／TiDB／Gauss(for MySQL)：information_schema 那一套（TABLE_CONSTRAINTS 定类型、KEY_COLUMN_USAGE 定列、STATISTICS 定索引） */
    private void shapeMysqlish(Connection conn, String dbType, List<ShapeSection> out,
                               List<String> sqls, String table) {
        String w = cond(List.of(table), "tc.TABLE_SCHEMA", "tc.TABLE_NAME", false);
        List<Map<String, Object>> colRows;
        String colErr = null;
        try {
            colRows = columnHints(conn, dbType, table);      // 列本体与列提示、平台库缓存同一份形状（第 70 轮收成一颗）
        } catch (Exception e) {
            colRows = List.of();
            colErr = "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()));
        }
        String defSql = "SELECT c.COLUMN_NAME AS pf_col, c.COLUMN_DEFAULT AS pf_def, c.EXTRA AS pf_extra"
                + " FROM information_schema.COLUMNS c WHERE "
                + cond(List.of(table), "c.TABLE_SCHEMA", "c.TABLE_NAME", false)
                + " ORDER BY c.ORDINAL_POSITION";
        sqls.add(defSql);
        String defNote = null;
        try {
            Map<String, String> defs = new LinkedHashMap<>();
            for (Map<String, Object> r : runRaw(conn, defSql))
                defs.put(str(r.get("pf_col")).toLowerCase(Locale.ROOT),
                        r.get("pf_def") == null ? "NULL" : str(r.get("pf_def"))
                        + (str(r.get("pf_extra")).isEmpty() ? "" : " [" + str(r.get("pf_extra")) + "]"));
            for (Map<String, Object> row : colRows) {
                Object n = row.get("name");
                if (n != null) row.put("defaultValue", defs.get(String.valueOf(n).toLowerCase(Locale.ROOT)));
            }
        } catch (Exception e) {
            defNote = "默认值这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage())) + "（列名与注释照原样摆）";
        }
        if (colErr != null) out.add(ShapeSection.failed("columns", "列", colErr));
        else addColSection(out, null, defNote, colRows);
        one(conn, out, sqls, "primary", "主键",
                consSql(w, "PRIMARY KEY"), rows -> consWithState(rows));
        one(conn, out, sqls, "unique", "唯一约束",
                consSql(w, "UNIQUE KEY"), rows -> consWithState(rows));
        one(conn, out, sqls, "indexes", "索引",
                "SELECT s.INDEX_NAME AS pf_name, s.COLUMN_NAME AS pf_col,"
                + " CASE s.NON_UNIQUE WHEN 0 THEN 'UNIQUE' ELSE 'NONUNIQUE' END AS pf_uniq,"
                + " s.INDEX_TYPE AS pf_itype, '' AS pf_state FROM information_schema.STATISTICS s WHERE "
                + cond(List.of(table), "s.TABLE_SCHEMA", "s.TABLE_NAME", false)
                + " ORDER BY s.INDEX_NAME, s.SEQ_IN_INDEX", rows -> indexesOf(rows));
        one(conn, out, sqls, "fkOut", "外键 · 本表指向谁",
                "SELECT kcu.CONSTRAINT_NAME AS pf_name, kcu.COLUMN_NAME AS pf_col,"
                + " kcu.REFERENCED_TABLE_NAME AS pf_rtable, kcu.REFERENCED_COLUMN_NAME AS pf_rcol,"
                + " rc.DELETE_RULE AS pf_ondel"
                + " FROM information_schema.KEY_COLUMN_USAGE kcu"
                + " LEFT JOIN information_schema.REFERENTIAL_CONSTRAINTS rc"
                + " ON rc.CONSTRAINT_SCHEMA=kcu.CONSTRAINT_SCHEMA AND rc.CONSTRAINT_NAME=kcu.CONSTRAINT_NAME"
                + " WHERE kcu.REFERENCED_TABLE_NAME IS NOT NULL AND "
                + cond(List.of(table), "kcu.TABLE_SCHEMA", "kcu.TABLE_NAME", false)
                + " ORDER BY kcu.CONSTRAINT_NAME, kcu.ORDINAL_POSITION", rows -> fkOutOf(rows));
        one(conn, out, sqls, "fkIn", "外键 · 谁指向本表",
                "SELECT kcu.TABLE_NAME AS pf_ftable, kcu.CONSTRAINT_NAME AS pf_name,"
                + " kcu.COLUMN_NAME AS pf_col, kcu.REFERENCED_COLUMN_NAME AS pf_rcol"
                + " FROM information_schema.KEY_COLUMN_USAGE kcu"
                + " WHERE kcu.REFERENCED_TABLE_NAME IS NOT NULL AND "
                + cond(List.of(table), "kcu.REFERENCED_TABLE_SCHEMA", "kcu.REFERENCED_TABLE_NAME", false)
                + " ORDER BY kcu.TABLE_SCHEMA, kcu.TABLE_NAME, kcu.CONSTRAINT_NAME, kcu.ORDINAL_POSITION",
                rows -> fkInOf(rows));
        one(conn, out, sqls, "checks", "检查约束",
                "SELECT tc.CONSTRAINT_NAME AS pf_name, '' AS pf_state, ch.CHECK_CLAUSE AS pf_cond"
                + " FROM information_schema.TABLE_CONSTRAINTS tc"
                + " JOIN information_schema.CHECK_CONSTRAINTS ch"
                + " ON ch.CONSTRAINT_SCHEMA=tc.CONSTRAINT_SCHEMA AND ch.CONSTRAINT_NAME=tc.CONSTRAINT_NAME"
                + " WHERE tc.CONSTRAINT_TYPE='CHECK' AND " + w
                + " ORDER BY tc.CONSTRAINT_NAME", rows -> {
                    List<Map<String, Object>> out2 = new ArrayList<>();
                    for (Map<String, Object> r : rows) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("name", str(r.get("pf_name")));
                        row.put("state", stateOf(r.get("pf_state")));
                        row.put("condition", str(r.get("pf_cond")).replaceAll("\\s+", " "));
                        out2.add(row);
                    }
                    return out2;
                });
    }
    /** MySQL 系的约束→列两条 JOIN（主键与唯一约束只差 CONSTRAINT_TYPE 那一个词） */
    private String consSql(String w, String type) {
        return "SELECT tc.CONSTRAINT_NAME AS pf_name, kcu.COLUMN_NAME AS pf_col, '' AS pf_state"
                + " FROM information_schema.TABLE_CONSTRAINTS tc"
                + " JOIN information_schema.KEY_COLUMN_USAGE kcu"
                + " ON kcu.CONSTRAINT_SCHEMA=tc.CONSTRAINT_SCHEMA AND kcu.CONSTRAINT_NAME=tc.CONSTRAINT_NAME"
                + " AND kcu.TABLE_NAME=tc.TABLE_NAME"
                + " WHERE tc.CONSTRAINT_TYPE='" + type + "' AND " + w
                + " ORDER BY tc.CONSTRAINT_NAME, kcu.ORDINAL_POSITION";
    }
    /** SQLite：pragma 天生一表一查；索引名来自库里，拼进 pragma 参数前一律按字符串字面量转义 */
    private void shapeSqlite(Connection conn, List<ShapeSection> out, List<String> sqls, String table) {
        String bare = bare(table);
        String tiSql = "SELECT name AS pf_col, type AS pf_type, \"notnull\" AS pf_nn, dflt_value AS pf_def,"
                + " pk AS pf_pk FROM pragma_table_info('" + lit(bare) + "')";
        sqls.add(tiSql);
        List<Map<String, Object>> ti;
        try {
            ti = runRaw(conn, tiSql);
        } catch (Exception e) {
            out.add(ShapeSection.failed("shape", "表结构",
                    "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()))));
            return;
        }
        List<Map<String, Object>> colRows = new ArrayList<>();
        Map<Integer, String> pk = new TreeMap<>();      // 按主键里的<b>位次</b>排，不是按建表时的列序
        for (Map<String, Object> r : ti) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", str(r.get("pf_col")));
            row.put("type", str(r.get("pf_type")));
            row.put("nullable", "0".equals(str(r.get("pf_nn"))) ? "是" : "否");
            row.put("defaultValue", r.get("pf_def"));
            row.put("comment", null);      // 这一家没有列注释这个东西（库里就没地方存），不是没取到
            colRows.add(row);
            int p = (int) Math.round(dbl(r.get("pf_pk")));
            if (p > 0) pk.put(p, str(r.get("pf_col")));
        }
        out.add(ShapeSection.ok("columns", "列", H_COLUMNS, colRows,
                "这一家的字典里没有列注释这一列：不是没取到，是它没地方存"));
        Map<String, Object> pkRow = new LinkedHashMap<>();
        pkRow.put("name", "（这一家不给主键命名）");
        pkRow.put("columns", String.join("、", pk.values()));
        pkRow.put("state", "");
        out.add(pk.isEmpty() ? ShapeSection.ok("primary", "主键", H_CONS, List.of())
                : ShapeSection.ok("primary", "主键", H_CONS, List.of(pkRow)));
        // 索引：pragma_index_info 的参数是<b>索引名字面量</b>，不能拿列去喂，所以先取名再逐条问
        String ilSql = "SELECT name AS pf_name, \"unique\" AS pf_uniq, origin AS pf_origin"
                + " FROM pragma_index_list('" + lit(bare) + "') ORDER BY seq";
        sqls.add(ilSql);
        try {
            List<Map<String, Object>> idx = new ArrayList<>();
            for (Map<String, Object> l : runRaw(conn, ilSql)) {
                String in = str(l.get("pf_name"));
                if (in.isEmpty()) continue;
                String infoSql = "SELECT name AS pf_col FROM pragma_index_info('" + lit(in) + "') ORDER BY seqno";
                sqls.add(infoSql);
                for (Map<String, Object> c : runRaw(conn, infoSql)) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("pf_name", in);
                    row.put("pf_col", str(c.get("pf_col")));
                    row.put("pf_uniq", "1".equals(str(l.get("pf_uniq"))) ? "UNIQUE" : "NONUNIQUE");
                    row.put("pf_itype", sqliteOrigin(str(l.get("pf_origin"))));
                    row.put("pf_state", "");      // 这一家没有「可用／不可用」这种索引状态，留空不是没取到
                    idx.add(row);
                }
            }
            out.add(ShapeSection.ok("indexes", "索引", H_INDEX, indexesOf(idx),
                    idx.isEmpty() ? null : "「索引类型」这一列是 pragma_index_list 的 origin：这条索引是建表时自动带的、还是单独 CREATE INDEX 建的"));
        } catch (Exception e) {
            out.add(ShapeSection.failed("indexes", "索引",
                    "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()))));
        }
        one(conn, out, sqls, "fkOut", "外键 · 本表指向谁",
                "SELECT f.id AS pf_id, f.seq AS pf_seq, f.\"table\" AS pf_rtable, f.\"from\" AS pf_col,"
                + " f.\"to\" AS pf_rcol, f.on_delete AS pf_ondel FROM pragma_foreign_key_list('" + lit(bare) + "') f"
                + " ORDER BY f.id, f.seq", rows -> fkOutOf(rows));
        // 谁指向本表：这一家没有反向外键视图，只能扫库里的表逐张问外键（上限兜住，绝不当自动补全用）
        String scanSql = "SELECT name AS pf_tbl FROM sqlite_master WHERE type='table'"
                + " AND name NOT LIKE 'sqlite_%' ORDER BY name LIMIT " + (MAX_SHAPE_ROWS + 1);
        sqls.add(scanSql);
        try {
            List<Map<String, Object>> tabs = runRaw(conn, scanSql);
            List<Map<String, Object>> hits = new ArrayList<>();
            boolean truncated = tabs.size() > MAX_SHAPE_ROWS;
            int scanned = Math.min(tabs.size(), MAX_SHAPE_ROWS);
            for (int i = 0; i < scanned; i++) {
                String tn = str(tabs.get(i).get("pf_tbl"));
                if (tn.isEmpty() || tn.equalsIgnoreCase(bare)) continue;
                String q = "SELECT f.\"table\" AS pf_rtable, f.\"from\" AS pf_col, f.\"to\" AS pf_rcol"
                        + " FROM pragma_foreign_key_list('" + lit(bare(tn)) + "') f";
                sqls.add(q);
                for (Map<String, Object> r : runRaw(conn, q)) {
                    if (!bare(str(r.get("pf_rtable"))).equalsIgnoreCase(bare)) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("fromTable", tn);
                    row.put("name", "（这一家不给外键约束命名）");
                    row.put("columns", str(r.get("pf_col")));
                    row.put("refColumns", str(r.get("pf_rcol")));
                    hits.add(row);
                }
            }
            out.add(ShapeSection.ok("fkIn", "外键 · 谁指向本表", H_FK_IN, hits,
                    "这一家没有反向外键视图：这一档是逐张表问 pragma_foreign_key_list 问出来的（扫了 "
                    + scanned + " 张表" + (truncated ? "，库里的表超过 " + MAX_SHAPE_ROWS + " 张，剩下的没扫" : "") + "）"));
        } catch (Exception e) {
            out.add(ShapeSection.failed("fkIn", "外键 · 谁指向本表",
                    "这一档没从库里取到：" + firstLine(String.valueOf(e.getMessage()))));
        }
        out.add(ShapeSection.na("checks", "检查约束",
                "这一家没这一档可查：SQLite 的 CHECK 只写在 CREATE TABLE 文本里，字典视图里没有单独一档——"
                        + "不是没取到，是这一家没这东西（要看约束只能读那张表的建表原文）"));
    }
    /**
     * pragma_index_list 的 origin → 中文。这一列只有四个取值（第 68 轮在真 sqlite 上建了
     * 主键＋UNIQUE＋CREATE INDEX 三种，实测回来就是 {@code c}／{@code u}／{@code pk}）：
     * c＝单独 CREATE INDEX 建的，u＝UNIQUE 约束自动带的，pk＝主键自动带的，ck＝CHECK 约束自动带的。
     * 认不出的原样带出——宁可见到生字母，也不把「不知道」翻成一句假中文。
     */
    private static String sqliteOrigin(String o) {
        return switch (o == null ? "" : o.toLowerCase(Locale.ROOT)) {
            case "c" -> "CREATE INDEX 建的";
            case "pk" -> "主键自动带的";
            case "u" -> "唯一约束自动带的";
            case "ck" -> "检查约束自动带的";
            default -> o;
        };
    }
    /** 一趟 DDL 语句最多搬这么多字符进响应（单段上限，界面上会说截了多少） */
    public static final int MAX_DDL_CHARS = 100_000;
    /**
     * 按字典拼一段脚本时，一列一条的那些档（列、列注释）最多取多少条。
     * <b>这里不能用 {@link #MAX_SHAPE_ROWS}＝100</b>：那一档是「看结构」的显示口径，而真库里 200 列的表很常见
     * （第 72 轮在达梦业务库上见过 300+ 列的），按 100 截一刀就端出一张<b>缺列的建表语句</b>——
     * 用户照着建出来会少一半字段，比不给更糟。超了这个数照实在段注里说「后面的没拼进」。
     */
    public static final int MAX_DICT_COLS = 2000;
    /** 库里以 ALTER 补的约束：名字已经在 CREATE TABLE 原文里出现过就不重复列（重复执行会撞 ORA-02264） */
    private static final Pattern ADD_CONS =
            Pattern.compile("(?i)ADD\\s+CONSTRAINT\\s+\"?([A-Za-z_][A-Za-z0-9_$#]*)\"?");
    /** {@code CREATE [UNIQUE|BITMAP] INDEX 属主.索引名 ON ...} 里的索引名（第 73 轮：整段要去掉与建表原文重复的那几条） */
    private static final Pattern CREATE_IDX =
            Pattern.compile("(?i)CREATE\\s+(?:UNIQUE\\s+|BITMAP\\s+)*INDEX\\s+(?:\"?[\\w$#]+\"?\\s*\\.\\s*)?\"?([A-Za-z_][A-Za-z0-9_$#]*)\"?");
    /** 一段建表原文里声明的约束名（大写），用来认出「这条索引就是这个约束自带的那一条」 */
    private static Set<String> constraintNames(String tableText) {
        Set<String> out = new LinkedHashSet<>();
        if (tableText == null) return out;
        var m = CONSTRAINT_DECL.matcher(tableText);
        while (m.find()) out.add(m.group(1).toUpperCase(Locale.ROOT));
        return out;
    }
    private static final Pattern CONSTRAINT_DECL =
            Pattern.compile("(?i)\\bCONSTRAINT\\s+\"?([A-Za-z_][A-Za-z0-9_$#]*)\"?");
    /**
     * 建表脚本里的一段。
     *
     * <p>{@code status} 用表结构面板那三个词（第 68 轮定的口径）：{@code ok}＝这段取到了，文本为空＝库里这一类
     * <b>真没有</b>（{@code note} 会照着说）；{@code failed}＝<b>没取到</b>，{@code reason} 是库里原话；
     * {@code na}＝<b>这一家没这一档</b>。三种事实不合成一张空表。
     *
     * <p>{@code source} 是本轮拍板的那条口径：{@code db}＝这段文字是<b>库里给的原话</b>，{@code dict}＝这段是
     * <b>本工程按字典视图拼的</b>（不是库里的原文）。界面对两种来源画不同的字，绝不把拼的说成库给的。
     */
    public record DdlPart(String key, String title, String status, String source,
                          String text, String note, String reason) {
        static DdlPart db(String key, String title, String text, String note) {
            return new DdlPart(key, title, "ok", "db", text, note, null);
        }
        static DdlPart dict(String key, String title, String text, String note) {
            return new DdlPart(key, title, "ok", "dict", text, note, null);
        }
        static DdlPart failed(String key, String title, String reason) {
            return new DdlPart(key, title, "failed", null, "", null, reason);
        }
        static DdlPart na(String key, String title, String why) {
            return new DdlPart(key, title, "na", null, "", null, why);
        }
    }
    /**
     * 一张表的建表脚本。
     *
     * <p>{@code script} 是把 {@code parts} 里<b>取到的</b>那几段按顺序拼好的一整段（每段前一行 {@code --} 标来源，
     * 库里没带分号的段末补一颗）——「复制整段」与「贴进语句框」都只用这一份，两处不会再各拼各的。
     * {@code kind} 是库里说的对象类型念成人话那一份（表／视图），界面据此摆「建表语句」还是「建视图语句」。
     *
     * <p>{@code unquoted}／{@code keptQuoted}（第 73 轮）只说<b>整段这一份</b>：摘掉的双引号处数、摘不掉而仍带引号的
     * 处数（名字本身小写／混合大小写，或撞保留字）。屏上逐段那几块是逐字原文，不参与整理、也不计这两个数。
     *
     * <p>{@code semis}（同第 73 轮，也是整段这一份）＝库里给的那一段末尾本来没带分号、拼进整段时补上的段数。
     * {@code DBMS_METADATA.GET_DDL('TABLE')} 回的 CREATE TABLE 那一段就是没分号的，不补的话切分时这一段会把
     * 下一段吞成一条语句（第 73 轮在真 Oracle 上按整段回建，第一枪就撞 ORA-00922）。屏上那一段照旧逐字不动。
     */
    public record TableDdl(List<DdlPart> parts, String script, List<String> ddlSqls, long latencyMs,
                           String owner, String kind, String dbUser, int unquoted, int keptQuoted, int semis) {}
    /**
     * 第⑪件：一张表的建表语句（DDL）。口径是本轮拍板的两条——
     * <b>①库原文优先，拼的必须标注</b>：库里给得出原文的那几家（Oracle／达梦的 {@code DBMS_METADATA}、
     * MySQL 系的 {@code SHOW CREATE TABLE}、sqlite 的 {@code sqlite_master.sql}）就照抄库里的回话；
     * 给不出的那一段（达梦的注释，实测它的 {@code GET_DEPENDENT_DDL('COMMENT')} 会把<b>全库</b>注释倒出来、
     * 且注释值不带引号）才按字典视图拼，并在 {@code source=dict} 里说死「这不是库里的原文」。
     * <b>②连索引和注释一起给完整脚本</b>：CREATE TABLE 本体／补充约束／索引／注释各是一段，各自成败。
     *
     * <p>每一段独立成败（与 {@link #tableShapeOn} 七档同一条规矩）：某一段挂了只让那一段回 {@code failed} 并带
     * 库里那句原话，别的段照给；库里回「这一类没有对象」（Oracle {@code ORA-31608}、达梦「无效的对象类型」）
     * 判成<b>这一类没有</b>而不是没取到——第 72 轮在真 Oracle 上就是这么撞的。
     *
     * <p>属主与对象类型走 {@link #ownerRowsOn} 那同一颗（第 69 轮收成单点的那一份），所以这里说的「表 KDBASE.T」
     * 和结构屏上摆的是同一张；问不着属主时退回不带前缀的写法，让库里按当前模式找，并把这件事写进段注里。
     *
     * @param owner 界面点定的属主；空＝后端按 {@link #pickOwner} 定
     */
    public TableDdl tableDdlOn(Connection conn, String dbType, String table, String owner, String dbUser) {
        long t0 = System.currentTimeMillis();
        List<DdlPart> parts = new ArrayList<>();
        List<String> sqls = new ArrayList<>();
        if (!hasShape(dbType)) {
            String why = dbType == null ? "没识别出库类型（环境里 db_type 空着、JDBC 串也不常见）"
                    : "这一家（" + dbType + "）本轮没做建表语句通路：它的字典与元数据接口另成一套";
            parts.add(DdlPart.na("ddl", "建表语句",
                    why + "——表结构、列注释、表名提示与手写语句都不受这条影响"));
            return new TableDdl(parts, "", sqls, System.currentTimeMillis() - t0, null, null, dbUser, 0, 0, 0);
        }
        String chosen = owner == null || owner.isBlank() ? null : owner.trim();
        String kind = null;
        String ownerErr = null;
        if (!"sqlite".equals(dbType)) {
            try {
                List<Map<String, Object>> rows = ownerRowsOn(conn, dbType, table, dbUser);
                chosen = pickOwner(owner, rows, dbUser);
                for (Map<String, Object> r : rows) {
                    String o = str(r.get("owner"));
                    if (chosen == null || o.equalsIgnoreCase(unquote(chosen))) {
                        kind = str(r.get("kind"));
                        break;
                    }
                }
            } catch (Exception e) {
                ownerErr = "属主没从库里问到（" + firstLine(String.valueOf(e.getMessage()))
                        + "），下面按「不带属主」问的：库里当前模式下同名那张表";
            }
        }
        String qualified = qualify(chosen, table);
        switch (dbType) {
            case "oracle", "dm" -> ddlOracleish(conn, dbType, parts, sqls, qualified, kind, ownerErr);
            case "mysql", "tidb", "gauss-mysql" -> ddlMysqlish(parts, qualified, kind, ownerErr);
            default -> {
                // sqlite 没有属主这一档，所以对象类型只能从抄回来的那句原文认（sqlite_master.type）
                String k = ddlSqlite(conn, parts, sqls, qualified);
                if (k != null) kind = k;
            }
        }
        DdlScript script = joinDdl(parts, dbType);
        return new TableDdl(parts, script.text(), sqls, System.currentTimeMillis() - t0, chosen, kind, dbUser,
                script.unquoted(), script.keptQuoted(), script.semis());
    }
    /** Oracle／达梦：都认 {@code DBMS_METADATA}，但两家能给的段不一样（注释那一档只有 Oracle 给得出原文） */
    private void ddlOracleish(Connection conn, String dbType, List<DdlPart> out, List<String> sqls,
                              String qualified, String kind, String ownerErr) {
        boolean isView = "视图".equals(kind);
        String objType = isView ? "VIEW" : "TABLE";
        String nameLit = lit(bare(qualified).toUpperCase(Locale.ROOT));
        int dot = qualified.lastIndexOf('.');
        String ownLit = dot > 0 ? lit(bareOwner(qualified.substring(0, dot)).toUpperCase(Locale.ROOT)) : null;
        String tail = ownLit == null ? "" : ",'" + ownLit + "'";
        String base = "DBMS_METADATA.GET_DDL('" + objType + "','" + nameLit + "'" + tail + ")";
        String dep = "DBMS_METADATA.GET_DEPENDENT_DDL('%s','" + nameLit + "'" + tail + ")";
        // ① CREATE TABLE／CREATE VIEW 本体：库里给原文就照抄
        String tableSql = "SELECT " + base + " AS pf_ddl FROM DUAL";
        sqls.add(tableSql);
        String tableText = "";
        String err = null;
        try {
            tableText = oneDdl(conn, tableSql);
        } catch (Exception e) {
            err = firstLine(String.valueOf(e.getMessage()));
        }
        if (err != null) {
            if ("dm".equals(dbType) && readOnlyTxErr(err)) {
                // 库里这条通路是被「只读连接」拦下的，不是这张表没东西、也不是这个账号没权限。
                // 不能为拿一句原文就把 ⑥ 台这趟改成可写（零写入业务库是历轮定死的），所以整段改按字典拼，
                // 每一段都标 source=dict 并把「库里那条通路为什么取不到、这次给的是拼的」写死在段注里。
                ddlDmFromDict(conn, out, sqls, qualified, isView, ownerErr, err);
                return;
            }
            out.add(DdlPart.failed("table", isView ? "建视图语句" : "建表语句（CREATE TABLE 本体）",
                    "这段没从库里取到：" + err + "（表名或属主对不上、这个账号没有读元数据的权限，都会走到这一句。"
                            + "这一条按库里字典登记的写法把名字转成大写递给 DBMS_METADATA——"
                            + "若这张表当年是带双引号按小写建的，它认的是原样大小写，这一句就取不着）"));
            return;
        }
        if (tableText.isBlank()) {
            out.add(DdlPart.failed("table", isView ? "建视图语句" : "建表语句（CREATE TABLE 本体）",
                    "库里这条语句回的是空文本——不敢当成「这张表没东西」，也没法拼进脚本"));
            return;
        }
        StringBuilder n = new StringBuilder();
        if ("oracle".equals(dbType)) {
            n.append("库里原文带着存储／表空间这些物理属性（PCTFREE／STORAGE／TABLESPACE），那是库给的原话，"
                    + "一个字没替您改；换一家库建同名表要自己摘。");
            n.append("主键／唯一／检查约束也写在这一段里，下面「补充约束」那一档只补这条原文里没有的。");
        } else {
            n.append("达梦给的这一段已含主键与唯一约束；索引另在「索引」那一档。");
        }
        if (ownerErr != null) n.append(ownerErr);
        out.add(DdlPart.db("table", isView ? "建视图语句" : "建表语句（CREATE TABLE 本体）",
                tableText, n.toString()));
        // ② 补充约束：库里以 ALTER 形式再给一遍的那些，按约束名去掉与上一段重复的
        ddlDependent(conn, out, sqls, "cons", "补充约束（ALTER TABLE 形式）",
                String.format(dep, "CONSTRAINT"), "ALTER", tableText, ownerErr);
        if ("oracle".equals(dbType)) {
            ddlDependent(conn, out, sqls, "fk", "引用约束（外键 ALTER TABLE 形式）",
                    String.format(dep, "REF_CONSTRAINT"), "ALTER", tableText, ownerErr);
        } else {
            out.add(DdlPart.na("fk", "引用约束（外键 ALTER TABLE 形式）",
                    "达梦的 DBMS_METADATA 没有 REF_CONSTRAINT 这一档（第 72 轮在真达梦上实测，调它直接回"
                            + "「无效的对象类型 -20001」）：这一家没这个维度，不是没取到。"
                            + "外键若有就在上面 CREATE TABLE 那一段里——本轮那个达梦账号名下没有带外键的表，"
                            + "所以「外键到底进不进那一段」没实测到，不替它保证"));
        }
        // ③ 索引：库里连主键／唯一约束自带的那条索引也一起给（名字就是约束名），按上面原文摘掉重复的那几条
        ddlDependent(conn, out, sqls, "index", "索引（CREATE INDEX 形式）",
                String.format(dep, "INDEX"), "CREATE", tableText, ownerErr);
        // ④ 注释：Oracle 给原文；达梦那条通路会把全库注释倒出来，只能自己按字典拼并标死来源
        if ("oracle".equals(dbType)) {
            ddlDependent(conn, out, sqls, "comment", "注释（COMMENT ON）",
                    String.format(dep, "COMMENT"), "COMMENT", null, ownerErr);
        } else {
            ddlDmComments(conn, out, sqls, qualified, isView, ownerErr);
        }
    }
    /**
     * 一条 {@code GET_DEPENDENT_DDL} 的回话：库里一次回<b>一整段</b>（多条语句串在一起），
     * 按「每条以这一个词开头」拆成一条条，库里没带分号的补一颗。
     *
     * <p>摘掉与上面 CREATE TABLE 原文<b>同一份对象</b>的那几条：一是约束又以 ALTER 形式给一遍（撞 ORA-02264），
     * 二是主键／唯一约束自带的那条索引又单给一遍（建表时这条索引已经跟着建出来了，名字就是约束名，
     * 再建撞 ORA-00955「名称已被对象使用」）。两种都在段注里说死「取到了，但不能并列」，不许读成没取到。
     *
     * @param dedupAgainst 非空＝拿这段原文作对照，把已经在里面出现过的约束／索引摘掉（Oracle 的 DEP CONSTRAINT
     *                     会把 CREATE TABLE 里已有的主键／唯一约束再以 ALTER 形式给一遍）
     */
    private void ddlDependent(Connection conn, List<DdlPart> out, List<String> sqls, String key, String title,
                              String call, String startWord, String dedupAgainst, String ownerErr) {
        String sql = "SELECT " + call + " AS pf_ddl FROM DUAL";
        sqls.add(sql);
        String text;
        try {
            text = oneDdl(conn, sql);
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (noSuchDependent(msg)) {
                out.add(new DdlPart(key, title, "ok", "db", "",
                        "库里这一类没有对象（原话：" + firstLine(msg) + "）——是这张表真没有这一类，不是没取到"
                                + (ownerErr == null ? "" : "；" + ownerErr), null));
            } else {
                out.add(DdlPart.failed(key, title, "这段没从库里取到：" + firstLine(msg)));
            }
            return;
        }
        List<String> stmts = splitDdl(text, startWord);
        int dropped = 0;
        int droppedIdx = 0;
        List<String> droppedIdxNames = new ArrayList<>();
        if (dedupAgainst != null && !dedupAgainst.isBlank()) {
            String upper = dedupAgainst.toUpperCase(Locale.ROOT);
            Set<String> cons = constraintNames(dedupAgainst);
            List<String> keep = new ArrayList<>();
            for (String s : stmts) {
                String consName = first(s, ADD_CONS);
                if (consName != null && upper.contains(consName.toUpperCase(Locale.ROOT))) {
                    dropped++;
                    continue;
                }
                String idxName = first(s, CREATE_IDX);
                if (idxName != null && cons.contains(idxName.toUpperCase(Locale.ROOT))) {
                    droppedIdx++;
                    droppedIdxNames.add(idxName);
                    continue;
                }
                keep.add(s);
            }
            stmts = keep;
        }
        String note = null;
        if (dropped > 0) {
            note = "库里这条语句把 " + dropped + " 条约束又以 ALTER TABLE 形式给了一遍，但它们的约束名"
                    + "已经出现在上面的 CREATE TABLE 原文里——两条都贴回库会撞「约束名重复」，"
                    + "所以整段脚本里只留原文那一份（这一档不是没取到，是取到了但不能并列）";
        }
        if (droppedIdx > 0) {
            String why = "库里这一段把 " + droppedIdx + " 条索引单给了一遍，但它们的名字正是上面 CREATE TABLE 原文里"
                    + "声明的主键／唯一约束名——建那张表时这条索引已经跟着建出来了，两条都贴回库会撞"
                    + "「名称已被对象使用」，所以整段脚本里只留 CREATE TABLE 那一份（这一档不是没取到，"
                    + "是取到了但不能并列）。摘掉的索引名：" + String.join("、", droppedIdxNames);
            note = note == null ? why : note + "；" + why;
        }
        if (ownerErr != null) note = note == null ? ownerErr : note + "；" + ownerErr;
        if (stmts.isEmpty() && dropped == 0 && droppedIdx == 0) {
            out.add(new DdlPart(key, title, "ok", "db", "",
                    "库里这一档回的是空——这张表没有这一类对象" + (note == null ? "" : "；" + note), null));
            return;
        }
        out.add(DdlPart.db(key, title, String.join("\n", stmts), note == null ? capNote(text) : join(note, capNote(text))));
    }
    /**
     * 达梦的注释段：按 {@code ALL_TAB_COMMENTS}／{@code ALL_COL_COMMENTS} 拼。
     * 这是本轮唯一一处「拼」——原因是第 72 轮实测它自己的 {@code GET_DEPENDENT_DDL('COMMENT')} 无视传进去的
     * 对象与属主，把<b>整库</b>的注释（实测 27691 字）倒出来，而且注释值不带引号，拿回去执行必然错。
     */
    private void ddlDmComments(Connection conn, List<DdlPart> out, List<String> sqls,
                               String qualified, boolean isView, String ownerErr) {
        String w = cond(List.of(qualified), "c.OWNER", "c.TABLE_NAME", true);
        String qn = quotedOracleish(qualified);
        List<String> stmts = new ArrayList<>();
        String tcSql = "SELECT c.COMMENTS AS pf_ddl FROM ALL_TAB_COMMENTS c WHERE " + w + " AND c.COMMENTS IS NOT NULL";
        sqls.add(tcSql);
        int colCount = 0;
        boolean truncated = false;
        String err = null;
        try {
            for (Map<String, Object> r : ddlQuery(conn, tcSql)) {
                String t = str(r.get("pf_ddl"));
                if (t.isEmpty()) continue;
                stmts.add("COMMENT ON " + (isView ? "VIEW " : "TABLE ") + qn + " IS '" + esc(t) + "';");
            }
            String ccSql = "SELECT cm.COLUMN_NAME AS pf_col, cm.COMMENTS AS pf_ddl FROM ALL_COL_COMMENTS cm"
                    + " JOIN ALL_TAB_COLUMNS cc ON cc.OWNER=cm.OWNER AND cc.TABLE_NAME=cm.TABLE_NAME"
                    + "   AND cc.COLUMN_NAME=cm.COLUMN_NAME"
                    + " WHERE " + w.replace("c.OWNER", "cm.OWNER").replace("c.TABLE_NAME", "cm.TABLE_NAME")
                    + "   AND cm.COMMENTS IS NOT NULL ORDER BY cc.COLUMN_ID";
            sqls.add(ccSql);
            for (Map<String, Object> r : ddlQuery(conn, ccSql)) {
                String t = str(r.get("pf_ddl"));
                if (t.isEmpty()) continue;
                if (colCount >= MAX_DICT_COLS) {
                    truncated = true;
                    continue;
                }
                colCount++;
                stmts.add("COMMENT ON COLUMN " + qn + "." + quotedName(str(r.get("pf_col"))) + " IS '" + esc(t) + "';");
            }
        } catch (Exception e) {
            err = firstLine(String.valueOf(e.getMessage()));
        }
        if (err != null) {
            out.add(DdlPart.failed("comment", "注释（表级与列级）", "这段没从库里取到：" + err));
            return;
        }
        String note = "这一家这段是「本工程按 ALL_TAB_COMMENTS／ALL_COL_COMMENTS 拼的」，不是库里给的原话："
                + "达梦自己的 GET_DEPENDENT_DDL('COMMENT') 会把全库注释倒出来且不带引号（第 72 轮实测），"
                + "照抄回来反而建不出这张表。拼的语句按字典里那份注释原文代入，单引号已翻倍转义。"
                + (truncated ? "列注释共取到 " + MAX_DICT_COLS + " 条上限，剩下的没拼进（库里还有）。" : "")
                + (ownerErr == null ? "" : "；" + ownerErr);
        if (stmts.isEmpty()) {
            out.add(new DdlPart("comment", "注释（表级与列级）", "ok", "dict", "",
                    "字典里这张表没有任何表级或列级注释——是真没有，不是没取到"
                            + (ownerErr == null ? "" : "；" + ownerErr), null));
            return;
        }
        out.add(DdlPart.dict("comment", "注释（表级与列级）", String.join("\n", stmts), note));
    }
    /**
     * 达梦的整段兜底：库里那条 {@code DBMS_METADATA} 通路在这条只读连接上取不到原文时（第 72 轮真达梦实测，
     * 原话「试图在只读事务中修改数据」），按数据字典视图<b>拼</b>出这一段。
     *
     * <p>拍板口径是「库原文优先，拼的必须标注」：给不出原文不等于不给脚本。⑥ 台这趟连接是
     * {@link #openReadOnly} 钉死的只读（零写入业务库那条硬约束），<b>不能</b>为了一句元数据把连接放开成可写，
     * 所以退一步按字典拼，每一段标 {@code source=dict}，段注里说死三件事：这一份是拼的、库里那条通路为什么取不到
     * （带库里原话）、拼的这一段不带存储／表空间那些物理属性（字典没往这一层给，不替它编）。
     */
    private void ddlDmFromDict(Connection conn, List<DdlPart> out, List<String> sqls,
                               String qualified, boolean isView, String ownerErr, String why) {
        String w = cond(List.of(qualified), "c.OWNER", "c.TABLE_NAME", true);
        String qn = quotedOracleish(qualified);
        if (isView) {
            ddlDmView(conn, out, sqls, w, qn, qualified, ownerErr, why);
            return;
        }
        String shadow = "这一段是本工程按数据字典拼出来的，不是库里给的原话——库里那条 DBMS_METADATA.GET_DDL 通路"
                + "在这条只读连接上取不到（库里原话：" + why + "）。⑥ 台看结构全程不写业务库，不会为拿这一句原文"
                + "把连接放开成可写，所以退一步按字典拼。拼的这一段只有列、约束、索引这些逻辑形状，"
                + "不带存储／表空间等物理属性（字典没往这一层给）；照它建出来的是一张同名同形的表，"
                + "不是逐字节复刻的那一张。";
        // ① CREATE TABLE 本体：列按 ALL_TAB_COLUMNS，主键／唯一／检查按 ALL_CONSTRAINTS 内联进去
        String colSql = "SELECT c.COLUMN_NAME AS pf_col, c.DATA_TYPE AS pf_type,"
                + " c.DATA_LENGTH AS pf_len, c.CHAR_LENGTH AS pf_clen,"
                + " c.DATA_PRECISION AS pf_prec, c.DATA_SCALE AS pf_scale,"
                + " c.NULLABLE AS pf_null, c.DATA_DEFAULT AS pf_def"
                + " FROM ALL_TAB_COLUMNS c WHERE " + w + " ORDER BY c.COLUMN_ID";
        String consSql = "SELECT c.CONSTRAINT_NAME AS pf_name, c.CONSTRAINT_TYPE AS pf_type,"
                + " cc.COLUMN_NAME AS pf_col, c.SEARCH_CONDITION AS pf_cond, c.STATUS AS pf_state,"
                + " c.INDEX_NAME AS pf_iidx"
                + " FROM ALL_CONSTRAINTS c JOIN ALL_CONS_COLUMNS cc"
                + " ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " WHERE c.CONSTRAINT_TYPE IN ('P','U','C') AND " + w
                + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION";
        sqls.add(colSql);
        sqls.add(consSql);
        List<String> items = new ArrayList<>();
        List<String> backing = new ArrayList<>();   // 约束自带的那一份索引名（取自 ALL_CONSTRAINTS.INDEX_NAME）
        String err = null;
        int disabledCons = 0;
        boolean truncCols = false;
        try {
            List<Map<String, Object>> colRows = ddlQuery(conn, colSql);
            if (colRows.isEmpty()) {
                out.add(DdlPart.failed("table", "建表语句（CREATE TABLE 本体）",
                        "字典里这张表一列都没回——拼不出这一句。库里那条取原文的通路又在这条只读连接上取不到"
                                + "（原话：" + why + "）：两头的证据都摆着，两头的正文都给不了。"
                                + "表名或属主对不上时就是这个形状"));
                ddlDictTail(conn, out, sqls, qualified, w, qn, ownerErr, shadow, List.of());
                return;
            }
            if (colRows.size() > MAX_DICT_COLS) {
                truncCols = true;
                colRows = colRows.subList(0, MAX_DICT_COLS);
            }
            for (Map<String, Object> r : colRows) {
                String name = str(r.get("pf_col"));
                if (name.isEmpty()) continue;
                StringBuilder item = new StringBuilder(quotedName(name)).append(' ')
                        .append(dmColType(str(r.get("pf_type")), num(r.get("pf_len")), num(r.get("pf_clen")),
                                num(r.get("pf_prec")), num(r.get("pf_scale"))));
                String def = str(r.get("pf_def")).replaceAll("\\s+", " ").trim();
                if (!def.isEmpty()) item.append(" DEFAULT ").append(def);
                if ("N".equalsIgnoreCase(str(r.get("pf_null")))) item.append(" NOT NULL");
                items.add(item.toString());
            }
            Map<String, List<Map<String, Object>>> byCons = new LinkedHashMap<>();
            for (Map<String, Object> r : ddlQuery(conn, consSql)) {
                String cname = str(r.get("pf_name"));
                byCons.computeIfAbsent(cname.isEmpty() ? "（字典没回约束名）" : cname, k -> new ArrayList<>()).add(r);
            }
            for (var e : byCons.entrySet()) {
                List<Map<String, Object>> rs = e.getValue();
                String state = str(rs.get(0).get("pf_state")).toUpperCase(Locale.ROOT);
                if (state.startsWith("DISABLE")) {
                    disabledCons++;
                    continue;
                }
                String cname = e.getKey();
                String type = str(rs.get(0).get("pf_type")).toUpperCase(Locale.ROOT);
                List<String> cols = new ArrayList<>();
                for (Map<String, Object> r : rs) {
                    String c = str(r.get("pf_col"));
                    if (!c.isEmpty()) cols.add(quotedName(c));
                }
                if ("P".equals(type) || "U".equals(type)) {
                    // 这一条约束自带的那一份索引名，取自字典的 ALL_CONSTRAINTS.INDEX_NAME。
                    // 第 72 轮在真达梦上实测：那是 INDEX33564904 这种库里生成的名字，与约束名不同名，
                    // 所以「约束自带索引」只能按这一列认，绝不能按名字相等去猜（猜漏了，拼出的脚本必撞「索引已存在」）。
                    String iidx = str(rs.get(0).get("pf_iidx"));
                    if (!iidx.isEmpty()) backing.add(iidx);
                }
                if ("P".equals(type) && !cols.isEmpty()) {
                    items.add("CONSTRAINT " + quotedName(cname) + " PRIMARY KEY (" + String.join(",", cols) + ")");
                } else if ("U".equals(type) && !cols.isEmpty()) {
                    items.add("CONSTRAINT " + quotedName(cname) + " UNIQUE (" + String.join(",", cols) + ")");
                } else if ("C".equals(type)) {
                    String condText = str(rs.get(0).get("pf_cond")).replaceAll("\\s+", " ").trim();
                    if (condText.isEmpty()) continue;
                    items.add("CONSTRAINT " + quotedName(cname) + " CHECK (" + condText + ")");
                }
            }
        } catch (Exception e) {
            err = firstLine(String.valueOf(e.getMessage()));
        }
        if (err != null) {
            out.add(DdlPart.failed("table", "建表语句（CREATE TABLE 本体）",
                    "库里那条取原文的通路取不到（原话：" + why + "），退到按字典拼这一路也没走通——"
                            + "这一段靠 ALL_TAB_COLUMNS／ALL_CONSTRAINTS 几条字典视图，任一条挂了这段就拼不成：" + err));
            ddlDictTail(conn, out, sqls, qualified, w, qn, ownerErr, shadow, List.of());
            return;
        }
        StringBuilder n = new StringBuilder(shadow);
        if (truncCols) n.append("列共取到 ").append(MAX_DICT_COLS).append(" 条上限，后面的没拼进（库里还有）。");
        if (disabledCons > 0) n.append("另有 ").append(disabledCons).append(" 条已禁用的约束没拼进来——建表时按禁用状态"
                + "建不出这一类，所以这一家这一段只给启用着的那些。");
        out.add(DdlPart.dict("table", "建表语句（CREATE TABLE 本体）",
                "CREATE TABLE " + qn + " (\n  " + String.join(",\n  ", items) + "\n);", n.toString()));
        ddlDictTail(conn, out, sqls, qualified, w, qn, ownerErr, shadow, backing);
    }
    /** 达梦拼的这一段里，本体之后的其余各档：补充约束／外键／索引／注释（视图与本体失败时也要把这几档回全） */
    private void ddlDictTail(Connection conn, List<DdlPart> out, List<String> sqls, String qualified,
                             String w, String qn, String ownerErr, String shadow, List<String> backing) {
        String tail = ownerErr == null ? "" : "；" + ownerErr;
        out.add(new DdlPart("cons", "补充约束（ALTER TABLE 形式）", "ok", "dict", "",
                "本工程的拼法把主键／唯一／检查约束直接写进了上面 CREATE TABLE 那一段（字典里这几类就是这个形状），"
                        + "没有再另发一份 ALTER——不是没取到" + tail, null));
        // 外键：字典里有几条就拼几条 ALTER；被引用的表和列认不全的那些照实说没拼
        String fkSql = "SELECT c.CONSTRAINT_NAME AS pf_name, cc.COLUMN_NAME AS pf_col,"
                + " r.OWNER AS pf_rowner, r.TABLE_NAME AS pf_rtable, rcc.COLUMN_NAME AS pf_rcol,"
                + " c.DELETE_RULE AS pf_ondel, c.STATUS AS pf_state"
                + " FROM ALL_CONSTRAINTS c"
                + " JOIN ALL_CONS_COLUMNS cc ON cc.OWNER=c.OWNER AND cc.TABLE_NAME=c.TABLE_NAME"
                + "   AND cc.CONSTRAINT_NAME=c.CONSTRAINT_NAME"
                + " JOIN ALL_CONSTRAINTS r ON r.OWNER=c.R_OWNER AND r.CONSTRAINT_NAME=c.R_CONSTRAINT_NAME"
                + " JOIN ALL_CONS_COLUMNS rcc ON rcc.OWNER=r.OWNER AND rcc.CONSTRAINT_NAME=r.CONSTRAINT_NAME"
                + "   AND rcc.POSITION=cc.POSITION"
                + " WHERE c.CONSTRAINT_TYPE='R' AND " + w + " ORDER BY c.CONSTRAINT_NAME, cc.POSITION";
        String fkCntSql = "SELECT COUNT(*) AS pf_n FROM ALL_CONSTRAINTS c WHERE c.CONSTRAINT_TYPE='R' AND " + w;
        sqls.add(fkCntSql);
        sqls.add(fkSql);
        int total = -1;
        Map<String, List<Map<String, Object>>> byFk = new LinkedHashMap<>();
        String fkErr = null;
        try {
            List<Map<String, Object>> c = ddlQuery(conn, fkCntSql);
            String ns = c.isEmpty() ? "" : num(c.get(0).get("pf_n"));
            total = ns.isEmpty() ? -1 : Integer.parseInt(ns);
            for (Map<String, Object> r : ddlQuery(conn, fkSql)) {
                String cname = str(r.get("pf_name"));
                byFk.computeIfAbsent(cname.isEmpty() ? "（字典没回约束名）" : cname, k -> new ArrayList<>()).add(r);
            }
        } catch (Exception e) {
            fkErr = firstLine(String.valueOf(e.getMessage()));
        }
        if (fkErr != null) {
            out.add(DdlPart.failed("fk", "引用约束（外键 ALTER TABLE 形式）",
                    "这段没从库里取到：" + fkErr + "（按字典拼的这一路靠 ALL_CONSTRAINTS 那几条视图）"));
        } else {
            List<String> stmts = new ArrayList<>();
            for (var e : byFk.entrySet()) {
                List<Map<String, Object>> rs = e.getValue();
                List<String> cols = new ArrayList<>(), rc = new ArrayList<>();
                for (Map<String, Object> r : rs) {
                    String c = str(r.get("pf_col"));
                    if (!c.isEmpty()) cols.add(quotedName(c));
                    String o = str(r.get("pf_rcol"));
                    if (!o.isEmpty()) rc.add(quotedName(o));
                }
                if (cols.isEmpty() || rc.isEmpty()) continue;
                String rOwner = str(rs.get(0).get("pf_rowner"));
                int dot = qualified.lastIndexOf('.');
                String own = dot > 0 ? bareOwner(qualified.substring(0, dot)) : "";
                String ref = rOwner.isEmpty() || own.isEmpty() || rOwner.equalsIgnoreCase(own)
                        ? quotedName(str(rs.get(0).get("pf_rtable")))
                        : quotedName(rOwner) + "." + quotedName(str(rs.get(0).get("pf_rtable")));
                String rule = str(rs.get(0).get("pf_ondel")).toUpperCase(Locale.ROOT);
                String onDel = rule.isEmpty() || "NO ACTION".equals(rule) ? "" : " ON DELETE " + rule;
                stmts.add("ALTER TABLE " + qn + " ADD CONSTRAINT " + quotedName(e.getKey())
                        + " FOREIGN KEY (" + String.join(",", cols) + ") REFERENCES " + ref
                        + " (" + String.join(",", rc) + ")" + onDel + ";");
            }
            String note = shadow;
            if (total >= 0 && total > byFk.size()) {
                note += "字典里这张表有 " + total + " 条外键，其中 " + (total - byFk.size())
                        + " 条没能从字典里定位到「被引用的表和列」（这一家的 R_OWNER／R_CONSTRAINT_NAME 那两列没回上来）"
                        + "——那几条没拼进来，是拼不出，不是库里没有。";
            }
            if (byFk.isEmpty() && total == 0) {
                out.add(new DdlPart("fk", "引用约束（外键 ALTER TABLE 形式）", "ok", "dict", "",
                        "字典里这张表没有外键——是真没有，不是没取到" + tail, null));
            } else if (stmts.isEmpty()) {
                out.add(DdlPart.failed("fk", "引用约束（外键 ALTER TABLE 形式）",
                        "字典里有 " + byFk.size() + " 条外键，但每条的被引用列都没读出来，一句也拼不成"
                                + "（这一家那条取原文的通路又给不出原文，见上面段注）"));
            } else {
                out.add(DdlPart.dict("fk", "引用约束（外键 ALTER TABLE 形式）", String.join("\n", stmts), note));
            }
        }
        // 索引：ALL_INDEXES + ALL_IND_COLUMNS；约束自带的那一份（名字问 ALL_CONSTRAINTS.INDEX_NAME）不再重复建
        String idxSql = "SELECT i.INDEX_NAME AS pf_name, i.UNIQUENESS AS pf_uniq,"
                + " ic.COLUMN_NAME AS pf_col"
                + " FROM ALL_INDEXES i JOIN ALL_IND_COLUMNS ic"
                + " ON ic.INDEX_OWNER=i.OWNER AND ic.INDEX_NAME=i.INDEX_NAME"
                + " WHERE " + cond(List.of(qualified), "ic.TABLE_OWNER", "ic.TABLE_NAME", true)
                + " ORDER BY i.INDEX_NAME, ic.COLUMN_POSITION";
        sqls.add(idxSql);
        Map<String, List<String>> byIdx = new LinkedHashMap<>();
        Map<String, String> uniqOf = new LinkedHashMap<>();
        int exprIdx = 0;
        String idxErr = null;
        try {
            for (Map<String, Object> r : ddlQuery(conn, idxSql)) {
                String nm = str(r.get("pf_name"));
                if (nm.isEmpty()) continue;
                uniqOf.putIfAbsent(nm, str(r.get("pf_uniq")).toUpperCase(Locale.ROOT));
                String c = str(r.get("pf_col"));
                if (c.isEmpty()) {
                    exprIdx++;
                    continue;
                }
                byIdx.computeIfAbsent(nm, k -> new ArrayList<>()).add(quotedName(c));
            }
        } catch (Exception e) {
            idxErr = firstLine(String.valueOf(e.getMessage()));
        }
        if (idxErr != null) {
            out.add(DdlPart.failed("index", "索引（CREATE INDEX 形式）",
                    "这段没从库里取到：" + idxErr + "（按字典拼的这一路靠 ALL_INDEXES／ALL_IND_COLUMNS）"));
        } else {
            List<String> stmts = new ArrayList<>();
            int backed = 0;
            for (var e : byIdx.entrySet()) {
                if (backing.stream().anyMatch(nm -> nm.equalsIgnoreCase(e.getKey()))) {
                    backed++;
                    continue;
                }
                List<String> cols = e.getValue();
                if (cols.isEmpty()) continue;
                stmts.add("CREATE " + ("UNIQUE".equals(uniqOf.get(e.getKey())) ? "UNIQUE " : "")
                        + "INDEX " + quotedName(e.getKey()) + " ON " + qn + " ("
                        + String.join(",", cols) + ");");
            }
            String note = shadow + (backed > 0 ? "另有 " + backed + " 条索引没在这儿列——那是上面主键／唯一约束自带的那一份，"
                    + "认它靠的是字典里 ALL_CONSTRAINTS.INDEX_NAME 这一列：这一家约束自带的索引是库自己生成的名字，"
                    + "跟约束名不同名，所以不能按名字猜。建表语句里已经把约束建出来了，再 CREATE 一遍必撞「对象已存在」。" : "")
                    + (exprIdx > 0 ? "还有 " + exprIdx + " 条是表达式／函数索引，ALL_IND_COLUMNS 没回列名——"
                            + "那几条拼不出这句，是拼不出，不是库里没有。" : "");
            if (stmts.isEmpty()) {
                out.add(new DdlPart("index", "索引（CREATE INDEX 形式）", "ok", "dict", "",
                        "这张表没有单独建的索引" + (backed > 0 || exprIdx > 0 ? "（约束自带的那几条和拼不出的那几条不在这儿）" : "")
                                + "——字典里真没有这一类，不是没取到" + tail, null));
            } else {
                out.add(DdlPart.dict("index", "索引（CREATE INDEX 形式）", String.join("\n", stmts), note));
            }
        }
        ddlDmComments(conn, out, sqls, qualified, false, ownerErr);
    }
    /** 视图：正文只能照抄库里那一列（拼不出来），其余各档按「视图没有这一档」画 */
    private void ddlDmView(Connection conn, List<DdlPart> out, List<String> sqls, String w, String qn,
                           String qualified, String ownerErr, String why) {
        String vsSql = "SELECT v.TEXT AS pf_ddl FROM ALL_VIEWS v WHERE"
                + cond(List.of(qualified), "v.OWNER", "v.VIEW_NAME", true);
        sqls.add(vsSql);
        String body;
        try {
            body = oneDdl(conn, vsSql);
        } catch (Exception e) {
            out.add(DdlPart.failed("table", "建视图语句",
                    "视图的正文只能照抄库里那一列（ALL_VIEWS.TEXT），这一列没读出来："
                            + firstLine(String.valueOf(e.getMessage()))
                            + "；库里那条 DBMS_METADATA.GET_DDL('VIEW') 通路在这条只读连接上也取不到（原话：" + why + "）"));
            return;
        }
        if (body.isBlank()) {
            out.add(DdlPart.failed("table", "建视图语句",
                    "字典里这个视图的正文是空的——不敢当成「视图没东西」，也没法拼进脚本"
                            + "；库里那条取原文的通路又取不到（原话：" + why + "）"));
            return;
        }
        out.add(DdlPart.db("table", "建视图语句", "CREATE VIEW " + qn + " AS\n" + body.trim() + ";",
                "AS 后面那一段是库里 ALL_VIEWS.TEXT 那一列的原文，一个字没改；外面这句 CREATE VIEW 是本工程按"
                        + "属主和视图名拼的——库里那条 DBMS_METADATA.GET_DDL('VIEW') 在这条只读连接上取不到"
                        + "（库里原话：" + why + "），⑥ 台不为此放开只读。"
                        + (ownerErr == null ? "" : "；" + ownerErr)));
        out.add(DdlPart.na("cons", "补充约束（ALTER TABLE 形式）", "视图没有约束这一档，不是没取到"));
        out.add(DdlPart.na("fk", "引用约束（外键 ALTER TABLE 形式）", "视图没有外键这一档，不是没取到"));
        out.add(DdlPart.na("index", "索引（CREATE INDEX 形式）", "视图没有索引这一档，不是没取到"));
        ddlDmComments(conn, out, sqls, qualified, true, ownerErr);
    }
    /** 字典里的数字列（长度／精度／小数位）念成纯数字；认不出数字（空、负数、驱动带回的小数位）一律回空串——拼类型时不猜 */
    private static String num(Object v) {
        String s = str(v).replaceAll("\\.0+$", "");
        return s.matches("\\d+") ? s : "";
    }
    /**
     * 字典行 → CREATE TABLE 里那个类型串。口径是「字典给了什么就拼什么」：数字类型看精度和小数位，
     * 字符类型看长度，时间戳看小数秒位数，认不出的一律只写类型名，<b>不替它补一个猜出来的参数</b>。
     * 字符类型里 {@code CHAR_LENGTH} 与 {@code DATA_LENGTH} 不等＝当年按字符数声明的，拼成 {@code (n CHAR)}；
     * 相等（或字典没回 CHAR_LENGTH）按字节数摆。
     */
    private static String dmColType(String type, String len, String clen, String prec, String scale) {
        String t = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        if (t.isEmpty()) return "";
        if (t.startsWith("NUMBER") || t.startsWith("DEC") || t.startsWith("NUMERIC")) {
            if (prec.isEmpty()) return t;
            return scale.isEmpty() || "0".equals(scale) ? t + "(" + prec + ")" : t + "(" + prec + "," + scale + ")";
        }
        if (t.startsWith("TIMESTAMP")) return scale.isEmpty() ? t : t + "(" + scale + ")";
        if (t.startsWith("RAW")) return len.isEmpty() ? t : t + "(" + len + ")";
        boolean charType = t.startsWith("VARCHAR") || t.startsWith("CHAR") || t.startsWith("BPCHAR");
        if (charType && !len.isEmpty()) {
            if (!clen.isEmpty() && !clen.equals(len)) return t + "(" + clen + " CHAR)";
            return t + "(" + len + ")";
        }
        return t;
    }
    /** MySQL／TiDB／GaussDB(for MySQL)：一条 SHOW CREATE TABLE 就把列、索引、外键、检查约束和注释全给完 */
    private void ddlMysqlish(List<DdlPart> out, String qualified, String kind, String ownerErr) {
        boolean isView = "视图".equals(kind);
        String shape = (isView ? "SHOW CREATE VIEW " : "SHOW CREATE TABLE ") + quotedMysqlish(qualified);
        // 一条都不发：这一家通路按文档写好，但这个工程里从来没有这一家的数据源，本轮没在真库上跑过一次。
        // 「没实测」不能冒充「取到了」，更不能把假正文拼进脚本 —— 所以这段走 na（只给形状、不给正文）。
        out.add(DdlPart.na("table", isView ? "建视图语句（SHOW CREATE VIEW）" : "建表语句（SHOW CREATE TABLE）",
                "这一家本轮没实测过：这一条按 MySQL 文档的形状是 " + shape + "。一条 "
                        + (isView ? "SHOW CREATE VIEW" : "SHOW CREATE TABLE")
                        + " 就把列、索引、外键、检查约束和表／列注释全写在同一句里，所以形状上不再单列各档；"
                        + "但本工程里没有这一家的数据源，这句从未真跑过——只报形状，不端正文，也不拼进脚本"
                        + (ownerErr == null ? "" : "（" + ownerErr + "）")
                        + "。真连上之后如果回话跟这形状不符，别按本条口径信它"));
    }
    /**
     * sqlite：{@code sqlite_master.sql} 存的就是建表时那句原文（外键、CHECK、AUTOINCREMENT 都在里面），一条一行。
     *
     * <p>回库里说的对象类型念成人话那一份（表／视图），供 {@link #tableDdlOn} 摆「建表语句」还是「建视图语句」——
     * 这一家没有属主那一档可问，所以这一份只能从抄回来的 {@code sqlite_master.type} 里认。取不着回 {@code null}。
     */
    private String ddlSqlite(Connection conn, List<DdlPart> out, List<String> sqls, String qualified) {
        String name = lit(bare(qualified));
        String sql = "SELECT type AS pf_type, name AS pf_name, sql AS pf_ddl FROM sqlite_master"
                + " WHERE UPPER(name)=UPPER('" + name + "') OR UPPER(tbl_name)=UPPER('" + name + "')"
                + " ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'view' THEN 1 ELSE 2 END, name";
        sqls.add(sql);
        List<String> base = new ArrayList<>();
        List<String> idx = new ArrayList<>();
        int nullSql = 0;
        String kind = null;
        try {
            for (Map<String, Object> r : ddlQuery(conn, sql)) {
                String type = str(r.get("pf_type"));
                String text = str(r.get("pf_ddl"));
                if (text.isEmpty()) {
                    if ("index".equalsIgnoreCase(type)) nullSql++;
                    continue;
                }
                if ("index".equalsIgnoreCase(type)) idx.add(text);
                else {
                    if (kind == null) kind = kindOf(type);
                    base.add(text);
                }
            }
        } catch (Exception e) {
            out.add(DdlPart.failed("table", "建表语句（sqlite_master）",
                    "这段没从库里取到：" + firstLine(String.valueOf(e.getMessage()))));
            return null;
        }
        String title = "视图".equals(kind) ? "建视图语句（sqlite_master）" : "建表语句（sqlite_master）";
        if (base.isEmpty()) {
            out.add(DdlPart.failed("table", title,
                    "这个库里没有这个名字的表或视图（sqlite_master 里 UPPER 比过一轮）——"
                            + "所以没有可抄的原文；这一家没有属主这个维度，名字不分模式"));
        } else {
            out.add(DdlPart.db("table", title, String.join("\n", base),
                    "这一家 CREATE TABLE 原文里就含外键（REFERENCES … ON DELETE …）、检查约束和 AUTOINCREMENT；"
                            + "sqlite 没有用户／属主，也没有表注释这个维度（库里没地方存）"));
        }
        if ("视图".equals(kind)) {
            out.add(DdlPart.na("index", "索引（CREATE INDEX）",
                    "这一家不给视图建索引（sqlite_master 里 type='index' 的那些都挂在表上）——"
                            + "所以视图没有索引这一段，不是没取到"));
        } else if (idx.isEmpty()) {
            out.add(new DdlPart("index", "索引（CREATE INDEX）", "ok", "db", "",
                    "这张表没有单独 CREATE INDEX 建的索引" + (nullSql > 0
                            ? "；另有 " + nullSql + " 条自动索引（sqlite_autoindex_*）在 sqlite_master 里的 sql 是 NULL"
                                    + "——库里就没给这句原文，所以没抄进脚本（不是漏了）"
                            : ""), null));
        } else {
            out.add(DdlPart.db("index", "索引（CREATE INDEX）", String.join("\n", idx),
                    nullSql > 0 ? "另有 " + nullSql + " 条自动索引（sqlite_autoindex_*）库里没存语句（sql 是 NULL），没抄进脚本" : null));
        }
        out.add(DdlPart.na("comment", "注释（COMMENT ON）",
                "这一家没有注释这个维度：SQLite 的字典里没有存表／列注释的地方——不是没取到，是它没这东西。"
                        + "结构屏上那一份中文注释是平台库缓存的列注释（来自列注释通路），不是 sqlite 库里的"));
        return kind;
    }
    /**
     * 拼好的整段脚本：只取到了文本的那些段，按顺序给，每段前一行注释标来源。
     *
     * <p>第 73 轮：这一份是<b>唯一</b>做「摘双引号」样式整理的出口（判据见 {@link #unquoteDdlText}），
     * 屏上逐段那几块原文一个字不改。只有 Oracle／达梦整理——MySQL 系用反引号、sqlite 不分大小写，
     * 拿这一套判据去动它们是把「没这个问题」做成「有问题」。
     * 哪一段真被摘过，就在它那行的来源后面补一句，并写清楚「逐字原文见屏上这一段」。
     *
     * @param unquoted   整段里摘掉的引号处数
     * @param keptQuoted 整段里摘不掉、仍带引号的处数（小写／混合大小写名或撞保留字）
     * @param semis      库里没给分号、拼进整段时补上一颗的段数
     */
    private record DdlScript(String text, int unquoted, int keptQuoted, int semis) {}
    private static DdlScript joinDdl(List<DdlPart> parts, String dbType) {
        boolean tidy = "oracle".equals(dbType) || "dm".equals(dbType);
        StringBuilder sb = new StringBuilder();
        int unquoted = 0;
        int keptQuoted = 0;
        int semis = 0;
        for (DdlPart p : parts) {
            if (!"ok".equals(p.status())) continue;
            if (p.text() == null || p.text().isBlank()) continue;
            String text = p.text().trim();
            String style = "";
            if (tidy) {
                int[] kept = new int[2];
                text = unquoteDdlText(text, kept);
                unquoted += kept[0];
                keptQuoted += kept[1];
                if (kept[0] > 0) {
                    style = "｜整段这一份按样式摘过双引号"
                            + (kept[1] > 0 ? "，摘不掉的 " + kept[1] + " 处仍带引号" : "")
                            + "（逐字原文见屏上这一段）";
                }
            }
            // 库里那段没带分号的，整段里补一颗：不补的话切分时这一段会把下一段吞成一条语句
            if (!text.endsWith(";")) {
                text = text + ";";
                semis++;
                style += (style.isEmpty() ? "｜" : "，") + "段尾补了一颗分号（库里给的这一段没带）";
            }
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("-- ").append(p.title()).append("｜")
                    .append("dict".equals(p.source()) ? "按字典拼的，不是库里原文" : "库里原文")
                    .append(style).append("\n")
                    .append(text);
        }
        return new DdlScript(sb.toString(), unquoted, keptQuoted, semis);
    }
    /**
     * 库里一整段 DDL 拆成一条条语句：按「这一行的开头是这个词」切（第 72 轮在真 Oracle／真达梦上看的形状是
     * 每条语句顶格或缩进起一行，前缀分别是 CREATE／COMMENT／ALTER），库里没带分号的段末补一颗——
     * 补了才贴进 ⑥ 台能被语句切分认成一条条，不然整段是一条。
     */
    private static List<String> splitDdl(String text, String startWord) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        for (String seg : text.split("(?m)^(?=\\s*" + startWord + "\\b)")) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            out.add(s.endsWith(";") ? s : s + ";");
        }
        return out;
    }
    /** 库里回「这一类没有对象」那类错误（不是没取到）：Oracle ORA-31608／达梦「无效的对象类型」 */
    private static boolean noSuchDependent(String msg) {
        String m = msg == null ? "" : msg;
        return m.contains("ORA-31608") || m.contains("找不到类型为") || m.contains("无效的对象类型");
    }
    /**
     * 库里回「这条通路在只读事务里不让走」那类错误。第 72 轮在真达梦上撞的：
     * {@code DBMS_METADATA} 的包体内部要落临时对象，达梦把这条判成「试图在只读事务中修改数据」，
     * 而 ⑥ 台这趟连接是 {@link #openReadOnly} 钉死的只读（零写入业务库那条硬约束）。
     * 认这一类的意义是<b>分诊</b>：它既不是「这张表没东西」也不是「这个账号没权限」，
     * 而是「这条通路本身过不去」——所以改按字典拼，而不是报一句「没取到」就完事。
     */
    private static boolean readOnlyTxErr(String msg) {
        String m = msg == null ? "" : msg;
        return m.contains("只读事务") || m.contains("read-only transaction") || m.contains("ORA-01456");
    }
    /** 一条只回一列文本的语句：取第一行第一列；没有行回空串 */
    private String oneDdl(Connection conn, String sql) throws Exception {
        List<Map<String, Object>> rows = ddlQuery(conn, sql);
        return rows.isEmpty() ? "" : str(rows.get(0).get("pf_ddl"));
    }
    /**
     * DDL 通路专用的取数：每一格都<b>按文本读</b>。
     * 为什么不复用 {@link #runRaw}：那条走 {@code JdbcCell}，大字段只回前 {@code MAX_CHARS=1000} 字并在前面挂一句
     * 说明——那是给结果格显示用的口径。第 72 轮实测：拿它读建表语句，长句被腰斩，而 {@code DBMS_LOB.SUBSTR}
     * 分包取又会把中文变成 {@code ?}。所以这里自己读 CLOB，一次读到 {@link #MAX_DDL_CHARS} 为止。
     */
    private List<Map<String, Object>> ddlQuery(Connection conn, String sql) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(META_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= n; i++) {
                        row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), ddlText(rs.getObject(i)));
                    }
                    out.add(row);
                }
            }
        }
        return out;
    }
    /** 一格按文本读出（CLOB 全量读、上限 MAX_DDL_CHARS）；驱动私有对象<b>绝不调 toString</b>，直接说读不出来 */
    private static String ddlText(Object v) throws SQLException {
        if (v == null) return "";
        if (v instanceof java.sql.Clob c) {
            long total;
            try {
                total = c.length();
            } catch (Exception e) {
                throw new SQLException("大字段连长度都没读出来：" + e.getMessage());
            }
            try {
                int take = (int) Math.min(total, MAX_DDL_CHARS);
                String s = take > 0 ? c.getSubString(1, take) : "";
                if (s == null) throw new SQLException("大字段内容取不出来（库里回 null）");
                return s;
            } catch (SQLException e) {
                throw e;
            } catch (Exception e) {
                throw new SQLException("大字段内容取不出来：" + e.getMessage());
            } finally {
                try {
                    c.free();
                } catch (Throwable ignored) {
                    // 老驱动没有 free()：不影响已经读出来的内容
                }
            }
        }
        if (v instanceof String s) return s.length() > MAX_DDL_CHARS ? s.substring(0, MAX_DDL_CHARS) : s;
        String cls = v.getClass().getName();
        if (cls.startsWith("java.")) {
            String s = String.valueOf(v);
            return s.length() > MAX_DDL_CHARS ? s.substring(0, MAX_DDL_CHARS) : s;
        }
        throw new SQLException("库里回的是驱动自己的类型（" + cls + "），这一档没按文本读出来——"
                + "与第 57 轮同一条底线：驱动对象不调 toString，它挂着那条连接");
    }
    /** 超过单段上限时恒显那一句（没超就回 null，界面上不多占一行） */
    private static String capNote(String text) {
        return text != null && text.length() >= MAX_DDL_CHARS
                ? "库里这一段超过 " + MAX_DDL_CHARS + " 字，只搬了前面这些（再多不是看结构而是灌页面）" : null;
    }
    private static String join(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a + "；" + b;
    }
    /** 取第一个捕获组（约束名那一类）；没有匹配回 null */
    private static String first(String s, Pattern p) {
        if (s == null) return null;
        var m = p.matcher(s);
        return m.find() ? m.group(1) : null;
    }
    /** 注释值里的单引号：拼回 COMMENT ON 语句前必须翻倍（Oracle／达梦的字面量口径） */
    private static String esc(String s) {
        return s == null ? "" : s.replace("'", "''");
    }
    /** Oracle／达梦的限定名带引用符摆回去（{@code "KDBASE"."CHK_CONFIG"}），大小写按库里字典那份 */
    private static String quotedOracleish(String qualified) {
        int dot = qualified.lastIndexOf('.');
        String own = dot > 0 ? bareOwner(qualified.substring(0, dot)).toUpperCase(Locale.ROOT) : "";
        String name = bare(qualified).toUpperCase(Locale.ROOT);
        return own.isEmpty() ? quotedName(name) : quotedName(own) + "." + quotedName(name);
    }
    private static String quotedName(String n) {
        return "\"" + n.replace("\"", "") + "\"";
    }
    /**
     * 第 73 轮第⑫件：摘引号的判据。不加引号的名字在 Oracle／达梦按<b>大写</b>登记，
     * 所以「本来就是全大写、又不是保留字」的名字 {@code "KDCC"} 与 {@code KDCC} 指同一个对象，摘掉的是排版不是语义。
     * 这一颗只管判，不动任何字符串。
     */
    static boolean plainIdent(String n) {
        return n != null && !n.isEmpty() && PLAIN_IDENT.matcher(n).matches() && !DDL_RESERVED.contains(n);
    }
    /** 首字母大写、其后只跟大写／数字／{@code _ $ #}，最长 128（库里这一名的上限就是这个数） */
    private static final Pattern PLAIN_IDENT = Pattern.compile("[A-Z][A-Z0-9_$#]{0,127}");
    /**
     * Oracle／达梦都不许裸写的词（照 Oracle 的 reserved words 列全，达梦更严的地方宁可多留引号）：
     * 列名撞上其中任何一个（{@code DATE}／{@code LEVEL}／{@code COMMENT}／{@code NUMBER} 是实际撞见过的），
     * 摘了引号那句直接报错，所以这一类一律不摘。
     */
    private static final Set<String> DDL_RESERVED = Set.of(
            "ACCESS", "ADD", "ALL", "ALTER", "AND", "ANY", "AS", "ASC", "AUDIT", "BETWEEN", "BY", "CHAR",
            "CHECK", "CLUSTER", "COLUMN", "COMMENT", "COMPRESS", "CONNECT", "CREATE", "CURRENT", "DATE",
            "DECIMAL", "DEFAULT", "DELETE", "DESC", "DISTINCT", "DROP", "ELSE", "EXCLUSIVE", "EXISTS",
            "FILE", "FLOAT", "FOR", "FROM", "GRANT", "GROUP", "HAVING", "IDENTIFIED", "IMMEDIATE", "IN",
            "INCREMENT", "INDEX", "INITIAL", "INSERT", "INTEGER", "INTERSECT", "INTO", "IS", "LEVEL",
            "LIKE", "LOCK", "LONG", "MAXEXTENTS", "MINUS", "MODE", "MODIFY", "MULTIPLE", "NEW", "NO",
            "NOCOMPRESS", "NOT", "NOTFOUND", "NOWAIT", "NULL", "NUMBER", "OF", "OFFLINE", "ON", "ONLINE",
            "OPTION", "OR", "ORDER", "PCTFREE", "PRIOR", "PRIVILEGES", "PUBLIC", "RAW", "RENAME", "RESOURCE",
            "REVOKE", "ROW", "ROWID", "ROWNUM", "ROWS", "SELECT", "SESSION", "SET", "SHARE", "SIZE",
            "SMALLINT", "START", "SUCCESSFUL", "SYNONYM", "SYSDATE", "TABLE", "THEN", "TO", "TRIGGER",
            "UID", "UNION", "UNIQUE", "UPDATE", "USER", "VALIDATE", "VALUES", "VARCHAR", "VARCHAR2",
            "VIEW", "WHENEVER", "WHERE", "WITH");
    /**
     * 把一整段 DDL 里<b>能安全摘掉</b>的双引号摘掉：只摘 {@link #plainIdent} 认的那些，其余照抄。
     *
     * <p>第 73 轮拍板的口径：<b>库里原文那一段在屏上逐字不动</b>，整理只落在【复制整段脚本】／【↩ 贴进语句框】
     * 用的「拼好的一整段」。
     *
     * <p>三类一个字都不动：单引号字面量（注释值里出现的 {@code "} 是内容，不是引用符；{@code ''} 是一颗转义的单引号，
     * 不能当成字面量结束）、{@code --} 行注释、摘了会变味的标识符（名字本身带小写或混合大小写＝库里当初就是带引号
     * 建的，摘掉会折成大写变成<b>另一个对象</b>；或撞保留字，摘掉直接报错）。摘不掉的计进 {@code kept[1]}，
     * 界面把处数恒显——「这句没动」和「这句动不了」是两件事，都要能看出来。
     *
     * <p>双引号数不配对（库里回话被截断、或这段压根不是正常 DDL）时<b>整段原样退回、一处计数也不加</b>：
     * 这种文字里已经分不清哪颗是引用符，接着整理是把「整理」做成「猜」——界面于是显示「一个字没动」，说的是真话。
     *
     * @param kept {@code kept[0]}＝摘掉的处数，{@code kept[1]}＝摘不掉、仍带引号的处数
     */
    static String unquoteDdlText(String text, int[] kept) {
        if (text == null || text.indexOf('"') < 0) return text;
        StringBuilder out = new StringBuilder(text.length());
        int u = 0;
        int q = 0;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\'') {
                int j = i + 1;
                while (j < text.length()) {
                    if (text.charAt(j) == '\'') {
                        if (j + 1 < text.length() && text.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        j++;
                        break;
                    }
                    j++;
                }
                out.append(text, i, Math.min(j, text.length()));
                i = j;
                continue;
            }
            if (c == '-' && i + 1 < text.length() && text.charAt(i + 1) == '-') {
                int j = text.indexOf('\n', i);
                if (j < 0) j = text.length();
                out.append(text, i, j);
                i = j;
                continue;
            }
            if (c == '"') {
                int j = text.indexOf('"', i + 1);
                if (j < 0) return text;
                String id = text.substring(i + 1, j);
                if (plainIdent(id)) {
                    out.append(id);
                    u++;
                } else {
                    out.append('"').append(id).append('"');
                    q++;
                }
                i = j + 1;
                continue;
            }
            out.append(c);
            i++;
        }
        kept[0] += u;
        kept[1] += q;
        return out.toString();
    }
    /** MySQL 系的引用符是反引号；属主在这一家就是库名（{@code qualified} 已是 {@code 库.表}） */
    private static String quotedMysqlish(String qualified) {
        int dot = qualified.lastIndexOf('.');
        String own = dot > 0 ? bareOwner(qualified.substring(0, dot)) : "";
        String name = bare(qualified);
        return own.isEmpty() ? "`" + name + "`" : "`" + own + "`.`" + name + "`";
    }
    /** 拼进单引号字面量前的转义（SQLite 的字符串字面量用两个单引号表一个）；只走名字，不走用户自由输入 */
    /**
     * 把一个值放进 SQL 字符串字面量：只做一件事——单引号翻倍。
     * <b>不动大小写、不摘引用符</b>：那两件事归 {@link #bare}／{@link #bareOwner}，谁要哪种写法在调用点自己说。
     *
     * <p>第 72 轮在真 Oracle 上撞的：这一颗原先顺手调了 {@code bare}（等于把名字小写化），
     * 于是 {@code DBMS_METADATA.GET_DDL} 收到的是 {@code 'chk_config'}——它按库里登记的那份大小写找对象，
     * 直接回 ORA-31603「对象不存在」。字典视图那几条不受这条影响（{@link #cond} 自己按 {@code UPPER} 归一）。
     */
    private static String lit(String s) {
        return s == null ? "" : s.replace("'", "''");
    }
    private static double dbl(Object o) {
        try { return o == null ? 0 : Double.parseDouble(String.valueOf(o).trim()); } catch (Exception e) { return 0; }
    }
    // ---------------------------------------------------------------- ③ 能力矩阵（界面读这一份）
    /** 这个库的存储过程支持情况：只说本工程有据可依的，没验证过的如实写「未验证」 */
    private static String procedureFact(String dbType) {
        return switch (dbType) {
            // gauss-mysql 与 mysql 同一条口径：Q1 已拍板 GaussDB(for MySQL) 走 MySQL 协议，本文件 metaSql 也把它并入 MySQL 分支
            case "oracle", "dm", "sqlserver", "opengauss", "mysql", "gauss-mysql" -> "yes";
            case "tidb" -> "no";                       // 本工程 §04-补齐 §3.1 那份矩阵已写明 TiDB 无存储过程
            default -> "unknown";
        };
    }
    /**
     * 本工程认得的所有库类型（环境表单的下拉、保存校验、能力矩阵都用这一份）。
     * 顺序即界面顺序；{@code gauss-mysql} 是 GaussDB(for MySQL)，走 MySQL 协议（Q1 拍板）。
     */
    public static final List<String> DB_TYPES =
            List.of("mysql", "tidb", "oracle", "dm", "sqlserver", "opengauss", "gauss-mysql");
    /**
     * 六种库的骨架与能力，供 SQL 台生成「按库型的语法骨架」与提示。
     * 骨架只是标点摆对的模板，里面的 {@code <表名>} 一类尖括号是待填写的占位，不是从任何库里学到的名字。
     */
    public Map<String, Object> dialects() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String t : DB_TYPES) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("dbType", t);
            d.put("ddlRollbackable", DbExecutorService.DDL_ROLLBACKABLE.getOrDefault(t, false));
            d.put("procedure", procedureFact(t));
            d.put("procedureNote", switch (procedureFact(t)) {
                case "yes" -> "支持存储过程/函数：用【存储过程】或【函数】模式，出参按 ? 位声明";
                case "no" -> "该库无存储过程对象（本工程六库矩阵已记），选【查询】模式即可";
                default -> "本工程的六库矩阵没有这一家的过程支持记录，不做保证——按库里的实际对象写";
            });
            d.put("notesVia", switch (t) {
                case "mysql", "tidb", "gauss-mysql" -> "information_schema.COLUMNS 的 COLUMN_COMMENT";
                case "oracle", "dm" -> "ALL_TAB_COLUMNS 左连 ALL_COL_COMMENTS 的 COMMENTS";
                case "sqlserver" -> "INFORMATION_SCHEMA.COLUMNS 左连 sys.extended_properties(MS_Description)";
                case "opengauss" -> "information_schema.columns 左连 pg_attribute + col_description()";
                default -> "无";
            });
            d.put("skeleton", skeleton(t));
            out.add(d);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        resp.put("dialects", out);
        resp.put("maxTablesPerBatch", MAX_TABLES_PER_BATCH);
        resp.put("maxRows", DbExecutorService.MAX_ROWS);
        resp.put("queryTimeoutSec", DbExecutorService.QUERY_TIMEOUT_SEC);
        // 出参类型下拉的候选：执行层认哪些 jdbcType，界面就只摆哪些，别让前端抄一份清单
        resp.put("outTypes", DbExecutorService.OUT_TYPE_NAMES);
        resp.put("note", "骨架是按库型摆的模板，尖括号里是要你填的东西——不是从任何库里学到的真实表名");
        return resp;
    }
    private Map<String, String> skeleton(String dbType) {
        String limit = switch (dbType) {
            case "oracle", "dm" -> "SELECT * FROM <表名> WHERE ROWNUM <= 20";
            case "sqlserver" -> "SELECT TOP 20 * FROM <表名>";
            default -> "SELECT * FROM <表名> LIMIT 20";
        };
        String proc = switch (dbType) {
            case "oracle", "dm" -> "{ call <属主>.<包名或过程名>(?, ?) }";
            case "sqlserver" -> "{ call <属主>.<过程名> ?, ? }";
            case "opengauss" -> "{ call <属主>.<过程名>(?, ?) }";
            case "mysql", "tidb", "gauss-mysql" -> "{ CALL <过程名>(?, ?) }";
            default -> "{ call <过程名>(?) }";
        };
        String func = switch (dbType) {
            case "oracle", "dm", "sqlserver", "opengauss" -> "{ ? = call <属主>.<函数名>(?) }";
            default -> "SELECT <函数名>(?) FROM <表名>";
        };
        return Map.of("query", limit, "procedure", proc, "function", func);
    }
    // ---------------------------------------------------------------- ③ SQL 文件（第 60 轮）
    /** .sql 文件落点：由装配方按 Config 的 dataDir 传进来（AgentHub 的数据目录），不再相对进程 cwd */
    private final java.nio.file.Path sqlFileDir;

    public SqlConsoleService(java.nio.file.Path dataDir) {
        this.sqlFileDir = dataDir.resolve("sql_files").toAbsolutePath().normalize();
    }
    /** 单个 .sql 文件上限：编辑器是给人写语句的，超过这个数该去拆文件，不是灌进浏览器 */
    public static final long SQL_FILE_MAX_BYTES = 2L * 1024 * 1024;
    /**
     * 文件名白名单：字母/数字/汉字/下划线/连字符 + 必须以 .sql 结尾。
     * 字符集里<b>故意不放点</b>——路径分隔与 {@code ..} 都进不来，穿越防护只认这一条判据，不靠事后归一化检查。
     */
    private static final Pattern SQL_FILE_NAME =
            Pattern.compile("(?i)[a-z0-9_\\-\\u4e00-\\u9fa5]+\\.sql");
    /** 白名单不过就拒绝；返回校验过的文件名。 */
    public String checkSqlFileName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) throw new IllegalArgumentException("文件名不能为空：给一个以 .sql 结尾的名字");
        if (n.length() > 120) throw new IllegalArgumentException("文件名太长（超过 120 字符）：换个短名字");
        if (!SQL_FILE_NAME.matcher(n).matches())
            throw new IllegalArgumentException("文件名只能用汉字、字母、数字、下划线、连字符，且必须以 .sql 结尾（斜杠和点号不给进——防路径穿越）");
        return n;
    }
    private java.nio.file.Path sqlFilePath(String name) throws java.io.IOException {
        java.nio.file.Path dir = sqlFileDir;
        java.nio.file.Path p = dir.resolve(checkSqlFileName(name)).normalize();
        if (!p.startsWith(dir)) throw new IllegalArgumentException("文件名越出了数据目录");
        return p;
    }
    /** 服务器上已有的 .sql 文件（按改动时间倒序）。目录还不存在就照实回空清单，不报错。 */
    public Map<String, Object> listSqlFiles() {
        List<Map<String, Object>> files = new ArrayList<>();
        java.nio.file.Path dir = sqlFileDir;
        if (java.nio.file.Files.isDirectory(dir)) {
            try (var s = java.nio.file.Files.list(dir)) {
                s.filter(p -> java.nio.file.Files.isRegularFile(p)
                                && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                        .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
                        .forEach(p -> {
                            try {
                                var a = java.nio.file.Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class);
                                Map<String, Object> f = new LinkedHashMap<>();
                                f.put("name", p.getFileName().toString());
                                f.put("bytes", a.size());
                                f.put("mtime", a.lastModifiedTime().toMillis());
                                files.add(f);
                            } catch (java.io.IOException ignored) { }
                        });
            } catch (java.io.IOException ignored) { }
        }
        files.sort((a, b) -> Long.compare((Long) b.get("mtime"), (Long) a.get("mtime")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("files", files);
        out.put("dir", dir.toString());
        out.put("maxBytes", SQL_FILE_MAX_BYTES);
        return out;
    }
    /**
     * 编码探测（第 60 轮补：中文乱码根因）：先按严格 UTF-8 解（错字节即抛异常），失败回落 GBK——
     * 国内磁盘上的 .sql 十有八九是 GBK。解不出来才两可：界面恒显这次按哪种解的，不闷声改。
     */
    public static String[] decodeSqlBytes(byte[] raw) {
        try {
            return new String[]{java.nio.charset.Charset.forName("UTF-8").newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(raw)).toString(), "UTF-8"};
        } catch (Exception utf8Fails) {
            return new String[]{new String(raw, java.nio.charset.Charset.forName("GBK")), "GBK"};
        }
    }
    public Map<String, Object> readSqlFile(String name) throws java.io.IOException {
        java.nio.file.Path p = sqlFilePath(name);
        if (!java.nio.file.Files.isRegularFile(p))
            throw new IllegalArgumentException("服务器上没有这个文件：" + name + "（可能已被删掉，刷新一下清单）");
        byte[] raw = java.nio.file.Files.readAllBytes(p);
        String[] dec = decodeSqlBytes(raw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", p.getFileName().toString());
        out.put("bytes", (long) raw.length);
        out.put("content", dec[0]);
        out.put("charset", dec[1]);
        return out;
    }
    public Map<String, Object> saveSqlFile(String name, String content, String charset) throws java.io.IOException {
        java.nio.file.Path p = sqlFilePath(name);
        String cs = "GBK".equalsIgnoreCase(charset == null ? "" : charset.trim()) ? "GBK" : "UTF-8";
        byte[] raw = (content == null ? "" : content).getBytes(java.nio.charset.Charset.forName(cs));
        if (raw.length > SQL_FILE_MAX_BYTES)
            throw new IllegalArgumentException("这份 .sql 有 " + raw.length + " 字节，超过单文件上限 "
                    + SQL_FILE_MAX_BYTES + "（2MB）：拆成几个小文件再存");
        java.nio.file.Files.createDirectories(p.getParent());
        java.nio.file.Files.write(p, raw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", p.getFileName().toString());
        out.put("bytes", (long) raw.length);
        out.put("charset", cs);
        // 这一家编码编不出来的字（GBK 遇 emoji 等）落盘会变成 ?：照存，但把丢了几个字照实回给界面，不静默吞。
        int lost = countUnencodable(content == null ? "" : content, cs);
        if (lost > 0) out.put("lossyChars", lost);
        return out;
    }
    /** 按指定编码一个一个字试编，编不动的就计数（判据只在这一处，界面上那句「丢了几个字」用的就是这个数）。 */
    static int countUnencodable(String content, String cs) {
        java.nio.charset.CharsetEncoder enc = java.nio.charset.Charset.forName(cs).newEncoder();
        int lost = 0;
        for (int i = 0; i < content.length(); ) {
            String s = new String(Character.toChars(content.codePointAt(i)));
            if (!enc.canEncode(s)) lost++;
            i += s.length();
        }
        return lost;
    }
    public Map<String, Object> deleteSqlFile(String name) throws java.io.IOException {
        java.nio.file.Path p = sqlFilePath(name);
        boolean gone = java.nio.file.Files.deleteIfExists(p);
        if (!gone) throw new IllegalArgumentException("服务器上没有这个文件：" + name);
        return Map.of("ok", true, "name", name);
    }
    // ---------------------------------------------------------------- ⑬ 改表结构脚本（第 74 轮：只生成不碰库）
    /**
     * 一条改表操作（界面编辑网格对着结构快照 diff 出来的那一条）。{@code op} 五种：
     * {@code add-column}／{@code drop-column}／{@code modify-column}／{@code add-index}／{@code drop-index}。
     *
     * <p>列那几维按「界面给什么就拼什么」：{@code type} 是类型串（{@code VARCHAR2(64)} 一类），
     * {@code defaultValue}／{@code comment} 是字符串（空串＝显式不要默认值／不要注释，不是「未配置」），
     * {@code nullable} 用 Boolean（{@code null}＝没给这一维，按可空摆）。
     *
     * <p>{@code oldType}／{@code oldNullable} 只在 {@code modify-column} 带：{@code oldType} 算「缩长度／换类型」警告，
     * {@code oldNullable} 还决定可空子句拼不拼——Oracle／达梦对已是 NULL 的列再写 NULL 会 ORA-01451、对已是 NOT NULL
     * 的列再写 NOT NULL 会 ORA-01442，所以只在可空性确实变了（两者都已知且不等）时才写进 MODIFY。
     * {@code columns}／{@code unique} 只在 {@code add-index} 带。{@code constraintName}／{@code constraintKind} 只在
     * {@code drop-index} 带：{@code constraintName} 非空＝这条索引是某个主键／唯一约束自带的（第 72 轮铁律），删它要走约束
     * 而不是 DROP INDEX；{@code constraintKind}（{@code primary}／{@code unique}）由界面按快照判——主键本轮不做删除
     * （达梦聚集主键连 DROP CONSTRAINT／DROP PRIMARY KEY 都不让删，探针实证），唯一约束才走 DROP CONSTRAINT。
     */
    public record AlterOp(String op, String name, String type, Boolean nullable,
                          String defaultValue, String comment, List<String> columns, Boolean unique,
                          String oldType, Boolean oldNullable, String constraintName, String constraintKind) {}
    /**
     * 生成好的一条语句。{@code destructive}＝这条会永久丢数据或删对象（删列／删索引），界面标红；
     * {@code warnings} 是这条要注意的事（缩长度、改 NOT NULL 遇存量 null、约束自带索引、唯一索引遇重复值等），
     * 逐条恒显，不替用户决定做不做。{@code op}／{@code target} 让界面知道这条是哪个操作、动的是哪个对象。
     */
    public record AlterStmt(String sql, String op, String target, boolean destructive, List<String> warnings) {}
    /**
     * 一张表的改动脚本。{@code stmts} 逐条；{@code script} 是用 {@code ;} 拼好的一整段（复制／贴框／应用同一份）；
     * {@code unsupported} 是这一家做不了的操作（如 sqlite 改列类型要重建表），照实回话、不拼进脚本、不静默吞。
     */
    public record AlterPlan(String dbType, String table, String owner, List<AlterStmt> stmts,
                            String script, List<String> unsupported, long latencyMs) {}
    /**
     * 第⑬件：把操作清单翻译成这一家库的 ALTER 脚本——<b>只生成，一条都不碰库</b>（纯翻译，跟手；
     * 发不发进库由用户看过脚本后走 ⑥ 台既有整批确认闸决定，与手写 DDL 同一条闸）。
     *
     * <p>名字走标识符渲染：已存在的名字按库里登记那份大小写摆（{@link #oraIdent} 与第 73 轮摘引号同判据），
     * 新起的名字按这一家习惯摆（Oracle／达梦折大写）。类型串与默认值是用户自由输入，拼进去前拒掉
     * 分号与注释符（{@link #alterUnsafe}）——一条操作不许夹带第二条语句；注释值走 {@link #lit} 单引号翻倍。
     *
     * <p>警告与 destructive 在这一处算，界面照搬恒显。sqlite 改列类型做不了（要重建表）进 {@code unsupported}。
     */
    public AlterPlan tableAlterOn(String dbType, String table, String owner, List<AlterOp> ops) {
        long t0 = System.currentTimeMillis();
        List<AlterStmt> stmts = new ArrayList<>();
        List<String> unsupported = new ArrayList<>();
        String db = dbType == null ? "" : dbType;
        if (!hasShape(db)) {
            unsupported.add("这一家（" + (dbType == null ? "未识别库类型" : dbType)
                    + "）本轮没做改表脚本通路：它的 ALTER 语法另成一套（与表结构、建表语句同一条边界）");
            return new AlterPlan(dbType, table, owner, stmts, "", unsupported, System.currentTimeMillis() - t0);
        }
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean mysqlish = "mysql".equals(db) || "tidb".equals(db) || "gauss-mysql".equals(db);
        String q = alterQualified(owner, table);
        int dot = q.lastIndexOf('.');
        String qOwn = dot > 0 ? q.substring(0, dot) : "";
        String qName = dot > 0 ? q.substring(dot + 1) : q;
        String tbl = oraish ? (qOwn.isEmpty() ? oraIdent(qName) : oraIdent(qOwn) + "." + oraIdent(qName))
                : mysqlish ? (qOwn.isEmpty() ? myIdent(qName) : myIdent(qOwn) + "." + myIdent(qName))
                : quotedName(qName);
        String own = oraish ? qOwn : "";        // 新索引名要不要带属主前缀，只有 Oracle／达梦用得上
        for (AlterOp op : ops == null ? List.<AlterOp>of() : ops) {
            if (op == null || op.op() == null) continue;
            switch (op.op()) {
                case "add-column" -> alterAddColumn(stmts, unsupported, db, tbl, op);
                case "drop-column" -> alterDropColumn(stmts, db, tbl, op);
                case "modify-column" -> alterModifyColumn(stmts, unsupported, db, tbl, op);
                case "add-index" -> alterAddIndex(stmts, unsupported, db, tbl, own, op);
                case "drop-index" -> alterDropIndex(stmts, unsupported, db, tbl, own, op);
                default -> unsupported.add("不认识的操作「" + op.op() + "」：这一条没拼进脚本");
            }
        }
        StringBuilder sb = new StringBuilder();
        for (AlterStmt s : stmts) {
            if (sb.length() > 0) sb.append(";\n");
            sb.append(s.sql());
        }
        if (sb.length() > 0) sb.append(";");
        return new AlterPlan(dbType, table, owner, stmts, sb.toString(), unsupported, System.currentTimeMillis() - t0);
    }
    /** 改表脚本用的限定名：保留库里登记那份大小写（{@link #qualify} 会小写化表名，那是给字典 UPPER 匹配用的，这里不能借） */
    private static String alterQualified(String owner, String table) {
        String t = unquote(table == null ? "" : table.trim());
        if (t.contains(".")) return t;
        String o = owner == null ? "" : unquote(owner.trim());
        return o.isEmpty() ? t : o + "." + t;
    }
    /** Oracle／达梦已存在的名字（返工）：一律折大写后裸写——不带引号的标识符在库里本来就按大写登记，
     *  字典里查回来的小写名与裸写大写名指向同一个对象，生成的 ALTER 脚本不该带双引号（用户拍板）。
     *  只有折大写后仍不是合法标识符的名字（真有特殊字符）才保留引号。 */
    private static String oraIdent(String n) {
        String s = unquote(n);
        String up = s.toUpperCase(Locale.ROOT);
        return plainIdent(up) ? up : quotedName(s);
    }
    /** Oracle／达梦新起的名字：按这一家习惯折大写后裸写（折不成才带引号）——用户敲 col1 建出来的是 COL1 */
    private static String oraIdentNew(String n) {
        String s = unquote(n);
        String up = s.toUpperCase(Locale.ROOT);
        return plainIdent(up) ? up : quotedName(s);
    }
    /** MySQL 系的标识符：反引号包起来（名字里真有反引号就翻倍，这一家这么转义） */
    private static String myIdent(String n) {
        return "`" + unquote(n).replace("`", "``") + "`";
    }
    /** 类型串／默认值是用户自由输入：拒掉分号与注释符，一条操作不许夹带第二条语句或把后面注释掉 */
    private static String alterUnsafe(String s) {
        if (s == null) return null;
        if (s.indexOf(';') >= 0 || s.contains("--") || s.contains("/*") || s.contains("*/"))
            return "类型／默认值里不许有分号或注释符（; -- /* */）：一条操作只能是一条语句";
        return null;
    }
    private void alterAddColumn(List<AlterStmt> stmts, List<String> unsupported, String db, String tbl, AlterOp op) {
        String name = op.name() == null ? "" : op.name().trim();
        if (name.isEmpty()) { unsupported.add("新增列没给列名：这一条没拼进脚本"); return; }
        String type = op.type() == null ? "" : op.type().trim();
        if (type.isEmpty()) { unsupported.add("新增列「" + name + "」没给类型：这一条没拼进脚本"); return; }
        String bad = alterUnsafe(type);
        if (bad == null) bad = alterUnsafe(op.defaultValue());
        if (bad != null) { unsupported.add("新增列「" + name + "」：" + bad); return; }
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean mysqlish = "mysql".equals(db) || "tidb".equals(db) || "gauss-mysql".equals(db);
        boolean nn = Boolean.FALSE.equals(op.nullable());
        String def = op.defaultValue() == null ? "" : op.defaultValue().trim();
        String col = oraish ? oraIdentNew(name) : mysqlish ? myIdent(name) : quotedName(name);
        List<String> warn = new ArrayList<>();
        if (nn && def.isEmpty())
            warn.add("新增 NOT NULL 列又没给默认值：表里已有数据时这条会失败（给个默认值，或先加可空列再回填）");
        String sql;
        if (oraish) {
            sql = "ALTER TABLE " + tbl + " ADD (" + col + " " + type
                    + (def.isEmpty() ? "" : " DEFAULT " + def) + (nn ? " NOT NULL" : "") + ")";
        } else if (mysqlish) {
            sql = "ALTER TABLE " + tbl + " ADD COLUMN " + col + " " + type + (nn ? " NOT NULL" : " NULL")
                    + (def.isEmpty() ? "" : " DEFAULT " + def);
            String c = op.comment() == null ? "" : op.comment();
            if (!c.isEmpty()) sql += " COMMENT '" + lit(c) + "'";
        } else {
            sql = "ALTER TABLE " + tbl + " ADD COLUMN " + col + " " + type
                    + (def.isEmpty() ? "" : " DEFAULT " + def) + (nn ? " NOT NULL" : "");
            if (op.comment() != null && !op.comment().isEmpty())
                warn.add("sqlite 没有列注释这一档：这条注释不会落库（不是没拼，是这一家没地方存）");
        }
        stmts.add(new AlterStmt(sql, "add-column", name, false, warn));
        if (oraish && op.comment() != null && !op.comment().isEmpty())
            stmts.add(new AlterStmt("COMMENT ON COLUMN " + tbl + "." + col + " IS '" + lit(op.comment()) + "'",
                    "add-column", name + " 的注释", false, List.of()));
    }
    private void alterDropColumn(List<AlterStmt> stmts, String db, String tbl, AlterOp op) {
        String name = op.name() == null ? "" : op.name().trim();
        if (name.isEmpty()) return;
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean mysqlish = "mysql".equals(db) || "tidb".equals(db) || "gauss-mysql".equals(db);
        String col = oraish ? oraIdent(name) : mysqlish ? myIdent(name) : quotedName(name);
        String tail = oraish || mysqlish ? "；DDL 隐式提交、不可回滚（勾不勾【提交更改】都一样）"
                : "（sqlite 的 DDL 可在事务里回滚，但删列仍永久丢这一列的数据）";
        stmts.add(new AlterStmt("ALTER TABLE " + tbl + " DROP COLUMN " + col, "drop-column", name, true,
                List.of("删列会永久丢掉「" + name + "」这一列的全部数据" + tail)));
    }
    private void alterModifyColumn(List<AlterStmt> stmts, List<String> unsupported, String db, String tbl, AlterOp op) {
        String name = op.name() == null ? "" : op.name().trim();
        if (name.isEmpty()) { unsupported.add("改列没给列名：这一条没拼进脚本"); return; }
        if ("sqlite".equals(db)) {
            unsupported.add("sqlite 改不了已存在列的类型／长度／可空（「" + name + "」）：这一家要重建表才能改列，"
                    + "本轮不做自动重建（增列、删列、加删索引不受影响）");
            return;
        }
        String type = op.type() == null ? "" : op.type().trim();
        if (type.isEmpty()) { unsupported.add("改列「" + name + "」没给类型：这一条没拼进脚本"); return; }
        String bad = alterUnsafe(type);
        if (bad == null) bad = alterUnsafe(op.defaultValue());
        if (bad != null) { unsupported.add("改列「" + name + "」：" + bad); return; }
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean nn = Boolean.FALSE.equals(op.nullable());
        String def = op.defaultValue() == null ? "" : op.defaultValue().trim();
        String col = oraish ? oraIdent(name) : myIdent(name);
        List<String> warn = alterModifyWarnings(op, type, name);
        String sql;
        if (oraish) {
            // 可空子句只在「确实变了」时才写：对已是 NULL 的列再写 NULL → ORA-01451，对已是 NOT NULL 的列再写
            // NOT NULL → ORA-01442（真库探针实证）。oldNullable 未知时不写——界面恒带快照旧值，只改长度就不会误触。
            String nullClause = "";
            if (op.nullable() != null && op.oldNullable() != null && !op.nullable().equals(op.oldNullable()))
                nullClause = nn ? " NOT NULL" : " NULL";
            sql = "ALTER TABLE " + tbl + " MODIFY (" + col + " " + type
                    + (def.isEmpty() ? " DEFAULT NULL" : " DEFAULT " + def) + nullClause + ")";
        } else {
            sql = "ALTER TABLE " + tbl + " MODIFY COLUMN " + col + " " + type + (nn ? " NOT NULL" : " NULL")
                    + (def.isEmpty() ? "" : " DEFAULT " + def);
            sql += " COMMENT '" + lit(op.comment() == null ? "" : op.comment()) + "'";   // MODIFY 整列重定义，注释必须重述（空串＝清掉）
        }
        stmts.add(new AlterStmt(sql, "modify-column", name, false, warn));
        if (oraish)
            stmts.add(new AlterStmt("COMMENT ON COLUMN " + tbl + "." + col + " IS '"
                    + lit(op.comment() == null ? "" : op.comment()) + "'", "modify-column", name + " 的注释", false, List.of()));
    }
    /** 改列的三条警告：缩长度、改 NOT NULL 遇存量 null、换类型不兼容——都只判形状，不连库数数据（数数据由用户应用时库里自己报） */
    private static List<String> alterModifyWarnings(AlterOp op, String newType, String name) {
        List<String> w = new ArrayList<>();
        String oldType = op.oldType() == null ? "" : op.oldType().trim();
        int oldLen = typeLen(oldType), newLen = typeLen(newType);
        if (oldLen > 0 && newLen > 0 && newLen < oldLen)
            w.add("长度缩小了（" + oldType + " → " + newType + "）：存量超长数据会让这条失败（MySQL 非严格模式可能静默截断、丢数据）");
        if (Boolean.TRUE.equals(op.oldNullable()) && Boolean.FALSE.equals(op.nullable()))
            w.add("改成 NOT NULL：若存量「" + name + "」这一列有 null，这条会失败（先清 null 或给默认值）");
        if (!oldType.isEmpty() && !oldType.equalsIgnoreCase(newType))
            w.add("类型变了（" + oldType + " → " + newType + "）：存量数据不兼容时这条会失败");
        return w;
    }
    /** 从类型串里抠第一个括号内的整数（{@code VARCHAR2(64)}→64）；抠不到回 0＝这一维没法比，不猜 */
    private static int typeLen(String type) {
        if (type == null) return 0;
        var m = Pattern.compile("\\((\\d+)").matcher(type);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
    private void alterAddIndex(List<AlterStmt> stmts, List<String> unsupported, String db,
                               String tbl, String own, AlterOp op) {
        String name = op.name() == null ? "" : op.name().trim();
        if (name.isEmpty()) { unsupported.add("新增索引没给索引名：这一条没拼进脚本"); return; }
        List<String> cols = op.columns();
        if (cols == null || cols.isEmpty()) { unsupported.add("新增索引「" + name + "」没选列：这一条没拼进脚本"); return; }
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean mysqlish = "mysql".equals(db) || "tidb".equals(db) || "gauss-mysql".equals(db);
        boolean uniq = Boolean.TRUE.equals(op.unique());
        String idx = oraish ? (own.isEmpty() ? oraIdentNew(name) : oraIdent(own) + "." + oraIdentNew(name))
                : mysqlish ? myIdent(name) : quotedName(name);
        StringBuilder cl = new StringBuilder();
        for (String c : cols) {
            String cn = c == null ? "" : c.trim();
            if (cn.isEmpty()) continue;
            if (cl.length() > 0) cl.append(", ");
            cl.append(oraish ? oraIdent(cn) : mysqlish ? myIdent(cn) : quotedName(cn));
        }
        if (cl.length() == 0) { unsupported.add("新增索引「" + name + "」的列名都是空的：这一条没拼进脚本"); return; }
        String sql = "CREATE " + (uniq ? "UNIQUE " : "") + "INDEX " + idx + " ON " + tbl + " (" + cl + ")";
        stmts.add(new AlterStmt(sql, "add-index", name, false,
                uniq ? List.of("唯一索引：存量这几列若有重复值，这条会失败（先清重复）") : List.of()));
    }
    private void alterDropIndex(List<AlterStmt> stmts, List<String> unsupported, String db,
                                String tbl, String own, AlterOp op) {
        String name = op.name() == null ? "" : op.name().trim();
        if (name.isEmpty()) return;
        boolean oraish = "oracle".equals(db) || "dm".equals(db);
        boolean mysqlish = "mysql".equals(db) || "tidb".equals(db) || "gauss-mysql".equals(db);
        String cons = op.constraintName() == null ? "" : op.constraintName().trim();
        String kind = op.constraintKind() == null ? "" : op.constraintKind().trim();
        boolean isPk = "primary".equalsIgnoreCase(kind) || "PRIMARY".equalsIgnoreCase(cons) || "PRIMARY".equalsIgnoreCase(name);
        List<String> warn = new ArrayList<>();
        String sql;
        if (oraish) {
            if (!cons.isEmpty()) {
                if (isPk) {
                    // 主键自带的索引：删它＝删主键，本轮不做（达梦聚集主键连 DROP CONSTRAINT／DROP PRIMARY KEY 都不让删，真库实证）
                    unsupported.add("索引「" + name + "」是主键约束「" + cons + "」自带的：删它＝删主键，本轮不做主键增删"
                            + ("dm".equals(db) ? "（达梦的聚集主键连 DROP CONSTRAINT／DROP PRIMARY KEY 都不让删）" : "")
                            + "；要删请手写 ALTER 或参考【🧱 建表语句】");
                    return;
                }
                sql = "ALTER TABLE " + tbl + " DROP CONSTRAINT " + oraIdent(cons);
                warn.add("这条索引是约束「" + cons + "」自带的：删它等于删约束（第 72 轮铁律——不能 DROP INDEX，要走 DROP CONSTRAINT）");
            } else {
                sql = "DROP INDEX " + (own.isEmpty() ? oraIdent(name) : oraIdent(own) + "." + oraIdent(name));
            }
        } else if (mysqlish) {
            if (isPk) {
                unsupported.add("索引「" + name + "」是主键自带的：删它＝删主键，本轮不做主键增删；要删请手写 ALTER TABLE … DROP PRIMARY KEY");
                return;
            }
            sql = "ALTER TABLE " + tbl + " DROP INDEX " + myIdent(name);
            if (!cons.isEmpty()) warn.add("这条索引是约束「" + cons + "」自带的：MySQL 删索引会连带删掉那个唯一约束");
        } else {
            if (!cons.isEmpty()) {
                unsupported.add("sqlite 的索引「" + name + "」是约束自带的（" + cons + "）：不能单独删，要重建表，本轮不做");
                return;
            }
            sql = "DROP INDEX " + quotedName(name);
        }
        warn.add("删索引不丢表数据，但依赖它的查询会变慢"
                + (oraish || mysqlish ? "；DDL 隐式提交、不可回滚" : "（sqlite 的 DDL 可在事务里回滚）"));
        stmts.add(new AlterStmt(sql, "drop-index", name, true, warn));
    }
}
