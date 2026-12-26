package net.activitywatch.android

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import net.activitywatch.android.sync.RemoteUsageWorker

class AWApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before anything reads baseURL or starts the server (aw-android#68).
        ServerPort.initFromProcess()
        // Follow the OS dark/light setting from process start so that:
        // - WebView correctly reports prefers-color-scheme: dark when system is dark
        // - The initial chrome (applyWebUiChrome in MainActivity) matches the system
        // Without this, Theme.AppCompat.Light keeps the Activity in light mode and
        // WebView always sees prefers-color-scheme: light (aw-android#300).
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        // Before any component can construct a RustInterface; see DatastoreStartup.
        DatastoreStartup.start(this)
        RemoteUsageWorker.restoreIfEnabled(this)
    }
}
