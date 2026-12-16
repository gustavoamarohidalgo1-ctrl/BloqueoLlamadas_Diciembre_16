package com.gustavo.silenciollamadas

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date

class MainActivity : Activity() {
    private lateinit var store: RuleStore
    private lateinit var roleStatus: TextView
    private lateinit var requestRoleButton: Button
    private lateinit var masterSwitch: Switch
    private lateinit var contactsPermissionWarning: TextView
    private lateinit var emergencyNotice: TextView
    private lateinit var resumeAfterEmergencyButton: Button
    private lateinit var whatsappStatus: TextView
    private lateinit var whatsappNotInstalled: TextView
    private lateinit var whatsappAccessButton: Button
    private lateinit var whatsappAccessHint: TextView
    private lateinit var openAppInfoButton: Button
    private lateinit var whatsappSwitch: Switch
    private lateinit var quietMusicSwitch: Switch
    private lateinit var batteryButton: Button
    private lateinit var autostartButton: Button
    private lateinit var autostartDescription: TextView
    private lateinit var fullScreenButton: Button
    private lateinit var fullScreenDescription: TextView
    private lateinit var ringtoneButton: Button
    private lateinit var ringtoneDescription: TextView
    private lateinit var historyContainer: LinearLayout
    private lateinit var clearHistoryButton: Button

    private var rendering = false
    private var resumed = false
    private var clearingHistory = false
    private var showingEmptyHistory = false
    private var whatsappPackages = emptyList<String>()
    private var autostartIntents = emptyList<Intent>()

    /** Android 11+ contacts prompt for blocking saved contacts is shown automatically at most once per screen instance. */
    private var askedContactsAutomatically = false

    /** shouldShowRequestPermissionRationale() right before the last request, to tell "never ask" apart. */
    private var rationaleBeforeRequest = false
    private val handler = Handler(Looper.getMainLooper())

    private val refreshSettings = Runnable {
        renderSettings()
        maybeRequestContactsForBlockAll()
    }

    // Keep strong references while the screen is listening. A change may already be queued at pause.
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (resumed) {
            if (key == null || key == RuleStore.KEY_HISTORY) renderHistory()
            // One emergency update changes multiple preference keys in the same transaction.
            if (key != RuleStore.KEY_HISTORY && !handler.hasCallbacks(refreshSettings)) {
                handler.post(refreshSettings)
            }
        }
    }
    private val connectionListener: () -> Unit = { if (resumed) renderWhatsAppStatus() }
    private val emergencyExpiry = Runnable { if (resumed) renderPhoneStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = RuleStore(this)

        configureSystemBars()
        bindViews()
        configureActions()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        whatsappPackages = CallNotificationClassifier.SUPPORTED_PACKAGES.filter(::isPackageEnabled)
        store.registerChangeListener(settingsListener)
        WhatsAppCallBlockerService.addConnectionListener(connectionListener)
        renderSettings()
        renderHardening()
        renderHistory()
        maybeRequestContactsForBlockAll()
    }

    override fun onPause() {
        resumed = false
        store.unregisterChangeListener(settingsListener)
        WhatsAppCallBlockerService.removeConnectionListener(connectionListener)
        handler.removeCallbacks(refreshSettings)
        handler.removeCallbacks(emergencyExpiry)
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CONTACTS_FOR_BLOCK_ALL) return

        // "Never ask again" only when Android refused without showing a dialog: no rationale
        // before and after, after the user once really answered. Closing it with Back is no answer.
        val rationaleAfter = shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)
        val answeredBefore = uiPreferences().getBoolean(KEY_CONTACTS_ASKED, false)
        val blockedForGood = !rationaleBeforeRequest && !rationaleAfter && answeredBefore
        if (grantResults.isNotEmpty()) {
            uiPreferences().edit().putBoolean(KEY_CONTACTS_ASKED, true).apply()
        }

        when {
            // Interrupted request (e.g. a second one while the dialog was up): nothing was decided.
            grantResults.isEmpty() -> Unit
            grantResults[0] == PackageManager.PERMISSION_GRANTED -> Unit
            !blockedForGood -> Toast.makeText(
                this,
                R.string.contacts_permission_denied,
                Toast.LENGTH_LONG,
            ).show()
            else -> {
                // Android no longer shows the dialog; only Settings can grant it.
                Toast.makeText(
                    this,
                    R.string.contacts_permission_settings,
                    Toast.LENGTH_LONG,
                ).show()
                startFirstAvailable(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                )
            }
        }
        if (resumed) renderPhoneStatus()
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = getColor(R.color.background)

        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                val lightFlags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                if (isNightMode) {
                    controller.setSystemBarsAppearance(0, lightFlags)
                } else {
                    controller.setSystemBarsAppearance(lightFlags, lightFlags)
                }
            }
        } else {
            window.decorView.systemUiVisibility = if (isNightMode) {
                0
            } else {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }

        val root = findViewById<ScrollView>(R.id.rootScroll)
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        root.requestApplyInsets()
    }

    private fun bindViews() {
        roleStatus = findViewById(R.id.roleStatus)
        requestRoleButton = findViewById(R.id.requestRoleButton)
        masterSwitch = findViewById(R.id.masterSwitch)
        contactsPermissionWarning = findViewById(R.id.contactsPermissionWarning)
        emergencyNotice = findViewById(R.id.emergencyNotice)
        resumeAfterEmergencyButton = findViewById(R.id.resumeAfterEmergencyButton)
        whatsappStatus = findViewById(R.id.whatsappStatus)
        whatsappNotInstalled = findViewById(R.id.whatsappNotInstalled)
        whatsappAccessButton = findViewById(R.id.whatsappAccessButton)
        whatsappAccessHint = findViewById(R.id.whatsappAccessHint)
        openAppInfoButton = findViewById(R.id.openAppInfoButton)
        whatsappSwitch = findViewById(R.id.whatsappSwitch)
        quietMusicSwitch = findViewById(R.id.quietMusicSwitch)
        batteryButton = findViewById(R.id.batteryButton)
        autostartButton = findViewById(R.id.autostartButton)
        autostartDescription = findViewById(R.id.autostartDescription)
        fullScreenButton = findViewById(R.id.fullScreenButton)
        fullScreenDescription = findViewById(R.id.fullScreenDescription)
        ringtoneButton = findViewById(R.id.ringtoneButton)
        ringtoneDescription = findViewById(R.id.ringtoneDescription)
        historyContainer = findViewById(R.id.historyContainer)
        clearHistoryButton = findViewById(R.id.clearHistoryButton)
    }

    private fun configureActions() {
        requestRoleButton.setOnClickListener { requestCallScreeningRole() }
        resumeAfterEmergencyButton.setOnClickListener { store.endEmergencyCallbackWindow() }

        masterSwitch.setOnCheckedChangeListener { _, checked ->
            if (!rendering) store.setEnabled(checked)
        }

        contactsPermissionWarning.setOnClickListener {
            requestContactsPermission(REQUEST_CONTACTS_FOR_BLOCK_ALL)
        }

        whatsappSwitch.setOnCheckedChangeListener { _, checked ->
            if (!rendering) store.setWhatsAppBlockingEnabled(checked)
        }

        quietMusicSwitch.setOnCheckedChangeListener { _, checked ->
            if (!rendering) store.setQuietWithMusicEnabled(checked)
        }

        whatsappAccessButton.setOnClickListener { openNotificationAccessSettings() }
        openAppInfoButton.setOnClickListener {
            startFirstAvailable(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        }
        batteryButton.setOnClickListener { requestBatteryExemption() }
        autostartButton.setOnClickListener {
            if (!startFirstAvailable(*autostartIntents.toTypedArray())) {
                Toast.makeText(this, R.string.hardening_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        fullScreenButton.setOnClickListener { openWhatsAppFullScreenSettings() }
        ringtoneButton.setOnClickListener {
            val launch = whatsappPackages.firstOrNull()?.let { packageManager.getLaunchIntentForPackage(it) }
            if (launch == null || !startFirstAvailable(launch)) {
                Toast.makeText(this, R.string.whatsapp_not_installed, Toast.LENGTH_LONG).show()
            }
        }

        clearHistoryButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.confirm_clear_title)
                .setMessage(R.string.confirm_clear_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm) { _, _ ->
                    clearingHistory = true
                    clearHistoryButton.isEnabled = false
                    store.clearHistory(
                        onFailure = { finishHistoryClear(R.string.history_clear_failed) },
                        onComplete = { finishHistoryClear(R.string.history_cleared) },
                    )
                }
                .show()
        }
    }

    private fun finishHistoryClear(message: Int) {
        if (isDestroyed || isFinishing) return
        clearingHistory = false
        clearHistoryButton.isEnabled = !showingEmptyHistory
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun requestCallScreeningRole() {
        val roleManager = getSystemService(RoleManager::class.java)
        if (roleManager?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) != true) {
            Toast.makeText(this, R.string.role_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        if (roleManager.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) return

        // onResume checks the actual holder, including when the user dismissed the chooser.
        try {
            startActivityForResult(
                roleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING),
                REQUEST_CALL_SCREENING_ROLE,
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.role_unavailable, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.role_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun renderSettings() {
        rendering = true
        masterSwitch.isChecked = store.isEnabled()
        whatsappSwitch.isChecked = store.isWhatsAppBlockingEnabled()
        quietMusicSwitch.isChecked = store.isQuietWithMusicEnabled()
        rendering = false

        renderPhoneStatus()
        renderWhatsAppStatus()
    }

    private fun renderPhoneStatus() {
        val roleManager = getSystemService(RoleManager::class.java)
        val available = roleManager?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) == true
        val roleHeld = available && roleManager?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        val enabled = store.isEnabled()
        val remaining = store.emergencyRemainingMillis()
        val paused = remaining > 0L
        val limited = roleHeld && enabled && !paused && blockAllNeedsContacts() && !hasContactsPermission()
        val status = when {
            !available -> R.string.role_unavailable
            !roleHeld -> R.string.role_inactive
            !enabled -> R.string.role_disabled
            paused -> R.string.role_paused
            limited -> R.string.role_limited
            else -> R.string.role_active
        }
        roleStatus.updateStatus(status, if (status == R.string.role_active) R.color.success else R.color.danger)
        requestRoleButton.setText(if (roleHeld) R.string.role_already_active else R.string.activate_role)
        requestRoleButton.isEnabled = available && !roleHeld
        contactsPermissionWarning.visibility = if (limited) View.VISIBLE else View.GONE

        handler.removeCallbacks(emergencyExpiry)
        emergencyNotice.visibility = if (paused) View.VISIBLE else View.GONE
        resumeAfterEmergencyButton.visibility = if (paused && enabled && roleHeld) View.VISIBLE else View.GONE
        if (paused) {
            val endsAt = Date(System.currentTimeMillis() + remaining)
            val time = android.text.format.DateFormat.getTimeFormat(this).format(endsAt)
            val notice = getString(R.string.emergency_notice, time)
            if (emergencyNotice.text != notice) emergencyNotice.text = notice
            handler.postDelayed(emergencyExpiry, remaining)
        }
    }

    /**
     * Android 11+ hands calls from saved contacts to a screening app only if it holds
     * READ_CONTACTS, so blocking saved contacts requires it. Android 10 hands every call over, so
     * blocking all calls works there without reading contacts.
     */
    private fun blockAllNeedsContacts(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Asks once on Android 11+ after the call-screening role is granted so contacts can be blocked too. */
    private fun maybeRequestContactsForBlockAll() {
        if (askedContactsAutomatically || contactsPermissionWarning.visibility != View.VISIBLE) return
        // After any explicit answer, leave another request to the tappable warning.
        if (uiPreferences().getBoolean(KEY_CONTACTS_ASKED, false)) return
        askedContactsAutomatically = true
        requestContactsPermission(REQUEST_CONTACTS_FOR_BLOCK_ALL)
    }

    // The live regions should only announce a status when its text actually changes.
    private fun TextView.updateStatus(message: Int, color: Int) {
        val status = getString(message)
        if (text != status) text = status
        val tint = getColor(color)
        if (currentTextColor != tint) setTextColor(tint)
    }

    private fun renderWhatsAppStatus() {
        val supported = notificationListenersSupported()
        whatsappSwitch.isEnabled = supported
        quietMusicSwitch.isEnabled = supported
        if (!supported) {
            whatsappStatus.updateStatus(R.string.whatsapp_status_inactive, R.color.danger)
            whatsappAccessButton.isEnabled = false
            whatsappAccessHint.setText(R.string.whatsapp_unsupported_device)
            whatsappAccessHint.visibility = View.VISIBLE
            openAppInfoButton.visibility = View.GONE
            return
        }

        val granted = isNotificationAccessGranted()
        val active = store.isWhatsAppBlockingActive()
        val waitingForAndroid = granted && !WhatsAppCallBlockerService.connected

        when {
            !granted || whatsappPackages.isEmpty() ->
                whatsappStatus.updateStatus(R.string.whatsapp_status_inactive, R.color.danger)
            !active -> whatsappStatus.updateStatus(R.string.whatsapp_status_paused, R.color.danger)
            waitingForAndroid -> whatsappStatus.updateStatus(R.string.whatsapp_status_connecting, R.color.text_secondary)
            else -> whatsappStatus.updateStatus(R.string.whatsapp_status_active, R.color.success)
        }

        // While Android has not connected the listener, keep a way to fix it from here.
        whatsappAccessButton.isEnabled = !granted || waitingForAndroid
        whatsappAccessButton.setText(
            when {
                !granted -> R.string.whatsapp_grant_access
                waitingForAndroid -> R.string.whatsapp_check_access
                else -> R.string.whatsapp_access_granted
            },
        )
        whatsappAccessHint.setText(if (waitingForAndroid) R.string.whatsapp_connecting_hint else R.string.whatsapp_access_hint)
        whatsappAccessHint.visibility = if (!granted || waitingForAndroid) View.VISIBLE else View.GONE
        openAppInfoButton.visibility = if (granted) View.GONE else View.VISIBLE
        whatsappNotInstalled.visibility = if (whatsappPackages.size == 1) View.GONE else View.VISIBLE
        whatsappNotInstalled.setText(
            if (whatsappPackages.isEmpty()) R.string.whatsapp_not_installed else R.string.whatsapp_two_apps,
        )
    }

    private fun renderHardening() {
        val ignoringOptimizations = getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
        batteryButton.isEnabled = !ignoringOptimizations
        batteryButton.setText(if (ignoringOptimizations) R.string.hardening_battery_done else R.string.hardening_battery)

        autostartIntents = vendorAutostartIntents().filter(::canOpen)
        val autostartVisibility = if (autostartIntents.isNotEmpty()) View.VISIBLE else View.GONE
        autostartButton.visibility = autostartVisibility
        autostartDescription.visibility = autostartVisibility

        val whatsappInstalled = whatsappPackages.isNotEmpty()
        val fullScreenVisibility = if (whatsappInstalled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            View.VISIBLE
        } else {
            View.GONE
        }
        fullScreenButton.visibility = fullScreenVisibility
        fullScreenDescription.visibility = fullScreenVisibility
        val ringtoneVisibility = if (whatsappInstalled) View.VISIBLE else View.GONE
        ringtoneButton.visibility = ringtoneVisibility
        ringtoneDescription.visibility = ringtoneVisibility
    }

    /** Android 10 Go (low-RAM) devices cannot run notification listeners at all. */
    private fun notificationListenersSupported(): Boolean =
        Build.VERSION.SDK_INT > Build.VERSION_CODES.Q ||
            getSystemService(ActivityManager::class.java)?.isLowRamDevice != true

    private fun isNotificationAccessGranted(): Boolean =
        getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(WhatsAppCallBlockerService.componentName(this)) == true

    private fun openNotificationAccessSettings() {
        val component = WhatsAppCallBlockerService.componentName(this).flattenToString()
        val detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
        } else {
            null
        }
        val opened = startFirstAvailable(
            *listOfNotNull(detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)).toTypedArray(),
        )
        if (!opened) Toast.makeText(this, R.string.whatsapp_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun requestBatteryExemption() {
        val opened = startFirstAvailable(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null)),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
        if (!opened) Toast.makeText(this, R.string.hardening_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun openWhatsAppFullScreenSettings() {
        val whatsapp = whatsappPackages.firstOrNull()
        if (whatsapp == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Toast.makeText(this, R.string.hardening_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val opened = startFirstAvailable(
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.fromParts("package", whatsapp, null)),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", whatsapp, null)),
        )
        if (!opened) Toast.makeText(this, R.string.hardening_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun isPackageEnabled(pkg: String): Boolean = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getApplicationInfo(pkg, 0)
        }
        info.enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun requestContactsPermission(requestCode: Int) {
        rationaleBeforeRequest = shouldShowRequestPermissionRationale(Manifest.permission.READ_CONTACTS)
        requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), requestCode)
    }

    /** Small UI-only state, kept apart from the rules. */
    private fun uiPreferences() = getSharedPreferences(UI_PREFERENCES_NAME, MODE_PRIVATE)

    private fun hasContactsPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Vendor screens that decide whether an app may start by itself after a reboot. */
    private fun vendorAutostartIntents(): List<Intent> = VENDOR_AUTOSTART_SCREENS.map { (pkg, activity) ->
        Intent().setComponent(ComponentName(pkg, activity)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun canOpen(intent: Intent): Boolean = try {
        // resolveActivity() just echoes an explicit component, even if it does not exist.
        val info = intent.resolveActivityInfo(packageManager, 0)
        val permission = info?.permission
        info != null && info.enabled && info.applicationInfo.enabled && info.exported &&
            (permission.isNullOrEmpty() || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    } catch (_: RuntimeException) {
        false
    }

    /** Starts the first intent this phone can handle; vendors drop some settings screens. */
    private fun startFirstAvailable(vararg intents: Intent): Boolean {
        for (intent in intents) {
            try {
                startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Try the next, more generic screen.
            } catch (_: SecurityException) {
                // Same: some vendors protect individual settings screens.
            }
        }
        return false
    }

    private fun renderHistory() {
        val events = store.history(VISIBLE_HISTORY_ITEMS)
        clearHistoryButton.isEnabled = events.isNotEmpty() && !clearingHistory
        if (events.isEmpty() != showingEmptyHistory) {
            historyContainer.removeAllViews()
            showingEmptyHistory = events.isEmpty()
        }
        if (events.isEmpty()) {
            if (historyContainer.childCount == 0) {
                historyContainer.addView(createMutedText(getString(R.string.empty_history)))
            }
            return
        }

        // Keep existing rows (and accessibility focus) when new events arrive or the app resumes.
        val surplus = historyContainer.childCount - events.size
        if (surplus > 0) historyContainer.removeViews(events.size, surplus)
        val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        events.forEachIndexed { index, event ->
            val reason = when (event.reason) {
                DecisionReason.BLOCK_EXACT -> R.string.reason_exact
                DecisionReason.BLOCK_PREFIX -> R.string.reason_prefix
                DecisionReason.BLOCK_HIDDEN -> R.string.reason_hidden
                DecisionReason.BLOCK_ALL -> R.string.reason_all
                // Legacy records have no event ID and no reliable outcome.
                DecisionReason.WHATSAPP_VOICE -> if (event.eventId.isEmpty()) {
                    R.string.reason_whatsapp_voice
                } else R.string.reason_whatsapp_voice_sent
                DecisionReason.WHATSAPP_VIDEO -> if (event.eventId.isEmpty()) {
                    R.string.reason_whatsapp_video
                } else R.string.reason_whatsapp_video_sent
                DecisionReason.WHATSAPP_VOICE_DETECTED -> R.string.reason_whatsapp_voice_detected
                DecisionReason.WHATSAPP_VIDEO_DETECTED -> R.string.reason_whatsapp_video_detected
                else -> R.string.reason_unlisted
            }
            val value = if (event.reason in WHATSAPP_REASONS) {
                event.label.ifEmpty { getString(R.string.history_whatsapp_unknown) }
            } else {
                RuleEngine.normalize(event.number).ifEmpty { getString(R.string.history_unknown_number) }
            }
            val rendered = getString(
                R.string.history_item,
                value,
                getString(reason),
                formatter.format(Date(event.timestamp)),
            )
            val row = historyContainer.getChildAt(index) as? TextView
                ?: createHistoryRow().also { historyContainer.addView(it) }
            if (row.text != rendered) row.text = rendered
        }
    }

    private fun createHistoryRow(): TextView = TextView(this).apply {
        textSize = 14f
        setTextColor(getColor(R.color.text_primary))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundResource(R.drawable.bg_rule_row)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6) }
    }

    private fun createMutedText(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 13f
        setTextColor(getColor(R.color.text_secondary))
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_CALL_SCREENING_ROLE = 1001
        private const val REQUEST_CONTACTS_FOR_BLOCK_ALL = 1002
        private const val UI_PREFERENCES_NAME = "ui_state"
        private const val KEY_CONTACTS_ASKED = "contacts_permission_asked"
        private const val VISIBLE_HISTORY_ITEMS = 20
        private val WHATSAPP_REASONS = setOf(
            DecisionReason.WHATSAPP_VOICE,
            DecisionReason.WHATSAPP_VIDEO,
            DecisionReason.WHATSAPP_VOICE_DETECTED,
            DecisionReason.WHATSAPP_VIDEO_DETECTED,
        )

        private val VENDOR_AUTOSTART_SCREENS = listOf(
            "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
            "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
        )
    }
}
