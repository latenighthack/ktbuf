package com.latenighthack.ktbuf.net

/**
 * Each instance owns its own Ktor client, created on first use (see [UnaryKtorClient]). The common API has no close, so the engine
 * (a Curl handle and its worker thread) lives for the rest of the process unless every request on it was cancelled.
 */
actual class PlatformHttpClient: HttpClient {
    private val ktor = UnaryKtorClient()

    actual override suspend fun httpCall(url: String, method: String, request: ByteArray, headers: Map<String, String>): ByteArray =
        ktor.withClient { it.performRequest(url, method, request, headers) }.data
}
