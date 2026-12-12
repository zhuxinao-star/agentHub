package com.agenthub.ssh;

import com.agenthub.sq.SqJdbc;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * SSH 终端的连接登记（平台库 agenthub.db 里的 ssh_connections）。
 *
 * <p>和 Redis 操作台一样复用 SQL 台的 {@link SqJdbc} 短事务通道。口令、私钥、私钥口令
 * 都只存密文（{@link com.agenthub.sq.CryptoService}）；列表查询只回「有没有」，
 * 密文与明文都不进接口出参。
 */
public final class SshDao {

    private final SqJdbc jdbc;

    public SshDao(SqJdbc jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureSchema() throws SQLException {
        jdbc.update("""
                CREATE TABLE IF NOT EXISTS ssh_connections(
                  id INTEGER PRIMARY KEY AUTOINCREMENT,
                  name TEXT NOT NULL,
                  host TEXT NOT NULL,
                  port INTEGER NOT NULL DEFAULT 22,
                  username TEXT NOT NULL,
                  auth_type TEXT NOT NULL DEFAULT 'password',
                  password_enc TEXT,
                  private_key_enc TEXT,
                  key_passphrase_enc TEXT,
                  timeout_ms INTEGER NOT NULL DEFAULT 15000,
                  created_at INTEGER,
                  updated_at INTEGER)""");
        jdbc.update("CREATE UNIQUE INDEX IF NOT EXISTS idx_ssh_conn_name ON ssh_connections(name)");
    }

    public List<Map<String, Object>> list() throws SQLException {
        return jdbc.queryForList("SELECT id, name, host, port, username, auth_type, timeout_ms, "
                + "CASE WHEN password_enc IS NULL OR password_enc = '' THEN 0 ELSE 1 END AS has_password, "
                + "CASE WHEN private_key_enc IS NULL OR private_key_enc = '' THEN 0 ELSE 1 END AS has_key "
                + "FROM ssh_connections ORDER BY name COLLATE NOCASE, id");
    }

    /** 连一个连接（含密文）：只有服务端内部用，不进接口出参。 */
    public Map<String, Object> get(long id) throws SQLException {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, name, host, port, username, auth_type, password_enc, private_key_enc, "
                        + "key_passphrase_enc, timeout_ms FROM ssh_connections WHERE id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insert(String name, String host, int port, String username, String authType,
                       String passwordEnc, String keyEnc, String passphraseEnc, int timeoutMs) throws SQLException {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO ssh_connections(name, host, port, username, auth_type, password_enc, "
                        + "private_key_enc, key_passphrase_enc, timeout_ms, created_at, updated_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                name, host, port, username, authType, passwordEnc, keyEnc, passphraseEnc, timeoutMs, now, now);
        Long id = jdbc.queryForObject("SELECT MAX(id) FROM ssh_connections", Long.class);
        return id == null ? 0 : id;
    }

    public void update(long id, String name, String host, int port, String username, String authType,
                       String passwordEnc, String keyEnc, String passphraseEnc, int timeoutMs) throws SQLException {
        jdbc.update("UPDATE ssh_connections SET name=?, host=?, port=?, username=?, auth_type=?, "
                        + "password_enc=?, private_key_enc=?, key_passphrase_enc=?, timeout_ms=?, updated_at=? "
                        + "WHERE id=?",
                name, host, port, username, authType, passwordEnc, keyEnc, passphraseEnc, timeoutMs,
                System.currentTimeMillis(), id);
    }

    public void delete(long id) throws SQLException {
        jdbc.update("DELETE FROM ssh_connections WHERE id=?", id);
    }

    /** 名称唯一：exceptId 为 null 表示新增时查重。 */
    public Long findIdByName(String name, Long exceptId) throws SQLException {
        List<Map<String, Object>> rows = exceptId == null
                ? jdbc.queryForList("SELECT id FROM ssh_connections WHERE name=?", name)
                : jdbc.queryForList("SELECT id FROM ssh_connections WHERE name=? AND id<>?", name, exceptId);
        if (rows.isEmpty()) return null;
        Object v = rows.get(0).get("id");
        return v instanceof Number n ? n.longValue() : null;
    }
}
