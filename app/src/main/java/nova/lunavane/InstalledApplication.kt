package nova.lunavane

import android.graphics.Bitmap

internal data class InstalledApplication(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val icon: Bitmap?,
)

internal data class InstalledApplicationList(
    val applications: List<InstalledApplication> = emptyList(),
    val loading: Boolean = true,
    val queryFailed: Boolean = false,
)
