package com.agenthub.orchest;

import com.agenthub.sq.SqJdbc;

import java.sql.SQLException;

/**
 * 会话上的「方案 → 实现」偏好（第九十七批）：这条会话是不是每次都先出方案、方案段默认用哪家、点名哪个模型。
 *
 * <p>为什么不写进 sessions 表：那张表的读写都在 {@code store/Db} 里（那个文件带着分隔符字节，常规手段进不去改），
 * 与其为几列去动它，不如自己开一张小表——键是会话号，会话删了这里留一行孤儿也无妨（没人再读它）。
 * 走 {@link SqJdbc} 的短事务通道（参数绑定），与任务落盘那条连接分开。没勾过方案的会话在这里没有行。
 */
public final class ChainPrefs {

    /**
     * {@code plan}＝这条会话先出方案再做；{@code planner} null/空＝用 config 的 chain.planner；
     * {@code plannerModel} null/空＝方案段用它自己通道的默认模型（不是开发段那个模型）。
     */
    public record Plan(boolean plan, String planner, String plannerModel) {
        public static final Plan OFF = new Plan(false, null, null);
    }

    private final SqJdbc jdbc;

    public ChainPrefs(SqJdbc jdbc) throws SQLException {
        this.jdbc = jdbc;
        jdbc.update("CREATE TABLE IF NOT EXISTS session_chain_prefs("
            + "session_id TEXT PRIMARY KEY, plan INTEGER NOT NULL DEFAULT 0, planner TEXT, planner_model TEXT)");
        // 第九十七批补：老库那张表只有 plan / planner 两列，缺哪列补哪列。SQLite 的 ADD COLUMN 没有
        // IF NOT EXISTS，重复执行会抛「duplicate column name」，这里按「已经补过了」吞掉即可。
        try {
            jdbc.update("ALTER TABLE session_chain_prefs ADD COLUMN planner_model TEXT");
        } catch (Exception ignore) { /* 列已存在 */ }
    }

    public Plan get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Plan.OFF;
        try {
            var row = jdbc.queryForMap("SELECT plan, planner, planner_model FROM session_chain_prefs WHERE session_id = ?", sessionId);
            Object p = row.get("plan");
            return new Plan(p != null && ((Number) p).intValue() != 0,
                clean(row.get("planner")), clean(row.get("planner_model")));
        } catch (Exception e) {
            return Plan.OFF;   // 读不到就按「没勾方案」走，不让一次读失败挡住下发
        }
    }

    public void set(String sessionId, boolean plan, String planner, String plannerModel) {
        String w = clean(planner);
        String m = clean(plannerModel);
        try {
            if (!plan && w == null && m == null) {
                jdbc.update("DELETE FROM session_chain_prefs WHERE session_id = ?", sessionId);
                return;
            }
            jdbc.update("INSERT INTO session_chain_prefs(session_id, plan, planner, planner_model) VALUES(?, ?, ?, ?) "
                + "ON CONFLICT(session_id) DO UPDATE SET plan = excluded.plan, planner = excluded.planner, "
                + "planner_model = excluded.planner_model",
                sessionId, plan ? 1 : 0, w, m);
        } catch (Exception ignore) {
            // 写不进去只是「下次打开会话时这个勾不记得」，不该让下发失败
        }
    }

    private static String clean(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }
}
