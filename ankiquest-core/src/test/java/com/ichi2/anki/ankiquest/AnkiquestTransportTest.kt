// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.ankiquest.core.BuildConfig
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Route
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnkiquestTransportTest {
    @Test
    fun `stores allow HTTPS and numeric loopback only`() {
        for (host in listOf("127.0.0.1", "127.1.2.3", "[::1]")) {
            assertTrue(AnkiquestHosts.secure("http://$host".toHttpUrl(), storeBuild = true))
        }
        for (host in listOf("10.0.2.2", "172.16.0.1", "192.168.1.1", "localhost", "box.local", "[fd00::1]")) {
            val url = "http://$host".toHttpUrl()
            assertFalse(AnkiquestHosts.secure(url, storeBuild = true))
            assertTrue(AnkiquestHosts.secure(url, storeBuild = false))
            assertEquals(BuildConfig.STORE_TRANSPORT, AnkiquestHosts.insecure(url.toString()))
            assertTrue(AnkiquestHosts.secure("https://$host".toHttpUrl(), storeBuild = true))
        }
        for (host in listOf("127.0.0.1.example.org", "127.0.0.1.", "127.00.0.1", "0.0.0.0", "example.org", "[::]")) {
            assertFalse(AnkiquestHosts.secure("http://$host".toHttpUrl(), storeBuild = true))
        }
    }

    @Test
    fun `cleartext needs a direct connection to this device`() {
        val device = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), PORT)
        val network = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)), PORT)
        val unresolved = InetSocketAddress.createUnresolved("localhost", PORT)

        assertTrue(AnkiquestHosts.staysOnDevice(Route(mockk(), Proxy.NO_PROXY, device)))
        assertFalse(AnkiquestHosts.staysOnDevice(Route(mockk(), Proxy.NO_PROXY, network)))
        assertFalse(AnkiquestHosts.staysOnDevice(Route(mockk(), Proxy.NO_PROXY, unresolved)))
        assertFalse(AnkiquestHosts.staysOnDevice(null))

        // A proxy on this device can still forward the request elsewhere.
        for (type in listOf(Proxy.Type.HTTP, Proxy.Type.SOCKS)) {
            assertFalse(AnkiquestHosts.staysOnDevice(Route(mockk(), Proxy(type, device), device)))
        }
    }

    private companion object {
        const val PORT = 8080
    }
}
