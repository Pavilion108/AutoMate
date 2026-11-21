package com.automate.engine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import java.util.concurrent.Executors

/**
 * Persisted JobScheduler entry point for accessibility recovery.
 *
 * MIUI blocks BOOT_COMPLETED for apps without "Autostart", so the boot receiver never
 * runs and a reboot leaves the master switch off with the service in the framework's
 * crashed set. Persisted jobs are re-scheduled by the system after boot without needing
 * the app's boot receiver, which makes this the last line of defence.
 */
class AccessibilityJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(TAG, "Persisted accessibility job invoked: no-op (watchdog disabled)")
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val TAG = "AccessibilityJob"
        private const val JOB_ID = 4201

        fun schedule(context: Context) {
            // Cancel instead of scheduling to eliminate background jitter
            cancel(context)
        }

        fun cancel(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                scheduler.cancel(JOB_ID)
                Log.i(TAG, "Persisted accessibility job 4201 cancelled")
            } catch (e: Exception) {
                Log.w(TAG, "Could not cancel persisted job", e)
            }
        }
    }
}
