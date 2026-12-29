/*
 * Hourly housekeeping, independent of anyone opening the app: recover abandoned
 * recordings, retry everything unsynced, and delete recordings the server has
 * confirmed.
 */

package com.polarppgbp.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.polarppgbp.KEY_SERVER_TOKEN
import com.polarppgbp.KEY_SERVER_URL
import com.polarppgbp.PREFS_NAME
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class MaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val root = File(inputData.getString(KEY_ROOT) ?: return Result.failure())
        val dirs = root.listFiles { f -> f.isDirectory }.orEmpty()

        val recovered = dirs.count { d ->
            runCatching { Bundles.recover(d) }
                .onFailure { Log.e(TAG, "recovery failed for ${d.name}", it) }
                .getOrDefault(false)
        }
        val queued = SyncScheduler.enqueueAllUnsynced(applicationContext, root)
        Log.i(TAG, "recovered $recovered, queued $queued unsynced")

        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val base = prefs.getString(KEY_SERVER_URL, null)?.trimEnd('/')
        val token = prefs.getString(KEY_SERVER_TOKEN, null)
        if (base.isNullOrBlank() || token.isNullOrBlank()) return Result.success()

        return try {
            cleanUp(dirs, ServerIndex.fetch(base, token))
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing is deleted without the server's answer; the next run asks again.
            Log.w(TAG, "cleanup skipped: ${e.message}")
            Result.success()
        }
    }

    private fun cleanUp(dirs: Array<out File>, remote: Map<String, RemoteSession>) {
        val now = System.currentTimeMillis()
        for (dir in dirs) {
            val marker = File(dir, SyncWorker.MARKER)
            if (!marker.exists()) continue
            val uuid = runCatching {
                JSONObject(File(dir, Bundles.MANIFEST).readText()).getString("session_uuid")
            }.getOrNull() ?: continue
            val session = remote[uuid]
            val syncedAt = marker.readText().trim().toLongOrNull() ?: marker.lastModified()
            when {
                // The marker is written when the upload is accepted, before
                // conversion. If conversion failed, upload again.
                session == null || session.status == "error" || session.status == "open" -> {
                    Log.w(TAG, "${dir.name} marked synced but server says ${session?.status ?: "unknown"}")
                    marker.delete()
                }
                now - syncedAt >= RETENTION_MS && Bundles.isHeldByServer(dir, session) -> {
                    val ok = dir.deleteRecursively()
                    Log.i(TAG, "deleted ${dir.name} after server confirmation (ok=$ok)")
                }
            }
        }
    }

    companion object {
        const val TAG = "Maintenance"
        const val KEY_ROOT = "sessions_root"
        val RETENTION_MS = TimeUnit.DAYS.toMillis(7)
    }
}
