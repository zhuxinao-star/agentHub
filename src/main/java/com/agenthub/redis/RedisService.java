package com.agenthub.redis;

import com.agenthub.sq.CryptoService;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;
import redis.clients.jedis.ScanParams;
import redis.clients.jedis.ScanResult;
import redis.clients.jedis.StreamEntry;
import redis.clients.jedis.Tuple;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Redis 操作台的全部动作：连一个实例、列库、扫键、看一个键、改值 / TTL / 名字 / 删除 / 新建。
 *
 * <p>每次动作新开一条 Jedis 连接（本机工具，一次点击就是一次完整操作），用完即关；
 * 口令解密只发生在 {@link #open(long, Integer)} 里，接口层永远拿不到明文。
 * 所有写动作都只碰调用方点名的那一个键：这里没有 KEYS / FLUSHDB 之类的批量命令。
 */
public final class RedisService {

    /** 单次扫键最多回多少（再大浏览器也画不动；界面按游标「继续加载」） */
    private static final int SCAN_MAX = 1000;
    /** 集合类键一次最多回多少条，超过标 truncated（值本身不动） */
    private static final int COLL_MAX = 5000;
    /** 字符串值超过这个大小不在界面展开（防止把一个 100MB 的值拖进浏览器） */
    private static final long VALUE_MAX_BYTES = 2L * 1024 * 1024;

    private final RedisDao dao;
    private final CryptoService crypto;

    public RedisService(RedisDao dao, CryptoService crypto) {
        this.dao = dao;
        this.crypto = crypto;
    }

    // ---------------------------------------------------------------- 连接

    private Jedis open(long connId, Integer dbOverride) throws Exception {
        Map<String, Object> row = dao.get(connId);
        if (row == null) throw new IllegalArgumentException("这个连接不存在（可能已被删掉），请回工具箱刷新连接名单");
        String host = str(row.get("host"));
        int port = (int) num(row.get("port"), 6379);
        int timeout = (int) num(row.get("timeout_ms"), 5000);
        Jedis j = new Jedis(host, port, timeout);
        String user = str(row.get("username"));
        String pass = crypto.decrypt(str(row.get("password_enc")));
        if (user != null && !user.isBlank()) j.auth(user, pass == null ? "" : pass);
        else if (pass != null && !pass.isBlank()) j.auth(pass);
        int db = dbOverride != null ? dbOverride : (int) num(row.get("db_index"), 0);
        if (db > 0) j.select(db);
        return j;
    }

    private static String describe(long connId, Map<String, Object> row) {
        return str(row.get("name")) + "（" + str(row.get("host")) + ":" + num(row.get("port"), 6379) + "）";
    }

    private static String friendly(Exception e, long connId, Map<String, Object> row) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (e instanceof redis.clients.jedis.exceptions.JedisConnectionException) {
            return "连不上 " + str(row.get("host")) + ":" + num(row.get("port"), 6379) + "：" + msg;
        }
        if (e instanceof redis.clients.jedis.exceptions.JedisDataException) {
            return "Redis 拒绝了这条命令：" + msg;
        }
        if (e instanceof IllegalArgumentException) return msg;
        return msg;
    }

    public Map<String, Object> check(long connId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> row;
        try {
            row = dao.get(connId);
            if (row == null) return fail("这个连接不存在（可能已被删掉）");
            try (Jedis j = open(connId, null)) {
                String pong = j.ping();
                String version = "";
                try {
                    String info = j.info("server");
                    for (String line : info.split("\r?\n")) {
                        if (line.startsWith("redis_version:")) { version = line.substring("redis_version:".length()).trim(); break; }
                    }
                } catch (Exception ignore) { /* 有的托管实例禁 INFO：PING 通了就算通 */ }
                out.put("ok", true);
                out.put("product", version.isBlank() ? "Redis" : ("Redis " + version));
                out.put("note", "PONG · " + describe(connId, row));
                out.put("databases", databases(j));
                out.put("keyspace", keyspace(j));
            }
            return out;
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> dbs(long connId) {
        try (Jedis j = open(connId, null)) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("databases", databases(j));
            out.put("keyspace", keyspace(j));
            return out;
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    // ---------------------------------------------------------------- 扫键

    public Map<String, Object> scan(long connId, Integer db, String cursor, String match, Integer count) {
        try (Jedis j = open(connId, db)) {
            int n = count == null ? 200 : Math.max(10, Math.min(SCAN_MAX, count));
            String cur = cursor == null || cursor.isBlank() ? ScanParams.SCAN_POINTER_START : cursor;
            ScanParams sp = new ScanParams().count(n);
            String m = match == null || match.isBlank() ? "*" : match;
            sp.match(m);
            ScanResult<String> sr = j.scan(cur, sp);
            List<String> keys = sr.getResult();
            Map<String, String> types = new LinkedHashMap<>();
            Map<String, Long> ttls = new LinkedHashMap<>();
            if (!keys.isEmpty()) {
                Pipeline p = j.pipelined();
                Map<String, Response<String>> tr = new LinkedHashMap<>();
                Map<String, Response<Long>> lr = new LinkedHashMap<>();
                for (String k : keys) { tr.put(k, p.type(k)); lr.put(k, p.ttl(k)); }
                p.sync();
                for (String k : keys) {
                    try { types.put(k, tr.get(k).get()); } catch (Exception ignore) { types.put(k, "unknown"); }
                    try { ttls.put(k, lr.get(k).get()); } catch (Exception ignore) { ttls.put(k, -1L); }
                }
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String k : keys) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("key", k);
                r.put("type", types.getOrDefault(k, "unknown"));
                r.put("ttl", ttls.getOrDefault(k, -1L));
                rows.add(r);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("cursor", sr.getCursor());
            out.put("keys", rows);
            out.put("match", m);
            return out;
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    // ---------------------------------------------------------------- 看一个键

    public Map<String, Object> detail(long connId, Integer db, String key) {
        if (key == null || key.isEmpty()) return fail("没有点名要看的键");
        try (Jedis j = open(connId, db)) {
            Map<String, Object> out = base(j, key);
            if (!"none".equals(out.get("type"))) fillValue(j, key, String.valueOf(out.get("type")), out);
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    private static Map<String, Object> base(Jedis j, String key) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        String type = j.type(key);
        out.put("type", type == null ? "none" : type);
        out.put("ttl", j.ttl(key));
        long mem = -1;
        try { Long m = j.memoryUsage(key); if (m != null) mem = m; } catch (Exception ignore) { /* 有的实例禁 MEMORY */ }
        if (mem >= 0) out.put("memory", mem);
        long size = -1;
        try {
            switch (type) {
                case "string" -> size = j.strlen(key);
                case "hash" -> size = j.hlen(key);
                case "list" -> size = j.llen(key);
                case "set" -> size = j.scard(key);
                case "zset" -> size = j.zcard(key);
                case "stream" -> size = j.xlen(key);
                default -> { }
            }
        } catch (Exception ignore) { }
        out.put("size", size);
        out.put("sizeLabel", sizeLabel(type, size));
        return out;
    }

    private static String sizeLabel(String type, long size) {
        if (size < 0) return "";
        return switch (type) {
            case "string" -> size + " bytes";
            case "hash" -> size + " fields";
            case "list" -> size + " items";
            case "set" -> size + " members";
            case "zset" -> size + " members";
            case "stream" -> size + " entries";
            default -> String.valueOf(size);
        };
    }

    private static void fillValue(Jedis j, String key, String type, Map<String, Object> out) {
        switch (type) {
            case "string" -> {
                long len = j.strlen(key);
                if (len > VALUE_MAX_BYTES) {
                    out.put("tooLarge", true);
                    out.put("value", null);
                    return;
                }
                byte[] raw = j.get(key.getBytes(StandardCharsets.UTF_8));
                if (raw == null) { out.put("value", ""); out.put("hex", ""); out.put("binary", false); return; }
                out.put("hex", hex(raw));
                String text = decodeUtf8(raw);
                boolean binary = text == null;
                out.put("binary", binary);
                out.put("value", binary ? hex(raw) : text);
            }
            case "hash" -> {
                Map<String, String> h = j.hgetAll(key);
                List<Map<String, Object>> rows = new ArrayList<>();
                List<String> fields = new ArrayList<>(h.keySet());
                fields.sort(Comparator.naturalOrder());
                for (String f : fields) rows.add(pair("field", f, "value", h.get(f)));
                out.put("fields", rows);
                out.put("total", h.size());
                out.put("truncated", false);
            }
            case "list" -> {
                long total = j.llen(key);
                long end = Math.min(total, COLL_MAX) - 1;
                List<String> items = total == 0 ? List.of() : j.lrange(key, 0, end);
                List<Map<String, Object>> rows = new ArrayList<>();
                for (int i = 0; i < items.size(); i++) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("index", i);
                    r.put("value", items.get(i));
                    rows.add(r);
                }
                out.put("items", rows);
                out.put("total", total);
                out.put("truncated", total > items.size());
            }
            case "set" -> {
                Set<String> s = j.smembers(key);
                List<String> members = new ArrayList<>(s);
                members.sort(Comparator.naturalOrder());
                boolean trunc = members.size() > COLL_MAX;
                if (trunc) members = members.subList(0, COLL_MAX);
                out.put("members", members);
                out.put("total", s.size());
                out.put("truncated", trunc);
            }
            case "zset" -> {
                long total = j.zcard(key);
                long end = Math.min(total, COLL_MAX) - 1;
                Set<Tuple> tuples = total == 0 ? Set.of() : j.zrangeWithScores(key, 0, end);
                List<Map<String, Object>> rows = new ArrayList<>();
                for (Tuple t : tuples) rows.add(pair("member", t.getElement(), "score", t.getScore()));
                out.put("members", rows);
                out.put("total", total);
                out.put("truncated", total > rows.size());
            }
            case "stream" -> {
                long total = j.xlen(key);
                List<StreamEntry> entries = j.xrange(key, new redis.clients.jedis.StreamEntryID("-"),
                        new redis.clients.jedis.StreamEntryID("+"), 200);
                List<Map<String, Object>> rows = new ArrayList<>();
                for (StreamEntry e : entries) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("id", e.getID().toString());
                    List<Map<String, Object>> fields = new ArrayList<>();
                    for (Map.Entry<String, String> f : e.getFields().entrySet()) fields.add(pair("field", f.getKey(), "value", f.getValue()));
                    r.put("fields", fields);
                    rows.add(r);
                }
                out.put("entries", rows);
                out.put("total", total);
                out.put("truncated", total > rows.size());
            }
            default -> out.put("value", null);
        }
    }

    // ---------------------------------------------------------------- 写动作

    public Map<String, Object> setString(long connId, Integer db, String key, String value, boolean hex, Long ttlSeconds) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            byte[] val = hex ? unhex(value) : (value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8));
            byte[] k = key.getBytes(StandardCharsets.UTF_8);
            Long ttl = ttlSeconds != null ? ttlSeconds : j.ttl(key);
            if (ttl != null && ttl > 0) j.setex(k, ttl, val); else j.set(k, val);
            return okWith("已保存到 " + key);
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> hashOp(long connId, Integer db, String key, String action,
                                      String field, String value, String oldField) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            if ("del".equals(action)) {
                if (blank(field)) return fail("要删哪个字段？");
                j.hdel(key, field);
                return okWith("已删除字段 " + field);
            }
            if (blank(field)) return fail("字段名不能为空");
            j.hset(key, field, value == null ? "" : value);
            if (oldField != null && !oldField.isEmpty() && !oldField.equals(field)) j.hdel(key, oldField);
            return okWith("已保存字段 " + field);
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> listOp(long connId, Integer db, String key, String action,
                                      Long index, String value) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            switch (action == null ? "" : action) {
                case "pushLeft" -> { j.lpush(key, value == null ? "" : value); return okWith("已从左侧插入"); }
                case "pushRight" -> { j.rpush(key, value == null ? "" : value); return okWith("已从右侧插入"); }
                case "rem" -> {
                    if (index == null) return fail("要删哪一行？");
                    List<String> v = j.lrange(key, index, index);
                    if (v.isEmpty()) return fail("这一行已经不在列表里了，请重载键值");
                    j.lrem(key, 1, v.get(0));
                    return okWith("已删除第 " + index + " 行");
                }
                case "set" -> {
                    if (index == null) return fail("要改哪一行？");
                    j.lset(key, index, value == null ? "" : value);
                    return okWith("已更新第 " + index + " 行");
                }
                default -> { return fail("不认识的操作：" + action); }
            }
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> setOp(long connId, Integer db, String key, String action, String member) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            if ("rem".equals(action)) {
                if (member == null) return fail("要删哪个成员？");
                j.srem(key, member);
                return okWith("已删除成员");
            }
            if (member == null || member.isEmpty()) return fail("成员不能为空（空串请用编辑器写入）");
            j.sadd(key, member);
            return okWith("已添加成员");
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> zsetOp(long connId, Integer db, String key, String action,
                                      String member, Double score) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            if ("rem".equals(action)) {
                if (member == null) return fail("要删哪个成员？");
                j.zrem(key, member);
                return okWith("已删除成员");
            }
            if (member == null || member.isEmpty()) return fail("成员不能为空");
            if (score == null) return fail("分数不能为空");
            j.zadd(key, score, member);
            return okWith("已保存成员（score=" + score + "）");
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> expire(long connId, Integer db, String key, Long seconds) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            if (seconds == null) {
                j.persist(key);
                return okWith("已取消过期时间（永久）");
            }
            if (seconds <= 0) return fail("过期秒数必须大于 0（取消过期请点「永久」）");
            j.expire(key, seconds);
            return okWith("已设置 " + seconds + " 秒后过期");
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> rename(long connId, Integer db, String key, String newKey) {
        if (blank(key) || blank(newKey)) return fail("新旧键名都不能为空");
        if (key.equals(newKey)) return fail("新名字和旧名字一样");
        try (Jedis j = open(connId, db)) {
            if (j.exists(newKey)) return fail("新名字「" + newKey + "」已经被占用，没有动原来的键");
            if (!j.exists(key)) return fail("这个键已经不在了，请重载键列表");
            j.rename(key, newKey);
            return okWith("已改名为 " + newKey);
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> delete(long connId, Integer db, String key) {
        if (blank(key)) return fail("键名不能为空");
        try (Jedis j = open(connId, db)) {
            long n = j.del(key);
            if (n == 0) return fail("这个键已经不在了（可能被别人删了），请刷新");
            return okWith("已删除 " + key);
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    public Map<String, Object> create(long connId, Integer db, String key, String type,
                                      String value, String field, String member, Double score, Long ttlSeconds) {
        if (blank(key)) return fail("键名不能为空");
        String t = type == null ? "string" : type;
        try (Jedis j = open(connId, db)) {
            if (j.exists(key)) return fail("键「" + key + "」已经存在，换一个名字或先删掉它");
            switch (t) {
                case "string" -> j.set(key.getBytes(StandardCharsets.UTF_8),
                        (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
                case "hash" -> j.hset(key, blank(field) ? "field" : field, value == null ? "" : value);
                case "list" -> j.rpush(key, value == null ? "" : value);
                case "set" -> j.sadd(key, value == null ? "" : value);
                case "zset" -> j.zadd(key, score == null ? 0d : score, blank(member) ? (value == null ? "member" : value) : member);
                case "stream" -> {
                    Map<String, String> h = new LinkedHashMap<>();
                    h.put(blank(field) ? "field" : field, value == null ? "" : value);
                    j.xadd(key, h, redis.clients.jedis.params.XAddParams.xAddParams());
                }
                default -> { return fail("不认识的类型：" + t); }
            }
            if (ttlSeconds != null && ttlSeconds > 0) j.expire(key, ttlSeconds);
            return okWith("已新建 " + t + " 键 " + key);
        } catch (Exception e) {
            return fail(friendly(e, connId, safeRow(connId)));
        }
    }

    // ---------------------------------------------------------------- 小工具

    private Map<String, Object> safeRow(long connId) {
        try { return dao.get(connId); } catch (Exception e) { return Map.of(); }
    }

    private static int databases(Jedis j) {
        try {
            List<String> cfg = j.configGet("databases");
            if (cfg != null && cfg.size() >= 2) return Integer.parseInt(cfg.get(1).trim());
        } catch (Exception ignore) { /* CONFIG 被禁 */ }
        int max = 0;
        Map<String, Long> ks = keyspace(j);
        for (String k : ks.keySet()) {
            if (k.startsWith("db")) {
                try { max = Math.max(max, Integer.parseInt(k.substring(2)) + 1); } catch (NumberFormatException ignore) { }
            }
        }
        return Math.max(16, max);
    }

    /** INFO keyspace → {db0: 13, db1: 0, …}（只列 Redis 自己报了数量的库） */
    private static Map<String, Long> keyspace(Jedis j) {
        Map<String, Long> out = new TreeMap<>();
        try {
            String info = j.info("keyspace");
            for (String line : info.split("\r?\n")) {
                if (!line.startsWith("db")) continue;
                int c = line.indexOf(':');
                if (c < 0) continue;
                String db = line.substring(0, c);
                long keys = 0;
                for (String part : line.substring(c + 1).split(",")) {
                    if (part.startsWith("keys=")) {
                        try { keys = Long.parseLong(part.substring(5).trim()); } catch (NumberFormatException ignore) { }
                    }
                }
                out.put(db, keys);
            }
        } catch (Exception ignore) { }
        return out;
    }

    private static Map<String, Object> pair(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", msg);
        return out;
    }

    private static Map<String, Object> okWith(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("message", msg);
        return out;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static long num(Object o, long dflt) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return dflt;
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (NumberFormatException e) { return dflt; }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", "");
        if ((t.length() & 1) == 1) throw new IllegalArgumentException("十六进制串长度必须是偶数");
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(t.charAt(i * 2), 16);
            int lo = Character.digit(t.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("十六进制串里有不是 0-9a-f 的字符");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** 严格 UTF-8：解不开就是二进制值，界面改成 HEX 显示（不拿替换符把原文悄悄改掉）。 */
    private static String decodeUtf8(byte[] raw) {
        try {
            CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            String s = dec.decode(ByteBuffer.wrap(raw)).toString();
            if (s.indexOf('\u0000') >= 0) return null;
            return s;
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
