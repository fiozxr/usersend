package dev.fiozxr.usersend

import android.app.Activity
import android.app.Application
import android.os.Bundle
import dev.fiozxr.usersend.server.IncomingTransfers
import dev.fiozxr.usersend.server.TransferStore
import dev.fiozxr.usersend.service.ShareService

class UsersendApplication : Application() {
    val store: TransferStore by lazy { TransferStore(this) }
    val settings: SettingsStore by lazy { SettingsStore(this) }
    val history: HistoryStore by lazy { HistoryStore(this) }
    val incoming: IncomingTransfers by lazy { IncomingTransfers() }

    override fun onCreate() {
        super.onCreate()
        // The embedded server starts automatically whenever the app is opened
        // (and again after the user stopped it and later returns to the app).
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                onAppForeground(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Starts the sharing service when the main screen becomes visible. */
    internal fun onAppForeground(activity: Activity) {
        if (activity is MainActivity && !ServerRuntime.state.value.running) {
            ShareService.start(this)
        }
    }
}
