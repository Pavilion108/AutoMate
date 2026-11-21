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
        Log.i(TAG, "AccessibilityWatchdogWorker invoked: no-op (watchdog disabled)")
        return Result.success()
    }

    companion object {
        private const val TAG = "AccessibilityWatchdog"
        private const val WORK_NAME = "accessibility_watchdog"

        fun enqueue(context: Context) {
            cancel(context)
        }

        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                Log.i(TAG, "Cancelled accessibility watchdog work")
            } catch (e: Exception) {
                Log.w(TAG, "Could not cancel accessibility watchdog work", e)
            }
        }
    }
}
