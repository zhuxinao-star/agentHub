package com.agenthub.req;

import com.agenthub.cfg.Config;
import com.agenthub.core.Models.Session;
import com.agenthub.core.Models.Task;
import com.agenthub.core.ProcOut;
import com.agenthub.orchest.SessionService;
import com.agenthub.store.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 需求台：把客户/产品的原话落成一张「有证据的落地卡」。
 *
 * <p>这里不另起一套执行引擎：调研、查证都走现有的会话与任务管线（只读档），
 * 卡片只是任务产出的一种结构化形态。任何结论带证据或明确标成推断，读不到就写未上报，
 * 不许用 0/空串冒充「查过了没有」——这是这个模块唯一的立身之本。
 */
public final class ReqService {

    private static final Logger log = LoggerFactory.getLogger(ReqService.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private static final int RAW_MAX = 40000;
    private static final int FILE_MAX = 25 * 1024 * 1024;
    private static final int TEXT_MAX = 200000;
    private static final int LIST_LIMIT = 200;
    private static final Set<String> BASE_STATES = Set.of("supported", "partial", "unsupported", "conflict");
    private static final Set<String> UNKNOWN_KINDS = Set.of("evidence", "inference", "unconfirmed");
    private static final Pattern REF = Pattern.compile("^(.+?):(\\d+)(?:-(\\d+))?$");
    private static final Pattern PATH_ONLY = Pattern.compile("^[^\\s`]+\\.[A-Za-z0-9]{1,12}$");

    private final Config cfg;
    private final ReqDao dao;
    private final Db db;
    private final SessionService sessions;

    public ReqService(Config cfg, ReqDao dao, Db db, SessionService sessions) {
        this.cfg = cfg;
        this.dao = dao;
        this.db = db;
        this.sessions = sessions;
    }

    // ---------------------------------------------------------------- 对外动作

    public synchronized Map<String, Object> create(Map<String, Object> body) {
        String workspace = s(body.get("workspace"));
        String raw = s(body.get("raw"));
        String title = s(body.get("title"));
        String source = s(body.get("source"));
        if (workspace.isEmpty()) throw new IllegalArgumentException("先选工作区：需求要落在一个工程目录上才有系统事实可对");
        if (raw.isEmpty()) throw new IllegalArgumentException("需求原文不能为空");
        if (raw.length() > RAW_MAX) {
            throw new IllegalArgumentException("需求原文太长了（" + raw.length() + " 字，上限 " + RAW_MAX
                + "）。先摘出这一版真正要做的范围，剩下的拆成下一条需求。");
        }
        Path ws = Path.of(workspace).toAbsolutePath().normalize();
        if (!Files.isDirectory(ws)) throw new IllegalArgumentException("工作区不是一个存在的目录：" + workspace);
        if (title.isEmpty()) title = firstLine(raw, 40);
        String id = "r-" + UUID.randomUUID().toString().substring(0, 8);
        long now = now();
        try {
            dao.insert(id, ws.toString(), title, raw, source.isEmpty() ? null : source, now);
        } catch (Exception e) {
            throw new RuntimeException("建需求失败：" + e.getMessage(), e);
        }
        log.info("新建需求 {} 工作区={} 原文={} 字", id, ws, raw.length());
        return get(id);
    }

    public synchronized Map<String, Object> list(String workspace) {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> row : dao.list(workspace, LIST_LIMIT)) {
                out.add(summary(row));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("items", out);
            m.put("rawMax", RAW_MAX);
            return m;
        } catch (Exception e) {
            return err("读需求列表失败：" + e.getMessage());
        }
    }

    /**
     * 文档导入：请求体就是文件字节（不分段、不落盘），按扩展名抽成纯文本回给界面。
     *
     * <p>支持 txt/md/csv/html、Word（docx 走 XWPF、老 doc 走 HWPF）、PDF（PDFBox）。
     * 抽不出文字就直说（扫描件、图片型 PDF、空文件），绝不拿占位串冒充内容；
     * 超过 {@link #TEXT_MAX} 也报错让人拆，不做静默截断。
     */
    public synchronized Map<String, Object> extract(String name, InputStream in) {
        String fn = name == null ? "" : name.trim();
        try {
            if (in == null) throw new IllegalArgumentException("没有收到文件内容");
            byte[] b = in.readNBytes(FILE_MAX + 1);
            if (b.length > FILE_MAX) {
                throw new IllegalArgumentException("文件超过 " + (FILE_MAX / 1024 / 1024) + "MB：" + fn
                    + "。请拆小或另存一份再传（这里只读文字，不保存文件）");
            }
            if (b.length == 0) throw new IllegalArgumentException("文件是空的：" + fn);

            int dot = fn.lastIndexOf('.');
            String ext = dot < 0 ? "" : fn.substring(dot + 1).toLowerCase(Locale.ROOT);
            String kind;
            String note = null;
            String text;
            switch (ext) {
                case "docx" -> {
                    requireMagic(b, "docx", fn);
                    kind = "docx"; text = docxText(b);
                }
                case "doc" -> {
                    requireMagic(b, "doc", fn);
                    kind = "doc"; text = docText(b);
                }
                case "pdf" -> {
                    requireMagic(b, "pdf", fn);
                    kind = "pdf"; text = pdfText(b);
                    note = "PDF 按阅读顺序抽文字，表格/分栏可能错位；扫描件抽不出文字。";
                }
                case "html", "htm" -> { kind = "html"; text = htmlText(b); }
                case "txt", "md", "markdown", "csv", "log", "json", "xml", "yml", "yaml" -> {
                    kind = "text"; text = plainText(b, fn);
                }
                default -> {
                    kind = "text";
                    text = plainText(b, fn);   // 扩展名不认识：能当文本解就收，二进制会在这里被挡下
                    note = ext.isEmpty() ? "文件没有扩展名，按纯文本读取。" : "扩展名 ." + ext + " 不在识别清单里，按纯文本读取。";
                }
            }
            text = tidy(text);
            if (text.isBlank()) {
                throw new IllegalArgumentException("没有提取到文字：" + fn
                    + (kind.equals("pdf") ? "（可能是扫描件或图片型 PDF）" : "")
                    + "。请直接粘贴原文，或另存成 Word/文本再传");
            }
            if (text.length() > TEXT_MAX) {
                throw new IllegalArgumentException("这份文档抽出 " + text.length() + " 字，超过 "
                    + TEXT_MAX + " 字的单次上限。请只截取和这次需求有关的部分再传");
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ok", true);
            m.put("name", fn);
            m.put("kind", kind);
            m.put("chars", text.length());
            m.put("text", text);
            if (note != null) m.put("note", note);
            m.put("rawMax", RAW_MAX);
            return m;
        } catch (IllegalArgumentException e) {
            return err(e.getMessage());
        } catch (Exception e) {
            log.warn("文档抽取失败 {}：{}", fn, e.toString());
            return err("读不了这份文件（" + fn + "）：" + rootMsg(e)
                + "。可以另存成 docx/txt 再传，或直接粘贴原文");
        }
    }

    public synchronized Map<String, Object> get(String id) {
        try {
            Map<String, Object> row = require(id);
            row = sync(row);
            return detail(row);
        } catch (RuntimeException e) {
            return err(rootMsg(e));
        } catch (Exception e) {
            return err("读需求失败：" + e.getMessage());
        }
    }

    /**
     * 重新解析（不重跑）：上一发调研其实跑成了，只是当时解析器读不出那张卡（解析器修好之后）。
     * 从运行记录里找最近一发「任务成功」的调研，拿它的原文再解析一次；解析出来就落到「待确认」。
     * 找不到这样的成功记录、或还是读不出来，都如实回报，不悄悄换一次新调研（那要花额度）。
     */
    public synchronized Map<String, Object> reparse(String id) {
        try {
            Map<String, Object> row = require(id);
            if (cardExists(id)) throw new IllegalArgumentException("这条已经有落地卡了，不用重新解析");
            if (busy(row)) throw new IllegalArgumentException("这一条正有调研/查证在跑，等它收口再试");
            String tid = "";
            try {
                for (JsonNode r : OM.readTree(s(row.get("runs")))) {
                    if ("ground".equals(s(r.path("kind").asText())) && "succeeded".equals(s(r.path("state").asText())))
                        tid = r.path("taskId").asText();
                }
            } catch (Exception ignore) { }
            Task t = tid.isEmpty() ? null : db.getTask(tid);
            if (t == null || t.state != com.agenthub.core.Models.TaskState.succeeded)
                throw new IllegalArgumentException("这条需求没有「任务跑成功、只是没解析出卡」的调研记录，只能重新发起调研");
            try {
                Map<String, Object> card = parseCard(t.result, row);
                long now = now();
                dao.saveCard(id, cardVersion(id) + 1, OM.writeValueAsString(card), t.result, checksJson(card), now);
                dao.setTask(id, "review", null, null, null, null, now);
                appendRun(id, "reparse", t, null);
                log.info("需求 {} 重新解析：任务 {} 的落地卡读出来了", id, t.id);
                return detail(dao.get(id));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("还是解析不出来：" + rootMsg(e));
            }
        } catch (RuntimeException e) {
            return err("重新解析失败：" + e.getMessage());
        } catch (Exception e) {
            return err("重新解析失败：" + e.getMessage());
        }
    }

    /** 发起（或重新发起）调研：在需求专用会话里入队一条只读任务。 */
    public synchronized Map<String, Object> ground(String id) {
        return ground(id, null, null);
    }

    /**
     * 带通道/模型点名的调研。{@code null}＝不改这一栏，空串＝显式回到「自动路由 / 通道默认」。
     * 点名会写到这条需求自己的会话上（与在会话顶栏换一家同口径），后面的「查这一问」也按它走；
     * 这一点和单次问答的 override 不同——需求台没有顶栏，选择必须落得住，否则下一问又悄悄回默认。
     */
    public synchronized Map<String, Object> ground(String id, String agent, String model) {
        try {
            Map<String, Object> row = sync(require(id));
            if (busy(row)) throw new IllegalArgumentException("上一次调研/查证还没跑完，等它收口再发起");
            String sid = ensureSession(row, agent, model);
            String prompt = groundPrompt(row);
            Task t = sessions.ask(sid, prompt);
            dao.setTask(id, "grounding", t.id, "ground", null, null, now());
            log.info("需求 {} 发起调研 → 会话 {} 任务 {} agent={} model={}", id, sid, t.id,
                agent == null ? "(沿用会话)" : (agent.isBlank() ? "(自动路由)" : agent),
                model == null ? "(沿用会话)" : (model.isBlank() ? "(通道默认)" : model));
            return detail(sync(dao.get(id)));
        } catch (RuntimeException e) {
            return err(rootMsg(e));
        } catch (Exception e) {
            return err("发起调研失败：" + e.getMessage());
        }
    }

    /** 针对某一条「系统能自答」的问题再查一次：答案只填回那一问，不改其它字段。 */
    public synchronized Map<String, Object> probe(String id, String qid) {
        try {
            Map<String, Object> row = sync(require(id));
            if (busy(row)) throw new IllegalArgumentException("上一发还没跑完，等它收口再查这一问");
            Map<String, Object> card = readCard(id);
            if (card == null) throw new IllegalArgumentException("还没有落地卡，先发起调研");
            Map<String, Object> q = question(card, qid);
            if (q == null) throw new IllegalArgumentException("没有这一问：" + qid);
            String sid = ensureSession(row);
            String prompt = probePrompt(row, q);
            Task t = sessions.ask(sid, prompt);
            dao.setTask(id, "probing", t.id, "answer:" + qid, null, null, now());
            log.info("需求 {} 查证问题 {} → 任务 {}", id, qid, t.id);
            return detail(sync(dao.get(id)));
        } catch (RuntimeException e) {
            return err(rootMsg(e));
        } catch (Exception e) {
            return err("查证失败：" + e.getMessage());
        }
    }

    public synchronized Map<String, Object> answer(String id, String qid, String text) {
        try {
            Map<String, Object> row = require(id);
            Map<String, Object> card = readCard(id);
            if (card == null) throw new IllegalArgumentException("还没有落地卡");
            Map<String, Object> q = question(card, qid);
            if (q == null) throw new IllegalArgumentException("没有这一问：" + qid);
            String v = text == null ? "" : text.trim();
            q.put("answer", v);
            q.put("answered", !v.isEmpty());
            q.put("answeredBy", v.isEmpty() ? null : "user");
            q.put("answeredAt", v.isEmpty() ? null : now());
            dao.updateCard(id, OM.writeValueAsString(card), checksJson(card), now());
            // 卡片被改过：之前的确认作废，必须重新看一遍。
            dao.setState(id, "review", null, null, now());
            log.info("需求 {} 问题 {} 记下答复（{} 字）", id, qid, v.length());
            return detail(sync(dao.get(id)));
        } catch (RuntimeException e) {
            return err(rootMsg(e));
        } catch (Exception e) {
            return err("保存答复失败：" + e.getMessage());
        }
    }

    public synchronized Map<String, Object> confirm(String id, boolean acceptInferences) {
        try {
            Map<String, Object> row = sync(require(id));
            Map<String, Object> card = readCard(id);
            if (card == null) throw new IllegalArgumentException("还没有落地卡，不能确认");
            if (busy(row)) throw new IllegalArgumentException("调研/查证还没跑完，等它收口再确认");
            Map<String, Object> sum = summarizeCard(card);
            int open = i(sum.get("customerOpen"));
            int invalid = i(sum.get("invalid"));
            int infer = i(sum.get("infer"));
            if (open > 0) {
                throw new IllegalArgumentException("还有 " + open + " 个只能问客户的问题没答。先把答复记进「待确认」，"
                    + "平台不能替你编客户口径。");
            }
            if ((invalid + infer) > 0 && !acceptInferences) {
                throw new IllegalArgumentException("还有 " + invalid + " 条证据对不上、" + infer + " 条只是推断。"
                    + "逐条看过并勾上「接受这些不确定项」才能确认；不想带着它们做，就重新调研。");
            }
            long now = now();
            dao.setState(id, "ready", null, now, now);
            log.info("需求 {} 落地卡已确认（接受推断 {} 条）", id, acceptInferences ? invalid + infer : 0);
            return detail(sync(dao.get(id)));
        } catch (RuntimeException e) {
            return err(rootMsg(e));
        } catch (Exception e) {
            return err("确认失败：" + e.getMessage());
        }
    }

    /** TaskService 的终态钩子：按 task_id 认领，解析落地卡或把查证答案填回那一问。 */
    public synchronized void onTaskDone(String taskId) {
        try {
            Map<String, Object> row = dao.byTask(taskId);
            if (row == null) return;
            Task t = db.getTask(taskId);
            if (t == null) return;
            finish(row, t);
        } catch (Exception e) {
            log.warn("需求收尾失败（task={}）：{}", taskId, e.toString());
        }
    }

    /** 启动后补一次：服务重启时可能有任务已经跑完，按库里记的 task_id 重新对齐。 */
    public synchronized void reconcile() {
        try {
            for (Map<String, Object> row : dao.list(null, LIST_LIMIT)) {
                if (s(row.get("task_id")).isEmpty()) continue;
                try { sync(row); } catch (Exception e) {
                    log.warn("需求 {} 启动对齐失败：{}", s(row.get("id")), e.toString());
                }
            }
        } catch (Exception e) {
            log.warn("需求台启动对齐没跑成：{}", e.toString());
        }
    }

    // ---------------------------------------------------------------- 任务收尾

    private Map<String, Object> sync(Map<String, Object> row) throws Exception {
        String tid = s(row.get("task_id"));
        if (tid.isEmpty()) return row;
        Task t = db.getTask(tid);
        if (t == null) {
            dao.setTask(s(row.get("id")), cardExists(s(row.get("id"))) ? "review" : "failed",
                null, null, "任务档案不在了（可能已被清理），不知道这一发跑没跑成", null, now());
            return dao.get(s(row.get("id")));
        }
        if (!t.state.terminal()) return row;
        finish(row, t);
        return dao.get(s(row.get("id")));
    }

    private void finish(Map<String, Object> row, Task t) throws Exception {
        String id = s(row.get("id"));
        String kind = s(row.get("task_kind"));
        boolean hasCard = cardExists(id);
        long now = now();
        String state;
        String error = null;
        if (t.state == com.agenthub.core.Models.TaskState.succeeded) {
            if (kind != null && kind.startsWith("answer:")) {
                String qid = kind.substring("answer:".length());
                Map<String, Object> card = readCard(id);
                Map<String, Object> q = card == null ? null : question(card, qid);
                if (q == null) {
                    state = hasCard ? "review" : "failed";
                    error = "查证回来了，但落地卡里找不到问题 " + qid;
                } else {
                    String ans = t.result == null ? "" : t.result.trim();
                    if (ans.isEmpty()) {
                        state = "review";
                        error = "查证跑完了但没给答案";
                    } else {
                        q.put("answer", cut(ans, 4000));
                        q.put("answered", true);
                        q.put("answeredBy", "platform");
                        q.put("answeredAt", now);
                        dao.updateCard(id, OM.writeValueAsString(card), checksJson(card), now);
                        state = "review";
                    }
                }
            } else {
                try {
                    Map<String, Object> card = parseCard(t.result, row);
                    int version = cardVersion(id) + 1;
                    dao.saveCard(id, version, OM.writeValueAsString(card), t.result, checksJson(card), now);
                    state = "review";
                } catch (RuntimeException e) {
                    state = hasCard ? "review" : "failed";
                    error = rootMsg(e);
                }
            }
        } else {
            state = hasCard ? "review" : "failed";
            error = t.error == null || t.error.isBlank() ? "任务" + t.state.name() + "（没给原因）" : t.error;
        }
        // 卡片一变，之前的确认就作废；先保证「可实施」不会挂在一张没被看过的卡上。
        dao.setTask(id, state, null, null, error, null, now);
        appendRun(id, kind == null ? "ground" : kind, t, error);
        log.info("需求 {} 收尾：任务 {} {} → 需求状态 {}{}", id, t.id, t.state, state,
            error == null ? "" : "（" + error + "）");
    }

    // ---------------------------------------------------------------- 会话与提示词

    private String ensureSession(Map<String, Object> row) throws Exception {
        return ensureSession(row, null, null);
    }

    /**
     * 需求专用会话：不存在就按点名建；存在且这次换了通道/模型就改会话绑定。
     * {@code agent/model} 为 null＝这一栏不动；空串＝显式清回「自动路由 / 通道默认」。
     * 换了通道但没点模型时把旧模型清掉——上一家的模型名对下一家往往是不存在的名字。
     */
    private String ensureSession(Map<String, Object> row, String agent, String model) throws Exception {
        String sid = s(row.get("session_id"));
        Session old = sid.isEmpty() ? null : sessions.get(sid);
        if (old != null) {
            boolean agentGiven = agent != null;
            boolean modelGiven = model != null;
            if (agentGiven || modelGiven) {
                String wantAgent = agentGiven ? (agent.isBlank() ? null : agent.trim()) : old.agentId();
                String wantModel;
                if (modelGiven) wantModel = model.isBlank() ? null : model.trim();
                else if (agentGiven && !Objects.equals(wantAgent, old.agentId())) wantModel = null;
                else wantModel = old.model();
                if (agentGiven && !agent.isBlank() && old.fanout()) {
                    throw new IllegalArgumentException("这条需求会话被开了赛马：发出去的是参赛那几家各跑一遍，"
                        + "点名的通道轮不到。先到会话里取消赛马再回来选 Agent");
                }
                if (!Objects.equals(wantAgent, old.agentId()) || !Objects.equals(wantModel, old.model())) {
                    sessions.updateConfig(old.id(), null, wantAgent, wantModel, null, old.budgetZero(), old.allowWrite(),
                        old.fanout(), old.fanoutAgents(), old.chain(), old.reviewAgent());
                    log.info("需求 {} 把会话 {} 的执行通道改为 agent={} model={}", s(row.get("id")),
                        old.id(), wantAgent == null ? "(自动路由)" : wantAgent, wantModel == null ? "(通道默认)" : wantModel);
                }
            }
            return old.id();
        }
        String ws = s(row.get("workspace"));
        String wantAgent = agent == null || agent.isBlank() ? null : agent.trim();
        String wantModel = model == null || model.isBlank() ? null : model.trim();
        Session s = sessions.create(ws, "需求：" + cut(s(row.get("title")), 30),
            wantAgent, wantModel, false, false, false, List.of(), false, null);
        dao.setSession(s(row.get("id")), s.id(), now());
        return s.id();
    }

    private String groundPrompt(Map<String, Object> row) throws Exception {
        String ws = s(row.get("workspace"));
        String raw = s(row.get("raw"));
        Map<String, Object> card = readCard(s(row.get("id")));
        StringBuilder sb = new StringBuilder();
        sb.append("""
            你是本平台的需求落地分析师。工作区（只读）：%s

            【硬约束，先读再动手】
            1. 只读：不修改、不创建、不删除任何文件，不执行任何写盘或改数据库的命令。你只做检索与阅读。
            2. 每条系统事实都要给证据，写成「仓库内相对路径:行号」（例：src/main/java/com/x/Y.java:42）。
               行号取你真正看到那一行；给不出 文件:行 的结论不算事实。
            3. 查不到就如实写进 unknowns：kind=unconfirmed，并把「查了哪些地方」写进 evidence；
               不许编模块名、接口名、表名，也不许用 0 或空串冒充「查过了没有」。
            4. 问题分两类：customer＝只有客户/产品能回答的业务口径（不许出现技术名词），
               system＝你在仓库里能自己查清的事实。customer 问题必须给 2-4 个选项，每个选项写清后果。
            5. 最后只输出一个 ```json 代码块，不要输出 JSON 以外的解释。字段多一个少一个都会让平台读不懂。

            【任务】
            1. 把需求与现有系统对账：逐条判 supported（已支持）/partial（部分支持）/unsupported（不支持）/
               conflict（与现有规则冲突），每条带证据。
            2. 写清业务目标、用户场景、可执行的验收标准（Given/When/Then）。
            3. 给出影响面：模块、文件、接口、表、页面；每条尽量带证据。
            4. 列出差距 gaps、未知项 unknowns、待确认问题 questions、建议分片 slices。
            5. 如果需求里出现和仓库事实矛盾的说法，放进 baseline 的 conflict 或 unknowns，不要顺着写。

            【输出 JSON 形状（字段名照抄）】
            ```json
            {
              "title": "一句话标题",
              "goal": "业务目标",
              "scenarios": ["谁在什么场景下要做什么"],
              "acceptance": [{"given": "前提", "when": "操作", "then": "可观察结果"}],
              "baseline": [{"item": "需求点", "state": "supported|partial|unsupported|conflict",
                            "note": "对账说明", "evidence": "相对路径:行号"}],
              "impact": {
                "modules": [{"name": "模块", "why": "为什么受影响", "evidence": "相对路径:行号"}],
                "files": [{"path": "相对路径", "why": "要改什么"}],
                "apis": [{"name": "接口", "evidence": "相对路径:行号"}],
                "tables": [{"name": "表", "evidence": "相对路径:行号"}],
                "pages": [{"name": "页面", "evidence": "相对路径:行号"}]
              },
              "gaps": ["现有实现与需求的差距"],
              "unknowns": [{"text": "未知项", "kind": "evidence|inference|unconfirmed", "evidence": "相对路径:行号"}],
              "questions": [{"id": "q1", "audience": "customer|system", "text": "问题",
                             "options": [{"label": "选项", "consequence": "选了这个会怎样"}]}],
              "slices": [{"name": "分片", "why": "为什么这样切", "risk": "风险"}]
            }
            ```

            工作区根目录：%s

            【需求原文】
            %s
            """.formatted(ws, ws, raw));

        String answers = answeredForPrompt(card);
        if (!answers.isEmpty()) {
            sb.append("\n【上一版已经拿到的客户答复（这次要按它收敛，不要重复问）】\n").append(answers);
        }
        return sb.toString();
    }

    private String probePrompt(Map<String, Object> row, Map<String, Object> q) {
        String ws = s(row.get("workspace"));
        return """
            只读任务：在你的工作区 %s 里核实下面这一个问题，不要改任何文件。
            只回答这一问，不要产出落地卡或 JSON。答案里必须给出「相对路径:行号」的证据；
            查不到就直说「查不到」并列出你查过的位置，不许猜。
            如果这是业务口径问题（只有客户能定），直接说明「这一问必须问客户」，不要替客户拍板。

            问题：%s
            """.formatted(ws, s(q.get("text")));
    }

    private String answeredForPrompt(Map<String, Object> card) {
        if (card == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> q : listOfMaps(card.get("questions"))) {
            String a = s(q.get("answer"));
            if (!a.isEmpty()) sb.append("- ").append(s(q.get("text"))).append(" → ").append(a).append('\n');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 卡片解析与核验

    private Map<String, Object> parseCard(String text, Map<String, Object> row) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("模型没有产出内容");
        JsonNode node = extractJson(text);
        if (node == null) throw new IllegalArgumentException("没读到 JSON：模型回复里没有可解析的落地卡");
        @SuppressWarnings("unchecked")
        Map<String, Object> card = OM.convertValue(node, Map.class);
        validate(card);
        annotateEvidence(card, Path.of(s(row.get("workspace"))).toAbsolutePath().normalize());
        return card;
    }

    static JsonNode extractJson(String text) {
        try {
            Matcher m = Pattern.compile("```json\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE).matcher(text);
            String body = m.find() ? m.group(1).trim() : null;
            if (body == null) {
                int a = text.indexOf('{'), b = text.lastIndexOf('}');
                if (a < 0 || b <= a) return null;
                body = text.substring(a, b + 1);
            }
            JsonNode n = lenient(body);
            return n == null ? null : tidyKeys(n);
        } catch (Exception ignore) { }
        return null;
    }

    /**
     * 宽容读一份模型写出来的 JSON（用户实报「明明成功了却显示失败」）。
     *
     * <p>实测 t-64613b4b：模型在一条验收标准的键名中间直接敲了换行（{@code "given": "…",⏎⏎"when": …}）。
     * 严格 JSON 不许字符串里有裸控制字符，整张卡当场判废——而那张卡的目标、7 条验收、12 条对账其实都在，
     * 任务也跑成功了，用户看到的是「模型回复里没有可解析的落地卡」，等于把一次成功的调研说成了失败。
     * 这里两步放宽：① 字符串里的裸换行/制表按空白读进来（Jackson 的 ALLOW_UNESCAPED_CONTROL_CHARS）；
     * 读不动再退一步手工把这些字符转义掉重读；② 键名两头的空白一律去掉——{@code "⏎⏎when"} 就是 {@code "when"}。
     * 只放宽「写法」，不放宽「内容」：缺 goal / 验收不齐照样过不了 validate。
     */
    private static final ObjectMapper LENIENT = new ObjectMapper()
        .enable(com.fasterxml.jackson.core.json.JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS.mappedFeature());

    private static JsonNode lenient(String body) {
        try { return LENIENT.readTree(body); } catch (Exception ignore) { }
        try { return LENIENT.readTree(escapeControls(body)); } catch (Exception ignore) { }
        return null;
    }

    /** 把字符串字面量内部的裸换行/回车/制表转成转义写法；字符串外面的空白不动（那是正常的排版）。 */
    static String escapeControls(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        boolean inStr = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr && c == '\\' && i + 1 < s.length()) { sb.append(c).append(s.charAt(++i)); continue; }
            if (c == '"') { inStr = !inStr; sb.append(c); continue; }
            if (inStr) {
                if (c == '\n') { sb.append("\\n"); continue; }
                if (c == '\r') { sb.append("\\r"); continue; }
                if (c == '\t') { sb.append("\\t"); continue; }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 递归去掉每个对象键名两头的空白（只动键名，不动值）。 */
    private static JsonNode tidyKeys(JsonNode n) {
        if (n == null) return null;
        if (n.isObject()) {
            com.fasterxml.jackson.databind.node.ObjectNode out = OM.createObjectNode();
            var fields = n.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                out.set(e.getKey().trim(), tidyKeys(e.getValue()));
            }
            return out;
        }
        if (n.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode out = OM.createArrayNode();
            for (JsonNode c : n) out.add(tidyKeys(c));
            return out;
        }
        return n;
    }

    private void validate(Map<String, Object> card) {
        if (s(card.get("goal")).isEmpty()) throw new IllegalArgumentException("落地卡缺 goal（业务目标）");
        List<Map<String, Object>> acc = listOfMaps(card.get("acceptance"));
        if (acc.isEmpty()) throw new IllegalArgumentException("落地卡缺 acceptance（验收标准）");
        for (int i = 0; i < acc.size(); i++) {
            Map<String, Object> a = acc.get(i);
            if (s(a.get("given")).isEmpty() || s(a.get("when")).isEmpty() || s(a.get("then")).isEmpty()) {
                throw new IllegalArgumentException("acceptance[" + i + "] 的 given/when/then 必须都写全");
            }
        }
        List<Map<String, Object>> base = listOfMaps(card.get("baseline"));
        if (base.isEmpty()) throw new IllegalArgumentException("落地卡缺 baseline（需求与现有系统的对账）");
        for (int i = 0; i < base.size(); i++) {
            Map<String, Object> b = base.get(i);
            String st = s(b.get("state"));
            if (!BASE_STATES.contains(st)) {
                throw new IllegalArgumentException("baseline[" + i + "].state 只能是 supported/partial/unsupported/conflict，实际=" + st);
            }
        }
        for (Map<String, Object> u : listOfMaps(card.get("unknowns"))) {
            String k = s(u.get("kind"));
            if (!k.isEmpty() && !UNKNOWN_KINDS.contains(k)) {
                throw new IllegalArgumentException("unknowns 的 kind 只能是 evidence/inference/unconfirmed，实际=" + k);
            }
        }
        for (Map<String, Object> q : listOfMaps(card.get("questions"))) {
            String id = s(q.get("id")), aud = s(q.get("audience"));
            if (id.isEmpty()) throw new IllegalArgumentException("questions 里有一条缺 id");
            if (!aud.equals("customer") && !aud.equals("system")) {
                throw new IllegalArgumentException("问题 " + id + " 的 audience 只能是 customer 或 system，实际=" + aud);
            }
            if (aud.equals("customer")) {
                List<Map<String, Object>> opts = listOfMaps(q.get("options"));
                if (opts.size() < 2) throw new IllegalArgumentException("客户问题 " + id + " 至少要有 2 个选项（老板没空替你猜）");
                for (Map<String, Object> o : opts) {
                    if (s(o.get("label")).isEmpty() || s(o.get("consequence")).isEmpty()) {
                        throw new IllegalArgumentException("客户问题 " + id + " 的每个选项都要有 label 和 consequence");
                    }
                }
            }
        }
    }

    /** 逐条核验证据；核过的打 _ok/_why，界面照着摆，不靠模型自说自话。 */
    private void annotateEvidence(Object node, Path ws) {
        List<Map<String, Object>> checks = new ArrayList<>();
        walk(node, "card", ws, checks);
        setChecks(node, checks);
    }

    @SuppressWarnings("unchecked")
    private void walk(Object node, String where, Path ws, List<Map<String, Object>> checks) {
        if (node instanceof Map<?, ?> raw) {
            Map<String, Object> m = (Map<String, Object>) raw;
            Object ev = m.get("evidence");
            if (ev instanceof String es) {
                // 未知项按定义就不是事实：它给不出可核对路径时按「推断」记，不算证据造假。
                boolean lenient = where.contains(".unknowns[");
                Map<String, Object> c = checkOne(es, ws, lenient);
                c.put("where", where);
                m.put("_ok", c.get("ok"));
                m.put("_why", c.get("why"));
                m.put("_infer", c.get("inference"));
                checks.add(c);
            }
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if ("evidence".equals(e.getKey())) continue;
                walk(e.getValue(), where + "." + e.getKey(), ws, checks);
            }
        } else if (node instanceof List<?> l) {
            for (int i = 0; i < l.size(); i++) walk(l.get(i), where + "[" + i + "]", ws, checks);
        }
    }

    @SuppressWarnings("unchecked")
    private void setChecks(Object node, List<Map<String, Object>> checks) {
        if (node instanceof Map<?, ?> raw) ((Map<String, Object>) raw).put("_checks", checks);
    }

    private Map<String, Object> checkOne(String evidence, Path ws, boolean lenient) {
        Map<String, Object> c = new LinkedHashMap<>();
        String ref = evidence == null ? "" : evidence.replace("`", "").trim();
        c.put("ref", ref);
        if (ref.isEmpty() || ref.contains("未给") || ref.equals("—") || ref.equals("-")) {
            c.put("ok", false); c.put("inference", true);
            c.put("why", "没给证据（按推断处理）");
            return c;
        }
        String token = pickRefToken(ref);
        if (token == null) {
            c.put("ok", false); c.put("inference", lenient);
            c.put("why", lenient ? "未知项没有可核对路径（按推断处理）：" + ref
                                 : "没给可核对的「相对路径:行号」");
            return c;
        }
        String path = token;
        Integer line = null, line2 = null;
        Matcher m = REF.matcher(token);
        if (m.matches()) {
            path = m.group(1);
            line = Integer.parseInt(m.group(2));
            if (m.group(3) != null) line2 = Integer.parseInt(m.group(3));
        } else if (!PATH_ONLY.matcher(token).matches()) {
            c.put("ok", false); c.put("inference", false);
            c.put("why", "证据不是仓库内的 文件:行 形式：" + token);
            return c;
        }
        try {
            Path p = Path.of(path);
            Path base = ws.toAbsolutePath().normalize();
            p = (p.isAbsolute() ? p : base.resolve(path)).normalize();
            if (!p.startsWith(base)) {
                c.put("ok", false); c.put("inference", false);
                c.put("why", "证据不在工作区里：" + path);
                return c;
            }
            if (!Files.isRegularFile(p)) {
                c.put("ok", false); c.put("inference", false);
                c.put("why", "路径不存在：" + path);
                return c;
            }
            if (line != null) {
                long n;
                try (var lines = Files.lines(p, StandardCharsets.UTF_8)) { n = lines.count(); }
                if (line > n || (line2 != null && line2 > n)) {
                    c.put("ok", false); c.put("inference", false);
                    c.put("why", "行号超出文件（共 " + n + " 行）：" + path + ":" + line);
                    return c;
                }
            }
            c.put("ok", true); c.put("inference", false);
            c.put("why", "已核对：" + path + (line == null ? "" : ":" + line));
            return c;
        } catch (Exception e) {
            c.put("ok", false); c.put("inference", false);
            c.put("why", "核对证据时出错：" + e.getClass().getSimpleName());
            return c;
        }
    }

    private String pickRefToken(String ref) {
        for (String part : ref.split("[\\s，,；;、]+")) {
            String t = part.replaceAll("^[（(\\[【]+|[）)\\]】。.]+$", "");
            if (t.isEmpty()) continue;
            if (REF.matcher(t).matches() || PATH_ONLY.matcher(t).matches()) return t;
        }
        return null;
    }

    // ---------------------------------------------------------------- 读与汇总

    @SuppressWarnings("unchecked")
    private Map<String, Object> readCard(String id) throws Exception {
        Map<String, Object> r = dao.card(id);
        if (r == null) return null;
        String json = s(r.get("card"));
        if (json.isEmpty()) return null;
        return OM.readValue(json, Map.class);
    }

    private int cardVersion(String id) throws Exception {
        Map<String, Object> r = dao.card(id);
        return r == null ? 0 : i(r.get("version"));
    }

    private boolean cardExists(String id) throws Exception {
        return dao.card(id) != null;
    }

    private String checksJson(Map<String, Object> card) throws Exception {
        Object c = card.get("_checks");
        return OM.writeValueAsString(c == null ? List.of() : c);
    }

    private Map<String, Object> summarizeCard(Map<String, Object> card) {
        int customerOpen = 0, systemOpen = 0;
        for (Map<String, Object> q : listOfMaps(card.get("questions"))) {
            boolean answered = !s(q.get("answer")).isEmpty();
            if (answered) continue;
            if ("customer".equals(s(q.get("audience")))) customerOpen++; else systemOpen++;
        }
        int invalid = 0, infer = 0;
        for (Map<String, Object> c : listOfMaps(card.get("_checks"))) {
            if (Boolean.TRUE.equals(c.get("ok"))) continue;
            if (Boolean.TRUE.equals(c.get("inference"))) infer++; else invalid++;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("customerOpen", customerOpen);
        m.put("systemOpen", systemOpen);
        m.put("invalid", invalid);
        m.put("infer", infer);
        m.put("questions", listOfMaps(card.get("questions")).size());
        return m;
    }

    private Map<String, Object> summary(Map<String, Object> row) throws Exception {
        Map<String, Object> m = baseJson(row);
        Map<String, Object> card = readCard(s(row.get("id")));
        m.put("card", card != null);
        if (card != null) m.put("summary", summarizeCard(card));
        return m;
    }

    private Map<String, Object> detail(Map<String, Object> row) throws Exception {
        Map<String, Object> m = baseJson(row);
        Map<String, Object> card = readCard(s(row.get("id")));
        m.put("card", card);
        if (card != null) {
            m.put("summary", summarizeCard(card));
            m.put("version", cardVersion(s(row.get("id"))));
        }
        String sid = s(row.get("session_id"));
        if (!sid.isEmpty()) {
            Session ss = sessions.get(sid);
            if (ss != null) {
                m.put("sessionAgent", ss.agentId());
                m.put("sessionModel", ss.model());
                m.put("sessionFanout", ss.fanout());
            }
        }
        String tid = s(row.get("task_id"));
        if (!tid.isEmpty()) {
            Task t = db.getTask(tid);
            if (t != null) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("id", t.id); tm.put("state", t.state.name());
                tm.put("error", t.error);
                tm.put("allowWrite", t.allowWrite);
                m.put("task", tm);
            }
        }
        m.put("ok", true);
        return m;
    }

    private Map<String, Object> baseJson(Map<String, Object> row) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s(row.get("id")));
        m.put("workspace", s(row.get("workspace")));
        m.put("title", s(row.get("title")));
        m.put("raw", s(row.get("raw")));
        m.put("source", s(row.get("source")));
        m.put("state", s(row.get("state")));
        m.put("sessionId", s(row.get("session_id")));
        m.put("taskId", s(row.get("task_id")));
        m.put("taskKind", s(row.get("task_kind")));
        m.put("lastError", s(row.get("last_error")));
        m.put("createdAt", row.get("created_at"));
        m.put("updatedAt", row.get("updated_at"));
        m.put("confirmedAt", row.get("confirmed_at"));
        String runs = s(row.get("runs"));
        m.put("runs", runs.isEmpty() ? List.of() : OM.readValue(runs, List.class));
        return m;
    }

    private Map<String, Object> question(Map<String, Object> card, String qid) {
        for (Map<String, Object> q : listOfMaps(card.get("questions"))) {
            if (qid.equals(s(q.get("id")))) return q;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> listOfMaps(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) if (x instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        }
        return out;
    }

    private boolean busy(Map<String, Object> row) throws Exception {
        String tid = s(row.get("task_id"));
        if (tid.isEmpty()) return false;
        Task t = db.getTask(tid);
        return t != null && !t.state.terminal();
    }

    private void appendRun(String id, String kind, Task t, String error) throws Exception {
        Map<String, Object> row = dao.get(id);
        List<Object> runs = new ArrayList<>();
        String old = row == null ? "" : s(row.get("runs"));
        if (!old.isEmpty()) {
            JsonNode n = OM.readTree(old);
            if (n.isArray()) for (JsonNode x : n) runs.add(OM.convertValue(x, Map.class));
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("kind", kind);
        r.put("taskId", t.id);
        r.put("state", t.state.name());
        r.put("at", now());
        r.put("costUsd", t.costUsd);
        r.put("tokensIn", t.tokensIn);
        r.put("tokensOut", t.tokensOut);
        if (error != null) r.put("error", error);
        runs.add(r);
        if (runs.size() > 50) runs = runs.subList(runs.size() - 50, runs.size());
        dao.setRuns(id, OM.writeValueAsString(runs), now());
    }

    private Map<String, Object> require(String id) throws Exception {
        Map<String, Object> row = dao.get(id);
        if (row == null) throw new IllegalArgumentException("没有这条需求：" + id);
        return row;
    }

    // ================================================================ 导出：调研结果带出去（md / html）

    /**
     * 导出一条需求的完整调研记录：原话、落地卡全部章节、待确认问题（含答复）、运行记录。
     * 没出卡的也能导（原话+运行记录）——失败同样值得带出去看。fmt=md | html，默认 md。
     */
    public org.springframework.http.ResponseEntity<byte[]> export(String id, String fmt) throws Exception {
        Map<String, Object> row = require(id);
        Map<String, Object> d = detail(row);
        String md = markdown(d);
        boolean html = "html".equalsIgnoreCase(fmt);
        String title = s(row.get("title"));
        String fname = ("需求-" + (title.isEmpty() ? id : title)).replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "-");
        if (fname.length() > 80) fname = fname.substring(0, 80);
        String ct = html ? "text/html; charset=utf-8" : "text/markdown; charset=utf-8";
        String body = html ? mdToHtml(md) : md;
        return org.springframework.http.ResponseEntity.ok()
            .header("Content-Type", ct)
            .header("Content-Disposition", "attachment; filename*=UTF-8''"
                + java.net.URLEncoder.encode(fname + (html ? ".html" : ".md"), StandardCharsets.UTF_8).replace("+", "%20"))
            .body(body.getBytes(StandardCharsets.UTF_8));
    }

    /** STATE_ZH：落地卡对账口径的中文，只在这里翻。 */
    private static final Map<String, String> BASE_ZH = Map.of(
        "supported", "已支持", "partial", "部分支持", "unsupported", "不支持", "conflict", "冲突");

    private String markdown(Map<String, Object> d) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 需求调研：").append(s(d.get("title")).isEmpty() ? s(d.get("id")) : s(d.get("title"))).append("\n\n");
        sb.append("- 状态：").append(s(d.get("state"))).append('\n');
        sb.append("- 工作区：").append(s(d.get("workspace"))).append('\n');
        sb.append("- 创建：").append(s(d.get("createdAt"))).append("　更新：").append(s(d.get("updatedAt"))).append('\n');
        if (!s(d.get("confirmedAt")).isEmpty()) sb.append("- 确认可实施：").append(s(d.get("confirmedAt"))).append('\n');
        if (!s(d.get("sessionId")).isEmpty()) sb.append("- 调研会话：").append(s(d.get("sessionId"))).append('\n');
        if (!s(d.get("lastError")).isEmpty()) sb.append("- 最近一次失败：").append(s(d.get("lastError"))).append('\n');
        sb.append('\n').append("## 需求原话\n\n```\n").append(s(d.get("raw"))).append("\n```\n\n");

        @SuppressWarnings("unchecked") Map<String, Object> card = (Map<String, Object>) d.get("card");
        if (card == null) {
            sb.append("## 落地卡\n\n还没有落地卡（调研没跑成或还没跑）；失败原因与运行记录在文末。\n\n");
        } else {
            sb.append("## 落地卡");
            if (!s(card.get("title")).isEmpty() && !s(card.get("title")).equals(s(d.get("title"))))
                sb.append("（").append(s(card.get("title"))).append("）");
            sb.append("\n\n");
            if (!s(card.get("goal")).isEmpty()) sb.append("### 业务目标\n\n").append(s(card.get("goal"))).append("\n\n");
            List<Map<String, Object>> sc = listOfMaps(card.get("scenarios"));
            if (!sc.isEmpty()) {
                sb.append("### 用户场景\n\n");
                for (Map<String, Object> x : sc) sb.append("- ").append(s(x.get("text")).isEmpty() ? s(x) : s(x.get("text"))).append('\n');
                sb.append('\n');
            }
            List<Map<String, Object>> bl = listOfMaps(card.get("baseline"));
            if (!bl.isEmpty()) {
                sb.append("### 现状对账\n\n");
                for (Map<String, Object> x : bl)
                    sb.append("- **").append(BASE_ZH.getOrDefault(s(x.get("state")), s(x.get("state")))).append("** ")
                      .append(s(x.get("item"))).append(" — ").append(s(x.get("note")))
                      .append(evMd(x)).append('\n');
                sb.append('\n');
            }
            List<Map<String, Object>> acc = listOfMaps(card.get("acceptance"));
            if (!acc.isEmpty()) {
                sb.append("### 验收标准\n\n");
                for (Map<String, Object> x : acc)
                    sb.append("- Given ").append(s(x.get("given"))).append(" / When ").append(s(x.get("when")))
                      .append(" / Then ").append(s(x.get("then"))).append(evMd(x)).append('\n');
                sb.append('\n');
            }
            @SuppressWarnings("unchecked") Map<String, Object> impact = (Map<String, Object>) card.get("impact");
            if (impact != null) {
                sb.append("### 影响面\n\n");
                for (Map<String, Object> x : listOfMaps(impact.get("modules")))
                    sb.append("- 模块 ").append(s(x.get("name"))).append(" — ").append(s(x.get("why"))).append(evMd(x)).append('\n');
                for (Map<String, Object> x : listOfMaps(impact.get("files")))
                    sb.append("- 文件 ").append(s(x.get("path"))).append(" — ").append(s(x.get("why"))).append(evMd(x)).append('\n');
                for (Map<String, Object> x : listOfMaps(impact.get("apis")))
                    sb.append("- 接口 ").append(s(x.get("name"))).append(evMd(x)).append('\n');
                for (Map<String, Object> x : listOfMaps(impact.get("tables")))
                    sb.append("- 表 ").append(s(x.get("name"))).append(evMd(x)).append('\n');
                for (Map<String, Object> x : listOfMaps(impact.get("pages")))
                    sb.append("- 页面 ").append(s(x.get("name"))).append(evMd(x)).append('\n');
                sb.append('\n');
            }
            List<Map<String, Object>> gaps = listOfMaps(card.get("gaps"));
            if (!gaps.isEmpty()) {
                sb.append("### 差距\n\n");
                for (Map<String, Object> x : gaps) sb.append("- ").append(s(x.get("text")).isEmpty() ? s(x) : s(x.get("text"))).append('\n');
                sb.append('\n');
            }
            List<Map<String, Object>> un = listOfMaps(card.get("unknowns"));
            if (!un.isEmpty()) {
                sb.append("### 未知项\n\n");
                for (Map<String, Object> x : un) {
                    String k = s(x.get("kind"));
                    sb.append("- （").append("inference".equals(k) ? "推断" : "unconfirmed".equals(k) ? "未核实" : "有证据")
                      .append("）").append(s(x.get("text"))).append(evMd(x)).append('\n');
                }
                sb.append('\n');
            }
            List<Map<String, Object>> sl = listOfMaps(card.get("slices"));
            if (!sl.isEmpty()) {
                sb.append("### 建议分片\n\n");
                for (Map<String, Object> x : sl)
                    sb.append("- **").append(s(x.get("name"))).append("** — ").append(s(x.get("why")))
                      .append(s(x.get("risk")).isEmpty() ? "" : "（风险：" + s(x.get("risk")) + "）").append('\n');
                sb.append('\n');
            }
            List<Map<String, Object>> qs = listOfMaps(card.get("questions"));
            if (!qs.isEmpty()) {
                sb.append("## 待确认问题\n\n");
                for (Map<String, Object> q : qs) {
                    sb.append("### ").append("customer".equals(s(q.get("audience"))) ? "【必须问客户】" : "【系统可查】")
                      .append(s(q.get("text"))).append("\n\n");
                    for (Map<String, Object> o : listOfMaps(q.get("options")))
                        sb.append("- 选项：").append(s(o.get("label")))
                          .append(s(o.get("consequence")).isEmpty() ? "" : "（选了会怎样：" + s(o.get("consequence")) + "）").append('\n');
                    String ans = s(q.get("answer"));
                    if (ans.isEmpty()) sb.append("\n**🔴 待确认**（还没有答复）\n\n");
                    else sb.append("\n**✅ 已答复").append("customer".equals(s(q.get("answeredBy"))) ? "（客户口径）" : "（平台查证）")
                          .append(s(q.get("answeredAt")).isEmpty() ? "" : " " + s(q.get("answeredAt"))).append("：** ")
                          .append(ans).append("\n\n");
                }
            }
            List<Map<String, Object>> bad = new ArrayList<>();
            for (Map<String, Object> c : listOfMaps(card.get("_checks")))
                if (!Boolean.TRUE.equals(c.get("ok"))) bad.add(c);
            if (!bad.isEmpty()) {
                sb.append("## 证据核查（").append(bad.size()).append(" 条没有落到真实文件）\n\n");
                for (Map<String, Object> c : bad)
                    sb.append("- ").append(Boolean.TRUE.equals(c.get("inference")) ? "推断" : "无效证据").append("：")
                      .append(s(c.get("ref"))).append(" — ").append(s(c.get("why"))).append('\n');
                sb.append('\n');
            }
        }
        List<Map<String, Object>> runs = listOfMaps(d.get("runs"));
        sb.append("## 运行记录（").append(runs.size()).append(" 次）\n\n");
        if (runs.isEmpty()) sb.append("还没有跑过。\n");
        int n = 1;
        for (Map<String, Object> r : runs) {
            sb.append("- 第").append(n++).append("次 ").append(s(r.get("kind"))).append(" · ").append(s(r.get("state")))
              .append(" · ").append(s(r.get("at")));
            Object cost = r.get("costUsd");
            if (cost != null && i2(cost) != 0) sb.append(" · 成本 $").append(cost);
            Object ti = r.get("tokensIn"), to = r.get("tokensOut");
            if (ti != null && to != null && (i2(ti) != 0 || i2(to) != 0))
                sb.append(" · token ").append(ti).append("/").append(to);
            if (!s(r.get("error")).isEmpty()) sb.append(" · 失败：").append(s(r.get("error")));
            sb.append('\n');
        }
        return sb.toString();
    }

    /** evidence 字段拼成 md 尾注；没有就空串。 */
    private static String evMd(Map<String, Object> x) {
        String ev = s(x.get("evidence"));
        return ev.isEmpty() ? "" : "（证据：" + ev + "）";
    }

    private static long i2(Object o) {
        try { return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o)); }
        catch (Exception e) { return 0; }
    }

    /** 只认导出时真正会产出的那几种 markdown 结构：标题 / 列表 / 围栏代码块 / 普通段落。 */
    private String mdToHtml(String md) {
        StringBuilder out = new StringBuilder();
        out.append("""
            <!DOCTYPE html><html lang="zh-CN"><head><meta charset="UTF-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>需求调研导出</title><style>
            body{font-family:"Microsoft YaHei",sans-serif;max-width:900px;margin:24px auto;padding:0 16px;line-height:1.7;color:#222}
            h1{border-bottom:2px solid #888;padding-bottom:8px} h2{border-bottom:1px solid #ccc;margin-top:28px}
            h3{margin-top:20px} pre{background:#f6f6f6;padding:12px;white-space:pre-wrap;word-break:break-all;border-radius:6px}
            code{background:#f6f6f6;padding:1px 4px;border-radius:3px} li{margin:3px 0} .mut{color:#777;font-size:12px}
            </style></head><body>
            """);
        boolean inUl = false, inPre = false;
        for (String line : md.split("\n", -1)) {
            if (line.startsWith("```")) {
                if (inPre) { out.append("</pre>\n"); inPre = false; }
                else { closeUl(out, inUl); inUl = false; out.append("<pre>"); inPre = true; }
                continue;
            }
            if (inPre) { out.append(HtmlUtils.htmlEscape(line)).append('\n'); continue; }
            String h = HtmlUtils.htmlEscape(line);
            if (h.startsWith("# ")) { closeUl(out, inUl); inUl = false; out.append("<h1>").append(h.substring(2)).append("</h1>\n"); }
            else if (h.startsWith("## ")) { closeUl(out, inUl); inUl = false; out.append("<h2>").append(h.substring(3)).append("</h2>\n"); }
            else if (h.startsWith("### ")) { closeUl(out, inUl); inUl = false; out.append("<h3>").append(h.substring(4)).append("</h3>\n"); }
            else if (h.startsWith("- ")) {
                if (!inUl) { out.append("<ul>\n"); inUl = true; }
                out.append("<li>").append(bold(h.substring(2))).append("</li>\n");
            } else if (h.isBlank()) { closeUl(out, inUl); inUl = false; }
            else { closeUl(out, inUl); inUl = false; out.append("<p>").append(bold(h)).append("</p>\n"); }
        }
        closeUl(out, inUl);
        if (inPre) out.append("</pre>");
        out.append("\n<p class=\"mut\">由 AgentHub 需求台导出 · ").append(java.time.LocalDateTime.now()).append("</p></body></html>");
        return out.toString();
    }

    private static void closeUl(StringBuilder out, boolean inUl) { if (inUl) out.append("</ul>\n"); }

    /** **加粗** 段落转 strong（标题与列表行里的强调口径）。 */
    private static String bold(String h) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (true) {
            int a = h.indexOf("**", i);
            if (a < 0) { sb.append(h, i, h.length()); break; }
            int b = h.indexOf("**", a + 2);
            if (b < 0) { sb.append(h, i, h.length()); break; }
            sb.append(h, i, a).append("<strong>").append(h, a + 2, b).append("</strong>");
            i = b + 2;
        }
        return sb.toString();
    }



    /** 先认文件头：扩展名和内容对不上时直接说人话，别把 POI/PDFBox 的英文异常端给用户。 */
    private static void requireMagic(byte[] b, String kind, String fn) {
        boolean ok;
        String hint;
        switch (kind) {
            case "docx" -> {
                ok = b.length > 3 && b[0] == 0x50 && b[1] == 0x4B;
                hint = "这不像 .docx（Word 2007 以后）文件，可能只是改了扩展名，或者文件是加密的；请用 Word 另存为 .docx 再传";
            }
            case "doc" -> {
                ok = b.length > 7 && (b[0] & 0xFF) == 0xD0 && (b[1] & 0xFF) == 0xCF
                    && (b[2] & 0xFF) == 0x11 && (b[3] & 0xFF) == 0xE0;
                hint = "这不像 Word 97-2003（.doc）文件，可能只是改了扩展名（例如邮件/网页另存出来的）；请用 Word 另存为 .docx 再传";
            }
            case "pdf" -> {
                ok = false;
                int n = Math.min(b.length, 1024);
                for (int i = 0; i + 4 <= n; i++) {
                    if (b[i] == '%' && b[i + 1] == 'P' && b[i + 2] == 'D' && b[i + 3] == 'F') { ok = true; break; }
                }
                hint = "这不像 PDF 文件（文件头里没有 %PDF）；请确认文件没坏，或另存成 docx/txt 再传";
            }
            default -> { ok = true; hint = null; }
        }
        if (!ok) throw new IllegalArgumentException("读不了 " + fn + "：" + hint);
    }

    /** docx：按正文顺序取段落与表格；文本框/页眉页脚不在正文流里，不假装抽到了。 */
    private static String docxText(byte[] b) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(b))) {
            StringBuilder sb = new StringBuilder();
            for (IBodyElement e : doc.getBodyElements()) {
                if (e instanceof XWPFParagraph p) {
                    String t = p.getText();
                    if (t != null && !t.isBlank()) sb.append(t).append('\n');
                } else if (e instanceof XWPFTable t) {
                    for (XWPFTableRow row : t.getRows()) {
                        StringBuilder line = new StringBuilder();
                        for (XWPFTableCell c : row.getTableCells()) {
                            if (line.length() > 0) line.append('\t');
                            String ct = c.getText();
                            line.append(ct == null ? "" : ct.replace('\n', ' ').trim());
                        }
                        if (line.length() > 0) sb.append(line).append('\n');
                    }
                }
            }
            return sb.toString();
        }
    }

    /** 老版 Word 97-2003（.doc）：HWPF 抽正文，\r 统一成换行。 */
    private static String docText(byte[] b) throws Exception {
        try (HWPFDocument doc = new HWPFDocument(new ByteArrayInputStream(b))) {
            WordExtractor ex = new WordExtractor(doc);
            try { return ex.getText(); } finally { ex.close(); }
        }
    }

    private static String pdfText(byte[] b) throws Exception {
        try (PDDocument doc = PDDocument.load(b)) {
            PDFTextStripper st = new PDFTextStripper();
            st.setSortByPosition(true);
            st.setLineSeparator("\n");
            return st.getText(doc);
        }
    }

    /** html：先去脚本样式，再把块级标签换成换行、单元格换成制表符，最后去标签并还原实体。 */
    private static String htmlText(byte[] b) {
        String t = plainText(b, "html");
        t = t.replaceAll("(?is)<(script|style|noscript)[^>]*>.*?</\\1>", " ");
        t = t.replaceAll("(?i)<br\\s*/?>|</p\\s*>|</div\\s*>|</tr\\s*>|</h[1-6]\\s*>", "\n");
        t = t.replaceAll("(?i)</t[dh]\\s*>", "\t");
        t = t.replaceAll("(?s)<[^>]+>", "");
        return HtmlUtils.htmlUnescape(t);
    }

    /** 纯文本：字节里出现 NUL 就按二进制挡下，别把乱码端给模型；其余按 UTF-8/GBK 两档解。 */
    private static String plainText(byte[] b, String fn) {
        for (byte x : b) {
            if (x == 0) {
                throw new IllegalArgumentException("这份文件看着是二进制（" + fn
                    + "），不是文本。请改传 doc/docx/pdf/txt/md，" + "或直接粘贴原文");
            }
        }
        return ProcOut.decode(b);
    }

    /** 统一换行、去 BOM、行尾空白；连续空行只留一行（空行本身是有意义的分段，不能全删）。 */
    private static String tidy(String t) {
        if (t == null) return "";
        String v = t.replace("\uFEFF", "").replace("\r\n", "\n")
            .replace('\r', '\n').replace('\f', '\n').replace('\u00A0', ' ');
        StringBuilder sb = new StringBuilder(v.length());
        boolean blank = false;
        for (String line : v.split("\n", -1)) {
            String x = line.replaceAll("[ \\t\\u3000]+$", "");
            if (x.isBlank()) {
                if (blank) continue;
                blank = true;
                x = "";
            } else {
                blank = false;
            }
            sb.append(x).append('\n');
        }
        return sb.toString().strip();
    }

    // ---------------------------------------------------------------- 小工具

    private static String s(Object o) { return o == null ? "" : String.valueOf(o).trim(); }
    private static int i(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return 0; }
    }
    private static long now() { return System.currentTimeMillis(); }
    private static String cut(String v, int n) {
        if (v == null) return "";
        return v.length() <= n ? v : v.substring(0, n) + "…";
    }
    private static String firstLine(String v, int n) {
        String line = v.replace("\r", "").split("\n", 2)[0].trim();
        if (line.isEmpty()) line = "未命名需求";
        return cut(line, n);
    }
    private static Map<String, Object> err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }
    static String rootMsg(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }
}
