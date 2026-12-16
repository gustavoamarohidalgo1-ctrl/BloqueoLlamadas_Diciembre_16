package com.gustavo.silenciollamadas

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.Call
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationListenerService
import org.robolectric.util.ReflectionHelpers

/** Simulated Android components, local actions only. All phone numbers are synthetic inputs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30, 31, 35, 36, 37])
class ProtectionTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = RuleStore(app)
    private val mute = NotificationListenerService.HINT_HOST_DISABLE_CALL_EFFECTS
    private val action = "revision.DECLINE"
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, MILLISECONDS)
    private fun sent() = shadowOf(app).broadcastIntents.count { it.action == action }
    private fun listener() = Robolectric.buildService(WhatsAppCallBlockerService::class.java).create().get()
    @Suppress("DEPRECATION")
    private fun sbn(button: Boolean = false, missed: Boolean = false, name: String = "Ejemplo",
        id: Int = 55, pkg: String = "com.whatsapp", personKey: String? = null, token: Int = 1,
        postedAt: Long = System.currentTimeMillis(),
    ): StatusBarNotification {
        val b = Notification.Builder(app, "voip_notification_11")
            .setCategory(if (missed) Notification.CATEGORY_MISSED_CALL else Notification.CATEGORY_CALL)
            .setContentTitle(name)
            .setContentText(if (missed) "Llamada perdida" else "Llamada de voz entrante")
            .setOngoing(!missed)
        if (button) {
            val pi = PendingIntent.getBroadcast(app, token,
                Intent(action).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Rechazar", pi).build())
        }
        val notification = b.build()
        if (personKey != null) {
            notification.extras.putParcelable("android.callPerson", Person.Builder().setKey(personKey).setName(name).build())
        }
        return StatusBarNotification(pkg, pkg, id, null, 10001, 10,
            0, notification, Process.myUserHandle(), postedAt)
    }
    // Wait for all operations queued before this point without sleeps or disk polling.
    private val writer get() = ReflectionHelpers.getStaticField<ExecutorService>(
        RuleStore::class.java, "historyWriter",
    )
    @After fun flushWrites() {
        writer.submit {}.get(5, TimeUnit.SECONDS)
    }
    private fun waitHistory(): BlockEvent {
        flushWrites()
        return store.history().first()
    }
    private fun details(direction: Int, number: String): Call.Details {
        val d = Shadow.newInstanceOf(Call.Details::class.java)
        ReflectionHelpers.setField(d, "mCallDirection", direction)
        ReflectionHelpers.setField(d, "mHandle", Uri.parse("tel:" + number))
        ReflectionHelpers.setField(d, "mHandlePresentation", TelecomManager.PRESENTATION_ALLOWED)
        assertEquals(direction, d.callDirection)
        assertEquals(number, d.handle.schemeSpecificPart)
        return d
    }

    @Test fun bloqueoTotalDeFabricaInclusoParaContacto() {
        val c = store.readConfig()
        assertTrue(c.enabled && c.blockAll && c.blockUnlisted)
        assertTrue(c.allowedNumbers.isEmpty() && c.blockedNumbers.isEmpty() && c.blockedPrefixes.isEmpty())
        assertEquals(DecisionReason.BLOCK_ALL, RuleEngine.evaluate("912345678", c, isSavedContact = true).reason)
    }

    @Test fun servicioRechazaNumeroOrdinarioPeroPermiteDurantePausa() {
        val s = Robolectric.buildService(CallBlockerService::class.java).create().get()
        val d = details(Call.Details.DIRECTION_INCOMING, "912345678")
        s.onScreenCall(d)
        val reply = shadowOf(s).lastRespondToCallInput.get().callResponse
        assertTrue(reply.disallowCall && reply.rejectCall && reply.skipNotification)
        assertEquals(DecisionReason.BLOCK_ALL, waitHistory().reason)
        store.markEmergencyCall(System.currentTimeMillis())
        s.onScreenCall(d)
        assertFalse(shadowOf(s).lastRespondToCallInput.get().callResponse.disallowCall)
    }

    @Test fun relojCivilAlteradoNoAcortaLaPausaDelMismoArranque() {
        store.markEmergencyCall(System.currentTimeMillis())
        val boot = app.createDeviceProtectedStorageContext().getSharedPreferences("boot_state", 0)
        boot.edit().putLong("emergency_call_at", System.currentTimeMillis() + 3_600_000L).apply()
        advance(1_000)
        assertTrue(store.emergencyRemainingMillis() in 7_198_000L..7_199_000L)
        boot.edit().putLong("emergency_call_at", 1_000L).apply()
        assertTrue(store.isInEmergencyCallbackWindow())
        advance(RuleStore.EMERGENCY_CALLBACK_WINDOW_MS)
        assertFalse(store.isInEmergencyCallbackWindow())
    }

    @Test fun duranteLaPausaSoloSeEnviaRechazoSinSilenciarElTelefono() {
        store.markEmergencyCall(System.currentTimeMillis())
        store.setQuietWithMusicEnabled(true)
        assertTrue(store.isInEmergencyCallbackWindow())
        assertFalse(store.isQuietWithMusicActive())
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn(button = true))
        assertEquals(1, sent())
        assertEquals(0, s.currentListenerHints)
        waitHistory()
        s.onDestroy()
    }

    @Test fun sinBotonSoloSeRegistraDeteccion() {
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn())
        assertEquals(DecisionReason.WHATSAPP_VOICE_DETECTED, waitHistory().reason)
        assertEquals(0, sent())
        s.onDestroy()
    }

    @Test fun alConectarSeConservanAvisosAnteriores() {
        val s = listener()
        shadowOf(s).addActiveNotification(sbn(missed = true))
        assertEquals(1, s.activeNotifications.size)
        s.onListenerConnected()
        assertEquals(1, s.activeNotifications.size)
        assertTrue(store.history().isEmpty())
        s.onDestroy()
    }

    @Test fun botonDesdeElInicioGeneraCuatroEnviosSiSigueActiva() {
        val s = listener()
        s.onListenerConnected()
        val n = sbn(button = true)
        shadowOf(s).addActiveNotification(n)
        s.onNotificationPosted(n)
        assertEquals(1, sent())
        advance(8_100)
        assertEquals(4, sent())
        waitHistory()
        s.onDestroy()
    }

    @Test fun botonTardioSeUsaDeInmediatoYSeActualizaUnaSolaEntrada() {
        val s = listener()
        s.onListenerConnected()
        val first = sbn()
        s.onNotificationPosted(first)
        assertEquals(DecisionReason.WHATSAPP_VOICE_DETECTED, waitHistory().reason)
        advance(500)
        val second = sbn(button = true)
        assertEquals(first.key, second.key)
        shadowOf(s).addActiveNotification(second)
        s.onNotificationPosted(second)
        assertEquals(1, sent())
        advance(1_499)
        assertEquals(1, sent())
        advance(1)
        assertEquals(2, sent())
        advance(6_501)
        assertEquals(4, sent())
        flushWrites()
        assertEquals(1, store.history().size)
        assertEquals(DecisionReason.WHATSAPP_VOICE, waitHistory().reason)
        s.onDestroy()
    }

    @Test fun nombreTardioPermiteRetirarSoloElAvisoRelacionado() {
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn(name = ""))
        val completed = sbn(button = true)
        s.onNotificationPosted(completed)
        s.onNotificationRemoved(completed)
        val missed = sbn(missed = true, id = 88)
        shadowOf(s).addActiveNotification(missed)
        s.onNotificationPosted(missed)
        assertTrue(s.activeNotifications.isEmpty())
        assertEquals("Ejemplo", waitHistory().label)
        assertEquals(1, store.history().size)
        s.onDestroy()
    }

    @Test fun botonTrasOchoSegundosConservaSusReintentosSinExtenderElLimite() {
        val s = listener()
        s.onListenerConnected()
        val empty = sbn()
        shadowOf(s).addActiveNotification(empty)
        s.onNotificationPosted(empty)
        advance(9_000)
        assertEquals(0, sent())
        val call = sbn(button = true)
        // The shadow appends to a list. Model Android replacing the single active row,
        // without delivering a removal callback to our listener.
        s.cancelNotification(empty.key)
        shadowOf(s).addActiveNotification(call)
        assertEquals(1, s.activeNotifications.size)
        s.onNotificationPosted(call)
        advance(8_001)
        assertEquals(4, sent())
        advance(58_000)
        assertEquals(0, s.currentListenerHints)
        assertEquals(4, sent())
        assertEquals(DecisionReason.WHATSAPP_VOICE, waitHistory().reason)
        assertEquals(1, store.history().size)
        s.onDestroy()
    }

    @Test fun otroContactoEnLaMismaNotificacionNoHeredaIntentosAgotados() {
        val s = listener()
        s.onListenerConnected()
        val first = sbn(button = true, name = "Alex", personKey = "a")
        shadowOf(s).addActiveNotification(first)
        s.onNotificationPosted(first)
        advance(8_100)
        assertEquals(4, sent())
        // Fix both post times to the same value. Advancing the simulated looper
        // cannot guarantee any progress on the host machine's wall clock.
        val second = sbn(button = true, name = "Alex", personKey = "b", token = 2, postedAt = first.postTime)
        assertEquals(first.key, second.key)
        s.cancelNotification(first.key)
        shadowOf(s).addActiveNotification(second)
        assertEquals(1, s.activeNotifications.size)
        s.onNotificationPosted(second)
        assertEquals(5, sent())
        // A delayed removal of the old notice must not cancel the second call.
        s.onNotificationRemoved(first)
        advance(1_501)
        assertEquals(6, sent())
        s.cancelNotification(second.key)
        s.onNotificationRemoved(second)
        advance(8_000)
        assertEquals(6, sent())
        assertEquals(0, s.currentListenerHints)
        flushWrites()
        assertEquals(2, store.history().size)
        assertNotEquals(store.history()[0].eventId, store.history()[1].eventId)
        s.onDestroy()
    }

    @Test fun soloActualizarNombreOBotonNoRenuevaUnaLlamada() {
        val s = listener()
        s.onListenerConnected()
        val call = sbn(button = true, personKey = "a")
        shadowOf(s).addActiveNotification(call)
        s.onNotificationPosted(call)
        advance(8_100)
        repeat(10) { i ->
            s.onNotificationPosted(sbn(button = true, name = "Nombre $i", personKey = "a", token = i + 2))
        }
        assertEquals(4, sent())
        flushWrites()
        assertEquals(1, store.history().size)
        s.onDestroy()
    }

    @Test fun avisoClasicoConPersonaDistingueDosContactosDelMismoNombre() {
        val s = listener()
        s.onListenerConnected()
        val call = sbn(button = true, name = "Alex", personKey = "primero")
        s.onNotificationPosted(call)
        s.onNotificationRemoved(call)
        for ((id, key) in listOf(91 to "otro", 92 to "primero")) {
            val missed = sbn(missed = true, name = "Alex", id = id)
            val person = Person.Builder().setKey(key).setName("Alex").build()
            missed.notification.extras.putParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, arrayListOf(person))
            shadowOf(s).addActiveNotification(missed)
            s.onNotificationPosted(missed)
        }
        assertEquals(listOf(91), s.activeNotifications.map { it.id })
        s.onDestroy()
    }

    @Test fun tituloPrivadoUHomónimoNoRetiraLaPerdidaDeOtraPersona() {
        val s = listener()
        s.onListenerConnected()
        fun completed(name: String, id: Int, person: String?) {
            val call = sbn(button = true, name = name, id = id, personKey = person)
            s.onNotificationPosted(call)
            s.onNotificationRemoved(call)
        }
        fun missed(name: String, id: Int, person: String?) {
            val notice = sbn(missed = true, name = name, id = id, personKey = person)
            shadowOf(s).addActiveNotification(notice)
            s.onNotificationPosted(notice)
        }
        completed("WhatsApp", 1, null)
        missed("WhatsApp", 2, null)
        completed("Alex", 3, "a")
        missed("Alex", 4, "b")
        missed("Alex", 5, "a")
        completed("Alex", 6, "c")
        missed("Alex", 7, null)
        assertEquals(setOf(2, 4, 7), s.activeNotifications.map { it.id }.toSet())
        flushWrites()
        assertEquals("", store.history().last().label)
        s.onDestroy()
    }

    @Test fun alReactivarSoloSeProcesaLaEntrantePresenteYUnaVez() {
        for (general in listOf(true, false)) {
            fun enabled(on: Boolean) {
                if (general) store.setEnabled(on) else store.setWhatsAppBlockingEnabled(on)
                advance(0)
            }
            enabled(false)
            val s = listener()
            s.onListenerConnected()
            val initial = sent()
            val call = sbn(button = true)
            val active = sbn(button = true, id = 56)
            active.notification.extras.putBoolean(Notification.EXTRA_SHOW_CHRONOMETER, true)
            for (n in listOf(call, active, sbn(missed = true, id = 57))) {
                shadowOf(s).addActiveNotification(n)
                s.onNotificationPosted(n)
            }
            assertEquals(initial, sent())
            enabled(true)
            assertEquals(initial + 1, sent())
            assertEquals(3, s.activeNotifications.size)
            store.setQuietWithMusicEnabled(general)
            advance(0)
            assertEquals(initial + 1, sent())
            s.onDestroy()
        }
    }

    @Test fun desconexionConPermisoSolicitaUnaSolaRecuperacionYRespetaLaRevocacion() {
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java)!!)
        val component = WhatsAppCallBlockerService.componentName(app)
        manager.setNotificationListenerAccessGranted(component, true)
        val s = listener()
        s.onListenerConnected()
        s.onListenerDisconnected()
        advance(1_600)
        assertEquals(1, ShadowNotificationListenerService.getRebindRequestCount())
        s.onListenerConnected()
        s.onListenerDisconnected()
        advance(61_000)
        assertEquals(1, ShadowNotificationListenerService.getRebindRequestCount())
        s.onListenerConnected()
        s.onListenerDisconnected()
        manager.setNotificationListenerAccessGranted(component, false)
        advance(2_000)
        assertEquals(1, ShadowNotificationListenerService.getRebindRequestCount())
        s.onDestroy()
    }

    @Test fun perdidaDeRetiradaTrasUltimoReintentoNoImpideLaSiguienteLlamada() {
        val s = listener()
        s.onListenerConnected()
        val n = sbn(button = true)
        shadowOf(s).addActiveNotification(n)
        s.onNotificationPosted(n)
        advance(9_000)
        assertEquals(4, sent())
        s.cancelNotification(n.key) // Simulate disappearing without a removal callback.
        advance(67_000)
        assertEquals(0, s.currentListenerHints)
        s.onNotificationPosted(sbn(button = true, name = "Segunda"))
        assertEquals(5, sent())
        assertEquals(mute, s.currentListenerHints)
        assertEquals("Segunda", waitHistory().label)
        s.onDestroy()
    }

    @Test fun actualizacionAlSegundo70ConservaLimiteDe75Segundos() {
        val s = listener()
        s.onListenerConnected()
        val n = sbn()
        shadowOf(s).addActiveNotification(n)
        s.onNotificationPosted(n)
        advance(70_000)
        s.onNotificationPosted(n)
        assertEquals(mute, s.currentListenerHints)
        advance(5_001)
        assertEquals(0, s.currentListenerHints)
        s.onNotificationPosted(n)
        assertEquals(0, s.currentListenerHints)
        waitHistory()
        s.onDestroy()
    }

    @Test fun apagarTrasRetiradaLiberaSilencioInmediatamente() {
        val s = listener()
        s.onListenerConnected()
        val n = sbn()
        s.onNotificationPosted(n)
        s.onNotificationRemoved(n)
        store.setEnabled(false)
        advance(0)
        assertEquals(0, s.currentListenerHints)
        waitHistory()
        s.onDestroy()
    }

    @Suppress("DEPRECATION")
    @Test fun alApagarElMaestroSeIndicaDesactivado() {
        val role = shadowOf(app.getSystemService(RoleManager::class.java)!!)
        role.addAvailableRole(RoleManager.ROLE_CALL_SCREENING)
        role.addHeldRole(RoleManager.ROLE_CALL_SCREENING)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = ctl.get()
        val status = a.findViewById<TextView>(R.id.roleStatus)
        assertEquals(app.getString(R.string.role_active), status.text)
        a.findViewById<Switch>(R.id.masterSwitch).performClick()
        advance(0)
        assertFalse(store.isEnabled())
        assertEquals(app.getString(R.string.role_disabled), status.text)
        ctl.pause().stop().destroy()
    }

    @Test fun sinAppDeFabricanteSeOcultaElBoton() {
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = ctl.get()
        assertTrue(a.packageManager.getInstalledPackages(0).none { it.packageName.startsWith("com.miui.") })
        assertEquals(View.GONE, a.findViewById<View>(R.id.autostartButton).visibility)
        ctl.pause().stop().destroy()
    }
    @Implements(TelephonyManager::class)
    class TelefoniaConFallo {
        @Implementation
        fun isEmergencyNumber(number: String): Boolean {
            if (number == "105") throw IllegalStateException("Fallo simulado de telefonía")
            return false
        }
    }

    @Test @Config(shadows = [TelefoniaConFallo::class])
    fun consultaFallidaUsaRespaldoYPermiteLaDevolucionSimulada() {
        val s = Robolectric.buildService(CallBlockerService::class.java).create().get()
        val tm = s.getSystemService(TelephonyManager::class.java)!!
        assertThrows(IllegalStateException::class.java) { tm.isEmergencyNumber("105") }
        s.onScreenCall(details(Call.Details.DIRECTION_OUTGOING, "105"))
        assertTrue(store.isInEmergencyCallbackWindow())
        assertFalse(shadowOf(s).lastRespondToCallInput.isPresent)
        s.onScreenCall(details(Call.Details.DIRECTION_INCOMING, "912345678"))
        assertFalse(shadowOf(s).lastRespondToCallInput.get().callResponse.disallowCall)
        assertTrue(store.history().isEmpty())
    }

    @Test fun unaFilaIncompletaNoDestruyeLasDemas() {
        val p = app.getSharedPreferences("local_call_rules", 0)
        store.recordBlockedCall("1", DecisionReason.BLOCK_ALL)
        val raw = p.getString(RuleStore.KEY_HISTORY, "")!!
        assertEquals(1, store.history().size)
        p.edit().putString(RuleStore.KEY_HISTORY, raw.dropLast(1) + ",{}]").apply()
        assertEquals(1, store.history().size)
        store.recordBlockedCall("2", DecisionReason.BLOCK_ALL)
        assertEquals(listOf("2", "1"), store.history().map { it.number })
    }

    @Test fun guardaCienYMuestraVeinte() {
        repeat(101) { store.recordBlockedCall(it.toString(), DecisionReason.BLOCK_ALL) }
        assertEquals(100, store.history().size)
        assertEquals("100", store.history().first().number)
        assertEquals("1", store.history().last().number)
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(20, ctl.get().findViewById<LinearLayout>(R.id.historyContainer).childCount)
        ctl.pause().stop().destroy()
    }

    @Test fun musicaSilenciaAunqueElInterruptorDeWhatsappEsteApagado() {
        store.setWhatsAppBlockingEnabled(false)
        store.setQuietWithMusicEnabled(true)
        val s = listener()
        shadowOf(s.getSystemService(AudioManager::class.java)!!).setIsMusicActive(true)
        s.onListenerConnected()
        assertFalse(store.isWhatsAppBlockingActive())
        assertEquals(mute, s.currentListenerHints)
        s.onDestroy()
    }

    @Test fun musicaLargaMantieneSilencioHastaQueTermineElTimbre() {
        store.setQuietWithMusicEnabled(true)
        val s = listener()
        val am = s.getSystemService(AudioManager::class.java)!!
        shadowOf(am).setIsMusicActive(true)
        s.onListenerConnected()
        assertEquals(mute, s.currentListenerHints)
        advance(30_000)
        shadowOf(am).setIsMusicActive(false)
        am.mode = AudioManager.MODE_RINGTONE
        shadowOf(am).setActivePlaybackConfigurationsFor(emptyList(), true)
        advance(4_100)
        assertEquals(AudioManager.MODE_RINGTONE, am.mode)
        assertEquals(mute, s.currentListenerHints)
        am.mode = AudioManager.MODE_NORMAL
        advance(1_000)
        assertEquals(0, s.currentListenerHints)
        s.onDestroy()
    }

    @Test fun reutilizarIdentificadorNoHeredaReintentos() {
        val s = listener()
        s.onListenerConnected()
        val first = sbn(button = true)
        s.onNotificationPosted(first)
        waitHistory()
        advance(1_000)
        s.onNotificationRemoved(first)
        val second = sbn(button = true, name = "Segunda")
        assertEquals(first.key, second.key)
        shadowOf(s).addActiveNotification(second)
        s.onNotificationPosted(second)
        assertEquals(2, sent())
        advance(510)
        assertEquals(2, sent())
        advance(1_000)
        assertEquals(3, sent())
        s.onDestroy()
    }

    @Test fun nombreQueContieneVideoNoAlteraElTipoDeLlamada() {
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn(name = "Video Club"))
        assertEquals(DecisionReason.WHATSAPP_VOICE_DETECTED, waitHistory().reason)
        s.onDestroy()
    }

    @Test fun cronometroColgarEIgnorarSeTrataComoActiva() {
        val kind = CallNotificationClassifier.classify(CallNotificationSnapshot(
            packageName = "com.whatsapp", category = "call", channelId = "voip_notification_11",
            groupKey = null, isOngoing = true, hasFullScreenIntent = false, usesChronometer = true,
            isMessagingStyle = false, callType = null, hasDeclineIntent = false,
            hasAnswerIntent = false, hasHangUpIntent = false, isVideoExtra = false,
            title = "Persona", text = "Llamada en curso", actionTitles = listOf("Colgar","Ignorar")))
        assertEquals(CallNotificationKind.ActiveCall, kind)
    }

    @Test fun omiteTextoSocialYDeMensajes() {
        val s = listener()
        s.onListenerConnected()
        val n = sbn()
        var reads = 0
        val muestra = object : CharSequence by "contenido de prueba" {
            override fun toString(): String { reads++; return "contenido de prueba" }
        }
        n.notification.extras.putCharSequence(Notification.EXTRA_TEXT, muestra)
        n.notification.category = Notification.CATEGORY_MESSAGE
        s.onNotificationPosted(n)
        assertEquals(0, reads)
        n.notification.category = Notification.CATEGORY_SOCIAL
        s.onNotificationPosted(n)
        assertEquals(0, reads)
        assertTrue(store.history().isEmpty())
        s.onDestroy()
    }

    @Test fun avisoDeEmergenciaDesapareceAlVencerConPantallaAbierta() {
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        ctl.pause()
        store.markEmergencyCall(System.currentTimeMillis() - RuleStore.EMERGENCY_CALLBACK_WINDOW_MS + 1_200)
        ctl.resume()
        val notice = ctl.get().findViewById<View>(R.id.emergencyNotice)
        assertTrue(store.isInEmergencyCallbackWindow())
        assertEquals(View.VISIBLE, notice.visibility)
        advance(6_000)
        assertFalse(store.isInEmergencyCallbackWindow())
        assertEquals(View.GONE, notice.visibility)
        ctl.pause().stop().destroy()
    }

    @Test fun conexionTardiaYDesconexionActualizanPantalla() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.whatsapp"
            applicationInfo = ApplicationInfo().apply { packageName = "com.whatsapp"; enabled = true }
        })
        shadowOf(app.getSystemService(NotificationManager::class.java)!!)
            .setNotificationListenerAccessGranted(WhatsAppCallBlockerService.componentName(app), true)
        val s = listener()
        val ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val status = ctl.get().findViewById<TextView>(R.id.whatsappStatus)
        advance(3_000)
        assertEquals(app.getString(R.string.whatsapp_status_connecting), status.text)
        s.onListenerConnected()
        advance(3_000)
        assertTrue(WhatsAppCallBlockerService.connected)
        assertEquals(app.getString(R.string.whatsapp_status_active), status.text)
        s.onDestroy()
        assertEquals(app.getString(R.string.whatsapp_status_connecting), status.text)
        ctl.pause().stop().destroy()
    }

    @Test fun borradoOrdenadoNoReviveEventosConRechazoTardio() {
        val s = listener()
        s.onListenerConnected()
        store.recordBlockedCall("1234", DecisionReason.BLOCK_ALL)
        val gate = CountDownLatch(1)
        writer.execute { gate.await(5, TimeUnit.SECONDS) }
        var complete = false
        try {
            s.onNotificationPosted(sbn())
            store.clearHistory { complete = true }
            s.onNotificationPosted(sbn(button = true))
            assertFalse(complete)
        } finally {
            gate.countDown()
        }
        flushWrites()
        advance(0)
        assertTrue(complete)
        assertEquals(1, sent())
        assertTrue(store.history().isEmpty())
        s.onDestroy()
    }

    @Test fun cambioAPerdidaSinRetiradaLiberaSilencio() {
        val s = listener()
        s.onListenerConnected()
        val a = sbn()
        val b = sbn(missed = true)
        assertEquals(a.key, b.key)
        s.onNotificationPosted(a)
        s.onNotificationPosted(b)
        advance(3_000)
        assertEquals(0, s.currentListenerHints)
        waitHistory()
        s.onDestroy()
    }

    @Test @Config(sdk = [31, 35, 36, 37])
    fun callStyleDelFrameworkEnviaRechazoYNuncaRespuestaEnEsteCaso() {
        val s = listener()
        s.onListenerConnected()
        val person = Person.Builder().setName("Prueba").build()
        fun pi(type: String) = PendingIntent.getBroadcast(app, 1,
            Intent(type).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(app, "canal")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(Notification.CallStyle.forIncomingCall(person, pi(action), pi("revision.ANSWER"))
                .setIsVideo(true))
            .build()
        @Suppress("DEPRECATION")
        val sb = StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 4, null, 10001,
            10, 0, n, Process.myUserHandle(), System.currentTimeMillis())
        s.onNotificationPosted(sb)
        assertEquals(1, sent())
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == "revision.ANSWER" })
        assertEquals(DecisionReason.WHATSAPP_VIDEO, waitHistory().reason)
        s.onDestroy()
    }

    @Test fun unAvisoQueDesapareceSinCallbackNoDejaElTimbreSilenciado() {
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn(button = true))
        assertEquals(mute, s.currentListenerHints)
        // The next query returns an empty active-notifications array.
        advance(3_600)
        assertEquals(0, s.currentListenerHints)
        assertEquals(1, sent())
        s.onDestroy()
    }

    @Test fun seRetiraSoloElAvisoRecienteDelMismoContactoYAplicacion() {
        val s = listener()
        s.onListenerConnected()
        val call = sbn(button = true)
        s.onNotificationPosted(call)
        s.onNotificationRemoved(call)
        fun missed(id: Int, caller: String = "Ejemplo", pkg: String = "com.whatsapp") {
            val n = sbn(missed = true, id = id, name = caller, pkg = pkg)
            shadowOf(s).addActiveNotification(n)
            s.onNotificationPosted(n)
        }
        missed(1, "Otra persona")
        missed(2, pkg = "com.whatsapp.w4b")
        missed(3)
        advance(16_000)
        missed(4)
        assertEquals(setOf(1, 2, 4), s.activeNotifications.map { it.id }.toSet())
        s.onDestroy()
    }

    @Test fun alPausarPorEmergenciaSeLiberaUnSilencioYaActivoYLaMusicaSeRecuperaAlVencer() {
        val s = listener()
        store.setQuietWithMusicEnabled(true)
        shadowOf(s.getSystemService(AudioManager::class.java)!!).setIsMusicActive(true)
        s.onListenerConnected()
        s.onNotificationPosted(sbn())
        assertEquals(mute, s.currentListenerHints)
        store.markEmergencyCall(System.currentTimeMillis() - RuleStore.EMERGENCY_CALLBACK_WINDOW_MS + 5_000L)
        advance(0)
        assertEquals(0, s.currentListenerHints)
        advance(5_100)
        assertEquals(mute, s.currentListenerHints)
        store.setEnabled(false)
        advance(0)
        assertEquals(0, s.currentListenerHints)
        s.onDestroy()
    }

    @Test fun elSilencioDeUnaSegundaLlamadaSobreviveAlCierreDeLaPrimera() {
        val s = listener()
        s.onListenerConnected()
        val a = sbn()
        val b = sbn(pkg = "com.whatsapp.w4b")
        shadowOf(s).addActiveNotification(b)
        s.onNotificationPosted(a)
        s.onNotificationPosted(b)
        s.onNotificationRemoved(a)
        advance(3_000)
        assertEquals(mute, s.currentListenerHints)
        s.onNotificationRemoved(b)
        advance(2_100)
        assertEquals(0, s.currentListenerHints)
        s.onDestroy()
    }

    @Test fun alDesconectarseNoSeEnvianReintentosNiSeSolicitaUnPermisoRevocado() {
        val s = listener()
        s.onListenerConnected()
        val call = sbn(button = true)
        shadowOf(s).addActiveNotification(call)
        s.onNotificationPosted(call)
        assertEquals(mute, s.currentListenerHints)
        s.onListenerDisconnected()
        advance(10_000)
        // Once disconnected only Android can release the hint. The Robolectric shadow
        // holds the last request indefinitely, unlike the notification manager on device.
        assertFalse(WhatsAppCallBlockerService.connected)
        assertEquals(0, ShadowNotificationListenerService.getRebindRequestCount())
        assertEquals(1, sent())
        s.onDestroy()
    }

    @Test fun siLaLlamadaSeContestaEnOtroDispositivoNoSeReintentaElRechazo() {
        val s = listener()
        s.onListenerConnected()
        s.onNotificationPosted(sbn(button = true))
        val answered = sbn(button = true)
        answered.notification.extras.putBoolean(Notification.EXTRA_SHOW_CHRONOMETER, true)
        shadowOf(s).addActiveNotification(answered)
        advance(8_500)
        assertEquals(1, sent())
        assertEquals(0, s.currentListenerHints)
        s.onDestroy()
    }

    @Test fun accionesAmbiguasConElMismoIntentNoSeEnvian() {
        val s = listener()
        s.onListenerConnected()
        val incoming = sbn(button = true)
        val decline = incoming.notification.actions.first()
        val answer = Notification.Action.Builder(null, "Contestar", decline.actionIntent).build()
        incoming.notification.actions = arrayOf(decline, answer)
        s.onNotificationPosted(incoming)
        assertEquals(0, sent())
        assertEquals(DecisionReason.WHATSAPP_VOICE_DETECTED, waitHistory().reason)
        s.onDestroy()
    }

    @Test fun falloDeTelefoniaUsaCoincidenciaExactaSinModificarResultadosExplicitos() {
        assertTrue(CallBlockerService.isEmergencyNumber("116") { null })
        assertFalse(CallBlockerService.isEmergencyNumber("51910100116") { null })
        assertFalse(CallBlockerService.isEmergencyNumber("105") { false })
        assertTrue(CallBlockerService.isEmergencyNumber("123") { true })
    }

    @Test fun trasReiniciarSeConservaElTiempoRestanteYLaPausaSePuedeCerrar() {
        store.markEmergencyCall(System.currentTimeMillis() - 3_600_000L)
        val boot = app.createDeviceProtectedStorageContext().getSharedPreferences("boot_state", 0)
        boot.edit().putInt("emergency_boot_count", 9876).putLong("emergency_deadline_elapsed", 1L).apply()
        assertTrue(store.emergencyRemainingMillis() in 3_599_000L..3_600_000L)
        store.endEmergencyCallbackWindow()
        assertEquals(0L, store.emergencyRemainingMillis())
    }
}
