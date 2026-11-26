package com.latenighthack.ktbuf.proto

import com.latenighthack.ktbuf.wkt.RpcStatus
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** gRPC's binary metadata header carrying a serialized google.rpc.Status (base64, no padding). */
const val RPC_STATUS_DETAILS_HEADER = "grpc-status-details-bin"

/**
 * Extra WebSocket subprotocol token a client offers (after [com.latenighthack.ktbuf.net.RPC_STREAM_PROTOCOL]) to say
 * it understands the status text marker. The server never selects it.
 */
const val RPC_STATUS_DETAILS_PROTOCOL = "ktbuf.status-details.v1"

/** Prefix of the single server text frame that precedes an error close frame. */
const val RPC_STATUS_MARKER_PREFIX = "ktbuf.status:"

/** Longest accepted `grpc-status-details-bin` value, in characters of the encoded (base64) header. */
const val MAX_STATUS_DETAILS_HEADER_BYTES = 8 * 1024

/** Longest accepted marker text frame, in bytes, including the prefix. */
const val MAX_STATUS_MARKER_BYTES = 16 * 1024

/**
 * Codec for google.rpc.Status carried beside an error code. Every decoder is lenient: absent, oversized,
 * malformed or code-mismatched input yields null (the call then degrades to the code and message only).
 *
 * Both the header and the marker use standard-alphabet base64 (RFC 4648 section 4). Encoders omit padding, as
 * gRPC does; decoders accept padded or unpadded input.
 */
@OptIn(ExperimentalEncodingApi::class)
object RpcStatusDetails {
    private val encoder = Base64.Default.withPadding(Base64.PaddingOption.ABSENT)
    private val decoder = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    /** The header value for [status], or null when it exceeds [MAX_STATUS_DETAILS_HEADER_BYTES]. */
    fun encodeHeader(status: RpcStatus): String? =
        encoder.encode(status.encode()).takeIf { it.length <= MAX_STATUS_DETAILS_HEADER_BYTES }

    fun decodeHeader(value: String?, expectedCode: Codes): RpcStatus? {
        if (value == null) return null
        return decodeBase64(value.trim(), MAX_STATUS_DETAILS_HEADER_BYTES, expectedCode)
    }

    /** The text frame for [status] (prefix plus base64), or null when it exceeds [MAX_STATUS_MARKER_BYTES]. */
    fun encodeMarker(status: RpcStatus): String? =
        (RPC_STATUS_MARKER_PREFIX + encoder.encode(status.encode())).takeIf { it.length <= MAX_STATUS_MARKER_BYTES }

    fun isMarker(text: String): Boolean = text.startsWith(RPC_STATUS_MARKER_PREFIX)

    fun decodeMarker(text: String?, expectedCode: Codes): RpcStatus? {
        if (text == null || !text.startsWith(RPC_STATUS_MARKER_PREFIX)) return null
        if (text.length > MAX_STATUS_MARKER_BYTES) return null
        return decodeBase64(text.substring(RPC_STATUS_MARKER_PREFIX.length), MAX_STATUS_MARKER_BYTES, expectedCode)
    }

    private fun decodeBase64(encoded: String, bound: Int, expectedCode: Codes): RpcStatus? {
        if (encoded.isEmpty() || encoded.length > bound) return null
        return try {
            RpcStatus.decode(decoder.decode(encoded)).takeIf { it.code == expectedCode.value }
        } catch (_: Exception) {
            null
        }
    }
}
