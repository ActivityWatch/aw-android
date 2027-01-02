package net.activitywatch.android.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.activitywatch.android.RustInterface
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RemoteUsageWindowTest {
    @Test fun clipsUsageAtOptInAndAcrossAdjacentWindows() {
        val ri = RustInterface(InstrumentationRegistry.getInstrumentation().targetContext)
        val bucket = "test-${UUID.randomUUID()}"
        ri.createBucketHelper(bucket, "currentwindow")
        val optIn = Instant.parse("2025-01-01T00:00:00Z")
        val data = JSONObject().put("app", "Fixture").put("package", "org.example")
        val start = org.threeten.bp.Instant.ofEpochMilli(optIn.toEpochMilli())
        ri.insertEvent(bucket, start.minusSeconds(10), 25.0, data)
        ri.insertEvent(bucket, start.plusSeconds(880), 50.0, data)

        fun window(offset: Long): List<Pair<Instant, Double>>? {
            val from = optIn.plusSeconds(offset)
            val bytes = ri.remoteUsageWindow(bucket, "fixture", from.toEpochMilli(), from.plusSeconds(900).toEpochMilli())
                ?: return null
            val events = JSONObject(bytes.decodeToString()).getJSONObject("buckets")
                .getJSONObject("aw-watcher-android_fixture").getJSONArray("events")
            return List(events.length()) { i ->
                val event = events.getJSONObject(i)
                Instant.parse(event.getString("timestamp")) to event.getDouble("duration")
            }.sortedBy { it.first }
        }

        assertEquals(listOf(optIn to 15.0, optIn.plusSeconds(880) to 20.0), window(0))
        assertEquals(listOf(optIn.plusSeconds(900) to 30.0), window(900))
        assertNull(window(1800))
    }
}
