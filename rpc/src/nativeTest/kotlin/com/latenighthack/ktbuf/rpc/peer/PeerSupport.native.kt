@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.latenighthack.ktbuf.rpc.peer

import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlin.native.Platform
import kotlin.native.OsFamily

actual fun peerUrl(): String = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
actual val platformReadsRejectedHandshakeStatus: Boolean = Platform.osFamily != OsFamily.WINDOWS
actual val platformCanSendHandshakeHeaders: Boolean = true
private val isApple = Platform.osFamily in listOf(OsFamily.MACOSX, OsFamily.IOS, OsFamily.TVOS, OsFamily.WATCHOS)
actual val platformLowercasesResponseHeaderKeys: Boolean = !isApple
actual val platformJoinsRepeatedResponseHeaders: Boolean = true
actual val platformReportsOversizedInboundAsResourceExhausted: Boolean = !isApple
actual val platformConnectsWithoutSelectedStreamProtocol: Boolean = true
actual val platformEndsHalfClosedStreamCleanly: Boolean = true
actual val platformMaxOutboundMessageBytes: Int = if (Platform.osFamily == OsFamily.LINUX) 2 * 1024 * 1024 else Int.MAX_VALUE
