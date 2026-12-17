package com.automate.engine.metro

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * State machine for AutoMate -> WhatsApp Metro Booking -> NoiseFit Halo Plus QR Display.
 */
enum class MetroSyncState {
    IDLE,
    BOOKING,
    AWAITING_PAYMENT,
    QR_CAPTURED,
    WATCH_DISPLAYED,
    REVERTED
}

data class MetroTicketSession(
    val state: MetroSyncState = MetroSyncState.IDLE,
    val qrImagePath: String? = null,
    val expiresAtMillis: Long = 0L
)

class MetroWatchSyncManager(private val context: Context) {

    companion object {
        private const val TAG = "MetroWatchSync"
        const val PKG_WHATSAPP = "com.whatsapp"
        const val PKG_NOISEFIT = "com.noisefit"
        private const val DEFAULT_QR_TTL_MS = 20 * 60 * 1000L // 20 minutes
    }

    @Volatile
    var session: MetroTicketSession = MetroTicketSession()
        private set

    fun startBooking(metroBotPhone: String, initialMessage: String = "Hi"): Boolean {
        if (session.state != MetroSyncState.IDLE && session.state != MetroSyncState.REVERTED) {
            Log.w(TAG, "Cannot start booking from state ${session.state}")
            return false
        }
        session = MetroTicketSession(state = MetroSyncState.BOOKING)
        val uri = Uri.parse("https://wa.me/$metroBotPhone?text=${Uri.encode(initialMessage)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(PKG_WHATSAPP)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch WhatsApp Metro Bot", e)
            session = MetroTicketSession(state = MetroSyncState.IDLE)
            false
        }
    }

    fun markAwaitingPayment() {
        session = session.copy(state = MetroSyncState.AWAITING_PAYMENT)
    }

    fun onQrCaptured(qrFile: File, ttlMillis: Long = DEFAULT_QR_TTL_MS) {
        if (!qrFile.exists()) {
            Log.e(TAG, "Captured QR file does not exist: ${qrFile.absolutePath}")
            return
        }
        session = MetroTicketSession(
            state = MetroSyncState.QR_CAPTURED,
            qrImagePath = qrFile.absolutePath,
            expiresAtMillis = System.currentTimeMillis() + ttlMillis
        )
    }

    fun markWatchDisplayed() {
        if (session.state == MetroSyncState.QR_CAPTURED) {
            session = session.copy(state = MetroSyncState.WATCH_DISPLAYED)
        }
    }

    fun revertAndCleanup() {
        session.qrImagePath?.let { path ->
            runCatching { File(path).delete() }
        }
        session = MetroTicketSession(state = MetroSyncState.REVERTED)
    }

    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
        return session.expiresAtMillis > 0L && nowMillis >= session.expiresAtMillis
    }
}
