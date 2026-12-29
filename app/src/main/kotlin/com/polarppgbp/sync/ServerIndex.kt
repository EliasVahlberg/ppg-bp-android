package com.polarppgbp.sync

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The server's own record of what it holds, keyed by session UUID. */
object ServerIndex {

    fun fetch(base: String, token: String): Map<String, RemoteSession> {
        val conn = (URL("$base/api/v1/sessions?limit=100000").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            check(conn.responseCode in 200..299) { "list sessions -> HTTP ${conn.responseCode}" }
            return parse(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /** `files_json` arrives as a JSON string inside the JSON response. */
    fun parse(body: String): Map<String, RemoteSession> {
        val rows = JSONObject(body).getJSONArray("sessions")
        return (0 until rows.length()).associate { i ->
            val row = rows.getJSONObject(i)
            val files = if (row.isNull("files_json")) JSONObject() else JSONObject(row.getString("files_json"))
            row.getString("phone_session_uuid") to RemoteSession(
                status = row.optString("status"),
                files = files.keys().asSequence().associateWith { name ->
                    val f = files.getJSONObject(name)
                    RemoteFile(f.getString("sha256"), f.getLong("bytes"))
                },
            )
        }
    }
}
