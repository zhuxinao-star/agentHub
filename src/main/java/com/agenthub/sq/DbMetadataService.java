package com.agenthub.sq;
import org.springframework.web.bind.annotation.*;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * 真实库元数据反哺（04-补齐 §4.2）：按库类型拉取表/列注释、类型长度、可空性，
 * 缓存到 table_meta，供动态表单占位与用例边界生成使用（六库字典视图差异已收敛到
 * {@link SqlConsoleService}，第 56 轮起这条路与 SQL 台共用同一份实现）。
 *
 * 第廿八轮多了一个入口：{@code /pull-batch} 一次拉多张表。③ 面板要说"这一列是什么意思"就得有列注释，
 * 而注释只有拉过元数据才有——一张一张点【表结构】不算解决，同一趟连接一条字典视图 SELECT 才算。
 * 语句形状与单表完全一致（只是过滤条件换成 IN），依旧只读连接、白名单表名、写死的 SELECT。
 *
 * 第 65 轮多了 {@code GET /objects}：⑥ 台写语句时的表名提示数据源（表／视图／同义词名单，进程内按数据源缓存，
 * 不落 {@code table_meta}——那是列结构缓存，名单只在提示这一件事上用，落库只会让库里新加的表看不见得更久）。
 *
 * 第 68 轮起还有 {@code GET /table-shape}（一张表的结构，七档）与第 72 轮的 {@code GET /table-ddl}
 * （那张表的建表语句）：这两条都<b>一趟点击一趟查、不落缓存</b>——表和脚本改了要当场看得见，
 * 与 {@code /objects}、{@code /columns} 那两份能顶 24 小时的名单不是同一条口径。
 */
@RestController
@RequestMapping("/api/db-metadata")
public class DbMetadataService {
    /** 一趟最多拉这么多张表：一张卡涉及的表本来就少，多了说明调用方在批量灌库 */
    static final int MAX_TABLES_PER_BATCH = SqlConsoleService.MAX_TABLES_PER_BATCH;
    /** 第 65 轮：对象名清单的进程内缓存时长。表不会一分钟变几十次，10 分钟够新；到期或点【重取】才再开一条连接 */
    static final long OBJECTS_TTL_MS = 10 * 60 * 1000L;
    /**
     * 第 70 轮（用户拍板的口径）：列与函数清单<b>第一次用到才向库里查一次</b>，查到就落进平台库，
     * 之后 24 小时内都用这一份；到期、或手工（三击表名／点【⟳】）才再问库。
     * 之所以落盘而不是留在内存：浏览器那份一刷新就没了，每刷新都回库问一次就是「卡顿」的来源。
     */
    static final long META_TTL_MS = 24 * 60 * 60 * 1000L;
    /** 一条数据源一份清单（只读字典的产物，库里改了【重取】就跟上）；{@code sysRule} 是这一份取的时候实际用的剔除口径 */
    private record ObjectCache(List<Map<String, Object>> items, boolean truncated, long at, String sysRule) {}
    private final java.util.concurrent.ConcurrentHashMap<Long, ObjectCache> objectCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 第 76 轮：对象浏览按「数据源｜类别」各一份清单，与 {@link #objectCache} 同一条 TTL（10 分钟，点⟳重取）。 */
    private record CatalogCache(List<Map<String, Object>> items, boolean truncated, long at, String sysRule) {}
    private final java.util.concurrent.ConcurrentHashMap<String, CatalogCache> catalogCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final SqJdbc jdbc;
    private final CryptoService crypto;
    private final SqlConsoleService console;
    /** 第 84 轮：重新编译没通过时读 ALL_ERRORS 走 {@link SourceLocatorService#compileErrorsFor} 那条既有出口，不另写一份 */
    private final SourceLocatorService source;
    public DbMetadataService(SqJdbc jdbc, CryptoService crypto, SqlConsoleService console, SourceLocatorService source) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.console = console;
        this.source = source;
    }
    /** 第 65 轮：⑥ 台写语句时的表名提示数据源。一条数据源一份清单，进程内缓存 {@value #OBJECTS_TTL_MS} 毫秒；
     *  带 {@code prefix} 时不缓存、直接向库问一次 LIKE（上限 {@code MAX_PREFIX_HITS} 条）——那是用户主动点的兜底，
     *  不是每敲一个字发一趟：执行器每个请求都新建连接，边打字边问库必然跟不上。
     *  取不到就回原因，界面恒显「取不到（原因）」，绝不在前端编一份名单。 */
    @GetMapping("/objects")
    public Map<String, Object> objects(@RequestParam long envId,
                                       @RequestParam(required = false) String prefix,
                                       @RequestParam(defaultValue = "false") boolean refresh) {
        String p = prefix == null ? "" : prefix.trim();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("prefix", p);
        out.put("maxNames", p.isEmpty() ? SqlConsoleService.MAX_OBJECT_NAMES : SqlConsoleService.MAX_PREFIX_HITS);
        out.put("ttlMs", OBJECTS_TTL_MS);
        if (p.isEmpty() && !refresh) {
            ObjectCache c = objectCache.get(envId);
            if (c != null && System.currentTimeMillis() - c.at() < OBJECTS_TTL_MS) {
                out.put("ok", true);
                out.put("source", "cache");
                out.put("objects", c.items());
                out.put("count", c.items().size());
                out.put("truncated", c.truncated());
                out.put("sysRule", c.sysRule());         // 这一份是按哪一版剔除口径取的，界面照读，不另算一遍
                out.put("cachedAt", c.at());
                return out;
            }
        }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return fail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return fail(out, "这条数据源没配数据库 URL，取不了对象名清单");
        String dbType = SqlConsoleService.dbTypeOf(env);
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {   // 与拉列结构同一条硬约束：这条路发不出写操作
            SqlConsoleService.ObjectNames r = console.objectsOn(conn, dbType, p, (String) env.get("db_user"));
            if (p.isEmpty()) objectCache.put(envId,
                    new ObjectCache(r.items(), r.truncated(), System.currentTimeMillis(), r.sysRule()));
            out.put("ok", true);
            out.put("source", p.isEmpty() ? "db" : "prefix");
            out.put("objects", r.items());
            out.put("count", r.items().size());
            out.put("truncated", r.truncated());
            out.put("dbType", dbType);
            out.put("dictSql", r.sql());                 // 实际发给库的那条写死 SELECT：取不到／取得少时界面能照读，不靠猜
            out.put("sysRule", r.sysRule());             // 这一份是按哪一版剔除口径取的（与缓存命中那条路同一个键）
            out.put("cachedAt", p.isEmpty() ? System.currentTimeMillis() : 0L);
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return fail(out, "对象名清单没取到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why)
                    + "（手写语句照常执行，提示这一条不拦）");
        }
    }
    /**
     * 第 76 轮：对象浏览（SQL 台按类型看这个账号在库里看得见的业务对象）。
     *
     * <p>不带 {@code kind} 时<b>不碰业务库</b>，只按库类型回类别表（哪几档有、哪几档这一家没有）；
     * 带 {@code kind} 时才开一条只读连接、跑一条写死的 SELECT，结果按「数据源｜类别」缓存 {@value #OBJECTS_TTL_MS} 毫秒，
     * 点【⟳】带 {@code refresh=1} 重取。系统对象走 {@code systemOwnerFilter} 同一颗谓词，与表名提示、函数清单同一口径。
     *
     * <p>「这一家没有这个类别」（{@code na}）与「这一趟没取到」（{@code ok:false}）是两个事实，界面分开显示；
     * 绝不用一份空清单把两者都画成「没有」。
     */
    @GetMapping("/catalog")
    public Map<String, Object> catalog(@RequestParam long envId,
                                       @RequestParam(required = false) String kind,
                                       @RequestParam(defaultValue = "false") boolean refresh) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("envId", envId);
        out.put("maxNames", SqlConsoleService.MAX_CATALOG_HITS);
        out.put("ttlMs", OBJECTS_TTL_MS);
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return catalogFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        List<SqlConsoleService.CatalogKind> kinds = SqlConsoleService.catalogKinds(dbType);
        out.put("kinds", kinds);
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        out.put("kind", k);
        if (k.isEmpty()) {
            out.put("ok", true);
            return out;
        }
        SqlConsoleService.CatalogKind ck = null;
        for (SqlConsoleService.CatalogKind x : kinds) if (x.key().equals(k)) { ck = x; break; }
        if (ck == null) return catalogFail(out, "不认识的类别「" + kind + "」：类别清单以 kinds 那一份为准");
        out.put("label", ck.label());
        out.put("source", ck.source());
        out.put("shape", ck.shape());
        if (ck.na() != null) {
            out.put("ok", true);
            out.put("na", ck.na());           // 「这一家没这东西」不是「没取到」：items 空但 ok:true，原因照说
            out.put("objects", List.of());
            out.put("count", 0);
            return out;
        }
        if (dbUrl == null || dbUrl.isBlank()) return catalogFail(out, "这条数据源没配数据库 URL，对象浏览取不了");
        String cacheKey = envId + "|" + k;
        if (!refresh) {
            CatalogCache c = catalogCache.get(cacheKey);
            if (c != null && System.currentTimeMillis() - c.at() < OBJECTS_TTL_MS) {
                out.put("ok", true);
                out.put("source", "cache");
                out.put("objects", c.items());
                out.put("count", c.items().size());
                out.put("truncated", c.truncated());
                out.put("sysRule", c.sysRule());
                out.put("cachedAt", c.at());
                return out;
            }
        }
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {
            SqlConsoleService.Catalog r = console.catalogOn(conn, dbType, k, (String) env.get("db_user"));
            catalogCache.put(cacheKey, new CatalogCache(r.items(), r.truncated(), System.currentTimeMillis(), r.sysRule()));
            out.put("ok", true);
            out.put("source", "db");
            out.put("objects", r.items());
            out.put("count", r.items().size());
            out.put("truncated", r.truncated());
            out.put("dictSql", r.sql());      // 实际发给库的那条写死 SELECT：取不到／取得少时照读，不靠猜
            out.put("sysRule", r.sysRule());
            out.put("cachedAt", System.currentTimeMillis());
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return catalogFail(out, "「" + ck.label() + "」没取到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why)
                    + "（手写语句照常执行，不受这一趟影响）");
        }
    }

    private static Map<String, Object> catalogFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("objects", List.of());
        out.put("count", 0);
        return out;
    }

    /**
     * 第 81 轮：对象浏览行上那颗 ⟳（原来红 ✕ 的位置）——把库里标 INVALID 的过程／函数／包重新编译一次。
     *
     * <p>与 {@link #catalog} 的只读连接不同，这里必须能发 {@code ALTER … COMPILE}（元数据操作，不碰数据），
     * 所以显式开一条可写连接、口令照旧从 {@code sq_environments} 解密；语句与标识符校验都收在
     * {@link SqlConsoleService#recompileOn} 一处。编译后作废这一家的类别缓存：下一次 catalog 回库读新的 STATUS。
     */
    @PostMapping("/recompile")
    public Map<String, Object> recompile(@RequestBody Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        long envId = body.get("envId") instanceof Number n ? n.longValue() : 0L;
        String kind = body.get("kind") == null ? "" : String.valueOf(body.get("kind"));
        String owner = body.get("owner") == null ? "" : String.valueOf(body.get("owner"));
        String name = body.get("name") == null ? "" : String.valueOf(body.get("name"));
        out.put("envId", envId);
        out.put("kind", kind);
        out.put("owner", owner);
        out.put("name", name);
        if (envId <= 0 || name.isBlank()) {
            out.put("ok", false);
            out.put("error", "没带够参数（要 envId 与 name），没向库发任何东西");
            return out;
        }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "环境 #" + envId + " 不存在，没向库发任何东西");
            return out;
        }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        if (dbUrl == null || dbUrl.isBlank()) {
            out.put("ok", false);
            out.put("error", "这条数据源没配数据库 URL，重新编译不了");
            return out;
        }
        try (Connection conn = java.sql.DriverManager.getConnection(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {
            SqlConsoleService.Recompile r = console.recompileOn(conn, dbType, kind, owner, name);
            out.put("ok", true);
            out.put("sql", r.sql());
            out.put("status", r.status() == null ? "" : r.status());
            boolean valid = "VALID".equalsIgnoreCase(String.valueOf(r.status()));
            out.put("valid", valid);
            if (r.error() != null) out.put("error", r.error());
            if (!valid) {
                // 第 84 轮：没通过就把库里记的编译错误一并带回去（同一趟连接上的只读 ALL_ERRORS）。
                // 查不动时 errors 是空表、errorsNote 是库的原话——「没有错」与「这一家没这张字典」分开说。
                SourceLocatorService.CompileErrors ce = source.compileErrorsFor(conn, owner, name);
                out.put("errors", ce.errors());
                if (ce.note() != null) out.put("errorsNote", ce.note());
            }
            catalogCache.keySet().removeIf(key -> key.startsWith(envId + "|"));
            return out;
        } catch (IllegalArgumentException e) {
            out.put("ok", false);
            out.put("error", e.getMessage());
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            out.put("ok", false);
            out.put("error", "重新编译没发成：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why));
            return out;
        }
    }

    // ---------- 包声明里的子程序（对象浏览展开包头／包体；右键执行用） ----------
    /** 声明行只认行首的 PROCEDURE／FUNCTION：包声明里不会有嵌套过程，行首关键字就是公开子程序。 */
    private static final Pattern SPEC_DECL =
            Pattern.compile("(?im)^[ \\t]*(PROCEDURE|FUNCTION)[ \\t]+([A-Za-z0-9_#$]+)");
    /** 包声明文本最多读这么多字：再大的包声明也不该让一次点击拖住（超过就明说只扫了前一段）。 */
    private static final int SPEC_TEXT_MAX = 1_000_000;

    /**
     * 第 77 轮：展开包头／包体时要看的「这个包里有哪些过程／函数」。
     *
     * <p>为什么不直接读 {@code ALL_PROCEDURES}：Oracle 能读到业务包的子程序，但<b>达梦实测这一档只记系统包</b>
     * （业务包查出来是空的，而 ALL_ARGUMENTS 里明明有它们的参数位）。所以这条路以「包声明源码」为主：
     * 读 {@code ALL_SOURCE} 里 {@code TYPE='PACKAGE'} 的声明文本，扫行首 PROCEDURE／FUNCTION，两家同一套判据。
     * 包体里没有出现在声明里的私有子程序<b>从包外调不到</b>，列出来也执行不了，所以不列——这不是漏掉，是口径。
     *
     * <p>硬约束与取源码同一档：只读连接、写死 SELECT、标识符不拼接（全部走绑定变量），绝不重跑任何子程序。
     * 没有声明文本时才退回字典视图（Oracle 的 ALL_PROCEDURES、两家的 ALL_ARGUMENTS），并把这个来源照实写进 sourceLabel。
     */
    @GetMapping("/package-members")
    public Map<String, Object> packageMembers(@RequestParam long envId,
                                              @RequestParam String owner,
                                              @RequestParam String name) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("envId", envId);
        out.put("owner", owner);
        out.put("name", name);
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return memberFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        if (!"oracle".equals(dbType) && !"dm".equals(dbType)) {
            return memberFail(out, "只有 Oracle／达梦有「包头／包体」这一档（当前是 "
                    + (dbType.isEmpty() ? "库类型未识别" : dbType) + "）：别的库没有包里的子程序可展开");
        }
        if (dbUrl == null || dbUrl.isBlank()) return memberFail(out, "这条数据源没配数据库 URL，读不了包声明");
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {
            String spec = specText(conn, owner, name);
            List<Map<String, Object>> members = spec.isBlank() ? List.of() : parseSpecDecls(spec);
            if (!members.isEmpty()) {
                out.put("source", "spec");
                out.put("sourceLabel", ("oracle".equals(dbType) ? "Oracle" : "达梦")
                        + " 从包声明（ALL_SOURCE·PACKAGE）的 PROCEDURE／FUNCTION 声明行扫出来的公开子程序；"
                        + "包体里没进声明的私有子程序从包外调不到，不列");
            } else {
                members = dictMembers(conn, dbType, owner, name);
                out.put("source", "dict");
                out.put("sourceLabel", ("oracle".equals(dbType)
                        ? "包声明文本没读到（或里面没扫到声明行），退回 ALL_PROCEDURES + ALL_ARGUMENTS"
                        : "包声明文本没读到（或里面没扫到声明行），退回 ALL_ARGUMENTS 里记着的子程序")
                        + "；不带参数的子程序在 ALL_ARGUMENTS 里没有行，可能漏列");
            }
            if (spec.length() >= SPEC_TEXT_MAX) {
                out.put("note", "包声明超过 " + SPEC_TEXT_MAX + " 字，只扫了前一段：更后面的子程序没列出来");
            }
            out.put("ok", true);
            out.put("members", members);
            out.put("count", members.size());
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return memberFail(out, "包「" + owner + "." + name + "」的子程序没读到："
                    + (why.length() > 300 ? why.substring(0, 300) + "…" : why));
        }
    }

    /**
     * 对象浏览「按名字过滤」时补搜包体／包头里面的过程名：对象清单只到包名这一层，
     * 用户输入过程名时名字不在清单里就命中不了。这里另开一条只读字典查询按子程序名找包：
     * Oracle 走 ALL_PROCEDURES（能列到不带参的），达梦走 ALL_ARGUMENTS（不带参的这档查不到，sourceLabel 里明说）。
     */
    @GetMapping("/package-member-search")
    public Map<String, Object> packageMemberSearch(@RequestParam long envId,
                                                   @RequestParam String q,
                                                   @RequestParam(defaultValue = "200") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        String kw = q == null ? "" : q.trim();
        out.put("q", kw);
        out.put("envId", envId);
        if (kw.isEmpty()) { out.put("ok", true); out.put("members", List.of()); out.put("count", 0); return out; }
        Map<String, Object> env;
        try { env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId); }
        catch (Exception e) { return memberFail(out, "环境 #" + envId + " 不存在，没向库发任何东西"); }
        String dbUrl = (String) env.get("db_url");
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        if (!"oracle".equals(dbType) && !"dm".equals(dbType)) {
            out.put("ok", true); out.put("members", List.of()); out.put("count", 0);
            out.put("note", "只有 Oracle／达梦有「包里子程序」这一档（当前是 "
                    + (dbType.isEmpty() ? "库类型未识别" : dbType) + "）");
            return out;
        }
        if (dbUrl == null || dbUrl.isBlank()) return memberFail(out, "这条数据源没配数据库 URL，搜不了包里的子程序");
        int cap = Math.max(1, Math.min(limit, 500));
        List<String> sys = "oracle".equals(dbType) ? SqlConsoleService.SYSTEM_OWNERS_ORACLE : SqlConsoleService.SYSTEM_OWNERS_DM;
        StringBuilder notIn = new StringBuilder();
        for (int i = 0; i < sys.size(); i++) notIn.append(i > 0 ? "," : "").append('\'').append(sys.get(i)).append('\'');
        String upper = kw.toUpperCase(Locale.ROOT);
        if ("dm".equals(dbType)) {
            // 达梦的 ALL_ARGUMENTS 实测查不到这些包内子程序（业务包在这一档几乎为空），改扫 ALL_SOURCE 里
            // PACKAGE／PACKAGE BODY 的源码文本：文本里带关键字的那几行再按 PROCEDURE／FUNCTION 行扫出名字。
            // 达梦对长文本列套函数（UPPER／INSTR）会报「字符串截断」，带参 LIKE 也匹配不到：先试字面量 LIKE，
            // 真匹配不到再退回「整段取回在 Java 里筛」（快的那条先走，慢的兜底）
            String lit = upper.replace("'", "''");
            String sql = "SELECT OWNER, NAME, TEXT FROM ALL_SOURCE"
                + " WHERE TYPE IN ('PACKAGE','PACKAGE BODY')"
                + " AND (TEXT LIKE '%" + lit + "%' OR TEXT LIKE '%" + lit.toLowerCase(Locale.ROOT) + "%')"
                + " AND UPPER(OWNER) NOT IN (" + notIn + ")";
            Map<String, Object> fast = searchPkgViaSource(dbUrl, env, sql, upper, cap, out, false);
            if (Boolean.TRUE.equals(fast.get("ok")) && ((Number) fast.get("count")).intValue() > 0) return fast;
            Map<String, Object> out2 = new LinkedHashMap<>();
            out2.put("q", kw);
            out2.put("envId", envId);
            out2.put("dbType", dbType);
            String sqlAll = "SELECT OWNER, NAME, TEXT FROM ALL_SOURCE"
                + " WHERE TYPE IN ('PACKAGE','PACKAGE BODY') AND UPPER(OWNER) NOT IN (" + notIn + ")";
            return searchPkgViaSource(dbUrl, env, sqlAll, upper, cap, out2, true);

        }
        String sql = "SELECT DISTINCT OWNER, OBJECT_NAME AS PKG, PROCEDURE_NAME AS MEMBER FROM ALL_PROCEDURES"
            + " WHERE PROCEDURE_NAME IS NOT NULL AND UPPER(PROCEDURE_NAME) LIKE ?"
            + " AND UPPER(OWNER) NOT IN (" + notIn + ")";
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")));
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(20);
            ps.setMaxRows(cap + 1);
            ps.setString(1, "%" + upper + "%");
            List<Map<String, Object>> list = new ArrayList<>();
            boolean truncated = false;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (list.size() >= cap) { truncated = true; break; }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("owner", rs.getString(1));
                    m.put("pkg", rs.getString(2));
                    m.put("name", rs.getString(3));
                    list.add(m);
                }
            }
            if (list.isEmpty()) {
                // ALL_PROCEDURES 没命中（如只存在于包体里的私有子程序）：退回扫 ALL_SOURCE 的 PACKAGE／PACKAGE BODY 源码文本
                String lit = upper.replace("'", "''");
                String sqlAll = "SELECT OWNER, NAME, TEXT FROM ALL_SOURCE WHERE TYPE IN ('PACKAGE','PACKAGE BODY')"
                    + " AND UPPER(TEXT) LIKE '%" + lit + "%' AND UPPER(OWNER) NOT IN (" + notIn + ")";
                Map<String, Object> out2 = new LinkedHashMap<>();
                out2.put("q", kw);
                out2.put("envId", envId);
                out2.put("dbType", dbType);
                return searchPkgViaSource(dbUrl, env, sqlAll, upper, cap, out2, true);
            }
            out.put("ok", true);
            out.put("members", list);
            out.put("count", list.size());
            out.put("truncated", truncated);
            out.put("sourceLabel", "Oracle 从 ALL_PROCEDURES 按过程／函数名找的（系统账号已剔除）");
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return memberFail(out, "包里的子程序没搜到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why));
        }
    }

    /** 包内子程序名在源码文本里的形状：PROCEDURE／FUNCTION 后面跟一个标识符。 */
    private static final Pattern MEMBER_NAME_IN_TEXT = Pattern.compile("(?i)\\b(PROCEDURE|FUNCTION)\\s+([A-Za-z0-9_#$]+)");

    /** 达梦这条按源码文本找包内子程序：整段取回 PACKAGE／PACKAGE BODY 的源码行，再扫 PROCEDURE／FUNCTION 后的名字并只留名字含关键字的。 */
    private Map<String, Object> searchPkgViaSource(String dbUrl, Map<String, Object> env, String sql,
                                                  String upperKw, int cap, Map<String, Object> out, boolean fullScan) {
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")));
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(40);
            ps.setMaxRows(fullScan ? 60000 : 12000);
            Map<String, Map<String, Object>> by = new LinkedHashMap<>();
            boolean truncated = false;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String owner = rs.getString(1), pkg = rs.getString(2), text = rs.getString(3);
                    if (text == null) continue;
                    Matcher m = MEMBER_NAME_IN_TEXT.matcher(text);
                    while (m.find()) {
                        String nm = m.group(2);
                        if (!nm.toUpperCase(Locale.ROOT).contains(upperKw)) continue;
                        String key = (owner == null ? "" : owner) + "|" + (pkg == null ? "" : pkg) + "|" + nm.toUpperCase(Locale.ROOT);
                        if (by.containsKey(key)) continue;
                        if (by.size() >= cap) { truncated = true; continue; }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("owner", owner);
                        row.put("pkg", pkg);
                        row.put("name", nm);
                        by.put(key, row);
                    }
                }
            }
            List<Map<String, Object>> list = new ArrayList<>(by.values());
            out.put("ok", true);
            out.put("members", list);
            out.put("count", list.size());
            out.put("truncated", truncated);
            out.put("sourceLabel", "从 ALL_SOURCE 的 PACKAGE／PACKAGE BODY 源码文本里按 PROCEDURE／FUNCTION 行扫出来的（含私有与不带参数的）");
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return memberFail(out, "包里的子程序没搜到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why));
        }
    }

    private String specText(Connection conn, String owner, String name) throws Exception {
        String sql = "SELECT TEXT FROM ALL_SOURCE WHERE OWNER = ? AND NAME = ? AND TYPE = 'PACKAGE' ORDER BY LINE";
        String text = readSpec(conn, sql, owner, name);
        if (text.isEmpty()) text = readSpec(conn, sql, owner.toUpperCase(Locale.ROOT), name.toUpperCase(Locale.ROOT));
        return text;
    }

    private String readSpec(Connection conn, String sql, String owner, String name) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, owner);
            ps.setString(2, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String t = rs.getString(1);
                    if (t == null) continue;
                    if (sb.length() + t.length() > SPEC_TEXT_MAX) {
                        sb.append(t, 0, Math.max(0, SPEC_TEXT_MAX - sb.length()));
                        return sb.toString();
                    }
                    sb.append(t).append('\n');
                }
            }
        }
        return sb.toString();
    }

    /** 包声明 → 公开子程序清单；同名多份（重载）合成一条并记份数。 */
    private List<Map<String, Object>> parseSpecDecls(String text) {
        String s = text.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", "");
        Matcher m = SPEC_DECL.matcher(s);
        Map<String, Map<String, Object>> by = new LinkedHashMap<>();
        while (m.find()) {
            String kind = m.group(1).toUpperCase(Locale.ROOT);
            String nm = m.group(2);
            String key = nm.toUpperCase(Locale.ROOT);
            Map<String, Object> cur = by.get(key);
            if (cur == null) {
                cur = new LinkedHashMap<>();
                cur.put("name", nm);
                cur.put("kind", kind);
                cur.put("overloads", 1);
                by.put(key, cur);
            } else {
                cur.put("overloads", ((Number) cur.get("overloads")).intValue() + 1);
            }
        }
        return new ArrayList<>(by.values());
    }

    /** 没有包声明文本时的兜底：Oracle 用 ALL_PROCEDURES（能列到不带参的子程序），达梦只有 ALL_ARGUMENTS。 */
    private List<Map<String, Object>> dictMembers(Connection conn, String dbType, String owner, String name) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>();
        if ("oracle".equals(dbType)) {
            String sql = "SELECT p.PROCEDURE_NAME AS NAME, COUNT(DISTINCT p.SUBPROGRAM_ID) AS OV,"
                    + " MAX(CASE WHEN a.POSITION = 0 AND a.DATA_TYPE IS NOT NULL THEN 1 ELSE 0 END) AS IS_FUNC"
                    + " FROM ALL_PROCEDURES p"
                    + " LEFT JOIN ALL_ARGUMENTS a ON a.OWNER = p.OWNER AND a.PACKAGE_NAME = p.OBJECT_NAME"
                    + " AND a.OBJECT_NAME = p.PROCEDURE_NAME"
                    + " WHERE p.OWNER = ? AND p.OBJECT_NAME = ? AND p.PROCEDURE_NAME IS NOT NULL"
                    + " GROUP BY p.PROCEDURE_NAME ORDER BY p.PROCEDURE_NAME";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, owner.toUpperCase(Locale.ROOT));
                ps.setString(2, name.toUpperCase(Locale.ROOT));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) list.add(member(rs.getString("NAME"), numOf(rs.getObject("IS_FUNC")) == 1
                            ? "FUNCTION" : "PROCEDURE", Math.max(1, numOf(rs.getObject("OV")))));
                }
            }
            return list;
        }
        String sql = "SELECT OBJECT_NAME AS NAME,"
                + " MAX(CASE WHEN POSITION = 0 AND DATA_TYPE IS NOT NULL THEN 1 ELSE 0 END) AS IS_FUNC"
                + " FROM ALL_ARGUMENTS WHERE OWNER = ? AND PACKAGE_NAME = ?"
                + " GROUP BY OBJECT_NAME ORDER BY OBJECT_NAME";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, owner.toUpperCase(Locale.ROOT));
            ps.setString(2, name.toUpperCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(member(rs.getString("NAME"), numOf(rs.getObject("IS_FUNC")) == 1
                        ? "FUNCTION" : "PROCEDURE", 1));
            }
        }
        return list;
    }

    private static Map<String, Object> member(String name, String kind, int overloads) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("kind", kind);
        m.put("overloads", overloads);
        return m;
    }

    private static int numOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static Map<String, Object> memberFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("members", List.of());
        out.put("count", 0);
        return out;
    }

    /**
     * 第 70 轮：写语句时 {@code 别名.}／{@code 表名.} 提示字段的数据源。
     *
     * <p><b>平台库缓存优先</b>（{@code env_column_cache}）：24 小时内命中就直接回，<b>一趟都不问业务库</b>；
     * 到期、或带 {@code refresh=1}（三击表名那一条走 {@code /table-shape} 顺带刷新，那颗是给手工用的）才回库里查一次并覆盖。
     * {@code failed} 与 {@code na} 不进缓存读路径——「没取到」不是「库里没有」，不能被当成一份能顶 24 小时的结论，
     * 下一次照旧回库里问；但它们<b>留在表里</b>，界面恒显「上一次取不到（原因）」，不装作什么都没发生过。
     *
     * <p>属主（第 69 轮的口径延续）：不带 {@code owner} 时先用第 0 档问一趟「这个名字命中哪些用户」，
     * 命中多个就默认摆这个账号自己的那份，并把这件事写进 {@code note} 恒显——同名不同属主的列绝不静默并一套。
     */
    @GetMapping("/columns")
    public Map<String, Object> columns(@RequestParam long envId, @RequestParam String table,
                                       @RequestParam(required = false) String owner,
                                       @RequestParam(defaultValue = "false") boolean refresh) {
        Map<String, Object> out = new LinkedHashMap<>();
        String bare = SqlConsoleService.bare(table);
        out.put("envId", envId);
        out.put("table", bare);
        out.put("capVer", SqlConsoleService.META_CAP_VER);
        out.put("ttlMs", META_TTL_MS);
        String bad = console.illegalTable(table);
        if (bad != null) return colsFail(out, bad);
        String wantOwner = owner == null ? "" : SqlConsoleService.bareOwner(owner);   // 摘引用符与尾点，大小写照库里原样（属主是缓存键的一部分）
        if (!refresh) {
            Map<String, Object> hit = readColumnCache(envId, wantOwner, bare);
            if (hit != null) {
                out.putAll(hit);
                out.put("ok", true);
                out.put("source", "cache");
                // 「这一份在不在平台库里」是一条事实，两个出口得同一份拼写：走到这条正是因为库里存着，
                // 而库里只存业务表（第 71 轮），所以这一条恒为真；界面靠它数「几张不缓存」。
                out.put("cached", true);
                return out;
            }
        }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return colsFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return colsFail(out, "这条数据源没配数据库 URL，取不了列");
        String dbType = SqlConsoleService.dbTypeOf(env);
        String dbUser = (String) env.get("db_user");
        out.put("dbType", dbType);
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, dbUser,
                crypto.decrypt((String) env.get("db_password_enc")))) {   // 与表名提示、表结构同一条硬约束：这条路发不出写操作
            String useOwner = wantOwner;
            String note = null;
            if (useOwner.isEmpty() && !"sqlite".equals(dbType)) {
                List<Map<String, Object>> owners;
                try {
                    owners = console.ownerRowsOn(conn, dbType, table, dbUser);
                } catch (Exception e) {
                    owners = List.of();
                    note = "属主没问出来：" + why(e);   // 退回只按表名过滤——这一条要恒显，同名不同属主会并在一起
                }
                if (!owners.isEmpty()) {
                    useOwner = SqlConsoleService.pickOwner(null, owners, dbUser);
                    if (owners.size() > 1) {
                        note = "这个名字在库里命中 " + owners.size() + " 个用户，这一份列是 " + useOwner
                                + " 的（默认取这个账号自己的；三击表名点别的用户可换过去）";
                    }
                } else if (note == null && !bare.isEmpty()) {
                    note = "库里这个账号看得见的字典里没有这个名字（所以下面是空的，不是这张表没列）";
                }
            }
            String qualified = SqlConsoleService.qualify(useOwner, table);
            List<Map<String, Object>> cols = console.columnHints(conn, dbType, qualified);
            String status = cols.isEmpty() ? "empty" : "ok";
            // 第 71 轮（用户口径「缓存表只需要业务表就行，系统表不需要管」）：库自己的系统对象不落这份缓存。
            // 列照原样回给界面（那是库里的事实，不能因为不缓存就装没看见），只是下一次问这一张表还要问库——这一条恒显。
            boolean sysOwn = SqlConsoleService.isSystemOwner(dbType, useOwner);
            if (sysOwn) {
                note = (note == null || note.isBlank() ? "" : note + "；")
                        + "这一档（" + useOwner + "）是库自己的系统账号：按「只缓存业务表」的口径不存平台库，每次直接问库";
            } else {
                writeColumnCache(envId, useOwner == null ? "" : useOwner, bare, status, cols, note);
            }
            out.put("ok", true);
            out.put("source", "db");
            out.put("status", status);
            out.put("columns", cols);
            out.put("colCount", cols.size());
            out.put("owner", useOwner);
            out.put("note", note);
            out.put("cached", !sysOwn);                 // 界面「缓存态」那一栏照读：系统对象这一份是真没存，不是没存上
            out.put("refreshedAt", java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            out.put("ageMs", 0L);
            return out;
        } catch (Exception e) {
            String why = why(e);
            boolean sysOwnFail = SqlConsoleService.isSystemOwner(dbType, wantOwner);
            if (!sysOwnFail) {
                writeColumnCache(envId, wantOwner, bare, "failed", List.of(), why);
            }
            out.put("cached", !sysOwnFail);
            out.put("status", "failed");
            out.put("note", why);
            out.put("refreshedAt", java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            out.put("columns", List.of());
            out.put("colCount", 0);
            return colsFail(out, "列没取到：" + why + "（手写语句与表名提示都不受这一条影响；下一次问照旧回库里问）");
        }
    }
    /**
     * 第 70 轮：⑥ 台写语句时连库里的函数／过程一起提示。一条数据源一份清单，<b>落平台库</b>
     * （{@code env_routine_cache}）：第一次用到才向库里查一次，24 小时内用缓存，到期或点【⟳ 函数】才回库。
     * 只回名字／属主／种类，<b>不带参数签名</b>（那是第 59 轮【📡 读签名】那一条事实，不在这里重复一遍）。
     * sqlite 恒显「这一家没这东西」——那是 {@code na}，既不是「没有」也不是「没取到」。
     */
    @GetMapping("/routines")
    public Map<String, Object> routines(@RequestParam long envId,
                                        @RequestParam(defaultValue = "false") boolean refresh) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("envId", envId);
        out.put("capVer", SqlConsoleService.META_CAP_VER);
        out.put("ttlMs", META_TTL_MS);
        out.put("maxNames", SqlConsoleService.MAX_ROUTINE_NAMES);
        if (!refresh) {
            Map<String, Object> hit = readRoutineCache(envId);
            if (hit != null) {
                out.putAll(hit);
                out.put("ok", true);
                out.put("source", "cache");
                return out;
            }
        }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return routineFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbType = SqlConsoleService.dbTypeOf(env);
        out.put("dbType", dbType);
        String na = SqlConsoleService.routineNaReason(dbType);
        if (na != null) {
            writeRoutineCache(envId, "na", dbType, List.of(), false, na, null);
            out.put("ok", true);
            out.put("source", "db");
            out.put("status", "na");
            out.put("routines", List.of());
            out.put("count", 0);
            out.put("note", na);
            return out;
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return routineFail(out, "这条数据源没配数据库 URL，取不了函数清单");
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, (String) env.get("db_user"),
                crypto.decrypt((String) env.get("db_password_enc")))) {   // 同一条硬约束：只读通路发不出写操作
            SqlConsoleService.Routines r = console.routinesOn(conn, dbType, (String) env.get("db_user"));
            String status = r.items().isEmpty() ? "empty" : "ok";
            writeRoutineCache(envId, status, dbType, r.items(), r.truncated(), r.sql(), r.sysRule());
            out.put("ok", true);
            out.put("source", "db");
            out.put("status", status);
            out.put("routines", r.items());
            out.put("count", r.items().size());
            out.put("truncated", r.truncated());
            out.put("dictSql", r.sql());
            out.put("sysRule", r.sysRule());            // 这一份是按哪一版剔除口径取的（界面照读，不另算一遍）
            out.put("refreshedAt", java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            out.put("ageMs", 0L);
            return out;
        } catch (Exception e) {
            String why = why(e);
            writeRoutineCache(envId, "failed", dbType, List.of(), false, why, null);
            // 与列那一档同一口径：落盘写的是 failed，回话也得自己说 failed——同一份事实两个出口两种拼写，迟早有人只念其中一种
            out.put("status", "failed");
            out.put("note", why);
            out.put("refreshedAt", java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            return routineFail(out, "函数清单没取到：" + why + "（表名提示、列提示与手写语句都不受这一条影响）");
        }
    }
    /** 异常 → 一句压平的原话（各处错误回话说法一致，不各自包装） */
    private static String why(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        m = m.replaceAll("\\s+", " ").trim();
        return m.length() > 300 ? m.substring(0, 300) + "…" : m;
    }
    /** 读那一份列缓存：只有 {@code ok}/{@code empty} 且没满 24 小时才算数；{@code failed}/{@code na} 一律回 null＝下次照旧回库问 */
    private Map<String, Object> readColumnCache(long envId, String owner, String bare) {
        try {
            // 没带属主时不能按「属主=空」死找：上一轮已经替它定过一个属主（库里命中一个／这个账号自己的），
            // 那一行就是「这个名字在这条数据源上的现状」，按最新那份回，并把到底是哪个属主一并告诉界面。
            List<Map<String, Object>> rows = owner.isEmpty()
                    ? jdbc.queryForList("SELECT * FROM sq_column_cache WHERE env_id=? AND table_name=? AND cap_ver=?"
                            + " ORDER BY refreshed_ms DESC LIMIT 1", envId, bare, SqlConsoleService.META_CAP_VER)
                    : jdbc.queryForList("SELECT * FROM sq_column_cache WHERE env_id=? AND owner_name=?"
                            + " AND table_name=? AND cap_ver=?", envId, owner, bare, SqlConsoleService.META_CAP_VER);
            if (rows.isEmpty()) return null;
            Map<String, Object> r = rows.get(0);
            return cacheView(r, "columns_json", "col_count", "colCount", "columns");
        } catch (Exception e) {
            return null;                      // 平台库读不着就等于没缓存：回库里问，界面上会恒显「来源 db」
        }
    }
    /** 读那一份函数缓存（同上口径：{@code na} 也算一份能顶 24 小时的结论——这一家没这东西不会一夜之间就有了） */
    private Map<String, Object> readRoutineCache(long envId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM sq_routine_cache WHERE env_id=? AND cap_ver=?",
                    envId, SqlConsoleService.META_CAP_VER);
            if (rows.isEmpty()) return null;
            Map<String, Object> r = rows.get(0);
            Map<String, Object> v = cacheView(r, "routines_json", "routine_count", "count", "routines");
            if (v == null) return null;
            Object tr = r.get("truncated");
            v.put("truncated", tr != null && !"0".equals(String.valueOf(tr)));
            v.put("dbType", r.get("db_type"));
            v.put("sysRule", r.get("sys_rule"));        // 这一份是按哪一版剔除口径取的（与「刚向库里问过」那条路同一个键）
            return v;
        } catch (Exception e) {
            return null;
        }
    }
    /** 两份缓存共用的读形状：四态里 {@code failed} 不算能顶 24 小时的结论，{@code na} 算（这一家没这东西）。
     *  回给前端的键名与「刚向库里问过」那条路<b>一字不差</b>（{@code countKey}／{@code itemsKey}）——同一份事实两个出口两种拼写，
     *  迟早有人只念其中一种。 */
    private Map<String, Object> cacheView(Map<String, Object> r, String jsonCol, String countCol,
                                          String countKey, String itemsKey) {
        String status = String.valueOf(r.get("status"));
        long ms = r.get("refreshed_ms") == null ? 0L : ((Number) r.get("refreshed_ms")).longValue();
        boolean keepable = "ok".equals(status) || "empty".equals(status) || "na".equals(status);
        if (!keepable) { return null; }
        if (System.currentTimeMillis() - ms >= META_TTL_MS && !"na".equals(status)) { return null; }   // 到期：下次回库里问
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("status", status);
        v.put(itemsKey, mapperRead(r.get(jsonCol)));
        v.put(countKey, r.get(countCol));
        if (r.containsKey("owner_name")) v.put("owner", r.get("owner_name"));   // 函数那份缓存没有属主这一维
        v.put("note", r.get("note"));
        v.put("refreshedAt", r.get("refreshed_at"));
        v.put("ageMs", System.currentTimeMillis() - ms);
        return v;
    }
    /** 写那一份列缓存（幂等覆盖：同一 数据源+属主+表+能力版本 只留最新一行的现状） */
    private boolean writeColumnCache(long envId, String owner, String bare, String status,
                                    List<Map<String, Object>> cols, String note) {
        try { jdbc.update("INSERT INTO sq_column_cache(env_id, owner_name, table_name, cap_ver, status, columns_json, "
                        + "col_count, note, refreshed_at, refreshed_ms) VALUES (?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT(env_id, owner_name, table_name, cap_ver) DO UPDATE SET status=excluded.status, "
                        + "columns_json=excluded.columns_json, col_count=excluded.col_count, note=excluded.note, "
                        + "refreshed_at=excluded.refreshed_at, refreshed_ms=excluded.refreshed_ms",
                envId, owner, bare, SqlConsoleService.META_CAP_VER, status, toJson(cols),
                cols == null ? 0 : cols.size(), note,
                java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            // 平台库写不进去不回滚这次查询：界面照样拿到库里的现状，只是下一趟得再问一次库
            return false;
        }
    }
    /** 写那一份函数缓存（同上）。{@code sysRule} 是这一份实际按哪一版剔除口径取的，没有真问过库时传 {@code null}＝这一行没这条事实 */
    private boolean writeRoutineCache(long envId, String status, String dbType,
                                     List<Map<String, Object>> items, boolean truncated, String note, String sysRule) {
        try { jdbc.update("INSERT INTO sq_routine_cache(env_id, cap_ver, status, db_type, routines_json, routine_count, "
                        + "truncated, note, sys_rule, refreshed_at, refreshed_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT(env_id, cap_ver) DO UPDATE SET status=excluded.status, db_type=excluded.db_type, "
                        + "routines_json=excluded.routines_json, routine_count=excluded.routine_count, "
                        + "truncated=excluded.truncated, note=excluded.note, sys_rule=excluded.sys_rule, "
                        + "refreshed_at=excluded.refreshed_at, refreshed_ms=excluded.refreshed_ms",
                envId, SqlConsoleService.META_CAP_VER, status, dbType, toJson(items),
                items == null ? 0 : items.size(), truncated ? 1 : 0, note, sysRule,
                java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            return false;
        }
    }
    private static Map<String, Object> colsFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("columns", List.of());
        out.put("colCount", 0);
        return out;
    }
    private static Map<String, Object> routineFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("routines", List.of());
        out.put("count", 0);
        return out;
    }
    /**
     * 第 68 轮：⑥ 台点表名看结构（属主／列／主键／唯一约束／索引／外键两个方向／检查约束）。
     * <b>一趟点击一趟查，不做进程内缓存</b>——表结构改了要当场看得见，和表名提示那份 10 分钟名单不是一条口径。
     * 每一档各自成败（见 {@link SqlConsoleService#tableShapeOn}）：这里只在整条连接都开不起来时才回一句顶层错误，
     * 连得上就逐档照实回，取不到的那档带着库里那句原话，界面对「没有」「没取到」「这一家没这个维度」画三种字。
     *
     * <p>{@code owner}（第 69 轮）：界面点了候选里某一个属主时带上，就摆那一份；不带＝后端自己定——同名只命中一个用户
     * 就用它，命中多个默认取这个数据源账号自己的那份，其余一并回进 {@code owners} 供界面摆候选。
     */
    @GetMapping("/table-shape")
    public Map<String, Object> tableShape(@RequestParam long envId, @RequestParam String table,
                                          @RequestParam(required = false) String owner) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table);
        String bad = console.illegalTable(table);
        if (bad != null) return shapeFail(out, bad);
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return shapeFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return shapeFail(out, "这条数据源没配数据库 URL，取不了表结构");
        String dbType = SqlConsoleService.dbTypeOf(env);
        String dbUser = (String) env.get("db_user");
        out.put("dbType", dbType);
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, dbUser,
                crypto.decrypt((String) env.get("db_password_enc")))) {   // 与表名提示、拉列结构同一条硬约束：这条路发不出写操作
            SqlConsoleService.TableShape r = console.tableShapeOn(conn, dbType, table, owner, dbUser);
            out.put("ok", true);
            out.put("sections", r.sections());
            out.put("dictSqls", r.dictSqls());
            out.put("latencyMs", r.latencyMs());
            out.put("maxRows", SqlConsoleService.MAX_SHAPE_ROWS);
            out.put("owner", r.owner());
            out.put("owners", r.owners());
            out.put("dbUser", r.dbUser());
            // 第 70 轮（用户拍板）：三击表名＝「顺便把这张表的字段加载了」。列这一档刚在这条连接上问过库，
            // 就地落进平台库——别名. 提示下一趟直接命中缓存，一趟业务库都不多问。
            cacheShapeColumns(envId, dbType, table, r);
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return shapeFail(out, "表结构没取到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why)
                    + "（连不上库或这条数据源没权限读字典；手写语句与表名提示都不受这一条影响）");
        }
    }
    /**
     * 第 72 轮：⑥ 台看结构时把库里那句建表语句也读回来（{@link SqlConsoleService#tableDdlOn}，第⑪件）。
     *
     * <p><b>为什么不塞进 {@code /table-shape}</b>：三击表名那一下要跟手（结构屏是七档字典视图，一条语句一档），
     * 而建表脚本要多跑几条 {@code DBMS_METADATA}——合在一趟就把跟手的那一趟拖长了。所以这是屏里一颗按钮
     * 点下去才发的一趟。同样<b>不做缓存</b>：库里改了表要当场看得见，和表名提示那份 10 分钟名单不是一条口径。
     *
     * <p>连接照旧走 {@link SqlConsoleService#openReadOnly}：这条通路发不出写操作。每段各自成败，
     * 所以这里只在整条连接开不起来时才回一句顶层错误；连得上就逐段照实回，界面对「库里原文」「按字典拼的」
     * 「没取到」「这一家没这一档」画四种话。
     */
    @GetMapping("/table-ddl")
    public Map<String, Object> tableDdl(@RequestParam long envId, @RequestParam String table,
                                        @RequestParam(required = false) String owner) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table);
        String bad = console.illegalTable(table);
        if (bad != null) return ddlFail(out, bad);
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT * FROM sq_environments WHERE id=?", envId);
        } catch (Exception e) {
            return ddlFail(out, "环境 #" + envId + " 不存在，没向库发任何东西");
        }
        String dbUrl = (String) env.get("db_url");
        if (dbUrl == null || dbUrl.isBlank()) return ddlFail(out, "这条数据源没配数据库 URL，取不了建表语句");
        String dbType = SqlConsoleService.dbTypeOf(env);
        String dbUser = (String) env.get("db_user");
        out.put("dbType", dbType);
        try (Connection conn = SqlConsoleService.openReadOnly(dbUrl, dbUser,
                crypto.decrypt((String) env.get("db_password_enc")))) {
            SqlConsoleService.TableDdl r = console.tableDdlOn(conn, dbType, table, owner, dbUser);
            long db = r.parts().stream().filter(p -> "db".equals(p.source())).count();
            long dict = r.parts().stream().filter(p -> "dict".equals(p.source())).count();
            out.put("ok", true);
            out.put("parts", r.parts());
            out.put("script", r.script());
            out.put("unquoted", r.unquoted());
            out.put("keptQuoted", r.keptQuoted());
            out.put("semis", r.semis());
            out.put("ddlSqls", r.ddlSqls());
            out.put("latencyMs", r.latencyMs());
            out.put("owner", r.owner());
            out.put("kind", r.kind());
            out.put("dbUser", r.dbUser());
            out.put("maxChars", SqlConsoleService.MAX_DDL_CHARS);
            return out;
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("\\s+", " ").trim();
            return ddlFail(out, "建表语句没取到：" + (why.length() > 300 ? why.substring(0, 300) + "…" : why)
                    + "（连不上库或这条数据源没权限读元数据；表结构、列注释与手写语句都不受这一条影响）");
        }
    }
    /** 改表脚本的请求体：对着哪条数据源、哪张表、哪个属主，做哪几条操作（{@link SqlConsoleService.AlterOp}） */
    public record AlterRequest(long envId, String table, String owner, List<SqlConsoleService.AlterOp> ops) {}
    /**
     * 第 74 轮：⑥ 台「编辑表结构」点【预览改动脚本】时发的一趟——把操作清单翻译成这一家库的 ALTER 脚本
     * （{@link SqlConsoleService#tableAlterOn}，第⑬件）。<b>只生成，一条都不碰业务库</b>：连数据库连接都不开，
     * 纯翻译，所以跟手。要不要把脚本发进库，由用户看过预览后走 ⑥ 台既有的整批确认闸（{@code /api/db-hazard-check}
     * ＋ {@code /api/db-test}）决定，与手写 DDL 同一条闸，这里不另开执行通路。
     *
     * <p>权限上归「只读推导 POST」那一档（tester／viewer 都能调）：它不写任何东西，只把用户给的操作翻成文字。
     */
    @PostMapping("/table-alter")
    public Map<String, Object> tableAlter(@RequestBody AlterRequest req) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", req.table());
        String bad = console.illegalTable(req.table());
        if (bad != null) { out.put("ok", false); out.put("error", bad); return out; }
        Map<String, Object> env;
        try {
            env = jdbc.queryForMap("SELECT db_type, db_url FROM sq_environments WHERE id=?", req.envId());
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "环境 #" + req.envId() + " 不存在，没生成脚本");
            return out;
        }
        String dbType = SqlConsoleService.dbTypeOf(env);
        SqlConsoleService.AlterPlan plan = console.tableAlterOn(dbType, req.table(), req.owner(), req.ops());
        out.put("ok", true);
        out.put("dbType", dbType);
        out.put("owner", plan.owner());
        out.put("stmts", plan.stmts());
        out.put("script", plan.script());
        out.put("unsupported", plan.unsupported());
        out.put("latencyMs", plan.latencyMs());
        return out;
    }
    /**
     * 第 74 轮：改表脚本<b>应用成功后</b>作废这张表的列缓存——全工程此前只有写缓存（{@link #writeColumnCache}）
     * 没有删缓存的口，改了表结构后 {@code 别名.} 提示与列注释还会端出 24 小时前的旧列（界面不许端出陈旧的东西）。
     * 这是失效的<b>单一出口</b>：跨属主、跨能力版本把这个名字在这条数据源上的旧行全清，下次三击／提示回库重问。
     *
     * <p>只动平台库 {@code env_column_cache}，不碰业务库。归 tester 写路由（viewer 只读，不能作废缓存）。
     */
    @PostMapping("/invalidate-columns")
    public Map<String, Object> invalidateColumns(@RequestBody Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object eid = body.get("envId");
        if (!(eid instanceof Number)) { out.put("ok", false); out.put("error", "没给数据源 envId，没动缓存"); return out; }
        long envId = ((Number) eid).longValue();
        String bare = SqlConsoleService.bare(String.valueOf(body.get("table")));
        if (bare.isEmpty()) { out.put("ok", false); out.put("error", "表名为空，没动缓存"); return out; }
        try {
            int n = jdbc.update("DELETE FROM sq_column_cache WHERE env_id=? AND table_name=?", envId, bare);
            out.put("ok", true);
            out.put("deleted", n);
            out.put("table", bare);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "缓存没作废：" + e.getMessage());
        }
        return out;
    }
    /**
     * 第 70 轮：三击表名这一趟顺带把列落进平台库——列这一档刚在同一条连接上问过库，就地存下来，
     * {@code 别名.} 提示下一趟直接读这份缓存，业务库一趟都不多问（用户拍板的那条「手动加载」）。
     * <b>问到东西才写</b>：列这一档是 {@code failed}／{@code na}，或这一家根本没表结构通路（SQL Server／openGauss、
     * 屏上没有列这一档）时一律不动旧缓存——「没取到」不能冒充一份能顶 24 小时的结论。
     */
    private void cacheShapeColumns(long envId, String dbType, String table, SqlConsoleService.TableShape r) {
        String bare = SqlConsoleService.bare(table);
        if (bare.isEmpty()) return;
        // 第 71 轮（用户口径「缓存表只需要业务表就行，系统表不需要管」）：库自己的系统对象不落这份缓存
        if (SqlConsoleService.isSystemOwner(dbType, r.owner() == null ? "" : r.owner())) return;
        for (SqlConsoleService.ShapeSection s : r.sections()) {
            if (!"columns".equals(s.key())) continue;
            String status = s.status();
            if ("failed".equals(status) || "na".equals(status)) return;
            List<Map<String, Object>> rows = s.rows();
            String note = "三击表名这一趟顺带加载"
                    + (s.note() == null || s.note().isBlank() ? "" : "；" + s.note());
            writeColumnCache(envId, r.owner() == null ? "" : r.owner(), bare,
                    rows.isEmpty() ? "empty" : "ok", rows, note);
            return;
        }
    }
    private static Map<String, Object> shapeFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("sections", List.of());
        out.put("dictSqls", List.of());
        return out;
    }
    private static Map<String, Object> ddlFail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("parts", List.of());
        out.put("script", "");
        out.put("ddlSqls", List.of());
        return out;
    }
    private static Map<String, Object> fail(Map<String, Object> out, String why) {
        out.put("ok", false);
        out.put("error", why);
        out.put("objects", List.of());
        out.put("count", 0);
        return out;
    }
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mapperRead(Object json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json.toString(), List.class);
        } catch (Exception e) {
            return List.of();
        }
    }
    private String toJson(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }
}
