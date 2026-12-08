package nova.lunavane.automation

import android.net.Network

/**
 * The physical underlay the running VPN session is actually bound to.
 *
 * [PhysicalNetworkMonitor] must not treat Android's default network as the active
 * physical transport: when Lunavane itself is inside a VPN application allowlist,
 * the default network becomes the VPN interface, and a lookup restricted to
 * NOT_VPN observations finds nothing. Trusted Wi-Fi would then never match and a
 * running tunnel could not be suspended.
 *
 * [nova.lunavane.vpn.ZeroTierVpnService] updates this registry whenever it binds
 * its UDP socket / underlying networks, and clears it only on a real termination
 * (including a failed internal restart). While a session is restarting internally
 * the previous binding is kept so the monitor never reports a gap that would clear
 * a manual override or make a trusted rule momentarily stop matching.
 */
internal object UnderlayBinding {
    private val lock = Any()
    private var network: Network? = null
    private var transport: PhysicalTransport? = null

    data class Snapshot(
        val network: Network?,
        val transport: PhysicalTransport?,
    )

    fun update(network: Network?, transport: PhysicalTransport?) = synchronized(lock) {
        this.network = network
        this.transport = transport
    }

    fun clear() = synchronized(lock) {
        network = null
        transport = null
    }

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(network, transport) }
}
