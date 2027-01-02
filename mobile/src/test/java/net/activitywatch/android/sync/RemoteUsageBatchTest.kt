package net.activitywatch.android.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteUsageBatchTest {
    @Test
    fun `import uses only the app usage fields and does not copy device event ids`() {
        val usage = JSONArray("""[{"id":42,"timestamp":"2026-12-19T17:15:00Z","duration":15.5,
            "data":{"app":"Example","package":"org.example","classname":"PrivateScreen","title":"Private title","url":"https://example.test"}}]""")
        val bytes = remoteUsageBatch("phone", usage)!!
        val buckets = JSONObject(bytes.decodeToString()).getJSONObject("buckets")
        val bucket = buckets.getJSONObject("aw-watcher-android_phone")
        assertEquals(1, buckets.length())
        assertEquals("currentwindow", bucket.getString("type"))
        assertEquals("phone", bucket.getString("hostname"))
        val event = bucket.getJSONArray("events").getJSONObject(0)
        assertFalse(event.has("id"))
        assertEquals(15.5, event.getDouble("duration"), 0.0)
        val data = event.getJSONObject("data")
        assertEquals(setOf("app", "package"), data.keySet())
        assertEquals("Example", data.getString("app"))
    }

    @Test
    fun `empty and zero-duration boundary windows do not need a request`() {
        assertNull(remoteUsageBatch("phone", JSONArray()))
        assertNull(remoteUsageBatch("phone", JSONArray("""[{"duration":0}]""")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `invalid durations do not produce a partial request`() {
        remoteUsageBatch("phone", JSONArray("""[{"duration":-1}]"""))
    }
}
