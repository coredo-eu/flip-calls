package eu.coredo.flipcalls

import android.app.Notification
import android.app.NotificationChannel
import android.content.Context
import android.os.Process
import android.service.notification.NotificationListenerService

/**
 * Keeps the messengers' INCOMING-CALL channels off the lock screen, so the Motorola cover does not lay the app's
 * redacted call banner ("Verify to read this notification") over our caller screen. Message channels are not touched.
 *
 * Why this way (on-device 2026-12-16): the banner is a sticky heads-up of the app's CallStyle notification. Snoozing it
 * broke calls; heads_up_notifications_enabled=0 is ignored by the cover; hiding lock-screen notifications only works if
 * set before the call arrives. A channel's lock-screen visibility SECRET suppresses exactly that heads-up while locked.
 * A listener may edit other apps' channels only with a companion-device association
 * (adb: cmd companiondevice associate 0 eu.coredo.flipcalls <mac>); without it every call here fails quietly.
 * The edit is "by the user", so the apps keep it; Telegram rotates its channel id (incoming_calls4N) — caught by
 * [onChannel] and by [learn] on every incoming call.
 *
 * Only while the flip is closed: opening gives the lock screen back to the apps (on the open phone Flip Calls shows
 * nothing of its own, 12-17). Per flip a few binder calls; logged to logcat only, not to the user's journal.
 */
object LockscreenCalls {
    private const val KEY = "hidden_call_channels"
    private const val ON = "hiding_call_channels"
    private val INCOMING = Regex("(?i)incoming_call|calls_v\\d|voip_notification|fake_calls")
    private val NEVER = Regex("(?i)emergency|missed|ongoing|status")

    fun isIncomingCallChannel(id: String) = INCOMING.containsMatchIn(id) && !NEVER.containsMatchIn(id)

    private fun prefs(c: Context) = c.getSharedPreferences("flipcalls", Context.MODE_PRIVATE)
    private fun recorded(c: Context) = prefs(c).getStringSet(KEY, emptySet())!!.toMutableSet()

    /** Whether incoming-call channels are being kept off the lock screen now (the flip is closed). */
    fun hiding(c: Context) = prefs(c).getBoolean(ON, false)

    /** Hides every incoming-call channel of these apps (or restores them all when [on] is false). */
    fun sync(l: NotificationListenerService, pkgs: Collection<String>, on: Boolean) {
        prefs(l).edit().putBoolean(ON, on).apply()
        if (!on) { restore(l); return }
        restore(l) { !isIncomingCallChannel(it.substringAfter('/')) }   // recorded by mistake earlier
        for (pkg in pkgs) for (ch in channels(l, pkg) ?: continue) if (isIncomingCallChannel(ch.id)) hide(l, pkg, ch)
    }

    /**
     * A call rang on [channelId]. Only call-named channels: 15:31 WhatsApp's repost of an answered call came on
     * "silent_notifications_3" — a channel for other notifications too — and that got hidden.
     */
    fun learn(l: NotificationListenerService, pkg: String, channelId: String?) {
        if (!hiding(l) || channelId == null || !isIncomingCallChannel(channelId) || "$pkg/$channelId" in recorded(l)) return
        channels(l, pkg)?.firstOrNull { it.id == channelId }?.let { hide(l, pkg, it) }
    }

    /** A channel of a watched app was added or changed. */
    fun onChannel(l: NotificationListenerService, pkg: String, ch: NotificationChannel) {
        if (isIncomingCallChannel(ch.id)) hide(l, pkg, ch)
    }

    private fun hide(l: NotificationListenerService, pkg: String, ch: NotificationChannel) {
        if (ch.lockscreenVisibility == Notification.VISIBILITY_SECRET) return   // already so (by the user): not ours to undo
        try {
            ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
            l.updateNotificationChannel(pkg, Process.myUserHandle(), ch)
            record(l, pkg, ch.id)
            android.util.Log.i("FlipCalls", "lock screen: hid ${ch.id} of ${pkg.substringAfterLast('.')}")
        } catch (e: Exception) { failed(l, e) }
    }

    fun restore(l: NotificationListenerService, which: (String) -> Boolean = { true }) {
        val rec = recorded(l).filter(which)
        if (rec.isEmpty()) return
        for (r in rec) {
            val pkg = r.substringBefore('/'); val id = r.substringAfter('/')
            val ch = channels(l, pkg)?.firstOrNull { it.id == id } ?: continue
            try {
                ch.lockscreenVisibility = NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE
                l.updateNotificationChannel(pkg, Process.myUserHandle(), ch)
            } catch (e: Exception) { failed(l, e) }
        }
        prefs(l).edit().putStringSet(KEY, recorded(l) - rec.toSet()).apply()
        android.util.Log.i("FlipCalls", "lock screen: restored ${rec.joinToString { it.substringAfter('/') }}")
    }

    private fun record(c: Context, pkg: String, id: String) {
        val rec = recorded(c); if (rec.add("$pkg/$id")) prefs(c).edit().putStringSet(KEY, rec).apply()
    }

    private fun channels(l: NotificationListenerService, pkg: String): List<NotificationChannel>? =
        try { l.getNotificationChannels(pkg, Process.myUserHandle()) } catch (e: Exception) { failed(l, e); null }

    private var warned = false
    private fun failed(c: Context, e: Exception) {
        if (warned) return; warned = true
        EventLog.add(c, R.string.log_lockscreen_failed, e.javaClass.simpleName)
    }
}
