package com.dataproxy.proxy

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class AddressOrderingTest {
    private val v4a = InetAddress.getByName("192.0.2.1")
    private val v4b = InetAddress.getByName("192.0.2.2")
    private val v6a = InetAddress.getByName("2001:db8::1")
    private val v6b = InetAddress.getByName("2001:db8::2")
    private val mixed = listOf(v4a, v4b, v6a, v6b)

    @Test
    fun `off with IPv6 link keeps resolved order`() {
        assertEquals(mixed, orderCandidates(mixed, linkHasIpv6 = true, preferIpv6 = false))
    }

    @Test
    fun `on with IPv6 link puts IPv6 first and keeps IPv4 as fallback`() {
        assertEquals(
            listOf(v6a, v6b, v4a, v4b),
            orderCandidates(mixed, linkHasIpv6 = true, preferIpv6 = true),
        )
    }

    @Test
    fun `off without IPv6 link drops IPv6`() {
        assertEquals(listOf(v4a, v4b), orderCandidates(mixed, linkHasIpv6 = false, preferIpv6 = false))
    }

    @Test
    fun `on without IPv6 link still drops IPv6`() {
        assertEquals(listOf(v4a, v4b), orderCandidates(mixed, linkHasIpv6 = false, preferIpv6 = true))
    }

    @Test
    fun `IPv6 only host without IPv6 link is empty`() {
        assertEquals(emptyList<InetAddress>(), orderCandidates(listOf(v6a), false, true))
    }

    @Test
    fun `IPv4 only host is unchanged when on`() {
        assertEquals(listOf(v4a, v4b), orderCandidates(listOf(v4a, v4b), true, true))
    }
}
