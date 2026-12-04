package com.agenthub.observe;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单个任务的运行档案：runtime/data/tasks/&lt;taskId&gt;/。
 * 目标（用户要求）：事后不必重跑就能定位问题—— argv/prompt/子进程原始输出/协议帧/事件流/终稿/指标各留一档。
 * 文本类写入（prompt / result / 事件流 / 帧）都先过 {@link #sanitize} 做凭证脱敏；
 * <b>两个例外</b>：{@link #argv} 与 {@link #meta} 直接写拼好的文本，靠调用方先把敏感值换掉——
 * 命令行里本来就不该出现 Key（各家 CLI 从自己的配置文件读），所以这两档按原样留。
 * verbose=false 时只保留 argv/prompt/events/meta/result，原始流不落盘。
 */
public final class TaskArchive implements AutoCloseable {
    private static final ObjectMapper OM = new ObjectMapper();

    private final Path dir;
    private final boolean verbose;
    /** 静默档（{@link #quiet()}）：不建目录、一个字都不写。见该工厂上的说明。 */
    private final boolean quiet;
    private final Map<String, BufferedWriter> writers = new LinkedHashMap<>();
    private final long startAt = System.currentTimeMillis();
    private boolean broken;

    public TaskArchive(Path dir, boolean verbose) {
        this.dir = dir;
        this.verbose = verbose;
        this.quiet = false;
        try { Files.createDirectories(dir); } catch (IOException e) { broken = true; }
    }

    private TaskArchive(boolean quiet) {
        this.dir = null;
        this.verbose = false;
        this.quiet = quiet;
    }

    /**
     * 一个不碰磁盘的档案，给「要复用网关客户端、但这一发不属于任何任务」的调用方
     * （{@code POST /proxy/gw/v1/responses} 转发口：它是替第三方 CLI 转一跳，没有任务号，
     * 硬造一个 {@code runtime/data/tasks/<假 id>/} 会让界面上凭空多出没主的档案目录）。
     * 协议细节仍由服务日志留痕，只是不再有一份逐发档案。
     */
    public static TaskArchive quiet() { return new TaskArchive(true); }

    /** 注册需要脱敏的字符串（如网关 Key）：档案与日志里一律替换为 masked。进程级共享，因为 Key 是进程级读的。 */
    public static void registerSecret(String value, String masked) {
        if (value != null && !value.isBlank()) SECRETS.put(value, masked == null ? "***" : masked);
    }
    private static final Map<String, String> SECRETS = new ConcurrentHashMap<>();

    public Path dir() { return dir; }

    /**
     * 记下「这次到底用什么命令、在哪个目录、环境上做了什么手脚」——事后定位问题时最先看的一档。
     * 参数逐条交给 {@link #quote} 排版，只为了让 argv.txt 能整行复制。
     * <b>这一档不脱敏</b>（跟 prompt/result/event 不一样，它直接把拼好的文本交给 writeText，没走 sanitize）：
     * 凭证必须由调用方在传进来之前就遮好——网关那一路交下来的已经是 {@link com.agenthub.authz.Secrets} 遮过的形态。
     *
     * @param envNotes null＝没什么要交代的，整段不写；每条只写「某变量已剥离/透传多少字符」这类说明，
     *                 别把变量值塞进来，否则档案里就躺着整条 PATH
     */
    public void argv(String title, java.util.List<String> cmd, String cwd, Map<String, String> envNotes) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(title).append('\n');
        sb.append("cwd: ").append(cwd).append('\n');
        sb.append("argv:");
        for (String a : cmd) sb.append(' ').append(quote(a));
        sb.append('\n');
        if (envNotes != null) envNotes.forEach((k, v) -> sb.append("env[").append(k).append("]: ").append(v).append('\n'));
        writeText("argv.txt", sb.toString());
    }

    public void prompt(String text) { writeText("prompt.txt", sanitize(text)); }
    public void result(String text) { writeText("result.txt", sanitize(text)); }

    /** 子进程/HTTP 的原始行：stdout.log / stderr.log。 */
    public void stdout(String line) { appendRaw("stdout.log", line); }
    public void stderr(String line) { appendRaw("stderr.log", line); }

    /** 协议帧（ACP JSON-RPC / CLI stream-json / 网关 SSE chunk）：frames.jsonl。 */
    public void frame(String direction, String raw) {
        if (!verbose) return;
        appendRaw("frames.jsonl", OM.createObjectNode()
            .put("dir", direction).put("ts", String.valueOf(System.currentTimeMillis()))
            .put("raw", sanitize(raw)).toString());
    }

    /** 事件流镜像（与 DB events 表同构，便于脱离 DB 直接 grep）。 */
    public synchronized void event(String type, String text, String dataJson) {
        if (broken || quiet) return;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ts", System.currentTimeMillis());
        row.put("type", type);
        row.put("text", text == null ? null : sanitize(text));
        row.put("data", dataJson == null ? null : sanitize(dataJson));
        try {
            append("events.jsonl", OM.writeValueAsString(row));
        } catch (Exception ignore) { broken = true; }
    }

    /** HTTP 通道：请求体（已脱敏）+ 状态码 + 响应片段。 */
    public void http(String note) { appendRaw("http.log", note); }

    /**
     * 往一个<b>已经收口</b>的档案补一行事件：那一轮跑完后才有时间线行写进来时用（代收问卷的用户答复行就是
     * 这一类——问题帧一到轮次就结束，用户常在几十秒后才点）。档案对象随那一轮收走了，所以这里现开一个
     * 只写一行的实例、写完立刻关：这种写入一条到三条，留个没人关的句柄不值当。
     * 目录已经不在了（任务清过档）就一个字都不写——补档案不该把清掉的目录重新建出来。
     */
    public static void lateEvent(Path dir, boolean verbose, String type, String text, String dataJson) {
        if (!Files.isDirectory(dir)) return;
        TaskArchive a = new TaskArchive(dir, verbose);
        a.event(type, text, dataJson);
        a.close();
    }

    /** meta.json：任务元信息 + 指标快照，close() 时写。 */
    public synchronized void meta(Map<String, Object> meta) {
        Map<String, Object> m = new LinkedHashMap<>(meta);
        m.put("archiveMs", System.currentTimeMillis() - startAt);
        try {
            writeText("meta.json", OM.writerWithDefaultPrettyPrinter().writeValueAsString(m));
        } catch (Exception ignore) { }
    }

    /**
     * 把已登记的凭证换成 masked 并追一句「(已脱敏)」，命中几处换几处。
     * 只做字面替换，不认「长得像 Key」的东西——没在 {@link #registerSecret} 登记过的凭证它认不出来，
     * 所以登记必须早于写入（SECRETS 是进程级共享的，Key 本来也就是进程级读的）。
     * 入参 null 回空串而不是 null：档案里的行永远能写，别让调用方去判 null。
     */
    private String sanitize(String s) {
        if (s == null) return "";
        String out = s;
        for (Map.Entry<String, String> e : SECRETS.entrySet()) {
            if (out.contains(e.getKey())) out = out.replace(e.getKey(), e.getValue() + "(已脱敏)");
        }
        return out;
    }

    /** 原始流那一档的统一入口（stdout.log / stderr.log / frames.jsonl / http.log）：
     *  verbose=false 或档案已经坏了就一个字都不写——详细开关只关原始流，argv/prompt/events/meta 照写。
     *  脱敏在这里替调用方做掉，所以调用方可以把子进程的原文直接交进来。 */
    private void appendRaw(String name, String line) {
        if (broken || !verbose) return;
        append(name, sanitize(line));
    }

    /** 整档重写（argv / prompt / result / meta 这类「只留最后一份」的文件）：每次现开句柄、写满、关掉，
     *  所以后写的那一份会顶掉前一份——要保留历史请走 {@link #append}。
     *  它不看 verbose（原始流才受详细开关管），也不做脱敏：脱敏由各个调用方自己决定
     *  （prompt/result 走了 sanitize，argv/meta.json 没有）。
     *  写失败就置 broken，此后所有写入静默跳过——档案缺一段不能把正在收流的任务带崩。 */
    private void writeText(String name, String content) {
        if (broken || quiet) return;
        synchronized (this) {
            try (BufferedWriter w = Files.newBufferedWriter(dir.resolve(name), StandardCharsets.UTF_8)) {
                w.write(content);
            } catch (IOException e) { broken = true; }
        }
    }

    /** 追加一行，并按文件名复用已经开着的句柄（{@link #open}）——原始流是逐行写的，每行开一次句柄不合算。
     *  换行必须在这里就地折掉：\n 换成空格、\r 写成看得见的 "\r"——档案是逐行文本/jsonl，
     *  一条记录里混进换行就被切成两行，事后 grep 与回放都会读错。
     *  每行都 flush：服务被强杀时（本工程的孤儿任务正是这么来的）已经写下的那些行必须还在。
     *  open 返回 null（开不出句柄）时这一行就地丢掉，broken 已经由 open 置好，后续不用再判。 */
    private void append(String name, String line) {
        if (broken || quiet) return;
        synchronized (this) {
            try {
                BufferedWriter w = writers.computeIfAbsent(name, n -> open(n));
                if (w == null) return;
                w.write(line.replace("\r", "\\r").replace("\n", " ") + "\n");
                w.flush();
            } catch (IOException e) { broken = true; }
        }
    }

    /** 开一个追加句柄（CREATE+APPEND，同一个文件的历史不被后写的覆盖）。
     *  开不成时把整个档案标成 broken 并回 null，由 {@link #append} 就地放弃——
     *  目录不可写只该让档案缺一段，不该把正在收流的任务带崩。 */
    private BufferedWriter open(String name) {
        try {
            return Files.newBufferedWriter(dir.resolve(name), StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) { broken = true; return null; }
    }

    /** argv.txt 的排版：含空格或双引号的参数才加引号，内层双引号用反斜杠挡一下。
     *  这只为了让人能把整行复制走，不是完整的 shell 转义（&&、| 这些一律不加引号），别把它当可执行命令重放。 */
    private static String quote(String a) {
        return a.contains(" ") || a.contains("\"") ? "\"" + a.replace("\"", "\\\"") + "\"" : a;
    }

    public boolean broken() { return broken; }

    /**
     * 关掉所有追加句柄并清空缓存。追加写的文件靠 writers 缓存着句柄，不关就等于把最后几行留在内存里，
     * 事后翻档案的人看到的 events.jsonl 会比实际发生的短。
     * 顺序有要求：{@link #meta} 走的是另一条整档重写的路，必须在 close 之前调完；
     * 关了之后再来的 append 会重新开一个句柄（每行都 flush，内容不丢，但那个句柄就没人再关了）。
     * 可重复调用：第二次没有句柄可关，也不抛——关失败的那几个直接跳过，档案收尾不该拖住任务的 finally。
     */
    @Override
    public synchronized void close() {
        for (BufferedWriter w : writers.values()) {
            try { w.close(); } catch (IOException ignore) { }
        }
        writers.clear();
    }
}
