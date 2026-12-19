package net.activitywatch.android.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.threeten.bp.LocalTime

class CategoryTimeWidgetUpdaterTest {

    @Test
    fun parseStartOfDay_readsMinutesFromNativeSetting() {
        assertEquals(
            LocalTime.of(4, 30),
            CategoryTimeWidgetUpdater.parseStartOfDay("\"04:30\"")
        )
    }

    @Test
    fun parseStartOfDay_fallsBackForMissingOrInvalidSetting() {
        assertEquals(LocalTime.of(4, 0), CategoryTimeWidgetUpdater.parseStartOfDay("null"))
        assertEquals(LocalTime.of(4, 0), CategoryTimeWidgetUpdater.parseStartOfDay("\"99:00\""))
    }

    private fun catEvent(duration: Double, vararg category: String): String {
        val cats = category.joinToString(",") { "\"$it\"" }
        return """{"duration":$duration,"data":{"${'$'}category":[$cats]}}"""
    }

    private fun response(vararg events: String) =
        """[{"cat_events":[${events.joinToString(",")}]}]"""

    /**
     * The widget groups by top-level category ($category[0]), so subcategories collapse
     * into a single row. This is the widget's compact display; see
     * ActivityWatch/aw-android#142 for the discussion.
     */
    @Test
    fun parseCategories_collapsesSubcategoriesIntoTopLevel() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(
                catEvent(60.0, "Work", "Programming"),
                catEvent(30.0, "Work", "Planning")
            )
        )

        assertEquals(listOf("Work" to 90_000L), result)
    }

    @Test
    fun parseCategories_totalIsUnchangedBySubcategorySplit() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(
                catEvent(60.0, "Work", "Programming"),
                catEvent(30.0, "Work", "Planning"),
                catEvent(10.0, "Media")
            )
        )

        assertEquals(100_000L, result.sumOf { it.second })
    }

    @Test
    fun parseCategories_mergesRepeatsOfTheSameTopLevel() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(
                catEvent(60.0, "Work", "Programming"),
                catEvent(15.0, "Work", "Planning")
            )
        )

        assertEquals(listOf("Work" to 75_000L), result)
    }

    @Test
    fun parseCategories_sortsByDurationDescending() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(
                catEvent(10.0, "Media", "Video"),
                catEvent(90.0, "Work", "Programming"),
                catEvent(50.0, "Comms")
            )
        )

        assertEquals(
            listOf("Work", "Comms", "Media"),
            result.map { it.first }
        )
    }

    /**
     * Regression for ActivityWatch/aw-android#142: with full-path grouping,
     * ["Uncategorized", "Browser"] and ["Uncategorized", "Games"] became separate rows.
     * Top-level grouping collapses all "Uncategorized > *" subcategories back into a
     * single "Uncategorized" row.
     */
    @Test
    fun parseCategories_collapsesUncategorizedSubcategories() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(
                catEvent(20.0, "Uncategorized", "Browser"),
                catEvent(10.0, "Uncategorized", "Games")
            )
        )

        assertEquals(listOf("Uncategorized" to 30_000L), result)
    }

    @Test
    fun parseCategories_keepsSingleLevelCategoriesUnprefixed() {
        val result = CategoryTimeWidgetUpdater.parseCategories(
            response(catEvent(20.0, "Uncategorized"))
        )

        assertEquals(listOf("Uncategorized" to 20_000L), result)
    }

    @Test
    fun parseCategories_returnsEmptyForEmptyResult() {
        assertEquals(emptyList<Pair<String, Long>>(), CategoryTimeWidgetUpdater.parseCategories("[]"))
    }

    // ── parseCategoryColors ────────────────────────────────────────────────────

    private fun classesJson(vararg entries: Pair<List<String>, String?>): String {
        val objs = entries.joinToString(",") { (name, color) ->
            val nameArr = name.joinToString(",") { "\"$it\"" }
            val dataBlock = if (color != null) ""","data":{"color":"$color"}""" else ""
            """{"name":[$nameArr],"rule":{"type":"none"}$dataBlock}"""
        }
        return "[$objs]"
    }

    @Test
    fun parseCategoryColors_extractsTopLevelColors() {
        val json = classesJson(
            listOf("Work") to "#00BFA5",
            listOf("Media") to "#FF0000",
            listOf("Work", "Programming") to "#123456"  // subcategory — excluded
        )
        val result = CategoryTimeWidgetUpdater.parseCategoryColors(json)
        assertEquals("#00BFA5", result["Work"])
        assertEquals("#FF0000", result["Media"])
        assertFalse("subcategory keys must not appear", result.containsKey("Work>Programming"))
        assertEquals(2, result.size)
    }

    @Test
    fun parseCategoryColors_returnsEmptyForNullSetting() {
        assertTrue(CategoryTimeWidgetUpdater.parseCategoryColors("null").isEmpty())
    }

    @Test
    fun parseCategoryColors_skipsEntriesWithNoColor() {
        val json = classesJson(
            listOf("Work") to "#00BFA5",
            listOf("Media") to null
        )
        val result = CategoryTimeWidgetUpdater.parseCategoryColors(json)
        assertEquals(1, result.size)
        assertEquals("#00BFA5", result["Work"])
    }

    @Test
    fun parseCategoryColors_handlesShortHexColors() {
        val json = classesJson(listOf("Work") to "#0F0")
        val result = CategoryTimeWidgetUpdater.parseCategoryColors(json)
        assertEquals("#0F0", result["Work"])
    }

    @Test
    fun expandShortHex_expandsRgbAndRgba() {
        assertEquals("#CCCCCC", CategoryTimeWidgetUpdater.expandShortHex("#CCC"))
        assertEquals("#00ff00", CategoryTimeWidgetUpdater.expandShortHex("#0f0"))
        // CSS #RGBA puts alpha last; Android's #AARRGGBB puts it first.
        assertEquals("#88FF0000", CategoryTimeWidgetUpdater.expandShortHex("#F008"))
    }

    @Test
    fun expandShortHex_rotatesEightDigitCssRgbaToAndroidArgb() {
        // CSS #RRGGBBAA puts alpha last; Android's #AARRGGBB puts it first.
        assertEquals("#80FF0000", CategoryTimeWidgetUpdater.expandShortHex("#FF000080"))
        assertEquals("#ff00bfa5", CategoryTimeWidgetUpdater.expandShortHex("#00bfa5ff"))
    }

    @Test
    fun expandShortHex_leavesOtherStringsAlone() {
        assertEquals("#00BFA5", CategoryTimeWidgetUpdater.expandShortHex("#00BFA5"))
        assertEquals("#CC", CategoryTimeWidgetUpdater.expandShortHex("#CC"))
        assertEquals("red", CategoryTimeWidgetUpdater.expandShortHex("red"))
        assertEquals("#GGG", CategoryTimeWidgetUpdater.expandShortHex("#GGG"))
        assertEquals("#GGGGGGGG", CategoryTimeWidgetUpdater.expandShortHex("#GGGGGGGG"))
    }

    @Test
    fun parseCategoryColors_returnsEmptyForMalformedJson() {
        assertTrue(CategoryTimeWidgetUpdater.parseCategoryColors("not-json").isEmpty())
    }
}
