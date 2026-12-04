package com.mmp.kutumb

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * ॲप बंद असतानाही चालणारे पार्श्वभूमीचे काम. ॲपचे पान काय पाठवायचे ते ठरवते:
 * job = {"path":"/api/sync", "bodyKey":"bg_body", "resultKey":"bg_result", "intervalMin":15}
 * bodyKey मधील मजकूर (रिकामा नसल्यास) path वर POST होतो व उत्तर resultKey मध्ये ठेवले जाते.
 */
class SyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        val ctx = applicationContext
        val job = try { JSONObject(Shell.prefs(ctx).getString("bg_job", "") ?: "") } catch (e: Exception) { return Result.success() }
        val body = Shell.storeGet(ctx, job.optString("bodyKey", "bg_body"))
        if (body.isNullOrBlank()) return Result.success()
        return try {
            val r = Shell.request(ctx, "POST", job.optString("path", "/api/sync"), body, timeoutMs = 60000)
            Shell.storeSet(ctx, job.optString("resultKey", "bg_result"),
                JSONObject().put("at", System.currentTimeMillis()).put("code", r.code).put("body", r.body).toString())
            if (r.code in 200..299) Result.success() else Result.retry()
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val NAME = "mmpks_bg"

        fun schedule(ctx: Context, jobJson: String) {
            Shell.prefs(ctx).edit().putString("bg_job", jobJson).apply()
            val minutes = try { JSONObject(jobJson).optLong("intervalMin", 15) } catch (e: Exception) { 15L }
            val req = PeriodicWorkRequestBuilder<SyncWorker>(maxOf(15L, minutes), TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun cancel(ctx: Context) {
            Shell.prefs(ctx).edit().remove("bg_job").apply()
            WorkManager.getInstance(ctx).cancelUniqueWork(NAME)
        }
    }
}
