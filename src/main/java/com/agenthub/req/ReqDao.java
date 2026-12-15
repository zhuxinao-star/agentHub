package com.agenthub.req;

import com.agenthub.sq.SqJdbc;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * 需求台自己的表（req_*）。走 {@link SqJdbc} 的短事务通道，与任务落盘那条连接分开，
 * 不和 {@link com.agenthub.store.Db} 抢锁；表名带 req_ 前缀，与其它模块各归各的。
 */
public final class ReqDao {

    private final SqJdbc jdbc;

    public ReqDao(SqJdbc jdbc) { this.jdbc = jdbc; }

    /** 幂等建表：一条需求一行，落地卡单独一张（列表查询不把大段卡片读出来）。 */
    public void ensureSchema() throws SQLException {
        jdbc.update("""
            CREATE TABLE IF NOT EXISTS req_items(
              id TEXT PRIMARY KEY,
              workspace TEXT NOT NULL,
              title TEXT NOT NULL,
              raw TEXT NOT NULL,
              source TEXT,
              state TEXT NOT NULL,
              session_id TEXT,
              task_id TEXT,
              task_kind TEXT,
              last_error TEXT,
              runs TEXT NOT NULL DEFAULT '[]',
              created_at INTEGER,
              updated_at INTEGER,
              confirmed_at INTEGER)""");
        jdbc.update("CREATE INDEX IF NOT EXISTS idx_req_ws ON req_items(workspace, updated_at)");
        jdbc.update("CREATE INDEX IF NOT EXISTS idx_req_task ON req_items(task_id)");
        jdbc.update("""
            CREATE TABLE IF NOT EXISTS req_cards(
              req_id TEXT PRIMARY KEY,
              version INTEGER NOT NULL,
              card TEXT NOT NULL,
              raw TEXT,
              checks TEXT,
              created_at INTEGER,
              updated_at INTEGER)""");
    }

    public void insert(String id, String workspace, String title, String raw, String source,
                       long now) throws SQLException {
        jdbc.update("INSERT INTO req_items(id,workspace,title,raw,source,state,runs,created_at,updated_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?)",
            id, workspace, title, raw, source, "draft", "[]", now, now);
    }

    public Map<String, Object> get(String id) throws SQLException {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT * FROM req_items WHERE id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> card(String id) throws SQLException {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT * FROM req_cards WHERE req_id=?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> list(String workspace, int limit) throws SQLException {
        if (workspace == null || workspace.isBlank()) {
            return jdbc.queryForList("SELECT * FROM req_items ORDER BY updated_at DESC LIMIT ?", limit);
        }
        return jdbc.queryForList(
            "SELECT * FROM req_items WHERE workspace=? ORDER BY updated_at DESC LIMIT ?",
            workspace, limit);
    }

    /** 回包里的 task_id 是不是某条需求正在等的那一发；收尾钩子按它认领。 */
    public Map<String, Object> byTask(String taskId) throws SQLException {
        if (taskId == null || taskId.isBlank()) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT * FROM req_items WHERE task_id=? ORDER BY updated_at DESC LIMIT 1", taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int setTask(String id, String state, String taskId, String taskKind,
                       String lastError, Long confirmedAt, long now) throws SQLException {
        return jdbc.update("UPDATE req_items SET state=?, task_id=?, task_kind=?, last_error=?, "
            + "confirmed_at=?, updated_at=? WHERE id=?",
            state, taskId, taskKind, lastError, confirmedAt, now, id);
    }

    public int setState(String id, String state, String lastError, Long confirmedAt,
                        long now) throws SQLException {
        return jdbc.update("UPDATE req_items SET state=?, last_error=?, confirmed_at=?, updated_at=? WHERE id=?",
            state, lastError, confirmedAt, now, id);
    }

    public int setSession(String id, String sessionId, long now) throws SQLException {
        return jdbc.update("UPDATE req_items SET session_id=?, updated_at=? WHERE id=?",
            sessionId, now, id);
    }

    public int setRuns(String id, String runsJson, long now) throws SQLException {
        return jdbc.update("UPDATE req_items SET runs=?, updated_at=? WHERE id=?", runsJson, now, id);
    }

    public void saveCard(String id, int version, String cardJson, String raw, String checksJson,
                         long now) throws SQLException {
        jdbc.update("INSERT INTO req_cards(req_id,version,card,raw,checks,created_at,updated_at) "
            + "VALUES(?,?,?,?,?,?,?) "
            + "ON CONFLICT(req_id) DO UPDATE SET version=excluded.version, card=excluded.card, "
            + "raw=excluded.raw, checks=excluded.checks, updated_at=excluded.updated_at",
            id, version, cardJson, raw, checksJson, now, now);
    }

    /** 只改卡片正文（回答问题、填推断答案），版本号沿用库里那份。 */
    public int updateCard(String id, String cardJson, String checksJson, long now) throws SQLException {
        return jdbc.update("UPDATE req_cards SET card=?, checks=?, updated_at=? WHERE req_id=?",
            cardJson, checksJson, now, id);
    }
}
