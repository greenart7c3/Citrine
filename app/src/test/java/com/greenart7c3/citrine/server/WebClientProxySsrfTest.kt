package com.greenart7c3.citrine.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebClientProxySsrfTest {
    @Test
    fun rejectsAuthorityInjectionAndSchemeRelativeUris() {
        assertNull(buildSafeLoopbackProxyUrl(18080, "@127.0.0.1:9999/secret"))
        assertNull(buildSafeLoopbackProxyUrl(18080, "@evil.example/leak"))
        assertNull(buildSafeLoopbackProxyUrl(18080, "//evil.example/leak"))
        assertNull(buildSafeLoopbackProxyUrl(18080, "http://evil.example/leak"))
        assertNull(buildSafeLoopbackProxyUrl(18080, "/path\r\nInjected: 1"))
    }

    @Test
    fun buildsLoopbackUrlForValidOriginFormPaths() {
        assertEquals(
            "http://127.0.0.1:18080/",
            buildSafeLoopbackProxyUrl(18080, "/"),
        )
        assertEquals(
            "http://127.0.0.1:18080/assets/app.js?v=1&x=2",
            buildSafeLoopbackProxyUrl(18080, "/assets/app.js?v=1&x=2"),
        )
        assertEquals(
            "http://127.0.0.1:18080/index.html",
            buildSafeLoopbackProxyUrl(18080, "/index.html#section"),
        )
    }
}
