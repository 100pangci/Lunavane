package nova.lunavane.core;

public interface NativeCallbacks {
    boolean onWirePacket(byte[] address, int port, byte[] packet);
    void onVirtualFrame(long networkId, long sourceMac, long destinationMac, int etherType, int vlanId, byte[] payload);
    /**
     * Reports a virtual network configuration change.
     *
     * @param networkId 64-bit ZeroTier network ID
     * @param revision  current configuration revision for this network. Zero for
     *                  DOWN/DESTROY operations and unknown operations; non-zero
     *                  revisions are allocated per Core bridge and increase
     *                  monotonically for UP/CONFIG_UPDATE. Frames submitted for a
     *                  network must carry the revision that this callback most
     *                  recently reported.
     * @param operation one of the ZT_VirtualNetworkConfigOperation values
     *                  (1=UP, 2=CONFIG_UPDATE, 3=DOWN, 4=DESTROY)
     * @param status    ZT_VirtualNetworkStatus value
     * @param configJson serialized virtual network configuration
     * @return 0 on success; any non-zero value is treated by the Core as a
     *         virtual port error for this network.
     */
    int onNetworkConfig(long networkId, long revision, int operation, int status, String configJson);
    void onNodeEvent(int eventType, String message);
}
