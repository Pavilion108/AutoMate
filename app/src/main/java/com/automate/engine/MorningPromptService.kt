package com.automate.engine

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.voice.BriefingSpeaker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Foreground service that actually speaks the morning briefing.
 *
 * The alarm broadcast only lives for a few seconds, which was not enough for a cold
 * start to fetch the briefing and initialise the neural TTS engine — the prompt was
 * posted but the process was frozen before a single word played. Running the speech
 * here keeps the process alive (shortService, max 3 minutes) until the utterance is
 * handed to the TTS engine.
 */
@AndroidEntryPoint
class MorningPromptService : Service() {

    @Inject lateinit var taskRunner: TaskRunner
    @Inject lateinit var variableStore: VariableStore
    @Inject lateinit var speaker: BriefingSpeaker

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed, continuing without foreground", t)
        }

        scope.launch {
            try {
                variableStore.setVariable("pending_prompt", "MORNING")
                awaitTtsReady()
                taskRunner.announceMorningPromptWithBriefing()
                // speak() hands the utterance to the TTS engine asynchronously; keep the
                // process alive briefly so a cold engine can start synthesising.
                delay(5_000L)
            } catch (t: Throwable) {
                Log.w(TAG, "Morning briefing speech failed", t)
            } finally {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Waits (up to ~20s) for the TTS engine so the first words are not dropped. */
    private suspend fun awaitTtsReady() {
        val deadline = System.currentTimeMillis() + 20_000L
        while (!speaker.isReady && System.currentTimeMillis() < deadline) {
            delay(250L)
        }
        if (!speaker.isReady) {
            Log.w(TAG, "TTS still not ready after 20s — speaking will be held by the engine")
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = "MORNING_PROMPT"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 106, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, AutoMateApp.CHANNEL_KEEP_ALIVE)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Morning briefing")
            .setContentText("Preparing your day…")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        private const val TAG = "MorningPromptService"
        private const val NOTIF_ID = 8890

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, MorningPromptService::class.java)
                )
                Log.i(TAG, "MorningPromptService start requested")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not start MorningPromptService", t)
            }
        }
    }
}
