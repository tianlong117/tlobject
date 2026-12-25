package cn.tianlong.tlobject.network.common;


import cn.tianlong.tlobject.base.*;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.Gson;
import com.google.gson.internal.LinkedTreeMap;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.lang3.StringUtils;

import java.io.*;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 创建日期：2020/2/1214:11
 * 描述:
 * 作者:tianlong
 */
public class TLWebSocketBinaryModule extends TLBaseModule {
    protected int maxSessions = 100;
    /** getFile 等待数据到达的总超时（毫秒）；checkSessions 也会在 30s 后清会话，这里兜底 */
    protected long getFileTimeoutMs = 60000L;
    protected String filePath;
    protected String msgHandler = "clientMsgHandler";
    protected ConcurrentHashMap<Integer, HashMap<String, Object>> files = new ConcurrentHashMap<>();
    protected ConcurrentHashMap<String, CopyOnWriteArrayList<Integer>> channelSessions = new ConcurrentHashMap<>();
    protected TLNetSession netSession;
    /** 会话超时检查线程的退出标志：原来 while(true) 永不退出，模块销毁/reload 后会累积线程 */
    protected volatile boolean checkRunning = true;
    protected Type jsonType = new TypeToken<Map<String, Object>>() {
    }.getType();
    /** 按 session 分片加锁：同一文件的分片必须串行校验序号/写流，不能并发通过检查 */
    private final Object[] sessionLocks = new Object[64];
    {
        for (int i = 0; i < sessionLocks.length; i++) sessionLocks[i] = new Object();
    }
    private Object sessionLock(int sessionId) {
        return sessionLocks[(sessionId & Integer.MAX_VALUE) % sessionLocks.length];
    }

    public TLWebSocketBinaryModule(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && params.get("cachePath") != null)
            filePath = params.get("cachePath");
        else
            filePath = System.getProperty("user.dir") + File.separator + "cache";
        if (params != null) {
            if (params.get("msgHandler") != null)
                msgHandler = params.get("msgHandler");
            if (params.get("maxSessions") != null)
                maxSessions = Integer.valueOf(params.get("maxSessions"));
            if (params.get("getFileTimeout") != null)
                getFileTimeoutMs = Long.parseLong(params.get("getFileTimeout"));
        }
    }

    @Override
    protected TLBaseModule init() {
        // 接收目录不存在时 createFile 会直接失败：启动时先建好
        File fileDir = new File(filePath);
        if (!fileDir.exists() && !fileDir.mkdirs())
            putLog("接收文件目录创建失败: " + filePath, LogLevel.ERROR, "init");
        TLMsg receivermsg = createMsg().setDestination(name).setAction("onUserLogout");
        putMsg(M_MSGBROADCAST, createMsg().setAction(MSGBROADCAST_REGISTRECEIVER)
                .setParam(MSGBROADCAST_P_MESSAGETYPE, "logout").setParam(MSGBROADCAST_P_RECEIVEMSG, receivermsg));
        netSession = new TLNetSession(name + "_session", moduleFactory);
        netSession.start(null, params);
        putMsg(this, createMsg().setAction("checkSessions")
                .setSystemParam(IFTASKDEAMON, true)
                .setSystemParam(EXCEPTIONHANDLER, new MyUncheckedExceptionhandler(this, createMsg().setAction("checkSessions")))
                .setWaitFlag(false));
        return this;
    }

    public void setNetSession(TLNetSession netSession) {
        this.netSession = netSession;
    }

    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg = null;
        switch (msg.getAction()) {
            case "receiveBinary":
                returnMsg = receiveBinary(fromWho, msg);
                break;
            case "receiveBinaryFile":
                returnMsg = receiveBinaryFile(fromWho, msg);
                break;
            case "onUserLogout":
                onUserLogout(fromWho, msg);
                break;
            case "checkSessions":
                try {
                    checkSessions(fromWho, msg);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                break;
            case "getFile":
                returnMsg = getFile(fromWho, msg);
                break;
            default:
                ;
        }
        return returnMsg;
    }

    private void checkSessions(Object fromWho, TLMsg msg) throws InterruptedException {
        while (checkRunning) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();   // 恢复中断标志
                break;
            }
            if (!checkRunning)
                break;
            for (Integer sessionId : files.keySet()) {
                // 与写线程（receiveFileLocked）同一把 session 锁：超时清理 closeStream/移除
                // 不能与分片写入并发（否则写已关闭的流/漏入的迟到分片）；锁内重新检查条目与时间
                synchronized (sessionLock(sessionId)) {
                    HashMap<String, Object> channelFile = files.get(sessionId);
                    if (channelFile == null)
                        continue;
                    Long time = (Long) channelFile.get("time");
                    if (time == null)
                        continue;
                    if ((System.currentTimeMillis() - time) > 30000) {
                        String fileName = (String) channelFile.get("fileName");
                        putLog("file receive timeout:" + fileName, LogLevel.DEBUG, "heckSessions");
                        closeStream(sessionId, false);
                        // 必须一并移除 files：getFile 的等待循环以 files 是否消失为退出条件，
                        // 只 closeStream 会让它永远看到非 null 条目，无限循环
                        cleanupFileSession(sessionId);
                    }
                }
            }
        }
    }

    @Override
    protected TLMsg destroy(Object fromWho, TLMsg msg) {
        checkRunning = false;      // 让 checkSessions 的循环退出，否则线程永不回收
        return super.destroy(fromWho, msg);
    }

    private TLMsg receiveBinary(Object fromWho, TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYCMDCODE))
            return createMsg().setParam(RESULT, false);
        byte cmdCode = (byte) msg.getParam(WEBSOCKET_P_BINARYCMDCODE);
        switch (cmdCode) {
            case WEBSOCKET_V_BINARYMFILEDATACMDCODE:
                return receiveFile( msg);
            default:
                return null;
        }
    }
    private TLMsg receiveBinaryFile(Object fromWho, TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYCMDCODE))
            return createMsg().setParam(RESULT, false);
        byte cmdCode = (byte) msg.getParam(WEBSOCKET_P_BINARYCMDCODE);
        switch (cmdCode) {
            case WEBSOCKET_V_BINARYMFILEDATACMDCODE:
                return receiveFile( msg);
            case WEBSOCKET_V_BINARYMFILEDATACMDERRORCODE:
                return ErrorForSendFile(fromWho, msg);
            default:
                return null;
        }
    }

    private TLMsg ErrorForSendFile(Object fromWho, TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYSESSION))
            return createMsg().setParam(RESULT, false);
        int sessionId = (int) msg.getParam(WEBSOCKET_P_BINARYSESSION);
        if (sessionId == 0)
            return createMsg().setParam(RESULT, false);
        netSession.removeBinSessionId(sessionId);
        return createMsg().setParam(RESULT, true);
    }

    private TLMsg receiveFile( TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYSESSION))
            return createMsg().setParam(RESULT, false);
        Object sidObj = msg.getParam(WEBSOCKET_P_BINARYSESSION);
        int sessionId;
        try {
            sessionId = sidObj instanceof Number ? ((Number) sidObj).intValue()
                    : Integer.parseInt(String.valueOf(sidObj));
        } catch (Exception e) {
            return createMsg().setParam(RESULT, false);
        }
        if (sessionId == 0)
            return createMsg().setParam(RESULT, false);
        if (msg.isNull(WEBSOCKET_P_BINARYDATAORDER))
            return createMsg().setParam(RESULT, false);
        synchronized (sessionLock(sessionId)) {
            return receiveFileLocked(msg, sessionId);
        }
    }

    private TLMsg receiveFileLocked( TLMsg msg, int sessionId) {
        int order = (int) msg.getParam(WEBSOCKET_P_BINARYDATAORDER);
        HashMap<String, Object> channelFile = files.get(sessionId);
        if (order == -1) //发送完毕标志
        {
            if (channelFile != null)
                return closeSession(sessionId);
            else
                return createMsg().setParam(RESULT, false);
        }
        if (order == 0)
        {
            byte[] bytes = (byte[]) msg.getParam(WEBSOCKET_P_CONTENT);
            String str = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            LinkedTreeMap<String, Object> fileParams = new Gson().fromJson(str, jsonType);
            if (channelFile == null)
            {
                boolean result = makeFileSessionData(sessionId, fileParams);
                if (result == false)
                    return createMsg().setParam(RESULT, false);
                result = createFile(sessionId, fileParams);
                if (result == false)
                    return createMsg().setParam(RESULT, false);
                channelFile = files.get(sessionId);
            } else
                {
                  boolean result ;
                  if(channelFile.get(WEBSOCKET_P_BINARYDATAIFRETURNSTREAM)!=null && (boolean)channelFile.get(WEBSOCKET_P_BINARYDATAIFRETURNSTREAM) ==true)
                  {
                      result =createInputStream(sessionId,fileParams);
                      if (result == false)
                          return createMsg().setParam(RESULT, false);
                      else
                      {
                          TLMsg fmsg = createMsg().addArgs(channelFile);
                          netSession.saveSesstiondata(String.valueOf(sessionId), fmsg); // for getFile
                      }
                  }
                   else
                    {
                        result = createFile(sessionId, fileParams);
                        if (result == false)
                            return createMsg().setParam(RESULT, false);
                    }
                }
            channelFile.put("order", 0);
            channelFile.put("time", System.currentTimeMillis());
            return createMsg().setParam(RESULT, true).setParam(WEBSOCKET_P_BINARYSESSION, String.valueOf(sessionId));
        }
        if (channelFile == null || channelFile.isEmpty())
            return null;
        int lastOrder = (int) channelFile.get("order");
        if (order - lastOrder != 1) {
            closeStream(sessionId, false);
            return createMsg().setParam(RESULT, false);
        }
        channelFile.put("order", order);
        channelFile.put("time", System.currentTimeMillis());
        byte[] bytes = (byte[]) msg.getParam(WEBSOCKET_P_CONTENT);
        BufferedOutputStream bufferedOutputStream = (BufferedOutputStream) channelFile.get("outputStream");
        try {
            bufferedOutputStream.write(bytes, 0, bytes.length);//再从buffer中取出来保存到本地
        } catch (IOException e) {
            // 写盘失败不能继续报成功：关闭并移除会话、删掉半截文件，让发送方按失败处理
            putLog("file write error: sessionId=" + sessionId + " " + e.getMessage(),
                    LogLevel.ERROR, "receiveBinaryFile");
            String partial = (String) channelFile.get("fileName");
            closeStream(sessionId, false);
            if (partial != null) {
                File f = new File(partial);
                if (f.exists()) f.delete();
            }
            return createMsg().setParam(RESULT, false);
        }
        putLog(" receive data:sessionid:" + sessionId, LogLevel.DEBUG, "receiveBinaryFile");
        return createMsg().setParam(RESULT, true);
    }
    protected TLMsg sendFileErrorMsg(int sessionId){
        // sessionId 必须写会话键：原来两次写 WEBSOCKET_P_BINARYCMDCODE，会话号被错误码覆盖，
        // 对端 ErrorForSendFile 判空后直接返回，发送方永远不知道是哪个会话失败
        TLMsg msg = createMsg().setParam(WEBSOCKET_P_BINARYSESSION,sessionId)
                               .setParam(WEBSOCKET_P_BINARYCMDCODE,WEBSOCKET_V_BINARYMFILEDATACMDERRORCODE)
                               .setParam(WEBSOCKET_P_BINARYMSGID,WEBSOCKET_V_BINARYRECEIVEFILEMSGID);
        return getMsg(this,msg.setMsgId("sendBinary")) ;
    }
    public TLMsg sendBinary(Object fromWho, TLMsg msg) {
        if (msg.isNull(WEBSOCKET_P_BINARYCMDCODE))
            return createMsg().setParam(RESULT, false);
        List userChannels = getUserChannels(msg);
        if (userChannels == null)
            return createMsg().setParam(RESULT, false);
        int cmdCode = (int) msg.getParam(WEBSOCKET_P_BINARYCMDCODE);
        int sessionId = getBinarySessionId(msg);
        String binaryMsgid = (msg.isNull(WEBSOCKET_P_BINARYMSGID)) ? WEBSOCKET_V_BINARYRECEIVEFILEMSGID : (String) msg.getParam(WEBSOCKET_P_BINARYMSGID);
        msg.removeParam(WEBSOCKET_P_BINARYSESSION);
        msg.removeParam(WEBSOCKET_P_IFMAKESESSION);
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.putAll(msg.getArgs());
        contentMap.put(WEBSOCKET_P_BINARYSESSION, String.valueOf(sessionId));
        String contentStr = new Gson().toJson(contentMap);
        byte[] contentStrBytes = contentStr.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        boolean result = binarySend(userChannels, binaryMsgid, (byte) cmdCode, sessionId, contentStrBytes, contentStrBytes.length, 0);
        if (result)
            return createMsg().setParam(RESULT, true).setParam(WEBSOCKET_P_BINARYSESSION, sessionId);
        else {
            if (sessionId > 0)
                netSession.removeBinSessionId(sessionId);
            return createMsg().setParam(RESULT, false);
        }
    }

    public TLMsg sendFile(Object fromWho, TLMsg msg) {
        int cmdOrder = WEBSOCKET_V_BINARYMFILEDATACMDCODE;
        InputStream inputStream = (InputStream) msg.getParam(WEBSOCKET_P_SENDINPUTSTREAM);
        String filePath = (String) msg.getParam(WEBSOCKET_P_SENDFILENAME);
        String fileName;
        File file = null;
        if (inputStream == null) {
            file = new File(filePath);
            if (!file.exists())
                return createMsg().setParam(RESULT, false);
            try {
                inputStream = new FileInputStream(file);
            } catch (FileNotFoundException e) {
                return createMsg().setParam(RESULT, false);
            }
            fileName = file.getName();
        } else {
            msg.removeParam(WEBSOCKET_P_SENDINPUTSTREAM);
            fileName = filePath;
        }
        String binaryMsgid = (msg.isNull(WEBSOCKET_P_BINARYMSGID)) ? WEBSOCKET_V_BINARYRECEIVEFILEMSGID : (String) msg.getParam(WEBSOCKET_P_BINARYMSGID);
        msg.setParam(WEBSOCKET_P_SENDFILENAME, fileName)
                .setParam(WEBSOCKET_P_IFMAKESESSION, true)
                .setParam(WEBSOCKET_P_BINARYCMDCODE, cmdOrder)
                .setParam(WEBSOCKET_P_BINARYMSGID, binaryMsgid);
        TLMsg resultMsg = sendBinary(this, msg);
        if (resultMsg.parseBoolean(RESULT, false) == false) {
            try {
                inputStream.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
            return resultMsg;
        }
        int sessionId = (int) resultMsg.getParam(WEBSOCKET_P_BINARYSESSION);
        List userChannels = getUserChannels(msg);
        if (userChannels == null) {
            // 已打开的输入流必须关闭（调用方传入的流也由本方法接管）
            try { inputStream.close(); } catch (IOException ignored) { }
            return createMsg().setParam(RESULT, false);
        }
        byte[] buf = new byte[4096];
        int size;
        int order = 1;   //包序列号 ,从1开始
        Long startTime = moduleFactory.getRunTime(false);
        boolean ifSucess = true;
        try {
            while (-1 != (size = inputStream.read(buf))) {
                boolean result = binarySend(userChannels, binaryMsgid, (byte) cmdOrder, sessionId, buf, size, order);
                order++;
                if (result == false) {
                    ifSucess = false;
                    break;
                }
            }
            // 传输完毕后，发送结束标志，order为-1
            boolean result = binarySend(userChannels, binaryMsgid, (byte) cmdOrder, sessionId, null, 0, -1);
            if (result == false)
                ifSucess = false;
        } catch (Exception e) {
            ifSucess = false;
        }
        try {
            inputStream.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
        netSession.removeBinSessionId(sessionId);
        if (ifSucess == false) {
            putLog(filePath + " :传输失败", LogLevel.DEBUG, "putFile");
            return createMsg().setParam(RESULT, false);
        }
        Long takeTime = moduleFactory.getRunTime(false) - startTime;
        putLog(filePath + " :传输时间:" + takeTime, LogLevel.DEBUG, "putFile");
        return createMsg().setParam(RESULT, true);
    }

    protected boolean binarySend(List userChannels, String binaryMsgid, byte cmdCode, int sessionId, byte[] contentStrBytes, int length, int i) {
        return false;
    }

    protected List getUserChannels(TLMsg msg) {
        return null;
    }

    protected int getBinarySessionId(TLMsg msg) {
        int sessionId = 0;
        if (msg.isNull(WEBSOCKET_P_BINARYSESSION) && msg.parseBoolean(WEBSOCKET_P_IFMAKESESSION, false) == true)
            sessionId = netSession.makeBinSessionId();
        else {
            if (msg.getParam(WEBSOCKET_P_BINARYSESSION) instanceof String)
                sessionId = Integer.valueOf((String) msg.getParam(WEBSOCKET_P_BINARYSESSION));
            else if (msg.getParam(WEBSOCKET_P_BINARYSESSION) instanceof Integer)
                sessionId = (int) msg.getParam(WEBSOCKET_P_BINARYSESSION);
        }
        return sessionId;
    }

    private TLMsg getFile(Object fromWho, TLMsg msg) {
        int sessionId = netSession.makeBinSessionId();
        msg.setParam(WEBSOCKET_P_BINARYSESSION, String.valueOf(sessionId));
        TLMsg serverMsg = createMsg().setMsgId("getFile").addMap(msg.getArgs())
                .setParam(MSG_P_PARAMS, msg.getArgs());
        makeFileSessionData(sessionId, msg.getArgs());
        netSession.saveSessionId(String.valueOf(sessionId));
        TLMsg resultMsg = getMsg(this, serverMsg);
        Boolean result = resultMsg != null && resultMsg.parseBoolean(RESULT, false);
        if (result == false)
        {
            cleanupFileSession(sessionId);
            return createMsg().setParam(RESULT, false);
        }
        long deadline = System.currentTimeMillis() + getFileTimeoutMs;
        do {
            HashMap<String, Object> channelFile = null ;
            try {
                Thread.sleep(1000);
                if (System.currentTimeMillis() > deadline) {
                    putLog("getFile timeout: sessionId=" + sessionId, LogLevel.WARN, "getFile");
                    cleanupFileSession(sessionId);
                    return createMsg().setParam(RESULT, false);
                }
                channelFile = files.get(sessionId);
                if (channelFile == null) {
                    cleanupFileSession(sessionId);
                    return createMsg().setParam(RESULT, false);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                TLMsg returnMsg = netSession.returnServerMsg(String.valueOf(sessionId));
                if (returnMsg == null) {
                    cleanupFileSession(sessionId);
                    return createMsg().setParam(RESULT, false);
                }
                TLMsg out;
                if(returnMsg.parseBoolean(WEBSOCKET_P_BINARYDATAIFRETURNSTREAM,false) ==true)
                    out = returnMsg;
                else
                    out = returnFileMsg(returnMsg.getArgs());
                cleanupFileSession(sessionId);   // 成功路径也回收 session 索引（原来只靠 30s 超时兜底）
                return out;
            }
        } while (true);
    }

    /** 清掉文件会话的所有索引（files/netSession/channelSessions），避免 getFile 无限等待与残留 */
    private void cleanupFileSession(int sessionId) {
        synchronized (sessionLock(sessionId)) {
            files.remove(sessionId);
            if (netSession != null) {
                netSession.removeSessionId(String.valueOf(sessionId));
                netSession.removeBinSessionId(sessionId);
            }
            for (Map.Entry<String, CopyOnWriteArrayList<Integer>> e : channelSessions.entrySet()) {
                e.getValue().remove(Integer.valueOf(sessionId));
                if (e.getValue().isEmpty())
                    channelSessions.remove(e.getKey(), e.getValue());
            }
        }
    }

    private TLMsg returnFileMsg(HashMap fileMap) {
        String tmpfile = (String) fileMap.get("fileName");
        String realFileName = (String) fileMap.get("realFileName");
        String savePath = (String) fileMap.get("savePath");
        File tmpFileObj = new File(tmpfile);
        if (savePath == null || savePath.isEmpty())
            savePath = tmpFileObj.getParent();
        String realfilePath = savePath + File.separator + realFileName;
        File realFile = new File(realfilePath);
        // 用 Files.move(REPLACE_EXISTING) 原子替换：旧实现先 delete 旧文件再 renameTo，
        // rename 失败会把旧文件和新文件一起丢掉
        try {
            try {
                Files.move(tmpFileObj.toPath(), realFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFileObj.toPath(), realFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            putLog("rename failed: " + tmpFileObj.getPath() + " -> " + realfilePath + " : " + e,
                    LogLevel.ERROR, "returnFileMsg");
            return createMsg().setParam(RESULT, false);
        }
        return createMsg().setParam("fileName", realFileName)
                .setParam("savePath", savePath)
                .setParam("filePath", realfilePath);
    }

    private boolean makeFileSessionData(int sessionId, Map<String, Object> args) {
        // 已达上限就拒绝，不能等超过后再拒（原来 > 会多放一个）
        if (files.size() >= maxSessions)
            return false;
        String realFileName = (String) args.get("fileName");
        realFileName = changeFileName(realFileName);
        //   realFileName=realFileName.replaceAll("[\\s\\\\/:\\*\\?\\\"<>\\|]","_");
        String fileName = filePath + File.separator + sessionId + "__" + realFileName;
         HashMap<String, Object> channelMap = new HashMap<>();
        channelMap.putAll(args);
        channelMap.put("fileName", fileName);
        channelMap.put("realFileName", realFileName);
        //创建的一个写出的缓冲流
        channelMap.put("time", System.currentTimeMillis());
        channelMap.put("order", -1);
        files.put(sessionId, channelMap);
        putLog(sessionId + "make File Session Data:" + fileName, LogLevel.DEBUG, "startFile");
        return true;
    }
    private boolean createFile(int sessionId ,Map<String, Object> args) {
        HashMap<String, Object> channelMap = files.get(sessionId);
        if(channelMap.get("outputStream")!=null)
            return true ;
        String fileName = (String) channelMap.get("fileName");
        OutputStream fileOutputStream = null;
        File file = new File(fileName);
        try {
            fileOutputStream = new FileOutputStream(file);
        } catch (FileNotFoundException e) {
            putLog("file dont create:" + fileName, LogLevel.ERROR, "startFile");
            return false;
        }
        String channel = (String) args.get(USERMANAGER_P_USERCHANNEL);
        channel = getChannel(channel);
        channelMap.put("channel", channel);
        //创建的一个写出的缓冲流
        BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(fileOutputStream);
        channelMap.put("outputStream", bufferedOutputStream);
        channelMap.put("foutputStream", fileOutputStream);
        boolean result = channelSessionsPut(channel, sessionId);
        if (result == false) {
            closeStream(sessionId, false);
            return false;
        }
        return true;
    }
    private boolean createInputStream(int sessionId ,Map<String, Object> args) {
        HashMap<String, Object> channelMap = files.get(sessionId);
        if(channelMap.get("outputStream")!=null)
            return true ;
        PipedInputStream  pipedInputStream = new PipedInputStream();
        OutputStream pipedOutputStream=null;
        try {
            pipedOutputStream = new PipedOutputStream(pipedInputStream);
        } catch (IOException e) {
            e.printStackTrace();
            return false ;
        }
        String channel = (String) args.get(USERMANAGER_P_USERCHANNEL);
        channel = getChannel(channel);
        channelMap.put("channel", channel);
        //创建的一个写出的缓冲流
        BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(pipedOutputStream);
        channelMap.put("outputStream", bufferedOutputStream);
        channelMap.put("foutputStream", pipedOutputStream);
        channelMap.put("inputStream", pipedInputStream);
        boolean result = channelSessionsPut(channel, sessionId);
        if (result == false) {
            closeStream(sessionId, false);
            return false;
        }
        return true;
    }
    private String changeFileName(String realFileName) {
        // 文件名缺失时不能继续 indexOf(".")（NPE）：按无效名生成时间戳名
        if (realFileName == null || realFileName.isEmpty())
            return System.currentTimeMillis() + "";
        boolean result = isFileNameValid(realFileName);
        if (result == true)
            return realFileName;
        String fileName = System.currentTimeMillis() + "";
        if (realFileName.indexOf(".") == -1)
            return fileName;
        String suffix = StringUtils.substringAfterLast(realFileName, ".");
        if (suffix == null || suffix.isEmpty())
            return fileName;
        if (suffix.length() > 4)
            return fileName;
        return fileName + "." + suffix;
    }

    private static boolean isFileNameValid(String name) {
        if (name == null || name.length() > 255) {
            return false;
        } else {
            return name.matches("^[a-zA-Z0-9](?:[a-zA-Z0-9 ._-]*[a-zA-Z0-9])?\\.[a-zA-Z0-9_-]+$");
        }
    }

    protected TLMsg closeSession(int sessionId) {
        HashMap<String, Object> channelFile = files.get(sessionId);
        if (channelFile == null)
            return createMsg().setParam(RESULT, false);
        closeStream(sessionId, true);
        TLMsg fmsg = createMsg().addArgs(channelFile);
        netSession.saveSesstiondata(String.valueOf(sessionId), fmsg); // for getFile
        String msgid = (String) channelFile.get(MSG_P_MSGID);
        if (msgid == null)
            return createMsg().setParam(RESULT, true);
        channelFile.remove("outputStream");
        fmsg.setMsgId(msgid);
        return putMsg(msgHandler, fmsg);
    }

    private synchronized boolean channelSessionsPut(String channel, int sessionId) {
        if (channelSessions.containsKey(channel)) {
            List<Integer> sessionList = channelSessions.get((channel));
            if (sessionList.contains(sessionId))
                return false;
            else {
                sessionList.add(sessionId);
                return true;
            }
        }
        CopyOnWriteArrayList<Integer> sessionList = new CopyOnWriteArrayList();
        sessionList.add(sessionId);
        channelSessions.put(channel, sessionList);
        return true;
    }

    protected void onUserLogout(Object fromWho, TLMsg msg) {
        String channel = (String) msg.getParam(USERMANAGER_P_USERCHANNEL);
        if (channel == null)
            channel = Thread.currentThread().getId() + "";
        // ConcurrentHashMap.contains 是按 value 查找（containsValue 语义），值类型是 List，
        // 永远查不到 String channel → 登出清理被整体跳过。必须按 key 判断。
        if (!channelSessions.containsKey(channel))
            return;
        List<Integer> sessionList = channelSessions.get(channel);
        if (sessionList.isEmpty())
            return;
        for (Integer sessionid : sessionList) {
            synchronized (sessionLock(sessionid)) {
                HashMap<String, Object> channelFile = files.get(sessionid);
                if (channelFile == null)
                    continue;       // 不能 return：后面其余会话仍需要清理
                channelFile.put("logout", true);
                String fileName = (String) channelFile.get("fileName");
                closeStream(sessionid, false);
                File file = new File(fileName);
                if (file.exists())
                    file.delete();
                cleanupFileSession(sessionid);
            }
        }
        channelSessions.remove(channel);
    }

    protected void closeStream(int sessionid, boolean ifEnd) {
        HashMap<String, Object> channelFile = files.get(sessionid);
        if (channelFile == null)
            return;
        String logMsg = (ifEnd) ? "文件接收完毕" : "文件接收失败";
        BufferedOutputStream bufferedOutputStream = (BufferedOutputStream) channelFile.get("outputStream");
        if(bufferedOutputStream !=null)
        {
           try {
                bufferedOutputStream.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        OutputStream fileOutputStream = (OutputStream) channelFile.get("foutputStream");
        if(fileOutputStream !=null)
        {
            try {
                fileOutputStream.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        String channel = (String) channelFile.get("channel");
        String fileName = (String) channelFile.get("fileName");
        files.remove(sessionid);
        synchronized (channelSessions) {
            List<Integer> sessionList = channelSessions.get(channel);
            if (sessionList != null && !sessionList.isEmpty()) {
                int index = sessionList.indexOf(sessionid);
                if (index != -1)
                    sessionList.remove(index);
                if (sessionList.isEmpty())
                    channelSessions.remove(channel);
            }
        }
        putLog(fileName + ":" + logMsg, LogLevel.DEBUG, "endfile");
    }

    private String getChannel(String channel) {
        if (channel == null)
            channel = Thread.currentThread().getId() + "";
        return channel;
    }
}
