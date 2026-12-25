package cn.tianlong.tlobject.network.client.http;


import cn.tianlong.tlobject.base.TLMsg;
import org.apache.commons.io.FileUtils;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import javax.net.ssl.*;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;

public class TLUrlUtils {

    public static boolean isHttpURL(String url){
        if(url.length() <11)
            return false ;
        String prefix = url.substring(0,8).toLowerCase();
        if(prefix.equals("https://"))
            return true ;
        prefix = url.substring(0,7).toLowerCase();
        if(prefix.equals("http://"))
            return true ;
        return false ;

    }
    public static boolean isHttps(String url){
        if(url.length() <11)
            return false ;
        String prefix = url.substring(0,8).toLowerCase();
        if(prefix.equals("https://"))
            return true ;
        return false ;
    }

    /**
     * @deprecated 这是 <b>JVM 级全局设置</b>：调用后本进程内所有 {@code HttpsURLConnection}
     * （含其他库与模块）都不再校验证书和主机名，等于全局关闭 HTTPS 身份验证。
     * 仅用于临时排障，不要在生产调用。自签名证书请改用 truststore
     * （见 {@link cn.tianlong.tlobject.network.common.TLSslUtils}）。
     * 原调用点（TLHttpProxy）已移除，保留方法只为兼容外部调用者。
     */
    @Deprecated
    public static void trustEveryoneForHttps() {
        try {
            HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String hostname, SSLSession session) {
                    return true;
                }
            });

            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new X509TrustManager[] { new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                }

                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                }

                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            } }, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
        } catch (Exception e) {
// e.printStackTrace();
        }
    }
    public static File getUrlFile(String url, TLMsg msg) {
         return  getUrlFile(url,
                           (Map<String, String>) msg.getParam("httpHeader"),
                           (Map<String, String>) msg.getParam("cookie"),
                           (Map<String, String>) msg.getParam("datas"),
                           (String) msg.getParam("fileName"),
                           (String) msg.getParam("filePath"));
    }
    public static InputStream getUrlStream(String url, TLMsg msg) {
        Connection.Response  response =getUrlResponse(url,
                (Map<String, String>) msg.getParam("httpHeader"),
                (Map<String, String>) msg.getParam("cookie"),
                (Map<String, String>) msg.getParam("datas"));
        if(response !=null)
            return response.bodyStream();
        else
            return null ;
    }
    public static Document getUrlDOC(String url, TLMsg msg) {
       return  getUrlDOC(url,
                (Map<String, String>) msg.getParam("httpHeader"),
                (Map<String, String>) msg.getParam("cookie"),
                (Map<String, String>) msg.getParam("datas"));

    }
    public static HashMap<String,Object> getUrlContent(String url, TLMsg msg) {
        return  getUrlContent(url,
                (Map<String, String>) msg.getParam("httpHeader"),
                (Map<String, String>) msg.getParam("cookie"),
                (Map<String, String>) msg.getParam("datas"));

    }
    public static File getUrlFile(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas ,String fileName ,String filePath) {
        if(fileName ==null)
            return null ;
        InputStream  inputStream =getUrlStream(url,  httpHeader,  cookie,datas);
        if (inputStream ==null)
            return null ;
        try {
            if(filePath !=null)
            {
                File dir = new File(filePath);
                if (!dir.exists()) {
                    try {
                        FileUtils.forceMkdir(dir);
                    } catch (IOException e) {
                        e.printStackTrace();
                        return null ;
                    }
                }
            }
            // filePath 不只是用来建目录：文件必须写到该目录下。fileName 为绝对路径时保持不变
            File file = (filePath != null && !filePath.isEmpty() && !new File(fileName).isAbsolute())
                    ? new File(filePath, fileName)
                    : new File(fileName);
            try {
                FileUtils.copyInputStreamToFile(inputStream,file);
                return file ;
            } catch (IOException e) {
                e.printStackTrace();
                return null ;
            }
        } finally {
            try { inputStream.close(); } catch (IOException ignored) { }
        }
    }
    public static InputStream getUrlStream(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas) {

        Connection.Response response = getUrlResponse( url, httpHeader, cookie,  datas);
        if(response == null)
            return null;
        // 404/500 等错误页不能当正常内容返回（此前 ignoreHttpErrors(true) 直接透传，错误页被当文件保存/转发）
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            try { response.bodyStream().close(); } catch (Exception ignored) { }
            return null;
        }
        return response.bodyStream();
    }
    public static HashMap<String,Object> getUrlContent(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas) {
        Connection.Response response = getUrlResponse( url, httpHeader, cookie,  datas);
        if(response ==null)
          return null ;
        HashMap<String,Object> map = new HashMap<>();
        map.put("header",response.headers());
        map.put("cookies",response.cookies());
        map.put("body",response.body());
        map.put("charset",response.charset());
        return map ;
    }
    public static Document getUrlDOC(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas) {
        Connection.Response response = getUrlResponse( url, httpHeader, cookie,  datas);
        if(response ==null)
            return null ;
        try {
            return response.parse();
        } catch (IOException e) {
            e.printStackTrace();
            return null ;
        }
    }
    public static Connection.Response getUrlResponse(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas) {
        Connection   connection = Jsoup.connect(url);
        if (httpHeader != null)
            connection.headers(httpHeader);
        if (cookie != null)
            connection.cookies(cookie);
        if (datas != null)
            connection.data(datas);
        connection.ignoreHttpErrors(true);
        // 整份响应体在内存里缓冲：上限从 500MB 收到可配置的 100MB（系统属性 tlobject.urlutils.maxBodySize 可覆盖）
        long configured = Long.getLong("tlobject.urlutils.maxBodySize", 100L * 1024 * 1024);
        int maxBodySize = (int) Math.max(1024L, Math.min(configured, Integer.MAX_VALUE));
        Connection.Response response;
        try {
            response = connection.method(Connection.Method.GET).userAgent("Opera").ignoreContentType(true).maxBodySize(maxBodySize).timeout(20 * 1000).execute();
        } catch (IOException e) {
            return null;
        }
        return response;
    }
    public static Connection.Response postToHost(String url ,TLMsg msg ){
        Map<String, String> datas = msg.getMapParam("datas",null);
        boolean  isFormData =false ;
        if(datas !=null && datas.get("isFormData")!=null)
            isFormData =Boolean.parseBoolean(datas.get("isFormData"));
        Map<String, String>  httpHeader =msg.getMapParam("httpHeader",new HashMap<>());
        // 不能手写不带 boundary 的 multipart/form-data：Jsoup 会在上传文件时自动生成带 boundary 的
        // Content-Type，手工覆盖会让服务端无法解析请求体
        return postToHost(url,
                httpHeader,
               msg.getMapParam("cookie",null),
                datas,
                (String)msg.getParam("requestBody"),
                (String)msg.getParam("charset"),
                msg.getMapParam("files",null));

    }
    public static Connection.Response postToHost(String url, Map<String, String> httpHeader, Map<String, String> cookie, Map<String, String> datas,String requestBody,String charset,Map<String,String>files) {
        Connection connection = Jsoup.connect(url);
        java.util.List<InputStream> openedStreams = new java.util.ArrayList<>();
        if(files !=null && !files.isEmpty())
        {
            for(String key : files.keySet()){
                String path =files.get(key);
                File file =new File(path);
                try {
                    InputStream inputStream =FileUtils.openInputStream(file);
                    openedStreams.add(inputStream);
                    connection.data(key,files.get(key),inputStream) ;
                } catch (IOException e) {
                    e.printStackTrace();
                }
            }
            // 交给 Jsoup 自动生成带 boundary 的 Content-Type，不手工指定
        }
        if (httpHeader != null)
            connection.headers(httpHeader);
        if (cookie != null)
            connection.cookies(cookie);
        if (datas != null)
            connection.data(datas);
        if (charset != null)
            connection.postDataCharset(charset) ;
        if (requestBody !=null)
            connection.requestBody(requestBody) ;
        Connection.Response response = null;
        try {
            response = connection.method(Connection.Method.POST)
                    .userAgent("Opera").ignoreContentType(true)
                    .maxBodySize(500000000)
                    .timeout(10 * 1000).execute();
        } catch (IOException e) {
            return null;
        } finally {
            for (InputStream inputStream : openedStreams) {
                try { inputStream.close(); } catch (IOException ignored) { }
            }
        }
        return response;
    }

}
