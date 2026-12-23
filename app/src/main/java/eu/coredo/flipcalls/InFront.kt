package eu.coredo.flipcalls

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process

/**
 * Whether an app has a screen of its own on display right now, from Android's usage events ("Usage access").
 *
 * Why (Telegram, 2026-12-18 12:57, Android 17): Telegram's Answer goes to its LaunchActivity, which at once starts its
 * call service with the microphone. Android gives a foreground service the microphone only if the app is on top of an
 * awake display, has a visible screen, or has just shown one (ActiveServices.shouldAllowFgsWhileInUsePermissionLocked).
 * Right after the flip opens on a locked phone the lock screen is up on the inner display and the cover is off, so
 * Android takes every display as asleep ("top sleeping"); Telegram's screen, alive but stopped, gets Answer through
 * onNewIntent, the service is refused, Telegram crashes and the call is lost. So on a locked phone the app's own call
 * screen (shown over the lock screen) is opened first, and Answer is pressed only once that screen is in front.
 */
object InFront {
    fun allowed(c: Context): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        // Settings sets the op; a grant by adb (pm grant … PACKAGE_USAGE_STATS) leaves it at default
        return mode == AppOpsManager.MODE_ALLOWED || (mode == AppOpsManager.MODE_DEFAULT &&
            c.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED)
    }

    /**
     * Has [pkg] a resumed screen now, one that came up at [since] (wall clock) or later? false also without usage access.
     * [since]: a screen left in front from before the call is not its call screen — Telegram's chats left on the cover
     * after its last call are the same LaunchActivity as its call screen (review 2026-12-23).
     */
    fun now(c: Context, pkg: String, since: Long = 0L): Boolean {
        val usm = c.getSystemService(UsageStatsManager::class.java) ?: return false
        val t = System.currentTimeMillis()
        val list = ArrayList<Triple<Int, String, Long>>()
        try {
            val ev = usm.queryEvents(t - WINDOW_MS, t + 1_000)
            val e = UsageEvents.Event()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.packageName == pkg) list += Triple(e.eventType, e.className ?: "", e.timeStamp)
            }
        } catch (_: Exception) { return false }
        return resumedSince(list, since)
    }

    /**
     * Events of one app, oldest first (type, activity class): is any of its activities resumed after the last one?
     * Per class, because opening a second screen pauses and stops the first after the second is resumed.
     */
    fun resumed(events: List<Pair<Int, String>>): Boolean = resumedSince(events.map { Triple(it.first, it.second, 0L) }, 0L)

    /** As [resumed], a screen counting only if it was resumed at [since] or later (type, activity class, time). */
    fun resumedSince(events: List<Triple<Int, String, Long>>, since: Long): Boolean {
        val open = HashSet<String>()
        for ((type, cls, t) in events) when (type) {
            UsageEvents.Event.ACTIVITY_RESUMED -> if (t >= since) open += cls
            UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> open -= cls
        }
        return open.isNotEmpty()
    }

    private const val WINDOW_MS = 2 * 60_000L   // a screen in front longer than this only makes us open it again
}
