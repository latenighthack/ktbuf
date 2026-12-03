package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.rpcHeader
import kotlin.test.*
class ResponseHeaderRegressionTests {
    @Test fun rawHeaderParsingUsesTheFirstColonAndCanonicalRepeatedKeys() {
        val values = parseResponseHeaders("X-Test: a:b:c\r\n x-test: second \r\nX-Empty: \r\n\r\ninvalid\r\n")
        assertEquals(mapOf("x-test" to "a:b:c, second", "x-empty" to ""), values)
        assertEquals("a:b:c, second", values.rpcHeader("X-TEST"))
    }
}
