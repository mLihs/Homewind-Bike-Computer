package io.homewind.karoo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostAddressTest {
    @Test fun normalizes() {
        assertEquals("192.168.1.20", HostAddress.normalize(" http://192.168.1.20/ "))
        assertEquals("homewind-1a2b3c4d.local:80", HostAddress.normalize("homewind-1a2b3c4d.local:80"))
    }

    @Test fun acceptsIpAndNames() {
        assertTrue(HostAddress.isValid("192.168.178.40"))
        assertTrue(HostAddress.isValid("homewind-1a2b3c4d.local"))
        assertTrue(HostAddress.isValid("192.168.1.20:8080"))
    }

    @Test fun rejectsEverythingElse() {
        for (bad in listOf("", "192.168.1 20", "a@evil.com", "192.168.1.20/path", "192.168.1.20#x", "192.168.1.20?x=1",
            "fe80::1", "[fe80::1]", "192.168.1.20:0", "192.168.1.20:99999", "-host", "http://x", "a..b")) {
            assertFalse(bad, HostAddress.isValid(bad))
        }
    }
}
