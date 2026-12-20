package com.agenthub.authz;

import com.agenthub.cfg.Config;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 手机/外网访问的<b>密码</b>与<b>会话</b>（用户点单「访问时让我输密码，或在工具箱里维护密码」）。
 *
 * <p>原来的闸是「地址里带令牌 → 写进 Cookie → 之后每个请求靠 Cookie 带令牌」。手机侧的浏览器/应用内网页
 * 不一定存 Cookie，于是页面能打开、后面的接口全部 403（实测日志就是这个形状）——发起不了任务、很多操作都不行。
 * 这一版把凭证换成「密码 → 会话」：
 * <ul>
 *   <li>密码只在<b>本机</b>（回环来源）设置与清除，工具箱「手机访问」卡里维护；盘上只存 PBKDF2 加盐哈希，
 *       不存明文，也不与电脑的 Windows 密码发生任何关系（平台不读、也不该读那个）；</li>
 *   <li>手机打开地址先过登录页，输对换一个随机会话令牌：Cookie（HttpOnly）、响应体（页面存进 sessionStorage、
 *       之后走请求头 X-AgentHub-Session）、URL 参数 st（SSE 连接没法带请求头）三路任一命中都算已登录；</li>
 *   <li>会话只存内存、默认 12 小时、每次使用顺延；平台重启即全部失效（手机重输一次密码）；</li>
 *   <li>防爆破：60 秒内连错 {@value #MAX_FAIL} 次锁 60 秒（经隧道来的请求来源地址都是本机回环，按来源分不出
 *       谁是谁，所以只能是全局一把锁）。</li>
 * </ul>
 * 本机（回环 Host）的请求从不经过这道闸——电脑上用平台不会被问密码。
 */
public final class LanAuth {
    private static final Logger log = LoggerFactory.getLogger(LanAuth.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private static final SecureRandom RNG = new SecureRandom();
    private static final int ITER = 120_000;
    private static final int MIN_LEN = 4, MAX_LEN = 64;
    private static final int MAX_FAIL = 8;
    private static final long WINDOW_MS = 60_000L;
    public static final long SESSION_MS = 12 * 3600_000L;

    /** 盘上那一行：盐与哈希都是十六进制。 */
    record Stored(String salt, String hash, long updatedAt) { }

    private final Path file;
    private volatile Stored stored;
    private final Map<String, Long> sessions = new ConcurrentHashMap<>();
    private int failCount;
    private long failSince, lockUntil;

    public LanAuth(Config cfg) {
        this.file = cfg.dataDir.resolve("lan-pass.json");
        try {
            if (Files.isRegularFile(file)) {
                Stored s = OM.readValue(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
                if (s != null && s.salt() != null && s.hash() != null && !s.salt().isEmpty() && !s.hash().isEmpty()) this.stored = s;
            }
        } catch (Exception e) {
            log.error("手机访问密码读不了（{}），按「没设密码」处理：{}", file, e.getMessage());
        }
    }

    public boolean configured() { return stored != null; }
    public long updatedAt() { return stored == null ? 0 : stored.updatedAt(); }

    /** 设置（或替换）密码。只在回环来源的接口里被调用——调用方负责判来源，这里只管口令像不像样与落盘。 */
    public synchronized void setPassword(String pw) throws Exception {
        String p = pw == null ? "" : pw;
        if (p.length() < MIN_LEN || p.length() > MAX_LEN) {
            throw new IllegalArgumentException("密码长度要在 " + MIN_LEN + " ~ " + MAX_LEN + " 位之间");
        }
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        Stored s = new Stored(HexFormat.of().formatHex(salt), hash(p, salt), System.currentTimeMillis());
        write(s);
        this.stored = s;
        sessions.clear();          // 换了密码：旧会话全部作废
        log.info("手机访问密码已更新 → {}", file);
    }

    /** 清除密码：回到「没设密码」的口径（此时是否放行仍由原来的令牌闸决定）。旧会话一并作废。 */
    public synchronized void clearPassword() throws Exception {
        Files.deleteIfExists(file);
        this.stored = null;
        sessions.clear();
        log.info("手机访问密码已清除");
    }

    /**
     * 校验密码；对了发一个新会话令牌，错了回 null。调用方先确认 {@link #configured()}。
     * 没设密码时一律回 null（不存在「空密码也能登录」这回事）。
     */
    public synchronized String login(String pw) {
        if (stored == null) return null;
        long now = System.currentTimeMillis();
        if (now < lockUntil) return null;
        if (now - failSince > WINDOW_MS) { failSince = now; failCount = 0; }
        if (pw == null || !MessageDigest.isEqual(hashBytes(pw, stored), HexFormat.of().parseHex(stored.hash()))) {
            failCount++;
            if (failCount >= MAX_FAIL) lockUntil = now + WINDOW_MS;
            return null;
        }
        failCount = 0;
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        String t = HexFormat.of().formatHex(raw);
        sessions.put(t, now + SESSION_MS);
        return t;
    }

    /** 此刻是不是锁着（界面据此把「密码不对」和「试太多次被锁」分开说）。 */
    public synchronized boolean locked() { return System.currentTimeMillis() < lockUntil; }

    /** 会话令牌对不对（过期即无效；用一次顺延一次）。没设密码时任何令牌都不算数。 */
    public boolean sessionOk(String token) {
        if (stored == null || token == null || token.isBlank()) return false;
        long now = System.currentTimeMillis();
        Long exp = sessions.get(token);
        if (exp == null) return false;
        if (now > exp) { sessions.remove(token); return false; }
        sessions.replace(token, exp, now + SESSION_MS);
        return true;
    }

    private static String hash(String pw, byte[] salt) { return HexFormat.of().formatHex(hashBytes(pw, new Stored(
        HexFormat.of().formatHex(salt), "", 0))); }

    private static byte[] hashBytes(String pw, Stored s) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), HexFormat.of().parseHex(s.salt()), ITER, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("密码哈希算不出来：" + e.getMessage(), e);
        }
    }

    private void write(Stored s) throws Exception {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".lan-pass.", ".tmp");
        try {
            Files.writeString(tmp, OM.writeValueAsString(s), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Exception ignore) { /* 没搬走的那份临时文件 */ }
        }
    }
}
