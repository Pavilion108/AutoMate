package com.automate.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.*

class KeepAliveService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var watchdogJob: Job? = null
    private var rebindAttempts = 0
    private var unboundPasses = 0
    private var actionRequiredShown = false
    private var wakeLock: PowerManager.WakeLock? = null

    // Foreground GPS location tracking (raw GPS/network + Play Services fused).
    // The fused client is the fastest and most reliable source near the office, so
    // it leads; raw listeners stay as a belt-and-braces fallback on quirky ROMs.
    private var locationManager: LocationManager? = null
    private var gpsListener: LocationListener? = null
    private var networkListener: LocationListener? = null
    private var fusedClient: FusedLocationProviderClient? = null
    private var fusedCallback: LocationCallback? = null
    private var fusedIntervalMs = DEFAULT_INTERVAL_MS
    private var isLocationTracking = false

    override fun onCreate() {
        running = true
        super.onCreate()
        Log.i(TAG, "KeepAliveService created")
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        acquireWakeLock()
        startWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "KeepAliveService started with action: ${intent?.action}")
        when (intent?.action) {
            ACTION_REBIND_ACCESSIBILITY -> attemptRebind()
            ACTION_CHECK_AND_REBIND -> attemptRebind()
            ACTION_START_LOCATION_TRACKING -> startForegroundLocationTracking()
            ACTION_STOP_LOCATION_TRACKING -> stopForegroundLocationTracking()
            ACTION_SET_LOCATION_RATE -> setLocationRate(
                intent.getLongExtra(EXTRA_LOCATION_INTERVAL_MS, DEFAULT_INTERVAL_MS)
            )
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // === Foreground Location Tracking (true 3-second intervals via raw GPS) ===

    private fun startForegroundLocationTracking() {
        if (isLocationTracking) {
            Log.d(TAG, "Foreground location tracking already active")
            return
        }

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        gpsListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                broadcastLocation(location)
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }

        // GPS at 3s with a 2m minimum movement gate for near-instant fence responses on
        // active days (armed/exit-watch). Polling is only ever running while the day is
        // live, so the battery cost is confined to the commute and the working hours.
        // The previous 10s/5m cadence meant a crossing could wait up to 10s after the
        // vehicle passed the boundary; 3s keeps detection at or under a couple of ticks.
        @Suppress("MissingPermission")
        locationManager?.requestLocationUpdates(
            LocationManager.GPS_PROVIDER,
            fusedIntervalMs,
            2f,
            gpsListener!!
        )

        // Network location stays as the immediate indoor backup; 2s keeps entry checks
        // resolving quickly near the office even before a GPS fix locks.
        @Suppress("MissingPermission")
        locationManager?.requestLocationUpdates(
            LocationManager.NETWORK_PROVIDER,
            2_000L,
            0f,
            gpsListener!!
        )

        startFusedUpdates(fusedIntervalMs)

        isLocationTracking = true
        Log.i(TAG, "Foreground location tracking started (raw GPS+network, fused ${fusedIntervalMs}ms)")
    }

    /** One place where every source funnels its fixes into a single app-local broadcast. */
    private fun broadcastLocation(location: Location) {
        Log.d(TAG, "Location: ${location.latitude}, ${location.longitude} (acc: ${location.accuracy}m, ${location.provider})")
        val broadcastIntent = Intent(ACTION_LOCATION_UPDATE).apply {
            putExtra("latitude", location.latitude)
            putExtra("longitude", location.longitude)
            putExtra("accuracy", location.accuracy)
            setPackage(packageName)
        }
        sendBroadcast(broadcastIntent)
    }

    /**
     * Play Services fused updates (the canonical android/location-samples pattern):
     * GPS + Wi-Fi + cell fused by Google, which locks faster than raw GPS indoors.
     */
    private fun startFusedUpdates(intervalMs: Long) {
        try {
            val client = fusedClient ?: LocationServices.getFusedLocationProviderClient(this)
                .also { fusedClient = it }

            fusedCallback?.let { old -> try { client.removeLocationUpdates(old) } catch (_: Exception) {} }

            val callback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    result.lastLocation?.let { broadcastLocation(it) }
                }
            }
            fusedCallback = callback

            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
                .setMinUpdateIntervalMillis(intervalMs / 2)
                .setMinUpdateDistanceMeters(0f)
                .setWaitForAccurateLocation(false)
                .build()

            client.requestLocationUpdates(request, callback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            Log.w(TAG, "Fused location unavailable (permission)", e)
        } catch (e: Exception) {
            Log.w(TAG, "Fused location unavailable", e)
        }
    }

    /**
     * Adaptive rate: slow (3s) during normal tracking, maximum speed (1s) while the
     * user is approaching a saved location. TriggerManager flips this when the
     * 2 km approach ring fires.
     */
    private fun setLocationRate(intervalMs: Long) {
        val clamped = intervalMs.coerceIn(1_000L, 60_000L)
        if (clamped == fusedIntervalMs) return
        fusedIntervalMs = clamped

        if (!isLocationTracking) return
        Log.i(TAG, "Location rate now ${clamped}ms")

        try {
            val listener = gpsListener
            if (listener != null) {
                @Suppress("MissingPermission")
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    clamped,
                    2f,
                    listener
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not adjust raw GPS rate", e)
        }
        startFusedUpdates(clamped)
    }

    private fun stopForegroundLocationTracking() {
        gpsListener?.let { locationManager?.removeUpdates(it) }
        networkListener?.let { locationManager?.removeUpdates(it) }
        gpsListener = null
        networkListener = null
        fusedCallback?.let { cb -> try { fusedClient?.removeLocationUpdates(cb) } catch (_: Exception) {} }
        fusedCallback = null
        isLocationTracking = false
        Log.i(TAG, "Foreground location tracking stopped")
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
        watchdogJob?.cancel()
        stopForegroundLocationTracking()
        releaseWakeLock()
        scope.cancel()
        Log.w(TAG, "KeepAliveService destroyed! Will be restarted by system.")
    }

    // === Smart Watchdog ===

    private fun startWatchdog() {
        // Disabled: continuous accessibility watchdog loops removed to eliminate UI dancing
    }

    private suspend fun runWatchdogPass() {
        // No-op
    }

    // === Accessibility Detection ===

    private fun isAccessibilityServiceEnabled(): Boolean {
        return AutoMateAccessibilityService.isEnabled(this)
    }

    // === Re-enable Strategies ===

    private fun attemptRebind() {
        // No-op: do not mutate Settings.Secure
    }

    private fun tryShellRebind() {
        // No-op
    }

    private fun openAccessibilitySettings() {
        try {
            // Open directly to our app's accessibility settings
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(intent)

            // Show a notification guiding the user
            showRebindNotification()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open accessibility settings", e)
        }
    }

    private fun showRebindNotification() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 7777, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, AutoMateApp.CHANNEL_KEEP_ALIVE)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("AutoMate needs Accessibility")
            .setContentText("Tap to re-enable Accessibility Service")
            .setPriority(Notification.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(REBIND_NOTIFICATION_ID, notification)
    }

    // === WakeLock ===

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AutoMate::KeepAliveWakeLock"
        ).apply {
            acquire(60 * 60 * 1000L) // 1 hour, will be re-acquired
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    // === Notification ===

    private fun buildNotification(): Notification {
        val statusText = "AutoMate Location Automation Active"

        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, AutoMateApp.CHANNEL_KEEP_ALIVE)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AutoMate")
            .setContentText(statusText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)

        return builder.build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            AutoMateApp.CHANNEL_KEEP_ALIVE,
            "Keep Alive",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps AutoMate running in background"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "KeepAliveService"
        private const val NOTIFICATION_ID = 9999
        private const val REBIND_NOTIFICATION_ID = 9998
        private const val WATCHDOG_INTERVAL_MS = 10_000L // Check every 10 seconds
        const val ACTION_REBIND_ACCESSIBILITY = "REBIND_ACCESSIBILITY"
        const val ACTION_CHECK_AND_REBIND = "CHECK_AND_REBIND"
        const val ACTION_START_LOCATION_TRACKING = "START_LOCATION_TRACKING"
        const val ACTION_STOP_LOCATION_TRACKING = "STOP_LOCATION_TRACKING"
        const val ACTION_SET_LOCATION_RATE = "SET_LOCATION_RATE"
        const val EXTRA_LOCATION_INTERVAL_MS = "interval_ms"
        const val DEFAULT_INTERVAL_MS = 3_000L
        const val APPROACH_INTERVAL_MS = 1_000L
        const val ACTION_LOCATION_UPDATE = "com.automate.LOCATION_UPDATE"

        /** True only while the service is actually alive. */
        @Volatile
        private var running = false

        /** Public read-only view so callers can avoid resurrecting a stopped service. */
        val isRunning: Boolean get() = running

        fun start(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // Android 12+ may refuse a foreground-service start from the
                // background. The alarm-driven paths retry later; never crash here.
                Log.w(TAG, "Could not start keep-alive service: ${e.message}")
            }
        }

        /**
         * Shuts the service down completely.
         *
         * Used by the end-of-day teardown: leaving the service alive keeps a foreground
         * notification, a GPS listener and the accessibility watchdog running, which is
         * exactly the all-day battery drain the user asked to avoid.
         */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, KeepAliveService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "stop failed: ${e.message}")
            }
        }

        /**
         * Sends an action to the service only if it is already alive.
         *
         * Both helpers used to call startService(), which resurrected a stopped
         * keep-alive service from MainActivity and the dashboard. That is why the app kept
         * a foreground GPS service running on days it was never armed. They must never
         * start the service themselves; only armForToday() may do that.
         */
        fun rebindAccessibility(context: Context) {
            // No-op: accessibility auto-rebind disabled
        }

        fun checkAndRebind(context: Context) {
            // No-op: accessibility auto-rebind disabled
        }
    }
}
