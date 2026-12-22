package com.nightcinder.c4mediaremote.net

import com.nightcinder.c4mediaremote.alarm.Outcome
import com.nightcinder.c4mediaremote.alarm.sendAlarm
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

class HomeGateTest {

    private fun ip(text: String) = InetAddress.getByName(text)

    private fun id(
        domain: String? = "house.example.com",
        address: String = "192.0.2.23",
        gateway: String = "192.0.2.1",
        dns: List<String> = listOf("192.0.2.53"),
    ) = homeNetworkId(domain, listOf(ip(address) to 24), listOf(ip(gateway)), dns.map(::ip))

    /** A gate over fake Wi-Fi networks, each one given by its id. */
    private fun gate(saved: String?, vararg wifi: String?, opened: MutableList<String?> = mutableListOf()) =
        HomeGate<Int>(
            savedHome = { saved },
            wifiNetworks = { wifi.indices.toList() },
            idOf = { wifi[it] },
            openOn = { network -> { url -> opened.add(wifi[network]); url.openConnection() } },
        )

    @Test
    fun anotherPhoneAddressOnTheSameNetworkIsStillHome() {
        assertEquals(id(), id(address = "192.0.2.200"))
    }

    @Test
    fun aNetworkThatOnlyReusesTheAddressRangeIsNotHome() {
        // A foreign router with the same subnet: it serves DNS itself and has its own domain.
        assertNotEquals(id(), id(domain = "cafe.example.org", dns = listOf("192.0.2.1")))
        assertNotEquals(id(), id(domain = "cafe.example.org"))
        assertNotEquals(id(), id(dns = listOf("192.0.2.1")))
        assertNotEquals(id(), id(gateway = "192.0.2.254"))
    }

    @Test
    fun aNetworkWithoutADomainOfItsOwnCannotBeSaved() {
        for (domain in listOf(null, "", "localdomain", "LAN", "home.arpa")) {
            assertNull("domain $domain", id(domain = domain))
        }
    }

    @Test
    fun aRouterVendorsDefaultDomainCannotBeSaved() {
        // Another router of the same family on factory settings would look exactly the same.
        val vendorDefaults = listOf(
            "fritz.box", "Speedport.ip", "easy.box", "o2.box", "station", "vodafone.station",
            "dlinkrouter", "Belkin", "myfiosgateway.com", "mynetworksettings.com",
            "fios-router.home", "cable.virginm.net", "gateway.2wire.net", "domain.actdsltmp",
        )
        assertEquals(emptyList<String>(), vendorDefaults.filter { id(domain = it) != null })
    }

    @Test
    fun onceHomeIsSavedOnlyAMatchingWifiGivesAnOpener() = runBlocking {
        val home = id()
        val cafe = id(domain = "cafe.example.org")
        assertNull(gate(home).opener()) // mobile data
        assertNull(gate(home, cafe).opener())
        assertNull(gate(home, null).opener())

        val opened = mutableListOf<String?>()
        gate(home, cafe, home, opened = opened).opener()!!(java.net.URL("http://192.0.2.1/"))
        assertEquals(listOf(home), opened) // tied to the home network, not the default one
    }

    @Test
    fun untilHomeIsSavedNothingChanges() = runBlocking {
        assertTrue(gate(null).opener() != null)
    }

    /** Runs [block] against a local server and returns whether anything connected to it. */
    private fun connectsDuring(block: (port: Int) -> Unit): Boolean {
        ServerSocket(0, 1, ip("127.0.0.1")).use { server ->
            server.soTimeout = 1_000
            var connected = false
            val serving = thread {
                try {
                    server.accept().use { connected = true }
                } catch (e: SocketTimeoutException) {
                    // Nothing came.
                }
            }
            block(server.localPort)
            serving.join(5_000)
            return connected
        }
    }

    @Test
    fun awayTheBridgeTokenIsNotSent() {
        val away = gate(id(), id(domain = "cafe.example.org"))
        var failure: Throwable? = null
        val connected = connectsDuring { port ->
            runBlocking {
                val client = HttpControllerClient("http://127.0.0.1:$port", "test-token", away::opener)
                failure = client.status().exceptionOrNull()
                client.play()
            }
        }
        assertEquals(false, connected)
        assertEquals("not on the home network", failure?.message)
    }

    @Test
    fun awayTheAlarmAndItsTokenAreNotSent() {
        val away = gate(id(), id(domain = "cafe.example.org"))
        var outcome: Outcome? = null
        val connected = connectsDuring { port ->
            val open = runBlocking { away.opener() }
            outcome = sendAlarm(open, "127.0.0.1", port, "test-token", "{}").outcome
        }
        assertEquals(false, connected)
        assertEquals(Outcome.AWAY, outcome)
    }
}
