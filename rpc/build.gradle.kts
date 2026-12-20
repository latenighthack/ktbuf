import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.SourceSetContainer
import java.util.concurrent.TimeUnit

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    id("com.vanniktech.maven.publish.base")
}

abstract class TransportPeerService : BuildService<TransportPeerService.Parameters>, AutoCloseable {
    interface Parameters : BuildServiceParameters { val script: RegularFileProperty; val args: ListProperty<String> }
    private var process: Process? = null
    private var address: String? = null
    @Synchronized fun url(): String {
        if (address == null) {
            val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
            val child = ProcessBuilder(listOf(python, "-u", parameters.script.get().asFile.absolutePath) + parameters.args.get()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            process = child
            address = checkNotNull(child.inputStream.bufferedReader().readLine()) { "Transport fixture failed to start" }
        }
        return checkNotNull(address)
    }
    override fun close() {
        process?.let { it.destroy(); if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly() }
    }
}
// Real ktbuf Ktor server (generated Conformance service via serveAll) that requires the
// ktbuf.stream.v1 subprotocol; launched from :server's test classpath.
evaluationDependsOn(":server")
val strictServerClasspath: FileCollection = project(":server").the<SourceSetContainer>()["test"].runtimeClasspath

abstract class StrictServerService : BuildService<StrictServerService.Parameters>, AutoCloseable {
    interface Parameters : BuildServiceParameters { val classpath: ConfigurableFileCollection; val javaHome: Property<String> }
    private var process: Process? = null
    private var address: String? = null
    @Synchronized fun url(): String {
        if (address == null) {
            val java = File(parameters.javaHome.get(), "bin/java").absolutePath
            val child = ProcessBuilder(java, "-cp", parameters.classpath.asPath, "StrictFixtureServerKt", "--strict").redirectError(ProcessBuilder.Redirect.INHERIT).start()
            process = child
            address = checkNotNull(child.inputStream.bufferedReader().readLine()) { "Strict ktbuf server failed to start" }
        }
        return checkNotNull(address)
    }
    override fun close() {
        process?.let { it.destroy(); if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly() }
    }
}
val strictServer = gradle.sharedServices.registerIfAbsent("ktbufStrictServer", StrictServerService::class) {
    parameters.classpath.from(strictServerClasspath)
    parameters.javaHome.set(System.getProperty("java.home"))
}
val peerScript = layout.projectDirectory.file("src/testFixtures/transport_peer.py")
val transportPeer = gradle.sharedServices.registerIfAbsent("ktbufTransportPeer", TransportPeerService::class) {
    parameters.script.set(peerScript)
}
// HTTPS/WSS peers for the desktop native targets: the trusted one is signed by a throwaway CA that the CI step (or
// scripts/run-desktop-native-tests.sh) installs into the system trust store; the untrusted one is self-signed.
val testTlsDir = layout.buildDirectory.dir("test-tls")
val generateTestTls by tasks.registering(Exec::class) {
    val script = rootProject.layout.projectDirectory.file("scripts/gen-test-tls.sh")
    inputs.file(script)
    outputs.dir(testTlsDir)
    doFirst { testTlsDir.get().asFile.deleteRecursively() }
    // On Windows a bare "bash" resolves to System32's WSL launcher; use Git for Windows' bash (override with KTBUF_BASH).
    val bash = System.getenv("KTBUF_BASH")
        ?: listOf("C:\\Program Files\\Git\\bin\\bash.exe", "C:\\Program Files\\Git\\usr\\bin\\bash.exe")
            .firstOrNull { System.getProperty("os.name").startsWith("Windows") && File(it).exists() }
        ?: "bash"
    commandLine(bash, script.asFile.absolutePath.replace('\\', '/'), testTlsDir.get().asFile.absolutePath.replace('\\', '/'))
}
val tlsPeer = gradle.sharedServices.registerIfAbsent("ktbufTlsPeer", TransportPeerService::class) {
    parameters.script.set(peerScript)
    parameters.args.set(listOf("--tls", testTlsDir.get().file("server.pem").asFile.absolutePath, testTlsDir.get().file("server.key").asFile.absolutePath))
}
val untrustedTlsPeer = gradle.sharedServices.registerIfAbsent("ktbufUntrustedTlsPeer", TransportPeerService::class) {
    parameters.script.set(peerScript)
    parameters.args.set(listOf("--tls", testTlsDir.get().file("untrusted.pem").asFile.absolutePath, testTlsDir.get().file("untrusted.key").asFile.absolutePath))
}
fun Task.recordPeerUrl(url: String) {
    rootProject.layout.buildDirectory.file("transport-peer-url.txt").get().asFile.apply { parentFile.mkdirs(); writeText(url) }
}
// The shared commonTest peer suites (src/commonTest/.../peer) run on every test task, so every test task gets the peer.
tasks.withType<Test>().configureEach {
    usesService(transportPeer)
    inputs.file(peerScript)
    outputs.upToDateWhen { false }
    doFirst { environment("KTBUF_PEER_URL", transportPeer.get().url()) }
}
tasks.withType<KotlinJsTest>().configureEach {
    usesService(transportPeer)
    usesService(strictServer)
    inputs.file(peerScript)
    inputs.files(strictServerClasspath)
    outputs.upToDateWhen { false }
    doFirst {
        val url = transportPeer.get().url()
        environment("KTBUF_PEER_URL", url)
        val serverUrl = strictServer.get().url()
        environment("KTBUF_SERVER_URL", serverUrl)
        rootProject.layout.buildDirectory.file("strict-server-url.txt").get().asFile.apply { parentFile.mkdirs(); writeText(serverUrl) }
        recordPeerUrl(url)
    }
}
// Kotlin/JS reads browser results from Karma's TeamCity output. If that parser fails (one multi-MiB assertion message was
// enough) it drops every later result and the task still succeeds. karma.config.d/summary.js writes Karma's own counts;
// fail unless they match what Gradle recorded and nothing failed.
tasks.withType<KotlinJsTest>().matching { it.name == "jsBrowserTest" }.configureEach {
    val summaryFile = rootProject.layout.buildDirectory.file("rpc-karma-summary.json")
    val resultsDir = reports.junitXml.outputLocation
    doFirst { summaryFile.get().asFile.delete() }
    doLast {
        val file = summaryFile.get().asFile
        check(file.isFile) { "Karma wrote no result summary ($file): the browser run did not complete" }
        @Suppress("UNCHECKED_CAST")
        val summary = groovy.json.JsonSlurper().parse(file) as Map<String, Any?>
        fun count(key: String) = (summary[key] as Number).toInt()
        val karmaTotal = count("success") + count("failed") + count("skipped")
        val recorded = resultsDir.get().asFile.listFiles { f -> f.name.endsWith(".xml") }.orEmpty()
            .sumOf { Regex("<testcase\\b").findAll(it.readText()).count() }
        check(count("failed") == 0 && summary["error"] != true && summary["disconnected"] != true) { "Karma reported a failed browser run: $summary" }
        check(karmaTotal > 0 && recorded == karmaTotal) { "Karma ran $karmaTotal browser tests but Gradle recorded $recorded: results were lost ($summary)" }
    }
}
tasks.withType<KotlinNativeTest>().configureEach {
    usesService(transportPeer)
    inputs.file(peerScript)
    outputs.upToDateWhen { false }
    val desktop = name.startsWith("linux") || name.startsWith("mingw")
    if (desktop) {
        dependsOn(generateTestTls)
        usesService(tlsPeer)
        usesService(untrustedTlsPeer)
    }
    doFirst {
        val url = transportPeer.get().url()
        environment("KTBUF_PEER_URL", url)
        // `xcrun simctl spawn` forwards only SIMCTL_CHILD_-prefixed variables to the simulated process.
        environment("SIMCTL_CHILD_KTBUF_PEER_URL", url)
        if (desktop) {
            environment("KTBUF_TLS_PEER_URL", tlsPeer.get().url())
            environment("KTBUF_TLS_UNTRUSTED_PEER_URL", untrustedTlsPeer.get().url())
        }
        recordPeerUrl(url)
    }
}

kotlin {
    jvm {
    }
    js {
        browser { testTask { useKarma { useChromeHeadless() } } }
        nodejs { testTask { useMocha { timeout = "10s" } } }
    }
    androidTarget {
        publishLibraryVariants("release")
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    macosX64()
    macosArm64()
    // The Linux targets declare just the four OpenSSL prototypes used to prime OpenSSL (see DesktopEngine.linux.kt) so
    // they link against the OpenSSL statically built into Ktor's Curl klib (no system headers or libraries involved).
    linuxX64 { compilations["main"].cinterops.create("ktbufopenssl") { defFile(project.file("src/nativeInterop/cinterop/ktbufopenssl.def")) } }
    linuxArm64 { compilations["main"].cinterops.create("ktbufopenssl") { defFile(project.file("src/nativeInterop/cinterop/ktbufopenssl.def")) } }
    mingwX64()

    // desktopNative: Linux + Windows native targets share one source set (Ktor-based transports later).
    @OptIn(ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("desktopNative") {
                group("linux") { withLinux() }
                group("mingw") { withMingw() }
            }
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                //put your multiplatform dependencies here
                implementation(libs.kotlinx.coroutines.core)
                implementation(project(":library"))
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }

        val jvmMain by getting {
            dependencies {
                // Patched 4.x preserves the declared Android compile-SDK floor.
                api(libs.okhttp3.okhttp)
                api(libs.okio)
            }
        }

        val desktopNativeMain by getting {
            dependencies {
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.websockets)
            }
        }
        val linuxMain by getting {
            dependencies { implementation(libs.ktor.client.curl) }
        }
        val mingwMain by getting {
            dependencies { implementation(libs.ktor.client.winhttp) }
        }

        val desktopNativeTest by getting {
            dependencies {
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.websockets)
            }
        }

        val jsTest by getting {
            dependencies {
                implementation(project(":conformance"))
            }
        }

        val jsMain by getting {
            dependencies {
                implementation(npm("ws", "8.22.0"))
            }
        }

        val androidUnitTest by getting {
            kotlin.srcDir("src/jvmTest/kotlin")
        }

        val androidMain by getting {
            dependencies {
                implementation(libs.okhttp3.okhttp)
                implementation(libs.okio)
            }
        }
    }
}

android {
    namespace = "com.latenighthack.ktbuf"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }
}

mavenPublishing {
    coordinates("com.latenighthack.ktbuf", "ktbuf-rpc", version.toString())

    pom {
        name.set("KtBuf")
        description.set("A native Kotlin implementation of protocol buffers")
        inceptionYear.set("2024")
        url.set("https://github.com/latenighthack/ktbuf/")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("mproberts")
                name.set("Mike Roberts")
                url.set("https://github.com/mproberts/")
            }
        }
        scm {
            url.set("https://github.com/latenighthack/ktbuf/")
            connection.set("scm:git:git://github.com/latenighthack/ktbuf.git")
            developerConnection.set("scm:git:ssh://git@github.com/latenighthack/ktbuf.git")
        }
    }
}
