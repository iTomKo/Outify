package cc.tomko.outify.playback

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * Tracks whether any activity of this process is visible, so playback alerts
 * can pick between an in-app dialog and a system notification.
 */
object AppVisibility : Application.ActivityLifecycleCallbacks {
    @Volatile
    private var startedActivities = 0

    val isForeground: Boolean
        get() = startedActivities > 0

    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities++
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
