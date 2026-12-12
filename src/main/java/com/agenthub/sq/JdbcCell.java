package com.agenthub.sq;
import java.io.Reader;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Ref;
import java.sql.RowId;
import java.sql.SQLXML;
import java.sql.Struct;
import java.util.Collection;
import java.util.Map;
/**
 * JDBC 取回的一格 → 能安全进 JSON 的值，唯一的出口。
 *
 * <p>为什么收成单点（第五十七轮）：达梦/Oracle 系对 CLOB/BLOB 的 {@code getObject()} 给的是**驱动自己的
 * 对象**，内部挂着那条活连接。老代码只挡了 {@code byte[]}，LOB 对象原样进了响应，Jackson 把整个
 * bean graph 打出来 —— 实测单格 186KB，里面带 {@code "connection":{"url":…,"user":…,"password":明文库口令}}，
 * 还因为某个属性序列化不下去而写出非法 JSON，前端 {@code res.json()} 直接抛错（就是"查大字段会报错"）。
 *
 * <p>三条口径，一处实现：
 * <ul>
 *   <li>纯标量（String/Number/Boolean/日期时间等 JDK 自己的值类型）原样通过 —— 既有显示一字不变。</li>
 *   <li>字符型大字段（CLOB/XML）只回前 {@link #MAX_CHARS} 字，并恒显总长度与分段取法。</li>
 *   <li>二进制与驱动私有对象（BLOB/ROWID/REF/STRUCT/数组，以及任何不是 JDK 自己的类型）只报类型与长度，
 *       <b>绝不调 toString</b>：驱动对象的 toString 一样可能把连接信息带出来。</li>
 * </ul>
 *
 * <p>不按库名、驱动名或项目名特判：判定只看"这个对象是不是 JDK 自己的类型"，任何驱动都走同一条规则。
 */
public final class JdbcCell {
    /** 一个大字段格最多回显这么多字符（超过就说总数、给分段取法，绝不整篇搬进响应） */
    public static final int MAX_CHARS = 1000;
    /** 数组/集合类最多回显这么多项 */
    private static final int MAX_ITEMS = 20;
    /**
     * value 是最终放进结果的那份值；bigField = 这一格不是纯标量、按上面的口径转过了
     * （调用方据此在执行结果顶部恒显一句口径说明，别让人以为库里就是这副样子）。
     */
    public record Cell(Object value, boolean bigField) {
    }
    private JdbcCell() {
    }
    /** 单点转换。任何从 ResultSet/CallableStatement 取回的原始对象都先过这里，再放进会被序列化的结构。 */
    public static Cell of(Object v) {
        if (v == null) return new Cell(null, false);
        if (v instanceof Clob c) return clob("CLOB", c);
        if (v instanceof SQLXML x) return xml(x);
        if (v instanceof Blob b) return blob(b);
        if (v instanceof byte[] bs) return new Cell("【二进制 " + bs.length + " 字节，内容不回显】", true);
        if (v instanceof java.sql.Array a) return sqlArray(a);
        if (v instanceof Collection<?> col) return new Cell(flatten(col), true);
        if (v instanceof Map<?, ?> map) return new Cell(flatten(map.values()), true);
        if (v instanceof RowId) return new Cell("【ROWID 是行定位符，内容不回显】", true);
        if (v instanceof Ref) return new Cell("【REF 引用对象，内容不回显】", true);
        if (v instanceof Struct) return new Cell("【STRUCT " + v.getClass().getName() + "，内容不回显】", true);
        if (v.getClass().isArray()) return new Cell(flattenArray(v), true);
        if (isPlainJdkValue(v)) return new Cell(v, false);
        // 走到这里的一定是驱动（或别的第三方库）自己的对象：原样进 JSON 就会被展开成整个 bean graph
        return new Cell("【驱动私有类型 " + v.getClass().getName() + "，内容不回显；要它的内容就自己 SELECT 具体字段】", true);
    }
    /** 出参位那种"只要一个字符串显示"的出口用：纯标量按老口径 String.valueOf，大字段按上面的口径转。 */
    public static String asText(Object v) {
        Object safe = of(v).value();
        return safe == null ? null : String.valueOf(safe);
    }
    // ---------- 显式补取全文（第 58 轮：界面上点【取这一格全文】才走这一档） ----------
    /** 补取的硬上限：一整本 CLOB 原样搬进响应会把浏览器卡死，宁可少给也要说清少给了多少。 */
    public static final int MAX_FULL_CHARS = 200_000;
    /** 二进制档的 HEX 兜底最多列这么多字节（十六进制串长度是它的两倍） */
    private static final int MAX_HEX_BYTES = 4096;
    /**
     * 一格的全文：{@code kind} 说库里这一格是什么，{@code text} 是按口径给出的文本，
     * {@code total} 是总量（字符数还是字节数看 {@code totalIsChars}，读不出来是 -1），
     * {@code overCap} 说明给的不是全文、上限在哪，{@code note} 是把"为什么不是全文/解出来什么模样"说清的话。
     *
     * <p>与 {@link #of} 同一条底线：驱动私有对象绝不调 toString。二进制按字符集解成文字是用户拍板的口径
     * （他说这些列存的都是文字），解出来 printable 比例低时照实标注并附 HEX，不假装是干净文本。
     */
    public record Full(String kind, String text, long total, boolean totalIsChars, boolean overCap, String note) {
    }
    public static Full full(Object v, String charset, int cap) {
        if (v == null) {
            return new Full("NULL", "", 0, true, false,
                    "库里这一格是 NULL。NULL 不是一个值，也不等于空串——复制到的就是界面这四个字母。");
        }
        if (v instanceof Clob c) return fullClob("CLOB", c, cap);
        if (v instanceof SQLXML x) return fullXml(x, cap);
        if (v instanceof Blob b) {
            long total;
            try {
                total = b.length();
            } catch (Exception e) {
                release(b);
                return new Full("BLOB", "", -1, false, false, "BLOB 连长度都没读出来：" + why(e));
            }
            int take = (int) Math.min(total, cap);
            byte[] bytes;
            try {
                bytes = take > 0 ? b.getBytes(1, take) : new byte[0];
            } catch (Exception e) {
                release(b);
                return new Full("BLOB", "", total, false, false, "BLOB 全 " + total + " 字节，内容取不出来：" + why(e));
            }
            release(b);
            return fullBytes("BLOB", bytes, total, charset, take < total);
        }
        if (v instanceof byte[] bs) return fullBytes("BINARY", bs, bs.length, charset, false);
        if (isPlainJdkValue(v)) {
            String s = String.valueOf(v);
            return new Full(v.getClass().getSimpleName(), s, s.length(), true, s.length() > cap,
                    s.length() > cap ? "这一格本来不是大字段，但超过 " + cap + " 字符，只截前 " + cap + " 个" : null);
        }
        String cls = v.getClass().getName();
        return new Full(cls.startsWith("java.") || cls.startsWith("javax.") ? cls : "驱动私有类型",
                "", -1, false, false,
                "这一格是驱动自己的对象（" + cls + "），按全局口径不调 toString、不搬内容——"
                        + "它挂着那条连接，展开来就是上一轮那个把库口令写进响应的事故。要内容请在语句里 SELECT 具体字段。");
    }
    private static Full fullClob(String kind, Clob c, int cap) {
        long total;
        try {
            total = c.length();
        } catch (Exception e) {
            release(c);
            return new Full(kind, "", -1, true, false, kind + " 连长度都没读出来：" + why(e));
        }
        int take = (int) Math.min(total, cap);
        String s = "";
        if (take > 0) {
            try {
                String got = c.getSubString(1, take);
                s = got == null ? "" : got;
            } catch (Exception e) {
                release(c);
                return new Full(kind, "", total, true, take < total, kind + " 全 " + total + " 字，内容取不出来：" + why(e));
            }
        }
        release(c);
        return new Full(kind, s, total, true, take < total,
                take < total ? "库里共 " + total + " 字，本次只取前 " + take + " 字（上限 " + cap + "）" : null);
    }
    private static Full fullXml(SQLXML x, int cap) {
        StringBuilder sb = new StringBuilder();
        boolean over = false;
        try (Reader r = x.getCharacterStream()) {
            char[] buf = new char[Math.min(cap, 8192)];
            int got;
            while (sb.length() < cap && (got = r.read(buf)) > 0) {
                sb.append(buf, 0, Math.min(got, cap - sb.length()));
            }
            over = sb.length() >= cap || r.read() != -1;
        } catch (Throwable t) {
            release(x);
            return new Full("SQLXML", "", -1, true, false, "XML 内容读不出来：" + why(t));
        }
        release(x);
        return new Full("SQLXML", sb.toString(), sb.length(), true, over,
                over ? "只取到前 " + sb.length() + " 字（上限 " + cap + "），库里可能还有更长" : null);
    }
    /** 二进制 → 文字：按用户点定的字符集解，解不动的字节按替换字符出现，比例高就明说并附 HEX。 */
    private static Full fullBytes(String kind, byte[] bytes, long total, String charset, boolean overCap) {
        String csName = charset == null || charset.isBlank() ? "UTF-8" : charset.trim();
        java.nio.charset.Charset cs;
        try {
            cs = java.nio.charset.Charset.forName(csName);
        } catch (Exception e) {
            return new Full(kind, "", total, false, overCap,
                    "字符集 " + csName + " 这台 JVM 不认（换成 UTF-8 / GBK / ISO-8859-1 之一）；没解码，一个字节都没给");
        }
        String text;
        try {
            text = cs.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            text = new String(bytes, cs);   // 回落：非法字节换成替换字符，仍把能读出的部分给出
        }
        long bad = text.chars().filter(ch -> ch == '\uFFFD').count();
        int printable = (int) text.chars().filter(ch -> !Character.isISOControl(ch) || ch == '\n' || ch == '\r' || ch == '\t').count();
        double ratio = text.isEmpty() ? 1 : (double) printable / text.length();
        boolean dirty = bad > 0 || ratio < 0.8;
        StringBuilder note = new StringBuilder("按 ").append(csName).append(" 解出 ").append(text.length())
                .append(" 字符（源 ").append(bytes.length).append(" 字节");
        if (total != bytes.length) note.append("，库里共 ").append(total).append(" 字节");
        note.append("）。");
        if (bad > 0) note.append("其中 ").append(bad)
                .append(" 个字符是替换符（U+FFFD）：那些字节按这个字符集解不出来，换一种字符集再取一次。");
        if (ratio < 0.8) note.append("可打印字符只占 ").append(Math.round(ratio * 100))
                .append("%——这一格多半不是文字（图片/序列化对象之类），换字符集也解不出来。");
        if (overCap) note.append("超过上限 ").append(MAX_FULL_CHARS).append(" 字节，只解了前面这些。");
        if (!dirty) note.append("这一格按该字符集解得干净，可直接复制。");
        return new Full(kind, dirty ? text + hexTail(bytes, note) : text, total, false, overCap, note.toString());
    }
    /** 解得不像文字才补一段 HEX 兜底（只兜前 MAX_HEX_BYTES 字节，且写清兜了多少）。 */
    private static String hexTail(byte[] bytes, StringBuilder note) {
        if (bytes.length == 0) return "";
        int n = Math.min(bytes.length, MAX_HEX_BYTES);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(i % 32 == 0 ? "\n" : " ");
            sb.append(String.format("%02X", bytes[i]));
        }
        note.append("另附前 ").append(n).append(" 字节的 HEX 兜底。");
        return "\n\n—— HEX（前 " + n + " 字节）——\n" + sb;
    }
    // ---------- 各类大字段的读法 ----------
    private static Cell clob(String kind, Clob c) {
        long total;
        try {
            total = c.length();
        } catch (Exception e) {
            release(c);
            return new Cell("【" + kind + " 连长度都没读出来：" + why(e) + "】", true);
        }
        int take = (int) Math.min(total, MAX_CHARS);
        if (take == 0) {
            release(c);
            return new Cell(head(kind, total, 0), true);
        }
        String s;
        try {
            s = c.getSubString(1, take);
        } catch (Exception e) {
            release(c);
            return new Cell("【" + kind + " 全 " + total + " 字，内容取不出来：" + why(e) + "】", true);
        }
        release(c);
        return new Cell(head(kind, total, take) + (s == null ? "" : s), true);
    }
    private static Cell xml(SQLXML x) {
        StringBuilder sb = new StringBuilder();
        int got = 0;
        boolean more = false;
        try (Reader r = x.getCharacterStream()) {
            char[] buf = new char[MAX_CHARS];
            got = r.read(buf);
            if (got > 0) sb.append(buf, 0, got);
            if (got < 0) got = 0;
            more = r.read() != -1;
        } catch (Throwable t) {
            release(x);
            return new Cell("【XML 内容读不出来：" + why(t) + "】", true);
        }
        release(x);
        return new Cell("【XML " + (more ? "至少 " + got + " 字，这里只回前 " + got + " 字；要全文自己分段取"
                : got + " 字") + "】" + sb, true);
    }
    private static Cell blob(Blob b) {
        long total;
        try {
            total = b.length();
        } catch (Exception e) {
            release(b);
            return new Cell("【BLOB 连长度都没读出来：" + why(e) + "】", true);
        }
        release(b);
        return new Cell("【BLOB 全 " + total + " 字节，二进制内容不回显；要内容请改查文本列或自己按 DBMS_LOB 处理】", true);
    }
    private static Cell sqlArray(java.sql.Array a) {
        Object raw;
        try {
            raw = a.getArray();
        } catch (Exception e) {
            release(a);
            return new Cell("【数组内容读不出来：" + why(e) + "】", true);
        }
        release(a);
        if (raw == null) return new Cell("【数组为 NULL】", true);
        if (raw instanceof Collection<?> col) return new Cell(flatten(col), true);
        return new Cell(flattenArray(raw), true);
    }
    /** 数组逐格反射取（基本类型数组没有通用集合视图），每个元素再过一次 of() */
    private static String flattenArray(Object arr) {
        int len = java.lang.reflect.Array.getLength(arr);
        StringBuilder sb = new StringBuilder("【数组 " + len + " 项】");
        for (int i = 0; i < len && i < MAX_ITEMS; i++) {
            if (i > 0) sb.append(", ");
            sb.append(show(of(java.lang.reflect.Array.get(arr, i))));
        }
        if (len > MAX_ITEMS) sb.append("…（其余 ").append(len - MAX_ITEMS).append(" 项未回显）");
        return sb.toString();
    }
    private static String flatten(Collection<?> items) {
        int total = items.size();
        StringBuilder sb = new StringBuilder("【集合 ").append(total).append(" 项】");
        int i = 0;
        for (Object o : items) {
            if (i >= MAX_ITEMS) break;
            if (i > 0) sb.append(", ");
            sb.append(show(of(o)));
            i++;
        }
        if (total > MAX_ITEMS) sb.append("…（其余 ").append(total - MAX_ITEMS).append(" 项未回显）");
        return sb.toString();
    }
    private static String show(Cell c) {
        return c.value() == null ? "NULL" : String.valueOf(c.value());
    }
    private static String head(String kind, long total, int take) {
        if (total <= take) return "【" + kind + " 全 " + total + " 字】";
        return "【" + kind + " 全 " + total + " 字，这里只回前 " + take
                + " 字；要全文用 SUBSTR(列, 起点, 长度) 或 DBMS_LOB.SUBSTR 分段取】";
    }
    // ---------- 判定与收尾 ----------
    /**
     * 只有 JDK 自己的值类型原样进响应。驱动返回标量时用的都是 JDK 类型（String、Number、Boolean、
     * java.sql.Date/Time/Timestamp、java.time.*、UUID 等；byte[] 与集合类已在前面各自处理）。
     */
    private static boolean isPlainJdkValue(Object v) {
        if (v instanceof String || v instanceof Number || v instanceof Boolean) return true;
        if (v.getClass().isArray() || v instanceof Collection || v instanceof Map) return false;
        String name = v.getClass().getName();
        return name.startsWith("java.") || name.startsWith("javax.");
    }
    /** LOB 用完就释放：早释放早解开这一格与连接的牵连（驱动不支持释放就算了，连接本来也马上要关） */
    private static void release(Object lo) {
        try {
            if (lo instanceof Clob c) c.free();
            else if (lo instanceof Blob b) b.free();
            else if (lo instanceof java.sql.Array a) a.free();
            else if (lo instanceof SQLXML x) x.free();
        } catch (Throwable ignored) {
            // 老驱动没有 free() 或状态不允许释放：不影响已经读出来的内容
        }
    }
    private static String why(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }
}
