package com.automate.profiles.metro

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.engine.AutoMateAccessibilityService
import com.automate.engine.VariableStore
import com.automate.voice.BriefingSpeaker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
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

    fun start() {
        job?.cancel()
        job = scope.launch {
            acquireWakeLock()
            Log.i(TAG, "Starting Metro Ticket booking flow")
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
            val tripType = runCatching { variableStore.getStringVariable("metro_trip_type") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_TRIP_TYPE }
            val message = runCatching { variableStore.getStringVariable("metro_initial_message") }
                .getOrDefault("").ifEmpty { MetroTicketProfile.DEFAULT_INITIAL_MESSAGE }

            Log.i(TAG, "Config: bot=$botNumber, from=$source, to=$destination, type=$tripType, msg=$message")
            sendNotification("Booking Metro Ticket", "Booking $tripType ticket: $source → $destination...")

            try {
                val success = executeBookingFlow(service, botNumber, source, destination, tripType, message)
                if (success) {
                    Log.i(TAG, "Metro ticket booked successfully! Holding screen bright for AFC gate scanning.")
                    sendNotification("Metro Ticket Ready", "QR Code is on screen and ready to scan!")
                    speaker.speak("Your Mumbai Metro ticket is booked and the QR code is ready to scan.")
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
        delay(2000)

        // STEP 2: Send the initial message ("Hey" / "Hi")
        sendNotification("Booking Metro Ticket", "Sending '$message' to Metro agent...")
        if (!sendInitialMessage(service)) {
            Log.w(TAG, "Could not click send button directly, retrying...")
            delay(1000)
            if (!sendInitialMessage(service)) {
                Log.e(TAG, "Failed to send initial message")
                return false
            }
        }
        Log.i(TAG, "Initial message sent successfully")
        delay(2500)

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
        delay(3000)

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
        delay(2500)

        // Dismiss WhatsApp bottom sheet ("Securely browse this business website" -> Continue) if present
        dismissSecuritySheet(service)

        // STEP 5: WebView opens (mumbaimetroone-alpha.billeasy.in)
        sendNotification("Booking Metro Ticket", "Configuring ticket: $source → $destination ($tripType)...")
        if (!handleBookingForm(service, source, destination, tripType)) {
            Log.e(TAG, "Failed to fill stations on booking web form")
            return false
        }
        Log.i(TAG, "Booking form filled and submitted successfully")
        delay(3000)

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
        delay(2000)

        // STEP 7: Confirm Payment sheet (com.whatsapp.payments.indiaupi.ui.IndiaUpiQuickBuyActivity)
        sendNotification("Booking Metro Ticket", "Confirming payment method...")
        handleWhatsAppPaymentSheet(service)
        delay(2000)

        // STEP 8: If GPay or UPI opened, handle confirmation / alert user for credential
        sendNotification("Booking Metro Ticket", "Processing payment...")
        handleUPIPaymentPrompt(service)

        // STEP 9: Wait for user / UPI payment to complete and return to WhatsApp
        waitForPaymentCompletion(service)
        delay(2500)

        // STEP 10: Bot sends eTicket confirmation message with [ View eTicket ]
        sendNotification("Booking Metro Ticket", "Retrieving eTicket QR code...")
        val clickedViewTicket = waitForTextAndClickLatest(
            service,
            listOf("View eTicket", "View e-Ticket", "View ticket", "eTicket", "e-Ticket"),
            timeoutMs = 25000
        )
        if (!clickedViewTicket) {
            Log.e(TAG, "View eTicket button not found")
            return false
        }
        Log.i(TAG, "Clicked View eTicket")
        delay(3000)

        // STEP 11: QR Code webview is on screen!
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
        for (attempt in 1..8) {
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
            delay(1000)
        }
        return false
    }

    private suspend fun handleBookingForm(
        service: AutoMateAccessibilityService,
        source: String,
        destination: String,
        tripType: String
    ): Boolean {
        // Wait for Webview to settle
        delay(3000)
        dismissSecuritySheet(service)

        val isDefaultRoute = source.contains("Andheri", ignoreCase = true) &&
                             destination.contains("Azad", ignoreCase = true)

        // 1. Station Selection
        if (isDefaultRoute) {
            Log.i(TAG, "Selecting default route: Andheri → Azad Nagar")
            // Verified coordinate for Fast booking chip [Andheri -> Azad Nagar]
            tapRatio(service, 0.333f, 0.270f) // (240, 445 on 720x1650)
        } else {
            Log.i(TAG, "Selecting custom route: $source → $destination")
            selectStationDropdown(service, isSource = true, station = source)
            delay(1000)
            selectStationDropdown(service, isSource = false, station = destination)
        }
        delay(1500)

        // 2. Trip Type: Return vs Single
        if (tripType.equals("Return", ignoreCase = true)) {
            Log.i(TAG, "Selecting Return trip")
            tapRatio(service, 0.736f, 0.442f) // (530, 730 on 720x1650)
        } else {
            Log.i(TAG, "Selecting Single trip")
            tapRatio(service, 0.278f, 0.442f) // (200, 730 on 720x1650)
        }
        delay(1500)

        // 3. Click Proceed Button
        Log.i(TAG, "Clicking Proceed button on form")
        tapRatio(service, 0.653f, 0.548f) // (470, 905 on 720x1650)
        delay(2500)

        // 4. On Ticket Summary Screen, Click "Pay Online"
        Log.i(TAG, "Clicking Pay Online button on summary screen")
        tapRatio(service, 0.500f, 0.394f) // (360, 650 on 720x1650)
        delay(2200)

        // 5. On "Select Your Online Options" Bottom Sheet, Click "UPI Payment"
        Log.i(TAG, "Selecting UPI Payment option")
        tapRatio(service, 0.750f, 0.809f) // (540, 1335 on 720x1650)
        delay(2000)

        // 6. On "UPI Payment" Confirmation Dialog, Click "Continue"
        Log.i(TAG, "Clicking Continue on UPI Payment confirmation dialog")
        tapRatio(service, 0.500f, 0.485f) // (360, 800 on 720x1650)
        delay(3500)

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
            delay(1200)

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
        delay(2000)
        for (i in 1..10) {
            val confirmBtn = service.findNodeById("com.whatsapp:id/confirm_payment")
                ?: service.findNodeByText("SEND PAYMENT", exact = false)
                ?: service.findNodeByText("PAY WITH", exact = false)
                ?: service.findNodeByTextContentDescription("SEND PAYMENT")
                ?: service.findNodeByTextContentDescription("PAY WITH")
            if (confirmBtn != null) {
                service.clickNodeRobustly(confirmBtn)
                Log.i(TAG, "Clicked confirm payment button (${confirmBtn.text}) in WhatsApp sheet")
                return
            }
            delay(500)
        }
        tapRatio(service, 0.500f, 0.875f) // (360, 1440 on 720x1650)
        Log.i(TAG, "Tapped payment confirm button via coordinates")
    }

    private suspend fun handleUPIPaymentPrompt(service: AutoMateAccessibilityService) {
        delay(1500)
        for (attempt in 1..10) {
            val root = service.rootInActiveWindow
            val pkg = root?.packageName?.toString() ?: ""

            if (pkg.contains("paisa") || pkg.contains("gpay")) {
                Log.i(TAG, "GooglePay opened for ticket payment")
                val payBtn = service.findNodeByTextContentDescription("Pay ₹20")
                    ?: service.findNodeByText("Pay ₹20")
                    ?: service.findNodeByTextContentDescription("Pay ₹10")
                    ?: service.findNodeByText("Pay ₹10")
                if (payBtn != null && payBtn.isClickable) {
                    service.clickNodeRobustly(payBtn)
                    Log.i(TAG, "Clicked Pay in GooglePay")
                } else {
                    speaker.speak("Please authenticate payment of twenty rupees")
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
            delay(500)
        }
    }

    private suspend fun waitForPaymentCompletion(service: AutoMateAccessibilityService) {
        for (i in 1..60) {
            val text = service.getScreenText()
            if (text.contains("View eTicket", ignoreCase = true) ||
                text.contains("View e-Ticket", ignoreCase = true) ||
                text.contains("Your eTicket", ignoreCase = true)) {
                Log.i(TAG, "Payment completed, back in WhatsApp with eTicket ready")
                return
            }
            if (i % 6 == 0) {
                sendNotification("Completing Payment", "Please complete payment in UPI / GPay (${i}s)...")
            }
            delay(1000)
        }
    }

    private suspend fun waitForTextAndClickLatest(
        service: AutoMateAccessibilityService,
        targets: List<String>,
        timeoutMs: Long
    ): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            dismissSecuritySheet(service)

            // Try clicking scroll-to-bottom FAB if present
            val scrollFab = service.findNodeById("com.whatsapp:id/scroll_to_bottom_btn")
                ?: service.findNodeByTextContentDescription("Scroll to bottom")
            if (scrollFab != null) {
                service.clickNodeRobustly(scrollFab)
                delay(400)
            }

            val candidates = mutableListOf<AccessibilityNodeInfo>()
            for (target in targets) {
                collectNodesByTextOrDesc(service.currentRootNode, target, candidates)
            }

            if (candidates.isNotEmpty()) {
                // Find the latest (bottom-most) clickable node
                val best = candidates.maxByOrNull {
                    val r = Rect()
                    it.getBoundsInScreen(r)
                    r.bottom
                }
                if (best != null) {
                    val clicked = service.clickNodeRobustly(best)
                    if (clicked) {
                        Log.i(TAG, "Clicked latest matching button for: ${targets.first()}")
                        return true
                    }
                }
            } else {
                // Scroll down slightly to reveal bottom buttons if cut off
                val (w, h) = getScreenDimensions()
                service.performSwipe(w / 2, (h * 0.75f).toInt(), w / 2, (h * 0.5f).toInt(), 200)
            }
            delay(1000)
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
