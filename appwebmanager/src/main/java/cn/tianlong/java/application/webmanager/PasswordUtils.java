package cn.tianlong.java.application.webmanager;

import org.apache.commons.codec.digest.DigestUtils;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 后台管理人员密码哈希：PBKDF2WithHmacSHA256（随机盐、迭代、定长输出），
 * 兼容历史 md5Hex(password + userid) 校验，登录成功后由调用方透明升级存储。
 */
public final class PasswordUtils {

    private static final String PREFIX = "pbkdf2$";
    private static final int ITERATIONS = 120_000;
    private static final int KEY_LENGTH_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordUtils() {
    }

    /** 生成新的 PBKDF2 哈希串：pbkdf2$iterations$saltBase64$hashBase64 */
    public static String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] derived = derive(password == null ? "" : password, salt, ITERATIONS, KEY_LENGTH_BITS);
        return PREFIX + ITERATIONS + "$"
                + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(derived);
    }

    /**
     * 校验密码：新格式用 PBKDF2；旧格式（无 pbkdf2$ 前缀）按 md5Hex(password + userid) 兼容。
     */
    public static boolean verify(String password, String userid, String stored) {
        if (stored == null || stored.isEmpty())
            return false;
        if (stored.startsWith(PREFIX)) {
            try {
                String[] parts = stored.split("\\$");
                if (parts.length != 4)
                    return false;
                int iterations = Integer.parseInt(parts[1]);
                if (iterations <= 0 || iterations > 2_000_000)
                    return false;
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expected = Base64.getDecoder().decode(parts[3]);
                if (expected.length == 0)
                    return false;
                byte[] actual = derive(password == null ? "" : password, salt,
                        iterations, expected.length * 8);
                return MessageDigest.isEqual(expected, actual);
            } catch (Exception e) {
                return false;
            }
        }
        if (password == null)
            return false;
        String legacy = DigestUtils.md5Hex(password + (userid == null ? "" : userid));
        return MessageDigest.isEqual(legacy.getBytes(StandardCharsets.UTF_8),
                stored.getBytes(StandardCharsets.UTF_8));
    }

    /** 是否还是旧哈希格式（需要升级为 PBKDF2） */
    public static boolean needsUpgrade(String stored) {
        return stored == null || !stored.startsWith(PREFIX);
    }

    private static byte[] derive(String password, byte[] salt, int iterations, int keyLengthBits) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, keyLengthBits);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 不可用", e);
        } finally {
            spec.clearPassword();
        }
    }
}
