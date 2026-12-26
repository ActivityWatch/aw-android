package net.activitywatch.android.widget

import android.app.Application
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ResolveBarColorsTest {

    /** aw-webui's Uncategorized default is `#CCC` (`COLOR_UNCAT`, src/util/classes.ts). */
    @Test
    fun resolveBarColors_acceptsShortHexFromWebui() {
        val ctx = RuntimeEnvironment.getApplication()
        val colors = CategoryTimeWidgetUpdater.resolveBarColors(
            ctx,
            listOf("Uncategorized", "Work", "Media"),
            mapOf("Uncategorized" to "#CCC", "Work" to "#0F0", "Media" to "#F33")
        )
        assertEquals(Color.parseColor("#CCCCCC"), colors[0])
        // Legacy defaults, shown in aw-webui's current palette.
        assertEquals(Color.parseColor("#4ADE80"), colors[1])
        assertEquals(Color.parseColor("#F87171"), colors[2])
    }

    /** Matches what aw-webui shows for a `classes` setting saved with the old palette. */
    @Test
    fun resolveBarColors_mapsLegacyDefaultsToCurrentPalette() {
        val ctx = RuntimeEnvironment.getApplication()
        val colors = CategoryTimeWidgetUpdater.resolveBarColors(
            ctx,
            listOf("Work", "Media", "Comms"),
            mapOf("Work" to "#0f0", "Media" to "#F33", "Comms" to "#9FF")
        )
        assertEquals(Color.parseColor("#4ADE80"), colors[0])
        assertEquals(Color.parseColor("#F87171"), colors[1])
        assertEquals(Color.parseColor("#67E8F9"), colors[2])
    }

    /** Only a category's own old default is replaced; any other color is the user's choice. */
    @Test
    fun resolveBarColors_keepsUserChosenColors() {
        val ctx = RuntimeEnvironment.getApplication()
        val colors = CategoryTimeWidgetUpdater.resolveBarColors(
            ctx,
            listOf("Work", "Media", "Reading"),
            mapOf("Work" to "#F33", "Media" to "#FF3333", "Reading" to "#0F0")
        )
        assertEquals(Color.parseColor("#FF3333"), colors[0])
        assertEquals(Color.parseColor("#FF3333"), colors[1])
        assertEquals(Color.parseColor("#00FF00"), colors[2])
    }

    @Test
    fun resolveBarColors_readsCssRgbaAlphaLast() {
        val ctx = RuntimeEnvironment.getApplication()
        val colors = CategoryTimeWidgetUpdater.resolveBarColors(
            ctx, listOf("Work"), mapOf("Work" to "#F008")
        )
        assertEquals(Color.argb(0x88, 0xFF, 0x00, 0x00), colors[0])
    }

    @Test
    fun resolveBarColors_keepsLongHexAndFallsBackOnInvalid() {
        val ctx = RuntimeEnvironment.getApplication()
        val colors = CategoryTimeWidgetUpdater.resolveBarColors(
            ctx,
            listOf("Work", "Broken"),
            mapOf("Work" to "#123456", "Broken" to "#GGG")
        )
        assertEquals(Color.parseColor("#123456"), colors[0])
        assertEquals(Color.parseColor("#7986CB"), colors[1]) // second fallback accent
    }
}
