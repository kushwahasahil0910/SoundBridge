package com.soundbridge.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat

/** Exists only so Android lets us list media sessions. It never reads notifications. */
class MediaListenerService : NotificationListenerService()

data class NowPlaying(val app: String, val title: String, val playing: Boolean)

enum class Transport { PLAY_PAUSE, NEXT, PREVIOUS }

class MediaControl(private val context: Context) {
    private val manager = context.getSystemService(MediaSessionManager::class.java)

    fun hasAccess() = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

    private fun controller(): MediaController? {
        if (!hasAccess()) return null
        val sessions = runCatching {
            manager.getActiveSessions(ComponentName(context, MediaListenerService::class.java))
        }.getOrDefault(emptyList()).filter { it.packageName != context.packageName }
        return sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
    }

    private fun label(packageName: String) = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault("Media app")

    fun nowPlaying(): NowPlaying? = controller()?.let { c ->
        val title = listOfNotNull(
            c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            c.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
        ).joinToString(" · ")
        NowPlaying(label(c.packageName), title, c.playbackState?.state == PlaybackState.STATE_PLAYING)
    }

    /** Returns a message to show the user if the command could not be sent. */
    fun send(command: Transport): String? {
        if (!hasAccess()) return "Allow notification access to control playback"
        val c = controller() ?: return "No active media session. Start playing something first"
        val state = c.playbackState
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val needed = when (command) {
            Transport.PLAY_PAUSE -> (if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY) or PlaybackState.ACTION_PLAY_PAUSE
            Transport.NEXT -> PlaybackState.ACTION_SKIP_TO_NEXT
            Transport.PREVIOUS -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
        }
        if (state != null && state.actions and needed == 0L) return "${label(c.packageName)} does not support this control"
        val controls = c.transportControls
        when (command) {
            Transport.PLAY_PAUSE -> if (playing) controls.pause() else controls.play()
            Transport.NEXT -> controls.skipToNext()
            Transport.PREVIOUS -> controls.skipToPrevious()
        }
        return null
    }
}
