package net.activitywatch.android.utils

import android.app.usage.UsageEvents
import java.lang.reflect.Method

private const val WEBAPK_PACKAGE_PREFIX = "org.chromium.webapk."
private const val CHROMIUM_WEBAPP_CLASS_PREFIX = "org.chromium.chrome.browser.webapps."

// @SystemApi since API 29, so not in the SDK stubs, but callable by normal apps. Resolves to
// null where it's missing, in which case web app usage stays attributed to the browser.
private val taskRootPackageGetter: Method? by lazy {
    try {
        UsageEvents.Event::class.java.getMethod("getTaskRootPackageName")
    } catch (e: ReflectiveOperationException) {
        null
    }
}

private fun taskRootPackage(event: UsageEvents.Event): String? = try {
    taskRootPackageGetter?.invoke(event) as? String
} catch (e: ReflectiveOperationException) {
    null
}

/**
 * The package an event's usage belongs to.
 *
 * An installed web app (WebAPK) runs in a browser activity on top of its own splash activity,
 * so the event names the browser and only the task root names the web app.
 */
internal fun attributedPackage(event: UsageEvents.Event): String =
    attributedPackage(event.packageName ?: "", event.className ?: "") { taskRootPackage(event) }

// Only the browser's web app activities are reattributed: a custom tab or any other activity
// that happens to run in the same task keeps its own package.
internal fun attributedPackage(
    packageName: String,
    className: String,
    taskRootPackage: () -> String?,
): String {
    if (!className.startsWith(CHROMIUM_WEBAPP_CLASS_PREFIX)) return packageName
    return taskRootPackage()?.takeIf { it.startsWith(WEBAPK_PACKAGE_PREFIX) } ?: packageName
}
