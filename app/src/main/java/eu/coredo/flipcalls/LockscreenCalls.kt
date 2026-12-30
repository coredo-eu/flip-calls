package eu.coredo.flipcalls

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
 * Closed but UNLOCKED (a touch of the side fingerprint sensor, 12-18 10:45): lock-screen visibility means nothing then,
 * the banner came up over our screen although the channel was hidden before the call (10:47). So while closed and
 * unlocked the channels are also taken down to DEFAULT importance, which never pops up ([quiet]); locked again or
 * opened, they get their own importance back. Not while locked: Telegram replaces a channel below HIGH at every call.
 *
 * WhatsApp deletes its call channel and makes it again at the next call (12-18 10:54); Android then brings back the old
 * settings, ours included. So the record of a deleted channel is kept, and it gets its own settings back on return.
 *
 * Only while the flip is closed: opening gives the lock screen back to the apps (on the open phone Flip Calls shows
 * nothing of its own, 12-17). Per flip a few binder calls; logged to logcat only, not to the user's journal.
 */
object LockscreenCalls {
    private const val KEY = "hidden_call_channels"
    private const val ON = "hiding_call_channels"
    private const val KEY_QUIET = "quiet_call_channels"   // pkg/channel/importance before
    private const val KEY_LOUD = "loud_call_channels"     // pkg/channel Android does not let us quiet
    private val INCOMING = Regex("(?i)incoming_call|calls_v\\d|voip_notification")
    private val NEVER = Regex("(?i)emergency|missed|ongoing|status")

    /** A real app's incoming-call channel, by its id. */
    fun isIncomingCallChannel(id: String) = INCOMING.containsMatchIn(id) && !NEVER.containsMatchIn(id)

    /** As [isIncomingCallChannel], for a channel of [pkg]: also the test messenger's own ([PlainTest]). */
    fun isCallChannel(pkg: String, id: String) = isIncomingCallChannel(id) || PlainTest.callChannel(pkg, id)

    private fun prefs(c: Context) = c.getSharedPreferences("flipcalls", Context.MODE_PRIVATE)
    private fun recorded(c: Context) = prefs(c).getStringSet(KEY, emptySet())!!.toMutableSet()
    private fun quiet(c: Context) = prefs(c).getStringSet(KEY_QUIET, emptySet())!!.toSet()

    /**
     * Whether this channel pops up while closed and unlocked whatever we do: no call channel to us (never touched), or one
     * whose importance Android kept when we lowered it — the default dialer's (PreferencesHelper: importance locked by a
     * critical device function, the change dropped without an error; 12-23 16:02).
     */
    fun keptLoud(c: Context, pkg: String, channelId: String?): Boolean =
        channelId == null || !isCallChannel(pkg, channelId) ||
            "$pkg/$channelId" in prefs(c).getStringSet(KEY_LOUD, emptySet())!!

    /** Whether incoming-call channels are being kept off the lock screen now (the flip is closed). */
    fun hiding(c: Context) = prefs(c).getBoolean(ON, false)

    /** Hides every incoming-call channel of these apps (or restores them all when [on] is false). */
    fun sync(l: NotificationListenerService, pkgs: Collection<String>, on: Boolean) {
        prefs(l).edit().putBoolean(ON, on).apply()
        if (!on) { giving = true; givingWarned = false; try { loud(l); restore(l) } finally { giving = false }; return }
        restore(l) { !isCallChannel(it.substringBefore('/'), it.substringAfter('/')) }   // recorded by mistake earlier
        // Closed while unlocked: their pop-ups off at once too, as [onKeyguard] does. Not first at the ring ([learn]):
        // by then the app's pop-up is up beside our card (12-24 11:31:14, unlocked at 11:31:06, two call screens).
        val quiet = unlocked(l)
        for (pkg in pkgs) for (ch in channels(l, pkg) ?: continue) if (isCallChannel(pkg, ch.id)) hide(l, pkg, ch, quiet)
        if (!quiet) loud(l)
    }

    private fun unlocked(c: Context) = c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    /** The closed phone was unlocked or locked: pop-ups of the call channels off, or back (see [LockscreenCalls]). */
    fun onKeyguard(l: NotificationListenerService, pkgs: Collection<String>) {
        if (!hiding(l)) return
        if (!unlocked(l)) { loud(l); return }
        for (pkg in pkgs) for (ch in channels(l, pkg) ?: continue) if (isCallChannel(pkg, ch.id)) hide(l, pkg, ch, true)
    }

    /**
     * A call rang on [channelId]. Only call-named channels: 15:31 WhatsApp's repost of an answered call came on
     * "silent_notifications_3" — a channel for other notifications too — and that got hidden.
     */
    fun learn(l: NotificationListenerService, pkg: String, channelId: String?) {
        if (!hiding(l) || channelId == null || !isCallChannel(pkg, channelId) || ("$pkg/$channelId" in recorded(l) && !unlocked(l))) return
        channels(l, pkg)?.firstOrNull { it.id == channelId }?.let { hide(l, pkg, it, unlocked(l)) }
    }

    /** A channel of a watched app was [added] (or came back after being deleted) or changed. */
    fun onChannel(l: NotificationListenerService, pkg: String, id: String, added: Boolean) {
        if (!isCallChannel(pkg, id)) return
        val ch = channels(l, pkg)?.firstOrNull { it.id == id } ?: return   // as it is now, not as the event saw it
        // Back already hidden: our doing before it was deleted (up to 0.12 the record was dropped then).
        if (added && ch.lockscreenVisibility == Notification.VISIBILITY_SECRET) record(l, KEY, "$pkg/$id")
        if (!hiding(l)) {
            if ("$pkg/$id" in recorded(l) || quiet(l).any { it.startsWith("$pkg/$id/") }) { loud(l); restore(l) }
            return
        }
        val unlocked = unlocked(l)
        hide(l, pkg, ch, unlocked)
        if (!unlocked) loud(l)
    }

    private fun hide(l: NotificationListenerService, pkg: String, ch: NotificationChannel, quiet: Boolean) {
        val secret = ch.lockscreenVisibility != Notification.VISIBILITY_SECRET   // else already so (by the user): not ours to undo
        val was = ch.importance
        val lower = quiet && was > NotificationManager.IMPORTANCE_DEFAULT
        if (!secret && !lower) return
        try {
            if (secret) ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
            if (lower) ch.importance = NotificationManager.IMPORTANCE_DEFAULT
            l.updateNotificationChannel(pkg, Process.myUserHandle(), ch)
            if (secret) record(l, KEY, "$pkg/${ch.id}")
            // Lowered for real? Android drops the change for the default dialer without a word: read it back.
            val kept = lower && (channels(l, pkg)?.firstOrNull { it.id == ch.id }?.importance ?: 0) > NotificationManager.IMPORTANCE_DEFAULT
            if (lower && !kept) record(l, KEY_QUIET, "$pkg/${ch.id}/$was")
            if (kept) record(l, KEY_LOUD, "$pkg/${ch.id}")
            android.util.Log.i("FlipCalls", "lock screen: ${if (secret) "hid" else if (kept) "could not silence" else "silenced"} ${ch.id} of ${pkg.substringAfterLast('.')}" +
                if (secret && lower) (if (kept) " (its pop-up Android keeps)" else " (and no pop-up)") else "")
        } catch (e: Exception) { failed(l, e) }
    }

    /** The records whose channel exists now; [path] gives "pkg/channel" of a record. */
    private fun present(l: NotificationListenerService, rec: Collection<String>, path: (String) -> String) =
        rec.groupBy { it.substringBefore('/') }.flatMap { (pkg, rs) ->
            val all = channels(l, pkg).orEmpty()
            rs.mapNotNull { r -> all.firstOrNull { it.id == path(r).substringAfter('/') }?.let { Triple(r, pkg, it) } }
        }

    /** The channels pop up again as before. */
    private fun loud(l: NotificationListenerService) {
        val rec = quiet(l)
        if (rec.isEmpty()) return
        val done = mutableSetOf<String>()
        present(l, rec) { it.substringBeforeLast('/') }.forEach { (r, pkg, ch) ->
            val was = r.substringAfterLast('/').toIntOrNull()
            // Changed by the user meanwhile: nothing to give back.
            if (was == null || ch.importance != NotificationManager.IMPORTANCE_DEFAULT) { done += r; return@forEach }
            try {
                ch.importance = was
                l.updateNotificationChannel(pkg, Process.myUserHandle(), ch)
                done += r
            } catch (e: Exception) { failed(l, e) }
        }
        prefs(l).edit().putStringSet(KEY_QUIET, quiet(l) - done).apply()
        if (done.isNotEmpty()) android.util.Log.i("FlipCalls", "lock screen: pop-ups back for ${done.joinToString { it.substringBeforeLast('/').substringAfter('/') }}")
    }

    fun restore(l: NotificationListenerService, which: (String) -> Boolean = { true }) {
        val rec = recorded(l).filter(which)
        if (rec.isEmpty()) return
        // Only what was really given back is forgotten: a channel left hidden without a record would look like the
        // user's own choice to [hide] and stay hidden for good.
        val done = mutableSetOf<String>()
        present(l, rec) { it }.forEach { (r, pkg, ch) ->
            try {
                ch.lockscreenVisibility = NotificationListenerService.Ranking.VISIBILITY_NO_OVERRIDE
                l.updateNotificationChannel(pkg, Process.myUserHandle(), ch)
                done += r
            } catch (e: Exception) { failed(l, e) }
        }
        if (done.isEmpty()) return
        prefs(l).edit().putStringSet(KEY, recorded(l) - done).apply()
        android.util.Log.i("FlipCalls", "lock screen: restored ${done.joinToString { it.substringAfter('/') }}")
    }

    private fun record(c: Context, key: String, what: String) {
        val rec = prefs(c).getStringSet(key, emptySet())!!.toMutableSet()
        if (rec.add(what)) prefs(c).edit().putStringSet(key, rec).apply()
    }

    private fun channels(l: NotificationListenerService, pkg: String): List<NotificationChannel>? =
        try { l.getNotificationChannels(pkg, Process.myUserHandle()) } catch (e: Exception) { failed(l, e); null }

    private var warned = false
    private var giving = false   // in sync(off): giving the calls back, not hiding them
    private var givingWarned = false   // said once per giving back (review 12-24: once per channel before)
    private fun failed(c: Context, e: Exception) {
        // Giving back fails when Android has taken the listener's access before telling it (12-23 23:49:08, access turned
        // off on the closed phone): the calls stay off the lock screen until Flip Calls is on again (matrix Е4).
        if (giving) { if (!givingWarned) EventLog.add(c, R.string.log_lockscreen_restore_failed, e.javaClass.simpleName); givingWarned = true; return }
        if (warned) return; warned = true
        EventLog.add(c, R.string.log_lockscreen_failed, e.javaClass.simpleName)
    }
}
