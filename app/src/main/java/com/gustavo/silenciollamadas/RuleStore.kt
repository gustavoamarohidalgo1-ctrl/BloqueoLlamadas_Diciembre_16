package com.gustavo.silenciollamadas

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.random.Random

data class BlockEvent(
    val timestamp: Long,
    val number: String,
    val reason: DecisionReason,
    /** Name shown by WhatsApp for the caller or group; empty for phone calls. */
    val label: String = "",
    /** Local identifier for updating an existing WhatsApp event. Older rows have none. */
    val eventId: String = "",
)

class RuleStore(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    /** WhatsApp and music settings and all history remain credential protected. */
    private val preferences: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Only the master switch and emergency callback timing are needed during Direct Boot.
     * No caller identity or history belongs in this file.
     */
    private val bootPreferences: SharedPreferences by lazy {
        appContext.createDeviceProtectedStorageContext()
            .getSharedPreferences(BOOT_PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private val bootId: Int by lazy {
        val count = try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: RuntimeException) {
            -1
        }
        // If a vendor hides BOOT_COUNT, trust elapsed time within this process only.
        if (count >= 0) count else processBootToken
    }

    fun readConfig(): RuleConfig = RuleConfig(
        enabled = isEnabled(),
        blockUnlisted = true,
        allowedNumbers = emptySet(),
        blockedNumbers = emptySet(),
        blockedPrefixes = emptySet(),
        blockAll = true,
        emergencyCallbackWindow = isInEmergencyCallbackWindow(),
    )

    internal fun credentialsAvailable(): Boolean = try {
        appContext.getSystemService(UserManager::class.java)?.isUserUnlocked == true
    } catch (_: RuntimeException) {
        false
    }

    /**
     * Once initialized, the screening path needs only boot_state. The first unlocked read
     * imports the 1.1.1 value (including its default). A locked upgrade must neither guess
     * nor persist a default over the user's choice.
     */
    fun isEnabled(): Boolean = try {
        if (bootPreferences.contains(KEY_ENABLED)) {
            bootPreferences.getBoolean(KEY_ENABLED, false)
        } else {
            synchronized(activationLock) {
                when {
                    bootPreferences.contains(KEY_ENABLED) -> bootPreferences.getBoolean(KEY_ENABLED, false)
                    !credentialsAvailable() -> false
                    // A missing boot file after migration is not a fresh installation.
                    preferences.contains(KEY_ENABLED_MOVED) -> false
                    else -> preferences.getBoolean(KEY_ENABLED, true).also { persistEnabled(it) }
                }
            }
        }
    } catch (_: RuntimeException) {
        // Unreadable or malformed activation state must never authorize a rejection.
        false
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(activationLock) { persistEnabled(enabled) }
    }

    private fun persistEnabled(enabled: Boolean) {
        bootPreferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
        // Do not leave two live switches. The migration marker also prevents an old
        // default-on value from being re-imported if the boot file becomes unreadable.
        if (credentialsAvailable() && !preferences.contains(KEY_ENABLED_MOVED)) {
            preferences.edit().remove(KEY_ENABLED).putBoolean(KEY_ENABLED_MOVED, true).apply()
        }
    }

    /** One atomic update. Elapsed time includes deep sleep and is immune to clock changes. */
    fun markEmergencyCall(timestampMillis: Long) {
        val remaining = remainingByWallClock(timestampMillis, System.currentTimeMillis())
        bootPreferences.edit()
            .putLong(KEY_EMERGENCY_CALL_AT, timestampMillis)
            .putLong(KEY_EMERGENCY_DEADLINE, SystemClock.elapsedRealtime() + remaining)
            .putInt(KEY_EMERGENCY_BOOT, bootId)
            .apply()
    }

    fun emergencyRemainingMillis(): Long {
        val calledAt = bootPreferences.getLong(KEY_EMERGENCY_CALL_AT, 0L)
        if (calledAt <= 0L) return 0L
        val deadline = bootPreferences.getLong(KEY_EMERGENCY_DEADLINE, 0L)
        val previousBoot = bootPreferences.getInt(KEY_EMERGENCY_BOOT, -1)
        val elapsed = SystemClock.elapsedRealtime()
        if (deadline > 0L && previousBoot == bootId) {
            return (deadline - elapsed).coerceIn(0L, EMERGENCY_CALLBACK_WINDOW_MS)
        }
        // Older versions only recorded the wall clock. If a reboot is confirmed, the call
        // predates this boot, so even a clock reset cannot extend the pause indefinitely.
        val remaining = remainingByWallClock(calledAt, System.currentTimeMillis())
        return if (previousBoot >= 0 && bootId >= 0 && previousBoot != bootId) {
            minOf(remaining, (EMERGENCY_CALLBACK_WINDOW_MS - elapsed).coerceAtLeast(0L))
        } else {
            remaining
        }
    }

    private fun remainingByWallClock(calledAt: Long, now: Long): Long {
        val age = (now - calledAt).coerceIn(0L, EMERGENCY_CALLBACK_WINDOW_MS)
        return EMERGENCY_CALLBACK_WINDOW_MS - age
    }

    fun emergencyCallbackWindowEndsAt(): Long {
        val remaining = emergencyRemainingMillis()
        return if (remaining > 0L) System.currentTimeMillis() + remaining else 0L
    }

    fun isInEmergencyCallbackWindow(): Boolean = emergencyRemainingMillis() > 0L

    /** Query a specific historical wall-clock instant. Live decisions use elapsed time above. */
    fun isInEmergencyCallbackWindow(now: Long): Boolean {
        val calledAt = bootPreferences.getLong(KEY_EMERGENCY_CALL_AT, 0L)
        return calledAt != 0L && now - calledAt in 0 until EMERGENCY_CALLBACK_WINDOW_MS
    }

    fun endEmergencyCallbackWindow() {
        bootPreferences.edit()
            .remove(KEY_EMERGENCY_CALL_AT)
            .remove(KEY_EMERGENCY_DEADLINE)
            .remove(KEY_EMERGENCY_BOOT)
            .apply()
    }

    /** WhatsApp calls are blocked only while both the master switch and this switch are on. */
    fun isWhatsAppBlockingActive(): Boolean = isEnabled() && isWhatsAppBlockingEnabled()

    fun isWhatsAppBlockingEnabled(): Boolean = preferences.getBoolean(KEY_WHATSAPP_ENABLED, true)

    fun setWhatsAppBlockingEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_WHATSAPP_ENABLED, enabled).apply()
    }

    /**
     * Mutes every ringtone while music plays; needs the notification listener to be connected.
     * Never during the emergency callback window, so emergency services can always ring.
     */
    fun isQuietWithMusicActive(): Boolean =
        isEnabled() && isQuietWithMusicEnabled() && !isInEmergencyCallbackWindow()

    fun isQuietWithMusicEnabled(): Boolean = preferences.getBoolean(KEY_QUIET_WITH_MUSIC, false)

    fun setQuietWithMusicEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_QUIET_WITH_MUSIC, enabled).apply()
    }

    /** Timestamp the detection, not the eventual disk write. All stores share a single FIFO. */
    fun enqueueBlockedCall(
        number: String,
        reason: DecisionReason,
        label: String = "",
        timestamp: Long = System.currentTimeMillis(),
        eventId: String = "",
    ) {
        val event = BlockEvent(timestamp, number, reason, label, eventId)
        enqueueHistoryChange { appendEvent(event) }
    }

    /** Synchronous variant for callers already off the main thread, including tests. */
    fun recordBlockedCall(number: String, reason: DecisionReason, label: String = "") {
        val event = BlockEvent(System.currentTimeMillis(), number, reason, label)
        historyWriter.submit { appendEvent(event) }.get()
    }

    fun updateWhatsAppEvent(eventId: String, reason: DecisionReason, label: String) {
        if (eventId.isEmpty()) return
        enqueueHistoryChange {
            val events = readHistoryInternal().toMutableList()
            val index = events.indexOfFirst { it.eventId == eventId }
            // An event cleared by the user or evicted from the history must stay gone.
            if (index < 0) return@enqueueHistoryChange
            events[index] = events[index].copy(reason = reason, label = label)
            writeHistory(events)
        }
    }

    private fun enqueueHistoryChange(change: () -> Unit) {
        historyWriter.execute {
            try {
                change()
            } catch (_: RuntimeException) {
                // Storage failure must not bring down the phone or WhatsApp service. Avoid
                // logging the exception, which may include phone numbers or caller labels.
                Log.w(TAG, "Could not update call history")
            }
        }
    }

    private fun appendEvent(event: BlockEvent) {
        val events = readHistoryInternal().toMutableList()
        events.add(0, event)
        if (events.size > MAX_HISTORY_ITEMS) events.removeAt(events.lastIndex)
        writeHistory(events)
    }

    private fun writeHistory(events: List<BlockEvent>) {
        val array = JSONArray()
        for (event in events) {
            val item = JSONObject()
                .put(JSON_TIME, event.timestamp)
                .put(JSON_NUMBER, event.number)
                .put(JSON_REASON, event.reason.name)
            if (event.label.isNotEmpty()) item.put(JSON_LABEL, event.label)
            if (event.eventId.isNotEmpty()) item.put(JSON_EVENT_ID, event.eventId)
            array.put(item)
        }
        if (!preferences.edit().putString(KEY_HISTORY, array.toString()).commit()) {
            Log.w(TAG, "Could not persist call history")
        }
    }

    fun registerChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        // Complete a possible first-run import before subscribing to settings changes.
        isEnabled()
        preferences.registerOnSharedPreferenceChangeListener(listener)
        bootPreferences.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        preferences.unregisterOnSharedPreferenceChangeListener(listener)
        bootPreferences.unregisterOnSharedPreferenceChangeListener(listener)
    }

    /** Reads a single immutable string snapshot without waiting on the writer. */
    fun history(limit: Int = MAX_HISTORY_ITEMS): List<BlockEvent> =
        readHistoryInternal(limit.coerceIn(0, MAX_HISTORY_ITEMS))

    // The single writer is off the UI thread. Only report success after the deletion commits.
    @android.annotation.SuppressLint("ApplySharedPref")
    fun clearHistory(onFailure: () -> Unit = {}, onComplete: () -> Unit = {}) {
        historyWriter.execute {
            val cleared = try {
                preferences.edit().remove(KEY_HISTORY).commit()
            } catch (_: RuntimeException) {
                false
            }
            Handler(Looper.getMainLooper()).post {
                if (cleared) onComplete() else onFailure()
            }
        }
    }

    private fun readHistoryInternal(limit: Int = MAX_HISTORY_ITEMS): List<BlockEvent> {
        val array = try {
            val raw = preferences.getString(KEY_HISTORY, null) ?: return emptyList()
            JSONArray(raw)
        } catch (_: JSONException) {
            return emptyList()
        } catch (_: ClassCastException) {
            return emptyList()
        }
        return buildList {
            for (index in 0 until array.length()) {
                if (size == limit) break
                val item = array.optJSONObject(index) ?: continue
                val time = item.optLong(JSON_TIME, -1L)
                if (time < 0L) continue
                val reasonName = item.optString(JSON_REASON)
                val reason = DecisionReason.entries.firstOrNull { it.name == reasonName }
                    ?: DecisionReason.BLOCK_UNLISTED
                add(
                    BlockEvent(
                        timestamp = time,
                        number = item.optString(JSON_NUMBER),
                        reason = reason,
                        label = item.optString(JSON_LABEL),
                        eventId = item.optString(JSON_EVENT_ID),
                    ),
                )
            }
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "local_call_rules"
        private const val BOOT_PREFERENCES_NAME = "boot_state"
        private val activationLock = Any()
        private const val KEY_ENABLED = "enabled"
        private const val KEY_ENABLED_MOVED = "enabled_moved_to_boot"
        private const val KEY_EMERGENCY_CALL_AT = "emergency_call_at"
        private const val KEY_EMERGENCY_DEADLINE = "emergency_deadline_elapsed"
        private const val KEY_EMERGENCY_BOOT = "emergency_boot_count"
        private val processBootToken by lazy { Random.nextInt(Int.MIN_VALUE, -1) }

        /** Android's default for its own blocking (KEY_DURATION_BLOCKING_DISABLED_AFTER_EMERGENCY_INT). */
        const val EMERGENCY_CALLBACK_WINDOW_MS = 2 * 60 * 60 * 1000L
        const val KEY_HISTORY = "blocked_history"
        private const val KEY_WHATSAPP_ENABLED = "whatsapp_block_enabled"
        private const val KEY_QUIET_WITH_MUSIC = "quiet_with_music"
        private const val JSON_TIME = "time"
        private const val JSON_NUMBER = "number"
        private const val JSON_REASON = "reason"
        private const val JSON_LABEL = "label"
        private const val JSON_EVENT_ID = "event_id"
        private const val MAX_HISTORY_ITEMS = 100
        private const val TAG = "RuleStore"
        private val historyWriter = Executors.newSingleThreadExecutor()
    }
}
