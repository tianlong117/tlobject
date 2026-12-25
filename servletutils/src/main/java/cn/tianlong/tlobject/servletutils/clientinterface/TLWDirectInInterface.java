package cn.tianlong.tlobject.servletutils.clientinterface;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import javax.servlet.http.HttpServletRequest;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.util.Map;

import static cn.tianlong.tlobject.servletutils.TLParamString.CLIENT_P_VARNAME;
import static cn.tianlong.tlobject.servletutils.TLParamString.CLIENT_R_CONTENT;

public class TLWDirectInInterface extends TLBaseClientDataInInterface {

    /** 请求体读取上限（防大 body 整段读入内存 OOM；params.maxBodyBytes 可覆盖，默认 10MB，<=0 不限） */
    protected long maxBodyBytes = 10L * 1024 * 1024;

    @Override
    protected void setModuleParams() {
        super.setModuleParams();
        if (params != null && params.get("maxBodyBytes") != null) {
            try {
                maxBodyBytes = Long.parseLong(params.get("maxBodyBytes").trim());
            } catch (NumberFormatException ignored) { }
        }
    }

    public TLWDirectInInterface(){
        super();
    }
    public TLWDirectInInterface(String name ){
        super(name);
    }
    public TLWDirectInInterface(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }


    @Override
    protected TLBaseModule init() {
        return this ;
    }

    @Override
    protected TLMsg getContentFromUser(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=createMsg();
        HttpServletRequest request =getRequest();
        if (request == null) {
            // 请求上下文已失效（非请求线程 / 服务关闭瞬间线程回收）：返回空内容，避免 NPE
            return returnMsg;
        }
        try {
            if (maxBodyBytes > 0 && request.getContentLengthLong() > maxBodyBytes) {
                putLog("请求体过大(" + request.getContentLengthLong() + " > " + maxBodyBytes
                        + ")，拒绝读取", LogLevel.WARN, "getContentFromUser");
                return returnMsg;
            }
        } catch (Throwable ignored) { }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(request.getInputStream(),charset))) {
            // 按字符块读，不能用 readLine：readLine 会吃掉所有换行符，
            // 非 JSON 的文本/XML 请求体会被改写（多行 JSON 也会变成一行拼接）
            char[] buf = new char[4096];
            int n;
            long total = 0;
            StringBuilder sb = new StringBuilder();
            while ((n = br.read(buf, 0, buf.length)) != -1) {
                total += n;
                if (maxBodyBytes > 0 && total > maxBodyBytes) {
                    putLog("请求体超过上限(" + maxBodyBytes + ")，已截断丢弃", LogLevel.WARN, "getContentFromUser");
                    return createMsg();
                }
                sb.append(buf, 0, n);
            }
            return returnMsg.setParam(CLIENT_R_CONTENT, sb.toString());
        } catch (IOException e) {
            e.printStackTrace();
            return returnMsg;
        }
    }

    @Override
    protected TLMsg getDataFromUser(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=createMsg();
        HttpServletRequest request =getRequest();
        if (request == null) {
            // 请求上下文已失效（非请求线程 / 服务关闭瞬间线程回收）：返回空输入，避免 NPE
            return returnMsg;
        }
        try {
            request.setCharacterEncoding(charset);
        } catch (UnsupportedEncodingException e) {
            e.printStackTrace();
        }
        String[] varname = (String[]) msg.getArrayParam(CLIENT_P_VARNAME,null);
        if(varname ==null || varname.length ==0)
            return returnMsg;
        Map<String, String[]> dataMap = request.getParameterMap();
        if(dataMap ==null || dataMap.isEmpty())
            return returnMsg ;
        if(varname[0].equals("*"))
        {
            for (String key : dataMap.keySet()) {
                String[] value = dataMap.get(key);
                if(value.length==1)
                    returnMsg.setParam(key,value[0]);
                else
                    returnMsg.setParam(key,value);
            }
        }
        else{
            for(String var : varname){
                String[] value = dataMap.get(var);
                if(value ==null)
                    continue;
                if(value.length==1)
                    returnMsg.setParam(var,value[0]);
                else
                    returnMsg.setParam(var,value);
            }
        }
        return returnMsg;
    }
}
