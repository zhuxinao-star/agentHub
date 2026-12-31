package com.agenthub.notify;

import com.agenthub.cfg.Config;
import com.agenthub.core.Models.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 桌面通知（06 的 W4）：任务跑完了、审批在等人，不必盯着网页。
 *
 * 三条硬规矩，都是这块能上线的前提：
 * ① 不引新依赖、不装东西——首选系统自带的 powershell.exe（WinRT Toast），
 *    它不可用时退回 JDK 自己的系统托盘气泡（java.awt.SystemTray）。两条通道都只用已有 JDK/PowerShell，
 *    不需要 BurntToast、.NET SDK、管理员权限。本机实测：安全软件按父进程拦 powershell.exe，
 *    hub（javaw）拉起它一律 CreateProcess error=5，换绝对路径、换 cmd 中转都一样，所以托盘不是"备胎"而是本机主通道。
 * ② 通知失败绝不影响任务——所有发送都在一条守护线程上异步跑，任何异常只记一行 warn
 *    并把失败原因留给界面（/api/notify/status），任务与审批流程照常；
 * ③ 不静默兜底——走的是哪条通道、为什么不是 PowerShell、最后一次结果，界面与 doctor 都查得到。
 *
 * 文案只带任务号、状态、Agent 名与错误分类标题，不带 prompt 正文（那里面可能有密钥/内网地址）。
 */
public final class Notifier {
    private static final Logger log = LoggerFactory.getLogger(Notifier.class);
    private static final String APP_ID = "AgentHub";
    private static final long DEDUP_MS = 5_000;

    /** 界面要能查到"通知到底通不通、走的是哪条"，所以状态是暴露的，不是只写日志。 */
    public record Status(String mode, boolean enabled, boolean onFinish, boolean onApproval,
                         int leadSec, int timeoutSec, long ok, long failed,
                         String lastResult, long lastAtMs, String lastError, String shell,
                         String note) {}

    /** 会真往桌面上弹的通道；其余（关闭 / 非 Windows / 没有可用通道）只记录，不弹。 */
    public static boolean delivers(String mode) {
        return "powershell-toast".equals(mode) || "awt-tray".equals(mode);
    }

    private final Config cfg;
    private final ScheduledExecutorService pool;
    private final AtomicLong okCount = new AtomicLong();
    private final AtomicLong failCount = new AtomicLong();
    private final Map<String, Long> dedup = new ConcurrentHashMap<>();
    private volatile String lastResult = "（还没发过）";
    private volatile String lastError = "";
    private volatile long lastAt;

    private final boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    /** 实际用的 powershell 可执行文件（绝对路径优先），界面状态里要能看见用的是哪一个。 */
    private final String shell;
    /** PowerShell 可用性探测结论：null=还没探，空=可用，其余=被拒原因（界面要显示这句）。 */
    private volatile String psBlocked;
    /** 最近一次「实发被拦」的时刻：托盘通道靠它决定什么时候回头重探 PowerShell。 */
    private volatile long psBlockedAt;
    private static final long REPROBE_MS = 10 * 60_000L;
    /** 托盘气泡需要一枚常驻图标才能弹；建一次复用，退出进程时随 JVM 回收。 */
    private volatile TrayIcon tray;

    public Notifier(Config cfg) {
        this.cfg = cfg;
        this.shell = resolveShell();
        this.pool = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agenthub-notify");
            t.setDaemon(true);
            return t;
        });
        // 启动就探一次通道，别等第一条通知发不出去才让用户发现走的是哪条
        if (windows && cfg.notifyEnabled) this.psBlocked = probePowerShell();
        sweepStaleTmp();
    }

    /**
     * 上一次进程留下的回执文件清掉：正常路径每次发完就删，但 PowerShell 还握着句柄时删不动，
     * 服务被强杀也走不到 finally。攒在这儿的就是纯垃圾，超过一小时的一律收走。
     */
    private void sweepStaleTmp() {
        try (java.util.stream.Stream<java.nio.file.Path> s = Files.list(cfg.tmpDir)) {
            long cutoff = System.currentTimeMillis() - 3_600_000L;
            s.filter(p -> p.getFileName().toString().startsWith("notify-")).forEach(p -> {
                try {
                    if (Files.getLastModifiedTime(p).toMillis() < cutoff) Files.deleteIfExists(p);
                } catch (Exception ignore) { }
            });
        } catch (Exception ignore) { /* 目录还没建出来，首次发送时会建 */ }
    }

    /**
     * 本进程能不能拉起 PowerShell。这台机器的实测：安全策略按父进程类型拦，
     * java/javaw 派生 powershell.exe 一律 CreateProcess error=5（拒绝访问），
     * 换绝对路径、换 cmd 中转都拦得住——所以这不是可以绕的实现问题，是要如实换通道并说清楚。
     * 被拦时是立刻抛，不会拖住启动。
     */
    private String probePowerShell() {
        try {
            Process p = new ProcessBuilder(shell, "-NoProfile", "-NonInteractive", "-Command", "exit 0")
                .directory(cfg.root.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File(windows ? "NUL" : "/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "PowerShell 8 秒没响应";
            }
            return p.exitValue() == 0 ? "" : "PowerShell 探测退出码=" + p.exitValue();
        } catch (Exception e) {
            return e.getClass().getSimpleName() + " " + oneLine(e.getMessage());
        }
    }

    /** 现在走哪条通道（关闭 / 非 Windows / PowerShell Toast / JDK 托盘气泡）——界面与 doctor 都显示这个，不猜。 */
    public String channel() {
        if (!cfg.notifyEnabled) return "disabled";
        if (!windows) return "unsupported-not-windows";
        String blocked = psBlocked;
        if (blocked == null || blocked.isEmpty()) return "powershell-toast";
        return SystemTray.isSupported() ? "awt-tray" : "no-channel";
    }

    /** 换了通道必须说原因：界面恒显，不只在悬停里。 */
    public String channelNote() {
        if (!cfg.notifyEnabled || !windows) return "";
        String blocked = psBlocked;
        if (blocked == null || blocked.isEmpty()) return "";
        return "本机拉起 PowerShell 被拒（" + blocked + "），已改用 JDK 自带的系统托盘气泡；"
            + "每 10 分钟自动重探一次，PowerShell 放开就自己回到 Toast，不用重启服务。";
    }

    /**
     * 打包当前通道与账目，供 /api/notify/status 与 doctor 读（界面据此说「通了没、走的哪条」）。
     * mode 是每次现算的（{@link #channel()}），不是启动时定死的快照：托盘通道靠它决定要不要回头重探
     * PowerShell，所以点完一次「测一下」，界面看到的可能已经从 powershell-toast 变成 awt-tray。
     * 「这条通道到底会不会真往桌面上弹」不在这里判，由 {@link #delivers} 单独给一个字段。
     * leadSec / timeoutSec 原样透出配置值，界面上「提前提醒」那条链能不能对上号，靠的就是这两个数，
     * 不让人再去翻 YAML。
     * lastResult / lastAt / lastError 与两个计数都只活在本进程（不入库）：重启后归零是预期行为，
     * 界面不许把它读成历史统计——{@code lastAt==0} 就是「这个进程还没发过任何一条」。
     */
    public Status status() {
        return new Status(channel(), cfg.notifyEnabled, cfg.notifyOnFinish, cfg.notifyOnApproval,
            cfg.notifyApprovalLeadSec, cfg.approvalTimeoutSec, okCount.get(), failCount.get(),
            lastResult, lastAt, lastError, shell, channelNote());
    }

    /**
     * 定出要调的 powershell：优先 WINDIR 下的绝对路径（System32 → Sysnative → SysWOW64），
     * 全找不到才退回裸名让系统按 PATH 搜。注意：绝对路径并不能绕过本机的
     * 「JVM 不许派生 powershell.exe」策略（实测 error=5），它只是保证界面显示的是真实目标，
     * 通不通由 probePowerShell() 说了算。
     */
    private static String resolveShell() {
        String windir = System.getenv("WINDIR");
        if (windir != null && !windir.isBlank()) {
            for (String sub : new String[] {"System32", "Sysnative", "SysWOW64"}) {
                File f = new File(windir + File.separator + sub
                    + File.separator + "WindowsPowerShell" + File.separator
                    + "v1.0" + File.separator + "powershell.exe");
                if (f.isFile()) return f.getAbsolutePath();
            }
        }
        return "powershell";
    }

    // ---------- 三类事件 ----------

    /** 任务到终态。只通知顶层任务：赛马子任务与串联分段各自不弹，父任务收尾时弹一条。 */
    public void taskFinished(Task t) {
        guard(() -> {
            if (!cfg.notifyEnabled || !cfg.notifyOnFinish || t == null || t.parentId != null) return;
            String dur = t.startedAt > 0 && t.finishedAt > 0 ? fmtSec(t.finishedAt - t.startedAt) : "—";
            String title, body;
            switch (t.state) {
                case succeeded -> {
                    title = "任务完成 · " + t.id;
                    body = label(t) + " 用时 " + dur + " · 打开 " + cfg.publicBaseUrl + "/#/task/" + t.id;
                }
                case cancelled -> {
                    title = "任务已取消 · " + t.id;
                    body = label(t) + " 已按你的取消收尾，档案与指标都保留";
                }
                default -> {
                    title = "任务失败 · " + t.id;
                    body = label(t) + " · " + (t.errorKind == null ? "看详情页" : t.errorKind)
                        + " · 详情页有中文处置建议";
                }
            }
            send("task:" + t.id + ":" + t.state, title, body);
        });
    }

    /** 审批刚进来：立刻弹一条，并把"多少秒后自动拒绝"写在正文里。 */
    public void approvalPending(String taskId, String approvalTitle, int timeoutSec) {
        guard(() -> {
            if (!cfg.notifyEnabled || !cfg.notifyOnApproval) return;
            send("ap:" + taskId + ":pending", "有审批在等你 · " + taskId,
                clip(approvalTitle, 120) + " · " + timeoutSec + " 秒内不处理会自动拒绝");
        });
    }

    /** 提前追一条（这才是解「错过就得重发」的那一下）：还剩 lead 秒。 */
    public void approvalReminder(String taskId, int remainingSec) {
        guard(() -> {
            if (!cfg.notifyEnabled || !cfg.notifyOnApproval) return;
            send("ap:" + taskId + ":remind", "审批还剩 " + remainingSec + " 秒 · " + taskId,
                "去审批中心点一下，到点系统按拒绝收尾（" + cfg.publicBaseUrl + "/#/approvals）");
        });
    }

    /** 超时自动拒绝也要说一声：不然用户回来只看到一条失败任务，不知道是谁按下的。 */
    public void approvalExpired(String taskId) {
        guard(() -> {
            if (!cfg.notifyEnabled || !cfg.notifyOnApproval) return;
            send("ap:" + taskId + ":expired", "审批超时已自动拒绝 · " + taskId,
                "这条任务因等到超时被按拒绝收尾；要放行就去审批中心看原因，或重发任务");
        });
    }

    /** 「发一条测试通知」按钮 / doctor 自检用。 */
    public String test() { return test(false); }

    /**
     * forceFail=true 走同一条投递链路（同一个 powershell、同一套回执判定），但让回执注定是失败——
     * 用来实测「通知发不出去时任务照常」这条验收口径，而不是靠读代码相信它。
     * 屏幕上不会出现弹窗，计数与最后一次结果会如实记下这次失败。
     */
    public String test(boolean forceFail) {
        if (!cfg.notifyEnabled) return "notify.enabled=false，通知是关着的（去 config/agenthub.yaml 打开）";
        guard(() -> {
            if (forceFail) {
                send("probe:" + System.currentTimeMillis() / 1000, "AgentHub 失败探针", "这条故意做成发不出去", true);
                return;
            }
            send("test:" + System.currentTimeMillis() / 1000, "AgentHub 测试通知",
                "看到这条就说明桌面通知通了 · " + cfg.publicBaseUrl, false);
        });
        return forceFail ? "已投递「注定失败」的探针；结果看 status.lastResult（应当是 FAIL 开头）"
            : "已投递到通知线程（桌面约 1 秒内出现）；本次实发结果看 status.lastResult";
    }

    /**
     * 通知是旁路，不是主链路：这里吞掉任何异常（含拼文案时的意外），只留一行 warn。
     * 验收口径「通知失败不许影响任务本身」靠的是这一层，不是靠调用方记得 try/catch。
     */
    private void guard(Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            note("FAIL 通知构造异常 " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    // ---------- 发送 ----------

    private void send(String key, String title, String body) { send(key, title, body, false); }

    /**
     * 所有通知的唯一出口：判重 → 裁长度 → 投到守护线程。本方法自己不投递、不碰 PowerShell。
     * key 由调用方按「哪件事」拼（{@code task:<id>:<state>}、{@code ap:<id>:pending/remind/expired}），
     * 5 秒内同一个 key 直接丢弃：状态机会连着写同一个终态，赛马的父任务也是收尾一次＋汇总一次，
     * 少这一道判重桌面上就是一排重复弹窗，而弹窗收不回去。
     * 判重表只留 20 秒之内的键（每来一个新 key 顺手清 {@code DEDUP_MS * 4} 之前的），
     * 它不会跟着任务数无限长——这也是新 key 要清理旧 entry 的原因，不是多余的。
     * 标题裁到 90 字、正文裁到 200 字：Toast 显示不下的部分等于没写，界面上的完整正文在任务详情页。
     * @param forceFail 把这条做成「注定失败」的探针，一路透给 {@link #doSend}；它照样走真实投递链路，
     *                  只是回执被设计成不是 OK（见 {@link #test(boolean)}）。
     */
    private void send(String key, String title, String body, boolean forceFail) {
        long now = System.currentTimeMillis();
        Long prev = dedup.putIfAbsent(key, now);
        if (prev == null) {
            dedup.entrySet().removeIf(e -> now - e.getValue() > DEDUP_MS * 4);
        } else if (now - prev < DEDUP_MS) {
            return;   // 同一件事 5 秒内不重复弹（状态机会连着写同一个终态）
        } else {
            dedup.put(key, now);
        }
        String t = clip(title, 90), b = clip(body, 200);
        try {
            pool.submit(() -> doSend(t, b, forceFail));
        } catch (Exception e) {
            note("FAIL 提交失败 " + e.getMessage());
        }
    }

    /** 投递入口：按当前通道走 PowerShell Toast 或 JDK 托盘气泡；Toast 当场失败就立刻用托盘补发同一条。 */
    private void doSend(String title, String body, boolean forceFail) {
        String ch = channel();
        switch (ch) {
            case "powershell-toast" -> {
                if (!sendViaPowerShell(title, body, forceFail) && !forceFail) {
                    // 启动探测通过 ≠ 投递时还拉得起 PowerShell。本机实测：服务跑起来之后安全策略才
                    // 开始拦（CreateProcess error=5），于是一次性探测的结论会把通知带进一条永远发不出去
                    // 的路，用户白等。失败就把原因记下来（channel() 从此走托盘并写明为什么），
                    // 同一条通知立刻用托盘补发——探测的结论可以让位，用户的提醒不能让位。
                    sendViaTray(title, body, false);
                }
            }
            case "awt-tray" -> {
                maybeReprobe();
                if ("powershell-toast".equals(channel())) sendViaPowerShell(title, body, forceFail);
                else sendViaTray(title, body, forceFail);
            }
            case "unsupported-not-windows" -> note("FAIL 本机不是 Windows，没有桌面通知通道");
            case "no-channel" -> note("FAIL 没有可用通道：PowerShell 被拒（" + psBlocked + "）且系统托盘不可用");
            default -> note("FAIL 通知是关着的（" + ch + "）");
        }
    }

    /** 走回 Toast 的门槛：被拦满 10 分钟才重新探一次，免得每条通知都起一个探测子进程。 */
    private void maybeReprobe() {
        long at = psBlockedAt;
        if (at == 0 || System.currentTimeMillis() - at < REPROBE_MS) return;
        psBlockedAt = System.currentTimeMillis();   // 先拨表：探测本身也可能慢或被拦，不许连着探
        String blocked = probePowerShell();
        if (blocked == null || blocked.isEmpty()) {
            psBlocked = "";
            log.info("[notify] PowerShell 又可用了，桌面通知从托盘气泡回到系统 Toast");
        }
    }

    /** 成功记账只有一处：两条通道都写同一个口径的回执，界面与脚本才可比。 */
    private void markOk(String receipt, String title, String via) {
        okCount.incrementAndGet();
        lastResult = receipt;
        lastError = "";
        lastAt = System.currentTimeMillis();
        log.info("[notify] {} → {}（{}）", receipt, title, via);
    }

    /**
     * JDK 自带的系统托盘气泡：不起任何外部进程，所以不受「JVM 不许派生 powershell」那条策略影响。
     * 必须先往托盘放一枚图标才谈得上 displayMessage，图标建一次长期复用（每次加了又摘会把
     * 还没看完的气泡弄掉，也会让托盘图标在桌面上闪）。
     */
    private void sendViaTray(String title, String body, boolean forceFail) {
        if (forceFail) {
            note("FAIL 探针注入（按 request 故意做成发不出去）");
            return;
        }
        try {
            TrayIcon icon = tray;
            if (icon == null) {
                icon = new TrayIcon(trayBadge(), "AgentHub 桌面通知（任务完成 / 审批待办）");
                SystemTray.getSystemTray().add(icon);
                tray = icon;
            }
            icon.displayMessage(title, body, TrayIcon.MessageType.INFO);
            markOk("OK awt-tray", title, "JVM 托盘气泡，无外部进程");
        } catch (Exception e) {
            note("FAIL awt-tray " + e.getClass().getSimpleName() + " " + oneLine(e.getMessage()));
        }
    }

    /** 托盘图标画一个纯色圆点即可：不引图片资源，也不依赖任何系统图标主题。 */
    private static Image trayBadge() {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new java.awt.Color(38, 128, 92));
        g.fillOval(1, 1, 14, 14);
        g.setColor(java.awt.Color.WHITE);
        g.fillOval(6, 6, 4, 4);
        g.dispose();
        return img;
    }

    /**
     * 首选通道：系统自带 PowerShell 的 WinRT Toast（回执走临时文件而不是管道——
     * 服务是被 javaw 拉起后台跑的，管道句柄在某些情况下会让 CreateProcess 直接返回 error=5；
     * 工作目录钉在运行根，跟已经跑通的 Agent 通道用同一套启动方式）。
     * stdin 显式接空设备：这版 JDK 的 Redirect.DISCARD 类型是 WRITE，redirectInput 会当场抛
     * IllegalArgumentException("Redirect invalid for reading")，静默兜底就会让通知永远发不出去。
     * stdout 与 stderr 必须分开收：PowerShell 会把进度流（"#&lt; CLIXML…"）写到 stderr，
     * 合并进来的话回执首行就不是 OK，明明弹成功的通知会被判成失败（本机实测踩过）。
     */
    private boolean sendViaPowerShell(String title, String body, boolean forceFail) {
        String script = forceFail ? failProbeScript() : psScript(title, body);
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        File out = null, err = null;
        try {
            // 临时回执落在运行目录（runtime/data/tmp），不再用系统 %TEMP%：
            // 一是"所有东西都在项目目录下"这条要求，二是句柄没放开时删不掉的垃圾不该攒在 C 盘。
            java.nio.file.Path tmp = cfg.tmpDir;
            Files.createDirectories(tmp);
            out = Files.createTempFile(tmp, "notify-", ".out").toFile();
            err = Files.createTempFile(tmp, "notify-", ".err").toFile();
            Process p = new ProcessBuilder(shell, "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded)
                .directory(cfg.root.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new File(windows ? "NUL" : "/dev/null")))
                .redirectOutput(out)
                .redirectError(err)
                .start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return failed("FAIL " + shell + " 20 秒没返回", forceFail);
            }
            String r = readBest(out);
            if (p.exitValue() == 0 && r.startsWith("OK")) {
                markOk(r, title, "通道 " + shell);
                return true;
            }
            String e = readBest(err);
            return failed("FAIL exit=" + p.exitValue() + " 回执=" + (r.isEmpty() ? "(空)" : clip(r, 160))
                + (e.isEmpty() ? "" : " 错误流=" + clip(e, 160)), forceFail);
        } catch (Exception e) {
            return failed("FAIL " + e.getClass().getSimpleName() + " " + e.getMessage() + "（" + shell + "）",
                forceFail);
        } finally {
            deleteQuietly(out);
            deleteQuietly(err);
        }
    }

    /**
     * Toast 这一条没送到：记账 + 把通道结论改过来。
     * 只 note() 是不够的——那样顶栏会一直挂着「开（powershell-toast）」，而它其实一条都没发出去过。
     *
     * @param isProbe 这条是 /api/notify/test 的「注定失败」探针：它失败是设计如此，
     *     不代表 PowerShell 被拦，所以只记结果、不许改判通道（否则跑一次探针就把好通道打成托盘）。
     */
    private boolean failed(String what, boolean isProbe) {
        note(what);
        if (isProbe) return false;
        psBlocked = what;
        psBlockedAt = System.currentTimeMillis();
        return false;
    }

    /**
     * 读子进程留下的字节：PowerShell 写 stdout 用 UTF-8，写 stderr 的 CLIXML 用本机 OEM 码页，
     * 同一次调用两种编码都可能出现，所以先按 UTF-8 严格解，解不动再退回本机编码。
     */
    private static String readBest(File f) {
        byte[] b;
        try {
            b = Files.readAllBytes(f.toPath());
        } catch (Exception e) {
            return "";
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString().trim();
        } catch (Exception notUtf8) {
            return new String(b, Charset.defaultCharset()).trim();
        }
    }

    /** 回执文件删不动是常事（PowerShell 还握着句柄、服务被强杀走不到 finally），所以这里只吞不报：
     *  真攒出垃圾由构造期的 {@link #sweepStaleTmp} 兜，一小时以上的一次性收走。
     *  f 为 null 直接返回——out 与 err 有一个还没创建成功时，finally 照样两个都传进来。 */
    private static void deleteQuietly(File f) {
        if (f == null) return;
        try {
            Files.deleteIfExists(f.toPath());
        } catch (Exception ignore) {
            // 临时文件删不掉不值得惊动任何人
        }
    }

    /**
     * 失败的唯一记账处：计入 failCount，并把 lastResult 与 lastError 写成同一句话。
     * 三条出口都要走到这里（构造文案异常、投不进线程池、两条通道各自实发失败），
     * 否则 /api/notify/status 上会出现「一条都没发出去、却没有任何失败记录」这种没法回答的状态。
     * 投递线程和 guard() 兜异常时的业务线程都可能进来，所以这里只做三次赋值加一行 warn，
     * 不许再加任何会拖住调用方的动作；改判走哪条通道由 {@link #failed} 负责，不在这里。
     * @param what 界面「最后一次」那一栏直接显示的这句话，自带 FAIL 前缀；这里不拼异常栈、不带任务正文，
     *             正文里可能有密钥或内网地址。
     */
    private void note(String what) {
        failCount.incrementAndGet();
        lastResult = what;
        lastError = what;
        lastAt = System.currentTimeMillis();
        // 只 warn 一行：通知发不出去是体验问题，不该污染任务日志或影响任务。
        log.warn("[notify] 桌面通知没发出去：{}（任务本身不受影响；可用 notify.enabled=false 关掉）", what);
    }

    /** 失败探针：同一个 powershell、同一套回执判定，只是回执注定不是 OK——用来自证失败路径。 */
    private static String failProbeScript() {
        return PS_PRELUDE + "'FAIL 探针注入（按 request 故意做成发不出去）'\n";
    }

    /**
     * 回执是给 Java 侧读的，所以先把控制台输出编码钉成无 BOM 的 UTF-8：
     * stdout 被重定向到临时文件时，PowerShell 默认按本机 OEM 码页写字节，中文失败原因会读成乱码。
     * 单独 try 包住：万一这台机器不让改控制台编码，也只是退回原编码，不能因此把通知判成发不出去。
     */
    private static final String PS_PRELUDE = "$ErrorActionPreference='Stop'\n"
        + "try{[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)}catch{}\n";

    /** PowerShell 脚本：先试 WinRT Toast，失败退回旧版气泡通知。文本以单引号字面量内嵌，' 双写转义。 */
    private static String psScript(String title, String body) {
        return PS_PRELUDE
            + "$t=" + q(title) + "\n$b=" + q(body) + "\n"
            + "try{\n"
            + "  [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType=WindowsRuntime] | Out-Null\n"
            + "  [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom, ContentType=WindowsRuntime] | Out-Null\n"
            + "  $x=[Windows.UI.Notifications.ToastNotificationManager]::GetTemplateContent([Windows.UI.Notifications.ToastTemplateType]::ToastText02)\n"
            + "  $n=$x.GetElementsByTagName('text')\n"
            + "  $n.Item(0).AppendChild($x.CreateTextNode($t))|Out-Null\n"
            + "  $n.Item(1).AppendChild($x.CreateTextNode($b))|Out-Null\n"
            + "  [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('" + APP_ID + "')"
            + ".Show([Windows.UI.Notifications.ToastNotification]::new($x))\n"
            + "  'OK winrt-toast'\n"
            + "}catch{\n"
            + "  try{\n"
            + "    Add-Type -AssemblyName System.Windows.Forms|Out-Null\n"
            + "    Add-Type -AssemblyName System.Drawing|Out-Null\n"
            + "    $i=New-Object System.Windows.Forms.NotifyIcon\n"
            + "    $i.Icon=[System.Drawing.SystemIcons]::Information\n"
            + "    $i.Visible=$true\n"
            + "    $i.ShowBalloonTip(8000,$t,$b,[System.Windows.Forms.ToolTipIcon]::Info)\n"
            + "    Start-Sleep -Milliseconds 800\n"
            + "    $i.Dispose()\n"
            + "    'OK balloon'\n"
            + "  }catch{'FAIL '+$_.Exception.Message}\n"
            + "}\n";
    }

    /** 包成 PowerShell 的单引号字面量（里面的 ' 双写转义）。
     *  用单引号而不是双引号：双引号里 {@code $env:xxx} 这类会被真展开，而标题与正文来自任务与 Agent 原话，
     *  里面出现 {@code $} 是常态——那等于让被通知的内容去改脚本要执行的东西。
     *  这里只处理引号这一种字符，换行靠上一步 {@link #clip} 已经折成空格，所以拼不出第二条语句。 */
    private static String q(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /**
     * 正文前面那截「这是哪家 / 哪种编排」：两个编排父任务写成中文，
     * 因为桌面上出现 {@code orchestrator:fanout · t-ab12cd34} 没人知道指的是什么。
     * agentId 为 null（路由前就被掐掉的任务）时返回空串，正文里就不带这一段，不写出字面量 "null"。
     * 赛马子任务与串联分段走不到这里——{@link #taskFinished} 先按 parentId 把它们挡掉了。
     */
    private static String label(Task t) {
        String a = t.agentId == null ? "" : t.agentId;
        if ("orchestrator:chain".equals(a)) return "开发→审查 · ";
        if ("orchestrator:plan".equals(a)) return "方案→实现 · ";
        if ("orchestrator:plan-review".equals(a)) return "方案→实现→审查 · ";
        if ("orchestrator:fanout".equals(a)) return "赛马 · ";
        return a.isEmpty() ? "" : a + " · ";
    }

    /** 耗时读数：不足一秒原样写毫秒，否则写一位小数的秒。小数点用 {@code Locale.ROOT} 钉死，
     *  不跟系统区域设置走——这一串要拼进桌面通知的正文，同一批任务的读数格式必须一致。 */
    private static String fmtSec(long ms) {
        return ms < 1000 ? ms + "ms" : String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    /**
     * 通知文案的裁剪：先把连续空白全折成一个空格，再按上限裁。
     * 折行是必须的——审批标题与错误文案都可能来自外部原话（多行很常见），而 Toast 模板只给两行文本的位置
     * （脚本用的是 ToastText02，标题一格、正文一格），正文里再夹换行等于把这点位置自己吃掉。
     * 省略号算在长度里（取 max-1 个字符），裁完不会比上限长，也就不会裁完又被别人再截一刀。
     * null 回空串：调用方把这句直接拼进正文，null 会变成字面量 "null" 出现在桌面上。
     */
    private static String clip(String s, int max) {
        if (s == null) return "";
        String c = s.replaceAll("\\s+", " ").trim();
        return c.length() <= max ? c : c.substring(0, max - 1) + "…";
    }

    /** 异常信息里带换行会把日志和界面状态条弄乱，压成一行再存。 */
    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").trim();
    }
}
