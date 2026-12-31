package com.agenthub.req;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 需求台接口：收原话 → 调研 → 落地卡 → 客户/系统问题分流 → 确认。
 * 每个动作都回 {@code ok:false + error} 的普通 JSON，界面照着摆，不用异常堆栈吓人。
 */
@RestController
public class ReqController {

    private final ReqService service;

    public ReqController(ReqService service) { this.service = service; }

    @GetMapping("/api/req")
    public Map<String, Object> list(@RequestParam(required = false) String workspace) {
        return service.list(workspace);
    }

    @PostMapping("/api/req")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        return wrap(() -> service.create(body));
    }

    /**
     * 文档导入：请求体就是文件原始字节（不分段，避开 Spring multipart 的 1MB 默认上限），
     * name 传原文件名，用来判 docx/doc/pdf/txt。这里只读文字，不保存文件。
     */
    @PostMapping("/api/req/extract")
    public Map<String, Object> extract(@RequestParam(required = false) String name, HttpServletRequest req) {
        try { return service.extract(name, req.getInputStream()); }
        catch (Exception e) { return fail(ReqService.rootMsg(e)); }
    }

    @GetMapping("/api/req/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return service.get(id);
    }

    /** 重新解析上一发跑成功却没读出落地卡的调研（不重跑、不花额度）。 */
    @PostMapping("/api/req/{id}/reparse")
    public Map<String, Object> reparse(@PathVariable String id) {
        return service.reparse(id);
    }

    /**
     * 发起调研。body 可选：{@code agent} / {@code model} 点名这次用哪家通道与哪个模型；
     * 字段缺省＝沿用需求会话原绑定，空串＝显式回到自动路由 / 通道默认。
     */
    @PostMapping("/api/req/{id}/ground")
    public Map<String, Object> ground(@PathVariable String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        String agent = body == null || !body.containsKey("agent") ? null : str(body.get("agent"));
        String model = body == null || !body.containsKey("model") ? null : str(body.get("model"));
        return service.ground(id, agent, model);
    }

    @PostMapping("/api/req/{id}/probe")
    public Map<String, Object> probe(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        String qid = body == null ? "" : str(body.get("qid"));
        if (qid.isEmpty()) return fail("要查哪一问？缺 qid");
        return service.probe(id, qid);
    }

    @PostMapping("/api/req/{id}/answer")
    public Map<String, Object> answer(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        String qid = body == null ? "" : str(body.get("qid"));
        if (qid.isEmpty()) return fail("缺 qid");
        return service.answer(id, qid, body.get("answer") == null ? "" : String.valueOf(body.get("answer")));
    }

    @PostMapping("/api/req/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        boolean accept = body != null && Boolean.TRUE.equals(body.get("acceptInferences"));
        return service.confirm(id, accept);
    }

    /** 导出调研结果（原话+落地卡+待确认+运行记录）：fmt=md|html，浏览器直接下载。 */
    @GetMapping("/api/req/{id}/export")
    public org.springframework.http.ResponseEntity<byte[]> export(@PathVariable String id,
                                                                  @RequestParam(defaultValue = "md") String fmt) {
        try { return service.export(id, fmt); }
        catch (Exception e) {
            byte[] msg = ("导出失败：" + ReqService.rootMsg(e)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return org.springframework.http.ResponseEntity.status(500)
                .header("Content-Type", "text/plain; charset=utf-8").body(msg);
        }
    }

    private Map<String, Object> wrap(java.util.concurrent.Callable<Map<String, Object>> c) {
        try { return c.call(); } catch (Exception e) { return fail(ReqService.rootMsg(e)); }
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }
}
