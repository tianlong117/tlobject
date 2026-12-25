package cn.tianlong.tlobject.servletutils.clientinterface;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.modules.LogLevel;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.internal.LinkedTreeMap;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.Map;

import static cn.tianlong.tlobject.servletutils.TLParamString.CLIENT_R_CONTENT;
import static cn.tianlong.tlobject.servletutils.TLParamString.CLIENT_P_VARNAME;

public class TLWJsonInInterface extends TLWDirectInInterface {
    /** 类型标记（匿名子类反射取泛型）：每请求 new 一次的代价约为解析本身数倍，必须缓存 */
    private static final Type JSON_MAP_TYPE = new TypeToken<Map<String, Object>>() {}.getType();
    protected Gson gson;
    public TLWJsonInInterface(){
        super();
    }
    public TLWJsonInInterface(String name ){
        super(name);
    }
    public TLWJsonInInterface(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }

    @Override
    protected TLBaseModule init() {
        gson =new Gson();
        return this ;
    }

    @Override
    protected TLMsg getContentFromUser(Object fromWho, TLMsg msg) {
        TLMsg returnMsg=super.getContentFromUser(fromWho,msg);
        if(returnMsg ==null)
            return null ;
        String jstr = (String) returnMsg.getParam(CLIENT_R_CONTENT);
        if(jstr ==null)
            return null ;
        // 注意：这里通过 super 读的是原始 body（request.getInputStream）。同一请求若再调
        // getDataFromUser（request.getParameterMap），form-urlencoded body 已被消费、拿到空参数；
        // 一个请求只用一套输入接口，不要混着取
        LinkedTreeMap<String, Object> contentmap;
        try {
            contentmap = gson.fromJson(jstr, JSON_MAP_TYPE);
            // 将解析后的数据存入线程上下文，供后续模块使用
            setThreadData("jsonRequestBody", contentmap);
        }catch (JsonSyntaxException | StackOverflowError e){
            // 深层嵌套 JSON 会爆栈（StackOverflowError 不是 Exception）——与输出侧同口径兜住
            // 只记摘要：登录等请求的完整 body 里有明文密码（bodyExcerpt 已脱敏）
            putLog("客户端发送非json字符;"+bodyExcerpt(jstr),LogLevel.WARN,"getContentFromUser");
            return null ;
        }
        if(contentmap!=null )
        {
            // 显式配置字段白名单（varname 存在且不是 *）时按白名单过滤；
            // 未配置/通配 * 是 JSON 路由的默认全量约定，保持原行为
            Map<String, Object> selected = filterByVarname(msg, contentmap);
            returnMsg.clear();
            return  returnMsg.addArgs(selected) ;
        }
        return  null ;
    }

    /** 按消息的 varname 白名单过滤 JSON 字段；varname 缺失/为空/含 "*" 时返回全部 */
    protected Map<String, Object> filterByVarname(TLMsg msg, Map<String, Object> contentmap) {
        if (msg == null || contentmap == null)
            return contentmap;
        Object raw = msg.getParam(CLIENT_P_VARNAME);
        if (raw == null)
            return contentmap;
        String[] varnames = null;
        if (raw instanceof String[]) {
            varnames = (String[]) raw;
        } else if (raw instanceof String) {
            String s = ((String) raw).trim();
            varnames = s.isEmpty() ? null : s.split(";");
        } else {
            Object arr = msg.getArrayParam(CLIENT_P_VARNAME, null);
            if (arr instanceof String[])
                varnames = (String[]) arr;
        }
        if (varnames == null || varnames.length == 0)
            return contentmap;
        for (String v : varnames) {
            if ("*".equals(v == null ? null : v.trim()))
                return contentmap;
        }
        Map<String, Object> selected = new java.util.LinkedHashMap<>();
        for (String v : varnames) {
            if (v == null) continue;
            String key = v.trim();
            if (!key.isEmpty() && contentmap.containsKey(key))
                selected.put(key, contentmap.get(key));
        }
        return selected;
    }

    @Override
    protected TLMsg getDataFromUser(Object fromWho, TLMsg msg) {
       return getContentFromUser( fromWho,  msg);
    }
}
