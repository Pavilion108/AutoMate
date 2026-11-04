package com.automate.geofence

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.automate.data.db.dao.GeofenceLocationDao
import com.automate.data.db.entity.GeofenceLocationEntity
import com.automate.engine.KeepAliveService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.config.Configuration as OsmdroidConfiguration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polygon
import java.util.Locale
import javax.inject.Inject
import kotlin.math.cos
import kotlin.math.sin

/**
 * Live mini-map shown in Picture-in-Picture while the user approaches a saved
 * location. TriggerManager opens it from inside the 2 km approach ring, feeds it
 * GPS updates, and closes it the moment the fence is crossed (the action runs
 * immediately after) or when the user moves away again.
 */
@AndroidEntryPoint
class NearbyMapActivity : ComponentActivity() {

    @Inject lateinit var geofenceLocationDao: GeofenceLocationDao

    private lateinit var mapView: MapView
    private lateinit var distanceLabel: TextView
    private lateinit var userDot: Polygon
    private lateinit var userDotInner: Polygon

    private var fences: List<GeofenceLocationEntity> = emptyList()
    private var enteredPip = false
    private var lastZoom = 0.0

    /** True when the user asked for the map: it must not close itself. */
    private var manualOpen = false

    /**
     * The map gets its own GPS feed. Relying on the app's foreground tracker alone
     * left the map empty whenever the app was disarmed (no tracker running), which
     * looked like a broken map with no blue point.
     */
    private val locationManager by lazy {
        getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocation(location.latitude, location.longitude)
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CLOSE_NEARBY_MAP -> closeUp()
                KeepAliveService.ACTION_LOCATION_UPDATE -> {
                    val lat = intent.getDoubleExtra("latitude", 0.0)
                    val lng = intent.getDoubleExtra("longitude", 0.0)
                    onLocation(lat, lng)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manualOpen = intent?.getBooleanExtra(EXTRA_MANUAL, false) == true
        OsmdroidConfiguration.getInstance().userAgentValue = packageName

        val root = FrameLayout(this)
        mapView = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            setBuiltInZoomControls(false)
            minZoomLevel = 3.0
            maxZoomLevel = 19.0
            controller.setZoom(14.0)
        }
        root.addView(mapView, FrameLayout.LayoutParams(-1, -1))
        // A white ring around the blue dot: at map zoom the 8m dot was almost
        // invisible on the OSM tiles.
        userDot = Polygon(mapView).apply {
            fillPaint.color = 0x001B6EF3
            outlinePaint.color = 0xFFFFFFFF.toInt()
            outlinePaint.strokeWidth = 5f
        }
        userDotInner = Polygon(mapView).apply {
            fillPaint.color = 0xCC1B6EF3.toInt()
            outlinePaint.color = 0xFF1B6EF3.toInt()
            outlinePaint.strokeWidth = 3f
        }

        distanceLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(28, 14, 28, 14)
            setBackgroundColor(0xB3000000.toInt())
            text = "Locating…"
        }
        root.addView(
            distanceLabel,
            FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = 12
                leftMargin = 12
            }
        )
        setContentView(root)

        lifecycleScope.launch {
            fences = withContext(Dispatchers.IO) { geofenceLocationDao.getAllLocations().first() }
            mapView.overlays.add(userDot)
            mapView.overlays.add(userDotInner)
            drawFences()
        }
    }

    override fun onStart() {
        super.onStart()
        isVisible = true
        val filter = IntentFilter().apply {
            addAction(KeepAliveService.ACTION_LOCATION_UPDATE)
            addAction(ACTION_CLOSE_NEARBY_MAP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    override fun onStop() {
        isVisible = false
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        // In Picture-in-Picture onPause fires but onStop does not, so the feed is
        // stopped here instead: a paused-but-visible PiP window keeps updating.
        stopOwnLocationFeed()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        startOwnLocationFeed()
        enterPipWhenReady()
    }

    private fun startOwnLocationFeed() {
        try {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            for (provider in providers) {
                if (!locationManager.allProviders.contains(provider)) continue
                locationManager.requestLocationUpdates(
                    provider, 2_000L, 0f, locationListener, Looper.getMainLooper()
                )
            }
            // A quick first paint from the cached fix.
            runCatching {
                val cached = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                if (cached != null) onLocation(cached.latitude, cached.longitude)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the map's own location feed: ${e.message}")
        }
    }

    private fun stopOwnLocationFeed() {
        runCatching { locationManager.removeUpdates(locationListener) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterPipWhenReady()
    }

    private fun enterPipWhenReady() {
        if (enteredPip) return
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        mapView.post {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                setPictureInPictureParams(params)
                enterPictureInPictureMode(params)
                enteredPip = true
                Log.i(TAG, "Mini map entered Picture-in-Picture")
            } catch (e: Exception) {
                Log.w(TAG, "PiP not available yet: ${e.message}")
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        distanceLabel.visibility = View.VISIBLE
    }

    private fun drawFences() {
        for (fence in fences) {
            val polygon = Polygon(mapView)
            polygon.points = circlePoints(
                GeoPoint(fence.latitude, fence.longitude),
                fence.radiusMeters.toDouble()
            )
            polygon.fillPaint.color = 0x221B6EF3
            polygon.outlinePaint.color = 0xAA1B6EF3.toInt()
            polygon.outlinePaint.strokeWidth = 4f
            mapView.overlays.add(0, polygon)
        }
        mapView.invalidate()
    }

    private fun onLocation(lat: Double, lng: Double) {
        if (lat == 0.0 && lng == 0.0) return
        val point = GeoPoint(lat, lng)

        userDot.points = circlePoints(point, 16.0, 32)
        userDotInner.points = circlePoints(point, 8.0, 32)
        mapView.controller.setCenter(point)

        val nearest = fences.minByOrNull { distanceMeters(it, lat, lng) }
        if (nearest != null) {
            val distance = distanceMeters(nearest, lat, lng)

            // The user moved away without arriving: the mini window is pointless now.
            // A map the user opened on purpose stays open.
            if (!manualOpen && distance > nearest.radiusMeters + CLOSE_DISTANCE_M) {
                Log.i(TAG, "Moved away from '${nearest.name}' (${distance.toInt()}m) — closing mini map")
                closeUp()
                return
            }

            distanceLabel.text = if (distance <= nearest.radiusMeters) {
                "Arriving — ${nearest.name}"
            } else {
                "${nearest.name} — ${formatDistance(distance)}"
            }

            val zoom = when {
                distance > 1500 -> 13.8
                distance > 800 -> 14.4
                distance > 300 -> 15.2
                distance > 150 -> 16.2
                else -> 17.0
            }
            if (zoom != lastZoom) {
                lastZoom = zoom
                mapView.controller.setZoom(zoom)
            }
        }

        mapView.invalidate()
    }

    private fun closeUp() {
        Log.i(TAG, "Mini map closing")
        finishAndRemoveTask()
    }

    private fun distanceMeters(fence: GeofenceLocationEntity, lat: Double, lng: Double): Float {
        val results = FloatArray(1)
        android.location.Location.distanceBetween(fence.latitude, fence.longitude, lat, lng, results)
        return results[0]
    }

    private fun formatDistance(meters: Float): String =
        if (meters >= 1000f) String.format(Locale.US, "%.1f km", meters / 1000f)
        else "${meters.toInt()} m"

    private fun circlePoints(center: GeoPoint, radiusMeters: Double, segments: Int = 72): List<GeoPoint> {
        val rLat = radiusMeters / 111_320.0
        val rLon = rLat / cos(Math.toRadians(center.latitude))
        return (0 until segments).map { i ->
            val t = 2.0 * Math.PI * i / segments
            GeoPoint(center.latitude + rLat * sin(t), center.longitude + rLon * cos(t))
        }
    }

    companion object {
        const val ACTION_CLOSE_NEARBY_MAP = "com.automate.CLOSE_NEARBY_MAP"
        const val EXTRA_MANUAL = "manual"

        /**
         * Whether the mini-map is on screen right now. The launcher uses this to tell
         * "opened fine" from "the ROM silently dropped the background start, so fall
         * back to a notification".
         */
        @Volatile
        var isVisible: Boolean = false
            private set
        private const val TAG = "NearbyMap"
        private const val CLOSE_DISTANCE_M = 1500f
    }
}
