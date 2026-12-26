package net.activitywatch.android

import android.app.Application
import android.database.MatrixCursor
import android.os.Bundle
import android.provider.DocumentsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SafChildCountTest {
    private fun listing(rows: Int, extras: Bundle = Bundle.EMPTY) =
        MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)).apply {
            repeat(rows) { addRow(arrayOf("doc$it")) }
            setExtras(extras)
        }

    @Test
    fun `a complete listing reports its rows, including none`() {
        assertEquals(2, SafMirrorCleanup.completeChildCount(listing(2)))
        assertEquals(0, SafMirrorCleanup.completeChildCount(listing(0)))
    }

    @Test
    fun `a listing still loading is not trusted`() {
        val extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        assertNull(SafMirrorCleanup.completeChildCount(listing(0, extras)))
    }

    @Test
    fun `a listing reporting an error is not trusted`() {
        val extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "provider offline") }
        assertNull(SafMirrorCleanup.completeChildCount(listing(0, extras)))
    }
}
