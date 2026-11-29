package com.devicelock.agent

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Enforces the lock policy from cached data, with NO network constraint.
 * [CheckinWorker] only runs when the phone is online, so without this a phone
 * with no data would never lock itself when an installment is overdue.
 */
class OfflinePolicyWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    override fun doWork(): Result {
        val agent = AgentManager(applicationContext)
        if (!agent.isEnrolled()) return Result.success()
        val lockedFor = runCatching { agent.enforceOfflinePolicy() }.getOrNull()
        // As soon as data returns, tell the server we are locked so a queued
        // LOCK stops showing as "pending" on the dashboard.
        if (lockedFor != null) {
            AgentSync.requestImmediateSync(applicationContext)
        }
        return Result.success()
    }
}
