package net.activitywatch.android

import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import com.google.android.material.divider.MaterialDivider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34], application = android.app.Application::class)
class PermissionsScreenTest {
    private fun inflate(): ViewGroup {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_LightOnly)
        return LayoutInflater.from(context).inflate(R.layout.fragment_permissions, null) as ViewGroup
    }

    private fun dividers(group: ViewGroup): List<MaterialDivider> = group.children.toList().flatMap {
        when (it) {
            is MaterialDivider -> listOf(it)
            is ViewGroup -> dividers(it)
            else -> emptyList()
        }
    }

    // MaterialDivider's own default color needs a Material theme. The onboarding theme is an
    // AppCompat one, where Android falls back to magenta.
    @Test
    fun dividersAreGrey() {
        val colors = dividers(inflate()).map { it.dividerColor }

        assertTrue(colors.isNotEmpty())
        for (color in colors) {
            val name = String.format("#%08X", color)
            assertEquals("Divider $name is not grey", Color.red(color), Color.green(color))
            assertEquals("Divider $name is not grey", Color.red(color), Color.blue(color))
        }
    }

    @Test
    fun everyGrantButtonCanBeReachedInAShortWindow() {
        val screen = inflate()
        val width = 400
        val height = 200
        screen.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        screen.layout(0, 0, width, height)

        for (id in listOf(
            R.id.btnGrantUsagePermission,
            R.id.btnGrantAccessibilityPermission,
            R.id.btnGrantExactAlarmPermission,
            R.id.btnGrantNotificationPermission,
        )) {
            val button = screen.findViewById<View>(id)
            val name = screen.resources.getResourceEntryName(id)
            button.requestRectangleOnScreen(Rect(0, 0, button.width, button.height), true)

            val visible = Rect(0, 0, button.width, button.height)
            screen.offsetDescendantRectToMyCoords(button, visible)
            visible.offset(0, -screen.scrollY)
            assertTrue("$name has no size", button.height > 0)
            assertTrue("$name is cut off: $visible", visible.top >= 0 && visible.bottom <= height)
        }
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
