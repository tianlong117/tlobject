package cn.tianlong.tlobject.utils;

public class TLToolsUtils {

    public static  String  exceptionToString (Exception exception){
        if (exception == null)
            return "";
        StringBuilder sb = new StringBuilder();
        sb.append("exception:\n");
        // 与 TLBaseModule.putLog(Exception) 同口径展开 cause 链，避免只看到最外层包装异常
        int depth = 0;
        for (Throwable t = exception; t != null && depth < 10; t = t.getCause(), depth++) {
            if (depth > 0)
                sb.append("Caused by: ");
            sb.append(t.toString());
            sb.append("\n");
            StackTraceElement[] stackArray = t.getStackTrace();
            for (int i = 0; i < stackArray.length; i++) {
                sb.append("  ");
                sb.append(i);
                sb.append(". ");
                sb.append(stackArray[i].toString());
                sb.append("\n");
            }
        }
        return  sb.toString();
    }
}
