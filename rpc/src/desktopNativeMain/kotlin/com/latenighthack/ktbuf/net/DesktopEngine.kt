package com.latenighthack.ktbuf.net

import io.ktor.client.engine.HttpClientEngineFactory

/** Per-target Ktor engine: Curl on Linux, WinHttp on Windows. Internal; never exposed in public API. */
internal expect fun desktopEngine(): HttpClientEngineFactory<*>
