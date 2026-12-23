package cn.tianlong.tlobject.utils;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.tianlong.tlobject.base.TLParamString.FENHAO;

public class TLDataUtils {

    public static Object parseByType(Object value  ,Class classType,Object defaultValue)
    {
        if (value == null)
            return defaultValue ;
        if(classType.isInstance(value))
            return value ;
        else
            return defaultValue ;
    }

    public static boolean parseBoolean(Object value ,boolean defaultValue)
    {
        if(value ==null)
            return defaultValue ;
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
    private static final BigDecimal INT_MIN_BD = BigDecimal.valueOf(Integer.MIN_VALUE);
    private static final BigDecimal INT_MAX_BD = BigDecimal.valueOf(Integer.MAX_VALUE);

    /**
     * Number 安全转 int：在 int 范围内的保持旧截断语义，越界/NaN/Infinity 返回 null
     * （旧实现直接 intValue() 会静默溢出/截断）。
     */
    public static Integer numberToInt(Number number) {
        if (number == null)
            return null;
        if (number instanceof Integer)
            return number.intValue();
        if (number instanceof Long) {
            long v = number.longValue();
            if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE)
                return null;
            return (int) v;
        }
        if (number instanceof Double || number instanceof Float) {
            double d = number.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d))
                return null;
            if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE)
                return null;
            return (int) d;
        }
        try {
            BigDecimal bd = new BigDecimal(number.toString());
            if (bd.compareTo(INT_MIN_BD) < 0 || bd.compareTo(INT_MAX_BD) > 0)
                return null;
            return bd.intValue();
        } catch (Exception e) {
            return null;
        }
    }

    public static int parseInt(Object value ,int defaultValue)
    {
        if (value !=null  )
        {
            if( value instanceof Integer)
                return (int) value;
            else if (value instanceof String && !((String) value).isEmpty()) {
                // 非法字符串回落默认值（与 getIntParam 口径一致）：配置手误不该让业务线程崩
                try { return Integer.parseInt(((String) value).trim()); }
                catch (NumberFormatException e) { return defaultValue; }
            }
            else if (value instanceof Number) {
                Integer v = numberToInt((Number) value);
                return v != null ? v : defaultValue;
            }
            else
                return defaultValue ;
        }
        else
            return defaultValue ;
    }
    public static Long parseLong(Object value ,Long defaultValue)
    {
        if (value !=null  )
        {
            if( value instanceof Long)
                return (Long) value;
            else if (value instanceof String && !((String) value).isEmpty()) {
                try { return Long.parseLong(((String) value).trim()); }
                catch (NumberFormatException e) { return defaultValue; }
            }
            else if (value instanceof Double )
                return  ((Double)value).longValue();
            else if (value instanceof Integer )
                return  ((Integer)value).longValue();
            else
                return defaultValue ;
        }
        else
            return defaultValue ;
    }
    public static Double parseDouble(Object value ,Double defaultValue)
    {
        if (value !=null  )
        {
            if( value instanceof Double)
                return (Double) value;
            else if (value instanceof String && !((String) value).isEmpty()) {
                try { return Double.parseDouble(((String) value).trim()); }
                catch (NumberFormatException e) { return defaultValue; }
            }
            else if (value instanceof Integer )
                return  ((Integer)value).doubleValue();
            else if (value instanceof Long )
                return  ((Long)value).doubleValue();
            else
                return defaultValue ;
        }
        else
            return defaultValue ;
    }
    public static String parseString(Object value ,String defaultValue)
    {
        if (value !=null  )
        {
            if( value instanceof String)
                return (String) value;
            else
                return String.valueOf(value);
        }
        else
            return defaultValue ;
    }
    // 数值参数统一按 Number 转换：Java 调用传 Integer/Long，webui JSON 经 Gson 解析为 Double——
    // 严格类型匹配（只认 Integer/Long/Double）会误返默认值，是"参数丢失"类 bug 的常见根因。
    // 另：XML/CLI 来的参数是 String（strToMsg 的 systemArgs 不做类型转换），get*Param 必须
    // 与 parse* 一样能读字符串，否则配置的超时/数量会静默回落默认值。非法字符串仍回落默认值。
    public static Long getLongParam( Object value ,Long defaultValue)
    {
       if (value instanceof Number )
            return ((Number) value).longValue();
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                try { return Long.parseLong(text); }
                catch (NumberFormatException ignored) { }
            }
        }
        return defaultValue ;
    }
    public static Double getDoubleParam( Object value ,Double defaultValue)
    {
       if (value instanceof Number )
            return ((Number) value).doubleValue();
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                try { return Double.parseDouble(text); }
                catch (NumberFormatException ignored) { }
            }
        }
        return defaultValue ;
    }
    public static String getStringParam( Object value ,String defaultValue)
    {
       if (value !=null && value instanceof String )
            return (String)value;
        return defaultValue ;
    }
    public static int getIntParam( Object value ,int defaultValue)
    {
        if (value instanceof Number ) {
            Integer v = numberToInt((Number) value);
            return v != null ? v : defaultValue;
        }
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                try { return Integer.parseInt(text); }
                catch (NumberFormatException ignored) { }
            }
        }
        return defaultValue ;
    }
    public static boolean getBooleanParam( Object value ,boolean defaultValue)
    {
        if (value instanceof Boolean)
            return (Boolean) value;
        // XML/JSON 来源的布尔常是字符串；旧实现直接回落默认值，HTTPS 等开关会被静默当 false
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                // "1"/"yes" 在配置/外部数据里常用作真值（旧实现一律当 false）
                if (text.equalsIgnoreCase("1") || text.equalsIgnoreCase("yes"))
                    return true;
                return Boolean.parseBoolean(text);
            }
        }
        return defaultValue ;
    }
    public static byte getByteParam( Object value ,byte defaultValue)
    {
        if (value instanceof Number )
            return ((Number) value).byteValue();
        // 与 getIntParam 口径一致：字符串形式的数字（配置/JSON 来源）也要能解析
        if (value instanceof String) {
            String text = ((String) value).trim();
            if (!text.isEmpty()) {
                try { return Byte.parseByte(text); }
                catch (NumberFormatException ignored) { }
            }
        }
        return defaultValue ;
    }
    public static Map getMapParam( Object value ,Map defaultValue)
    {
        if (value !=null && value  instanceof Map )
            return (Map) value;
        return defaultValue ;
    }
    public static List getListParam( Object value , List defaultValue)
    {
        if (value !=null && value  instanceof List )
            return (List) value;
        return defaultValue ;
    }
    public static Set getSetParam( Object value , Set defaultValue)
    {
       if (value !=null && value  instanceof Set )
            return (Set) value;
        return defaultValue ;
    }
    public static Object getArrayParam( Object value , Object defaultValue)
    {
       if (value !=null  && value.getClass().isArray() )
            return  value;
        return defaultValue ;
    }

    public  static ArrayList mapListToList(List<Map<String, Object>> mapList, String key){
        ArrayList list = new ArrayList();
        for(Map map :mapList) {
            list.add(map.get(key));
        }
        return  list ;
    }
    public  static ArrayList<Integer> longTypeToIntList(List<Long> LongTypeList){
        ArrayList<Integer> list =new ArrayList() ;
        for(Long value: LongTypeList){
            list.add(Math.toIntExact(value));
        }
        return list ;
    }
    public static   String nullToString(String value,String defaultValue){
        if(value ==null || value.isEmpty())
            return defaultValue;
        else
            return value ;
    }
    public  static Map LinkMapToMap(LinkedHashMap map ,String mapTyep){
        if(mapTyep.equals("HashMap"))
           return LinkMapToHashMap( map);
        else if(mapTyep.equals("ConcurrentHashMap"))
            return LinkMapToConcurrentHashMap(map);
        else
           return  map ;
    }
    public  static  HashMap  LinkMapToHashMap(LinkedHashMap map){
        HashMap newMap = new HashMap<>();
        newMap.putAll(map);
        return newMap ;
    }
    public  static ConcurrentHashMap LinkMapToConcurrentHashMap(LinkedHashMap map){
        ConcurrentHashMap newMap = new ConcurrentHashMap<>();
        newMap.putAll(map);
        return newMap ;
    }
    public  static  Map<String, String>  mapToStrMap(Map<String,Object> map){
        HashMap<String ,String> newMap = new HashMap<>();
        for(String key : map.keySet()){
            Object value = map.get(key);
            if(value ==null)
            {
                newMap.put(key, "");
                continue;
            }
            if(value instanceof Integer|| value instanceof  Long || value instanceof  Double)
                value=String.valueOf(value);
            else if (value instanceof Date){
                SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                value = df.format(value);
            }
            else
                value= value.toString();
            newMap.put(key, (String) value);
        }
        return newMap ;
    }
    public  static ArrayList<HashMap<String,String>>  listObjectMapTolistStrMap(ArrayList<Map<String, Object>> list){
        ArrayList<HashMap<String,String>> resultList = new ArrayList<>();
        for(Map<String, Object> map :list){
            HashMap<String,String> tmpMsp = (HashMap<String, String>) mapToStrMap(map);
            resultList.add(tmpMsp);
        }
        return resultList ;
    }
    public  static  Map<String, Object> jsonDoubleToInt(Map<String,Object> map, String... keys){
        for(String key :keys){
           Object value = map.get(key);
           // 只认 Double 会在值已是 Integer/Long/String 时 ClassCastException；
           // 超范围/非有限值不静默截断（保留原值）
           if(value instanceof Number ){
               Integer iv = numberToInt((Number) value);
               if (iv != null)
                   map.put(key, iv);
           }
        }
        return  map ;
    }
    public  static ArrayList<Integer> jsonListToInt(List<Double> list){
         ArrayList<Integer> newList =new ArrayList<>();
        for (Double value : list) {
            newList.add(value == null ? null : numberToInt(value));
        }
        return  newList ;
    }
    public  static  Map<String, Object> jsonDoubleToInt(Map map){
        for (Object key : map.keySet()) {
            Object value = map.get(key);
            if(value instanceof Double  )
            {
                double d = (Double) value;
                // 只转换整数值且经精确范围校验：旧实现用小数点和 < MAX 判断，
                // 负向大数/科学计数法处理不一致且会静默截断
                if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)) {
                    if (d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                        map.put(key, (int) d);
                    } else {
                        try {
                            map.put(key, BigDecimal.valueOf(d).longValueExact());
                        } catch (ArithmeticException ignored) {
                            // 超出 long 范围：保留原 Double
                        }
                    }
                }
            }
            else if( value instanceof Map)
                 jsonDoubleToInt((Map)value) ;
            else if( value instanceof List)
                jsonDoubleToInt((List) value) ;
        }
        return  map ;
    }
    public  static List<Map<String,Object>> jsonDoubleToInt(List mapList, String... keys){
        for(Object map :mapList) {
            if (!(map instanceof Map)) {
                continue;
            }
            for (String key : keys) {
                Object value = ((Map)map).get(key);
                if (value instanceof Number) {
                    Integer iv = numberToInt((Number) value);
                    if (iv != null)
                        ((Map)map).put(key, iv);
                }
            }
        }
        return  mapList ;
    }
    public  static List  jsonDoubleToInt(List mapList){
        if( mapList ==null || mapList.isEmpty())
            return mapList;
        for(Object value :mapList) {
            if(value instanceof Map)
               jsonDoubleToInt((Map)value);
        }
        return  mapList ;
    }
    public static String[] splitStrToArray (String str ,String separator){
        if(str ==null || str.isEmpty())
            return null ;
        if(separator ==null)
            separator=FENHAO  ;
        // 分隔符是字面量（调用方传的都是 ; @ : = 等），不能当正则：
        // 传 "." / "|" / "*" 时 split 会按正则元字符解析，结果错乱。
        String strArray[] = str.trim().split(Pattern.quote(separator));
        if(strArray.length ==0)
            return null ;
        for (int i = 0; i < strArray.length; i++)
           strArray[i] =strArray[i].trim() ;
        List<String> tmp = new ArrayList<String>();//新建List
        for(String unit:strArray){
            if(unit!=null && !unit.isEmpty()){
                tmp.add(unit);
            }
        }
        String [] array= tmp.toArray(new String[tmp.size()]);
        return array ;
    }
    public static String listToString(List<String> list, String separator) {
        if(list ==null || list.isEmpty())
            return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            sb.append(list.get(i));
            if (i < list.size() - 1) {
                sb.append(separator);
            }
        }
        return sb.toString();
    }
    public static ArrayList splitStrToList (String str ,String separator){
        String strArray[] = splitStrToArray(str ,separator);
        if(strArray ==null || strArray.length ==0)
            return null ;
        ArrayList<String> list = new ArrayList<>();
        for (int i=0 ;i<strArray.length ;i++)
        {
            String value =strArray[i] ;
            if(value !=null && !value.isEmpty())
                list.add(strArray[i]);
        }
        return list ;
    }
    public static ArrayList<Integer> splitStrToIntgerList (String str ,String separator){

        ArrayList<String> list =splitStrToList(str,separator);
        if(list ==null || list.isEmpty())
            return null ;
        ArrayList<Integer> retunList = new ArrayList() ;
        for(int i=0 ;i < list.size() ; i++){
            retunList.add(Integer.parseInt(String.valueOf(list.get(i))));
        }
        return retunList ;
    }
    public static HashMap<String ,String> splitStrToMap (String str ,String separator){
        String strArray[] = splitStrToArray(str ,separator);
        if(strArray ==null || strArray.length ==0)
            return null ;
        HashMap<String ,String> map =new HashMap<>() ;
       for(int i=0 ;i<strArray.length; i++){
           String strunit = strArray[i] ;
           if (strunit == null || strunit.isEmpty())
               continue;
           int eq = strunit.indexOf('=');
           if (eq > 0) {
               String key = strunit.substring(0, eq).trim();
               String value = strunit.substring(eq + 1).trim();
               if (!key.isEmpty())
                   map.put(key, value);
           } else {
               // 无 "=" 的键：值为 null；值里包含 "="（URL 查询串/Base64）不能丢
               map.put(strunit.trim(), null);
           }
       }
        return map ;
    }
    public static LinkedHashMap mapSortByKey(Map map ,Boolean ifDescend){
        Set set=map.keySet();
        Object[] arr=set.toArray();
        // ifDescend 可为 null：不能直接拆箱比较，null 按升序处理
        if (!Boolean.TRUE.equals(ifDescend))
           Arrays.sort(arr);
        else
            Arrays.sort(arr, Collections.reverseOrder());
        LinkedHashMap sortMap =new LinkedHashMap() ;
        for(Object key:arr){
            sortMap.put(key,map.get(key));
        }
        return sortMap ;
    }
    public static boolean isAlphaNumeric(String s){
        if (s == null)
            return false;
        Pattern p = Pattern.compile("[0-9a-zA-Z]{1,}");
        Matcher m = p.matcher(s);
        return m.matches();
    }

    public static List<Map> toTree(List<Map> treeList, Long pid) {
        List<Map> retList = new ArrayList<Map>();
        Set<Object> visiting = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (Map parent : treeList) {
            if (sameId(pid, parent.get("pid"))) {
                retList.add(findChildren(parent, treeList, visiting));
            }
        }
        return retList;
    }
    private static Map findChildren(Map parent, List<Map> treeList, Set<Object> visiting) {
        if (!visiting.add(parent))
            return parent;   // 自引用/互引用（A.pid=A 或 A↔B）：不再递归展开
        Object parentId = parent.get("id");
        List<Map> childList = new ArrayList<>();
        for (Map child : treeList) {
            if (sameId(parentId, child.get("pid"))) {
                // 自引用（id==pid）或已在递归路径上的节点不再挂到自己/祖先下，避免循环对象图
                if (child == parent || visiting.contains(child))
                    continue;
                childList.add(findChildren(child, treeList, visiting));
            }
        }
        // 用本次结果整体替换 child（而非向已有列表追加）：同一入参 map 多次 toTree 结果幂等
        if (!childList.isEmpty())
            parent.put("child", childList);
        else
            parent.remove("child");
        return parent;
    }

    /** 树 id 比较：Long/Integer 类型不同也要相等（JSON 解析常给 Integer，配置侧常给 Long）。 */
    private static boolean sameId(Object a, Object b) {
        if (a == null || b == null)
            return false;
        if (a instanceof Number && b instanceof Number)
            return ((Number) a).longValue() == ((Number) b).longValue();
        return a.equals(b) || String.valueOf(a).equals(String.valueOf(b));
    }
    public static Map<Object, Map<String, Object>> mapDataToOrder(Map<String, Map<String, Object>> totaldatas) {
        Map<Object, Map<String, Object>> orderData = new TreeMap<>();
        orderData.putAll(totaldatas);
        return orderData;
    }

    public static List listMapDataByOrder(ArrayList<Object> totaldatas, String param) {
        List<Map<String, Object>> orderList = new ArrayList<>();
        for (Object o : totaldatas) {
            if (!(o instanceof Map))
                continue;
            Map<String, Object> unit = (Map<String, Object>) o;
            if (unit.get(param) == null)
                continue;
            orderList.add(unit);
        }
        // 数值按数值序，其余按字符串序。旧实现用 TreeMap<String> 字典序（"10" < "2"），
        // 且键冲突时拼下标产生 "10"+i 这类伪排序键
        orderList.sort((a, b) -> compareOrderValue(a.get(param), b.get(param)));
        return orderList;
    }
    /** 排序值比较：Number 与"数字字符串"都按数值比，其余按字符串比。 */
    private static int compareOrderValue(Object a, Object b) {
        if (a instanceof Number && b instanceof Number)
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
        String sa = String.valueOf(a);
        String sb = String.valueOf(b);
        try {
            return new java.math.BigDecimal(sa.trim()).compareTo(new java.math.BigDecimal(sb.trim()));
        } catch (RuntimeException ignored) {
            return sa.compareTo(sb);
        }
    }

    public static Object[][] ListMapToArrayData(List<Map>datas) {
        if (datas == null || datas.isEmpty())
            return new Object[0][0];
        // 列取所有行键的并集（首见顺序）：各行键集不一致时不再列错位/越界；
        // 旧实现只取首行键数，后续行多键会越界、键序不同会错列
        LinkedHashSet<Object> columns = new LinkedHashSet<>();
        for (Map data : datas)
            columns.addAll(data.keySet());
        Object[] keys = columns.toArray();
        Object[][] arrayData = new Object[datas.size()][keys.length];
        for (int j = 0; j < datas.size(); j++) {
            Map row = datas.get(j);
            for (int i = 0; i < keys.length; i++)
                arrayData[j][i] = row.get(keys[i]);
        }
        return arrayData ;
    }
}
