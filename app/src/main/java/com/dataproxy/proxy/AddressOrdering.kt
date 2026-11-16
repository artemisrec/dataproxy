package com.dataproxy.proxy

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Pick and order the addresses [Socks5Connection] tries for one destination.
 *
 * IPv6 addresses are dropped when the link cannot carry them. With
 * [preferIpv6] on and an IPv6-capable link they go first, each family keeping
 * its resolved order; IPv4 stays in the list as the fallback. With it off the
 * resolved order is untouched.
 */
internal fun orderCandidates(
    candidates: List<InetAddress>,
    linkHasIpv6: Boolean,
    preferIpv6: Boolean,
): List<InetAddress> {
    if (!linkHasIpv6) return candidates.filter { it !is Inet6Address }
    if (!preferIpv6) return candidates
    val (v6, v4) = candidates.partition { it is Inet6Address }
    return v6 + v4
}
