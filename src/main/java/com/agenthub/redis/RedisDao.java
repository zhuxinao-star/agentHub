package com.agenthub.redis;

import com.agenthub.sq.SqJdbc;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Redis 操作台的连接登记（平台库 agenthub.db 里的 redis_connections）。
 *
 * <p>复用 SQL 台的 {@link SqJdbc} 通道：它本来就是「平台库短事务」的通用入口，
 * 再开一套 SQLite 连接没有意义。表名带 redis_ 前缀，与 sq_* 各归各的。
 * 口令只存密文（{@link com.agenthub.sq.CryptoService}），列表查询从不带 password_enc。
 */
public final class RedisDao {

    private final SqJdbc jdbc;

    public RedisDao(SqJdbc jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureSchema() throws SQLException {
        jdbc.update("""
                CREATE TABLE IF NOT EXISTS redis_connections(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  name TEXT NOT NULL,
                  host TEXT NOT NULL,
                  port INTEGER NOT NULL DEFAULT 6379,
                  username TEXT,
                  password_enc TEXT,
                  db_index INTEGER NOT NULL DEFAULT 0,
                  timeout_ms INTEGER NOT NULL DEFAULT 5000,
                  created_at INTEGER,
                  updated_at INTEGER)""");
        jdbc.update("CREATE UNIQUE INDEX IF NOT EXISTS idx_redis_conn_name ON redis_connections(name)");
    }

    public List<Map<String, Object>> list() throws SQLException {
        return jdbc.queryForList("SELECT id, name, host, port, username, db_index, timeout_ms, "
                + "CASE WHEN password_enc IS NULL OR password_enc = '' THEN 0 ELSE 1 END AS has_password "
                + "FROM redis_connections ORDER BY id");
    }

    /** 连一个连接（含密文）：只有服务端内部用，不进接口出参。 */
    public Map<String, Object> get(long id) throws SQLException {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, host, port, username, password_enc, db_index, timeout_ms "
                        + "FROM redis_connections WHERE id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insert(String name, String host, int port, String username, String passwordEnc,
                       int dbIndex, int timeoutMs) throws SQLException {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO redis_connections(name, host, port, username, password_enc, db_index, "
                        + "timeout_ms, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
                name, host, port, username, passwordEnc, dbIndex, timeoutMs, now, now);
        Long id = jdbc.queryForObject("SELECT MAX(id) FROM redis_connections", Long.class);
        return id == null ? 0 : id;
    }

    public void update(long id, String name, String host, int port, String username, String passwordEnc,
                       int dbIndex, int timeoutMs) throws SQLException {
        jdbc.update("UPDATE redis_connections SET name=?, host=?, port=?, username=?, password_enc=?, "
                        + "db_index=?, timeout_ms=?, updated_at=? WHERE id=?",
                name, host, port, username, passwordEnc, dbIndex, timeoutMs,
                System.currentTimeMillis(), id);
    }

    public void delete(long id) throws SQLException {
        jdbc.update("DELETE FROM redis_connections WHERE id=?", id);
    }

    /** 名称唯一：null 表示新增时查重。 */
    public Long findIdByName(String name, Long exceptId) throws SQLException {
        List<Map<String, Object>> rows = exceptId == null
                ? jdbc.queryForList("SELECT id FROM redis_connections WHERE name=?", name)
                : jdbc.queryForList("SELECT id FROM redis_connections WHERE name=? AND id<>?", name, exceptId);
        if (rows.isEmpty()) return null;
        Object v = rows.get(0).get("id");
        return v instanceof Number n ? n.longValue() : null;
    }
}
