package cn.tianlong.tlobject.base;

/**
 * 标记模块在工厂关闭（{@link TLObjectFactory#destroyModule()}）时排在普通模块之后、日志模块之前销毁。
 *
 * <p>典型实现：HTTP 服务器模块（Jetty / Tomcat）。服务器 {@code destroy → doStop()} 会等待在途请求排空
 * （{@code TLServletDispatch.getNowRequestNumber()} 归零，上限 180s），而 SSE 等长连接请求线程阻塞在
 * {@code awaitClosed()}，只有业务模块（如 webui）destroy 时关闭 SSE 通道才会释放。若按
 * {@code ConcurrentHashMap} 的哈希桶顺序先销毁服务器（表扩容重排后可能发生），会一直等到 180s 超时。</p>
 *
 * <p>实现本接口后 {@code destroyModule()} 固定分三段销毁：普通模块 → {@code IShutdownLast} 模块 → 日志模块。</p>
 */
public interface IShutdownLast {
}
