package cn.tianlong.tlobject.network.server.websocket;


import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLDataUtils;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.GlobalEventExecutor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;


public class TLWebSocketServer extends TLBaseServer {
    protected Map<String, Channel> channels = new ConcurrentHashMap<String, Channel>();
    protected Gson gson = new GsonBuilder().serializeNulls().create();
    protected SSLContext sslContext = null;
    protected String sslCerFile;
    private String sslCerFilePwd;
    private long clientIdleTime =10L;    // 客户idle 间隔
    /** 单个 WebSocket 帧上限，默认沿用 Netty 的 65536；外部客户端发大 JSON/base64 时需调大 */
    protected int maxFramePayloadLength = 65536;
    /** 分片消息重组后的总长上限：原来没有聚合器，ContinuationWebSocketFrame 被静默丢弃 → 分片消息必丢 */
    protected int maxFrameContentLength = 1048576;
    /**
     * 客户端消息/认证处理线程池：这些链路是同步阻塞的（业务处理里可能有 20~60s 的
     * 等待/文件传输/DB 认证），不能在 Netty event loop 线程上执行——否则少量慢请求
     * 就会卡死整条 loop 上所有连接。
     */
    protected java.util.concurrent.ExecutorService clientMsgExecutor;
    protected int clientMsgThreads = 16;
    protected int clientMsgQueueSize = 1024;

    public TLWebSocketServer(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        so_BackLog = 1024;
    }
    @Override
    protected void initProperty() {
        super.initProperty();
        if(params!=null  ){
            if( params.get(SSL_SCERFILE)!=null)
                sslCerFile =params.get(SSL_SCERFILE);
            if( params.get(SSL_SCERFILE_PWD)!=null)
                sslCerFilePwd =params.get(SSL_SCERFILE_PWD);
            if( params.get("clientIdleTime")!=null)
                clientIdleTime =Long.parseLong(params.get("clientIdleTime"));
            if( params.get("maxFramePayloadLength")!=null)
                maxFramePayloadLength =Integer.parseInt(params.get("maxFramePayloadLength"));
            if( params.get("maxFrameContentLength")!=null)
                maxFrameContentLength =Integer.parseInt(params.get("maxFrameContentLength"));
            if( params.get("clientMsgThreads")!=null)
                clientMsgThreads = Math.max(1, Integer.parseInt(params.get("clientMsgThreads").trim()));
            if( params.get("clientMsgQueueSize")!=null)
                clientMsgQueueSize = Math.max(1, Integer.parseInt(params.get("clientMsgQueueSize").trim()));
        }
    }

    /** 提交客户端消息/认证任务到业务线程池；执行器未就绪、已关闭或队列满返回 false */
    protected boolean submitClientTask(Runnable task) {
        if (task == null) return false;
        java.util.concurrent.ExecutorService ex = clientMsgExecutor;
        if (ex == null || ex.isShutdown()) return false;
        try {
            ex.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            putLog("websocket 客户端任务队列已满/已关闭，丢弃本次任务", LogLevel.WARN, "submitClientTask");
            return false;
        }
    }

    @Override
    protected TLMsg stop(Object fromWho, TLMsg msg) {
        java.util.concurrent.ExecutorService ex = clientMsgExecutor;
        clientMsgExecutor = null;
        if (ex != null) ex.shutdownNow();
        return super.stop(fromWho, msg);
    }
    @Override
    protected TLBaseModule init(){
        super.init();
        if(sslCerFile!=null && !sslCerFile.isEmpty())
        {
            try {
                String path = TLWebSocketServer.class.getResource(sslCerFile).getFile();
                sslContext = SslUtil.createSSLContext("JKS", path, sslCerFilePwd);
            } catch (Exception e) {
                // 不能因为一个模块的证书/口令配错就杀整个进程（且 exit(0) 还会让外部以为正常退出）；
                // 返回 null 让本模块启动失败，由框架记录错误
                putLog("ssl初始化错误，检查文件及口令是否正确文件:"+sslCerFile,LogLevel.ERROR,"init");
                putLog(e,LogLevel.ERROR,"init");
                putLog("SSL 初始化失败：WebSocket 服务器模块拒绝启动",LogLevel.ERROR,"init");
                return null;
            }
        }
        final String tname = "ws-clientmsg-" + (serverName != null ? serverName : name) + "-";
        final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);
        clientMsgExecutor = new java.util.concurrent.ThreadPoolExecutor(
                clientMsgThreads, clientMsgThreads, 60L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(clientMsgQueueSize),
                r -> {
                    Thread t = new Thread(r, tname + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        return this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case SOCKETSERVER_PUTTOCLIENT :
                returnMsg = putToClient(fromWho, msg);
                break;
            case SOCKETSERVER_GETCHANNEL:
                returnMsg = getChannel(fromWho, msg);
                break;
            case "closeChannel":
                returnMsg = closeChannel(fromWho, msg);
                break;
            default:
                returnMsg = super.checkMsgAction(fromWho, msg);
        }
        return returnMsg;
    }

    private TLMsg getChannel(Object fromWho, TLMsg msg) {
       Object  channelName =  msg.getParam(NETTY_CHANNEL);
        ArrayList<Channel> userChannels =new ArrayList<>();
        if (channelName == null)
        {
            for (String cName : channels.keySet())
            {
                Channel channel = channels.get(cName);
                if(channel ==null)
                    continue;
                userChannels.add(channel);
            }  
        }
        else if (channelName instanceof String)
        {
            Channel channel = channels.get(channelName);
            if(channel ==null)      // 与上面两个分支一致地跳过 null，避免把 null 塞进列表传出去
                return null;
            userChannels.add(channel);
        }
        else if (channelName instanceof String[])
        {
            for (int i = 0; i < ((String[])channelName).length; i++) {
                Channel channel = channels.get(((String[])channelName)[i]);
                if(channel ==null)
                    continue;
                userChannels.add(channel);
            }
        }
        return createMsg().setParam(NETTY_CHANNELOBJ,userChannels);
    }

    public boolean login(TLMsg loginMsg,Channel clientChannel){
        // "最大 N 个"：已有 N 个连接时就不能再接受第 N+1 个（原来用 > 会多放进来一个）
        if(maxClient > 0 && currentChannelNumbs.intValue() >= maxClient)
            return false ;
        TLMsg authMsg = createMsg().setMsgId(USERMANAGER_LOGIN).setArgs(loginMsg.getArgs()).setParam(USERMANAGER_P_SERVERNAME,serverName);
        TLMsg returnMsg = clientMsgHandler.getMsg(this, authMsg);
         if (returnMsg != null) {
            String channelName = (String) loginMsg.getParam(USERMANAGER_P_USERCHANNEL);
            channels.put(channelName, clientChannel);
             currentChannelNumbs.incrementAndGet();
            return true;
        } else
            return false;
    }
    public void handleClientMsg(TLMsg handleMsg,  Channel clientChannel) {
        TLMsg returnMsg = clientMsgHandler.getMsg(this, handleMsg);
        if (returnMsg != null  && TLDataUtils.parseBoolean(returnMsg.getSystemParam(SOCKETSERVER_R_IFRETURN),false))
        {
             HashMap<String, Object> serverData = returnMsg.getArgs();
            if(serverData !=null && !serverData.isEmpty())
            {
                String jsonString = safeToJson(serverData);
                TextWebSocketFrame tws = new TextWebSocketFrame(jsonString);
                clientChannel.writeAndFlush(tws);
                putLog(serverName+" 服务器发送:" + clientChannel.remoteAddress().toString() +" " +jsonString, LogLevel.DEBUG, "handleClientMsg");
            }
        }
    }

    /**
     * 回执序列化：业务返回值里常带 TLMsg/IObject/Channel 等对象引用，
     * Gson 直接序列化会展开 Netty 内部结构产生巨大 JSON，甚至 StackOverflow。
     * 只保留可安全序列化的标量/集合字段，失败时返回错误 JSON 而不是打挂回执线程。
     */
    private String safeToJson(Map<String, Object> data) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : data.entrySet()) {
            String key = e.getKey();
            if ("domsg".equals(key) || "dmsg".equals(key) || "socketClient".equals(key)
                    || "webSocket".equals(key) || "channel".equals(key)
                    || "channelObject".equals(key) || "taskInstance".equals(key))
                continue;
            Object v = e.getValue();
            if (v instanceof TLMsg || v instanceof IObject || v instanceof Channel || v instanceof ByteBuf)
                continue;
            filtered.put(key, v);
        }
        try {
            return gson.toJson(filtered);
        } catch (StackOverflowError | RuntimeException ex) {
            putLog("handleClientMsg: JSON serialize failed: " + ex, LogLevel.ERROR, "handleClientMsg");
            return "{\"error\":\"serialize_failed\"}";
        }
    }

    public String getUserByChannel(String channel) {
        TLMsg userReturnMsg = putMsg(clientMsgHandler, createMsg().setAction(USERMANAGER_GETUSERBYCHANNEL).setParam(USERMANAGER_P_USERCHANNEL, channel));
        return (String) userReturnMsg.getParam(USERMANAGER_P_USERID);
    }

    protected TLMsg closeChannel(Object fromWho, TLMsg msg) {
        Object channels =msg.getParam(NETTY_CHANNEL);
       if(channels  instanceof String)
           closeChannel((String)channels );
       else if(channels  instanceof List){
           for(String channel : (List<String>)channels)
               closeChannel(channel );
       }
        return null;
    }
    protected void closeChannel(String channelName) {
        // 用 remove 的返回值判定：原来先 get 再 remove 再无条件递减，
        // 若期间 channelInactive 已把条目摘走，这里的 get 是过期读 → 计数被多减一次。
        // remove 本身是原子的，摘到才计数。close 触发的 channelInactive 会因为条目已摘除而不再重复减。
        Channel channel = channels.remove(channelName);
        if (channel != null) {
            currentChannelNumbs.decrementAndGet() ;
            channel.close();
        }
    }
    protected TLMsg putToClient(Object fromWho, TLMsg msg) {
        Object chanaelName = msg.getParam(NETTY_CHANNEL);
        int result = 0;
        Object content = msg.getParam(MSG_CONTENT);
        Object tws ;
        if (content instanceof String)
            tws = new TextWebSocketFrame((String) content);
        else if (content instanceof  ByteBuf)
            tws = new BinaryWebSocketFrame((ByteBuf) content);
        else {
            // 与 handleClientMsg 同款：业务返回值里可能夹带 TLMsg/Channel 等对象引用，
            // 直接 gson.toJson 会展开 Netty 内部结构产生巨大 JSON 甚至 StackOverflow
            try {
                tws = new TextWebSocketFrame(content instanceof Map
                        ? safeToJson((Map<String, Object>) content)
                        : gson.toJson(content));
            } catch (StackOverflowError | RuntimeException ex) {
                putLog("putToClient: JSON serialize failed: " + ex, LogLevel.ERROR, "putToClient");
                tws = new TextWebSocketFrame("{\"error\":\"serialize_failed\"}");
            }
        }
        if (chanaelName == null)
        {
            result = putALlToClient(tws);
            putLog(serverName+" 服务器广播发送:"+result+"内容:"+ String.valueOf(content), LogLevel.DEBUG, "handleClientMsg");
        }
        else if (chanaelName instanceof String)
        {
            result = putSingleToClient(tws, (String) chanaelName);
            putLog(serverName+" 服务器发送:" +result+"通道:"+ chanaelName +" " +String.valueOf(content), LogLevel.DEBUG, "handleClientMsg");
        }
        else if (chanaelName instanceof String[])
        {
            result = putGroupToClient(tws, (String[]) chanaelName);
            putLog(serverName+" 服务器发送:" +result+"通道:"
                    + java.util.Arrays.toString((String[]) chanaelName) +" " +String.valueOf(content),
                    LogLevel.DEBUG, "handleClientMsg");
        }
        return createMsg().setParam(RESULT, result);
    }

    protected void removeChannel(String chanaelName) {
        // containsKey + remove 是 check-then-act：并发时（业务线程与 event loop）两个线程都判 true，
        // 后到的 remove 返回 null 却仍递减 → 计数多减 + 重复发 logout。用 remove 的返回值判定。
        if(channels.remove(chanaelName) != null)
        {
            currentChannelNumbs.decrementAndGet() ;
            TLMsg clientMsg = createMsg().setMsgId("logout").setParam(USERMANAGER_P_USERCHANNEL, chanaelName).setParam(USERMANAGER_P_SERVERNAME,serverName);;
            clientMsgHandler.getMsg(this, clientMsg);
        }
    }
    protected int putALlToClient(Object tws) {
        ChannelGroup group = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        for (Channel channel : channels.values()) {
            // 并发 remove 时 get/value 都可能拿到 null；ChannelGroup.add(null) 会抛 NPE
            if (channel != null)
                group.add(channel);
        }
        group.writeAndFlush(tws);
        return group.size();
    }

    protected int putSingleToClient(Object tws, String channelName) {
        Channel channel = channels.get(channelName);
        if(channel ==null)
            return 0;
        Boolean isWrite ;
        // 原来这里没有 sleep、没有重试上限：通道持续不可写时调用线程 100% CPU 自旋、永远卡住。
        // 与 putBinaryToChannel 对齐，加退避与上限，超时如实返回 0。
        int retries = 0;
        do{
            if(!channel.isActive())
            {
                removeChannel(channelName)  ;
                return 0;
            }
            isWrite =channel.isWritable();
            if(isWrite ==true)
                channel.writeAndFlush(tws);
            else if (++retries >= 100)
                return 0;
            else {
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return 0;
                }
            }
        }while (isWrite==false);
        return 1;
    }

    protected int putGroupToClient(Object tws, String[] channelName) {
        ChannelGroup group = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        int numb=0;
        for (int i = 0; i < channelName.length; i++) {
            Channel channel = channels.get(channelName[i]);
            if(channel ==null)
                continue;
            else
            {
                group.add(channel);
                numb ++ ;
            }
        }
        if(numb > 0)
           group.writeAndFlush(tws);
        return numb;
    }

    @Override
    protected ChannelHandler getChannelInitializer(TLBaseServer server) {
        return new myChannelInitializer(server);
    }

    protected class myChannelInitializer extends ChannelInitializer {
        protected TLBaseServer server;

        public myChannelInitializer(TLBaseServer server) {
            this.server = server;
        }

        @Override
        protected void initChannel(Channel ch) throws Exception {

           //SSLEngine 此类允许使用ssl安全套接层协议进行安全通信
            SSLEngine engine =null ;
            if(sslContext !=null)
            {
                engine = sslContext.createSSLEngine();
                engine.setUseClientMode(false);
            }

            ChannelPipeline pipeline = ch.pipeline();
            pipeline.addLast("IdleState", new IdleStateHandler(clientIdleTime, 0, 0, TimeUnit.SECONDS));
            pipeline.addLast("IdleState-trigger", idleStateTrigger);
            //开启ssl
            if(engine !=null)
                 pipeline.addLast(new SslHandler(engine));
            //websocket协议本身是基于http协议的，所以这边也要使用http解编码器
            pipeline.addLast(new HttpServerCodec());
            //以块的方式来写的处理器
            pipeline.addLast(new ChunkedWriteHandler());
            pipeline.addLast(new HttpObjectAggregator(65535));
            pipeline.addLast("authHandler",new TLWebSocketServerAuthHandler((TLWebSocketServer)server));
            // 帧上限可配（默认仍是 Netty 的 65536）：原来硬用 3 参构造，外部客户端单帧 >64KB
            // 会直接触发 CorruptedWebSocketFrameException 并关连接
            pipeline.addLast(new WebSocketServerProtocolHandler("/ws",null,true,maxFramePayloadLength));
            // 分片消息聚合：原来没有聚合器，ContinuationWebSocketFrame 走到 WebSocketServerHandler
            // 会被静默丢弃（只处理 Text/Binary），分片消息除首片外全丢且首片被当完整消息解析
            pipeline.addLast(new WebSocketFrameAggregator(maxFrameContentLength));
            pipeline.addLast(new WebSocketServerHandler(server));
        }
    }
}
