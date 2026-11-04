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
        executor.execute {
            try {
                val enabled = AutoMateAccessibilityService.isEnabled(applicationContext)
                val bound = AutoMateAccessibilityService.isBound
                if (enabled && bound) {
                    Log.d(TAG, "Persisted job: accessibility healthy")
                } else {
                    val rebound = AutoMateAccessibilityService.forceRebind(applicationContext)
                    Log.i(TAG, "Persisted job: listed=$enabled bound=$bound rebound=$rebound")
                    if (!rebound) AccessibilityNotifier.postActionRequired(applicationContext)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Persisted job failed", e)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val TAG = "AccessibilityJob"
        private const val JOB_ID = 4201
        private val executor = Executors.newSingleThreadExecutor()

        fun schedule(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                if (scheduler.getPendingJob(JOB_ID) != null) {
                    Log.d(TAG, "Persisted job already scheduled")
                    return
                }
                val job = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(context, AccessibilityJobService::class.java)
                )
                    .setPeriodic(15 * 60_000L)
                    .setPersisted(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                    .build()
                val result = scheduler.schedule(job)
                Log.i(TAG, "Persisted accessibility job scheduled (result=$result)")
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule persisted job", e)
            }
        }
    }
}
