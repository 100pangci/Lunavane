package nova.lunavane.automation

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import nova.lunavane.DiagnosticLog

/**
 * One registered `ConnectivityManager` observation of every physical network.
 *
 * This monitor is intentionally unrelated to the VPN data path: it exists even
 * while no Core, TUN or UDP socket is running, which is what lets a suspended
 * trusted-Wi-Fi session notice that the user left the network. There is exactly
 * one instance at a time because the controller owns it.
 *
 * Android delivers callbacks on the main looper; [onSnapshot] is therefore serialized
 * with every other automation event the controller handles there.
 */
internal class PhysicalNetworkMonitor(
    context: Context,
    private val client: WifiIdentityReaderClient = AndroidWifiIdentityClient(context.applicationContext),
    private val onSnapshot: (PhysicalNetworkSnapshot) -> Unit,
    private val onCallbackError: (String) -> Unit = { DiagnosticLog.append(it) },
) {
    private val connectivity = context.applicationContext
        .getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val observations = LinkedHashMap<Network, Observation>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private val started = AtomicBoolean(false)
    private var lastSnapshot: PhysicalNetworkSnapshot? = null

    private class Observation {
        var capabilities: NetworkCapabilities? = null
        var linkProperties: LinkProperties? = null

        fun transport(): PhysicalTransport? {
            val caps = capabilities ?: return null
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PhysicalTransport.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PhysicalTransport.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> PhysicalTransport.ETHERNET
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> null
                else -> PhysicalTransport.OTHER
            }
        }

        val usable: Boolean
            get() {
                val caps = capabilities ?: return false
                return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    linkProperties?.linkAddresses?.isNotEmpty() == true
            }
    }

    val isRunning: Boolean get() = started.get()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        if (connectivity == null) {
            started.set(false)
            onCallbackError("ConnectivityManager is unavailable; automation listening is disabled")
            return
        }
        val request = android.net.NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val active = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                update(network, add = true)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                update(network, capabilities = networkCapabilities)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                update(network, linkProperties = linkProperties)
            }

            override fun onLost(network: Network) {
                update(network, remove = true)
            }
        }
        callback = active
        runCatching { connectivity.registerNetworkCallback(request, active, handler) }
            .onFailure {
                callback = null
                started.set(false)
                onCallbackError("Could not register the automation network monitor: ${it.message}")
                return
            }
        // Android's default network is not always the physical carrier: while this
        // app's own VPN is the default (it is in a VPN application allowlist), the
        // default is the VPN interface. This callback only exists to refresh the
        // published snapshot when the default network changes; the bound physical
        // underlay reported by the VPN service stays authoritative.
        val defaultObserver = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refresh()
            }

            override fun onLost(network: Network) {
                refresh()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                refresh()
            }
        }
        defaultCallback = defaultObserver
        runCatching { connectivity.registerDefaultNetworkCallback(defaultObserver, handler) }
            .onFailure {
                defaultCallback = null
                onCallbackError("Could not observe default network changes: ${it.message}")
            }
    }

    /** Re-reads the active network, e.g. after a permission change. */
    fun refresh() {
        if (!isRunning) return
        publish()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        val active = callback
        callback = null
        val default = defaultCallback
        defaultCallback = null
        observations.clear()
        lastSnapshot = null
        if (active != null) {
            runCatching { connectivity?.unregisterNetworkCallback(active) }
        }
        if (default != null) {
            runCatching { connectivity?.unregisterNetworkCallback(default) }
        }
    }

    private fun update(
        network: Network,
        add: Boolean = false,
        remove: Boolean = false,
        capabilities: NetworkCapabilities? = null,
        linkProperties: LinkProperties? = null,
    ) {
        if (!isRunning) return
        val observation = observations.getOrPut(network) { Observation() }
        if (add) {
            // A fresh callback for this network; capabilities and link properties follow.
            observations[network] = Observation().also { fresh ->
                fresh.capabilities = observation.capabilities
                fresh.linkProperties = observation.linkProperties
            }
        }
        if (capabilities != null) observation.capabilities = capabilities
        if (linkProperties != null) observation.linkProperties = linkProperties
        if (remove) observations.remove(network)
        publish()
    }

    private fun publish() {
        val available = LinkedHashSet<PhysicalTransport>()
        observations.values.forEach { observation ->
            observation.transport()?.takeIf { it != PhysicalTransport.OTHER }?.let(available::add)
        }
        // The VPN service reports the physical network its socket is actually bound
        // to. Prefer that over Android's default network: while Lunavane is the
        // default (it appears in a VPN application allowlist), the default network
        // is the VPN interface and the NOT_VPN observations contain no match, so a
        // running session on trusted Wi-Fi would never suspend.
        val bound = UnderlayBinding.snapshot()
        val activeNetwork: Network?
        val activeObservation: Observation?
        val activeTransport: PhysicalTransport?
        val activeUsable: Boolean
        if (bound.network != null && bound.transport != null) {
            activeNetwork = bound.network
            activeObservation = observations[bound.network]
            activeTransport = bound.transport
            activeUsable = activeObservation?.usable == true
        } else {
            activeNetwork = runCatching { connectivity?.activeNetwork }.getOrNull()
            activeObservation = activeNetwork?.let(observations::get)
            activeTransport = activeObservation?.takeIf { it.usable }?.transport()
            activeUsable = activeObservation?.usable == true
        }
        val wifiRead = if (activeTransport == PhysicalTransport.WIFI) {
            client.read()
        } else {
            null
        }
        val wifi = when (wifiRead) {
            is WifiIdentityRead.Known -> wifiRead.identity
            is WifiIdentityRead.Blocked, WifiIdentityRead.Unavailable -> WifiIdentity.UNKNOWN
            null -> null
        }
        val identityKnown = wifiRead !is WifiIdentityRead.Blocked
        val snapshot = PhysicalNetworkSnapshot(
            available = available,
            active = activeTransport,
            usable = activeUsable,
            wifi = wifi,
            activeKey = activeNetwork?.toString().orEmpty(),
            identityKnown = identityKnown,
        )
        if (snapshot == lastSnapshot) return
        lastSnapshot = snapshot
        onSnapshot(snapshot)
    }
}

/** Small seam so monitors can be tested without touching `WifiManager`. */
internal fun interface WifiIdentityReaderClient {
    fun read(): WifiIdentityRead
}

private class AndroidWifiIdentityClient(private val context: Context) : WifiIdentityReaderClient {
    override fun read(): WifiIdentityRead = WifiIdentityReader.read(context)
}
