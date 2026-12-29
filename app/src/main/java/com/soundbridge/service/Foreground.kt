package com.soundbridge.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import com.soundbridge.R
import com.soundbridge.ui.MainActivity

private const val CHANNEL = "streaming"
private const val ALERTS = "alerts"

private fun channels(context: Context) = context.getSystemService(NotificationManager::class.java).apply {
    createNotificationChannel(NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_LOW))
    createNotificationChannel(NotificationChannel(ALERTS, "Connection requests", NotificationManager.IMPORTANCE_HIGH))
}

private fun openApp(context: Context) = PendingIntent.getActivity(
    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
)

fun streamingNotification(service: Service, text: String, stopAction: String): Notification {
    channels(service)
    val stop = PendingIntent.getService(
        service, 1, Intent(service, service.javaClass).setAction(stopAction), PendingIntent.FLAG_IMMUTABLE
    )
    return Notification.Builder(service, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("SoundBridge")
        .setContentText(text)
        .setContentIntent(openApp(service))
        .setOngoing(true)
        .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
        .build()
}

fun alertNotification(context: Context, text: String) {
    channels(context).notify(
        2, Notification.Builder(context, ALERTS).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("SoundBridge").setContentText(text)
            .setContentIntent(openApp(context)).setAutoCancel(true).build()
    )
}

/** Keeps CPU and Wi-Fi awake while streaming. */
class StreamingLocks(context: Context) {
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "soundbridge:stream")

    @Suppress("DEPRECATION")
    private val wifi = context.getSystemService(WifiManager::class.java).createWifiLock(
        if (Build.VERSION.SDK_INT >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
        "soundbridge:wifi",
    )

    @android.annotation.SuppressLint("WakelockTimeout") // released when the service is destroyed
    fun acquire() {
        wake.acquire()
        wifi.acquire()
    }

    fun release() {
        if (wake.isHeld) wake.release()
        if (wifi.isHeld) wifi.release()
    }
}
