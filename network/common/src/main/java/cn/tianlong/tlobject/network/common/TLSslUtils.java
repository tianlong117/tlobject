package cn.tianlong.tlobject.network.common;

import javax.net.ssl.*;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/**
 * SSL 证书工具类，替代 okhttputils 中的 HttpsUtils
 */
public class TLSslUtils {

    public static class SSLParams {
        public final SSLSocketFactory sSLSocketFactory;
        public final X509TrustManager trustManager;

        public SSLParams(SSLSocketFactory sSLSocketFactory, X509TrustManager trustManager) {
            this.sSLSocketFactory = sSLSocketFactory;
            this.trustManager = trustManager;
        }
    }

    /**
     * 从证书文件加载 SSL 参数
     * @param certificates 证书文件输入流数组
     * @return SSLParams 包含 SSLSocketFactory 和 X509TrustManager
     */
    public static SSLParams getSslSocketFactory(InputStream[] certificates) {
        try {
            CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null);
            int index = 0;
            if (certificates != null) {
                for (InputStream certStream : certificates) {
                    if (certStream == null) continue;
                    X509Certificate cert = (X509Certificate) certificateFactory.generateCertificate(certStream);
                    keyStore.setCertificateEntry("alias_" + index++, cert);
                    certStream.close();
                }
            }
            if (index == 0) {
                // 全空证书流会得到一个"不信任任何证书"的信任库，握手时只报模糊的
                // "unable to find valid certification path"；这里直接给出可定位的错误
                throw new IllegalArgumentException("证书加载失败：证书流为空，请检查证书资源路径是否存在");
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(keyStore);
            TrustManager[] trustManagers = tmf.getTrustManagers();
            X509TrustManager trustManager = null;
            for (TrustManager tm : trustManagers) {
                if (tm instanceof X509TrustManager) {
                    trustManager = (X509TrustManager) tm;
                    break;
                }
            }
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            return new SSLParams(sslContext.getSocketFactory(), trustManager);
        } catch (IllegalArgumentException e) {
            throw e;        // "证书流为空"等可定位错误原样抛出，别包成笼统的 RuntimeException
        } catch (Exception e) {
            throw new RuntimeException("Failed to create SSL socket factory: " + e.getMessage(), e);
        }
    }
}
