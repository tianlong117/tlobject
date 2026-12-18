package cn.tianlong.tlobject.utils;


import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;

public class TLDateUtils {


    public static String dateToStr(Date date,String formatStr){
        if(date ==null)
            return null;
        if(formatStr ==null)
            formatStr ="yyyy-MM-dd HH:mm:ss" ;
        SimpleDateFormat format = new SimpleDateFormat(formatStr);
        return format.format(date);
    }
    public static Date strToDay(String dateStr,String formatStr){
        if(formatStr ==null)
            formatStr ="yyyy-MM-dd HH:mm:ss" ;
        SimpleDateFormat format = new SimpleDateFormat(formatStr);
        try {
            return format.parse(dateStr);
        } catch (ParseException e) {
            e.printStackTrace();
        }
        return null ;
    }
    public static String getNowDateStr(String formatStr){
        if(formatStr ==null)
            formatStr ="yyyy-MM-dd HH:mm:ss" ;
        Date date = new Date();
        SimpleDateFormat format = new SimpleDateFormat(formatStr);
        return format.format(date);
    }
    public static String getIntervalDayStr(String day,int interval,String formatStr){
        if(formatStr ==null)
            formatStr ="yyyy-MM-dd HH:mm:ss" ;
        try {
            Date date = new SimpleDateFormat(formatStr).parse(day);
            return getIntervalDayStr(date,interval,formatStr);
        } catch (ParseException e) {
            // 解析失败返回 null：此前静默用"当前时间+offset"，调用方以为算的是传入日期
            e.printStackTrace();
            return null;
        }
     }
    public static String getIntervalDayStr(Date date,int interval,String formatStr){
        if(formatStr ==null)
            formatStr ="yyyy-MM-dd HH:mm:ss" ;
        SimpleDateFormat sf = new SimpleDateFormat(formatStr);
        Date day =getIntervalDay( date,interval);
        return sf.format(day);
    }
    public static Date getIntervalDay(Date date,int interval){
        if(date ==null)
            date = new Date();
        Calendar c = Calendar.getInstance();
        c.setTime(date);
        int day1 = c.get(Calendar.DATE);
        c.set(Calendar.DATE, day1 + interval);
        return c.getTime();
    }
    public static  Boolean compareDate(Date date1 ,Date date2 ,int second){
        long beginMillisecond = date1.getTime();
        long endMillisecond = date2.getTime();
        long intval =beginMillisecond -endMillisecond;
        // second*1000 是 int 运算：second 超过约 24.8 天（2,147,483 秒）就溢出
        if(intval <= (long) second *1000)
            return false ;
        else
            return true;
    }

      /**
     * 根据日期获取 星期 （2019-05-06 ——> 星期一） 0:星期天 6 星期六
     * @param datetime
     * @return
     */
    public static int dateToWeek(String datetime ,String dateFormat) {
        if(dateFormat ==null)
            dateFormat="yyyy-MM-dd";
        SimpleDateFormat f = new SimpleDateFormat(dateFormat);
        Calendar cal = Calendar.getInstance();
        try {
            cal.setTime(f.parse(datetime));
        } catch (ParseException e) {
            // 解析失败返回 -1：此前静默返回"今天星期几"，调用方无法察觉
            e.printStackTrace();
            return -1;
        }
        //一周的第几天
        int w = cal.get(Calendar.DAY_OF_WEEK) - 1;
        if (w < 0)
            w = 0;
       return w ;
    }
}
