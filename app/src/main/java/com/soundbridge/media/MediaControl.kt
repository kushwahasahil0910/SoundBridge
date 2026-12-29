package com.soundbridge.media

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent

enum class Transport(val keyCode: Int) {
    PLAY_PAUSE(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
    NEXT(KeyEvent.KEYCODE_MEDIA_NEXT),
    PREVIOUS(KeyEvent.KEYCODE_MEDIA_PREVIOUS),
}

/**
 * Sends the same key events as headset buttons, which needs no permission. Notification access is
 * deliberately not used: Play Protect can block sideloaded apps that declare it.
 */
class MediaControl(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    fun isPlaying() = audio.isMusicActive

    fun send(command: Transport) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, command.keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, command.keyCode))
    }
}
