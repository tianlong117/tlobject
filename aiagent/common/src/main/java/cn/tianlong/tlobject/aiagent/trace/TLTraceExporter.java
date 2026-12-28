package cn.tianlong.tlobject.aiagent.trace;

/** trace 导出器 SPI（2026-12-28）：实现必须 fail-open（绝不向调用方抛异常）。 */
public interface TLTraceExporter {
    void export(TLTraceEvent event);

    default void close() { }
}
