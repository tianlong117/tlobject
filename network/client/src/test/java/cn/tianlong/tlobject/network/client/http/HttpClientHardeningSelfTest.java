package cn.tianlong.tlobject.network.client.http;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.File;
import java.nio.charset.StandardCharsets;

import static cn.tianlong.tlobject.base.TLParamString.HTTP_ERROR;

/**
 * network/client/http 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：HTTP 回调按 isSuccessful 判定成功/失败、404 下载不写错误页、下载成功落盘。
 * 失败退出码 1。
 */
public class HttpClientHardeningSelfTest {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        TLHttpClient client = new TLHttpClient("httpClientTest");

        // 字符串回调：404 必须 error=true 并带状态码
        Capture cap1 = new Capture();
        TLHttpClient.UStringCallback cb1 = client.new UStringCallback(cap1, "onResult", null);
        cb1.onResponse(null, response(404, "Not Found", "nf"));
        check("1 字符串回调 404 → error=true", cap1.msg != null && cap1.msg.parseBoolean("error", false));
        check("2 字符串回调 404 带 statusCode", cap1.msg != null && cap1.msg.getIntParam("statusCode", 0) == 404);

        // 字符串回调：200 → error=false
        Capture cap2 = new Capture();
        TLHttpClient.UStringCallback cb2 = client.new UStringCallback(cap2, "onResult", null);
        cb2.onResponse(null, response(200, "OK", "hello"));
        check("3 字符串回调 200 → error=false", cap2.msg != null && !cap2.msg.parseBoolean("error", true));

        // 文件回调：404 不能把错误页当文件写入
        File dir = new File(System.getProperty("java.io.tmpdir"), "tlhttp" + System.nanoTime());
        dir.mkdirs();
        Capture cap3 = new Capture();
        TLHttpClient.UFileCallback cb3 = client.new UFileCallback(cap3, "onResult",
                dir.getAbsolutePath(), "out.bin", null, null);
        cb3.onResponse(null, response(404, "Not Found", "nf"));
        check("4 下载 404 不生成文件", !new File(dir, "out.bin").exists());
        check("5 下载 404 → error=true", cap3.msg != null && cap3.msg.parseBoolean(HTTP_ERROR, false));

        // 文件回调：200 正常落盘
        Capture cap4 = new Capture();
        TLHttpClient.UFileCallback cb4 = client.new UFileCallback(cap4, "onResult",
                dir.getAbsolutePath(), "ok.bin", null, null);
        cb4.onResponse(null, response(200, "OK", "hello"));
        File out = new File(dir, "ok.bin");
        check("6 下载 200 写入文件", out.exists() && out.length() == 5);
        check("7 下载 200 → error=false", cap4.msg != null && !cap4.msg.parseBoolean(HTTP_ERROR, true));

        // 上传文件回调：500 → error=true
        Capture cap5 = new Capture();
        TLHttpClient.PostFileCallback cb5 = client.new PostFileCallback(cap5, "onResult", null, null);
        cb5.onResponse(null, response(500, "Server Error", "err"));
        check("8 上传回调 500 → error=true", cap5.msg != null && cap5.msg.parseBoolean(HTTP_ERROR, false));

        System.out.println("[HttpClientHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static Response response(int code, String message, String body) {
        return new Response.Builder()
                .request(new Request.Builder().url("http://localhost/test").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(message)
                .body(ResponseBody.create(MediaType.parse("text/plain; charset=utf-8"),
                        body.getBytes(StandardCharsets.UTF_8)))
                .build();
    }

    static class Capture implements IObject {
        TLMsg msg;
        @Override public String getName() { return "capture"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { this.msg = msg; return null; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { this.msg = msg; return null; }
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
