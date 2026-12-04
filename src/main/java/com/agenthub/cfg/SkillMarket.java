package com.agenthub.cfg;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Stream;

/**
 * 技能市场（第六十六批）：把 GitHub 上现成的技能仓库接进平台技能库——浏览、勾选、安装。
 *
 * <p>为什么形态定为「GitHub 仓库」：查证过用户举例的两家——WorkBuddy（腾讯）的技能市场是
 * 产品内功能，没有公开开放 API，接不了；DSH（DeepSeek Harness）生态的技能集市
 * （ds-skillmarket 等）本质是把 GitHub 上符合规范（含 SKILL.md）的技能仓库聚合成目录，
 * 安装就是把技能文件夹落进本地技能目录。两家共同的下层形态就是「一个托管在 Git 仓库里、
 * 含 SKILL.md 的文件夹」——平台直接对接这个形态，谁的仓库都能装，包括 WorkBuddy 公开的
 * 技能仓库（只是它的市场列表拉不到）。
 *
 * <p>三件套（与集成中心同一套哲学——静态名单打底、用户自己扩充、在线数据只做锦上添花）：
 * <ul>
 * <li><b>内置精选名单</b>：打进 jar 的静态名单（{@link #BUILTIN}），每个带一句它是干什么的；</li>
 * <li><b>自定义仓库</b>：用户粘 GitHub 仓库地址自己加，登记在 config/skills-market.yaml；</li>
 * <li><b>在线目录刷新</b>：向 GitHub API 问每家仓库的星标/描述/最近推送，缓存到
 *     runtime/data/skills-market/meta.json——问不成退化回静态名单（不报错中断，meta 里
 *     一条 error 说明）。</li>
 * </ul>
 *
 * <p>安装两步走：先 {@link #browse} git 浅克隆整个仓库（--depth 1，缓存到
 * runtime/data/skills-market/repos/&lt;owner&gt;__&lt;repo&gt;，附属文件全都在），扫描出所有含
 * SKILL.md 的目录；用户勾选后 {@link #install} 把选中的目录整棵复制进 runtime/data/skills/
 * 并登记（{@link SkillManager#installFromDir}）。平台只复制文件，<b>不执行</b>仓库里的任何
 * 脚本——装进来的东西跟手写技能同一待遇：纯文本方法论 + agent 自己按需读的附件。
 */
public final class SkillMarket {
    private static final Logger log = LoggerFactory.getLogger(SkillMarket.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String REG_FILE = "config/skills-market.yaml";
    private static final int SCAN_CAP = 300;        // 一个仓库最多扫出多少条技能（防怪物仓库刷屏）
    private static final int READ_CAP = 512 * 1024; // 单份 SKILL.md 读取上限

    /**
     * 内置精选名单（核对日期 2026-12-04，来源 GitHub）：只收「仓库真实存在、技能形态规范
     * （目录里有 SKILL.md）」的。想接别的自己粘仓库地址加——名单只是起点，不是围墙。
     */
    private static final List<Map<String, String>> BUILTIN = List.of(
        Map.of("repo", "anthropics/skills",
               "note", "Anthropic 官方技能合集：docx/xlsx/pptx/pdf 文档处理、artifacts 构建等"),
        Map.of("repo", "obra/superpowers",
               "note", "社区最有名的技能合集：头脑风暴、计划落地、调试纪律、TDD 等工程方法论"),
        Map.of("repo", "superdesigndev/superdesign-skill",
               "note", "前端设计技能：把 AI 生成的「 slop UI」修成能上线的 tasteful 界面"));

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();

    private static final class Holder { static final SkillMarket ME = new SkillMarket(); }
    private static SkillMarket me() { return Holder.ME; }

    private SkillMarket() { }

    // ---- 仓库登记：内置名单 + config/skills-market.yaml ----

    /** 仓库地址统一成 {@code owner/repo}；只认 GitHub（在线元数据与浅克隆都按它的口径写死）。 */
    static String normalizeRepo(String raw) {
        String t = raw == null ? "" : raw.strip();
        if (t.isEmpty()) return null;
        if (t.endsWith(".git")) t = t.substring(0, t.length() - 4);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        var m = java.util.regex.Pattern
            .compile("^https?://(www\\.)?github\\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)$")
            .matcher(t);
        if (m.matches()) t = m.group(2) + "/" + m.group(3);
        if (!t.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) return null;
        return t;
    }

    private static List<String> userRepos(Config cfg) {
        Path f = cfg.root.resolve(REG_FILE);
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map)) return new ArrayList<>();
            if (!(((Map<?, ?>) o).get("repos") instanceof List<?> l)) return new ArrayList<>();
            List<String> out = new ArrayList<>();
            for (Object x : l) {
                String t = String.valueOf(x).strip();
                if (!t.isEmpty() && !t.equals("null")) out.add(t);
            }
            return out;
        } catch (Exception e) {
            log.warn("技能市场登记 {} 解析失败（当作空表）: {}", f, e.toString());
            return new ArrayList<>();
        }
    }

    private static void saveUserRepos(Config cfg, List<String> repos) throws IOException {
        Path f = cfg.root.resolve(REG_FILE);
        Files.createDirectories(f.getParent());
        DumperOptions opt = new DumperOptions();
        opt.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        String head = "# 技能市场的自定义仓库名单（第六十六批）：一行一个 owner/repo。\n"
            + "# 内置精选名单打进 jar 里（SkillMarket.BUILTIN），这里只放用户自己加的；克隆缓存与元数据在 runtime/data/skills-market/。\n";
        Files.writeString(f, head + new Yaml(opt).dump(Map.of("repos", repos)), StandardCharsets.UTF_8);
    }

    /** 市场页的整张名单：内置 + 自定义，附上缓存的在线元数据（没有就空着，界面照常显示）。 */
    public static Map<String, Object> catalog(Config cfg) {
        Map<String, Object> meta = loadMeta(cfg);
        List<Map<String, Object>> repos = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, String> b : BUILTIN) {
            seen.add(b.get("repo"));
            repos.add(repoRow(cfg, b.get("repo"), b.get("note"), true, meta));
        }
        for (String r : userRepos(cfg)) {
            if (!seen.add(r)) continue; // 用户加的跟内置重复：内置已带说明，跳过
            repos.add(repoRow(cfg, r, "（自定义仓库）", false, meta));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("repos", repos);
        out.put("fetchedAt", meta.get("fetchedAt"));
        out.put("cacheDir", marketDir(cfg).toString());
        return out;
    }

    private static Map<String, Object> repoRow(Config cfg, String repo, String note, boolean builtin,
                                               Map<String, Object> meta) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("repo", repo);
        row.put("note", note);
        row.put("builtin", builtin);
        row.put("url", "https://github.com/" + repo);
        row.put("cloned", Files.isDirectory(repoDir(cfg, repo).resolve(".git")));
        if (meta.get("repos") instanceof Map<?, ?> byRepo && byRepo.get(repo) instanceof Map<?, ?> m) {
            Map<String, Object> one = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : m.entrySet()) one.put(String.valueOf(en.getKey()), en.getValue());
            row.put("meta", one);
        }
        return row;
    }

    public static Map<String, Object> addRepo(Config cfg, String raw) {
        String repo = normalizeRepo(raw);
        if (repo == null) return Map.of("error",
            "仓库地址认不出来：要 GitHub 的 owner/repo 或完整 https://github.com/... 地址（市场目前只对接 GitHub）");
        List<String> repos = userRepos(cfg);
        for (Map<String, String> b : BUILTIN) if (b.get("repo").equals(repo))
            return Map.of("error", repo + " 已经在内置名单里了，不用再加");
        if (repos.contains(repo)) return Map.of("error", repo + " 已经加过了");
        repos.add(repo);
        try { saveUserRepos(cfg, repos); }
        catch (IOException e) { return Map.of("error", "登记写不进去：" + e.getMessage()); }
        log.info("技能市场添加仓库 {}", repo);
        return Map.of("ok", true, "repo", repo);
    }

    public static Map<String, Object> removeRepo(Config cfg, String raw) {
        String repo = normalizeRepo(raw);
        if (repo == null) return Map.of("error", "仓库地址认不出来：" + raw);
        List<String> repos = userRepos(cfg);
        if (!repos.remove(repo)) return Map.of("error", repo + " 不在自定义名单里（内置名单的不能删）");
        try { saveUserRepos(cfg, repos); }
        catch (IOException e) { return Map.of("error", "登记写不回去：" + e.getMessage()); }
        Path clone = repoDir(cfg, repo);
        if (Files.isDirectory(clone)) {
            try (Stream<Path> walk = Files.walk(clone)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            } catch (IOException e) {
                log.warn("仓库 {} 的克隆缓存删不动（留着不影响）: {}", repo, e.toString());
            }
        }
        log.info("技能市场移除仓库 {}", repo);
        return Map.of("ok", true);
    }

    // ---- 在线目录刷新：GitHub API 只问元数据，问不成退化静态名单 ----

    private static Path marketDir(Config cfg) { return cfg.dataDir.resolve("skills-market"); }
    private static Path metaFile(Config cfg) { return marketDir(cfg).resolve("meta.json"); }
    private static Path repoDir(Config cfg, String repo) {
        return marketDir(cfg).resolve("repos").resolve(repo.replace('/', '_'));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadMeta(Config cfg) {
        Path f = metaFile(cfg);
        if (!Files.isRegularFile(f)) return new LinkedHashMap<>();
        try {
            Object o = OM.readValue(Files.readString(f, StandardCharsets.UTF_8), Map.class);
            return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static void saveMeta(Config cfg, Map<String, Object> meta) {
        try {
            Files.createDirectories(metaFile(cfg).getParent());
            Files.writeString(metaFile(cfg), OM.writerWithDefaultPrettyPrinter().writeValueAsString(meta),
                StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("市场元数据缓存写不进去（不影响功能）: {}", e.toString());
        }
    }

    /**
     * 逐家问 GitHub API（星标/描述/最近推送）。一家的失败只记在自己名下（meta 里带 error），
     * 绝不中断整轮——「刷新」是锦上添花，不是能不能用的大门。
     */
    public static Map<String, Object> refreshMeta(Config cfg) {
        Set<String> all = new LinkedHashSet<>();
        for (Map<String, String> b : BUILTIN) all.add(b.get("repo"));
        all.addAll(userRepos(cfg));
        Map<String, Object> byRepo = new LinkedHashMap<>();
        for (String repo : all) {
            Map<String, Object> one = ghRepo(cfg, repo);
            byRepo.put(repo, one);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("fetchedAt", LocalDateTime.now().format(TS));
        meta.put("repos", byRepo);
        saveMeta(cfg, meta);
        log.info("技能市场在线目录刷新完成（{} 家仓库）", all.size());
        return catalog(cfg);
    }

    /** 问一家 GitHub API 的结果：成功带 stars/description/pushedAt/defaultBranch，失败只带 error。 */
    private static Map<String, Object> ghRepo(Config cfg, String repo) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + repo))
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "agenthub-skill-market")
                .GET().build();
            HttpResponse<String> resp = me().http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                out.put("error", "GitHub API 回 " + resp.statusCode() + (resp.statusCode() == 403
                    ? "（多半是限流：未登录每小时 60 次，过一会儿再点）" : ""));
                return out;
            }
            Map<?, ?> j = OM.readValue(resp.body(), Map.class);
            out.put("description", String.valueOf(j.get("description")));
            out.put("stars", j.get("stargazers_count"));
            out.put("pushedAt", String.valueOf(j.get("pushed_at")));
            out.put("defaultBranch", String.valueOf(j.get("default_branch")));
        } catch (Exception e) {
            out.put("error", "问 GitHub API 失败：" + e.getMessage());
        }
        return out;
    }

    // ---- 浏览：git 浅克隆 + 扫描含 SKILL.md 的目录 ----

    /** 一条命令跑成什么样：退出码 + stdout + stderr（都截着存，错误提示只看尾部就够了）。 */
    private record Cmd(int exit, String out, String err) {
        boolean ok() { return exit == 0; }
        String tailErr() {
            String t = err == null ? "" : err.strip();
            return t.length() > 600 ? "…" + t.substring(t.length() - 600) : t;
        }
    }

    private static Cmd cmd(List<String> argv, int sec) {
        try {
            // git clone 的进度与报错全走 stderr；两根管道先后读会在大仓库上互相顶满死锁，
            // 合成一路读就都进同一根——错误提示照样能从合并流里捞到
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            Process p = pb.start();
            String merged;
            try (InputStream i = p.getInputStream()) { merged = new String(i.readAllBytes(), StandardCharsets.UTF_8); }
            if (!p.waitFor(sec, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Cmd(-1, "", "超时（" + sec + " 秒没跑完）");
            }
            return new Cmd(p.exitValue(), "", merged);
        } catch (Exception e) {
            return new Cmd(-1, "", e.toString());
        }
    }

    /**
     * 浅克隆（force=true 或没克隆过才动 git，否则直接用缓存）并扫描。克隆是同步的——仓库大
     * 会等一阵，界面按钮上写着「克隆中」。只认 GitHub；平台只克隆不执行，仓库里的脚本进来
     * 也只是待复制的普通文件。
     */
    public static Map<String, Object> browse(Config cfg, String raw, boolean force) {
        String repo = normalizeRepo(raw);
        if (repo == null) return Map.of("error",
            "仓库地址认不出来：要 GitHub 的 owner/repo 或完整 https://github.com/... 地址");
        Path dir = repoDir(cfg, repo);
        if (force && Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            } catch (IOException e) {
                return Map.of("error", "旧克隆删不动（文件被占用？）：" + e.getMessage());
            }
        }
        if (!Files.isDirectory(dir.resolve(".git"))) {
            try {
                // 上一次克隆失败可能留下半截目录：git clone 不进非空目录，先清掉再克隆
                if (Files.isDirectory(dir)) {
                    try (Stream<Path> walk = Files.walk(dir)) {
                        for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                    }
                }
                Files.createDirectories(dir.getParent());
            } catch (IOException e) {
                return Map.of("error", "克隆缓存目录清理/创建失败：" + e.getMessage());
            }
            Cmd c = cmd(List.of("git", "clone", "--depth", "1", "--single-branch",
                "https://github.com/" + repo + ".git", dir.toString()), 240);
            if (!c.ok()) {
                log.warn("技能市场克隆 {} 失败：{}", repo, c.tailErr());
                return Map.of("error", "克隆失败：" + c.tailErr() +
                    (c.exit() == -1 ? "" : "（git 退出码 " + c.exit() + "）"));
            }
            log.info("技能市场克隆 {} 完成", repo);
        }
        List<Map<String, Object>> skills = scan(dir);
        if (skills == null) return Map.of("error", "克隆好了但扫不动目录：" + dir);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("repo", repo);
        out.put("clonedAt", dir.resolve(".git").toAbsolutePath().normalize().toString());
        out.put("skills", skills);
        return out;
    }

    /** 扫描克隆里所有含 SKILL.md 的目录：名字/描述从 front-matter 来，没有就退化。 */
    private static List<Map<String, Object>> scan(Path clone) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(clone)) {
            List<Path> files = walk
                .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals("SKILL.md"))
                .limit(SCAN_CAP)
                .sorted()
                .toList();
            for (Path f : files) {
                Path dir = f.getParent();
                String rel = clone.relativize(dir).toString().replace('\\', '/');
                String raw;
                try { raw = Files.readString(f, StandardCharsets.UTF_8); }
                catch (IOException e) { continue; }
                if (raw.length() > READ_CAP) raw = raw.substring(0, READ_CAP);
                String[] fb = SkillManager.splitFront(raw);
                String name = SkillManager.frontName(fb[0]);
                if (name.isBlank() || !name.matches("[A-Za-z0-9_\\-.\\u4e00-\\u9fa5]+")) name = safeName(dir);
                String desc = SkillManager.frontDescription(fb[0]);
                if (desc.isBlank()) desc = deriveDesc(fb[1]);
                String fileCount = null;
                try (Stream<Path> sub = Files.walk(dir)) { fileCount = String.valueOf(sub.filter(Files::isRegularFile).count()); }
                catch (IOException ignore) { }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("dirName", dir.getFileName().toString());
                m.put("relPath", rel);
                m.put("name", name);
                m.put("description", desc);
                m.put("chars", fb[1] == null ? 0 : fb[1].length());
                m.put("files", fileCount);
                out.add(m);
            }
        } catch (IOException e) {
            return null;
        }
        return out;
    }

    /** 目录名兜底成合法技能名（front-matter 没写 name 时用它；再不行就由 install 侧报错）。 */
    private static String safeName(Path dir) {
        String t = dir.getFileName().toString().strip().replaceAll("[^A-Za-z0-9_\\-.\\u4e00-\\u9fa5]", "-");
        return t.isBlank() ? "-" : t;
    }

    private static String deriveDesc(String body) {
        if (body == null) return "";
        for (String line : body.replace("\r\n", "\n").split("\n")) {
            String t = line.strip();
            if (t.isEmpty()) continue;
            t = t.replaceFirst("^#+\\s*", "").strip();
            return t.length() > 100 ? t.substring(0, 100) + "…" : t;
        }
        return "";
    }

    // ---- 安装：勾选的目录整棵复制进技能库 ----

    /**
     * 勾选安装。relPaths 是 browse 回包里的 relPath（仓库内相对路径，如 {@code skills/brand-guidelines}
     * ——技能不一定躺在仓库根下，按目录名末段找会找丢）；装到技能库里叫什么由该目录 front-matter
     * 的 name 决定，退化目录名（与 browse 展示的名字同一口径）。一条请求封顶 50 条——正常勾选
     * 远到不了，防的是手搓请求把登记表刷爆。
     */
    public static Map<String, Object> install(Config cfg, String raw, List<String> relPaths,
                                              boolean enabled, String scope, List<String> workspaces,
                                              boolean overwrite) {
        String repo = normalizeRepo(raw);
        if (repo == null) return Map.of("error", "仓库地址认不出来：" + raw);
        List<String> names = new ArrayList<>();
        if (relPaths != null) {
            for (String d : relPaths) {
                String t = d == null ? "" : d.strip().replace('\\', '/');
                if (!t.isEmpty() && !names.contains(t)) names.add(t);
            }
        }
        if (names.isEmpty()) return Map.of("error", "一个都没勾，装什么？");
        if (names.size() > 50) return Map.of("error", "一次装 " + names.size() + " 条太多了（50 封顶），分几批来");
        Path clone = repoDir(cfg, repo);
        if (!Files.isDirectory(clone)) return Map.of("error", "这个仓库还没克隆过：先点「浏览技能」");
        List<Map<String, Object>> results = new ArrayList<>();
        int okCount = 0;
        for (String rel : names) {
            Path src = clone.resolve(rel);
            // 防路径逃逸：resolve 后必须还落在克隆目录里（../ 之类当场拒绝）
            if (!src.toAbsolutePath().normalize().startsWith(clone.toAbsolutePath().normalize())) {
                results.add(Map.of("path", rel, "ok", false, "error", "路径不对劲，不在这仓库里"));
                continue;
            }
            if (!Files.isRegularFile(src.resolve("SKILL.md"))) {
                results.add(Map.of("path", rel, "ok", false, "error", "克隆里找不到这个目录（仓库可能更新过，重新浏览一次）"));
                continue;
            }
            // 装到技能库的名字：源目录 front-matter 的 name 优先，退化目录名
            String target = src.getFileName().toString();
            try {
                String rawMd = Files.readString(src.resolve("SKILL.md"), StandardCharsets.UTF_8);
                String[] fb = SkillManager.splitFront(rawMd);
                String fn = SkillManager.frontName(fb[0]);
                if (!fn.isBlank() && fn.matches("[A-Za-z0-9_\\-.\\u4e00-\\u9fa5]+")) target = fn;
            } catch (IOException ignore) { }
            Map<String, Object> r = SkillManager.installFromDir(cfg, src, target, enabled, scope, workspaces, overwrite);
            r.put("path", rel);
            if (r.containsKey("ok")) okCount++;
            results.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", okCount > 0);
        out.put("installed", okCount);
        out.put("results", results);
        return out;
    }
}
