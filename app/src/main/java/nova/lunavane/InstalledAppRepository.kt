package nova.lunavane

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class InstalledAppRepository(private val scope: CoroutineScope) {
    val state = MutableStateFlow(InstalledApplicationList())
    private var job: Job? = null

    fun reload(packageManager: PackageManager) {
        job?.cancel()
        state.value = state.value.copy(loading = true, queryFailed = false)
        job = scope.launch {
            state.value = withContext(Dispatchers.IO) {
                runCatching {
                    val applications = packageManager.getInstalledApplications(0)
                        .map { info ->
                            InstalledApplication(
                                packageName = info.packageName,
                                label = runCatching { info.loadLabel(packageManager).toString() }
                                    .getOrDefault(info.packageName),
                                isSystem = info.flags and (ApplicationInfo.FLAG_SYSTEM or
                                    ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                            )
                        }
                        .sortedWith(compareBy<InstalledApplication, String>(String.CASE_INSENSITIVE_ORDER) { it.label }
                            .thenBy(InstalledApplication::packageName))
                    InstalledApplicationList(applications = applications, loading = false)
                }.getOrElse {
                    InstalledApplicationList(loading = false, queryFailed = true)
                }
            }
        }
    }
}
