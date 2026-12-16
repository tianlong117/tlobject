package cn.tianlong.tlobject.servletutils.clientinterface;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLModuleConfig;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;

import cn.tianlong.tlobject.servletutils.TLWServModule;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.templateresolver.ServletContextTemplateResolver;
import org.xmlpull.v1.XmlPullParser;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import static cn.tianlong.tlobject.servletutils.TLParamString.*;

public class TLThymeleafOutInterface extends TLBaseClientDataOutInterface {
    protected TemplateEngine templateEngine;
    protected String templatePath;
    protected HashMap<String, HashMap<String, String>> templates;

    public TLThymeleafOutInterface() {
        super();
    }

    public TLThymeleafOutInterface(String name) {
        super(name);
    }

    public TLThymeleafOutInterface(String name, TLObjectFactory modulefactory) {
        super(name, modulefactory);
    }

    @Override
    protected void initProperty() {
        super.initProperty();
        if (this.params != null && this.params.get("templatePath") != null) {
            this.templatePath = (String) this.params.get("templatePath");
            params.remove("templatePath");
        }
    }

    @Override
    protected TLBaseModule init() {
        ServletContext servletContext = getContext();
        ServletContextTemplateResolver templateResolver = new ServletContextTemplateResolver(servletContext);
        templateResolver.setTemplateMode(org.thymeleaf.templatemode.TemplateMode.HTML);
        String dir ;
        if(templatePath !=null && !templatePath.isEmpty())
            dir =templatePath ;
        else
            dir="/WEB-INF/templates/";
        templateResolver.setPrefix(dir);
        templateResolver.setSuffix(".html");
        if (params.get("cacheTTL") != null && !params.get("cacheTTL").isEmpty()) {
            Long cacheTTl = Long.parseLong(params.get("cacheTTL"));
            templateResolver.setCacheTTLMs(cacheTTl);
        }
        templateEngine = new TemplateEngine();
        templateEngine.setTemplateResolver(templateResolver);
        return this;
    }

    @Override
    protected Object setConfig() {
        myConfig config = new myConfig(configFile, moduleFactory.getConfigDir());
        mconfig = config;
        super.setConfig();
        templates = config.getTemplates();
        return config;
    }

    @Override
    protected TLMsg putContentToUser(Object fromWho, TLMsg msg) {
        String outContent = (String) msg.getParam(CLIENT_P_CONTENT);
        return responseWrite(outContent, (String) msg.getParam(CHARSET));
    }

    @Override
    protected TLMsg putDataToUser(Object fromWho, TLMsg msg) {
        Object odObj = msg.getParam(CLIENT_P_OUDDATA);
        if (!(odObj instanceof TLWServModule.outData)) {   // 调用方漏传 outData 时不要 NPE
            putLog("putDataToUser: outData 参数缺失或类型错误", LogLevel.ERROR, "putDataToUser");
            return null;
        }
        outData outData = (TLWServModule.outData) odObj;
        String dataid = outData.getDataId();
        LinkedHashMap<String, Object> datas = (LinkedHashMap<String, Object>) outData.getParam(CLIENT_P_OUDDATA);
        boolean hastemp = true;
        String template = "";
        if (templates != null && dataid != null) {
            HashMap<String, String> dataHash = templates.get(dataid);
            if (dataHash != null) {
                template = dataHash.get("template");
                if (template == null)
                    hastemp = false;
            } else
                hastemp = false;
        } else
            hastemp = false;
        String outContent;
        if (hastemp == false) {
            StringBuilder buffer = new StringBuilder();
            for (String key : datas.keySet()) {
                String data = "";
                if (datas.get(key) != null)
                    data = datas.get(key).toString();
                buffer.append(data);
            }
            outContent = buffer.toString();
            return responseWrite(outContent, (String) msg.getParam(CHARSET));
        }
        HttpServletRequest request = getRequest();
        HttpServletResponse response = getResponse();
        if (request == null || response == null) {
            putLog("putDataToUser: 无请求上下文，无法渲染模板: " + template, LogLevel.WARN, "putDataToUser");
            return createMsg().setParam(RESULT, false).setParam("writeFailed", true);
        }
        if (datas == null) {
            putLog("putDataToUser: outData 内容为空，无法渲染模板", LogLevel.ERROR, "putDataToUser");
            return createMsg().setParam(RESULT, false);
        }
        String charset = (String) msg.getParam(CHARSET);
        if (charset == null)
            charset = "UTF-8";
        String contentType = "text/html;charset=" + charset;
        try {
            response.setContentType(contentType);
            response.setHeader("Pragma", "no-cache");
            response.setHeader("Cache-Control", "no-cache");
            response.setDateHeader("Expires", 0);
            WebContext ctx = new WebContext(request, response, request.getServletContext(), request.getLocale());
            for (String key : datas.keySet()) {
                ctx.setVariable(key, datas.get(key));
            }
            PrintWriter printWriter = response.getWriter();
            templateEngine.process(template, ctx, printWriter);
            return createMsg().setParam(RESULT, true);
        } catch (Exception e) {
            // IOException + 模板运行时异常（TemplateProcessingException 等）都要收口，不能逃出框架异常链
            putLog("thymeleaf render failed: template=" + template + " err=" + e, LogLevel.ERROR, "putDataToUser");
            return createMsg().setParam(RESULT, false).setParam("writeFailed", true);
        }
    }

    protected class myConfig extends TLModuleConfig {
        protected HashMap<String, HashMap<String, String>> templates;

        public myConfig(String configFile, String configDir) {
            super(configFile, configDir);
        }

        public myConfig() {

        }

        public HashMap getTemplates() {
            return templates;
        }

        protected void myConfig(XmlPullParser xpp) {
            super.myConfig(xpp);
            try {
                if (xpp.getName().equals("templates")) {
                    templates = getHashMap(xpp, "templates", "dataid");
                }

            } catch (Throwable t) {
                putLog("TLThymeleaf config parse error:" + t.toString(), LogLevel.WARN);
            }
        }

    }
}
