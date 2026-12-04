package com.agenthub.cfg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「模型平台」注册表（第七十批）：config/providers.yaml，AgentHub 之外的第二份注册数据。
 * 病根：平台对接的大模型网关原来写死在本机 llmGateway（agenthub.yaml 的 gateway.*，
 * base-url/overview-url/key-file/model 四条都是它的专属口径——overview 是 llmGateway 自己的接口，
 * key 从 llmGateway 的 config.yaml 里取 gateway-keys[0]）。要接别家 OpenAI 兼容平台就得改这四条，
 * 而且一次只能接一家。这里把「平台」抽成名单：一个平台 = base-url + key + 一组模型 id；
 * 通道（agents.yaml 的 OPENAI_COMPAT 条目）用 provider: <id> 绑到某个平台上。
 * <p>id=default 是内置的那家——agenthub.yaml 的 gateway.* 那四条（本机 llmGateway），
 * 它不登记在这份文件里，但「默认平台」可以指到任何一家：根键 {@code default: <平台id>}
 * 说不点名模型时默认用哪家（第七十一批起；缺省 = default = 本机网关，老配置零迁移照跑）。
 * 这样项目部署到没有本机网关的机器上时，只要 providers.yaml 里登记了那边的平台，
 * 模型体系照常成立——8317 只是可选平台之一，不是命脉。
 * key 允许内联写在本文件（本机自用、文件不出机器），也允许 key-file 指一份纯文本（首行即 key）。
 */
public final class Providers {
    private static final Logger log = LoggerFactory.getLogger(Providers.class);
    private static final ObjectMapper om = new ObjectMapper();

    /**
     * 一个大模型平台。models 是这个平台上可点名的模型 id 名单（静态配置；
     * 用「模型平台」页的「拉取模型」从 /models 读回来回填）。model 是不点名模型时的默认；
     * 留空＝点名规则变为「必须点名」（下发时没有默认可退，GatewayChat 会把话说清）。
     */
    public record Provider(String id, String name, String baseUrl, String key, String keyFile,
                           List<String> models, String model, boolean enabled, String note) {
        /** 解析好的 key：内联优先，其次 key-file（纯文本）。都不给＝空串（调用方报「没配 key」）。 */
        public String resolvedKey(com.agenthub.authz.Secrets secrets) {
            if (key != null && !key.isBlank()) return key.strip();
            if (keyFile != null && !keyFile.isBlank()) return secrets.plainKey(keyFile.strip());
            return "";
        }
        /** 默认模型：显式配置优先；没配就取名单第一个；都没有＝null（由调用方把话说清）。 */
        public String defaultModel() {
            if (model != null && !model.isBlank()) return model.strip();
            if (models != null && !models.isEmpty()) return models.get(0);
            return null;
        }
    }

    /* ================= 读 ================= */

    /**
     * 一次读盘的完整结果（第七十一批）：额外平台表 + 默认平台 id。
     * defaultId="default" ＝内置那家（agenthub.yaml 的 gateway.*，本机 llmGateway）；
     * 否则必须是表里的一个 id（load 末尾校验）。「未绑通道的默认平台」「不点名模型时用哪个」都认它。
     */
    public record Registry(Map<String, Provider> map, String defaultId) {}

    /** 文件不在＝一份额外平台都没有（返回空表，不是错误——老配置没有这份文件照常跑）。 */
    public static Registry load(Path file) throws IOException {
        LinkedHashMap<String, Provider> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return new Registry(out, "default");
        Object root = new Yaml().load(Files.newInputStream(file));
        if (!(root instanceof Map<?, ?> m)) return new Registry(out, "default");
        Object list = m.get("providers");
        if (!(list instanceof List<?> ls)) return new Registry(out, "default");
        for (Object o : ls) {
            if (!(o instanceof Map<?, ?> raw)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> a = (Map<String, Object>) raw;
            String id = String.valueOf(a.getOrDefault("id", "")).strip();
            if (id.isEmpty()) throw new IllegalStateException(
                "config/providers.yaml 里有一条没有 id 的平台，先给它起个 id 再启动");
            if (!id.matches("[a-z0-9][a-z0-9-]*")) throw new IllegalStateException(
                "config/providers.yaml 里 id=" + id + " 不合规：只能小写字母/数字/短横线，"
                    + "且以字母或数字开头（它是通道绑定与接口路径的一部分）");
            if ("default".equals(id)) throw new IllegalStateException(
                "config/providers.yaml 不许占 id=default：那是 agenthub.yaml 的 gateway.*（本机 llmGateway）的名字");
            String baseUrl = String.valueOf(a.getOrDefault("base-url", "")).strip();
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) throw new IllegalStateException(
                "config/providers.yaml 里 id=" + id + " 的 base-url 要写完整地址（http:// 或 https:// 开头，"
                    + "一般以 /v1 结尾），当前是：" + baseUrl);
            if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            List<String> models = new ArrayList<>();
            Object ml = a.get("models");
            if (ml instanceof List<?> l2) for (Object x : l2) {
                String s = String.valueOf(x).strip();
                if (!s.isEmpty()) models.add(s);
            }
            String key = String.valueOf(a.getOrDefault("key", "")).strip();
            String keyFile = String.valueOf(a.getOrDefault("key-file", "")).strip();
            if (key.isEmpty() && keyFile.isEmpty()) throw new IllegalStateException(
                "config/providers.yaml 里 id=" + id + " 既没配 key 也没配 key-file：没有凭证调用一定 401，"
                    + "宁可拒绝启动也不让你对着一面 401 墙猜配置");
            out.put(id, new Provider(id,
                String.valueOf(a.getOrDefault("name", id)).strip(),
                baseUrl, key, keyFile, List.copyOf(models),
                String.valueOf(a.getOrDefault("model", "")).strip(),
                Boolean.parseBoolean(String.valueOf(a.getOrDefault("enabled", "true"))),
                String.valueOf(a.getOrDefault("note", "")).strip()));
        }
        // id 重复＝后面那条把前面那条悄悄顶掉，这种「配置合并」最会埋雷，直接拒绝启动
        if (out.size() < ls.size()) throw new IllegalStateException(
            "config/providers.yaml 里有重复的 id（" + ls.size() + " 条只解析出 " + out.size() + " 家），先去掉重复项");
        // 根键 default:<id>＝默认平台（第七十一批）。缺省＝"default"（内置本机网关，老文件零迁移）；
        // 写了就必须指到一家真实存在的、启用的平台——指到空气上等于每条默认请求都要当场炸，启动时就拦下。
        Object rawDef = m.get("default");
        String def = rawDef == null ? "default" : String.valueOf(rawDef).strip();
        if (def.isEmpty()) def = "default";
        if ("default".equals(def)) return new Registry(out, "default");
        if (!out.containsKey(def)) throw new IllegalStateException(
            "config/providers.yaml 的 default: " + def + " 指向不存在的平台（现有："
                + (out.isEmpty() ? "一份都没配" : String.join("、", out.keySet()))
                + "）。default 只能写 default（本机 llmGateway）或这份文件里登记的平台 id");
        if (!out.get(def).enabled()) throw new IllegalStateException(
            "config/providers.yaml 的 default: " + def + " 指向的平台是 enabled: false 的，"
                + "默认平台停用等于每条不点名的请求都发不出去——先启用它，或把默认平台换成别的");
        return new Registry(out, def);
    }

    /* ================= 写（整份重生成；这份文件是机器管理的，注释由头部说明承担） ================= */

    /**
     * 整份重生成（第七十一批起带 defaultId；这份文件是机器管理的，注释由头部说明承担）。
     * defaultId="default"（内置本机网关）也照写——显式写出来比「靠缺省」好查。
     */
    public static void save(Path file, Map<String, Provider> providers, String defaultId) throws IOException {
        List<LinkedHashMap<String, Object>> rows = new ArrayList<>();
        for (Provider p : providers.values()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", p.id());
            row.put("name", p.name());
            row.put("base-url", p.baseUrl());
            if (p.key() != null && !p.key().isBlank()) row.put("key", p.key());
            if (p.keyFile() != null && !p.keyFile().isBlank()) row.put("key-file", p.keyFile());
            row.put("models", p.models());
            row.put("model", p.model());
            row.put("enabled", p.enabled());
            if (p.note() != null && !p.note().isBlank()) row.put("note", p.note());
            rows.add(row);
        }
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("default", defaultId == null || defaultId.isBlank() ? "default" : defaultId.strip());
        root.put("providers", rows);
        DumperOptions op = new DumperOptions();
        op.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        String header = "# 模型平台注册表（第七十批）：大模型平台在这里登记，平台才是模型的真相源。\n"
            + "# 根键 default: <id> ＝不点名模型时的默认平台（default=本机 llmGateway，或这份文件里的某个 id）。\n"
            + "# 一条 = 一个 OpenAI 兼容平台：base-url(一般 /v1 结尾) + key(内联) 或 key-file(纯文本一行一个 key，首行生效)\n"
            + "#       + models(可点名的模型 id 名单) + model(不点名时的默认)。通道在 config/agents.yaml 里写 provider: <id> 绑过来。\n"
            + "# id=default 是内置的 agenthub.yaml gateway.*（本机 llmGateway），不在这份文件的 providers 里出现。\n"
            + "# 界面「模型平台」页可增删改、拉取模型清单、切换默认平台；手改本文件即时生效（每次下发都现读）。\n";
        Files.createDirectories(file.getParent());
        Files.writeString(file, header + new Yaml(op).dump(root), StandardCharsets.UTF_8);
        log.info("模型平台注册表已写入 {}（{} 家）", file, rows.size());
    }

    /* ================= 探测：GET {base}/models，OpenAI 标准清单口 ================= */

    /**
     * 从平台上拉一份模型 id 清单。认两种回包形状：OpenAI 的 {@code {data:[{id:...}]}} 与纯数组
     * {@code [{id:...}]}；都不像就把原文前 200 字放进异常里——「平台回了我一点别的东西」
     * 比一句笼统的「解析失败」可查得多。探测不带任何写盘副作用，回填由调用方显式做。
     */
    public static List<String> probe(String baseUrl, String key, int timeoutSec) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(baseUrl + "/models"))
            .timeout(Duration.ofSeconds(timeoutSec)).GET();
        if (key != null && !key.isBlank()) rb.header("Authorization", "Bearer " + key);
        HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 401) throw new IllegalStateException("平台返回 401：key 不对或没带上（base-url=" + baseUrl + "）");
        if (resp.statusCode() != 200) throw new IllegalStateException("平台返回 HTTP " + resp.statusCode()
            + "（base-url=" + baseUrl + "）：" + resp.body().substring(0, Math.min(200, resp.body().length())));
        JsonNode j = om.readTree(resp.body());
        JsonNode arr = j.isArray() ? j : j.path("data");
        if (!arr.isArray()) throw new IllegalStateException("回包不是 OpenAI 的模型清单形状（既不是数组也没有 data 字段）："
            + resp.body().substring(0, Math.min(200, resp.body().length())));
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String id = n.path("id").asText("");
            if (!id.isEmpty()) out.add(id);
        }
        if (out.isEmpty()) throw new IllegalStateException("平台回了清单但一条模型 id 都没有（base-url=" + baseUrl + "）");
        return out;
    }
}
