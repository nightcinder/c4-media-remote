package com.nightcinder.c4mediaremote.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLConnection

/** Opens a connection to a URL on one particular network. */
typealias Opener = (URL) -> URLConnection

/**
 * Keeps the tokens and the next alarm on the home network. Everything that carries them
 * asks [opener] first. [N] is android.net.Network in the app.
 *
 * The home network is the text from [homeNetworkId], saved once by the user. Until it is
 * saved there is no check. It tells home apart from other networks that use the same
 * private addresses. It does not stop someone who copies these values on purpose: only
 * TLS on the servers does that.
 */
class HomeGate<N>(
    private val savedHome: suspend () -> String?,
    private val wifiNetworks: () -> List<N>,
    private val idOf: (N) -> String?,
    private val openOn: (N) -> Opener,
) {
    /**
     * How to connect right now, or null when nothing may be sent. At home the connection is
     * tied to the Wi-Fi that matched, so it cannot move to another network after the check.
     */
    suspend fun opener(): Opener? {
        val home = savedHome() ?: return { url -> url.openConnection() }
        return wifiNetworks().firstOrNull { idOf(it) == home }?.let(openOn)
    }

    /** The id of the Wi-Fi the phone is on, or null when there is none that can be saved. */
    fun currentId(): String? = wifiNetworks().firstNotNullOfOrNull(idOf)
}

/**
 * Domain names that many routers hand out, so they do not tell one network from another.
 * The list cannot be complete: a default or provider domain that is missing here is saved.
 */
private val COMMON_DOMAINS = setOf(
    "localdomain", "local", "lan", "home", "home.arpa", "internal",
    // Router vendor and provider defaults, in lower case.
    "attlocal.net", // AT&T
    "gateway.2wire.net", // 2Wire
    "fritz.box", // AVM
    "speedport.ip", // Telekom
    "easy.box", "station", "vodafone.station", // Vodafone
    "o2.box", // O2
    "myfiosgateway.com", "mynetworksettings.com", "fios-router.home", // Verizon
    "cable.virginm.net", // Virgin Media
    "dlinkrouter", // D-Link
    "belkin", // Belkin
    "domain.actdsltmp", // seen on DSL routers
)

/**
 * Text that names a network by what its router tells every phone: domain name, IPv4
 * subnet, gateway and DNS servers. Null when it has no gateway or no domain name of its
 * own, because another network with the same addresses would look the same. None of this
 * needs a location permission, unlike the Wi-Fi name.
 */
fun homeNetworkId(
    domains: String?,
    addresses: List<Pair<InetAddress, Int>>,
    gateways: List<InetAddress>,
    dnsServers: List<InetAddress>,
): String? {
    val domain = domains.orEmpty().trim().lowercase()
    if (domain.split(',', ' ').all { it.isEmpty() || it in COMMON_DOMAINS }) return null
    val (address, prefix) = addresses.firstOrNull { it.first is Inet4Address } ?: return null
    val gateway = gateways.firstOrNull { it is Inet4Address && !it.isAnyLocalAddress } ?: return null
    val dns = dnsServers.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.sorted()
    val subnet = InetAddress.getByAddress(
        ByteArray(4) { i ->
            val bits = (prefix - 8 * i).coerceIn(0, 8)
            (address.address[i].toInt() and (0xff shl (8 - bits))).toByte()
        },
    )
    return "domain $domain, subnet ${subnet.hostAddress}/$prefix, " +
        "gateway ${gateway.hostAddress}, DNS ${dns.joinToString(" ")}"
}

fun homeNetworkId(link: LinkProperties): String? = homeNetworkId(
    link.domains,
    link.linkAddresses.map { it.address to it.prefixLength },
    link.routes.filter { it.isDefaultRoute }.mapNotNull { it.gateway },
    link.dnsServers,
)

/** The [HomeGate] over the phone's real networks. Needs only ACCESS_NETWORK_STATE. */
fun homeGate(context: Context, savedHome: suspend () -> String?): HomeGate<Network> {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    return HomeGate(
        savedHome = savedHome,
        wifiNetworks = {
            // All networks, not only the default one: home Wi-Fi may not be the default.
            @Suppress("DEPRECATION")
            connectivity.allNetworks.filter { network ->
                val caps = connectivity.getNetworkCapabilities(network)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        },
        idOf = { network -> connectivity.getLinkProperties(network)?.let(::homeNetworkId) },
        openOn = { network -> { url -> network.openConnection(url) } },
    )
}
