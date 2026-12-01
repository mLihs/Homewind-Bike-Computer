package io.homewind.karoo.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SystemInfoTest {
    @Test fun parsesCurrentFirmware() {
        val i = SystemInfo.parse("name=Homewind\r\nversion=2.7.0\r\nbuild_id=abc\r\ndevice_id=aabbcc4edabb8c\r\nhostname=homewind-4edabb8c\r\n")
        assertEquals("Homewind 2.7.0", i.label)
        assertEquals("homewind-4edabb8c.local", i.mdnsName)
    }

    @Test fun olderFirmwareHasNoHostname() {
        val i = SystemInfo.parse("name=Homewind\nversion=2.1.1\n")
        assertEquals("Homewind 2.1.1", i.label)
        assertNull(i.mdnsName)
    }

    @Test fun emptyBody() {
        assertEquals("Homewind", SystemInfo.parse("").label)
    }
}
