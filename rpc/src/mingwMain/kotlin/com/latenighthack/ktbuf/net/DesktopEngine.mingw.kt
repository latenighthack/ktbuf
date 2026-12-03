package com.latenighthack.ktbuf.net

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.winhttp.WinHttp

internal actual fun desktopEngine(): HttpClientEngineFactory<*> = WinHttp
