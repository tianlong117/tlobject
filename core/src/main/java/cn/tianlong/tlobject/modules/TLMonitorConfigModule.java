package cn.tianlong.tlobject.modules;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.base.MyUncheckedExceptionhandler;
import cn.tianlong.tlobject.utils.TLDataUtils;

import java.io.File;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 创建日期：2018/7/1013:49
 * 描述:
 * 作者:tianlong
 */
/**
 *  模块配置文件监控，当被监控模块的配置文件发生修改，则出发模块重新加载配置文件。
 */

public class TLMonitorConfigModule extends TLBaseModule {
    protected TLMsg reloadMsg=createMsg().setAction("reloadConfig");
    protected Map<String,String> moduleConfigFiles;
    protected Map<String,Long> fileLasttime;
    /** 文件指纹（mtime+size+fileKey）：内容替换后 mtime 相同或更旧也能检测到变化 */
    protected Map<String,String> fileLastStamps;
    protected volatile boolean ifStop =false;
    protected volatile Thread checkThread;
    public TLMonitorConfigModule(){
        super();
    }
    public TLMonitorConfigModule(String name ){
        super(name);
    }
    public TLMonitorConfigModule(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }


    protected void initProperty(){
        super.initProperty();
        initModulesMap();
    }
    protected void initModulesMap(){
        moduleConfigFiles=new ConcurrentHashMap<>();
        fileLasttime=new ConcurrentHashMap<>();
        fileLastStamps=new ConcurrentHashMap<>();
        // 模块可能没有独立配置文件（configFile 为 null）；ConcurrentHashMap 禁 null value
        if (configFile != null) {
            moduleConfigFiles.put(name, configFile);
            fileLasttime.put(name, Long.valueOf(0));
        }
        // modules 未配置时只监听自身配置文件，而不是 NPE 掉整个模块启动
        String modulesStr = params == null ? null : params.get("modules");
        if(modulesStr ==null || modulesStr.trim().isEmpty())
            return;
        String modules[] = modulesStr.split(";");
        for(int i=0;i<modules.length;i++){
                modules[i]=modules[i].trim();
                if(modules[i].isEmpty())
                    continue;
                moduleConfigFiles.put(modules[i],"");
                fileLasttime.put(modules[i], Long.valueOf(0));
        }
    }

    @Override
    protected TLBaseModule init() {
        putMsg(this,createMsg().setAction("checkModules")
                .setSystemParam(IFTASKDEAMON,true)
                .setSystemParam(EXCEPTIONHANDLER,new MyUncheckedExceptionhandler(this,createMsg().setAction("restart")))
                .setWaitFlag(false));
        putLog("监听配置文件模块启动",LogLevel.DEBUG);
        return  this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        switch (msg.getAction()) {
            case"checkModules":
                ifStop=false;
                checkTask();
                break;
            case"stop":
                ifStop=true;
                break;
            case"restart":
                restart(fromWho,msg);
                break;
            default:
                ;
        }
        return null;
    }

    private void restart(Object fromWho, TLMsg msg) {
        Throwable e = (Throwable) msg.getParam("throwable");
        putLog("发生异常，监听配置文件模块重启",LogLevel.ERROR);
        if (e != null) {
            if (e instanceof Exception)
                putLog((Exception) e, LogLevel.ERROR, "restart");
            else
                putLog("监听配置模块重启异常: " + e, LogLevel.ERROR, "restart");
        } else
            putLog("restart without exception info", LogLevel.ERROR, "restart");
        init();
    }

    /** 解析检查周期（秒）的最大上限：一年（防止配置值导致不合理等待） */
    private static final int MAX_DELAY_SECONDS = 365 * 24 * 3600;

    /** 解析检查周期（秒）：缺省/非法值（非数字/<=0）回落默认，不再 NPE/NFE 逃出任务 */
    protected int resolveDelaySeconds(int defaultDelay) {
        Object delayObj = params == null ? null : params.get("delay");
        if (delayObj == null)
            return defaultDelay;
        int parsed = TLDataUtils.getIntParam(delayObj, -1);
        if (parsed > 0) {
            if (parsed > MAX_DELAY_SECONDS) {
                putLog("checkTask: delay 配置过大: " + delayObj + "，上限 " + MAX_DELAY_SECONDS + " 秒",
                        LogLevel.WARN, "checkTask");
                return MAX_DELAY_SECONDS;
            }
            return parsed;
        }
        putLog("checkTask: 非法 delay 配置: " + delayObj + "，使用默认 " + defaultDelay + " 秒",
                LogLevel.WARN, "checkTask");
        return defaultDelay;
    }

    protected void checkTask() {
        int delay = resolveDelaySeconds(10);
        int i =0 ;
        checkThread = Thread.currentThread();
        try {
        while (!ifStop){
            try {
                i++;
                // 用 TimeUnit.SECONDS.sleep(long) 避免 delay*1000 的 int 溢出
                java.util.concurrent.TimeUnit.SECONDS.sleep(delay);
                if(i >=10)
                {
                    putLog("监听模块工作中。。。。",LogLevel.DEBUG,"runing");
                    i=0;
                }
                checkModules();
            } catch (InterruptedException e) {
                // 中断来自线程池 shutdownNow / destroy：退出循环，不能再 init() 重投任务
                // （中断标志被重新置位会让下一轮 sleep 立即抛异常，形成紧循环不断新增监听任务）
                Thread.currentThread().interrupt();
                putLog("config monitor interrupted, exit",LogLevel.DEBUG,"exception1");
                break;
            } catch (Throwable t) {
                // 单轮检查异常（IO/解析/配置）不能逃出循环打崩/关停监听任务；记录后继续下一轮
                if (t instanceof Exception)
                    putLog((Exception) t, LogLevel.ERROR, "checkTask");
                else
                    putLog("checkTask 异常: " + t, LogLevel.ERROR, "checkTask");
            }
        }
        } finally {
            if (checkThread == Thread.currentThread())
                checkThread = null;
        }
        putLog("配置文件监听结束",LogLevel.DEBUG);
    }
    protected void checkModules() {
     for (String moduleName:moduleConfigFiles.keySet())
     {
       if(ifStop==true)
           return;
        String configFile=moduleConfigFiles.get(moduleName);
        if(configFile==null)
            continue;
        if(configFile.equals(""))
        {
           TLBaseModule module= (TLBaseModule) getModuleInFactory(moduleName);
           if(module!=null)
           {
               configFile=module.getConfigFile();
               if(configFile==null || configFile.isEmpty())
                   continue;
           }
           else
               continue;
        }

        Long lasttime=fileLasttime.get(moduleName);
        if(lasttime==null)
            continue;
        // 指纹比较（mtime+size+fileKey，!= 而非 >）：文件被替换后时间戳相同或更旧也能触发重载
        String lastStamp = fileLastStamps.get(moduleName);
        String nowStamp = fileStamp(configFile);
        if (nowStamp == null)
            continue;
        if (lastStamp == null || lastStamp.isEmpty()) {
            fileLastStamps.put(moduleName, nowStamp);
            Long nowTime = fileModifiedTime(configFile);
            if (nowTime != null)
                fileLasttime.put(moduleName, nowTime);
            continue;
        }
        if (!nowStamp.equals(lastStamp)) {
            fileLastStamps.put(moduleName, nowStamp);
            Long nowTime = fileModifiedTime(configFile);
            if (nowTime != null)
                fileLasttime.put(moduleName, nowTime);
            // 每模块一份独立消息：复用同一 reloadMsg 实例会被 putMsg 就地改写上下文/注入系统参数
            putMsg(moduleName, createMsg().setAction("reloadConfig"));
        }
     }
    }
    protected Long checkFileTime(String moduleConfigFile, Long lastTime) {
        Long newTime = fileModifiedTime(moduleConfigFile);
        if(newTime ==null)
            return Long.valueOf(0);
        if(newTime >lastTime)
            return newTime;
        else
            return Long.valueOf(0);
    }

    private File resolveConfigFile(String configFile) {
        if (configFile == null || configFile.isEmpty())
            return null;
        File file = new File(configFile);
        if (file.isFile())
            return file;
        if (moduleFactory != null) {
            String realPath = moduleFactory.getConfigRealPath(configFile);
            if (realPath != null) {
                File real = new File(realPath);
                if (real.isFile())
                    return real;
            }
        }
        // 兼容 setFileInputStream 的类路径回退加载场景
        URL res = TLBaseModule.class.getResource(configFile);
        if (res != null) {
            try {
                File clazzFile = new File(res.toURI());
                if (clazzFile.isFile())
                    return clazzFile;
            } catch (Exception ignored) {
                // URI 转换失败按"不可监控"处理
            }
        }
        return null;
    }

    /** 文件指纹：mtime + 文件大小 + fileKey（inode/文件索引）；不可监控返回 null */
    private String fileStamp(String configFile) {
        File file = resolveConfigFile(configFile);
        if (file == null)
            return null;
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            Object key = attrs.fileKey();
            return attrs.lastModifiedTime().toMillis() + ":" + attrs.size() + ":"
                    + (key == null ? "" : key.toString());
        } catch (Exception e) {
            if (!file.isFile())
                return null;
            return file.lastModified() + ":" + file.length() + ":";
        }
    }

    /**
     * 配置文件最后修改时间（毫秒）；文件不存在/解析不到返回 null。
     * <p>配置按文件系统路径加载，此前只用 {@code getResource} 查类路径——文件系统配置
     * 恒为 null，首次时间戳永远记录不上，整个变更监控是死功能。</p>
     */
    private Long fileModifiedTime(String configFile) {
        File file = resolveConfigFile(configFile);
        return file == null ? null : file.lastModified();
    }
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        ifStop=true;
        Thread t = checkThread;
        if (t != null && t != Thread.currentThread()) {
            try { t.interrupt(); } catch (Exception ignored) { }
        }
        return super.destroy(fromWho, msg);
    }

}
