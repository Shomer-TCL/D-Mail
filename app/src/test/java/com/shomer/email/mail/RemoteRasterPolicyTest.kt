package com.shomer.email.mail

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class RemoteRasterPolicyTest {
    @Test fun onlyCanonicalPublicHttpsHostnamesOnPort443PassUrlPolicy() {
        assertNotNull(HttpFetcher.target("https://example.com/photos/family.png"))
        assertNull(HttpFetcher.target("http://example.com/photos/family.png"))
        assertNull(HttpFetcher.target("https://example.com:8443/photos/family.png"))
        assertNull(HttpFetcher.target("https://printer.local/photo"))
        assertNull(HttpFetcher.target("https://127.0.0.1/photo"))
        assertNull(HttpFetcher.target("https://[::1]/photo"))
    }

    @Test fun publicDnsAddressesAreAllowedAndLocalOrSpecialRangesAreNot() {
        for (ip in listOf("8.8.8.8", "2606:4700:4700::1111"))
            assertTrue(ip, HttpFetcher.publicAddress(InetAddress.getByName(ip)))
        for (ip in listOf("127.0.0.1", "10.1.2.3", "100.64.10.12", "169.254.10.20", "192.168.1.1",
            "198.18.0.1", "203.0.113.1", "::1", "fd12::7", "fe80::1", "2001:db8::1"))
            assertFalse(ip, HttpFetcher.publicAddress(InetAddress.getByName(ip)))
    }
}
