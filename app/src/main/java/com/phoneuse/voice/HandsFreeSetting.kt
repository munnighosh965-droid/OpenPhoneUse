package com.phoneuse.voice

import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.lifecycleScope
import com.phoneuse.app.AppGraph
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal val Context.micPrefs get() = getSharedPreferences("hands_free", Context.MODE_PRIVATE)
internal fun Context.rememberMic(enabled: Boolean) {
    micPrefs.edit().putBoolean("enabled", enabled).apply()
}

private fun Context.permitted() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
        getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

private fun Context.startMic(button: Boolean): Boolean = runCatching {
    val intent = Intent(this, HandsFreeService::class.java)
    if (button) intent.action = HandsFreeService.BUTTON
    startForegroundService(intent) != null
}.getOrDefault(false)

private fun Context.explain(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

/** Restore only from a visible app, never on boot or from the accessibility service. */
@Composable
internal fun HandsFreeStartup(resumeTick: Int) {
    val context = LocalContext.current
    val connected by PhoneUseAccessibilityService.connected.collectAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    val running by AppGraph.runner.running.collectAsState()
    LaunchedEffect(resumeTick, connected, focused, running) {
        if (!focused || !connected || running || resumeTick == 0) return@LaunchedEffect
        val prefs = context.micPrefs
        val enabled = if (prefs.contains("enabled")) prefs.getBoolean("enabled", false) else null
        when (micStartup(enabled, context.permitted(), HandsFreeService.active.value)) {
            MicStartup.OFFER -> {
                if (context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true) {
                    context.startActivity(Intent(context, HandsFreeSetupActivity::class.java))
                }
            }
            MicStartup.RESTORE -> context.startMic(false)
            MicStartup.NONE -> Unit
        }
    }
}

@Composable
internal fun HandsFreeSetting(row: @Composable (Boolean, (Boolean) -> Unit) -> Unit) {
    val context = LocalContext.current
    val active by HandsFreeService.active.collectAsState()
    row(active) { on ->
        when {
            !on -> HandsFreeService.stopListening(context)
            !PhoneUseAccessibilityService.connected.value -> context.explain("Enable OpenPhoneUse in Android Accessibility settings first.")
            else -> context.startActivity(Intent(context, HandsFreeSetupActivity::class.java))
        }
    }
}

/** A visible, private activity can request permissions and start a microphone service from a cold shortcut. */
class HandsFreeSetupActivity : ComponentActivity() {
    private val button get() = intent.action == HandsFreeService.BUTTON
    private var pending = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pending = false
        if (!permitted()) {
            explain("Allow microphone and notifications to use Jarvis.")
            finish()
        } else if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) start()
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
    }

    override fun finish() {
        super.finish()
        disableTransitions()
    }

    private fun disableTransitions() {
        window?.setWindowAnimations(0)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (pending || isFinishing) return
        if (micPrefs.getBoolean("approved", false)) {
            requestOrStart()
        } else {
            pending = true
            rememberMic(false)
            AlertDialog.Builder(this)
                .setTitle("Use Jarvis hands-free?")
                .setMessage("While unlocked, listen locally for Jarvis or use the assistant button. Commands use your phone's speech recognition with offline fallback, and follow-ups continue automatically after tasks. Nearby speech can trigger actions. Stop from the notification or change follow-ups in Settings.")
                .setPositiveButton("Enable Jarvis") { _, _ ->
                    micPrefs.edit().putBoolean("approved", true).apply()
                    requestOrStart()
                }
                .setNegativeButton("Not now") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    private fun requestOrStart() {
        pending = true
        if (permitted()) start() else {
            permissions.launch(buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.toTypedArray())
        }
    }

    private fun start() {
        pending = true
        if (!PhoneUseAccessibilityService.connected.value ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            getSystemService(PowerManager::class.java)?.isInteractive != true ||
            (button && AppGraph.runner.running.value)) {
            finish()
            return
        }
        if (!startMic(button)) {
            explain("Unable to start Jarvis. Open Display and voice in Settings.")
            finish()
            return
        }
        rememberMic(true)
        lifecycleScope.launch {
            withTimeoutOrNull(2500) { HandsFreeService.active.first { it } }
            finish()
        }
    }
}
