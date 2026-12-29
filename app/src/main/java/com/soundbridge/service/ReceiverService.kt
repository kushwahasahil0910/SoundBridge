package com.soundbridge.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import com.soundbridge.audio.OpusPlayer
import com.soundbridge.core.*
import com.soundbridge.data.PairedDevice
import com.soundbridge.data.SettingsRepository
import com.soundbridge.net.Discovery
import com.soundbridge.net.LocalNetwork
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.roundToInt

class ReceiverService : Service() {
    companion object {
        private const val STOP = "stop"
        private const val DISCONNECT = "disconnect"
        private var instance: ReceiverService? = null

        fun start(context: Context) = context.startForegroundService(Intent(context, ReceiverService::class.java))
        fun stop(context: Context) { context.stopService(Intent(context, ReceiverService::class.java)) }
        fun disconnect() { instance?.dropSender() }
    }

    private class Link(val session: Session) {
        var audio: AudioReceiver? = null
        var player: OpusPlayer? = null
        @Volatile var lastPacketAt = 0L
        fun close() {
            audio?.close()
            player?.stop()
            session.close()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository by lazy { SettingsRepository(applicationContext) }
    private val locks by lazy { StreamingLocks(this) }
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private var server: ServerSocket? = null
    private var stopAdvertising: (() -> Unit)? = null
    private val linkLock = Any()
    @Volatile private var link: Link? = null
    @Volatile private var qrSecret = Crypto.randomBytes(32)

    /** Headphones unplugged: stay quiet instead of blasting the phone speaker. */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            link?.player?.setMuted(true)
            AppBus.receiver.update { it.copy(muted = true) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopSelf()
            DISCONNECT -> dropSender()
            else -> if (instance == null) begin()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        instance = this
        startForeground(1, streamingNotification(this, "Waiting for a sender", STOP), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        locks.acquire()
        registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        AppBus.receiver.value = ReceiverState(active = true, status = "Waiting for a sender")
        scope.launch {
            try {
                serve()
            } catch (e: Exception) {
                if (isActive) AppBus.receiver.update { it.copy(status = "Receiver error: ${e.message}") }
            }
        }
    }

    private suspend fun serve() = coroutineScope {
        val identity = repository.current().identity
        LocalNetwork.bindToWifi(this@ReceiverService)
        val socket = ServerSocket(0).also { server = it }
        stopAdvertising = Discovery(this@ReceiverService).advertise(identity, socket.localPort)
        publishQr(identity, socket.localPort)
        launch {
            // The address changes when Wi-Fi reconnects, so keep the QR code current.
            while (true) {
                delay(3000)
                publishQr(identity, socket.localPort)
            }
        }
        while (isActive) {
            val client = socket.accept()
            launch { handle(client, identity, socket.localPort) }
        }
    }

    private fun publishQr(identity: Identity, port: Int) {
        val host = LocalNetwork.address()
        AppBus.receiver.update {
            it.copy(
                address = host?.let { h -> "$h:$port" } ?: "No Wi-Fi",
                qrText = host?.let { h -> PairingQr(h, port, identity.deviceId, qrSecret).encodeText() }.orEmpty(),
            )
        }
    }

    private suspend fun handle(client: Socket, identity: Identity, port: Int) {
        var mine: Link? = null
        try {
            val settings = repository.current()
            val session = Handshake.accept(
                client, identity,
                secretFor = { mode, peer ->
                    if (mode == AuthMode.QR) qrSecret
                    else settings.paired.firstOrNull { !it.isReceiver && it.deviceId == peer.deviceId }?.key
                },
                approve = { peer, mode, code ->
                    when {
                        mode == AuthMode.QR -> true
                        mode == AuthMode.PAIRED && settings.autoReconnect -> true
                        else -> runBlocking {
                            alertNotification(this@ReceiverService, "${peer.name} wants to connect")
                            AppBus.ask(
                                "${peer.name} wants to connect",
                                code?.let { "Accept only if the sender shows the same code:\n\n$it" } ?: "Allow this paired device?",
                            )
                        }
                    }
                },
            )
            if (session.mode == AuthMode.QR) qrSecret = Crypto.randomBytes(32)
            publishQr(identity, port)
            repository.savePaired(PairedDevice(session.peer.deviceId, session.peer.name, false, session.pairingKey))
            val current = Link(session)
            mine = current
            val old = synchronized(linkLock) { link.also { link = current } }
            if (old != null) {
                if (old.session.peer.deviceId != session.peer.deviceId) runCatching { old.session.send(Message.Bye) }
                old.close()
            }
            stream(current)
        } catch (e: Exception) {
            if (mine == null && e is AuthException) AppBus.receiver.update { it.copy(status = "Rejected: ${e.message}") }
        } finally {
            client.close()
            mine?.let { finished ->
                val wasCurrent = synchronized(linkLock) { (link === finished).also { if (it) link = null } }
                finished.close()
                if (wasCurrent) AppBus.receiver.update {
                    it.copy(connected = false, incoming = false, senderName = "", status = "Waiting for a sender")
                }
            }
        }
    }

    private suspend fun stream(current: Link) = coroutineScope {
        val session = current.session
        val config = session.receive() as? Message.StreamConfig ?: return@coroutineScope
        val jitter = JitterBuffer()
        val audio = AudioReceiver(session.audioKey).also { current.audio = it }
        val player = OpusPlayer(config.channels, jitter) { error -> AppBus.receiver.update { it.copy(status = error) }; session.close() }
        current.player = player
        AppBus.receiver.update { it.copy(connected = true, muted = false, senderName = session.peer.name, status = "Connected") }

        Thread({
            while (true) {
                val (seq, data) = audio.receive() ?: break
                current.lastPacketAt = SystemClock.elapsedRealtime()
                jitter.offer(seq, data, SystemClock.elapsedRealtimeNanos() / 1_000_000.0)
            }
        }, "udp").start()
        session.send(Message.StreamReady(audio.port))

        var loss = 0f
        var muted = false
        fun report() {
            val percent = volumePercent()
            val buffer = jitter.targetFrames * FRAME_MS
            muted = AppBus.receiver.value.muted
            session.send(Message.ReceiverState(percent, muted, player.outputName, buffer, player.outputLatencyMs, loss))
            AppBus.receiver.update {
                it.copy(
                    volumePercent = percent, output = player.outputName, bufferMs = buffer, lossPercent = loss,
                    incoming = SystemClock.elapsedRealtime() - current.lastPacketAt < 1000,
                )
            }
        }
        val ticker = launch {
            while (true) {
                loss = jitter.takeLossPercent()
                runCatching { report() }
                delay(1000)
            }
        }
        try {
            while (true) {
                when (val m = session.receive()) {
                    is Message.Ping -> session.send(Message.Pong(m.sentAtNanos))
                    is Message.SetVolume -> { setVolume(m.percent); report() }
                    is Message.AdjustVolume -> {
                        audioManager.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            if (m.direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0,
                        )
                        report()
                    }
                    is Message.SetMute -> {
                        player.setMuted(m.muted)
                        AppBus.receiver.update { it.copy(muted = m.muted) }
                        report()
                    }
                    Message.Bye -> break
                    else -> Unit
                }
            }
        } finally {
            ticker.cancel()
            current.audio?.close()
        }
    }

    private fun volumePercent(): Int {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    private fun setVolume(percent: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * max / 100f).roundToInt(), 0)
    }

    private fun dropSender() {
        val current = link ?: return
        scope.launch {
            runCatching { current.session.send(Message.Bye) }
            current.session.close()
        }
    }

    override fun onDestroy() {
        val current = link
        link = null
        // Socket writes are not allowed on the main thread.
        val farewell = Thread { runCatching { current?.session?.send(Message.Bye) } }.apply { start() }
        farewell.join(300)
        AppBus.prompt.value?.answer?.complete(false)
        stopAdvertising?.invoke()
        server?.close()
        scope.cancel()
        current?.close()
        if (instance != null) {
            unregisterReceiver(noisy)
            locks.release()
        }
        instance = null
        AppBus.receiver.value = ReceiverState()
        super.onDestroy()
    }
}
