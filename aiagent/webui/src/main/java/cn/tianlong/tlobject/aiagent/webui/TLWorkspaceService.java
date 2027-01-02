package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.aiagent.TLUserWorkspace;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 工作空间文件管理（管理页面用）：按目录浏览、建文件夹、删除文件/文件夹（文件夹递归删除）。
 *
 * <p>安全边界与下载一致：只允许 {@code workspace/{userId}} 内、真实路径仍在 workspace 的
 * 普通文件/目录；不跟随软链（目录项用 NOFOLLOW_LINKS 跳过 symlink，路径用 realpath 校验）。
 * 目录浏览只列当前目录的直接子项（文件 + 文件夹），子文件夹点进去再看；单层最多
 * {@link #MAX_ENTRIES} 条。
 */
public final class TLWorkspaceService {

    public static final int MAX_ENTRIES = 2000;

    private TLWorkspaceService() { }

    public static final class Listing {
        public final String dir;       // 当前目录相对 workspace 根（"" = 根）
        public final String parent;    // 上级目录相对根（"" = 根）
        public final List<Map<String, Object>> entries;
        public final boolean truncated;
        Listing(String dir, String parent, List<Map<String, Object>> entries, boolean truncated) {
            this.dir = dir;
            this.parent = parent;
            this.entries = entries;
            this.truncated = truncated;
        }
    }

    /** 兼容旧调用：列 workspace 根。 */
    public static Listing list(String userId) {
        return list(userId, "");
    }

    /**
     * 列当前目录直接子项（文件夹 + 普通文件），目录在前、名称排序。
     * dir 为空 = workspace 根；越权/不存在/不是目录返回 null。
     */
    public static Listing list(String userId, String rawDir) {
        Path dir = resolveDir(userId, rawDir);
        if (dir == null) {
            // 新用户还没产生任何文件（workspace 根不存在）：管理页首次打开应为空列表，
            // 不是“加载失败”。只在列根目录时如此；指定子目录不存在仍返回 null。
            if (userId != null && (rawDir == null || rawDir.trim().isEmpty())
                    && !Files.exists(TLUserWorkspace.userRoot(userId), LinkOption.NOFOLLOW_LINKS)) {
                return new Listing("", "", new ArrayList<>(), false);
            }
            return null;
        }
        Path root;
        try {
            root = TLUserWorkspace.userRoot(userId).toRealPath();
        } catch (Exception e) {
            return null;
        }
        String dirRel = rel(root, dir);
        String parentRel = dirRel.isEmpty() ? "" : rel(root, dir.getParent());
        List<Map<String, Object>> entries = new ArrayList<>();
        try (Stream<Path> children = Files.list(dir)) {
            children.forEach(p -> {
                try {
                    String name = p.getFileName() == null ? "" : p.getFileName().toString();
                    if (name.isEmpty() || Files.isSymbolicLink(p)) return;   // 不列 symlink，防逃逸
                    boolean isDir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
                    boolean isFile = Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
                    if (!isDir && !isFile) return;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", isDir ? "dir" : "file");
                    m.put("path", rel(root, p));
                    m.put("name", name);
                    if (isFile) m.put("size", Files.size(p));
                    m.put("mtime", Files.getLastModifiedTime(p).toMillis());
                    entries.add(m);
                } catch (Exception ignored) {
                    // 列目录期间被删/无权限：跳过该条
                }
            });
        } catch (Exception ignored) {
            // 目录遍历失败：按空列表返回
        }
        entries.sort((a, b) -> {
            boolean ad = "dir".equals(a.get("type")), bd = "dir".equals(b.get("type"));
            if (ad != bd) return ad ? -1 : 1;
            return String.valueOf(a.get("name"))
                    .compareToIgnoreCase(String.valueOf(b.get("name")));
        });
        boolean truncated = entries.size() > MAX_ENTRIES;
        List<Map<String, Object>> result = truncated
                ? new ArrayList<>(entries.subList(0, MAX_ENTRIES)) : entries;
        return new Listing(dirRel, parentRel, result, truncated);
    }

    /** 解析当前用户 workspace 内目录（realpath 校验）；空 = 根；非目录/越权返回 null。 */
    public static Path resolveDir(String userId, String rawDir) {
        if (userId == null) return null;
        Path root = TLUserWorkspace.userRoot(userId);
        if (!Files.isDirectory(root)) return null;
        Path p;
        try {
            p = (rawDir == null || rawDir.trim().isEmpty())
                    ? root : root.resolve(rawDir.trim()).normalize();
        } catch (Exception e) {
            return null;
        }
        try {
            Path realRoot = root.toRealPath();
            Path real = p.toRealPath();
            if (!real.startsWith(realRoot)) return null;
            if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) return null;
            return real;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析目录，根目录不存在时按需创建；指定子目录不自动创建（不存在返回 null）。
     * 用于新用户首次上传/建文件夹——workspace 根还没建时不应报“目录无权访问”。
     */
    public static Path ensureDir(String userId, String rawDir) {
        Path dir = resolveDir(userId, rawDir);
        if (dir != null) return dir;
        if (userId == null || (rawDir != null && !rawDir.trim().isEmpty())) return null;
        try {
            Files.createDirectories(TLUserWorkspace.userRoot(userId));
        } catch (Exception e) {
            return null;
        }
        return resolveDir(userId, "");
    }

    /** 在当前目录下建文件夹；name 必须是单段名（拒绝 / \ . ..），已存在/非法返回 null。 */
    public static Path mkdir(String userId, String rawDir, String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.isEmpty() || ".".equals(n) || "..".equals(n)
                || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0 || n.indexOf('\0') >= 0)
            return null;
        // M-U6：Windows 非法文件名字符与保留尾点/空格在进 resolve 前直接拒绝（旧实现在
        // parent.resolve(n) 抛 InvalidPathException 穿成 500，契约应返回 null）
        if (n.indexOf('<') >= 0 || n.indexOf('>') >= 0 || n.indexOf(':') >= 0
                || n.indexOf('"') >= 0 || n.indexOf('|') >= 0 || n.indexOf('?') >= 0
                || n.indexOf('*') >= 0 || n.endsWith("."))
            return null;
        Path parent = ensureDir(userId, rawDir);
        if (parent == null) return null;
        Path target = parent.resolve(n).normalize();
        if (!parent.equals(target.getParent())) return null;   // 防多段名
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            Files.createDirectory(target);
            return target;
        } catch (Exception e) {
            return null;
        }
    }

    /** 删除当前用户 workspace 内的普通文件；目录/越权/不存在返回 false。 */
    public static boolean delete(String userId, String rawPath) {
        if (userId == null || rawPath == null || rawPath.trim().isEmpty()) return false;
        File f = TLDownloadService.resolve(userId, rawPath);
        if (f == null) return false;
        try {
            Path p = f.toPath();
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) return false;
            Files.delete(p);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 批量删除：逐条走同一安全校验；返回成功删除条数（部分失败不影响其余）。 */
    public static int deleteAll(String userId, List<String> paths) {
        if (paths == null || paths.isEmpty()) return 0;
        int deleted = 0;
        for (String p : paths) if (delete(userId, p)) deleted++;
        return deleted;
    }

    /**
     * 删除文件或文件夹（仅管理页「删除文件夹」使用；文件夹递归删除其全部内容，
     * 不跟随 symlink）。workspace 根本身不可删；越权/不存在返回 false。
     */
    public static boolean deleteEntry(String userId, String rawPath) {
        Path p = resolveEntry(userId, rawPath);
        if (p == null) return false;
        try {
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(p);
                return true;
            }
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return deleteTree(p);
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 解析 workspace 内的文件或文件夹（真实路径校验）；根目录本身、越权、不存在返回 null。
     * 相对路径先按进程 CWD、再按 workspace 根解析（与 {@link TLDownloadService} 同口径）。
     */
    public static Path resolveEntry(String userId, String rawPath) {
        if (userId == null || rawPath == null || rawPath.trim().isEmpty()) return null;
        Path root = TLUserWorkspace.userRoot(userId);
        if (!Files.isDirectory(root)) return null;
        String text = rawPath.trim();
        try {
            Path realRoot = root.toRealPath();
            List<Path> candidates = new ArrayList<>();
            Path p = Paths.get(text);
            if (p.isAbsolute()) {
                candidates.add(p.normalize());
            } else {
                candidates.add(p.toAbsolutePath().normalize());   // CWD 相对（人工传入 workspace\x 形式）
                candidates.add(root.resolve(text).normalize());   // workspace 相对（页面传入）
            }
            for (Path candidate : candidates) {
                if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
                if (Files.isSymbolicLink(candidate)) continue;    // 不删链接目标
                Path real = candidate.toRealPath();
                if (real.startsWith(realRoot) && !real.equals(realRoot)) return real;
            }
        } catch (Exception | java.io.IOError ignored) {
            // 非法路径 / toRealPath 失败 / 盘符相对路径（Error 族）：一律不可删
        }
        return null;
    }

    /** 自底向上递归删除；symlink 按普通条目删除（不跟随）。
     *  Windows junction（JDK 的 isSymbolicLink=false）必须靠 preVisitDirectory 的
     *  toRealPath 复核拦住——否则 walkFileTree 会下钻并删掉链接目标（树外）的文件。 */
    private static boolean deleteTree(Path dir) {
        final boolean[] ok = {true};
        final Path realTreeRoot;
        try {
            realTreeRoot = dir.toRealPath();
        } catch (IOException e) {
            return false;
        }
        try {
            final java.util.Set<Path> skippedDirs = new java.util.HashSet<>();
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                    if (d.equals(dir)) return FileVisitResult.CONTINUE;
                    try {
                        Path real = d.toRealPath();
                        if (!real.startsWith(realTreeRoot) || real.equals(realTreeRoot)) {
                            // 指向树外的 junction/链接：不递归、不删目标；链接条目本身在这里删除
                            //（Windows junction 必须 RemoveDirectory；Files.delete 删链接不删目标）。
                            // 不在 postVisitDirectory 删：SKIP_SUBTREE 后父目录删除会因链接仍在而失败。
                            skippedDirs.add(d);
                            try { Files.delete(d); } catch (IOException e) { ok[0] = false; }
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    } catch (IOException e) {
                        ok[0] = false;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try { Files.delete(file); } catch (IOException e) { ok[0] = false; }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    ok[0] = false;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) {
                    if (skippedDirs.contains(d)) return FileVisitResult.CONTINUE;
                    if (exc != null) {
                        ok[0] = false;
                        return FileVisitResult.CONTINUE;
                    }
                    try { Files.delete(d); } catch (IOException e) { ok[0] = false; }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return false;
        }
        return ok[0];
    }

    /** 相对 workspace 根的路径（统一 /，根返回 ""）。 */
    private static String rel(Path root, Path p) {
        try {
            return root.relativize(p).toString().replace('\\', '/');
        } catch (Exception e) {
            return "";
        }
    }
}
