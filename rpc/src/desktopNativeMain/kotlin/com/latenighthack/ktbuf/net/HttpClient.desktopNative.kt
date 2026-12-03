package com.latenighthack.ktbuf.net

/**
 * Every [PlatformHttpClient] shares one process-wide Ktor client (like the JVM's single OkHttp client), held by this
 * [UnaryTransport] (on Linux a recycling [UnaryKtorClient]). When a call is cancelled or times out, that engine is retired: new calls (from any
 * PlatformHttpClient) get a fresh engine, and the retired one is closed, aborting the stale transfer, once its other
 * in-flight calls have finished. There is no public close, so the current engine lives for the rest of the process.
 */
internal object SharedPlatformHttpEngine {
    val client: UnaryTransport = newUnaryTransport()
}

actual class PlatformHttpClient: HttpClient {
    actual override suspend fun httpCall(url: String, method: String, request: ByteArray, headers: Map<String, String>): ByteArray =
        SharedPlatformHttpEngine.client.call(url, method, request, headers).data
}
