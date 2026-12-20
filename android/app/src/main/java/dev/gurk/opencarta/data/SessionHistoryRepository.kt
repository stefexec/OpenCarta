package dev.gurk.opencarta.data

import android.content.Context
import dev.gurk.opencarta.ble.CartaBleManager
import dev.gurk.opencarta.ble.OfflineSessionRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

data class DabSessionEntry(
    val id: String,
    val date: String,       // YYYY-MM-DD
    val time: String,       // HH:mm (end/log time)
    val temp: Int,
    val unitSymbol: String, // °C or °F
    val durationSec: Int,
    val source: String,     // "Live" or "Device Sync"
    val startTime: String = time,
    val timestampMs: Long = 0L,
    val startBattery: Int = -1,
    val completedNaturally: Boolean = true,
    /** For live entries: id of the device log record (`sync_...`) that describes the same session. */
    val deviceRecordId: String? = null
)

/**
 * Pure helpers for turning `0xfc` device log records into history entries and for
 * recognising records that describe a session the app already recorded live.
 */
object SessionSync {
    /** Max distance between a live session's start and a device record's timestamp. */
    const val MATCH_WINDOW_MS = 5 * 60 * 1000L
    private const val TEMP_TOLERANCE_C = 3

    /** Stable id built from the raw UTC fields (unchanged from earlier versions, so old ids still dedupe). */
    fun recordId(rec: OfflineSessionRecord): String =
        "sync_%04d-%02d-%02d_%02d:%02d_${rec.temp}_${rec.durationSec}"
            .format(rec.year, rec.month, rec.day, rec.hour, rec.minute)

    fun entryFromRecord(rec: OfflineSessionRecord, zone: ZoneId = ZoneId.systemDefault()): DabSessionEntry? {
        if (rec.year !in 2020..2100) return null
        val local = rec.localDateTime(zone) ?: return null
        val time = "%02d:%02d".format(local.hour, local.minute)
        return DabSessionEntry(
            id = recordId(rec),
            date = local.toLocalDate().toString(),
            time = time,
            temp = rec.temp,
            unitSymbol = if (rec.unitByte == 0x11) "°F" else "°C",
            durationSec = rec.durationSec,
            source = "Device Sync",
            startTime = time,
            timestampMs = local.toInstant().toEpochMilli()
        )
    }

    private fun tempC(e: DabSessionEntry): Int =
        if (e.unitSymbol == "°F") CurveRepository.fToC(e.temp) else e.temp

    /**
     * Returns the index of the live entry in [sessions] that [synced] duplicates, or -1.
     * A live entry matches when it isn't linked to another record yet, started within
     * [MATCH_WINDOW_MS] of the record's timestamp and used (almost) the same temperature.
     */
    fun findLiveMatch(sessions: List<DabSessionEntry>, synced: DabSessionEntry): Int {
        if (synced.timestampMs <= 0L) return -1
        var best = -1
        var bestDist = Long.MAX_VALUE
        sessions.forEachIndexed { i, e ->
            if (e.source != "Live" || e.timestampMs <= 0L || e.deviceRecordId != null) return@forEachIndexed
            val dist = kotlin.math.abs(e.timestampMs - synced.timestampMs)
            if (dist <= MATCH_WINDOW_MS &&
                kotlin.math.abs(tempC(e) - tempC(synced)) <= TEMP_TOLERANCE_C &&
                dist < bestDist
            ) {
                best = i
                bestDist = dist
            }
        }
        return best
    }

    /**
     * Adds [synced] to [sessions] unless it is already known. If it duplicates a live entry,
     * the live entry is kept (it has richer data) and only linked to the record id.
     * Returns null when nothing changed.
     */
    fun merge(sessions: List<DabSessionEntry>, synced: DabSessionEntry): List<DabSessionEntry>? {
        if (sessions.any { it.id == synced.id || it.deviceRecordId == synced.id }) return null
        val match = findLiveMatch(sessions, synced)
        return if (match >= 0) {
            sessions.toMutableList().apply { this[match] = this[match].copy(deviceRecordId = synced.id) }
        } else {
            sessions + synced
        }
    }

    private val legacyIdRegex = Regex("""^sync_(\d{4})-(\d{2})-(\d{2})_(\d{2}):(\d{2})_(\d+)_(\d+)$""")

    /**
     * Schema v1 stored synced entries with the device's raw **UTC** date/time. Re-derives
     * them in local time and folds duplicates of live entries into those entries.
     */
    fun migrateV1(sessions: List<DabSessionEntry>, zone: ZoneId = ZoneId.systemDefault()): List<DabSessionEntry> {
        var out = sessions.filter { it.source != "Device Sync" }
        for (old in sessions.filter { it.source == "Device Sync" }) {
            val m = legacyIdRegex.matchEntire(old.id)
            val fixed = m?.destructured?.let { (y, mo, d, h, mi, temp, dur) ->
                entryFromRecord(
                    OfflineSessionRecord(
                        totalRecords = 0, index = 0, flags = 0,
                        year = y.toInt(), month = mo.toInt(), day = d.toInt(),
                        hour = h.toInt(), minute = mi.toInt(),
                        durationSec = dur.toInt(), temp = temp.toInt(),
                        unitByte = if (old.unitSymbol == "°F") 0x11 else 0x22
                    ),
                    zone
                )
            } ?: old
            out = merge(out, fixed) ?: out
        }
        return out
    }
}

data class MonthStats(
    val totalDabs: Int,
    val activeDays: Int,
    val avgPerActiveDay: Double,
    val peakDate: String?,
    val peakCount: Int,
    val avgTempC: Int?,
    val avgDurationSec: Int?
)

data class SessionHistoryState(
    val sessions: List<DabSessionEntry> = emptyList(),
    val dailyOverrides: Map<String, Int> = emptyMap()
) {
    fun countForDay(date: LocalDate): Int {
        val key = date.toString()
        val recorded = sessions.count { it.date == key }
        val override = dailyOverrides[key] ?: 0
        return maxOf(recorded, override)
    }

    fun sessionsForDay(date: LocalDate): List<DabSessionEntry> {
        val key = date.toString()
        return sessions.filter { it.date == key }.sortedByDescending { it.time }
    }

    fun statsForMonth(ym: YearMonth): MonthStats {
        val daysInMonth = ym.lengthOfMonth()
        var total = 0
        var active = 0
        var peakDate: String? = null
        var peakCount = 0

        for (d in 1..daysInMonth) {
            val date = ym.atDay(d)
            val c = countForDay(date)
            if (c > 0) {
                total += c
                active++
                if (c > peakCount) {
                    peakCount = c
                    peakDate = date.toString()
                }
            }
        }

        val prefix = ym.toString() // YYYY-MM
        val monthSessions = sessions.filter { it.date.startsWith(prefix) }
        val avgTempC = if (monthSessions.isNotEmpty()) {
            monthSessions.map {
                if (it.unitSymbol == "°F") CurveRepository.fToC(it.temp) else it.temp
            }.average().roundToInt()
        } else null

        val avgDur = if (monthSessions.isNotEmpty()) {
            monthSessions.map { it.durationSec }.average().roundToInt()
        } else null

        return MonthStats(
            totalDabs = total,
            activeDays = active,
            avgPerActiveDay = if (active > 0) total.toDouble() / active else 0.0,
            peakDate = peakDate,
            peakCount = peakCount,
            avgTempC = avgTempC,
            avgDurationSec = avgDur
        )
    }
}

class SessionHistoryRepository(
    context: Context,
    private val bleManager: CartaBleManager
) {
    private val prefs = context.getSharedPreferences("opencarta_history", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _history = MutableStateFlow(loadFromPrefs())
    val history: StateFlow<SessionHistoryState> = _history.asStateFlow()

    private var lastRemSec = 0
    private var lastCapturedTemp = 230
    private var lastCapturedTimer = 55
    private var lastCapturedUnit = 0x22
    private var sessionStartMs = 0L
    private var sessionStartTime = ""
    private var sessionStartBattery = -1
    private var sessionMinRemSec = Int.MAX_VALUE
    private var sessionMaxRemSec = 0
    private var sessionReachedTemp = false

    init {
        scope.launch {
            bleManager.telemetryTicks.collect { tick ->
                if (tick.remainingSec > 0) {
                    if (lastRemSec == 0) {
                        sessionStartMs = System.currentTimeMillis()
                        sessionStartTime = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                        sessionStartBattery = bleManager.state.value.batteryPercent
                        sessionMinRemSec = tick.remainingSec
                        sessionMaxRemSec = tick.remainingSec
                        sessionReachedTemp = false
                    } else {
                        sessionMinRemSec = minOf(sessionMinRemSec, tick.remainingSec)
                        sessionMaxRemSec = maxOf(sessionMaxRemSec, tick.remainingSec)
                    }
                    val target = tick.waxTemp
                    val tolerance = if (tick.unitByte == 0x11) 10 else 5
                    if (tick.currentTemp >= target - tolerance || (sessionMaxRemSec - sessionMinRemSec) >= 5) {
                        sessionReachedTemp = true
                    }
                    lastCapturedTemp = target
                    lastCapturedTimer = bleManager.state.value.waxTimerSec
                    lastCapturedUnit = tick.unitByte
                }
                if (lastRemSec > 0 && tick.remainingSec == 0) {
                    val nowMs = System.currentTimeMillis()
                    val today = LocalDate.now().toString()
                    val nowTime = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                    val unitStr = if (lastCapturedUnit == 0x11) "°F" else "°C"
                    val naturalFinish = sessionMinRemSec <= 2
                    val activeCountdownSec = (sessionMaxRemSec - sessionMinRemSec).coerceAtLeast(1)
                    if (naturalFinish || sessionReachedTemp) {
                        addSession(
                            DabSessionEntry(
                                id = "live_$nowMs",
                                date = today,
                                time = nowTime,
                                temp = lastCapturedTemp,
                                unitSymbol = unitStr,
                                durationSec = if (naturalFinish) maxOf(lastCapturedTimer, sessionMaxRemSec) else activeCountdownSec,
                                source = "Live",
                                startTime = sessionStartTime.ifEmpty { nowTime },
                                timestampMs = if (sessionStartMs > 0L) sessionStartMs else nowMs,
                                startBattery = sessionStartBattery,
                                completedNaturally = naturalFinish
                            )
                        )
                    }
                    sessionStartMs = 0L
                    sessionStartTime = ""
                    sessionStartBattery = -1
                    sessionMinRemSec = Int.MAX_VALUE
                    sessionMaxRemSec = 0
                    sessionReachedTemp = false
                }
                lastRemSec = tick.remainingSec
            }
        }

        scope.launch {
            bleManager.offlineSessions.collect { rec ->
                // Device clock runs on UTC (like the official app): convert for display and
                // skip records of sessions that were already recorded live.
                val entry = SessionSync.entryFromRecord(rec) ?: return@collect
                val current = _history.value
                val merged = SessionSync.merge(current.sessions, entry) ?: return@collect
                val next = current.copy(sessions = merged.takeLast(1000))
                _history.value = next
                saveToPrefs(next)
            }
        }

        scope.launch {
            bleManager.state.collect { s ->
                val localToday = LocalDate.now()
                val utcToday = LocalDate.now(ZoneOffset.UTC)
                if (s.isConnected && s.dabCounter2 > 0 && localToday == utcToday) {
                    val today = localToday.toString()
                    val daily = s.dabCounter2.toInt()
                    val cur = _history.value.dailyOverrides[today] ?: 0
                    if (daily != cur) {
                        val updatedOverrides = _history.value.dailyOverrides.toMutableMap()
                        updatedOverrides[today] = daily
                        val next = _history.value.copy(dailyOverrides = updatedOverrides)
                        _history.value = next
                        saveToPrefs(next)
                    }
                }
            }
        }
    }

    private fun addSession(entry: DabSessionEntry) {
        val current = _history.value
        if (current.sessions.any { it.id == entry.id }) return
        // History sync can pull the device record of a session before it ends locally
        // (e.g. app restarted mid-session): fold that record into the live entry.
        val linked = current.sessions.indexOfFirst { it.source == "Device Sync" && SessionSync.findLiveMatch(listOf(entry), it) == 0 }
        if (linked >= 0) {
            val recordId = current.sessions[linked].id
            val sessions = current.sessions.toMutableList().apply { removeAt(linked) } + entry.copy(deviceRecordId = recordId)
            val next = current.copy(sessions = sessions.takeLast(1000))
            _history.value = next
            saveToPrefs(next)
            return
        }
        val next = current.copy(sessions = (current.sessions + entry).takeLast(1000))
        _history.value = next
        saveToPrefs(next)
    }

    private fun loadFromPrefs(): SessionHistoryState {
        val sessions = mutableListOf<DabSessionEntry>()
        val overrides = mutableMapOf<String, Int>()
        try {
            val sArr = JSONArray(prefs.getString("sessions_json", "[]") ?: "[]")
            for (i in 0 until sArr.length()) {
                val o = sArr.getJSONObject(i)
                val timeStr = o.getString("time")
                sessions.add(
                    DabSessionEntry(
                        id = o.getString("id"),
                        date = o.getString("date"),
                        time = timeStr,
                        temp = o.getInt("temp"),
                        unitSymbol = o.optString("unitSymbol", "°C"),
                        durationSec = o.getInt("durationSec"),
                        source = o.optString("source", "Live"),
                        startTime = o.optString("startTime", timeStr),
                        timestampMs = o.optLong("timestampMs", 0L),
                        startBattery = o.optInt("startBattery", -1),
                        completedNaturally = o.optBoolean("completedNaturally", true),
                        deviceRecordId = if (o.has("deviceRecordId")) o.getString("deviceRecordId") else null
                    )
                )
            }
            val oObj = JSONObject(prefs.getString("daily_overrides_json", "{}") ?: "{}")
            oObj.keys().forEach { k ->
                overrides[k] = oObj.getInt(k)
            }
        } catch (_: Exception) {
        }
        val schema = prefs.getInt(PREF_SCHEMA, 1)
        if (schema < SCHEMA_VERSION) {
            val migrated = SessionHistoryState(SessionSync.migrateV1(sessions), overrides)
            saveToPrefs(migrated)
            return migrated
        }
        return SessionHistoryState(sessions, overrides)
    }

    private fun saveToPrefs(state: SessionHistoryState) {
        val sArr = JSONArray()
        for (s in state.sessions) {
            sArr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("date", s.date)
                    .put("time", s.time)
                    .put("temp", s.temp)
                    .put("unitSymbol", s.unitSymbol)
                    .put("durationSec", s.durationSec)
                    .put("source", s.source)
                    .put("startTime", s.startTime)
                    .put("timestampMs", s.timestampMs)
                    .put("startBattery", s.startBattery)
                    .put("completedNaturally", s.completedNaturally)
                    .apply { s.deviceRecordId?.let { put("deviceRecordId", it) } }
            )
        }
        val oObj = JSONObject()
        state.dailyOverrides.forEach { (k, v) -> oObj.put(k, v) }
        prefs.edit()
            .putString("sessions_json", sArr.toString())
            .putString("daily_overrides_json", oObj.toString())
            .putInt(PREF_SCHEMA, SCHEMA_VERSION)
            .apply()
    }

    private companion object {
        const val PREF_SCHEMA = "schema_version"
        /** v2: synced entries are stored in local time and linked to live duplicates. */
        const val SCHEMA_VERSION = 2
    }
}

