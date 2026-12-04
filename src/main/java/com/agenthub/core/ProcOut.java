package com.agenthub.core;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 子进程输出的解码口径：<b>唯一一个</b>把「本机命令的字节流」变成字符串的地方。
 *
 * <p>规则：先按 UTF-8 <b>严格</b>解，解不动再按本机 ANSI 代码页（{@code native.encoding}，中文 Windows 是 GBK）解。
 *
 * <p>为什么不能一律按 UTF-8：Windows 上的原生命令行工具（svn 客户端、cmd.exe 自己、各家 CLI 的 .cmd 包装）
 * 把路径与消息都按 ANSI 代码页写进管道。中文的字节流按 UTF-8 硬解会得到一串 U+FFFD，而这串乱码是<b>不可逆</b>的：
 * 存进 patch 之后既显示成「◆◆◆」，再拿它去 {@code svn cat} 取 BASE 就找不到文件（实测一条 svn 任务的中文路径文件
 * 因此显示「共 0 处改动」）；同样地，{@code agent --version} 那句 GBK 的「拒绝访问。」被硬按 UTF-8 解出来，
 * 界面上就是一排黑方块。纯 UTF-8 的输出（git、各家 CLI 的 JSON 协议帧）一定先命中第一档，所以这条规则对两边都成立。
 *
 * <p>混合编码（同一进程既吐 UTF-8 路径又吐 GBK 正文——git 的 diff 就是这样）整段解只能选一边，
 * 那一种输出走 {@link #decodeLines}：逐行各按各的档，结构行与正文行互不牵连。
 * 只有<b>读文件正文</b>的那几处（{@code git show}、{@code svn cat}）留在整段判档，那是一份编码贯到底的东西。
 *
 * <p>注意：ACP/CLI 协议帧那几处仍是按 UTF-8 直读，那是 JSON-RPC 规范定死的编码，不该套这条规则。
 * 反过来，子进程吐给人看的 stderr 没有编码规定（只有本机代码页），那两处一律走 {@link #pipeLines}。
 */
public final class ProcOut {

    private ProcOut() { }

    /**
     * 就按类注释那两档走：先 UTF-8 <b>严格</b>解（malformed 与 unmappable 都设成 REPORT，绝不静默换成 U+FFFD），
     * 抛异常才退回本机 ANSI 代码页（{@code native.encoding}）。
     * 第三档留给「代码页名字自己也认不得」：退回按 UTF-8 宽松解——那一份是会花掉的，但只求不抛，
     * 解码口径出问题不该把一次子进程调用带崩。{@code native.encoding} 没设时取到的默认值也是 "UTF-8"，
     * 同样落在宽松解这一档，此时中文路径的保护等于没有，别以为这函数万能。
     * null 与空字节数组都回空串（不是 null），调用方不必判；输出不 trim，换行留在串里才分得开「空输出」和「一行空文本」。
     */
    public static String decode(byte[] b) {
        if (b == null || b.length == 0) return "";
        String strict = tryUtf8(b);
        if (strict != null) return strict;
        String ansi = System.getProperty("native.encoding", "UTF-8");
        try {
            return new String(b, Charset.forName(ansi));
        } catch (Exception badAnsi) {
            return new String(b, StandardCharsets.UTF_8);   // 代码页名字认不得时退回旧口径，至少不抛
        }
    }

    /** UTF-8 <b>严格</b>解（malformed 与 unmappable 都设成 REPORT，绝不静默换成 U+FFFD）；解不动返回 null 交给调用方选档。 */
    private static String tryUtf8(byte[] b) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString();
        } catch (Exception notUtf8) { return null; }
    }

    /**
     * <b>逐行</b>判档的解码：给 git / svn 那种「结构和正文混在一条管道里」的输出用（diff、status、ls-files）。
     *
     * <p>为什么 {@link #decode} 那一档不够用：git 被 {@code -c core.quotepath=false} 要求把中文路径原样吐出来，
     * 那些字节是 UTF-8；而被改的那些老文件（Oracle 的 {@code .tab}/{@code .syn}/{@code .bdy}）正文是 GBK，
     * diff 把两者写进同一条管道。整段解码只能选一边——选了 GBK，这一份 blob 里<b>每一条</b> UTF-8 中文路径
     * 都会花成「瀛樺偍杩囩▼」（实测 t-ef4ac1cf 的 7 条、t-aa549a41 同任务里一半对一半花，因为花不花取决于
     * 那一<b>份</b> blob 里有没有 GBK 字节，跟路径本身无关）。
     *
     * <p>逐行就各走各的档：路径行是合法 UTF-8 ⇒ 按 UTF-8；正文行是 GBK ⇒ 按 GBK。切行是安全的
     * （见 {@link #pipeLines} 的注释：两边的续字节/尾字节都不含 0x0A，汉字不会被劈成两半）。
     * 纯 UTF-8 的输出（绝大多数）先整段试一次就返回，不为省不了几微秒的常见情况逐行拆。
     *
     * <p>读<b>文件正文</b>的那几处（{@code git show}、{@code svn cat}）仍然走 {@link #decode}：
     * 那是一份编码贯到底的东西，整段判档比逐行猜更稳。
     */
    public static String decodeLines(byte[] b) {
        if (b == null || b.length == 0) return "";
        String whole = tryUtf8(b);
        if (whole != null) return whole;
        StringBuilder out = new StringBuilder(b.length);
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        for (byte x : b) {
            if (x == '\n') { out.append(decode(buf.toByteArray())).append('\n'); buf.reset(); }
            else buf.write(x);
        }
        if (buf.size() > 0) out.append(decode(buf.toByteArray()));   // 结尾没换行那一截不能丢
        return out.toString();
    }

    /**
     * 按行排掉子进程的一条管道，每行都先过 {@link #decode} 那两档再交给调用方。
     *
     * <p>为什么是「边读边逐行解」而不是「等进程退出整段解」：stderr 要一边读一边写进运行档案与报错尾，
     * 攒着不读会把管道写满、连子进程一起顶住（这条在 ACP 那侧踩过，见 {@code AcpAdapter.drainStderr} 的注释）。
     * 逐行解还多送一件事：同一次运行里前半段是 GBK 的人话、后半段是 UTF-8 的 JSON 时，整段解只能选一边，
     * 逐行解各按各的档走。
     *
     * <p>切行是安全的：UTF-8 的续字节是 0x80–0xBF、GBK 的尾字节是 0x40–0xFE（不含 0x7F），两边都不会把 0x0A
     * 当成自己的一部分，所以一个汉字不会被劈成两半。行尾的 {@code \r} 在这里统一剥掉，
     * 与 {@code BufferedReader.readLine()} 交出来的行同口径，调用方不用自己防 CRLF。
     */
    public static void pipeLines(java.io.InputStream in, java.util.function.Consumer<String> onLine)
            throws java.io.IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        java.io.InputStream src = in instanceof java.io.BufferedInputStream
            ? in : new java.io.BufferedInputStream(in);   // 逐字节读不能直接打在进程的裸流上：那每读一字节过一次系统调用
        int c;
        while ((c = src.read()) != -1) {
            if (c == '\n') { onLine.accept(stripCr(decode(buf.toByteArray()))); buf.reset(); }
            else buf.write(c);
        }
        if (buf.size() > 0) onLine.accept(stripCr(decode(buf.toByteArray())));   // 结尾没换行那一截不能丢
    }

    private static String stripCr(String s) {
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }
}
