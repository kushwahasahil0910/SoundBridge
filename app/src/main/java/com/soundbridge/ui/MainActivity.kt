package com.soundbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.soundbridge.core.AuthMode
import com.soundbridge.core.Message
import com.soundbridge.core.PairingQr
import com.soundbridge.service.*

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private var pendingTarget: ConnectTarget? = null
    private var afterPermissions: (() -> Unit)? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val next = afterPermissions
        afterPermissions = null
        next?.invoke()
    }

    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = pendingTarget
        pendingTarget = null
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null && target != null) {
            SenderService.start(this, target, result.resultCode, data)
        } else {
            model.notice.value = "Audio capture needs your consent"
        }
    }

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        val qr = PairingQr.parse(text)
        if (qr == null) model.notice.value = "Not a SoundBridge QR code"
        else connect(ConnectTarget(qr.deviceId, "receiver", qr.host, qr.port, AuthMode.QR, qr.secret))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val context = LocalContext.current
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                val notice by model.notice.collectAsStateWithLifecycle()
                LaunchedEffect(notice) {
                    notice?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show(); model.notice.value = null }
                }
                App(
                    model,
                    onConnect = ::connect,
                    onScan = {
                        withPermissions {
                            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the code on the receiver").setBeepEnabled(false).setOrientationLocked(false))
                        }
                    },
                    onStartReceiver = { withPermissions { ReceiverService.start(this) } },
                    // Discovery needs local network access from Android 17, so ask before showing the list.
                    onOpenSender = { open -> withPermissions(then = open) },
                )
                val prompt by AppBus.prompt.collectAsStateWithLifecycle()
                prompt?.let { p ->
                    AlertDialog(
                        onDismissRequest = { p.answer.complete(false) },
                        title = { Text(p.title) },
                        text = { Text(p.text) },
                        confirmButton = { TextButton({ p.answer.complete(true) }) { Text("Accept") } },
                        dismissButton = { TextButton({ p.answer.complete(false) }) { Text("Cancel") } },
                    )
                }
            }
        }
    }

    private fun withPermissions(capture: Boolean = false, then: () -> Unit) {
        val wanted = buildList {
            if (capture) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) return then()
        afterPermissions = {
            // Notifications are optional; the others are required.
            val missing = wanted.filter {
                it != "android.permission.POST_NOTIFICATIONS" && checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) then()
            else model.notice.value = "Permission needed. Allow it in the app's settings."
        }
        permissions.launch(wanted.toTypedArray())
    }

    private fun connect(target: ConnectTarget): Unit = withPermissions(capture = true) {
        pendingTarget = target
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Ask for the whole display: a single-app share would limit capture to that app.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        projection.launch(intent)
    }

    /** While streaming, the hardware volume keys control the receiver. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> 0
        }
        if (direction == 0 || !AppBus.sender.value.connected) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) SenderService.send(Message.AdjustVolume(direction))
        return true
    }
}
