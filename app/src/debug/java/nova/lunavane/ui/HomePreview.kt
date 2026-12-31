package nova.lunavane.ui

import android.content.res.Configuration
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import nova.lunavane.SavedNetwork
import nova.lunavane.TunnelUiState
import nova.lunavane.automation.AutomationPhase
import nova.lunavane.automation.AutomationState

@Preview(name = "Setup", locale = "zh-rCN", widthDp = 360, heightDp = 580)
@Preview(name = "Large text", locale = "en", widthDp = 320, heightDp = 520, fontScale = 1.5f)
@Composable
private fun SetupPreview() = PreviewHome(emptyList())

@Preview(name = "Idle", locale = "en", widthDp = 360, heightDp = 580)
@Preview(name = "Night", locale = "zh-rCN", widthDp = 360, heightDp = 580, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun IdlePreview() = PreviewHome(sampleNetworks)

@Preview(name = "Trusted Wi-Fi", locale = "zh-rCN", widthDp = 360, heightDp = 580)
@Composable
private fun SuspendedPreview() = PreviewHome(
    sampleNetworks,
    AutomationState(phase = AutomationPhase.SUSPENDED_BY_TRUSTED_WIFI),
)

private val sampleNetworks = listOf(SavedNetwork(networkId = "0123456789abcdef", createdAtMillis = 0L))

@Composable
private fun PreviewHome(networks: List<SavedNetwork>, automation: AutomationState = AutomationState()) {
    NovaTheme(dynamicColor = false) {
        Surface {
            HomeScreen(
                state = TunnelUiState(),
                bootNotice = null,
                automationState = automation,
                automationBlocked = null,
                onDismissBootNotice = {},
                onResumeAutomation = {},
                profiles = networks,
                enabledNetworkIds = networks.map { it.networkId }.toSet(),
                actionPending = false,
                connectPending = false,
                permissionDenied = false,
                onConnect = {},
                onDisconnect = {},
                onCancelConnect = {},
                onOpenNetworks = {},
                onOpenAddNetwork = {},
                onOpenDiagnostics = {},
                onOpenTrustedWifi = {},
            )
        }
    }
}
