package com.neutrino.shared.core.api

import com.neutrino.shared.core.api.ServerConnection.Safety
import org.junit.Assert.assertEquals
import org.junit.Test

/** The same addresses as `ServerConnectionTests` in neutrino_shared_ios. */
class ServerConnectionTest {
    private fun check(expected: Safety, vararg addresses: String) =
        addresses.forEach { assertEquals(it, expected, ServerConnection(NeutrinoApps.drive.normalizeServerUrl(it)).safety) }

    @Test
    fun `https and this device are secure`() = check(
        Safety.Secure, "https://www.getneutrino.app", "HTTPS://nas.local", "neutrino.example.com",
        "http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080",
    )

    @Test
    fun `plain http on the local network`() = check(
        Safety.UnencryptedNearby, "http://192.168.1.5:8080", "http://10.0.2.2:8080", "http://172.16.0.1", "http://172.31.9.9",
        "http://169.254.3.4", "http://nas", "http://nas.local", "http://neutrino.home.arpa", "http://[fd12:3456::1]:8080", "http://[fe80::1]",
    )

    @Test
    fun `plain http across the internet`() = check(
        Safety.Unencrypted, "http://example.com", "HTTP://203.0.113.7", "http://172.32.0.1", "http://192.169.0.1",
        "http://local.example.com", "http://10.example.com", "http://[2001:db8::1]", "http://fd.example.com",
    )

    @Test
    fun `Settings says when it is not secure`() {
        assertEquals("nas.local:8443", ServerConnection("https://nas.local:8443").label)
        assertEquals("Not secure: 192.168.1.5:8080", ServerConnection("http://192.168.1.5:8080").label)
    }
}
