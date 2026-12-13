package com.worxbend.zephyr.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ProxyConfigurationServiceTest {
    @Test
    fun validatesProxyCoordinatesWithoutAcceptingEmbeddedCredentials() {
        assertEquals(null, ProxyConfiguration(true, "proxy.example.com", 8443, "alex").validationError())
        assertEquals(
            "Enter a hostname without a scheme, path, or credentials.",
            ProxyConfiguration(true, "https://proxy.example.com", 8443).validationError(),
        )
        assertEquals(
            "Proxy port must be between 1 and 65535.",
            ProxyConfiguration(true, "proxy.example.com", 0).validationError(),
        )
    }

    @Test
    fun rejectsAuthorityDelimitersLeadingOrTrailingHyphensAndDelControlCharacter() {
        val invalidHosts =
            listOf(
                "proxy.example.com?query=1",
                "proxy.example.com#fragment",
                "proxy\\example.com",
                "proxy%2f.example.com",
                "proxy\"quote.example.com",
                "proxy'quote.example.com",
                "-proxy.example.com",
                "proxy.example.com-",
                "proxy\u007F.example.com",
            )
        invalidHosts.forEach { host ->
            assertNotNull(
                ProxyConfiguration(true, host, 8080, "alex").validationError(),
                "Expected host '$host' to be rejected",
            )
        }
        assertNotNull(
            ProxyConfiguration(true, "proxy.example.com", 8080, "alex\u007F").validationError(),
            "Expected username containing DEL (0x7F) to be rejected",
        )
        assertEquals(null, ProxyConfiguration(true, "my-proxy.example.com", 8080, "alex").validationError())
    }

    @Test
    fun enforcesDnsIpv4HostAllowlistAndRejectsC1ControlCharacters() {
        val invalidHosts =
            listOf(
                ".proxy.example.com",
                "proxy.example.com.",
                "proxy..example.com",
                "proxy_1.example.com",
                "proxy;id",
                "proxy\u0080.example.com",
                "proxy\u0085.example.com",
                "proxy\u009F.example.com",
            )
        invalidHosts.forEach { host ->
            assertNotNull(
                ProxyConfiguration(true, host, 8080, "alex").validationError(),
                "Expected host '$host' to be rejected",
            )
        }
        listOf("alex\u0080", "alex\u0085", "alex\u009F").forEach { username ->
            assertNotNull(
                ProxyConfiguration(true, "proxy.example.com", 8080, username).validationError(),
                "Expected username with C1 control char to be rejected",
            )
        }
        assertEquals(null, ProxyConfiguration(true, "127.0.0.1", 8080, "alex").validationError())
        assertEquals(null, ProxyConfiguration(false, "", 8080, "").validationError())
    }
}
