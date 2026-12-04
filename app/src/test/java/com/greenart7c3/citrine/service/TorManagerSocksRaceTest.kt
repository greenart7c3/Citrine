package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.okhttp.HttpClientManager
import com.greenart7c3.citrine.tor.TorSocksAuthenticator
import java.net.InetSocketAddress
import java.net.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorManagerSocksRaceTest {
    @After
    fun tearDown() {
        TorSocksAuthenticator.clear()
        HttpClientManager.setDefaultProxy(null)
    }

    @Test
    fun stoppedStartDoesNotPublishDanglingSocksPort() {
        var stopCalled = false
        val published = TorManager.publishSocksIfActive(
            isActive = false,
            port = 41_234,
            username = "u",
            password = "p",
            onAborted = { stopCalled = true },
        )
        assertFalse(published)
        assertTrue(stopCalled)
        val proxy = HttpClientManager.getHttpClient(useProxy = true).proxy
        assertEquals(Proxy.Type.SOCKS, proxy?.type())
        assertEquals(1, (proxy?.address() as? InetSocketAddress)?.port)
    }

    @Test
    fun activeStartPublishesProxyPortAndCredentials() {
        val published = TorManager.publishSocksIfActive(
            isActive = true,
            port = 41_235,
            username = "u",
            password = "p",
            onAborted = {},
        )
        assertTrue(published)
        val proxy = HttpClientManager.getHttpClient(useProxy = true).proxy
        assertEquals(41_235, (proxy?.address() as? InetSocketAddress)?.port)
    }
}
