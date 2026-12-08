// Written from the OpenBikeControl specification (MIT) and Homewind captures; contains no third-party implementation code.
package io.homewind.karoo.shift

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObcFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** App info as MyWhoosh 5.7.0 sends it: `mywhoosh`, `5.7.0`, buttons 01 02 03 10–19 40. */
    private val myWhooshButtons = listOf(0x01, 0x02, 0x03) + (0x10..0x19).toList() + 0x40
    private val myWhoosh: ByteArray = appInfo("mywhoosh", "5.7.0", myWhooshButtons)

    private fun appInfo(id: String, version: String, buttons: List<Int>, formatVersion: Int = 1): ByteArray {
        val idBytes = id.toByteArray()
        val verBytes = version.toByteArray()
        return bytes(ObcFrames.TYPE_APP_INFO, formatVersion, idBytes.size) + idBytes +
            bytes(verBytes.size) + verBytes + bytes(buttons.size) + ByteArray(buttons.size) { buttons[it].toByte() }
    }

    @Test fun encodesPressReleaseStatus() {
        assertArrayEquals(bytes(0x01, 0x01, 0x01), ObcFrames.press(ShiftDir.UP))
        assertArrayEquals(bytes(0x01, 0x01, 0x00), ObcFrames.release(ShiftDir.UP))
        assertArrayEquals(bytes(0x01, 0x02, 0x01), ObcFrames.press(ShiftDir.DOWN))
        assertArrayEquals(bytes(0x01, 0x02, 0x00), ObcFrames.release(ShiftDir.DOWN))
        assertArrayEquals(bytes(0x02, 0xFF, 0x01), ObcFrames.status())
        assertEquals("02 FF 01", ObcFrames.hex(ObcFrames.status()))
    }

    @Test fun appInfoInOneChunk() {
        val msgs = ObcParser().feed(myWhoosh)
        assertEquals(listOf(ObcMessage.AppInfo(1, "mywhoosh", "5.7.0", myWhooshButtons)), msgs)
    }

    @Test fun appInfoByteByByte() {
        val p = ObcParser()
        val out = mutableListOf<ObcMessage>()
        myWhoosh.forEach { out += p.feed(byteArrayOf(it)) }
        assertEquals(1, out.size)
        assertEquals("mywhoosh", (out[0] as ObcMessage.AppInfo).appId)
        assertEquals(0, p.buffered)
    }

    @Test fun appInfoSplitAtEveryPoint() {
        for (cut in 1 until myWhoosh.size) {
            val p = ObcParser()
            val first = p.feed(myWhoosh, 0, cut)
            val second = p.feed(myWhoosh, cut, myWhoosh.size - cut)
            assertEquals("cut $cut", emptyList<ObcMessage>(), first)
            assertEquals("cut $cut", 1, second.size)
        }
    }

    @Test fun combinedMessagesInOneChunk() {
        val chunk = bytes(0x00) + myWhoosh + bytes(0x03, 0x01, 0x00, 0x00, 0x00, 0x00)
        val msgs = ObcParser().feed(chunk)
        assertEquals(5, msgs.size)
        assertEquals(ObcMessage.KeepAlive, msgs[0])
        assertTrue(msgs[1] is ObcMessage.AppInfo)
        assertEquals(ObcMessage.Haptic(1, 0, 0), msgs[2])
        assertEquals(ObcMessage.KeepAlive, msgs[3])
        assertEquals(ObcMessage.KeepAlive, msgs[4])
    }

    @Test fun combinedAndSplit() {
        // Keep-alive plus the first half of an app info, then the rest plus a keep-alive.
        val all = bytes(0x00) + myWhoosh + bytes(0x00)
        val p = ObcParser()
        val a = p.feed(all, 0, 7)
        val b = p.feed(all, 7, all.size - 7)
        assertEquals(listOf<ObcMessage>(ObcMessage.KeepAlive), a)
        assertEquals(2, b.size)
        assertTrue(b[0] is ObcMessage.AppInfo)
        assertEquals(ObcMessage.KeepAlive, b[1])
    }

    @Test fun maximumLengthsBeyondSpec() {
        // Declared lengths are read from the bytes, even above the spec's 32: 770 bytes in all.
        val id = "a".repeat(255)
        val ver = "1".repeat(255)
        val buttons = (0 until 255).toList()
        val msg = appInfo(id, ver, buttons)
        assertEquals(770, msg.size)
        val p = ObcParser()
        val out = p.feed(msg, 0, 400) + p.feed(msg, 400, 370)
        val info = out.single() as ObcMessage.AppInfo
        assertEquals(255, info.appId.length)
        assertEquals(255, info.appVersion.length)
        assertEquals(buttons, info.buttons)
    }

    @Test fun emptyAppInfo() {
        val info = ObcParser().feed(bytes(0x04, 0x01, 0x00, 0x00, 0x00)).single() as ObcMessage.AppInfo
        assertEquals("", info.appId)
        assertEquals(emptyList<Int>(), info.buttons)
    }

    @Test fun keepAlivesOnly() {
        val msgs = ObcParser().feed(bytes(0x00, 0x00, 0x00))
        assertEquals(List(3) { ObcMessage.KeepAlive }, msgs)
    }

    @Test fun unknownTypeDropsRestOfChunkKeepsParserUsable() {
        val p = ObcParser()
        val msgs = p.feed(bytes(0x00, 0x7F, 0x00, 0x00) + myWhoosh)
        assertEquals(2, msgs.size)
        assertEquals(ObcMessage.KeepAlive, msgs[0])
        assertEquals(ObcMessage.Unknown(0x7F, 3 + myWhoosh.size), msgs[1])
        assertEquals(0, p.buffered)
        // Next chunk parses normally.
        assertTrue(p.feed(myWhoosh).single() is ObcMessage.AppInfo)
    }

    @Test fun unknownTypeDropsBufferedPartial() {
        val p = ObcParser()
        // Half a haptic command, then a complete one whose tail holds an unknown type.
        assertEquals(emptyList<ObcMessage>(), p.feed(bytes(0x03, 0x01)))
        val msgs = p.feed(bytes(0x00, 0x00, 0x09, 0x09))
        assertEquals(ObcMessage.Haptic(1, 0, 0), msgs[0])
        assertEquals(ObcMessage.Unknown(0x09, 2), msgs[1])
        assertEquals(0, p.buffered)
    }

    @Test fun deviceMessageTypesFromAppAreUnknown() {
        // 0x01/0x02 travel device → app; from the app they are dropped like any unknown type.
        assertEquals(ObcMessage.Unknown(0x01, 3), ObcParser().feed(bytes(0x01, 0x01, 0x01)).single())
    }

    @Test fun bufferCapClosesConnection() {
        val p = ObcParser(maxBuffer = 16)
        // App info that declares a 40-byte id: never fits into 16 bytes.
        val out = p.feed(bytes(0x04, 0x01, 40) + ByteArray(30) { 'a'.code.toByte() })
        assertTrue(out.last() is ObcMessage.Overflow)
        // After the overflow the parser stays closed.
        assertEquals(emptyList<ObcMessage>(), p.feed(bytes(0x00)))
    }

    @Test fun defaultCapHoldsLargestMessage() {
        val msg = appInfo("a".repeat(255), "1".repeat(255), (0 until 255).toList())
        val p = ObcParser()
        val out = mutableListOf<ObcMessage>()
        msg.forEach { out += p.feed(byteArrayOf(it)) }
        assertTrue(out.single() is ObcMessage.AppInfo)
    }

    @Test fun largeChunkOfManyMessages() {
        // 2000 keep-alives in one read: more than the buffer, still all parsed.
        val msgs = ObcParser().feed(ByteArray(2000))
        assertEquals(2000, msgs.size)
    }

    @Test fun displayNames() {
        assertEquals("MyWhoosh", ObcFrames.displayName("mywhoosh"))
        assertEquals("rouvy", ObcFrames.displayName("rouvy"))
        assertEquals("App", ObcFrames.displayName(null))
        assertEquals("App", ObcFrames.displayName(""))
        assertEquals("App", ObcFrames.displayName("\u0001\u0002"))
        assertEquals("abc", ObcFrames.displayName("a\nbäc"))
        assertEquals(32, ObcFrames.displayName("x".repeat(100)).length)
    }
}
