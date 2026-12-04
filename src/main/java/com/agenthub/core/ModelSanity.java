package com.agenthub.core;

import java.util.List;
import java.util.Locale;

/**
 * 网关回包体检：请求体里的 model 可以是组名（如 free-fast），网关在组内任选一家，
 * 所以"这次到底是谁在答"只有响应里那个 model 字段才知道——而免费组里混着**内容安全分类器**。
 * 实测 t-27695b19：指令「介绍一下unifiedvisit-instruct这个项目」被落到
 * nvidia/nemotron-3.5-content-safety:free 上，整条回复只有 "User Safety: safe"，
 * 平台却按 succeeded 把这句标签写进了会话——这就是用户报的"智障回答"。
 *
 * 判定只认两条硬证据：响应里的模型名命中非对话特征串；正文短得不成句且是分类器口吻的标签。
 * 命中即失败（不静默换模型——指定了传不出去就报错是这平台的铁律），处置建议见 Errors.MODEL_NOT_CHAT。
 */
public final class ModelSanity {
    private ModelSanity() {}

    /**
     * 一次"这轮到底是谁在答"的体检结论。
     * {@code why}＝null 就是通过，非 null 是给用户的中文理由（同时决定错误分类走哪条）；
     * {@code model} 取<b>响应里报回来的模型名</b>，不是我们请求时传的那个——两者不一致正是这功能要抓的事。
     * 判据只有两条硬证据：模型名命中 config 的 {@code gateway.not-chat-markers} 里任一条，
     * 或正文不超过 80 字且整行是分类标签口吻（{@code LABEL_SHAPE}）。除此之外一律算通过——
     * 平台不凭"答得不好"判失败，误杀一次用户就少信一次体检。
     */
    public record Verdict(String model, String why) {
        public boolean ok() { return why == null; }
        public static Verdict pass(String model) { return new Verdict(model, null); }
    }

    /** 分类器答题的口吻：一行标签，如 "User Safety: safe"、"Category: violence"。 */
    private static final java.util.regex.Pattern LABEL_SHAPE =
        java.util.regex.Pattern.compile("(?i)^[\\w \\u4e00-\\u9fa5]{0,24}(safety|category|label|severity|class)\\s*[:：]\\s*\\S{1,24}\\s*[。.!?]?\\s*$");

    /**
     * 单独问"这一行文字像不像分类器标签"——会话历史清洗用得上：
     * 已经写进库里的旧答案（体检功能上线之前那几条）得能标出来别再喂给下一轮。
     */
    public static boolean looksLikeLabel(String text) {
        String t = text == null ? "" : text.trim();
        return !t.isEmpty() && t.length() <= 80 && LABEL_SHAPE.matcher(t).matches();
    }

    /**
     * @param respModel 响应里回的实际模型名（空串＝网关没给，只按正文判）
     * @param text      拼出来的完整回复
     * @param markers   非对话特征串（config 的 gateway.not-chat-markers）
     */
    public static Verdict check(String respModel, String text, List<String> markers) {
        String m = respModel == null ? "" : respModel.toLowerCase(Locale.ROOT);
        if (!m.isEmpty() && markers != null) {
            for (String k : markers) {
                String key = k == null ? "" : k.trim().toLowerCase(Locale.ROOT);
                if (!key.isEmpty() && m.contains(key)) {
                    return new Verdict(respModel, "模型名命中非对话特征「" + key + "」");
                }
            }
        }
        String t = text == null ? "" : text.trim();
        if (!t.isEmpty() && t.length() <= 80 && LABEL_SHAPE.matcher(t).matches()) {
            return new Verdict(respModel, "回复是一行分类标签（「" + t + "」），不是回答");
        }
        return Verdict.pass(respModel);
    }
}
