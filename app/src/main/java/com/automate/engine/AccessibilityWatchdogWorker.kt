package com.automate.engine

import android.content.Context
import android.util.Log
import androidx.work.*
import java.util.concurrent.TimeUnit

class AccessibilityWatchdogWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        Log.i(TAG, "AccessibilityWatchdogWorker running")

        val enabled = AutoMateAccessibilityService.isEnabled(applicationContext)
        val bound = AutoMateAccessibilityService.isBound
        if (enabled && bound) {
            Log.d(TAG, "Accessibility service is ON and bound")
            return Result.success()
        }

        Log.w(TAG, "Accessibility not usable (listed=$enabled bound=$bound), rebinding")
        if (AutoMateAccessibilityService.forceRebind(applicationContext)) {
            Log.i(TAG, "Accessibility rebound by watchdog")
        } else {
            // Cannot self-grant accessibility on stock Android. Tell the user once,
            // instead of silently failing or stealing focus.
            Log.w(TAG, "Rebind failed — manual enable required")
            AccessibilityNotifier.postActionRequired(applicationContext)
        }
        return Result.success()
    }

    companion object {
        private const val TAG = "AccessibilityWatchdog"
        private const val WORK_NAME = "accessibility_watchdog"

        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(false) // Run even on low battery
                .build()

            val work = PeriodicWorkRequestBuilder<AccessibilityWatchdogWorker>(
                15, TimeUnit.MINUTES // Check every 15 minutes
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.LINEAR,
                    1, TimeUnit.MINUTES
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                work
            )
            Log.i(TAG, "Accessibility watchdog work enqueued")
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
