package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import kotlin.test.*

/** Desktop-only streaming internals; the shared streaming behaviour is in commonTest/peer. */
class DesktopStreamingTransportTests {
    @Test fun sanitizedMessagesDropTheTicketInEveryForm() {
        val target = StreamTarget("ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd", "ws://h/p?id=1")
        val messages = listOf(
            "failed ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd",
            "bad query value a%2Fb%20c%2Bd",
            "decoded a/b c+d",
            "reencoded a%2Fb+c%2Bd and a/b%20c+d",
        )
        for (message in messages) {
            val cleaned = sanitized(RuntimeException(message), target).message.orEmpty()
            for (leak in listOf("a%2Fb", "a/b", "ktbuf-ticket")) assertFalse(leak in cleaned, "$leak in '$cleaned'")
        }
        assertTrue("ws://h/p?id=1" in sanitized(RuntimeException("failed ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd"), target).message.orEmpty())
    }
}
