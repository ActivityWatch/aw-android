package net.activitywatch.android.watcher

internal const val FIREFOX_STABLE_PACKAGE = "org.mozilla.firefox"

internal val FIREFOX_PACKAGES = setOf(
    FIREFOX_STABLE_PACKAGE,
    "org.mozilla.firefox_beta",
    "org.mozilla.fenix", // Firefox Nightly
)

// Browsers found via PackageManager that WebWatcher has no dedicated extractor for.
internal fun selectDetectedBrowsers(
    resolvedPackages: List<String>,
    builtIn: Set<String>,
    ownPackage: String,
): Set<String> = resolvedPackages.filterTo(LinkedHashSet()) { it !in builtIn && it != ownPackage }
