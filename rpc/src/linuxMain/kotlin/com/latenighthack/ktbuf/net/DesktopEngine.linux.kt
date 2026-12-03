@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.latenighthack.ktbuf.net

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.curl.Curl
import io.ktor.client.engine.curl.CurlClientEngineConfig
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.invoke
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import platform.posix.dlsym
import platform.posix.F_OK
import platform.posix.access
import platform.posix.getenv

/**
 * The Linux engine: Ktor's Curl engine (a statically linked libcurl + OpenSSL, so no system libcurl is needed).
 *
 * TLS trust. Certificates are always verified (`sslVerify` is never touched). The static libcurl's built-in CA path is not
 * reliable: the linuxX64 build hardcodes the Debian bundle `/etc/ssl/certs/ca-certificates.crt` and the linuxArm64 build has
 * no built-in path at all, so Fedora/RHEL/openSUSE would find nothing. The engine is therefore configured with
 * [systemCaLocations]: `SSL_CERT_FILE` / `SSL_CERT_DIR` if set (what OpenSSL-based tools honour), otherwise the first
 * existing standard bundle (Debian/Ubuntu `/etc/ssl/certs/ca-certificates.crt`, Fedora/RHEL `/etc/pki/tls/certs/ca-bundle.crt`,
 * openSUSE `/etc/ssl/ca-bundle.pem`, Alpine/Arch `/etc/ssl/cert.pem`), plus the `/etc/ssl/certs` directory.
 * WebSocket (wss) handshakes go through the same engine and therefore the same trust configuration.
 *
 * OpenSSL system configuration. Upstream OpenSSL reads the distribution's `openssl.cnf` when it first initialises. Fedora/RHEL's
 * file sets `config_diagnostics = 1` and contains the Red Hat-only option `rh-allow-sha1-signatures`, which upstream OpenSSL
 * rejects ("unknown option" / "module initialization error"). The first TLS context created in the process then fails
 * (`SSL_CTX_new` returns NULL with no queued error, which libcurl reports as CURLE_OUT_OF_MEMORY) and later ones succeed, so
 * the first HTTPS/WSS connection(s) of a process can fail depending on which thread initialises OpenSSL first. See
 * [primeOpenSsl]. The process environment (OPENSSL_CONF) is never modified and the system file is still honoured where it loads.
 *
 * Proxies. Ktor's Curl engine only sets `CURLOPT_PROXY` when a proxy is configured on the client engine, and ktbuf configures
 * none, so libcurl's own environment handling applies: `https_proxy`/`HTTPS_PROXY`, `http_proxy` (lower case only),
 * `ALL_PROXY` and `no_proxy`/`NO_PROXY`. Nothing in ktbuf overrides them.
 */
internal actual fun desktopEngine(): HttpClientEngineFactory<*> = ConfiguredCurl

private object ConfiguredCurl : HttpClientEngineFactory<CurlClientEngineConfig> {
    private val ca: Pair<String?, String?> by lazy { systemCaLocations() }

    override fun create(block: CurlClientEngineConfig.() -> Unit): HttpClientEngine {
        primeOpenSsl()
        return createEngine(block)
    }

    private fun createEngine(block: CurlClientEngineConfig.() -> Unit): HttpClientEngine = Curl.create {
        caInfo = ca.first
        caPath = ca.second
        block()
    }
}

private val standardBundles = listOf(
    "/etc/ssl/certs/ca-certificates.crt",
    "/etc/pki/tls/certs/ca-bundle.crt",
    "/etc/ssl/ca-bundle.pem",
    "/etc/ssl/cert.pem",
)
private const val STANDARD_DIRECTORY = "/etc/ssl/certs"

private fun exists(path: String) = access(path, F_OK) == 0
private fun env(name: String): String? = getenv(name)?.toKString()?.takeIf { it.isNotEmpty() }

/** (caInfo, caPath) for the Curl engine; see the KDoc of [desktopEngine]. */
internal fun systemCaLocations(): Pair<String?, String?> {
    val file = env("SSL_CERT_FILE")?.takeIf(::exists)
    val directory = env("SSL_CERT_DIR")?.takeIf(::exists)
    if (file != null || directory != null) return file to directory
    return (standardBundles.firstOrNull(::exists)) to STANDARD_DIRECTORY.takeIf(::exists)
}

private val openSslPrimed: Unit by lazy { runPrimeOpenSsl() }

/**
 * Creates (and frees) one throwaway TLS context before the first engine, so that the one-off OpenSSL initialisation failure
 * described on [desktopEngine] is consumed here instead of by the first real connection. Retries while it fails (at most
 * three times); it is a no-op when the static OpenSSL's symbols are not exported from the executable.
 */
internal fun primeOpenSsl() = openSslPrimed

private fun runPrimeOpenSsl() {
    val newContext = dlsym(null, "SSL_CTX_new")?.reinterpret<CFunction<(COpaquePointer?) -> COpaquePointer?>>() ?: return
    val clientMethod = dlsym(null, "TLS_client_method")?.reinterpret<CFunction<() -> COpaquePointer?>>() ?: return
    val freeContext = dlsym(null, "SSL_CTX_free")?.reinterpret<CFunction<(COpaquePointer?) -> Unit>>() ?: return
    val clearErrors = dlsym(null, "ERR_clear_error")?.reinterpret<CFunction<() -> Unit>>() ?: return
    repeat(3) {
        val context = newContext(clientMethod())
        clearErrors()
        if (context != null) { freeContext(context); return }
    }
}
