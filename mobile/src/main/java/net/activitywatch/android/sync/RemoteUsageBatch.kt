package net.activitywatch.android.sync

import net.activitywatch.android.RustInterface
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal fun RustInterface.remoteUsageWindow(bucketId: String, host: String, start: Long, end: Long): ByteArray? {
    val periods = JSONArray().put("${Instant.ofEpochMilli(start)}/${Instant.ofEpochMilli(end)}")
    val events = JSONArray(query("RETURN = query_bucket(\"$bucketId\");", periods.toString())).getJSONArray(0)
    return remoteUsageBatch(host, events)
}

/** Export only locally collected app usage, without local database IDs or bucket metadata. */
internal fun remoteUsageBatch(host: String, events: JSONArray): ByteArray? {
    val clean = JSONArray()
    for (i in 0 until events.length()) {
        val event = events.getJSONObject(i)
        val duration = event.getDouble("duration")
        require(duration.isFinite() && duration >= 0.0)
        // Adjacent time windows can include a zero-length boundary event.
        if (duration == 0.0) continue
        val data = event.getJSONObject("data")
        clean.put(
            JSONObject()
                .put("timestamp", event.getString("timestamp"))
                .put("duration", duration)
                .put("data", JSONObject().put("app", data.getString("app")).put("package", data.optString("package"))),
        )
    }
    if (clean.length() == 0) return null
    val id = "aw-watcher-android_$host"
    val bucket = JSONObject()
        .put("id", id)
        .put("hostname", host)
        .put("client", "aw-android")
        .put("type", "currentwindow")
        .put("events", clean)
    return JSONObject().put("buckets", JSONObject().put(id, bucket)).toString().toByteArray()
}
