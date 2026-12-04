package com.agenthub.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 子进程树回收。
 *
 * Windows 上 .cmd/.bat 启动器必须让 cmd.exe 包一层，真在跑协议的进程是包装层的子孙；
 * Process.destroy() 只杀得到 cmd.exe，子孙带着自己的标准输入继续活着。
 * 实测（2026-10-17 接入 codebuddy）：一次模型探测留下 4 个 node.exe 孤儿，父进程早没了，
 * 它们还在往配置目录写会话和日志——任务早就结束了，进程永远不收。
 *
 * 为什么要在活着的时候定时快照：包装层一死，PPID 链就查不到子孙了（Java 的 descendants()
 * 靠这条链），所以必须趁 cmd.exe 还在时把后代记下来。
 * 为什么回收时要比对启动时刻：Windows 会复用 PID，光凭 PID 下手有几率杀掉别人家刚起的
 * 不相干进程，所以「PID 对 + 启动时刻也对得上」才动手；对不上只报告、不动手。
 */
public final class ProcTree {

    /** 快照间隔：够短能在包装层退出前抓到子孙，够长不至于给探测添负载。 */
    private static final long POLL_MS = 300;

    /** {@link #reap()} 跑过没有——看门狗用它收手，不用猜「这条任务大概结束了」。 */
    private volatile boolean reaped;

    private final Process root;
    private final long rootPid;
    private final Instant rootBorn;
    /** pid → 记下来那一刻该进程的启动时刻，回收时用来确认 PID 没被复用。 */
    private final Map<Long, Instant> kin = new ConcurrentHashMap<>();
    private final Thread watcher;
    private volatile boolean stopped;

    private ProcTree(Process root) {
        this.root = root;
        this.rootPid = root.pid();
        // watch() 就在 start() 之后调用，拿不到精确出生时刻时以"此刻"为下限：
        // 我们的子孙只会比它更晚，早于它的就是别的进程复用了这个 PID。
        this.rootBorn = startInstantOf(root.toHandle()).orElseGet(Instant::now);
        this.watcher = Thread.ofVirtual().name("proctree-" + rootPid).start(this::poll);
    }

    /** 起一个后台快照线程盯住这棵进程树；调用方结束时必须 reap()。 */
    public static ProcTree watch(Process root) { return new ProcTree(root); }

    /** {@link #reap()} 有没有跑过：跑过之后这棵树的事已经结清，盯梢的人可以收手。 */
    public boolean isReaped() { return reaped; }

    /**
     * 名单里还有没有活着的子孙（包装层自己不算）。
     * <p>取消的看门狗必须用这个，而不是只问 {@code root.isAlive()}：cmd.exe 被杀掉的下一刻
     * 包装层就「不在」了，而真正握着标准输出的子孙还在——只看包装层的盯梢等于在取消生效那一刻退休，
     * 实测它一整天一次都没开过火。
     */
    public boolean hasLiveKin() {
        for (Long pid : kin.keySet()) {
            ProcessHandle h = ProcessHandle.of(pid).orElse(null);
            if (h != null && h.isAlive()) return true;
        }
        return false;
    }

    /**
     * 快照循环：包装层还活着就每 {@link #POLL_MS} 毫秒记一次后代，它一退就补抓最后一轮再收工。
     * 「趁活着抓」是这套机制的全部意义——包装层一死，PPID 链查不到子孙，后面再怎么找都是空的。
     * 循环条件判的是包装层自己 isAlive()，包装层退了而子孙还在才是常态，那些正靠 kin 里记下的名单去收。
     * InterruptedException 直接 return：那是 {@link #reap()} 在停这个线程，不该再往下快照。
     */
    private void poll() {
        while (!stopped && root.toHandle().isAlive()) {
            snapshot();
            try {
                TimeUnit.MILLISECONDS.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
        snapshot();   // 退出那一刻可能又生了新的，收尾再抓一次
    }

    /**
     * 把当前所有后代登记成「pid → 记下来那一刻的启动时刻」（root 自己不收，它是 {@link #reap()} 直接 destroy 的那个）。
     * 两个刻意的窄口径：
     * ① 拿不到启动时刻的进程干脆不登记（ifPresent 才 put）——没有比对依据，回收时宁可不动它，也绝不凭 PID 下手；
     * ② 同一个 pid 被写两次时后一次覆盖前一次，留的是最后见到的那个时刻，
     *    {@link #reap()} 按「时刻相等」动手，所以对不上当时那个身份的号只会被拒、不会被误杀。
     * 抓不到（异常）只当这一轮没抓到：任务照常跑，回收时至少还有包装层本身。
     */
    private void snapshot() {
        try (Stream<ProcessHandle> s = root.toHandle().descendants()) {
            s.forEach(h -> {
                if (h.pid() == rootPid) return;
                startInstantOf(h).ifPresent(i -> kin.put(h.pid(), i));
            });
        } catch (Exception ignored) {
            // 快照失败不影响任务：这一轮没抓到子孙，回收时至少还有包装层本身。
        }
    }

    /**
     * 停掉快照线程，杀掉包装层和验证过的子孙。可重复调用。
     *
     * @return 一句可直接展示的结论（进日志与运行档案，不许静默）
     */
    public synchronized String reap() {
        stopped = true;
        reaped = true;
        watcher.interrupt();
        snapshot();
        List<String> killed = new ArrayList<>(), refused = new ArrayList<>();
        root.destroy();
        for (Map.Entry<Long, Instant> en : kin.entrySet()) {
            ProcessHandle h = ProcessHandle.of(en.getKey()).orElse(null);
            if (h == null || !h.isAlive()) continue;
            Instant now = h.info().startInstant().orElse(null);
            if (now == null || !now.equals(en.getValue()) || now.isBefore(rootBorn)) {
                refused.add("PID " + en.getKey() + "（启动时刻对不上，PID 可能已被复用，没敢动）");
                continue;
            }
            h.destroy();
            if (!awaitDeath(en.getKey(), 1000)) h.destroyForcibly();
            killed.add("PID " + en.getKey() + " " + nameOf(h));
        }
        if (killed.isEmpty() && refused.isEmpty()) {
            return "没有残留子孙（这条命令不用 cmd.exe 包一层，或它的子孙跟着一起退了）";
        }
        StringBuilder sb = new StringBuilder();
        if (!killed.isEmpty()) sb.append("回收子孙 ").append(killed.size()).append(" 个：").append(String.join("、", killed));
        if (!refused.isEmpty()) {
            if (sb.length() > 0) sb.append("；");
            sb.append("放弃回收 ").append(refused.size()).append(" 个：").append(String.join("、", refused));
        }
        return sb.toString();
    }

    /** 等一个 pid 真的没了（每 50 毫秒查一次，最多等 ms）。
     *  true＝这个号已经查不到、或那个进程自己退了；false＝到点还活着，由调用方决定要不要 destroyForcibly，
     *  这里不替它做强杀的决定。被中断时把中断位交还上层再回 false——照样按「还没死」那条路走。 */
    private static boolean awaitDeath(long pid, long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            ProcessHandle h = ProcessHandle.of(pid).orElse(null);
            if (h == null || !h.isAlive()) return true;
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 取进程启动时刻的唯一出口。之所以不就地兜个默认值：两个调用方要的退化动作正好相反——
     *  构造期取不到就拿「此刻」当出生下限（我们的子孙只会更晚，早于它的就是 PID 被复用了），
     *  而 {@link #snapshot()} 取不到就不登记。所以这里保持 Optional，把「怎么退化」留给调用方自己决定。 */
    private static java.util.Optional<Instant> startInstantOf(ProcessHandle h) {
        return h.info().startInstant();
    }

    /** 只取命令路径的最后一段（两种分隔符都认）给 {@link #reap()} 的结论行用——
     *  那句话说的是「回收了哪几个进程」，带上整条路径就把它顶爆，人反而看不完。
     *  命令行整个读不到时写 "(命令名未知)"，不留空；它只用于展示，不参与任何动手的判断。 */
    private static String nameOf(ProcessHandle h) {
        String c = h.info().command().orElse("");
        int cut = Math.max(c.lastIndexOf('\\'), c.lastIndexOf('/'));
        return cut >= 0 ? c.substring(cut + 1) : (c.isEmpty() ? "(命令名未知)" : c);
    }
}
