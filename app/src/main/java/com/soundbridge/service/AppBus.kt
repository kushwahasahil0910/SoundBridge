package com.soundbridge.service

import com.soundbridge.core.Message
import com.soundbridge.core.Quality
import com.soundbridge.media.NowPlaying
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class SenderState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Not streaming",
    val receiverName: String = "",
    val level: Float = 0f,
    val captureBlocked: Boolean = false,
    val nowPlaying: NowPlaying? = null,
    val remote: Message.ReceiverState? = null,
    val rttMs: Int = 0,
    val latencyMs: Int = 0,
    val quality: Quality = Quality.GOOD,
)

data class ReceiverState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val status: String = "Stopped",
    val senderName: String = "",
    val qrText: String = "",
    val address: String = "",
    val incoming: Boolean = false,
    val output: String = "",
    val volumePercent: Int = 0,
    val muted: Boolean = false,
    val bufferMs: Int = 0,
    val lossPercent: Float = 0f,
)

class Prompt(val title: String, val text: String, val answer: CompletableDeferred<Boolean> = CompletableDeferred())

/** In-process state shared by the services (writers) and the UI (reader). */
object AppBus {
    val sender = MutableStateFlow(SenderState())
    val receiver = MutableStateFlow(ReceiverState())
    val prompt = MutableStateFlow<Prompt?>(null)
    private val promptLock = Mutex()

    suspend fun ask(title: String, text: String): Boolean = promptLock.withLock {
        val request = Prompt(title, text)
        prompt.value = request
        try {
            withTimeoutOrNull(60_000) { request.answer.await() } ?: false
        } finally {
            prompt.value = null
        }
    }
}
