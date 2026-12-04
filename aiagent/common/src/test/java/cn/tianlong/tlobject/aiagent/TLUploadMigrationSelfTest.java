package cn.tianlong.tlobject.aiagent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 上传件迁移自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P2）：单文件迁移失败只记 warning 不复位 DONE，
 * 注释承诺的"下次重试"永不发生。现 migrateOnce 对有可重试告警的结果复位 DONE。
 *
 * <p>失败退出码 1。
 */
public class TLUploadMigrationSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLUploadMigration.Result retry = new TLUploadMigration.Result();
        retry.warnings.add("迁移失败 data/a -> workspace/a: boom");
        check("有迁移失败告警 → 可重试", TLUploadMigration.hasRetryableFailure(retry));

        TLUploadMigration.Result skip = new TLUploadMigration.Result();
        skip.warnings.add("跳过（目标已存在）: /x/y");
        check("仅目标已存在 → 不重试", !TLUploadMigration.hasRetryableFailure(skip));
        check("空结果 → 不重试", !TLUploadMigration.hasRetryableFailure(new TLUploadMigration.Result()));

        Path base = Files.createTempDirectory("tl-upload-migration");
        String old = System.getProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
        try {
            System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, base.resolve("workspace").toString());
            Path dataRoot = base.resolve("data");
            Path src = dataRoot.resolve("alice/uploads/a.txt");
            Files.createDirectories(src.getParent());
            Files.write(src, "hello".getBytes(StandardCharsets.UTF_8));

            TLUploadMigration.Result r = TLUploadMigration.migrate(dataRoot);
            Path dst = base.resolve("workspace/alice/uploads/a.txt");
            check("迁移文件到 workspace 上传目录", r.moved == 1 && Files.exists(dst)
                    && "hello".equals(Files.readString(dst, StandardCharsets.UTF_8)));
            check("源文件已删除", !Files.exists(src));
        } finally {
            if (old == null) System.clearProperty(TLUserWorkspace.P_WORKSPACE_ROOT);
            else System.setProperty(TLUserWorkspace.P_WORKSPACE_ROOT, old);
            deleteRecursively(base);
        }

        System.out.println("[TLUploadMigrationSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
