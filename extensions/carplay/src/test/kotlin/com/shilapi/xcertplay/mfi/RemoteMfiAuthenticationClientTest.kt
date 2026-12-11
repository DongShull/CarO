package com.shilapi.xcertplay.mfi

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemoteMfiAuthenticationClientTest {
    @Test fun rejectsPublicIpv6LiteralsBothBracketedAndUnbracketed() {
        val publicIpv6Hosts = listOf(
            "2606:4700:4700::1111",
            "[2606:4700:4700::1111]",
            "2001:4860:4860::8888",
            "[2001:4860:4860::8888]",
            "2001:db8::abcd",
            "2606:4700:4700::ABCD",
            "::",
            "[::]",
            "ff02::1",
            "::ffff:8.8.8.8",
            "[::ffff:8.8.8.8]",
            "::ffff:0808:0808",
            "64:ff9b::8.8.8.8",
        )
        for (host in publicIpv6Hosts) {
            assertFalse("public IPv6 host '$host' must be rejected", RemoteMfiAuthenticationClient.isPrivateNetworkHost(host))
        }

        // Plaintext HTTP constructor must reject public IPv6 URLs.
        for (url in listOf(
            "http://[2606:4700:4700::1111]/",
            "http://[2606:4700:4700::1111]:8080/",
            "http://[2001:4860:4860::8888]/",
            "http://[::ffff:8.8.8.8]/",
        )) {
            try {
                RemoteMfiAuthenticationClient(url, token = "secret-bearer")
                fail("expected IllegalArgumentException for plaintext public IPv6 URL $url")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }

        // HTTPS remains allowed for public IPv6 URLs.
        RemoteMfiAuthenticationClient("https://[2606:4700:4700::1111]/", token = "secret-bearer")
    }

    @Test fun acceptsPrivateIpv6LiteralsBothBracketedAndUnbracketed() {
        val privateIpv6Hosts = listOf(
            "::1",
            "[::1]",
            "fc00::1",
            "[fc00::1]",
            "fd12:3456:789a::1",
            "FD00::1",
            "fe80::1",
            "[fe80::1]",
            "fe80::1%wlan0",
            "[fe80::1%25wlan0]",
            "::ffff:192.168.1.10",
            "[::ffff:192.168.1.10]",
            "::ffff:100.64.1.1",
            "::ffff:c0a8:0101",
        )
        for (host in privateIpv6Hosts) {
            assertTrue("private IPv6 host '$host' should be accepted", RemoteMfiAuthenticationClient.isPrivateNetworkHost(host))
        }

        RemoteMfiAuthenticationClient("http://[::1]:8080/", token = "local-token")
        RemoteMfiAuthenticationClient("http://[fd00::1]:8080/", token = "local-token")
        RemoteMfiAuthenticationClient("http://[fe80::1%25wlan0]:8080/", token = "local-token")
    }

    @Test fun rejectsMalformedColonAndBracketHostsWithoutSingleLabelBypass() {
        val invalidHosts = listOf(
            null,
            "",
            "foo:bar",
            "foo:bar.local",
            "a:b",
            "1::2::3",
            ":::1",
            "1:2:3:4:5:6:7::8",
            "1:2:3:4:5:6:7:8:9",
            "fe80::1%",
            "[192.168.1.1]",
            "[::1",
            "::1]",
            "::ffff:010.0.0.1",
            "999.999.999.999",
            "010.0.0.1",
            "0x08080808",
            "134744072",
            "8.8.8.8",
            "172.32.0.1",
            "100.128.0.1",
            "example.com",
        )
        for (host in invalidHosts) {
            assertFalse("host '$host' must be rejected", RemoteMfiAuthenticationClient.isPrivateNetworkHost(host))
        }
    }

    @Test fun preservesValidPrivateIpv4AndLocalHostRules() {
        val validHosts = listOf(
            "127.0.0.1",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.1.1",
            "100.64.0.1",
            "localhost",
            "LOCALHOST",
            "mfi-server",
            "mfi.local",
        )
        for (host in validHosts) {
            assertTrue("host '$host' should be accepted", RemoteMfiAuthenticationClient.isPrivateNetworkHost(host))
        }
    }
}
