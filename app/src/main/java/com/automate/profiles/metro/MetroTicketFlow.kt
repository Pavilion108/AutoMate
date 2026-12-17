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
import com.automate.engine.metro.MetroNotificationBridge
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
    @Volatile private var botNumberForPayment: String = MetroTicketProfile.DEFAULT_BOT_NUMBER

    companion object {
        private const val TAG = "MetroTicketFlow"
        private const val NOTIF_ID = 8889
    }

    fun start(tripTypeOverride: String? = null) {
        job?.cancel()
        job = scope.launch {
            purgeStaleTickets()
            acquireWakeLock()
            val tripType = tripTypeOverride ?: runCatching { variableStore.getStringVariable("metro_trip_type") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_TRIP_TYPE }
            Log.i(TAG, "Starting Browser-Level Headless Metro Ticket booking flow (tripType=$tripType)")
            runCatching { variableStore.setVariable("metro_booking_active", "true", "BOOLEAN") }

            val botNumber = runCatching { variableStore.getStringVariable("metro_bot_number") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_BOT_NUMBER }
            botNumberForPayment = botNumber
            val rawSource = runCatching { variableStore.getStringVariable("metro_source_station") }
                .getOrDefault("")
            val source = if (rawSource.isBlank() || rawSource.equals("kurla", ignoreCase = true)) {
                MetroTicketProfile.DEFAULT_SOURCE
            } else {
                rawSource
            }
            val destination = runCatching { variableStore.getStringVariable("metro_dest_station") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_DESTINATION }

            Log.i(TAG, "Config: bot=$botNumber, from=$source, to=$destination, type=$tripType")
            sendNotification("Booking Metro Ticket", "Dispatched to cloud browser: $tripType ($source to $destination)...")
            speaker.speak("Booking $tripType Mumbai Metro ticket for $source to $destination via cloud browser.")

            try {
                // Headless browser-level booking: ZERO phone-side WhatsApp app interaction
                val triggered = CodespacePipeline.triggerMetroBooking(variableStore, tripType)
                if (triggered) {
                    Log.i(TAG, "Cloud metro booking triggered. Polling for ticket QR...")
                    sendNotification("Booking in Progress", "Order active in cloud browser ($tripType). Awaiting confirmation...")

                    val isReturn = tripType.equals("Return", ignoreCase = true)
                    var ticketFound = false
                    var lastStage = ""
                    val deadline = System.currentTimeMillis() + 6 * 60_000L
                    while (System.currentTimeMillis() < deadline && !ticketFound) {
                        delay(5000)
                        val status = CodespacePipeline.fetchMetroStatus(variableStore)
                        val stage = status?.optString("stage").orEmpty()
                        val detail = status?.optString("detail").orEmpty()
                        if (stage != lastStage && stage.isNotEmpty()) {
                            lastStage = stage
                            Log.i(TAG, "Metro status: $stage — $detail")
                            when (stage) {
                                "starting", "chat" -> sendNotification("Opening WhatsApp", detail.ifEmpty { "Starting the booking chat..." })
                                "portal" -> sendNotification("Booking in Progress", detail.ifEmpty { "Selecting journey on Billeasy..." })
                                "waiting_payment" -> {
                                    sendNotification("Pay Now", "Complete the UPI payment in the WhatsApp chat. The ticket appears here automatically.")
                                    speaker.speak("Your metro order is ready. Complete the UPI payment in WhatsApp.")
                                    openPaymentOnPhone(botNumberForPayment)
                                }
                                "failed" -> {
                                    sendNotification("Metro Booking Failed", detail.ifEmpty { "Could not complete the booking." })
                                    break
                                }
                            }
                        }

                        val ok = CodespacePipeline.fetchMetroTicket(context, variableStore, isReturn = false)
                        if (ok) {
                            ticketFound = true
                            if (isReturn) {
                                CodespacePipeline.fetchMetroTicket(context, variableStore, isReturn = true)
                            }
                            break
                        }
                    }

                    if (ticketFound || isOutwardTicketReady()) {
                        Log.i(TAG, "Real ticket QR ready — showing it and updating the watch")
                        showOutwardTicketFullPopup()
                        sendNotification("Metro Ticket Ready", "QR Code ready. Gate scan active.")
                    } else if (lastStage != "failed") {
                        Log.i(TAG, "Order dispatched; waiting for payment before any QR is shown.")
                        sendNotification("Booking Dispatched", "Complete the UPI payment in WhatsApp to release the QR.")
                    }
                } else {
                    sendNotification("Booking Warning", "Could not reach cloud relay. Please verify network.")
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

    /**
     * Brings the payment up on the phone itself. The order is dispatched to the bot's
     * WhatsApp chat, so we open that chat (and post a full-screen shortcut) instead of
     * leaving the user to hunt for the message. Payment stays manual.
     */
    fun openPaymentOnPhone(botNumber: String = botNumberForPayment) {
        val digits = botNumber.replace(Regex("[^0-9]"), "").ifEmpty { "919670008889" }
        val chatIntent = Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$digits")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.whatsapp")
        }
        try {
            context.startActivity(chatIntent)
            Log.i(TAG, "Opened WhatsApp chat $digits for payment")
        } catch (e: Exception) {
            Log.w(TAG, "Could not open WhatsApp chat directly: ${e.message}")
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }

        val pending = PendingIntent.getActivity(
            context, 9910, chatIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_METRO_TICKET)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Complete metro payment")
            .setContentText("Tap to open the WhatsApp order and pay within 5 minutes.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setAutoCancel(true)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(9911, notif)
    }

    fun isReturnTicketReady(): Boolean = isFresh(File(context.filesDir, "metro_return_qr.png"))

    fun isOutwardTicketReady(): Boolean = isFresh(File(context.filesDir, "metro_outward_qr.png"))

    private fun startOfToday(): Long = java.util.Calendar.getInstance().apply {
        set(java.util.Calendar.HOUR_OF_DAY, 0)
        set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0)
        set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

    /** A ticket only counts if it was fetched today; yesterday's QR is a dummy. */
    private fun isFresh(file: File): Boolean =
        file.exists() && file.length() > 0 && file.lastModified() >= startOfToday()

    /**
     * Deletes any ticket that is not from today. The app used to keep (and re-show)
     * yesterday's placeholder QR at time-out; a stale QR is worse than none.
     */
    fun purgeStaleTickets() {
        for (name in listOf("metro_outward_qr.png", "metro_return_qr.png")) {
            val internal = File(context.filesDir, name)
            if (internal.exists() && !isFresh(internal)) {
                internal.delete()
                Log.i(TAG, "Purged stale internal ticket $name")
            }
            try {
                val gallery = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "MetroTickets/$name"
                )
                if (gallery.exists() && !isFresh(gallery)) {
                    gallery.delete()
                    Log.i(TAG, "Purged stale gallery ticket $name")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not purge gallery ticket $name", e)
            }
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(9901)
        manager.cancel(9902)
    }

    fun showOutwardTicketOnWatch() {
        showTicketOnWatch(isReturn = false)
    }

    fun showReturnTicketOnWatch() {
        showTicketOnWatch(isReturn = true)
    }

    fun showTicketOnWatch(isReturn: Boolean) {
        val bitmap = getSavedTicketBitmap(isReturn)
        if (bitmap == null) {
            // Never surface a placeholder. If there is no real QR from today, stay quiet.
            Log.i(TAG, "No fresh ${if (isReturn) "return" else "outward"} ticket — skipping dummy QR")
            return
        }

        // Clean ASCII text to prevent [?] font glyph rendering errors on RTOS watches
        val title = if (isReturn) "[METRO] Return: Azad Nagar to Andheri" else "[METRO] Outward: Andheri to Azad Nagar"
        val subtitle = if (bitmap != null) {
            if (isReturn) "Azad Nagar to Andheri | Gate Scan Ready" else "Andheri to Azad Nagar | Gate Scan Ready"
        } else {
            "Order active in browser. Complete UPI payment to release QR."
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
        MetroNotificationBridge.launchNoiseFit(context)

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
        if (!isFresh(file)) {
            if (file.exists()) file.delete()
            return null
        }
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        if (bmp == null) {
            file.delete()
            return null
        }
        return bmp
    }

    fun saveRealTicket(bitmap: Bitmap, isReturn: Boolean) {
        saveTicketBitmap(bitmap, isReturn)
        showTicketOnWatch(isReturn)
        if (!isReturn) {
            showOutwardTicketFullPopup()
        }
    }

    fun showOutwardTicketFullPopup() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "METRO_OUTWARD_ENTRY")
        }
        showTicketOnWatch(isReturn = false)
        launchQrActivity(mode = "ENTRY", isReturn = false)
    }

    fun onOutwardEntryScanned() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "")
            variableStore.setVariable("outward_entry_scanned", "true", "BOOLEAN")
            Log.i(TAG, "Outward entry scan confirmed. Starting 3-minute transit timer...")
            speaker.speak("First gate scan confirmed. Transit timer active. AutoMate will bring back your ticket in 3 minutes for your exit scan.")
            sendNotification("Metro In Transit", "Azad Nagar exit scan in 3 minutes...")

            delay(3 * 60_000L) // exactly 3 minutes
            Log.i(TAG, "3-minute transit elapsed — displaying outward ticket for exit scan")
            showOutwardExitScanPopup()
        }
    }

    fun showOutwardExitScanPopup() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "METRO_OUTWARD_EXIT")
        }
        showTicketOnWatch(isReturn = false)
        launchQrActivity(mode = "EXIT", isReturn = false)
        speaker.speak("Here is your outward metro ticket for the exit gate scan.")
    }

    fun onOutwardExitScanned() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "")
            variableStore.setVariable("outward_ticket_used", "true", "BOOLEAN")
            val f = File(context.filesDir, "metro_outward_qr.png")
            if (f.exists()) f.delete()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(9901)
            sendNotification("Outward Journey Complete", "Ticket disposed for today.")
            speaker.speak("Outward metro journey complete. Ticket marked used for today.")
        }
    }

    fun showReturnTicketFullPopup() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "METRO_RETURN")
        }
        showTicketOnWatch(isReturn = true)
        launchQrActivity(mode = "RETURN", isReturn = true)
        speaker.speak("Return metro ticket ready for your journey back.")
    }

    fun onReturnScanned() {
        scope.launch {
            variableStore.setVariable("pending_prompt", "")
            variableStore.setVariable("return_ticket_used", "true", "BOOLEAN")
            val f = File(context.filesDir, "metro_return_qr.png")
            if (f.exists()) f.delete()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(9902)
            sendNotification("Return Journey Complete", "Return ticket marked used.")
            speaker.speak("Return metro journey complete. Ticket marked used for today.")
        }
    }

    private fun launchQrActivity(mode: String, isReturn: Boolean) {
        try {
            val intent = Intent(context, com.automate.ui.metro.MetroQrActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(com.automate.ui.metro.MetroQrActivity.EXTRA_MODE, mode)
                putExtra(com.automate.ui.metro.MetroQrActivity.EXTRA_IS_RETURN, isReturn)
            }
            context.startActivity(intent)
            Log.i(TAG, "Launched MetroQrActivity (mode=$mode, isReturn=$isReturn)")
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch MetroQrActivity directly: ${e.message}")
        }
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
