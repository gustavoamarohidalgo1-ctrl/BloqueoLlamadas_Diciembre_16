package com.gustavo.silenciollamadas

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.UserManager
import android.telecom.Call
import android.telecom.TelecomManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Simulate first unlock independently from Android's ordinary screen lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 30, 31, 35, 36, 37])
class BootAndStorageTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val store get() = RuleStore(app)
    private val legacy get() = app.getSharedPreferences("local_call_rules", Context.MODE_PRIVATE)
    private val boot get() = app.createDeviceProtectedStorageContext()
        .getSharedPreferences("boot_state", Context.MODE_PRIVATE)

    private fun unlocked(value: Boolean) {
        val users = app.getSystemService(UserManager::class.java)!!
        shadowOf(users).setUserUnlocked(value)
        assertEquals(value, users.isUserUnlocked)
    }

    private fun rejectsIncoming(): Boolean {
        val service = Robolectric.buildService(CallBlockerService::class.java).create().get()
        val details = Shadow.newInstanceOf(Call.Details::class.java)
        ReflectionHelpers.setField(details, "mCallDirection", Call.Details.DIRECTION_INCOMING)
        ReflectionHelpers.setField(details, "mHandlePresentation", TelecomManager.PRESENTATION_ALLOWED)
        ReflectionHelpers.setField(details, "mHandle", Uri.parse("tel:912345678"))
        service.onScreenCall(details)
        val reply = shadowOf(service).lastRespondToCallInput.get().callResponse
        return reply.disallowCall && reply.rejectCall && reply.skipNotification
    }

    @After fun unlockAndFlush() {
        unlocked(true)
        ReflectionHelpers.getStaticField<ExecutorService>(RuleStore::class.java, "historyWriter")
            .submit {}.get(5, TimeUnit.SECONDS)
    }

    @Test fun actualizacionConservaBloqueoApagadoAjustesEHistorial() {
        legacy.edit()
            .putBoolean("enabled", false)
            .putBoolean("whatsapp_block_enabled", false)
            .putBoolean("quiet_with_music", true)
            .putString(RuleStore.KEY_HISTORY, """[{"time":123,"number":"987654321","reason":"BLOCK_ALL"}]""")
            .apply()
        assertFalse(store.readConfig().enabled)
        assertFalse(boot.getBoolean("enabled", true))
        assertFalse(store.isWhatsAppBlockingEnabled())
        assertTrue(store.isQuietWithMusicEnabled())
        assertEquals("987654321", store.history().single().number)
        assertEquals(setOf("enabled"), boot.all.keys)
        unlocked(false)
        assertFalse(rejectsIncoming())
    }

    @Test fun actualizarDuranteArranqueNoSobrescribeUnaPreferenciaTodaviaInaccesible() {
        legacy.edit().putBoolean("enabled", true).apply()
        val current = store
        unlocked(false)
        assertFalse(current.isEnabled())
        assertFalse(rejectsIncoming())
        assertFalse(boot.contains("enabled"))
        unlocked(true)
        assertTrue(current.isEnabled())
        assertTrue(boot.getBoolean("enabled", false))
    }

    @Test fun trasMigrarLaDecisionNuncaAbreElArchivoDelHistorial() {
        assertTrue(store.readConfig().enabled)
        val restricted = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                throw AssertionError("Unexpected credential storage access: $name")
        }
        assertTrue(RuleStore(restricted).readConfig().enabled)
        store.setEnabled(false)
        assertFalse(RuleStore(restricted).readConfig().enabled)
    }

    @Test fun bloqueoAntesDelPrimerDesbloqueoNoGuardaElNumeroNiLoEncola() {
        store.setEnabled(true)
        unlocked(false)
        assertTrue(rejectsIncoming())
        assertEquals(setOf("enabled"), boot.all.keys)
        unlockAndFlush()
        assertTrue(store.history().isEmpty())
        assertTrue(rejectsIncoming())
        unlockAndFlush()
        assertEquals("912345678", store.history().single().number)
    }

    @Test fun laPausaDeEmergenciaTienePrioridadInclusoDuranteArranque() {
        store.setEnabled(true)
        unlocked(false)
        store.markEmergencyCall(System.currentTimeMillis())
        assertTrue(store.readConfig().emergencyCallbackWindow)
        assertFalse(rejectsIncoming())
        store.endEmergencyCallbackWindow()
        assertTrue(rejectsIncoming())
        assertEquals(setOf("enabled"), boot.all.keys)
    }

    @Test fun estadoIlegibleOFaltanteTrasMigracionDejaPasarHastaEleccionExplicita() {
        store.setEnabled(false)
        boot.edit().putString("enabled", "invalid").apply()
        assertFalse(rejectsIncoming())
        boot.edit().remove("enabled").apply()
        assertFalse(rejectsIncoming())
        assertFalse(boot.contains("enabled"))
        store.setEnabled(true)
        assertTrue(rejectsIncoming())
    }
}
