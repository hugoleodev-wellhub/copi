package com.copi.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EndpointTest {
    private fun valid(host: String, port: Int) = EndpointResult.Valid(Endpoint(host, port))

    private fun invalid(error: EndpointError) = EndpointResult.Invalid(error)

    @Test
    fun `accepts every supported form`() {
        val cases = listOf(
            "100.64.0.1" to valid("100.64.0.1", 9527),
            "100.64.0.1:9527" to valid("100.64.0.1", 9527),
            "100.64.0.1:1" to valid("100.64.0.1", 1),
            "100.64.0.1:65535" to valid("100.64.0.1", 65535),
            "my-pc" to valid("my-pc", 9527),
            "my-pc:8080" to valid("my-pc", 8080),
            "my-pc.tail1234.ts.net" to valid("my-pc.tail1234.ts.net", 9527),
            "My_PC.Example.COM:80" to valid("My_PC.Example.COM", 80),
            "10.0.2.2:19527" to valid("10.0.2.2", 19527),
            "[::1]" to valid("::1", 9527),
            "[::1]:9000" to valid("::1", 9000),
            "[fd7a:115c:a1e0::1]:9527" to valid("fd7a:115c:a1e0::1", 9527),
            "[fd7a:115c:a1e0:ab12:4843:cd96:6251:1234]" to valid("fd7a:115c:a1e0:ab12:4843:cd96:6251:1234", 9527),
            "[::ffff:192.168.1.1]:81" to valid("::ffff:192.168.1.1", 81),
            "[::]:5" to valid("::", 5),
            "  100.64.0.1:9527 \n" to valid("100.64.0.1", 9527),
            "host:0080" to valid("host", 80),
        )
        for ((input, expected) in cases) assertEquals(expected, Endpoint.parse(input), "input: $input")
    }

    @Test
    fun `rejects empty and whitespace`() {
        assertEquals(invalid(EndpointError.EMPTY), Endpoint.parse(""))
        assertEquals(invalid(EndpointError.EMPTY), Endpoint.parse("   \t"))
        assertEquals(invalid(EndpointError.CONTAINS_WHITESPACE), Endpoint.parse("my pc"))
        assertEquals(invalid(EndpointError.CONTAINS_WHITESPACE), Endpoint.parse("host: 9527"))
        assertEquals(invalid(EndpointError.CONTAINS_WHITESPACE), Endpoint.parse("host :9527"))
    }

    @Test
    fun `rejects a missing host`() {
        assertEquals(invalid(EndpointError.MISSING_HOST), Endpoint.parse(":9527"))
        assertEquals(invalid(EndpointError.MISSING_HOST), Endpoint.parse("[]:9527"))
    }

    @Test
    fun `rejects bad ports`() {
        val outOfRange = listOf("host:0", "host:65536", "host:99999", "host:100000", "host:4294967296", "host:99999999999999999999", "[::1]:0", "host:000")
        for (input in outOfRange) assertEquals(invalid(EndpointError.PORT_OUT_OF_RANGE), Endpoint.parse(input), input)
        val garbage = listOf("host:", "host:abc", "host:-1", "host:+80", "host:80a", "host:8.0", "[::1]:", "[::1]:x")
        for (input in garbage) assertEquals(invalid(EndpointError.INVALID_PORT), Endpoint.parse(input), input)
    }

    @Test
    fun `rejects garbage hosts`() {
        val garbage = listOf(
            "http://host:80", "host/path", "user@host", "ho!st", "-host", "host-", "a..b", ".host", "host.",            "256.1.1.1", "1.2.3", "1.2.3.4.5", "1234", "1.2.3.4.", "[::1", "[::1]x", "[::1]]", "[fd7a::zz]", "[1:2:3]",
            "[1:2:3:4:5:6:7:8:9]", "[1::2::3]", "[:::1]", "[::1%eth0]", "[1.2.3.4]", "[12345::1]", "[::1.2.3.256]",
            "a".repeat(64), "${"a".repeat(60)}.${"b".repeat(60)}.${"c".repeat(60)}.${"d".repeat(60)}.${"e".repeat(60)}",
        )
        for (input in garbage) assertEquals(invalid(EndpointError.INVALID_HOST), Endpoint.parse(input), input)
    }

    @Test
    fun `bare IPv6 needs brackets`() {
        for (input in listOf("::1", "fd7a:115c:a1e0::1", "fd7a::1:9527", "1:2:3:4:5:6:7:8")) {
            assertEquals(invalid(EndpointError.IPV6_NEEDS_BRACKETS), Endpoint.parse(input), input)
        }
    }

    @Test
    fun `display re-adds the brackets for IPv6 only`() {
        assertEquals("100.64.0.1:9527", Endpoint("100.64.0.1", 9527).display)
        assertEquals("my-pc:80", Endpoint("my-pc", 80).display)
        assertEquals("[fd7a::1]:9527", Endpoint("fd7a::1", 9527).display)
    }

    @Test
    fun `display output parses back to the same endpoint`() {
        for (endpoint in listOf(Endpoint("100.64.0.1", 1), Endpoint("a.b.c", 65535), Endpoint("::1", 5))) {
            assertEquals(EndpointResult.Valid(endpoint), Endpoint.parse(endpoint.display))
        }
    }

    @Test
    fun `the default port is the servers`() {
        assertEquals(9527, Endpoint.DEFAULT_PORT)
        assertTrue(Endpoint.parse("host") is EndpointResult.Valid)
        assertFalse(Endpoint.parse("") is EndpointResult.Valid)
    }
}
