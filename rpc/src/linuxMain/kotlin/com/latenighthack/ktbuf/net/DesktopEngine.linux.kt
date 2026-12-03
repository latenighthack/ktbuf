package com.latenighthack.ktbuf.net

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.curl.Curl

internal actual fun desktopEngine(): HttpClientEngineFactory<*> = Curl
