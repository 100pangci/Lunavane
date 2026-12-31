package nova.lunavane.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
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
    identityRequired: Boolean = false,
    private val onSnapshot: (PhysicalNetworkSnapshot) -> Unit,
    private val onCallbackError: (String) -> Unit = { DiagnosticLog.append(it) },
) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val observations = LinkedHashMap<Network, Observation>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    private val started = AtomicBoolean(false)
    private var lastSnapshot: PhysicalNetworkSnapshot? = null
    // Location-sensitive identity is only requested while trusted Wi-Fi needs it.
    private var requiresWifiIdentity = identityRequired
    private var locationReceiver: BroadcastReceiver? = null
    // Default network as reported by callbacks, never a synchronous
    // ConnectivityManager query that could be stale relative to the callback.
    private var defaultNetwork: Network? = null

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
        registerActiveCallback()
        if (!isRunning) return
        observeLocationMode(requiresWifiIdentity)
        // Android's default network is not always the physical carrier: while this
        // app's own VPN is the default (it is in a VPN application allowlist), the
        // default is the VPN interface. This callback only exists to refresh the
        // published snapshot when the default network changes; the bound physical
        // underlay reported by the VPN service stays authoritative.
        val defaultObserver = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                defaultNetwork = network
                refresh()
            }

            override fun onLost(network: Network) {
                if (defaultNetwork == network) defaultNetwork = null
                refresh()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                defaultNetwork = network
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

    /**
     * Whether the callback must ask Android to include location-sensitive fields.
     *
     * Android 12 (API 31) stopped delivering the real `WifiInfo` (SSID/BSSID) in
     * `NetworkCapabilities` unless the callback was constructed with
     * `FLAG_INCLUDE_LOCATION_INFO`. The flag is only set while trusted Wi-Fi needs the
     * identity, fine location is granted and system location is on; otherwise the
     * callback runs in its default mode and no location information is requested.
     */
    private fun shouldRequestLocationInfo(): Boolean = includeLocationInfoInCallbacks(
        sdkInt = Build.VERSION.SDK_INT,
        identityRequired = requiresWifiIdentity,
        fineLocationGranted = WifiIdentityReader.hasPermission(appContext),
        locationEnabled = WifiIdentityReader.locationEnabled(appContext),
    )

    /**
     * Enables or disables the location-sensitive identity read. The active callback is
     * re-registered because the flag has to be supplied at construction time.
     */
    fun setIdentityRequired(required: Boolean) {
        if (requiresWifiIdentity == required) return
        requiresWifiIdentity = required
        if (isRunning) {
            observeLocationMode(required)
            reRegisterActiveCallback()
        }
    }

    // Changing location from Quick Settings need not resume an Activity or change
    // the underlying network. The existing callback may still carry a masked SSID.
    private fun observeLocationMode(enabled: Boolean) {
        if (!enabled) {
            val receiver = locationReceiver ?: return
            locationReceiver = null
            appContext.unregisterReceiver(receiver)
            return
        }
        if (locationReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == LocationManager.MODE_CHANGED_ACTION && requiresWifiIdentity) {
                    refreshIdentity()
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext, receiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            locationReceiver = receiver
        }.onFailure { onCallbackError("Could not observe location mode changes: ${it.message}") }
    }

    /** Re-reads the active network, e.g. after an underlay binding change. */
    fun refresh() {
        if (!isRunning) return
        publish()
    }

    /**
     * Discards the cached callback delivery and asks Android for a fresh one.
     *
     * Permission and system-location changes never rewrite an already delivered
     * `WifiInfo`: a callback received before the change can keep a redacted SSID
     * forever. Re-registering the callback is the supported way to obtain location
     * information again. The observation map is deliberately kept so the published
     * snapshot does not pretend the physical network disappeared in between.
     */
    fun refreshIdentity() {
        if (!isRunning) return
        if (!requiresWifiIdentity) {
            // Nothing location-sensitive is being read while trusted Wi-Fi is off.
            publish()
            return
        }
        reRegisterActiveCallback()
        if (!isRunning) return
        publish()
    }

    private fun reRegisterActiveCallback() {
        if (!isRunning) return
        val previous = callback
        callback = null
        if (previous != null) runCatching { connectivity?.unregisterNetworkCallback(previous) }
        registerActiveCallback()
    }

    private fun registerActiveCallback() {
        if (!started.get() || callback != null || connectivity == null) return
        val active = createActiveCallback()
        callback = active
        val request = android.net.NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { connectivity.registerNetworkCallback(request, active, handler) }
            .onFailure {
                callback = null
                onCallbackError("Could not register the automation network monitor: ${it.message}")
                // Also unregister the default-network observer; a half-registered
                // monitor must not keep leaking callbacks after a failed re-registration.
                stop()
            }
    }

    private fun createActiveCallback(): ConnectivityManager.NetworkCallback {
        val includeLocationInfo = shouldRequestLocationInfo()
        // The int constructor only exists on API 31+, so it must not be reached on
        // older releases; the flag itself is a compile-time constant.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && includeLocationInfo) {
            object : ConnectivityManager.NetworkCallback(
                ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO,
            ) {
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
        } else {
            object : ConnectivityManager.NetworkCallback() {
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
        }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        observeLocationMode(false)
        val active = callback
        callback = null
        val default = defaultCallback
        defaultCallback = null
        observations.clear()
        lastSnapshot = null
        defaultNetwork = null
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
        if (add) {
            // A fresh callback for this network; capabilities and link properties
            // follow. Preserve an earlier partial observation instead of replacing
            // it with an empty one, and keep writing into the object stored in the
            // map (never an orphaned previous instance).
            val previous = observations[network]
            observations[network] = Observation().also { fresh ->
                fresh.capabilities = previous?.capabilities
                fresh.linkProperties = previous?.linkProperties
            }
        }
        if (!remove) {
            val observation = observations.getOrPut(network) { Observation() }
            if (capabilities != null) observation.capabilities = capabilities
            if (linkProperties != null) observation.linkProperties = linkProperties
        } else {
            observations.remove(network)
            if (defaultNetwork == network) defaultNetwork = null
        }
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
            activeNetwork = defaultNetwork
            activeObservation = activeNetwork?.let(observations::get)
            activeTransport = activeObservation?.takeIf { it.usable }?.transport()
            activeUsable = activeObservation?.usable == true
        }
        val wifiRead = if (requiresWifiIdentity && activeTransport == PhysicalTransport.WIFI) {
            // Scope the identity to the active physical Network's capabilities. On
            // API 29+ this is the WifiInfo belonging to that exact connection, so a
            // secondary Wi-Fi or an Ethernet underlay can never be described with
            // another interface's SSID. Reads are skipped entirely while trusted
            // Wi-Fi is off, so location-sensitive fields are not requested needlessly.
            client.read(activeObservation?.capabilities)
        } else {
            null
        }
        val wifi = when (wifiRead) {
            is WifiIdentityRead.Known -> wifiRead.identity
            is WifiIdentityRead.Blocked, WifiIdentityRead.Unavailable -> WifiIdentity.UNKNOWN
            null -> null
        }
        val identityKnown = wifiRead == null || wifiRead is WifiIdentityRead.Known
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

/**
 * Small seam so monitors can be tested without touching `WifiManager`. The
 * capabilities belong to the active physical `Network`, so the identity can be
 * scoped to the underlay rather than read process-wide.
 */
internal fun interface WifiIdentityReaderClient {
    fun read(capabilities: NetworkCapabilities?): WifiIdentityRead
}

private class AndroidWifiIdentityClient(private val context: Context) : WifiIdentityReaderClient {
    override fun read(capabilities: NetworkCapabilities?): WifiIdentityRead =
        WifiIdentityReader.read(context, capabilities)
}
