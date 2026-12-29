package com.polarppgbp.sync

import com.polarppgbp.recorder.Profile
import com.polarppgbp.recorder.SessionWriter
import com.polarppgbp.rop.RopHeader
import com.polarppgbp.rop.SensorType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/** Deletion and recovery both act on the only copy of a recording, so every refusal is tested. */
class BundlesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val uuid = UUID.randomUUID()

    private fun rop(dir: File, name: String, records: Int, rate: Int = 176): File =
        File(dir, name).apply {
            val header = RopHeader(SensorType.PPG, rate, uuid, 1_000_000L, 42L)
            writeBytes(header.pack() + ByteArray(records * SensorType.PPG.recordSize))
        }

    private fun held(dir: File, status: String = "complete") = RemoteSession(
        status,
        dir.listFiles()!!.filter { it.name != SyncWorker.MARKER }
            .associate { it.name to RemoteFile(Bundles.sha256(it), it.length()) },
    )

    @Test
    fun recoversAnAbandonedRecording() {
        val dir = tmp.newFolder("calibration_20261201_000000_abcd1234")
        rop(dir, "ppg_000.rop", 10)
        rop(dir, "ppg_001.rop", 10)

        assertTrue(Bundles.recover(dir))

        val m = JSONObject(File(dir, "manifest.json").readText())
        assertEquals(uuid.toString(), m.getString("session_uuid"))
        assertEquals(1000.0, m.getDouble("started_at"), 0.001)
        assertEquals(42L, m.getLong("epoch_offset_ns"))
        assertEquals(2, m.getJSONArray("rop_files").length())
        assertEquals("calibration", m.getJSONObject("settings").getString("profile"))
        assertTrue(m.getBoolean("reconstructed"))
        assertEquals(listOf(dir), SyncScheduler.findUnsynced(tmp.root))
    }

    @Test
    fun leavesAnExistingManifestAndAnEmptyFolderAlone() {
        val done = tmp.newFolder("done")
        File(done, "manifest.json").writeText("{}")
        rop(done, "ppg_000.rop", 1)
        assertFalse(Bundles.recover(done))
        assertEquals("{}", File(done, "manifest.json").readText())

        val empty = tmp.newFolder("empty")
        rop(empty, "ppg_000.rop", 0)
        assertFalse(Bundles.recover(empty))
    }

    @Test
    fun neverTouchesTheRecordingInProgress() {
        val dir = tmp.newFolder("live")
        val writer = SessionWriter(dir, uuid, Profile.MONITOR, null, null, 0.0)
        rop(dir, "ppg_000.rop", 5)
        assertFalse(Bundles.recover(dir))
        assertEquals(0, Bundles.summarize(tmp.root).unsyncedCount)
        writer.close()
    }

    @Test
    fun countsUnsyncedHoursAndAllBytes() {
        val pending = tmp.newFolder("pending")
        val f = rop(pending, "ppg_000.rop", 176 * 3600)
        val synced = tmp.newFolder("synced")
        val g = rop(synced, "ppg_000.rop", 176)
        File(synced, SyncWorker.MARKER).writeText("1")

        val s = Bundles.summarize(tmp.root)

        assertEquals(1, s.unsyncedCount)
        assertEquals(1.0, s.unsyncedHours, 1e-6)
        assertEquals(f.length() + g.length() + 1, s.totalBytes)
    }

    @Test
    fun serverMustHoldEveryByteOfACompletedSession() {
        val dir = tmp.newFolder("b")
        File(dir, "manifest.json").writeText("{}")
        val f = rop(dir, "ppg_000.rop", 3)
        val good = held(dir)
        File(dir, SyncWorker.MARKER).writeText("1")

        assertTrue(Bundles.isHeldByServer(dir, good))
        assertFalse(Bundles.isHeldByServer(dir, null))
        for (status in listOf("open", "converting", "error")) {
            assertFalse(Bundles.isHeldByServer(dir, good.copy(status = status)))
        }
        assertFalse(Bundles.isHeldByServer(dir, good.copy(files = good.files - f.name)))
        f.appendBytes(ByteArray(SensorType.PPG.recordSize))
        assertFalse(Bundles.isHeldByServer(dir, good))
    }

    @Test
    fun parsesTheServerListing() {
        val body = """{"sessions":[
            {"phone_session_uuid":"u1","status":"complete",
             "files_json":"{\"a.rop\":{\"bytes\":5,\"sha256\":\"ff\"}}"},
            {"phone_session_uuid":"u2","status":"open","files_json":null}]}"""

        val r = ServerIndex.parse(body)

        assertEquals(RemoteFile("ff", 5), r.getValue("u1").files.getValue("a.rop"))
        assertTrue(r.getValue("u2").files.isEmpty())
    }
}
