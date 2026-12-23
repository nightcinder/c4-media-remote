package com.nightcinder.c4mediaremote.net

import com.nightcinder.c4mediaremote.alarm.Attempt
import com.nightcinder.c4mediaremote.alarm.Outcome
import com.nightcinder.c4mediaremote.alarm.sendAlarm
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Against real local servers. The certificate is made for this run with the JDK's keytool.
 * It has expired and names another host, so every success here shows that the pin replaces
 * both checks.
 */
class PinnedTlsTest {

    /** What one connection brought: whether TLS came up, and the bytes the server could read. */
    private data class Seen(val handshaken: Boolean, val received: String)

    /** Answers every complete request with [response]. With [tls] false it only listens. */
    private class Server(private val response: String = OK, private val tls: Boolean = true) : Closeable {
        private val socket: ServerSocket = if (tls) {
            serverContext.serverSocketFactory.createServerSocket(0, 10, LOCALHOST)
        } else {
            ServerSocket(0, 10, LOCALHOST)
        }
        val port get() = socket.localPort
        private val seen = LinkedBlockingQueue<Seen>()

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (e: IOException) {
                        break
                    }
                    client.use(::serve)
                }
            }
        }

        private fun serve(client: Socket) {
            val bytes = StringBuilder()
            var handshaken = false
            try {
                client.soTimeout = 2_000
                if (client is SSLSocket) {
                    client.startHandshake()
                    handshaken = true
                }
                val input = client.getInputStream()
                while (!complete(bytes)) {
                    val next = input.read()
                    if (next < 0) break
                    bytes.append(next.toChar())
                    // A plain server cannot answer a TLS hello, so it takes only its start.
                    if (!tls && bytes.first().code == TLS_HANDSHAKE && bytes.length >= 16) break
                }
                if (complete(bytes)) client.getOutputStream().write(response.toByteArray())
            } catch (e: IOException) {
                // A refused handshake, or a client that left.
            }
            seen.add(Seen(handshaken, bytes.toString()))
        }

        private fun complete(request: CharSequence): Boolean {
            val end = request.indexOf("\r\n\r\n")
            if (end < 0) return false
            val length = request.lines().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toInt() ?: 0
            return request.length >= end + 4 + length
        }

        fun next(): Seen = checkNotNull(seen.poll(5, TimeUnit.SECONDS)) { "no connection" }

        /** Every connection so far, after a moment for a late one. */
        fun rest(): List<Seen> {
            Thread.sleep(300)
            return generateSequence { seen.poll() }.toList()
        }

        override fun close() = socket.close()
    }

    private val open: Opener = { it.openConnection() }

    private fun client(port: Int, pin: String?) =
        HttpControllerClient(serverUrl("127.0.0.1", port, pin), "bridge-token", { open }, pin)

    private fun alarm(port: Int, pin: String?): Attempt =
        sendAlarm(open, "127.0.0.1", port, "alarm-token", """{"a":1}""", pin)

    /** The same certificate as the user might type it: no colons, lower case. */
    private val loosePin get() = pin.replace(":", "").lowercase()

    private val wrongPin get() = (if (pin.startsWith("00")) "11" else "00") + pin.drop(2)

    @Test
    fun theRightPinWorksForTheBridgeClient() = Server().use { server ->
        runBlocking {
            assertEquals("9.9", client(server.port, pin).status().getOrThrow().version)
            assertTrue(client(server.port, loosePin).play().isSuccess)
        }
        val status = server.next()
        assertTrue(status.handshaken)
        assertTrue(status.received.startsWith("GET /v1/status HTTP/1.1"))
        assertTrue(status.received.contains("Authorization: Bearer bridge-token"))
        assertTrue(server.next().received.startsWith("POST /v1/command/play HTTP/1.1"))
    }

    @Test
    fun theRightPinWorksForTheAlarm() = Server().use { server ->
        assertEquals(Attempt(Outcome.STORED, 200), alarm(server.port, pin))
        assertEquals(Attempt(Outcome.STORED, 200), alarm(server.port, loosePin))
        val request = server.next().received
        assertTrue(request.startsWith("POST /alarm HTTP/1.1"))
        assertTrue(request.contains("X-Arrival-Token: alarm-token"))
        assertTrue(request.endsWith("""{"a":1}"""))
    }

    @Test
    fun withAWrongPinTheServerReceivesNoRequestBytes() = Server().use { server ->
        runBlocking {
            val client = client(server.port, wrongPin)
            assertEquals("certificate changed", client.status().exceptionOrNull()?.message)
            assertEquals("certificate changed", client.play().exceptionOrNull()?.message)
        }
        assertEquals(Attempt(Outcome.CERTIFICATE_CHANGED, null), alarm(server.port, wrongPin))
        val connections = server.rest()
        assertTrue(connections.size >= 3)
        assertEquals(emptyList<String>(), connections.map { it.received }.filter { it.isNotEmpty() })
    }

    @Test
    fun withAPinThereIsNoFallbackToHttp() = Server(tls = false).use { server ->
        runBlocking { assertTrue(client(server.port, pin).status().isFailure) }
        // Not a certificate at all, so the alarm has its ordinary retry.
        assertEquals(Attempt(Outcome.RETRY, null), alarm(server.port, pin))
        val connections = server.rest()
        assertTrue(connections.size >= 2)
        for (connection in connections) {
            assertEquals("only TLS may arrive", TLS_HANDSHAKE, connection.received.first().code)
        }
    }

    @Test
    fun aPinWithAPlainAddressSendsNothing() = Server(tls = false).use { server ->
        val client = HttpControllerClient("http://127.0.0.1:${server.port}", "bridge-token", { open }, pin)
        runBlocking { assertTrue(client.play().isFailure) }
        assertEquals(emptyList<String>(), server.rest().map { it.received }.filter { it.isNotEmpty() })
    }

    @Test
    fun withAPinARedirectIsNotFollowed() {
        // To a second server with the same certificate, which the JVM would follow by itself.
        Server().use { other ->
            val redirect = "HTTP/1.1 302 Found\r\nLocation: https://127.0.0.1:${other.port}/\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
            Server(redirect).use { server ->
                runBlocking { assertTrue(client(server.port, pin).status().isFailure) }
                assertEquals(302, alarm(server.port, pin).httpCode)
                assertEquals(emptyList<Seen>(), other.rest())
            }
        }
    }

    @Test
    fun withoutAPinBothClientsSpeakPlainHttpAsBefore() = Server(tls = false).use { server ->
        runBlocking { client(server.port, null).status() }
        alarm(server.port, null)
        val bridge = server.next().received
        assertTrue(bridge.startsWith("GET /v1/status HTTP/1.1"))
        assertTrue(bridge.contains("Authorization: Bearer bridge-token"))
        assertTrue(server.next().received.startsWith("POST /alarm HTTP/1.1"))
        assertEquals("http://house:8765", serverUrl("house", 8765, null))
        assertEquals("https://house:8767", serverUrl("house", 8767, pin))
    }

    @Test
    fun theFetchSendsNothingAndReturnsWhatOpensslShows() = Server().use { server ->
        val fetched = fetchFingerprint(open, "127.0.0.1", server.port)
        assertEquals(opensslFingerprint(), fetched)
        val connections = server.rest()
        assertEquals(listOf(Seen(handshaken = true, received = "")), connections)
    }

    @Test
    fun theFetchUsesTheOpenerItIsGiven() = Server().use { server ->
        var opened: String? = null
        fetchFingerprint({ url -> opened = url.toString(); url.openConnection() }, "127.0.0.1", server.port)
        assertEquals("https://127.0.0.1:${server.port}/", opened)
    }

    @Test
    fun theFetchFailsOnAPlainServerAndSendsOnlyTheHello() = Server(tls = false).use { server ->
        assertThrows(IOException::class.java) { fetchFingerprint(open, "127.0.0.1", server.port) }
        for (connection in server.rest()) {
            assertEquals(TLS_HANDSHAKE, connection.received.first().code)
        }
    }

    @Test
    fun aFingerprintIsComparedByItsDigitsAndGroupedInOrder() {
        assertTrue(sameFingerprint(pin, loosePin))
        assertTrue(!sameFingerprint(pin, wrongPin))
        assertTrue(!sameFingerprint(pin, pin.dropLast(3)))
        val lines = groupedFingerprint(pin).split('\n')
        assertEquals(4, lines.size)
        assertEquals(pin, lines.joinToString(":"))
        assertNotNull(Regex("([0-9A-F]{2}:){7}[0-9A-F]{2}").matchEntire(lines.first()))
        assertNull(Regex("[a-f]").find(pin))
    }

    companion object {
        private val LOCALHOST: InetAddress = InetAddress.getByName("127.0.0.1")
        private const val TLS_HANDSHAKE = 0x16
        private const val OK = "HTTP/1.1 200 OK\r\nContent-Length: 27\r\nConnection: close\r\n\r\n" +
            """{"ok":true,"version":"9.9"}"""

        private lateinit var directory: File
        private lateinit var serverContext: SSLContext
        private lateinit var certificate: File
        private lateinit var pin: String

        /** Runs a tool and returns what it printed. */
        private fun run(vararg command: String): String {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "${command.first()} failed: $output" }
            return output
        }

        private fun opensslFingerprint(): String =
            run("openssl", "x509", "-in", certificate.path, "-noout", "-fingerprint", "-sha256")
                .trim().substringAfter('=')

        @BeforeClass
        @JvmStatic
        fun makeCertificate() {
            directory = kotlin.io.path.createTempDirectory("pinned-tls").toFile()
            val store = File(directory, "server.p12")
            certificate = File(directory, "server.pem")
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val password = "x".repeat(8)
            run(
                keytool, "-genkeypair", "-keystore", store.path, "-storetype", "PKCS12",
                "-storepass", password, "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=other-host.invalid", "-startdate", "-30d", "-validity", "1",
            )
            run(
                keytool, "-exportcert", "-rfc", "-keystore", store.path, "-storepass", password,
                "-alias", "server", "-file", certificate.path,
            )
            val keys = KeyStore.getInstance("PKCS12")
            store.inputStream().use { keys.load(it, password.toCharArray()) }
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(keys, password.toCharArray())
            serverContext = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
            pin = fingerprintOf(keys.getCertificate("server"))
        }

        @AfterClass
        @JvmStatic
        fun removeCertificate() {
            directory.deleteRecursively()
        }
    }
}
