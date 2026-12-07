/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.http.KompileHttpClient;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;

/**
 * Installs an Android-supplied PEM CA bundle as the default TLS {@link SSLContext} inside the
 * GraalVM AOT isolate so {@link java.net.http.HttpClient} and {@link javax.net.ssl.HttpsURLConnection}
 * trust the device's system + user CAs without bundling a static JKS {@code cacerts} file.
 *
 * <p>Pinned-TLS peer connections ({@code PeerTls}) still enforce their explicit SHA-256 certificate
 * fingerprints independently of this default trust store.</p>
 */
public final class MobileTrustStoreInstaller {

    private MobileTrustStoreInstaller() {
    }

    /**
     * Parses concatenated X.509 PEM certificates and installs them as the process-wide default
     * {@link SSLContext}. Returns the number of installed CA certificates (0 if {@code pemBundle}
     * is null or blank).
     */
    public static int installFromPemBundle(String pemBundle) throws Exception {
        if (pemBundle == null || pemBundle.isBlank()) {
            return 0;
        }
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);

        int count = 0;
        byte[] bytes = pemBundle.getBytes(StandardCharsets.UTF_8);
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            Collection<? extends Certificate> certs = factory.generateCertificates(in);
            for (Certificate cert : certs) {
                if (cert instanceof X509Certificate x509) {
                    trustStore.setCertificateEntry("android-ca-" + count, x509);
                    count++;
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, tmf.getTrustManagers(), new SecureRandom());
        KompileHttpClient.installDefaultSslContext(sslContext);
        return count;
    }
}
