package com.gustavo.silenciollamadas

import android.app.Application
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService.HINT_HOST_DISABLE_CALL_EFFECTS
import android.service.notification.NotificationListenerService.HINT_HOST_DISABLE_EFFECTS
import android.service.notification.NotificationListenerService.HINT_HOST_DISABLE_NOTIFICATION_EFFECTS
import java.time.Duration
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** Exercise hint delivery, playback and real-time limits independently of WhatsApp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30, 31, 35, 36, 37])
class RingtoneControllerTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val audio get() = app.getSystemService(AudioManager::class.java)!!
    private val store by lazy { RuleStore(app) }
    private val requests = mutableListOf<Boolean>()
    private var hints = 0
    private var ignored = false
    private var failNext = false
    private val controller by lazy {
        RingtoneController(app, store, readHints = { hints }) { mute ->
            requests.add(mute)
            if (failNext) {
                failNext = false
                throw IllegalStateException("Servicio temporalmente no disponible")
            }
            if (!ignored) hints = if (mute) HINT_HOST_DISABLE_CALL_EFFECTS else 0
        }
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, MILLISECONDS)

    private fun startMusic() {
        store.setQuietWithMusicEnabled(true)
        shadowOf(audio).setIsMusicActive(true)
        controller.settingsChanged()
    }

    private fun pauseForRinging() {
        shadowOf(audio).setIsMusicActive(false)
        audio.mode = AudioManager.MODE_RINGTONE
        shadowOf(audio).setActivePlaybackConfigurationsFor(emptyList(), true)
        advance(4_100)
        assertEquals(listOf(true), requests)
    }

    @After fun stop() = controller.close()

    @Test fun silencioIgnoradoSinAvisoTieneDosReintentosComoMaximo() {
        ignored = true
        startMusic()
        advance(3_000)
        assertEquals(listOf(true, true, true), requests)
        repeat(10) {
            controller.onHintsChanged(0)
            advance(1_000)
        }
        assertEquals(3, requests.size)
        store.setEnabled(false)
        controller.settingsChanged()
        advance(30_000)
        assertEquals(listOf(true, true, true, false), requests)
    }

    @Test fun recuperaUnFalloAlPedirSilencioYAlRetirarlo() {
        failNext = true
        startMusic()
        advance(1_500)
        assertEquals(listOf(true, true), requests)
        failNext = true
        store.setEnabled(false)
        controller.settingsChanged()
        advance(1_500)
        assertEquals(listOf(true, true, false, false), requests)
        assertEquals(0, hints)
    }

    @Test fun recuperaSoloLaPerdidaDelIndicadorDeLlamadas() {
        startMusic()
        advance(1_500)
        hints = HINT_HOST_DISABLE_EFFECTS
        controller.onHintsChanged(hints)
        advance(1_500)
        assertEquals(listOf(true), requests)
        hints = HINT_HOST_DISABLE_NOTIFICATION_EFFECTS
        controller.onHintsChanged(hints)
        advance(1_500)
        assertEquals(listOf(true, true), requests)
        store.setEnabled(false)
        controller.settingsChanged()
        controller.onHintsChanged(HINT_HOST_DISABLE_CALL_EFFECTS)
        advance(2_000)
        assertEquals(listOf(true, true, false), requests)
    }

    @Test fun laConfirmacionCancelaUnReintentoPendiente() {
        startMusic()
        controller.onHintsChanged(0)
        controller.onHintsChanged(HINT_HOST_DISABLE_CALL_EFFECTS)
        advance(2_000)
        assertEquals(listOf(true), requests)
    }

    @Test fun unaPausaSinAvisoSeDetectaSinOtrasNotificaciones() {
        startMusic()
        shadowOf(audio).setIsMusicActive(false)
        advance(15_100)
        assertEquals(listOf(true), requests)
        advance(4_100)
        assertEquals(listOf(true, false), requests)
        advance(60_000)
        assertEquals(2, requests.size)
    }

    @Test fun noHayPeticionesTrasDesconectarYSeRecuperaAlVolver() {
        ignored = true
        startMusic()
        controller.close(connected = false)
        controller.onHintsChanged(0)
        advance(60_000)
        assertEquals(listOf(true), requests)
        ignored = false
        controller.settingsChanged()
        advance(2_000)
        controller.close()
        assertEquals(listOf(true, true, false), requests)
    }

    @Test fun unaLlamadaVencidaDuranteElSuenoNoReactivaElSilencio() {
        ignored = true
        controller.settingsChanged()
        controller.setCallDeadline(SystemClock.elapsedRealtime() + 5_000L)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(30))
        controller.expireIfDue()
        advance(6_000)
        assertEquals(listOf(true, false), requests)
    }

    @Test fun elModoTimbreTieneLimiteInclusoSiNuncaVuelveAlModoNormal() {
        startMusic()
        pauseForRinging()
        advance(70_000)
        assertEquals(listOf(true), requests)
        advance(1_000)
        assertEquals(listOf(true, false), requests)
    }

    @Test @Config(sdk = [31, 35, 36, 37])
    fun elCambioDeModoRetiraElSilencioSinEsperarAlTemporizador() {
        startMusic()
        pauseForRinging()
        audio.mode = AudioManager.MODE_NORMAL
        advance(100)
        assertEquals(listOf(true, false), requests)
    }

    @Test fun unaEmergenciaCancelaUnReintentoDeSilencio() {
        ignored = true
        startMusic()
        store.markEmergencyCall(System.currentTimeMillis())
        controller.settingsChanged()
        controller.onHintsChanged(0)
        advance(60_000)
        assertEquals(listOf(true, false), requests)
    }
}
