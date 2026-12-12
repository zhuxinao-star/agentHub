package com.agenthub.ssh;

import com.agenthub.sq.CryptoService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SSH 终端的接口层：连接登记 CRUD、连接体检、交互 shell（SSE 出 / POST 入）、
 * SFTP 列目录 / 下载 / 上传。出参永远不带口令与私钥。
 */
@RestController
public class SshController {

    private final SshDao dao;
    private final CryptoService crypto;
    private final SshService service;

    public SshController(SshDao dao, CryptoService crypto, SshService service) {
        this.dao = dao;
        this.crypto = crypto;
        this.service = service;
    }

    // ---------------------------------------------------------------- 连接登记

    @GetMapping("/api/ssh/connections")
    public Map<String, Object> connections() {
        try {
            List<Map<String, Object>> rows = dao.list();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("connections", rows);
            out.put("note", "主机指纹首次自动接受，不做 known_hosts 校验（与 FinalShell 默认一致）");
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/ssh/connections")
    public Map<String, Object> saveConnection(@RequestBody Map<String, Object> body) {
        Long id = idOf(body.get("id"));
        String name = trim(body.get("name"));
        String host = trim(body.get("host"));
        int port = (int) num(body.get("port"), 22);
        String user = trim(body.get("username"));
        String authType = "key".equalsIgnoreCase(trim(body.get("authType"))) ? "key" : "password";
        String pass = body.get("password") == null ? null : String.valueOf(body.get("password"));
        String key = body.get("privateKey") == null ? null : String.valueOf(body.get("privateKey"));
        String passphrase = body.get("keyPassphrase") == null ? null : String.valueOf(body.get("keyPassphrase"));
        int timeout = (int) num(body.get("timeoutMs"), 15000);
        String bad = shape(name, host, port, user, timeout);
        if (bad != null) return fail(bad);
        try {
            Long dup = dao.findIdByName(name, id);
            if (dup != null) return fail("名称「" + name + "」已经登记过了（#" + dup + "），换一个名字");
            if (id == null) {
                long newId = dao.insert(name, host, port, user, authType,
                        crypto.encrypt(pass), crypto.encrypt(key), crypto.encrypt(passphrase), timeout);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("id", newId);
                return out;
            }
            Map<String, Object> cur = dao.get(id);
            if (cur == null) return fail("这个连接不存在（可能已被删掉），请刷新名单");
            // 口令 / 私钥 / 口令留空＝不改：界面从不回显旧值，这是「没传新值」，不是「清空」
            String passEnc = blank(pass) ? keep(cur, "password_enc") : crypto.encrypt(pass);
            String keyEnc = blank(key) ? keep(cur, "private_key_enc") : crypto.encrypt(key);
            String ppEnc = blank(passphrase) ? keep(cur, "key_passphrase_enc") : crypto.encrypt(passphrase);
            // 切到私钥登录时，私钥至少得有一条（旧的或这次给的）
            if ("key".equals(authType) && (keyEnc == null || keyEnc.isBlank()))
                return fail("选择私钥登录就要给私钥：粘贴私钥内容（PEM / OpenSSH）");
            dao.update(id, name, host, port, user, authType, passEnc, keyEnc, ppEnc, timeout);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("id", id);
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @DeleteMapping("/api/ssh/connections/{id}")
    public Map<String, Object> deleteConnection(@PathVariable long id) {
        try {
            if (dao.get(id) == null) return fail("这个连接已经不在了");
            service.closeByConn(id);
            dao.delete(id);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/ssh/connections/{id}/check")
    public Map<String, Object> check(@PathVariable long id) {
        return service.check(id);
    }

    // ---------------------------------------------------------------- 交互 shell

    @PostMapping("/api/ssh/sessions")
    public Map<String, Object> openSession(@RequestBody Map<String, Object> b) {
        return service.openShell(num(b.get("connId"), -1), intOrNull(b.get("cols")),
                intOrNull(b.get("rows")), trim(b.get("clientId")));
    }

    @PostMapping("/api/ssh/sessions/{id}/input")
    public Map<String, Object> input(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return service.input(id, b.get("data") == null ? "" : String.valueOf(b.get("data")));
    }

    @PostMapping("/api/ssh/sessions/{id}/resize")
    public Map<String, Object> resize(@PathVariable String id, @RequestBody Map<String, Object> b) {
        return service.resize(id, intOrNull(b.get("cols")), intOrNull(b.get("rows")));
    }

    @PostMapping("/api/ssh/sessions/{id}/close")
    public Map<String, Object> close(@PathVariable String id) {
        return service.close(id);
    }

    /**
     * 终端输出流：一个页面一条，多终端共用（帧里带 sid 分发）。
     * 用 GET（EventSource 只认 GET），SSE 不受 /hub 前缀影响——
     * 它走的是普通 MVC 控制器，前缀规则照样生效。
     */
    @GetMapping("/api/ssh/stream")
    public SseEmitter stream(@RequestParam String clientId) {
        return service.stream(clientId);
    }

    // ---------------------------------------------------------------- SFTP

    @GetMapping("/api/ssh/sftp/list")
    public Map<String, Object> sftpList(@RequestParam long connId,
                                        @RequestParam(required = false) String path) {
        return service.list(connId, path);
    }

    @GetMapping("/api/ssh/sftp/download")
    public void sftpDownload(@RequestParam long connId, @RequestParam String path,
                             HttpServletResponse resp) throws Exception {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.isBlank()) name = "download.bin";
        resp.setContentType("application/octet-stream");
        String enc = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        resp.setHeader("Content-Disposition", "attachment; filename=\"" + enc + "\"; filename*=UTF-8''" + enc);
        resp.setHeader("X-Accel-Buffering", "no");
        try {
            service.download(connId, path, resp.getOutputStream());
        } catch (Exception e) {
            // 头已经发出去了就只能在正文里说清楚；没发出去则回一段纯文本，浏览器照样下载成文件
            if (!resp.isCommitted()) {
                resp.reset();
                resp.setStatus(500);
                resp.setContentType("text/plain;charset=utf-8");
                resp.getWriter().write("下载失败：" + e.getMessage());
            }
            throw e;
        }
    }

    /**
     * 上传：请求体就是文件本身（application/octet-stream），服务端一边读一边写 SFTP，
     * 不落本地临时文件，也不受 Spring multipart 的 1MB 默认上限约束。
     */
    @PostMapping("/api/ssh/sftp/upload")
    public Map<String, Object> sftpUpload(@RequestParam long connId, @RequestParam String path,
                                          HttpServletRequest req) throws Exception {
        return service.upload(connId, path, req.getInputStream());
    }

    // ---------------------------------------------------------------- 入参小工具

    private static String shape(String name, String host, int port, String user, int timeout) {
        if (name == null || name.isBlank()) return "名称不能为空";
        if (host == null || host.isBlank()) return "主机不能为空（例：192.168.1.10）";
        if (port < 1 || port > 65535) return "端口要在 1–65535 之间";
        if (user == null || user.isBlank()) return "用户名不能为空";
        if (timeout < 3000 || timeout > 120000) return "超时要在 3000–120000 毫秒之间";
        return null;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String keep(Map<String, Object> cur, String col) {
        Object v = cur.get(col);
        return v == null ? null : String.valueOf(v);
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", msg);
        return out;
    }

    private static String trim(Object o) { return o == null ? null : String.valueOf(o).trim(); }

    private static Long idOf(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return null;
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (NumberFormatException e) { return null; }
    }

    private static long num(Object o, long dflt) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return dflt;
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (NumberFormatException e) { return dflt; }
    }

    private static Integer intOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o).trim()); } catch (NumberFormatException e) { return null; }
    }
}
