package com.agenthub.cfg;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Stream;

/**
 * 平台级技能库（第六十二批）：把「方法论」登记成一份份 {@code SKILL.md}，跟具体用哪家 Agent 无关。
 *
 * <p>定位与 MCP 分开：MCP（{@link McpManager}）是<b>工具层</b>——给各家 CLI 的配置文件里下发 mcpServers，
 * agent 由此多出真工具；技能是<b>方法论层</b>——纯提示词注入实现，天然 agent 无关：
 * <ul>
 * <li>下发任务时只带「目录」（名字 + 一句话描述 + SKILL.md 路径，预算 skills.max-chars 单独设限），
 *     不带全文——几十个技能全文注入会把用户真正的问题挤没（渐进披露，与 Claude Code 的 SKILL.md 同思路）；</li>
 * <li>agent 判定某条技能用得上，就用读文件工具去读 SKILL.md 全文。读的路径在工作区之外，
 *     所以 skills 根目录并入「附加可读目录」同一条链路：ACP 通道由平台文件桥放行
 *     （AcpAdapter.extraReadDirs），CLI 通道随 {@code --add-dir} 参数带上（TaskService.extraDirsForTask）；</li>
 * <li>没有读文件工具的通道（纯网关执行器）目录照样带，但目录里写明「读不了就明说，别凭描述编」。</li>
 * </ul>
 *
 * <p>存放双轨（与 MCP 登记同一口径——正文必然是目录树里的真文件，要被 agent 读）：
 * <ul>
 * <li>正文：{@code runtime/data/skills/<名字>/SKILL.md}，头部带 front-matter（name/description）；</li>
 * <li>登记：{@code config/skills.yaml}——enabled / scope（global 或绑定某些工作区）/ updatedAt。
 *     描述只在 front-matter 里，登记表不存第二份（两处各一份迟早对不上）。</li>
 * </ul>
 *
 * <p>scope 的过滤在目录层构建时做：global 档每条任务都带；workspace 档只在任务的
 * 工作目录命中绑定名单时才带（目录路径两边都过 {@link com.agenthub.core.PathKey} 归一再比，
 * 手输正斜杠/带结尾分隔符不会读成「没绑」）。
 */
public final class SkillManager {
    private static final Logger log = LoggerFactory.getLogger(SkillManager.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String REG_FILE = "config/skills.yaml";

    private SkillManager() { }

    /** 目录层的产物，口径与 {@link com.agenthub.orchest.SessionService.GlobalMem} 一致。 */
    public record Catalog(String state, String stateText, String reason,
                          int count, int chars, int injected, boolean truncated, String block) {}

    /** skills 根目录（agent 读 SKILL.md 的放行范围就是它）。 */
    public static Path skillsRoot(Config cfg) { return cfg.dataDir.resolve("skills"); }

    /** 有没有启用中的技能（AcpAdapter 的文件桥与 TaskService 的 --add-dir 都按这个决定放不放行）。 */
    public static boolean hasEnabled(Config cfg) {
        for (Map<String, Object> s : list(cfg)) {
            if (Boolean.TRUE.equals(s.get("enabled"))) return true;
        }
        return false;
    }

    /** 放行给 agent 的 skills 根目录（绝对路径）；没有启用中的技能＝null，不占预算也不发通知。 */
    public static String readRootForAgent(Config cfg) {
        Path root = skillsRoot(cfg);
        return hasEnabled(cfg) && Files.isDirectory(root)
            ? root.toAbsolutePath().normalize().toString() : null;
    }

    // ---- 登记：config/skills.yaml ----

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loadReg(Config cfg) {
        Path f = cfg.root.resolve(REG_FILE);
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map)) return new ArrayList<>();
            Object list = ((Map<String, Object>) o).get("skills");
            if (!(list instanceof List<?> l)) return new ArrayList<>();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> m)) continue;
                Map<String, Object> one = new LinkedHashMap<>();
                for (Map.Entry<?, ?> en : m.entrySet()) one.put(String.valueOf(en.getKey()), en.getValue());
                one.put("name", String.valueOf(m.get("name") == null ? "" : m.get("name")).strip());
                Object en = m.get("enabled");
                one.put("enabled", en == null || Boolean.parseBoolean(String.valueOf(en)));
                String scope = String.valueOf(m.get("scope") == null ? "" : m.get("scope")).strip();
                one.put("scope", scope.equals("workspace") ? "workspace" : "global");
                List<String> ws = new ArrayList<>();
                if (m.get("workspaces") instanceof List<?> wl) {
                    for (Object w : wl) {
                        String t = String.valueOf(w).strip();
                        if (!t.isEmpty() && !t.equals("null")) ws.add(t);
                    }
                }
                one.put("workspaces", ws);
                one.put("updatedAt", String.valueOf(m.get("updatedAt") == null ? "" : m.get("updatedAt")));
                out.add(one);
            }
            return out;
        } catch (Exception e) {
            log.warn("技能登记 {} 解析失败（当作空表）: {}", f, e.toString());
            return new ArrayList<>();
        }
    }

    private static void saveReg(Config cfg, List<Map<String, Object>> reg) throws IOException {
        Path f = cfg.root.resolve(REG_FILE);
        if (Files.isRegularFile(f)) {
            Path bak = cfg.dataDir.resolve("skills");
            Files.createDirectories(bak);
            Files.copy(f, bak.resolve("skills-" + LocalDateTime.now().format(STAMP) + ".yaml"),
                StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(f.getParent());
        DumperOptions opt = new DumperOptions();
        opt.setPrettyFlow(true);
        opt.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        String head = "# 技能库登记（第六十二批）：enabled/scope/workspaces 在这里；描述只存各技能自己的 SKILL.md front-matter。\n"
            + "# scope=global 每条任务都带；scope=workspace 只在任务的工作目录命中 workspaces 名单时带。\n"
            + "# 正文在 runtime/data/skills/<名字>/SKILL.md，手改后刷新「技能库」页即可看到。\n";
        String body = new Yaml(opt).dump(Map.of("skills", reg));
        atomicWrite(f, head + body);
    }

    private static Map<String, Object> regOf(List<Map<String, Object>> reg, String name) {
        for (Map<String, Object> r : reg) {
            if (name.equals(r.get("name"))) return r;
        }
        return null;
    }

    // ---- 正文：runtime/data/skills/<名字>/SKILL.md ----

    /** front-matter 与正文切开：{@code [frontYaml 或 null, body]}。没有 front-matter 时原样返回。 */
    public static String[] splitFront(String raw) {
        if (raw == null) return new String[]{null, ""};
        List<String> lines = new ArrayList<>(List.of(raw.replace("\r\n", "\n").split("\n", -1)));
        if (lines.isEmpty() || !lines.get(0).strip().equals("---")) return new String[]{null, raw};
        for (int i = 1; i < lines.size(); i++) {
            if (!lines.get(i).strip().equals("---")) continue;
            String front = String.join("\n", lines.subList(1, i));
            String body = String.join("\n", lines.subList(i + 1, lines.size()));
            return new String[]{front, body};
        }
        return new String[]{null, raw};
    }

    @SuppressWarnings("unchecked")
    private static String frontValue(String front, String key) {
        if (front == null || front.isBlank()) return "";
        try {
            Object o = new Yaml().load(front);
            if (!(o instanceof Map)) return "";
            String v = String.valueOf(((Map<String, Object>) o).get(key));
            return v.equals("null") ? "" : v.strip();
        } catch (Exception e) {
            return "";
        }
    }

    /** front-matter 里两个常用字段的外部读法（导入预览用，controller 不用自己拆 yaml）。 */
    public static String frontDescription(String front) { return frontValue(front, "description"); }
    public static String frontName(String front) { return frontValue(front, "name"); }

    /** 写一份 SKILL.md：front-matter（name/description）+ 正文，临时文件原子替换。 */
    private static void writeSkillFile(Config cfg, String name, String description, String body) throws IOException {
        Path f = skillsRoot(cfg).resolve(name).resolve("SKILL.md");
        Files.createDirectories(f.getParent());
        DumperOptions opt = new DumperOptions();
        opt.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        Map<String, Object> fm = new LinkedHashMap<>();
        fm.put("name", name);
        fm.put("description", description == null ? "" : description);
        atomicWrite(f, "---\n" + new Yaml(opt).dump(fm) + "---\n" + (body == null ? "" : body));
    }

    /** 描述的兜底：front-matter 没写时从正文第一行非空文字推（掐掉开头的 #），目录层不至于只剩个名字。 */
    private static String deriveDescription(String body) {
        if (body == null) return "";
        for (String line : body.replace("\r\n", "\n").split("\n")) {
            String t = line.strip();
            if (t.isEmpty()) continue;
            t = t.replaceFirst("^#+\\s*", "").strip();
            return t.length() > 100 ? t.substring(0, 100) + "…" : t;
        }
        return "";
    }

    /** 全部技能（磁盘上有的 + 登记表里残留的），按名字排。界面列表与目录层共用这一份。 */
    public static List<Map<String, Object>> list(Config cfg) {
        List<Map<String, Object>> reg = loadReg(cfg);
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        // 先收磁盘上的真文件（正文必然在目录树里）
        Path root = skillsRoot(cfg);
        if (Files.isDirectory(root)) {
            try (Stream<Path> dirs = Files.list(root)) {
                for (Path d : (Iterable<Path>) dirs.sorted().toList()) {
                    if (!Files.isDirectory(d)) continue;
                    Path f = d.resolve("SKILL.md");
                    if (!Files.isRegularFile(f)) continue;
                    String name = d.getFileName().toString();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", name);
                    m.put("path", f.toAbsolutePath().normalize().toString());
                    m.put("hasFile", true);
                    try {
                        String[] fb = splitFront(Files.readString(f, StandardCharsets.UTF_8));
                        m.put("description", frontValue(fb[0], "description"));
                        m.put("chars", fb[1] == null ? 0 : fb[1].length());
                    } catch (Exception e) {
                        m.put("description", "");
                        m.put("chars", 0);
                        m.put("error", "SKILL.md 读不出来：" + e.getMessage());
                    }
                    byName.put(name, m);
                }
            } catch (Exception e) {
                log.warn("技能目录 {} 扫描失败: {}", root, e.toString());
            }
        }
        // 登记表里还有、磁盘上没了的（目录被手删）也列出来，标 hasFile=false——别让登记变成看不见的幽灵
        for (Map<String, Object> r : reg) {
            String name = String.valueOf(r.get("name"));
            if (byName.containsKey(name)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("path", skillsRoot(cfg).resolve(name).resolve("SKILL.md").toAbsolutePath().normalize().toString());
            m.put("hasFile", false);
            m.put("description", "");
            m.put("chars", 0);
            m.put("error", "登记还在，SKILL.md 文件没了（目录被手删？重新保存一次即可）");
            byName.put(name, m);
        }
        // 并上登记表的 enabled/scope/workspaces/updatedAt
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> en : byName.entrySet()) {
            Map<String, Object> m = en.getValue();
            Map<String, Object> r = regOf(reg, en.getKey());
            m.put("enabled", r == null || Boolean.TRUE.equals(r.get("enabled")));
            m.put("scope", r == null ? "global" : r.get("scope"));
            m.put("workspaces", r == null ? List.of() : r.get("workspaces"));
            m.put("updatedAt", r == null ? "" : r.get("updatedAt"));
            out.add(m);
        }
        return out;
    }

    /** 读单条（编辑框用）：正文剥掉 front-matter 后的原样，描述从 front-matter 来。 */
    public static Map<String, Object> readBody(Config cfg, String name) throws IOException {
        Path f = skillsRoot(cfg).resolve(name).resolve("SKILL.md");
        if (!Files.isRegularFile(f)) return Map.of("error", "这份技能的 SKILL.md 不存在：" + f);
        String[] fb = splitFront(Files.readString(f, StandardCharsets.UTF_8));
        Map<String, Object> r = regOf(loadReg(cfg), name);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("name", name);
        m.put("description", frontValue(fb[0], "description"));
        m.put("content", fb[1] == null ? "" : fb[1]);
        m.put("enabled", r == null || Boolean.TRUE.equals(r.get("enabled")));
        m.put("scope", r == null ? "global" : r.get("scope"));
        m.put("workspaces", r == null ? List.of() : r.get("workspaces"));
        m.put("updatedAt", r == null ? "" : r.get("updatedAt"));
        return m;
    }

    /**
     * 新建/更新（oldName 给了＝改名，目录整体挪走）。content 里若自带 front-matter（从别的工具
     * 原样粘进来很常见），剥掉并把它的 description 当兜底——绝不把 front-matter 嵌进 front-matter。
     */
    public static Map<String, Object> save(Config cfg, String oldName, String name, String description,
                                           String content, boolean enabled, String scope,
                                           List<String> workspaces) {
        String bad = nameProblem(name);
        if (bad != null) return Map.of("error", bad);
        String n = name.strip();
        String[] fb = splitFront(content == null ? "" : content);
        String desc = description == null || description.isBlank() ? frontValue(fb[0], "description") : description.strip();
        String body = fb[1] == null ? "" : fb[1];
        if (desc.isBlank()) desc = deriveDescription(body);
        String sc = "workspace".equals(scope) ? "workspace" : "global";
        List<String> ws = new ArrayList<>();
        if (workspaces != null) {
            for (String w : workspaces) {
                String t = w == null ? "" : w.strip();
                if (!t.isEmpty()) ws.add(t);
            }
        }
        if (sc.equals("workspace") && ws.isEmpty()) {
            return Map.of("error", "scope 选了「绑定工作区」，但工作区名单是空的——至少填一个路径，或改回「全局」");
        }
        List<Map<String, Object>> reg = loadReg(cfg);
        // 改名：目录整体挪（旧登记一并换成新名字）
        if (oldName != null && !oldName.isBlank() && !oldName.strip().equals(n)) {
            Path from = skillsRoot(cfg).resolve(oldName.strip());
            if (Files.isDirectory(from)) {
                try {
                    Files.createDirectories(skillsRoot(cfg));
                    Files.move(from, skillsRoot(cfg).resolve(n), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    return Map.of("error", "改名挪目录失败：" + e.getMessage());
                }
            }
            Map<String, Object> r = regOf(reg, oldName.strip());
            if (r != null) r.put("name", n);
        } else {
            Map<String, Object> r = regOf(reg, n);
            if (r == null) {
                Path d = skillsRoot(cfg).resolve(n);
                if (Files.isDirectory(d)) return Map.of("error", "同名技能已在磁盘上：" + d + "（列表里刷新看看，或换个名字）");
            }
        }
        Map<String, Object> entry = regOf(reg, n);
        if (entry == null) {
            entry = new LinkedHashMap<>();
            entry.put("name", n);
            reg.add(entry);
        }
        entry.put("enabled", enabled);
        entry.put("scope", sc);
        entry.put("workspaces", ws);
        entry.put("updatedAt", LocalDateTime.now().format(TS));
        try {
            writeSkillFile(cfg, n, desc, body);
            saveReg(cfg, reg);
        } catch (IOException e) {
            return Map.of("error", "技能写不进去：" + e.getMessage());
        }
        log.info("技能登记 {}（{}字，scope={}，绑定 {} 个工作区，enabled={}）", n,
            body == null ? 0 : body.length(), sc, ws.size(), enabled);
        return Map.of("ok", true);
    }

    public static Map<String, Object> setEnabled(Config cfg, String name, boolean enabled) {
        List<Map<String, Object>> reg = loadReg(cfg);
        Map<String, Object> r = regOf(reg, name);
        if (r == null) {
            Path f = skillsRoot(cfg).resolve(name).resolve("SKILL.md");
            if (!Files.isRegularFile(f)) return Map.of("error", "没有这份技能：" + name);
            r = new LinkedHashMap<>();
            r.put("name", name);
            r.put("scope", "global");
            r.put("workspaces", List.of());
            reg.add(r);
        }
        r.put("enabled", enabled);
        r.put("updatedAt", LocalDateTime.now().format(TS));
        try { saveReg(cfg, reg); }
        catch (IOException e) { return Map.of("error", "登记写不回去：" + e.getMessage()); }
        log.info("技能 {} → {}", name, enabled ? "启用" : "停用");
        return Map.of("ok", true);
    }

    /** 删除：目录树整棵清掉 + 登记行删掉。文件删不动时如实报（不假装删成功）。 */
    public static Map<String, Object> remove(Config cfg, String name) {
        Path dir = skillsRoot(cfg).resolve(name);
        if (Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                return Map.of("error", "目录删不动（有文件被占用？）：" + e.getMessage());
            }
        }
        List<Map<String, Object>> reg = loadReg(cfg);
        boolean gone = reg.removeIf(r -> name.equals(r.get("name")));
        try { saveReg(cfg, reg); }
        catch (IOException e) { return Map.of("error", "登记写不回去：" + e.getMessage()); }
        log.info("技能 {} 已删除（登记行 {}）", name, gone ? "一并删掉" : "本来就没有");
        return Map.of("ok", true);
    }

    /**
     * 从一个现成目录整棵安装（第六十六批，技能市场的落库动作）：SKILL.md 必须有，附属文件
     * （脚本、参考资料）一并复制——技能不只有正文一份 markdown，只搬 SKILL.md 会把 agent
     * 按说明要去读的那些附件弄丢。登记进 skills.yaml，描述从 front-matter 顺出来（没有就从
     * 正文第一行推）。同名已存在时默认拒绝（overwrite=true 才整棵替换），安装与手写技能不
     * 互踩。复制成功但登记写失败时如实报错——磁盘上是真技能、登记表里没有，界面刷新就能看见。
     */
    public static Map<String, Object> installFromDir(Config cfg, Path srcDir, String name, boolean enabled,
                                                     String scope, List<String> workspaces, boolean overwrite) {
        String bad = nameProblem(name);
        if (bad != null) return Map.of("error", bad);
        String n = name.strip();
        if (!Files.isRegularFile(srcDir.resolve("SKILL.md")))
            return Map.of("error", "源目录里没有 SKILL.md：" + srcDir);
        Path target = skillsRoot(cfg).resolve(n);
        if (Files.isDirectory(target) && !overwrite)
            return Map.of("error", "同名技能已在技能库里：" + n + "（先删掉旧的，或换个名字装）");
        try {
            if (Files.isDirectory(target)) {
                try (Stream<Path> walk = Files.walk(target)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                }
            }
            Files.createDirectories(skillsRoot(cfg));
            try (Stream<Path> walk = Files.walk(srcDir)) {
                for (Path p : walk.filter(f -> !f.equals(srcDir)).toList()) {
                    Path dst = target.resolve(srcDir.relativize(p).toString());
                    if (Files.isDirectory(p)) Files.createDirectories(dst);
                    else { Files.createDirectories(dst.getParent()); Files.copy(p, dst, StandardCopyOption.REPLACE_EXISTING); }
                }
            }
        } catch (IOException e) {
            return Map.of("error", "复制技能目录失败：" + e.getMessage());
        }
        String desc = "";
        try {
            String[] fb = splitFront(Files.readString(target.resolve("SKILL.md"), StandardCharsets.UTF_8));
            desc = frontValue(fb[0], "description");
            if (desc.isBlank()) desc = deriveDescription(fb[1]);
        } catch (IOException ignore) { /* 描述拿不到不影响安装 */ }
        List<Map<String, Object>> reg = loadReg(cfg);
        Map<String, Object> entry = regOf(reg, n);
        if (entry == null) {
            entry = new LinkedHashMap<>();
            entry.put("name", n);
            reg.add(entry);
        }
        entry.put("enabled", enabled);
        List<String> ws = new ArrayList<>();
        if (workspaces != null) for (String w : workspaces) if (w != null && !w.isBlank()) ws.add(w.strip());
        entry.put("scope", "workspace".equals(scope) && !ws.isEmpty() ? "workspace" : "global");
        entry.put("workspaces", ws);
        entry.put("updatedAt", LocalDateTime.now().format(TS));
        try { saveReg(cfg, reg); }
        catch (IOException e) { return Map.of("error", "复制好了但登记写不回去：" + e.getMessage()); }
        log.info("技能 {} 从 {} 安装（{}，描述 {} 字）", n, srcDir, enabled ? "启用" : "停用", desc.length());
        // 可变 Map：调用方（SkillMarket.install）还要往里补 path 等字段，Map.of 会当场炸
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", n);
        out.put("description", desc);
        return out;
    }

    private static String nameProblem(String name) {
        if (name == null || name.isBlank()) return "名字不能为空";
        String t = name.strip();
        if (t.length() > 60) return "名字太长（60 封顶）";
        if (!t.matches("[A-Za-z0-9_\\-.\\u4e00-\\u9fa5]+")) return "名字只认字母/数字/_-.和中文（它同时是 skills 目录下的文件夹名）";
        return null;
    }

    // ---- 目录层：下发任务时注入的那一段 ----

    /**
     * 目录层构建。预算只卡技能行（正文之外平台加的标题行/规则行不算进去，与全局记忆同口径）。
     * 超预算按名单顺序装到装不下为止，截掉几条写明——绝不静默丢。
     * workspace 档按任务工作目录过滤：两边都过 PathKey 归一再比；任务没绑目录＝只算 global 档。
     */
    public static Catalog catalogFor(Config cfg, String workspacePath) {
        List<Map<String, Object>> all = list(cfg);
        String ws = workspacePath == null || workspacePath.isBlank()
            ? "" : com.agenthub.core.PathKey.of(workspacePath, cfg.root);
        List<Map<String, Object>> picked = new ArrayList<>();
        for (Map<String, Object> s : all) {
            if (!Boolean.TRUE.equals(s.get("enabled"))) continue;
            if ("workspace".equals(s.get("scope"))) {
                boolean hit = false;
                if (!ws.isEmpty() && s.get("workspaces") instanceof List<?> wl) {
                    for (Object w : wl) {
                        String t = String.valueOf(w).strip();
                        if (t.isEmpty()) continue;
                        try {
                            if (com.agenthub.core.PathKey.of(t, cfg.root).equals(ws)) { hit = true; break; }
                        } catch (Exception ignore) { /* 绑定的路径写法坏了就当没绑 */ }
                    }
                }
                if (!hit) continue;
            }
            picked.add(s);
        }
        int cap = cfg.skillsMaxChars;
        if (picked.isEmpty()) {
            return new Catalog("none", "没有可带的", all.isEmpty()
                ? "技能库还是空的（「技能库」页新建或从文件导入，登记后每条任务都带这份目录）"
                : "有技能登记但这条任务一条都不适用（全停用，或绑定的目录不匹配本次工作目录）",
                0, 0, 0, false, "");
        }
        StringBuilder body = new StringBuilder();
        int used = 0, skipped = 0;
        for (Map<String, Object> s : picked) {
            String line = "• " + s.get("name")
                + (String.valueOf(s.get("description")).isBlank() ? "" : " — " + s.get("description"))
                + "\n  全文：" + s.get("path") + "\n";
            if (used + line.length() > cap && body.length() > 0) { skipped++; continue; }
            body.append(line);
            used += line.length();
        }
        String block = "【可用技能目录】（平台「技能库」登记的技能，跟用哪家 Agent 无关；这次带 "
            + (picked.size() - skipped) + " 条）\n"
            + body
            + (skipped > 0 ? "（另有 " + skipped + " 条没带：目录预算 " + cap + " 字已满）\n" : "")
            + "规则：如果你判断上面某条技能适用于本次任务，先用读文件工具把它的 SKILL.md 全文读出来再动手，"
            + "不要只凭目录里的一行描述就开做；这条通道要是没有读文件的工具，就明说读不了，"
            + "不要凭目录描述编造技能内容。\n\n";
        boolean cut = skipped > 0;
        return new Catalog(cut ? "truncated" : "injected", cut ? "已截断" : "已注入",
            cut ? "启用的技能超过 skills.max-chars 预算，装得下的才带" : "启用的技能全部带上",
            picked.size(), body.length(), body.length(), cut, block);
    }

    // ---- 点名技能全文注入（第四批）----

    /** 点名技能的注入结果；block 为空串表示没有可注入内容（未知/停用/缺失都会在 block 里写明）。 */
    public record Pinned(String state, String stateText, String reason,
                         int requested, int count, int chars, int injected, boolean truncated,
                         String block, List<Map<String, Object>> items) {
        public static Pinned none() {
            return new Pinned("none", "未点名", "本次任务没有点名技能", 0, 0, 0, 0, false, "", List.of());
        }
    }

    /**
     * 按任务点名技能：把被点名且启用着的 SKILL.md 正文（剥 front-matter）按点名顺序全文拼进 block。
     * 预算 skills.pinned-max-chars；超预算截断、未知/停用/缺文件/读失败都写进正文与 items，不静默丢。
     * 原有自动技能目录（catalogFor）不受影响：那是目录层，这里是用户本次明确要求「必须按它做」的全文层。
     */
    public static Pinned pinnedForTask(Config cfg, List<String> names, int budget) {
        List<String> wanted = new ArrayList<>();
        if (names != null) for (String n : names) {
            String t = n == null ? "" : n.strip();
            if (!t.isEmpty() && !wanted.contains(t)) wanted.add(t);
        }
        if (wanted.isEmpty()) return Pinned.none();
        int cap = Math.max(500, budget <= 0 ? cfg.skillsPinnedMaxChars : budget);
        String header = "【点名技能全文】（用户点名要求本次任务必须遵守下面这几条技能，正文如下；"
            + "原有可用技能目录仍然有效）\n";
        int contentCap = Math.max(100, cap - header.length() - 200);
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> m : list(cfg)) byName.put(String.valueOf(m.get("name")), m);
        StringBuilder body = new StringBuilder();
        StringBuilder notes = new StringBuilder();
        List<Map<String, Object>> items = new ArrayList<>();
        int used = 0, injectedCount = 0;
        boolean truncated = false;
        for (String name : wanted) {
            Map<String, Object> info = byName.get(name);
            String skip = null;
            String text = null;
            String state = "missing";
            if (info == null) {
                skip = "- 点名技能「" + name + "」：技能库里没有这个名字，未注入\n";
            } else if (!Boolean.TRUE.equals(info.get("enabled"))) {
                skip = "- 点名技能「" + name + "」：已停用，未注入（到「技能库」页启用后再发）\n";
                state = "disabled";
            } else if (!Boolean.TRUE.equals(info.get("hasFile"))) {
                skip = "- 点名技能「" + name + "」：登记还在但 SKILL.md 文件不存在，未注入\n";
                state = "no_file";
            } else {
                try {
                    String raw = Files.readString(java.nio.file.Path.of(String.valueOf(info.get("path"))), StandardCharsets.UTF_8);
                    String[] fb = splitFront(raw);
                    text = fb[1] == null ? raw : fb[1];
                    if (text.isBlank()) {
                        skip = "- 点名技能「" + name + "」：SKILL.md 正文是空的，未注入\n";
                        state = "empty";
                    }
                } catch (Exception e) {
                    skip = "- 点名技能「" + name + "」：SKILL.md 读不出来（" + e.getMessage() + "），未注入\n";
                    state = "error";
                }
            }
            if (skip != null) {
                notes.append(skip);
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("name", name); it.put("state", state); it.put("chars", 0); it.put("injected", 0);
                items.add(it);
                continue;
            }
            String head = "### 技能：" + name + "\n";
            int remain = contentCap - used - head.length() - 2;
            if (remain <= 80) {
                truncated = true;
                notes.append("- 点名技能「").append(name).append("」：预算不足，未注入全文\n");
                Map<String, Object> it = new LinkedHashMap<>();
                it.put("name", name); it.put("state", "budget_skipped"); it.put("chars", text.length()); it.put("injected", 0);
                items.add(it);
                continue;
            }
            String piece = text;
            boolean cut = false;
            if (piece.length() > remain) {
                piece = piece.substring(0, remain) + "\n…[技能「" + name + "」正文超预算已截断]";
                truncated = true;
                cut = true;
            }
            body.append(head).append(piece).append("\n");
            used += head.length() + piece.length() + 2;
            injectedCount++;
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("name", name);
            it.put("state", cut ? "truncated" : "injected");
            it.put("chars", text.length());
            it.put("injected", piece.length());
            items.add(it);
        }
        if (injectedCount == 0) {
            String onlyNotes = header + notes;
            return new Pinned("missing", "没有可注入的点名技能",
                "点名的 " + wanted.size() + " 条技能都不可用（未知/停用/缺失/超预算），详见正文说明",
                wanted.size(), 0, 0, 0, false, onlyNotes, items);
        }
        String block = header + body + (notes.length() > 0 ? notes.toString() : "")
            + (truncated ? "（点名技能注入已按 skills.pinned-max-chars=" + cap + " 截断/跳过，详见上面说明）\n" : "");
        String state = truncated ? "truncated" : "injected";
        String stateText = truncated ? "已截断" : "已注入全文";
        String reason = truncated ? "点名技能超过预算 " + cap + " 字，超出的部分已截断或跳过"
            : "点名的 " + injectedCount + " 条技能全文已注入";
        return new Pinned(state, stateText, reason, wanted.size(), injectedCount,
            body.length(), used, truncated, block, items);
    }

    /** 唯一临时文件 + 原子替换（与 McpManager 同一口径）。 */
    private static void atomicWrite(Path f, String content) throws IOException {
        Files.createDirectories(f.getParent());
        Path tmp = Files.createTempFile(f.getParent(), "." + f.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }
}
