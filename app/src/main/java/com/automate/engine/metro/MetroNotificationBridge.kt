package com.automate.engine.metro

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Bridges WhatsApp Metro Bot notifications and NoiseFit Halo Plus alert fallback.
 */
object MetroNotificationBridge {

    private const val TAG = "MetroNotifBridge"
    private const val CHANNEL_ID = "automate_metro_watch_sync"
    private const val CHANNEL_NAME = "Metro Watch Sync"
    private const val NOTIF_ID = 9401

    private val paymentSuccessKeywords = listOf(
        "payment successful",
        "ticket booked",
        "qr ticket",
        "booking confirmed"
    )

    fun isPaymentConfirmedMessage(text: String): Boolean {
        val lower = text.lowercase()
        return paymentSuccessKeywords.any { lower.contains(it) }
    }

    fun showMetroTicketNotification(context: Context, title: String, body: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Mirrored to NoiseFit Halo Plus for Metro QR alerts"
            }
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        manager.notify(NOTIF_ID, notification)
    }

    fun launchNoiseFit(context: Context): Boolean {
        val launchIntent: Intent? = context.packageManager
            .getLaunchIntentForPackage(MetroWatchSyncManager.PKG_NOISEFIT)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

        return if (launchIntent != null) {
            context.startActivity(launchIntent)
            true
        } else {
            Log.w(TAG, "NoiseFit app (${MetroWatchSyncManager.PKG_NOISEFIT}) not found")
            false
        }
    }
}
