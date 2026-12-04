package com.agenthub.adapter;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * ACP 通道的「静默预算」两档：基础档按平台配置，工具档按对端自己声明的 timeout。
 *
 * <p>为什么要有第二档：ACP 的 shell 工具只在**完成时**回一帧，跑一个七分钟的命令，这七分钟里
 * stdout 一个字节都没有。平台只看字节，于是把「在等子进程」和「真卡死」判成同一件事——
 * 实测 s-2067c3d8 的 t-2e187c8a：工具帧里明明写着 {@code rawInput.timeout=420000}（它自己打算跑 7 分钟），
 * 平台仍在第 300 秒按静默收口，比它自己的时限早了 120 秒，已经跑出来的正文只剩「部分结果」。
 *
 * <p>口径三条：① 只认工具帧里的 {@code timeout}，读不懂就当它没说，绝不替它猜一个数；
 * ② 两档取**更晚**的那一档——对端给的时长只能放宽、不能收紧平台的看门狗；
 * ③ 越界的自报值（&lt;=0 或超过 {@link #MAX_DECLARED_MS}）一律不当真，免得一个跑飞的对端
 * 用一个大数字把看门狗永久关掉；那种情况该由 max-runtime-seconds 收口。
 */
public final class AcpToolBudget {

    /** 自报值超过 6 小时就不当真：这不是「它在干活」，是「它在报一个平台没法兜底的天文数字」。 */
    public static final long MAX_DECLARED_MS = 6L * 3600 * 1000;

    private AcpToolBudget() { }

    /**
     * 从工具帧的 {@code rawInput} 里读它声明的超时（毫秒）；没有/读不懂/越界一律返回 0＝它没说。
     * 只认 {@code timeout} 这一个键：各家字段名不一样，换名字去认等于猜（比如把 {@code timeout_ms}
     * 里的秒当毫秒）。数字与纯数字串都收；带单位的串（"7m"）不收。
     *
     * <p>秒/毫秒的口径判不出来：opencode 这里是毫秒（420000＝7 分钟）。判错方向也是安全的——
     * 若对端其实按秒给（如 420），读成 420ms 只会让这一档不起作用，退回基础档；
     * 反过来真按毫秒给的大数字，由 {@link #MAX_DECLARED_MS} 兜住。
     */
    public static long declaredMs(JsonNode rawInput) {
        if (rawInput == null || !rawInput.isObject()) return 0;
        JsonNode t = rawInput.get("timeout");
        if (t == null || t.isNull()) return 0;
        long v;
        if (t.isIntegralNumber()) {
            v = t.asLong();
        } else if (t.isTextual() && t.asText().matches("\\d{1,10}")) {
            v = Long.parseLong(t.asText());
        } else {
            return 0;
        }
        return (v <= 0 || v > MAX_DECLARED_MS) ? 0 : v;
    }

    /**
     * 这一轮允许连续沉默多少毫秒：基础档 {@code idleSec} 与「工具自报时长＋宽限」取更晚的那一档。
     * 宽限是留给对端「自己的 timeout 到点、把超时报成工具结果」的那几秒到一分钟，
     * 没有它的话平台会在对端正要开口的那一刻先把它掐掉。
     */
    public static long silenceBudgetMs(int idleSec, long declaredMs, int graceSec) {
        long base = Math.max(0, idleSec) * 1000L;
        if (declaredMs <= 0 || declaredMs > MAX_DECLARED_MS) return base;
        long withTool = declaredMs + Math.max(0, graceSec) * 1000L;
        return Math.max(base, withTool);
    }

    /** 两档里哪一档说了算；界面与日志要能看出是「平台等久了」还是「对端自己说要这么久」。 */
    public static boolean toolTierWins(int idleSec, long declaredMs, int graceSec) {
        return declaredMs > 0 && declaredMs <= MAX_DECLARED_MS
            && declaredMs + Math.max(0, graceSec) * 1000L > Math.max(0, idleSec) * 1000L;
    }

    /** 秒级的展示数（向上取整：420500 毫秒要说 421 秒，不能说 420 秒而让账面差一截）。 */
    public static long ceilSec(long ms) {
        return ms <= 0 ? 0 : (ms + 999) / 1000;
    }

    /**
     * 超时那一刻的账：算给看的人看——基础档多少、有没有工具在跑、它自报多久、最后用的是哪一档。
     * 没有工具在跑时也明说「当时没有在跑的工具调用」，省得看的人去 frames.jsonl 里翻半天。
     */
    public static String explain(int idleSec, String toolLabel, long declaredMs, int graceSec) {
        String base = "基础档 " + idleSec + " 秒（acp.idle-timeout-seconds）";
        if (declaredMs <= 0) {
            return "当时没有正在跑的工具调用自报时长，按" + base + "判定。";
        }
        String who = (toolLabel == null || toolLabel.isBlank()) ? "当时正在跑的那个工具" : "当时正在跑的工具「" + toolLabel + "」";
        String tool = who + "自报 timeout=" + ceilSec(declaredMs) + " 秒＋宽限 " + Math.max(0, graceSec)
            + " 秒＝" + ceilSec(declaredMs + Math.max(0, graceSec) * 1000L) + " 秒";
        if (toolTierWins(idleSec, declaredMs, graceSec)) {
            return tool + "，静默预算取两档里更晚的这一档，仍被跑穿。";
        }
        return tool + "，但没有超过" + base + "，静默预算仍按基础档算。";
    }

    /** 一句话的工具名字：ACP 的 title 常常是整条命令，日志与文案里只留第一行并截断。 */
    public static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replace("\r", " ").replace("\n", " ").trim();
        return t.length() <= 80 ? t : t.substring(0, 80) + "…";
    }
}
