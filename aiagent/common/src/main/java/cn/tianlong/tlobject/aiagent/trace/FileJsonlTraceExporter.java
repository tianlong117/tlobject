package cn.tianlong.tlobject.aiagent.trace;

import com.google.gson.Gson;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/**
 * 本地 JSONL 导出器（2026-12-28）：每行一个 span JSON（{@link GenAiSpanMapper#map} 结构），
 * 便于离线检查/再转发。写失败只回调 warn，不影响业务。
 */
public class FileJsonlTraceExporter implements TLTraceExporter {

    private static final Gson GSON = new Gson();
    /** 单文件上限（H-57）：超过后轮转为 <file>.1（保留一份旧文件），防 JSONL 无界增长 */
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private final Path file;
    private final Consumer<String> warn;

    public FileJsonlTraceExporter(String filePath, Consumer<String> warn) {
        this.file = Paths.get(filePath == null || filePath.trim().isEmpty()
                ? "./data/traces/tlobject_trace_events.jsonl" : filePath.trim());
        this.warn = warn;
    }

    public Path getFile() { return file; }

    @Override
    public synchronized void export(TLTraceEvent event) {
        if (event == null) return;
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            String line = GSON.toJson(GenAiSpanMapper.map(event)) + "\n";
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            try {
                if (Files.exists(file) && Files.size(file) + bytes.length > MAX_BYTES) {
                    Path rotated = file.resolveSibling(file.getFileName() + ".1");
                    Files.move(file, rotated, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ignored) { /* 轮转失败不阻塞本次写入 */ }
            Files.write(file, bytes,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable t) {
            if (warn != null) warn.accept("trace jsonl export failed: " + t);
        }
    }
}
