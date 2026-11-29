# NativeBridge.cpp exports Java_nova_lunavane_core_NativeCore_* symbols.
# Keep their owning class, native methods, and descriptor classes ABI-compatible.
-keep,includedescriptorclasses class nova.lunavane.core.NativeCore {
    native <methods>;
}

# JNI GetMethodID resolves these callbacks on the concrete object at runtime.
# Keep the implementations even when there are no direct calls from managed code.
-keepclassmembers class * implements nova.lunavane.core.NativeCallbacks {
    public boolean onWirePacket(byte[], int, byte[]);
    public void onVirtualFrame(long, long, long, int, int, byte[]);
    public int onNetworkConfig(long, long, int, int, java.lang.String);
    public void onNodeEvent(int, java.lang.String);
}
