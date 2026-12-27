package com.agenthub.store;

import com.agenthub.core.Models;
import com.agenthub.core.Models.AgentEvent;
import com.agenthub.core.Models.Task;
import com.agenthub.core.Models.TaskState;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** SQLite 单文件存储（agenthub.db）。WAL + 忙等超时；写路径加锁，虚拟线程下安全。 */
public final class Db {
    private static final Logger LOG = LoggerFactory.getLogger(Db.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Connection conn;
    private final ReentrantLock lock = new ReentrantLock();

    public Db(Path dbFile) throws SQLException {
        conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("""
                CREATE TABLE IF NOT EXISTS tasks(
                  id TEXT PRIMARY KEY, parent_id TEXT, session_id TEXT, prompt TEXT, agent_id TEXT, model TEXT, workdir TEXT,
                  state TEXT, budget_zero INTEGER, allow_write INTEGER DEFAULT 0,
                  result TEXT, error TEXT, error_kind TEXT,
                  cost_usd REAL DEFAULT 0, tokens_in INTEGER DEFAULT 0, tokens_out INTEGER DEFAULT 0,
                  patch_file TEXT,
                  created_at INTEGER, started_at INTEGER, finished_at INTEGER)""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS events(
                  id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT, type TEXT,
                  text TEXT, data TEXT, ts INTEGER)""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_task ON events(task_id, id)");
            st.execute("""
                CREATE TABLE IF NOT EXISTS approvals(
                  id TEXT PRIMARY KEY, task_id TEXT, title TEXT, options TEXT,
                  state TEXT, decision TEXT, created_at INTEGER, resolved_at INTEGER)""");
            // 「始终允许」缓存：agent 侧记的授权随子进程一起没了（每任务一个新进程、一个新 agent session），
            // 所以由平台记。键里带上 allow_write——但匹配是非对称的（见 findGrants）：写档任务里记下的
            // 授权也覆盖只读任务的同类请求，反过来不行；否则用户勾着写档点的「始终允许」在只读档任务里
            // 全部失忆，同一批操作反复弹屏（实测 s-44cf42a3：写档档记的 Write 授权没接住只读任务的
            // Write 请求，又弹了一次）。hits 记自动放行命中了几次，
            // 界面上要看得出哪条真的在起作用、哪条是攒着没用的。
            // 键里为什么带 resource：授权要有个「范围」才知道覆盖到哪儿。现在范围＝这条任务的工作目录
            // （Agent 碰的路径在工作区之外时才按那个路径所在目录记，见 ApprovalService.grantScope）；
            // 空串＝整个工作区，命令类工具（没有文件路径）落的就是这一档。
            // 只按「agent+目录+工具+写档」放行会太宽（模型现编的不存在的路径也被放行过，t-61811704），
            // 但按「文件所在目录」记又太窄——一份工作区里换个目录就再弹一次（实测 s-44cf42a3 弹了 5 次），
            // 所以范围取工作区，越界的那道防线改由「路径是不是真的」来守（ApprovalService.realPath）。
            st.execute("""
                CREATE TABLE IF NOT EXISTS grants(
                  id INTEGER PRIMARY KEY AUTOINCREMENT, agent_id TEXT, workdir TEXT, tool TEXT,
                  option_id TEXT, allow_write INTEGER, created_at INTEGER, last_used_at INTEGER DEFAULT 0,
                  hits INTEGER DEFAULT 0, resource TEXT NOT NULL DEFAULT '',
                  UNIQUE(agent_id, workdir, tool, allow_write, resource))""");
            // 关键指标落盘（用户要求：以后定位问题不必重跑）。一行一任务，随任务生命周期 upsert。
            // tokens_cache / tool_* / model / tools 这六列可为 NULL：NULL＝这个版本之前跑的任务没采集，
            // 不等于 0（0 会被读成"一次工具都没用"、"一个字都没命中缓存"）。
            st.execute("""
                CREATE TABLE IF NOT EXISTS metrics(
                  task_id TEXT PRIMARY KEY, agent_id TEXT, state TEXT, error_kind TEXT,
                  queue_wait_ms INTEGER, run_ms INTEGER, first_output_ms INTEGER,
                  tokens_in INTEGER, tokens_out INTEGER, tokens_cache INTEGER, cost_usd REAL,
                  exit_code INTEGER, http_status INTEGER,
                  stdout_bytes INTEGER, stderr_bytes INTEGER, frames INTEGER, events INTEGER,
                  approval_wait_ms INTEGER, allow_write INTEGER, archive TEXT,
                  model TEXT, tool_calls INTEGER, tool_ok INTEGER, tool_fail INTEGER, tools TEXT,
                  updated_at INTEGER)""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_metrics_agent ON metrics(agent_id, updated_at)");
            // 工作区＝用户登记过的工程目录（界面上的「项目列表」），路径唯一，重复添加只更新名字/备注。
            st.execute("""
                CREATE TABLE IF NOT EXISTS workspaces(
                  id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, path TEXT UNIQUE, note TEXT,
                  memory TEXT,
                  added_at INTEGER, last_used_at INTEGER DEFAULT 0, use_count INTEGER DEFAULT 0,
                  hidden INTEGER DEFAULT 0)""");
            // 会话＝一个工作区下的一串连续提问（claude/ChatGPT 那种侧栏结构）；
            // memory 存平台压缩出来的滚动摘要，原文消息在 messages 表。
            st.execute("""
                CREATE TABLE IF NOT EXISTS sessions(
                  id TEXT PRIMARY KEY, workspace_path TEXT, title TEXT, agent_id TEXT, model TEXT,
                  memory TEXT, sum_upto INTEGER DEFAULT 0,
                  budget_zero INTEGER DEFAULT 0, allow_write INTEGER DEFAULT 0,
                  fanout INTEGER DEFAULT 0, fanout_agents TEXT, chain INTEGER DEFAULT 0, review_agent TEXT,
                  created_at INTEGER, updated_at INTEGER)""");
            st.execute("""
                CREATE TABLE IF NOT EXISTS messages(
                  id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT, role TEXT, task_id TEXT,
                  content TEXT, ts INTEGER, ctx INTEGER DEFAULT 1)""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id)");
            // 全局记忆（公约数）：跨工作区都带的规范，用户从别的工具导进来。单行表。
            st.execute("CREATE TABLE IF NOT EXISTS global_memory(id INTEGER PRIMARY KEY, content TEXT, updated_at INTEGER)");
            // 附加可读目录（第四十五批）：工作区之外、用户点名允许 Agent 读的目录。
            // path 存 PathKey 归一后的绝对路径（唯一，重复登记只更新那一行）；这一项只放宽「读」，
            // 写文件仍然只在任务工作区内——两件事分开放，才不会变成"登记一个目录就能往那儿写"。
            st.execute("""
                CREATE TABLE IF NOT EXISTS read_dirs(
                  id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT UNIQUE, added_at INTEGER)""");
            // agent 侧自己的会话号：ACP 通道每任务起一个新子进程，但 session 存在它自己的磁盘上，
            // 记下这个号下一轮就能 resume/load，而不是每轮 session/new 让 agent 从头再读一遍仓库。
            // 键里带 cwd：同一条平台会话换目录跑（或走 worktree 隔离）时，agent 那边的会话不属于这个目录，
            // 必须当作没有断点，绝不能把别处的上下文接过来。
            st.execute("""
                CREATE TABLE IF NOT EXISTS acp_sessions(
                  session_id TEXT, agent_id TEXT, acp_session_id TEXT, cwd TEXT,
                  new_session_reply TEXT, updated_at INTEGER,
                  PRIMARY KEY(session_id, agent_id))""");
            st.execute("CREATE INDEX IF NOT EXISTS idx_sessions_ws ON sessions(workspace_path, updated_at DESC)");
            migrate(st);
        }
        widenGrantScopes();
    }

    /** 一行授权（升级授权范围时用）。 */
    private record GrantRow(long id, String agentId, String workdir, String tool, int allowWrite,
                             String optionId, String resource, int hits, long createdAt, long lastUsedAt) { }

    /**
     * 老授权升级：把「范围＝文件所在目录」的授权改成「范围＝这个工作区」。
     *
     * <p>平台最早只按「agent+目录+工具+写档」记，点一次「始终允许」等于把整个工作区都放了，
     * 结果模型现编的一个不存在的路径也跟着被放行（t-61811704）。后来改成按文件所在目录记，
     * 越界是拦住了，却让一份工作区里换个目录再弹一次（实测 s-44cf42a3：用户连点 5 次「始终允许」，
     * 5 个文件分在 5 个兄弟目录上，于是弹了 5 次）。
     *
     * <p>现在的口径是「范围＝工作区」＋「自动放行前查路径是不是真的」
     * （见 {@link com.agenthub.authz.ApprovalService#realPath}），老数据得跟上，
     * 否则用户当年点的「始终允许」还是只盖住一个目录。这条升级只动
     * <b>范围落在自己工作目录里</b>的行：工作区外的路径（用户单独点过同意的那些）保持原样，
     * 不许借升级之名扩权。
     *
     * <p>同一把键（agent+目录+工具+写档+范围）撞在一起时合并成一行：命中次数相加、
     * 记住时间取最早、最近命中时间取最晚，删掉多余那行——界面上「撤销」按行来，
     * 留五行范围一模一样的授权，用户得撤销五次才关得掉。
     */
    private void widenGrantScopes() {
        int changed = txn(c -> {
            List<GrantRow> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id,agent_id,workdir,tool,allow_write,option_id,resource,hits,created_at,last_used_at "
                        + "FROM grants")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(new GrantRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getInt(8),
                        rs.getLong(9), rs.getLong(10)));
                }
            }
            Map<String, List<GrantRow>> groups = new LinkedHashMap<>();
            Map<String, String> scopeOf = new LinkedHashMap<>();
            for (GrantRow r : rows) {
                String res = r.resource == null ? "" : r.resource.trim();
                String newRes = res;
                if (!res.isEmpty() && r.workdir != null && !r.workdir.isBlank()
                        && com.agenthub.core.PathKey.isUnder(r.workdir, res)) newRes = r.workdir;
                String key = r.agentId + ' ' + r.workdir + ' ' + r.tool + ' ' + r.allowWrite + ' ' + newRes;
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
                scopeOf.put(key, newRes);
            }
            int n = 0;
            for (Map.Entry<String, List<GrantRow>> e : groups.entrySet()) {
                List<GrantRow> g = e.getValue();
                String newRes = scopeOf.get(e.getKey());
                GrantRow keep = g.get(0);
                for (GrantRow r : g) if (r.hits > keep.hits || (r.hits == keep.hits && r.id < keep.id)) keep = r;
                if (g.size() > 1) {
                    int sum = 0; long created = Long.MAX_VALUE, last = 0;
                    for (GrantRow r : g) { sum += r.hits; created = Math.min(created, r.createdAt); last = Math.max(last, r.lastUsedAt); }
                    try (PreparedStatement ps = c.prepareStatement(
                            "UPDATE grants SET resource=?,hits=?,created_at=?,last_used_at=? WHERE id=?")) {
                        ps.setString(1, newRes); ps.setInt(2, sum); ps.setLong(3, created);
                        ps.setLong(4, last); ps.setLong(5, keep.id); ps.executeUpdate();
                    }
                    for (GrantRow r : g) {
                        if (r.id == keep.id) continue;
                        try (PreparedStatement ps = c.prepareStatement("DELETE FROM grants WHERE id=?")) {
                            ps.setLong(1, r.id); ps.executeUpdate();
                        }
                    }
                    n += g.size() - 1;
                } else {
                    String res = keep.resource == null ? "" : keep.resource.trim();
                    if (!res.equals(newRes)) {
                        try (PreparedStatement ps = c.prepareStatement("UPDATE grants SET resource=? WHERE id=?")) {
                            ps.setString(1, newRes); ps.setLong(2, keep.id); ps.executeUpdate();
                        }
                        n++;
                    }
                }
            }
            return n;
        });
        if (changed > 0) {
            LOG.info("授权范围升级：{} 条老授权的范围从「文件所在目录」改成「工作区」"
                + "（工作区外的范围保持原样，不扩权）", changed);
        }
    }

    /** 老库升级：v0.1 没有 allow_write / error_kind；v0.4 加 tasks.model、tasks.session_id、workspaces.memory。 */
    private static void migrate(Statement st) {
        try {
            Set<String> have = new HashSet<>();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(tasks)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("allow_write")) st.execute("ALTER TABLE tasks ADD COLUMN allow_write INTEGER DEFAULT 0");
            if (!have.contains("error_kind")) st.execute("ALTER TABLE tasks ADD COLUMN error_kind TEXT");
            if (!have.contains("model")) st.execute("ALTER TABLE tasks ADD COLUMN model TEXT");
            if (!have.contains("session_id")) st.execute("ALTER TABLE tasks ADD COLUMN session_id TEXT");
            if (!have.contains("run_dir")) st.execute("ALTER TABLE tasks ADD COLUMN run_dir TEXT");
            if (!have.contains("stage")) st.execute("ALTER TABLE tasks ADD COLUMN stage TEXT");
            if (!have.contains("review_agent")) st.execute("ALTER TABLE tasks ADD COLUMN review_agent TEXT");
            if (!have.contains("inject_brief")) st.execute("ALTER TABLE tasks ADD COLUMN inject_brief INTEGER");
            if (!have.contains("skills")) st.execute("ALTER TABLE tasks ADD COLUMN skills TEXT");
            // 第七十九批：ACP 会话模式（deveco 的 build/plan/goal）。老库补 NULL＝没点名，行为与升级前一致。
            if (!have.contains("mode")) st.execute("ALTER TABLE tasks ADD COLUMN mode TEXT");
            st.execute("CREATE INDEX IF NOT EXISTS idx_tasks_session ON tasks(session_id, created_at)");
            have.clear();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(workspaces)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("memory")) st.execute("ALTER TABLE workspaces ADD COLUMN memory TEXT");
            // 第五十二批「隐藏工作区」：老库补这一列＝默认 0（看得见）。隐藏是用户后加的意愿，
            // 升级不许替任何人预先隐掉一个目录。
            if (!have.contains("hidden")) st.execute("ALTER TABLE workspaces ADD COLUMN hidden INTEGER DEFAULT 0");
            // 会话执行档（v0.9.3）：赛马名单与串联档从「工作台那一次勾选」抬到「这条会话」上，
            // 老库这三列补默认值＝没赛马、没串联，行为与升级前一致。
            have.clear();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(sessions)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("fanout")) st.execute("ALTER TABLE sessions ADD COLUMN fanout INTEGER DEFAULT 0");
            if (!have.contains("fanout_agents")) st.execute("ALTER TABLE sessions ADD COLUMN fanout_agents TEXT");
            if (!have.contains("chain")) st.execute("ALTER TABLE sessions ADD COLUMN chain INTEGER DEFAULT 0");
            if (!have.contains("review_agent")) st.execute("ALTER TABLE sessions ADD COLUMN review_agent TEXT");
            // 第七十九批：会话级 ACP 模式（null＝通道默认）。
            if (!have.contains("mode")) st.execute("ALTER TABLE sessions ADD COLUMN mode TEXT");
            // 指标扩列（v0.9.3）：工具调用次数/成败、缓存命中 token、这次实际用的模型。
            // 老库补 NULL/0＝升级前的任务这两项没采集，界面上要显示「未采集」而不是 0，
            // 因为 0 会被读成"这家 Agent 一次工具都没用"。
            have.clear();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(metrics)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("tokens_cache")) st.execute("ALTER TABLE metrics ADD COLUMN tokens_cache INTEGER");
            if (!have.contains("model")) st.execute("ALTER TABLE metrics ADD COLUMN model TEXT");
            if (!have.contains("tool_calls")) st.execute("ALTER TABLE metrics ADD COLUMN tool_calls INTEGER");
            if (!have.contains("tool_ok")) st.execute("ALTER TABLE metrics ADD COLUMN tool_ok INTEGER");
            if (!have.contains("tool_fail")) st.execute("ALTER TABLE metrics ADD COLUMN tool_fail INTEGER");
            if (!have.contains("tools")) st.execute("ALTER TABLE metrics ADD COLUMN tools TEXT");
            // 通道自己报的额外口径（平台 Agent 的轮次/改动数/命令数、执行器的校验轮数……）专用列装不下，
            // 以前只留在运行档案的 meta.json 里，指标面板一个字都不显示——读起来像"这条通道没报"。
            // 补一列 JSON，界面按中文表 MET_ZH 补行；没有专用列的指标从此不再静默丢失。
            if (!have.contains("extra")) st.execute("ALTER TABLE metrics ADD COLUMN extra TEXT");
            // 授权表加「资源范围」：SQLite 改不了建表时内联的 UNIQUE，所以整表重建。
            // 老行的 resource 一律补空串，含义＝整个工作区——与升级前逐字一致，
            // 不偷偷收窄用户已经点出来的放行范围（要收窄由他在界面上撤销后重点）。
            have.clear();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(grants)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("resource")) {
                st.execute("""
                    CREATE TABLE grants_new(
                      id INTEGER PRIMARY KEY AUTOINCREMENT, agent_id TEXT, workdir TEXT, tool TEXT,
                      option_id TEXT, allow_write INTEGER, created_at INTEGER, last_used_at INTEGER DEFAULT 0,
                      hits INTEGER DEFAULT 0, resource TEXT NOT NULL DEFAULT '',
                      UNIQUE(agent_id, workdir, tool, allow_write, resource))""");
                st.execute("INSERT INTO grants_new(id,agent_id,workdir,tool,option_id,allow_write,"
                    + "created_at,last_used_at,hits,resource) "
                    + "SELECT id,agent_id,workdir,tool,option_id,allow_write,created_at,"
                    + "COALESCE(last_used_at,0),COALESCE(hits,0),'' FROM grants");
                st.execute("DROP TABLE grants");
                st.execute("ALTER TABLE grants_new RENAME TO grants");
            }
            // 会话消息：老库没有 ctx 列（＝这条要不要喂给下一轮当历史原文）。
            // 加列的同时把库里已经存着的脏回答就地标掉：失败回复与分类器标签都不该再进上下文，
            // 否则用户下次追问，模型看到的"上次就是这么答的"是一行 User Safety: safe。
            have.clear();
            boolean addedCtx = false;
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(messages)")) {
                while (rs.next()) have.add(rs.getString("name"));
            }
            if (!have.contains("ctx")) {
                st.execute("ALTER TABLE messages ADD COLUMN ctx INTEGER DEFAULT 1");
                addedCtx = true;
            }
            if (addedCtx) {
                int byErr = st.executeUpdate(
                    "UPDATE messages SET ctx=0 WHERE role='assistant' AND content LIKE '（这次没有成功）%'");
                int byLabel = 0;
                try (ResultSet rs = st.executeQuery(
                        "SELECT id, content FROM messages WHERE role='assistant' AND ctx=1")) {
                    List<String> junk = new ArrayList<>();
                    while (rs.next()) {
                        if (com.agenthub.core.ModelSanity.looksLikeLabel(rs.getString("content"))) {
                            junk.add(String.valueOf(rs.getLong("id")));
                        }
                    }
                    if (!junk.isEmpty()) {
                        // id 是自己库里读出来的 long，拼进 IN 列表没有注入面
                        byLabel = st.executeUpdate("UPDATE messages SET ctx=0 WHERE id IN ("
                            + String.join(",", junk) + ")");
                    }
                }
                if (byErr + byLabel > 0) {
                    LOG.info("历史消息标为不入上下文：失败回复 {} 条、分类器标签 {} 条", byErr, byLabel);
                }
            }
        } catch (SQLException ignore) { /* 已是新库 */ }
    }

    /**
     * 一段要在 JDBC 连接上跑的 SQL。只作为 {@link #txn} 的形参出现，外面没人直接实现它——
     * 拿到 {@code Connection} 就等于拿到那把串行化锁的钥匙，必须让 {@code throws SQLException}
     * 原样传出去，由 {@code txn} 统一包成 RuntimeException，免得实现方在里层 catch 掉一半、写一半。
     */
    public interface Sql<T> { T apply(Connection c) throws SQLException; }
    /**
     * 全类唯一的取连接入口：整进程共用一条 JDBC 连接，所以任何一段 SQL 都得先拿这把锁。
     * 直接 conn.* 写 SQL 的调用点等于绕过串行化——异常也只会被 SQLite 报成"database is locked"，
     * 事后根本查不出是谁在并发。SQL 里抛出的 SQLException 一律包成 RuntimeException 往外走，
     * 调用方不许在这里 catch 后继续（写了半行比整行没写更坏）。
     */
    public <T> T txn(Sql<T> f) {
        lock.lock();
        try { return f.apply(conn); }
        catch (SQLException e) { throw new RuntimeException(e); }
        finally { lock.unlock(); }
    }

    // ---------- tasks ----------
    public void insertTask(Task t) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO tasks(id,parent_id,session_id,prompt,agent_id,model,mode,workdir,state,budget_zero,allow_write,created_at,stage,inject_brief,skills) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, t.id); ps.setString(2, t.parentId); ps.setString(3, t.sessionId);
            ps.setString(4, t.prompt);
            ps.setString(5, t.agentId); ps.setString(6, t.model); ps.setString(7, t.mode);
            ps.setString(8, t.workdir);
            ps.setString(9, t.state.name());
            ps.setInt(10, t.budgetZero ? 1 : 0); ps.setInt(11, t.allowWrite ? 1 : 0); ps.setLong(12, t.createdAt);
            ps.setString(13, t.stage);
            // 三态：NULL＝跟随配置，0＝这条点名不注入，1＝点名要注入（别把"没配"写成 0）
            if (t.injectBrief == null) ps.setNull(14, java.sql.Types.INTEGER);
            else ps.setInt(14, t.injectBrief ? 1 : 0);
            if (t.skills == null || t.skills.isEmpty()) ps.setNull(15, java.sql.Types.VARCHAR);
            else ps.setString(15, JSON.writeValueAsString(t.skills));
            ps.executeUpdate(); } catch (Exception e) { throw new RuntimeException(e); } return null; });
    }
    /**
     * 状态与产出写回。用量用 MAX 累积：状态流转（queued/running/succeeded）常带 0，
     * 直接赋值会把 usage 事件已经记下的 tokens/cost 冲成 0。
     * started_at 的判定要带 IS NULL：老库的列没有默认值，未开始的行是 NULL 而不是 0，
     * 只写 =0 的话 CASE 永远不成立，起跑时间就一直空着（界面的「起」和赛马耗时都会跟着失真）。
     */
    public boolean updateTaskState(String id, TaskState st, String result, String error,
                                   double costUsd, long tokIn, long tokOut, String patchFile) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE tasks SET state=?, result=COALESCE(?,result), error=COALESCE(?,error), " +
            "cost_usd=MAX(cost_usd,?), tokens_in=MAX(tokens_in,?), tokens_out=MAX(tokens_out,?), patch_file=COALESCE(?,patch_file), " +
            "started_at=CASE WHEN ?='running' AND (started_at IS NULL OR started_at=0) THEN ? ELSE started_at END, " +
            "finished_at=CASE WHEN ? IN ('succeeded','failed','cancelled') THEN ? ELSE finished_at END " +
            "WHERE id=? AND state NOT IN ('succeeded','failed','cancelled')")) {
            ps.setString(1, st.name()); ps.setString(2, result); ps.setString(3, error);
            ps.setDouble(4, costUsd); ps.setLong(5, tokIn); ps.setLong(6, tokOut); ps.setString(7, patchFile);
            ps.setString(8, st.name()); ps.setLong(9, System.currentTimeMillis());
            ps.setString(10, st.name()); ps.setLong(11, System.currentTimeMillis());
            ps.setString(12, id);
            return ps.executeUpdate() > 0;
        } catch (java.sql.SQLException e) { throw new RuntimeException(e); } });
    }

    /** 用户明确重跑时把已终态的任务重新打开；只有这里（外加 resetStageRun）能改终态。
     *  返回 false＝那条已经是非终态，调用方不必再写 running。 */
    public boolean reopenTask(String id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE tasks SET state='queued', finished_at=NULL " +
            "WHERE id=? AND state IN ('succeeded','failed','cancelled')")) {
            ps.setString(1, id);
            return ps.executeUpdate() > 0;
        } catch (java.sql.SQLException e) { throw new RuntimeException(e); } });
    }
    /** 库里没有这条 id 就回 **null**，不是回一个空 Task：调用方靠 null 判「任务不存在」→ 界面 404。 */
    public Task getTask(String id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT * FROM tasks WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? mapTask(rs) : null; } } });
    }
    /** 任务列表窗口。limit 是刻意的上限，不是漏了分页——列表页只要最近那几十条，
     *  全量拉会把每个任务的 prompt 全文一起带出来。 */
    public List<Task> listTasks(int limit) { return listTasks(limit, null); }

    /**
     * 同上，多一个「只取这一条会话」的档位：sessionId 非空＝按 session_id 过滤，
     * 带回来的自然包含它的分段（父子同 session_id）。
     * 这一档是给界面「只看当前会话」用的。以前是前端先取全局最近 60 行再自己筛，
     * 会话的轮次一老出那 60 行就显示成「0 轮 · 这条会话还没有跑过一轮」——
     * 库里 4 轮 8 条消息好好躺着，看着却像被平台删了（实测 s-221810cd）。
     * 判"这条会话有没有跑过"只能问库，不能问一个全局窗口的余量。
     */
    public List<Task> listTasks(int limit, String sessionId) {
        final boolean scoped = sessionId != null && !sessionId.isBlank();
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            scoped ? "SELECT * FROM tasks WHERE session_id=? ORDER BY created_at DESC LIMIT ?"
                   : "SELECT * FROM tasks ORDER BY created_at DESC LIMIT ?")) {
            int i = 1;
            if (scoped) ps.setString(i++, sessionId);
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) { List<Task> l = new ArrayList<>(); while (rs.next()) l.add(mapTask(rs)); return l; } } });
    }
    /** 子任务按 created_at **正序**：赛马的席位顺序与串联的阶段顺序就是提交顺序，
     *  倒序会让「第一段/第二段」在界面上调个头。没有子任务回空表。 */
    /** 列表页/看板只要状态与成本时用的轻查询：不读 prompt/result 这些大字段（overview 每 10 秒一次）。 */
    public List<Task> taskMeta(int limit) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT id,state,cost_usd FROM tasks ORDER BY created_at DESC LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<Task> l = new ArrayList<>();
                while (rs.next()) {
                    Task t = new Task();
                    t.id = rs.getString("id");
                    t.state = TaskState.valueOf(rs.getString("state"));
                    t.costUsd = rs.getDouble("cost_usd");
                    l.add(t);
                }
                return l; } } });
    }
    /** 只读一条任务的状态（SSE 轮询判终态用）：不把 result 等大字段带出来。 */
    public String taskState(String id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT state FROM tasks WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; } } });
    }
    public List<Task> children(String parentId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM tasks WHERE parent_id=? ORDER BY created_at")) {
            ps.setString(1, parentId);
            try (ResultSet rs = ps.executeQuery()) { List<Task> l = new ArrayList<>(); while (rs.next()) l.add(mapTask(rs)); return l; } } });
    }
    /**
     * 一行 results 装回一个 Task。两件事不许改：
     * ① injectBrief 走 getObject 判 null——三态里 NULL＝「跟随配置」，用 getInt 会把 NULL 读成 0＝「点名不注入」；
     * ② state 用 valueOf 硬解，库里出现没见过的状态名就是脏数据，让它抛，不要静默兜成某个态。
     * 老库缺列由 migrate() 补齐，所以这里不再逐列 try/catch。
     */
    private static Task mapTask(ResultSet rs) throws SQLException {
        Task t = new Task();
        t.id = rs.getString("id"); t.parentId = rs.getString("parent_id");
        t.sessionId = rs.getString("session_id"); t.prompt = rs.getString("prompt");
        t.agentId = rs.getString("agent_id"); t.model = rs.getString("model");
        t.mode = rs.getString("mode");
        t.workdir = rs.getString("workdir");
        t.state = TaskState.valueOf(rs.getString("state")); t.budgetZero = rs.getInt("budget_zero") == 1;
        t.result = rs.getString("result"); t.error = rs.getString("error");
        t.costUsd = rs.getDouble("cost_usd"); t.tokensIn = rs.getLong("tokens_in"); t.tokensOut = rs.getLong("tokens_out");
        t.patchFile = rs.getString("patch_file");
        t.allowWrite = rs.getInt("allow_write") == 1;
        t.errorKind = rs.getString("error_kind");
        t.runDir = rs.getString("run_dir");
        t.stage = rs.getString("stage");
        t.reviewAgent = rs.getString("review_agent");
        Object ib = rs.getObject("inject_brief");
        t.injectBrief = ib == null ? null : ((Number) ib).intValue() == 1;
        String sk = rs.getString("skills");
        if (sk != null && !sk.isBlank()) {
            try { t.skills = JSON.readValue(sk, new TypeReference<List<String>>() { }); }
            catch (Exception e) { throw new SQLException("tasks.skills 解析失败: " + sk, e); }
        }
        t.createdAt = rs.getLong("created_at"); t.startedAt = rs.getLong("started_at"); t.finishedAt = rs.getLong("finished_at");
        return t;
    }

    /** 失败时补记错误分类码（Errors.classify 的 kind），界面据此给处置建议。 */
    public void setTaskErrorKind(String id, String kind) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET error_kind=? WHERE id=?")) {
            ps.setString(1, kind); ps.setString(2, id); ps.executeUpdate(); } return null; });
    }

    /** 独立工作树开好后回填：workdir 仍是用户的工作区，run_dir 是这次真正执行的目录。 */
    public void setTaskRunDir(String id, String runDir) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET run_dir=? WHERE id=?")) {
            ps.setString(1, runDir); ps.setString(2, id); ps.executeUpdate(); } return null; });
    }

    /** 串联父任务记下「这一条链的审查段实际用哪家」：开发段跑完再起审查段时必须用同一家，
     * 否则开工事件说了一套、真正执行又换了一套（界面上就成了谎话）。 */
    public void setTaskReviewAgent(String id, String agentId) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET review_agent=? WHERE id=?")) {
            ps.setString(1, agentId); ps.setString(2, id); ps.executeUpdate(); } return null; });
    }

    /** 重跑某一段后整条链可能转为成功：上一轮遗留的失败文案必须清掉，不能挂在成功的任务上。 */
    public void clearTaskError(String id) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET error=NULL, error_kind=NULL WHERE id=?")) {
            ps.setString(1, id); ps.executeUpdate(); } return null; });
    }

    /**
     * 串联（W3）某一段单独重跑前清场：把这一段的产出/用量/时间清回未执行，段行本身保留。
     * 保留段行是刻意的——事件时间线从不删，重跑历史全在，界面才看得清"这是第二段又跑了一次"；
     * 而 result/cost 这类「本轮产出」字段必须清零，否则上一轮的旧结论会混进这一轮里被当成新答案。
     */
    public void resetStageRun(String id, String agentId, boolean allowWrite) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE tasks SET state='queued', agent_id=?, allow_write=?, result=NULL, error=NULL, error_kind=NULL, " +
            "cost_usd=0, tokens_in=0, tokens_out=0, patch_file=NULL, started_at=NULL, finished_at=NULL, run_dir=NULL WHERE id=?")) {
            ps.setString(1, agentId); ps.setBoolean(2, allowWrite); ps.setString(3, id);
            ps.executeUpdate(); } return null; });
    }

    /**
     * 删一条任务：连带 events / metrics / approvals 一起删，避免孤儿行混进统计。
     * 赛马父任务要把它名下所有子任务一并删掉（否则子任务在列表里成为无主的「孤儿子任务」）。
     * 运行档案目录由调用方（TaskService）决定删不删——这里只管库。
     * @return 删掉的 tasks 行数（含子任务）
     */
    public int deleteTaskCascade(String id) {
        return txn(c -> {
            List<String> ids = new ArrayList<>();
            ids.add(id);
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM tasks WHERE parent_id=?")) {
                ps.setString(1, id);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) ids.add(rs.getString(1)); }
            }
            String ph = String.join(",", ids.stream().map(x -> "?").toList());
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM events WHERE task_id IN (" + ph + ")")) {
                bind(ps, ids, 1); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM metrics WHERE task_id IN (" + ph + ")")) {
                bind(ps, ids, 1); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM approvals WHERE task_id IN (" + ph + ")")) {
                bind(ps, ids, 1); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM tasks WHERE id IN (" + ph + ")")) {
                bind(ps, ids, 1); return ps.executeUpdate(); }
        });
    }
    /** 把 ids 逐个绑到从 from 开始的占位符上（IN (?,?...) 用）。
     *  调用方必须先按 ids.size() 生成同样多的问号——两边数量不一致 SQLite 直接报错，
     *  这也是不用字符串拼接 id 的原因：id 是外部传进来的。 */
    private static void bind(PreparedStatement ps, List<String> ids, int from) throws SQLException {
        for (int i = 0; i < ids.size(); i++) ps.setString(from + i, ids.get(i));
    }

    /** 清理：只删终态（成功/失败/已取消）任务，执行中与待审批的一律不碰。 */
    public int purgeTerminalTasks() {
        return txn(c -> {
            List<String> ids = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id FROM tasks WHERE state IN ('succeeded','failed','cancelled')")) {
                while (rs.next()) ids.add(rs.getString(1));
            }
            int n = 0;
            for (String id : ids) n += deleteTaskCascade(id);
            return n;
        });
    }

    /** 按状态列出任务 id（清理归档目录时用；purge 只要终态）。 */
    public List<String> taskIdsByState(Set<TaskState> states) {
        String in = states.stream().map(s -> "'" + s.name() + "'").reduce((a, b) -> a + "," + b).orElse("''");
        return txn(c -> { List<String> l = new ArrayList<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id FROM tasks WHERE state IN (" + in + ")")) {
                while (rs.next()) l.add(rs.getString(1)); }
            return l; });
    }

    /**
     * 没结束、且**点名要用这一家**的任务 id（删通道前的闸门用）。
     * 不能退回「有任何任务在跑就拒绝」：那会让一条跑着的无关任务挡住这次删除，
     * 用户看到的却是「等跑完再删」——明明两家毫不相干。
     * 赛马子任务在提交那一刻就各自写好了 agent_id（见 TaskService 先定席再落库），
     * 所以 agent_id 与 review_agent 两列就能覆盖整份名单，不必再去猜会话里的 CSV 名单。
     */
    public List<String> busyTaskIdsUsingAgent(Set<TaskState> states, String agent) {
        String in = states.stream().map(s -> "'" + s.name() + "'").reduce((a, b) -> a + "," + b).orElse("''");
        return txn(c -> { List<String> l = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM tasks WHERE state IN (" + in + ") AND (agent_id=? OR review_agent=?)")) {
                ps.setString(1, agent); ps.setString(2, agent);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) l.add(rs.getString(1)); } }
            return l; });
    }

    /**
     * 某个会话跑出来的任务 id（删会话时可连带删档案用）。
     * 只给**父任务**：赛马子任务与串联段由 deleteTaskCascade 顺着 parent_id 一起收，
     * 这里列两遍会把同一个档案目录删两次。
     */
    public List<String> rootTaskIdsBySession(String sessionId) {
        return txn(c -> { List<String> l = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM tasks WHERE session_id=? AND parent_id IS NULL ORDER BY created_at")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) l.add(rs.getString(1)); } }
            return l; });
    }

    /**
     * 这条会话里还有没有没跑到终态的根任务。
     * 排队只认这一行：赛马的参赛席、串联的审查段都挂在父任务下面，父任务终态时它们一定也已经收尾，
     * 所以这里只看 {@code parent_id IS NULL}，不会因为某个分段刚结束就误判会话空了。
     */
    public boolean hasLiveRootTask(String sessionId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT 1 FROM tasks WHERE session_id=? AND parent_id IS NULL "
                + "AND state NOT IN ('succeeded','failed','cancelled') LIMIT 1")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); } } });
    }

    /** 在某个工作目录跑出来的任务 id（同上：只列父任务）。 */
    public List<String> rootTaskIdsByWorkdir(String workdir) {
        return txn(c -> { List<String> l = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM tasks WHERE workdir=? AND parent_id IS NULL ORDER BY created_at")) {
                ps.setString(1, workdir);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) l.add(rs.getString(1)); } }
            return l; });
    }

    // ---------- metrics（关键指标落盘） ----------
    /**
     * 一行指标。用命名对象而不是二十几个位置参数：调用点排错一个顺序就把耗时写进 token 列，
     * 这种事发生过（老签名 19 个参数没人能肉眼核对）。字段默认 null＝这一项没采集，
     * 别用 0 顶替——0 在界面上是"一次工具都没用"的意思。
     */
    public static final class MetricRow {
        public final String taskId;
        public String agentId, state, errorKind, model, toolsJson, archive;
        public Long queueWaitMs, runMs, firstOutputMs, tokIn, tokOut, tokCache;
        public Double costUsd;
        public Long exitCode, httpStatus, stdoutBytes, stderrBytes, frames, events, approvalWaitMs;
        public Long toolCalls, toolOk, toolFail;
        public String extraJson;      // 没有专用列的通道自报口径（JSON），界面补行用
        public Boolean allowWrite;
        public MetricRow(String taskId) { this.taskId = taskId; }
    }

    /**
     * metrics 表的写入列清单——占位符个数由它推导，不再手敲问号。
     * 之前"26 列 / 27 个问号"和"26 列 / 25 个问号"两次都是手数列数数错的，
     * 而且失败只落在 WARN 日志里，界面看不出来，指标整列静默缺失。
     */
    private static final String[] METRIC_COLS = {
        "task_id", "agent_id", "state", "error_kind", "queue_wait_ms", "run_ms", "first_output_ms",
        "tokens_in", "tokens_out", "tokens_cache", "cost_usd", "exit_code", "http_status",
        "stdout_bytes", "stderr_bytes", "frames", "events", "approval_wait_ms", "allow_write",
        "archive", "model", "tool_calls", "tool_ok", "tool_fail", "tools", "extra", "updated_at" };
    private static final String METRIC_INSERT =
        "INSERT INTO metrics(" + String.join(",", METRIC_COLS) + ") VALUES("
            + String.join(",", java.util.Collections.nCopies(METRIC_COLS.length, "?")) + ")";

    /** 写一行指标；先删后插＝"没传的列就是 NULL"，重跑一轮也不留上一轮的旧值。 */
    public void upsertMetric(MetricRow r) {
        txn(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM metrics WHERE task_id=?")) {
                ps.setString(1, r.taskId); ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(METRIC_INSERT)) {
                int i = 1;
                ps.setString(i++, r.taskId); ps.setString(i++, r.agentId);
                ps.setString(i++, r.state); ps.setString(i++, r.errorKind);
                setLong(ps, i++, r.queueWaitMs); setLong(ps, i++, r.runMs); setLong(ps, i++, r.firstOutputMs);
                setLong(ps, i++, r.tokIn); setLong(ps, i++, r.tokOut); setLong(ps, i++, r.tokCache);
                if (r.costUsd == null) ps.setNull(i++, java.sql.Types.REAL); else ps.setDouble(i++, r.costUsd);
                setLong(ps, i++, r.exitCode); setLong(ps, i++, r.httpStatus);
                setLong(ps, i++, r.stdoutBytes); setLong(ps, i++, r.stderrBytes);
                setLong(ps, i++, r.frames); setLong(ps, i++, r.events); setLong(ps, i++, r.approvalWaitMs);
                if (r.allowWrite == null) ps.setNull(i++, java.sql.Types.INTEGER);
                else ps.setInt(i++, r.allowWrite ? 1 : 0);
                ps.setString(i++, r.archive); ps.setString(i++, r.model);
                setLong(ps, i++, r.toolCalls); setLong(ps, i++, r.toolOk); setLong(ps, i++, r.toolFail);
                ps.setString(i++, r.toolsJson); ps.setString(i++, r.extraJson);
                ps.setLong(i, System.currentTimeMillis());
                if (i != METRIC_COLS.length)   // 绑定顺序与列清单一旦对不上，宁可当场炸也不要写半行
                    throw new IllegalStateException("指标写入的绑定数对不上：绑到 " + i + "，列有 " + METRIC_COLS.length);
                ps.executeUpdate(); }
            return null; });
    }
    /** null → 写 NULL，非 null → 写数字。**这里绝不把 null 当 0 写**：0 在指标面板上是有语义的
     *  （"一次工具都没用"、"退出码 0"），把"没采集"写成 0 就把缺口读成了结论。 */
    private static void setLong(PreparedStatement ps, int idx, Long v) throws java.sql.SQLException {
        if (v == null) ps.setNull(idx, java.sql.Types.INTEGER); else ps.setLong(idx, v);
    }

    /** 指标概览：总数/成功率/耗时分位/成本/token/工具调用，供界面「运行指标」面板。
     *  条数与成功率按所有落盘行（含赛马/串联的编排父任务，界面上一轮就是一条）；
     *  成本、token、工具次数只按「真正执行的那几条」加总——父任务的成本本来就是各家之和，
     *  再算一遍就等于把一次赛马的钱数两次。
     *  「最近 window 条」这一层必须在聚合之前切好：以前这几条 SQL 写成 `… FROM metrics WHERE … ORDER BY … LIMIT ?`，
     *  带着 SUM 的聚合查询里 LIMIT 切的是**结果行**（永远一行），于是界面写着"最近 200 条"、
     *  数字却是全库累计（B4）。现在统一成先子查询取最近 window 条、再在外层聚合/分组，
     *  按 Agent、按模型、按错误类别三张分解表跟顶上那几格读的是同一个窗口。 */
    public Map<String, Object> metricsSummary(int window) {
        return txn(c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT state, COUNT(*) n FROM " +
                "(SELECT state FROM metrics ORDER BY updated_at DESC LIMIT ?) GROUP BY state")) {
                ps.setInt(1, window);
                Map<String, Long> byState = new TreeMap<>();
                long total = 0;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        byState.merge(String.valueOf(rs.getString("state")), rs.getLong("n"), Long::sum);
                        total += rs.getLong("n");
                    }
                }
                long ok = byState.getOrDefault("succeeded", 0L);
                out.put("window", window);
                out.put("total", total);
                out.put("byState", byState);
                out.put("successRate", total == 0 ? null : Math.round(ok * 1000.0 / total) / 10.0);
            }
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) n, SUM(cost_usd) cost, SUM(tokens_in) tin, SUM(tokens_out) tout, " +
                "SUM(tokens_cache) tcache, SUM(tool_calls) tc, SUM(tool_ok) tok, SUM(tool_fail) tf, " +
                "SUM(CASE WHEN tool_calls IS NULL THEN 1 ELSE 0 END) tunc FROM " +
                "(SELECT * FROM metrics WHERE agent_id NOT LIKE 'orchestrator:%' " +
                "ORDER BY updated_at DESC LIMIT ?)")) {
                ps.setInt(1, window);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long tin = rs.getLong("tin"), tout = rs.getLong("tout");
                        out.put("execRuns", rs.getLong("n"));
                        out.put("costUsd", Math.round(rs.getDouble("cost") * 1e6) / 1e6);
                        out.put("tokensIn", tin); out.put("tokensOut", tout);
                        out.put("tokensCache", rs.getLong("tcache"));
                        out.put("tokens", tin + tout);
                        out.put("toolCalls", rs.getLong("tc")); out.put("toolOk", rs.getLong("tok"));
                        out.put("toolFail", rs.getLong("tf"));
                        // 「没采集」必须单独报数：这几条是升级前跑的任务，显示成 0 次会被读成"一次工具都没用"
                        out.put("toolUncollected", rs.getLong("tunc"));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT run_ms FROM metrics WHERE run_ms>0 ORDER BY updated_at DESC LIMIT ?")) {
                ps.setInt(1, window);
                List<Long> runs = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) runs.add(rs.getLong(1)); }
                Collections.sort(runs);
                out.put("runP50Ms", pct(runs, 0.50));
                out.put("runP95Ms", pct(runs, 0.95));
                out.put("runMaxMs", runs.isEmpty() ? null : runs.get(runs.size() - 1));
            }
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT agent_id, COUNT(*) n, SUM(CASE WHEN state='succeeded' THEN 1 ELSE 0 END) ok, " +
                "AVG(run_ms) avg_run, SUM(cost_usd) cost, SUM(tokens_in+tokens_out) tok, " +
                "SUM(tokens_cache) tcache, SUM(tool_calls) tc, SUM(tool_fail) tf " +
                "FROM (SELECT * FROM metrics WHERE agent_id NOT LIKE 'orchestrator:%' " +
                "ORDER BY updated_at DESC LIMIT ?) GROUP BY agent_id ORDER BY n DESC")) {
                ps.setInt(1, window);
                List<Map<String, Object>> per = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("agentId", rs.getString(1)); m.put("runs", rs.getLong(2));
                        m.put("succeeded", rs.getLong(3)); m.put("avgRunMs", Math.round(rs.getDouble(4)));
                        m.put("costUsd", Math.round(rs.getDouble(5) * 1e6) / 1e6);
                        m.put("tokens", rs.getLong(6)); m.put("tokensCache", rs.getLong(7));
                        m.put("toolCalls", rs.getLong(8)); m.put("toolFail", rs.getLong(9));
                        per.add(m);
                    }
                }
                out.put("perAgent", per);
            }
            // 按实际用的模型分组：点名的模型和真正抽中的模型不是一回事（组名派发会换），
            // 所以这一列记的是通道回报的实际模型名；没回报的归到「未回报模型」而不是混进别家。
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT COALESCE(model,'（通道没回报模型名）') mm, COUNT(*) n, SUM(cost_usd) cost, " +
                "SUM(tokens_in) tin, SUM(tokens_out) tout, SUM(tokens_cache) tcache, " +
                "SUM(CASE WHEN state='succeeded' THEN 1 ELSE 0 END) ok, AVG(run_ms) avg_run " +
                "FROM (SELECT * FROM metrics WHERE agent_id NOT LIKE 'orchestrator:%' " +
                "ORDER BY updated_at DESC LIMIT ?) WHERE model IS NOT NULL " +
                "GROUP BY mm ORDER BY n DESC LIMIT 20")) {
                ps.setInt(1, window);
                List<Map<String, Object>> per = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("model", rs.getString(1)); m.put("runs", rs.getLong(2));
                        m.put("succeeded", rs.getLong(7));
                        m.put("costUsd", Math.round(rs.getDouble(3) * 1e6) / 1e6);
                        m.put("tokensIn", rs.getLong(4)); m.put("tokensOut", rs.getLong(5));
                        m.put("tokensCache", rs.getLong(6));
                        m.put("avgRunMs", Math.round(rs.getDouble(8)));
                        per.add(m);
                    }
                }
                out.put("perModel", per);
            }
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT error_kind, COUNT(*) n FROM " +
                "(SELECT error_kind FROM metrics ORDER BY updated_at DESC LIMIT ?) " +
                "WHERE error_kind IS NOT NULL AND error_kind<>'null' " +
                "GROUP BY error_kind ORDER BY n DESC LIMIT 10")) {
                ps.setInt(1, window);
                List<Map<String, Object>> errs = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("kind", rs.getString(1)); m.put("count", rs.getLong(2));
                        errs.add(m);
                    }
                }
                out.put("errorKinds", errs);
            }
            return out;
        });
    }

    /**
     * 最近 window 条任务里的每工具明细 JSON 原文（一任务一条）。
     * 存的是 {"工具名":[次,成,败]}，合并要按名字累加——这是 JSON 不是标量列，
     * SQL 聚合不了，所以只把原文取出来，合并交给调用方。
     * 编排父任务行排除：它是各家之和，并进「按工具」会把一次调用数成两次。
     */
    public List<String> toolsJsonIn(int window) {
        return txn(c -> { List<String> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT tools FROM metrics WHERE tools IS NOT NULL AND agent_id NOT LIKE 'orchestrator:%' " +
                "ORDER BY updated_at DESC LIMIT ?")) {
                ps.setInt(1, window);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(rs.getString(1)); }
            } catch (Exception e) { LOG.warn("读取每工具明细失败: {}", e.toString()); }
            return out; });
    }

    /** 单条任务的全部指标列，列名原样透出给界面。
     *  **没有这一行回空 Map（不是回一串 0）**——界面按"这个任务还没落指标"渲染，
     *  按列取值的代码要能区分"列不存在 / 列是 NULL / 列的值是 0"三种情况。 */
    public Map<String, Object> metricFor(String taskId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT * FROM metrics WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Map.of();
                Map<String, Object> m = new LinkedHashMap<>();
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) m.put(md.getColumnName(i), rs.getObject(i));
                return m;
            } } });
    }

    /**
     * 同一家通道最近成功任务「真正执行」用了多久（run_ms），给会话里那条进度概览估还要等多久。
     * <p>只统计 state='succeeded' 且有 run_ms 的行：失败/取消的时长是被掐断那一刻，
     * 拿它估正常一轮会系统性偏短；run_ms 不含排队（排队另有一列 queue_wait_ms）。
     * model 给了就优先按「同一家 + 同一模型」切；这类样本不足 {@code minModelN} 条就退回只看通道，
     * 并在 {@code basis} 里说清楚估的到底是谁——不许把两种口径混成一句"这家通道通常 xx"。
     * <p>样本不足照实回 {@code n}，绝不拿 0 冒充"通常 0 毫秒"；界面自己决定不做估计。
     */
    public Map<String, Object> runStats(String agentId, String model, int window, int minModelN) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agentId", agentId);
        out.put("model", model);
        if (agentId == null || agentId.isBlank()) {
            out.put("basis", "none"); out.put("n", 0);
            return out;
        }
        return txn(c -> {
            List<Long> agentRuns = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                "SELECT run_ms FROM metrics WHERE agent_id=? AND state='succeeded' AND run_ms>0 " +
                "ORDER BY updated_at DESC LIMIT ?")) {
                ps.setString(1, agentId); ps.setInt(2, window);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) agentRuns.add(rs.getLong(1)); }
            } catch (Exception e) {
                LOG.warn("读取通道历史耗时失败 {}: {}", agentId, e.toString());
            }
            List<Long> modelRuns = new ArrayList<>();
            if (model != null && !model.isBlank()) {
                try (PreparedStatement ps = c.prepareStatement(
                    "SELECT run_ms FROM metrics WHERE agent_id=? AND model=? AND state='succeeded' AND run_ms>0 " +
                    "ORDER BY updated_at DESC LIMIT ?")) {
                    ps.setString(1, agentId); ps.setString(2, model); ps.setInt(3, window);
                    try (ResultSet rs = ps.executeQuery()) { while (rs.next()) modelRuns.add(rs.getLong(1)); }
                } catch (Exception e) {
                    LOG.warn("读取通道+模型历史耗时失败 {} {}: {}", agentId, model, e.toString());
                }
            }
            boolean byModel = modelRuns.size() >= minModelN;
            List<Long> pick = byModel ? modelRuns : agentRuns;
            Collections.sort(pick);
            out.put("basis", pick.isEmpty() ? "none" : (byModel ? "agent+model" : "agent"));
            out.put("n", pick.size());
            out.put("p25Ms", pct(pick, 0.25));
            out.put("p50Ms", pct(pick, 0.50));
            out.put("p75Ms", pct(pick, 0.75));
            out.put("maxMs", pick.isEmpty() ? null : pick.get(pick.size() - 1));
            return out;
        });
    }

    /** 分位数：sorted 必须是**已升序**的表（调用点自己排）。空表回 **null**＝这一档没有样本，
     *  绝不能回 0——0 会被界面读成"最快那批任务耗时 0 毫秒"。 */
    private static Long pct(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return null;
        int idx = (int) Math.min(sorted.size() - 1, Math.ceil(p * sorted.size()) - 1);
        return sorted.get(Math.max(0, idx));
    }

    // ---------- events ----------
    /** 追加一条事件，返回它的自增序号（SSE 续播与"看到第几条"的游标都用这个号）。
     *  data 传 JSON 文本或 null，**这一层不解析也不校验**：事件的形状由各 adapter 决定，
     *  库里存的就是当时收到的原样，事后排查才有据可依。拿不到自增号时回 0（调用方不能拿 0 当游标用）。 */
    public long appendEvent(String taskId, String type, String text, String data) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO events(task_id,type,text,data,ts) VALUES(?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, taskId); ps.setString(2, type); ps.setString(3, text);
            ps.setString(4, data); ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
            try (ResultSet g = ps.getGeneratedKeys()) { return g.next() ? g.getLong(1) : 0L; } } });
    }
    /** 改写已落库事件的**正文**（序号与类型不动）。用在"先落一条占位、跑完再回填"的地方，
     *  比如事件先记下来、正文要等归档或汇总才知道。只改 text，不动 ts，时间线顺序保持稳定。 */
    public void updateEventText(long seq, String text) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE events SET text=? WHERE id=?")) {
            ps.setString(1, text); ps.setLong(2, seq); ps.executeUpdate(); } return null; });
    }
    /**
     * 一条任务最新的那条事件（列表页用）。执行中的任务在列表里也得说清"最新一步是什么"，
     * 否则界面只剩一个「执行中」，等于让人开盲盒。
     */
    public Map<String, Object> lastEvent(String taskId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT type,text,ts FROM events WHERE task_id=? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                String t = rs.getString("text");
                if (t != null && t.length() > 200) t = t.substring(0, 200) + "…";
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", rs.getString("type")); m.put("text", t); m.put("ts", rs.getLong("ts"));
                return m; } } });
    }
    /**
     * 一条任务最近一条指定类型事件附带的 data（JSON 文本）。全文对比要拿交付物当时的基线 commit，
     * 那个号只存在 artifact 事件里——任务跑完 HEAD 可能又动了，用实时 HEAD 会把基线读错。
     */
    public String lastEventData(String taskId, String type) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT data FROM events WHERE task_id=? AND type=? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, taskId); ps.setString(2, type);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; } } });
    }

    /** 一条任务一共落了多少条事件（时间线在跑时用它显示"已收 N 条"）。 */
    public int countEvents(String taskId) {        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT COUNT(*) FROM events WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; } } });
    }
    /** 取 id **严格大于** after 的事件，按 id 正序最多 limit 条——SSE 补发/断线重连的游标就是它。
     *  after 传已交付过的最大序号，所以重复调用不会漏也不会重；首次进页面传 0 就是从头播。 */
    public List<AgentEvent> eventsAfter(String taskId, long after, int limit) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM events WHERE task_id=? AND id>? ORDER BY id LIMIT ?")) {
            ps.setString(1, taskId); ps.setLong(2, after); ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<AgentEvent> l = new ArrayList<>();
                while (rs.next()) l.add(new AgentEvent(rs.getLong("id"), rs.getString("task_id"),
                    rs.getString("type"), rs.getString("text"), rs.getString("data"), rs.getLong("ts")));
                return l; } } });
    }

    // ---------- 崩溃恢复 ----------
    /**
     * 启动清扫：进程重启后，上一代停在非终态的任务不可能再有进展（子进程随父进程一起没了），
     * 留在界面上就是永远转圈的「假执行中」。把它们标 failed + error_kind=interrupted，
     * 并把悬空的审批置为 expired，审批中心不会出现点不动的卡片。
     * @return 被清扫的任务 id
     */
    public List<String> sweepOrphans(String reason) {
        long now = System.currentTimeMillis();
        List<String> ids = txn(c -> {
            List<String> found = new ArrayList<>();
            try (Statement st = c.createStatement()) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT id FROM tasks WHERE state IN ('draft','routed','queued','running','awaiting_approval')")) {
                    while (rs.next()) found.add(rs.getString(1));
                }
                if (found.isEmpty()) return found;
                st.executeUpdate("UPDATE tasks SET state='failed', error='" + reason.replace("'", "''")
                    + "', error_kind='interrupted', finished_at=" + now
                    + " WHERE state IN ('draft','routed','queued','running','awaiting_approval')");
                st.executeUpdate("UPDATE metrics SET state='failed', error_kind='interrupted' WHERE state NOT IN"
                    + " ('succeeded','failed','cancelled')");
                st.executeUpdate("UPDATE approvals SET state='expired', decision='interrupted', resolved_at=" + now
                    + " WHERE state='pending'");
            }
            return found;
        });
        // 只写分类码，展示文案由界面按 kind 取（store 不掺呈现文本）
        for (String id : ids) appendEvent(id, "error", reason, "{\"kind\":\"interrupted\"}");
        return ids;
    }

    // ---------- approvals ----------
    public void insertApproval(String id, String taskId, String title, String optionsJson) {
        insertApproval(id, taskId, title, optionsJson, "pending", null);
    }

    /** state=auto 的那条是平台按已记住的授权直接放行的，没有等人点，落库时就把结局一起写进去。 */
    public void insertApproval(String id, String taskId, String title, String optionsJson,
                               String state, String decision) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO approvals(id,task_id,title,options,state,decision,created_at,resolved_at) VALUES(?,?,?,?,?,?,?,?)")) {
            long now = System.currentTimeMillis();
            boolean settled = decision != null;
            ps.setString(1, id); ps.setString(2, taskId); ps.setString(3, title);
            ps.setString(4, optionsJson); ps.setString(5, state); ps.setString(6, decision);
            ps.setLong(7, now);
            if (settled) ps.setLong(8, now); else ps.setNull(8, java.sql.Types.INTEGER);
            ps.executeUpdate(); } return null; });
    }
    /** 写回处置结果（用户点的选项 + 终态：approved/rejected/expired 等），resolved_at 一起落。
     *  resolved_at 只在这里写：超时和崩溃清扫走的也是这条，所以"什么时候结束"永远有值，
     *  审批中心的耗时统计不会遇到 NULL。 */
    public boolean resolveApproval(String id, String decision, String state) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE approvals SET decision=?, state=?, resolved_at=? WHERE id=? AND state='pending'")) {
            ps.setString(1, decision); ps.setString(2, state);
            ps.setLong(3, System.currentTimeMillis()); ps.setString(4, id);
            return ps.executeUpdate() > 0;
        } catch (java.sql.SQLException e) { throw new RuntimeException(e); } });
    }
    /** 还在等人点的审批（最多 100 条，最近优先）。没有就回空表——空表是"没有待审批"，
     *  与"有但读不出来"是两回事，后者根本不会走到这里（SQL 失败会抛出）。 */
    public List<String[]> pendingApprovals() {
        return approvalsWhere("WHERE state='pending' ORDER BY created_at DESC LIMIT 100");
    }

    /** 含已处置的：审批页要展示「最近处置」，让每次放行/拒绝/超时都能对账。 */
    public List<String[]> recentApprovals(int limit) {
        return approvalsWhere("ORDER BY created_at DESC LIMIT " + Math.max(1, Math.min(limit, 500)));
    }

    /** 审批表的通用读法。**tail 只由本类两处硬编码拼出来**（pending / recent），
     *  不接任何外部入参——这里用的是 Statement 而不是 PreparedStatement，一旦把用户输入接进来就是注入。
     *  返回的定长 8 位数组按位取：0=id 1=taskId 2=title 3=options(JSON) 4=state 5=created_at 6=decision 7=resolved_at；
     *  6 没处置时是 null，7 没处置时是字符串 "0"（long 读不出来就是 0）——这两个"没有"长得不一样，调用方别混用。 */
    private List<String[]> approvalsWhere(String tail) {
        return txn(c -> { try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT id,task_id,title,options,state,created_at,decision,resolved_at"
                    + " FROM approvals " + tail)) {
            List<String[]> l = new ArrayList<>();
            while (rs.next()) l.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), String.valueOf(rs.getLong(6)), rs.getString(7),
                String.valueOf(rs.getLong(8))});
            return l; } });
    }

    // ---------- grants（「始终允许」缓存）----------
    /** 记一条授权；同键（agent+目录+资源范围+工具+写档）重复点只刷新时间，不堆重复行。 */
    public void upsertGrant(String agentId, String workdir, String tool, String optionId,
                            boolean allowWrite, String resource) {
        String res = resource == null ? "" : resource;
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO grants(agent_id,workdir,tool,option_id,allow_write,created_at,resource) "
                + "VALUES(?,?,?,?,?,?,?) "
                + "ON CONFLICT(agent_id,workdir,tool,allow_write,resource) "
                + "DO UPDATE SET option_id=excluded.option_id, created_at=excluded.created_at")) {
            ps.setString(1, agentId); ps.setString(2, workdir); ps.setString(3, tool);
            ps.setString(4, optionId); ps.setInt(5, allowWrite ? 1 : 0);
            ps.setLong(6, System.currentTimeMillis()); ps.setString(7, res);
            ps.executeUpdate(); } return null; });
    }

    /**
     * 同键（agent+目录+工具）下已记住的授权，返回 {id, 回给 agent 的 optionId, 资源范围}。
     * 一次点选会按资源目录各留一行，所以这里给的是候选名单，「这一条请求到底命中哪一行」由
     * {@link com.agenthub.authz.ApprovalService} 按范围判，SQL 里不掺路径语义。
     * <p>allow_write 按 {@code >=} 非对称匹配：allowWrite=1 的请求只吃写档档记下的授权（>=1），
     * allowWrite=0 的请求两档都吃（>=0）。「允许写档」是更宽的信任，宽里记下的窄操作理应沿用；
     * 反方向（只读档记下的去放行写档任务）仍然各记各的，绝不放大。原先是严格相等，
     * 结果写档档的授权在只读任务里一条都接不住，同一批操作换个任务档位就重新弹屏。
     */
    public List<String[]> findGrants(String agentId, String workdir, String tool, boolean allowWrite) {
        if (isBlankKey(agentId) || isBlankKey(workdir) || isBlankKey(tool)) return List.of();
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT id,option_id,resource FROM grants WHERE agent_id=? AND workdir=? AND tool=? AND allow_write>=?")) {
            ps.setString(1, agentId); ps.setString(2, workdir); ps.setString(3, tool);
            ps.setInt(4, allowWrite ? 1 : 0);
            try (ResultSet rs = ps.executeQuery()) {
                List<String[]> l = new ArrayList<>();
                while (rs.next()) l.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
                return l; } } });
    }

    /** 自动放行一次就记一次命中：界面上「hits=0」的那条要能看出来是攒着没起过作用。 */
    public void touchGrant(String id) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE grants SET hits=hits+1, last_used_at=? WHERE id=?")) {
            ps.setLong(1, System.currentTimeMillis()); ps.setString(2, id);
            ps.executeUpdate(); } return null; });
    }

    /** 授权总表（授权管理页）。按 **hits 降序**排：真正替用户免掉过弹窗的排前面，
     *  hits=0 的那些＝"记住了但还没起过作用"，界面要能一眼分开这两种。
     *  上限 500 条：一张授权表不可能比这还大，真要治理应该走「清空」。
     *  定长 10 位：0=id 1=agent 2=workdir 3=tool 4=optionId 5=allow_write 6=created_at 7=last_used_at 8=hits 9=resource。 */
    public List<String[]> listGrants() {
        return txn(c -> { try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT id,agent_id,workdir,tool,option_id,allow_write,"
                    + "created_at,last_used_at,hits,resource FROM grants ORDER BY hits DESC, created_at DESC LIMIT 500")) {
            List<String[]> l = new ArrayList<>();
            while (rs.next()) l.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(9), rs.getString(10)});
            return l; } });
    }

    /** 撤一条授权。返回删掉的行数：**0＝这条 id 本来就不在**（页面刷新过），不是失败。 */
    public int deleteGrant(long id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("DELETE FROM grants WHERE id=?")) {
            ps.setLong(1, id); return ps.executeUpdate(); } });
    }

    /** 清空全部授权，返回删掉的行数（0 是合法结果：本来就一条都没有）。
     *  只碰 grants——工作区、会话、任务的历史留痕都不在该按钮的语义里。 */
    public int clearGrants() {
        return txn(c -> { try (Statement st = c.createStatement()) { return st.executeUpdate("DELETE FROM grants"); } });
    }

    private static boolean isBlankKey(String s) { return s == null || s.isBlank(); }

    // ---------- workspaces ----------
    private static Models.Workspace mapWs(ResultSet rs) throws SQLException {

        return new Models.Workspace(rs.getLong("id"), rs.getString("name"), rs.getString("path"),
            rs.getString("note"), rs.getString("memory"),
            rs.getLong("added_at"), rs.getLong("last_used_at"), rs.getInt("use_count"),
            rs.getInt("hidden") != 0);
    }

    /** 工作区列表：最近用过的排前面，其次按登记时间；<b>隐藏的一律沉到最后</b>（第五十二批）。
     *  **没登记过的目录不会出现在这里**，但它的会话照样能查（touchWorkspace 只在已登记时才计数，
     *  不让列表变成任务的副产品），所以界面不能拿这张表当"所有见过的目录"。
     *  隐藏的仍然回在这里：「工作区」页要看得见它才能给出一枚「恢复显示」；
     *  会话页的下拉与侧栏由界面/会话树自己按 hidden 过滤，不在这一层删数据。 */
    public List<Models.Workspace> listWorkspaces() {
        return txn(c -> { try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT * FROM workspaces "
                    + "ORDER BY hidden ASC, last_used_at DESC, added_at DESC")) {
            List<Models.Workspace> l = new ArrayList<>();
            while (rs.next()) l.add(mapWs(rs));
            return l; } });
    }

    /** 按路径登记（已存在只更新名字/备注，memory 原样保留），返回登记后的行。 */
    public Models.Workspace upsertWorkspace(String name, String path, String note) {
        return txn(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO workspaces(name,path,note,added_at) VALUES(?,?,?,?) ON CONFLICT(path) "
                + "DO UPDATE SET name=COALESCE(?,name), note=COALESCE(?,note)")) {
                long now = System.currentTimeMillis();
                ps.setString(1, name); ps.setString(2, path); ps.setString(3, note); ps.setLong(4, now);
                ps.setString(5, name); ps.setString(6, note);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM workspaces WHERE path=?")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) { if (!rs.next()) throw new SQLException("登记后读不到: " + path); return mapWs(rs); }
            }
        });
    }

    /** 任务真正用了某个目录就记一笔；没登记过则静默（不让工作区列表变成任务的副产品）。 */
    public void touchWorkspace(String path) {
        if (path == null || path.isBlank()) return;
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE workspaces SET last_used_at=?, use_count=use_count+1 WHERE path=?")) {
            ps.setLong(1, System.currentTimeMillis()); ps.setString(2, path);
            ps.executeUpdate(); } return null; });
    }

    /** 摘掉一个工作区登记。**只删 workspaces 这一行**：它在 sessions/messages 里的历史一律不动，
     *  所以"从列表里移除"绝不等于"删掉这些年的记录"。返回 false＝这个 id 已经不在了。 */
    public boolean removeWorkspace(long id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("DELETE FROM workspaces WHERE id=?")) {
            ps.setLong(1, id); return ps.executeUpdate() > 0; } });
    }

    /** 工作区长期记忆：只有用户点保存才会变，平台不自动改写。 */
    public void setWorkspaceMemory(long id, String memory) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE workspaces SET memory=? WHERE id=?")) {
            ps.setString(1, memory); ps.setLong(2, id); ps.executeUpdate(); } return null; });
    }

    /**
     * 隐藏／恢复显示一个工作区（第五十二批）。<b>只改这一列</b>：登记、记忆、名下会话与任务一律不动，
     * 所以「隐藏」绝不等于「移除」——恢复显示后原来那些会话照旧回到侧栏。返回 false＝这个 id 已经不在了。
     */
    public boolean setWorkspaceHidden(long id, boolean hidden) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE workspaces SET hidden=? WHERE id=?")) {
            ps.setInt(1, hidden ? 1 : 0); ps.setLong(2, id); return ps.executeUpdate() > 0; } });
    }
    public Models.Workspace wsByPath(String path) {
        // 表里存的是 PathKey 归一后的写法，调用方传进来的可能是正斜杠或带尾分隔符：
        // 在这一层归一，比让每个调用方各记一遍规则可靠。
        String key = com.agenthub.core.PathKey.of(path);
        if (key == null) return null;
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT * FROM workspaces WHERE path=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? mapWs(rs) : null; } } });
    }

    /** 按登记号取一行（连带删除要先认出它是哪个目录，删了登记就再也查不到）。 */
    public Models.Workspace wsById(long id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT * FROM workspaces WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? mapWs(rs) : null; } } });
    }

    // ---------- sessions / messages ----------
    private static Models.Session mapSession(ResultSet rs) throws SQLException {
        return new Models.Session(rs.getString("id"), rs.getString("workspace_path"),
            rs.getString("title"), rs.getString("agent_id"), rs.getString("model"),
            rs.getString("mode"),
            rs.getString("memory"), rs.getLong("sum_upto"),
            rs.getInt("budget_zero") == 1, rs.getInt("allow_write") == 1,
            rs.getInt("fanout") == 1, csvToList(rs.getString("fanout_agents")),
            rs.getInt("chain") == 1, rs.getString("review_agent"),
            0, rs.getLong("created_at"), rs.getLong("updated_at"));
    }

    /** 赛马名单在库里就是一串逗号（跟其他表一样的存法），读回来是 List；空串＝没勾，不是"名单未知"。 */
    static List<String> csvToList(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : csv.split(",")) if (!p.isBlank()) out.add(p.trim());
        return List.copyOf(out);
    }

    /** 名单写回库里的存法。**空名单写 NULL，不写空串**：读回的 csvToList 把空串也解成空表，
     *  但界面/迁移要区分"没开赛马"与"开了但一家没选"，靠的就是这一列是不是 NULL。 */
    static String listToCsv(List<String> ids) {
        return ids == null || ids.isEmpty() ? null : String.join(",", ids);
    }

    public Models.Session getSession(String id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("SELECT * FROM sessions WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Models.Session s = mapSession(rs);
                return withCount(s); } } });
    }
    /** 消息条数单独查（列表页每行一次，会话数量级小，不做 JOIN 以免把大文本带出来）。 */
    private Models.Session withCount(Models.Session s) {
        long n = txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT COUNT(*) FROM messages WHERE session_id=?")) {
            ps.setString(1, s.id());
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; } } });
        return new Models.Session(s.id(), s.workspacePath(), s.title(), s.agentId(), s.model(), s.mode(),
            s.memory(), s.sumUpto(), s.budgetZero(), s.allowWrite(),
            s.fanout(), s.fanoutAgents(), s.chain(), s.reviewAgent(),
            (int) n, s.createdAt(), s.updatedAt());
    }

    /** 某工作区下的会话（侧栏按最近活跃排）。 */
    public List<Models.Session> sessionsByWorkspace(String path) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM sessions WHERE workspace_path=? ORDER BY updated_at DESC LIMIT 200")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                List<Models.Session> l = new ArrayList<>();
                while (rs.next()) l.add(mapSession(rs));
                return l.stream().map(this::withCount).toList(); } } });
    }

    /** 有会话的工作区路径，附带各自最近活跃时间（侧栏一级目录：用户要能挑历史聊过的目录继续问）。 */
    public Map<String, Long> sessionsWorkspacePaths() {
        return txn(c -> { Map<String, Long> l = new LinkedHashMap<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT workspace_path, MAX(updated_at) t FROM sessions "
                     + "GROUP BY workspace_path ORDER BY t DESC LIMIT 200")) {
                while (rs.next()) l.put(rs.getString(1), rs.getLong(2)); }
            return l; });
    }

    /** 全局会话列表（最近活跃优先），每条都带消息条数。
     *  limit 是界面窗口，不是"会话总共这么多"——别拿它当总数用。 */
    public List<Models.Session> listSessions(int limit) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM sessions ORDER BY updated_at DESC LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<Models.Session> l = new ArrayList<>();
                while (rs.next()) l.add(mapSession(rs));
                return l.stream().map(this::withCount).toList(); } } });
    }

    /** 新建会话整行落库。fanout_agents 走 listToCsv（没勾赛马写 NULL），
     *  memory/sum_upto 在这里是初值，之后归摘要流程管（updateSessionConfig 不碰它们）。 */
    public void insertSession(Models.Session s) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO sessions(id,workspace_path,title,agent_id,model,mode,memory,sum_upto,budget_zero,allow_write,"
            + "fanout,fanout_agents,chain,review_agent,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, s.id()); ps.setString(2, s.workspacePath()); ps.setString(3, s.title());
            ps.setString(4, s.agentId()); ps.setString(5, s.model()); ps.setString(6, s.mode());
            ps.setString(7, s.memory());
            ps.setLong(8, s.sumUpto());
            ps.setInt(9, s.budgetZero() ? 1 : 0); ps.setInt(10, s.allowWrite() ? 1 : 0);
            ps.setInt(11, s.fanout() ? 1 : 0); ps.setString(12, listToCsv(s.fanoutAgents()));
            ps.setInt(13, s.chain() ? 1 : 0); ps.setString(14, s.reviewAgent());
            ps.setLong(15, s.createdAt()); ps.setLong(16, s.updatedAt());
            ps.executeUpdate(); } return null; });
    }

    /**
     * 会话的执行档 + 标题整体写回（memory/sum_upto 不碰，那归摘要流程）。
     * 传整条 Session 而不是十个散装参数：字段一多，散参数就是把哪一列落下的温床。
     */
    public void updateSessionConfig(Models.Session s) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE sessions SET agent_id=?, model=?, mode=?, title=?, budget_zero=?, allow_write=?, "
            + "fanout=?, fanout_agents=?, chain=?, review_agent=?, updated_at=? WHERE id=?")) {
            ps.setString(1, s.agentId()); ps.setString(2, s.model()); ps.setString(3, s.mode());
            ps.setString(4, s.title());
            ps.setInt(5, s.budgetZero() ? 1 : 0); ps.setInt(6, s.allowWrite() ? 1 : 0);
            ps.setInt(7, s.fanout() ? 1 : 0); ps.setString(8, listToCsv(s.fanoutAgents()));
            ps.setInt(9, s.chain() ? 1 : 0); ps.setString(10, s.reviewAgent());
            ps.setLong(11, System.currentTimeMillis()); ps.setString(12, s.id());
            ps.executeUpdate(); } return null; });
    }

    /** 摘要写回：memory=新的滚动摘要，sumUpto=已被摘要吃掉的最大消息 id。 */
    public void setSessionMemory(String id, String memory, long sumUpto) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE sessions SET memory=?, sum_upto=?, updated_at=? WHERE id=?")) {
            ps.setString(1, memory); ps.setLong(2, sumUpto);
            ps.setLong(3, System.currentTimeMillis()); ps.setString(4, id);
            ps.executeUpdate(); } return null; });
    }
    /** 只把 updated_at 顶到当前时间（会话侧栏的排序键）。
     *  标题、记忆、执行档一概不动——"活跃过"不代表用户改过任何东西。 */
    public void touchSession(String id) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement("UPDATE sessions SET updated_at=? WHERE id=?")) {
            ps.setLong(1, System.currentTimeMillis()); ps.setString(2, id);
            ps.executeUpdate(); } return null; });
    }

    /** 删会话：消息全删，会话下的任务保留在「任务」视图（那是运行留痕，不是会话内容）。 */
    public int deleteSession(String id) {
        return txn(c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM messages WHERE session_id=?")) {
                ps.setString(1, id); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM acp_sessions WHERE session_id=?")) {
                ps.setString(1, id); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("UPDATE tasks SET session_id=NULL WHERE session_id=?")) {
                ps.setString(1, id); ps.executeUpdate(); }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM sessions WHERE id=?")) {
                ps.setString(1, id); return ps.executeUpdate(); }
        });
    }

    /** agent 侧会话号 + 当时的工作目录；一条平台会话 × 一个通道只留最新一个。没记过时返回 null。 */
    public record AcpSessionRef(String acpSessionId, String cwd, String newSessionReply) {}

    /** 取上一轮记下的 agent 侧会话号。回 **null＝没有断点**（本轮走 session/new），
     *  两种 null 合并处理：库里没这行、或有行但 acp_session_id 是空串——都按"接不上"办。
     *  键是 (会话, 通道)，换一家 agent 不会拿到别家的会话号。 */
    public AcpSessionRef getAcpSession(String sessionId, String agentId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT acp_session_id,cwd,new_session_reply FROM acp_sessions WHERE session_id=? AND agent_id=?")) {
            ps.setString(1, sessionId); ps.setString(2, agentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                String acp = rs.getString(1);
                if (acp == null || acp.isBlank()) return null;
                return new AcpSessionRef(acp, rs.getString(2), rs.getString(3)); } } });
    }

    /** 记下/覆盖 agent 侧会话号（同键只留最新一条断点）。
     *  newSessionReply 一起存的是当初 session/new 的原样回执——通道重启后要靠它复核能力声明，
     *  不能只留一个会话号就假设其它字段没变。 */
    public void putAcpSession(String sessionId, String agentId, String acpSessionId, String cwd,
                              String newSessionReply) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO acp_sessions(session_id,agent_id,acp_session_id,cwd,new_session_reply,updated_at)"
                + " VALUES(?,?,?,?,?,?) ON CONFLICT(session_id,agent_id) DO UPDATE SET"
                + " acp_session_id=excluded.acp_session_id, cwd=excluded.cwd,"
                + " new_session_reply=excluded.new_session_reply, updated_at=excluded.updated_at")) {
            ps.setString(1, sessionId); ps.setString(2, agentId); ps.setString(3, acpSessionId);
            ps.setString(4, cwd); ps.setString(5, newSessionReply);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate(); } return null; });
    }

    /** 四参版＝**默认进上下文**。要让某条消息只显示不喂给下一轮，必须走下面那个带 toContext 的重载，
     *  别在这里改默认值：失败回复与分类器标签正是靠 false 才不污染后几轮的。 */
    public long appendMessage(String sessionId, String role, String taskId, String content) {
        return appendMessage(sessionId, role, taskId, content, true);
    }

    /**
     * @param toContext 这条要不要作为历史原文喂给下一轮。失败回复、分类器标签传 false：
     *                  界面上照常显示（用户必须看得见这次没答上），但组上下文时跳过它。
     */
    public long appendMessage(String sessionId, String role, String taskId, String content, boolean toContext) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO messages(session_id,role,task_id,content,ts,ctx) VALUES(?,?,?,?,?,?)",
            Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, sessionId); ps.setString(2, role); ps.setString(3, taskId);
            ps.setString(4, content); ps.setLong(5, System.currentTimeMillis());
            ps.setInt(6, toContext ? 1 : 0);
            ps.executeUpdate();
            try (ResultSet g = ps.getGeneratedKeys()) { if (g.next()) return g.getLong(1); }
            return 0L; } });
    }

    /** 界面显示：最近 limit 条，按时间正序（已摘要过的原文仍照常显示——摘要是后台压缩，不是删记录）。 */
    public List<Models.Message> messages(String sessionId, int limit) {
        return messagesAfter(sessionId, 0, limit);
    }
    /**
     * 注入提示词用：只要 id 严格大于 after 的那些（after=会话的 sum_upto，即"摘要还没吃掉的原文"）。
     * 内层取最近 limit 条再外层升序，避免长会话每次把全量捞出来。
     *
     * @param onlyContext true＝只回 ctx=1 的（组下一轮上下文用，脏回答不进）；
     *                    false＝全量（界面显示与摘要压缩用——失败也要被看见、被记住"这条试过没成"）
     */
    public List<Models.Message> messagesAfter(String sessionId, long after, int limit, boolean onlyContext) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM (SELECT * FROM messages WHERE session_id=? AND id>?"
                + (onlyContext ? " AND ctx=1" : "") + " ORDER BY id DESC LIMIT ?) ORDER BY id ASC")) {
            ps.setString(1, sessionId); ps.setLong(2, after);
            // Integer.MAX_VALUE 是会话搜索的一次性全量读取；普通界面查询仍保留 500 条保护。
            ps.setInt(3, limit == Integer.MAX_VALUE ? limit : Math.max(1, Math.min(limit, 500)));
            try (ResultSet rs = ps.executeQuery()) {
                List<Models.Message> l = new ArrayList<>();
                while (rs.next()) l.add(new Models.Message(rs.getLong("id"), rs.getString("session_id"),
                    rs.getString("role"), rs.getString("task_id"), rs.getString("content"), rs.getLong("ts"),
                    rs.getInt("ctx") != 0));
                return l; } } });
    }
    /** 老调用点保持原语义（全量，含不入上下文的行）。 */
    public List<Models.Message> messagesAfter(String sessionId, long after, int limit) {
        return messagesAfter(sessionId, after, limit, false);
    }
    /** 摘要候选：会话里 id 最小的 limit 条未摘要消息（正序）。 */
    public List<Models.Message> oldestUnsummarized(String sessionId, long after, int limit) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM (SELECT * FROM messages WHERE session_id=? AND id>? ORDER BY id ASC LIMIT ?) ORDER BY id ASC")) {
            ps.setString(1, sessionId); ps.setLong(2, after); ps.setInt(3, Math.max(1, Math.min(limit, 500)));
            try (ResultSet rs = ps.executeQuery()) {
                List<Models.Message> l = new ArrayList<>();
                while (rs.next()) l.add(new Models.Message(rs.getLong("id"), rs.getString("session_id"),
                    rs.getString("role"), rs.getString("task_id"), rs.getString("content"), rs.getLong("ts"),
                    rs.getInt("ctx") != 0));
                return l; } } });
    }
    /** 会话里最大的消息 id（自增、从 1 起）。**回 0 只有一种含义：这个会话一条消息都没有**，
     *  所以它可以安全地当"还没有任何东西被摘要过"的起点用，不会和真实 id 撞上。 */
    public long lastMessageId(String sessionId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT MAX(id) FROM messages WHERE session_id=?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; } } });
    }
    /** 消息总条数，**含不入上下文的行**（ctx=0 的那些照样是历史留痕）。
     *  想问"下一轮实际会带几条原文"，那是 messagesAfter(..., onlyContext=true) 的长度，不是这个数。 */
    public int messageCount(String sessionId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT COUNT(*) FROM messages WHERE session_id=?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; } } });
    }

    /**
     * 这一轮已经写回会话的那条 assistant 消息（按 id 正序；没有＝这一轮还没落过结果）。
     * 父任务的二次收尾、并发汇总都可能再走一遍写回，写回前先问这里，别把同一轮写成两条。
     */
    public List<Models.Message> assistantMessagesOfTask(String taskId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT * FROM messages WHERE task_id=? AND role='assistant' ORDER BY id ASC")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                List<Models.Message> l = new ArrayList<>();
                while (rs.next()) l.add(new Models.Message(rs.getLong("id"), rs.getString("session_id"),
                    rs.getString("role"), rs.getString("task_id"), rs.getString("content"), rs.getLong("ts"),
                    rs.getInt("ctx") != 0));
                return l; } } });
    }

    /** 改写已有那条的正文与「进不进上下文」；ts 也推到现在，界面上这一轮按最新一次收尾排序。 */
    public void updateMessage(long id, String content, boolean toContext) {
        txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "UPDATE messages SET content=?, ctx=?, ts=? WHERE id=?")) {
            ps.setString(1, content); ps.setInt(2, toContext ? 1 : 0);
            ps.setLong(3, System.currentTimeMillis()); ps.setLong(4, id);
            ps.executeUpdate(); } return null; });
    }

    /** 同一任务只留 keep 那一条（历史重复行/并发写出来的多余行收掉）。 */
    public int deleteAssistantMessagesOfTask(String taskId, long keepId) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "DELETE FROM messages WHERE task_id=? AND role='assistant' AND id<>?")) {
            ps.setString(1, taskId); ps.setLong(2, keepId);
            return ps.executeUpdate(); } });
    }

    /**
     * 按 id 撤掉刚插入的那一条（只给「这句问题刚落库、下发随即被拒」的撤回用，见
     * {@code SessionService.ask}）。按 id 精确删、不按 (会话, 内容) 匹配：
     * 同一句话连着问两次是正常操作，按内容删会把用户上一轮的合法历史一起删掉。
     * id 是自增的，撤掉后留一个空洞——消息 id 只是行标识，没有任何地方按连续性读它。
     */
    public int deleteMessage(long id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "DELETE FROM messages WHERE id=?")) {
            ps.setLong(1, id);
            return ps.executeUpdate(); } });
    }

    // ---------- 全局记忆（跨工作区的公约数，用户从别的工具导进来） ----------

    /** 没写过就是 null——"没有全局记忆"和"全局记忆是空串"是两回事，界面按这个区分。 */
    public String getGlobalMemory() {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT content FROM global_memory WHERE id=1")) {
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; } } });
    }

    /** 全局记忆的修改时间。**回 0＝这一行不存在**（从没写过全局记忆），和 getGlobalMemory() 回 null 是同一件事的两种说法；
     *  "写过又清空"会走 setGlobalMemory 的删除分支，于是也回到 0——界面要显示的"上次改动"因此可以照直读。 */
    public long getGlobalMemoryUpdatedAt() {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement(
            "SELECT updated_at FROM global_memory WHERE id=1")) {
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; } } });
    }

    /** 覆盖式保存；传空＝清空（删掉那一行，回到"没有全局记忆"）。 */
    public void setGlobalMemory(String content) {
        txn(c -> {
            if (content == null || content.isBlank()) {
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM global_memory WHERE id=1")) {
                    ps.executeUpdate();
                }
                return null;
            }
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO global_memory(id,content,updated_at) VALUES(1,?,?) "
                    + "ON CONFLICT(id) DO UPDATE SET content=excluded.content, updated_at=excluded.updated_at")) {
                ps.setString(1, content); ps.setLong(2, System.currentTimeMillis());
                ps.executeUpdate();
            }
            return null;
        });
    }

    // ---------- 附加可读目录（工作区之外、用户点名允许读的目录） ----------

    /** 附加可读目录一行。path 已是归一后的绝对路径；界面拿它直接画芯片、下发时原样拼给 CLI。 */
    public record ReadDir(long id, String path, long addedAt) {}

    /** 按登记顺序（先加的在前）。界面顺序与下发顺序都认这一份，不另排。 */
    public List<ReadDir> listReadDirs() {
        return txn(c -> { try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT id,path,added_at FROM read_dirs ORDER BY id")) {
            List<ReadDir> l = new ArrayList<>();
            while (rs.next()) l.add(new ReadDir(rs.getLong(1), rs.getString(2), rs.getLong(3)));
            return l; } });
    }

    /** 登记一个目录（path 由调用方归一）；同一个目录再登记一次不新增行，只返回原来那条。 */
    public ReadDir addReadDir(String path) {
        return txn(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO read_dirs(path,added_at) VALUES(?,?) ON CONFLICT(path) DO NOTHING")) {
                ps.setString(1, path); ps.setLong(2, System.currentTimeMillis());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT id,path,added_at FROM read_dirs WHERE path=?")) {
                ps.setString(1, path);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new SQLException("登记后读不到: " + path);
                    return new ReadDir(rs.getLong(1), rs.getString(2), rs.getLong(3));
                }
            }
        });
    }

    /** 摘掉一个附加目录。只删这一行：之前在那些目录里读过的记录不受影响。返回 false＝这个 id 已经不在了。 */
    public boolean removeReadDir(long id) {
        return txn(c -> { try (PreparedStatement ps = c.prepareStatement("DELETE FROM read_dirs WHERE id=?")) {
            ps.setLong(1, id); return ps.executeUpdate() > 0; } });
    }
}
