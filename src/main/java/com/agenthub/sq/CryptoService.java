package com.agenthub.sq;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * SQL 台数据源口令的 AES-GCM 保险库（从 PreFlight 的 CryptoService 移植）。
 * 主密钥来自环境变量 AGENTHUB_SQ_KEY（Base64 的 32 字节），未设置时生成
 * runtime/data/sq-master.key。密文格式不变：enc:v1:base64(iv):base64(ct)。
 *
 * <p>主密钥与脚本放在 runtime/data 而不是 config：它是运行状态，不进仓库、不随重建丢。
 */
public final class CryptoService {

    private static final String PREFIX = "enc:v1:";
    private final SecretKeySpec key;

    public CryptoService(Path dataDir) {
        this.key = new SecretKeySpec(loadOrCreateKey(dataDir), "AES");
    }

    private static byte[] loadOrCreateKey(Path dataDir) {
        String env = System.getenv("AGENTHUB_SQ_KEY");
        if (env != null && !env.isBlank()) return Base64.getDecoder().decode(env.trim());
        try {
            Path file = dataDir.resolve("sq-master.key");
            if (Files.exists(file)) return Base64.getDecoder().decode(Files.readString(file).trim());
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            Files.createDirectories(file.getParent());
            Files.writeString(file, Base64.getEncoder().encodeToString(k));
            try {
                Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignore) {
                // Windows 没有 POSIX 权限模型
            }
            return k;
        } catch (Exception e) {
            throw new IllegalStateException("SQL 台主密钥初始化失败", e);
        }
    }

    public String encrypt(String plain) {
        if (plain == null || plain.isBlank()) return null;
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(ct);
        } catch (Exception e) {
            throw new IllegalStateException("加密失败", e);
        }
    }

    public String decrypt(String enc) {
        if (enc == null || !enc.startsWith(PREFIX)) return enc;
        try {
            String body = enc.substring(PREFIX.length());
            String[] parts = body.split(":", 2);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
            return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("解密失败（主密钥不匹配？）", e);
        }
    }
}
