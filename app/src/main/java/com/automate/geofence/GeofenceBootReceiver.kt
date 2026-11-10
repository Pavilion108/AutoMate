package com.automate.geofence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.automate.data.db.dao.GeofenceLocationDao
import com.automate.engine.AccessibilityJobService
import com.automate.engine.AccessibilityWatchdogWorker
import com.automate.engine.AutoMateAccessibilityService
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
    @Inject lateinit var taskRunner: com.automate.engine.TaskRunner

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.i(TAG, "Re-registering geofences (reason=${intent.action})")

                // Keep the process alive: the rebind below does a real off/on cycle
                // with waiting. Without goAsync() the process may be torn down first.
                val pending = goAsync()
                scope.launch {
                    try {
                        // The office fence must exist from the moment the device is usable
                        // again, so the app can wake itself the first time the user crosses
                        // it: even on a day that was never armed. Signing an APK reinstalls
                        // the app (MY_PACKAGE_REPLACED), which Android uses to drop geofence
                        // registrations — this receiver puts them back.
                        geofenceRegistrar.reRegisterAllGeofences()

                        // Accessibility does not survive a reboot on MIUI: the master switch
                        // is cleared and the framework keeps us in its "crashed" set. Fix
                        // both immediately — a fence can fire before the app is ever opened,
                        // and an unbound service would make that punch fail silently.
                        val rebound = AutoMateAccessibilityService.forceRebind(context)
                        Log.i(TAG, "Boot: accessibility rebound=$rebound")

                        val armed = variableStore.isArmed()
                        if (armed) {
                            Log.i(TAG, "Boot: armed, restoring location automation")
                            KeepAliveService.start(context)
                        } else {
                            Log.i(TAG, "Boot: not armed — fence active, watchdog queued")
                        }
                        AccessibilityWatchdogWorker.enqueue(context)
                        AccessibilityJobService.schedule(context)

                        // Reschedule morning prompt so it survives reboot and APK updates
                        com.automate.engine.MorningPromptScheduler.scheduleNext(context)

                        // If user is working from home today, restore WFH alarm or punch out if time elapsed
                        if (variableStore.isWorkFromHome() && variableStore.isTimedInToday()) {
                            val targetMs = variableStore.getWfhTargetTimeOutMs()
                            if (targetMs > System.currentTimeMillis()) {
                                Log.i(TAG, "Boot: restoring WFH Time-Out alarm for ${java.util.Date(targetMs)}")
                                taskRunner.scheduleWfhTimeOutAlarm(targetMs)
                            } else if (targetMs > 0) {
                                Log.i(TAG, "Boot: WFH shift already completed while device was offline, recording Time-Out now")
                                taskRunner.performWfhTimeOut()
                            }
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "GeofenceBootReceiver"
    }
}
