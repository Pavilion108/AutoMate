package com.automate.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.automate.MainActivity

/**
 * Accessibility cannot be self-granted on stock Android, so the only correct behaviour is
 * to detect the state accurately and ask the user once, clearly, with a link to the exact
 * settings page.
 *
 * MIUI kills this app's process repeatedly, and every kill used to re-post the same
 * "enable Accessibility" notification, which looked like a nagging loop even though the
 * user had already enabled it. The notification is now rate-limited to once per ten
 * minutes so a dying service cannot spam the user.
 */
object AccessibilityNotifier {

    private const val TAG = "AccessibilityNotifier"
    private const val CHANNEL_ID = "accessibility_action_required"
    private const val NOTIFICATION_ID = 8891
    private const val MIN_REPOST_MS = 10 * 60 * 1000L

    /** Monotonic clock of the last notification, so a dying-service loop cannot spam. */
    @Volatile
    private var lastPostedElapsedMs = android.os.SystemClock.elapsedRealtime()

    fun postActionRequired(context: Context) {
        // Accessibility UI tapping is completely removed; do not show alerts
        Log.d(TAG, "postActionRequired suppressed: accessibility UI tapping removed")
    }

    fun clear(context: Context) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }
}