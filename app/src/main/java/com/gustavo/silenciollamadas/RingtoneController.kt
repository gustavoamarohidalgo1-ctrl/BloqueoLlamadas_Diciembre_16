package com.gustavo.silenciollamadas

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService.HINT_HOST_DISABLE_CALL_EFFECTS
import android.service.notification.NotificationListenerService.HINT_HOST_DISABLE_EFFECTS

/**
 * One owner for the listener's global ringtone hint. Never changes volume, audio mode,
 * playback or audio focus. All transitions run on the main looper.
 */
internal class RingtoneController(
    context: Context,
    private val store: RuleStore,
    private val readHints: (() -> Int)? = null,
    private val requestSilence: (Boolean) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val mainExecutor = context.mainExecutor
    private val audio = context.getSystemService(AudioManager::class.java)
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SilencioDeLlamadas:release")
        ?.apply { setReferenceCounted(false) }

    private var allowed = false
    // Our request is independent of the combined hints of all notification listeners.
    private var requested = false
    private var requestFailed = false
    private var hintRetries = 0
    private var pauseUntil = 0L
    private var callUntil = 0L
    private var observing = false
    private var playing = false
    private var musicUntil = 0L
    private var ringingUntil = 0L
    private var nextMusicCheck = 0L
    private var removeModeListener: (() -> Unit)? = null

    private val expirePause = Runnable { settingsChanged() }
    private val expireCall = Runnable { setCallDeadline(0L) }
    private val checkMusic = Runnable { sampleMusic() }
    private val expireMusic = Runnable { checkStoppedMusic() }
    private val verifyHint = Runnable {
        val previous = requested
        expireIfDue()
        if (previous != requested) return@Runnable
        // On release we only retry an explicit error. Another listener can keep its own hint.
        if (!requestFailed) {
            val aggregate = readHints?.let { runCatching(it).getOrNull() }
            if (aggregate != null && aggregate and SILENCE_MASK != 0) return@Runnable
        }
        hintRetries++
        sendHint()
    }
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!observing) return
            sampleMusic()
            // Some devices publish a player change just before the music stream goes idle.
            handler.removeCallbacks(checkMusic)
            handler.postDelayed(checkMusic, MUSIC_RECHECK_MS)
        }
    }

    fun settingsChanged() {
        handler.removeCallbacks(expirePause)
        val remaining = store.emergencyRemainingMillis()
        allowed = store.isEnabled() && remaining == 0L
        pauseUntil = if (remaining > 0L) SystemClock.elapsedRealtime() + remaining else 0L
        if (remaining > 0) handler.postDelayed(expirePause, remaining)
        if (!allowed || !store.isWhatsAppBlockingEnabled()) {
            handler.removeCallbacks(expireCall)
            callUntil = 0L
        }

        if (allowed && store.isQuietWithMusicEnabled() && audio != null) {
            if (!observing) {
                try {
                    audio.registerAudioPlaybackCallback(playback, handler)
                    observing = true
                } catch (_: RuntimeException) {
                    // A vendor may deny playback callbacks. Do not leave a permanent mute.
                }
            }
            if (observing) sampleMusic()
        } else {
            stopObserving()
        }
        applyEffects()
        releaseIfIdle()
    }

    /** The caller supplies the latest fixed deadline of all still ringing sessions. */
    fun setCallDeadline(until: Long, tail: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val next = when {
            !allowed -> 0L
            until > now -> until
            tail && callUntil > now -> minOf(callUntil, now + CALL_TAIL_MS)
            else -> 0L
        }
        if (next == callUntil) return
        handler.removeCallbacks(expireCall)
        callUntil = next
        applyEffects()
        if (next > now) {
            handler.postDelayed(expireCall, next - now)
            if (tail) holdBriefly(next - now)
        }
        releaseIfIdle()
    }

    /** Also check monotonic deadlines on wake, as Handler delays exclude deep sleep. */
    fun expireIfDue() {
        if (callUntil == 0L && !observing && pauseUntil == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (pauseUntil != 0L && now >= pauseUntil) settingsChanged()
        if (callUntil != 0L && now >= callUntil) setCallDeadline(0L)
        if (musicUntil != 0L && now >= musicUntil) checkStoppedMusic()
        // Reconcile on wake without querying audio on every notification.
        if (observing && now >= nextMusicCheck) sampleMusic()
    }

    fun onHintsChanged(hints: Int) {
        if (!requested) return
        if (hints and SILENCE_MASK == 0) {
            scheduleHintCheck()
        } else if (!requestFailed) {
            handler.removeCallbacks(verifyHint)
        }
    }

    private fun musicPlaying(): Boolean = try {
        audio?.isMusicActive == true
    } catch (_: RuntimeException) {
        false
    }

    private fun sampleMusic() {
        if (!observing) return
        nextMusicCheck = SystemClock.elapsedRealtime() + MUSIC_RECOVERY_MS
        if (musicPlaying()) {
            trackPlayback()
        } else if (playing) {
            // Measure from the transition to paused, even after hours without a playback event.
            playing = false
            handler.removeCallbacks(checkMusic)
            val now = SystemClock.elapsedRealtime()
            musicUntil = now + MUSIC_TAIL_MS
            ringingUntil = now + MAX_RING_MS
            handler.postDelayed(expireMusic, MUSIC_TAIL_MS)
            holdBriefly(MUSIC_TAIL_MS)
        }
        applyEffects()
    }

    private fun trackPlayback() {
        if (!playing) {
            playing = true
            clearMusicTimer()
            releaseIfIdle()
        }
        // No alarm or wake lock. Only check for a lost stop callback while playback is active.
        if (!handler.hasCallbacks(checkMusic)) handler.postDelayed(checkMusic, PLAYBACK_WATCHDOG_MS)
    }

    private fun checkStoppedMusic() {
        handler.removeCallbacks(expireMusic)
        val now = SystemClock.elapsedRealtime()
        if (observing && musicPlaying()) {
            trackPlayback()
        } else if (observing && now < ringingUntil && now - musicUntil <= MAX_CHECK_DELAY_MS &&
            runCatching { audio?.mode }.getOrNull() == AudioManager.MODE_RINGTONE
        ) {
            // A call may have paused the player. Observe mode changes only during this extension.
            watchRingingMode()
            val delay = if (removeModeListener == null) RING_RECHECK_MS else MUSIC_RECOVERY_MS
            musicUntil = minOf(now + delay, ringingUntil)
            handler.postDelayed(expireMusic, musicUntil - now)
            releaseIfIdle()
            return
        } else {
            clearMusicTimer()
        }
        applyEffects()
        releaseIfIdle()
    }

    private fun watchRingingMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || audio == null || removeModeListener != null) return
        try {
            val listener = AudioManager.OnModeChangedListener { mode ->
                if (mode != AudioManager.MODE_RINGTONE && removeModeListener != null) checkStoppedMusic()
            }
            audio.addOnModeChangedListener(mainExecutor, listener)
            removeModeListener = { audio.removeOnModeChangedListener(listener) }
        } catch (_: RuntimeException) {
            // Retain the bounded one-second fallback if registration is unavailable.
        }
    }

    private fun clearMusicTimer() {
        handler.removeCallbacks(expireMusic)
        removeModeListener?.let { runCatching(it) }
        removeModeListener = null
        musicUntil = 0L
        ringingUntil = 0L
    }

    private fun applyEffects() {
        val now = SystemClock.elapsedRealtime()
        val suppress = allowed && (callUntil > now || playing || musicUntil > now)
        if (suppress == requested) return
        handler.removeCallbacks(verifyHint)
        requested = suppress
        hintRetries = 0
        sendHint()
    }

    private fun sendHint() {
        requestFailed = try {
            requestSilence(requested)
            false
        } catch (_: RuntimeException) {
            true
        }
        if (requestFailed || (requested && readHints != null)) scheduleHintCheck()
    }

    private fun scheduleHintCheck() {
        // Limit retries for the entire uninterrupted request, even under repeated hint changes.
        if (hintRetries >= HINT_RETRY_MS.size || handler.hasCallbacks(verifyHint)) return
        handler.postDelayed(verifyHint, HINT_RETRY_MS[hintRetries])
    }

    private fun holdBriefly(duration: Long) {
        try {
            wakeLock?.acquire(duration + 1_000L)
        } catch (_: RuntimeException) {
            // The next callback also checks elapsed time.
        }
    }

    private fun releaseIfIdle() {
        if (handler.hasCallbacks(expireMusic) || handler.hasCallbacks(expireCall)) return
        try {
            if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (_: RuntimeException) {
            // The timeout may already have released it.
        }
    }

    private fun stopObserving() {
        if (observing) {
            observing = false
            runCatching { audio?.unregisterAudioPlaybackCallback(playback) }
        }
        handler.removeCallbacks(checkMusic)
        playing = false
        clearMusicTimer()
    }

    fun close(connected: Boolean = true) {
        allowed = false
        handler.removeCallbacksAndMessages(null)
        stopObserving()
        callUntil = 0L
        pauseUntil = 0L
        // Once disconnected, Android owns cleanup. Calling requestListenerHints is invalid.
        val shouldRelease = connected && (requested || requestFailed)
        requested = false
        requestFailed = false
        hintRetries = 0
        if (shouldRelease) runCatching { requestSilence(false) }
        releaseIfIdle()
    }

    companion object {
        const val MAX_RING_MS = 75_000L
        private const val CALL_TAIL_MS = 2_000L
        private const val MUSIC_TAIL_MS = 4_000L
        private const val MUSIC_RECHECK_MS = 800L
        private const val MUSIC_RECOVERY_MS = 5_000L
        private const val PLAYBACK_WATCHDOG_MS = 15_000L
        private const val RING_RECHECK_MS = 1_000L
        private const val MAX_CHECK_DELAY_MS = 4_000L
        private const val SILENCE_MASK = HINT_HOST_DISABLE_CALL_EFFECTS or HINT_HOST_DISABLE_EFFECTS
        private val HINT_RETRY_MS = longArrayOf(250L, 1_000L)
    }
}

