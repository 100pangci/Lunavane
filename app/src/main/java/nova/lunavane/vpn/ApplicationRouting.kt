package nova.lunavane.vpn

/** 用于统一 VPN TUN 的 Android 应用选择策略。 */
enum class ApplicationRoutingMode {
    ALL,
    ALLOWLIST,
    DENYLIST,
}

data class ApplicationRoutingConfig(
    val mode: ApplicationRoutingMode = ApplicationRoutingMode.ALL,
    val packages: Set<String> = emptySet(),
)

enum class InvalidApplicationReason {
    INVALID_PACKAGE_NAME,
    NOT_INSTALLED,
    PACKAGE_QUERY_FAILED,
}

data class InvalidApplication(
    val packageName: String,
    val reason: InvalidApplicationReason,
)

enum class ApplicationRoutingFallback {
    EMPTY_ALLOWLIST,
    NO_INSTALLED_ALLOWLIST_ENTRIES,
    PACKAGE_QUERY_FAILED,
}

data class ApplicationRoutingResolution(
    val requestedMode: ApplicationRoutingMode,
    /** 应用 fail closed 处理后传给 Android VpnService.Builder 的模式。 */
    val effectiveMode: ApplicationRoutingMode,
    val allowedPackages: Set<String>,
    val disallowedPackages: Set<String>,
    val invalidApplications: List<InvalidApplication>,
    val fallback: ApplicationRoutingFallback? = null,
) {
    val appliedRuleCount: Int
        get() = when (effectiveMode) {
            ApplicationRoutingMode.ALL -> 0
            ApplicationRoutingMode.ALLOWLIST -> allowedPackages.size
            ApplicationRoutingMode.DENYLIST -> disallowedPackages.size
        }
}

/**
 * 根据一次已安装软件包快照解析用户选择。
 *
 * 软件包查询不可用时仅允许应用自身通过 VPN。白名单为空或其中条目均已失效时也采取相同
 * 处理，因为 Android 会把未配置的允许列表解释为所有应用。成功查询后，黑名单中的卸载条目
 * 可以忽略，因为这些软件包当前无法产生流量。
 */
fun resolveApplicationRouting(
    config: ApplicationRoutingConfig,
    installedPackages: Set<String>?,
    ownPackageName: String,
): ApplicationRoutingResolution {
    val selected = config.packages
    val invalid = buildList {
        selected.forEach { packageName ->
            when {
                !isValidApplicationPackageName(packageName) -> add(
                    InvalidApplication(packageName, InvalidApplicationReason.INVALID_PACKAGE_NAME),
                )
                installedPackages == null -> add(
                    InvalidApplication(packageName, InvalidApplicationReason.PACKAGE_QUERY_FAILED),
                )
                packageName !in installedPackages -> add(
                    InvalidApplication(packageName, InvalidApplicationReason.NOT_INSTALLED),
                )
            }
        }
    }

    if (config.mode == ApplicationRoutingMode.ALL) {
        return ApplicationRoutingResolution(
            requestedMode = config.mode,
            effectiveMode = ApplicationRoutingMode.ALL,
            allowedPackages = emptySet(),
            disallowedPackages = emptySet(),
            invalidApplications = invalid,
        )
    }

    if (installedPackages == null) {
        return ApplicationRoutingResolution(
            requestedMode = config.mode,
            effectiveMode = ApplicationRoutingMode.ALLOWLIST,
            allowedPackages = setOf(ownPackageName),
            disallowedPackages = emptySet(),
            invalidApplications = invalid,
            fallback = ApplicationRoutingFallback.PACKAGE_QUERY_FAILED,
        )
    }

    val usable = selected
        .asSequence()
        .filter(::isValidApplicationPackageName)
        .filter(installedPackages::contains)
        .toCollection(linkedSetOf())

    return when (config.mode) {
        ApplicationRoutingMode.ALL -> error("Handled above")
        ApplicationRoutingMode.ALLOWLIST -> when {
            selected.isEmpty() -> ApplicationRoutingResolution(
                requestedMode = config.mode,
                effectiveMode = ApplicationRoutingMode.ALLOWLIST,
                allowedPackages = setOf(ownPackageName),
                disallowedPackages = emptySet(),
                invalidApplications = invalid,
                fallback = ApplicationRoutingFallback.EMPTY_ALLOWLIST,
            )
            usable.isEmpty() -> ApplicationRoutingResolution(
                requestedMode = config.mode,
                effectiveMode = ApplicationRoutingMode.ALLOWLIST,
                allowedPackages = setOf(ownPackageName),
                disallowedPackages = emptySet(),
                invalidApplications = invalid,
                fallback = ApplicationRoutingFallback.NO_INSTALLED_ALLOWLIST_ENTRIES,
            )
            else -> ApplicationRoutingResolution(
                requestedMode = config.mode,
                effectiveMode = ApplicationRoutingMode.ALLOWLIST,
                allowedPackages = usable,
                disallowedPackages = emptySet(),
                invalidApplications = invalid,
            )
        }
        ApplicationRoutingMode.DENYLIST -> ApplicationRoutingResolution(
            requestedMode = config.mode,
            effectiveMode = ApplicationRoutingMode.DENYLIST,
            allowedPackages = emptySet(),
            disallowedPackages = usable,
            invalidApplications = invalid,
        )
    }
}

private val applicationPackageNamePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

fun isValidApplicationPackageName(packageName: String): Boolean =
    packageName.length <= 255 && applicationPackageNamePattern.matches(packageName)
