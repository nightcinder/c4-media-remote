package com.nightcinder.c4mediaremote.net

import android.annotation.SuppressLint
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.net.URLConnection
import java.security.MessageDigest
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/** `http` without a pin, `https` with one. Every server URL for a request is built here. */
fun serverUrl(address: String, port: Int, pin: String?): String =
    "${if (pin == null) "http" else "https"}://$address:$port"

/** SHA-256 of the whole certificate, written as `openssl x509 -fingerprint -sha256` writes it. */
fun fingerprintOf(certificate: Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        .joinToString(":") { "%02X".format(it) }

/** Only the 64 hex digits count, not the colons or the case. */
fun sameFingerprint(a: String, b: String): Boolean =
    a.replace(":", "").equals(b.replace(":", ""), ignoreCase = true)

/** Eight pairs to a line, in the same order, so that two are easy to compare. */
fun groupedFingerprint(fingerprint: String): String =
    fingerprint.split(':').chunked(8).joinToString("\n") { it.joinToString(":") }

/**
 * Accepts the one certificate with fingerprint [pin] and no other. Expiry and host name are
 * not checked: the pin replaces both. Use one instance for one request.
 */
class PinnedTls(private val pin: String) {

    /** True when the server showed another certificate, so nothing was sent. */
    @Volatile
    var certificateChanged = false
        private set

    /** Fails for a plain connection: with a pin there is no HTTP, also not after a redirect. */
    fun secure(connection: URLConnection) {
        val https = connection as HttpsURLConnection
        https.sslSocketFactory = socketFactory { certificate ->
            if (!accepts(certificate)) throw CertificateException("certificate changed")
        }
        // The platform's host name check would refuse a certificate without the server's address.
        https.hostnameVerifier = HostnameVerifier { _, session ->
            accepts(session.peerCertificates.firstOrNull())
        }
        https.instanceFollowRedirects = false
    }

    private fun accepts(certificate: Certificate?): Boolean {
        val accepted = certificate != null && sameFingerprint(fingerprintOf(certificate), pin)
        if (!accepted) certificateChanged = true
        return accepted
    }
}

/**
 * Makes the TLS handshake with the server, closes, and returns the fingerprint of its
 * certificate. No request and no token are sent: the socket never reaches the HTTP code.
 * Blocking. [open] is from [HomeGate.opener].
 */
fun fetchFingerprint(open: Opener, address: String, port: Int): String {
    // Any certificate passes here, because nothing is sent over this connection.
    val factory = HandshakeOnlyFactory(socketFactory { })
    val connection = open(URL("https://$address:$port/")) as HttpsURLConnection
    var failure: IOException? = null
    try {
        connection.sslSocketFactory = factory
        connection.connectTimeout = FETCH_TIMEOUT_MS
        connection.readTimeout = FETCH_TIMEOUT_MS
        connection.connect()
    } catch (e: IOException) {
        failure = e
    } finally {
        connection.disconnect()
    }
    return factory.fingerprint ?: throw failure ?: IOException("no certificate")
}

private const val FETCH_TIMEOUT_MS = 5_000

private fun socketFactory(check: (X509Certificate?) -> Unit): SSLSocketFactory =
    SSLContext.getInstance("TLS").apply { init(null, arrayOf(ServerTrust(check)), null) }.socketFactory

@SuppressLint("CustomX509TrustManager")
private class ServerTrust(private val check: (X509Certificate?) -> Unit) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
        check(chain.firstOrNull())

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        throw CertificateException("not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Reads the certificate during the handshake, then closes instead of handing out the socket. */
private class HandshakeOnlyFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {

    @Volatile
    var fingerprint: String? = null
        private set

    /** The one way the HTTP code gets a TLS socket: over the socket it has connected. */
    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        (delegate.createSocket(socket, host, port, autoClose) as SSLSocket).use { tls ->
            tls.startHandshake()
            fingerprint = fingerprintOf(tls.session.peerCertificates.first())
        }
        throw IOException("certificate read")
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(host: String, port: Int): Socket = refuse()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = refuse()
    override fun createSocket(host: InetAddress, port: Int): Socket = refuse()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        refuse()

    private fun refuse(): Nothing = throw IOException("handshake only")
}
