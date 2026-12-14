package com.automate.engine

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class JobEngineStatus(
    val connected: Boolean = false,
    val isEngineRunning: Boolean = false,
    val needsHuman: Boolean = false,
    val humanPrompt: String = "",
    val currentUrl: String = "",
    val currentTitle: String = "",
    val statusText: String = "Checking...",
    val totalApplied: Int = 0,
    val queuedLeads: Int = 0,
    val activeMode: String = "",
    val screenshotBitmap: Bitmap? = null
)

object JobApplyBridge {
    private const val TAG = "JobApplyBridge"
    const val ACTION_JOB_VERIFICATION = "com.automate.JOB_VERIFICATION"
    private const val PREFS_NAME = "job_apply_bridge"
    private const val KEY_SERVER_URL = "server_url"
    private const val DEFAULT_SERVER_URL = "http://192.168.0.128:8088"
    private const val NOTIFICATION_ID = 9088

    private val _status = MutableStateFlow(JobEngineStatus())
    val status: StateFlow<JobEngineStatus> = _status

    private val _manualOpenCounter = MutableStateFlow(0)
    val manualOpenCounter: StateFlow<Int> = _manualOpenCounter

    private var lastAlertedPrompt: String? = null

    fun requestOpenVerificationDialog() {
        _manualOpenCounter.value += 1
    }

    fun getServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)?.trim()?.trimEnd('/')
            ?: DEFAULT_SERVER_URL
    }

    fun setServerUrl(context: Context, url: String) {
        val clean = url.trim().trimEnd('/')
        if (clean.isNotBlank()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SERVER_URL, clean)
                .apply()
        }
    }

    suspend fun pollAndNotify(context: Context): JobEngineStatus = withContext(Dispatchers.IO) {
        val base = getServerUrl(context)
        try {
            val conn = (URL("$base/api/verification-status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 6000
            }
            val code = conn.responseCode
            if (code == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val needsHuman = json.optBoolean("needs_human", false)
                val prompt = json.optString("human_prompt", "")
                val b64 = json.optString("screenshot_b64", "")
                var bmp = if (b64.isNotBlank()) {
                    try {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } catch (_: Exception) { null }
                } else null
                if (bmp == null && needsHuman) {
                    bmp = fetchCurrentFrame(base)
                }

                val next = JobEngineStatus(
                    connected = true,
                    isEngineRunning = json.optBoolean("is_running", false),
                    needsHuman = needsHuman,
                    humanPrompt = prompt,
                    currentUrl = json.optString("url", ""),
                    currentTitle = json.optString("title", ""),
                    statusText = json.optString("status", "Running"),
                    totalApplied = json.optInt("total_applied", 0),
                    queuedLeads = json.optInt("queued_leads_count", 0),
                    activeMode = json.optString("active_mode", ""),
                    screenshotBitmap = bmp
                )
                _status.value = next

                if (needsHuman && prompt.isNotBlank() && prompt != lastAlertedPrompt) {
                    lastAlertedPrompt = prompt
                    showVerificationNotification(context, prompt)
                    speakVerificationAlertIfAudible(context)
                } else if (!needsHuman) {
                    lastAlertedPrompt = null
                }
                return@withContext next
            }
        } catch (e: Exception) {
            Log.d(TAG, "Poll failed ($base): ${e.message}")
        }
        val offline = _status.value.copy(connected = false, statusText = "Engine Offline / Unreachable")
        _status.value = offline
        offline
    }

    suspend fun submitHumanAction(context: Context, action: String, value: String = ""): Boolean =
        withContext(Dispatchers.IO) {
            val base = getServerUrl(context)
            try {
                val conn = (URL("$base/api/human-action").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                val payload = JSONObject().apply {
                    put("action", action)
                    put("value", value)
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val ok = conn.responseCode in 200..299
                if (ok) {
                    lastAlertedPrompt = null
                    val nm = context.getSystemService(NotificationManager::class.java)
                    nm.cancel(NOTIFICATION_ID)
                    _status.value = _status.value.copy(needsHuman = false, humanPrompt = "")
                }
                ok
            } catch (e: Exception) {
                Log.e(TAG, "submitHumanAction error: ${e.message}")
                false
            }
        }

    suspend fun submitLead(
        context: Context,
        url: String,
        roleHint: String = "",
        companyHint: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val base = getServerUrl(context)
        try {
            val conn = (URL("$base/api/leads/add").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 6000
                readTimeout = 6000
            }
            val payload = JSONObject().apply {
                put("url", url.trim())
                put("role", roleHint.trim())
                put("company", companyHint.trim())
                put("source", "automate_android")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val code = conn.responseCode
            val respText = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            val statusMsg = try {
                JSONObject(respText).optString("status", if (code == 200) "queued" else "error")
            } catch (_: Exception) {
                if (code == 200) "queued" else "error"
            }
            Pair(code in 200..299, statusMsg)
        } catch (e: Exception) {
            Log.e(TAG, "submitLead error: ${e.message}")
            Pair(false, e.message ?: "Network error")
        }
    }

    private fun showVerificationNotification(context: Context, prompt: String) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_JOB_VERIFICATION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_JOB_VERIFICATION)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Job Verification Required")
            .setContentText(prompt)
            .setStyle(NotificationCompat.BigTextStyle().bigText(prompt))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, notification)
    }

    private fun fetchCurrentFrame(baseUrl: String): Bitmap? {
        return try {
            val conn = (URL("$baseUrl/api/current-frame").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 5000
            }
            if (conn.responseCode == 200) {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun startEngine(context: Context): Boolean = withContext(Dispatchers.IO) {
        val base = getServerUrl(context)
        try {
            val conn = (URL("$base/api/apply/start").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 6000
                readTimeout = 6000
            }
            val payload = JSONObject().apply {
                put("mode", "rotation")
                put("direction", "rotation")
                put("target", 1250)
            }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val ok = conn.responseCode in 200..299
            if (ok) pollAndNotify(context)
            ok
        } catch (e: Exception) {
            Log.e(TAG, "startEngine error: ${e.message}")
            false
        }
    }

    suspend fun stopEngine(context: Context): Boolean = withContext(Dispatchers.IO) {
        val base = getServerUrl(context)
        try {
            val conn = (URL("$base/api/apply/stop").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 6000
                readTimeout = 6000
            }
            OutputStreamWriter(conn.outputStream).use { it.write("{}") }
            val ok = conn.responseCode in 200..299
            if (ok) pollAndNotify(context)
            ok
        } catch (e: Exception) {
            Log.e(TAG, "stopEngine error: ${e.message}")
            false
        }
    }

    private fun speakVerificationAlertIfAudible(context: Context) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager == null || audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
                Log.i(TAG, "Phone is on Silent/Vibrate; suppressing verification TTS alert.")
                return
            }
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                Log.i(TAG, "Do Not Disturb active; suppressing verification TTS alert.")
                return
            }
            val entryPoint = EntryPointAccessors.fromApplication(
                context.applicationContext,
                AutoMateApp.AutomationEntryPoint::class.java
            )
            entryPoint.briefingSpeaker().speak("Verification, your attention required")
        } catch (e: Exception) {
            Log.w(TAG, "Could not speak verification alert: ${e.message}")
        }
    }
}
