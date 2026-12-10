package nova.lunavane.ui

/** Layout state is independent of the detailed VPN/automation state. */
internal enum class HomePresentation {
    ADD_NETWORK,
    ENABLE_NETWORKS,
    SESSION,
}

internal fun homePresentation(
    hasNetworks: Boolean,
    enabledCount: Int,
    tunnelActive: Boolean,
    actionPending: Boolean,
): HomePresentation = when {
    tunnelActive || actionPending -> HomePresentation.SESSION
    !hasNetworks -> HomePresentation.ADD_NETWORK
    enabledCount == 0 -> HomePresentation.ENABLE_NETWORKS
    else -> HomePresentation.SESSION
}

internal fun homeShowsRuntimeDetails(tunnelActive: Boolean): Boolean = tunnelActive
