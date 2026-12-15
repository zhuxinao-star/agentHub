package com.agenthub.orchest;

import com.agenthub.adapter.WebTools;
import com.agenthub.cfg.Config;
import com.agenthub.cfg.SkillManager;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * 第四批的纯逻辑/本地校验（不依赖实时网关与公网）：
 * 1) 任务级点名技能名单标准化；
 * 2) SkillManager.pinnedForTask：点名全文注入、停用/未知的说明、超预算截断；
 * 3) WebTools 的安全默认与 SSRF 拒绝（关闭时不发请求、坏地址在连接前就拦）。
 * 用法同 AgentBatch3Test：java -cp "target/classes;target/test-classes;<cp>" com.agenthub.orchest.AgentBatch4Test
 */
public final class AgentBatch4Test {
    private static int pass, fail;

    private static void eq(Object want, Object got, String name) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; } else { fail++; System.out.println("FAIL " + name + "\n  want=" + want + "\n  got =" + got); }
    }

    private static void yes(boolean cond, String name) { eq(true, cond, name); }

    private static void has(String text, String needle, String name) {
        boolean ok = text != null && text.contains(needle);
        if (ok) { pass++; } else { fail++; System.out.println("FAIL " + name + "\n  missing=" + needle + "\n  text=" + text); }
    }

    private static void no(String text, String needle, String name) {
        boolean ok = text == null || !text.contains(needle);
        if (ok) { pass++; } else { fail++; System.out.println("FAIL " + name + "\n  unexpected=" + needle + "\n  text=" + text); }
    }

    private static String block(WebTools.Result r) { return r == null ? "" : String.valueOf(r.text()); }

    public static void main(String[] args) throws Exception {
        normalizeSkills();
        Path dir = Files.createTempDirectory("ah-batch4-probe-");
        try {
            Files.createDirectories(dir.resolve("config"));
            for (String f : List.of("agenthub.yaml", "agents.yaml", "routes.yaml", "providers.yaml")) {
                Files.writeString(dir.resolve("config").resolve(f), "");
            }
            Config cfg = Config.load(dir);
            pinnedSkills(cfg);
            webSafety(cfg);
        } finally {
            try { deleteTree(dir); } catch (Exception ignore) { }
        }
        System.out.println("AgentBatch4Test " + (fail == 0 ? "OK" : "FAILED") + ": " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void normalizeSkills() {
        eq(List.of(), TaskService.normalizeSkills(null), "skills null -> empty");
        eq(List.of(), TaskService.normalizeSkills(List.of()), "skills empty stays empty");
        eq(List.of("a", "b"), TaskService.normalizeSkills(Arrays.asList(" a ", "a", "", null, "b")),
            "skills strip/dedup/keep order");
        eq(List.of("中文技能"), TaskService.normalizeSkills(List.of("中文技能")), "skills keep unicode");
    }

    private static void pinnedSkills(Config cfg) {
        var none = SkillManager.pinnedForTask(cfg, List.of(), 5000);
        eq("none", none.state(), "pinned empty -> none");
        no(none.block(), "点名技能全文", "pinned empty has no block");

        var saved = SkillManager.save(cfg, "", "probe-skill", "探针技能", "正文：必须按步骤 A 做。", true, "global", List.of());
        yes(!saved.containsKey("error"), "skill save ok: " + saved);
        var hit = SkillManager.pinnedForTask(cfg, List.of("probe-skill"), 5000);
        eq("injected", hit.state(), "pinned named skill injected");
        eq(1, hit.count(), "pinned count is injected skills");
        has(hit.block(), "【点名技能全文】", "pinned block header");
        has(hit.block(), "必须按步骤 A 做", "pinned block carries SKILL.md body");
        has(hit.block(), "probe-skill", "pinned block names the skill");

        var miss = SkillManager.pinnedForTask(cfg, List.of("no-such-skill"), 5000);
        eq("missing", miss.state(), "pinned unknown -> missing");
        has(miss.block(), "技能库里没有这个名字", "pinned unknown explains why");

        SkillManager.setEnabled(cfg, "probe-skill", false);
        var off = SkillManager.pinnedForTask(cfg, List.of("probe-skill"), 5000);
        eq("missing", off.state(), "pinned disabled -> missing");
        has(off.block(), "已停用", "pinned disabled explains why");
        SkillManager.setEnabled(cfg, "probe-skill", true);

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 400; i++) big.append("第").append(i).append("行：这一条很长，用来撞预算。\n");
        SkillManager.save(cfg, "probe-skill", "probe-skill", "探针技能", big.toString(), true, "global", List.of());
        var cut = SkillManager.pinnedForTask(cfg, List.of("probe-skill"), 600);
        eq("truncated", cut.state(), "pinned over budget -> truncated");
        yes(cut.truncated(), "pinned truncated flag");
        has(cut.block(), "截断", "pinned truncated footnote");
        yes(cut.block().length() <= 600, "pinned block within 600 chars, len=" + cut.block().length());
    }

    private static void webSafety(Config cfg) throws Exception {
        cfg.webFetchEnabled = false;
        cfg.webTimeoutSec = 2;
        var off = WebTools.fetch(cfg, "https://example.com/", "probe");
        yes(!off.ok(), "web fetch disabled -> not ok");
        has(block(off), "WebFetch 未启用", "web fetch disabled says why");
        yes(WebTools.validateUrl("https://93.184.216.34/") != null, "validateUrl accepts a public IP literal");

        cfg.webFetchEnabled = true;
        for (String bad : List.of("http://127.0.0.1/", "http://localhost/", "http://10.0.0.8/",
            "http://169.254.169.254/latest/meta-data/", "http://[::1]/", "http://[2001:db8::1]/")) {
            boolean rejected = false;
            String why = "";
            try { WebTools.validateUrl(bad); } catch (Exception e) { rejected = true; why = String.valueOf(e.getMessage()); }
            yes(rejected, "validateUrl rejects " + bad + " (" + why + ")");
        }
        var fence = WebTools.fetch(cfg, "http://127.0.0.1:1/", "probe");
        yes(!fence.ok(), "web fetch does not connect to loopback");
        has(block(fence), "禁止访问", "web fetch explains loopback rejection");
        var scheme = WebTools.fetch(cfg, "file:///C:/Windows/win.ini", "probe");
        yes(!scheme.ok(), "web fetch rejects file scheme");
        has(block(scheme), "只允许 http/https", "web fetch explains scheme rejection");

        cfg.webSearchEnabled = false;
        var sOff = WebTools.search(cfg, "probe", 3, "probe");
        yes(!sOff.ok(), "web search disabled -> not ok");
        has(block(sOff), "WebSearch 未启用", "web search disabled says why");

        cfg.webSearchEnabled = true;
        cfg.webSearchProvider = "";
        var sNoProvider = WebTools.search(cfg, "probe", 3, "probe");
        yes(!sNoProvider.ok(), "web search without provider -> not ok");
        has(block(sNoProvider), "provider 没配", "web search without provider says why");

        cfg.webSearchProvider = "tavily";
        cfg.webSearchBaseUrl = "";
        var sNoBase = WebTools.search(cfg, "probe", 3, "probe");
        yes(!sNoBase.ok(), "web search without base-url -> not ok");
        has(block(sNoBase), "base-url 没配", "web search without base-url says why");
        no(block(sNoBase), "http", "web search never fabricates a request URL");

        yes(WebTools.isPublicAddress(InetAddress.getByName("8.8.8.8")), "8.8.8.8 is public");
        yes(!WebTools.isPublicAddress(InetAddress.getByName("10.1.2.3")), "10/8 is not public");
        yes(!WebTools.isPublicAddress(InetAddress.getByName("192.168.1.1")), "192.168/16 is not public");
        yes(!WebTools.isPublicAddress(InetAddress.getByName("100.64.0.1")), "CGNAT is not public");
        yes(!WebTools.isPublicAddress(InetAddress.getByName("::1")), "::1 is not public");
        yes(!WebTools.isPublicAddress(InetAddress.getByName("2001:db8::1")), "2001:db8 is not public");
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignore) { }
            });
        }
    }
}
