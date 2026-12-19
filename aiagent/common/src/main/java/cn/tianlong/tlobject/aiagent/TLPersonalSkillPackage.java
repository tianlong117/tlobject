package cn.tianlong.tlobject.aiagent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 个人 Skill 上传包（zip）的安全校验与解压。
 *
 * <p>只接受 SKILL.md + scripts/ 下的受支持脚本；拒绝路径穿越、绝对路径、盘符名、
 * 超量文件与超大内容。解压到调用方给定的临时目录，由服务校验通过后原子替换到正式目录。</p>
 */
public class TLPersonalSkillPackage {

    public static class Extracted {
        public Path tempDir;
        public Path skillRoot;
        public String description;
        public String detectedName;
    }

    public static Extracted extractAndValidate(byte[] zipBytes, Path tempParent,
                                               int maxZipBytes, int maxFiles, long maxFileBytes)
            throws IOException {
        if (zipBytes == null || zipBytes.length == 0)
            throw new IllegalArgumentException("zip 内容为空");
        if (zipBytes.length > maxZipBytes)
            throw new IllegalArgumentException("zip 过大（上限 " + maxZipBytes + " 字节）");
        Files.createDirectories(tempParent);
        Path tempDir = Files.createTempDirectory(tempParent, "skill-");
        boolean ok = false;
        try {
            long maxTotal = Math.max(maxZipBytes * 4L, 4L * 1024 * 1024);
            long total = 0L;
            int count = 0;
            byte[] buf = new byte[8192];
            try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    count++;
                    if (count > maxFiles)
                        throw new IllegalArgumentException("zip 文件数超限（上限 " + maxFiles + "）");
                    String rawName = entry.getName();
                    if (rawName == null || rawName.isEmpty())
                        throw new IllegalArgumentException("zip 条目名为空");
                    String name = rawName.replace('\\', '/');
                    if (name.startsWith("/") || name.contains(":"))
                        throw new IllegalArgumentException("zip 含绝对路径: " + rawName);
                    for (String seg : name.split("/")) {
                        if ("..".equals(seg) || ".".equals(seg))
                            throw new IllegalArgumentException("zip 含非法路径段: " + rawName);
                    }
                    if (entry.isDirectory()) continue;
                    Path target = tempDir.resolve(name).normalize();
                    if (!target.startsWith(tempDir))
                        throw new IllegalArgumentException("zip 条目越界: " + rawName);
                    Files.createDirectories(target.getParent());
                    long fileBytes = 0L;
                    try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            fileBytes += n;
                            total += n;
                            if (fileBytes > maxFileBytes)
                                throw new IllegalArgumentException("zip 单文件过大: " + rawName);
                            if (total > maxTotal)
                                throw new IllegalArgumentException("zip 解压总大小超限");
                            bos.write(buf, 0, n);
                        }
                        Files.write(target, bos.toByteArray());
                    }
                }
            }
            if (count == 0) throw new IllegalArgumentException("zip 为空");

            Path root = findSkillRoot(tempDir);
            if (root == null)
                throw new IllegalArgumentException("zip 中未找到 SKILL.md（需在根目录或唯一子目录下）");
            Path skillMd = root.resolve("SKILL.md");
            if (!Files.isRegularFile(skillMd))
                throw new IllegalArgumentException("缺少 SKILL.md");
            Path scriptsDir = root.resolve("scripts");
            if (!Files.isDirectory(scriptsDir))
                throw new IllegalArgumentException("缺少 scripts 目录");
            List<Path> scripts = TLToolManager.findUsableScripts(scriptsDir);
            if (scripts.isEmpty())
                throw new IllegalArgumentException("scripts 下没有受支持的脚本（支持 "
                        + ".py/.sh/.js/.mjs/.rb/.pl/.ps1/.bat/.cmd/.r/.lua）");

            // 只允许 SKILL.md、根目录 md、scripts 下直接脚本文件；拒绝其他文件/子目录
            List<Path> files = new ArrayList<>();
            try (java.util.stream.Stream<Path> st = Files.walk(root)) {
                st.forEach(p -> { if (Files.isRegularFile(p)) files.add(p); });
            }
            for (Path f : files) {
                Path rel = root.relativize(f);
                String relStr = rel.toString().replace('\\', '/');
                if ("SKILL.md".equals(relStr)) continue;
                if (rel.getNameCount() == 1 && relStr.toLowerCase(Locale.ROOT).endsWith(".md")) continue;
                if (rel.getNameCount() == 2 && "scripts".equals(rel.getName(0).toString())) {
                    String fn = rel.getFileName().toString().toLowerCase(Locale.ROOT);
                    int dot = fn.lastIndexOf('.');
                    boolean supported = false;
                    if (dot >= 0) {
                        String ext = fn.substring(dot);
                        for (String known : new String[]{".py", ".sh", ".bash", ".js", ".mjs", ".rb",
                                ".pl", ".ps1", ".bat", ".cmd", ".r", ".lua"}) {
                            if (known.equals(ext)) { supported = true; break; }
                        }
                    }
                    if (supported) continue;
                }
                throw new IllegalArgumentException("zip 含不允许的文件: " + relStr
                        + "（只允许 SKILL.md、根目录 .md 与 scripts/ 下的受支持脚本）");
            }
            // 空目录也拒绝（如 scripts 下嵌套目录）
            try (java.util.stream.Stream<Path> st = Files.walk(root)) {
                boolean badDir = st.filter(Files::isDirectory).anyMatch(d ->
                        !d.equals(root) && !d.equals(scriptsDir));
                if (badDir) throw new IllegalArgumentException("zip 含不允许的子目录（仅支持 scripts/）");
            }

            String content = new String(Files.readAllBytes(skillMd), StandardCharsets.UTF_8);
            String desc = TLMdFileLoader.parseFrontmatterDescription(content);
            if (desc == null || desc.trim().isEmpty())
                throw new IllegalArgumentException("SKILL.md 缺少 frontmatter description");

            Extracted out = new Extracted();
            out.tempDir = tempDir;
            out.skillRoot = root;
            out.description = desc.trim();
            out.detectedName = root.equals(tempDir) ? null : root.getFileName().toString();
            ok = true;
            return out;
        } finally {
            if (!ok) deleteRecursively(tempDir);
        }
    }

    private static Path findSkillRoot(Path tempDir) {
        if (Files.isRegularFile(tempDir.resolve("SKILL.md"))) return tempDir;
        if (!Files.isDirectory(tempDir)) return null;
        List<Path> candidates = new ArrayList<>();
        try (java.util.stream.Stream<Path> st = Files.list(tempDir)) {
            st.forEach(p -> {
                if (Files.isDirectory(p) && Files.isRegularFile(p.resolve("SKILL.md")))
                    candidates.add(p);
            });
        } catch (IOException ignored) {}
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    public static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> st = Files.walk(dir)) {
            st.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
