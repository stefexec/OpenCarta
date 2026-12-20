package dev.gurk.opencarta.ble

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** Live status telemetry (`0x99`, 20 bytes, ~2 Hz). */
data class Status99(
    val atomizerAttached: Boolean,
    val unitByte: Int,
    /** Low nibble of byte 4: `1..5` = preset, `0` = manual/unsaved. */
    val rawPreset: Int,
    val remainingSec: Int,
    val currentTemp: Int,
    val herbTemp: Int,
    val waxTemp: Int,
    val batteryPercent: Int,
    val ledPreset: Int,
    val ledBrightness: Int,
    val herbTimerSec: Int,
    val waxTimerSec: Int,
    val isCharging: Boolean,
    val vibeLevel: Int,
    val lowPowerMode: Boolean,
    val standbyCountdown: Int
) {
    val isManual: Boolean get() = rawPreset == 0
}

/** One offline session log entry (`0xfc`). Date/time fields are **UTC** (device clock). */
data class OfflineSessionRecord(
    val totalRecords: Int,
    val index: Int,
    val flags: Int,
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val durationSec: Int,
    val temp: Int,
    val unitByte: Int
) {
    /** Session time converted from the device's UTC clock to [zone], or null if the record holds an invalid date. */
    fun localDateTime(zone: ZoneId = ZoneId.systemDefault()): ZonedDateTime? =
        deviceUtcToLocal(year, month, day, hour, minute, zone)
}

/** Every notification the app understands; anything else becomes [Unknown]. */
sealed interface CartaNotification {
    data class Status(val status: Status99) : CartaNotification
    data class SessionStream(val phase: Int) : CartaNotification
    data class DabCounters(val c1: Long, val c2: Long, val c3: Long, val c4: Long) : CartaNotification
    /** [opcode] is `0x22` (wax °C), `0x33` (wax °F), `0x44` (herb °C) or `0x55` (herb °F). */
    data class PresetTable(val opcode: Int, val presets: Map<Int, HeatPreset>) : CartaNotification
    data class LedSlot(val slot: Int, val config: LedPresetConfig) : CartaNotification
    data class Timeouts(val ledSec: Int, val sleepSec: Int) : CartaNotification
    data class SessionRecord(val record: OfflineSessionRecord) : CartaNotification
    data class Unknown(val bytes: ByteArray) : CartaNotification {
        override fun equals(other: Any?) = other is Unknown && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
    }
}

/**
 * Converts a timestamp from the Carta's clock (always UTC, see `CartaPackets.buildTimeSyncUtc`)
 * to local time. Returns null for impossible dates (e.g. Feb 31) instead of throwing.
 */
fun deviceUtcToLocal(
    year: Int,
    month: Int,
    day: Int,
    hour: Int,
    minute: Int,
    zone: ZoneId = ZoneId.systemDefault()
): ZonedDateTime? = try {
    LocalDateTime.of(year, month, day, hour, minute)
        .atZone(ZoneOffset.UTC)
        .withZoneSameInstant(zone)
} catch (_: DateTimeException) {
    null
}

object CartaParser {
    private fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xFF
    private fun u16(b: ByteArray, off: Int): Int = (u8(b, off) shl 8) or u8(b, off + 1)
    private fun u32(b: ByteArray, off: Int): Long =
        (u8(b, off).toLong() shl 24) or (u8(b, off + 1).toLong() shl 16) or
            (u8(b, off + 2).toLong() shl 8) or u8(b, off + 3).toLong()

    fun parse(b: ByteArray): CartaNotification {
        if (b.isEmpty()) return CartaNotification.Unknown(b)
        val op = u8(b, 0)
        return when {
            op == 0x99 && b.size == 20 -> CartaNotification.Status(parseStatus99(b))

            op == 0xDD && b.size == 20 && u8(b, 1) == 0x01 ->
                CartaNotification.SessionStream(phase = u8(b, 2))

            op == 0xAA && b.size == 19 ->
                CartaNotification.DabCounters(u32(b, 2), u32(b, 6), u32(b, 10), u32(b, 14))

            (op == 0x22 || op == 0x33 || op == 0x44 || op == 0x55) && b.size == 18 -> {
                val map = (0 until 5).associate { i ->
                    val off = 2 + i * 3
                    (i + 1) to HeatPreset(u16(b, off), u8(b, off + 2))
                }
                CartaNotification.PresetTable(op, map)
            }

            op in 0xE6..0xEA && b.size == 20 -> {
                val slot = 0xEA - op + 1
                val mode = LedAnimationMode.fromByte(u8(b, 3))
                val colors = (0 until 5).map { i ->
                    val off = 4 + i * 3
                    (u8(b, off) shl 16) or (u8(b, off + 1) shl 8) or u8(b, off + 2)
                }
                CartaNotification.LedSlot(slot, LedPresetConfig(mode, colors))
            }

            op == 0xD2 && b.size == 7 -> CartaNotification.Timeouts(u16(b, 2), u16(b, 4))

            op == 0xFC && b.size == 18 -> CartaNotification.SessionRecord(
                OfflineSessionRecord(
                    totalRecords = u16(b, 2),
                    index = u16(b, 4),
                    flags = u8(b, 6),
                    year = u16(b, 7),
                    month = u8(b, 9),
                    day = u8(b, 10),
                    hour = u8(b, 11),
                    minute = u8(b, 12),
                    durationSec = u8(b, 13),
                    temp = u16(b, 14),
                    unitByte = u8(b, 16)
                )
            )

            else -> CartaNotification.Unknown(b)
        }
    }

    fun parseStatus99(b: ByteArray): Status99 = Status99(
        atomizerAttached = (u8(b, 2) and 0x40) != 0,
        unitByte = u8(b, 3),
        rawPreset = u8(b, 4) and 0x0F,
        remainingSec = u8(b, 5),
        currentTemp = u16(b, 6),
        herbTemp = u16(b, 8),
        waxTemp = u16(b, 10),
        batteryPercent = u8(b, 12),
        ledPreset = (u8(b, 13) and 0xF0) ushr 4,
        ledBrightness = u8(b, 13) and 0x0F,
        herbTimerSec = u8(b, 14),
        waxTimerSec = u8(b, 15),
        isCharging = u8(b, 16) != 0,
        vibeLevel = (u8(b, 17) and 0xF0) ushr 4,
        lowPowerMode = (u8(b, 17) and 0x0F) != 0,
        standbyCountdown = u8(b, 18)
    )
}
