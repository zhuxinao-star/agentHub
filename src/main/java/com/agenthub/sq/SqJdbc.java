package com.agenthub.sq;

import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQL 台自己的平台库通道（agenthub.db）：数据源、列/函数缓存、设置。
 *
 * <p>为什么不用 {@link com.agenthub.store.Db}：那一份连接被平台写路径捏着一把锁，
 * 元数据缓存的读写会跟任务落盘抢；SQL 台的读写都很短，每次另开一条连接、带 busy_timeout，
 * 与 Db 的 WAL 并存即可。SQL 只出现在本包，参数一律走 PreparedStatement。
 */
public final class SqJdbc {

    private final String url;

    public SqJdbc(Path dbFile) {
        this.url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    }

    private Connection open() throws SQLException {
        Connection c = DriverManager.getConnection(url);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
        }
        return c;
    }

    private static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
    }

    public Map<String, Object> queryForMap(String sql, Object... args) throws SQLException {
        List<Map<String, Object>> rows = queryForList(sql, args);
        if (rows.isEmpty()) throw new SQLException("没有这一行：" + sql);
        return rows.get(0);
    }

    public List<Map<String, Object>> queryForList(String sql, Object... args) throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= n; i++) m.put(md.getColumnLabel(i), rs.getObject(i));
                    out.add(m);
                }
                return out;
            }
        }
    }

    public <T> List<T> queryForList(String sql, Class<T> type, Object... args) throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rs.next()) {
                    Object v = rs.getObject(1);
                    if (v == null) { out.add(null); continue; }
                    // 数值按目标宽窄转一次：SQLite 对 MAX(id) 这类聚合回的是 Integer，
                    // 直接 Class.cast 到 Long 会抛 ClassCastException（曾被外层 catch 吞掉，runId 永远是 0）
                    if ((type == Long.class || type == Integer.class || type == Short.class) && v instanceof Number n) {
                        out.add(type.cast(type == Long.class ? (Object) n.longValue()
                                : type == Integer.class ? (Object) n.intValue() : (Object) n.shortValue()));
                    } else {
                        out.add(type.cast(v));
                    }
                }
                return out;
            }
        }
    }

    public <T> T queryForObject(String sql, Class<T> type, Object... args) throws SQLException {
        List<T> got = queryForList(sql, type, args);
        return got.isEmpty() ? null : got.get(0);
    }

    public int update(String sql, Object... args) throws SQLException {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    /** 建 SQL 台自己的表；幂等。表名带 sq_ 前缀：与平台其它模块各归各的，谁也不读谁的。 */
    public void ensureSchema() throws SQLException {
        try (Connection c = open(); Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("""
                CREATE TABLE IF NOT EXISTS sq_environments(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  name TEXT NOT NULL,
                  db_url TEXT,
                  db_user TEXT,
                  db_password_enc TEXT,
                  db_type TEXT,
                  allow_ddl_commit INTEGER NOT NULL DEFAULT 0,
                  created_at INTEGER,
                  updated_at INTEGER)""");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_sq_env_name ON sq_environments(name)");
            st.execute("""
                CREATE TABLE IF NOT EXISTS sq_column_cache(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  env_id INTEGER NOT NULL,
                  owner_name TEXT NOT NULL DEFAULT '',
                  table_name TEXT NOT NULL,
                  cap_ver INTEGER NOT NULL,
                  status TEXT NOT NULL,
                  columns_json TEXT NOT NULL DEFAULT '[]',
                  col_count INTEGER NOT NULL DEFAULT 0,
                  note TEXT,
                  refreshed_at TEXT NOT NULL DEFAULT (datetime('now', 'localtime')),
                  refreshed_ms INTEGER NOT NULL DEFAULT 0,
                  UNIQUE (env_id, owner_name, table_name, cap_ver))""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS sq_routine_cache(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  env_id INTEGER NOT NULL,
                  cap_ver INTEGER NOT NULL,
                  status TEXT NOT NULL,
                  db_type TEXT,
                  routines_json TEXT NOT NULL DEFAULT '[]',
                  routine_count INTEGER NOT NULL DEFAULT 0,
                  truncated INTEGER NOT NULL DEFAULT 0,
                  note TEXT,
                  sys_rule TEXT,
                  refreshed_at TEXT NOT NULL DEFAULT (datetime('now', 'localtime')),
                  refreshed_ms INTEGER NOT NULL DEFAULT 0,
                  UNIQUE (env_id, cap_ver))""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS sq_settings(
                  key TEXT PRIMARY KEY,
                  value TEXT)""");
            // 执行留痕：只留「哪条数据源、什么语句、成没成、几毫秒、几行」，供结果区那枚「最近执行」回看；
            // 不存结果集快照——那是测试平台的口径，SQL 台不需要，也不该把业务数据再抄一份进平台库。
            st.execute("""
                CREATE TABLE IF NOT EXISTS sq_runs(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  env_id INTEGER NOT NULL,
                  sql TEXT NOT NULL,
                  ok INTEGER NOT NULL,
                  rows INTEGER NOT NULL DEFAULT 0,
                  latency_ms INTEGER NOT NULL DEFAULT 0,
                  error TEXT,
                  created_at INTEGER NOT NULL)""");
        }
    }
}
