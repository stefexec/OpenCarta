package dev.gurk.opencarta

import android.app.Application
import dev.gurk.opencarta.ble.CartaBleManager
import dev.gurk.opencarta.data.AchievementsRepository
import dev.gurk.opencarta.data.CurveRepository
import dev.gurk.opencarta.data.SessionHistoryRepository

/**
 * Owns the BLE connection and repositories for the whole process, so an Activity
 * recreation (dark-mode switch, language change, split-screen, foldables, ...) neither
 * drops the GATT connection mid-sesh nor leaks a second set of managers.
 */
class OpenCartaApp : Application() {
    val bleManager by lazy { CartaBleManager(this) }
    val curveRepo by lazy { CurveRepository(this, bleManager) }
    val historyRepo by lazy { SessionHistoryRepository(this, bleManager) }
    val achievementsRepo by lazy { AchievementsRepository(this, bleManager, historyRepo, curveRepo) }
}
