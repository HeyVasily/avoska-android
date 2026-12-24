package app.avoska

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.avoska.player.PlayerActivity

/**
 * Whether the built-in player is the only screen of the app on the display. It plays files on the phone,
 * so Syncthing does not run for it. While one screen replaces another, or none shows, the last answer
 * stays; [changed] is called on the main thread.
 */
internal class PlayerOnly(private val changed: (Boolean) -> Unit) {
    private val started = mutableMapOf<Any, Boolean>()
    private var only = false

    fun started(screen: Any, isPlayer: Boolean) {
        started[screen] = isPlayer
        follow()
    }

    fun stopped(screen: Any) {
        started -= screen
        follow()
    }

    private fun follow() {
        if (started.isEmpty()) return
        val now = started.values.all { it }
        if (now == only) return
        only = now
        changed(now)
    }

    val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) = started(activity, activity is PlayerActivity)
        override fun onActivityStopped(activity: Activity) = stopped(activity)
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
