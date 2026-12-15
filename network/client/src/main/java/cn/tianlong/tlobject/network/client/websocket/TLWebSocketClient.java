package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.network.client.http.TLHttpClient;
import cn.tianlong.tlobject.network.common.TLBaseWebSocketSendFile;
import cn.tianlong.tlobject.network.common.TLNetSession;
import cn.tianlong.tlobject.utils.TLMsgUtils;
import cn.tianlong.tlobject.network.common.TLSslUtils;

import okhttp3.*;
import okio.ByteString;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;
import java.io.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static java.lang.Thread.sleep;


/**
 * 创建日期：2018/3/21 on 8:48
 * 描述:
 * 作者:tianlong
 */

public class TLWebSocketClient extends TLHttpClient {
    protected int reConnectTime = 2000;
    protected int pingInterval = 6;
    protected MyWebSocketListener webSocketListener;
    protected volatile WebSocket mWebSocket;
    protected IObject socketClient;
    protected volatile Boolean connected = false;
    private Request request;
    private OkHttpClient client;
    /** 重连中标志：防止一次失败触发多个 onFailure 时开出多条重连线程 */
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 连接代际：release()/connect() 时递增，在途重连线程发现代际变化后放弃，避免在新连接上再开一条 */
    private final java.util.concurrent.atomic.AtomicLong connectGeneration =
            new java.util.concurrent.atomic.AtomicLong(0);
    protected TLNetSession netSession;
    protected binarySendModule binarySendModule;
    protected TLBaseModule threadPool;


    public TLWebSocketClient(String name) {
        super(name);
    }

    public TLWebSocketClient(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        socketClient = this;
    }

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null) {
            if (params.get("reConnectTime") != null)
                reConnectTime = Integer.parseInt(params.get("reConnectTime")) * 1000;
            if (params.get("pingInterval") != null)
                pingInterval = Integer.parseInt(params.get("pingInterval"));
        }
    }

    @Override
    protected TLBaseModule init() {
        super.init();
        netSession = new TLNetSession(name + "_session", moduleFactory);
        netSession.start(null, params);
        binarySendModule=new binarySendModule("binarySendModule",moduleFactory);
        binarySendModule.start(null,params);
        threadPool = (TLBaseModule) getNewModule("singleThreadPool");
        return this;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case WEBSOCKET_CONNECT:
                returnMsg = connect(fromWho, msg);
                break;
            case WEBSOCKET_SEND:
                returnMsg = send(fromWho, msg);
                break;
            case WEBSOCKET_SETRESULTFOR:
                returnMsg = setResultFor(fromWho, msg);
                break;
            case WEBSOCKET_CANCEL:
                cancel(fromWho, msg);
                break;
            case WEBSOCKET_CLOSE:
                close(fromWho, msg);
                break;
            case WEBSOCKET_SENDFILE:
                returnMsg = sendFile(fromWho, msg);
                break;
            case USERMANAGER_SENDFILEERROR:
               sendFileError(fromWho, msg);
                break;
            case WEBSOCKET_SENDBINARY:
                returnMsg = sendBinary(fromWho, msg);
                break;
            case "putMessages":
                 putMessages(fromWho, msg);
                break;
            default:

        }
        return returnMsg;
    }

    private void putMessages(Object fromWho, TLMsg msg) {
        webSocketListener.onMessages(msg);
    }

    protected TLMsg sendBinary(Object fromWho, TLMsg msg) {
        return binarySendModule.sendBinary(msg);
    }
    private TLMsg sendFile(Object fromWho, TLMsg msg) {
        return binarySendModule.sendFile(msg);
    }
    private void   sendFileError(Object fromWho, TLMsg msg) {
        // && 写反：参数非 null 但不是 Integer（如 String）时会走到下面的 (int) 强转 CCE
        if(msg.isNull(WEBSOCKET_P_BINARYSESSION) || !(msg.getParam(WEBSOCKET_P_BINARYSESSION) instanceof  Integer ))
            return ;
        int sessionId = (int) msg.getParam(WEBSOCKET_P_BINARYSESSION);
        binarySendModule.setSendError(sessionId);
    }
    /**
     * 释放当前连接资源：关闭 WebSocket，并关停 OkHttpClient 的连接池与调度线程池。
     * OkHttpClient 自带连接池 + 调度线程池（WebSocket 还有 ping 定时线程），
     * 只丢引用不释放的话，每次 connect 都会积一套线程与 Socket。
     */
    public synchronized void release() {
        // 让在途重连线程失效：否则它醒来后会读到新建的 client/request，在新连接上再开一条 WebSocket
        connectGeneration.incrementAndGet();
        reconnecting.set(false);
        if (mWebSocket != null) {
            try { mWebSocket.close(1000, "release"); } catch (Exception ignored) {}
            try { mWebSocket.cancel(); } catch (Exception ignored) {}
            mWebSocket = null;
        }
        if (client != null) {
            try { client.dispatcher().cancelAll(); } catch (Exception ignored) {}
            try { client.dispatcher().executorService().shutdown(); } catch (Exception ignored) {}
            try { client.connectionPool().evictAll(); } catch (Exception ignored) {}
            client = null;
        }
        connected = false;
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        release();
        return super.destroy(fromWho, msg);
    }

    protected TLMsg connect(Object fromWho, TLMsg msg) {
        release();      // 重建前先释放上一次的 client/WebSocket，否则重连会累积资源
        if (msg.parseBoolean(HTTP_P_ISHTTPS, false) == true) {
            String cerFile = (String) msg.getParam(SSL_SCERFILE);
            TLSslUtils.SSLParams sslParams;
            if (cerFile != null) {
                InputStream httpsCerFileStream = null;
                httpsCerFileStream = TLWebSocketClient.class.getResourceAsStream(cerFile);
                InputStream[] certificates = new InputStream[1];
                certificates[0] = httpsCerFileStream;
                sslParams = TLSslUtils.getSslSocketFactory(certificates);
            } else if (moduleSslParams != null)
                sslParams = moduleSslParams;
            else
                return null;
            OkHttpClient.Builder clientBuilder = new OkHttpClient.Builder()
                    //        .addInterceptor(new HttpLoggingInterceptor().setLevel(HttpLoggingInterceptor.Level.BODY))
                    .pingInterval(pingInterval, TimeUnit.SECONDS)
                    .sslSocketFactory(sslParams.sSLSocketFactory, sslParams.trustManager);
            // 与 TLHttpClient 同口径：默认严格校验主机名，trustAllHostnames=true 才放行
            if (trustAllHostnames)
                clientBuilder.hostnameVerifier((hostname, session) -> true);
            client = clientBuilder.build();
        } else
            client = new OkHttpClient.Builder()
                    //     .addInterceptor(new HttpLoggingInterceptor().setLevel(HttpLoggingInterceptor.Level.BODY))
                    .pingInterval(pingInterval, TimeUnit.SECONDS)
                    .build();
        String url = (String) msg.getParam(URL);
        //  Request request = new Request.Builder().url(url).header("Access-User-Token","111111111111111").build();
        Request.Builder builder = new Request.Builder().url(url);
        if (!msg.isNull("token")) {
            builder.header("Access-authType", "token");
            builder.header("Access-User-Token", (String) msg.getParam("token"));
        } else if (!msg.isNull("username")) {
            builder.header("Access-authType", "username");
            builder.header("Access-username", (String) msg.getParam("username"));
            builder.header("Access-passwd", (String) msg.getParam("passwd"));
        }
        if (!msg.isNull("headerParm")) {
            Object headerParam = msg.getParam("headerParm");
            if (headerParam instanceof String)
                builder.header("headerParm", (String) msg.getParam("headerParm"));
            else if (headerParam instanceof Map) {
                Map<String, String> map = (Map) headerParam;
                for (String key : map.keySet()) {
                    builder.header(key, map.get(key));
                }
            }
        }
        request = builder.build();
        //建立连接
        String resultAction = (String) msg.getSystemParam(RESULTACTION);
        Object resultFor = msg.getSystemParam(RESULTFOR);
        if (resultFor == null) {
            resultFor = fromWho;
            msg.setSystemParam(RESULTFOR, resultFor);
        } else if (resultFor instanceof String)
            resultFor = getModule((String) resultFor);
        boolean reConnect = msg.parseBoolean("reConnect",true);
        webSocketListener = new MyWebSocketListener((IObject) resultFor, resultAction, reConnect);
        putLog("webSocket contecting..", LogLevel.DEBUG, "connect");
        mWebSocket = client.newWebSocket(request, webSocketListener);
        return createMsg().setParam("webSocket", mWebSocket);
    }

    protected TLMsg send(Object fromWho, TLMsg msg) {
        if (!msg.systemParamIsNull(RESULTFOR))
            setResultFor(fromWho, msg);
        String content = (String) msg.getParam(WEBSOCKET_P_CONTENT);
        boolean result = webSocketSend(content);
        if(result ==true)
            putLog("send sucess:" + content, LogLevel.DEBUG, "send");
        else
            putLog("send failure:" + content, LogLevel.DEBUG, "send");
        return createMsg().setParam("result", result);
    }

    protected boolean binarySend(String msgid, byte cmdOrder, int sessionId, byte[] buf, int size, int order) {
        byte[] msgbuf = TLMsgUtils.enCodeMsgBuf(msgid, cmdOrder, sessionId, buf,size,order);
        ByteString byteString = ByteString.of(msgbuf, 0, msgbuf.length);
        boolean result = webSocketSend(byteString);
        if(result)
            putLog("send binary sucess ,order:" + order, LogLevel.DEBUG, "binarySend");
        else
            putLog("send binary failure,order:" + order, LogLevel.DEBUG, "binarySend");
        return result ;
    }

    private void close(Object fromWho, TLMsg msg) {
        mWebSocket.close((int) msg.getParam("int"), (String) msg.getParam("string"));
    }

    private void cancel(Object fromWho, TLMsg msg) {
        mWebSocket.cancel();
    }

    private TLMsg setResultFor(Object fromWho, TLMsg msg) {
        String resultAction = (String) msg.getSystemParam(RESULTACTION);
        if (resultAction == null)
            return null;
        webSocketListener.setResultAction(resultAction);
        Object resultFor = msg.getSystemParam(RESULTFOR);
        if (resultFor instanceof String)
            resultFor = getModule((String) resultFor);
        webSocketListener.setResultFor((IObject) resultFor);
        return null;
    }

    public synchronized boolean webSocketSend(String content) {
        if (connected == false)
            return false;
        // *3 = UTF-8 最坏情况（全中文）；原来还多乘了 8，使有效阈值降到约 700K 字符，
        // 超过就必然等满 3 秒后发送失败
        int contentsize = content.length()*3 ;
        boolean IfQueueCanWrite= IfQueueCanWrite(contentsize);
        if( IfQueueCanWrite ==true)
            return mWebSocket.send(content);
        return false ;
    }

     public synchronized boolean webSocketSend(ByteString content) {
        if (connected == false)
            return false;
         int contentsize =content.size();
         boolean IfQueueCanWrite= IfQueueCanWrite(contentsize);
         if( IfQueueCanWrite ==true)
             return mWebSocket.send(content);
         return false ;
    }

    private boolean IfQueueCanWrite(int contentsize) {
        int timeOutTimes = 300;
        long queueSize ;
        int i=0;
        do{
            queueSize =mWebSocket.queueSize()+contentsize;
            if(queueSize < 16777000L)
                return true ;
            try {
                sleep(10);
                i++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if(i >= timeOutTimes)
                return false ;
        } while (true);
    }
    protected class MyWebSocketListener extends WebSocketListener {
        private IObject resultFor;
        private String resultAction;
        protected Boolean reConnect;
        /** 创建该监听器时的连接代际：旧连接迟到回调必须被忽略，不能覆盖新连接状态 */
        private final long generation;

        public MyWebSocketListener(IObject resultFor, String resultAction, boolean reConnect) {
            this.resultFor = resultFor;
            this.resultAction = resultAction;
            this.reConnect = reConnect;
            this.generation = connectGeneration.get();
        }

        private boolean isCurrentGeneration() {
            return generation == connectGeneration.get();
        }

        public void setResultAction(String resultAction) {
            this.resultAction = resultAction;
        }

        public void setResultFor(IObject resultFor) {
            this.resultFor = resultFor;
        }

        public void setByReturnMsg(TLMsg returnMsg) {
            if (returnMsg != null) {
                if (!returnMsg.isNull("reConnect"))
                    reConnect = (Boolean) returnMsg.getParam("reConnect");
                if (!returnMsg.systemParamIsNull(RESULTFOR))
                    resultFor = (IObject) returnMsg.getSystemParam(RESULTFOR);
                if (!returnMsg.systemParamIsNull(RESULTACTION))
                    resultAction = (String) returnMsg.getSystemParam(RESULTACTION);
            }
        }

        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            putLog("webSocket open", LogLevel.DEBUG, "onOpen");
            if (!isCurrentGeneration()) {
                try { webSocket.close(1000, "stale"); } catch (Exception ignored) { }
                try { webSocket.cancel(); } catch (Exception ignored) { }
                return;
            }
            connected = true;
            mWebSocket = webSocket;
            TLMsg responseMsg = createMsg().setAction(resultAction).setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_OPEN)
                    .setParam(WEBRESPONSE, response).setParam("socketClient", socketClient)
                    .setParam("webSocket", mWebSocket);
            TLMsg returnMsg = putMsg(resultFor, responseMsg);
            setByReturnMsg(returnMsg);
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            if (!isCurrentGeneration()) return;
            putLog("webSocket receive" + text, LogLevel.DEBUG, "onMessage");
            TLMsg responseMsg = createMsg().setAction("putMessages")
                    .setWaitFlag(false)
                    .setSystemParam(INTHREADPOOL,true)
                    .setSystemParam(THREADPOOLNAME , threadPool)
                    .setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_MESSAGE)
                    .setParam(WEBRESPONSE, text);
            putMsg(socketClient, responseMsg);
        //    setByReturnMsg(returnMsg);
        }
        public  void  onMessages(TLMsg msg)
        {
            msg.setAction(resultAction);
            TLMsg returnMsg = putMsg(resultFor,msg);
            setByReturnMsg(returnMsg);
        }
        @Override
        public void onMessage(WebSocket webSocket, ByteString byteString) {
            putLog("webSocket receive ByteString", LogLevel.DEBUG, "onMessage");
            int readableBytes = byteString.size();
            if (readableBytes == 0)
                return;
            byte[] bytes = byteString.toByteArray();
            TLMsg clientMsg = TLMsgUtils.deCodeMsgBufToMsg(bytes);
            TLMsg responseMsg = createMsg().setAction(resultAction)
                    .setParam(USERMANAGER_P_CLIENTMSG,clientMsg)
                    .setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_MESSAGE);
            TLMsg returnMsg = putMsg(resultFor, responseMsg);
           setByReturnMsg(returnMsg);
        }

        @Override
        public void onClosing(WebSocket webSocket, int code, String reason) {
            super.onClosing(webSocket, code, reason);
            if (!isCurrentGeneration()) return;
            putLog("webSocket close", LogLevel.DEBUG, "onCloseing");
            if (webSocket == null || webSocket == mWebSocket)
                connected = false;
            TLMsg responseMsg = createMsg().setAction(resultAction).setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_CLOSEING)
                    .setParam("reason", reason).setParam("code", code)
                    .setParam("socketClient", socketClient);
            TLMsg returnMsg = putMsg(resultFor, responseMsg);
            setByReturnMsg(returnMsg);
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            super.onClosed(webSocket, code, reason);
            if (!isCurrentGeneration()) return;
            putLog("webSocket close", LogLevel.DEBUG, "onClosed");
            if (webSocket == null || webSocket == mWebSocket)
                connected = false;
            TLMsg responseMsg = createMsg().setAction(resultAction).setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_CLOSED)
                    .setParam("reason", reason).setParam("code", code)
                    .setParam("socketClient", socketClient);
            TLMsg returnMsg = putMsg(resultFor, responseMsg);
            setByReturnMsg(returnMsg);
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            super.onFailure(webSocket, t, response);
            if (!isCurrentGeneration()) return;
            putLog("webSocket failure", LogLevel.DEBUG, "onFailure");
            // 只关"这个"失败的 socket；mWebSocket 可能已被新连接替换，关共享字段会误杀新连接
            if (webSocket != null) {
                try { webSocket.close(1011, "failure"); } catch (Exception ignored) { }
            }
            // 旧连接的失败回调不能在已换新连接后把 connected 置 false
            if (webSocket == null || webSocket == mWebSocket)
                connected = false;
            if (response != null) {
                String message = response.message();
                if (message != null && message.equals(WEBSOCKET_V_AUTHFORBIDDEN))
                    reConnect = false;
            }
            TLMsg responseMsg = createMsg().setAction(resultAction).setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_FAILURE)
                    .setParam(WEBRESPONSE, response).setParam("throwable", t).setParam("socketClient", socketClient);
            TLMsg returnMsg = putMsg(resultFor, responseMsg);
            setByReturnMsg(returnMsg);
            if (reConnect && reconnecting.compareAndSet(false, true)) {
                // 不在 OkHttp 回调线程 sleep/重连：会阻塞该 Dispatcher 上所有 WebSocket 回调；
                // 每次重连用新的 listener，避免旧回调字段覆盖新连接
                final IObject rf = resultFor;
                final String ra = resultAction;
                final long generation = connectGeneration.get();
                Thread t2 = new Thread(() -> {
                    try {
                        Thread.sleep(reConnectTime);
                        // release()/connect() 已让本次重连失效：此时 client/request 可能是新连接，
                        // 继续执行会在新 client 上多开一条 WebSocket
                        if (generation != connectGeneration.get())
                            return;
                        OkHttpClient c = client;
                        Request r = request;
                        if (c == null || r == null) return;
                        putLog("webSocket reconnect ", LogLevel.DEBUG, "onFailure");
                        MyWebSocketListener listener = new MyWebSocketListener(rf, ra, true);
                        webSocketListener = listener;
                        mWebSocket = c.newWebSocket(r, listener);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        putLog("webSocket reconnect failed: " + e, LogLevel.ERROR, "onFailure");
                    } finally {
                        // 只有仍属于当前代际的线程才复位标志，避免清掉新代际重连线程的占用
                        if (generation == connectGeneration.get())
                            reconnecting.set(false);
                    }
                }, "ws-reconnect-" + name);
                t2.setDaemon(true);
                t2.start();
            }
        }
    }
    private class   binarySendModule  extends TLBaseWebSocketSendFile
    {

        public binarySendModule(String name, TLObjectFactory modulefactory) {
            super(name, modulefactory);
        }

        @Override
        protected boolean binarySend(List userChannels, String binaryMsgid, byte cmdCode, int sessionId, byte[] contentStrBytes, int length, int order) {
            return TLWebSocketClient.this.binarySend(binaryMsgid,  cmdCode,  sessionId,  contentStrBytes,  length,  order);
        }
        @Override
        protected List<Object> getUserChannels(TLMsg msg) {
            return new ArrayList<>();
        }
    }
}
