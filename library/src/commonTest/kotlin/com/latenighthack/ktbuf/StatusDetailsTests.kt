package com.latenighthack.ktbuf

import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.proto.*
import com.latenighthack.ktbuf.wkt.ErrorInfo
import com.latenighthack.ktbuf.wkt.ProtoAny
import com.latenighthack.ktbuf.wkt.RpcStatus
import kotlin.test.*

class StatusDetailsTests {
    private fun golden() = RpcStatus.decode(StatusGoldens.StatusWithErrorInfo.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    @Test fun headerEncodingMatchesGoUnpaddedBase64() {
        assertEquals(StatusGoldens.StatusWithErrorInfoBase64Unpadded, RpcStatusDetails.encodeHeader(golden()))
    }

    @Test fun headerDecodingAcceptsPaddedAndUnpadded() {
        for (value in listOf(StatusGoldens.StatusWithErrorInfoBase64Unpadded, StatusGoldens.StatusWithErrorInfoBase64Padded)) {
            val status = assertNotNull(RpcStatusDetails.decodeHeader(value, Codes.FAILED_PRECONDITION))
            assertEquals("OWNER_MISMATCH", status.errorInfo()?.reason)
            assertEquals("basket.example", status.errorInfo()?.domain)
        }
    }

    @Test fun markerRoundTripsWithPrefix() {
        val marker = assertNotNull(RpcStatusDetails.encodeMarker(golden()))
        assertEquals(RPC_STATUS_MARKER_PREFIX + StatusGoldens.StatusWithErrorInfoBase64Unpadded, marker)
        assertEquals(golden(), RpcStatusDetails.decodeMarker(marker, Codes.FAILED_PRECONDITION))
        assertNull(RpcStatusDetails.decodeMarker(marker, Codes.NOT_FOUND))
        assertNull(RpcStatusDetails.decodeMarker(StatusGoldens.StatusWithErrorInfoBase64Unpadded, Codes.FAILED_PRECONDITION))
    }

    private fun bigStatus(bytes: Int) = RpcStatus(9, "x", listOf(ProtoAny("t", ByteArray(bytes) { 1 })))

    @Test fun oversizedHeaderIsNotEncodedAndIgnoredOnDecode() {
        assertNull(RpcStatusDetails.encodeHeader(bigStatus(7000)))
        assertNotNull(RpcStatusDetails.encodeHeader(bigStatus(5000)))
        val fits = RpcStatusDetails.encodeHeader(bigStatus(5000))!!
        assertNotNull(RpcStatusDetails.decodeHeader(fits, Codes.FAILED_PRECONDITION))
        // Valid base64 of a valid Status, but longer than the bound.
        val oversized = kotlin.io.encoding.Base64.Default.encode(bigStatus(7000).encode())
        assertTrue(oversized.length > MAX_STATUS_DETAILS_HEADER_BYTES)
        assertNull(RpcStatusDetails.decodeHeader(oversized, Codes.FAILED_PRECONDITION))
    }

    @Test fun oversizedMarkerIsNotEncodedAndIgnoredOnDecode() {
        assertNull(RpcStatusDetails.encodeMarker(bigStatus(13000)))
        assertNotNull(RpcStatusDetails.encodeMarker(bigStatus(11000)))
        val oversized = RPC_STATUS_MARKER_PREFIX + kotlin.io.encoding.Base64.Default.encode(bigStatus(13000).encode())
        assertTrue(oversized.length > MAX_STATUS_MARKER_BYTES)
        assertNull(RpcStatusDetails.decodeMarker(oversized, Codes.FAILED_PRECONDITION))
    }

    @Test fun malformedInputDegradesToNull() {
        assertNull(RpcStatusDetails.decodeHeader(null, Codes.FAILED_PRECONDITION))
        assertNull(RpcStatusDetails.decodeHeader("", Codes.FAILED_PRECONDITION))
        assertNull(RpcStatusDetails.decodeHeader("!!!not base64!!!", Codes.FAILED_PRECONDITION))
        assertNull(RpcStatusDetails.decodeHeader("/////w", Codes.FAILED_PRECONDITION), "valid base64 of garbage")
        assertNull(RpcStatusDetails.decodeHeader(StatusGoldens.StatusWithErrorInfoBase64Unpadded, Codes.NOT_FOUND), "code mismatch")
        assertNull(RpcStatusDetails.decodeMarker("ktbuf.status:!!!", Codes.FAILED_PRECONDITION))
    }

    @Test fun exceptionKeepsTheOriginalConstructorAndLenientErrorInfo() {
        val plain = RpcResponseException("p", "v", Codes.NOT_FOUND, "m")
        assertNull(plain.status)
        assertNull(plain.errorInfo)
        val bad = RpcResponseException("p", "v", Codes.NOT_FOUND, "m", null, RpcStatus(5, "m", listOf(ProtoAny("type.googleapis.com/google.rpc.ErrorInfo", byteArrayOf(-1, -1, -1)))))
        assertNull(bad.errorInfo, "a malformed ErrorInfo must not throw")
        val good = RpcResponseException("p", "v", Codes.FAILED_PRECONDITION, "m", status = golden())
        assertEquals("OWNER_MISMATCH", good.errorInfo?.reason)
    }
}
