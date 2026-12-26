package dev.ldah.harness.relay

import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * D55 B: wss with certificate pinning. The relay certificate is self-signed per CI run, so
 * the chain is not trusted; instead the leaf certificate's SubjectPublicKeyInfo SHA-256 must
 * equal the pin in the config. Hostname verification (HTTPS endpoint identification) stays on,
 * so the certificate also has to name the endpoint host.
 */
object PinnedTls {
    fun spkiSha256(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Constant-time comparison of the certificate SPKI SHA-256 with the pinned value. */
    fun pinMatches(certificate: X509Certificate, expectedPin: String): Boolean =
        MessageDigest.isEqual(
            spkiSha256(certificate).toByteArray(Charsets.UTF_8),
            expectedPin.lowercase().toByteArray(Charsets.UTF_8),
        )

    fun connect(config: RelayConfig, connectTimeoutMs: Int = 8_000): SSLSocket {
        require(config.isProvisioned()) { "relay config is not provisioned" }
        val host = config.host()
        val port = config.port()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("empty server certificate chain")
                if (!pinMatches(chain[0], config.spkiSha256)) {
                    throw CertificateException("relay certificate SPKI pin mismatch (D55 B)")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        val socket = context.socketFactory.createSocket() as SSLSocket
        try {
            socket.soTimeout = connectTimeoutMs
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            socket.startHandshake()
            return socket
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }
}
