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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MCP 管理的后端（第六十一批）：把第三方 MCP server <b>登记一份</b>，下发到本机多家 AI CLI 的
 * 配置文件里——平台里的 claude-code / qoder-cli / codex-cli / zcode 这些通道本身支持 MCP，
 * 它们干活的工具来自各自的 mcpServers 配置；此前要挨家挨个配，这里做成「一处登记、勾选下发」。
 *
 * <p>目标与本机实测过的形状（2026-11-14）：
 * <ul>
 * <li>claude-code → {@code ~/.claude.json} 顶层 {@code mcpServers}（大文件，只动这一个键）；</li>
 * <li>qoder-cli → {@code ~/.qoder/mcp.json} 顶层 {@code mcpServers}（小文件，可能不存在＝还没配过）；</li>
 * <li>zcode → {@code ~/.zcode/cli/config.json} 的 {@code mcp.servers}（外层键是 mcp 不是 mcpServers）；</li>
 * <li>codex-cli → {@code ~/.codex/config.toml} 的 {@code [mcp_servers.*]}——TOML，本批<b>只读展示不下发</b>
 *     （往既有 TOML 里安全插段需要真正的 TOML 解析器，硬拼文本会造出重复段）。</li>
 * </ul>
 *
 * <p>写入走三道保险（与 Integrations.apply 同一口径）：整份原文先备份进 {@code runtime/data/mcp/}、
 * 只动目标键不碰文件里其它内容、写盘用临时文件原子替换——写一半断电也不会留半份配置。
 * 探测：把登记的命令按参数列表拉起（无 shell 拼接），走一遍 MCP 握手（initialize → tools/list），
 * 报告它到底给得出哪些工具——「配了」和「配得能跑」是两件事。
 */
public final class McpManager {
    private static final Logger log = LoggerFactory.getLogger(McpManager.class);
    private static final ObjectMapper OM = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String REG_FILE = "config/mcp-servers.yaml";
    private static final int PROBE_OUT_LIMIT = 256 * 1024;
    private static final int PROBE_ERR_LIMIT = 64 * 1024;
    private static final String TRUNCATED = "…（已截断）";

    private McpManager() { }

    /** 一条登记。 */
    public static Map<String, Object> entry(String name, String command, List<String> args, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("command", command);
        m.put("args", args == null ? List.of() : args);
        m.put("note", note == null ? "" : note);
        return m;
    }

    /** 带可选启动环境/目录/超时的登记；调用方没给的字段不凭空补。 */
    public static Map<String, Object> entry(String name, String command, List<String> args, String note,
                                            Map<String, Object> env, String cwd, Object timeout) {
        Map<String, Object> m = entry(name, command, args, note);
        if (env != null) m.put("env", env);
        if (cwd != null) m.put("cwd", cwd);
        if (timeout != null) m.put("timeout", timeout);
        return m;
    }

    // ---- 登记存取：config/mcp-servers.yaml ----

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> load(Config cfg) {
        Path f = cfg.root.resolve(REG_FILE);
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try (var in = Files.newInputStream(f)) {
            Object o = new Yaml().load(in);
            if (!(o instanceof Map)) return new ArrayList<>();
            Object list = ((Map<String, Object>) o).get("mcpServers");
            if (!(list instanceof List<?> l)) return new ArrayList<>();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> m)) continue;
                String n = String.valueOf(m.get("name") == null ? "" : m.get("name")).strip();
                String c = String.valueOf(m.get("command") == null ? "" : m.get("command")).strip();
                if (n.isEmpty() || c.isEmpty()) continue;
                List<String> args = new ArrayList<>();
                if (m.get("args") instanceof List<?> al) for (Object a : al) args.add(String.valueOf(a));
                Map<String, Object> one = new LinkedHashMap<>();
                for (Map.Entry<?, ?> en : m.entrySet()) one.put(String.valueOf(en.getKey()), en.getValue());
                one.put("name", n);
                one.put("command", c);
                one.put("args", args);
                one.put("note", String.valueOf(m.get("note") == null ? "" : m.get("note")));
                out.add(one);
            }
            return out;
        } catch (Exception e) {
            log.warn("MCP 登记 {} 解析失败（当作空表）: {}", f, e.toString());
            return new ArrayList<>();
        }
    }

    private static void saveRegistry(Config cfg, List<Map<String, Object>> servers) throws IOException {
        Path f = cfg.root.resolve(REG_FILE);
        if (Files.isRegularFile(f)) {
            Path bak = cfg.dataDir.resolve("mcp");
            Files.createDirectories(bak);
            Files.copy(f, bak.resolve("mcp-servers-" + LocalDateTime.now().format(STAMP) + ".yaml"),
                StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(f.getParent());
        DumperOptions opt = new DumperOptions();
        opt.setPrettyFlow(true);
        opt.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        String head = "# MCP server 登记（第六十一批）：这里登记一份，集成中心/工具箱里勾选下发给各家 CLI 的配置。\n"
            + "# 字段：name=在目标配置里出现的键；command/args=启动命令（按参数列表下发，不走 shell）；note=给人看的。\n"
            + "# 可选 env/cwd/timeout 原样保留并下发；其它扩展字段在登记存取时也保留。\n"
            + "# 下发的目标与本机实测形状见 McpManager 类注释。手改这份文件也可，改完刷新工具箱即可。\n";
        String body = new Yaml(opt).dump(Map.of("mcpServers", servers));
        atomicWrite(f, head + body);
    }

    /** 登记一条（oldName 给了＝改名/改命令的整条替换）。 */
    public static synchronized Map<String, Object> save(Config cfg, String oldName, String name,
                                                         String command, List<String> args, String note) {
        String bad = nameProblem(name);
        if (bad != null) return Map.of("error", bad);
        if (command == null || command.isBlank()) return Map.of("error", "command 不能为空");
        List<Map<String, Object>> list = load(cfg);
        String key = oldName == null || oldName.isBlank() ? name : oldName;
        Map<String, Object> fresh = entry(name.strip(), command.strip(),
            args == null ? List.of() : args, note == null ? "" : note.strip());
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (nameOf(list.get(i)).equals(key)) {
                Map<String, Object> merged = new LinkedHashMap<>(list.get(i));
                merged.putAll(fresh);
                list.set(i, merged);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            for (Map<String, Object> s : list) {
                if (nameOf(s).equals(name.strip())) return Map.of("error", "已有同名登记：" + name);
            }
            list.add(fresh);
        }
        try { saveRegistry(cfg, list); }
        catch (IOException e) { return Map.of("error", "登记写不进去：" + e.getMessage()); }
        log.info("MCP 登记 {}（command={}，{} 个参数）", name, command, args == null ? 0 : args.size());
        return Map.of("ok", true, "servers", list);
    }

    /**
     * 原样登记一条（连接器页用，第七批）：{@code fields} 就是这条的最终内容——同名旧键整体替换，
     * 不保留旧字段（否则页面上把 env 清空、把「允许写」取消，旧值会悄悄活下来）。
     * name/command 照旧校验；args 缺省补空数组；null 值的键不写。
     */
    public static synchronized Map<String, Object> saveRaw(Config cfg, String oldName, Map<String, Object> fields) {
        String name = fields.get("name") == null ? "" : String.valueOf(fields.get("name")).strip();
        String bad = nameProblem(name);
        if (bad != null) return Map.of("error", bad);
        Object c = fields.get("command");
        String command = c == null ? "" : String.valueOf(c).strip();
        if (command.isEmpty()) return Map.of("error", "command 不能为空");
        List<Map<String, Object>> list = load(cfg);
        String key = oldName == null || oldName.isBlank() ? name : oldName.strip();
        Map<String, Object> fresh = new LinkedHashMap<>();
        for (Map.Entry<String, Object> en : fields.entrySet()) {
            if (en.getValue() != null) fresh.put(en.getKey(), en.getValue());
        }
        fresh.put("name", name);
        fresh.put("command", command);
        if (!(fresh.get("args") instanceof List<?>)) fresh.put("args", List.of());
        int found = -1;
        for (int i = 0; i < list.size(); i++) {
            if (nameOf(list.get(i)).equals(key)) { found = i; break; }
        }
        if (found < 0) {
            for (Map<String, Object> s : list) {
                if (nameOf(s).equals(name)) return Map.of("error", "已有同名登记：" + name);
            }
            list.add(fresh);
        } else {
            list.set(found, fresh);
        }
        try { saveRegistry(cfg, list); }
        catch (IOException e) { return Map.of("error", "登记写不进去：" + e.getMessage()); }
        log.info("连接器登记 {}（command={}，{} 个参数）", name, command,
            fresh.get("args") instanceof List<?> l ? l.size() : 0);
        return Map.of("ok", true, "servers", list);
    }

    public static synchronized Map<String, Object> remove(Config cfg, String name) {
        List<Map<String, Object>> list = load(cfg);
        boolean gone = list.removeIf(s -> nameOf(s).equals(name));
        if (!gone) return Map.of("error", "没有这条登记：" + name);
        try { saveRegistry(cfg, list); }
        catch (IOException e) { return Map.of("error", "登记写不回去：" + e.getMessage()); }
        return Map.of("ok", true, "servers", list);
    }

    private static String nameOf(Map<String, Object> s) { return String.valueOf(s.get("name")); }

    private static String nameProblem(String name) {
        if (name == null || name.isBlank()) return "名字不能为空";
        String t = name.strip();
        if (t.length() > 60) return "名字太长（60 封顶）";
        if (!t.matches("[A-Za-z0-9_\\-.\\u4e00-\\u9fa5]+")) return "名字只认字母/数字/_-./中文（它是目标配置里的键）";
        return null;
    }

    /**
     * JSON 导入（第六十一批补，用户点单「像图二那样贴 JSON 配置」）：认三种形状——
     * ① {@code {"mcpServers": {name: {command, args}}}}（各家 CLI 配置文件的原样格式，直接整段粘进来）；
     * ② {@code {name: {command, args}}}（没包 mcpServers 的裸 Map）；
     * ③ {@code [{name, command, args, note}]}（本平台登记文件的数组格式）。
     * 逐条校验、按名字登记（已存在＝更新），一条坏不拦其余——逐条给结果。
     */
    public static Map<String, Object> importJson(Config cfg, String json) {
        if (json == null || json.isBlank()) return Map.of("error", "JSON 不能为空");
        Object root;
        try { root = OM.readValue(json, Object.class); }
        catch (Exception e) { return Map.of("error", "JSON 解析不动：" + e.getMessage()); }
        List<Map<String, Object>> items = new ArrayList<>();   // {name, command, argsJson, note, fields}
        List<String> errors = new ArrayList<>();
        if (root instanceof Map<?, ?> m && m.get("mcpServers") instanceof Map<?, ?> ms) {
            collectMap(ms, items, errors);
        } else if (root instanceof List<?> l) {
            for (Object x : l) {
                if (!(x instanceof Map<?, ?> e)) { errors.add("数组里的非对象条目跳过"); continue; }
                addEntry(items, errors, String.valueOf(e.get("name") == null ? "" : e.get("name")),
                    String.valueOf(e.get("command") == null ? "" : e.get("command")),
                    e.get("args"), String.valueOf(e.get("note") == null ? "" : e.get("note")), e);
            }
        } else if (root instanceof Map<?, ?> m) {
            collectMap(m, items, errors);
        } else {
            return Map.of("error", "认不出形状——要 mcpServers 包着的 Map、裸 Map 或数组");
        }
        List<Map<String, Object>> list = load(cfg);
        List<String> added = new ArrayList<>();
        for (Map<String, Object> it : items) {
            String itemName = String.valueOf(it.get("name"));
            String bad = nameProblem(itemName);
            if (bad != null) { errors.add(itemName + "：" + bad); continue; }
            List<String> args = new ArrayList<>();
            try {
                Object a = OM.readValue(String.valueOf(it.get("argsJson")), List.class);
                if (a instanceof List<?> l) for (Object x : l) args.add(String.valueOf(x));
            } catch (Exception e) { errors.add(itemName + "：args 不是数组"); continue; }
            int found = -1;
            for (int i = 0; i < list.size(); i++) {
                if (nameOf(list.get(i)).equals(itemName)) { found = i; break; }
            }
            Map<String, Object> fresh = found < 0 ? new LinkedHashMap<>() : new LinkedHashMap<>(list.get(found));
            if (it.get("fields") instanceof Map<?, ?> fields) {
                for (Map.Entry<?, ?> en : fields.entrySet()) fresh.put(String.valueOf(en.getKey()), en.getValue());
            }
            fresh.put("name", itemName);
            fresh.put("command", String.valueOf(it.get("command")));
            fresh.put("args", args);
            fresh.put("note", String.valueOf(it.get("note")));
            if (found < 0) list.add(fresh); else list.set(found, fresh);
            added.add(itemName + (found < 0 ? "（新增）" : "（更新）"));
        }
        try { if (!added.isEmpty()) saveRegistry(cfg, list); }
        catch (IOException e) { return Map.of("error", "登记写不进去：" + e.getMessage()); }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("added", added);
        out.put("errors", errors);
        out.put("servers", list);
        return out;
    }

    /** 形状①②的 Map 逐条：name→{command, args}。没有 command 的条目记错误跳过。 */
    private static void collectMap(Map<?, ?> ms, List<Map<String, Object>> items, List<String> errors) {
        for (Map.Entry<?, ?> en : ms.entrySet()) {
            String name = String.valueOf(en.getKey());
            if (!(en.getValue() instanceof Map<?, ?> v)) { errors.add(name + "：值不是对象"); continue; }
            addEntry(items, errors, name,
                String.valueOf(v.get("command") == null ? "" : v.get("command")),
                v.get("args"), v.get("note") == null ? "" : String.valueOf(v.get("note")), v);
        }
    }

    private static void addEntry(List<Map<String, Object>> items, List<String> errors,
                                 String name, String command, Object args, String note, Map<?, ?> fields) {
        if (name.isBlank() || name.equals("null")) { errors.add("有条目没名字，跳过"); return; }
        if (command == null || command.isBlank()) { errors.add(name + "：没有 command，跳过"); return; }
        String argsJson = "[]";
        try { argsJson = OM.writeValueAsString(args == null ? List.of() : args); }
        catch (Exception ignored) { }
        Map<String, Object> it = new LinkedHashMap<>();
        it.put("name", name.strip());
        it.put("command", command.strip());
        it.put("argsJson", argsJson);
        it.put("note", note == null ? "" : note);
        it.put("fields", fields);
        items.add(it);
    }

    // ---- 下发目标 ----

    /** 一个下发目标：id、给人看的标签、配置文件路径、支不支持、现存哪些。 */
    private record Target(String id, String label, Path file, boolean supported, String mapKey) { }

    private static List<Target> targets(Config cfg) {
        String home = System.getProperty("user.home");
        List<Target> out = new ArrayList<>();
        out.add(new Target("claude-code", "Claude Code", Path.of(home, ".claude.json"), true, "mcpServers"));
        out.add(new Target("qoder-cli", "Qoder CLI", Path.of(home, ".qoder", "mcp.json"), true, "mcpServers"));
        out.add(new Target("zcode", "ZCode", Path.of(home, ".zcode", "cli", "config.json"), true, "mcp.servers"));
        out.add(new Target("codex-cli", "Codex CLI", Path.of(home, ".codex", "config.toml"), false, ""));
        return out;
    }

    /** 目标的现存 server 名单（读不出来＝空表，原因进 error 字段）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> registry(Config cfg) {
        List<Map<String, Object>> targetsOut = new ArrayList<>();
        for (Target t : targets(cfg)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("label", t.label());
            m.put("path", t.file().toString());
            m.put("supported", t.supported());
            Map<String, Object> existing = new LinkedHashMap<>();
            if (t.supported()) {
                try {
                    Map<String, Object> j = readJson(t.file());
                    Map<String, Object> cur = dig(j, t.mapKey());
                    if (cur != null) {
                        for (Map.Entry<String, Object> en : cur.entrySet()) {
                            Map<String, Object> one = new LinkedHashMap<>();
                            one.put("command", en.getValue() instanceof Map<?, ?> v
                                ? String.valueOf(v.get("command") == null ? "" : v.get("command")) : "?");
                            existing.put(en.getKey(), one);
                        }
                    }
                } catch (Exception e) {
                    m.put("error", "现读失败：" + e.getMessage());
                }
            } else {
                m.put("error", "TOML 配置本批不下发（只读展示）——往既有 config.toml 安全插段需要真正的 TOML 解析器");
            }
            m.put("existing", existing);
            targetsOut.add(m);
        }
        return Map.of("servers", load(cfg), "targets", targetsOut, "regFile", cfg.root.resolve(REG_FILE).toString());
    }

    /** 读一份 JSON 配置（不存在＝空 Map；解析坏＝抛给上层如实报）。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(Path f) throws IOException {
        if (!Files.isRegularFile(f)) return new LinkedHashMap<>();
        return OM.readValue(f.toFile(), LinkedHashMap.class);
    }

    /** 按 a.b.c 挖嵌套 Map（缺一层＝null）。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> dig(Map<String, Object> j, String path) {
        Object cur = j;
        for (String k : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(k);
        }
        return cur instanceof Map ? (Map<String, Object>) cur : null;
    }

    /** 挖到路径上的最后一层容器（缺了就建），供写入。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> digOrCreate(Map<String, Object> j, String path) {
        Map<String, Object> cur = j;
        for (String k : path.split("\\.")) {
            Object next = cur.get(k);
            if (!(next instanceof Map)) { next = new LinkedHashMap<String, Object>(); cur.put(k, next); }
            cur = (Map<String, Object>) next;
        }
        return cur;
    }

    /**
     * 下发：把登记里的一条 upsert/移除 到勾选的目标配置里。整份原文先备份；
     * JSON 全文 parse → 只动目标键 → 临时文件原子替换。逐目标给结果，一家失败不影响别家。
     */
    public static Map<String, Object> deploy(Config cfg, String name, List<String> targetIds, boolean remove) {
        Map<String, Object> reg = null;
        if (!remove) {
            reg = load(cfg).stream().filter(s -> nameOf(s).equals(name)).findFirst().orElse(null);
            if (reg == null) return Map.of("error", "登记里没有这条：" + name);
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (Target t : targets(cfg)) {
            if (targetIds != null && !targetIds.contains(t.id())) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("target", t.id());
            if (!t.supported()) {
                r.put("error", "TOML 配置本批不下发（只读展示）——往既有 config.toml 安全插段需要真正的 TOML 解析器");
                results.add(r);
                continue;
            }
            try {
                Files.createDirectories(t.file().getParent());
                Map<String, Object> j = readJson(t.file());
                Map<String, Object> cur = digOrCreate(j, t.mapKey());
                if (remove) {
                    if (cur.remove(name) == null) { r.put("note", "目标里本来就没有这条"); results.add(r); continue; }
                } else {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("type", "stdio");
                    one.put("command", reg.get("command"));
                    one.put("args", reg.get("args"));
                    for (String key : List.of("env", "cwd", "timeout")) {
                        if (reg.containsKey(key)) one.put(key, reg.get(key));
                    }
                    cur.put(name, one);
                }
                backup(t.file(), cfg);
                atomicWrite(t.file(), OM.writerWithDefaultPrettyPrinter().writeValueAsString(j));
                r.put("ok", true);
                r.put("op", remove ? "removed" : "upserted");
            } catch (Exception e) {
                r.put("error", (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
            results.add(r);
        }
        log.info("MCP 下发 {} → {}（{}）", name, targetIds, remove ? "移除" : "upsert");
        return Map.of("results", results);
    }

    /** 整份原文备份进 runtime/data/mcp/（下发/移除前的回退凭据）。 */
    private static void backup(Path f, Config cfg) throws IOException {
        if (!Files.isRegularFile(f)) return;
        Path dir = cfg.dataDir.resolve("mcp");
        Files.createDirectories(dir);
        Files.copy(f, dir.resolve(f.getFileName().toString().replace('.', '_')
            + "-" + LocalDateTime.now().format(STAMP) + ".bak"), StandardCopyOption.REPLACE_EXISTING);
    }

    /** 唯一临时文件 + 原子替换：写一半断电也不会留半份配置，并发写也不会互相踩临时名。 */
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

    // ---- 探测：拉起一条登记的命令，走 MCP 握手，报它给得出哪些工具 ----

    /**
     * 探测一条 MCP server（参数列表拉起，无 shell 拼接）：initialize → initialized → tools/list，
     * 拿到 tools/list 的响应就收工杀树。15 秒封顶；「配了」和「配得能跑」是两件事，探测回答的是后者。
     */
    public static Map<String, Object> probe(String command, List<String> args) {
        if (command == null || command.isBlank()) return Map.of("error", "command 不能为空");
        List<String> argv = new ArrayList<>();
        argv.add(command);
        if (args != null) argv.addAll(args);
        long t0 = System.currentTimeMillis();
        Process p = null;
        try {
            p = new ProcessBuilder(argv).redirectErrorStream(false).start();
        } catch (Exception e) {
            return Map.of("error", "起不来：" + e.getClass().getSimpleName() + " " + e.getMessage());
        }
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        AtomicBoolean outTruncated = new AtomicBoolean();
        AtomicBoolean errTruncated = new AtomicBoolean();
        final Process proc = p;   // lambda 引用要求事实上最终变量：p 在 try 里赋过两次，这里定住
        Thread outT = Thread.ofVirtual().start(() -> readBounded(proc.getInputStream(), out, PROBE_OUT_LIMIT, outTruncated));
        Thread errT = Thread.ofVirtual().start(() -> readBounded(proc.getErrorStream(), err, PROBE_ERR_LIMIT, errTruncated));
        try {
            p.getOutputStream().write((json(1, "initialize", Map.of(
                "protocolVersion", "2025-06-18",
                "capabilities", Map.of(),
                "clientInfo", Map.of("name", "agenthub-probe", "version", "0"))) + "\n").getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().write((json(0, "notifications/initialized", Map.of()) + "\n").getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().write((json(3, "tools/list", Map.of()) + "\n").getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().flush();
        } catch (Exception e) {
            p.destroyForcibly();
            return Map.of("error", "握手写不进去：" + e.getMessage());
        }
        long deadline = System.currentTimeMillis() + 15000;
        Map<String, Object> resp = null;
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive()) break;
            String snap;
            synchronized (out) { snap = out.toString(); }
            for (String line : snap.split("\r?\n")) {
                Map<String, Object> m = tryParse(line);
                if (m != null && m.get("id") instanceof Number n && n.intValue() == 3
                    && m.get("result") instanceof Map) { resp = m; break; }
            }
            if (resp != null) break;
            try { TimeUnit.MILLISECONDS.sleep(150); } catch (InterruptedException e) { break; }
        }
        boolean wasAlive = p.isAlive();
        p.destroyForcibly();
        long ms = System.currentTimeMillis() - t0;
        if (resp == null) {
            String e;
            boolean et;
            synchronized (err) { e = err.toString().strip(); et = errTruncated.get(); }
            String why = (wasAlive ? "15 秒内没完成握手（它可能不是 stdio MCP，或起得慢）" : "进程提前退出")
                + (e.isEmpty() ? "" : " · stderr: " + clip(e.replace('\n', ' '), 160, et));
            if (outTruncated.get()) why += " · stdout 已截断";
            return Map.of("error", why, "ms", ms);
        }
        List<String> tools = new ArrayList<>();
        Object res = resp.get("result");
        if (res instanceof Map<?, ?> m && m.get("tools") instanceof List<?> l) {
            for (Object x : l) {
                if (x instanceof Map<?, ?> tm) tools.add(String.valueOf(tm.get("name")));
            }
        }
        Map<String, Object> outMap = new LinkedHashMap<>();
        outMap.put("ok", true);
        outMap.put("ms", ms);
        outMap.put("tools", tools);
        String es;
        boolean et;
        synchronized (err) { es = err.toString().strip(); et = errTruncated.get(); }
        if (!es.isEmpty() || et) outMap.put("stderr", clip(es, 300, et));
        if (outTruncated.get()) outMap.put("stdoutTruncated", true);
        return outMap;
    }

    /** 子进程输出边读边丢弃超限部分，避免无休止的日志把探针和 JVM 撑爆。 */
    private static void readBounded(java.io.InputStream in, StringBuilder dst, int limit, AtomicBoolean truncated) {
        try (var r = new java.io.InputStreamReader(in, StandardCharsets.UTF_8)) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1) {
                synchronized (dst) {
                    int room = limit - dst.length();
                    if (room <= 0) { truncated.set(true); continue; }
                    int take = Math.min(n, room);
                    dst.append(buf, 0, take);
                    if (take < n) truncated.set(true);
                }
            }
        } catch (Exception ignored) { }
    }

    private static String clip(String s, int max, boolean truncated) {
        String t = s.strip();
        if (t.length() > max) return t.substring(0, max) + TRUNCATED;
        return truncated ? t + TRUNCATED : t;
    }

    private static String json(int id, String method, Object params) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0"); m.put("id", id); m.put("method", method);
        if (!method.startsWith("notifications/")) m.put("params", params);
        try { return OM.writeValueAsString(m); } catch (Exception e) { return "{}"; }
    }

    private static Map<String, Object> tryParse(String line) {
        if (line == null || !line.strip().startsWith("{")) return null;
        try { return OM.readValue(line.strip(), LinkedHashMap.class); } catch (Exception e) { return null; }
    }
}
