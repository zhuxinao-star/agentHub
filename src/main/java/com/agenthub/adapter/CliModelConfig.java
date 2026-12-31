package com.agenthub.adapter;

import com.agenthub.adapter.GatewayChat.Target;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把平台关联的模型合并进 CLI 自己的配置文件（spawn 前做一次，幂等）——按命令认格式，一家一个挂载器：
 *
 * <ul>
 *   <li><b>qwen-code</b>（gemini-cli 系，命令带 qwen）：{@code ~/.qwen/settings.json 的 modelProviders.openai}。
 *       光注入环境变量不够——它发请求前拿模型名对这份静态注册表校验（实测 Model not found for authType 'openai'）。</li>
 *   <li><b>qoder-cli</b>（命令带 qoder）：{@code ~/.qoder/settings.json 的 providers}。
 *       自定义模型挂在 providers.&lt;key&gt;（tokenrouter 那条实测就是这个形状），-m 按模型名匹配到条目。</li>
 *   <li><b>deveco-code</b>（opencode 系，命令带 deveco）：{@code ~/.config/deveco/deveco.jsonc 的 provider}。
 *       opencode 系点名的值要带 provider 前缀（&lt;providerId&gt;/&lt;model&gt;），所以返回 {@link Result#altId}
 *       让下发侧对裸名失败时自动换带前缀的名字再试。</li>
 * </ul>
 *
 * <p>纪律：只合并不重写（CLI 自己已有的条目一个字不动）、每次写前备份一份滚动备份、原子替换、
 * 任何失败都不拦任务（返回 null——环境变量注入对有些家仍然有效，不能因为备份失败把任务顶掉）。
 * JSONC 注释会在写回时丢失（Jackson 只认纯 JSON）；deveco.jsonc 备份里留得有。
 */
public final class CliModelConfig {
    private static final Logger log = LoggerFactory.getLogger(CliModelConfig.class);
    private static final ObjectMapper OM = new ObjectMapper();
    /** 串行化对同一份配置文件的读改写，两个任务并发 spawn 时不打架。 */
    private static final Object LOCK = new Object();

    /** 挂载结果：note 进时间线；altId＝这家点名时要用的带前缀模型 id（null＝裸名就行）。 */
    public record Result(String note, String altId) { }

    private CliModelConfig() { }

    /** 按通道命令分发到对应家的挂载器；认不出返回 null（不写任何文件）。 */
    public static Result merge(String agentId, String command, Target t, String bare) {
        String cmd = command == null ? "" : command.toLowerCase(Locale.ROOT);
        if (cmd.contains("qwen")) return mergeQwen(t, bare);
        if (cmd.contains("qoder")) return mergeQoder(t, bare);
        if (cmd.contains("deveco")) return mergeDeveco(t, bare);
        return null;
    }

    /* ==================== qwen-code：~/.qwen/settings.json ==================== */

    private static Result mergeQwen(Target t, String bare) {
        Path file = Path.of(System.getProperty("user.home"), ".qwen", "settings.json");
        if (!Files.isRegularFile(file)) {
            log.info("qwen-code 配置不存在（{}），跳过模型挂载；环境变量注入仍会生效", file);
            return null;
        }
        synchronized (LOCK) {
            try {
                JsonNode root = OM.readTree(file.toFile());
                if (!root.isObject()) return null;
                ObjectNode obj = (ObjectNode) root;
                ObjectNode providers = obj.withObject("modelProviders");
                ArrayNode openai = providers.withArray("openai");
                for (JsonNode e : openai) {
                    if (bare.equals(e.path("id").asText())) return null;   // 它自己已认得，不动
                }
                Path bak = backup(file);
                ObjectNode entry = openai.addObject();
                entry.put("id", bare).put("name", bare).put("baseUrl", t.baseUrl());
                String envKeyName = "AGENTHUB_MODEL_KEY_" + sha8(t.baseUrl());
                entry.put("envKey", envKeyName).put("wireApi", "chat-completions");
                ObjectNode env = obj.withObject("env");
                if (!t.key().equals(env.path(envKeyName).asText(""))) env.put(envKeyName, t.key());
                atomicWrite(file, obj);
                return new Result("已把模型「" + bare + "」挂进 qwen-code 自己的注册表（" + file
                    + " 的 modelProviders.openai，baseUrl=" + t.baseUrl() + "）", null);
            } catch (Exception e) {
                log.warn("qwen-code 配置合并没成（不影响任务，环境变量注入仍在）：{}", e.getMessage());
                return null;
            }
        }
    }

    /* ==================== qoder-cli：~/.qoder/settings.json 的 providers ==================== */

    private static Result mergeQoder(Target t, String bare) {
        Path file = Path.of(System.getProperty("user.home"), ".qoder", "settings.json");
        if (!Files.isRegularFile(file)) {
            log.info("qoder-cli 配置不存在（{}），跳过模型挂载", file);
            return null;
        }
        synchronized (LOCK) {
            try {
                JsonNode root = OM.readTree(file.toFile());
                if (!root.isObject()) return null;
                ObjectNode obj = (ObjectNode) root;
                ObjectNode providers = obj.withObject("providers");
                String key = "agenthub-" + sha8(t.baseUrl());
                // qoder 的运行时模型 id 是 <providerKey>/<model>（settings.json 的 model.name 实测就是
                // qoder-custom-…/deepseek/deepseek-v4.1-flash-1017-free 这种形状）：裸名匹配不到任何
                // provider 条目时会回落官方 remoteChat（403 pricingUrl 实测），所以点名必须带前缀。
                String altId = key + "/" + bare;
                ObjectNode entry = providers.withObject(key);
                if (entry.isEmpty()) {
                    entry.put("baseUrl", t.baseUrl()).put("apiKey", t.key())
                        .put("type", "openai-compatible").put("protocol", "openai").put("authType", "bearer");
                }
                // 已列过这个模型＝只补一份 altId 不再动文件；没列过就追加进 models[]（按带前缀的名字匹配）
                boolean exists = false;
                for (JsonNode m : entry.withArray("models")) {
                    if (bare.equals(m.path("model").asText())) { exists = true; break; }
                }
                if (!exists) {
                    if (entry.path("model").asText("").isEmpty()) entry.put("model", bare);
                    ObjectNode m = entry.withArray("models").addObject();
                    m.put("model", bare).put("displayName", bare + "（AgentHub 关联）")
                        .put("contextWindow", 200000).put("maxOutputTokens", 8192);
                    ObjectNode caps = m.putObject("capabilities");
                    caps.put("vision", false);
                    ObjectNode think = caps.putObject("thinking");
                    think.putArray("modes");
                    think.put("supportsEffort", false);
                    think.putArray("supportedEffortLevels");
                    Path bak = backup(file);
                    atomicWrite(file, obj);
                    return new Result("已把模型「" + bare + "」挂进 qoder-cli 自己的 providers（" + file
                        + "，providerKey=" + key + "，baseUrl=" + t.baseUrl() + "；点名要用 " + altId + "）", altId);
                }
                return new Result("模型已在 qoder-cli 的 providers 里（复用；点名要用 " + altId + "）", altId);
            } catch (Exception e) {
                log.warn("qoder-cli 配置合并没成（不影响任务）：{}", e.getMessage());
                return null;
            }
        }
    }

    /* ==================== deveco-code：~/.config/deveco/deveco.jsonc 的 provider ==================== */

    private static Result mergeDeveco(Target t, String bare) {
        Path file = Path.of(System.getProperty("user.home"), ".config", "deveco", "deveco.jsonc");
        if (!Files.isRegularFile(file)) {
            log.info("deveco 配置不存在（{}），跳过模型挂载", file);
            return null;
        }
        synchronized (LOCK) {
            try {
                JsonNode root = OM.readTree(stripJsonc(Files.readString(file, StandardCharsets.UTF_8)));
                if (!root.isObject()) return null;
                ObjectNode obj = (ObjectNode) root;
                ObjectNode providerRoot = obj.withObject("provider");
                String key = "agenthub" + sha8(t.baseUrl());
                ObjectNode entry = providerRoot.withObject(key);
                if (entry.isEmpty()) {
                    entry.put("npm", "@ai-sdk/openai-compatible").put("name", "AgentHub");
                    entry.putObject("options").put("baseURL", t.baseUrl()).put("apiKey", t.key());
                }
                boolean exists = entry.withObject("models").has(bare);
                if (!exists) {
                    entry.withObject("models").putObject(bare).put("name", bare);
                    Path bak = backup(file);
                    atomicWriteText(file, OM.writerWithDefaultPrettyPrinter().writeValueAsString(obj));
                }
                // 已挂过也要把 altId 交回去：deveco 的点名值必须带 provider 前缀（裸名它不认），
                // 复用已有条目时若返回 null，下发侧就拿不到带前缀的候选。
                String altId = key + "/" + bare;
                return new Result(exists
                    ? "模型已在 deveco 自己的 provider 里（复用；点名要用 " + altId + "）"
                    : "已把模型「" + bare + "」挂进 deveco 自己的 provider（" + file
                        + "，providerId=" + key + "，baseUrl=" + t.baseUrl() + "；点名要用 " + altId + "）", altId);
            } catch (Exception e) {
                log.warn("deveco 配置合并没成（不影响任务）：{}", e.getMessage());
                return null;
            }
        }
    }

    /* ==================== 公共小件 ==================== */

    private static Path backup(Path file) throws Exception {
        Path bak = file.resolveSibling(file.getFileName() + ".agenthub-bak");
        Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
        return bak;
    }

    private static void atomicWrite(Path file, ObjectNode obj) throws Exception {
        atomicWriteText(file, OM.writerWithDefaultPrettyPrinter().writeValueAsString(obj));
    }

    private static void atomicWriteText(Path file, String text) throws Exception {
        Path tmp = Files.createTempFile(file.getParent(), ".cfg.", ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String sha8(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) sb.append(String.format("%02X", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return String.format("%08X", Math.abs(s.hashCode()));
        }
    }

    /** JSONC → JSON：字符串感知地去掉 // 与 块注释（字符串里的 // 不动，URL 不怕）。 */
    static String stripJsonc(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean inStr = false, esc = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inStr) {
                out.append(c);
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') { inStr = true; out.append(c); continue; }
            if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '/') {
                while (i < text.length() && text.charAt(i) != '\n') i++;
                if (i < text.length()) out.append('\n');
                continue;
            }
            if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < text.length() && !(text.charAt(i) == '*' && text.charAt(i + 1) == '/')) i++;
                i++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }
}
