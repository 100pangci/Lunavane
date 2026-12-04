# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build and development commands

Use the Gradle wrapper from the repository root. The documented toolchain is JDK 17, Android SDK Platform 36, NDK `28.0.13004108`, and CMake `3.22.1`.

```sh
# Build the debug APK
./gradlew --no-daemon :app:assembleDebug

# Install on a connected device or emulator
./gradlew --no-daemon :app:installDebug

# Run Android lint
./gradlew --no-daemon :app:lintDebug

# Run local unit tests
./gradlew --no-daemon :app:testDebugUnitTest

# Run one local unit test (replace the class with the test to run)
./gradlew --no-daemon :app:testDebugUnitTest --tests 'nova.lunavane.YourTestClass'

# Run instrumented tests on a connected device, if present
./gradlew --no-daemon :app:connectedDebugAndroidTest
```

Local JVM unit tests live under `app/src/test/java/nova/lunavane/` (network profile persistence and migration, multi-network membership/ports/routing, network recovery/policy, session gating, Peer parsing, Moon merge, and UI state mapping). There are no instrumented test sources; the `connectedDebugAndroidTest` command applies only when such a test is added. Use the single-test filter above to run one class. Debug APK output is `app/build/outputs/apk/debug/app-debug.apk`. For signed APK/AAB builds, the required environment variables and the tag-based release process are documented in `docs/android-release.md`.

Use `docs/multi-network-device-testing.md` for the verification record and device acceptance checklist. A passing JVM suite, lint run, or build does not verify Android's TUN behavior or underlay recovery on a device.

## Architecture

Lunavane is an Android ZeroTier client. The main path crosses the Compose UI, an Android VPN foreground service, JNI, and the vendored ZeroTier One Core:

1. `MainActivity` hosts the Compose UI, loads and persists the `NetworkProfileState` (saved networks, selected network, enabled set, and route rules) through `NetworkProfileStore`, persists appearance and boot-start preferences, requests Android's VPN consent, imports/exports World files through SAF, and starts or stops `ZeroTierVpnService` with explicit intents. Connection, disconnection, and network-sync actions are serialized through a pending-action flow and request IDs so repeated taps cannot enqueue duplicate operations or apply a stale result. A manual disconnect suppresses boot auto-connect until the next boot.
2. `LunavaneApp` provides the four-tab shell (Home, Networks, Moon, Diagnostics) and in-app Settings pages. `HomeScreen` shows the global power action, multi-network session summary, and boot notices; `NetworksScreen` owns network ID input, per-network enable/disable, configuration details, routes/DNS, route-conflict choices, and Peer details; `MoonScreen` owns Orbit/Deorbit and seed visibility; Settings manages Planet/Moon World files and boot policies; `DiagnosticsScreen` shows runtime state and the in-memory `DiagnosticLog`. UI copy belongs in `res/values/strings.xml` (English) and `res/values-zh-rCN/strings.xml` (Simplified Chinese), not in composables. `ConnectionStatus.kt` maps `TunnelUiState` to global and per-network connection states; never infer "connected" from `tunnelActive` alone or from a single network's membership.
3. `ZeroTierVpnService` owns one tunnel session with one Core and one unified TUN. It computes membership changes from the persisted enabled set, joins and leaves individual networks, watches the default Android network, protects the ZeroTier UDP socket from VPN routing, builds the unified TUN from the resolved multi-network plan, and moves IP packets between the TUN and the correct per-network port. It also handles per-network IPv4 ARP, IPv6 neighbor discovery, multicast subscriptions, and bounded queues for packets waiting on neighbor resolution. Session-generation and configuration-revision checks discard callbacks and work from an older session or stale configuration. Disabling or losing one network must only remove that network; only the last target network stops the session. A physical underlay change or active Planet change rebuilds the Core, TUN, and UDP socket and replays the current enabled set and Moon files/requests. Imported World bytes are structure/type/size checked before atomic storage; same-ID updates must pass Core `World::shouldBeReplacedBy()` checks. Initial local Worlds have no prior signing key and are not claimed as authenticated. Boot startup is default-off, reuses `ACTION_CONNECT` after VPN authorization, processes only the protected system boot broadcast, does not launch the Activity, and suppresses same-boot auto-connect after manual disconnect. Manifest declares Always-on unsupported because the service cannot recover from a system start without an Intent. It publishes read-only UI fields (per-network membership/config, DNS, MTU, underlay transport, last error, infrastructure outcomes, typed Moon operation outcomes) into `TunnelState`.
4. `NativeCore.kt` declares the JNI surface and `NativeCallbacks.java` declares callbacks into Kotlin. `NativeBridge.cpp` implements both sides of that contract, owns a ZeroTier node, serializes Core operations on a native worker, runs Core background tasks by deadline, allocates per-network configuration revisions, and translates Core callbacks into Kotlin callbacks. Join/Leave are per network; `processVirtualFrame` carries `networkId` and the current configuration revision, and `onNetworkConfig` carries `networkId`, revision, operation, and status. Keep JNI method names, argument types, and callback signatures aligned across these files when changing the boundary.
5. Native network configuration is serialized as JSON in `NativeBridge.cpp`, parsed into `NetworkConfig`, then fed into the multi-network routing plan and applied by the VPN service. The JSON contains `networkId`, `status`, `name`, `mac`, `mtu`, `addresses`, `routes`, `dnsServers`, `dnsDomain`, and `multicast`. Changes to the serialized fields must be kept in sync with the Kotlin parser, routing logic, and VPN setup.
6. Multi-network routing is decided in pure Kotlin (`vpn/MultiNetworkRouting.kt`, with `NetworkContext`, `NetworkMembership`, and `NetworkPort` for per-network state). It uses global longest-prefix match, requires the exact source address to belong to the winning network, does not rewrite source addresses, NAT, or forward across networks, does not fall back to a wider VPN route for unresolved or disabled prefixes, and uses a single DNS profile covered by an installed managed route. Same-prefix conflicts and default routes require explicit rules; unresolved or disabled decisions remain uninstalled. The full contract is in `docs/multi-network-routing.md`.
7. ZeroTier node identity and Core state are stored in the app-private `files/zerotier` directory; `planet`, `custom.planet`, and `moons.d/<id>.moon` are World state paths and must not move or replace the identity directory. The app-private preferences hold saved network IDs/order, the selected network, the legacy selected-network mirror, the enabled set and its one-time migration flag, route rules, saved-network migration state, Moon Orbit requests/import metadata, custom Planet selection/source, appearance, and boot policy/boot suppression markers. Core startup restores local Moon files and Orbit requests. Boot startup and auto-connect remain off unless users opt in. Diagnostic events exist only in process memory.

`app/src/main/cpp/zerotier/` contains vendored ZeroTier Core and dependencies; `CMakeLists.txt` compiles the Core node sources together with `NativeBridge.cpp`. Treat vendored sources as third-party code: preserve their notices and licenses, and keep Lunavane-specific JNI work in `NativeBridge.cpp` unless a Core change is actually required. See `README.md` for networking behavior, setup, privacy details, and known limitations; `docs/multi-network-architecture.md` for the multi-network source audit and lifetime model; `docs/multi-network-routing.md` for the routing/DNS/MTU contract; `docs/multi-network-device-testing.md` for the unexecuted device acceptance checklist; `docs/v0.10.0-release-notes.md` for the previous multi-network release draft; `docs/v0.11.0-release-notes.md` for the self-hosted infrastructure and boot-startup draft; and `THIRD_PARTY_NOTICES.md` for dependency notices.
