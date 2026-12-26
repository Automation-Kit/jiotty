package net.yudichev.jiotty.common.net;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;

import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

/// An [X509TrustManager] that accepts every certificate, including a self-signed certificate.
public final class AnyCertificateTrustManager implements X509TrustManager {
    private static final X509Certificate[] NO_ISSUERS = new X509Certificate[0];

    /// @return the settings of a TLS client that accepts every certificate
    public static SslCustomisation createSslCustomisation() {
        return getAsUnchecked(() -> {
            var trustManager = new AnyCertificateTrustManager();
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[]{trustManager}, null);
            return new SslCustomisation(sslContext.getSocketFactory(), trustManager);
        });
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return NO_ISSUERS;
    }
}
