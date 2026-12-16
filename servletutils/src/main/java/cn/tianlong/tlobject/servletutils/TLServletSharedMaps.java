package cn.tianlong.tlobject.servletutils;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * Servlet 入口共享的 request/response/threadDatas 三张 Map 的原子获取/注册。
 * <p>多个入口（Dispatch/ServletFactory/Filter）可能并发 init 同一个 factory：
 * containsModule 与 registInfactory 之间必须互斥，否则各自创建不同 Map、后注册覆盖先注册，
 * 会造成本地引用与工厂表不一致。统一在 factory 上加锁完成“查已有或注册新表”。</p>
 */
final class TLServletSharedMaps {
    private TLServletSharedMaps() {
    }

    @SuppressWarnings("unchecked")
    static <V> Map<String, V> getExisting(TLObjectFactory factory, String name) {
        if (factory == null)
            return null;
        synchronized (factory) {
            if (!factory.containsModule(name))
                return null;
            Object existing = factory.getModule(name);
            if (existing instanceof Map)
                return (Map<String, V>) existing;
            factory.putLog("模块 " + name + " 已存在但不是 Map 类型，无法复用: "
                            + (existing == null ? "null" : existing.getClass().getName()),
                    LogLevel.ERROR, "servletInit");
            return null;
        }
    }

    static <V> Map<String, V> getOrRegister(TLObjectFactory factory, String name,
                                            int initialCapacity, String logTag) {
        if (factory == null)
            return null;
        synchronized (factory) {
            if (factory.containsModule(name)) {
                Object existing = factory.getModule(name);
                if (existing instanceof Map)
                    return castMap(existing);
                factory.putLog(logTag + ": 模块 " + name + " 已存在但不是 Map 类型，无法复用: "
                                + (existing == null ? "null" : existing.getClass().getName()),
                        LogLevel.ERROR, "servletInit");
                return null;
            }
            Map<String, V> map = new ConcurrentHashMap<>(initialCapacity);
            TLMsg registMsg = new TLMsg().setAction(FACTORY_REGISTINFACTORY)
                    .setParam(FACTORY_P_MODULENAME, name)
                    .setParam(INSTANCE, map);
            factory.putMsg(factory, registMsg);
            return map;
        }
    }

    @SuppressWarnings("unchecked")
    private static <V> Map<String, V> castMap(Object map) {
        return (Map<String, V>) map;
    }
}
