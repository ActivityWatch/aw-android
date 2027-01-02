package net.activitywatch.android

import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import com.google.android.material.divider.MaterialDivider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class OnboardingPagesTest {
    private fun inflate(layout: Int): ViewGroup {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_LightOnly)
        return LayoutInflater.from(context).inflate(layout, null) as ViewGroup
    }

    // Browser logging can't detect private tabs (aw-android#106), so say so before it is
    // turned on, and name the menu entry that stops it.
    @Test
    fun browserDisclosureNamesPrivateTabsAndThePauseEntry() {
        val context = RuntimeEnvironment.getApplication()
        val message = context.getString(R.string.accessibility_disclosure_message)

        assertTrue(message, "private and Incognito tabs" in message)
        assertTrue(message, "\"${context.getString(R.string.pause_live_collection)}\"" in message)
    }

    // The database is in Android backups and in the sync folder (aw-android#512).
    @Test
    fun browserDisclosureNamesCopiesOutsideTheDevice() {
        val message = RuntimeEnvironment.getApplication().getString(R.string.accessibility_disclosure_message)

        assertFalse(message, "only on your device" in message)
        assertTrue(message, "Android backup" in message && "sync" in message)
    }

    // MaterialDivider's own default color needs a Material theme. The onboarding theme is an
    // AppCompat one, where Android falls back to magenta.
    @Test
    fun dividersAreGrey() {
        val colors = inflate(R.layout.fragment_permissions).descendants
            .filterIsInstance<MaterialDivider>().map { it.dividerColor }.toList()

        assertTrue(colors.isNotEmpty())
        for (color in colors) {
            val name = String.format("#%08X", color)
            assertEquals("Divider $name is not grey", Color.red(color), Color.green(color))
            assertEquals("Divider $name is not grey", Color.red(color), Color.blue(color))
        }
    }

    /** Lays a page out and scrolls to both ends of each text and button on it. */
    private fun checkAllReachable(layout: Int, width: Int, height: Int) {
        val page = inflate(layout)
        page.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        page.layout(0, 0, width, height)

        val texts = page.descendants.filterIsInstance<TextView>().toList()
        assertTrue(texts.isNotEmpty())
        for (text in texts) {
            assertTrue("'${text.text}' is not drawn in full", text.height >= text.layout.height && text.layout.height > 0)
            for (edge in listOf(0, text.height - 1)) {
                val line = Rect(0, edge, text.width, edge + 1)
                text.requestRectangleOnScreen(Rect(line), true)
                page.offsetDescendantRectToMyCoords(text, line)
                line.offset(0, -page.scrollY)
                assertTrue("'${text.text}' is cut off: $line", line.top >= 0 && line.bottom <= height)
            }
        }
    }

    @Test
    fun permissionsCanBeReachedInAShortWindow() = checkAllReachable(R.layout.fragment_permissions, 400, 200)

    @Test
    fun welcomeCanBeReadInAShortWindow() = checkAllReachable(R.layout.fragment_welcome, 400, 150)

    @Test
    fun permissionsCanBeReachedWithLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        checkAllReachable(R.layout.fragment_permissions, 360, 560)
    }

    @Test
    fun welcomeCanBeReadWithLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        checkAllReachable(R.layout.fragment_welcome, 320, 300)
    }

    @Test
    fun pagesEndAboveTheButtons() {
        val activity = Robolectric.buildActivity(OnboardingActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val pager = activity.findViewById<View>(R.id.viewPager)
        val next = activity.findViewById<View>(R.id.nextButton)

        assertTrue("Page has no height", pager.height > 0)
        assertTrue("Page ends at ${pager.bottom}, button starts at ${next.top}", pager.bottom <= next.top)
    }
}
