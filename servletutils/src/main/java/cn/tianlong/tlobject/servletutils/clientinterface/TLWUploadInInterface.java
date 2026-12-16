package cn.tianlong.tlobject.servletutils.clientinterface;


import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.modules.LogLevel;
import java.util.HashMap;

import static cn.tianlong.tlobject.servletutils.TLParamString.*;

public class TLWUploadInInterface extends TLBaseClientDataInInterface {

    public TLWUploadInInterface(){
        super();
    }
    public TLWUploadInInterface(String name ){
        super(name);
    }
    public TLWUploadInInterface(String name , TLObjectFactory modulefactory){
        super(name,modulefactory);
    }


    @Override
    protected TLBaseModule init() {
        return this ;
    }

    @Override
    protected TLMsg getContentFromUser(Object fromWho, TLMsg msg) {
       return null ;
    }

    @Override
    protected TLMsg getDataFromUser(Object fromWho, TLMsg msg) {
        TLMsg umsg = createMsg().setAction(UPLOADFILE_UPLOAD);
        if (params != null) {
            // 单位对齐 uploadFile 模块配置：本模块的 filesize 按 MB 配置，而消息参数
            // UPLOADFILE_P_FILESIZE 在 uploadFile/webui 里是字节（原来原样透传成了"1 字节"）
            Object fs = params.get(UPLOADFILE_P_FILESIZE);
            if (fs != null && !String.valueOf(fs).trim().isEmpty()) {
                try {
                    long bytes = Long.parseLong(String.valueOf(fs).trim()) * 1024L * 1024L;
                    umsg.setParam(UPLOADFILE_P_FILESIZE, bytes);
                } catch (NumberFormatException e) {
                    putLog("uploadInInterface: filesize 配置非法: " + fs, LogLevel.WARN, "getDataFromUser");
                }
            }
            Object ft = params.get(UPLOADFILE_P_FILETYPES);
            if (ft != null && !String.valueOf(ft).isEmpty())
                umsg.setParam(UPLOADFILE_P_FILETYPES ,ft);
            Object fp = params.get(UPLOADFILE_P_FILEPATH);
            if (fp != null && !String.valueOf(fp).isEmpty())
                umsg.setParam(UPLOADFILE_P_FILEPATH, fp);
        }
        TLMsg returnMsg= putMsgIfMissingOk(M_UPLOADFILE, umsg);
        if (returnMsg == null)          // uploadFile 未配置/创建失败
            return createMsg().setParam(UPLOADFILE_R_ERROR, true);
        Object paramsObj = returnMsg.getParam(UPLOADFILE_R_UPLOADPARAMS);
        if (paramsObj instanceof java.util.Map) {
            java.util.Map<?, ?> dataMap = (java.util.Map<?, ?>) paramsObj;
            String[] varname = (String[]) msg.getParam(CLIENT_P_VARNAME);
            if (varname == null || varname.length == 0) {
                for (Object keyObj : dataMap.keySet()) {
                    String key = String.valueOf(keyObj);
                    returnMsg.setParam(key, dataMap.get(keyObj));
                }
            } else {
                for (String key : varname)
                    returnMsg.setParam(key, dataMap.get(key));
            }
        }
        return  returnMsg ;
    }
}
