package cn.tianlong.tlobject.aiagent;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 个人 MCP 凭据的静态加密（AES-GCM）。密钥文件保存在数据根下
 * {@code .personal_secret.key}（首次自动生成 32 字节随机密钥），密文前缀 enc:v1:。
 * 加密失败时返回明文（由调用方保证日志/接口脱敏）；解密失败返回空串。
 */
final class TLPersonalSecretCrypto {
    private static final String PREFIX = "enc:v1:";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<Path, SecretKey> KEY_CACHE = new ConcurrentHashMap<>();

    private TLPersonalSecretCrypto() {}

    static String encrypt(String plain, Path keyFile) {
        if (plain == null || plain.isEmpty()) return plain;
        // P2-4/P3-16：不再对以 enc:v1: 开头的明文直接原样返回（会与密文前缀冲突、解密后变空串）；
        // 一律加密，解密端按前缀识别密文自然得到原明文
        try {
            SecretKey key = loadKey(keyFile);
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            // H-44：fail-closed——加密失败绝不回落明文（storageSaveAsset 捕获后返回 false，
            // 不再把凭据明文静默写入 secret 列）
            throw new IllegalStateException("凭据加密失败: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), e);
        }
    }

    static String decrypt(String stored, Path keyFile) {
        if (stored == null || !stored.startsWith(PREFIX)) return stored;
        try {
            SecretKey key = loadKey(keyFile);
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (all.length <= 12) return "";
            byte[] iv = new byte[12];
            byte[] ct = new byte[all.length - 12];
            System.arraycopy(all, 0, iv, 0, 12);
            System.arraycopy(all, 12, ct, 0, ct.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 解密失败保留空串返回（调用方按无凭据处理），但不再静默：打日志便于排障（不泄漏密文内容）
            System.err.println("[TLPersonalSecretCrypto] 凭据解密失败（返回空串）: "
                    + e.getClass().getSimpleName());
            return "";
        }
    }

    private static SecretKey loadKey(Path keyFile) throws Exception {
        if (keyFile == null) throw new IllegalArgumentException("keyFile null");
        SecretKey cached = KEY_CACHE.get(keyFile);
        if (cached != null) return cached;
        synchronized (KEY_CACHE) {
            cached = KEY_CACHE.get(keyFile);
            if (cached != null) return cached;
            byte[] keyBytes;
            if (Files.isRegularFile(keyFile)) {
                keyBytes = Files.readAllBytes(keyFile);
            } else {
                keyBytes = new byte[32];
                RANDOM.nextBytes(keyBytes);
                if (keyFile.getParent() != null) Files.createDirectories(keyFile.getParent());
                // H-61：CREATE_NEW 防多 JVM 并发首启互相覆盖（已存在则读回先落盘者的 key）；
                // POSIX 权限收紧到 rw-------（Windows 不支持时忽略）；密钥与密文同机可读风险持续存在，
                // 部署侧应限制数据根访问权限
                try {
                    Files.write(keyFile, keyBytes,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE);
                    try {
                        Files.setPosixFilePermissions(keyFile,
                                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                    } catch (Exception ignored) { /* Windows 无 POSIX 权限 */ }
                } catch (java.nio.file.FileAlreadyExistsException exists) {
                    keyBytes = Files.readAllBytes(keyFile);   // 并发首启：用先落盘者的 key
                }
            }
            if (keyBytes.length != 32) throw new IllegalStateException("bad secret key length");
            SecretKey key = new SecretKeySpec(keyBytes, "AES");
            KEY_CACHE.put(keyFile, key);
            return key;
        }
    }
}
