package app.plexo.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class Transport(val label: String) { WIFI("Wi-Fi"), CELLULAR("Mobile data") }

/** One usable connection. Its client sends everything through that network only. */
class Route(val id: String, val transport: Transport, makeClient: () -> OkHttpClient) {
    val label: String get() = transport.label
    /** Switched on in settings; read live, so toggling during a download takes effect at once. */
    val enabled: Boolean get() = NetworkSettings.get(transport).enabled
    val limitBytesPerSec: Long get() = NetworkSettings.get(transport).limitBytesPerSec
    val throttle = Throttle()
    /** Downloads using this route now; they share its streams between them. */
    val downloads = AtomicInteger(0)

    val client: OkHttpClient by lazy(makeClient)

    companion object {
        fun idOf(transport: Transport, network: Network) = "${transport.name}-${network.networkHandle}"

        fun on(transport: Transport, network: Network) = Route(idOf(transport, network), transport) { clientFor(network) }

        private fun clientFor(network: Network): OkHttpClient = OkHttpClient.Builder()
            // HTTP/2 would multiplex every stream over ONE TCP connection per network, which caps
            // a network far below its speed. HTTP/1.1 gives each stream its own connection.
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(32, 1, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 64 })
            .socketFactory(network.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS) // a silent server must not hang a chunk forever
            .retryOnConnectionFailure(true)
            .build()
    }
}

/**
 * Keeps Wi-Fi and mobile data requested at the same time. Android only keeps cellular up beside
 * Wi-Fi while an app holds an explicit request for it, so the callbacks stay registered until [stop].
 * A network switched off in settings is not requested, so its radio can sleep.
 * Android analogue of the desktop deviceBinding.ts: the OS, not SO_BINDTODEVICE, pins the socket.
 */
class NetworkManager(context: Context) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val callbacks = HashMap<Transport, ConnectivityManager.NetworkCallback>()
    private val _routes = MutableStateFlow<List<Route>>(emptyList())
    val routes: StateFlow<List<Route>> = _routes.asStateFlow()
    private var following: Job? = null

    /** Requests the networks that are switched on, and follows the switches until [scope] ends or [stop]. */
    fun start(scope: CoroutineScope) {
        if (following != null) return
        following = NetworkSettings.state
            .map { settings -> settings.filterValues { it.enabled }.keys }
            .distinctUntilChanged()
            .onEach(::request)
            .launchIn(scope)
    }

    @Synchronized
    private fun request(wanted: Set<Transport>) {
        (callbacks.keys - wanted).forEach(::release)
        for (transport in wanted - callbacks.keys) {
            val cap = when (transport) {
                Transport.WIFI -> NetworkCapabilities.TRANSPORT_WIFI
                Transport.CELLULAR -> NetworkCapabilities.TRANSPORT_CELLULAR
            }
            val request = NetworkRequest.Builder()
                .addTransportType(cap)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _routes.update { list ->
                        // Told about the same network again: keep its open connections.
                        if (list.any { it.id == Route.idOf(transport, network) }) list
                        else list.filterNot { it.transport == transport } + Route.on(transport, network)
                    }
                }

                override fun onLost(network: Network) {
                    _routes.update { list -> list.filterNot { it.id == Route.idOf(transport, network) } }
                }
            }
            callbacks[transport] = callback
            cm.requestNetwork(request, callback)
        }
    }

    private fun release(transport: Transport) {
        callbacks.remove(transport)?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        _routes.update { list -> list.filterNot { it.transport == transport } }
    }

    @Synchronized
    fun stop() {
        following?.cancel()
        callbacks.keys.toList().forEach(::release)
    }
}
