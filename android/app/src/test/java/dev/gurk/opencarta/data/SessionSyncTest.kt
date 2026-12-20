package dev.gurk.opencarta.data

import dev.gurk.opencarta.ble.OfflineSessionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class SessionSyncTest {

    private val berlin = ZoneId.of("Europe/Berlin")

    private fun record(
        hour: Int = 22,
        minute: Int = 22,
        temp: Int = 230,
        dur: Int = 55,
        day: Int = 11
    ) = OfflineSessionRecord(16, 16, 0x61, 2026, 11, day, hour, minute, dur, temp, 0x22)

    private fun live(startUtc: String, temp: Int = 230, id: String = "live_$startUtc") = DabSessionEntry(
        id = id,
        date = "2026-11-11",
        time = "23:23",
        temp = temp,
        unitSymbol = "°C",
        durationSec = 55,
        source = "Live",
        timestampMs = Instant.parse(startUtc).toEpochMilli()
    )

    @Test
    fun entryFromRecord_showsLocalTime_butKeepsLegacyUtcId() {
        val e = SessionSync.entryFromRecord(record(), berlin)!!
        assertEquals("2026-11-11", e.date)
        assertEquals("23:22", e.time)
        assertEquals("sync_2026-11-11_22:22_230_55", e.id)
        assertEquals(Instant.parse("2026-11-11T22:22:00Z").toEpochMilli(), e.timestampMs)
    }

    @Test
    fun entryFromRecord_lateUtcSessionLandsOnNextLocalDay() {
        val e = SessionSync.entryFromRecord(record(hour = 23, minute = 30), berlin)!!
        assertEquals("2026-11-12", e.date)
        assertEquals("00:30", e.time)
    }

    @Test
    fun entryFromRecord_rejectsGarbage() {
        assertNull(SessionSync.entryFromRecord(record(day = 31).copy(month = 2), berlin))
        assertNull(SessionSync.entryFromRecord(record().copy(year = 1999), berlin))
    }

    @Test
    fun merge_linksRecordToLiveSession_insteadOfDuplicating() {
        val sessions = listOf(live("2026-11-11T22:21:30Z"))
        val synced = SessionSync.entryFromRecord(record(), berlin)!!
        val merged = SessionSync.merge(sessions, synced)!!
        assertEquals(1, merged.size)
        assertEquals(synced.id, merged[0].deviceRecordId)
        // Syncing the same record again changes nothing
        assertNull(SessionSync.merge(merged, synced))
    }

    @Test
    fun merge_keepsRecordWhenNoLiveSessionMatches() {
        val synced = SessionSync.entryFromRecord(record(), berlin)!!
        // different temperature
        assertEquals(2, SessionSync.merge(listOf(live("2026-11-11T22:21:30Z", temp = 300)), synced)!!.size)
        // too far away in time
        assertEquals(2, SessionSync.merge(listOf(live("2026-11-11T21:00:00Z")), synced)!!.size)
    }

    @Test
    fun merge_eachLiveSessionMatchesOnlyOneRecord() {
        var sessions = listOf(live("2026-11-11T22:21:30Z"))
        sessions = SessionSync.merge(sessions, SessionSync.entryFromRecord(record(minute = 22), berlin)!!)!!
        // A second quick dab at the same temperature two minutes later is a separate session
        sessions = SessionSync.merge(sessions, SessionSync.entryFromRecord(record(minute = 24), berlin)!!)!!
        assertEquals(2, sessions.size)
        assertEquals("Device Sync", sessions[1].source)
    }

    @Test
    fun migrateV1_convertsUtcEntries_andDropsLiveDuplicates() {
        val legacyDuplicate = DabSessionEntry(
            id = "sync_2026-11-11_22:22_230_55",
            date = "2026-11-11", time = "22:22", temp = 230, unitSymbol = "°C",
            durationSec = 55, source = "Device Sync"
        )
        val legacyOffline = DabSessionEntry(
            id = "sync_2026-11-10_23:45_257_55",
            date = "2026-11-10", time = "23:45", temp = 257, unitSymbol = "°C",
            durationSec = 55, source = "Device Sync"
        )
        val migrated = SessionSync.migrateV1(
            listOf(live("2026-11-11T22:21:30Z"), legacyDuplicate, legacyOffline),
            berlin
        )
        assertEquals(2, migrated.size)
        assertEquals("sync_2026-11-11_22:22_230_55", migrated[0].deviceRecordId)
        val offline = migrated[1]
        assertEquals("2026-11-11", offline.date) // 23:45 UTC -> 00:45 next day in Berlin
        assertEquals("00:45", offline.time)
        assertNotNull(offline.timestampMs.takeIf { it > 0 })
    }
}
