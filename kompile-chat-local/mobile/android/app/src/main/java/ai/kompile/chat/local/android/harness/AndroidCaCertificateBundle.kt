package ai.kompile.chat.local.android.harness

import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * Exports Android's system and user-installed CA certificates from {@code AndroidCAStore}
 * as a concatenated PEM string so the stock-GraalVM AOT mobile harness trusts the exact
 * same certificate authorities as Android's platform TLS stack.
 */
object AndroidCaCertificateBundle {

    fun exportPemBundle(): String {
        val sb = StringBuilder()
        runCatching {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null)
            val aliases = ks.aliases()
            val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                sb.append("-----BEGIN CERTIFICATE-----\n")
                sb.append(encoder.encodeToString(cert.encoded))
                sb.append("\n-----END CERTIFICATE-----\n")
            }
        }
        return sb.toString()
    }
}
