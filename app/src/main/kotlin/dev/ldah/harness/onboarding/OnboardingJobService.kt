package dev.ldah.harness.onboarding

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * D111 (Slice 23): the periodic safety-net job (15 min). It re-evaluates the onboarding
 * supervisor state when no other trigger fires (process start, boot, presence service start,
 * network available, ACTION_USER_PRESENT).
 */
class OnboardingJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(OnboardingSupervisor.TAG, "LDAH_ONBOARD_JOB periodic")
        OnboardingSupervisor.trigger(applicationContext, "periodic_job")
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        const val JOB_ID = 4231

        fun schedule(context: Context) {
            runCatching {
                val app = context.applicationContext ?: context
                val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val component = ComponentName(app, OnboardingJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, component)
                    .setPeriodic(SupervisorPolicy.PERIODIC_JOB_MS)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(info)
            }
        }

        fun cancel(context: Context) {
            runCatching {
                val app = context.applicationContext ?: context
                val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                scheduler.cancel(JOB_ID)
            }
        }
    }
}
