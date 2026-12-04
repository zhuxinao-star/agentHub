package com.agenthub.workspace;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 项目说明自动注入（06 的 W5）。
 *
 * 各家 CLI 自己都会读规则文件，平台层原先不读，于是同一个目录里出现
 * 「你知道的规矩，模型不知道」——每次都要人手再贴一遍。这里把所选工作目录里的
 * 项目说明（默认 AGENTS.md / CLAUDE.md / qoder.md）按预算前置进发给 Agent 的文字。
 *
 * 三条刻意的设计：
 * 1) 预算是硬上限，且**截断必须可见**：正文里写清"原文多少字符、这次带了前多少、剩下多少没带、全文在哪个路径"，
 *    绝不静默丢内容——静默丢会让模型以为读全了。
 * 2) 状态分得开：关着 / 没选目录 / 目录不存在 / 目录里确实没这些文件 / 真的注入了，
 *    是五种不同的事，界面与事件里各说各的话（"没值"不等于"没配"）。
 * 3) 只认文件名：路径由 {@code project-brief.files} 给的名字在 workdir 顶层拼出来，
 *    配置里带路径分隔符或 {@code ..} 直接在加载阶段拒掉，这里不再做任何拼接以外的解读。
 */
public final class ProjectBrief {
    private ProjectBrief() {}

    /** 单文件超过这个字节数就不读（防一个几 MB 的说明文件把上下文整个吃掉）。 */
    private static final long MAX_FILE_BYTES = 1_048_576L;

    /**
     * 一个文件的处置结果。
     * @param chars   原文字符数（读不出来时＝-1）
     * @param injected 这次真正带进 prompt 的字符数
     * @param note    没带/少带的人话原因（截断说明、超大、读失败）
     */
    public record Hit(String name, String path, long chars, int injected, boolean truncated, String note) {}

    /**
     * @param state off / no-workdir / missing-dir / none / injected
     * @param budget 一次注入的总字符预算（project-brief.max-chars）
     */
    public record Result(String state, String stateText, String reason, List<Hit> hits,
                         int injectedChars, int budget, String block) {}

    /** 组装这次真正要前置的文字；不注入时 {@code block} 为空串。 */
    public static Result build(String workdir, boolean enabled, List<String> names, int maxChars) {
        List<Hit> hits = new ArrayList<>();
        if (!enabled) {
            return new Result("off", "已关闭",
                "注入这一档是关着的（config 的 project-brief.enabled=false，或这条任务点名不注入）"
                    + "——这次不会带任何项目说明；目录里有没有文件都不改变这个结论",
                hits, 0, maxChars, "");
        }
        if (workdir == null || workdir.isBlank()) {
            return new Result("no-workdir", "没选工作区",
                "这条任务没有工作目录，没有地方去找项目说明（这不代表注入是关着的）",
                hits, 0, maxChars, "");
        }
        Path dir = Path.of(workdir);
        if (!Files.isDirectory(dir)) {
            return new Result("missing-dir", "目录不存在",
                "工作目录读不到：" + workdir + "（可能被移动或删掉了）",
                hits, 0, maxChars, "");
        }

        StringBuilder body = new StringBuilder();
        int used = 0;
        for (String name : names) {
            Path f = dir.resolve(name);
            if (!Files.isRegularFile(f)) continue;
            long size = sizeOf(f);
            if (size > MAX_FILE_BYTES) {
                hits.add(new Hit(name, f.toString(), size, 0, false,
                    "文件 " + fmt(size) + " 字节，超过单文件上限 1 MB，没注入（怕把上下文整个挤掉）"));
                continue;
            }
            String text = read(f);
            if (text == null) {
                hits.add(new Hit(name, f.toString(), -1, 0, false, "读取失败，没注入"));
                continue;
            }
            text = text.strip();
            if (text.isEmpty()) {
                hits.add(new Hit(name, f.toString(), 0, 0, false, "文件是空的，没注入"));
                continue;
            }
            int left = maxChars - used;
            if (left <= 0) {
                hits.add(new Hit(name, f.toString(), text.length(), 0, true,
                    "预算已用满（" + maxChars + " 字符），这条整段没注入；全文在 " + f));
                continue;
            }
            boolean cut = text.length() > left;
            String take = cut ? text.substring(0, left) : text;
            used += take.length();
            hits.add(new Hit(name, f.toString(), text.length(), take.length(), cut,
                cut ? "原文 " + text.length() + " 字符，预算只剩 " + left + "，截到 " + take.length()
                    + " 字符；未带部分 " + (text.length() - take.length()) + " 字符，全文在 " + f : "全文注入"));
            body.append("——— ").append(name).append("（").append(f).append("，原文 ")
                .append(text.length()).append(" 字符");
            if (cut) {
                body.append("，本次按预算只带前 ").append(take.length())
                    .append(" 字符，后面 ").append(text.length() - take.length())
                    .append(" 字符没带");
            } else {
                body.append("，全文带入");
            }
            body.append("）———\n").append(take).append("\n\n");
        }

        if (hits.stream().allMatch(h -> h.injected() == 0)) {
            String found = hits.isEmpty() ? "" : "；读到了但都没带：" + hits.stream().map(Hit::name)
                .reduce((a, b) -> a + "、" + b).orElse("");
            return new Result("none", "该目录没有项目说明",
                "在 " + workdir + " 顶层没找到这些文件：" + String.join(" / ", names) + found
                    + "（注意：这不代表注入被关了，是这个目录里确实没有）",
                hits, 0, maxChars, "");
        }
        String block = "【项目说明】（以下是平台从工作目录里自动读出的项目约定，请遵守；"
            + "它们只是规矩，不改变本次任务的权限档与范围）\n" + body + "\n";
        return new Result("injected", "已注入",
            "注入 " + hits.stream().filter(h -> h.injected() > 0).count() + " 个文件、"
                + used + "/" + maxChars + " 字符预算",
            hits, used, maxChars, block);
    }

    /** 时间线上那一行的人话摘要（来源可查：哪个文件、多少字符、有没有截断）。 */
    public static String describe(Result r) {
        StringBuilder sb = new StringBuilder();
        for (Hit h : r.hits()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(h.name()).append(' ');
            if (h.chars() < 0) sb.append("读取失败");
            else if (h.injected() == 0) sb.append("未注入");
            else sb.append(h.injected()).append(" 字符").append(h.truncated() ? "（截断）" : "（全文）");
        }
        return sb.length() == 0 ? r.reason() : sb + " ｜ 预算 " + r.budget() + " ｜ " + r.reason();
    }

    /**
     * 探一下文件的**字节**大小，用来把「大到会吃掉整个上下文」的说明文件挡在外面。
     * 字节数与 {@link Hit#chars()}（字符数）是两个数：中文文件上一个约是另一个的三倍，
     * 拿这里判预算、或拿预算判这里，都会错。
     * 唯一的例外在 build() 的「超过单文件上限」那条分支：那里把本方法的返回值原样填进了 chars 字段，
     * 所以那一条 Hit 的 chars 其实是字节数——按「原文字符数」去汇总会把这一行算歪。
     * 读不到（被并发删掉、没权限）回 **-1** 而不是 0：-1 过不了上面那道「超过 1 MB 不读」的比较，
     * 于是照旧尝试整读，最终成败由 {@link #read} 判——这里不替它提前下结论，更不把「量不出」写成「空文件」。
     */
    private static long sizeOf(Path f) {
        try { return Files.size(f); } catch (IOException e) { return -1; }
    }

    /**
     * 先按 UTF-8 读；不是 UTF-8（Windows 上很常见的 GBK/ANSI）退回本机默认编码，读不出就返回 null 而不是塞乱码。
     * 全局记忆的「从文件导入」走的是同一套读法，不再另写一份编码兜底。
     */
    public static String read(Path f) {
        try {
            byte[] b = Files.readAllBytes(f);
            try {
                return StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(b)).toString();
            } catch (CharacterCodingException e) {
                return new String(b, java.nio.charset.Charset.defaultCharset());
            }
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 把字节数写短给人看：不到 1024 原样输出，否则一律按 K 计——只有一档，不进阶到 M，
     * 所以 1 MB 的上限在这里显示成「1024.0K」。别拿它当格式化通用件（它不带单位换算的余量）。
     * 目前只有一个调用点：「超过单文件上限 1 MB，没注入」那句 note，它不参与任何判定。
     */
    private static String fmt(long n) {
        return n < 1024 ? String.valueOf(n) : String.format("%.1fK", n / 1024.0);
    }
}
