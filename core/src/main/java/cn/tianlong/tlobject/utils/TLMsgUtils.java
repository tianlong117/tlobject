package cn.tianlong.tlobject.utils;

import cn.tianlong.tlobject.base.TLMsg;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.internal.LinkedTreeMap;
import com.google.gson.reflect.TypeToken;

import java.io.*;
import java.lang.reflect.Type;
import java.text.SimpleDateFormat;
import java.util.*;

import static cn.tianlong.tlobject.base.TLParamString.*;

/**
 * 创建日期：2018/4/4 on 8:47
 * 描述:
 * 作者:tianlong
 */

public class TLMsgUtils {
    public static  int binaryHeaderLength=14;
    public static ArrayList<String> msgSystemArgs = new ArrayList<>();
    public static Gson gson ;
    public static Type clientJsonType = new TypeToken<Map<String, Object>>() { }.getType();
    static {
        msgSystemArgs.add(IFLOADMODULE);
        msgSystemArgs.add(IGNOREMODULEISNULL);
        msgSystemArgs.add(IFTASKDEAMON);
        msgSystemArgs.add(IFTASKJOIN);
        msgSystemArgs.add(JOINTIME);
        msgSystemArgs.add(INTHREADPOOL);
        msgSystemArgs.add(IFDOMSGTRANSFERACTION);
        msgSystemArgs.add(THREADPOOLNAME);
        msgSystemArgs.add(RESULTFOR);
        msgSystemArgs.add(RESULTACTION);
        msgSystemArgs.add(PARAMSFROMMSG);
        msgSystemArgs.add(MSGTABLEUSETYPE);
        msgSystemArgs.add(USEMSG);
        msgSystemArgs.add(USEINPUTMSG);
        msgSystemArgs.add(USEPRERETURNMSG);
        msgSystemArgs.add(USEACTIONRETURNMSG);
        msgSystemArgs.add(RETURNACTIONRETURNMSG);
        msgSystemArgs.add(RESULTFORNEXTMSG);
        msgSystemArgs.add(IGNOREBEFORE);
        msgSystemArgs.add(IGNOREAFTER);
        msgSystemArgs.add(TASKRESULTFOR);
        msgSystemArgs.add(TASKRESULTACTION);
        msgSystemArgs.add(TASKRESULTMSG);
        msgSystemArgs.add(TASKRESESSIONDATA);
        msgSystemArgs.add(TASKDELAYTIME);
        msgSystemArgs.add(TASKWAITTIME);
        msgSystemArgs.add(TASKMAINTHREAD);
        msgSystemArgs.add(TASKTIMEOUT);
        msgSystemArgs.add(EXCEPTIONMSG);
        msgSystemArgs.add(EXCEPTIONHANDLER);
        msgSystemArgs.add(IFTASKRESULT);
        msgSystemArgs.add(MSG_P_TOWHO);
    }

    /**
     * 系统参数透传：只在来源值非空时复制。
     * present-but-empty 的值会覆盖下游"缺省生成"逻辑（空 sessionId 会让子 agent/组把 "" 当会话 id，
     * 派生出共用空尾的 sid），必须按"未提供"处理。
     */
    public static void copySystemParamIfNotEmpty(TLMsg from, TLMsg to, String key) {
        if (from == null || to == null || key == null) return;
        Object value = from.getSystemParam(key, null);
        if (value != null && !String.valueOf(value).isEmpty())
            to.setSystemParam(key, value);
    }

    /**
     * 身份类系统参数取值：缺省 / 显式 null / 空串 / 字面量 "null" 一律回落到 default。
     * getSystemParam 只把 null 当缺省，present-but-empty 会原样返回——直接拼进会话 id、
     * 目录名会得到空尾/假会话。
     */
    public static String getSystemParamNonEmpty(TLMsg msg, String key, String defaultValue) {
        if (msg == null || key == null) return defaultValue;
        Object value = msg.getSystemParam(key, null);
        if (value == null) return defaultValue;
        String s = String.valueOf(value);
        return (s.isEmpty() || "null".equals(s)) ? defaultValue : s;
    }

    public static TLMsg makeMsgChain (TLMsg ... msgs ){
        if (msgs == null || msgs.length == 0)
            return null;
        // 跳过 null 元素（旧实现空数组 msgs[0] 抛 ArrayIndexOutOfBoundsException、null 元素 NPE）
        TLMsg head = null;
        TLMsg prev = null;
        for (TLMsg m : msgs) {
            if (m == null)
                continue;
            if (head == null)
                head = m;
            else
                prev.setNextMsgReturnNextMsg(m);
            prev = m;
        }
        return head;
    }

    public static Gson getGson ()
    {
       if(gson==null)
           gson = new Gson();
        return gson ;
    }
    public static Type getGsonType ()
    {
        if(clientJsonType==null)
            clientJsonType = new TypeToken<Map<String, Object>>() { }.getType();
        return clientJsonType ;
    }
    /**
     * 字符串转换为TLMsg。字符串格式 a=方法;d=目的;w=是否等待(true 同步/false 异步);m=消息id;参数名=参数值
     *
     * @param string
     * @return 永不返回 null（空/非法输入返回空消息，是否视为错误由调用方判定）
     */
    public static TLMsg strToMsg(String string) {
        TLMsg cmdMsg = new TLMsg();
        if (string == null || string.isEmpty())
            return cmdMsg;
        // 不含等号 = 纯 action；含等号（哪怕没有分号，如 "action=chat" / "#a=chat"）按 key=value 解析
        if (!string.contains("="))
            return cmdMsg.setAction(string);
        String str[] = string.split(";");
        for (int i = 0; i < str.length; i++) {
            if (!str[i].isEmpty() && str[i].contains("=")) {
                // 只切第一个等号，值里允许再出现等号（如 url=http://x?y=z）
                String cmd[] = str[i].split("=", 2);
                if (cmd.length == 2 && !cmd[0].trim().isEmpty()) {
                    String key = cmd[0].trim();
                    String value = cmd[1].trim();
                    cmdMsg = strToMsg(cmdMsg, key, value);
                }
            }
        }
        return cmdMsg;
    }

    public static TLMsg strToMsg(TLMsg msg, String key, String value) {
        switch (key) {
            case "#de":
            case MSG_P_DESCRIPTION:
                msg.setDescription(value);
                break;
            case "#d":
            case MSG_P_DESTINATION:
                msg.setDestination(value);
                break;
            case "#s":
            case "source":
                msg.setSource(value);
                break;
            case "#a":
            case MSG_P_ACTION:
                msg.setAction(value);
                break;
            case "#w":
            case MSG_P_WAITFLAG:
                msg.setWaitFlag(TLDataUtils.parseBoolean(value,false));
                break;
            case "#m":
            case MSG_P_MSGID:
                msg.setMsgId(value);
                break;
            case "#n":
            case MSG_P_NEXTMSGID:
                TLMsg nextmsg = new TLMsg().setMsgId(value);
                msg.setNextMsg(nextmsg);
                break;
            case "#ns":
            case "nextMsgStr":
                TLMsg nextmsg2 = strToMsg(value);
                msg.setNextMsg(nextmsg2);
                break;
            default:
               {
                if(msgSystemArgs.contains(key))
                    msg.setSystemParam(key, value);
                else
                {
                    if(key.length()>6 && key.substring(0,6).equals("TLSYS_"))
                        msg.setSystemParam(key, value);
                    else
                       msg.setParam(key, value);
                }
               };
        }
        return msg;
    }

    public static TLMsg mapToMsg(Map<String, String> map) {
        TLMsg msg = new TLMsg();
         return  mapToMsg( msg, map);
    }

    public static TLMsg mapToMsg(TLMsg msg, Map<String, String> map) {
        for (String key : map.keySet()) {
            msg = strToMsg(msg, key, map.get(key));
        }
        return msg;
    }

    public static String msgToStr(TLMsg msg) {
        // 用身份集合防消息互引（A.params 含 B、B.params 含 A）无限递归到 StackOverflow
        return msgToStr(msg, Collections.newSetFromMap(new IdentityHashMap<TLMsg, Boolean>()));
    }

    private static String msgToStr(TLMsg msg, Set<TLMsg> visited) {
        if (msg == null)
            return "";
        StringBuilder logBuffer = new StringBuilder();
        if (!visited.add(msg)) {
            logBuffer.append(msgActionToStr(msg)).append(" [循环引用 msg]");
            return logBuffer.toString();
        }
        logBuffer.append(msgActionToStr(msg));
        logBuffer.append(" params:");
        HashMap<String, Object> args = msg.getArgs();
        if (args != null && !args.isEmpty())
        {
            for (String key : args.keySet())
            {
                logBuffer.append(key);
                logBuffer.append(": ");
                Object value = args.get(key);
                if (value == null)
                    continue;
                if (value instanceof String) {
                    String content = (String) args.get(key);
                    if (content.length() > 20)
                        content = content.substring(0, 20) + "....";
                    logBuffer.append(content);
                } else if (value instanceof Integer || value instanceof Long || value instanceof Double)
                    logBuffer.append(String.valueOf(value));
                else if (value instanceof Date) {
                    SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                    logBuffer.append(df.format(value));
                } else if (value instanceof TLMsg) {
                    logBuffer.append("[msg]: \r\n\t");
                    logBuffer.append(msgToStr((TLMsg) value, visited));
                } else
                    logBuffer.append(value.toString());
                logBuffer.append(" ; ");
            }
        }
        return logBuffer.toString();
    }

    public static String msgActionToStr(TLMsg msg) {
        StringBuilder logBuffer = new StringBuilder();
        String nowObject = msg.getNowObject();
        String previouts = msg.getPrevious();
        if (previouts != null) {
            logBuffer.append(" previouts:");
            logBuffer.append(previouts);
        }
        if (nowObject != null) {
            logBuffer.append(" nowObject: ");
            logBuffer.append(nowObject);
        }
        String source = msg.getSource();
        if (source != null) {
            logBuffer.append(" source: ");
            logBuffer.append(source);
        }
        String destination = msg.getDestination();
        if (destination != null) {
            logBuffer.append(" destination: ");
            logBuffer.append(destination);
        }
        String msgId = msg.getMsgId();
        if (msgId != null) {
            logBuffer.append(" msgid: ");
            logBuffer.append(msgId);
        }
        String action = msg.getAction();
        if (action != null) {
            logBuffer.append(" action: ");
            logBuffer.append(action);
        }
        return logBuffer.toString();
    }

    public static void msgtofile(TLMsg msg, String filename) {
        File file = new File(filename);
        try {
            file.createNewFile();
        } catch (IOException e) {
            e.printStackTrace();
        }
        try (FileOutputStream fos = new FileOutputStream(file);
             ObjectOutputStream oos = new ObjectOutputStream(fos)) {
            oos.writeObject(msg);
            oos.flush();
        } catch (FileNotFoundException e) {
            e.printStackTrace();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    /**
     * Gson 反射序列化整条消息（含 nextMsg 链与 args 里的嵌套 TLMsg）。
     * <p>注意：消息图存在环（如 args 互相引用）时 Gson 无环检测，会 StackOverflowError；
     * 调用方（如断点模块）必须按可捕获的失败处理，不能假设只有 IOException。</p>
     */
    public static String msgToJson(TLMsg msg) {
        GsonBuilder gsonBuilder = new GsonBuilder();
        String jsonString = gsonBuilder.serializeNulls().create().toJson(msg);
        return jsonString;
    }

    public static TLMsg jsonToMsg(String jstr) {
        Gson gson = new Gson();
        try {
            return gson.fromJson(jstr, TLMsg.class);
        } catch (Exception e) {
            return null;
        }
    }
    public static <T> T cloneMsg(T src) throws RuntimeException {
        ByteArrayOutputStream memoryBuffer = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(memoryBuffer)) {
            out.writeObject(src);
            out.flush();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(memoryBuffer.toByteArray()))) {
            return (T) in.readObject();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static LinkedTreeMap<String, Object> jsonStrToMap(String jstr) {
        if(jstr ==null || jstr.isEmpty())
            return null ;
        LinkedTreeMap<String, Object> contentmap;
        try {
            contentmap = getGson().fromJson(jstr, getGsonType());
        } catch (JsonSyntaxException e) {
            contentmap = null;
        }
        return contentmap;
    }

    /**
     * WebSocket JSON 入站允许携带的系统参数白名单：只保留协议会话键。
     * 其余系统参数（iftaskdeamon / taskTimeout / ignoreBefore / ignoreAfter /
     * ignoreModuleIsNull / inThreadPool / threadPoolName / exceptionHandler 等）
     * 只能由服务端自身设置，外部 JSON 一律丢弃，避免调用方影响框架执行语义。
     */
    private static final Set<String> WEBSOCKET_INBOUND_SYSTEM_ARGS =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                    WEBSOCKET_P_SESSION,
                    WEBSOCKET_P_SESSIONISARRIVED,
                    WEBSOCKET_P_SESSIONARRIVEDMSGID,
                    WEBSOCKET_P_NOTIFYID,
                    WEBSOCKET_P_BINARYSESSION,
                    WEBSOCKET_P_APPSESSIONID)));

    public static TLMsg websocketJsonStrToMsg(String jstr) {
        return websocketJsonStrToMsg(jstr, WEBSOCKET_INBOUND_SYSTEM_ARGS);
    }

    /**
     * 解析 WebSocket JSON 消息，systemArgs 仅接受 allowedSystemArgs 中的键。
     * 需要额外系统参数的调用方（受信任的对端/专用通道）可显式传入允许集合。
     */
    public static TLMsg websocketJsonStrToMsg(String jstr, Collection<String> allowedSystemArgs) {

        LinkedTreeMap<String, Object> map = jsonStrToMap(jstr);
        if (map == null)
            return null;
        TLMsg msg = new TLMsg();
        // 外部 WebSocket 输入：所有字段做类型检查，畸形 JSON 字段不能 CCE 打在接收线程上
        Object msgidObj = map.get(MSG_P_MSGID);
        String msgid = msgidObj instanceof String ? (String) msgidObj : null;
        if (msgid != null && !msgid.isEmpty())
            msg.setMsgId(msgid);
        // action 与 msgId 独立解码：两者可同时存在，不能因有 msgId 就丢掉 action（往返语义可逆）
        Object actionObj = map.get(MSG_P_ACTION);
        String action = actionObj instanceof String ? (String) actionObj : null;
        if (action != null && !action.isEmpty())
            msg.setAction(action);
        Object destObj = map.get(MSG_P_DESTINATION);
        String destination = destObj instanceof String ? (String) destObj : null;
        if(destination ==null) {
            Object moduleObj = map.get(MSG_P_MODULE);
            destination = moduleObj instanceof String ? (String) moduleObj : null;
        }
        if (destination != null && !destination.isEmpty())
             msg.setDestination(destination);
        Object sysObj = map.get(MSG_P_SYSTEMARGS);
        if(sysObj != null )
        {
            if (sysObj instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) sysObj).entrySet()) {
                    if (e.getKey() == null)
                        continue;
                    String key = String.valueOf(e.getKey());
                    if (allowedSystemArgs != null && allowedSystemArgs.contains(key))
                        msg.setSystemParam(key, e.getValue());
                }
            }
            map.remove(MSG_P_SYSTEMARGS);
        }
        Object paramsObj = map.get(MSG_P_PARAMS);
        if(paramsObj != null )
        {
            if (paramsObj instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) paramsObj).entrySet()) {
                    if (e.getKey() != null)
                        msg.setParam(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        else {
            // 路由字段已提取到消息属性，不能作为普通参数混进 args
            map.remove(MSG_P_MSGID);
            map.remove(MSG_P_ACTION);
            map.remove(MSG_P_DESTINATION);
            map.remove(MSG_P_MODULE);
            msg.addArgs(map);
        }
        return msg;
    }

    public static   HashMap<String,Object> msgToSocketDataMap(TLMsg msg)
    {
        return  makeSocketDataMap(msg.getMsgId(),  msg.getAction(),  msg.getArgs(),  msg.getSystemArgs(), msg.getDestination());
    }
    public static   HashMap<String,Object> makeSocketDataMap(String action, String destination, Map<String,Object> params)
    {
        return  makeSocketDataMap(null,  action,  params,  null, destination);
    }
    public static   HashMap<String,Object> makeSocketDataMap(String msgid, Map<String,Object> params, Map<String,Object> systemArgs)
    {
        return  makeSocketDataMap( msgid,  null,  params,  systemArgs, null);
    }
    public static   HashMap<String,Object> makeSocketDataMap(String msgid, Map<String,Object> params)
    {
        return  makeSocketDataMap( msgid,  null,  params,  null, null);
    }
    public static   HashMap<String,Object> makeSocketDataMap(String msgid, String action, Map<String,Object> params, Map<String,Object> systemArgs, String destination)
    {
        HashMap<String,Object> map =new HashMap<>();
        if(msgid != null)
            map.put(MSG_P_MSGID,msgid);
        if(action !=null )
            map.put(MSG_P_ACTION,action);
        if(destination !=null)
            map.put(MSG_P_DESTINATION,destination);
        if(params !=null && !params.isEmpty())
            map.put(MSG_P_PARAMS,params);
        if(systemArgs !=null && !systemArgs.isEmpty())
            map.put(MSG_P_SYSTEMARGS,systemArgs);
        return map;
    }
    public static   TLMsg addSystemArgToMsg(String key , Object value , TLMsg msg){
        Map<String,Object> systemArgs;
        if(msg ==null)
        {
            systemArgs =new HashMap<>();
            msg =new TLMsg().setParam(MSG_P_SYSTEMARGS,systemArgs);
        }
        else {
            systemArgs =  msg.getMapParam(MSG_P_SYSTEMARGS,null);
            if(systemArgs ==null)
            {
                systemArgs =new HashMap<>();
                msg.setParam(MSG_P_SYSTEMARGS,systemArgs);
            }
        }
        systemArgs.put(key,value);
        return msg ;
    }

    public static void printMsg(TLMsg msg) {
        if (msg == null)
            return;
        printMap(msgToSocketDataMap(msg));
    }
    public static void printMap(Map<String, Object> map) {
        if (map == null || map.isEmpty())
            return;
        for (String key : map.keySet()) {
            Object value = map.get(key);
            System.out.print(key + ":");
            printObject(value);
        }
    }

    public static void printObject(Object value) {
        if (value == null)
            return;
        if (value instanceof Map)
            printMap((Map<String, Object>) value);
        else if (value instanceof List)
            printList((List) value);
        else if (value instanceof TLMsg) {
            System.out.println("is msg:");
            return;
        } else {
            System.out.println(value.toString());
        }
    }

    public static void printList(List list) {
        if (list == null || list.isEmpty())
            return;
        for (Object value : list) {
            printObject(value);
        }
    }


    public static byte[] enCodeMsgBuf(String msgid , byte cmdCode, int sessionId,byte[] dataBuf ,int  dataLength ,int  order){
        // 显式校验长度边界：负长度会产生负数数组/异常长度头，超过缓冲长度会数组越界，
        // 无数据却声明正长度会发出头与体不一致的畸形包
        if (dataLength < 0)
            throw new IllegalArgumentException("dataLength must be >= 0: " + dataLength);
        if (dataBuf == null) {
            if (dataLength > 0)
                throw new IllegalArgumentException("dataBuf is null but dataLength=" + dataLength);
            return makeHeadBuf(msgid, cmdCode, sessionId, 0, order);
        }
        if (dataLength > dataBuf.length)
            throw new IllegalArgumentException("dataLength " + dataLength
                    + " exceeds dataBuf.length " + dataBuf.length);
        if (dataLength == 0)
            return makeHeadBuf(msgid, cmdCode, sessionId, 0, order);
        byte[] headBuf =makeHeadBuf(msgid,cmdCode,sessionId,dataLength,  order);
        byte[] msgBuf = new byte[dataLength + binaryHeaderLength];
        System.arraycopy(headBuf, 0, msgBuf, 0, binaryHeaderLength);
        System.arraycopy(dataBuf, 0, msgBuf, binaryHeaderLength, dataLength);
        return msgBuf ;
    }

    private static byte[] makeHeadBuf(String msgid,  byte cmdCode, int sessionId ,int dataLength,int  order) {
        byte[] buf = new byte[binaryHeaderLength];
        byte msgidCode =msgidToCode(msgid);
        buf[0]=msgidCode;
        buf[1]=cmdCode;
        buf[2] = (byte)((sessionId  >> 24) & 0xFF);
        buf[3] = (byte)((sessionId  >> 16) & 0xFF);
        buf[4] = (byte)((sessionId  >> 8) & 0xFF);
        buf[5] = (byte)(sessionId  & 0xFF);
        buf[6] = (byte)((dataLength  >> 24) & 0xFF);
        buf[7] = (byte)((dataLength  >> 16) & 0xFF);
        buf[8] = (byte)((dataLength  >> 8) & 0xFF);
        buf[9] = (byte)(dataLength  & 0xFF);
        buf[10] = (byte)((order  >> 24) & 0xFF);
        buf[11] = (byte)((order  >> 16) & 0xFF);
        buf[12] = (byte)((order  >> 8) & 0xFF);
        buf[13] = (byte)(order  & 0xFF);
        return buf ;
    }

    public static byte msgidToCode(String msgid) {
        if (msgid == null)
            return 1;
        byte msgidCode ;
        switch (msgid) {
            case WEBSOCKET_V_BINARYRECEIVEFILEMSGID:
                msgidCode = 1;
                break;
            case WEBSOCKET_V_BINARYRECEIVEMSGID:
                msgidCode = 2;
                break;
            default:
                msgidCode = 1;
        }
        return msgidCode ;
    }
    public static String codeToMsg(byte code) {
        String  msgid ;
        switch (code) {
            case 1 :
                msgid= WEBSOCKET_V_BINARYRECEIVEFILEMSGID;
                break;
            case 2 :
                msgid= WEBSOCKET_V_BINARYRECEIVEMSGID;
                break;
            default:
                msgid= WEBSOCKET_V_BINARYRECEIVEFILEMSGID;
        }
        return msgid ;
    }
    public static HashMap<String,Object > deCodeMsgBuf(byte[] bytes)
    {
        if (bytes.length<binaryHeaderLength)
            return null;
        HashMap<String,Object > map = new HashMap<>();
        byte msgcode=bytes[0];
        String msgid = codeToMsg(msgcode);
        map.put(MSG_P_MSGID,msgid);
        byte cmdcode=bytes[1];
        map.put(WEBSOCKET_P_BINARYCMDCODE , cmdcode);
        byte[] sessionidarry = new byte[4];
        for(int i=0 ;i <4 ;i++)
            sessionidarry[i] = bytes[2+i];
        int sessionid=byteArrayToInt(sessionidarry); // 线程id
        map.put(WEBSOCKET_P_BINARYSESSION,sessionid);
        byte[] lengthary = new byte[4];
        for(int i=0 ;i <4 ;i++)
            lengthary[i] = bytes[6+i];
        int length=byteArrayToInt(lengthary); // 数据包长
        // 数据区从 binaryHeaderLength 之后开始：必须按"头 + 长度"校验总字节数；
        // 负长度（畸形包 0xFFFFFFFF）直接判废，否则 new byte[length]/arraycopy 越界
        if (length < 0 || (long) length + binaryHeaderLength > bytes.length) {
            return null;
        }
        map.put(WEBSOCKET_P_BINARYDATASIZE,length);
        byte[] orderary = new byte[4];
        for(int i=0 ;i <4 ;i++)
            orderary[i] = bytes[10+i];
        int order=byteArrayToInt(orderary); // 包次序
        map.put(WEBSOCKET_P_BINARYDATAORDER,order);
        byte[] data= new byte[length];
        System.arraycopy(bytes, binaryHeaderLength, data, 0, length);
        map.put(WEBSOCKET_P_CONTENT,data);
        return map ;
    }
    public static TLMsg deCodeMsgBufToMsg(byte[] bytes)
    {
        HashMap<String,Object > content= TLMsgUtils.deCodeMsgBuf(bytes);
        if(content ==null)
            return null ;
        String msgid= (String) content.get(MSG_P_MSGID);
        if(msgid ==null)
            return null ;
        TLMsg msg = new TLMsg().setMsgId(msgid).addArgs(content);
        return msg ;
    }
    /**
     * int到byte[] 由高位到低位
     * @param i 需要转换为byte数组的整行值。
     * @return byte数组
     */
    public static byte[] intToByteArray(int i) {
        byte[] result = new byte[4];
        result[0] = (byte)((i >> 24) & 0xFF);
        result[1] = (byte)((i >> 16) & 0xFF);
        result[2] = (byte)((i >> 8) & 0xFF);
        result[3] = (byte)(i & 0xFF);
        return result;
    }

    /**
     * byte[]转int
     * @param bytes 需要转换成int的数组
     * @return int值
     */
    public static int byteArrayToInt(byte[] bytes) {
        int value=0;
        for(int i = 0; i < 4; i++) {
            int shift= (3-i) * 8;
            value +=(bytes[i] & 0xFF) << shift;
        }
        return value;
    }

    /**
     * 将 TLMsg 转为可读的纯文本：遍历参数，换行 key: value
     */
    @SuppressWarnings("unchecked")
    public static String msgToSimpleStr(TLMsg msg) {
        return msgToSimpleStr(msg, Collections.newSetFromMap(new IdentityHashMap<TLMsg, Boolean>()));
    }

    @SuppressWarnings("unchecked")
    private static String msgToSimpleStr(TLMsg msg, Set<TLMsg> visited) {
        if (msg == null) return "";
        // 嵌套 TLMsg 互相引用时防 StackOverflow（与 msgToStr 同款 IdentityHashMap 环检测）
        if (!visited.add(msg)) return "[循环引用消息]";
        Map<String, Object> args = msg.getArgs();
        if (args != null && !args.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Object> e : args.entrySet()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(e.getKey()).append(": ");
                Object v = e.getValue();
                if (v instanceof List) {
                    List<?> list = (List<?>) v;
                    if (list.isEmpty()) {
                        sb.append("[]");
                    } else {
                        // 列表元素是 TLMsg 时递归，否则直接拼；混合列表逐元素判定（JSON 往返恢复的
                        // LinkedTreeMap 等非 TLMsg 元素不能裸转 (TLMsg) 触发 CCE）
                        boolean allMsg = list.get(0) instanceof TLMsg;
                        if (allMsg) {
                            for (int i = 0; i < list.size(); i++) {
                                if (i > 0) sb.append("\n  ");
                                Object item = list.get(i);
                                if (item instanceof TLMsg)
                                    sb.append(msgToSimpleStr((TLMsg) item, visited));
                                else
                                    sb.append(item);
                            }
                        } else {
                            sb.append(list.toString());
                        }
                    }
                } else if (v instanceof TLMsg) {
                    sb.append(msgToSimpleStr((TLMsg) v, visited));
                } else {
                    sb.append(v);
                }
            }
            return sb.toString();
        }
        // 无参数消息返回动作名（旧实现返回无意义的 TLMsg@hash）
        return msg.getAction() != null ? ("action: " + msg.getAction()) : "";
    }

    /**
     * 格式化 checkMsgId 返回的 RESULT 为纯文本。
     * 并行模式 RESULT=List&lt;TLMsg&gt;，顺序模式 RESULT=TLMsg。
     */
    @SuppressWarnings("unchecked")
    public static String formatMsgToolResult(Object resObj) {
        if (resObj instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<?>) resObj) {
                if (item instanceof TLMsg) {
                    sb.append(msgToSimpleStr((TLMsg) item));
                } else if (item != null) {
                    sb.append(item.toString());
                }
                sb.append("\n");
            }
            return sb.toString().trim();
        } else if (resObj instanceof TLMsg) {
            return msgToSimpleStr((TLMsg) resObj);
        }
        return resObj != null ? resObj.toString() : "";
    }
}
