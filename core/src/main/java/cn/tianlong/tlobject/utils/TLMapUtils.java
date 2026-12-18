package cn.tianlong.tlobject.utils;

import java.util.*;

public class TLMapUtils {
    public static boolean isNull(Map map,String param )
    {
        if(map ==null)
            return  true;
        if( !map.containsKey(param))
            return  true;
        Object value = map.get(param);
        if(value==null)
            return  true ;
        return false ;
    }
    public static Object getValue(Map map,String param ,Object defaultValue)
    {
        if(map == null || !map.containsKey(param))
            return  defaultValue;
        Object value = map.get(param);
        if(value == null)
            return  defaultValue ;
        return value ;
    }
    public static Long getLongValue(Map map,String param ,Long defaultValue)
    {
         Object value  =getValue( map, param ,defaultValue);
         // 统一按 Number 转换（与 getIntParam 同口径）：JSON 经 Gson 是 Double、
         // 代码里常是 Integer，严格匹配 Long 会把有效值误当默认值
         if(value instanceof Number)
             return ((Number) value).longValue() ;
         return defaultValue ;
    }
    public static Double getDoubleValue(Map map,String param ,Double defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Number )
            return ((Number) value).doubleValue();
        return defaultValue ;
    }
    public static String getStringParam(Map map,String param ,String defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof String )
            return (String)value;
        return defaultValue ;
    }
    // 数值参数统一按 Number 转换（webui JSON 经 Gson 解析为 Double，严格类型匹配会误返默认值）
    public static int getIntParam(Map map,String param ,int defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Number )
            return ((Number) value).intValue();
        return defaultValue ;
    }
    public static boolean getBooleanParam(Map map,String param ,boolean defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Boolean )
            return (Boolean) value;
        return defaultValue ;
    }
    public static byte getByteParam(Map map,String param ,byte defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Number )
            return ((Number) value).byteValue();
        return defaultValue ;
    }
    public static Map getMapParam(Map map,String param ,Map defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Map )
            return (Map) value;
        return defaultValue ;
    }
    public static List getListParam(Map map,String param , List defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof List )
            return (List) value;
        return defaultValue ;
    }
    public static Set getSetParam(Map map,String param , Set defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Set )
            return (Set) value;
        return defaultValue ;
    }
    public static Object getArrayParam(Map map,String param , Object defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value !=null && value.getClass().isArray() )
            return  value;
        return defaultValue ;
    }
    public static boolean parseBoolean(Map map,String param ,boolean defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        if (value instanceof Boolean )
            return (boolean)value;
        else if(value instanceof String )
            return Boolean.parseBoolean((String)value) ;
        else if(value instanceof Integer )
        {
            if((int)value ==0)
                return false ;
            else
                return true ;
        }
        else
            return defaultValue ;
    }
    public static Integer parseInteger(Map map,String param ,int defaultValue)
    {
        Object value  =getValue( map, param ,defaultValue);
        // 与 getLongValue 同口径：Gson 反序列化的数字都是 Double，必须按 Number 处理
        if (value instanceof Number)
            return ((Number) value).intValue();
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                try {
                    return Integer.parseInt(text);
                } catch (NumberFormatException ignored) { }
            }
        }
        return defaultValue ;
    }
}
