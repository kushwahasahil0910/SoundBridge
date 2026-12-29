package com.soundbridge.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.soundbridge.core.Identity
import com.soundbridge.core.SERVICE_TYPE
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume

data class Found(val deviceId: String, val name: String, val host: String, val port: Int)

object LocalNetwork {
    /** IPv4 address on Wi-Fi or this phone's own hotspot, or null. */
    fun address(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && listOf("wlan", "ap", "swlan", "p2p").any(it.name::startsWith) }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    /**
     * A Wi-Fi network without internet is often not Android's default route, so bind to it explicitly.
     * With no Wi-Fi client network (hotspot host) this clears the binding.
     */
    @Suppress("DEPRECATION")
    fun bindToWifi(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val wifi = manager.allNetworks.firstOrNull {
            val caps = manager.getNetworkCapabilities(it)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        manager.bindProcessToNetwork(wifi)
    }
}

class Discovery(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    /** Advertises a receiver until the returned function is called. */
    fun advertise(identity: Identity, port: Int): () -> Unit {
        val info = NsdServiceInfo().apply {
            serviceName = "SoundBridge-${identity.deviceId.take(8)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", identity.deviceId)
            setAttribute("name", identity.name.take(40))
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        return { runCatching { nsd.unregisterService(listener) } }
    }

    /** Emits the receivers currently visible. */
    fun receivers(): Flow<List<Found>> = channelFlow {
        val found = LinkedHashMap<String, Found>() // keyed by service name
        val events = Channel<Pair<NsdServiceInfo, Boolean>>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { events.trySend(info to true) }
            override fun onServiceLost(info: NsdServiceInfo) { events.trySend(info to false) }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, error: Int) { events.close() }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        send(emptyList())
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        launch {
            // Older Android versions can only resolve one service at a time.
            for ((info, present) in events) {
                if (present) {
                    val resolved = withTimeoutOrNull(5000) { resolve(info) } ?: continue
                    found[info.serviceName] = resolved
                } else {
                    found.remove(info.serviceName)
                }
                send(found.values.distinctBy { it.deviceId })
            }
        }
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): Found? = suspendCancellableCoroutine { continuation ->
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                if (continuation.isActive) continuation.resume(null)
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val id = info.attributes["id"]?.decodeToString()
                val name = info.attributes["name"]?.decodeToString() ?: info.serviceName
                val host = info.host?.hostAddress
                if (continuation.isActive) {
                    continuation.resume(if (id != null && host != null) Found(id, name, host, info.port) else null)
                }
            }
        })
    }
}
