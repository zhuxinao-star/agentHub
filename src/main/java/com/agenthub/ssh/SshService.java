package com.agenthub.ssh;

import com.agenthub.sq.CryptoService;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SSH 终端的全部动作：连一台机器（口令或私钥）、开一个交互 shell（PTY）、转发输入输出、
 * 改窗口大小、断开；以及 SFTP 的列目录 / 下载 / 上传。
 *
 * <p>交互 shell 的输出走 SSE（SseEmitter）：这只读端 <b>永远不往服务端建 WebSocket</b>，
 * 平台统一端口 /hub 的前缀规则对 MVC 的 SSE 一样生效，少开一条旁路。输入是普通 POST，
 * 数据用 base64 承载，避免 UTF-8 / 二进制在 JSON 里被二次转义。
 *
 * <p>主机密钥与 FinalShell 一样「首次自动接受」：不弹指纹确认，但连上后把 SHA256 指纹
 * 回给界面，界面上常显这一句「未校验」——不假装做过 known_hosts。
 *
 * <p>口令 / 私钥 / 私钥口令只在这里解密，出参永远不带密文或明文。
 */
public final class SshService {

    /** 同时最多几个终端（每个终端一条 SSH 连接 + 一个读线程）。 */
    private static final int MAX_SESSIONS = 8;
    /** 空闲多久自动断开：与 FinalShell 的默认行为一致，防着人忘了关。 */
    private static final long IDLE_MS = 30L * 60 * 1000;
    /** SSE 连上之前最多缓存多少输出字节（shell 的登录 banner 常在这段时间吐完）。 */
    private static final int BACKLOG_MAX = 512 * 1024;
    /** 单次 SFTP 列目录最多画多少条（再多浏览器也画不动）。 */
    private static final int LIST_MAX = 5000;

    private final SshDao dao;
    private final CryptoService crypto;
    private final Map<String, Live> live = new ConcurrentHashMap<>();
    /** 一个浏览器页面一条 SSE，多终端共用：浏览器对同一来源的 HTTP/1.1 长连接只有 6 条，
     *  每个标签各开一条的话开到第 6 个终端连输入都发不出去。帧里带 sid，前端按标签分发。 */
    private final Map<String, SseEmitter> clients = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ssh-sweeper");
        t.setDaemon(true);
        return t;
    });

    public SshService(SshDao dao, CryptoService crypto) {
        this.dao = dao;
        this.crypto = crypto;
        sweeper.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 连接登记辅助

    private Map<String, Object> row(long connId) throws Exception {
        Map<String, Object> r = dao.get(connId);
        if (r == null) throw new IllegalArgumentException("这个连接不存在（可能已被删掉），请刷新连接名单");
        return r;
    }

    /** 打开一条已认证的会话：先 TCP 连上，再按 auth_type 挂口令或私钥，最后 auth 验证。 */
    private Conn openAuth(Map<String, Object> r, AtomicReference<PublicKey> keyRef) throws Exception {
        String host = str(r.get("host"));
        int port = (int) num(r.get("port"), 22);
        String user = str(r.get("username"));
        int timeout = (int) num(r.get("timeout_ms"), 15000);

        SshClient client = SshClient.setUpDefaultClient();
        // 首次自动接受（FinalShell 同款）；指纹只用于回显，不写 known_hosts
        client.setServerKeyVerifier((session, remoteAddress, serverKey) -> {
            keyRef.compareAndSet(null, serverKey);
            return true;
        });
        client.start();
        try {
            ClientSession s = client.connect(user, host, port).verify(timeout, TimeUnit.MILLISECONDS).getSession();
            String authType = str(r.get("auth_type"));
            String password = crypto.decrypt(str(r.get("password_enc")));
            String keyText = crypto.decrypt(str(r.get("private_key_enc")));
            if ("key".equalsIgnoreCase(authType)) {
                if (keyText == null || keyText.isBlank())
                    throw new IllegalArgumentException("这个连接登记的是私钥登录，但私钥是空的——请回连接管理里补上私钥");
                String pass = crypto.decrypt(str(r.get("key_passphrase_enc")));
                FilePasswordProvider pp = (pass == null || pass.isBlank())
                        ? FilePasswordProvider.EMPTY : FilePasswordProvider.of(pass);
                Iterable<KeyPair> ids;
                try {
                    ids = SecurityUtils.loadKeyPairIdentities(s, null,
                            new ByteArrayInputStream(keyText.getBytes(StandardCharsets.UTF_8)), pp);
                } catch (Exception e) {
                    throw new IllegalArgumentException("私钥读不出来：" + brief(e)
                            + "（支持 PEM / OpenSSH 的 RSA、ECDSA；Ed25519 需要额外算法库，暂不支持）");
                }
                int n = 0;
                for (KeyPair kp : ids) {
                    s.addPublicKeyIdentity(kp);
                    n++;
                }
                if (n == 0) throw new IllegalArgumentException("私钥里没有可用的密钥对");
            } else {
                if (password == null) password = "";
                s.addPasswordIdentity(password);
            }
            try {
                s.auth().verify(timeout, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                throw new IllegalArgumentException("认证没通过：用户名 / "
                        + ("key".equalsIgnoreCase(authType) ? "私钥" : "口令") + " 不对，或者服务器不允许这种登录方式。"
                        + "（服务器回：" + brief(e) + "）");
            }
            return new Conn(client, s);
        } catch (Exception e) {
            client.stop();
            throw e;
        }
    }

    // ---------------------------------------------------------------- 连接体检

    public Map<String, Object> check(long connId) {
        Map<String, Object> out = new LinkedHashMap<>();
        SshClient client = null;
        try {
            Map<String, Object> r = row(connId);
            AtomicReference<PublicKey> keyRef = new AtomicReference<>();
            Conn c = openAuth(r, keyRef);
            client = c.client;
            out.put("ok", true);
            out.put("serverVersion", c.session.getServerVersion());
            out.put("server", str(r.get("host")) + ":" + num(r.get("port"), 22));
            PublicKey pk = keyRef.get();
            out.put("hostKeyFingerprint", pk == null ? null : KeyUtils.getFingerPrint(pk));
            out.put("note", "主机指纹未校验（首次自动接受，与 FinalShell 默认行为一致）");
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", brief(e));
            return out;
        } finally {
            closeQuietly(client);
        }
    }

    // ---------------------------------------------------------------- 交互 shell

    public Map<String, Object> openShell(long connId, Integer cols, Integer rows, String clientId) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            if (clientId == null || clientId.isBlank())
                throw new IllegalArgumentException("缺少页面标识 clientId，请刷新页面再试");
            if (live.size() >= MAX_SESSIONS)
                throw new IllegalArgumentException("已经有 " + MAX_SESSIONS + " 个终端会话了，先关掉不用的再开");
            Map<String, Object> r = row(connId);
            AtomicReference<PublicKey> keyRef = new AtomicReference<>();
            Conn c = openAuth(r, keyRef);
            ChannelShell shell;
            try {
                shell = c.session.createShellChannel();
                shell.setUsePty(true);
                shell.setPtyType("xterm-256color");
                shell.setPtyColumns(clamp(cols == null ? 120 : cols, 20, 500));
                shell.setPtyLines(clamp(rows == null ? 32 : rows, 5, 200));
                shell.open().verify(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                closeQuietly(c.client);
                throw new IllegalArgumentException("shell 开不起来：" + brief(e));
            }
            // 登录 shell 的名字只用来决定「要不要注入提示符钩子」：bash / zsh 才注入，
            // 其它（sh / dash / fish / cmd）宁可不做——那等于往人家终端里打一串自己的命令。
            String loginShell = loginShellName(c.session);
            Live l = new Live(UUID.randomUUID().toString(), connId, clientId, live,
                    c.client, c.session, shell, shell.getInvertedIn(), shell.getInvertedOut());
            // 输出流可能先于会话打开（前端进页面就挂了 SSE）：挂上共用的那条，少一次 backlog 补发
            SseEmitter em = clients.get(clientId);
            if (em != null) l.emitter = em;
            live.put(l.id, l);
            l.reader.start();
            out.put("ok", true);
            out.put("sessionId", l.id);
            out.put("loginShell", loginShell);
            out.put("serverVersion", c.session.getServerVersion());
            PublicKey pk = keyRef.get();
            out.put("hostKeyFingerprint", pk == null ? null : KeyUtils.getFingerPrint(pk));
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", brief(e));
            return out;
        }
    }

    /** 登录 shell 的名字（bash / zsh / sh …）。取不到就回空串，界面退化成「手动浏览 + 刷新」。 */
    private static String loginShellName(ClientSession s) {
        try {
            ClientChannel ch = s.createExecChannel(
                    "printf '%s' \"${SHELL:-$(getent passwd \"$(id -un)\" 2>/dev/null | cut -d: -f7)}\"");
            ch.open().verify(8, TimeUnit.SECONDS);
            String v;
            try (InputStream in = ch.getInvertedOut()) {
                v = new String(in.readNBytes(128), StandardCharsets.UTF_8).trim();
            } finally {
                try { ch.close(false); } catch (Exception ignore) { }
            }
            int i = v.lastIndexOf('/');
            return i >= 0 ? v.substring(i + 1) : v;
        } catch (Exception e) {
            return "";
        }
    }

    public Map<String, Object> input(String id, String dataB64) {
        Live l = live.get(id);
        if (l == null) return fail("这个终端已经断开了");
        try {
            byte[] b = java.util.Base64.getDecoder().decode(dataB64 == null ? "" : dataB64);
            l.write(b);
            return ok();
        } catch (Exception e) {
            return fail(brief(e));
        }
    }

    public Map<String, Object> resize(String id, Integer cols, Integer rows) {
        Live l = live.get(id);
        if (l == null) return fail("这个终端已经断开了");
        try {
            l.shell.sendWindowChange(clamp(cols == null ? 120 : cols, 20, 500),
                    clamp(rows == null ? 32 : rows, 5, 200));
            return ok();
        } catch (Exception e) {
            return fail(brief(e));
        }
    }

    public Map<String, Object> close(String id) {
        Live l = live.remove(id);
        if (l != null) l.close("客户端主动断开");
        return ok();
    }

    public void closeByConn(long connId) {
        for (Live l : live.values()) {
            if (l.connId == connId && live.remove(l.id) != null) l.close("连接登记被删除");
        }
    }

    /**
     * 一个页面一条输出流，多个终端共用。帧里带 sid，前端把字节写进对应标签的 xterm。
     * 浏览器关页 / 断网时 EventSource 断开 → 这一页的 SSH 会话全部收掉（关页即断）。
     */
    public SseEmitter stream(String clientId) {
        if (clientId == null || clientId.isBlank())
            throw new IllegalArgumentException("缺少页面标识 clientId，请刷新页面再试");
        SseEmitter em = new SseEmitter(0L);
        em.onCompletion(() -> detachClient(clientId, em));
        em.onError(t -> detachClient(clientId, em));
        em.onTimeout(() -> detachClient(clientId, em));
        SseEmitter prev = clients.put(clientId, em);
        if (prev != null) {
            // 同一页面重连：旧流已经有新流接管，收掉它，别让它触发「关页即断」
            try { prev.complete(); } catch (Exception ignore) { }
        }
        try {
            em.send(SseEmitter.event().name("ready").data(clientId));
            // 现有终端在流挂上之前吐出的内容从 backlog 补发
            for (Live l : live.values()) {
                if (!clientId.equals(l.clientId)) continue;
                byte[] backlog;
                synchronized (l) {
                    if (l.closed) continue;
                    l.emitter = em;
                    backlog = l.takeBacklog();
                }
                if (backlog.length > 0)
                    em.send(SseEmitter.event().name("out").data(outFrame(l.id, backlog)));
            }
        } catch (Exception e) {
            detachClient(clientId, em);
            throw new IllegalArgumentException("输出流建立失败：" + brief(e));
        }
        return em;
    }

    private static Map<String, Object> outFrame(String sid, byte[] data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sid", sid);
        m.put("b64", java.util.Base64.getEncoder().encodeToString(data));
        return m;
    }

    private static Map<String, Object> exitFrame(String sid, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sid", sid);
        m.put("reason", reason == null ? "" : reason);
        return m;
    }

    private void detachClient(String clientId, SseEmitter em) {
        // 只有「当前挂着的这条」被断开才收会话；被新流替换掉的旧流不许误杀
        if (!clients.remove(clientId, em)) return;
        List<Live> mine = new ArrayList<>();
        for (Live l : live.values()) {
            if (clientId.equals(l.clientId) && live.remove(l.id) != null) mine.add(l);
        }
        // 浏览器那边已经没人看这些终端了：照着 FinalShell 的「关页即断」全部收掉
        for (Live l : mine) l.close("输出流断开");
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        for (Live l : live.values()) {
            if (now - l.lastActivity > IDLE_MS) {
                if (live.remove(l.id) != null) l.close("闲置超过 30 分钟，已自动断开");
            }
        }
        for (Map.Entry<String, SseEmitter> e : clients.entrySet()) {
            try {
                e.getValue().send(SseEmitter.event().name("ping").data("t"));
            } catch (Exception ex) {
                detachClient(e.getKey(), e.getValue());
            }
        }
    }

    // ---------------------------------------------------------------- SFTP

    /** 列一个目录。path 传空就从登录用户的 home（canonicalPath(".")）开始。 */
    public Map<String, Object> list(long connId, String path) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> r = row(connId);
            AtomicReference<PublicKey> keyRef = new AtomicReference<>();
            Conn c = openAuth(r, keyRef);
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(c.session)) {
                String dir = sftp.canonicalPath(path == null || path.isBlank() ? "." : path);
                List<Map<String, Object>> rows = new ArrayList<>();
                int n = 0;
                for (SftpClient.DirEntry e : sftp.readDir(dir)) {
                    String name = e.getFilename();
                    if (name == null || ".".equals(name) || "..".equals(name)) continue;
                    if (++n > LIST_MAX) break;
                    SftpClient.Attributes a = e.getAttributes();
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", name);
                    row.put("dir", a.isDirectory());
                    row.put("link", a.isSymbolicLink());
                    row.put("size", a.getSize());
                    row.put("mtime", a.getModifyTime() == null ? 0 : a.getModifyTime().toMillis());
                    row.put("perms", perms(a));
                    rows.add(row);
                }
                rows.sort(Comparator.<Map<String, Object>, Boolean>comparing(m -> !Boolean.TRUE.equals(m.get("dir")))
                        .thenComparing(m -> String.valueOf(m.get("name")), String.CASE_INSENSITIVE_ORDER));
                out.put("ok", true);
                out.put("path", dir);
                out.put("truncated", n > LIST_MAX);
                out.put("entries", rows);
            } finally {
                closeQuietly(c.client);
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", brief(e));
        }
        return out;
    }

    /** 把一个远端文件原样写进 HTTP 响应（下载）。 */
    public void download(long connId, String path, java.io.OutputStream httpOut) throws Exception {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("没有指定要下载的远端文件");
        Map<String, Object> r = row(connId);
        AtomicReference<PublicKey> keyRef = new AtomicReference<>();
        Conn c = openAuth(r, keyRef);
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(c.session)) {
            SftpClient.Attributes a = sftp.stat(path);
            if (a.isDirectory()) throw new IllegalArgumentException("这是一个目录，不能当文件下载");
            try (InputStream in = sftp.read(path)) {
                in.transferTo(httpOut);
            }
            httpOut.flush();
        } finally {
            closeQuietly(c.client);
        }
    }

    /** 读 HTTP 请求体，直接写进远端文件（上传，不落本地临时文件、不设大小上限）。 */
    public Map<String, Object> upload(long connId, String path, InputStream body) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (path == null || path.isBlank()) return fail("没有指定远端目标路径");
        try {
            Map<String, Object> r = row(connId);
            AtomicReference<PublicKey> keyRef = new AtomicReference<>();
            Conn c = openAuth(r, keyRef);
            try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(c.session)) {
                long size = 0;
                try (OutputStream os = sftp.write(path)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = body.read(buf)) >= 0) {
                        if (n == 0) continue;
                        os.write(buf, 0, n);
                        size += n;
                    }
                }
                out.put("ok", true);
                out.put("bytes", size);
                return out;
            } finally {
                closeQuietly(c.client);
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", brief(e));
            return out;
        }
    }

    /** SFTP 权限位（0 = 服务器没给）：画成 rwxr-xr-x 这种，界面上能直接看出可读可写。 */
    private static String perms(SftpClient.Attributes a) {
        int p = a.getPermissions();
        if (p == 0) return "";
        StringBuilder sb = new StringBuilder(a.isDirectory() ? "d" : "-");
        int[] bits = {0400, 0200, 0100, 040, 020, 010, 04, 02, 01};
        char[] chars = {'r', 'w', 'x', 'r', 'w', 'x', 'r', 'w', 'x'};
        for (int i = 0; i < bits.length; i++) sb.append((p & bits[i]) != 0 ? chars[i] : '-');
        return sb.toString();
    }

    // ---------------------------------------------------------------- 内部结构

    /** 一次「连上并且已认证」的结果：调用方负责最后 stop 客户端。 */
    private record Conn(SshClient client, ClientSession session) { }

    /** 一条活着的交互终端。读线程把远端输出推给 SSE；输入从 POST 进来写到远端。 */
    private static final class Live {
        final String id;
        final long connId;
        final String clientId;
        final Map<String, Live> registry;
        final SshClient client;
        final ClientSession session;
        final ChannelShell shell;
        final OutputStream toRemote;
        final InputStream fromRemote;
        final ByteArrayOutputStream backlog = new ByteArrayOutputStream();
        final Thread reader;
        SseEmitter emitter;
        volatile long lastActivity = System.currentTimeMillis();
        private volatile boolean closed;

        Live(String id, long connId, String clientId, Map<String, Live> registry,
             SshClient client, ClientSession session, ChannelShell shell,
             OutputStream toRemote, InputStream fromRemote) {
            this.id = id;
            this.connId = connId;
            this.clientId = clientId;
            this.registry = registry;
            this.client = client;
            this.session = session;
            this.shell = shell;
            this.toRemote = toRemote;
            this.fromRemote = fromRemote;
            this.reader = new Thread(this::pump, "ssh-" + id.substring(0, 8));
            this.reader.setDaemon(true);
        }

        void write(byte[] b) throws IOException {
            toRemote.write(b);
            toRemote.flush();
            lastActivity = System.currentTimeMillis();
        }

        byte[] takeBacklog() {
            byte[] b = backlog.toByteArray();
            backlog.reset();
            return b;
        }

        private void pump() {
            // 一次读完之后把内核/通道里已经排队的字节一起取走：命令刷屏时不再一个字符一条 SSE。
            // available() 只是「此刻已有」，取不到就立刻返回等下一次阻塞读，不会多等。
            byte[] buf = new byte[64 * 1024];
            String reason = "远端结束了这个会话";
            try {
                int n;
                while (!closed && (n = fromRemote.read(buf)) >= 0) {
                    if (n == 0) continue;
                    int queued = fromRemote.available();
                    while (queued > 0 && n < buf.length) {
                        int r = fromRemote.read(buf, n, Math.min(queued, buf.length - n));
                        if (r <= 0) break;
                        n += r;
                        queued = fromRemote.available();
                    }
                    lastActivity = System.currentTimeMillis();
                    byte[] out = Arrays.copyOf(buf, n);
                    boolean sent = false;
                    synchronized (this) {
                        if (emitter != null) {
                            try {
                                emitter.send(SseEmitter.event().name("out").data(outFrame(id, out)));
                                sent = true;
                            } catch (Exception e) {
                                emitter = null;
                            }
                        }
                        if (!sent) {
                            if (backlog.size() + n > BACKLOG_MAX) {
                                byte[] keep = trimBacklog(backlog.toByteArray(), BACKLOG_MAX - n);
                                backlog.reset();
                                backlog.write(keep, 0, keep.length);
                            }
                            backlog.write(out, 0, n);
                        }
                    }
                }
            } catch (Exception e) {
                reason = "读取中断：" + brief(e);
            } finally {
                // 远端自己结束了：登记表里也要摘掉，别让死会话一直占着并发名额
                registry.remove(id);
                close(reason);
            }
        }

        private static byte[] trimBacklog(byte[] all, int keep) {
            if (keep <= 0) return new byte[0];
            if (keep >= all.length) return all;
            return Arrays.copyOfRange(all, all.length - keep, all.length);
        }

        synchronized void close(String reason) {
            if (closed) return;
            closed = true;
            SseEmitter em = emitter;
            emitter = null;
            if (em != null) {
                // 这条流是同一页面所有终端共用的，这里只发「这一条退出」的帧，不能 complete
                try { em.send(SseEmitter.event().name("exit").data(exitFrame(id, reason))); } catch (Exception ignore) { }
            }
            try { shell.close(false); } catch (Exception ignore) { }
            try { session.close(false); } catch (Exception ignore) { }
            try { client.stop(); } catch (Exception ignore) { }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static Map<String, Object> ok() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        return out;
    }

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", msg);
        return out;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private static String brief(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        if (m == null || m.isBlank()) return e.getClass().getSimpleName();
        Throwable c = e.getCause();
        if (c != null && c != e) {
            String cm = c.getMessage();
            if (cm != null && !cm.isBlank() && !m.contains(cm)) return m + " / " + cm;
        }
        return m;
    }

    private static void closeQuietly(SshClient c) {
        if (c != null) try { c.stop(); } catch (Exception ignore) { }
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }

    private static long num(Object o, long dflt) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return dflt;
        try { return Long.parseLong(String.valueOf(o).trim()); } catch (NumberFormatException e) { return dflt; }
    }
}
