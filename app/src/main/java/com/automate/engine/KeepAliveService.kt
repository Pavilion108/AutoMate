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
    private var tickerJob: Job? = null
    private var jobPollJob: Job? = null

    override fun onCreate() {
        running = true
        super.onCreate()
        Log.i(TAG, "KeepAliveService created")
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        acquireWakeLock()
        startWatchdog()

        // Periodic 60s ticker to update covered hours in notification bar live
        tickerJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                refreshForegroundNotification()
            }
        }

        // Poll cloud/remote job application engine every 20s for OTP/CAPTCHA verification alerts
        jobPollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    JobApplyBridge.pollAndNotify(applicationContext)
                } catch (_: Exception) {}
                delay(20_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "KeepAliveService started with action: ${intent?.action}")
        when (intent?.action) {
            ACTION_START_LOCATION_TRACKING -> startForegroundLocationTracking()
            ACTION_STOP_LOCATION_TRACKING -> stopForegroundLocationTracking()
            ACTION_REFRESH_NOTIFICATION -> refreshForegroundNotification()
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

    private var lastGoodFixTimeMs = 0L
    private var lastGoodFixAccuracy = Float.MAX_VALUE

    /** One place where every source funnels its fixes into a single app-local broadcast. */
    private fun broadcastLocation(location: Location) {
        val now = System.currentTimeMillis()
        val isNetwork = location.provider == LocationManager.NETWORK_PROVIDER
        val hasRecentGpsOrFused = (now - lastGoodFixTimeMs) < 15_000L && lastGoodFixAccuracy <= 150f

        if (isNetwork && hasRecentGpsOrFused) {
            Log.d(TAG, "Ignoring coarse network fix (${location.accuracy}m) while recent GPS/fused fix (${lastGoodFixAccuracy}m) is active")
            return
        }
        if (location.accuracy > 150f && (now - lastGoodFixTimeMs) < 30_000L && lastGoodFixAccuracy <= 150f) {
            Log.d(TAG, "Ignoring low-accuracy fix (${location.accuracy}m, ${location.provider})")
            return
        }
        if (location.accuracy <= 150f && !isNetwork) {
            lastGoodFixTimeMs = now
            lastGoodFixAccuracy = location.accuracy
        }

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
        tickerJob?.cancel()
        stopForegroundLocationTracking()
        releaseWakeLock()
        scope.cancel()
        Log.w(TAG, "KeepAliveService destroyed! Will be restarted by system.")
    }

    // === Smart Watchdog (No-Op) ===
    private fun startWatchdog() {}

    private fun refreshForegroundNotification() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification())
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

    // === Compact Informative Notification ===

    private fun buildNotification(): Notification {
        var isTimedIn = false
        var timeInMs = 0L
        var isWfh = false

        try {
            val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
                applicationContext,
                AutoMateApp.AutomationEntryPoint::class.java
            )
            val store = entryPoint.variableStore()
            runBlocking(Dispatchers.IO) {
                isTimedIn = store.isTimedInToday()
                isWfh = store.isWorkFromHome()
                timeInMs = store.getVariable("time_in_epoch_ms")?.toLongOrNull() ?: 0L
            }
        } catch (e: Exception) {
            Log.w(TAG, "KeepAliveService could not query variableStore: ${e.message}")
        }

        val shiftDurationMs = TaskRunner.getShiftDurationMs()
        val shiftLabel = TaskRunner.getShiftLabel()

        val timeFormat = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US)
        val title: String
        val text: String

        if (isTimedIn && timeInMs > 0) {
            val timeInStr = timeFormat.format(java.util.Date(timeInMs))
            val timeOutMs = timeInMs + shiftDurationMs
            val timeOutStr = timeFormat.format(java.util.Date(timeOutMs))
            val modeLabel = if (isWfh) "WFH" else "Office"

            val elapsedMs = maxOf(0L, System.currentTimeMillis() - timeInMs)
            val coveredH = elapsedMs / 3600_000L
            val coveredM = (elapsedMs % 3600_000L) / 60_000L

            val remainingMs = maxOf(0L, timeOutMs - System.currentTimeMillis())
            val remH = remainingMs / 3600_000L
            val remM = (remainingMs % 3600_000L) / 60_000L

            val totalH = shiftDurationMs / 3600_000L
            val totalM = (shiftDurationMs % 3600_000L) / 60_000L

            title = "Clocked In ($timeInStr) • Out at $timeOutStr"
            text = "Covered: ${coveredH}h ${coveredM}m / ${totalH}h ${totalM}m • Left: ${remH}h ${remM}m ($modeLabel, $shiftLabel)"
        } else if (isTimedIn) {
            title = "Clocked In Today"
            text = "Attendance recorded • Auto-exit active"
        } else {
            title = "AutoMate Active"
            text = "Monitoring location for check-in"
        }

        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, AutoMateApp.CHANNEL_KEEP_ALIVE)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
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
        const val ACTION_START_LOCATION_TRACKING = "START_LOCATION_TRACKING"
        const val ACTION_STOP_LOCATION_TRACKING = "STOP_LOCATION_TRACKING"
        const val ACTION_SET_LOCATION_RATE = "SET_LOCATION_RATE"
        const val ACTION_REFRESH_NOTIFICATION = "REFRESH_NOTIFICATION"
        const val EXTRA_LOCATION_INTERVAL_MS = "interval_ms"
        const val DEFAULT_INTERVAL_MS = 3_000L
        const val APPROACH_INTERVAL_MS = 1_000L
        const val ACTION_LOCATION_UPDATE = "com.automate.LOCATION_UPDATE"

        /** True only while the service is actually alive. */
        @Volatile
        private var running = false

        /** Public read-only view so callers can avoid resurrecting a stopped service. */
        val isRunning: Boolean get() = running

        fun refreshNotification(context: Context) {
            try {
                val intent = Intent(context, KeepAliveService::class.java).apply {
                    action = ACTION_REFRESH_NOTIFICATION
                }
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to refresh notification: ${e.message}")
            }
        }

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
         */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, KeepAliveService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "stop failed: ${e.message}")
            }
        }
    }
}
