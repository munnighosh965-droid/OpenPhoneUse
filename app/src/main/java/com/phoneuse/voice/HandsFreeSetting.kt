package com.phoneuse.voice

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.phoneuse.service.PhoneUseAccessibilityService

@Composable
internal fun HandsFreeSetting(row: @Composable (Boolean, (Boolean) -> Unit) -> Unit) {
    val context = LocalContext.current
    val active by HandsFreeService.active.collectAsState()
    val service = Intent(context, HandsFreeService::class.java)
    fun explain(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    fun enable() {
        when {
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
                context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != true ->
                explain("Allow microphone and notifications to use OK Computer.")
            !PhoneUseAccessibilityService.connected.value -> explain("Enable OpenPhoneUse in Android Accessibility settings first.")
            else -> runCatching { context.startForegroundService(service) }
                .onFailure { explain("Could not start OK Computer. Try again from Settings.") }
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { enable() }
    row(active) { on ->
        when {
            !on -> context.stopService(service)
            !PhoneUseAccessibilityService.connected.value -> explain("Enable OpenPhoneUse in Android Accessibility settings first.")
            else -> permissions.launch(buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }.toTypedArray())
        }
    }
}
