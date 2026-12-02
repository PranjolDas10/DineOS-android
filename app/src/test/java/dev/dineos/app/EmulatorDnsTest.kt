package dev.dineos.app

import dev.dineos.app.data.EmulatorDns
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class EmulatorDnsTest {
    private val asked = mutableListOf<String>()
    private val system = Dns { host ->
        asked += host
        listOf(InetAddress.getByAddress(host, byteArrayOf(10, 0, 2, 2)))
    }

    @Test fun `on the emulator localhost resolves to the dev machine`() {
        EmulatorDns("10.0.2.2", system).lookup("localhost")
        assertEquals(listOf("10.0.2.2"), asked)
    }

    @Test fun `other hosts resolve as usual`() {
        EmulatorDns("10.0.2.2", system).lookup("example.com")
        assertEquals(listOf("example.com"), asked)
    }

    @Test fun `with a real API host localhost is left alone (adb reverse, release)`() {
        EmulatorDns("api.example.com", system).lookup("localhost")
        assertEquals(listOf("localhost"), asked)
    }
}
