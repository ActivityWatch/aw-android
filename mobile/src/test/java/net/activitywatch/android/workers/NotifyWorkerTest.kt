package net.activitywatch.android.workers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.threeten.bp.LocalDate
import org.threeten.bp.LocalTime

class NotifyWorkerTest {
    @Test
    fun parseStartOfDay_preservesMinutesAndLegacyHour() {
        assertEquals(LocalTime.of(6, 30), parseStartOfDay("\"06:30\""))
        assertEquals(LocalTime.of(6, 0), parseStartOfDay("6"))
    }

    @Test
    fun parseStartOfDay_fallsBackForMissingOrInvalidSetting() {
        for (setting in listOf("null", "\"99:00\"", "\"06:60\"", "\"06:xx\"")) {
            assertEquals(setting, LocalTime.of(4, 0), parseStartOfDay(setting))
        }
    }

    @Test
    fun alertsFromSetting_readsCanonicalSetting() {
        val alerts = alertsFromSetting(
            """{"alerts":[{"category":"Work","label":"Focus","thresholds_minutes":[30],"positive":true}]}"""
        )

        assertEquals(1, alerts.size)
        assertEquals("Work", alerts[0].category)
        assertEquals("Focus", alerts[0].label)
        assertEquals(listOf(30), alerts[0].thresholdMinutes)
        assertEquals(true, alerts[0].positive)
    }

    @Test
    fun alertsFromSetting_mapsCanonicalAllCategoryToAggregate() {
        val alerts = alertsFromSetting(
            """{"alerts":[{"category":"All","label":null,"thresholds_minutes":[60],"positive":false}]}"""
        )

        assertEquals(1, alerts.size)
        assertNull(alerts[0].category)
        assertEquals("All", alerts[0].label)
    }

    @Test
    fun alertsFromSetting_preservesEmptyCanonicalAlerts() {
        assertEquals(emptyList<CategoryAlert>(), alertsFromSetting("""{"alerts":[]}"""))
    }

    @Test
    fun alertsFromSetting_skipsMalformedCanonicalAlertWithoutDroppingValidAlerts() {
        val alerts = alertsFromSetting(
            """{"alerts":[
                {"category":"Work","label":"Focus","thresholds_minutes":[30],"positive":true},
                {"category":"Media","label":"Media","positive":false}
            ]}"""
        )

        assertEquals(1, alerts.size)
        assertEquals("Focus", alerts[0].label)
    }

    @Test
    fun alertsFromSetting_returnsEmptyWhenAllCanonicalAlertsAreMalformed() {
        val alerts = alertsFromSetting(
            """{"alerts":[{"category":"Work","label":"Focus","positive":true}]}"""
        )

        assertEquals(emptyList<CategoryAlert>(), alerts)
    }

    @Test
    fun alertsFromSetting_rejectsNonPositiveOrFractionalThresholds() {
        val alerts = alertsFromSetting(
            """{"alerts":[
                {"category":"Work","label":"Zero","thresholds_minutes":[0],"positive":true},
                {"category":"Media","label":"Fractional","thresholds_minutes":[1.5],"positive":false}
            ]}"""
        )

        assertEquals(emptyList<CategoryAlert>(), alerts)
    }

    @Test
    fun alertsFromSetting_preservesLegacySettingCompatibility() {
        val alerts = alertsFromSetting(
            """[{"category":"Work","label":"Focus","thresholdMinutes":[30],"positive":true}]"""
        )

        assertEquals(1, alerts.size)
        assertEquals("Focus", alerts[0].label)
        assertEquals(listOf(30), alerts[0].thresholdMinutes)
        assertEquals(true, alerts[0].positive)
    }

    @Test
    fun alertsFromSetting_preservesMissingSettingUntilMigration() {
        assertEquals("All", alertsFromSetting("null")[0].label)
        assertEquals("All", alertsFromSetting("")[0].label)
        assertEquals("All", alertsFromSetting("   ")[0].label)
    }

    @Test
    fun alertsFromSetting_explicitFalseSuppressesConfiguredAlerts() {
        assertEquals(emptyList<CategoryAlert>(), alertsFromSetting(
            """{"enabled":false,"alerts":[{"category":"Work","thresholds_minutes":[30]}]}"""
        ))
        assertEquals(emptyList<CategoryAlert>(), alertsFromSetting("""{"enabled":false}"""))
    }

    @Test
    fun alertsFromSetting_explicitTruePreservesConfiguredAlerts() {
        val alerts = alertsFromSetting(
            """{"enabled":true,"alerts":[{"category":"Work","thresholds_minutes":[30]}]}"""
        )
        assertEquals(1, alerts.size)
        assertEquals("Work", alerts[0].category)
        assertEquals(listOf(30), alerts[0].thresholdMinutes)
    }

    @Test
    fun alertsFromSetting_enabledWithoutAlertsKeyUsesDefaults() {
        assertEquals("All", alertsFromSetting("""{"enabled":true}""")[0].label)
    }

    @Test
    fun notifyOptInMigration_missingSettingKeepsUpgradesOnAndFreshInstallsOff() {
        for (missing in listOf("", "null", "  ")) {
            val upgrade = notifyOptInMigrationValue(missing, isUpgrade = true)!!
            assertTrue(JSONObject(upgrade).getBoolean("enabled"))
            assertEquals("All", alertsFromSetting(upgrade)[0].label)

            val fresh = notifyOptInMigrationValue(missing, isUpgrade = false)!!
            assertFalse(JSONObject(fresh).getBoolean("enabled"))
            assertEquals(emptyList<CategoryAlert>(), alertsFromSetting(fresh))
        }
    }

    @Test
    fun notifyOptInMigration_missingSettingWritesCanonicalAlertsForWebUi() {
        // aw-webui's parseAwNotifyConfig requires config.alerts to be an array of canonical
        // alert objects ({category: string, label: string|null, thresholds_minutes: int[], positive: boolean}).
        for (isUpgrade in listOf(true, false)) {
            val migrated = JSONObject(notifyOptInMigrationValue("null", isUpgrade)!!)
            val alerts = migrated.optJSONArray("alerts")
            assertTrue("migrated config must include an alerts array (isUpgrade=$isUpgrade)", alerts != null && alerts.length() > 0)
            for (i in 0 until alerts!!.length()) {
                val alert = alerts.getJSONObject(i)
                assertTrue(alert.opt("category") is String && alert.getString("category").isNotEmpty())
                assertTrue(alert.isNull("label") || alert.opt("label") is String)
                val thresholds = alert.optJSONArray("thresholds_minutes")
                assertTrue(thresholds != null && thresholds.length() > 0)
                for (j in 0 until thresholds!!.length()) {
                    assertTrue(thresholds.getInt(j) > 0)
                }
                assertTrue(alert.opt("positive") is Boolean)
            }
        }
    }

    @Test
    fun notifyOptInMigration_restoredBackupKeepsAlertsOnDespiteFreshInstallTimes() {
        // A pre-opt-in backup restored onto a new phone: install times look fresh,
        // but the datastore was already there (ActivityWatch/aw-android#405).
        val isUpgrade = notifyOptInIsUpgrade(installTimesShowUpgrade = false, existingData = true)
        assertTrue(isUpgrade)
        val migrated = notifyOptInMigrationValue("null", isUpgrade)!!
        assertTrue(JSONObject(migrated).getBoolean("enabled"))
        assertEquals("All", alertsFromSetting(migrated)[0].label)

        assertTrue(notifyOptInIsUpgrade(installTimesShowUpgrade = true, existingData = false))
        assertTrue(notifyOptInIsUpgrade(installTimesShowUpgrade = true, existingData = true))
        assertFalse(notifyOptInIsUpgrade(installTimesShowUpgrade = false, existingData = false))
    }

    @Test
    fun notifyOptInMigration_configWithoutFlagIsMarkedEnabledAndKeepsAlerts() {
        val before = """{"alerts":[{"category":"Work","thresholds_minutes":[30]}]}"""
        for (isUpgrade in listOf(true, false)) {
            val after = notifyOptInMigrationValue(before, isUpgrade)!!
            assertTrue(JSONObject(after).getBoolean("enabled"))
            assertEquals(alertsFromSetting(before), alertsFromSetting(after))
        }
    }

    @Test
    fun notifyOptInMigration_keepsObjectsWithoutAlertsFailClosed() {
        for (before in listOf("{}", """{"unrelated":true}""")) {
            for (isUpgrade in listOf(true, false)) {
                val migrated = notifyOptInMigrationValue(before, isUpgrade)
                assertNull(before, migrated)
                assertEquals(emptyList<CategoryAlert>(), alertsFromSetting(migrated ?: before))
            }
        }
    }

    @Test
    fun notifyOptInMigration_leavesExplicitLegacyAndMalformedValuesAlone() {
        for (value in listOf(
            """{"enabled":false}""",
            """{"enabled":true,"alerts":[]}""",
            """{"enabled":"true"}""",
            """[{"category":"Work","thresholdMinutes":[30]}]""",
            "not-json", "{", "42",
        )) {
            assertNull(value, notifyOptInMigrationValue(value, isUpgrade = true))
        }
    }

    @Test
    fun alertsFromSetting_malformedConfigFailsClosed() {
        for (value in listOf(
            "not-json", "{}", "42", "true", "[null]",
            """{"enabled":"true","alerts":[{"category":"Work","thresholds_minutes":[30]}]}""",
            """{"enabled":null,"alerts":[{"category":"Work","thresholds_minutes":[30]}]}""",
            """{"enabled":1,"alerts":[{"category":"Work","thresholds_minutes":[30]}]}""",
            """{"enabled":true,"alerts":null}""",
            """{"enabled":true,"alerts":[null]}"""
        )) {
            assertEquals(value, emptyList<CategoryAlert>(), alertsFromSetting(value))
        }
    }


    @Test
    fun parseAlerts_parsesAggregateAlert() {
        val json = """[{"category":null,"label":"All","thresholdMinutes":[60,120,240],"positive":false}]"""
        val alerts = parseAlerts(json)
        assertEquals(1, alerts.size)
        assertNull(alerts[0].category)
        assertEquals("All", alerts[0].label)
        assertEquals(listOf(60, 120, 240), alerts[0].thresholdMinutes)
        assertEquals(false, alerts[0].positive)
    }

    @Test
    fun parseAlerts_parsesCategoryAlertWithPositive() {
        val json = """[{"category":"Work","label":"Work","thresholdMinutes":[15,30,60],"positive":true}]"""
        val alerts = parseAlerts(json)
        assertEquals(1, alerts.size)
        assertEquals("Work", alerts[0].category)
        assertEquals(true, alerts[0].positive)
    }

    @Test
    fun parseAlerts_returnsEmptyForEmptyArray() {
        assertEquals(0, parseAlerts("[]").size)
    }

    @Test
    fun parseAlerts_parsesMultipleAlerts() {
        val json = """[
            {"category":null,"label":"All","thresholdMinutes":[60],"positive":false},
            {"category":"Work","label":"Work","thresholdMinutes":[30],"positive":true}
        ]"""
        assertEquals(2, parseAlerts(json).size)
    }

    @Test
    fun alertConfigHash_differsWhenThresholdsChange() {
        val alert60  = CategoryAlert("Work", "Work", listOf(60, 120), false)
        val alert30  = CategoryAlert("Work", "Work", listOf(30, 60),  false)
        val alertPos = CategoryAlert("Work", "Work", listOf(60, 120), true)

        // Same config → stable pref key (no spurious re-fires)
        assertEquals(alertConfigHash(alert60), alertConfigHash(alert60))

        // Different thresholds → different hash → old triggered state ignored
        assert(alertConfigHash(alert60) != alertConfigHash(alert30)) {
            "Changing thresholds must change the pref-key hash to reset daily state"
        }

        // Different positive flag → different hash
        assert(alertConfigHash(alert60) != alertConfigHash(alertPos)) {
            "Changing positive flag must change the pref-key hash"
        }
    }

    private fun catEvent(duration: Double, vararg category: String): String {
        val cats = category.joinToString(",") { "\"$it\"" }
        return """{"duration":$duration,"data":{"${'$'}category":[$cats]}}"""
    }

    private fun response(vararg events: String) =
        """[{"cat_events":[${events.joinToString(",")}]}]"""

    /**
     * NotifyWorker groups by `$category[0]` so a "Work" alert includes every
     * Work subcategory. This is the intended match against [CategoryAlert.category]
     * (top-level names in DEFAULT_ALERTS). See ActivityWatch/aw-android#231.
     */
    @Test
    fun parseCategorySeconds_rollsSubcategoriesIntoTopLevel() {
        val result = parseCategorySeconds(
            response(
                catEvent(60.0, "Work", "Programming"),
                catEvent(30.0, "Work", "Planning")
            )
        )

        assertEquals(90.0, result["Work"]!!, 0.0)
        assertEquals(90.0, result[null]!!, 0.0)
        assertNull(result["Work > Programming"])
        assertNull(result["Programming"])
    }

    @Test
    fun parseCategorySeconds_keysMatchDefaultAlertCategories() {
        val result = parseCategorySeconds(
            response(
                catEvent(120.0, "Work", "Coding"),
                catEvent(30.0, "YouTube"),
                catEvent(15.0, "Twitter", "Web")
            )
        )

        assertEquals(120.0, result["Work"]!!, 0.0)
        assertEquals(30.0, result["YouTube"]!!, 0.0)
        assertEquals(15.0, result["Twitter"]!!, 0.0)
        assertEquals(165.0, result[null]!!, 0.0)
    }

    @Test
    fun parseCategorySeconds_collapsesUncategorizedSubcategories() {
        val result = parseCategorySeconds(
            response(
                catEvent(20.0, "Uncategorized", "Browser"),
                catEvent(10.0, "Uncategorized", "Games")
            )
        )

        assertEquals(30.0, result["Uncategorized"]!!, 0.0)
        assertEquals(1, result.keys.filterNotNull().size)
    }

    @Test
    fun parseCategorySeconds_returnsEmptyForEmptyResult() {
        assertEquals(emptyMap<String?, Double>(), parseCategorySeconds("[]"))
    }

    @Test
    fun staleTriggeredKeys_dropsOnlyDaysOutsideTheRetentionWindow() {
        val keys = listOf(
            "triggered_Work_123_2026-10-05",
            "triggered_null_456_2026-10-05",
            "triggered_Work_123_2026-10-06",
            "triggered_Work_123_2026-10-07",
            "triggered_Work_789_2026-10-08",
            "triggered_Work_789_not-a-date",
            "unrelated_key",
        )

        assertEquals(
            listOf("triggered_Work_123_2026-10-05", "triggered_null_456_2026-10-05"),
            staleTriggeredKeys(keys, LocalDate.of(2026, 10, 8)),
        )
    }

    @Test
    fun staleTriggeredKeys_keepsYesterdayWhenTheLogicalDayMovesBack() {
        // A run at 05:00 with startOfDay 04:00 is on 10-08. If startOfDay then moves to
        // 06:00, the next run's logical day is 10-07 again, and 10-07's fired thresholds
        // must still be recorded.
        val firedYesterday = "triggered_Work_123_2026-10-07"
        assertEquals(emptyList<String>(), staleTriggeredKeys(listOf(firedYesterday), LocalDate.of(2026, 10, 8)))
    }
}
