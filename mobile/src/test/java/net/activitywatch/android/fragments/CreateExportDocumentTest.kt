package net.activitywatch.android.fragments

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class CreateExportDocumentTest {
    private fun intentFor(filename: String): Intent =
        CreateExportDocument().createIntent(RuntimeEnvironment.getApplication(), filename)

    // With "*/*" Android saves a second export as "aw-buckets-export.json (1)".
    @Test
    fun `save dialog asks for the type that matches the file extension`() {
        val json = intentFor("aw-buckets-export.json")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, json.action)
        assertEquals("aw-buckets-export.json", json.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("application/json", json.type)
        assertEquals("text/csv", intentFor("aw-events-export-x.csv").type)
    }
}
