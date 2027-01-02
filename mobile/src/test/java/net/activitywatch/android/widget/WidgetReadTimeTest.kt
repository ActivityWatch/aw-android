package net.activitywatch.android.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.widget.FrameLayout
import android.widget.TextView
import com.jakewharton.threetenabp.AndroidThreeTen
import net.activitywatch.android.AWPreferences
import net.activitywatch.android.R
import net.activitywatch.android.RustInterface
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.threeten.bp.LocalDateTime
import org.threeten.bp.ZoneId

/** The time under the totals is when app usage was last read, not when the widget was drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28], application = Application::class,
    shadows = [WidgetFailureCleanupTest.WidgetManager::class, WidgetReadTimeTest.Datastore::class],
    instrumentedPackages = ["net.activitywatch.android.RustInterface"],
)
class WidgetReadTimeTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        AndroidThreeTen.init(context)
        Datastore.events = """{"duration":3600,"data":{"${'$'}category":["Work"]}}"""
    }

    private fun shownTime(): String {
        val manager = AppWidgetManager.getInstance(context)
        CategoryTimeWidgetUpdater.updateWidgets(context, manager, intArrayOf(1))
        val views = Shadow.extract<WidgetFailureCleanupTest.WidgetManager>(manager).writes.last().views
        return views.apply(context, FrameLayout(context))
            .findViewById<TextView>(R.id.widget_timestamp).text.toString()
    }

    @Test
    fun showsTheTimeOfTheLastRead() {
        val readAt = LocalDateTime.of(2027, 1, 2, 14, 0).atZone(ZoneId.systemDefault())
        AWPreferences(context).setLastUsageReadAt(readAt.toInstant().toEpochMilli())

        assertEquals("1/2, 14:00", shownTime())
    }

    @Test
    fun claimsNoTimeForTotalsWithoutAKnownRead() {
        assertEquals("", shownTime())
    }

    @Test
    fun saysNoDataYetBeforeTheFirstRead() {
        Datastore.events = ""

        assertEquals("No data yet", shownTime())
    }

    @Implements(RustInterface::class, isInAndroidSdk = false)
    class Datastore {
        companion object {
            var events = ""
        }

        @Implementation
        fun __constructor__(context: Context?) {}

        @Implementation
        fun getSetting(key: String): String = "null"

        @Implementation
        fun androidQuery(timeperiods: String): String = """[{"cat_events":[$events]}]"""
    }
}
