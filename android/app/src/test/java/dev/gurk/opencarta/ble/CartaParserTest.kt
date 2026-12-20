package dev.gurk.opencarta.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class CartaParserTest {

    private fun hex(s: String): ByteArray = CartaPackets.parseHexString(s)!!

    @Test
    fun status99_decodesAllFields() {
        // Atomizer on, °C, preset 3, 45 s left, 231°C now, herb 165, wax 225, 82 %,
        // LED preset 5 @ 80 %, herb 180 s, wax 55 s, charging, vibe 80 %, LPM off, standby 239
        val n = CartaParser.parse(hex("99 14 40 22 03 2d 00e7 00a5 00e1 52 58 b4 37 01 80 ef 99"))
        val st = (n as CartaNotification.Status).status
        assertTrue(st.atomizerAttached)
        assertEquals(0x22, st.unitByte)
        assertEquals(3, st.rawPreset)
        assertFalse(st.isManual)
        assertEquals(45, st.remainingSec)
        assertEquals(231, st.currentTemp)
        assertEquals(165, st.herbTemp)
        assertEquals(225, st.waxTemp)
        assertEquals(82, st.batteryPercent)
        assertEquals(5, st.ledPreset)
        assertEquals(8, st.ledBrightness)
        assertEquals(180, st.herbTimerSec)
        assertEquals(55, st.waxTimerSec)
        assertTrue(st.isCharging)
        assertEquals(8, st.vibeLevel)
        assertFalse(st.lowPowerMode)
        assertEquals(239, st.standbyCountdown)
    }

    @Test
    fun status99_initialStandbyHighNibbleIsIgnored_andManualDetected() {
        val standby = (CartaParser.parse(hex("99 14 00 11 11 00 005d 0149 01be 4e 02 b4 37 00 81 00 99")) as CartaNotification.Status).status
        assertEquals(1, standby.rawPreset)
        assertFalse(standby.atomizerAttached)
        assertTrue(standby.lowPowerMode)
        val manual = (CartaParser.parse(hex("99 14 40 22 00 00 0011 00a5 00f0 4e 58 b4 37 00 80 00 99")) as CartaNotification.Status).status
        assertTrue(manual.isManual)
    }

    @Test
    fun dabCounters_areBigEndianU32() {
        val n = CartaParser.parse(hex("aa 13 00000010 00000003 00000102 ffffffff aa")) as CartaNotification.DabCounters
        assertEquals(16L, n.c1)
        assertEquals(3L, n.c2)
        assertEquals(258L, n.c3)
        assertEquals(4294967295L, n.c4)
    }

    @Test
    fun presetTable_decodesFiveSlots() {
        val n = CartaParser.parse(hex("22 12 00e6 37 0101 37 010c 32 0117 32 0128 2d 22")) as CartaNotification.PresetTable
        assertEquals(0x22, n.opcode)
        assertEquals(HeatPreset(230, 55), n.presets[1])
        assertEquals(HeatPreset(296, 45), n.presets[5])
    }

    @Test
    fun storedLedSlots_mapDescendingOpcodes() {
        val first = CartaParser.parse(hex("ea 14 aa 13 00f028 ff0000 0000ff 1ed7a6 ffffff ea")) as CartaNotification.LedSlot
        assertEquals(1, first.slot)
        assertEquals(LedAnimationMode.ROTATE, first.config.mode)
        assertEquals(0x1ED7A6, first.config.colors[3])
        val last = CartaParser.parse(hex("e6 14 aa 53 000000 000000 000000 000000 000000 e6")) as CartaNotification.LedSlot
        assertEquals(5, last.slot)
        assertEquals(LedAnimationMode.STATIC, last.config.mode)
    }

    @Test
    fun timeouts_decode() {
        val n = CartaParser.parse(hex("d2 07 01 e0 02 58 d2")) as CartaNotification.Timeouts
        assertEquals(480, n.ledSec)
        assertEquals(600, n.sleepSec)
    }

    @Test
    fun sessionRecord_matchesCapturedFrame9226_andConvertsUtcToLocal() {
        val n = CartaParser.parse(hex("fc 12 00 10 00 10 61 07 ea 0b 0b 16 16 37 00 e6 22 fc")) as CartaNotification.SessionRecord
        val r = n.record
        assertEquals(16, r.totalRecords)
        assertEquals(16, r.index)
        assertEquals(0x61, r.flags)
        assertEquals(2026, r.year)
        assertEquals(11, r.month)
        assertEquals(11, r.day)
        assertEquals(22, r.hour)
        assertEquals(22, r.minute)
        assertEquals(55, r.durationSec)
        assertEquals(230, r.temp)
        assertEquals(0x22, r.unitByte)

        // Germany is UTC+1 in November: 22:22 UTC on the device == 23:22 local
        val berlin = r.localDateTime(ZoneId.of("Europe/Berlin"))!!
        assertEquals(23, berlin.hour)
        assertEquals(22, berlin.minute)
        assertEquals(11, berlin.dayOfMonth)
    }

    @Test
    fun deviceUtcToLocal_crossesMidnight_andRejectsInvalidDates() {
        val summer = deviceUtcToLocal(2026, 7, 1, 23, 30, ZoneId.of("Europe/Berlin"))!!
        assertEquals(2, summer.dayOfMonth) // UTC+2 in summer -> next day
        assertEquals(1, summer.hour)
        assertNull(deviceUtcToLocal(2026, 2, 31, 12, 0))
        assertNull(deviceUtcToLocal(2026, 13, 1, 12, 0))
    }

    @Test
    fun sessionStream_andUnknownOpcodes() {
        val stream = CartaParser.parse(hex("dd 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00"))
        assertEquals(CartaNotification.SessionStream(1), stream)
        assertTrue(CartaParser.parse(hex("ce 07 02 55 01 eb ce")) is CartaNotification.Unknown)
        // Right opcode, wrong length -> not decoded as status
        assertTrue(CartaParser.parse(hex("99 05 00 00 99")) is CartaNotification.Unknown)
        assertTrue(CartaParser.parse(ByteArray(0)) is CartaNotification.Unknown)
    }

    @Test
    fun advertisement_parsesModelSerialBattery() {
        // {S3BL|S26XX0000~<82%>^<0x08>}
        val adv = parseCartaAdvertisement(hex("7b 53 33 42 4c 7c 53 32 36 58 58 30 30 30 30 7e 52 5e 08 7d"))
        assertNotNull(adv)
        assertEquals("S3BL", adv!!.modelNumber)
        assertEquals("S26XX0000", adv.serialNumber)
        assertEquals(82, adv.batteryPercent)
        assertNull(parseCartaAdvertisement(hex("00 01 02 03 04 05 06 07")))
        assertNull(parseCartaAdvertisement(null))
    }
}
