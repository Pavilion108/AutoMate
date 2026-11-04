package com.automate.ui.geofencemanager

import android.content.Context
import android.location.LocationManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Polygon
import kotlin.math.cos
import kotlin.math.sin

private const val OFFICE_FALLBACK_LAT = 19.126812
private const val OFFICE_FALLBACK_LON = 72.838510

private class MapHolder(val mapView: MapView) {
    val boundary = Polygon(mapView)
    val centerDot = Polygon(mapView)

    init {
        boundary.fillPaint.color = 0x221B6EF3
        boundary.outlinePaint.color = 0xAA1B6EF3.toInt()
        boundary.outlinePaint.strokeWidth = 4f
        centerDot.fillPaint.color = 0xFF1B6EF3.toInt()
        centerDot.outlinePaint.color = 0xFFFFFFFF.toInt()
        centerDot.outlinePaint.strokeWidth = 2f
        mapView.overlays.add(boundary)
        mapView.overlays.add(centerDot)
    }
}

private class MapRef {
    var holder: MapHolder? = null
}

private fun circlePoints(center: GeoPoint, radiusMeters: Double, segments: Int = 72): List<GeoPoint> {
    val rLat = radiusMeters / 111_320.0
    val rLon = rLat / cos(Math.toRadians(center.latitude))
    return (0 until segments).map { i ->
        val t = 2.0 * Math.PI * i / segments
        GeoPoint(center.latitude + rLat * sin(t), center.longitude + rLon * cos(t))
    }
}

private fun lastKnownPoint(context: Context): GeoPoint? = try {
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    var best: android.location.Location? = null
    for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        val loc = lm.getLastKnownLocation(provider) ?: continue
        if (best == null || loc.time > best.time) best = loc
    }
    best?.let { GeoPoint(it.latitude, it.longitude) }
} catch (e: SecurityException) {
    null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapPickerScreen(
    onNavigateBack: () -> Unit,
    viewModel: GeofenceManagerViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val centerState = remember { mutableStateOf<GeoPoint?>(null) }
    // Prefill with the Settings radius: that value is the master for every location.
    var radius by remember {
        mutableStateOf(
            context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
                .getFloat("geofence_radius", 200f)
        )
    }
    var name by remember { mutableStateOf("") }
    val mapRef = remember { MapRef() }

    val lifecycle = (context as? LifecycleOwner)?.lifecycle
    DisposableEffect(lifecycle) {
        var attachedHolder: MapHolder? = null
        val observer = LifecycleEventObserver { _, event ->
            val mapView = mapRef.holder?.mapView ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        // The lifecycle may already be RESUMED when we register, in which case no
        // ON_RESUME will be delivered; sync explicitly so tiles actually load.
        mapRef.holder?.let { h ->
            attachedHolder = h
            if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true) {
                h.mapView.onResume()
            }
        }
        onDispose {
            lifecycle?.removeObserver(observer)
            (attachedHolder ?: mapRef.holder)?.mapView?.onPause()
            mapRef.holder?.mapView?.onDetach()
            mapRef.holder = null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Pick location") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            AndroidView(
                factory = { ctx ->
                    Configuration.getInstance().userAgentValue = ctx.packageName
                    val holder = MapHolder(MapView(ctx))
                    mapRef.holder = holder
                    val mapView = holder.mapView
                    mapView.setTileSource(TileSourceFactory.MAPNIK)
                    mapView.setMultiTouchControls(true)
                    mapView.setBuiltInZoomControls(false)
                    mapView.minZoomLevel = 3.0
                    mapView.maxZoomLevel = 19.0

                    val start = centerState.value
                        ?: lastKnownPoint(ctx)
                        ?: GeoPoint(OFFICE_FALLBACK_LAT, OFFICE_FALLBACK_LON)
                    if (centerState.value == null) centerState.value = start
                    mapView.controller.setZoom(17.0)
                    mapView.controller.setCenter(start)

                    val cs = centerState
                    mapView.overlays.add(
                        0,
                        MapEventsOverlay(object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                                cs.value = p
                                return true
                            }

                            override fun longPressHelper(p: GeoPoint): Boolean {
                                cs.value = p
                                return true
                            }
                        })
                    )
                    mapView
                },
                update = { _ ->
                    val holder = mapRef.holder ?: return@AndroidView
                    val c = centerState.value
                    if (c != null) {
                        holder.boundary.points = circlePoints(c, radius.toDouble())
                        holder.centerDot.points = circlePoints(c, 8.0, 24)
                    } else {
                        holder.boundary.points = emptyList()
                        holder.centerDot.points = emptyList()
                    }
                    holder.mapView.invalidate()
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            )

            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Radius: ${radius.toInt()} m",
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = {
                        centerState.value = lastKnownPoint(context) ?: centerState.value
                    }) {
                        Text("Use my location")
                    }
                }
                Slider(
                    value = radius,
                    onValueChange = { radius = it },
                    valueRange = 50f..500f,
                    steps = 8
                )
                val c = centerState.value
                Text(
                    if (c != null) {
                        "Center: %.5f, %.5f".format(c.latitude, c.longitude)
                    } else {
                        "Tap the map to place the center"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Location name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = {
                            val cc = centerState.value ?: return@Button
                            viewModel.addLocation(name.trim(), cc.latitude, cc.longitude, radius)
                            onNavigateBack()
                        },
                        enabled = c != null && name.isNotBlank()
                    ) {
                        Text("Save location")
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
