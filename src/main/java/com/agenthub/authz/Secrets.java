package com.agenthub.authz;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 凭证读取：网关 Key 直接读 llmGateway 自己那份 config.yaml，不落 agenthub 的配置、不进日志。
 * 「现读现用」指的是<b>不另存一份副本到平台配置里</b>，不是每次调用都重读文件——
 * 进程内只读一次就缓存到底，换了外部 Key 文件要重启才生效（口径见 {@link #gatewayKey}）。
 */
public final class Secrets {
    private volatile String gatewayKey;
    /** 模型平台的 key-file（纯文本）缓存：一个文件只读一次（换文件要重启），与 gatewayKey 同一口径。 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> plainKeys = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 读一份「纯文本 key 文件」：整个文件 trim 后就是 key（第一行生效，后面留注释用 # 自己另存一份也行——
     * trim 只去首尾空白，中间内容不动）。这是给 config/providers.yaml 的 key-file 用的：
     * llmGateway 那种 YAML 形状的走 {@link #gatewayKey}，别混。
     * 读不出/空文件＝空串（「没有 key」），不抛——调用方用 isEmpty 报人话。
     */
    public String plainKey(String file) {
        return plainKeys.computeIfAbsent(file, f -> {
            try {
                String t = Files.readString(Path.of(f)).strip();
                // 纯文本里 "# 开头" 的一行当注释跳过（key 本身不会以 # 开头）
                for (String line : t.split("\n")) {
                    String s = line.strip();
                    if (!s.isEmpty() && !s.startsWith("#")) return s;
                }
                return "";
            } catch (IOException | RuntimeException e) { return ""; }
        });
    }

    /**
     * 取网关 Key：读 llmGateway 自己那份 config.yaml 的 {@code gateway-keys} 列表，取第一个。
     * <b>返回的永不是 null</b>：文件打不开、YAML 读坏、没有这个键、列表是空的，四种都落成空串——
     * 空串就是「没有 Key」，调用方按 {@code isEmpty()} 报「未找到网关 Key（检查 gateway.key-file 配置）」，
     * 而不是拿一个 null 去拼 Authorization 头。
     * 读一次就缓存到底（含那份空串）：改了外部网关的 Key 文件或补上了 key-file 配置，
     * 本进程不会重新读，必须重启服务——「现读现用」说的是不落 agenthub 的配置里，不是每次调用都重读文件。
     * {@code keyFile} 本身没配（空串，agenthub.yaml 的默认值）也走同一条：得到空串，不抛。
     * 任何一条路径都不许把这个值写进日志或异常消息，要留痕只能用 {@link #mask}。
     */
    public String gatewayKey(String keyFile) {
        if (gatewayKey == null) {
            synchronized (this) {
                if (gatewayKey == null) {
                    try {
                        Object o = new Yaml().load(Files.newInputStream(Path.of(keyFile)));
                        Object k = ((Map<String, Object>) o).get("gateway-keys");
                        if (k instanceof List<?> l && !l.isEmpty()) gatewayKey = String.valueOf(l.get(0));
                        else gatewayKey = "";
                    } catch (IOException | RuntimeException e) { gatewayKey = ""; }
                }
            }
        }
        return gatewayKey;
    }

    /** 打日志用的脱敏。 */
    public static String mask(String s) {
        if (s == null || s.length() < 8) return "***";
        return s.substring(0, 4) + "***";
    }
}
