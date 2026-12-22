package dev.fiozxr.usersend.notif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import dev.fiozxr.usersend.MainActivity
import dev.fiozxr.usersend.R
import dev.fiozxr.usersend.service.ShareService

object Notifs {

    const val CHANNEL_SERVICE = "service"
    const val CHANNEL_TRANSFER = "transfer"
    const val NOTIF_SERVICE = 1
    const val NOTIF_DONE = 2

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Sharing service", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps the local web server alive while sharing"
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TRANSFER, "Transfers", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun serviceNotification(context: Context, port: Int): Notification {
        val openIntent = Intent(context, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            context, 0, openIntent, PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(context, ShareService::class.java).setAction(ShareService.ACTION_STOP)
        val stopPi = PendingIntent.getService(
            context, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("Sharing on port $port · local network only")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    fun transferDone(context: Context, title: String, text: String): Notification {
        val openPi = PendingIntent.getActivity(
            context,
            2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()
    }
}
