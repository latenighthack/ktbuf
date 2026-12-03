plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

// Verification-only module (never published; absent from release.yml and from the CI task lists). It builds ktbuf's Linux
// transport into a Kotlin/Native SHARED library so scripts/check-desktop-shared-library.sh can load it from a C host that
// already loaded the system OpenSSL (the Qt situation). Build it with `:desktop-shared-check:linkReleaseSharedLinuxX64`.
kotlin {
    // The recommended setting for apps that load the system OpenSSL (Qt): hide the symbols of the statically linked OpenSSL/libcurl.
    // -PktbufSharedLinkerOpts=none builds without it, to observe what leaks otherwise.
    val sharedLibLinkerOptions = (providers.gradleProperty("ktbufSharedLinkerOpts").orNull ?: "-Wl,--exclude-libs,ALL")
        .split(' ').filter { it.isNotEmpty() && it != "none" }
    listOf(linuxX64(), linuxArm64()).forEach { target ->
        target.binaries.sharedLib {
            baseName = "ktbufcheck"
            linkerOpts(sharedLibLinkerOptions)
        }
    }
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":rpc"))
                implementation(libs.kotlinx.coroutines.core)
            }
        }
    }
}
