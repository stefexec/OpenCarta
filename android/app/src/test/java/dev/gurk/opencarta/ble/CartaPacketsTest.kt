package dev.gurk.opencarta.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** Encoder tests: every expected value is a packet captured from the official app (see PROTOCOL.md). */
class CartaPacketsTest {

    private fun hex(s: String): ByteArray = CartaPackets.parseHexString(s)!!

    @Test
    fun timeSync_isUtc_matchesCapturedFrame944() {
        val ms = Instant.parse("2026-11-11T22:19:00Z").toEpochMilli()
        assertArrayEquals(hex("dd 0c 07 ea 0b 0b 16 13 00 00 00 dd"), CartaPackets.buildTimeSyncUtc(ms))
    }

    @Test
    fun settings11_matchesCaptures() {
        assertArrayEquals(
            hex("11 0c 00 22 08 00 02 05 00 08 00 11"),
            CartaPackets.buildSettings11(0x22, 0x08, 2, 5, 0x08, false)
        )
        // LEDs off / stealth
        assertArrayEquals(
            hex("11 0c 00 22 08 00 03 00 00 08 00 11"),
            CartaPackets.buildSettings11(0x22, 0x08, 3, 0, 0x08, false)
        )
        // Fahrenheit
        assertArrayEquals(
            hex("11 0c 00 11 08 00 03 00 00 08 00 11"),
            CartaPackets.buildSettings11(0x11, 0x08, 3, 0, 0x08, false)
        )
        // Low power mode on (brightness 20%)
        assertArrayEquals(
            hex("11 0c 00 22 02 00 03 00 00 08 01 11"),
            CartaPackets.buildSettings11(0x22, 0x02, 3, 0, 0x08, true)
        )
        // Power off
        assertArrayEquals(
            hex("11 0c af 22 08 00 01 05 00 06 00 11"),
            CartaPackets.buildSettings11(0x22, 0x08, 1, 5, 0x06, false, powerByte = 0xAF)
        )
    }

    @Test
    fun settings11_clampsOutOfRangeValues() {
        val pkt = CartaPackets.buildSettings11(0x22, 0x7F, 9, 9, 0x00, false)
        assertEquals(0x0A, pkt[4].toInt())
        assertEquals(5, pkt[6].toInt())
        assertEquals(5, pkt[7].toInt())
        assertEquals(0x02, pkt[9].toInt())
    }

    @Test
    fun ccCommand_startAndStop_matchCapturedFrames24589And24636() {
        assertArrayEquals(
            hex("cc 10 00 a5 01 0c 22 00 b4 00 32 00 03 a5 00 cc"),
            CartaPackets.buildCcCommand(165, 268, 0x22, 180, 50, 3, 0xA5)
        )
        assertArrayEquals(
            hex("cc 10 00 a5 01 0c 22 00 b4 00 32 00 03 af 00 cc"),
            CartaPackets.buildCcCommand(165, 268, 0x22, 180, 50, 3, 0xAF)
        )
    }

    @Test
    fun ledPresetConfig_matchesCapturedFadeFrame14672() {
        val cfg = LedPresetConfig(
            LedAnimationMode.FADE,
            listOf(0x00F028, 0x0000F9, 0x00F413, 0x0800E1, 0x0FE300)
        )
        assertArrayEquals(
            hex("e4 14 aa 33 00f028 0000f9 00f413 0800e1 0fe300 e4"),
            CartaPackets.buildLedPresetConfig(5, cfg)
        )
    }

    @Test
    fun timeouts_matchCapture() {
        assertArrayEquals(hex("d1 07 02 1c 02 1c d1"), CartaPackets.buildTimeoutsD1(540, 540))
        assertArrayEquals(hex("d1 07 01 68 02 58 d1"), CartaPackets.buildTimeoutsD1(360, 600))
    }

    @Test
    fun rename_matchesCapturedFrames18761And18774() {
        val (p1, p2) = CartaPackets.buildRenamePackets("Pfeifi McDabface")
        assertArrayEquals(hex("ac 14 50 66 65 69 66 69 20 4d 63 44 61 62 66 61 63 65 00 ac"), p1)
        assertArrayEquals(hex("af 0f 00 00 00 00 00 00 00 00 00 00 00 00 af"), p2)
    }

    @Test
    fun rename_longNameSpillsIntoSecondPacket() {
        val name = "ABCDEFGHIJKLMNOPQRSTUVWXYZ123" // exactly 29 bytes
        val (p1, p2) = CartaPackets.buildRenamePackets(name + "overflow")
        assertEquals("ABCDEFGHIJKLMNOPQ", String(p1, 2, 17, Charsets.US_ASCII))
        assertEquals("RSTUVWXYZ123", String(p2, 2, 12, Charsets.US_ASCII))
    }

    @Test
    fun truncateUtf8_neverSplitsMultiByteCharacters() {
        // 28 ASCII bytes + "ü" (2 bytes) would be 30 -> the umlaut must be dropped entirely
        val name = "a".repeat(28) + "ü"
        assertEquals("a".repeat(28), CartaPackets.truncateUtf8(name))
        // Emoji = 4 bytes (surrogate pair): 26 + 4 = 30 -> dropped
        assertEquals("b".repeat(26), CartaPackets.truncateUtf8("b".repeat(26) + "\uD83D\uDD25"))
        // Fits exactly
        assertEquals("c".repeat(25) + "\uD83D\uDD25", CartaPackets.truncateUtf8("c".repeat(25) + "\uD83D\uDD25"))
        assertEquals("trim me", CartaPackets.truncateUtf8("  trim me  "))
    }

    @Test
    fun presetTable66_encodesAndClampsPerUnit() {
        val presets = mapOf(
            1 to HeatPreset(230, 55),
            2 to HeatPreset(257, 55),
            3 to HeatPreset(268, 50),
            4 to HeatPreset(279, 50),
            5 to HeatPreset(999, 45) // out of range for °C
        )
        val pkt = CartaPackets.buildPresetTable66(presets, 0x22)
        assertArrayEquals(
            hex("66 13 00e6 37 0101 37 010c 32 0117 32 0154 2d 22 66"),
            pkt
        )
        val f = CartaPackets.buildPresetTable66(mapOf(1 to HeatPreset(100, 5)), 0x11)
        // slot 1 clamped to 300°F / 10 s, missing slots fall back to 446°F / 55 s
        assertArrayEquals(hex("66 13 012c 0a 01be 37 01be 37 01be 37 01be 37 11 66"), f)
    }

    @Test
    fun presetTable66_matchesCapturedFrames1346_1471_1720() {
        val base = mapOf(
            1 to HeatPreset(227, 47),
            2 to HeatPreset(257, 55),
            3 to HeatPreset(268, 50),
            4 to HeatPreset(279, 45),
            5 to HeatPreset(296, 40)
        )
        assertArrayEquals(
            hex("66 13 00 e3 2f 01 01 37 01 0c 32 01 17 2d 01 28 28 22 66"),
            CartaPackets.buildPresetTable66(base, 0x22)
        )
        assertArrayEquals(
            hex("66 13 00 e3 2f 01 03 39 01 0c 32 01 17 2d 01 28 28 22 66"),
            CartaPackets.buildPresetTable66(base + (2 to HeatPreset(259, 57)), 0x22)
        )
        assertArrayEquals(
            hex("66 13 00 e1 2d 01 01 37 01 0c 32 01 17 2d 01 28 28 22 66"),
            CartaPackets.buildPresetTable66(base + (1 to HeatPreset(225, 45)), 0x22)
        )
    }

    @Test
    fun querySession_matchesCapturedFrame9214() {
        assertArrayEquals(hex("fa 07 00 10 00 10 fa"), CartaPackets.buildQuerySessionFa(16, 16))
    }

    @Test
    fun parseHexString_handlesSeparatorsAndRejectsOddLength() {
        assertArrayEquals(byteArrayOf(0x11, 0xAB.toByte()), CartaPackets.parseHexString("11:ab"))
        assertNull(CartaPackets.parseHexString("abc"))
        assertNull(CartaPackets.parseHexString(""))
    }
}
