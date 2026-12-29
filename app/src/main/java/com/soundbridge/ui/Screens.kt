package com.soundbridge.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.soundbridge.core.AuthMode
import com.soundbridge.core.Message
import com.soundbridge.media.Transport
import com.soundbridge.net.LocalNetwork
import com.soundbridge.service.*
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private enum class Screen { HOME, SENDER, RECEIVER, SETTINGS }

@Composable
fun App(model: MainViewModel, onConnect: (ConnectTarget) -> Unit, onScan: () -> Unit, onStartReceiver: () -> Unit, onOpenSender: (() -> Unit) -> Unit) {
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var pocket by rememberSaveable { mutableStateOf(false) }
    val sender by AppBus.sender.collectAsStateWithLifecycle()
    BackHandler(screen != Screen.HOME) { screen = Screen.HOME }
    if (pocket && sender.active) return PocketMode { pocket = false }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (screen != Screen.HOME) TextButton({ screen = Screen.HOME }) { Text("← Home") }
            when (screen) {
                Screen.HOME -> Home(model, { next -> if (next == Screen.SENDER) onOpenSender { screen = next } else screen = next }, onConnect)
                Screen.SENDER -> SenderScreen(model, onConnect, onScan) { pocket = true }
                Screen.RECEIVER -> ReceiverScreen(onStartReceiver)
                Screen.SETTINGS -> SettingsScreen(model)
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Home(model: MainViewModel, go: (Screen) -> Unit, onConnect: (ConnectTarget) -> Unit) {
    val settings by model.settings.collectAsStateWithLifecycle()
    var address by remember { mutableStateOf(LocalNetwork.address()) }
    LaunchedEffect(Unit) { while (true) { delay(2000); address = LocalNetwork.address() } }

    Text("SoundBridge", style = MaterialTheme.typography.headlineLarge)
    Text("${settings.deviceName}\n" + (address?.let { "Wi-Fi connected · $it" } ?: "Wi-Fi not connected"))
    Button({ go(Screen.SENDER) }, Modifier.fillMaxWidth().height(96.dp)) { Text("Start as Sender") }
    FilledTonalButton({ go(Screen.RECEIVER) }, Modifier.fillMaxWidth().height(96.dp)) { Text("Start as Receiver") }
    if (settings.paired.isNotEmpty()) Section("Paired devices") {
        settings.paired.forEach { device ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(device.name)
                    Text(if (device.isReceiver) "Receiver" else "Sender", style = MaterialTheme.typography.bodySmall)
                }
                if (device.isReceiver) TextButton({
                    go(Screen.SENDER)
                    onConnect(ConnectTarget(device.deviceId, device.name, device.host, device.port, AuthMode.PAIRED, device.key))
                }) { Text("Connect") }
                TextButton({ model.unpair(device) }) { Text("Unpair") }
            }
        }
    }
    OutlinedButton({ go(Screen.SETTINGS) }, Modifier.fillMaxWidth()) { Text("Settings") }
}

@Composable
private fun SenderScreen(model: MainViewModel, onConnect: (ConnectTarget) -> Unit, onScan: () -> Unit, onPocket: () -> Unit) {
    val state by AppBus.sender.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    Text("Sender", style = MaterialTheme.typography.headlineMedium)
    Text(state.status)

    if (!state.active) {
        val found by model.receivers.collectAsStateWithLifecycle()
        Button(onScan, Modifier.fillMaxWidth()) { Text("Scan receiver QR code") }
        Section("Receivers on this Wi-Fi") {
            if (found.isEmpty()) Text("Searching… Open \"Start as Receiver\" on the other phone.")
            found.forEach { r ->
                val known = settings.paired.firstOrNull { it.isReceiver && it.deviceId == r.deviceId }
                OutlinedButton({
                    onConnect(ConnectTarget(r.deviceId, r.name, r.host, r.port, if (known != null) AuthMode.PAIRED else AuthMode.CODE, known?.key))
                }, Modifier.fillMaxWidth()) { Text(if (known != null) "${r.name} (paired)" else r.name) }
            }
        }
        return
    }

    Section(state.receiverName) {
        Text(if (state.connected) "Streaming ON" else "Streaming OFF")
        LinearProgressIndicator(progress = { state.level }, modifier = Modifier.fillMaxWidth())
        if (state.connected) {
            Text("Connection ${state.quality.name.lowercase()} · ping ${state.rttMs} ms · estimated latency ${state.latencyMs} ms")
        }
        if (state.captureBlocked) Text(
            "Music is playing but only silence is being captured. The app may block capture or use DRM. " +
                "If other apps are silent too, turn off \"Silence this phone\" in Settings.",
            color = MaterialTheme.colorScheme.error,
        )
    }

    var access by remember { mutableStateOf(model.hasMediaAccess()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); access = model.hasMediaAccess() } }
    val context = LocalContext.current
    Section("Playback on this phone") {
        val now = state.nowPlaying
        if (!access) {
            Text("Notification access is needed to control your music app.")
            Button({ context.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) { Text("Allow access") }
        } else {
            Text(now?.let { "${it.app}\n${it.title}" } ?: "Nothing playing")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            OutlinedButton({ model.transport(Transport.PREVIOUS) }) { Text("Previous") }
            Button({ model.transport(Transport.PLAY_PAUSE) }) { Text(if (now?.playing == true) "Pause" else "Play") }
            OutlinedButton({ model.transport(Transport.NEXT) }) { Text("Next") }
        }
    }

    state.remote?.let { remote ->
        Section("Receiver volume · ${remote.output}") {
            var dragged by remember { mutableStateOf<Float?>(null) }
            val shown = dragged ?: remote.volumePercent.toFloat()
            Text("${shown.roundToInt()}%" + if (remote.muted) " (muted)" else "")
            Slider(
                value = shown, valueRange = 0f..100f,
                onValueChange = { dragged = it; SenderService.send(Message.SetVolume(it.roundToInt())) },
                onValueChangeFinished = { dragged = null },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ SenderService.send(Message.AdjustVolume(-1)) }) { Text("Vol −") }
                OutlinedButton({ SenderService.send(Message.AdjustVolume(1)) }) { Text("Vol +") }
                FilledTonalButton({ SenderService.send(Message.SetMute(!remote.muted)) }) {
                    Text(if (remote.muted) "Unmute" else "Mute")
                }
            }
        }
    }
    OutlinedButton(onPocket, Modifier.fillMaxWidth()) { Text("Pocket mode (black screen)") }
    Button({ SenderService.stop() }, Modifier.fillMaxWidth()) { Text("Disconnect") }
}

/** Android 15+ ends capture when the phone locks, so keep it unlocked with a black, touch-proof screen. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PocketMode(onExit: () -> Unit) {
    val window = (LocalContext.current as ComponentActivity).window
    DisposableEffect(Unit) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        window.addFlags(flag)
        window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        onDispose {
            window.clearFlags(flag)
            window.attributes = window.attributes.apply { screenBrightness = -1f }
        }
    }
    BackHandler(onBack = onExit)
    Box(
        Modifier.fillMaxSize().background(Color.Black).combinedClickable(onClick = {}, onLongClick = onExit),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Text("Hold to exit · volume keys control the receiver", Modifier.safeDrawingPadding().padding(24.dp), color = Color.DarkGray)
    }
}

@Composable
private fun ReceiverScreen(onStart: () -> Unit) {
    val state by AppBus.receiver.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Text("Receiver", style = MaterialTheme.typography.headlineMedium)
    Text(state.status)
    if (!state.active) {
        Button(onStart, Modifier.fillMaxWidth()) { Text("Start receiving") }
        return
    }
    if (state.connected) {
        Section(state.senderName) {
            Text("Incoming audio: " + if (state.incoming) "receiving" else "waiting")
            Text("Output: ${state.output}")
            Text("Volume: ${state.volumePercent}%" + if (state.muted) " (muted by sender or unplug)" else "")
            Text("Buffer ${state.bufferMs} ms · packet loss ${"%.1f".format(state.lossPercent)}%")
        }
        Button({ ReceiverService.disconnect() }, Modifier.fillMaxWidth()) { Text("Disconnect") }
    } else if (state.qrText.isNotEmpty()) {
        Section("Scan from the sender") {
            val image = remember(state.qrText) { qrBitmap(state.qrText).asImageBitmap() }
            Image(image, "Pairing QR code", Modifier.fillMaxWidth().aspectRatio(1f))
            Text("Or pick this phone from the sender's list. Address: ${state.address}")
        }
    } else {
        Text("Connect to Wi-Fi to continue.")
    }
    OutlinedButton({
        context.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }, Modifier.fillMaxWidth()) { Text("Battery settings (set to Unrestricted)") }
    OutlinedButton({ ReceiverService.stop(context) }, Modifier.fillMaxWidth()) { Text("Stop receiver") }
}

private fun qrBitmap(text: String): Bitmap {
    val size = 512
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
    val pixels = IntArray(size * size) {
        if (matrix.get(it % size, it / size)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}

@Composable
private fun SettingsScreen(model: MainViewModel) {
    val settings by model.settings.collectAsStateWithLifecycle()
    Text("Settings", style = MaterialTheme.typography.headlineMedium)
    var name by remember(settings.deviceId) { mutableStateOf(settings.deviceName) }
    OutlinedTextField(name, { name = it.take(40); model.setName(name) }, Modifier.fillMaxWidth(), label = { Text("Device name") })
    Section("Audio quality (applies on next connection)") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(64_000, 96_000, 128_000, 192_000).forEach { rate ->
                FilterChip(settings.bitrate == rate, { model.setBitrate(rate) }, { Text("${rate / 1000}k") })
            }
        }
    }
    Toggle("Silence this phone while sending", settings.silenceSender) { model.setSilence(it) }
    Toggle("Receiver: accept paired senders automatically", settings.autoReconnect) { model.setAutoReconnect(it) }
}

@Composable
private fun Toggle(label: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change)
    }
}
