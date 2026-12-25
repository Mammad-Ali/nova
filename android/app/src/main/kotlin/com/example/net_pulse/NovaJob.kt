package com.example.net_pulse

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Every quarter of an hour, whether Nova runs or not: adds the latest
 * traffic to Nova's own book (TrafficBook) and redraws the widgets with it.
 * Also once more when a "Testing…" that never finished has gone stale.
 */
class NovaJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        NovaWidgets.refresh(this) { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private const val EVERY_MS = 15 * 60 * 1000L
        private const val PERIODIC_ID = 140701
        private const val ONCE_ID = 140702

        /** The quarter-hourly round, unless it is already planned. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            try {
                if (scheduler.getPendingJob(PERIODIC_ID) != null) return
                val job = JobInfo.Builder(PERIODIC_ID, ComponentName(context, NovaJob::class.java))
                    .setPeriodic(EVERY_MS)
                    // Again after a restart of the phone.
                    .setPersisted(true)
                    .build()
                scheduler.schedule(job)
            } catch (e: Exception) {
                // The widgets still refresh whenever Nova runs.
            }
        }

        /** One redraw in [delayMs]. */
        fun redrawIn(context: Context, delayMs: Long) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            try {
                val job = JobInfo.Builder(ONCE_ID, ComponentName(context, NovaJob::class.java))
                    .setMinimumLatency(delayMs)
                    .setOverrideDeadline(delayMs + 60_000L)
                    .build()
                scheduler.schedule(job)
            } catch (e: Exception) {
                // The quarter-hourly one comes anyway.
            }
        }
    }
}
