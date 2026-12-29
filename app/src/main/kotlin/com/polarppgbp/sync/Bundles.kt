/*
 * What is on disk: recovery of abandoned recordings, size accounting, and the
 * test for whether the server holds a complete copy. No Android imports, so all
 * of it is unit-tested on the JVM.
 */

package com.polarppgbp.sync

import com.polarppgbp.recorder.SessionWriter
import com.polarppgbp.rop.ROP_HEADER_SIZE
import com.polarppgbp.rop.RopHeader
import com.polarppgbp.rop.SensorType
import java.io.File
import java.security.MessageDigest

/** What the server reports for one uploaded session. */
data class RemoteSession(val status: String, val files: Map<String, RemoteFile>)

data class RemoteFile(val sha256: String, val bytes: Long)

data class RecordingSummary(
    val totalBytes: Long,
    val unsyncedCount: Int,
    val unsyncedHours: Double,
)

object Bundles {

    const val MANIFEST = "manifest.json"

    /**
     * Write the manifest of a recording that never got one because the process
     * died before `stopSession()`. Returns false when there is nothing to recover
     * or the recording is still running.
     *
     * Synchronized because the periodic and the on-launch worker can run at once
     * and would otherwise write the same temporary file.
     */
    @Synchronized
    fun recover(dir: File): Boolean {
        if (File(dir, MANIFEST).exists() || SessionWriter.isOpen(dir)) return false
        val rops = dir.listFiles { f -> f.name.endsWith(".rop") && f.length() > ROP_HEADER_SIZE }
            ?.sortedBy { it.name }.orEmpty()
        val headers = rops.mapNotNull { f -> readHeader(f)?.let { f to it } }
        if (headers.isEmpty()) return false
        val uuid = headers.first().second.sessionUuid
        val own = headers.filter { it.second.sessionUuid == uuid }

        val started = own.minOf { it.second.rotationStartMs } / 1000.0
        val ended = own.maxOf { it.first.lastModified() } / 1000.0
        val epoch = own.map { it.second.epochOffsetNs }.firstOrNull { it != 0L } ?: 0L
        val rates = own.associate { it.second.sensor to it.second.sampleRateHz }
        val profile = dir.name.substringBefore('_')
        val settings = rates.entries.joinToString(",") { "\"${it.key.name.lowercase()}\":${it.value}" }
        val files = own.joinToString(",") { "\"${it.first.name}\"" }

        val json = """
            {
              "session_uuid": "$uuid",
              "started_at": $started,
              "ended_at": ${maxOf(started, ended)},
              "device_name": null,
              "device_address": null,
              "settings": {$settings,"profile":"${profile.filter { it.isLetterOrDigit() }}"},
              "epoch_offset_ns": $epoch,
              "rop_files": [$files],
              "reconstructed": true
            }
        """.trimIndent()
        // Rename so that a crash here cannot leave a half-written manifest, which
        // would look finished and never be repaired.
        val tmp = File(dir, "$MANIFEST.tmp")
        tmp.writeText(json)
        return tmp.renameTo(File(dir, MANIFEST))
    }

    /** Recorded time, counted from PPG records so that dropouts are not included. */
    fun recordedHours(dir: File): Double =
        dir.listFiles { f -> f.name.startsWith("ppg_") && f.name.endsWith(".rop") }.orEmpty()
            .sumOf { f ->
                val h = readHeader(f)
                if (h == null || h.sampleRateHz <= 0) 0.0
                else (f.length() - ROP_HEADER_SIZE) / SensorType.PPG.recordSize /
                    h.sampleRateHz.toDouble() / 3600.0
            }

    /** Space used by all recordings, and how much of it the server does not have yet. */
    fun summarize(root: File): RecordingSummary {
        var bytes = 0L
        var count = 0
        var hours = 0.0
        for (dir in root.listFiles { f -> f.isDirectory }.orEmpty()) {
            bytes += dir.listFiles().orEmpty().sumOf { it.length() }
            if (File(dir, SyncWorker.MARKER).exists() || SessionWriter.isOpen(dir)) continue
            val h = recordedHours(dir)
            if (h > 0) {
                count++
                hours += h
            }
        }
        return RecordingSummary(bytes, count, hours)
    }

    /**
     * True only when the server finished converting this recording and holds every
     * local file byte for byte. This is the sole licence to delete a recording.
     */
    fun isHeldByServer(dir: File, remote: RemoteSession?): Boolean {
        if (remote == null || remote.status != "complete") return false
        val local = dir.listFiles { f -> f.isFile && f.name != SyncWorker.MARKER }.orEmpty()
        if (local.none { it.name == MANIFEST }) return false
        return local.all { f ->
            val r = remote.files[f.name]
            r != null && r.bytes == f.length() && r.sha256 == sha256(f)
        }
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readHeader(f: File): RopHeader? = runCatching {
        f.inputStream().use { s ->
            val b = ByteArray(ROP_HEADER_SIZE)
            var off = 0
            while (off < b.size) {
                val n = s.read(b, off, b.size - off)
                if (n < 0) return null
                off += n
            }
            RopHeader.unpack(b)
        }
    }.getOrNull()
}
