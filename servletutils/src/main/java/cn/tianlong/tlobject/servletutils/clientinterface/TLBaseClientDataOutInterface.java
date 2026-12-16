package cn.tianlong.tlobject.servletutils.clientinterface;


import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.servletutils.TLWServModule;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashMap;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

public abstract class TLBaseClientDataOutInterface extends TLWServModule {
    protected String charset;
    public TLBaseClientDataOutInterface(){
        super();
    }
    public TLBaseClientDataOutInterface(String name ) {
        super(name);
    }
    public TLBaseClientDataOutInterface(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }
    @Override
    protected void initProperty() {
        super.initProperty();
        if (params != null && params.get(CHARSET) != null)
             charset = params.get(CHARSET);
        if(charset ==null)
        {
            HashMap<String,String> appParams=getAppParams();
            if(appParams.get(CHARSET)!=null)
                charset =appParams.get(CHARSET);
        }
    }
    @Override
    public TLMsg getMsg(Object fromWho, TLMsg msg) {
        return  runAction(fromWho,msg);
    }
    @Override
    protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=null;
        switch (msg.getAction()) {
            case OUTINTERFACE_PUTDATATOUSER:
                returnMsg=putDataToUser(fromWho,msg);
                break;
            case OUTINTERFACE_PUTCONTENTTOUSER:
                returnMsg=putContentToUser(fromWho,msg);
                break;
            default:

        }
        return returnMsg ;
    }
    /** 响应 Content-Type（不含 charset）；JSON 等输出接口按需覆盖 */
    protected String responseContentType() {
        return "text/html";
    }

    protected TLMsg responseWrite(String content , String charset){
        if(charset ==null)
            charset =this.charset ;
        PrintWriter out = null;
        HttpServletResponse response =getResponse();
        if (response == null) {
            // 请求上下文已失效（服务关闭瞬间线程回收）：放弃输出，避免 NPE；同时明确标记未写出
            return createMsg().setParam(CLIENT_R_OUTCONTENT, content)
                    .setParam(RESULT, false).setParam("writeFailed", true);
        }
        response.setContentType(responseContentType() + ";charset=" + (charset != null ? charset : "UTF-8"));
        boolean failed = false;
        try {
            out = response.getWriter();
            out.write(content);
            out.flush();
        } catch (Exception e) {
            failed = true;
            // 客户端提前断连时写/关流都会抛；也可能是响应已用 OutputStream 导致 getWriter 抛 ISE：
            // 响应可能已 commit，不能再让异常冒到框架异常链
            putLog("response write failed: " + e.getMessage(), LogLevel.WARN, "responseWrite");
        } finally {
            if (out != null) {
                try { out.close(); } catch (Exception ignored) { }
            }
        }
        return createMsg().setParam(CLIENT_R_OUTCONTENT ,content)
                .setParam(RESULT, !failed)
                .setParam("writeFailed", failed);
    }
    protected abstract TLMsg putContentToUser(Object fromWho, TLMsg msg);

    protected abstract TLMsg putDataToUser(Object fromWho, TLMsg msg) ;
}
