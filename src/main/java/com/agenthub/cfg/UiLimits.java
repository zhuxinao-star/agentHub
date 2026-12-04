package com.agenthub.cfg;

/**
 * 界面这条路上的两个体积上限：由 config/agenthub.yaml 的 {@code ui.*} 灌进来（见 {@link Config}）。
 *
 * <p>为什么做成一处而不是各留各的常量：打开文件（FsBrowser）、搜正文／看定义（FsSearch）、
 * 全文两栏对比（PatchView）、写盘前留底（LocalSnap）、git 取新文件正文（Git）这五条路读的是<b>同一份文件</b>。
 * 以前各写一个数，就会出现「搜索读不到、界面打不开、留底说太大」三套互相矛盾的口径，
 * 用户想放宽只能改代码重编译。现在改一处 yaml、重启一次，四条路口径一起动。
 *
 * <p>{@code 0} 是一个明确的值，不是「没配」：<b>不限体积</b>。界面念这句话时念「不限」，
 * 绝不念成「上限 0 KB」。「没配」走的是另一条路——Config 用默认值填，不会留 null 在这里。
 *
 * <p>volatile：改完 yaml 后 reload 换的是整个引用可见性，读方要么拿到旧的一对数、要么拿到新的一对，
 * 不会读到「上限换了但行数还是老的」那种半份配置。
 */
public final class UiLimits {

    private UiLimits() {}

    /** 一次读给界面的正文上限（字节）。默认 32 MB：够装下一份攒了很多年的存储过程包体；0＝不限。 */
    public static volatile long readMaxBytes = 32L * 1024 * 1024;
    /** 全文对比一栏重建的上限行数。0＝不限（超过就退回「只列改动块」那份完整的）。 */
    public static volatile int fullDiffMaxLines = 0;

    /** Config 加载/重载时灌进来。负数按 0（＝不限）处理，不让一个笔误变成「什么都读不到」。 */
    public static void set(long readMaxBytes, int fullDiffMaxLines) {
        UiLimits.readMaxBytes = Math.max(0, readMaxBytes);
        UiLimits.fullDiffMaxLines = Math.max(0, fullDiffMaxLines);
    }

    /** 这个体积超没超读取上限。0＝不限，永远答「没超」。 */
    public static boolean overRead(long size) {
        return readMaxBytes > 0 && size > readMaxBytes;
    }

    /** 这么多行超没超全文对比上限。0＝不限，永远答「没超」。 */
    public static boolean overDiff(long lines) {
        return fullDiffMaxLines > 0 && lines > fullDiffMaxLines;
    }

    /** 念给界面的那句话说的是此刻真正生效的数，不是代码里抄来的数。 */
    public static String readMaxLabel() {
        return readMaxBytes <= 0 ? "不限" : (readMaxBytes / 1024) + " KB";
    }

    public static String diffMaxLabel() {
        return fullDiffMaxLines <= 0 ? "不限" : fullDiffMaxLines + " 行";
    }
}
