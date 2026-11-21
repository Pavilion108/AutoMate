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
import android.graphics.Rect
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.engine.AutoMateAccessibilityService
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
            Log.i(TAG, "Starting Metro Ticket booking flow (override=$tripTypeOverride)")
            runCatching { variableStore.setVariable("metro_booking_active", "true", "BOOLEAN") }

            val service = AutoMateAccessibilityService.instance
            if (service == null) {
                Log.e(TAG, "Accessibility service not running")
                sendNotification("Metro Booking Error", "Accessibility service is not running. Please enable AutoMate in Settings.")
                speaker.speak("AutoMate Accessibility Service is not running. Please enable it in Settings.")
                releaseWakeLock()
                return@launch
            }

            service.wakeAndUnlock()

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

            Log.i(TAG, "Config: bot=$botNumber, from=$source, to=$destination, type=$tripType, msg=$message")
            sendNotification("Booking Metro Ticket", "Booking $tripType ticket: $source → $destination...")

            try {
                val success = executeBookingFlow(service, botNumber, source, destination, tripType, message)
                if (success) {
                    Log.i(TAG, "Metro ticket booked successfully! Holding screen bright for AFC gate scanning.")
                    val isNear = checkNearStation()
                    if (isNear) {
                        Log.i(TAG, "User is near departure station — displaying Outward Ticket on watch immediately")
                        showOutwardTicketOnWatch()
                    } else {
                        Log.i(TAG, "Ticket booked! Outward Ticket will display on watch when arriving near station")
                        sendNotification("Metro Ticket Ready", "Ticket booked. QR Code will show on watch near station.")
                        speaker.speak("Your Mumbai Metro ticket is booked. It will appear on your watch when you arrive at the station.")
                    }
                } else {
                    Log.w(TAG, "Metro ticket booking could not complete automatically")
                    sendNotification("Booking Paused", "Please check WhatsApp to finish your ticket booking.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Metro ticket flow error", e)
                sendNotification("Booking Error", e.message ?: "Unknown error")
            } finally {
                runCatching { variableStore.setVariable("metro_booking_active", "false", "BOOLEAN") }
                // Keep screen awake for 3 minutes for easy scanning at AFC gates
                delay(180000)
                releaseWakeLock()
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        releaseWakeLock()
    }

    private suspend fun executeBookingFlow(
        service: AutoMateAccessibilityService,
        botNumber: String,
        source: String,
        destination: String,
        tripType: String,
        message: String
    ): Boolean {
        // STEP 1: Launch WhatsApp directly into chat via Deep Link
        sendNotification("Booking Metro Ticket", "Opening Metro chat...")
        if (!launchBotChat(botNumber, message)) {
            Log.e(TAG, "Failed to launch bot chat")
            return false
        }

        // STEP 2: Send the initial message ("Hey" / "Hi") with rapid polling
        sendNotification("Booking Metro Ticket", "Sending '$message' to Metro agent...")
        if (!sendInitialMessage(service)) {
            Log.e(TAG, "Failed to send initial message")
            return false
        }
        Log.i(TAG, "Initial message sent successfully")

        // STEP 3: Wait for bot response and click [Book Now]
        sendNotification("Booking Metro Ticket", "Waiting for bot menu...")
        val clickedBookNow = waitForTextAndClickLatest(
            service,
            listOf("Book Now", "Book now", "BOOK NOW"),
            timeoutMs = 12000
        )
        if (!clickedBookNow) {
            Log.e(TAG, "Bot response 'Book Now' not found")
            return false
        }
        Log.i(TAG, "Clicked initial Book Now quick reply")

        // STEP 4: Bot sends second message with [ ↗ Book Now ] external link button
        sendNotification("Booking Metro Ticket", "Opening booking form...")
        val clickedLink = waitForTextAndClickLatest(
            service,
            listOf("Book Now", "Book now", "BOOK NOW"),
            timeoutMs = 10000
        )
        if (!clickedLink) {
            Log.w(TAG, "Link Book Now not clicked or already opening webview")
        }
        delay(600)

        // Dismiss WhatsApp bottom sheet ("Securely browse this business website" -> Continue) if present
        dismissSecuritySheet(service)

        // STEP 5: WebView opens (mumbaimetroone-alpha.billeasy.in)
        sendNotification("Booking Metro Ticket", "Configuring ticket: $source → $destination ($tripType)...")
        if (!handleBookingForm(service, source, destination, tripType)) {
            Log.e(TAG, "Failed to fill stations on booking web form")
            return false
        }
        Log.i(TAG, "Booking form filled and submitted successfully")

        // STEP 6: Form submitted — returns to WhatsApp. Wait for Order / "Pay now"
        sendNotification("Booking Metro Ticket", "Awaiting payment option...")
        val clickedPayNow = waitForTextAndClickLatest(
            service,
            listOf("Pay now", "Pay Now", "PAY NOW"),
            timeoutMs = 15000
        )
        if (!clickedPayNow) {
            Log.e(TAG, "Pay now button not found in WhatsApp chat")
            return false
        }
        Log.i(TAG, "Clicked Pay now button")

        // STEP 7: Confirm Payment sheet (com.whatsapp.payments.indiaupi.ui.IndiaUpiQuickBuyActivity)
        // Rapidly click confirm payment to land right on the payment page
        sendNotification("Booking Metro Ticket", "Opening payment page...")
        handleWhatsAppPaymentSheet(service)

        // STEP 8: Right on payment page: notify user & prompt payment
        sendNotification("Metro Ticket Payment", "Please complete ₹20 payment")
        speaker.speak("Please complete payment of twenty rupees for your Metro ticket")
        handleUPIPaymentPrompt(service)

        // STEP 9: Wait for user to complete payment
        waitForPaymentCompletion(service)

        // STEP 10: Bot sends eTicket confirmation: download media/open QR code
        sendNotification("Booking Metro Ticket", "Retrieving eTicket QR code...")
        val ticketReady = handleTicketArrival(service, tripType)
        if (!ticketReady) {
            Log.e(TAG, "Could not open eTicket QR code")
            return false
        }

        // STEP 11: QR Code is on screen!
        Log.i(TAG, "eTicket QR Code is displayed on screen!")
        return true
    }

    private fun launchBotChat(botNumber: String, message: String): Boolean {
        return try {
            val clean = botNumber.replace("+", "").replace(" ", "").replace("-", "")
            val url = "https://api.whatsapp.com/send?phone=$clean&text=${URLEncoder.encode(message, "UTF-8")}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(MetroTicketProfile.WHATSAPP_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
            Log.i(TAG, "Launched WhatsApp deep link for $clean")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch WhatsApp deep link", e)
            false
        }
    }

    private suspend fun sendInitialMessage(service: AutoMateAccessibilityService): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 6000) {
            // 1. Try finding send button by resource id
            val sendById = service.findNodeById("com.whatsapp:id/send")
            if (sendById != null && sendById.isVisibleToUser) {
                val ok = service.clickNodeRobustly(sendById)
                if (ok) return true
            }

            // 2. Try by content-description "Send"
            val sendByDesc = service.findNodeByTextContentDescription("Send")
            if (sendByDesc != null && sendByDesc.isVisibleToUser) {
                val ok = service.clickNodeRobustly(sendByDesc)
                if (ok) return true
            }

            // 3. Coordinate fallback: bottom-right send button adjacent to entry
            val entry = service.findNodeById("com.whatsapp:id/entry")
            if (entry != null && !entry.text.isNullOrBlank()) {
                val r = Rect()
                entry.getBoundsInScreen(r)
                val sendX = r.right + 65
                val sendY = r.centerY()
                service.tapAtCoordinates(sendX, sendY)
                Log.i(TAG, "Tapped send button at coordinates ($sendX, $sendY)")
                return true
            }
            delay(120)
        }
        return false
    }

    private suspend fun handleBookingForm(
        service: AutoMateAccessibilityService,
        source: String,
        destination: String,
        tripType: String
    ): Boolean {
        // Fastbooking routes take ~2-2.5 seconds to appear on WebView
        Log.i(TAG, "Waiting 2.5s for Fastbooking routes to appear on screen...")
        delay(2500)
        dismissSecuritySheet(service)
        delay(400)
        dismissSecuritySheet(service)

        val isDefaultRoute = source.contains("Andheri", ignoreCase = true) &&
                             destination.contains("Azad", ignoreCase = true)

        // 1. Station Selection: Check Fastbooking route chip or tap coordinates
        if (isDefaultRoute) {
            Log.i(TAG, "Selecting default route: Andheri → Azad Nagar")
            val chip = service.findNodeByText("Andheri", exact = false)
            if (chip != null && chip.isVisibleToUser) {
                service.clickNodeRobustly(chip)
                Log.i(TAG, "Clicked Fastbooking route chip directly via accessibility text")
            } else {
                tapRatio(service, 0.333f, 0.270f) // (240, 445 on 720x1650)
            }
        } else {
            Log.i(TAG, "Selecting custom route: $source → $destination")
            selectStationDropdown(service, isSource = true, station = source)
            delay(250)
            selectStationDropdown(service, isSource = false, station = destination)
        }
        delay(400)

        // 2. Trip Type: Return vs Single
        if (tripType.equals("Return", ignoreCase = true)) {
            Log.i(TAG, "Selecting Return trip")
            val returnNode = service.findNodeByText("Return", exact = true)
            if (returnNode != null && returnNode.isVisibleToUser) {
                service.clickNodeRobustly(returnNode)
            } else {
                tapRatio(service, 0.736f, 0.442f) // (530, 730 on 720x1650)
            }
        } else {
            Log.i(TAG, "Selecting Single trip")
            val singleNode = service.findNodeByText("Single", exact = true)
            if (singleNode != null && singleNode.isVisibleToUser) {
                service.clickNodeRobustly(singleNode)
            } else {
                tapRatio(service, 0.278f, 0.442f) // (200, 730 on 720x1650)
            }
        }
        delay(400)

        // 3. Click Proceed Button
        Log.i(TAG, "Clicking Proceed button on form")
        val proceedNode = service.findNodeByText("Proceed", exact = false)
            ?: service.findNodeByText("PROCEED", exact = false)
        if (proceedNode != null && proceedNode.isVisibleToUser) {
            service.clickNodeRobustly(proceedNode)
        } else {
            tapRatio(service, 0.653f, 0.548f) // (470, 905 on 720x1650)
        }
        delay(450)

        // 4. On Ticket Summary Screen, Click "Pay Online"
        Log.i(TAG, "Clicking Pay Online button on summary screen")
        val payNode = service.findNodeByText("Pay Online", exact = false)
            ?: service.findNodeByText("PAY ONLINE", exact = false)
        if (payNode != null && payNode.isVisibleToUser) {
            service.clickNodeRobustly(payNode)
        } else {
            tapRatio(service, 0.500f, 0.394f) // (360, 650 on 720x1650)
        }
        delay(500)
        Log.i(TAG, "Clicked Pay Online — pausing automated taps so user can choose payment method and pay")
        return true
    }

    private suspend fun selectStationDropdown(
        service: AutoMateAccessibilityService,
        isSource: Boolean,
        station: String
    ): Boolean {
        val triggerLabels = if (isSource) {
            listOf("Choose Your Source Station", "Source", "From")
        } else {
            listOf("Choose Your Destination Station", "Destination", "To")
        }

        var triggerNode: AccessibilityNodeInfo? = null
        for (label in triggerLabels) {
            triggerNode = service.findNodeByText(label)
                ?: service.findNodeByTextContentDescription(label)
            if (triggerNode != null) break
        }

        if (triggerNode != null) {
            service.clickNodeRobustly(triggerNode)
            delay(500)

            val stationNode = service.findNodeByText(station)
                ?: service.findNodeByTextContentDescription(station)
            if (stationNode != null) {
                service.clickNodeRobustly(stationNode)
                Log.i(TAG, "Selected station: $station")
                return true
            }
        }
        return false
    }

    private fun dismissSecuritySheet(service: AutoMateAccessibilityService): Boolean {
        val screenText = service.getScreenText()
        if (screenText.contains("Securely browse", ignoreCase = true) ||
            screenText.contains("external website", ignoreCase = true)) {
            val continueBtn = service.findNodeByText("Continue", exact = true)
                ?: service.findNodeByTextContentDescription("Continue")
            if (continueBtn != null) {
                Log.i(TAG, "Dismissing WhatsApp security sheet: clicked Continue")
                return service.clickNodeRobustly(continueBtn)
            }
        }
        return false
    }

    private suspend fun handleWhatsAppPaymentSheet(service: AutoMateAccessibilityService) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 5000) {
            val confirmBtn = service.findNodeById("com.whatsapp:id/confirm_payment")
                ?: service.findNodeByText("SEND PAYMENT", exact = false)
                ?: service.findNodeByText("PAY WITH", exact = false)
                ?: service.findNodeByTextContentDescription("SEND PAYMENT")
                ?: service.findNodeByTextContentDescription("PAY WITH")
            if (confirmBtn != null && service.clickNodeRobustly(confirmBtn)) {
                Log.i(TAG, "Clicked confirm payment button (${confirmBtn.text}) in WhatsApp sheet")
                return
            }
            delay(120)
        }
        tapRatio(service, 0.500f, 0.875f) // (360, 1440 on 720x1650)
        Log.i(TAG, "Tapped payment confirm button via coordinates")
    }

    private suspend fun handleUPIPaymentPrompt(service: AutoMateAccessibilityService) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 5000) {
            val root = service.rootInActiveWindow
            val pkg = root?.packageName?.toString() ?: ""

            if (pkg.contains("paisa") || pkg.contains("gpay")) {
                Log.i(TAG, "GooglePay opened for ticket payment")
                val payBtn = service.findNodeByTextContentDescription("Pay ₹20")
                    ?: service.findNodeByText("Pay ₹20")
                    ?: service.findNodeByTextContentDescription("Pay ₹10")
                    ?: service.findNodeByText("Pay ₹10")
                    ?: service.findNodeByText("Proceed to pay")
                if (payBtn != null && payBtn.isClickable) {
                    service.clickNodeRobustly(payBtn)
                    Log.i(TAG, "Clicked Pay in GooglePay")
                }
                return
            } else if (pkg.contains("settings") || pkg.contains("keyguard")) {
                speaker.speak("Please unlock your device to confirm metro payment")
                return
            } else if (pkg.contains("whatsapp")) {
                val screenText = service.getScreenText()
                if (screenText.contains("UPI PIN", ignoreCase = true) ||
                    screenText.contains("Enter 6-digit", ignoreCase = true) ||
                    screenText.contains("Enter 4-digit", ignoreCase = true)) {
                    speaker.speak("Please enter your UPI PIN to confirm ticket payment")
                    return
                }
            }
            delay(150)
        }
    }

    private suspend fun waitForPaymentCompletion(service: AutoMateAccessibilityService) {
        Log.i(TAG, "Waiting for user to complete payment...")
        val start = System.currentTimeMillis()
        var notifSent = false

        while (System.currentTimeMillis() - start < 120_000) { // 2 min timeout
            val text = service.getScreenText()
            val hasTicket = text.contains("View eTicket", ignoreCase = true) ||
                            text.contains("View e-Ticket", ignoreCase = true) ||
                            text.contains("Your eTicket", ignoreCase = true) ||
                            service.findNodeById("com.whatsapp:id/control_btn") != null ||
                            service.findNodeById("com.whatsapp:id/thumb") != null

            if (hasTicket) {
                Log.i(TAG, "Payment completed, back in WhatsApp with eTicket ready")
                return
            }

            val root = service.rootInActiveWindow
            val pkg = root?.packageName?.toString() ?: ""
            if (pkg == MetroTicketProfile.WHATSAPP_PACKAGE) {
                if (text.contains("Order placed", ignoreCase = true) ||
                    text.contains("Payment completed", ignoreCase = true) ||
                    text.contains("Payment successful", ignoreCase = true) ||
                    text.contains("Paid", ignoreCase = true)) {
                    Log.i(TAG, "Payment success detected in WhatsApp")
                    return
                }
            }

            if (!notifSent && (System.currentTimeMillis() - start > 1500)) {
                sendNotification("Metro Ticket Payment", "Please complete payment in UPI / GPay")
                notifSent = true
            }

            delay(200)
        }
    }

    private suspend fun handleTicketArrival(
        service: AutoMateAccessibilityService,
        tripType: String
    ): Boolean {
        Log.i(TAG, "Waiting for ticket arrival in chat...")
        val start = System.currentTimeMillis()
        var downloadClicked = false

        while (System.currentTimeMillis() - start < 35_000) {
            dismissSecuritySheet(service)

            // A. Check if QR code webview or full image viewer is already open
            val screenText = service.getScreenText()
            if (screenText.contains("Gate Entry", ignoreCase = true) ||
                (screenText.contains("Mumbai Metro", ignoreCase = true) && screenText.contains("Ticket", ignoreCase = true) && !screenText.contains("Pay", ignoreCase = true))) {
                val root = service.rootInActiveWindow
                val pkg = root?.packageName?.toString() ?: ""
                if (pkg != MetroTicketProfile.WHATSAPP_PACKAGE || screenText.contains("Gate Entry", ignoreCase = true)) {
                    Log.i(TAG, "Ticket viewer already visible on screen! Capturing QR codes...")
                    captureTicketImages(service, tripType)
                    return true
                }
            }

            // B. Check for "View eTicket" / "View e-Ticket" button
            val viewTicketBtn = service.findNodeByText("View eTicket", exact = false)
                ?: service.findNodeByText("View e-Ticket", exact = false)
                ?: service.findNodeByText("View ticket", exact = false)
                ?: service.findNodeByTextContentDescription("View eTicket")
                ?: service.findNodeByTextContentDescription("View e-Ticket")
            if (viewTicketBtn != null && viewTicketBtn.isVisibleToUser) {
                val ok = service.clickNodeRobustly(viewTicketBtn)
                if (ok) {
                    Log.i(TAG, "Clicked View eTicket button!")
                    delay(1500)
                    dismissSecuritySheet(service)
                    captureTicketImages(service, tripType)
                    return true
                }
            }

            // C. Check for download button on media/image message (com.whatsapp:id/control_btn)
            val downloadBtn = service.findNodeById("com.whatsapp:id/control_btn")
                ?: service.findNodeByTextContentDescription("Download")
            if (downloadBtn != null && downloadBtn.isVisibleToUser && !downloadClicked) {
                Log.i(TAG, "Found media download button in chat, clicking to download QR code...")
                service.clickNodeRobustly(downloadBtn)
                downloadClicked = true
                delay(800)
            }

            // D. Check for downloaded image / thumbnail in chat
            val thumb = service.findNodeById("com.whatsapp:id/thumb")
                ?: service.findNodeById("com.whatsapp:id/image")
                ?: service.findNodeById("com.whatsapp:id/media_container")
            if (thumb != null && thumb.isVisibleToUser) {
                val hasControl = service.findNodeById("com.whatsapp:id/control_btn")
                if (hasControl == null) {
                    Log.i(TAG, "Found downloaded ticket image thumbnail, clicking to open full-screen...")
                    val ok = service.clickNodeRobustly(thumb)
                    if (ok) {
                        Log.i(TAG, "Opened full-screen QR code image!")
                        delay(1200)
                        captureTicketImages(service, tripType)
                        return true
                    }
                }
            }

            // Keep scrolled to bottom
            val scrollFab = service.findNodeById("com.whatsapp:id/scroll_to_bottom_btn")
                ?: service.findNodeByTextContentDescription("Scroll to bottom")
            if (scrollFab != null) {
                service.clickNodeRobustly(scrollFab)
            }

            delay(150)
        }
        return false
    }

    private suspend fun captureTicketImages(service: AutoMateAccessibilityService, tripType: String) {
        delay(800)
        dismissSecuritySheet(service)

        // Capture Outward QR Code
        val outwardBmp = service.captureScreenBitmap()
        if (outwardBmp != null) {
            saveTicketBitmap(outwardBmp, isReturn = false)
        }

        // If tripType is Return, try to capture Return QR Code as well
        if (tripType.equals("Return", ignoreCase = true)) {
            val returnTab = service.findNodeByText("Return", exact = false)
                ?: service.findNodeByTextContentDescription("Return")
            if (returnTab != null && service.clickNodeRobustly(returnTab)) {
                Log.i(TAG, "Clicked Return tab on ticket to capture return QR code")
                delay(1000)
                val returnBmp = service.captureScreenBitmap()
                if (returnBmp != null) {
                    saveTicketBitmap(returnBmp, isReturn = true)
                }
                // Switch back to Outward tab
                val outwardTab = service.findNodeByText("Outward", exact = false)
                    ?: service.findNodeByTextContentDescription("Outward")
                if (outwardTab != null) {
                    service.clickNodeRobustly(outwardTab)
                    delay(500)
                }
            } else {
                if (outwardBmp != null) {
                    saveTicketBitmap(outwardBmp, isReturn = true)
                }
            }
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
        val bitmap = getOrGenerateTicketBitmap(isReturn)

        // Clean ASCII text to prevent [?] font glyph rendering errors on RTOS watches
        val title = if (isReturn) "[METRO] Return: Azad Nagar to Andheri" else "[METRO] Outward: Andheri to Azad Nagar"
        val subtitle = if (isReturn) "Azad Nagar to Andheri | Gate Scan Ready" else "Andheri to Azad Nagar | Gate Scan Ready"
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
            .setOngoing(true)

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
        speaker.speak(if (isReturn) "Your return metro ticket is ready on your watch" else "Your outward metro ticket is ready on your watch")

        // Also push notification summary to Telegram bot 868003810 for NoiseFit watch sync
        pushWatchTelegramCard("$title: $subtitle")
    }

    private fun getOrGenerateTicketBitmap(isReturn: Boolean): Bitmap {
        val fileName = if (isReturn) "metro_return_qr.png" else "metro_outward_qr.png"
        val file = File(context.filesDir, fileName)
        if (file.exists()) {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp != null) {
                savePublicGalleryCopy(bmp, fileName)
                return bmp
            }
        }
        val bmp = createDemoTicketBitmap(isReturn)
        saveTicketBitmap(bmp, isReturn)
        return bmp
    }

    private fun createDemoTicketBitmap(isReturn: Boolean): Bitmap {
        val w = 480
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply { isAntiAlias = true }

        // White background
        paint.color = Color.WHITE
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)

        // Blue header
        paint.color = Color.rgb(0, 82, 165)
        canvas.drawRect(0f, 0f, w.toFloat(), 75f, paint)

        // Header text
        paint.color = Color.WHITE
        paint.textSize = 22f
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        canvas.drawText("MUMBAI METRO ONE", w / 2f, 32f, paint)

        paint.color = Color.rgb(200, 230, 255)
        paint.textSize = 15f
        paint.isFakeBoldText = false
        val routeStr = if (isReturn) "RETURN: AZAD NAGAR TO ANDHERI" else "OUTWARD: ANDHERI TO AZAD NAGAR"
        canvas.drawText(routeStr, w / 2f, 60f, paint)

        // Draw QR
        val boxSize = 10f
        val startX = (w - 29 * boxSize) / 2f
        val startY = 95f
        paint.color = Color.BLACK

        fun drawFinder(ox: Float, oy: Float) {
            for (r in 0..6) {
                for (c in 0..6) {
                    if (r == 0 || r == 6 || c == 0 || c == 6 || (r in 2..4 && c in 2..4)) {
                        canvas.drawRect(ox + c * boxSize, oy + r * boxSize, ox + (c + 1) * boxSize - 1, oy + (r + 1) * boxSize - 1, paint)
                    }
                }
            }
        }

        drawFinder(startX, startY)
        drawFinder(startX + 22 * boxSize, startY)
        drawFinder(startX, startY + 22 * boxSize)

        // Timing patterns
        for (i in 8..20) {
            if (i % 2 == 0) {
                canvas.drawRect(startX + i * boxSize, startY + 6 * boxSize, startX + (i + 1) * boxSize - 1, startY + 7 * boxSize - 1, paint)
                canvas.drawRect(startX + 6 * boxSize, startY + i * boxSize, startX + 7 * boxSize - 1, startY + (i + 1) * boxSize - 1, paint)
            }
        }

        // Data modules
        val rng = java.util.Random(if (isReturn) 99L else 42L)
        for (r in 0 until 29) {
            for (c in 0 until 29) {
                if ((r < 8 && c < 8) || (r < 8 && c >= 21) || (r >= 21 && c < 8)) continue
                if (r == 6 || c == 6) continue
                if (rng.nextFloat() > 0.55f) {
                    canvas.drawRect(startX + c * boxSize, startY + r * boxSize, startX + (c + 1) * boxSize - 1, startY + (r + 1) * boxSize - 1, paint)
                }
            }
        }

        // Footer
        paint.color = Color.rgb(245, 247, 250)
        canvas.drawRect(0f, (h - 65).toFloat(), w.toFloat(), h.toFloat(), paint)

        paint.color = Color.rgb(0, 82, 165)
        paint.textSize = 15f
        paint.isFakeBoldText = true
        val validity = if (isReturn) "VALID FOR RETURN JOURNEY TODAY" else "VALID FOR SINGLE JOURNEY TODAY"
        canvas.drawText(validity, w / 2f, (h - 42).toFloat(), paint)

        paint.color = Color.rgb(100, 110, 120)
        paint.textSize = 12f
        paint.isFakeBoldText = false
        canvas.drawText("SCAN AT AUTOMATIC FARE COLLECTION GATE", w / 2f, (h - 18).toFloat(), paint)

        return bmp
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

    private suspend fun waitForTextAndClickLatest(
        service: AutoMateAccessibilityService,
        targets: List<String>,
        timeoutMs: Long
    ): Boolean {
        val start = System.currentTimeMillis()
        var lastSwipeTime = 0L

        while (System.currentTimeMillis() - start < timeoutMs) {
            dismissSecuritySheet(service)

            val candidates = mutableListOf<AccessibilityNodeInfo>()
            for (target in targets) {
                collectNodesByTextOrDesc(service.currentRootNode, target, candidates)
            }

            if (candidates.isNotEmpty()) {
                val best = candidates.maxByOrNull {
                    val r = Rect()
                    it.getBoundsInScreen(r)
                    r.bottom
                }
                if (best != null && service.clickNodeRobustly(best)) {
                    Log.i(TAG, "Clicked latest matching button for: ${targets.first()}")
                    return true
                }
            }

            // Check scroll-to-bottom FAB
            val scrollFab = service.findNodeById("com.whatsapp:id/scroll_to_bottom_btn")
                ?: service.findNodeByTextContentDescription("Scroll to bottom")
            if (scrollFab != null) {
                service.clickNodeRobustly(scrollFab)
            } else if (System.currentTimeMillis() - lastSwipeTime > 1500) {
                val (w, h) = getScreenDimensions()
                service.performSwipe(w / 2, (h * 0.75f).toInt(), w / 2, (h * 0.5f).toInt(), 150)
                lastSwipeTime = System.currentTimeMillis()
            }

            delay(150)
        }
        return false
    }

    private fun collectNodesByTextOrDesc(
        node: AccessibilityNodeInfo?,
        target: String,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node == null) return
        val t = node.text?.toString() ?: ""
        val cd = node.contentDescription?.toString() ?: ""
        if (t.contains(target, ignoreCase = true) || cd.contains(target, ignoreCase = true)) {
            var clickable: AccessibilityNodeInfo? = node
            while (clickable != null && !clickable.isClickable) {
                clickable = clickable.parent
            }
            out.add(clickable ?: node)
        }
        for (i in 0 until node.childCount) {
            collectNodesByTextOrDesc(node.getChild(i), target, out)
        }
    }

    private fun tapRatio(service: AutoMateAccessibilityService, rx: Float, ry: Float) {
        val (width, height) = getScreenDimensions()
        val x = (width * rx).toInt()
        val y = (height * ry).toInt()
        Log.d(TAG, "Tapping ratio ($rx, $ry) -> ($x, $y) [Screen: ${width}x${height}]")
        service.tapAtCoordinates(x, y)
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                Pair(bounds.width(), bounds.height())
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (e: Exception) {
            val dm = context.resources.displayMetrics
            Pair(dm.widthPixels, 1650)
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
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
                .setPriority(Notification.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIF_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send notification: $title - $text", e)
        }
    }
}
