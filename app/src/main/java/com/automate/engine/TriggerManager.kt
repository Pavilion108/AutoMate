package com.automate.engine

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.data.db.dao.GeofenceLocationDao
import com.automate.data.db.entity.GeofenceLocationEntity
import com.automate.domain.model.Trigger
import com.automate.domain.model.TriggerType
import com.google.android.gms.location.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
class TriggerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val geofenceLocationDao: GeofenceLocationDao,
    private val variableStore: VariableStore,
    private val taskRunner: TaskRunner,
    private val metroTicketFlowProvider: javax.inject.Provider<com.automate.profiles.metro.MetroTicketFlow>
) {
    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)
    private val geofencingClient: GeofencingClient =
        LocationServices.getGeofencingClient(context)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var lastKnownLocation: Pair<Double, Double>? = null
    private var isTracking = false

    // === Geofence Management ===

    suspend fun enableGeofences() {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission missing (foreground=${hasForegroundLocationPermission()}, background=${hasBackgroundLocationPermission()}) — geofences NOT registered")
            return
        }

        // Settings owns the geofence radius — sync every saved location to it first so
        // all fences always reflect the value shown in Settings, not whatever radius a
        // location was added with.
        val settingsRadius = variableStore.getVariable("geofence_radius")?.toFloatOrNull()
        if (settingsRadius != null) {
            geofenceLocationDao.updateAllRadii(settingsRadius.coerceIn(50f, 5000f))
            Log.i(TAG, "Synced all locations to Settings geofence radius: ${settingsRadius.toInt()}m")
        }

        val locations = geofenceLocationDao.getAllLocations().first()
        if (locations.isEmpty()) {
            Log.w(TAG, "No saved locations — nothing to register")
            return
        }

        // Clear stale registrations first so renames/deletes and the 100-item
        // per-app geofence limit cannot leave orphans behind.
        try {
            geofencingClient.removeGeofences(geofencePendingIntent).await()
            Log.i(TAG, "Cleared previous geofence registrations")
        } catch (e: Exception) {
            Log.w(TAG, "No previous geofences to clear: ${e.message}")
        }

        var added = 0
        for (location in locations) {
            if (addGeofence(location)) added++
        }
        Log.i(TAG, "Registered $added/${locations.size} geofences")

        // Play Services INITIAL_TRIGGER_ENTER is unreliable when geofences are added
        // while the user is already inside, so verify locally too.
        if (added > 0) checkIfAlreadyInsideGeofence(locations)
    }

    /**
     * Settings' "Geofence Radius" is the single source of truth: every saved
     * location follows it. Changing it rewrites all rows and re-registers the
     * fences immediately so the new radius is live without an app restart.
     */
    suspend fun applyRadiusToAllLocations(radiusMeters: Float) {
        val safeRadius = radiusMeters.coerceIn(50f, 5000f)
        geofenceLocationDao.updateAllRadii(safeRadius)
        Log.i(TAG, "Geofence radius set to ${safeRadius}m for all locations — re-registering")
        enableGeofences()
    }

    private suspend fun checkIfAlreadyInsideGeofence(locations: List<GeofenceLocationEntity>) {
        val currentLocation = getLastKnownLocation() ?: run {
            Log.w(TAG, "Cannot check geofence — no location available")
            forceLocationUpdate()
            delay(3000)
            getLastKnownLocation() ?: run {
                Log.w(TAG, "Still no location after forced fix")
                return
            }
        }

        if (variableStore.isTimedInToday()) return

        Log.i(TAG, "Checking geofence: current=${currentLocation.first},${currentLocation.second}, armed=${variableStore.isArmed()}, timedIn=${variableStore.isTimedInToday()}")

        for (location in locations) {
            val geofenceLoc = Location("").apply {
                latitude = location.latitude
                longitude = location.longitude
            }
            val current = Location("").apply {
                latitude = currentLocation.first
                longitude = currentLocation.second
            }
            val distance = current.distanceTo(geofenceLoc)
            Log.i(TAG, "Distance to '${location.name}': ${distance}m (radius: ${location.radiusMeters}m)")

            if (distance <= location.radiusMeters) {
                Log.i(TAG, "User is INSIDE '${location.name}' — triggering time-in")
                taskRunner.startTimeInFlow()
                return
            }
        }

        Log.i(TAG, "User is outside all geofences — waiting for ENTER transition")
    }

    /**
     * Whether the day is switched on. The morning prompt and the dashboard toggle are
     * the only things that set this; nothing infers it from location.
     */
    suspend fun isArmed(): Boolean = variableStore.isArmed()

    fun disableGeofences() {
        try {
            geofencingClient.removeGeofences(geofencePendingIntent)
            Log.i(TAG, "Disabled all geofences")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to disable geofences", e)
        }
    }

    private suspend fun addGeofence(location: GeofenceLocationEntity): Boolean {
        if (!hasLocationPermission()) return false

        // Two rings per location: the real fence (enter+exit, drives time-in and
        // time-out) and a cheap 2 km "approach" ring that only wakes the app up so
        // GPS tracking starts early enough to show the live mini-map. Play Services
        // does the proximity math, so this costs almost nothing in battery.
        val mainFence = Geofence.Builder()
            .setRequestId("geofence_${location.id}")
            .setCircularRegion(
                location.latitude,
                location.longitude,
                location.radiusMeters
            )
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(
                Geofence.GEOFENCE_TRANSITION_ENTER or
                Geofence.GEOFENCE_TRANSITION_EXIT
            )
            .setNotificationResponsiveness(3_000) // 3 seconds — fast crossing responses
            .build()

        val approachRadius = location.radiusMeters + APPROACH_FENCE_RADIUS_M
        val approachFence = Geofence.Builder()
            .setRequestId("approach_${location.id}")
            .setCircularRegion(
                location.latitude,
                location.longitude,
                approachRadius
            )
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
            .setNotificationResponsiveness(15_000)
            .build()

        val request = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(listOf(mainFence, approachFence))
            .build()

        return try {
            geofencingClient.addGeofences(request, geofencePendingIntent).await()
            Log.i(TAG, "Geofence added: '${location.name}' r=${location.radiusMeters}m @ ${location.latitude},${location.longitude} (approach ring ${approachRadius.toInt()}m)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add geofence '${location.name}'", e)
            false
        }
    }

    suspend fun addGeofence(
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Float = 200f
    ): Long {
        val entity = GeofenceLocationEntity(
            name = name,
            latitude = latitude,
            longitude = longitude,
            radiusMeters = radiusMeters
        )
        val id = geofenceLocationDao.insertLocation(entity)
        addGeofence(entity.copy(id = id))
        return id
    }

    // === Location Tracking (Aggressive: 3-second intervals via Foreground Service) ===

    private var locationBroadcastReceiver: android.content.BroadcastReceiver? = null

    fun startLocationTracking() {
        if (!hasLocationPermission()) return
        if (isTracking) {
            Log.d(TAG, "Location tracking already active")
            return
        }

        // Register receiver for foreground service location updates
        locationBroadcastReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: android.content.Intent) {
                val lat = intent.getDoubleExtra("latitude", 0.0)
                val lng = intent.getDoubleExtra("longitude", 0.0)
                val accuracy = intent.getFloatExtra("accuracy", 0f)
                val location = Location("").apply {
                    latitude = lat
                    longitude = lng
                    this.accuracy = accuracy
                }
                lastKnownLocation = Pair(lat, lng)
                scope.launch {
                    maybeShowNearbyMap(location)
                    checkGeofenceEntry(location)
                    checkDistanceFromTimeInLocation(location)
                    checkReturnMovement(location)
                }
            }
        }
        val filter = android.content.IntentFilter(KeepAliveService.ACTION_LOCATION_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(locationBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(locationBroadcastReceiver, filter)
        }

        // Start foreground location tracking via service (unthrottled 3s intervals)
        val trackingReceiver = locationBroadcastReceiver
        val intent = android.content.Intent(context, KeepAliveService::class.java).apply {
            action = KeepAliveService.ACTION_START_LOCATION_TRACKING
        }
        try {
            context.startForegroundService(intent)
        } catch (e: Exception) {
            // Android 12+ can refuse a background foreground-service start. Play Services
            // geofences still cover entry/exit, so this is not fatal.
            Log.w(TAG, "Could not start foreground location tracking", e)
            trackingReceiver?.let {
                try { context.unregisterReceiver(it) } catch (_: Exception) {}
            }
            locationBroadcastReceiver = null
            return
        }

        isTracking = true
        Log.i(TAG, "Foreground location tracking delegated (3s interval)")
    }

    fun stopLocationTracking() {
        // Only talk to the service when it is alive. startService() on a stopped
        // service would resurrect it (and its notification) just to stop it again.
        if (KeepAliveService.isRunning) {
            val intent = android.content.Intent(context, KeepAliveService::class.java).apply {
                action = KeepAliveService.ACTION_STOP_LOCATION_TRACKING
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop foreground location tracking", e)
            }
        }

        // Unregister receiver
        locationBroadcastReceiver?.let {
            try { context.unregisterReceiver(it) } catch (_: Exception) {}
        }
        locationBroadcastReceiver = null
        isTracking = false
        Log.i(TAG, "Location tracking stopped")
    }

    // === Force Immediate GPS Fix ===

    fun forceLocationUpdate() {
        if (!hasLocationPermission()) return

        Log.i(TAG, "Forcing immediate GPS location update")

        // Strategy 1: Request a single high-accuracy location immediately
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 0)
            .setMaxUpdates(1) // Only one update, then stop
            .setWaitForAccurateLocation(false)
            .build()

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let { location ->
                    lastKnownLocation = Pair(location.latitude, location.longitude)
                    Log.i(TAG, "Forced location update: ${location.latitude}, ${location.longitude}")
                }
                fusedLocationClient.removeLocationUpdates(this)
            }
        }

        fusedLocationClient.requestLocationUpdates(request, callback, Looper.getMainLooper())

        // Also trigger a network-based location as backup
        try {
            fusedLocationClient.lastLocation.addOnSuccessListener { location ->
                if (location != null) {
                    lastKnownLocation = Pair(location.latitude, location.longitude)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "lastLocation fallback failed", e)
        }
    }

    // === GPS-based Geofence Entry Detection (3-second checks) ===

    // Short aggressive dwell so office arrivals trigger quickly without false drive-bys.
    private val ENTRY_DWELL_MS = 2_000L

    // Spaced out retry cooldown if punch fails
    private val ARRIVAL_RETRY_COOLDOWN_MS = 30_000L

    private var insideSinceMs = 0L
    private var lastArrivalFireMs = 0L

    // === Proximity Mini-Map (Picture-in-Picture) ===

    private val NEARBY_RADIUS_M = 1_000f
    private val NEARBY_CLOSE_RADIUS_M = 1_500f
    private var nearbyMapVisible = false

    /**
     * Opens the live mini-map in Picture-in-Picture as soon as the user comes
     * within 1 km of a saved location radius while still waiting to clock
     * in, and closes it again if they move away without arriving. The crossing
     * itself closes it right before the action fires.
     */
    private suspend fun maybeShowNearbyMap(currentLocation: Location) {
        if (variableStore.isTimedInToday()) {
            nearbyMapVisible = false
            return
        }

        val locations = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            return
        }
        if (locations.isEmpty()) return

        val nearest = locations.minBy { loc ->
            val target = Location("").apply {
                latitude = loc.latitude
                longitude = loc.longitude
            }
            currentLocation.distanceTo(target)
        }
        val target = Location("").apply {
            latitude = nearest.latitude
            longitude = nearest.longitude
        }
        val distance = currentLocation.distanceTo(target)

        val approachThreshold = nearest.radiusMeters + NEARBY_RADIUS_M
        val closeThreshold = nearest.radiusMeters + NEARBY_CLOSE_RADIUS_M

        when {
            distance <= approachThreshold && distance > nearest.radiusMeters -> {
                if (!nearbyMapVisible) {
                    nearbyMapVisible = true
                    Log.i(TAG, "Within 1km of '${nearest.name}' (${distance.toInt()}m) — opening mini map")
                    openNearbyMap()
                }
            }
            distance > closeThreshold -> {
                if (nearbyMapVisible) {
                    nearbyMapVisible = false
                    Log.i(TAG, "Moved away from '${nearest.name}' (${distance.toInt()}m) without arriving — closing mini map")
                    closeNearbyMap()
                }
            }
        }
    }

    /**
     * Opens the proximity mini-map (Picture-in-Picture). Also used by test broadcasts.
     * [manual] is set when the user asked for the map (dashboard button, notification):
     * a manual map must not close itself just because the user is far from the fence.
     */
    fun openNearbyMap(manual: Boolean = false) {
        // Max speed: 1s location updates while approaching, so the crossing is
        // detected within a second or two.
        setLocationUpdateRate(KeepAliveService.APPROACH_INTERVAL_MS)

        // Android blocks background activity starts, and the mini-map is opened while
        // the user is walking with the app in the background. With the "display
        // pop-up windows" (overlay) grant the start goes through; without it the
        // system silently drops it and the map never appears, so fall back to a
        // notification the user can tap.
        val canStart = try {
            Settings.canDrawOverlays(context)
        } catch (e: Exception) {
            false
        }

        try {
            val intent = Intent(context, com.automate.geofence.NearbyMapActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(com.automate.geofence.NearbyMapActivity.EXTRA_MANUAL, manual)
            }
            context.startActivity(intent)
            if (canStart) Log.i(TAG, "Mini map start requested (overlay granted)")
        } catch (e: Exception) {
            Log.w(TAG, "Mini map could not open (background pop-up permission?)", e)
        }

        if (manual) {
            // The user asked for it: opening is enough, no fallback nagging.
            cancelNearbyMapNotification()
            return
        }

        // No "tap to show" notification when the map really opened. A background
        // start can be accepted and then silently dropped (MIUI/HyperOS), so give the
        // activity two seconds to reach the foreground and only then fall back.
        scope.launch {
            delay(2_000)
            if (com.automate.geofence.NearbyMapActivity.isVisible) {
                cancelNearbyMapNotification()
                Log.i(TAG, "Mini map is on screen - no fallback needed")
            } else {
                Log.w(TAG, "Mini map did not reach the foreground - posting fallback")
                postNearbyMapNotification()
            }
        }
    }

    private fun cancelNearbyMapNotification() {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            manager.cancel(NEARBY_MAP_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    /**
     * Fallback when the background start is blocked or the system drops it: a quiet
     * notification that opens the live map when tapped.
     */
    private fun postNearbyMapNotification() {
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_SHOW_NEARBY_MAP
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context, 4201, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = androidx.core.app.NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("Approaching the office")
                .setContentText("Tap to show the live arrival map")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(NEARBY_MAP_NOTIFICATION_ID, notification)
            Log.i(TAG, "Mini map fallback: posted 'tap to show the live map' notification")
        } catch (e: Exception) {
            Log.w(TAG, "Could not post mini-map fallback notification", e)
        }
    }

    /** Closes the mini-map if it is open and drops location updates back to normal. */
    fun closeNearbyMap() {
        nearbyMapVisible = false
        setLocationUpdateRate(KeepAliveService.DEFAULT_INTERVAL_MS)
        context.sendBroadcast(
            Intent(com.automate.geofence.NearbyMapActivity.ACTION_CLOSE_NEARBY_MAP)
                .setPackage(context.packageName)
        )
    }

    private fun setLocationUpdateRate(intervalMs: Long) {
        if (!isTracking) return
        val intent = Intent(context, KeepAliveService::class.java).apply {
            action = KeepAliveService.ACTION_SET_LOCATION_RATE
            putExtra(KeepAliveService.EXTRA_LOCATION_INTERVAL_MS, intervalMs)
        }
        try {
            context.startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not change location rate", e)
        }
    }

    private suspend fun checkGeofenceEntry(currentLocation: Location) {
        if (variableStore.isTimedInToday()) {
            insideSinceMs = 0
            return
        }

        // Filter out absurdly inaccurate fixes (>350m) while allowing indoor fused/Wi-Fi fixes
        if (currentLocation.hasAccuracy() && currentLocation.accuracy > 350f) {
            Log.d(TAG, "Entry check skipped: accuracy ${currentLocation.accuracy}m (> 350m)")
            return
        }

        val locations = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            return
        }

        val inside = locations.firstOrNull { geofenceLoc ->
            val target = Location("").apply {
                latitude = geofenceLoc.latitude
                longitude = geofenceLoc.longitude
            }
            currentLocation.distanceTo(target) <= geofenceLoc.radiusMeters
        }

        if (inside == null) {
            insideSinceMs = 0
            return
        }

        val now = System.currentTimeMillis()
        if (insideSinceMs == 0L) {
            insideSinceMs = now
            Log.i(TAG, "Inside '${inside.name}' — dwelling ${ENTRY_DWELL_MS / 1000}s before auto time-in")
            return
        }
        if (now - insideSinceMs < ENTRY_DWELL_MS) return
        if (now - lastArrivalFireMs < ARRIVAL_RETRY_COOLDOWN_MS) return

        lastArrivalFireMs = now
        Log.i(TAG, "Arrival confirmed: ${ENTRY_DWELL_MS / 1000}s inside '${inside.name}' — starting time-in")

        // Remember which office this is so exit checks measure from the right pin.
        // Unlike before, arming is allowed here: a confirmed stay inside the fence
        // means the user really went to the office, even if the morning prompt was
        // never answered. (A plain ENTER transition is verified before arming.)
        variableStore.setTimeInLocation(inside.latitude, inside.longitude)
        variableStore.setPendingTimeInLocationName(inside.name)
        closeNearbyMap()
        taskRunner.autoArmAndTimeIn()
    }

    // === Distance-based Exit Detection (measures from CLIENT LOCATION, not time-in point) ===

    // Leaving must hold this long before the check-out fires, so a lunch walk or a
    // quick errand outside the fence does not end the work day. Overridable with
    // the "exit_watch_dwell_minutes" variable.
    private val DEFAULT_EXIT_DWELL_MINUTES = 2f

    private var outsideSinceMs = 0L

    private suspend fun checkDistanceFromTimeInLocation(currentLocation: Location) {
        val exitWatch = variableStore.isExitWatch()
        if (!exitWatch) {
            outsideSinceMs = 0
            return
        }

        if (!variableStore.isTimedInToday()) {
            outsideSinceMs = 0
            return
        }

        val locations = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            return
        }
        if (locations.isEmpty()) return

        // Multi-location support: measure against the NEAREST saved location, not
        // locations.first(). Using the first entry made every secondary office look
        // like a ~19km "exit" and fired an immediate time-out.
        val nearest = locations.minBy { loc ->
            val target = Location("").apply {
                latitude = loc.latitude
                longitude = loc.longitude
            }
            currentLocation.distanceTo(target)
        }

        val target = Location("").apply {
            latitude = nearest.latitude
            longitude = nearest.longitude
        }

        val distance = currentLocation.distanceTo(target)
        Log.d(TAG, "Distance from nearest client '${nearest.name}': ${distance}m (accuracy: ${currentLocation.accuracy}m)")

        // Allow indoor fused/Wi-Fi fixes with accuracy up to 350m
        if (currentLocation.hasAccuracy() && currentLocation.accuracy > 350f) {
            Log.d(TAG, "GPS accuracy too low (${currentLocation.accuracy}m > 350m), skipping exit check")
            return
        }

        // Use the office location's geofence radius as the baseline, or user exit distance setting if set
        val baseRadius = nearest.radiusMeters
        val exitSetting = variableStore.getVariable("exit_watch_distance")?.toFloatOrNull() ?: baseRadius
        val effectiveExit = if (exitSetting > 0f) exitSetting else baseRadius

        if (distance <= effectiveExit) {
            if (outsideSinceMs != 0L) {
                Log.i(TAG, "Back inside '${nearest.name}' — exit dwell reset")
            }
            outsideSinceMs = 0
            return
        }

        val now = System.currentTimeMillis()
        val dwellMs = 5_000L // 5s dwell to confirm outside radius reading

        if (outsideSinceMs == 0L) {
            outsideSinceMs = now
            Log.i(TAG, "Left '${nearest.name}' (${distance}m > ${effectiveExit}m) — triggering time-out")
            return
        }
        if (now - outsideSinceMs < dwellMs) return

        outsideSinceMs = 0
        Log.i(TAG, "Away from '${nearest.name}' for ${dwellMs / 1000}s (${distance}m > ${effectiveExit}m) — performing time-out")
        taskRunner.performTimeOut()
    }

    private suspend fun checkReturnMovement(currentLocation: Location) {
        val exitWatch = variableStore.isExitWatch()
        if (!exitWatch) return
        val alreadyShown = variableStore.getVariable("return_qr_movement_shown") == "true"
        if (alreadyShown) return

        val startLat = variableStore.getVariable("timeout_response_lat")?.toDoubleOrNull()
        val startLng = variableStore.getVariable("timeout_response_lng")?.toDoubleOrNull()
        if (startLat == null || startLng == null) return

        val dist = FloatArray(1)
        Location.distanceBetween(startLat, startLng, currentLocation.latitude, currentLocation.longitude, dist)
        if (dist[0] >= 5.0f) {
            Log.i(TAG, "Movement > 5m detected (${dist[0]}m) after 'Yes' to about to leave — triggering return Metro QR code")
            variableStore.setVariable("return_qr_movement_shown", "true", "BOOLEAN")
            metroTicketFlowProvider.get().showReturnTicketFullPopup()
        }
    }

    /**
     * Fresh-fix check used to verify a geofence ENTER before switching the day on.
     * Returns null when the location cannot be verified (no fix / low accuracy).
     * Uses a brand-new GPS reading on purpose: the in-memory cache can be hours
     * old, and a stale "home" position would make a real arrival look like a
     * drive-by the next morning.
     */
    suspend fun isInsideAnyGeofence(): Boolean? {
        val fresh = fetchFreshLocation(8_000) ?: return null
        if (fresh.hasAccuracy() && fresh.accuracy > 100f) {
            Log.d(TAG, "Arrival verification skipped: accuracy ${fresh.accuracy}m")
            return null
        }

        val locations = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            return null
        }
        if (locations.isEmpty()) return null

        return locations.any { geofenceLoc ->
            val target = Location("").apply {
                latitude = geofenceLoc.latitude
                longitude = geofenceLoc.longitude
            }
            fresh.distanceTo(target) <= geofenceLoc.radiusMeters
        }
    }

    /** Suspending one-shot high-accuracy fix with a timeout. Null when unavailable. */
    private suspend fun fetchFreshLocation(timeoutMs: Long): Location? {
        if (!hasLocationPermission()) return null

        return suspendCancellableCoroutine { cont ->
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 0)
                .setMaxUpdates(1)
                .setWaitForAccurateLocation(false)
                .build()

            val callback = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    fusedLocationClient.removeLocationUpdates(this)
                    val loc = result.lastLocation
                    if (loc != null) {
                        lastKnownLocation = Pair(loc.latitude, loc.longitude)
                    }
                    if (cont.isActive) cont.resume(loc)
                }
            }

            cont.invokeOnCancellation {
                try { fusedLocationClient.removeLocationUpdates(callback) } catch (_: Exception) {}
            }

            fusedLocationClient.requestLocationUpdates(request, callback, Looper.getMainLooper())

            scope.launch {
                delay(timeoutMs)
                if (cont.isActive) {
                    try { fusedLocationClient.removeLocationUpdates(callback) } catch (_: Exception) {}
                    cont.resume(null)
                }
            }
        }
    }

    // === Location Permission Check ===

    fun hasLocationPermission(): Boolean {
        return hasForegroundLocationPermission() && hasBackgroundLocationPermission()
    }

    fun hasForegroundLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun hasBackgroundLocationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    /** Geofence accuracy needs FINE. Approximate-only location is not good enough. */
    fun hasPreciseLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    // === Get Last Known Location ===

    suspend fun getLastKnownLocation(): Pair<Double, Double>? {
        if (!hasLocationPermission()) return null

        lastKnownLocation?.let { return it }

        return try {
            val location = fusedLocationClient.lastLocation.await()
            if (location != null) {
                val loc = Pair(location.latitude, location.longitude)
                lastKnownLocation = loc
                loc
            } else {
                // Force a fresh location if last known is null
                forceLocationUpdate()
                delay(2000)
                lastKnownLocation
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get last known location", e)
            null
        }
    }

    suspend fun nearestGeofenceName(point: Pair<Double, Double>): String? {
        val locations = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            return null
        }
        if (locations.isEmpty()) return null
        return locations.minByOrNull { fence ->
            val out = FloatArray(1)
            Location.distanceBetween(point.first, point.second, fence.latitude, fence.longitude, out)
            out[0]
        }?.name
    }

    // === PendingIntent ===

    private val geofencePendingIntent: PendingIntent by lazy {
        val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "com.automate.GEOFENCE_TRANSITION"
        }
        PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }

    companion object {
        private const val TAG = "TriggerManager"
        private const val APPROACH_FENCE_RADIUS_M = 1_000f
        const val ACTION_SHOW_NEARBY_MAP = "com.automate.SHOW_NEARBY_MAP"
        private const val NEARBY_MAP_NOTIFICATION_ID = 4201
    }
}

// Extension function to await Task-based APIs
suspend fun <T> com.google.android.gms.tasks.Task<T>.await(): T {
    return suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.cancel(it) }
    }
}
