package nova.lunavane.core

internal object NativeCore {
    init {
        System.loadLibrary("zerotiernova")
    }

    external fun create(callbacks: NativeCallbacks, stateDirectory: String, customPlanet: Boolean): Long
    external fun destroy(handle: Long)
    external fun importMoon(handle: Long, moonWorldId: String, bytes: ByteArray): Int
    external fun removeMoonFileLocally(handle: Long, moonWorldId: String): Int
    external fun inspectWorld(bytes: ByteArray): Array<String>?
    external fun isWorldUpdateValid(current: ByteArray, candidate: ByteArray): Boolean
    external fun maxWorldBytes(): Int
    external fun isCustomPlanetValid(stateDirectory: String): Boolean
    external fun join(handle: Long, networkId: String): Int
    external fun leave(handle: Long, networkId: String): Int
    external fun orbit(handle: Long, moonWorldId: String, moonSeed: String): Int
    external fun deorbit(handle: Long, moonWorldId: String): Int
    external fun processWirePacket(handle: Long, address: ByteArray, port: Int, packet: ByteArray): Int

    /**
     * Submits an Ethernet frame for [networkId].
     *
     * [revision] must be the configuration revision most recently delivered by
     * [NativeCallbacks.onNetworkConfig] for this network. The native worker drops
     * frames whose revision no longer matches the current configuration and
     * returns 0 (success) for them; an obsolete frame is not reported as a
     * transport error. Frames for a network with no current configuration
     * (including after DOWN/DESTROY) are dropped the same way.
     */
    external fun processVirtualFrame(
        handle: Long,
        networkId: Long,
        revision: Long,
        sourceMac: Long,
        destinationMac: Long,
        etherType: Int,
        vlanId: Int,
        payload: ByteArray,
    ): Int

    external fun multicastSubscribe(handle: Long, networkId: Long, mac: Long, adi: Long): Int
    external fun multicastUnsubscribe(handle: Long, networkId: Long, mac: Long, adi: Long): Int
    external fun peers(handle: Long): Array<String>?
    external fun nodeAddress(handle: Long): String?
    external fun moonFileStatus(handle: Long, moonWorldId: String): Int
}
