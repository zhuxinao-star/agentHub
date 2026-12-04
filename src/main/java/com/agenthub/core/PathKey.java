package com.agenthub.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 目录路径的唯一写法。
 * 工作区靠 path 认「是不是同一个目录」：界面浏览得到的是反斜杠、手输可能是正斜杠、
 * 还可能带结尾分隔符，不归一就会出现「同目录登记两条」和「用过却排不到最前」。
 */
public final class PathKey {
    private PathKey() {}

    /** 绝对化 + 消掉 . 与 .. + 去掉尾部分隔符；相对路径按 base 解析（base 为空则按当前目录）。 */
    public static String of(String raw, Path base) {
        if (raw == null || raw.isBlank()) return null;
        Path p = Paths.get(raw.trim());
        if (!p.isAbsolute()) p = (base == null ? Paths.get("") : base).resolve(p);
        p = p.toAbsolutePath().normalize();
        String s = p.toString();
        while (s.length() > 3 && (s.endsWith("\\") || s.endsWith("/"))) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static String of(String raw) { return of(raw, null); }

    /**
     * target 是否落在 base 这个目录里（含 base 自己）。Windows 路径大小写不敏感，
     * 分隔符统一按 / 比，所以 {@code D:\a\b} 与 {@code d:/a/b/c} 认得出是同一个位置。
     *
     * <p>审批中心判「这条授权覆盖不覆盖这个文件」、老数据升级判「这个范围是不是在
     * 自己工作目录里」，两处都要这条判定，所以放在这里只写一份。
     */
    public static boolean isUnder(String base, String target) {
        if (base == null || base.isBlank() || target == null || target.isBlank()) return false;
        String a = flat(base), b = flat(target);
        return b.equals(a) || b.startsWith(a.endsWith("/") ? a : a + "/");
    }

    /**
     * 比较用的统一口径：反斜杠换 /、转小写、去掉结尾多余的分隔符。
     * 去尾分隔符那一步留着「长度要大于 3」的下限：{@code /}、{@code C:} 这种短路径
     * 一旦被削成空串，{@link #isUnder} 里空串会让每一个绝对路径都算落在范围内，
     * 等于凭空造出一条盖住整台机器的范围。
     */
    private static String flat(String p) {
        String s = p.replace('\\', '/');
        while (s.length() > 3 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 路径围栏：把目标路径解析到工作目录内，越界就抛异常。
     * ACP 的文件桥与「平台执行器」共用同一套判定——两处各写一份迟早会不一致，
     * 而这里不一致的后果是"某条通道能写到工作目录外面"。
     */
    public static Path inside(String workdir, String target) throws IOException {
        if (target == null || target.isBlank()) throw new IOException("path 为空");
        if (workdir == null || workdir.isBlank()) throw new IOException("任务未指定工作目录，拒绝文件访问");
        Path base = Paths.get(workdir).toAbsolutePath().normalize();
        Path baseReal = base.toRealPath();
        if (!Files.isDirectory(baseReal)) throw new IOException("工作目录不存在或不是目录：" + base);
        Path p = Paths.get(target.trim());
        if (!p.isAbsolute()) p = base.resolve(p.toString());
        p = p.normalize();
        Path resolved = resolveReal(p);
        if (!resolved.startsWith(baseReal)) throw new IOException("越界路径（超出工作目录）: " + p);
        if (hasGitSegment(p) || hasGitSegment(resolved)) throw new IOException("禁止改动 .git 内部文件");
        return resolved;
    }

    /** 目标尚不存在时，从最近的已存在祖先取真实路径，再把后续片段拼回去。 */
    private static Path resolveReal(Path p) throws IOException {
        Path cursor = p;
        Deque<Path> suffix = new ArrayDeque<>();
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            Path parent = cursor.getParent();
            if (parent == null) throw new IOException("路径没有可解析的已存在祖先：" + p);
            suffix.push(cursor.getFileName());
            cursor = parent;
        }
        if (cursor == null) throw new IOException("路径没有可解析的已存在祖先：" + p);
        Path real = cursor.toRealPath();
        while (!suffix.isEmpty()) real = real.resolve(suffix.pop());
        return real.normalize();
    }

    private static boolean hasGitSegment(Path p) {
        for (Path seg : p) if (seg.toString().equalsIgnoreCase(".git")) return true;
        return false;
    }
}
