package com.automate.geofence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.automate.data.db.dao.GeofenceLocationDao
import com.automate.engine.AccessibilityWatchdogWorker
import com.automate.engine.KeepAliveService
import com.automate.engine.VariableStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class GeofenceBootReceiver : BroadcastReceiver() {

    @Inject lateinit var geofenceLocationDao: GeofenceLocationDao
    @Inject lateinit var geofenceRegistrar: GeofenceRegistrar
    @Inject lateinit var variableStore: VariableStore

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.i(TAG, "Re-registering geofences (reason=${intent.action})")

                scope.launch {
                    // The office fence must exist from the moment the device is usable
                    // again, so the app can wake itself the first time the user crosses
                    // it: even on a day that was never armed. Signing an APK reinstalls
                    // the app (MY_PACKAGE_REPLACED), which Android uses to drop geofence
                    // registrations — this receiver puts them back.
                    geofenceRegistrar.reRegisterAllGeofences()

                    val armed = variableStore.isArmed()
                    if (armed) {
                        Log.i(TAG, "Boot: armed, restoring location automation")
                        KeepAliveService.start(context)
                        AccessibilityWatchdogWorker.enqueue(context)
                    } else {
                        Log.i(TAG, "Boot: not armed — fence active, staying otherwise idle")
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "GeofenceBootReceiver"
    }
}
