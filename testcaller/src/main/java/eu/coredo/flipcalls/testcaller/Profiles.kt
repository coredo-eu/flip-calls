package eu.coredo.flipcalls.testcaller

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.view.Display

/*
 * Calls that imitate one real app each (ring --es profile …; the commands and extras are listed in Caller.kt).
 * Where the facts come from: the research of 2026-12-29 on the real apps. Telegram and Signal were read in their
 * sources; WhatsApp is web reports and the owner's phone; Viber is barely known. Every choice not backed by any of
 * these is marked "unverified".
 * Tags, as in that research (its doc 2): [V] read in the app's sources, [D] documented, [R] reported, not checked,
 * [R-own] seen on the owner's phone.
 *
 * Where a real app is stricter than a test would like, so is its imitation:
 *  - Telegram and Signal take an Answer only from their own call screen, resumed, in front, on a lit display
 *    (ProfileCallActivity);
 *  - a refused foreground service is said (event=fgs_refused) and fails their call (ProfileCall.fgsRefused);
 *  - call audio starts when the media connects, not at Answer (ProfileCall.connected);
 *  - Signal with Core-Telecom (telecom=true, SignalTelecom) and its last "Stopping…" notification;
 *  - Telegram rings without a service and, closed, without its call screen, so Android can freeze it
 *    (ProfileCall.startRinging).
 * Never vibrates: every channel here has vibration and sound off, and the ringtone is a plain tone played by the app.
 */

/** [pkg] goes on every notification ([AS]), so that Flip Calls can treat it as that app's. */
internal enum class Profile(val pkg: String, val ringId: Int, val callId: Int) {
    TELEGRAM("org.telegram.messenger", 203, 201),
    SIGNAL("org.thoughtcrime.securesms", 71, 70),
    WHATSAPP("com.whatsapp", 23, 23),
    VIBER("com.viber.voip", 500, 500);   // ids unverified

    val id = name.lowercase(java.util.Locale.ROOT)

    /** Answer is taken only from the app's own call screen in front (see [ProfileCallActivity]). */
    val answersInFront get() = this == TELEGRAM || this == SIGNAL
}

/**
 * How an Answer came: from the app's call screen, from a broadcast button, by adb's "answered" (the user answering inside
 * the app, injected: no screen is asked for), or through Telecom (car, headset).
 */
internal enum class Via { SCREEN, BUTTON, ELSEWHERE, TELECOM }

/** The one call of a profile: ringing → connecting (answered, no media yet) → active (media: call audio). */
internal object ProfileCall {
    private enum class Phase { IDLE, RINGING, CONNECTING, ACTIVE }

    const val AS = "eu.coredo.flipcalls.as"
    private const val MISSED_ID = 4         // WhatsApp's missed call
    private const val MISSED_MSG_ID = 9     // Telegram's "Missed Call" message and Signal's missed call (ids unverified)
    private const val TG_PREFIX = "incoming_calls4"
    private const val TG_ONGOING = "Other3"
    private const val SIGNAL_RING = "calls_v4"
    private const val SIGNAL_STATUS = "call_status"
    private const val WA_RING = "voip_notification_3"       // the number is per install; 3 is arbitrary
    private const val WA_SILENT = "silent_notifications_3"
    private const val WA_MISSED = "missed_calls_3"          // unverified
    private const val WA_GROUP = "call_notification_group"
    private const val VIBER_RING = "viber_incoming_calls"   // unverified
    private const val VIBER_ONGOING = "viber_ongoing_calls" // unverified
    private const val TG_END_MS = 700L      // Telegram plays its end sound, then the notification goes
    private const val TG_REPOST_MS = 300L   // Telegram's placeholder is replaced by the call in progress
    private const val RING_WAKE_MS = 60_000L
    private const val CONNECT_MS = 1500L    // Answer to media; unverified: doc 2 gives no time
    private const val STOPPING_MS = 500L    // how long "Stopping Signal call service" stays; unverified
    private const val ADD_CALL_MS = 5_000L  // Telecom's own limit for its callbacks [D]
    private const val OWN_FSI_MS = 1_500L   // Android launches a full-screen intent within this of the post (12-29: ~0.2 s)

    private var profile: Profile? = null
    private var phase = Phase.IDLE
    private var name = "Test Caller"
    private var who = "flipcheck:bench"
    private var video = false
    private var avatar = false
    private var speaker = false
    private var failLeft = 0
    private var wake = true          // Signal: light the display at the ring
    private var telecom = false      // Signal: a Core-Telecom call, and the notification shape that goes with it
    private var stopping = true      // Signal: "Stopping Signal call service" at the end
    private var ringScreen = true    // the full-screen intent's call screen comes up on a display that is not the inner one
    private var otherAccount = false // WhatsApp: the call is for the account that is not the active one
    private var connectMs = CONNECT_MS
    private var posted = false       // the ringing notification is out (Signal with Telecom: only once Telecom has the call)
    private var postedAt = 0L        // when it went out last (elapsed)
    private var via = Via.SCREEN     // how this call was answered
    private var sound = false        // the call audio is on
    private var tgChannel = TG_PREFIX + "0"
    private val later = Handler(Looper.getMainLooper())

    val active get() = phase != Phase.IDLE

    fun event(what: String, more: String = "") {
        Caller.log("profile=${profile?.id ?: "none"} event=$what" + if (more.isEmpty()) "" else " $more")
    }

    /** The bench's button lines of the plain calls, so that the same patterns match a profile's call. */
    private fun legacy(what: String) = Caller.log(if (phase == Phase.CONNECTING || phase == Phase.ACTIVE) "$what (in call)" else what)

    // ---- commands ---------------------------------------------------------------------------------------------

    fun ring(c: Context, id: String, x: Bundle) {
        val p = Profile.entries.firstOrNull { it.id == id }
        if (p == null) { Caller.log("profile=$id event=unknown_profile"); return }
        // Telegram has no call waiting: a second call is declined as busy, the first one goes on.
        if (p == Profile.TELEGRAM && profile == p && active) { event("second_call_busy"); return }
        Caller.clear(c.applicationContext)
        reset(c)
        profile = p
        name = x.getString("name") ?: "Test Caller"
        who = "flipcheck:" + (x.getString("who") ?: "bench")
        video = x.getBoolean("video", false)
        avatar = x.getBoolean("avatar", false) || p == Profile.TELEGRAM   // Telegram always gives its caller a picture
        speaker = x.getBoolean("speaker", false)
        failLeft = x.getInt("fail", 0)
        wake = x.getBoolean("wake", true)
        telecom = p == Profile.SIGNAL && x.getBoolean("telecom", false)
        stopping = x.getBoolean("stopping", true)
        ringScreen = p != Profile.TELEGRAM || x.getBoolean("ringscreen", false)
        otherAccount = p == Profile.WHATSAPP && x.getBoolean("otheraccount", false)
        connectMs = x.getLong("connect_ms", CONNECT_MS)
        posted = false

        // Signal's message-request rule: a caller you never shared your profile with does not ring at all.
        if (p == Profile.SIGNAL && x.getBoolean("request", false)) {
            event("ring", "request=true")
            missed(c)
            event("request_blocked", "ring=none")
            return
        }
        channels(c)
        phase = Phase.RINGING
        val app = c.applicationContext
        val endAfter = x.getInt("endafter", 0)
        if (endAfter > 0) later.postDelayed({ if (active) callerEnded(app, "ended by the app itself") }, endAfter * 1000L)
        if (telecom) addToTelecom(app) else startRinging(app)
    }

    /**
     * Telegram [V]: a plain notify() (203), no foreground service and no Telecom: while it rings, the process has nothing
     * that keeps it from Android's cached-app freezer — only [Awake], bound by Flip Calls, does. (endafter shows it: a
     * frozen app does not end its own call.)
     * Its full-screen intent's call screen would keep it alive all the same. On the closed razr the real one never comes
     * up by itself [R-own: Flip Calls' KeepAwake, not doc 2], so here the screen Android launches goes at once unless
     * ringscreen=true. Flip Calls sends the same intent later, before it presses Answer, and that screen stays: the two
     * are told apart only by time ([OWN_FSI_MS], unverified).
     */
    private fun startRinging(c: Context) {
        val p = profile ?: return
        postRinging(c)
        posted = true
        ringtone(c)
        if (p == Profile.SIGNAL) lightUp(c)
        event("ring", "id=${ringId()} channel=${ringChannel()} video=$video fail=$failLeft" + when {
            p == Profile.SIGNAL -> " wake=$wake telecom=$telecom connect_ms=$connectMs stopping=$stopping"
            p == Profile.TELEGRAM -> " ringscreen=$ringScreen connect_ms=$connectMs"
            otherAccount -> " otheraccount=true connect_ms=$connectMs"
            else -> " connect_ms=$connectMs"
        })
    }

    /**
     * Signal with Core-Telecom [V]: the ring starts only once Telecom has the call; the notification follows within 5 s
     * [D]. Refused (or silent for 5 s), it rings as without Telecom — what Signal does with that very call is unverified.
     */
    private fun addToTelecom(c: Context) {
        val without = { why: String ->
            event("telecom_add_failed", "error=$why")
            telecom = false
            if (phase == Phase.RINGING && !posted) startRinging(c)
        }
        val timeout = Runnable { SignalTelecom.disconnect(DisconnectCause.LOCAL); without("timeout") }
        later.postDelayed(timeout, ADD_CALL_MS)
        SignalTelecom.add(c, name, video, added = {
            later.removeCallbacks(timeout)
            event("telecom_added")
            if (phase == Phase.RINGING) startRinging(c)
        }, failed = { why -> later.removeCallbacks(timeout); without(why) })
    }

    /** The ringing call takes its Answer from its own call screen only, and only in front. */
    fun needsScreen() = phase == Phase.RINGING && !otherAccount && profile?.answersInFront == true

    /** Answer (see [Via]). True: the app takes the call. */
    fun answer(c: Context, how: String, via: Via): Boolean {
        val p = profile
        if (p == null || phase != Phase.RINGING) { event("answer_ignored", "how=\"$how\" state=${phase.name.lowercase()}"); return false }
        if (otherAccount) { event("answer_ignored", "how=\"$how\" state=other_account"); return false }
        if (p.answersInFront) {
            // A button that is only a broadcast reaches no screen of theirs: neither app can take the call from it.
            if (via == Via.BUTTON) { answerFailed("no_screen"); return false }
            // Both ask for the microphone before they accept [V]: without it the call is not taken.
            if (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                answerFailed("mic_permission"); return false
            }
        }
        if (failLeft > 0) { failLeft--; Caller.log("ANSWER ignored ($how)"); event("answer_ignored", "how=\"$how\" state=fail"); return false }
        this.via = via
        phase = Phase.CONNECTING
        if (telecom && via != Via.TELECOM) SignalTelecom.answer(video)
        val app = c.applicationContext
        when (p) {
            Profile.TELEGRAM -> telegramInCall(app, how)
            // Signal posts nothing at the answer [V]: Answer and Decline stay until the media connects.
            Profile.SIGNAL -> accepted(app, how)
            Profile.WHATSAPP, Profile.VIBER -> { accepted(app, how); inCall(app) }
        }
        return true
    }

    /** The call is taken: the tone stops; the media, and with it the call audio, comes connect_ms later. */
    private fun accepted(c: Context, how: String) {
        Caller.log("ANSWER ($how)")
        event("answer", "how=\"$how\"")
        quiet("answer")
        event("connecting", "connect_ms=$connectMs")
        later.postDelayed({ connected(c) }, connectMs)
    }

    /** An Answer that did not take; the call goes on ringing (unless [fgsRefused] ends it). */
    fun answerFailed(why: String) {
        if (active) event("answer_failed", "reason=$why")
    }

    /** Answered through Telecom: no screen is needed [V]; on an unlocked phone Signal then opens it [V]. */
    fun telecomAnswer(c: Context): Boolean {
        if (!answer(c, "telecom", Via.TELECOM)) return false
        if (!c.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            try {
                c.startActivity(Intent(c, ProfileCallActivity::class.java).setAction("show").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { event("call_screen_refused", "error=${e.javaClass.simpleName}") }
        return true
    }

    /** Ended through Telecom (car, headset): ringing, it is declined; else hung up. */
    fun telecomDisconnect(c: Context) = if (phase == Phase.RINGING) decline(c) else hangUp(c)

    fun decline(c: Context) {
        if (!active) { event("decline_ignored", "state=idle"); return }
        legacy("DECLINE")
        event("decline")
        finish(c, DisconnectCause.REJECTED)
    }

    fun hangUp(c: Context) {
        if (!active) { event("hangup_ignored", "state=idle"); return }
        legacy("HANGUP")
        event("hangup")
        finish(c, DisconnectCause.LOCAL)
    }

    /** The call screen came up: by the full-screen intent or by a tap on the notification. */
    fun shown(display: Int?) = event("call_screen_shown", "display=$display")

    /** The notification was swiped away (Telegram's HIDE_CALL). What Telegram does next is not imitated. */
    fun deleted() = event("delete_intent", "state=${phase.name.lowercase()}")

    /** The caller gave up, or the app ended the call by itself ([why] as the plain calls log it). */
    fun callerEnded(c: Context, why: String) {
        val rang = phase == Phase.RINGING
        legacy(why)
        event(if (why.startsWith("caller")) "caller_gave_up" else "app_ended", "state=${phase.name.lowercase()}")
        finish(c, if (rang) DisconnectCause.MISSED else DisconnectCause.REMOTE)
        nm(c).cancel(Caller.RING2_ID)
        // Telegram and WhatsApp leave a missed call behind (Signal's and Viber's are not described).
        if (rang && (profile == Profile.TELEGRAM || profile == Profile.WHATSAPP)) missed(c)
    }

    /** "Switch accounts" pressed on WhatsApp's call for the other account: it then rings as usual (unverified). */
    fun switchAccount(c: Context) {
        event("switch_account", "state=${phase.name.lowercase()}")
        if (phase != Phase.RINGING || !otherAccount) return
        otherAccount = false
        post(c, ringId(), incoming(c))
    }

    /** Telegram declines another call as busy while it has one; true: [ring2] is taken care of. */
    fun busy(): Boolean {
        if (!active || profile != Profile.TELEGRAM) return false
        event("second_call_busy")
        return true
    }

    fun rename(c: Context, to: String) {
        name = to
        // Signal keeps its ringing notification while it connects; the others already show the call in progress.
        if (posted && (phase == Phase.RINGING || phase == Phase.CONNECTING && profile == Profile.SIGNAL)) post(c, ringId(), incoming(c))
        event("rename")
        Caller.log("renamed")
    }

    fun blink(c: Context) {
        if (phase != Phase.RINGING) { event("blink_ignored", "state=${phase.name.lowercase()}"); return }
        nm(c).cancel(ringId())
        later.postDelayed({ if (phase == Phase.RINGING) { postRinging(c); event("blink"); Caller.log("blinked") } }, 400)
    }

    /** Puts the profile's package on a notification posted by the plain code while a profile's call is on. */
    fun mark(b: Notification.Builder) { if (active) profile?.let { b.addExtras(asApp(it)) } }

    /** Everything of the last profile call goes at once, before another call (nothing to do if there was none). */
    fun reset(c: Context) {
        val p = profile ?: return
        later.removeCallbacksAndMessages(null)
        quiet("reset")
        if (active) event("dropped", "state=${phase.name.lowercase()}")
        audioOff(c)
        phase = Phase.IDLE
        SignalTelecom.disconnect(DisconnectCause.LOCAL)
        CallService.stop()
        ProfileCallActivity.close()
        for (id in intArrayOf(p.ringId, p.callId, MISSED_ID, MISSED_MSG_ID)) nm(c).cancel(id)
        profile = null
    }

    // ---- states -----------------------------------------------------------------------------------------------

    /**
     * Telegram [V]: the ringing notification goes, its service (started from the call screen) shows "Ongoing Telegram
     * call" without buttons, takes it down and shows it again with "End call" — a plain notification, not a CallStyle.
     * Without the service there is no call: "answer" is logged only once Android has let it start.
     */
    private fun telegramInCall(c: Context, how: String) {
        nm(c).cancel(ringId())
        val final = telegramOngoing(c, buttons = true)
        service(c, telegramOngoing(c, buttons = false), fallback = final, fallbackShown = { accepted(c, how) }) {
            accepted(c, how)
            event("placeholder_posted", "id=201 channel=$TG_ONGOING")
            later.postDelayed({
                if (phase != Phase.CONNECTING && phase != Phase.ACTIVE) return@postDelayed
                service(c, final, repost = true, fallback = final) { event("ongoing_posted", "id=201 channel=$TG_ONGOING style=plain") }
            }, TG_REPOST_MS)
        }
    }

    /**
     * The media connected: the call audio starts now, as in the real apps — not at Answer, so that the app may become the
     * audio mode's owner after whatever was asked for the audio at the answer (Signal [V]: connects, then posts the call;
     * when exactly each sets MODE_IN_COMMUNICATION is unverified). Signal's ringing notification goes only now [V]; with
     * Telecom the call takes its place under the same id and channel [V].
     */
    private fun connected(c: Context) {
        if (phase != Phase.CONNECTING) return
        phase = Phase.ACTIVE
        event("connected", "connect_ms=$connectMs")
        if (profile != Profile.SIGNAL) { audioOn(c); return }
        if (ringId() != Profile.SIGNAL.callId) nm(c).cancel(ringId())
        inCall(c) { audioOn(c) }
    }

    private fun audioOn(c: Context) {
        if (sound || phase != Phase.ACTIVE) return
        sound = true
        Caller.audio(c.applicationContext, true)
        if (speaker) if (telecom) SignalTelecom.speaker() else Caller.toSpeaker(c)
        event("audio_on")
    }

    private fun audioOff(c: Context) {
        if (!sound) return
        sound = false
        if (speaker) Caller.offSpeaker(c)
        Caller.audio(c.applicationContext, false)
        event("audio_off")
    }

    /** The CallStyle call in progress, from the app's foreground service (WhatsApp: the same key, a silent channel). */
    private fun inCall(c: Context, up: () -> Unit = {}) {
        val p = profile ?: return
        // Without the service Android takes a CallStyle only with a full-screen intent.
        service(c, ongoing(c, fullScreen = false), fallback = ongoing(c, fullScreen = true), fallbackShown = up) {
            event("ongoing_posted", "id=${p.callId} channel=${callChannel()} style=callstyle")
            up()
        }
    }

    /**
     * The call's foreground service: phoneCall and microphone, never less without saying so. [fallback] is what is posted
     * where the call goes on without the service, [fallbackShown] what then follows.
     */
    private fun service(c: Context, n: Notification, repost: Boolean = false, fallback: Notification,
                        fallbackShown: () -> Unit = {}, shown: () -> Unit) {
        val p = profile ?: return
        CallService.show(c, p.callId, n, repost, mic = true,
            refused = { type, why -> fgsRefused(c, type, why, n, fallback, fallbackShown, shown) }, shown = shown)
    }

    /**
     * Android refused the foreground service (the app not in front, or no microphone permission).
     * Telegram and Signal: the call fails, as the real one does without its microphone service (Telegram: [R-own], it
     * crashed, 12-18; Signal: unverified) — except after "answered", where nothing but the injection put the app behind.
     * There, and for WhatsApp and Viber (unverified, what they do is unknown), the call goes on with what Android does
     * allow, said so: without the microphone a phoneCall service; without that, a plain notification.
     */
    private fun fgsRefused(c: Context, type: String, why: String, n: Notification, fallback: Notification,
                           fallbackShown: () -> Unit, shown: () -> Unit) {
        val p = profile ?: return
        if (!active) return
        if (p.answersInFront && via != Via.ELSEWHERE) {
            event("fgs_refused", "type=$type error=$why")
            answerFailed("fgs")
            finish(c, DisconnectCause.LOCAL)
            return
        }
        val note = if (via == Via.ELSEWHERE) " injected=true" else ""
        val plain = { t: String, w: String ->
            event("fgs_refused", "type=$t error=$w$note fallback=notify")
            if (active) { post(c, p.callId, fallback); fallbackShown() }
        }
        if (type != "microphone") { plain(type, why); return }
        event("fgs_refused", "type=$type error=$why$note fallback=phoneCall")
        CallService.show(c, p.callId, n, repost = false, mic = false, refused = plain, shown = shown)
    }

    private fun finish(c: Context, cause: Int) {
        val p = profile ?: return
        val inProgress = phase == Phase.CONNECTING || phase == Phase.ACTIVE
        val ring = ringId()
        phase = Phase.IDLE
        later.removeCallbacksAndMessages(null)
        quiet("end")
        audioOff(c)
        SignalTelecom.disconnect(cause)   // nothing to do without a Telecom call, or when Telecom itself ended it
        ProfileCallActivity.close()
        val app = c.applicationContext
        val remove = Runnable {
            CallService.stop()
            nm(app).cancel(ring); nm(app).cancel(p.callId)
            event("ended")
        }
        when {
            p == Profile.TELEGRAM && inProgress -> { nm(app).cancel(ring); later.postDelayed(remove, TG_END_MS) }
            // Signal [V, "possibly"; stopping=false leaves it out]: a last notification on 70 before its service goes.
            p == Profile.SIGNAL && stopping -> {
                if (ring != p.callId) nm(app).cancel(ring)
                post(app, p.callId, stoppingNotification(app))
                event("stopping_posted", "id=${p.callId} channel=$SIGNAL_STATUS")
                later.postDelayed(remove, STOPPING_MS)
            }
            else -> remove.run()
        }
    }

    private fun missed(c: Context) {
        val p = profile ?: return
        val app = c.applicationContext
        val (channel, id) = when (p) {
            Profile.WHATSAPP -> WA_MISSED to MISSED_ID
            else -> "${p.id}_messages" to MISSED_MSG_ID   // channel unverified
        }
        channel(app, channel, "Missed calls", NotificationManager.IMPORTANCE_HIGH)
        val b = base(app, channel).setSmallIcon(android.R.drawable.sym_call_missed)
        if (p == Profile.TELEGRAM) {
            val from = Person.Builder().setName(name).build()
            b.setCategory(Notification.CATEGORY_MESSAGE).setStyle(Notification.MessagingStyle(Person.Builder().setName("Me").build())
                .addMessage("Missed Call", System.currentTimeMillis(), from))
        } else b.setContentTitle(name).setContentText("Missed voice call")
        nm(app).notify(id, b.build())
        event("missed_posted", "id=$id channel=$channel")
    }

    // ---- notifications ----------------------------------------------------------------------------------------

    private fun nm(c: Context) = c.getSystemService(NotificationManager::class.java)

    private fun post(c: Context, id: Int, n: Notification) = nm(c).notify(id, n)

    /** The ringing notification put out anew: Android may launch its full-screen intent now. */
    private fun postRinging(c: Context) {
        postedAt = SystemClock.elapsedRealtime()
        post(c, ringId(), incoming(c))
    }

    private fun channel(c: Context, id: String, label: String, importance: Int, bypassDnd: Boolean = false) {
        if (nm(c).getNotificationChannel(id) != null) return
        nm(c).createNotificationChannel(NotificationChannel(id, label, importance).apply {
            setSound(null, null); enableVibration(false)
            if (bypassDnd) setBypassDnd(true)   // Android keeps it only for an app with Do Not Disturb access
        })
    }

    private fun channels(c: Context) {
        val high = NotificationManager.IMPORTANCE_HIGH
        val low = NotificationManager.IMPORTANCE_LOW
        when (profile) {
            Profile.TELEGRAM -> {
                rotate(c)
                channel(c, TG_ONGOING, "Other", NotificationManager.IMPORTANCE_DEFAULT)
            }
            Profile.SIGNAL -> {
                channel(c, SIGNAL_RING, "Signal calls", high)
                channel(c, SIGNAL_STATUS, "Signal call status", low)
            }
            Profile.WHATSAPP -> {
                // WhatsApp deletes its call channel and makes it again at every call (Android brings the old settings
                // back with it).
                try { nm(c).deleteNotificationChannel(WA_RING) } catch (e: SecurityException) { event("channel_delete_refused", "channel=$WA_RING") }
                channel(c, WA_RING, "WhatsApp calls", high)
                channel(c, WA_SILENT, "WhatsApp silent", low)
                event("channel_recreated", "channel=$WA_RING")
            }
            Profile.VIBER -> {
                channel(c, VIBER_RING, "Viber calls", high)
                channel(c, VIBER_ONGOING, "Viber call in progress", low)
            }
            null -> {}
        }
    }

    /**
     * Telegram's rule for incoming_calls4N, looked at at every call: a channel someone took below HIGH or gave a sound
     * is deleted and N + 1 made. (Flip Calls lowers the importance on the closed, unlocked phone.)
     */
    private fun rotate(c: Context) {
        val prefs = c.getSharedPreferences("profiles", Context.MODE_PRIVATE)
        var n = prefs.getInt("telegram_channel", 0)
        nm(c).getNotificationChannel(TG_PREFIX + n)?.let { old ->
            if (old.importance >= NotificationManager.IMPORTANCE_HIGH && old.sound == null) return@let
            nm(c).deleteNotificationChannel(old.id)
            n++
            prefs.edit().putInt("telegram_channel", n).apply()
            event("channel_rotated", "from=${old.id} to=$TG_PREFIX$n importance=${old.importance} sound=${old.sound != null}")
        }
        tgChannel = TG_PREFIX + n
        channel(c, tgChannel, "Incoming Calls", NotificationManager.IMPORTANCE_HIGH, bypassDnd = true)
    }

    private fun ringId() = if (telecom) Profile.SIGNAL.callId else profile!!.ringId
    private fun ringChannel() = when (profile!!) {
        Profile.TELEGRAM -> tgChannel
        Profile.SIGNAL -> SIGNAL_RING
        Profile.WHATSAPP -> WA_RING
        Profile.VIBER -> VIBER_RING
    }
    private fun callChannel() = when (profile!!) {
        Profile.TELEGRAM -> TG_ONGOING
        Profile.SIGNAL -> if (telecom) SIGNAL_RING else SIGNAL_STATUS
        Profile.WHATSAPP -> WA_SILENT
        Profile.VIBER -> VIBER_ONGOING
    }

    private fun asApp(p: Profile) = Bundle().apply { putString(AS, p.pkg) }

    private fun base(c: Context, channel: String) = Notification.Builder(c, channel)
        .setSmallIcon(android.R.drawable.sym_action_call)
        .addExtras(Caller.people(who)).addExtras(asApp(profile!!))

    private fun person() = Person.Builder().setName(name).setImportant(true)
        .apply { if (avatar) setIcon(Icon.createWithAdaptiveBitmap(Caller.face())) }.build()

    private fun act(c: Context, a: String, req: Int) = PendingIntent.getBroadcast(c, req,
        Intent(c, Act::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun screen(c: Context, a: String, req: Int) = PendingIntent.getActivity(c, req,
        Intent(c, ProfileCallActivity::class.java).setAction(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun incoming(c: Context): Notification {
        val p = profile!!
        val b = base(c, ringChannel()).setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(screen(c, "fsi", 101), true)
            .setContentIntent(screen(c, "show", 102))
        if (otherAccount) return b.setOngoing(true)
            // WhatsApp, another account: not a CallStyle and no Answer. Shape and both intent kinds unverified.
            .setGroup(WA_GROUP).setGroupSummary(true)
            .setContentTitle("[+1 555-555-0101]").setContentText("Voice call from $name")
            .addAction(Notification.Action.Builder(null, "Ignore", act(c, "p_decline", 104)).build())
            .addAction(Notification.Action.Builder(null, "Switch accounts", screen(c, "switch", 107)).build())
            .build()
        // Answer opens the app's screen: verified for Telegram (its notification 203) and Signal; unverified for
        // WhatsApp and Viber. Decline is a broadcast: verified for Telegram and Signal, unverified for the others.
        val answer = screen(c, "answer", 103)
        val decline = act(c, "p_decline", 104)
        b.setStyle(Notification.CallStyle.forIncomingCall(person(), decline, answer).setIsVideo(video))
        when (p) {
            // Not ongoing and no foreground service: a plain notify() that can be swiped away.
            Profile.TELEGRAM -> b.setContentTitle("Telegram Call").setContentText("Incoming call")
                .setDeleteIntent(act(c, "p_delete", 106))
            Profile.SIGNAL -> b.setContentTitle(name).setContentText("Incoming Signal call").setOngoing(true)
            Profile.WHATSAPP -> b.setContentTitle(name).setContentText("Incoming voice call").setOngoing(true)
                .setGroup(WA_GROUP).setGroupSummary(true)
            Profile.VIBER -> b.setContentTitle(name).setContentText("Incoming Viber call").setOngoing(true)
        }
        return b.build()
    }

    /** Telegram's call in progress: title, the name, its photo, one button "End call"; no category, no chronometer. */
    private fun telegramOngoing(c: Context, buttons: Boolean): Notification = base(c, TG_ONGOING)
        .setContentTitle("Ongoing Telegram call").setContentText(name)
        .setLargeIcon(Caller.face())
        .setContentIntent(screen(c, "show", 102))
        .setOngoing(true)
        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        .apply { if (buttons) addAction(Notification.Action.Builder(null, "End call", act(c, "p_hangup", 105)).build()) }
        .build()

    /** A CallStyle call in progress (Signal; WhatsApp and Viber unverified). */
    private fun ongoing(c: Context, fullScreen: Boolean): Notification = base(c, callChannel())
        .setCategory(Notification.CATEGORY_CALL)
        .setContentTitle(name)
        .setContentIntent(screen(c, "show", 102))
        .setOngoing(true)
        // Signal's call in progress is silent even on calls_v4 (Telecom): it replaces the ringing one without a new alert.
        .setOnlyAlertOnce(profile == Profile.SIGNAL)
        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        .setStyle(Notification.CallStyle.forOngoingCall(person(), act(c, "p_hangup", 105)).setIsVideo(video))
        .apply {
            if (profile == Profile.WHATSAPP) setGroup(WA_GROUP).setGroupSummary(true)
            if (fullScreen) setFullScreenIntent(screen(c, "fsi", 101), true)
        }
        .build()

    /** Signal's last notification while its service stops [V]; the channel is unverified. */
    private fun stoppingNotification(c: Context): Notification = base(c, SIGNAL_STATUS)
        .setContentTitle("Stopping Signal call service")
        .setOngoing(true)
        .build()

    /** Whether the call screen the full-screen intent opened on [display] stays (see [startRinging]). */
    fun ringScreenStays(display: Int?) = ringScreen || phase != Phase.RINGING || display == null ||
        display == Display.DEFAULT_DISPLAY || SystemClock.elapsedRealtime() - postedAt > OWN_FSI_MS

    // ---- ringtone and the display -----------------------------------------------------------------------------

    private var tone: AudioTrack? = null
    private var silencer: Pair<Context, BroadcastReceiver>? = null
    private var lit: PowerManager.WakeLock? = null

    /**
     * The app rings by itself, as the real ones do (their channels are silent): a tone, 1 s on and 2 s off, with the
     * ringtone usage. Not with the ringer off; stopped when it is turned off while ringing. No vibration anywhere.
     */
    private fun ringtone(c: Context) {
        val app = c.applicationContext
        val am = app.getSystemService(AudioManager::class.java)
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) { event("ringtone_skipped", "ringer=${am.ringerMode}"); return }
        try {
            val rate = 8_000
            val samples = ShortArray(rate * 3)
            for (i in 0 until rate) samples[i] = (kotlin.math.sin(2 * Math.PI * 440 * i / rate) * 6_000).toInt().toShort()
            tone = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).setHapticChannelsMuted(true).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
                .also { it.write(samples, 0, samples.size); it.setLoopPoints(0, samples.size, -1); it.play() }
            event("ringtone_start")
        } catch (e: Exception) { event("ringtone_failed", "error=${e.javaClass.simpleName}"); return }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) stopRingtone("silenced")
            }
        }
        val filter = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(r, filter)
        silencer = app to r
    }

    private fun stopRingtone(why: String) {
        silencer?.let { (app, r) -> app.unregisterReceiver(r) }; silencer = null
        val t = tone ?: return
        tone = null
        try { t.stop() } catch (_: IllegalStateException) {}
        t.release()
        event("ringtone_stop", "reason=$why")
    }

    /**
     * Signal's "signal:full-wakeup": the default display lit at the ring — on the closed razr that is the inner one.
     * Android 14+ may want the "Turn screen on" access for it (adb: appops set <this app> TURN_SCREEN_ON allow).
     */
    @Suppress("DEPRECATION")
    private fun lightUp(c: Context) {
        if (!wake) { event("wake_skipped"); return }
        lit = c.applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "signal:full-wakeup")
            .apply { setReferenceCounted(false); acquire(RING_WAKE_MS) }
        event("wake_acquire")
    }

    /** The ring is over (answered, ended): the tone stops, the display is no longer held. */
    private fun quiet(why: String) {
        stopRingtone(why)
        lit?.let { if (it.isHeld) it.release(); event("wake_release", "reason=$why") }
        lit = null
    }
}

/**
 * The app's own call screen of a profile (Telegram's LaunchActivity, Signal's WebRtcCallActivity): the full-screen
 * intent ("fsi"), the tap on the notification ("show") and Answer ("answer"), over the lock screen, turning the screen
 * on; it stays until the call ends.
 *
 * Telegram and Signal take an Answer only once this screen is resumed, in front and on a display that is on: Telegram
 * needs its activity in front to get the microphone service [R-own]; Signal accepts only after WebRtcCallActivity is up
 * over the lock screen [V]. What counts as "in front" here (top resumed, or the window with focus) is unverified. The
 * screen is given [ANSWER_WAIT_MS] to come up; else event=answer_failed with what was missing (no_screen, display_off,
 * not_resumed, not_in_front) and the call rings on. A start Android drops altogether logs nothing: it never gets here.
 */
class ProfileCallActivity : Activity() {
    companion object {
        private const val ANSWER_WAIT_MS = 2500L
        private const val ANSWER_POLL_MS = 100L
        // Every live one: the flip moving the screen to the other display makes a new instance, and the screen may be
        // opened twice (full-screen intent, then Answer); a real app's call screen goes when its call ends (12-29 17:2x:
        // one left over kept the cover lit and the next scenario could not put the phone to sleep).
        private val live = mutableSetOf<ProfileCallActivity>()
        private val main = Handler(Looper.getMainLooper())
        private var waiting: Runnable? = null   // an Answer waiting for the screen to be in front

        fun close() { stopWaiting(); live.toList().forEach { it.finish() } }

        private fun stopWaiting() { waiting?.let(main::removeCallbacks); waiting = null }

        /** Answers from whichever instance gets in front first (a new one after a move to the other display). */
        private fun answerWhenInFront() {
            stopWaiting()
            val until = SystemClock.elapsedRealtime() + ANSWER_WAIT_MS
            var why = "no_screen"
            val check = object : Runnable {
                override fun run() {
                    val there = live.filter { !it.isFinishing && !it.isDestroyed }
                    val ready = there.firstOrNull { it.missing() == null }
                    if (ready != null) {
                        waiting = null
                        ProfileCall.answer(ready, "screen on display ${ready.display?.displayId}", Via.SCREEN)
                        return
                    }
                    there.lastOrNull()?.let { why = it.missing() ?: why }
                    if (SystemClock.elapsedRealtime() < until) main.postDelayed(this, ANSWER_POLL_MS)
                    else { waiting = null; ProfileCall.answerFailed(why) }
                }
            }
            waiting = check
            main.post(check)
        }
    }

    private var resumed = false
    private var top = false

    /** What keeps this screen from counting as in front, or null. */
    private fun missing(): String? = when {
        display?.state != Display.STATE_ON -> "display_off"
        !resumed -> "not_resumed"
        !top && !hasWindowFocus() -> "not_in_front"
        else -> null
    }

    override fun onResume() { super.onResume(); resumed = true; if (!ProfileCall.active) finish() }
    override fun onPause() { resumed = false; super.onPause() }
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity); top = isTopResumedActivity
    }
    override fun onDestroy() { live.remove(this); super.onDestroy() }
    @android.annotation.SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Telegram's ringing screen does not come up on the closed razr (see ProfileCall.startRinging).
        if (intent.action == "fsi" && !ProfileCall.ringScreenStays(display?.displayId)) {
            ProfileCall.event("call_screen_dropped", "display=${display?.displayId}")
            setShowWhenLocked(true)   // for the instant it is there, or the lock screen would come over Flip Calls' card
            finish()
            return
        }
        setShowWhenLocked(true); setTurnScreenOn(true)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(android.widget.TextView(this).apply { text = "Test messenger: the call screen of the app it imitates"; textSize = 28f })
        live.add(this)
        // Made again (the flip moved the screen to another display): the action was handled the first time.
        if (savedInstanceState == null) handle(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent) {
        when (i.action) {
            "answer" -> if (ProfileCall.needsScreen()) answerWhenInFront()
                        else ProfileCall.answer(this, "screen on display ${display?.displayId}", Via.SCREEN)
            "switch" -> ProfileCall.switchAccount(applicationContext)
            "show", "fsi" -> if (ProfileCall.active) ProfileCall.shown(display?.displayId)
        }
        if (!ProfileCall.active || i.action == "switch") finish()
    }
}

/**
 * The calling app's foreground service for a call in progress (Telegram's VoIPService, Signal's call service):
 * phoneCall and microphone. What Android refuses is reported to the caller of [show] with its type, never dropped here.
 */
class CallService : Service() {
    private class Want(val id: Int, val n: Notification, val repost: Boolean, val mic: Boolean,
                       val refused: (String, String) -> Unit, val shown: () -> Unit)

    companion object {
        private var want: Want? = null
        private var last: Pair<Int, Notification>? = null
        private var running: CallService? = null

        /** [repost]: the notification is taken down first (stopForeground) and posted again, as Telegram does. */
        fun show(c: Context, id: Int, n: Notification, repost: Boolean, mic: Boolean, refused: (type: String, error: String) -> Unit,
                 shown: () -> Unit) {
            want = Want(id, n, repost, mic, refused, shown)
            last = id to n
            running?.let { it.foreground(); return }
            try { c.startForegroundService(Intent(c, CallService::class.java)) }
            catch (e: Exception) { want = null; refused(if (mic) "phoneCall+microphone" else "phoneCall", e.javaClass.simpleName) }
        }

        fun stop() { want = null; running?.quit() }
    }

    private var foreground = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        if (want != null) foreground()
        else if (!foreground) {   // the call ended before the service started: it still has to go to the foreground once
            last?.let { (id, n) -> try { startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL) } catch (_: Exception) {} }
            quit()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { if (running === this) running = null }

    private fun foreground() {
        val w = want ?: return
        want = null
        if (w.repost) stopForeground(STOP_FOREGROUND_REMOVE)
        val phone = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        val type = if (w.mic) phone or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else phone
        try {
            startForeground(w.id, w.n, type)
            foreground = true
            if (w.mic) Caller.log("mic FGS allowed")
            w.shown()
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            // Android names the type it refused; a start from the background refuses the whole service.
            val refused = when {
                !w.mic -> "phoneCall"
                message.contains("microphone", ignoreCase = true) -> "microphone"
                message.contains("phoneCall", ignoreCase = true) -> "phoneCall"
                else -> "phoneCall+microphone"
            }
            if (w.mic) Caller.log("mic FGS DENIED: ${message.substringBefore(" requires").take(90)}")
            quit()   // first: whoever is told may start the service again
            w.refused(refused, e.javaClass.simpleName)
        }
    }

    private fun quit() {
        if (running === this) running = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }
}
