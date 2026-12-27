package com.agenthub.workspace;

import com.agenthub.core.ProcOut;
import com.agenthub.core.ProcTree;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 开发工具集的后端（第五十九批）：HTTP 接口自测代理、任意两文件对比（行级 LCS）、
 * 工作区服务进程管理（启动/停止/日志）。
 *
 * <p>边界：
 * <ul>
 * <li>HTTP 自测只放行回环、RFC1918 与 IPv6 ULA；主机名先解析并逐地址校验，再固定到本次连接。
 *     link-local、任播/未指定、公网地址一律拒（代码不出机器、平台不当跳板）；</li>
 * <li>服务进程由用户在界面上自己配置与启动（与 Maven run 同一信任档：用户主动、非 Agent 发起），
 *     平台只做进程登记/停止/日志滚动，不做命令白名单之外的事；</li>
 * <li>两文件对比只读，两份都过读取围栏。</li>
 * </ul>
 */
public final class DevTools {
    private static final Logger log = LoggerFactory.getLogger(DevTools.class);

    private DevTools() {}

    // ===== HTTP 接口自测代理 =====

    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");
    private static final Set<String> GENERATED_REQUEST_HEADERS = Set.of(
        "host", "content-length", "transfer-encoding", "connection", "expect", "upgrade", "te", "trailer");
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int REQUEST_TIMEOUT_MS = 30_000;
    private static final int MAX_HTTP_LINE = 16_384;
    private static final int MAX_HTTP_HEADERS = 65_536;
    private static final int BODY_CAPTURE_BYTES = 1_600_000;
    private static final int TEXT_BODY_LIMIT = 400_000;

    private record HttpTarget(String scheme, String logHost, String hostHeader, String tlsHost,
                              int port, String requestTarget, String logPath,
                              boolean dnsName, List<InetAddress> addresses) {
        String logLabel() { return scheme + "://" + logHost + redactedPath(logPath); }
    }

    private record TargetCheck(HttpTarget target, String error) {
        static TargetCheck blocked(String error) { return new TargetCheck(null, error); }
    }

    private record HostResolution(String logHost, String tlsHost,
                                  boolean dnsName, List<InetAddress> addresses) { }

    private record RawHttpResponse(int status, Map<String, String> headers,
                                   byte[] bodyPrefix, long bytes) { }

    private static final class TargetProblem extends Exception {
        TargetProblem(String message) { super(message); }
    }

    /**
     * 目标地址限制：只放行回环、RFC1918 与 IPv6 ULA。主机名（包括 .local/.lan）没有特权，
     * 必须先解析并校验每一个 A/AAAA；公网、link-local、任播/未指定地址一律拒。
     */
    public static String httpTargetBlocked(String url) {
        return inspectHttpTarget(url).error();
    }

    /** 校验与解析只做一次；真正连接时使用这里固定的 InetAddress，不再按主机名二次解析。 */
    private static TargetCheck inspectHttpTarget(String url) {
        if (url == null || url.isBlank()) return TargetCheck.blocked("URL 不能为空");
        final URI u;
        try {
            u = URI.create(url);
        } catch (IllegalArgumentException e) {
            return TargetCheck.blocked("URL 格式不合法");
        }
        if (u.isOpaque() || !u.isAbsolute()) return TargetCheck.blocked("URL 必须是完整的 http/https 地址");
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return TargetCheck.blocked("只支持 http/https");
        if (u.getRawFragment() != null) return TargetCheck.blocked("URL 不能包含 fragment");
        if (u.getRawUserInfo() != null
            || (u.getRawAuthority() != null && u.getRawAuthority().indexOf('@') >= 0)) {
            return TargetCheck.blocked("URL 不允许包含 userinfo");
        }
        String authority = u.getRawAuthority();
        if (authority == null || authority.isBlank()) return TargetCheck.blocked("URL 缺主机名");

        String rawHost;
        String rawPort = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0 || authority.indexOf(']', close + 1) >= 0) return TargetCheck.blocked("IPv6 主机名格式不合法");
            rawHost = authority.substring(0, close + 1);
            String rest = authority.substring(close + 1);
            if (!rest.isEmpty()) {
                if (rest.charAt(0) != ':') return TargetCheck.blocked("主机名后的端口格式不合法");
                rawPort = rest.substring(1);
            }
        } else {
            int colon = authority.indexOf(':');
            if (colon >= 0) {
                rawHost = authority.substring(0, colon);
                rawPort = authority.substring(colon + 1);
            } else {
                rawHost = authority;
            }
        }
        if (rawHost.isBlank()) return TargetCheck.blocked("URL 缺主机名");

        final int port;
        try {
            port = parseTargetPort(rawPort, u.getPort(), scheme.equals("https") ? 443 : 80);
        } catch (TargetProblem e) {
            return TargetCheck.blocked(e.getMessage());
        }
        final HostResolution resolved;
        try {
            resolved = resolveTargetHost(rawHost);
        } catch (TargetProblem e) {
            return TargetCheck.blocked(e.getMessage());
        }
        for (InetAddress address : resolved.addresses()) {
            if (!allowedTargetAddress(address)) {
                return TargetCheck.blocked("目标解析出不允许的地址：" + address.getHostAddress()
                    + "——这个工具只放行本机/RFC1918/IPv6 ULA，平台不做公网出口");
            }
        }

        String rawPath = u.getRawPath();
        if (rawPath == null || (!rawPath.isEmpty() && rawPath.charAt(0) != '/')) {
            return TargetCheck.blocked("URL 路径格式不合法");
        }
        String logPath = rawPath.isEmpty() ? "/" : rawPath;
        String requestTarget = logPath;
        if (u.getRawQuery() != null) requestTarget += "?" + u.getRawQuery();
        try {
            requestTarget = URI.create(requestTarget).toASCIIString();
        } catch (IllegalArgumentException e) {
            return TargetCheck.blocked("URL 路径/查询参数格式不合法");
        }
        String hostHeader = resolved.logHost() + (rawPort == null ? "" : ":" + port);
        HttpTarget target = new HttpTarget(scheme, resolved.logHost(), hostHeader, resolved.tlsHost(),
            port, requestTarget, logPath, resolved.dnsName(), List.copyOf(resolved.addresses()));
        return new TargetCheck(target, null);
    }

    private static int parseTargetPort(String rawPort, int uriPort, int defaultPort) throws TargetProblem {
        if (rawPort == null) {
            if (uriPort != -1) throw new TargetProblem("端口格式不合法");
            return defaultPort;
        }
        if (rawPort.isEmpty()) throw new TargetProblem("端口不能为空");
        long value = 0;
        for (int i = 0; i < rawPort.length(); i++) {
            char c = rawPort.charAt(i);
            if (c < '0' || c > '9') throw new TargetProblem("端口必须是十进制数字");
            value = value * 10 + (c - '0');
            if (value > 65_535) throw new TargetProblem("端口必须在 1..65535");
        }
        if (value < 1 || uriPort != value) throw new TargetProblem("端口必须在 1..65535");
        return (int) value;
    }

    private static HostResolution resolveTargetHost(String rawHost) throws TargetProblem {
        if (rawHost.startsWith("[")) {
            if (!rawHost.endsWith("]")) throw new TargetProblem("IPv6 主机名格式不合法");
            String literal = rawHost.substring(1, rawHost.length() - 1);
            if (literal.indexOf('%') >= 0) {
                if (literal.indexOf("%25") < 0 || literal.indexOf("%25") != literal.lastIndexOf("%25")
                    || literal.replace("%25", "").contains("%")) {
                    throw new TargetProblem("IPv6 scope 格式不合法");
                }
                literal = literal.replace("%25", "%");
                int pct = literal.indexOf('%');
                String scope = literal.substring(pct + 1);
                if (scope.isEmpty()) throw new TargetProblem("IPv6 scope 不能为空");
                for (int i = 0; i < scope.length(); i++) {
                    char c = scope.charAt(i);
                    if (!isAsciiLetterOrDigit(c) && c != '_' && c != '-' && c != '.') {
                        throw new TargetProblem("IPv6 scope 格式不合法");
                    }
                }
            }
            if (literal.indexOf(':') < 0) throw new TargetProblem("IPv6 主机名格式不合法");
            final InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(literal);
            } catch (Exception e) {
                throw new TargetProblem("IPv6 地址不合法");
            }
            if (addresses.length != 1 || !(addresses[0] instanceof Inet6Address)) {
                throw new TargetProblem("IPv6 地址不合法");
            }
            int pct = literal.indexOf('%');
            String tlsHost = pct < 0 ? literal : literal.substring(0, pct);
            return new HostResolution(rawHost.toLowerCase(Locale.ROOT), tlsHost,
                false, List.copyOf(Arrays.asList(addresses)));
        }

        String lower = rawHost.toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || lower.contains("%")) throw new TargetProblem("主机名格式不合法");
        boolean numericShape = true;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c < '0' || c > '9') && c != '.') { numericShape = false; break; }
        }
        if (numericShape) {
            try {
                InetAddress address = parseStrictIpv4(lower);
                return new HostResolution(lower, lower, false, List.of(address));
            } catch (TargetProblem e) {
                throw e;
            }
        }
        if (isHexIpv4Literal(lower) || !validDnsHost(lower)) throw new TargetProblem("主机名格式不合法");
        String dnsHost = lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
        final InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(dnsHost);
        } catch (Exception e) {
            throw new TargetProblem("地址解析失败：" + dnsHost);
        }
        if (addresses.length == 0) throw new TargetProblem("地址解析失败：" + dnsHost);
        return new HostResolution(lower, dnsHost, true, List.copyOf(Arrays.asList(addresses)));
    }

    private static InetAddress parseStrictIpv4(String host) throws TargetProblem {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) throw new TargetProblem("IPv4 地址格式不合法");
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3
                || (part.length() > 1 && part.charAt(0) == '0')) {
                throw new TargetProblem("IPv4 地址格式不合法");
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char c = part.charAt(j);
                if (c < '0' || c > '9') throw new TargetProblem("IPv4 地址格式不合法");
                value = value * 10 + (c - '0');
            }
            if (value > 255) throw new TargetProblem("IPv4 地址格式不合法");
            bytes[i] = (byte) value;
        }
        try {
            return InetAddress.getByAddress(bytes);
        } catch (Exception e) {
            throw new TargetProblem("IPv4 地址格式不合法");
        }
    }

    private static boolean validDnsHost(String host) {
        String h = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (h.isEmpty() || h.length() > 253) return false;
        String[] labels = h.split("\\.", -1);
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) return false;
            if (!isAsciiLetterOrDigit(label.charAt(0)) || !isAsciiLetterOrDigit(label.charAt(label.length() - 1))) return false;
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                if (!isAsciiLetterOrDigit(c) && c != '-') return false;
            }
        }
        return true;
    }

    private static boolean isHexIpv4Literal(String host) {
        if (host.length() <= 2 || !host.startsWith("0x")) return false;
        for (int i = 2; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static boolean allowedTargetAddress(InetAddress address) {
        if (address instanceof Inet4Address) return allowedIpv4(address.getAddress());
        if (!(address instanceof Inet6Address)) return false;
        byte[] b = address.getAddress();
        if (b.length != 16) return false;
        boolean mapped = (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        for (int i = 0; i < 10 && mapped; i++) if (b[i] != 0) mapped = false;
        if (mapped) return allowedIpv4(Arrays.copyOfRange(b, 12, 16));
        boolean loopback = true;
        for (int i = 0; i < 15; i++) if (b[i] != 0) { loopback = false; break; }
        return (loopback && b[15] == 1) || (b[0] & 0xfe) == 0xfc;
    }

    private static boolean allowedIpv4(byte[] b) {
        if (b.length != 4) return false;
        int a = b[0] & 0xff, c = b[1] & 0xff;
        return a == 127 || a == 10 || (a == 172 && c >= 16 && c <= 31) || (a == 192 && c == 168);
    }

    /** HTTP 自测：方法/URL/头/body 都由界面给，返回状态/耗时/响应体（截断）。 */
    public static Map<String, Object> httpCall(String method, String url,
                                               Map<String, String> headers, String body) {
        Map<String, Object> out = new LinkedHashMap<>();
        String m = method == null || method.isBlank() ? "GET" : method.strip().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(m)) { out.put("error", "方法不支持：" + m); return out; }
        TargetCheck check = inspectHttpTarget(url);
        if (check.error() != null) { out.put("error", check.error()); return out; }
        HttpTarget target = check.target();
        try {
            boolean hasBody = body != null && !body.isEmpty() && !m.equals("GET") && !m.equals("HEAD");
            byte[] bodyBytes = hasBody ? body.getBytes(StandardCharsets.UTF_8) : null;
            long t0 = System.nanoTime();
            RawHttpResponse resp = sendPinned(target, m, headers, bodyBytes);
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            out.put("status", resp.status());
            out.put("ms", ms);
            out.put("respHeaders", resp.headers());
            String ctype = resp.headers().getOrDefault("content-type", "");
            String ctypeLower = ctype.toLowerCase(Locale.ROOT);
            if (ctypeLower.contains("json") || ctypeLower.contains("text") || ctypeLower.contains("xml")
                || ctypeLower.contains("html") || ctype.isEmpty()) {
                String text = new String(resp.bodyPrefix(), StandardCharsets.UTF_8);
                if (resp.bytes() > resp.bodyPrefix().length || text.length() > TEXT_BODY_LIMIT) {
                    if (text.length() > TEXT_BODY_LIMIT) text = text.substring(0, TEXT_BODY_LIMIT);
                    text += "\n…[响应体超长已截断]";
                }
                out.put("body", text);
            } else {
                out.put("body", "（二进制响应 " + resp.bytes() + " 字节，类型 " + ctype + "，不展示）");
            }
            out.put("bytes", resp.bytes());
            log.info("HTTP 自测 {} {} → {} （{}ms，{} 字节）",
                m, target.logLabel(), resp.status(), ms, resp.bytes());
        } catch (Exception e) {
            out.put("error", "请求失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        return out;
    }

    /**
     * 标准 HttpClient 没有“校验后固定 DNS，又保留原主机名 SNI/证书校验”的公开接口。
     * 这里用已校验的 InetAddress 建 Socket；HTTPS 再包 SSLSocket，显式设置 SNI 与 HTTPS endpoint identification。
     */
    private static RawHttpResponse sendPinned(HttpTarget target, String method,
                                               Map<String, String> headers, byte[] body) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        IOException lastFailure = null;
        for (InetAddress address : target.addresses()) {
            final Socket socket;
            try {
                socket = openPinnedSocket(target, address, deadline);
            } catch (SocketTimeoutException e) {
                if (System.nanoTime() >= deadline) throw e;
                lastFailure = e; // 单地址 connectTimeout 用完但总预算还在，可以尝试下一个已校验地址
                continue;
            } catch (IOException | GeneralSecurityException e) {
                lastFailure = e instanceof IOException io ? io : new IOException("TLS 初始化失败", e);
                continue;
            }
            // 一旦 TCP/TLS 连接建立就不再换地址重试，避免 POST 等非幂等请求被重复发送。
            try {
                writeRequest(socket, target, method, headers, body, deadline);
                return readResponse(socket, method, deadline);
            } finally {
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
        if (lastFailure != null) throw lastFailure;
        throw new IOException("没有可连接的已校验地址");
    }

    private static Socket openPinnedSocket(HttpTarget target, InetAddress address, long deadline) throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(address, target.port()),
                Math.min(CONNECT_TIMEOUT_MS, remainingTimeoutMs(deadline)));
            applyDeadline(socket, deadline); // TLS 握手也必须受同一总超时约束
            if (target.scheme().equals("https")) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(socket, target.tlsHost(), target.port(), true);
                socket = ssl;
                applyDeadline(ssl, deadline);
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                if (target.dnsName()) {
                    parameters.setServerNames(List.<SNIServerName>of(new SNIHostName(target.tlsHost())));
                }
                ssl.setSSLParameters(parameters);
                ssl.startHandshake();
            }
            applyDeadline(socket, deadline);
            return socket;
        } catch (Exception e) {
            try { socket.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    private static void writeRequest(Socket socket, HttpTarget target, String method,
                                     Map<String, String> headers, byte[] body, long deadline) throws IOException {
        List<String> requestHeaders = new ArrayList<>();
        requestHeaders.add("User-Agent: AgentHub-DevTools/1.0");
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                String k = h.getKey() == null ? "" : h.getKey().strip();
                if (k.isEmpty() || GENERATED_REQUEST_HEADERS.contains(k.toLowerCase(Locale.ROOT))) continue;
                String v = h.getValue() == null ? "" : h.getValue().strip();
                if (!validHeaderName(k) || !validHeaderValue(v)) throw new IOException("请求头格式不合法");
                requestHeaders.add(k + ": " + v);
            }
        }
        boolean declareLength = body != null || method.equals("POST") || method.equals("PUT") || method.equals("PATCH");
        applyDeadline(socket, deadline);
        OutputStream rawOut = socket.getOutputStream();
        BufferedWriter out = new BufferedWriter(new OutputStreamWriter(rawOut, StandardCharsets.ISO_8859_1));
        out.write(method + " " + target.requestTarget() + " HTTP/1.1\r\n");
        out.write("Host: " + target.hostHeader() + "\r\n");
        for (String header : requestHeaders) out.write(header + "\r\n");
        if (declareLength) out.write("Content-Length: " + (body == null ? 0 : body.length) + "\r\n");
        out.write("Connection: close\r\n\r\n");
        out.flush();
        if (body != null) {
            applyDeadline(socket, deadline);
            rawOut.write(body);
            rawOut.flush();
        }
    }

    private static RawHttpResponse readResponse(Socket socket, String method, long deadline) throws IOException {
        Map<String, List<String>> headers = null;
        int status = -1;
        boolean finalResponse = false;
        for (int interim = 0; interim < 8; interim++) {
            String statusLine = readCrlfLine(socket, MAX_HTTP_LINE, deadline);
            status = parseStatusLine(statusLine);
            headers = readHeaders(socket, deadline);
            if (status >= 100 && status < 200 && status != 101) continue;
            finalResponse = true;
            break;
        }
        if (!finalResponse) throw new IOException("临时响应过多");
        if (status == 101) throw new IOException("不支持 101 Switching Protocols");
        if (status < 100 || status > 599) throw new IOException("响应状态码不合法");
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        headers.forEach((k, v) -> responseHeaders.put(k, String.join(", ", v)));

        boolean noBody = method.equals("HEAD") || (status >= 100 && status < 200)
            || status == 204 || status == 205 || status == 304;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        long bytes = 0;
        if (!noBody) {
            List<String> transferEncoding = headers.get("transfer-encoding");
            List<String> contentLength = headers.get("content-length");
            if (transferEncoding != null) {
                if (contentLength != null) throw new IOException("响应同时包含 Transfer-Encoding 和 Content-Length");
                String coding = String.join(",", transferEncoding).trim();
                if (!coding.equalsIgnoreCase("chunked")) throw new IOException("不支持的响应 Transfer-Encoding");
                bytes = readChunkedBody(socket, captured, deadline);
            } else if (contentLength != null) {
                Long length = parseContentLength(contentLength);
                bytes = readFixedBody(socket, captured, length, deadline);
            } else {
                bytes = readUntilClose(socket, captured, deadline);
            }
        }
        return new RawHttpResponse(status, responseHeaders, captured.toByteArray(), bytes);
    }

    private static int parseStatusLine(String line) throws IOException {
        if (!(line.startsWith("HTTP/1.0 ") || line.startsWith("HTTP/1.1 "))) {
            throw new IOException("响应状态行不合法");
        }
        int first = line.indexOf(' ');
        int second = line.indexOf(' ', first + 1);
        if (second < 0) second = line.length();
        String code = line.substring(first + 1, second);
        if (code.length() != 3) throw new IOException("响应状态码不合法");
        int value = 0;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '0' || c > '9') throw new IOException("响应状态码不合法");
            value = value * 10 + (c - '0');
        }
        return value;
    }

    private static Map<String, List<String>> readHeaders(Socket socket, long deadline) throws IOException {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        int total = 0;
        while (true) {
            String line = readCrlfLine(socket, MAX_HTTP_LINE, deadline);
            total += line.length() + 2;
            if (total > MAX_HTTP_HEADERS) throw new IOException("响应头过大");
            if (line.isEmpty()) return headers;
            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') throw new IOException("不支持折叠响应头");
            int colon = line.indexOf(':');
            if (colon <= 0 || !validHeaderName(line.substring(0, colon))) throw new IOException("响应头格式不合法");
            String name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            if (!validHeaderValue(value)) throw new IOException("响应头格式不合法");
            headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
    }

    private static Long parseContentLength(List<String> values) throws IOException {
        Long length = null;
        for (String value : values) {
            for (String part : value.split(",", -1)) {
                String text = part.strip();
                if (text.isEmpty()) throw new IOException("Content-Length 不合法");
                for (int i = 0; i < text.length(); i++) {
                    if (text.charAt(i) < '0' || text.charAt(i) > '9') throw new IOException("Content-Length 不合法");
                }
                long parsed;
                try { parsed = Long.parseLong(text); } catch (NumberFormatException e) {
                    throw new IOException("Content-Length 不合法");
                }
                if (parsed < 0 || (length != null && length != parsed)) throw new IOException("Content-Length 不合法");
                length = parsed;
            }
        }
        if (length == null) throw new IOException("Content-Length 不合法");
        return length;
    }

    private static long readFixedBody(Socket socket, ByteArrayOutputStream captured,
                                      long length, long deadline) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        while (total < length) {
            applyDeadline(socket, deadline);
            int want = (int) Math.min(buffer.length, length - total);
            int n = socket.getInputStream().read(buffer, 0, want);
            if (n < 0) throw new EOFException("响应正文提前结束");
            capture(captured, buffer, n);
            total += n;
        }
        return total;
    }

    private static long readChunkedBody(Socket socket, ByteArrayOutputStream captured,
                                        long deadline) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        while (true) {
            String line = readCrlfLine(socket, MAX_HTTP_LINE, deadline);
            int semi = line.indexOf(';');
            String sizeText = (semi < 0 ? line : line.substring(0, semi)).strip();
            if (sizeText.isEmpty() || sizeText.length() > 16) throw new IOException("chunk 大小不合法");
            long chunk = 0;
            for (int i = 0; i < sizeText.length(); i++) {
                char c = sizeText.charAt(i);
                int digit = c >= '0' && c <= '9' ? c - '0'
                    : c >= 'a' && c <= 'f' ? c - 'a' + 10
                    : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (digit < 0 || chunk > (Long.MAX_VALUE - digit) / 16) throw new IOException("chunk 大小不合法");
                chunk = chunk * 16 + digit;
            }
            if (chunk == 0) {
                readHeaders(socket, deadline); // trailer，只校验形状，不向上层返回
                return total;
            }
            long remaining = chunk;
            while (remaining > 0) {
                applyDeadline(socket, deadline);
                int want = (int) Math.min(buffer.length, remaining);
                int n = socket.getInputStream().read(buffer, 0, want);
                if (n < 0) throw new EOFException("chunk 正文提前结束");
                capture(captured, buffer, n);
                total += n;
                remaining -= n;
            }
            String ending = readCrlfLine(socket, 2, deadline);
            if (!ending.isEmpty()) throw new IOException("chunk 结尾格式不合法");
        }
    }

    private static long readUntilClose(Socket socket, ByteArrayOutputStream captured,
                                       long deadline) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        while (true) {
            applyDeadline(socket, deadline);
            int n = socket.getInputStream().read(buffer);
            if (n < 0) return total;
            if (n == 0) continue;
            capture(captured, buffer, n);
            total += n;
        }
    }

    private static String readCrlfLine(Socket socket, int max, long deadline) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        InputStream in = socket.getInputStream();
        applyDeadline(socket, deadline);
        while (true) {
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException("请求超时");
            int b = in.read();
            if (b < 0) throw new EOFException("响应提前结束");
            if (b == '\r') {
                if (System.nanoTime() >= deadline) throw new SocketTimeoutException("请求超时");
                if (in.read() != '\n') throw new IOException("响应行格式不合法");
                return line.toString(StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') throw new IOException("响应行格式不合法");
            if (line.size() >= max) throw new IOException("响应行过大");
            line.write(b);
        }
    }

    private static void capture(ByteArrayOutputStream captured, byte[] buffer, int count) {
        int room = BODY_CAPTURE_BYTES - captured.size();
        if (room > 0) captured.write(buffer, 0, Math.min(room, count));
    }

    private static void applyDeadline(Socket socket, long deadline) throws IOException {
        socket.setSoTimeout(remainingTimeoutMs(deadline));
    }

    private static int remainingTimeoutMs(long deadline) throws SocketTimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new SocketTimeoutException("请求超时");
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private static boolean validHeaderName(String name) {
        if (name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isAsciiLetterOrDigit(c) && "!#$%&'*+-.^_`|~".indexOf(c) < 0) return false;
        }
        return true;
    }

    private static boolean validHeaderValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0x7f || c > 0xff || (c < 0x20 && c != '\t')) return false;
        }
        return true;
    }

    private static boolean isAsciiLetterOrDigit(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /** 日志只保留主机名和路径形状；每个路径段的值都脱敏，query/userinfo/token 不会进入日志。 */
    private static String redactedPath(String path) {
        String p = path == null || path.isEmpty() ? "/" : path;
        StringBuilder out = new StringBuilder();
        boolean inSegment = false;
        for (int i = 0; i < p.length() && out.length() < 512; i++) {
            char c = p.charAt(i);
            if (c == '/') {
                out.append('/');
                inSegment = false;
            } else if (!inSegment) {
                out.append('*');
                inSegment = true;
            }
        }
        if (p.length() > 512) out.append("…");
        return out.toString();
    }

    // ===== 任意两文件对比（行级 LCS，第五十九批） =====

    /**
     * 两份正文做行级对比，产出与 /api/tasks/{id}/files/full 同形的行（kind/o/n），
     * 前端全文对比弹层直接复用。行号两侧各自从 1 连续编号。
     * 算法：公共前缀/后缀整段直出，中段行级 LCS（中段超 4000×4000 时降级为按行配对 chg 并如实降档）。
     */
    public static List<Map<String, Object>> diffRows(String aText, String bText) {
        String[] a = aText.split("\r?\n", -1);
        String[] b = bText.split("\r?\n", -1);
        List<Map<String, Object>> rows = new ArrayList<>();
        int pre = 0;
        while (pre < a.length && pre < b.length && a[pre].equals(b[pre])) {
            rows.add(ctxRow(a[pre], b[pre], pre + 1, pre + 1));
            pre++;
        }
        int suf = 0;
        while (suf < a.length - pre && suf < b.length - pre
            && a[a.length - 1 - suf].equals(b[b.length - 1 - suf])) suf++;
        int aMidEnd = a.length - suf, bMidEnd = b.length - suf;
        int am = aMidEnd - pre, bm = bMidEnd - pre;
        int[][] dp = (am <= 4000 && bm <= 4000) ? new int[am + 1][bm + 1] : null;
        if (dp != null) {
            for (int x = am - 1; x >= 0; x--)
                for (int y = bm - 1; y >= 0; y--)
                    dp[x][y] = a[pre + x].equals(b[pre + y]) ? dp[x + 1][y + 1] + 1
                        : Math.max(dp[x + 1][y], dp[x][y + 1]);
        }
        int no = pre + 1, nn = pre + 1, i = 0, j = 0, guard = 0;
        while (i < am || j < bm) {
            if (++guard > 40000) {
                rows.add(chgRow("…[差异段超过 40000 行，其余未列出]", "…[同上]", no, nn));
                break;
            }
            if (i < am && j < bm && a[pre + i].equals(b[pre + j])) {
                rows.add(ctxRow(a[pre + i], b[pre + j], no, nn)); no++; nn++; i++; j++;
                continue;
            }
            boolean canDel = i < am, canAdd = j < bm;
            if (canDel && canAdd && dp != null)
                canDel = dp[i + 1][j] >= dp[i][j + 1];          // LCS 走向：删优先（保住 b 侧对齐）
            if (canDel) { rows.add(delRow(a[pre + i], no)); no++; i++; }
            else if (canAdd) { rows.add(addRow(b[pre + j], nn)); nn++; j++; }
            else break;
        }
        for (int k = 0; k < suf; k++)
            rows.add(ctxRow(a[aMidEnd + k], b[bMidEnd + k], aMidEnd + k + 1, bMidEnd + k + 1));
        return rows;
    }

    private static Map<String, Object> ctxRow(String o, String n, int oldNo, int newNo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "ctx");
        m.put("o", Map.of("no", oldNo, "text", o));
        m.put("n", Map.of("no", newNo, "text", n));
        return m;
    }

    private static Map<String, Object> delRow(String text, int oldNo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "del");
        m.put("o", Map.of("no", oldNo, "text", text));
        return m;
    }

    private static Map<String, Object> addRow(String text, int newNo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "add");
        m.put("n", Map.of("no", newNo, "text", text));
        return m;
    }

    private static Map<String, Object> chgRow(String o, String n, int oldNo, int newNo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "chg");
        m.put("o", Map.of("no", oldNo, "text", o));
        m.put("n", Map.of("no", newNo, "text", n));
        return m;
    }

    // ===== 工作区服务进程管理（第五十九批） =====
    //
    // 服务＝用户在「命令与服务」卡里按工作区保存的一条启动命令（mvn spring-boot:run、uvicorn …）。
    // 平台只做三件事：登记（含 cmd.exe 包装层的整棵进程树）、停止（ProcTree 收树）、日志就地看
    // （内存环形缓冲 + svclogs 落盘）。**启动只认预设里存过的命令**——界面上传来的只有名字，
    // 命令本体从预设文件里取：start 口不是"任意命令执行口"（一次性命令另走 runOne，
    // 那是与 Maven run 同一信任档的显式按钮，且只监听 127.0.0.1，不是外部可达面）。

    /** 一条在跑的服务：进程、它的树、日志环形缓冲与落盘文件。 */
    private static final class SvcProc {
        final Process proc;
        final ProcTree tree;
        final String wsId, name, cmd;
        final long startedAt = System.currentTimeMillis();
        final ArrayDeque<String> log = new ArrayDeque<>();
        final BufferedWriter file;
        SvcProc(Process proc, ProcTree tree, String wsId, String name, String cmd, BufferedWriter file) {
            this.proc = proc; this.tree = tree; this.wsId = wsId; this.name = name; this.cmd = cmd;
            this.file = file;
        }
        /** 日志快照（环形缓冲最后 cap 条）；与泵线程互斥，一行都不撕。 */
        synchronized List<String> snapshot() { return new ArrayList<>(log); }
        synchronized void append(String line) { if (log.size() >= LOG_CAP) log.pollFirst(); log.addLast(line); }
    }

    private record ServiceKey(String workspaceId, String name) { }

    private static final Map<ServiceKey, SvcProc> SVC = new ConcurrentHashMap<>();
    private static final ObjectMapper OM = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSSSSSSSS");
    private static final int LOG_CAP = 500;
    private static final int MAX_PRESET_CMDS = 20;
    private static final int MAX_SVC_PROCS = 20;

    /** 先归一工作区路径，再用 record 的两个字段做键；不用可碰撞的分隔符拼接。 */
    private static ServiceKey svcKey(String ws, String name) {
        return new ServiceKey(workspaceId(ws), name);
    }

    /** 绝对化并归一 . / ..；Windows 路径大小写不敏感，统一小写以让 start/stop/log 命中同一键。 */
    private static String workspaceId(String ws) {
        String id = Paths.get(ws).toAbsolutePath().normalize().toString();
        return File.separatorChar == '\\' ? id.toLowerCase(Locale.ROOT) : id;
    }

    /** 服务名只当键与展示用：不允许路径分隔符与控制字符，长度 60 封顶。 */
    private static String svcNameProblem(String name) {
        if (name == null || name.isBlank()) return "服务名不能为空";
        String t = name.strip();
        if (t.length() > 60) return "服务名太长（60 封顶）";
        if (t.contains("/") || t.contains("\\")) return "服务名里不能有路径分隔符";
        for (char c : t.toCharArray()) if (Character.isISOControl(c)) return "服务名里有控制字符";
        return null;
    }

    // ---- 预设存取：runtime/data/services/<sha256(归一化工作区)>.json，[{name, cmd}] ----

    private static Path presetsFile(Path dataDir, String ws) {
        return dataDir.resolve("services").resolve(sha256(workspaceId(ws)) + ".json");
    }

    /** 读一个工作区的服务预设；没有文件/解析不动都回空表（界面上显示"还没配服务"就是对的）。 */
    public static List<Map<String, String>> svcLoadPresets(Path dataDir, String ws) {
        if (ws == null || ws.isBlank()) return new ArrayList<>();
        final Path f;
        try {
            f = presetsFile(dataDir, ws);
        } catch (InvalidPathException e) {
            return new ArrayList<>();
        }
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try {
            List<LinkedHashMap<String, String>> list = OM.readValue(f.toFile(),
                OM.getTypeFactory().constructCollectionType(List.class, LinkedHashMap.class));
            List<Map<String, String>> out = new ArrayList<>();
            for (Map<String, String> m : list) {
                String n = m.get("name"), c = m.get("cmd");
                if (n != null && c != null && !n.isBlank() && !c.isBlank()) {
                    out.add(new LinkedHashMap<>(Map.of("name", n.strip(), "cmd", c.strip())));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("服务预设 {} 解析失败（当作没有配）: {}", f, e.toString());
            return new ArrayList<>();
        }
    }

    /**
     * 整表保存一个工作区的服务预设。按名字去重（后写的赢）、20 条封顶——这是给"常用服务"用的，
     * 不是命令仓库；保存前逐条校验名字与命令形状，坏一条整表拒（前端拿 error 自己显示）。
     */
    public static synchronized Map<String, Object> svcSavePresets(Path dataDir, String ws,
                                                                  List<Map<String, String>> services) {
        if (ws == null || ws.isBlank()) return Map.of("error", "ws 不能为空");
        try {
            workspaceId(ws);
            Files.createDirectories(dataDir.resolve("services"));
        } catch (InvalidPathException e) {
            return Map.of("error", "工作区路径不合法");
        } catch (IOException e) {
            return Map.of("error", "建不了服务目录：" + e.getMessage());
        }
        LinkedHashMap<String, Map<String, String>> byName = new LinkedHashMap<>();
        if (services != null) {
            for (Map<String, String> s : services) {
                if (s == null) continue;
                String n = s.getOrDefault("name", ""), c = s.getOrDefault("cmd", "");
                String bad = svcNameProblem(n);
                if (bad != null) return Map.of("error", bad + "：" + n);
                if (c.isBlank()) return Map.of("error", "命令不能为空（服务 " + n + "）");
                if (c.length() > 600) return Map.of("error", "命令太长（600 封顶，服务 " + n + "）");
                byName.put(n.strip(), new LinkedHashMap<>(Map.of("name", n.strip(), "cmd", c.strip())));
            }
        }
        if (byName.size() > MAX_PRESET_CMDS) return Map.of("error", "一个工作区最多存 " + MAX_PRESET_CMDS + " 条服务");
        try {
            OM.writerWithDefaultPrettyPrinter().writeValue(presetsFile(dataDir, ws).toFile(), new ArrayList<>(byName.values()));
        } catch (IOException e) {
            return Map.of("error", "预设写不进去：" + e.getMessage());
        }
        return Map.of("ok", true, "count", byName.size());
    }

    // ---- 启动 / 停止 / 状态 / 日志 ----

    /**
     * 启动一条<b>已保存</b>的服务：工作目录就是工作区；输出由虚拟线程泵进环形缓冲与落盘文件；
     * ProcTree 从第一刻就盯树，停止时才收得到包装层的子孙。
     */
    public static Map<String, Object> svcStart(Path dataDir, String ws, String name) {
        String bad = svcNameProblem(name);
        if (bad != null) return Map.of("error", bad);
        if (ws == null || ws.isBlank()) return Map.of("error", "先选工作区");
        final Path cwd;
        final String wsId;
        try {
            cwd = Paths.get(ws).toAbsolutePath().normalize();
            wsId = workspaceId(ws);
        } catch (InvalidPathException e) {
            return Map.of("error", "工作区路径不合法");
        }
        if (!Files.isDirectory(cwd)) return Map.of("error", "工作区目录不存在：" + ws);
        String serviceName = name.strip();

        Map<String, String> preset = svcLoadPresets(dataDir, ws).stream()
            .filter(s -> s.get("name").equals(serviceName)).findFirst().orElse(null);
        if (preset == null) return Map.of("error", "预设里没有这条服务（" + serviceName + "）——先把命令保存一次再启动");

        ServiceKey key = svcKey(wsId, serviceName);
        SvcProc old = SVC.get(key);
        if (old != null && old.proc.isAlive()) {
            return Map.of("error", "已经在运行（PID " + old.proc.pid() + "，" + upSince(old.startedAt) + "）");
        }
        if (old != null) SVC.remove(key);   // 死壳清掉；日志文件按启动时刻另起一份，不受影响

        if (SVC.size() >= MAX_SVC_PROCS) return Map.of("error", "平台同时最多登记 " + MAX_SVC_PROCS + " 个服务进程——先停掉不用的");

        Path logDir = dataDir.resolve("svclogs");
        Path logFile;
        try {
            Files.createDirectories(logDir);
            // createTempFile 原子保证文件名唯一；稳定前缀只用于按“工作区 + 精确服务名”找回日志。
            String prefix = logPrefix(wsId, serviceName) + LocalDateTime.now().format(STAMP) + "-";
            logFile = Files.createTempFile(logDir, prefix, ".log");
        } catch (IOException e) {
            return Map.of("error", "建不了日志目录：" + e.getMessage());
        }

        Process proc;
        BufferedWriter file = null;
        ProcTree tree = null;
        try {
            file = new BufferedWriter(new OutputStreamWriter(
                Files.newOutputStream(logFile, StandardOpenOption.WRITE), StandardCharsets.UTF_8));
            // 命令经<b>参数列表</b>交给包装层（无字符串拼接、无新增 shell 层），与 Maven 启动 .cmd 的包装同一条先例：
            // 在 Windows 上 .cmd/.bat 启动器必须走 cmd.exe，ProcTree 的快照与回收都按这个形状做过实测。
            List<String> args = new ArrayList<>();
            args.add("cmd.exe");
            args.add("/c");
            args.add(preset.get("cmd"));
            ProcessBuilder pb = new ProcessBuilder(args)
                .directory(cwd.toFile()).redirectErrorStream(true);
            file.write("「" + serviceName + "」启动于 " + LocalDateTime.now() + "（cwd " + cwd + "）\n");
            file.write("命令: " + preset.get("cmd") + "\n----\n");
            file.flush();
            proc = pb.start();
            tree = ProcTree.watch(proc);
        } catch (Exception e) {
            if (file != null) { try { file.close(); } catch (IOException ignored) { } }
            return Map.of("error", "启动失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        SvcProc sp = new SvcProc(proc, tree, wsId, serviceName, preset.get("cmd"), file);
        SVC.put(key, sp);
        Thread.ofVirtual().name("svclog-" + serviceName).start(() -> pump(sp));
        log.info("服务启动 ws={} name={} PID={} cwd={}", ws, name, proc.pid(), cwd);
        return Map.of("ok", true, "pid", proc.pid(), "logFile", logFile.toString());
    }

    /** 泵线程：一行行解（ProcOut 那两档）→ 环形缓冲 + 落盘；EOF（进程退出）后收笔。 */
    private static void pump(SvcProc sp) {
        try {
            ProcOut.pipeLines(sp.proc.getInputStream(), line -> {
                sp.append(line);
                try {
                    synchronized (sp.file) { sp.file.write(line); sp.file.write("\n"); sp.file.flush(); }
                } catch (IOException io) { /* 落盘断了不影响缓冲与运行 */ }
            });
        } catch (Exception ignored) {
            // 流读挂了（进程被杀/句柄关）：退出让位，停止流程会补记
        } finally {
            closeQuietly(sp);
        }
    }

    /** 停止：ProcTree 把包装层连子孙整棵收掉（同 Maven cancel 的口径），结论进日志与返回。 */
    public static Map<String, Object> svcStop(String ws, String name) {
        if (name == null || name.isBlank() || ws == null || ws.isBlank()) return Map.of("error", "ws/name 都要给");
        final ServiceKey key;
        try {
            key = svcKey(ws, name.strip());
        } catch (InvalidPathException e) {
            return Map.of("error", "工作区路径不合法");
        }
        SvcProc sp = SVC.remove(key);
        if (sp == null) return Map.of("error", "这条服务没在平台上登记（可能已经退了，或不是从平台启动的）");
        String note = sp.tree.reap();
        try { sp.proc.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (sp.proc.isAlive()) sp.proc.destroyForcibly();
        lineTo(sp, "---- 已手动停止 · " + note + " ----");
        closeQuietly(sp);
        log.info("服务停止 ws={} name={} → {}", ws, name, note);
        return Map.of("ok", true, "note", note);
    }

    /** 列表：预设 + 在跑的（可能有预设已删但还活着的），每条带 running/pid/启动时刻。 */
    public static Map<String, Object> svcList(Path dataDir, String ws) {
        if (ws == null || ws.isBlank()) return Map.of("error", "ws 不能为空");
        final String wsId;
        try {
            wsId = workspaceId(ws);
        } catch (InvalidPathException e) {
            return Map.of("error", "工作区路径不合法");
        }
        LinkedHashMap<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, String> p : svcLoadPresets(dataDir, ws)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.get("name")); m.put("cmd", p.get("cmd"));
            m.put("running", false);
            out.put(p.get("name"), m);
        }
        for (Map.Entry<ServiceKey, SvcProc> en : SVC.entrySet()) {
            SvcProc sp = en.getValue();
            if (!sp.wsId.equals(wsId)) continue;
            Map<String, Object> m = out.computeIfAbsent(sp.name, k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("name", sp.name); x.put("cmd", sp.cmd);
                return x;
            });
            boolean alive = sp.proc.isAlive();
            m.put("running", alive);
            if (alive) { m.put("pid", sp.proc.pid()); m.put("upSince", upSince(sp.startedAt)); }
            else SVC.remove(en.getKey());   // 死壳当场清
        }
        return Map.of("services", new ArrayList<>(out.values()));
    }

    /**
     * 日志：在跑的取内存环形缓冲（最新一屏），没在跑的取 svclogs 里最近一份文件的尾巴。
     * 停了的进程日志不该凭空消失——那正是"它为什么挂了"的证词。
     */
    public static Map<String, Object> svcLog(Path dataDir, String ws, String name) {
        if (ws == null || ws.isBlank() || name == null || name.isBlank()) return Map.of("error", "ws/name 都要给");
        final String wsId;
        try {
            wsId = workspaceId(ws);
        } catch (InvalidPathException e) {
            return Map.of("error", "工作区路径不合法");
        }
        SvcProc sp = SVC.get(svcKey(wsId, name.strip()));
        if (sp != null && sp.proc.isAlive()) return Map.of("log", sp.snapshot(), "running", true);
        // 没在跑：找该服务最近一份落盘
        Path dir = dataDir.resolve("svclogs");
        String prefix = logPrefix(wsId, name.strip());
        Path latest = null;
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                latest = s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().startsWith(prefix))
                    .max(Comparator.comparingLong((Path f) -> f.toFile().lastModified())
                        .thenComparing(f -> f.getFileName().toString())).orElse(null);
            } catch (IOException ignored) { }
        }
        if (latest == null) return Map.of("log", List.of(), "running", false);
        try {
            return Map.of("log", tailLines(latest, LOG_CAP), "running", false, "file", latest.toString());
        } catch (IOException e) {
            return Map.of("error", "日志读不了：" + e.getMessage());
        }
    }

    /** 取文件最后 limit 行（超 4 MB 从尾部读——日志文件不该把内存读爆）。 */
    private static List<String> tailLines(Path f, int limit) throws IOException {
        byte[] raw;
        if (Files.size(f) <= 4_000_000L) {
            raw = Files.readAllBytes(f);
        } else {
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f.toFile(), "r")) {
                raf.seek(Files.size(f) - 4_000_000L);
                raw = new byte[4_000_000];
                raf.readFully(raw);
            }
            int nl = 0;
            while (nl < raw.length && raw[nl] != '\n') nl++;
            if (nl < raw.length) raw = Arrays.copyOfRange(raw, nl + 1, raw.length);   // 掐掉半行
        }
        String[] all = ProcOut.decodeLines(raw).split("\r?\n", -1);
        int from = Math.max(0, all.length - limit);
        List<String> out = new ArrayList<>();
        for (int i = from; i < all.length; i++) out.add(all[i]);
        return out;
    }

    // ---- 一次性命令（限时的 run）：工作区目录里跑一条，拿退出码与全部输出 ----

    /** 跑一条命令（600 秒封顶）：参数列表交包装层 + 工作目录，合并输出流逐行解，超时整树收。 */
    public static Map<String, Object> runOne(String ws, String cmd, long timeoutSec) {
        if (cmd == null || cmd.isBlank()) return Map.of("error", "命令不能为空");
        if (cmd.length() > 2000) return Map.of("error", "命令太长（2000 封顶）");
        // 600 秒是工具箱那条的默认封顶；签出大仓库要更久，调用方点名给到 3600 也认（再大按 3600）
        long t = timeoutSec <= 0 ? 600 : Math.min(timeoutSec, 3600);
        Path cwd = ws == null || ws.isBlank() ? null : Paths.get(ws).toAbsolutePath().normalize();
        if (cwd != null && !Files.isDirectory(cwd)) return Map.of("error", "工作区目录不存在：" + ws);
        StringBuilder out = new StringBuilder();
        long t0 = System.currentTimeMillis();
        try {
            // 与 svcStart 同一形状：参数列表，无字符串拼接
            List<String> args = new ArrayList<>();
            args.add("cmd.exe");
            args.add("/c");
            args.add(cmd);
            ProcessBuilder pb = new ProcessBuilder(args).redirectErrorStream(true);
            if (cwd != null) pb.directory(cwd.toFile());
            Process p = pb.start();
            ProcTree tree = ProcTree.watch(p);
            try { ProcOut.pipeLines(p.getInputStream(), line -> {
                if (out.length() < 400_000) {
                    out.append(line).append('\n');
                    if (out.length() >= 400_000) out.append("…[输出超 400k 字符，截断]");
                }
            }); } catch (Exception ignored) { }
            boolean done = p.waitFor(t, TimeUnit.SECONDS);
            if (!done) {
                String note = tree.reap();
                return Map.of("exit", -1, "ms", System.currentTimeMillis() - t0,
                    "output", out + "\n---- 超过 " + t + " 秒被平台收掉 ----\n" + note, "timeout", true);
            }
            tree.reap();   // 正常退出也收一下：把盯树线程停掉，别留幽灵盯梢
            return Map.of("exit", p.exitValue(), "ms", System.currentTimeMillis() - t0,
                "output", out.toString());
        } catch (Exception e) {
            return Map.of("error", "运行失败：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    // ---- 小工具 ----

    /** 启动时刻的人话（"运行 3 分 20 秒"）。 */
    private static String upSince(long startedAt) {
        long s = Math.max(0, (System.currentTimeMillis() - startedAt) / 1000);
        if (s < 60) return "刚起 " + s + " 秒";
        if (s < 3600) return "运行 " + (s / 60) + " 分 " + (s % 60) + " 秒";
        return "运行 " + (s / 3600) + " 时 " + ((s % 3600) / 60) + " 分";
    }

    /** 往一条服务的落盘文件补一行结论（停止的收尾用）；文件写不动就只进内存缓冲。 */
    private static void lineTo(SvcProc sp, String line) {
        sp.append(line);
        try { synchronized (sp.file) { sp.file.write(line); sp.file.write("\n"); sp.file.flush(); } }
        catch (IOException ignored) { }
    }

    private static void closeQuietly(SvcProc sp) {
        if (sp == null) return;
        try { synchronized (sp.file) { sp.file.close(); } } catch (IOException ignored) { }
    }

    /** 稳定查找前缀：工作区与服务名都用完整 SHA-256；可读名不参与唯一性判断。 */
    private static String logPrefix(String wsId, String name) {
        return sha256(wsId) + "-" + safe(name) + "-" + sha256(name) + "-";
    }

    /** 日志文件名里的名字段：字母数字以外一律换成 _（Windows 文件名禁 \/:*?"<>| ）。 */
    private static String safe(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(Character.isLetterOrDigit(c) ? c : '_');
        String t = sb.toString();
        return t.isBlank() ? "svc" : (t.length() > 40 ? t.substring(0, 40) : t);
    }

    /** 完整 SHA-256；算法不可用时直接失败，绝不退回可碰撞的 hashCode。 */
    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }
}
