package com.igorg.scanereyes.websocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebSocketManagerUrlTest {

    @Test
    fun validIpBuildsUrlWithPort() {
        val url = WebSocketManager.buildUrl("192.168.1.10")!!
        assertEquals("192.168.1.10", url.host)
        assertEquals(WebSocketManager.PORT, url.port)
    }

    @Test
    fun hostnameIsAccepted() {
        assertEquals("scanner.local", WebSocketManager.buildUrl(" scanner.local ")!!.host)
    }

    @Test
    fun invalidInputsAreRejected() {
        listOf(
            "", "   ", "192.168.1.10:8765", "ws://192.168.1.10",
            "192.168 .1.10", "host/path", "a@b"
        ).forEach { assertNull("'$it' should be rejected", WebSocketManager.buildUrl(it)) }
    }
}
