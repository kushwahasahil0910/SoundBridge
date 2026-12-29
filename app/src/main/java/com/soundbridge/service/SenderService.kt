package com.soundbridge.service

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.soundbridge.audio.CaptureEncoder
import com.soundbridge.core.*
import com.soundbridge.data.PairedDevice
import com.soundbridge.data.SettingsRepository
import com.soundbridge.media.MediaControl
import com.soundbridge.net.Discovery
import com.soundbridge.net.Found
import com.soundbridge.net.LocalNetwork
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.net.InetSocketAddress
import java.net.Socket

/** Which receiver to connect to and how to authenticate. */
class ConnectTarget(val deviceId: String, val name: String, val host: String, val port: Int, val mode: AuthMode, val secret: ByteArray?)

class SenderService : Service() {
    companion object {
        private const val STOP = "stop"
        /** Handed over in memory so that secrets are never put in an Intent. */
        private var pendingTarget: ConnectTarget? = null
        private var instance: SenderService? = null

        fun start(context: Context, target: ConnectTarget, resultCode: Int, data: Intent) {
            pendingTarget = target
            context.startForegroundService(
                Intent(context, SenderService::class.java).putExtra("code", resultCode).putExtra("data", data)
            )
        }

        fun send(message: Message) { instance?.outbox?.trySend(message) }
        fun stop() { instance?.shutdown("Not streaming") }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outbox = Channel<Message>(32, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    private val repository by lazy { SettingsRepository(applicationContext) }
    private val media by lazy { MediaControl(applicationContext) }
    private val locks by lazy { StreamingLocks(this) }
    private var projection: MediaProjection? = null
    private var capture: CaptureEncoder? = null
    @Volatile private var sink: AudioSender? = null
    @Volatile private var session: Session? = null
    @Volatile private var pendingSocket: Socket? = null
    @Volatile private var playing = false
    private var previousVolume: Int? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            shutdown("Not streaming")
            return START_NOT_STICKY
        }
        val target = pendingTarget
        pendingTarget = null
        val data: Intent? = intent?.let(::consentData)
        if (target == null || data == null || intent == null || capture != null) {
            if (capture == null) stopSelf()
            return START_NOT_STICKY
        }
        instance = this
        // Android 14+: the foreground service must be running before the projection is obtained.
        startForeground(1, streamingNotification(this, "Streaming to ${target.name}", STOP), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        AppBus.sender.value = SenderState(active = true, status = "Connecting", receiverName = target.name)
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val granted = manager.getMediaProjection(intent.getIntExtra("code", Activity.RESULT_CANCELED), data)!!
            projection = granted
            granted.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = shutdown("Android stopped audio capture (screen lock or stop button). Start again.")
            }, Handler(Looper.getMainLooper()))
            startCapture(granted)
        } catch (e: Exception) {
            shutdown("Cannot capture audio: ${e.message}")
            return START_NOT_STICKY
        }
        locks.acquire()
        scope.launch { connectLoop(target) }
        scope.launch { watchMedia() }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun consentData(intent: Intent): Intent? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
        else intent.getParcelableExtra<Intent>("data")

    private fun startCapture(granted: MediaProjection) {
        val detector = BlockedCaptureDetector()
        var frames = 0
        capture = CaptureEncoder(
            granted, 128_000,
            onFrame = { frame -> runCatching { sink?.send(frame) } }, // a Wi-Fi drop must not kill capture
            onPcm = { pcm ->
                val blocked = detector.update(isDigitalSilence(pcm), playing)
                if (++frames % 5 == 0) AppBus.sender.update { it.copy(level = audioLevel(pcm), captureBlocked = blocked) }
            },
            onError = { shutdown(it) },
        )
    }

    private suspend fun connectLoop(first: ConnectTarget) {
        var target = first
        var attempt = 0
        while (currentCoroutineContext().isActive) {
            try {
                connectOnce(target) { peerKey ->
                    target = ConnectTarget(target.deviceId, target.name, target.host, target.port, AuthMode.PAIRED, peerKey)
                    attempt = 0
                }
            } catch (e: AuthException) {
                shutdown(e.message ?: "Pairing failed")
                return
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                sink?.close()
                sink = null
                session?.close()
                session = null
            }
            currentCoroutineContext().ensureActive()
            AppBus.sender.update { it.copy(connected = false, status = "Reconnecting", remote = null) }
            delay(reconnectDelayMs(attempt++))
        }
    }

    private suspend fun connectOnce(target: ConnectTarget, onPaired: (ByteArray) -> Unit) = coroutineScope {
        val settings = repository.current()
        LocalNetwork.bindToWifi(this@SenderService)
        // The receiver gets a new port (and maybe a new address) each run, so look it up again.
        val found: Found? = withTimeoutOrNull(3000) {
            Discovery(this@SenderService).receivers().first { list -> list.any { it.deviceId == target.deviceId } }
                .first { it.deviceId == target.deviceId }
        }
        val host = found?.host ?: target.host
        val port = found?.port ?: target.port
        val socket = Socket().also { pendingSocket = it }
        val s = try {
            socket.connect(InetSocketAddress(host, port), 4000)
            Handshake.connect(socket, settings.identity, target.mode, target.secret) { code, peer ->
                runBlocking { AppBus.ask("Pair with ${peer.name}?", "Continue only if the receiver shows the same code:\n\n$code") }
            }
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        session = s
        if (s.peer.deviceId != target.deviceId) throw AuthException("A different device answered")
        repository.savePaired(PairedDevice(s.peer.deviceId, s.peer.name, true, s.pairingKey, host, port))
        onPaired(s.pairingKey)

        val encoder = capture ?: return@coroutineScope
        encoder.bitrate = settings.bitrate
        s.send(Message.StreamConfig(encoder.channels, settings.bitrate))
        while (outbox.tryReceive().isSuccess) Unit // drop commands queued while offline

        val jobs = mutableListOf<Job>()
        try {
            while (true) {
                when (val m = s.receive()) {
                    is Message.StreamReady -> {
                        sink = AudioSender(s.audioKey, s.remoteAddress, m.udpPort)
                        if (settings.silenceSender) silence()
                        AppBus.sender.update { it.copy(connected = true, status = "Streaming", receiverName = s.peer.name) }
                        jobs += launch { while (true) { s.send(Message.Ping(SystemClock.elapsedRealtimeNanos())); delay(1000) } }
                        jobs += launch { for (command in outbox) s.send(command) }
                    }
                    is Message.Pong -> {
                        val rtt = ((SystemClock.elapsedRealtimeNanos() - m.sentAtNanos) / 1_000_000).toInt()
                        AppBus.sender.update {
                            val r = it.remote
                            it.copy(
                                rttMs = rtt,
                                latencyMs = estimatedLatencyMs(rtt, r?.bufferMs ?: 0, r?.outputMs ?: 0),
                                quality = quality(rtt, r?.lossPercent ?: 0f),
                            )
                        }
                    }
                    is Message.ReceiverState -> AppBus.sender.update { it.copy(remote = m) }
                    Message.Bye -> { shutdown("The receiver disconnected"); break }
                    else -> Unit
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private suspend fun watchMedia() {
        while (true) {
            val now = media.nowPlaying()
            // Without notification access, fall back to "is anything playing?" for blocked-capture detection.
            playing = now?.playing ?: getSystemService(AudioManager::class.java).isMusicActive
            AppBus.sender.update { it.copy(nowPlaying = now) }
            delay(1000)
        }
    }

    /** Mutes this phone's speaker so the music is only heard from the receiver. */
    private fun silence() {
        if (previousVolume != null) return
        val audio = getSystemService(AudioManager::class.java)
        previousVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
    }

    private fun shutdown(reason: String) {
        Handler(Looper.getMainLooper()).post {
            if (stopping) return@post
            stopping = true
            val last = session
            session = null
            // Socket writes are not allowed on the main thread.
            Thread { runCatching { last?.send(Message.Bye) }; runCatching { last?.close() } }.start()
            pendingSocket?.takeIf { last == null }?.close()
            AppBus.prompt.value?.answer?.complete(false)
            scope.cancel()
            capture?.stop()
            capture = null
            sink?.close()
            sink = null
            projection?.stop()
            previousVolume?.let { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, it, 0) }
            locks.release()
            instance = null
            AppBus.sender.value = SenderState(status = reason)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (!stopping && instance === this) shutdown("Not streaming")
        super.onDestroy()
    }
}
