package com.agenthub.workspace;

import com.agenthub.cfg.Config;

import java.io.File;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 存储体检（用户问题：「生成的文件存到哪了，是不是在 C 盘，能不能换盘」）。
 *
 * 这里报的是**当前进程实际生效**的目录（Config 解析完 paths.* 之后的绝对路径），
 * 不是配置文件里写的那一行字——写「runtime」但用 -Dagenthub.home 换了运行根时，
 * 两者不一样，而用户真正要搬的是前者。
 *
 * 大小是现场遍历算出来的（只读，不写任何东西）。遍历到上限就标 truncated 并说清，
 * 宁可少报也不能让帮助页卡住整个请求线程。
 */
public final class Storage {

    /** 单项：一个用途 + 它现在落在哪 + 占多大 + 那块盘还剩多少。 */
    public record Item(String label, String purpose, String key, String path, boolean exists,
                       long bytes, int files, boolean truncated, String drive,
                       long driveFree, long driveTotal) {
        /**
         * 界面与 CLI 读的就是这份字段表（{@link Storage#report} 把它放进 items）。
         * human/freeHuman 在这里先由 {@link Storage#human} 算好——字节数与它的中文写法必须同进同出，
         * 免得前端自己除 1024 除出一套口径。
         * driveFree 为 **-1** 时这里显示成「未知」（{@link #space} 连一个能问的父目录都没找到），
         * 0 是另一回事：界面读作「剩 0 B」。两者都不许读成「这块盘还有空间」——
         * 但 0 也不能当成「一定满了」的铁证：JDK 的 File.getUsableSpace 在 I/O 出错时同样回 0。
         */
        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", label); m.put("purpose", purpose); m.put("key", key);
            m.put("path", path); m.put("exists", exists);
            m.put("bytes", bytes); m.put("files", files); m.put("truncated", truncated);
            m.put("drive", drive); m.put("driveFree", driveFree); m.put("driveTotal", driveTotal);
            m.put("human", human(bytes));
            m.put("freeHuman", human(driveFree));
            return m;
        }
    }

    /** 遍历上限：文件数与总时长。到了就停，标注「不完整」。 */
    private static final int MAX_FILES = 200_000;
    private static final long MAX_MILLIS = 4_000;

    /** 帮助页与 /api/overview 都从这里取，口径只有一处。 */
    public static Map<String, Object> report(Config cfg) {
        List<Item> items = new ArrayList<>();
        add(items, "任务运行档案", "每条任务的 argv/prompt/结果/stdout/stderr/协议帧",
            "paths.data-dir", cfg.archiveDir);
        add(items, "数据库", "会话、消息、任务、指标、审批（SQLite）",
            "paths.data-dir", cfg.dataDir.resolve("agenthub.db"));
        add(items, "日志", "服务运行日志 agenthub.log 等",
            "paths.logs-dir", cfg.logDir);
        add(items, "交付物 patch", "每次写任务生成的 diff 文件",
            "paths.data-dir", cfg.patchDir);
        add(items, "隔离工作树", "带写权限的任务各自那份独立 git 工作树",
            "worktree.dir", cfg.worktreeDir);

        long total = 0;
        boolean anyTruncated = false;
        for (Item i : items) { total += i.bytes(); anyTruncated |= i.truncated(); }

        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> j = new ArrayList<>();
        for (Item i : items) j.add(i.json());
        m.put("items", j);
        m.put("totalBytes", total);
        m.put("totalHuman", human(total));
        m.put("truncated", anyTruncated);
        m.put("home", cfg.root.toString());
        m.put("dataDrive", driveOf(cfg.dataDir));
        m.put("onSystemDrive", isSystemDrive(cfg.dataDir));
        m.put("howToMove", """
            换盘不用改代码：编辑 config/agenthub.yaml 的 paths.runtime-dir / paths.data-dir / paths.logs-dir
            （worktree.dir 同理），相对路径按运行根解析，也可以直接写绝对路径如 E:/ah data/runtime-data。
            然后停服 → 把原目录整个搬到新位置 → 起服 → 跑 deploy\\bin\\doctor.bat 复核。
            脚本（start/stop/status/doctor）读的是同一份 paths.*，不会再各说各话。""");
        return m;
    }

    /**
     * 往清单里加一个用途。key 带的是配置文件里那一项的名字（paths.data-dir 等），
     * 界面上「现在落在哪」和「该怎么改」因此能对上同一行。
     * 路径不存在时 exists=false 且 bytes、files 都记 0——这个 0 是「没有这个东西」，
     * 跟「空目录」（exists=true、bytes=0、files=0）必须靠 exists 分开读，别只看字节数下结论。
     * 盘容量问的是它所在那块盘：目录还没建也答得出来（见 {@link #space}），换盘第一步正是要有这个数。
     */
    private static void add(List<Item> items, String label, String purpose, String key, Path p) {
        boolean exists = Files.exists(p);
        long[] sf = exists ? measure(p) : new long[]{0, 0};
        items.add(new Item(label, purpose, key, p.toString(), exists, sf[0], (int) sf[1],
            truncatedFlag(p, sf), driveOf(p), freeOf(p), totalOf(p)));
    }

    /** 遍历上限的命中情况：文件数顶到 MAX_FILES 就算「没数完」。 */
    private static boolean truncatedFlag(Path p, long[] sf) { return Files.isDirectory(p) && sf[1] >= MAX_FILES; }

    /**
     * 目录（或单文件）占用：返回 {字节数, 文件数}。
     * 帮助页的存储体检与「删除预演」共用这一处——两处的数对不上，用户就再也不会信其中一个。
     * 遍历带文件数与时间双上限：宁可标「不完整」也不把请求线程卡在盘上。
     */
    public static long[] measure(Path p) {
        long bytes = 0;
        long files = 0;
        if (!Files.exists(p)) return new long[]{0, 0};
        if (!Files.isDirectory(p)) {
            try { return new long[]{Files.size(p), 1}; } catch (Exception e) { return new long[]{0, 0}; }
        }
        long deadline = System.currentTimeMillis() + MAX_MILLIS;
        try (var s = Files.walk(p)) {
            var it = s.filter(Files::isRegularFile).iterator();
            while (it.hasNext() && files < MAX_FILES && System.currentTimeMillis() < deadline) {
                try { bytes += Files.size(it.next()); files++; } catch (Exception ignore) { files++; }
            }
        } catch (Exception ignore) { }
        return new long[]{bytes, files};
    }

    /** 这块盘符（E:\\ / C:\\）；拿不到就给空串，界面上会显示「未知」而不是猜。 */
    static String driveOf(Path p) {
        try {
            Path abs = p.toAbsolutePath().normalize();
            Path root = abs.getRoot();
            return root == null ? "" : root.toString();
        } catch (Exception e) { return ""; }
    }

    /**
     * 是否落在系统盘（report 里的 onSystemDrive）：拿路径的盘符和 SystemDrive 环境变量比前缀。
     * 拿不到盘符、或这台机器根本没有 SystemDrive（非 Windows 就是这情况）时也回 **false**——
     * 那是「判不出来」，读的人不许把它当成「确认不在 C 盘」——这一格只有一个布尔，本来就分不出这两种。
     */
    private static boolean isSystemDrive(Path p) {
        String d = driveOf(p);
        String sys = System.getenv("SystemDrive");
        if (d.isEmpty() || sys == null) return false;
        return d.toUpperCase().startsWith(sys.toUpperCase());
    }

    private static long freeOf(Path p) { return space(p, true); }
    private static long totalOf(Path p) { return space(p, false); }

    /**
     * 磁盘余量走 java.io.File（对「目录还不存在」也答得出所在盘的数据），
     * FileStore 在未创建的子目录上会抛异常——而换盘第一步恰恰就是目标目录还没建。
     */
    private static long space(Path p, boolean free) {
        try {
            Path probe = p.toAbsolutePath().normalize();
            while (probe != null && !Files.exists(probe)) probe = probe.getParent();
            if (probe == null) probe = Path.of(System.getProperty("user.dir", "."));
            File f = probe.toFile();
            return free ? f.getUsableSpace() : f.getTotalSpace();
        } catch (Exception e) { return -1; }
    }

    /** 字节数的人话：界面与手册用同一句写法。 */
    public static String human(long b) {
        if (b < 0) return "未知";
        if (b < 1024) return b + " B";
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = b;
        int i = -1;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format("%.1f %s", v, u[i]);
    }

    /** 保留给单元测试/以后需要 FileStore 名时的口径（现在没用到就先不暴露）。 */
    static String fileStoreOf(Path p) {
        try {
            FileStore fs = Files.getFileStore(p.toAbsolutePath().normalize());
            return fs.name() + (fs.toString().isEmpty() ? "" : "（" + fs + "）");
        } catch (Exception e) { return "未知"; }
    }
}
