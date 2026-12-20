package com.agenthub.api;

import com.agenthub.cfg.Config;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HTTP 边界：把「这个服务只该由本机自己人点」这件事从配置文件里的一句注释，变成代码当场判的一条闸。
 *
 * <p>为什么非要有这一层（docs/10 §6.1-S1）：整个 /api 是无认证的——本机自用可以接受「不登录」，
 * 但接受不了「任意网页进得来」。浏览器把恶意域名解析到 127.0.0.1（DNS rebinding）就绕过了同源策略，
 * 于是那 72 个端点等于对公网开了个口子：任意读文件、任意写盘、以任意 workdir 起子进程、git push。
 * 这一层不需要用户体系，只判一件事——<b>这个请求是不是冲着「回环地址上的本服务」来的</b>：
 *
 * <ul>
 *   <li>{@code Host} 的主机名必须∈{回环那几个名字} ∪ {@code net.allowed-hosts}。rebinding 的 Host 是
 *       攻击者的域名，当场挡掉；这是全方法适用的一条，GET 也挡。</li>
 *   <li>带来 {@code Origin} 的请求（浏览器发 POST/PUT/DELETE 与跨域预检时必带），其主机名要过同一道判。
 *       <b>这条只管写方法</b>：GET/HEAD/OPTIONS 即使 Origin 是外域也放行——浏览器从别的标签页读接口也会带
 *       Origin，挡掉它只是把用户自己"打开一个 URL 看看"的手动能力收走，而读操作本身不改任何状态。
 *       这一条挡的是不用 rebinding 的打法：网页里一行 {@code <form method=POST action="http://127.0.0.1:8321/api/shutdown">}
 *       点了就出去（无 body 的「简单请求」不受同源策略约束）。curl、脚本、CLI 不发 Origin——照旧放行，
 *       因为这台机器上本就没有外部凭证，把本机命令行一起挡掉只是把自己关在门外。</li>
 *   <li>{@code Origin: null}（file:// 页面、沙箱 iframe）对写方法一律拒。</li>
 * </ul>
 *
 * <p><b>只比主机名、不比端口</b>是刻意的：平台模式下界面是走网关（8317）反代进来、带 {@code /hub} 前缀的
 * （见 {@link Config#publicBaseUrl}），这时 Host 与 Origin 的端口都不是 8321，按端口判会把平台模式自己锁在门外。
 * 少判端口会不会松？松的那一格是「本机另一个端口上的程序发来的请求」——它本来就在回环里，能干的坏事跟本服务
 * 同权限，不属于这道闸要挡的「外部网页」。
 *
 * <p>拒绝一律回 403 + 中文说明（说清是哪一条没过），并且计数：界面上「看不见被挡的请求」跟「没有请求」
 * 是两回事，运维时值得知道有没有人在试。
 */
public final class HttpBoundary implements Filter {
    private static final Logger log = LoggerFactory.getLogger(HttpBoundary.class);

    /** 回环的几种写法。IPv6 的 {@code [::1]} 在 Host 头里带方括号，取名字时先剥。 */
    private static final Set<String> LOOPBACK = Set.of(
        "127.0.0.1", "localhost", "::1", "ip6-localhost", "ip6-loopback");
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    /** 拒绝回执里带中文说明，所以必须走 JSON 转义，不能手拼字符串。Mapper 线程安全，整个 Filter 共用一份。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
        new com.fasterxml.jackson.databind.ObjectMapper();

    private final Set<String> hosts = new LinkedHashSet<>(LOOPBACK);
    private final AtomicLong denied = new AtomicLong();
    /** 最近一次拒绝的原因，只留一条（给日志与界面上那句「有没有人从外面打进来」用，不是审计账）。 */
    private volatile String lastDeny = "";
    /** LAN 访问（第六十一批补，手机）：开关与令牌都来自 Config——令牌是局域网来宾的唯一凭证。 */
    private final boolean lanAccess;
    private final String lanToken;
    /** 手机访问密码与会话（没设密码时这一路恒不生效，闸与原来一模一样）。 */
    private final com.agenthub.authz.LanAuth lanAuth;
    private final String pathPrefix;

    public HttpBoundary(Config cfg, com.agenthub.authz.LanAuth lanAuth) {
        for (String h : cfg.allowedHosts) {
            String n = name(h);
            if (n != null) hosts.add(n);
        }
        this.lanAccess = cfg.lanAccess;
        this.lanToken = cfg.lanToken == null ? "" : cfg.lanToken;
        this.lanAuth = lanAuth;
        this.pathPrefix = cfg.pathPrefix == null ? "" : cfg.pathPrefix;
        if (!cfg.allowNonLoopback) {
            // 只绑回环时，本机名（如 DESKTOP-ABC）也就能从浏览器里输 http://DESKTOP-ABC:8321 进来——
            // 而这个名字会被 DNS 指到别处，所以它不该算「自己人」；显式配了才算（见 net.allowed-hosts）。
            log.info("HTTP 边界：只认回环 Host/Origin（{}），非本机来源一律 403", LOOPBACK);
        } else {
            log.warn("HTTP 边界：net.allow-non-loopback=true，额外认 {}——此时服务对局域网可达，"
                + "无认证的读写口对同网段就是敞开的，请确认这是你要的", cfg.allowedHosts);
        }
        if (lanAccess) {
            if (lanToken.isBlank()) {
                // Config 那侧令牌生成失败（磁盘写不了）会把空串递过来——LAN 等于关着，安全方向的失败
                log.warn("HTTP 边界：network.lan-access=true 但令牌为空——非白名单来源将全部 403，开关等于没开");
            } else {
                log.warn("HTTP 边界：network.lan-access=true——局域网来宾持令牌放行（URL ?t= / Cookie ah_t / 头"
                    + " X-AgentHub-Token 任一命中），无令牌一律 403。HTTP 明文，只建议可信网络");
            }
        }
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
        throws IOException, ServletException {
        if (!(req instanceof HttpServletRequest h) || !(res instanceof HttpServletResponse r)) {
            chain.doFilter(req, res);
            return;
        }
        String why = reject(h);
        if (why != null) {
            deny(h, r, why);
            return;
        }
        chain.doFilter(req, res);
    }

    /** 该拒就回中文理由，该放就回 null。判定顺序：先 Host（所有方法），再 Origin（带了才判）。
     *  LAN 访问（第六十一批补）：Host 不在白名单时，若 lan-access 开着且请求带着有效令牌
     *  （URL ?t= / Cookie ah_t / 头 X-AgentHub-Token 任一命中）＝局域网来宾，只豁免 Host 这一道；
     *  后面的 Origin 与写方法检查照做。手机页面的 Origin 通常与 Host 同主机，因此同 Host 或显式白名单放行，
     *  但 {@code Origin: null} 的写操作仍然拒。无令牌一律拒（读也一样——LAN 上的 /api/fs/read 是敏感口）。 */
    String reject(HttpServletRequest h) {
        String host = name(h.getHeader("Host"));
        if (host == null) {
            return "请求里没有 Host 头，平台认不出它是冲哪儿来的（正常浏览器与 curl 都会带）。";
        }
        boolean lanGuest = false;
        // 登录这一发自己不能被这道闸拦（它就是用来换会话的）：开着局域网访问就放行，但下面照判 Origin。
        boolean isLogin = h.getRequestURI() != null && h.getRequestURI().endsWith("/api/lan/login");
        if (!hosts.contains(host)) {
            boolean byToken = lanAccess && tokenOk(h);
            // 密码闸：设了密码之后，「输对密码换来的会话」与「地址里的令牌」都能过；两者都没有才要登录
            boolean bySession = lanAccess && lanAuth != null && lanAuth.configured() && lanAuth.sessionOk(sessionOf(h));
            if (isLogin && lanAccess) {
                lanGuest = true;
            } else if (byToken || bySession) {
                lanGuest = true;
            } else if (lanAccess && lanAuth != null && lanAuth.configured()) {
                return NEED_PASS;
            } else if (lanAccess) {
                return "局域网来源，但令牌缺失或不对：手机/平板请用带 ?t=令牌 的完整地址打开一次"
                    + "（页面会记住），或检查 network.lan-token 是否改过。";
            } else {
                return "Host 不是本机回环地址，也不是 net.allowed-hosts 里配的名字：" + host
                    + "。这看着像从别的域名打过来的请求（DNS rebinding 就是这个形状），平台只接 127.0.0.1/localhost。";
            }
        }
        String origin = h.getHeader("Origin");
        if (origin != null && !origin.isBlank()) {
            // "null" 是浏览器真会发出来的 Origin 值（file:// 页面、被 sandbox 的 iframe），不是「没填」，
            // 所以它必须在取主机名之前单独判掉——否则 "null" 会被当成一个叫 null 的主机名往下比。
            boolean safe = SAFE_METHODS.contains(h.getMethod().toUpperCase(Locale.ROOT));
            if (origin.trim().equalsIgnoreCase("null")) {
                if (safe) return null;
                return "请求来源写的是 Origin: null（本地文件页面或被沙箱隔离的页面）。"
                    + "平台只接受本机页面发来的写操作；界面自己是 http://127.0.0.1 这个来源，不受这条影响。";
            }
            String on = name(origin);
            if (on == null) {
                if (safe) return null;
                return "请求来源 Origin 看不出主机名：" + origin + "（平台只认本机回环上的来源）。";
            }
            if (!hosts.contains(on) && !(lanGuest && on.equals(host))) {
                // 与上面两条 Origin 分支同一个口径：Origin 只关「谁点了写操作」，读一律放行。
                // 浏览器对 GET 也发 Origin（比如从别的标签页直接访问接口），把 GET 挡掉就等于
                // 收走了用户本来就有的「在浏览器地址栏看一眼 JSON」的能力，而它挡不住真正的威胁。
                if (safe) return null;
                return "请求来源 Origin 不是本机回环地址、net.allowed-hosts 或本请求 Host：" + origin
                    + "。平台只允许从本机页面（或显式白名单/持令牌手机页面）下写操作。";
            }
        }
        return null;
    }

    /** Host 头是不是回环名（127.0.0.1 / localhost / ::1）。
     *  第六十二批补：Cloudflare Tunnel 的源站转发从本机发起——**经隧道的请求 remoteAddr 恒为回环**，
     *  「只对本机返回令牌」这类判定不能只看 remoteAddr，必须再核 Host 头（隧道来的 Host 是公网域名，
     *  得判成非本机，否则公网来源会拿到 LAN 令牌与完整地址——实测被击穿过一次）。 */
    static boolean isLoopbackHost(String raw) {
        String n = name(raw);
        return n != null && LOOPBACK.contains(n);
    }

    /** 从 {@code Host: 127.0.0.1:8321}／{@code [::1]:8321}／{@code http://localhost:8321} 里只取主机名。 */
    static String name(String raw) {        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        if (s.startsWith("[")) {                      // [::1]:8321
            int close = s.indexOf(']');
            return close > 0 ? s.substring(1, close) : null;
        }
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon);
        return s.isEmpty() ? null : s;
    }

    /** 局域网来宾的令牌校验（第六十一批补）：URL ?t= / 头 X-AgentHub-Token / Cookie ah_t 任一命中即过。
     *  比对用常数时间逐字符比——不把「第几位就不对」的时序差异送给同一网段里的猜令牌者。 */
    private boolean tokenOk(HttpServletRequest h) {
        if (lanToken.isBlank()) return false;
        String given = null;
        try {
            String[] qs = h.getParameterValues("t");
            if (qs != null && qs.length > 0) given = qs[0];
        } catch (Exception ignored) { }
        if (given == null) {
            given = h.getHeader("X-AgentHub-Token");
        }
        if (given == null && h.getCookies() != null) {
            for (jakarta.servlet.http.Cookie c : h.getCookies()) {
                if ("ah_t".equals(c.getName())) { given = c.getValue(); break; }
            }
        }
        return given != null && constEq(given, lanToken);
    }

    /** 「这台机器设了手机访问密码，这个请求没带会话也没带令牌」——deny() 认出这一句就改回登录页 / needLogin。 */
    static final String NEED_PASS = "这台电脑设了手机访问密码：请先输入密码（在电脑的工具箱「手机访问」里可以设置或修改）。";

    /** 会话令牌：Cookie ah_s / 头 X-AgentHub-Session / URL 参数 st（SSE 连接没法带请求头）任一命中。 */
    private String sessionOf(HttpServletRequest h) {
        String s = h.getHeader("X-AgentHub-Session");
        if (s != null && !s.isBlank()) return s;
        try {
            String[] q = h.getParameterValues("st");
            if (q != null && q.length > 0 && !q[0].isBlank()) return q[0];
        } catch (Exception ignored) { }
        if (h.getCookies() != null) {
            for (jakarta.servlet.http.Cookie c : h.getCookies()) {
                if ("ah_s".equals(c.getName())) return c.getValue();
            }
        }
        return null;
    }

    /** 常数时间比较：长度不同立刻假（长度本身不是秘密），同长才逐位异或累计。 */
    private static boolean constEq(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    private void deny(HttpServletRequest h, HttpServletResponse r, String why) throws IOException {
        long n = denied.incrementAndGet();
        lastDeny = why;
        // 只打方法+路径+来源，不打查询串：里面可能有用户的工作区路径与搜索关键字。
        log.warn("边界拦截 #{} {} {} ← Host={} Origin={}：{}", n, h.getMethod(), h.getRequestURI(),
            h.getHeader("Host"), h.getHeader("Origin"), why);
        r.setStatus(HttpServletResponse.SC_FORBIDDEN);
        // 密码闸：浏览器导航（GET + 要 HTML）回一张登录页，接口请求回 needLogin（前端据此弹密码框）
        if (NEED_PASS.equals(why)) {
            boolean wantsHtml = h.getMethod().toUpperCase(Locale.ROOT).equals("GET")
                && String.valueOf(h.getHeader("Accept")).contains("text/html");
            if (wantsHtml) {
                r.setContentType("text/html;charset=UTF-8");
                r.getWriter().write(LOGIN_HTML.replace("__API__", JSON.writeValueAsString(
                    (pathPrefix == null ? "" : pathPrefix) + "/api/lan/login")));
                return;
            }
            r.setContentType("application/json;charset=UTF-8");
            Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("ok", false);
            body.put("refused", true);
            body.put("needLogin", true);
            body.put("error", why);
            r.getWriter().write(JSON.writeValueAsString(body));
            return;
        }
        // LAN/隧道来源 + 浏览器导航（Accept 要 HTML）＝手机上的人点开了一个缺令牌的地址——
        // 回一个人能读的引导页，而不是一坨 JSON（纯血鸿蒙浏览器上就是一片 403 白页，用户不知道该干嘛）。
        // 令牌本身绝不出现在引导页里；API 请求（Accept: application/json 或无 Accept 的脚本）仍回 JSON。
        boolean lanGuest = lanAccess && !hosts.contains(name(h.getHeader("Host")));
        boolean wantsHtml = h.getMethod().toUpperCase(Locale.ROOT).equals("GET")
            && String.valueOf(h.getHeader("Accept")).contains("text/html");
        if (lanGuest && wantsHtml) {
            r.setContentType("text/html;charset=UTF-8");
            r.getWriter().write(GUIDE_HTML.replace("__WHY__", JSON.writeValueAsString(why).replace("\"", "")));
            return;
        }
        r.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("ok", false);
        body.put("refused", true);
        body.put("error", why);
        body.put("denied", n);
        r.getWriter().write(JSON.writeValueAsString(body));
    }

    /** 密码闸的登录页：输密码 → POST 登录接口 → 带着 ?st=会话 跳回本页（app.js 开头把 st 存进 sessionStorage 并清掉地址栏）。
     *  登录接口会顺手种 Cookie（HttpOnly），但这里不依赖它跳转——手机侧的浏览器不一定存 Cookie，
     *  只靠 Cookie 跳回去会再撞一次这道闸，变成登录页死循环。 */
    private static final String LOGIN_HTML =
        "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        + "<title>AgentHub — 请输入访问密码</title><style>"
        + "body{font-family:system-ui,-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;background:#12161f;"
        + "color:#e6e9f0;display:flex;justify-content:center;align-items:center;min-height:100vh;margin:0}"
        + ".c{max-width:420px;width:92%;padding:26px 22px;background:#171c27;border:1px solid #262d3d;border-radius:12px;line-height:1.6}"
        + "h1{font-size:19px;margin:0 0 8px}p{color:#9aa3b5;font-size:13px;margin:0 0 16px}"
        + "input{width:100%;box-sizing:border-box;font-size:17px;padding:11px 12px;border-radius:8px;border:1px solid #2d3648;"
        + "background:#0f131b;color:#e6e9f0;outline:none}input:focus{border-color:#4f83ff}"
        + "button{width:100%;margin-top:12px;font-size:15px;padding:11px;border:0;border-radius:8px;background:#3b6fe0;color:#fff}"
        + "button:disabled{opacity:.55}.m{color:#ff7b72;font-size:13px;min-height:20px;margin-top:10px}</style></head><body>"
        + "<div class=\"c\"><h1>请输入访问密码</h1><p>这台电脑给 AgentHub 的远程访问设了密码。密码在电脑端「工具箱 → 手机访问」里维护。</p>"
        + "<form id=\"f\" autocomplete=\"off\"><input id=\"p\" type=\"password\" inputmode=\"text\" placeholder=\"访问密码\" autocomplete=\"off\">"
        + "<button id=\"b\" type=\"submit\">进入</button><div class=\"m\" id=\"m\"></div></form></div>"
        + "<script>(function(){var f=document.getElementById('f'),p=document.getElementById('p'),b=document.getElementById('b'),m=document.getElementById('m');"
        + "f.onsubmit=function(e){e.preventDefault();var v=p.value;if(!v){m.textContent='请输入密码';return;}"
        + "b.disabled=true;b.textContent='验证中…';m.textContent='';"
        + "fetch(__API__,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password:v})})"
        + ".then(function(r){return r.json()}).then(function(j){if(j&&j.ok&&j.session){"
        + "try{sessionStorage.setItem('ah_s',j.session);}catch(x){}"
        + "location.replace(location.pathname+'?st='+encodeURIComponent(j.session));return;}"
        + "b.disabled=false;b.textContent='进入';p.value='';m.textContent=(j&&(j.error||j.hint))||'密码不对';})"
        + ".catch(function(){b.disabled=false;b.textContent='进入';m.textContent='网络没通，再试一次';});};"
        + "setTimeout(function(){p.focus()},60);})();</script></body></html>";

    /** LAN/隧道来源无令牌时给浏览器导航请求的引导页（第六十二批补，纯血鸿蒙手机实测 403 白页后加）。 */
    private static final String GUIDE_HTML =
        "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
        + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        + "<title>AgentHub — 需要完整地址</title><style>"
        + "body{font-family:system-ui,-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;background:#12161f;"
        + "color:#e6e9f0;display:flex;justify-content:center;align-items:center;min-height:100vh;margin:0}"
        + ".c{max-width:560px;padding:28px;background:#171c27;border:1px solid #262d3d;border-radius:12px;line-height:1.7}"
        + "h1{font-size:19px;margin:0 0 14px}code{background:#262d3d;padding:2px 6px;border-radius:4px;font-size:12.5px}"
        + "li{margin:8px 0}.step{color:#4f83ff;font-weight:600}</style></head><body><div class=\"c\">"
        + "<h1>访问被拒：地址里缺少访问令牌</h1>"
        + "<p>你打开的这个地址少了末尾的 <code>?t=…</code> 部分（令牌）。请回到电脑端操作：</p>"
        + "<ol><li>在电脑上打开 AgentHub</li>"
        + "<li>点左侧菜单 <span class=\"step\">工具箱</span></li>"
        + "<li>找到 <span class=\"step\">手机访问</span> 卡片</li>"
        + "<li>点「复制地址」（地址末尾带 <code>?t=…</code> 的整段）</li>"
        + "<li>把完整地址发到手机（微信/短信），重新打开</li></ol>"
        + "<p style=\"color:#9aa3b5;font-size:12.5px\">拒绝原因：__WHY__。地址完整时令牌会自动记住，之后不用再带。</p>"
        + "</div></body></html>";

    /** 至今拦了几次（0 ＝这台机器上只有本机自己在点）。 */
    public long deniedCount() { return denied.get(); }

    /** 最近一次拦截的理由；没拦过就是空串——空串与「没有」在这里是同一个意思，界面上按「没拦到」念。 */
    public String lastDenyReason() { return lastDeny; }
}
