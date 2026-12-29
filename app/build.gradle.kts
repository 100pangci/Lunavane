plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val gitCommitCount = runCatching {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
        workingDir = rootDir
    }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(0).coerceAtLeast(1)

// versionName is driven by the nearest reachable vX.Y.Z tag, while versionCode
// remains the Git commit count.
val gitVersionName = runCatching {
    providers.exec {
        commandLine(
            "git",
            "describe",
            "--tags",
            "--abbrev=0",
            "--match",
            "v[0-9]*.[0-9]*.[0-9]*",
        )
        workingDir = rootDir
    }.standardOutput.asText.get().trim()
}.getOrNull()
    ?.removePrefix("v")
    ?.takeIf { Regex("""^\d+\.\d+\.\d+$""").matches(it) }
    ?: "0.0.0"

val releaseSigningValues = listOf(
    "LUNAVANE_RELEASE_STORE_FILE",
    "LUNAVANE_RELEASE_STORE_PASSWORD",
    "LUNAVANE_RELEASE_KEY_ALIAS",
    "LUNAVANE_RELEASE_KEY_PASSWORD",
).associateWith { providers.environmentVariable(it).orNull }
val missingReleaseSigningValues = releaseSigningValues.filterValues { it.isNullOrBlank() }.keys
val releaseStoreFile = releaseSigningValues["LUNAVANE_RELEASE_STORE_FILE"]
    ?.takeIf { it.isNotBlank() }
    ?.let(rootProject::file)

android {
    namespace = "nova.lunavane"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.0.13004108"

    defaultConfig {
        applicationId = "nova.lunavane"
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 35
        versionCode = gitCommitCount
        versionName = gitVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    signingConfigs {
        if (missingReleaseSigningValues.isEmpty()) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseSigningValues.getValue("LUNAVANE_RELEASE_STORE_PASSWORD")
                keyAlias = releaseSigningValues.getValue("LUNAVANE_RELEASE_KEY_ALIAS")
                keyPassword = releaseSigningValues.getValue("LUNAVANE_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            if (missingReleaseSigningValues.isEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

val verifyReleaseSigning by tasks.registering {
    group = "verification"
    description = "Checks that a release keystore and credentials are configured."
    doLast {
        if (missingReleaseSigningValues.isNotEmpty()) {
            throw GradleException(
                "Release signing is required. Configure: ${missingReleaseSigningValues.joinToString()}. " +
                    "Keep passwords and keystore files out of source control."
            )
        }
        if (releaseStoreFile?.isFile != true) {
            throw GradleException("Release keystore file does not exist: $releaseStoreFile")
        }
    }
}

tasks.configureEach {
    if (name in setOf("assembleRelease", "packageRelease", "bundleRelease", "signReleaseBundle")) {
        dependsOn(verifyReleaseSigning)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
