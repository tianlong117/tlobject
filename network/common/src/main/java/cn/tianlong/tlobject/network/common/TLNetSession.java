package cn.tianlong.tlobject.network.common;

import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.utils.TLMsgUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.Thread.sleep;

/**
 * 创建日期：${Date}${time}
 * 描述:
 * 作者:tianlong
 */
public class TLNetSession extends TLBaseModule {
    protected int  waitTime=20000 ;
    protected int  initialCapacity=3200 ;
    protected String onFailMsgid ;
    protected String clientIp ;
    protected static Map<Integer, Long> sessionsId ;
    protected static Map<String, TLMsg> msgSessions ;
    protected static Map<String, Thread> threads ;

    public TLNetSession() {
        super();
    }

    public TLNetSession(String name) {
        super(name);
    }

    public TLNetSession(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
        String uuid = UUID.randomUUID().toString();
        uuid = uuid.replace("-", "");
        this.name =this.name+"_"+uuid;
    }

    @Override
    protected void  setModuleParams(){
        if(params !=null && params.get("initialCapacity")!=null) {
            initialCapacity=Integer.parseInt(params.get("initialCapacity"));
        }
        if(params !=null && params.get("clientIp")!=null) {
            clientIp=params.get("clientIp");
        }
        if(params !=null && params.get("waitTime")!=null) {
            waitTime=Integer.parseInt(params.get("waitTime"));
        }
        if(params !=null && params.get("onFailMsgid")!=null) {
            onFailMsgid=params.get("onFailMsgid");
        }
    }

    @Override
    protected TLBaseModule init() {
        if(clientIp ==null || clientIp .isEmpty())
        {
            InetAddress addr = null;
            try {
                addr = InetAddress.getLocalHost();
                clientIp =addr.getHostAddress() ;
            } catch (UnknownHostException e) {
                e.printStackTrace();
            }
        }
        // 这三个 map 是 static，是跨模块握手的共享结构（一端存回复、另一端等回复），
        // 必须共享；但原来每次 init 都整体替换 —— 新建一个 TLNetSession 实例
        // （每个 websocket 模块都会建一个）就会把前一个实例在途的会话整表丢掉，
        // 等待方收不到 interrupt，只能睡满 waitTime 后假失败。改为只创建一次。
        if (sessionsId == null)
            sessionsId = new ConcurrentHashMap<>(initialCapacity);
        if (msgSessions == null)
            msgSessions = new ConcurrentHashMap<>(initialCapacity);
        if (threads == null)
            threads = new ConcurrentHashMap<>(initialCapacity);
        return this ;
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
         return null;
    }

    public String makeSessionId() {
      return name+"_"+Thread.currentThread().getId()+"_"+System.currentTimeMillis() ;
    }
    private static final java.security.SecureRandom SECURE_RANDOM = new java.security.SecureRandom();
    public synchronized int makeBinSessionId( ) {
       int start =1;
       int end =Integer.MAX_VALUE;
       int id ;
       do {
           // 会话号用于文件传输握手，必须不可预测（Math.random 可被推算）
           id = SECURE_RANDOM.nextInt(end) + start;
       }while (sessionsId.containsKey(id));
       sessionsId.put(id,System.currentTimeMillis());
       return id ;
   }
    public  synchronized void removeBinSessionId(int id ) {
        sessionsId.remove(id);
    }
    public TLMsg waitServerReturnUntilTimeOut(String sessionId,IObject agent,TLMsg agentMsg ,int waitTime,int retryTimes){
        if(waitTime ==0)
            waitTime =this.waitTime ;
        synchronized (threads) {
            threads.put(sessionId,Thread.currentThread());
        }
        boolean ifWait  ;
         do {
             try {
                 ifWait =false;
                 sleep(waitTime);
                 if(retryTimes >0)
                 {
                    ifWait =true ;
                     retryTimes =retryTimes -1;
                     TLMsg resultMsg=putMsg(agent,agentMsg);
                     Boolean result =  resultMsg.parseBoolean(RESULT,false);
                     if(result ==false)
                        return  onWaitFail(sessionId,agentMsg) ;
                 }
                 else
                     return  onWaitFail(sessionId,agentMsg) ;
             } catch (InterruptedException e) {
                 return returnServerMsg( sessionId);
             }
         }while (ifWait);
         return  onWaitFail(sessionId,agentMsg) ;
     }
    public TLMsg waitUntilServerNoReturn(String sessionId,int waitTime){
        if(waitTime ==0)
            waitTime =this.waitTime ;
        synchronized (threads) {
            threads.put(sessionId,Thread.currentThread());
        }
        try {
            sleep(waitTime);
        } catch (InterruptedException e) {
            // 回复到达时 saveSesstiondata 会 interrupt：立即去取，不再睡下一轮
            return returnServerMsg( sessionId);
        }
        // 超时：清登记（否则 threads 里的条目永久残留），并回收恰好在结算时到达的回包
        synchronized (threads) {
            threads.remove(sessionId);
        }
        return returnServerMsg( sessionId);
    }
    public boolean containsSessionId (String sessionId){
        synchronized (threads) {
            return  threads.containsKey(sessionId);
        }
    }
    public void saveSessionId(String sessionId) {
        synchronized (threads) {
            threads.put(sessionId,Thread.currentThread());
        }
    }
    public void removeSessionId(String sessionId) {
        synchronized (threads) {
            threads.remove(sessionId);
        }
    }
    private TLMsg onWaitFail(String sessionId,TLMsg serverMsg) {
        // 与 saveSesstiondata 用同一把锁（threads）：等待方放弃与回包写入是原子的，
        // 消除"回包恰好在 sleep 结算后写入、无人消费"的窗口
        TLMsg lateMsg;
        synchronized (threads) {
            threads.remove(sessionId);
            lateMsg = msgSessions.remove(sessionId);
        }
        if (lateMsg != null) {
            // 回包刚好在超时结算后到达：直接返回它；同时消费 saveSesstiondata 给本线程的唤醒中断
            Thread.interrupted();
            return lateMsg;
        }
        if(onFailMsgid !=null)
        {
            TLMsg msg =createMsg().setMsgId(onFailMsgid).setParam(DOWITHMSG,serverMsg);
            getMsg(this,msg);
        }
        String content = null;
        if(serverMsg !=null)
           content =TLMsgUtils.msgToStr(serverMsg);
        putLog("wait fail,content:"+content,LogLevel.ERROR,"onWaitFail");
        return createMsg().setParam(RESULT,false);
    }

    public TLMsg  returnServerMsg(String sessionId){
        synchronized (threads) {
            threads.remove(sessionId) ;
            return msgSessions.remove(sessionId);
        }
    }
    public  void saveSesstiondata(String sessionId,TLMsg msg){
          synchronized (threads) {
              Thread thread =threads.get(sessionId);
              if(thread ==null)
                  return;
              msgSessions.put(sessionId,msg);
              thread.interrupt();
          }
      }
}
