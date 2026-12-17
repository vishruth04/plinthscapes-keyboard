/*
 * Plinthscapes Keyboard - runs the nightly care (self-tuning, tidy-up, backup) when the phone is charging and idle,
 * using Android's built-in job scheduler (no extra library, no internet).
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.plinthscapes.keyboard.learning

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

class NightlyJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        PlinthscapesLearning.runFromJob(applicationContext) { jobFinished(params, false) }
        return true
    }

    /** Android wants the work to stop now (charger out, phone in use): stop it and try again later. */
    override fun onStopJob(params: JobParameters): Boolean {
        PlinthscapesLearning.nightlyCancelled = true
        return true
    }

    companion object {
        private const val JOB_ID = 0x50534B31 // "PSK1"

        /** Schedules the daily job once; later calls do nothing. */
        fun schedule(context: Context) {
            try {
                val js = context.getSystemService(JobScheduler::class.java) ?: return
                if (js.allPendingJobs.any { it.id == JOB_ID }) return
                val info = JobInfo.Builder(JOB_ID, ComponentName(context, NightlyJob::class.java))
                    .setRequiresCharging(true)
                    .setRequiresDeviceIdle(true)
                    .setPeriodic(24L * 3600 * 1000)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
            } catch (e: Exception) {
                Log.w("NightlyJob", "could not schedule", e)
            }
        }
    }
}
