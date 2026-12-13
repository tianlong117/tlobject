package cn.tianlong.tlobject.utils;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Map;

/**
 * utils 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：RSA 密钥生成/解析/加解密（算法名不能传 transformation）、敏感词库 trim/空行、
 * IPSeeker 构造与并发查询（fake 数据文件）。
 * 失败退出码 1。
 */
public class UtilsOtherHardeningSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testRsa();
        testBadWordTrim();
        testIpSeekerConcurrent();
        testCharacterCoding();
        System.out.println("[UtilsOtherHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- #1 RSA：KeyPairGenerator/KeyFactory 只认算法名 ----------
    static void testRsa() throws Exception {
        Map<String, String> keys = RSAUtils.createKeys(1024);
        check("1 RSA createKeys 可生成密钥对",
                keys != null && keys.get("publicKey") != null && keys.get("privateKey") != null);
        RSAPublicKey pub = RSAUtils.getPublicKey(keys.get("publicKey"));
        RSAPrivateKey pri = RSAUtils.getPrivateKey(keys.get("privateKey"));
        check("2 RSA 公私钥可解析", pub != null && pri != null);
        String cipher = RSAUtils.publicEncrypt("hello-rsa", pub);
        String plain = RSAUtils.privateDecrypt(cipher, pri);
        check("3 RSA 公钥加密/私钥解密往返", "hello-rsa".equals(plain));
    }

    // ---------- 低优先：词库 trim/空行 ----------
    static void testBadWordTrim() throws Exception {
        File dict = File.createTempFile("badwords", ".txt");
        try (FileOutputStream out = new FileOutputStream(dict)) {
            out.write("  测试词  \n\n正常词\n".getBytes(StandardCharsets.UTF_8));
        }
        BadWordUtil2.setFilePath(dict.getAbsolutePath());
        check("4 词库行尾空格被 trim", BadWordUtil2.words.contains("测试词"));
        check("5 空行不进词库", !BadWordUtil2.words.contains(""));
        check("6 正常词保留", BadWordUtil2.words.contains("正常词"));
        check("7 敏感词匹配生效", BadWordUtil2.isContaintBadWord("这里有测试词", BadWordUtil2.minMatchTYpe));
        dict.delete();
    }

    // ---------- #13 IPSeeker：构造可关闭句柄、并发查询不出错 ----------
    static void testIpSeekerConcurrent() throws Exception {
        File dat = File.createTempFile("ipseeker", ".dat");
        byte[] content = new byte[12];
        // 头：ipBegin=8, ipEnd=8（little-endian）
        content[0] = 8;
        content[4] = 8;
        // 偏移 8 处第一条起始 IP：little-endian 字节 [4,3,2,1] → 1.2.3.4
        content[8] = 4;
        content[9] = 3;
        content[10] = 2;
        content[11] = 1;
        try (FileOutputStream out = new FileOutputStream(dat)) {
            out.write(content);
        }
        final IPSeekerUtil seeker = new IPSeekerUtil(dat);
        check("8 IPSeeker 查询小于首条记录返回未知", "未知国家".equals(seeker.getCountry("0.0.0.1")));
        final boolean[] ok = {true};
        Thread[] threads = new Thread[8];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 200; i++) {
                    if (!"未知国家".equals(seeker.getCountry("0.0.0.1")))
                        ok[0] = false;
                }
            });
            threads[t].start();
        }
        for (Thread t : threads) t.join(5000);
        check("9 IPSeeker 并发查询稳定", ok[0]);
        dat.delete();
    }

    // ---------- 低优先：纯 ASCII 判 UTF-8（事实记录/回归） ----------
    static void testCharacterCoding() throws Exception {
        check("10 ASCII 判定为 UTF-8",
                "UTF-8".equals(CharacterCodingUtil.getEncoding("abc".getBytes(StandardCharsets.US_ASCII))));
        check("11 中文 GBK 字节判定为 GBK",
                "GBK".equals(CharacterCodingUtil.getEncoding("中文".getBytes("GBK"))));
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
