package com.agenthub.redis;

import com.agenthub.sq.CryptoService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis 操作台的接口层。连接登记挂在「工具箱」下也用这一份；键操作一个动作一个接口，
 * 全走 {@link RedisService}，权限/口令只在这一层与服务层之间流转，出参从不带口令。
 */
@RestController
public class RedisController {

    private final RedisDao dao;
    private final CryptoService crypto;
    private final RedisService service;

    public RedisController(RedisDao dao, CryptoService crypto, RedisService service) {
        this.dao = dao;
        this.crypto = crypto;
        this.service = service;
    }

    // ---------------------------------------------------------------- 连接登记

    @GetMapping("/api/redis/connections")
    public Map<String, Object> connections() {
        try {
            List<Map<String, Object>> rows = dao.list();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("connections", rows);
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/redis/connections")
    public Map<String, Object> saveConnection(@RequestBody Map<String, Object> body) {
        Long id = idOf(body.get("id"));
        String name = trim(body.get("name"));
        String host = trim(body.get("host"));
        int port = (int) num(body.get("port"), 6379);
        String user = trim(body.get("username"));
        String pass = body.get("password") == null ? null : String.valueOf(body.get("password"));
        int db = (int) num(body.get("dbIndex"), 0);
        int timeout = (int) num(body.get("timeoutMs"), 5000);
        String bad = shape(name, host, port, db, timeout);
        if (bad != null) return fail(bad);
        try {
            Long dup = dao.findIdByName(name, id);
            if (dup != null) return fail("名称「" + name + "」已经登记过了（#" + dup + "），换一个名字");
            if (id == null) {
                long newId = dao.insert(name, host, port, user, crypto.encrypt(pass), db, timeout);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("id", newId);
                return out;
            }
            Map<String, Object> cur = dao.get(id);
            if (cur == null) return fail("这个连接不存在（可能已被删掉），请刷新名单");
            // 口令留空＝不改：界面从不回显旧口令，这是「没传新值」而不是「把口令清空」
            String enc = (pass == null || pass.isBlank())
                    ? (cur.get("password_enc") == null ? null : String.valueOf(cur.get("password_enc")))
                    : crypto.encrypt(pass);
            dao.update(id, name, host, port, user, enc, db, timeout);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("id", id);
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @DeleteMapping("/api/redis/connections/{id}")
    public Map<String, Object> deleteConnection(@PathVariable long id) {
        try {
            if (dao.get(id) == null) return fail("这个连接已经不在了");
            dao.delete(id);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            return fail(String.valueOf(e.getMessage()));
        }
    }

    @PostMapping("/api/redis/connections/{id}/check")
    public Map<String, Object> check(@PathVariable long id) {
        return service.check(id);
    }

    // ---------------------------------------------------------------- 库 / 键

    @GetMapping("/api/redis/dbs")
    public Map<String, Object> dbs(@RequestParam long connId) {
        return service.dbs(connId);
    }

    @PostMapping("/api/redis/keys")
    public Map<String, Object> keys(@RequestBody Map<String, Object> body) {
        return service.scan(num(body.get("connId"), -1),
                intOrNull(body.get("db")),
                trim(body.get("cursor")),
                trim(body.get("match")),
                intOrNull(body.get("count")));
    }

    @GetMapping("/api/redis/key")
    public Map<String, Object> key(@RequestParam long connId, @RequestParam(required = false) Integer db,
                                   @RequestParam String key) {
        return service.detail(connId, db, key);
    }

    @PostMapping("/api/redis/key/string")
    public Map<String, Object> setString(@RequestBody Map<String, Object> b) {
        return service.setString(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                b.get("value") == null ? "" : String.valueOf(b.get("value")),
                Boolean.TRUE.equals(b.get("hex")), longOrNull(b.get("ttlSeconds")));
    }

    @PostMapping("/api/redis/key/hash")
    public Map<String, Object> hash(@RequestBody Map<String, Object> b) {
        return service.hashOp(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                trim(b.get("action")), trim(b.get("field")), valueOf(b.get("value")), trim(b.get("oldField")));
    }

    @PostMapping("/api/redis/key/list")
    public Map<String, Object> list(@RequestBody Map<String, Object> b) {
        return service.listOp(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                trim(b.get("action")), longOrNull(b.get("index")), valueOf(b.get("value")));
    }

    @PostMapping("/api/redis/key/set")
    public Map<String, Object> set(@RequestBody Map<String, Object> b) {
        return service.setOp(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                trim(b.get("action")), valueOf(b.get("member")));
    }

    @PostMapping("/api/redis/key/zset")
    public Map<String, Object> zset(@RequestBody Map<String, Object> b) {
        return service.zsetOp(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                trim(b.get("action")), valueOf(b.get("member")), doubleOrNull(b.get("score")));
    }

    @PostMapping("/api/redis/key/expire")
    public Map<String, Object> expire(@RequestBody Map<String, Object> b) {
        return service.expire(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                longOrNull(b.get("seconds")));
    }

    @PostMapping("/api/redis/key/rename")
    public Map<String, Object> rename(@RequestBody Map<String, Object> b) {
        return service.rename(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")), trim(b.get("newKey")));
    }

    @PostMapping("/api/redis/key/delete")
    public Map<String, Object> delete(@RequestBody Map<String, Object> b) {
        return service.delete(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")));
    }

    @PostMapping("/api/redis/key/create")
    public Map<String, Object> create(@RequestBody Map<String, Object> b) {
        return service.create(num(b.get("connId"), -1), intOrNull(b.get("db")), trim(b.get("key")),
                trim(b.get("type")), valueOf(b.get("value")), trim(b.get("field")), trim(b.get("member")),
                doubleOrNull(b.get("score")), longOrNull(b.get("ttlSeconds")));
    }

    // ---------------------------------------------------------------- 入参小工具

    private static String shape(String name, String host, int port, int db, int timeout) {
        if (name == null || name.isBlank()) return "名称不能为空";
        if (host == null || host.isBlank()) return "主机不能为空（例：127.0.0.1）";
        if (port < 1 || port > 65535) return "端口要在 1–65535 之间";
        if (db < 0 || db > 1023) return "默认库号要在 0–1023 之间";
        if (timeout < 500 || timeout > 60000) return "超时要在 500–60000 毫秒之间";
        return null;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", msg);
        return out;
    }

    private static String trim(Object o) { return o == null ? null : String.valueOf(o).trim(); }

    private static String valueOf(Object o) { return o == null ? null : String.valueOf(o); }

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

    private static Long longOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (NumberFormatException e) { return null; }
    }

    private static Double doubleOrNull(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(o).trim()); } catch (NumberFormatException e) { return null; }
    }
}
