package com.automate.profiles.metro

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.engine.CodespacePipeline
import com.automate.engine.VariableStore
import com.automate.voice.BriefingSpeaker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MetroTicketFlow @Inject constructor(
    @ApplicationContext private val context: Context,
    private val variableStore: VariableStore,
    private val speaker: BriefingSpeaker
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val TAG = "MetroTicketFlow"
        private const val NOTIF_ID = 8889
    }

    fun start(tripTypeOverride: String? = null) {
        job?.cancel()
        job = scope.launch {
            acquireWakeLock()
            Log.i(TAG, "Starting Browser-Level Metro Ticket booking flow (override=$tripTypeOverride)")
            runCatching { variableStore.setVariable("metro_booking_active", "true", "BOOLEAN") }

            val botNumber = runCatching { variableStore.getStringVariable("metro_bot_number") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_BOT_NUMBER }
            val rawSource = runCatching { variableStore.getStringVariable("metro_source_station") }
                .getOrDefault("")
            val source = if (rawSource.isBlank() || rawSource.equals("kurla", ignoreCase = true)) {
                MetroTicketProfile.DEFAULT_SOURCE
            } else {
                rawSource
            }
            val destination = runCatching { variableStore.getStringVariable("metro_dest_station") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_DESTINATION }
            val tripType = tripTypeOverride ?: runCatching { variableStore.getStringVariable("metro_trip_type") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_TRIP_TYPE }
            val message = runCatching { variableStore.getStringVariable("metro_initial_message") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_INITIAL_MESSAGE }

            Log.i(TAG, "Config: from=$source, to=$destination, type=$tripType via Headless Cloud Browser")
            sendNotification("Booking Metro Ticket", "Booking $tripType ticket: $source to $destination via Cloud Browser...")
            speaker.speak("Booking your Mumbai Metro $tripType ticket from $source to $destination via browser automation.")

            try {
                // 1. Trigger cloud/desktop browser automation pipeline (NO phone UI tapping, NO phone WhatsApp launch)
                val pipelineTriggered = CodespacePipeline.triggerMetroBooking(variableStore, tripType)
                Log.i(TAG, "Cloud browser Metro booking trigger result: $pipelineTriggered")

                // 2. Poll for booked ticket from browser automation pipeline
                var ticketFetched = false
                repeat(5) { attempt ->
                    delay(3000L)
                    val fetched = CodespacePipeline.fetchMetroTicket(context, variableStore, isReturn = false)
                    if (fetched) {
                        ticketFetched = true
                        return@repeat
                    }
                }

                if (tripType.equals("Return", ignoreCase = true)) {
                    CodespacePipeline.fetchMetroTicket(context, variableStore, isReturn = true)
                }

                // 3. Display outward ticket on watch if already present; otherwise prompt user
                val hasTicket = isOutwardTicketReady()
                if (hasTicket) {
                    val isNear = checkNearStation()
                    if (isNear) {
                        Log.i(TAG, "User near departure station — displaying Outward Ticket on watch immediately")
                        showOutwardTicketOnWatch()
                    } else {
                        Log.i(TAG, "Ticket ready! Outward Ticket will display on watch when arriving near station")
                        sendNotification("Metro Ticket Ready", "QR Code ready. Will show on watch near station.")
                        speaker.speak("Your Mumbai Metro ticket is ready. It will appear on your watch when you arrive at the station.")
                    }
                } else {
                    sendNotification("Metro Booking Dispatched", "Ticket booking dispatched to cloud browser automation.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Metro ticket flow error", e)
                sendNotification("Booking Error", e.message ?: "Unknown error")
            } finally {
                runCatching { variableStore.setVariable("metro_booking_active", "false", "BOOLEAN") }
                delay(60000)
                releaseWakeLock()
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        releaseWakeLock()
    }

    private fun launchBotChat(botNumber: String, message: String): Boolean {
        return try {
            val clean = botNumber.replace("+", "").replace(" ", "").replace("-", "")
            val encodedMsg = URLEncoder.encode(message, "UTF-8")
            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$clean&text=$encodedMsg")
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(fallbackIntent)
            }
            Log.i(TAG, "Launched WhatsApp deep link for $clean")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch WhatsApp deep link", e)
            false
        }
    }

    private fun saveTicketBitmap(bitmap: Bitmap, isReturn: Boolean) {
        val fileName = if (isReturn) "metro_return_qr.png" else "metro_outward_qr.png"
        val file = File(context.filesDir, fileName)
        try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            Log.i(TAG, "Saved ticket QR bitmap to ${file.absolutePath} (return=$isReturn)")
            scope.launch {
                if (isReturn) {
                    variableStore.setReturnTicketReady(true)
                } else {
                    variableStore.setOutwardTicketReady(true)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save ticket QR bitmap", e)
        }

        savePublicGalleryCopy(bitmap, fileName)
    }

    private fun savePublicGalleryCopy(bitmap: Bitmap, fileName: String) {
        try {
            val picturesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MetroTickets")
            if (!picturesDir.exists()) {
                picturesDir.mkdirs()
            }
            val publicFile = File(picturesDir, fileName)
            FileOutputStream(publicFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(publicFile.absolutePath),
                arrayOf("image/png")
            ) { path, uri ->
                Log.i(TAG, "Scanned ticket image to MediaStore gallery: $path -> $uri")
            }
            Log.i(TAG, "Saved ticket QR bitmap to public gallery: ${publicFile.absolutePath}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save public ticket QR bitmap", e)
        }
    }

    fun isReturnTicketReady(): Boolean {
        return File(context.filesDir, "metro_return_qr.png").exists()
    }

    fun isOutwardTicketReady(): Boolean {
        return File(context.filesDir, "metro_outward_qr.png").exists()
    }

    fun showOutwardTicketOnWatch() {
        showTicketOnWatch(isReturn = false)
    }

    fun showReturnTicketOnWatch() {
        showTicketOnWatch(isReturn = true)
    }

    fun showTicketOnWatch(isReturn: Boolean) {
        val bitmap = getSavedTicketBitmap(isReturn)

        // Clean ASCII text to prevent [?] font glyph rendering errors on RTOS watches
        val title = if (isReturn) "[METRO] Return: Azad Nagar to Andheri" else "[METRO] Outward: Andheri to Azad Nagar"
        val subtitle = if (bitmap != null) {
            if (isReturn) "Azad Nagar to Andheri | Gate Scan Ready" else "Andheri to Azad Nagar | Gate Scan Ready"
        } else {
            "Open WhatsApp to complete fare payment."
        }
        val notifId = if (isReturn) 9902 else 9901

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, notifId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_METRO_TICKET)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(false)
            .setOngoing(bitmap != null)

        if (bitmap != null) {
            builder.setLargeIcon(bitmap)
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(bitmap)
                    .bigLargeIcon(null as Bitmap?)
                    .setSummaryText(subtitle)
            )
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notifId, builder.build())

        acquireWakeLock()
        if (bitmap != null) {
            speaker.speak(if (isReturn) "Your return metro ticket is ready on your watch" else "Your outward metro ticket is ready on your watch")
            // Also push notification summary to Telegram bot 868003810 for NoiseFit watch sync
            pushWatchTelegramCard("$title: $subtitle")
        }
    }

    fun getSavedTicketBitmap(isReturn: Boolean): Bitmap? {
        val fileName = if (isReturn) "metro_return_qr.png" else "metro_outward_qr.png"
        val file = File(context.filesDir, fileName)
        if (file.exists() && file.length() > 0) {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp != null) {
                savePublicGalleryCopy(bmp, fileName)
                return bmp
            }
        }
        return null
    }

    fun saveRealTicket(bitmap: Bitmap, isReturn: Boolean) {
        saveTicketBitmap(bitmap, isReturn)
        showTicketOnWatch(isReturn)
    }

    private fun checkNearStation(): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val loc = lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            if (loc != null) {
                val results = FloatArray(1)
                android.location.Location.distanceBetween(loc.latitude, loc.longitude, 19.1197, 72.8468, results)
                results[0] <= 1200f
            } else {
                true // Default to true so ticket shows
            }
        } catch (e: Exception) {
            true
        }
    }

    private fun pushWatchTelegramCard(message: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val url = "https://beehive-relay.ignite-bca.workers.dev/api/watch"
                val jsonBody = org.json.JSONObject().apply {
                    put("title", "Metro Ticket")
                    put("text", message)
                    put("chat_id", "868003810")
                }
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.outputStream.use { os ->
                    os.write(jsonBody.toString().toByteArray())
                }
                val code = conn.responseCode
                Log.d(TAG, "Pushed ticket watch card to relay: $code")
            } catch (e: Exception) {
                Log.d(TAG, "Watch relay notification push skipped: ${e.message}")
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AutoMate:MetroTicketQR"
            ).apply {
                setReferenceCounted(false)
                acquire(180000L) // 3 minutes
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (e: Exception) {
            Log.w(TAG, "Could not release wake lock", e)
        }
    }

    private fun sendNotification(title: String, text: String) {
        try {
            val intent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = Notification.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                // Channel handles importance
            } else {
                @Suppress("DEPRECATION")
                notification.setPriority(Notification.PRIORITY_HIGH)
            }

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIF_ID, notification.build())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send notification: $title - $text", e)
        }
    }
}
