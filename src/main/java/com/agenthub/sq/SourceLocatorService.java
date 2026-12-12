package com.agenthub.sq;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * 报错定位（第 26 轮）：存储过程把异常吞进 WHEN OTHERS 后，库回"执行成功"，行号根本不产生。
 * 这里做的是另一条路——拿过程回传的错误文本，去库里的**源码视图**和数据字典做只读核对。
 *
 * 硬约束（用户原话：不能在我的目标库生成任何数据、改任何结构、动任何表和字段）：
 * 连接走 {@link SqlConsoleService#openReadOnly}（只读标记按各家库的认法落成真只读）、全部语句是写死的 SELECT、标识符先过白名单正则再作为绑定参数下发、
 * 不重跑存储过程、不建任何表（所以 DBMS_PROFILER 那一档直接放弃，它要往三张表里写）。
 * 拿不到"库回传的行号"时，只给"按报错文本匹配的候选行"，并且必须明说这是候选。
 */
public class SourceLocatorService {
    /** 标识符白名单：不过这个正则的一律不发给库，避免把错误文本里的东西拼进语句 */
    private static final Pattern IDENT = Pattern.compile("[A-Za-z][A-Za-z0-9_$#]{0,63}");
    private static final Pattern ORA_CODE = Pattern.compile("(?i)\\b(ORA-\\d{5}|DM-\\d{5}|SQL\\d{5})\\b");
    private static final Pattern QUOTED = Pattern.compile("\"([A-Za-z][A-Za-z0-9_$#]{1,63})\"");
    private static final Pattern BRACKETED = Pattern.compile("\\[([A-Za-z][A-Za-z0-9_$.]{1,63})]");
    private static final Pattern SINGLE_QUOTED = Pattern.compile("'([A-Za-z][A-Za-z0-9_$.]{1,63})'");
    /** SQL Server 的报错自带对象名与行号：这一档的行号是库给的，不是我们猜的 */
    private static final Pattern MSSQL_AT = Pattern.compile("(?i)\\b(?:Procedure|Trigger|Function)\\s+([A-Za-z][\\w$.]{0,127}),\\s*Line\\s+(\\d{1,7})");
    /** 调用语句里的过程名：{call A.B(?,?)} / CALL A.B(...) / exec A.B */
    private static final Pattern CALL_PATH = Pattern.compile(
            "(?i)(?:\\{\\s*call\\s+|\\bcall\\s+|\\bexec(?:ute)?\\s+)([A-Za-z][\\w$.]{1,127})");
    /** 第 59 轮：按用户口径「源码不做限制」，行数不再当截断用，这里只留一道防浏览器卡死的防呆阀。
     *  撞到它必须恒显说破「是本系统的阀，不是库里读不到」，否则用户会以为对象就这么长。 */
    private static final int MAX_SOURCE_LINES = 200_000;
    private static final int MAX_SOURCE_CHARS = 8_000_000;
    private static final int MAX_CANDIDATES = 12;
    private static final int MAX_IDENTIFIERS = 4;
    /** 整行原文照给（第 58 轮截到 400 字，害得【复制源码】贴出去的是截断过的假原文）；
     *  只挡 wrapped 对象那种一行几万字的情况，且截了就在行尾写明。 */
    private static final int MAX_LINE_TEXT = 20_000;
    private final CryptoService crypto;
    private final SqJdbc jdbc;
    public SourceLocatorService(CryptoService crypto, SqJdbc jdbc) {
        this.crypto = crypto;
        this.jdbc = jdbc;
    }
    /** frames 来自驱动回传的栈帧（有就优先用它，那是库自己给的对象路径）。 */
    public Map<String, Object> locate(long envId, String callSql, Collection<String> errorTexts,
                                      Collection<DbExecutorService.Frame> frames) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> texts = new ArrayList<>();
        if (errorTexts != null) for (String t : errorTexts) if (t != null && !t.isBlank()) texts.add(t);
        String joined = String.join("\n", texts);
        List<String> codes = collect(ORA_CODE, joined, m -> m.group(1).toUpperCase(Locale.ROOT));
        List<String> idents = identifiers(joined);
        out.put("codes", codes);
        out.put("identifiers", idents);
        out.put("evidenceTexts", texts.stream().map(t -> t.length() > 400 ? t.substring(0, 400) + "…" : t).toList());
        Located located = objectPathWithSource(frames, callSql, joined);
        String path = located.path;
        out.put("objectPath", path);
        out.put("pathSource", located.source);
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return fail(out, "环境 #" + envId + " 不存在，没查库");
        }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);      // 认库型只有一份实现（含 sqlite 等 typeOf 没管的串）
        out.put("dbType", dbType);
        if (dbUrl == null || dbUrl.isBlank()) return fail(out, "环境未配置 db_url，定位只能停在错误文本这一层");
        if (texts.isEmpty()) return fail(out, "库里没回错误文本（既没异常也没错误码列），没有可定位的线索");
        String name = objectName(path);
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {
            // 字典核对与取源码都走这一个只读连接。原先"认不出对象名"这一档没有连接就直接走本地 JdbcTemplate，
            // 等于把 Oracle 的语句发到 PreFlight 自己的元数据库上——查出来的"查不了"是句谎话，得连回目标库。
            addLineNumbers(out, dbType, joined);
            out.put("diagnosticSql", suggestedSql(dbType, idents));
            if (name == null) {
                out.put("tier", "text-only");
                out.put("tierLabel", "只有错误文本：报不出对象名，取不了源码原文，但字典核对仍然照查");
                out.put("candidates", List.of());
                out.put("dictionary", dictionary(conn, dbType, idents, out));
                return hint(out, "错误文本里没有可辨认的对象名（" + (path == null ? "调用语句也没写出 CALL 的过程名" : "路径不合规")
                        + "）。要么在 SQL 框里用 {call 包名.过程名(?)} 的形式调用，要么等驱动回传调用栈。");
            }
            List<Map<String, Object>> lines = sourceLines(conn, dbType, path, name, out);
            List<Map<String, Object>> cand = candidates(lines, idents, out);
            out.put("candidates", cand);
            out.put("dictionary", dictionary(conn, dbType, idents, out));
            if (cand.isEmpty()) {
                out.put("lineNote", "源码里没匹配到 " + idents + " 这些标识符——错误码是过程自己拼的字符串，"
                        + "报错的那条语句多半在被调用的下层对象里；下面给了字典核对结果和可复制的诊断语句。");
            } else {
                out.put("lineNote", "以上只是按报错文本匹配出的候选行，不是库回传的行号："
                        + "过程把异常吞进 WHEN OTHERS 后自己写了错误码，库就没产生过行号（哪套库都一样）。");
            }
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            out.put("tier", "failed");
            return fail(out, "只读查询失败：" + firstMessage(e)
                    + "（如果是权限不够，用当前账号手工跑一遍上面【可复制的诊断语句】就能确认）");
        }
    }
    // ---------- 库内对象源码（第 58 轮：② 语句框旁的【📖 看这个对象的源码】） ----------
    /** 通用表达式/聚合函数：这些「名字(」是 SQL 自己的，不是库里的对象，别当调用对象摆给用户选。 */
    private static final Set<String> GENERIC_FUNCS = Set.of(
            "COUNT", "SUM", "AVG", "MIN", "MAX", "CAST", "COALESCE", "NVL", "NVL2", "DECODE", "IF", "IFNULL",
            "SUBSTR", "SUBSTRING", "INSTR", "LENGTH", "LEN", "UPPER", "LOWER", "TRIM", "LTRIM", "RTRIM",
            "REPLACE", "CONCAT", "LPAD", "RPAD", "TO_CHAR", "TO_DATE", "TO_NUMBER", "SYSDATE", "SYSTIMESTAMP",
            "CURRENT_DATE", "CURRENT_TIMESTAMP", "GETDATE", "NOW", "DATEADD", "DATEDIFF", "ABS", "ROUND",
            "FLOOR", "CEIL", "CEILING", "MOD", "GREATEST", "LEAST", "NULLIF", "ROWNUM", "ROW_NUMBER",
            "RANK", "DENSE_RANK", "EXTRACT", "CAST_AS", "LISTAGG", "GROUP_CONCAT", "STRING_AGG", "JSON_EXTRACT",
            "XMLTYPE", "DBMS_LOB", "SUBSTRBYTE", "LEN2", "ASCII", "CHR", "UNICODE", "TRANSLATE");
    /** 「标识符( 」形状——CALL_PATH 认不出时才用它兜，通用函数那一档先剔掉。 */
    private static final Pattern CALLABLE = Pattern.compile(
            "(?i)([A-Za-z][\\w$]*(?:\\.[A-Za-z][\\w$]*){0,2})\\s*\\(");
    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\n]*");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
    /**
     * 从语句里认「这条在调用谁」。两档：{@link #CALL_PATH} 那几种调用写法，认不到再按「标识符( 」找；
     * 认不出就返回空，让界面把这一格交回人手填——绝不猜一个名字就往库里发。
     */
    public static List<String> objectNames(String sql) {
        Set<String> out = new LinkedHashSet<>();
        if (sql == null || sql.isBlank()) return List.of();
        String body = BLOCK_COMMENT.matcher(LINE_COMMENT.matcher(sql).replaceAll(" ")).replaceAll(" ");
        Matcher c = CALL_PATH.matcher(body);
        if (c.find()) out.add(c.group(1));
        Matcher f = CALLABLE.matcher(body);
        while (f.find() && out.size() < 8) {
            String name = f.group(1);
            String leaf = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : name;
            if (GENERIC_FUNCS.contains(leaf.toUpperCase(Locale.ROOT))) continue;
            out.add(name);
        }
        return new ArrayList<>(out);
    }
    /**
     * 整份对象源码：只读、连接由 {@link SqlConsoleService#openReadOnly} 开、语句全是写死的 SELECT，不重跑任何过程。
     * 取哪一家的视图复用 {@link #sourceLines} 那张能力表，本方法不再另写一份库名判断。
     *
     * @param path    显式对象名（{@code OWNER.NAME} 或 {@code NAME}）；为空时从 {@code sql} 里认
     * @param sql     ② 语句框里的原文，只在 path 为空时用于认对象名
     * @param hitLine 要标出的行（报错定位带过来的），0 表示不标
     */
    public Map<String, Object> objectSource(long envId, String path, String sql, int hitLine) {
        return objectSource(envId, path, sql, hitLine, false);
    }
    /**
     * 第 66 轮：{@code wantErrors=true} 时即使原文取到了也查一遍 {@code ALL_ERRORS}——
     * CREATE 成功但编译不过的对象在字典里<b>有原文也有错误</b>，只在原文取空时查会把「建成了但有 N 条错」说成「没有错误」。
     * 仍走同一条只读连接、同一份 {@link #compileErrors} 出口，不另写一份。
     */
    public Map<String, Object> objectSource(long envId, String path, String sql, int hitLine, boolean wantErrors) {
        Map<String, Object> out = new LinkedHashMap<>();
        String usedPath = resolveObjectName(path, sql, out);
        if (usedPath == null) return out;
        String name = objectName(usedPath);
        Target t = targetOf(envId, out);
        if (t == null) return out;
        out.put("path", usedPath);
        out.put("owner", ownerOf(usedPath));
        out.put("name", name);
        out.put("hitLine", hitLine > 0 ? hitLine : null);
        try (Connection conn = SqlConsoleService.openReadOnly(t.url(), t.user(), t.pass())) {
            List<Map<String, Object>> lines = sourceLines(conn, t.dbType(), usedPath, name, out);
            if (lines.isEmpty() && out.get("missing") == null) {
                out.put("missing", "库里按 " + usedPath + " 读不到源码原文：可能是当前账号在数据字典里看不到它的 OWNER"
                        + "（能执行 ≠ 字典里可见）、名字对不上（大小写或同义词），或它根本不是一个有源码的对象");
            }
            out.put("lines", lines);
            out.put("lineCount", lines.size());
            // 第 59 轮：行数不再当截断用，「只取了前 N 行」这句由 capNote 在真撞到防呆阀时才写，这里不再另说一份
            // 读不到原文时，"为什么读不到"有两种：看不见字典，和这个对象本身就编译不过。
            // 后者在 ALL_ERRORS 里有铁证，不查就只能含糊地说"可能看不到 OWNER"——所以空手而归时补这一趟（仍走同一条只读连接）。
            // 第 66 轮：wantErrors 显式点名时，原文取到了也要查——「建成了但编不过」的对象两头都有，只按「取空才查」会漏。
            if ("all_source".equals(out.get("tier")) && (lines.isEmpty() || wantErrors)) {
                try {
                    out.put("compileErrors", compileErrors(conn, nameShapes(usedPath, name)));
                } catch (Exception ce) {
                    // 「查不动」和「查了、没有编译错误」是两件事，不能都写成空：实测达梦这个账号就没有 ALL_ERRORS
                    // （库回「无效的表或视图名[ALL_ERRORS]」），只回一句「读不到原文」会把这一档的存在性说成假话。
                    out.put("compileErrorsNote", "编译错误这一档本系统查不动，所以既没说你有、也没说你没有。库在这一步回的话："
                            + firstMessage(ce));
                }
            }
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            out.put("tier", "failed");
            return failSource(out, "只读取源码失败：" + firstMessage(e)
                    + "（权限不够时，用当前账号手工跑一遍数据字典的查询就能确认）");
        }
    }
    // ---------- 参数签名（第 59 轮） ----------
    /**
     * 库里这个过程／函数到底要几位、哪几位是出参。
     *
     * <p>第 59 轮的成因：SQL 台绑定表那两列「方向／出参类型」原先全靠人手，默认全是入参——库里写着
     * {@code rc1 OUT 包.游标类型} 的那一位被当入参绑进去，达梦直接回「ORA-06553: PLS-306: 调用
     * 'HF_100109_PROC' 时参数个数或类型错误」。这个事实库里本来就逐位回得出来（数据字典里的 IN／OUT），
     * 本系统却按「没人说过」处理成入参，等于把「没有声明」读成了「它是入参」。
     *
     * <p>硬约束与取源码同一档：连接由 {@link SqlConsoleService#openReadOnly} 开、语句全是写死的 SELECT、标识符先过白名单、
     * 绝不重跑过程。认不准（多个重载／同名不同包）一律交回人手，不替用户挑一个。
     */
    public Map<String, Object> procParams(long envId, String path, String sql) {
        Map<String, Object> out = new LinkedHashMap<>();
        String usedPath = resolveObjectName(path, sql, out);
        if (usedPath == null) return out;
        String name = objectName(usedPath);
        Target t = targetOf(envId, out);
        if (t == null) return out;
        out.put("path", usedPath);
        out.put("owner", ownerOf(usedPath));
        out.put("name", name);
        try (Connection conn = SqlConsoleService.openReadOnly(t.url(), t.user(), t.pass())) {
            List<Map<String, Object>> ps = paramLines(conn, t.dbType(), usedPath, name, out);
            out.put("params", ps);
            out.put("count", ps.size());
            out.put("outCount", ps.stream().filter(p -> "OUT".equals(p.get("inOut"))
                    || "INOUT".equals(p.get("inOut"))).count());
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            out.put("tier", "failed");
            return failSource(out, "只读参数签名失败：" + firstMessage(e)
                    + "（权限不够时，用当前账号手工跑一遍数据字典的查询就能确认）");
        }
    }
    /** 按库型选那张字典视图（与 {@link #sourceLines} 同一套档位口径），把逐位的名字/方向/类型回出来。 */
    private List<Map<String, Object>> paramLines(Connection conn, String dbType, String path, String name,
                                                 Map<String, Object> out) throws Exception {
        List<Map<String, Object>> rows;
        switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> {
                out.put("tier", "all_arguments");
                out.put("tierLabel", (dbType.equals("oracle") ? "Oracle" : "达梦")
                        + " 的 ALL_ARGUMENTS：逐位回 ARGUMENT_NAME / POSITION / IN_OUT / DATA_TYPE");
                // 同一件事在不同家库里叫不同名字（实测：Oracle 的 DATA_TYPE_OWNER 在这台达梦叫 TYPE_OWNER，
                // 直接写死 Oracle 那份列名，库里回的是「无效的列名」，整条签名一条都读不出来）。
                // 所以先问一次这张视图在当前账号眼里有哪几列，只拼真有的那几列。
                java.util.Set<String> have = dictColumns(conn, "ALL_ARGUMENTS");
                if (have.isEmpty()) {
                    out.put("missing", "读 ALL_ARGUMENTS 之前先查它有哪些列，这一步就没读回来（ALL_TAB_COLUMNS 里"
                            + "这张视图是空的或不可见）——字典视图认不了就不拼语句，不拿一份「大概是这些列」硬发。");
                    return List.of();
                }
                String typeOwnerCol = dictCol(have, "DATA_TYPE_OWNER", "TYPE_OWNER");
                String typeNameCol = dictCol(have, "TYPE_NAME");
                String pkgCol = dictCol(have, "PACKAGE_NAME");
                String objIdCol = dictCol(have, "OBJECT_ID");
                String overCol = dictCol(have, "OVERLOAD");
                // 「参数那一层」在数据字典里叫 DATA_LEVEL，也可能叫 LEVEL；更要紧的是这一档的取值各家不一致：
                // 按 Oracle 文档「参数是 2」写死，这台真库回的是 0，整条签名一条也读不出来。
                // 所以这一列只取回来当证据、不放进 WHERE——到底哪一层是参数表，交给 groupArgs 按眼前这份数据判。
                String levelCol = dictCol(have, "DATA_LEVEL", "LEVEL");
                List<String> missingRequired = new ArrayList<>();
                for (String need : List.of("POSITION", "ARGUMENT_NAME", "IN_OUT", "DATA_TYPE")) {
                    if (!have.contains(need)) missingRequired.add(need);
                }
                if (!missingRequired.isEmpty()) {
                    out.put("missing", "这一家的 ALL_ARGUMENTS 里没有 " + String.join("、", missingRequired)
                            + " 这几列（当前账号看到的列共 " + have.size() + " 个）——方向与位序是从这些列读的，"
                            + "缺哪列就明说缺哪列，不拿一个名字相近的列顶上。");
                    return List.of();
                }
                StringBuilder sel = new StringBuilder("SELECT POSITION, ARGUMENT_NAME, IN_OUT, DATA_TYPE");
                sel.append(levelCol == null ? "" : ", " + levelCol + " AS DATA_LEVEL");
                String ownerCol = dictCol(have, "OWNER");
                sel.append(ownerCol == null ? "" : ", " + ownerCol);
                sel.append(pkgCol == null ? "" : ", " + pkgCol);
                sel.append(objIdCol == null ? "" : ", " + objIdCol);
                sel.append(overCol == null ? "" : ", " + overCol);
                sel.append(typeOwnerCol == null ? "" : ", " + typeOwnerCol + " AS DATA_TYPE_OWNER");
                sel.append(typeNameCol == null ? "" : ", " + typeNameCol);
                sel.append(" FROM ALL_ARGUMENTS WHERE OBJECT_NAME = ?");
                List<String> groupCols = new ArrayList<>();
                for (String g : List.of(ownerCol, pkgCol, objIdCol, overCol)) if (g != null) groupCols.add(g);
                out.put("sigCols", "库里这一家的列名：" + (typeOwnerCol == null ? "没有类型属主那一列" : "类型属主回在 " + typeOwnerCol)
                        + (groupCols.isEmpty() ? "；没有可分组的重载标识列，读出多份时一律交回人手"
                                : "；按 " + String.join(" + ", groupCols) + " 分组")
                        + (levelCol == null ? "；这一家没有「层」那一列，读回来的行全按参数表处理"
                                : "；层那一列回在 " + levelCol + "，取值各家不一样，本系统不预设它是几，"
                                  + "按眼前这份数据里「有位序、有名字」的那一档判哪层是参数表"));
                List<String> tried = new ArrayList<>();
                for (ArgShape s : argShapes(path, name, pkgCol != null)) {
                    // 绑定参数只能与语句里真有的条件一一对应：这一档没带的限定词，语句里也不许有那个占位符
                    boolean byOwner = ownerCol != null && s.owner() != null;
                    boolean byPkg = pkgCol != null && s.pkg() != null;
                    String where = sel + (byOwner ? " AND " + ownerCol + " = ?" : "")
                            + (byPkg ? " AND " + pkgCol + " = ?" : "");
                    String q = where + (groupCols.isEmpty() ? "" : " ORDER BY " + String.join(", ", groupCols))
                            + ", POSITION";
                    List<Object> binds = new ArrayList<>();
                    binds.add(s.name().toUpperCase(Locale.ROOT));
                    if (byOwner) binds.add(s.owner());
                    if (byPkg) binds.add(s.pkg());
                    tried.add(where.substring(where.indexOf("WHERE") + 6) + "（OBJECT_NAME="
                            + s.name().toUpperCase(Locale.ROOT)
                            + (byOwner ? "、" + ownerCol + "=" + s.owner() : "")
                            + (byPkg ? "、" + pkgCol + "=" + s.pkg() : "") + "）");
                    rows = queryRows(conn, q, binds.toArray());
                    if (rows.isEmpty() && !s.name().equals(s.name().toUpperCase(Locale.ROOT))) {
                        binds.set(0, s.name());                    // 建对象时带过引号的小写名
                        rows = queryRows(conn, q, binds.toArray());
                    }
                    if (!rows.isEmpty()) {
                        out.put("argHow", s.how());
                        if (groupCols.isEmpty()) {
                            out.put("missing", "这一家的 ALL_ARGUMENTS 没有 OWNER／PACKAGE_NAME／OBJECT_ID／OVERLOAD "
                                    + "这些分组列，读回来的 " + rows.size() + " 行没法判断是几位参数还是几份重载——不替你猜，请手工核。");
                            return List.of();
                        }
                        return groupArgs(rows, out, String.join("/", groupCols));
                    }
                }
                out.put("missing", "按 " + path + " 在 ALL_ARGUMENTS 里没读到任何参数位——"
                        + "带与不带限定的 " + tried.size() + " 种读法（" + String.join("；", tried) + "）逐档发过，每档都回 0 行。"
                        + "可能是当前账号在数据字典里看不到它的属主（能执行 ≠ 字典里可见）、名字对不上（大小写或同义词），"
                        + "或者它本来就是一个不带参数的过程；用当前账号手工跑一遍这一条 SELECT 就能分清是哪种");
                return List.of();
            }
            case "mysql", "tidb", "gauss-mysql" -> {
                out.put("tier", "parameters");
                out.put("tierLabel", "MySQL 系的 INFORMATION_SCHEMA.PARAMETERS：逐位回 PARAMETER_MODE / DATA_TYPE");
                // PARAMETERS 这张字典里过程名的列叫 SPECIFIC_NAME（ROUTINE_NAME 是 ROUTINES 那张的列）；
                // 实测 env 21 写 ROUTINE_NAME 直接回「Unknown column」。跨 schema 同名时按 schema+名字分组，
                // 多于一份就照旧交回人手，不把两家的位拼成一份。
                rows = queryRows(conn, "SELECT SPECIFIC_SCHEMA AS GRP_SCHEMA, SPECIFIC_NAME AS GRP,"
                        + " ORDINAL_POSITION AS POSITION, PARAMETER_NAME AS ARGUMENT_NAME,"
                        + " PARAMETER_MODE AS IN_OUT, DATA_TYPE"
                        + " FROM INFORMATION_SCHEMA.PARAMETERS WHERE UPPER(SPECIFIC_NAME) = ?"
                        + " ORDER BY SPECIFIC_SCHEMA, SPECIFIC_NAME, ORDINAL_POSITION", name.toUpperCase(Locale.ROOT));
                return groupArgs(rows, out, "GRP_SCHEMA/GRP");
            }
            case "sqlserver" -> {
                out.put("tier", "sys_parameters");
                out.put("tierLabel", "SQL Server 的 sys.parameters：逐位回 is_out / 类型名（这一家没有 INOUT 这一档）");
                rows = queryRows(conn, "SELECT parameter_id AS POSITION, name AS ARGUMENT_NAME,"
                        + " CASE WHEN is_out = 1 THEN 'OUT' ELSE 'IN' END AS IN_OUT,"
                        + " TYPE_NAME(user_type_id) AS DATA_TYPE, object_id AS GRP"
                        + " FROM sys.parameters WHERE object_id = OBJECT_ID(?) ORDER BY parameter_id", path);
                return groupArgs(rows, out, "OBJECT_ID");
            }
            case "opengauss" -> {
                out.put("tier", "pg_proc");
                out.put("tierLabel", "openGauss/PG 的 pg_proc.proargmodes：方向按数组逐位回，类型这一档没拆（见下面说明）");
                rows = queryRows(conn, "SELECT n.nspname AS GRP, p.oid AS OBJECT_ID,"
                        + " p.proargmodes::text AS MODES, p.proargnames::text AS NAMES, p.proargtypes::text AS TYPES"
                        + " FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                        + " WHERE p.proname = ? OR lower(p.proname) = ?", name, name.toLowerCase(Locale.ROOT));
                return pgParams(rows, out);
            }
            default -> {
                out.put("tier", "unsupported");
                out.put("tierLabel", "认不出的库类型，读不了参数签名");
                out.put("missing", "这一档缺的是能力不是权限：当前只接 Oracle/达梦/MySQL/TiDB/GaussDB(for MySQL)/SQL Server/openGauss-PG");
                return List.of();
            }
        }
    }
    /**
     * 一张字典结果集里可能混着好几份同名对象（重载、跨包、跨 schema）。位序对不上就全错，
     * 所以多于一份时一律交回人手：本方法回空列表，并把「有几份、各位数」写进 out。
     */
    private List<Map<String, Object>> groupArgs(List<Map<String, Object>> rows, Map<String, Object> out, String by) {
        if (rows.isEmpty()) return List.of();
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            StringBuilder k = new StringBuilder();
            for (String col : by.split("/")) {
                Object v = col.contains(".") ? r.get(col.substring(col.lastIndexOf('.') + 1)) : r.get(col);
                k.append(v == null ? "·" : String.valueOf(v)).append("/");
            }
            groups.computeIfAbsent(k.toString(), x -> new ArrayList<>()).add(r);
        }
        if (groups.size() > 1) {
            out.put("ambiguous", groups.size());
            out.put("candidatesGroups", groups.keySet().stream().map(k -> k.replaceAll("/+$", ""))
                    .toList());
            out.put("missing", "库里这个名字下读出 " + groups.size() + " 份参数表（按 " + by
                    + " 分组：可能是重载，也可能是不同包/schema 下的同名对象）。位序一错就全错，"
                    + "所以本系统不替你挑：把对象名手填成 OWNER.PACKAGE.过程名 再读一次。");
            return List.of();
        }
        List<Map<String, Object>> own = ownArgs(groups.values().iterator().next(), out);
        List<Map<String, Object>> ps = new ArrayList<>();
        for (Map<String, Object> r : own) {
            String rawType = str(r.get("DATA_TYPE"));
            String inOut = normDir(str(r.get("IN_OUT")));
            String jdbc = toJdbcType(rawType);
            Map<String, Object> p = new LinkedHashMap<>();
            int pos = num(r.get("POSITION"));
            p.put("slot", pos > 0 ? pos : ps.size() + 1);
            p.put("name", str(r.get("ARGUMENT_NAME")));
            p.put("inOut", inOut);
            p.put("dbType", rawType);
            p.put("typeOwner", str(r.get("DATA_TYPE_OWNER")));
            p.put("jdbcType", jdbc);
            if (jdbc == null && !"IN".equals(inOut)) {
                p.put("typeNote", "库里这一位的类型是 " + (rawType.isEmpty() ? "（字典没回类型名）" : rawType)
                        + "，不在本系统认得的出参类型清单里——方向照库里说，类型不替你填");
            }
            ps.add(p);
        }
        return ps;
    }
    /**
     * 从一份字典结果里挑出「这个对象自己的那串参数」，把混进来的两类行剔掉。
     *
     * <p>第 59 轮的成因：原先写死 {@code DATA_LEVEL = 2}（照 Oracle 文档「参数在第二层」），这台真库回的是
     * 0，一条参数也读不出来，界面上就成了「库里没这过程的参数」——把「我们的常量不对」说成了「库里没有」。
     * 层的取值既然各家、各版本都不一样，就不预设它是几：以眼前这份数据为准，取「有位序（POSITION ≥ 1）、
     * 有参数名」那些行所在的最浅一层，那才是参数表；更深一层是复合类型（记录／集合）的内部字段，
     * 不是调用时要绑的位。
     *
     * <p>另一类要剔的是 POSITION = 0：函数返回值在字典里也占一行、且没有名字，它不是调用方要传的位
     * （{@code {? = call f(...)}} 的返回值由 JDBC 注册，不占绑定下标）。剔掉它，绑定表才不多数位。
     *
     * <p>这一家没回「层」那一列时不改数据、只说明；判不出来时把可能都写明白，不替用户猜一个。
     */
    private List<Map<String, Object>> ownArgs(List<Map<String, Object>> rows, Map<String, Object> out) {
        boolean hasLevel = rows.stream().anyMatch(r -> r.containsKey("DATA_LEVEL"));
        List<Map<String, Object>> named = rows.stream()
                .filter(r -> num(r.get("POSITION")) >= 1)
                .filter(r -> !str(r.get("ARGUMENT_NAME")).isEmpty())
                .toList();
        // 函数返回值在字典里也占一行，但各家写法不同：Oracle 这一行没有参数名，达梦实测回的是 ARGUMENT_NAME='RET'。
        // 共同的判据是「POSITION<=0 且有类型」——参数位从 1 起，0 号位只能是返回值，不能按「名字为空」去认。
        List<Map<String, Object>> returns = rows.stream()
                .filter(r -> num(r.get("POSITION")) <= 0 && !str(r.get("DATA_TYPE")).isEmpty())
                .toList();
        if (!returns.isEmpty()) {
            String rawRet = str(returns.get(0).get("DATA_TYPE"));
            String retName = str(returns.get(0).get("ARGUMENT_NAME"));
            String retTypeOwner = str(returns.get(0).get("DATA_TYPE_OWNER"));
            String retTypeName = str(returns.get(0).get("TYPE_NAME"));
            // 集合类型（嵌套表 / VARRAY）在字典里 DATA_TYPE 就回 TABLE / VARRAY，真实类型名在 TYPE_NAME。
            // JDBC 的标量出参清单里没有这一类：{? = call f(...)} 想把集合赋给标量绑定，实测 Oracle 回
            // PLS-00382 expression is of wrong type。这里显式标出来，执行一路改走表函数 select * from table(...)。
            boolean collRet = "TABLE".equalsIgnoreCase(rawRet) || "VARRAY".equalsIgnoreCase(rawRet);
            out.put("isFunction", true);
            out.put("returnType", rawRet);
            out.put("returnTypeOwner", retTypeOwner);
            out.put("returnTypeName", retTypeName);
            out.put("returnIsCollection", collRet);
            out.put("returnJdbcType", toJdbcType(rawRet));
            StringBuilder retLabel = new StringBuilder(rawRet);
            if (!retTypeName.isEmpty()) {
                retLabel.append("（").append(retTypeOwner.isEmpty() ? "" : retTypeOwner + ".")
                        .append(retTypeName).append("）");
            }
            out.put("returnNote", "剔掉了 " + returns.size() + " 行 POSITION=0 的返回值"
                    + (retName.isEmpty() ? "（字典这一行没有名字）" : "（字典这一行叫 " + retName + "）")
                    + "：JDBC 里由「返回值」注册，不占调用位的下标，所以没算进参数表；"
                    + "返回值类型＝" + (rawRet.isEmpty() ? "（字典没回）" : retLabel)
                    + (collRet ? "，这是集合类型，不是 JDBC 标量——按标量调用定义不了它" : ""));
        }
        if (!hasLevel) {
            out.put("levelHow", "这一家的字典没回「层」那一列，读回来的行全按参数表处理"
                    + (!returns.isEmpty() ? "（只剔了 POSITION=0 的返回值行）" : ""));
            return named;
        }
        int shallowest = named.stream().map(r -> num(r.get("DATA_LEVEL"))).mapToInt(Integer::intValue).min().orElse(0);
        List<Map<String, Object>> own = named.stream()
                .filter(r -> num(r.get("DATA_LEVEL")) == shallowest).toList();
        int dropped = named.size() - own.size();
        out.put("levelHow", "参数表取的是层值 " + shallowest + " 那一档——这是按眼前这份数据判出来的最浅一层，"
                + "不是照文档写死的 2；同组里更深 " + dropped + " 行是复合类型的内部字段，不占调用位"
                + (dropped == 0 ? "（这个对象的参数都是标量或游标，本来就没有更深一层）" : ""));
        return own;
    }
    /** openGauss 那一档：方向从 proargmodes 数组拆，类型只有 oid 矢量，拆不准就不拆（本轮无真库实测）。 */
    private List<Map<String, Object>> pgParams(List<Map<String, Object>> rows, Map<String, Object> out) {
        if (rows.isEmpty()) {
            out.put("missing", "pg_proc 里按这个名字没读到过程（名字大小写、schema 或同义词都可能差一层）");
            return List.of();
        }
        if (rows.size() > 1) {
            out.put("ambiguous", rows.size());
            out.put("missing", "pg_proc 里这个名字下有 " + rows.size() + " 份（重载或跨 schema 同名）："
                    + "位序一错就全错，本系统不替你挑，把对象名手填成 schema.过程名 再读一次");
            return List.of();
        }
        Map<String, Object> r = rows.get(0);
        List<String> modes = pgArray(str(r.get("MODES")));
        List<String> names = pgArray(str(r.get("NAMES")));
        if (modes.isEmpty()) {
            out.put("missing", "这一家在 pg_proc.proargmodes 里没回方向（库里回的是：" + str(r.get("MODES"))
                    + "）——方向不替你猜，全部按入参摆，要测出参请手工选方向");
            return List.of();
        }
        List<Map<String, Object>> ps = new ArrayList<>();
        for (int i = 0; i < modes.size(); i++) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("slot", i + 1);
            p.put("name", i < names.size() ? names.get(i) : "");
            p.put("inOut", normDir(modes.get(i)));
            p.put("dbType", "");
            p.put("jdbcType", null);
            p.put("typeNote", "这一家的类型没从 pg_proc 拆出来（本轮没有这一家的真库可实测）：方向按 proargmodes 认，类型请手填");
            ps.add(p);
        }
        return ps;
    }
    private static List<String> pgArray(String s) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty()) return List.of();
        if (t.startsWith("{") && t.endsWith("}")) t = t.substring(1, t.length() - 1);
        if (t.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String x : t.split(",")) out.add(x.replace("\"", "").trim());
        return out;
    }
    /** 各家回的方向用词不一样（IN / OUT / IN OUT / INOUT / 1 / 0），收成三档；认不出的回空，界面就不替你填。 */
    private static String normDir(String raw) {
        String t = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (t.isEmpty()) return "";
        if (t.equals("1")) return "OUT";
        if (t.equals("0") || t.equals("I") || t.equals("IN")) return "IN";
        if (t.equals("B") || t.contains("INOUT") || (t.contains("IN") && t.contains("OUT"))) return "INOUT";
        if (t.equals("O") || t.contains("OUT")) return "OUT";
        return "";
    }
    /**
     * 库里回的类型名 → 执行层认得的那份 jdbcType 名（清单的唯一出口在 {@link DbExecutorService#OUT_TYPE_NAMES}）。
     * 认不出的回 null：界面那一格就灰着不替你填，也绝不把一个"看着相近"的名字当成它。
     */
    private static String toJdbcType(String rawType) {
        String t = rawType == null ? "" : rawType.trim().toUpperCase(Locale.ROOT);
        if (t.isEmpty()) return null;
        String u = t.replace("_", "").replace(" ", "");
        if (u.contains("CURSOR") || u.startsWith("REF") || u.endsWith("RCUR") || u.endsWith("REFCUR")) return "CURSOR";
        switch (u) {
            case "VARCHAR", "VARCHAR2", "CHARACTERVARYING", "CHAR", "NCHAR", "BPCHAR", "CHARACTER",
                 "NVARCHAR", "NVARCHAR2" -> {
                if (u.startsWith("NVARCHAR")) return "NVARCHAR";
                if (u.equals("CHAR") || u.equals("NCHAR") || u.equals("CHARACTER") || u.equals("BPCHAR")) return "CHAR";
                return "VARCHAR";
            }
            case "CLOB", "NCLOB", "TEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "JSON", "XML" -> { return "CLOB"; }
            case "NUMBER", "DECIMAL", "NUMERIC", "MONEY", "SMALLMONEY" -> { return "DECIMAL"; }
            case "INT", "INTEGER", "INT4", "MEDIUMINT", "YEAR" -> { return "INTEGER"; }
            case "BIGINT", "INT8" -> { return "BIGINT"; }
            case "SMALLINT", "INT2", "TINYINT" -> { return "SMALLINT"; }
            case "FLOAT", "BINARYFLOAT", "REAL", "FLOAT4" -> { return "FLOAT"; }
            case "DOUBLE", "BINARYDOUBLE", "DOUBLEPRECISION", "FLOAT8" -> { return "DOUBLE"; }
            case "DATE" -> { return "DATE"; }
            case "TIME" -> { return "TIME"; }
            case "DATETIME", "TIMESTAMP", "TIMESTAMPTZ", "SMALLDATETIME" -> { return "TIMESTAMP"; }
            case "BOOLEAN", "BOOL", "BIT" -> { return "BOOLEAN"; }
            case "RAW", "BLOB", "TINYBLOB", "MEDIUMBLOB", "LONGBLOB", "BINARY", "VARBINARY", "BYTEA", "IMAGE" -> { return "BLOB"; }
            default -> { return null; }
        }
    }
    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }
    private static int num(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o).trim()); } catch (Exception e) { return 0; }
    }
    /** 按列标签取成 Map（列标签在四家字典视图里都按 SELECT 里写的别名回，所以取值只认大写标签）。 */
    private List<Map<String, Object>> queryRows(Connection conn, String sql, Object... args) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setFetchSize(200);
            int n = 0;
            for (Object a : args) {
                if (a == null) continue;                       // WHERE 那一段是拼出来的：null 表示这一档不带这个条件
                n++;
                ps.setObject(n, a);
            }
            try (ResultSet rs = ps.executeQuery()) {
                java.sql.ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                while (rs.next() && rows.size() < 500) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        Object v = rs.getObject(i);
                        m.put(md.getColumnLabel(i).toUpperCase(Locale.ROOT), v);
                    }
                    rows.add(m);
                }
            }
        }
        return rows;
    }
    /**
     * 这张字典视图在当前账号眼里到底有哪几列（第 59 轮：拼只读字典语句前先问一次，别拿一份写死的列名清单
     * 去撞不同家的叫法）。读不回来回空集——空集表示「这一档认不出」，调用方要说破，绝不照旧硬发。
     */
    private Set<String> dictColumns(Connection conn, String view) {
        try {
            Set<String> have = new LinkedHashSet<>();
            for (Map<String, Object> r : queryRows(conn,
                    "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE TABLE_NAME = ?", view)) {
                String c = str(r.get("COLUMN_NAME")).toUpperCase(Locale.ROOT);
                if (!c.isEmpty()) have.add(c);
            }
            return have;
        } catch (Exception e) {
            return Set.of();
        }
    }
    /** 同一个事实在这家库里叫哪个名字：按候选顺序取第一个真有的，一个都没有回 null（不拿名字相近的列顶上）。 */
    private static String dictCol(Set<String> have, String... names) {
        for (String n : names) {
            if (have.contains(n)) return n;
        }
        return null;
    }
    /**
     * 从「手填的对象名」或「语句里认出的名字」定下这次要查哪个对象；定不下来时已经把原因写进 {@code out}。
     * 第 59 轮抽出来给取源码与读参数签名共用——同一件事两个出口，迟早各说各话。
     */
    private String resolveObjectName(String path, String sql, Map<String, Object> out) {
        List<String> names = objectNames(sql);
        String usedPath = path == null || path.isBlank() ? (names.size() == 1 ? names.get(0) : null) : path.trim();
        out.put("candidates", names);
        if (usedPath == null) {
            out.put("ok", false);
            out.put("error", names.isEmpty()
                    ? "这条语句里认不出调用对象（只认 {call 名(…)}、CALL 名(…)、EXEC 名 这几种写法，"
                        + "以及不在通用函数清单里的「名字(」）。把对象名手填进上面那一格再查。"
                    : "这条语句里认出 " + names.size() + " 个「名字(」形式：先点一下要看哪一个（不点就不向库发任何查询）。");
            return null;
        }
        if (objectName(usedPath) == null) {
            out.put("ok", false);
            out.put("error", "对象名不合规格（只接受 NAME 或 OWNER.NAME[.子程序]，中间那个点不算字符），未查询：" + usedPath);
            return null;
        }
        return usedPath;
    }
    /** 这条数据源连谁、什么库型、能不能查——取源码与读签名共用这一个出口。回 null 表示原因已写进 out。 */
    private Target targetOf(long envId, Map<String, Object> out) {
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            failSource(out, "环境 #" + envId + " 不存在，没查库");
            return null;
        }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        if (dbUrl == null || dbUrl.isBlank()) {
            failSource(out, "这条数据源没配 db_url：要向库里补发一条只读查询，没连谁的地址就什么都取不了");
            return null;
        }
        return new Target(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")), dbType);
    }
    private record Target(String url, String user, String pass, String dbType) { }
    // ---------- 线索解析 ----------
    /**
     * 报错行前后各两行那一档（结果区【🔍 取这一行的源码】）。
     *
     * <p>第 58 轮从 {@code DbExecutorService} 搬过来，改为复用 {@link #objectSource} 的同一条取数。原来它自己写了
     * 一条 {@code AND LINE BETWEEN ? AND ?}，而实测达梦的 {@code ALL_SOURCE} 把整段原文挤在一行里、LINE 列回空：
     * BETWEEN 对空值永远不命中，所以「取这一行」这一档在达梦上从来没通过过——同一个对象用 {@link #objectSource}
     * 取得到、用这一档取不到，两份实现各按各的假设写死，就是所谓的「一套事实两个出口」。
     */
    public Map<String, Object> sourceWindow(long envId, String path, int line) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (line < 1 || line > 1_000_000) {
            return failSource(out, "行号超出范围（要库里给的那一行，从 1 开始），没向库发任何东西");
        }
        Map<String, Object> got = objectSource(envId, path, null, 0);
        out.put("dbType", got.get("dbType"));
        out.put("owner", got.get("owner"));
        out.put("name", got.get("name"));
        out.put("tier", got.get("tier"));
        out.put("lineHow", got.get("lineHow"));
        out.put("nameHow", got.get("nameHow"));
        out.put("line", line);
        if (got.get("missing") != null) out.put("missing", got.get("missing"));
        if (!Boolean.TRUE.equals(got.get("ok"))) {
            out.put("lines", List.of());
            out.put("compileErrors", List.of());
            return failSource(out, String.valueOf(got.getOrDefault("error", "取不到这个对象的源码")));
        }
        List<Map<String, Object>> win = new ArrayList<>();
        for (Map<String, Object> l : (List<Map<String, Object>>) got.getOrDefault("lines", List.of())) {
            Object no = l.get("line");
            if (!(no instanceof Number n) || Math.abs(n.intValue() - line) > 2) continue;
            Map<String, Object> m = new LinkedHashMap<>(l);
            m.put("hit", n.intValue() == line);
            win.add(m);
            if (win.size() >= 60) break;
        }
        List<Map<String, Object>> errs = (List<Map<String, Object>>) got.getOrDefault("compileErrors", List.of());
        out.put("lines", win);
        out.put("compileErrors", errs);
        if (got.get("compileErrorsNote") != null) out.put("compileErrorsNote", got.get("compileErrorsNote"));
        out.put("note", win.isEmpty()
                ? (errs.isEmpty()
                    ? "库里按 " + path + " 取到 " + got.getOrDefault("lineCount", 0) + " 行原文，但第 " + line
                        + " 行不在里面——多半是行号口径不同（见上面「行号是谁数的」），或对象已经改过"
                    : "取不到源码原文，但字典里有 " + errs.size() + " 条编译错误：这个对象本身就编译不过，先修它")
                : null);
        out.put("ok", true);
        return out;
    }
    /** 这个对象自身的编译错误（ALL_ERRORS）：只在同一条只读连接上、原文取空时才查。名字按 {@link #nameShapes} 的读法逐档试。 */
    private List<Map<String, Object>> compileErrors(Connection conn, List<NameShape> shapes) throws Exception {
        List<Map<String, Object>> errs = new ArrayList<>();
        for (NameShape s : shapes) {
            String sql = "SELECT LINE, POSITION, ATTRIBUTE, TEXT FROM ALL_ERRORS WHERE NAME = ?"
                    + (s.owner() == null ? "" : " AND OWNER = ?") + " ORDER BY SEQUENCE";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, s.name().toUpperCase(Locale.ROOT));
                if (s.owner() != null) ps.setString(2, s.owner());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && errs.size() < 30) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("line", rs.getInt(1));
                        m.put("position", rs.getInt(2));
                        m.put("attribute", rs.getString(3));
                        m.put("text", rs.getString(4));
                        errs.add(m);
                    }
                }
            }
            if (!errs.isEmpty()) break;
        }
        return errs;
    }
    /** 编译错误读回来的一份：{@code errors} 恒给（查不动时是空表，绝不当成「没有错」），{@code note} 只在查不动时写库的原话。 */
    public record CompileErrors(List<Map<String, Object>> errors, String note) { }
    /**
     * 第 84 轮：⟳ 重新编译没通过时，把库里记的编译错误原样带回来给界面。
     * 名字怎么落到 NAME／OWNER 仍走 {@link #nameShapes}、语句仍是 {@link #compileErrors} 那一条没换——
     * 不另写一份 ALL_ERRORS 的读法。调用方给的是重新编译那条连接，这里只发 SELECT，不写任何东西。
     * 「这一家没有 ALL_ERRORS」（实测达梦这个账号就是）与「这个对象没有错误行」不能都说成 0 条：
     * 前者把库的原话放进 note，界面照实转述。
     */
    public CompileErrors compileErrorsFor(Connection conn, String owner, String name) {
        String nm = name == null ? "" : name.trim();
        String ow = owner == null ? "" : owner.trim();
        if (nm.isEmpty()) return new CompileErrors(List.of(), "没有对象名，没向字典查编译错误");
        String path = ow.isEmpty() ? nm : ow + "." + nm;
        try {
            return new CompileErrors(compileErrors(conn, nameShapes(path, nm)), null);
        } catch (Exception e) {
            return new CompileErrors(List.of(), "编译错误这一档本系统查不动，所以既没说你有、也没说你没有。库在这一步回的话："
                    + firstMessage(e));
        }
    }
    private List<String> identifiers(String text) {
        Set<String> out = new LinkedHashSet<>();
        Matcher q = QUOTED.matcher(text);
        while (q.find()) out.add(q.group(1));
        Matcher s = SINGLE_QUOTED.matcher(text);
        while (s.find()) out.add(s.group(1));
        Matcher b = BRACKETED.matcher(text);
        while (b.find()) out.add(b.group(1));
        List<String> filtered = new ArrayList<>();
        for (String t : out) {
            if (t.indexOf('.') >= 0) continue;               // 带点的是对象/表路径，另说
            if (!IDENT.matcher(t).matches()) continue;
            if (isNoise(t)) continue;
            filtered.add(t);
            if (filtered.size() >= MAX_IDENTIFIERS) break;
        }
        return filtered;
    }
    /** 错误文本里常见但不是"找不到的列"的词：ORA-00904: "AVC" 里的 ORA/标识符关键字等 */
    private boolean isNoise(String t) {
        String u = t.toUpperCase(Locale.ROOT);
        return Set.of("ORA", "SQL", "SQLCODE", "ERRORCODE", "ERRORMSG", "ERRMSG", "SELECT", "FROM", "WHERE",
                "NULL", "TRUE", "FALSE", "IDENTIFIER", "COLUMN", "PROCEDURE", "FUNCTION", "UNKNOWN",
                "COLUMNS", "EXIST", "NOT", "DOES", "INVALID").contains(u);
    }
    /**
     * 路径来自哪一档要说死，不能统话说成「驱动回传的调用栈」：
     * 第五十八轮起 frames 里还可能有「本次这条语句的第 N 行」这种 statement 档，它没有对象路径，
     * 真用了它就只能算后面的兜底，说成调用栈是句谎话。
     */
    private Located objectPathWithSource(Collection<DbExecutorService.Frame> frames, String callSql, String text) {
        if (frames != null) for (var f : frames) {
            if (f != null && f.path() != null && !f.path().isBlank()) return new Located(f.path(), "驱动回传的调用栈");
        }
        if (callSql != null) {
            Matcher m = CALL_PATH.matcher(callSql);
            if (m.find()) return new Located(m.group(1), "调用语句里的对象名");
        }
        Matcher m = Pattern.compile("(?i)\\b(?:in\\s+|at\\s+)([A-Za-z][\\w$]{1,63}\\.[A-Za-z][\\w$]{1,63})").matcher(text);
        return m.find() ? new Located(m.group(1), "错误文本里写出的对象名") : new Located(null, null);
    }
    /** 对象路径 + 它是从哪一档认出来的（界面上一句「路径来源」要有据可依）。 */
    private static final class Located {
        final String path;
        final String source;
        Located(String path, String source) { this.path = path; this.source = source; }
    }
    /** 路径末段当对象名；三段时首段当 owner。两段则 owner 留空（包名.过程名里到底哪一段是 NAME，交给查询用 IN 兜住）。 */
    private String objectName(String path) {
        if (path == null) return null;
        String p = path.replaceAll("[();]+$", "");
        if (!IDENT.matcher(p.replace(".", "")).matches()) return null;
        String[] parts = p.split("\\.");
        return parts[parts.length - 1];
    }
    private String ownerOf(String path) {
        if (path == null) return null;
        String[] parts = path.split("\\.");
        return parts.length >= 3 ? parts[0] : null;
    }
    /** 数据字典的一个名字读法：NAME 列查什么、要不要带 OWNER、这一档是怎么读出来的（要说给人看）。 */
    private record NameShape(String name, String owner, String how) { }
    /**
     * 路径怎么落到数据字典的 NAME／OWNER 列，一个点的路径有两种读法，两种都得试：
     * {@code 属主.对象名}（NAME=后段、OWNER=前段）与 {@code 包名.子程序}（ALL_SOURCE 的 NAME 记的是包名，
     * 子程序的原文在包体里，NAME=前段、不按 OWNER 过滤）。第三种 {@code 属主.包名.子程序} 才是唯一无歧义的。
     * 排序把「按属主过滤」放在前面——那是旧实现就有的能力，改成多档试取时不能把它收走。
     * 取到哪一档就把读法写进 nameHow，界面恒显。
     */
    private List<NameShape> nameShapes(String path, String name) {
        String p = path == null ? "" : path.replaceAll("[();]+$", "");
        String[] parts = p.split("\\.");
        if (parts.length <= 1) {
            return List.of(new NameShape(name, null,
                    "路径里只有一个名字，按 NAME=" + name + " 取（不带属主过滤，取到的是当前账号在数据字典里能看到的那一份）"));
        }
        if (parts.length == 2) {
            return List.of(
                    new NameShape(parts[1], parts[0].toUpperCase(Locale.ROOT),
                            "按「属主.对象名」取：OWNER=" + parts[0] + "、NAME=" + parts[1]),
                    new NameShape(parts[0], null,
                            "按「包名.子程序」取：" + parts[1] + " 是包里的子程序，字典的 NAME 列记的是包名 " + parts[0]
                                    + "，所以取到的是整份包体（子程序的原文就在里面）"));
        }
        return List.of(new NameShape(parts[1], parts[0].toUpperCase(Locale.ROOT),
                "按「属主.包名.子程序」取：OWNER=" + parts[0] + "、NAME=" + parts[1]
                        + "（" + parts[2] + " 是包里的子程序，原文在包体中）"));
    }
    /**
     * 参数签名走的是 ALL_ARGUMENTS，这张表里「包里的子程序」记成 OBJECT_NAME=子程序名、PACKAGE_NAME=包名，
     * 与 ALL_SOURCE（NAME 记包名）不是同一套读法。直接把 {@link #nameShapes} 那三档套过来，第一档会把
     * 包名当 schema 绑进 OWNER=，回 0 行，界面就成了「库里没有这个过程的参数」——把「我们的读法不对」
     * 说成了「库里没有」。所以这里按这张表自己的形状列档，且每档都试：属主.对象名 → 包名.子程序 →
     * 只按对象名（不带限定，交给分组去判重，跨属主同名会成多份、照旧交回人手）。
     * 这一家没有 PACKAGE_NAME 那一列时，中间那档发不出（没列可拼），跳过它。
     */
    private List<ArgShape> argShapes(String path, String name, boolean hasPkgCol) {
        String p = path == null ? "" : path.replaceAll("[();]+$", "");
        String[] parts = p.split("\\.");
        if (parts.length <= 1) {
            return List.of(new ArgShape(name, null, null,
                    "路径里只有一个名字：只按 OBJECT_NAME=" + name + " 取（不带属主／包名限定）"));
        }
        List<ArgShape> shapes = new ArrayList<>();
        shapes.add(new ArgShape(parts[1], parts[0].toUpperCase(Locale.ROOT), null,
                "按「属主.对象名」取：OWNER=" + parts[0] + "、OBJECT_NAME=" + parts[1]));
        if (hasPkgCol) {
            shapes.add(new ArgShape(parts[1], null, parts[0].toUpperCase(Locale.ROOT),
                    "按「包名.子程序」取：PACKAGE_NAME=" + parts[0] + "、OBJECT_NAME=" + parts[1]
                            + "（这一个点在 Oracle／达梦里既可能是属主分隔、也可能是包分隔，两种读法都得试，先试到的那份为准）"));
        }
        shapes.add(new ArgShape(parts[parts.length - 1], null, null,
                "不限定属主与包：只按 OBJECT_NAME=" + parts[parts.length - 1] + " 取，取到几份交给分组判"));
        if (parts.length >= 3) {
            shapes.add(0, new ArgShape(parts[2], parts[0].toUpperCase(Locale.ROOT), parts[1].toUpperCase(Locale.ROOT),
                    "按「属主.包名.子程序」取：OWNER=" + parts[0] + "、PACKAGE_NAME=" + parts[1]
                            + "、OBJECT_NAME=" + parts[2] + "（三段是唯一无歧义的写法，优先它）"));
        }
        return shapes;
    }
    private record ArgShape(String name, String owner, String pkg, String how) { }
    // ---------- 源码档位 ----------
    /** 按库能力自动选档，并把档位与"这一档能拿到什么"写进结果，界面原样转述。 */
    private List<Map<String, Object>> sourceLines(Connection conn, String dbType, String path, String name,
                                                  Map<String, Object> out) throws Exception {
        switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> {
                out.put("tier", "all_source");
                out.put("tierLabel", (dbType.equals("oracle") ? "Oracle" : "达梦")
                        + " 的 ALL_SOURCE：能取到包体/过程的原文行");
                // NAME = ? 走等值，别套 UPPER()——ALL_SOURCE 上是普通列，函数包住就用不上索引，大库上一发就是几分钟。
                // 带上 TYPE：包规范与包体是两份各自从 1 开始的行号，只给行号不告诉是哪一份，弹框里的「报错那一行」就说不清。
                // 这一档不按 TYPE 过滤。曾经写死过一张 TYPE 白名单，那是按 Oracle 的用词编的（PROCEDURE/FUNCTION/TRIGGER/TYPE），
                // 达梦字典里回的是 PROC / TRIG / CLASS：白名单一发，库里的过程和函数全被筛没，界面只会说「读不到源码」——
                // 那是句谎话。ALL_SOURCE 里本来就只有「有源码的对象」，不需要再挑一遍类型。
                // 带 OWNER 列：路径里那一段到底是属主还是包名，以库里回的数据为准（见 nameShapes）。
                List<NameShape> shapes = nameShapes(path, name);
                List<Map<String, Object>> got = List.of();
                for (NameShape s : shapes) {
                    String sql = "SELECT LINE, TEXT, TYPE, OWNER FROM ALL_SOURCE WHERE NAME = ?"
                            + (s.owner() == null ? "" : " AND OWNER = ?") + " ORDER BY TYPE, LINE";
                    String upper = s.name().toUpperCase(Locale.ROOT);
                    got = queryLines(conn, sql, upper, s.owner(), out);
                    if (got.isEmpty() && !upper.equals(s.name())) {
                        got = queryLines(conn, sql, s.name(), s.owner(), out);  // 建对象时带过引号的小写名，只有上一档空手才再发一条
                    }
                    if (!got.isEmpty()) {
                        out.put("nameHow", s.how());   // 按哪种读法取到的，界面恒显——两种读法取到的原文不是同一份
                        out.put("name", s.name());     // 字典里真正命中的那一列 NAME（包名读法下它不是路径末段）
                        return got;
                    }
                }
                StringBuilder tried = new StringBuilder();
                for (NameShape s : shapes) {
                    if (tried.length() > 0) tried.append("、");
                    tried.append(s.owner() == null ? "NAME=" + s.name() : "NAME=" + s.name() + " 且 OWNER=" + s.owner());
                }
                out.put("missing", "按 " + path + " 在 ALL_SOURCE 里试过 " + shapes.size() + " 种名字读法（"
                        + tried + "）都没取到原文——可能是当前账号在数据字典里看不到它的 OWNER（能执行 ≠ 字典里可见）、"
                        + "名字对不上（大小写或同义词），或它根本不是一个有源码的对象");
                return got;
            }
            case "mysql", "tidb", "gauss-mysql" -> {
                out.put("tier", "routines");
                out.put("tierLabel", "MySQL 系的 INFORMATION_SCHEMA.ROUTINES：整段过程体一列文本，按换行拆行号");
                return splitByNewline(queryText(conn,
                        "SELECT ROUTINE_DEFINITION FROM INFORMATION_SCHEMA.ROUTINES"
                                + " WHERE UPPER(ROUTINE_NAME) = ? AND ROUTINE_DEFINITION IS NOT NULL",
                        name.toUpperCase(Locale.ROOT), null), out);
            }
            case "sqlserver" -> {
                out.put("tier", "routines");
                out.put("tierLabel", "SQL Server 的 INFORMATION_SCHEMA.ROUTINES（该视图上新版本标记为弃用，能读到就用，读不到以库回传行号为准）");
                return splitByNewline(queryText(conn,
                        "SELECT ROUTINE_DEFINITION FROM INFORMATION_SCHEMA.ROUTINES"
                                + " WHERE UPPER(ROUTINE_NAME) = ? AND ROUTINE_DEFINITION IS NOT NULL",
                        name.toUpperCase(Locale.ROOT), null), out);
            }
            case "opengauss" -> {
                out.put("tier", "pg_proc");
                out.put("tierLabel", "openGauss/PG 的 pg_proc.prosrc：过程体原文，按换行拆行号");
                return splitByNewline(queryText(conn,
                        "SELECT p.prosrc FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                                + " WHERE p.proname = ? OR lower(p.proname) = ?", name, name.toLowerCase(Locale.ROOT)), out);
            }
            default -> {
                out.put("tier", "unsupported");
                out.put("tierLabel", "认不出的库类型，取不了库内源码");
                out.put("missing", "这一档缺的是能力不是权限：当前只接 Oracle/达梦/MySQL/TiDB/GaussDB(for MySQL)/SQL Server/openGauss-PG");
                return List.of();
            }
        }
    }
    /** 库回传的行号（SQL Server 的报错自带）——有它就单列出来，和候选行严格分开。 */
    private void addLineNumbers(Map<String, Object> out, String dbType, String text) {
        Matcher m = MSSQL_AT.matcher(text);
        List<Map<String, Object>> driver = new ArrayList<>();
        while (m.find() && driver.size() < 5) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("path", m.group(1));
            d.put("line", Integer.parseInt(m.group(2)));
            driver.add(d);
        }
        if (dbType != null && List.of("oracle", "dm").contains(dbType)) {
            Matcher o = Pattern.compile("(?i)\\b(?:package|procedure|function)\\s+([\\w$.]+)\\s+.*?line\\s+(\\d{1,7})")
                    .matcher(text);
            while (o.find() && driver.size() < 5) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("path", o.group(1));
                d.put("line", Integer.parseInt(o.group(2)));
                driver.add(d);
            }
        }
        out.put("driverLines", driver);
    }
    /** 一行的原文能长到几千字符（Oracle 的 wrapped 包体整行就是一大块密文），只截显示、并明说截了多少，
     *  绝不把截断后的内容冒充成整行。 */
    private String clip(String text) {
        if (text.length() <= MAX_LINE_TEXT) return text;
        return text.substring(0, MAX_LINE_TEXT)
                + "…（这一行原文共 " + text.length() + " 字符，只截前 " + MAX_LINE_TEXT + " 个显示）";
    }
    /**
     * 字典回的一行未必就是「一行」：Oracle 的 ALL_SOURCE 一行一回，实测达梦把整段原文挤在一行里、
     * LINE 列直接回空。所以这里只按看到的形状办（行号列有没有值、这一格里有没有换行），不按库名特判。
     * 自己数出来的行号一律经 {@link #lineHow} 说清来历——报错定位要把行号标到人眼前，谁数的差很远。
     */
    private List<Map<String, Object>> queryLines(Connection conn, String sql, String a, String b,
                                                 Map<String, Object> out) throws Exception {
        List<Map<String, Object>> lines = new ArrayList<>();
        long chars = 0;
        String dictOwner = null;
        int fromDict = 0, countedByUs = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setFetchSize(200);
            ps.setString(1, a);
            if (b != null) ps.setString(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                String prevType = null;
                int lastLine = 0;
                while (rs.next() && lines.size() < MAX_SOURCE_LINES && chars < MAX_SOURCE_CHARS) {
                    int given = rs.getInt(1);
                    boolean givenLine = !rs.wasNull() && given > 0;
                    String raw = rs.getString(2);
                    String type = rs.getString(3) == null ? "" : String.valueOf(rs.getString(3));
                    if (dictOwner == null) dictOwner = rs.getString(4);
                    String text = raw == null ? "" : raw;
                    String[] parts = givenLine && !text.contains("\n") ? new String[] { text }
                            : text.split("\r?\n", -1);
                    // 达梦的 ALL_SOURCE 每行 TEXT 自带收尾换行：拆出来的最后一个空串是行终止符，不是空行——
                    // 不剔掉的话，前端 join 回去每行都多一个空行，整份源码行距翻倍（真实库实测）。
                    // 行中间的空串是真实的空行，照留——「数据库里是什么格式，编辑框里就是什么格式」。
                    if (parts.length > 1 && parts[parts.length - 1].isEmpty()) {
                        String[] kept = new String[parts.length - 1];
                        System.arraycopy(parts, 0, kept, 0, parts.length - 1);
                        parts = kept;
                    }
                    // 库里没给行号时：同一份原文（TYPE 相同）接着上一格的序号往下数，换一份才从 1 重新数
                    int base = givenLine ? given : (type.equals(prevType) ? lastLine + 1 : 1);
                    for (int i = 0; i < parts.length && lines.size() < MAX_SOURCE_LINES && chars < MAX_SOURCE_CHARS; i++) {
                        // 只有自己有行号可依仗时才剔空行；库里给的行号剔掉一行，后面全都错一位
                        if (!givenLine && parts[i].isBlank()) continue;
                        String shown = clip(parts[i].stripTrailing());
                        chars += shown.length() + 1;
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("line", base + i);
                        m.put("text", shown);
                        m.put("type", type);
                        lines.add(m);
                        if (givenLine && i == 0) fromDict++;
                        else countedByUs++;
                    }
                    lastLine = base + parts.length - 1;
                    prevType = type;
                }
            }
        }
        lineHow(out, fromDict, countedByUs);
        capNote(out, lines.size(), chars);
        // 属主以库里回的那一列为准：路径里那一段是不是属主，是查询结果说了算，不是字符串切几段说了算
        if (dictOwner != null) out.put("owner", dictOwner);
        return lines;
    }
    /** 撞上防呆阀才留话（第 59 轮：行数不再当截断用，所以这句只在真撞到那两道极宽的阀时才出现）。 */
    private static void capNote(Map<String, Object> out, int lines, long chars) {
        if (lines < MAX_SOURCE_LINES && chars < MAX_SOURCE_CHARS) return;
        out.put("capped", true);
        out.put("lineNote", "这一份取到第 " + lines + " 行（约 " + (chars / 10_000) + " 万字）就停下了——"
                + "撞上的是本系统的防呆阀（" + MAX_SOURCE_LINES + " 行 / " + MAX_SOURCE_CHARS + " 字符，防止一次回太多把浏览器打死），"
                + "不是库里读不到。后面那一段要看：把对象名手填成 OWNER.NAME 单查那一个，或直接在库里查数据字典。");
    }
    /** 行号是谁数的，界面恒显一句：拿它去对报错行号，口径不一样话就不一样。 */
    private static void lineHow(Map<String, Object> out, boolean counted) {
        lineHow(out, counted ? 0 : 1, counted ? 1 : 0);
    }
    /**
     * 第 59 轮补：只要有一格里挤了换行就一口咬定「库里没回行号」是句过头的话——Oracle 的空行那一格
     * 回的就是 "\n"，行号列其实有值。现在按「照库里的有几行 / 本系统数的有几行」两笔分别报，
     * 混合的那一档要写清各占多少，不然用户拿混合口径去对库里的报错行号就会错一位。
     */
    private static void lineHow(Map<String, Object> out, int fromDict, int countedByUs) {
        if (countedByUs == 0) {
            out.put("lineHow", "行号是数据字典逐行回回来的 " + fromDict + " 行（库里自己数的，和它报错时说的第几行同一口径）。");
        } else if (fromDict == 0) {
            out.put("lineHow", "这一档库里没按行回行号（行号列是空的，或整段原文挤在一格里），上面这 "
                    + countedByUs + " 行行号是本系统按换行自己数的——跟原文先后一致、第一份从 1 数起，"
                    + "但不是库里回回来的行号；拿它对报错的第几行，先照着语句头一眼一眼核。");
        } else {
            out.put("lineHow", "行号分两种：" + fromDict + " 行照数据字典那一列（与库里报错说的第几行同一口径），"
                    + "另有 " + countedByUs + " 行是本系统数的（库里把换行挤在同一格里，那一格拆开的第 2 行往后没有库里的行号可依）。"
                    + "对报错行号时以后者为准的那一段会错开，界面左边标出来的是库里给的那一列。");
        }
    }
    private List<String> queryText(Connection conn, String sql, String a, String b) throws Exception {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, a);
            if (b != null) ps.setString(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && out.size() < 20) {
                    String t = rs.getString(1);
                    if (t != null) out.add(t);
                }
            }
        }
        return out;
    }
    private List<Map<String, Object>> splitByNewline(List<String> blobs, Map<String, Object> out) {
        List<Map<String, Object>> lines = new ArrayList<>();
        long chars = 0;
        for (int bi = 0; bi < blobs.size(); bi++) {
            // 同名的重载在这几家字典里会一次回好几份，每份的行号都从头数：不给这一列，弹框里两份原文会看起来像同一份
            String part = blobs.size() > 1 ? "第 " + (bi + 1) + " 份" : "";
            String[] arr = blobs.get(bi).split("\r?\n", -1);
            for (int i = 0; i < arr.length && lines.size() < MAX_SOURCE_LINES && chars < MAX_SOURCE_CHARS; i++) {
                if (arr[i].isBlank()) continue;
                String shown = clip(arr[i].stripTrailing());
                chars += shown.length() + 1;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("line", i + 1);
                m.put("text", shown);
                m.put("type", part);
                lines.add(m);
            }
        }
        lineHow(out, true);
        capNote(out, lines.size(), chars);
        return lines;
    }
    /** 候选行：源码里出现该标识符的行（忽略大小写），带上下文行号。这是匹配结果，不是库给的行号。 */
    private List<Map<String, Object>> candidates(List<Map<String, Object>> lines, List<String> idents,
                                                 Map<String, Object> out) {
        List<Map<String, Object>> cand = new ArrayList<>();
        if (lines.isEmpty() || idents.isEmpty()) {
            if (lines.isEmpty()) {
                out.put("missing", "库里没读到 " + out.get("objectPath") + " 的源码原文——可能是当前账号看不到它的 OWNER（能执行 ≠ 数据字典里可见），或它是中间层转调的对象");
            }
            return cand;
        }
        Set<Integer> taken = new LinkedHashSet<>();
        for (Map<String, Object> l : lines) {
            int no = ((Number) l.get("line")).intValue();
            String text = String.valueOf(l.get("text")).toUpperCase(Locale.ROOT);
            for (String id : idents) {
                if (text.contains(id.toUpperCase(Locale.ROOT))) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("line", no);
                    m.put("text", clip(String.valueOf(l.get("text"))));
                    m.put("matchedOn", id);
                    cand.add(m);
                    taken.add(no);
                    break;
                }
            }
            if (cand.size() >= MAX_CANDIDATES) break;
        }
        out.put("scannedLines", lines.size());
        if (cand.size() >= MAX_CANDIDATES) {
            out.put("candidateNote", "命中 " + cand.size() + "+ 行，只列前 " + MAX_CANDIDATES + " 行（已扫 " + lines.size() + " 行原文）");
        }
        return cand;
    }
    // ---------- 数据字典核对 ----------
    /** 标识符到底是谁的列 / 存不存在 / 是不是同义词。每词一条等值查询，绑定参数，行数硬上限。 */
    private List<Map<String, Object>> dictionary(Connection conn, String dbType, List<String> idents, Map<String, Object> out) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String id : idents) {
            List<Object[]> probes = dictProbes(dbType, id);
            for (Object[] p : probes) {
                try {
                    @SuppressWarnings("unchecked")
                    List<Object> args = (List<Object>) p[1];
                    List<Map<String, Object>> got = exec(conn, (String) p[2], args);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("identifier", id);
                    m.put("check", p[0]);
                    m.put("found", got.size());
                    m.put("where", got.stream().limit(8).map(this::flatten).toList());
                    rows.add(m);
                } catch (Exception e) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("identifier", id);
                    m.put("check", p[0]);
                    m.put("error", "查不了：" + firstMessage(e));
                    rows.add(m);
                }
            }
        }
        if (!rows.isEmpty() && out.get("dictionaryNote") == null) {
            out.put("dictionaryNote", "字典核对只说明「这个标识符在当前账号看得到的范围里归谁」，不能替你断定报错就在这一行。");
        }
        return rows;
    }
    private List<Object[]> dictProbes(String dbType, String id) {
        String upper = id.toUpperCase(Locale.ROOT);
        String lower = id.toLowerCase(Locale.ROOT);
        return switch (dbType == null ? "" : dbType) {
            case "oracle", "dm" -> List.of(
                    new Object[]{"它是不是某个表的列", List.of(upper),
                            "SELECT OWNER, TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ("
                                    + " SELECT OWNER, TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE COLUMN_NAME = ?) WHERE ROWNUM <= 20"},
                    new Object[]{"它是不是对象（表/视图/序列/包）", List.of(upper),
                            "SELECT OWNER, OBJECT_NAME, OBJECT_TYPE, STATUS FROM ("
                                    + " SELECT OWNER, OBJECT_NAME, OBJECT_TYPE, STATUS FROM ALL_OBJECTS WHERE OBJECT_NAME = ? ORDER BY OWNER) WHERE ROWNUM <= 20"},
                    new Object[]{"它是不是同义词、指向哪", List.of(upper),
                            "SELECT OWNER, SYNONYM_NAME, TABLE_OWNER, TABLE_NAME FROM ("
                                    + " SELECT OWNER, SYNONYM_NAME, TABLE_OWNER, TABLE_NAME FROM ALL_SYNONYMS WHERE SYNONYM_NAME = ?) WHERE ROWNUM <= 20"});
            case "mysql", "tidb", "gauss-mysql", "sqlserver" -> List.of(
                    new Object[]{"它是不是某个表的列", List.of(upper),
                            "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS"
                                    + " WHERE UPPER(COLUMN_NAME) = ? LIMIT 20"},
                    new Object[]{"它是不是对象", List.of(upper),
                            "SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES"
                                    + " WHERE UPPER(TABLE_NAME) = ? LIMIT 20"});
            case "opengauss" -> List.of(
                    new Object[]{"它是不是某个表的列", List.of(lower),
                            "SELECT table_schema, table_name, column_name, data_type FROM information_schema.columns"
                                    + " WHERE column_name = ? LIMIT 20"},
                    new Object[]{"它是不是表/视图", List.of(lower),
                            "SELECT n.nspname, c.relname, c.relkind FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace"
                                    + " WHERE lower(c.relname) = ? LIMIT 20"});
            default -> List.of();
        };
    }
    private List<Map<String, Object>> exec(Connection conn, String sql, List<Object> args) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                int cols = rs.getMetaData().getColumnCount();
                while (rs.next() && out.size() < 20) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) m.put(rs.getMetaData().getColumnLabel(i),
                            JdbcCell.of(rs.getObject(i)).value());   // 大字段/驱动对象过同一出口，别把连接对象带进响应
                    out.add(m);
                }
            }
        }
        return out;
    }
    private String flatten(Map<String, Object> row) {
        List<String> vals = new ArrayList<>();
        for (var v : row.values()) vals.add(String.valueOf(v));
        return String.join(".", vals);
    }
    /** 拿不到的档：把语句原样给用户，让他用自己的账号在库里跑一遍确认是权限还是真没有。 */
    private List<String> suggestedSql(String dbType, List<String> idents) {
        List<String> sql = new ArrayList<>();
        for (String id : idents) {
            if (!IDENT.matcher(id).matches()) continue;
            switch (dbType == null ? "" : dbType) {
                case "oracle", "dm" -> {
                    sql.add("SELECT owner, table_name, column_name, data_type FROM all_tab_columns WHERE column_name = '"
                            + id.toUpperCase(Locale.ROOT) + "'");
                    sql.add("SELECT owner, object_name, object_type, status FROM all_objects WHERE object_name = '"
                            + id.toUpperCase(Locale.ROOT) + "'");
                    sql.add("SELECT owner, synonym_name, table_owner, table_name FROM all_synonyms WHERE synonym_name = '"
                            + id.toUpperCase(Locale.ROOT) + "'");
                }
                case "mysql", "tidb", "gauss-mysql", "sqlserver" -> sql.add(
                        "SELECT table_schema, table_name, column_name, data_type FROM information_schema.columns"
                                + " WHERE upper(column_name) = '" + id.toUpperCase(Locale.ROOT) + "' LIMIT 20");
                case "opengauss" -> sql.add(
                        "SELECT table_schema, table_name, column_name, data_type FROM information_schema.columns"
                                + " WHERE column_name = '" + id.toLowerCase(Locale.ROOT) + "' LIMIT 20");
                default -> {
                }
            }
        }
        return sql;
    }
    private Map<String, Object> hint(Map<String, Object> out, String why) {
        out.put("ok", true);
        out.put("note", why);
        return out;
    }
    /** objectSource 的失败档：note 沿用定位那套，同时给界面一份 error（弹框只看 error/note 这一个出口）。 */
    private Map<String, Object> failSource(Map<String, Object> out, String why) {
        out.put("error", why);
        return fail(out, why);
    }
    private Map<String, Object> fail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("note", why);
        out.putIfAbsent("candidates", List.of());
        out.putIfAbsent("dictionary", List.of());
        out.putIfAbsent("diagnosticSql", List.of());
        return out;
    }
    private String firstMessage(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }
    private <T> List<String> collect(Pattern p, String text, java.util.function.Function<Matcher, String> f) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = p.matcher(text == null ? "" : text);
        while (m.find() && out.size() < 8) out.add(f.apply(m));
        return new ArrayList<>(out);
    }
}
