package eu.coredo.flipcalls

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.telecom.TelecomManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.Display
import eu.coredo.flipcalls.CallModel.Kind
import eu.coredo.flipcalls.CallModel.Phase
import eu.coredo.flipcalls.Decide.Route

/**
 * Opening the flip answers a ringing WhatsApp / Telegram / Signal call, closing it ends the call — by pressing
 * the buttons of the calling app's own notification, as if tapped in the notification shade. With the flip closed,
 * a ringing call also gets our call screen on the cover display ([CallerCard]).
 *
 * - What is a call and which button does what: [CallModel] (unit-tested, works for any number of accounts and
 *   any UI language). Logs no names or text (only app, phase, angle, button label, channel).
 * - The hinge sensor stays registered while the service runs; the last angle is kept across restarts, because the
 *   sensor reports only when the flip moves (2026-12-14: an unknown angle meant opening never answered).
 * - Answers only if the flip was closed while ringing; hangs up only if it was open during the call. Like Motorola's
 *   own setting, closing does not end a call on speaker, Bluetooth or a headset (switchable).
 * - While a call rings it re-checks every second, so a call answered elsewhere does not leave our screen up.
 *   The app's own notification is never hidden or changed; only its incoming-call channel is kept off the lock
 *   screen ([LockscreenCalls]).
 * - While a call rings, an app that Android would otherwise freeze during the ring is kept awake ([KeepAwake]), so it
 *   hears that the call was answered on another device or given up by the caller.
 */
class CallListener : NotificationListenerService(), SensorEventListener {

    /** How the journal names a [Route]. */
    private val Route.label get() = when (this) {
        Route.SPEAKER -> R.string.route_speaker; Route.BLUETOOTH -> R.string.route_bluetooth
        Route.HEADSET -> R.string.route_headset; Route.CAR -> R.string.route_car
        Route.ANDROID_AUTO -> R.string.route_android_auto; Route.VIDEO -> R.string.notif_video
    }

    private data class Call(val model: CallModel.Call, val sbn: StatusBarNotification) {
        val key get() = model.key
        /** The app the call is taken for ([Identity]): every table lookup goes by it. */
        val pkg get() = model.pkg
        /** The package that posted it: its process, window and channels. The same, but for a test imitation. */
        val posted: String get() = sbn.packageName
        /** What state about this call is kept under ([Identity.owner]): a test imitation shares none with the real app. */
        val owner get() = model.snapshot.owner
        val phase get() = model.phase
    }

    companion object {
        /** Regular phone calls: Motorola's own flip handling goes first, we act only if it has not ([PHONE_GRACE_MS]). */
        val PHONE = setOf("com.google.android.dialer", "com.android.dialer", "com.motorola.dialer")
        private val BRANDS = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram",
            "org.thunderdog.challegram" to "Telegram X",
            "org.thoughtcrime.securesms" to "Signal",
            // Viber 29.10 (2026-12-21) posts its calls as Notification.CallStyle (forIncomingCall / forOngoingCall in its
            // code), which is read without knowing the app; not yet seen on a real Viber call.
            "com.viber.voip" to "Viber",
        )
        val APPS: Set<String> = BRANDS.keys + PHONE
        /** The messengers (not the phone app): theirs are the calls that come over the internet. */
        val MESSENGERS: Set<String> = BRANDS.keys
        private const val EXTRA_CALL_TYPE = "android.callType"
        private const val EXTRA_ANSWER_INTENT = "android.answerIntent"
        private const val EXTRA_HANG_UP_INTENT = "android.hangUpIntent"
        private const val EXTRA_DECLINE_INTENT = "android.declineIntent"
        private const val EXTRA_CALL_PERSON = "android.callPerson"

        private const val POLL_MS = 1_000L
        private const val CARD_STAYS_MS = 120_000L  // a ring lasts a minute or so: a card shown in it stays for it
        private const val CARD_BLINK_MS = 3_000L    // a card's call gone longer than this is over (see cardFor)
        private const val PHONE_GRACE_MS = 1_200L   // regular calls: give Motorola's own flip handling this long
        private const val COVER_SCREEN_SETTLE_MS = 2_000L   // closed during a call: the app's call screen once still this long
        private const val VERIFY_MS = 2_500L        // after Answer: the call must have become a call in progress
        private const val SHOW_WAIT_MS = 3_000L     // locked phone: how long the app's call screen may take to come up
        private const val SHOW_POLL_MS = 50L
        private const val SHOWN_MARGIN_MS = 250L    // shown: a moment more before Answer, so the screen is surely visible
        private const val SHOW_GUESS_MS = 1_500L    // no usage access: Answer this long after opening the call screen
        private const val ROUTE_POLL_MS = 2_000L   // during a call on the open flip: note the audio route

        @Volatile var instance: CallListener? = null
            private set

        /** The app's name: a brand (as is) or a [Txt] for the ones named in the UI language; use with [Txt.of] / [Msg] args. */
        fun appRef(pkg: String): Any = BRANDS[pkg] ?: when {
            pkg in PHONE -> Msg(R.string.app_phone)
            pkg == TEST_PKG -> Msg(R.string.app_test)
            else -> pkg
        }
        fun appName(c: Context, pkg: String): String = Txt.of(c, appRef(pkg))
        /** The on-device test messenger (tools/testcaller), followed only while tests are switched on over adb. */
        private const val KEYGUARD_SETTLE_MS = 7_000L
        const val TEST_PKG = "eu.coredo.flipcalls.testcaller"
        private val TEST_LINE_NUMBER = Regex("^1?55555501\\d{2}$")   // +1 555-555-0100…0199 whole, see [testLine]
        private const val TEST_LINE_LABEL = "Flip Calls test line"   // the line's name; the dialer adds it ("… via Flip Calls test line")
    }

    private var sensors: SensorManager? = null
    private var hinge: Sensor? = null
    private var listening = false
    private var flip = Decide.Hinge()      // the hinge and what it did lately
    private val angle get() = flip.angle
    private var seen = FlipPolicy.Seen()   // what the flip did during the current call: see [FlipPolicy]
    private var call: Call? = null
    // Every delayed step runs through here: an exception is logged, never takes the listener down.
    private val main = object : Handler(Looper.getMainLooper()) {
        override fun dispatchMessage(msg: android.os.Message) {
            try { super.dispatchMessage(msg) } catch (e: Exception) {
                EventLog.add(this@CallListener, R.string.log_error, e.javaClass.simpleName, e.message?.take(100))
            }
        }
    }
    private val poll = Runnable { safe { refresh() } }
    private val handled = mutableMapOf<String, Long>()  // key → postTime of calls answered / declined by us
    // Of those, the ones marked at once but not pressed yet: a new movement of the flip drops the press, and the mark.
    private val unpressed = mutableSetOf<String>()
    /** Taken on to answer or decline [key]: no card for it meanwhile; the button is pressed a moment later. */
    private fun claim(key: String) { handled[key] = android.os.SystemClock.elapsedRealtime(); unpressed += key }
    /** The button for [key] is being pressed: it stays ours. */
    private fun pressing(key: String) { handled[key] = android.os.SystemClock.elapsedRealtime(); unpressed -= key }
    // Calls (see [callId]) that Answer on our card cannot take on the closed phone: their card says to open the phone
    // instead of offering an Answer that does nothing there (2026-12-19 08:09, a regular call: Answer pressed three
    // times, in vain). Pruned on every refresh: apps reuse one notification key for every call.
    private val openToAnswer = mutableSetOf<String>()
    private var ringingKeys: Set<String> = emptySet()   // every call ringing now, ours to answer or not
    /** The ringing call being answered / declined right now: followed until that is done ([CallModel.pick]). */
    private var acting: String? = null
    private fun acted(c: Call) { if (acting == c.key) { acting = null; refresh() } }
    private var waiting: Call? = null   // rings in another app while [call] is in progress
    private var video = false           // the followed call is a video call (as its notification said, ringing or later)

    /**
     * One record per app for a call we answered — the single source for "we picked this up":
     *  - its incoming-shaped reposts (WhatsApp 15:31: a second "incoming" CallStyle for the answered call) count as the
     *    call in progress, not as a new call (no card, closing hangs up / keeps by the usual rules); a ringing one of
     *    another caller is another call ([Decide.repost]);
     *  - with no notification at all (Telegram 15:30: none after answering) the call still exists while call audio
     *    runs, and closing ends it with the incoming call's Decline, which Telegram also applies to a running call
     *    (VoIPActionsReceiver DECLINE_CALL → declineIncomingCall).
     * Dropped when the answer did not take ([giveBack]) or once call audio is over.
     */
    // [talked]: its call in progress has been seen. Once that is gone the call is over, settle time or not: a new call of
    // the app a few seconds later is a new call, not a repost of this one (2026-12-21, s_blink then s_two_ringing_open).
    // [onCover]: answered on the closed flip (the card, the car): its own call screen goes on the cover ([appScreenOnCover]).
    private data class Answered(val key: String, val at: Long, val end: PendingIntent?, val talked: Boolean = false,
        val onCover: Boolean = false, val rang: Long = at,   // rang: when it began ringing (elapsed)
        val by: String = "card",   // how it was answered, for the audit
        val caller: String? = null)   // who it said was calling ([CallModel.caller]); kept in memory only, never written
    private val answered = mutableMapOf<String, Answered>()
    private val takenAsRepost = mutableSetOf<String>()   // notifications taken for one posted anew ([Decide.repost])
    private val ringSince = mutableMapOf<String, Long>()   // key → when first seen ringing (elapsed)
    private val ringEnded = mutableMapOf<String, Long>()   // key → when it stopped ringing (elapsed): a blink, or a next call
    private fun ringAge(c: Call) = android.os.SystemClock.elapsedRealtime() - (ringSince[c.key] ?: android.os.SystemClock.elapsedRealtime())
    private var goneAt = 0L   // when the shown call's notification went missing (elapsed), 0 if it is there
    private var graceEnds = 0L   // when the card's wait for it runs out (elapsed), 0 if it does not wait
    private val awake by lazy { KeepAwake(this) }
    /**
     * The cover lit while a call rings in the app's own pop-up on the closed phone ([ownPopup]): our card keeps it lit
     * (FLAG_KEEP_SCREEN_ON), the pop-up does not, and the cover went dark 4-6 s into the ring and locked — no call screen
     * to see (12-24 13:47:40, 13:48:50, bench). No window of ours there to hold it, so a screen wake lock, for the ring.
     */
    @Suppress("DEPRECATION")
    private val coverLit by lazy {
        getSystemService(android.os.PowerManager::class.java)?.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "FlipCalls:popup ring")
            ?.apply { setReferenceCounted(false) }
    }
    private fun holdCoverLit(on: Boolean) {
        val l = coverLit ?: return
        try {
            if (on && !l.isHeld) { l.acquire(Decide.RING_MAX_MS); android.util.Log.i("FlipCalls", "cover kept lit while the app's pop-up rings") }
            else if (!on && l.isHeld) { l.release(); android.util.Log.i("FlipCalls", "cover let go") }
        } catch (_: Exception) {}
    }
    private val leftovers = mutableSetOf<String>()   // ringing notifications already logged as leftovers
    // Ringing calls looked at when first seen: whether the app pops up its own call there ([appPopsUp], matrix А2б).
    private val popupChecked = mutableSetOf<String>()
    private val ownPopup = mutableMapOf<String, Int>()   // key → the notification's importance
    private val popUps = Decide.PopUps()   // kept through a blink, like [cardFor]
    private val popupLogged = mutableSetOf<String>()
    private fun age(a: Answered) = android.os.SystemClock.elapsedRealtime() - a.at
    /** An answered call with no notification left, still going: what closing must end (see [Answered]). */
    private var orphan: Pair<String, Answered>? = null
    // Route samples while the flip is open (time, route). At closing, the route of a moment before the movement
    // counts: Motorola switches to the speaker as the flip closes, possibly before our first "closing" report.
    private val routes = ArrayDeque<Pair<Long, Route?>>()
    private var edgeGen = 0            // bumped on every open/closed edge: pending actions of an older edge stop
    // A call on the closed flip left on the earpiece: Flip Calls leads its audio until the flip opens ([CallAudio]).
    private val audioHold by lazy { CallAudio(this).also {
        it.onChange = { d -> safe { audioMoved(d) } }
        it.speakerOk = { lidClosed() == true && litClosed() != false }
    } }
    private var videoOf: Pair<String, Long>? = null   // the caller of the last video call, and when it last was one
    private val VIDEO_CARRY_MS = 15_000L
    private var holdFor: String? = null   // whose call the hold is for ([Identity.owner])
    private var holdKey: String? = null   // and that call's notification key, for the audit
    private var lastEdgeAt = 0L        // the last open / closed edge (elapsed)
    private val deviceListener = AudioManager.OnCommunicationDeviceChangedListener { safe { followLead(); sampleRoute() } }
    private val modeListener = AudioManager.OnModeChangedListener { safe { followLead(); speakerNow() } }
    private val followAgain = Runnable { safe { followLead() } }
    // ---- lifecycle --------------------------------------------------------------------------------------------

    override fun onListenerConnected() {
        instance = this
        sensors = getSystemService(SensorManager::class.java)
        hinge = sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE, true) ?: sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        val saved = Prefs.lastAngle(this)
        flip = Decide.Hinge(angle = saved, settled = Decide.lidAt(saved)?.let { it == FlipPolicy.Lid.CLOSED })
        TestLease.check(this)
        EventLog.add(this, R.string.log_service_on, hinge?.name ?: Msg(R.string.word_none_caps), fmt(angle))
        hideCard(null, "service_start")   // a card left from before a restart
        sayTelecomAccess()
        OldPhoneAccount.remove(this)   // an updated install: the phone account older versions registered
        Accessories.watch(this)
        Ringer.restore(this)   // a ring silenced by us before a restart
        try { getSystemService(DisplayManager::class.java)?.registerDisplayListener(displays, main) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.addOnCommunicationDeviceChangedListener(mainExecutor, deviceListener) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.addOnModeChangedListener(mainExecutor, modeListener) } catch (_: Exception) {}
        startSensor()
        try {
            registerReceiver(keyguard, android.content.IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        } catch (e: Exception) { android.util.Log.w("FlipCalls", e) }
        syncLockscreen()
        safe { refresh() }
    }

    /** The packages whose notifications and channels are followed. */
    private fun watchedPkgs() = APPS + if (Prefs.test(this)) setOf(TEST_PKG) else emptySet()

    /**
     * Incoming-call channels off the lock screen only while the flip is closed and our caller screen is on (see
     * [LockscreenCalls]); on the open phone the apps' call notifications are theirs as usual. Unknown flip: as it is.
     */
    fun syncLockscreen() = safe {
        // The inner screen lit is the open phone whatever the angle (tent / flex mode coming from closed, matrix А8): the
        // apps' own call notifications must be there, as our card is not.
        val closed = lockClosedNow() ?: return@safe
        lockClosed = closed
        LockscreenCalls.sync(this, watchedPkgs(), Prefs.get(this, Prefs.CARD) && closed)
        followKeyguard(KEYGUARD_SETTLE_MS)   // just closed, the phone locks itself a few seconds later
    }

    /** Closed for the lock screen: the inner screen lit means open; else the flip. */
    private fun lockClosedNow(): Boolean? = Decide.lockClosed(lidClosed(), litClosed())
    private var lockClosed: Boolean? = null   // what the call channels were last set for
    private var displayStates: List<Pair<Int, Int>> = emptyList()

    /**
     * A display turned on or off. Tent / flex mode is no flip edge, but the inner screen lighting up is: the apps' call
     * channels and our card follow what is lit, at once (matrix А8, Б6).
     */
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) = safe {
            // Only a display turning on or off: this is called for every refresh-rate or brightness change too.
            val dm = getSystemService(DisplayManager::class.java) ?: return@safe
            val states = dm.displays.map { it.displayId to it.state }
            if (states == displayStates) return@safe
            displayStates = states
            if (call != null || CallerCard.current != null) auditEnv()   // the inner display lit by the ringing app (О29)
            val closed = lockClosedNow()
            if (closed != null && closed != lockClosed) syncLockscreen()
            if (call != null || CallerCard.current != null) refresh()
        }
    }

    private val onKeyguard = Runnable { safe { LockscreenCalls.onKeyguard(this, watchedPkgs()) } }
    private fun followKeyguard(delay: Long) { main.removeCallbacks(onKeyguard); main.postDelayed(onKeyguard, delay) }
    /** Unlocked (also closed, by fingerprint) / screen off, which locks after a moment: see [LockscreenCalls]. */
    private val keyguard = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) =
            followKeyguard(if (i.action == Intent.ACTION_USER_PRESENT) 0 else KEYGUARD_SETTLE_MS)
    }

    override fun onNotificationChannelModified(pkg: String, user: android.os.UserHandle, channel: android.app.NotificationChannel, type: Int) {
        if (type != NOTIFICATION_CHANNEL_OR_GROUP_DELETED && watched(pkg))
            safe { LockscreenCalls.onChannel(this, pkg, channel.id, type == NOTIFICATION_CHANNEL_OR_GROUP_ADDED) }
    }

    override fun onListenerDisconnected() {
        main.removeCallbacks(poll); main.removeCallbacks(onKeyguard); main.removeCallbacks(uncover); main.removeCallbacks(followAgain)
        try { unregisterReceiver(keyguard) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.removeOnCommunicationDeviceChangedListener(deviceListener) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.removeOnModeChangedListener(modeListener) } catch (_: Exception) {}
        try { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displays) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(traceToken)
        stopSensor()
        awake.keep(emptySet()); heldForTest.keep(emptySet()); holdCoverLit(false)
        hideCard(CallerCard.current?.key, "service_stop")
        cardLog.clear(); notifSeen.clear()
        Accessories.unwatch(this)
        audioHold.release()
        speakerWant = null
        releaseTelecom()
        Ringer.restore(this)
        // Stopped while the flip was closed (access taken away, the app updated or killed): the messengers' call channels
        // must not stay off the lock screen of an open phone (matrix Е4). Best effort — the listener may already have
        // lost the right to change them — and ask Android to bind it again; connected again, the flip decides anew.
        try { LockscreenCalls.sync(this, watchedPkgs(), false) } catch (_: Exception) {}
        lockClosed = null
        try { requestRebind(android.content.ComponentName(this, CallListener::class.java)) } catch (_: Exception) {}
        call = null
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!watched(sbn)) return
        val n0 = sbn.notification
        val callish = n0.category == Notification.CATEGORY_CALL || n0.fullScreenIntent != null ||
            n0.extras.getString("android.template") == "android.app.Notification\$CallStyle" ||
            (n0.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0
        // A message while no call is going on: nothing to look at (saves a read of every notification per message).
        if (!callish && call == null && answered.isEmpty() && CallerCard.current == null) {
            // A missed-call notice says how the ring ended; only those are read here.
            audit { if ("missed" in CallModel.norm(sbn.tag) || "missed" in CallModel.norm(sbn.notification.channelId))
                snapshot(sbn).let { s -> auditNotif(sbn, s, null, listOf(s)) } }
            return
        }
        safe { refresh() }
        // Gone again before the look at what is shown: recorded from the post itself.
        if (sbn.key !in shownKeys) audit { snapshot(sbn).let { s ->
            auditNotif(sbn, s, CallModel.classify(s, listOf(s), System.currentTimeMillis()), listOf(s)) } }
        // Looks like a call but was not recognised: log its shape (no names), so the next fix is quick.
        val n = sbn.notification
        if ((n.category == Notification.CATEGORY_CALL || n.fullScreenIntent != null) && call?.key != sbn.key &&
            "missed" !in CallModel.norm(sbn.tag)) {
            val s = snapshot(sbn)
            if (CallModel.classify(s, listOf(s), System.currentTimeMillis()) == null)
                EventLog.add(this, R.string.log_unrecognized, appRef(sbn.packageName), n.channelId, buttons(n),
                    if (s.callStyleType != null) ", CallStyle" else "")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (watched(sbn)) safe { refresh() }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?, reason: Int) {
        audit { if (sbn.key in notifSeen) {
            notifSeen.forget(sbn.key)
            Audit.add(this, "gone", "key" to AuditKey(sbn.key), "reason" to AuditJson.removal(reason))
        } }
        super.onNotificationRemoved(sbn, rankingMap, reason)   // on to the one above
    }

    /**
     * `adb shell dumpsys activity service eu.coredo.flipcalls/.CallListener`: the state and the event log, for looking at
     * a call afterwards (a call in the car, 12-28). Android lets only holders of DUMP (adb, the system) call this.
     * With `audit [sinceEpochMs]`: the decision records instead ([Audit]).
     */
    override fun dump(fd: java.io.FileDescriptor?, writer: java.io.PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "audit") { Audit.dump(this, args.getOrNull(1)?.toLongOrNull() ?: 0L, fd, writer); return }
        writer.println("Flip Calls ${packageManager.getPackageInfo(packageName, 0).versionName}: ${statusLine()}")
        writer.println("settings: " + listOf(Prefs.ANSWER, Prefs.HANG_UP, Prefs.CARD, Prefs.KEEP_ON_SPEAKER,
            Prefs.SPEAKER_WHEN_CLOSED).joinToString { "$it=${Prefs.get(this, it)}" } +
            ", manage_ongoing_calls=${SpeakerInCallService.allowed(this)}")
        writer.println("telecom: ${SpeakerInCallService.instance?.let { "bound, ${it.summary()}" } ?: "not bound"}")
        writer.println("not allowed on the cover screen: ${Prefs.coverRefused(this).joinToString().ifEmpty { "none seen" }}")
        writer.println(EventLog.read(this))
    }

    fun statusLine(): String {
        val c = call ?: return getString(R.string.now_no_call)
        return getString(R.string.now_call, appName(this, c.pkg), getString(phaseWord(c.phase)), fmt(angle))
    }

    private fun phaseWord(p: Phase) = if (p == Phase.INCOMING) R.string.phase_incoming else R.string.phase_in_call

    // ---- state ------------------------------------------------------------------------------------------------

    private var talkSince = 0L

    /** true closed, false open, null unknown: the hinge angle (hysteresis in between), else which display is lit. */
    private fun lidClosed(): Boolean? = Decide.lidClosed(angle, flip.settled, ::litClosed)

    /** Closed / open by which display is lit, null if that says nothing (both off). A shut flip is closed ([Decide.shut]). */
    private fun litClosed(): Boolean? {
        val dm = getSystemService(DisplayManager::class.java) ?: return null
        return Decide.litClosed(dm.getDisplay(Display.DEFAULT_DISPLAY)?.state, CallerCard.cover(this)?.state, Decide.shut(flip))
    }

    /**
     * A regular call on the bench's test line (testcaller TestLine): the default dialer shows it like a SIM call, with the
     * line's name ("Příchozí hovor přes Flip Calls test line", 12-23 23:38) and from a fictional number, +1 555-555-01xx
     * (reserved for fiction, no real line has it). Only while tests are on: then it is a test call, not a real one that
     * ends the test. Told by each notification itself, never remembered: the dialer posts every call under the same key.
     */
    private fun testLine(c: Call): Boolean = c.pkg in PHONE && Prefs.test(this) &&
        c.sbn.notification.extras.let { x ->
            listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT)
                .mapNotNull { k -> x.getCharSequence(k)?.toString() }
                .any { s -> s.contains(TEST_LINE_LABEL) || TEST_LINE_NUMBER.matches(s.filter(Char::isDigit)) } }

    private fun watched(pkg: String) = pkg in APPS || (pkg == TEST_PKG && Prefs.test(this))
    private fun watched(sbn: StatusBarNotification) = watched(appOf(sbn))

    /** The app [sbn] is taken for: its package, but for the test messenger standing in for a real app. */
    private fun appOf(sbn: StatusBarNotification): String =
        if (sbn.packageName != TEST_PKG) sbn.packageName
        else Identity.appOf(sbn.packageName, sbn.notification.extras.getString(Identity.EXTRA_AS), Prefs.test(this), APPS)

    /** Nothing in here may take the app down: a crash stops the listener for every later call. */
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            EventLog.add(this, R.string.log_error, e.javaClass.simpleName, e.message?.take(100))
        }
    }

    // ---- audit ------------------------------------------------------------------------------------------------

    private val notifSeen = Changes()      // notification key → what was last recorded of it
    private val cardLog = CardLog()
    private var shownKeys: Set<String> = emptySet()   // the watched notifications at the last look
    private var auditedLid: String? = null

    /** Recording only: an exception here never changes what is done. */
    private inline fun audit(block: () -> Unit) {
        try { block() } catch (e: Exception) { android.util.Log.w("FlipCalls", "audit: ${e.javaClass.simpleName}") }
    }

    /** A `notif` record, if [sbn] is a call notification (or was one) and anything recorded of it changed. */
    private fun auditNotif(sbn: StatusBarNotification, s: CallModel.Snapshot, c: CallModel.Call?,
                           all: List<CallModel.Snapshot>, repost: Boolean = false) = audit {
        val n = sbn.notification
        // Besides what looks like a call: an ongoing notification of the app whose call is on (Telegram's placeholder).
        val isCall = c != null || n.category == Notification.CATEGORY_CALL || n.fullScreenIntent != null ||
            s.callStyleType != null || AuditJson.missed(s) ||
            LockscreenCalls.isCallChannel(sbn.packageName, n.channelId.orEmpty()) || sbn.key in notifSeen ||
            (s.ongoing && (call?.owner == s.owner || s.owner in answered))
        if (!isCall) return@audit
        val fields = AuditJson.notif(s, sbn.packageName, sbn.id, AuditJson.phase(s, c, all, System.currentTimeMillis()), repost,
            ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            fgs = (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            summary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            category = n.category, buttons = buttonsOf(n))
        if (notifSeen.isNew(sbn.key, AuditJson.signature(fields))) Audit.add(this, "notif", *fields.toTypedArray())
    }

    /** The notification's buttons: the call style's own intents, then any other button by what its label means. */
    private fun buttonsOf(n: Notification): List<AuditJson.Button> {
        val roles = listOf(EXTRA_ANSWER_INTENT to "answer", EXTRA_DECLINE_INTENT to "decline", EXTRA_HANG_UP_INTENT to "hangup")
            .mapNotNull { (k, role) -> pending(n.extras, k)?.let { it to role } }
        fun kind(p: PendingIntent?) = when {
            p == null -> "unknown"; p.isActivity -> "activity"; p.isBroadcast -> "broadcast"
            p.isForegroundService -> "fgservice"; p.isService -> "service"; else -> "unknown" }
        val actions = n.actions.orEmpty()
        return actions.map { a -> AuditJson.Button(kind(a.actionIntent),
            AuditJson.sem(a.title?.toString().orEmpty(), roles.firstOrNull { it.first == a.actionIntent }?.second)) } +
            roles.filter { r -> actions.none { it.actionIntent == r.first } }.map { AuditJson.Button(kind(it.first), it.second) }
    }

    /** What the app concluded about the flip, in the audit's words. */
    private fun lidWord(): String = if (Decide.between(angle)) "between"
        else when (lidClosed()) { true -> "closed"; false -> "open"; null -> "unknown" }

    private fun auditEnv() = audit {
        val dm = getSystemService(DisplayManager::class.java)
        val inner = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        val cover = CallerCard.cover(this)?.state
        Audit.add(this, "env", "lid" to lidWord(), "lidClosed" to lidClosed(), "angle" to angle,
            "angleSrc" to if (testAngle) "test" else "sensor",
            "inner" to AuditJson.display(inner), "cover" to AuditJson.display(cover), "locked" to locked(),
            "dnd" to AuditJson.dnd(try { currentInterruptionFilter } catch (_: Exception) { 0 }),
            "car" to Accessories.car(this),
            "route" to AuditJson.route(getSystemService(AudioManager::class.java)?.communicationDevice?.type))
    }

    /** An `env` record at a flip transition. */
    private fun auditFlipState() = audit {
        val word = lidWord()
        if (word != auditedLid) { auditedLid = word; auditEnv() }
    }

    /** A `card` record (with the `env` it was decided in), if the decision for this call is news ([CardLog]). */
    private fun cardAudit(key: String?, action: String, reason: String, display: Int? = null, result: String? = null,
                          vararg more: Pair<String, Any?>) = audit {
        if (!cardLog.news(key, action, reason, display, result)) return@audit
        auditEnv()
        Audit.add(this, "card", "key" to AuditKey(key), "action" to action, "reason" to reason, "display" to display,
            *(if (result != null) arrayOf("result" to result) else emptyArray()), *more)
    }

    /** Takes our card away (or keeps it away), saying why. */
    private fun hideCard(key: String?, reason: String, vararg more: Pair<String, Any?>) {
        val display = CallerCard.current?.let { CallerCard.displayId(this, it) }
        CallerCard.hide(this)
        cardAudit(key, "hide", reason, display, null, *more)
    }

    /**
     * Why the hold on a call's audio is let go or given up, with what [Decide.lead] was told: 01-01 00:56, bench, a
     * WhatsApp call answered on the closed phone went back to the earpiece 1 s after it was on the speaker, and nothing
     * said which rule let it go.
     */
    private fun leadAudit(why: String, h: Decide.Held? = null) = audit {
        Audit.add(this, "lead", "key" to AuditKey(holdKey), "why" to why,
            *(if (h == null) emptyArray() else arrayOf("onHeld" to h.onHeld, "speaker" to h.speaker, "closed" to h.closed,
                "speakerOk" to h.speakerOk, "voip" to h.voip, "elsewhere" to h.elsewhere, "taken" to h.taken,
                "sinceMs" to h.sinceMs, "askedMs" to h.askedMs, "recent" to h.recent, "unheardMs" to h.unheardMs,
                "lid" to lidClosed(), "lit" to litClosed(), "route" to AuditJson.route(getSystemService(AudioManager::class.java)?.communicationDevice?.type))))
    }

    private fun actAudit(key: String?, what: String, by: String, result: String = "sent", to: String? = null,
                         via: String? = null) = audit {
        Audit.add(this, "act", "key" to AuditKey(key), "what" to what, "by" to by, "result" to result,
            *(if (to != null) arrayOf("to" to to) else emptyArray()),
            *(if (via != null) arrayOf("via" to via) else emptyArray()))
    }

    private fun flipAudit(key: String?, edge: FlipPolicy.Lid, phase: Phase, policy: FlipPolicy.Act, act: FlipPolicy.Act,
                          why: String? = null) = audit {
        Audit.add(this, "flip", "key" to AuditKey(key), "edge" to edge.name.lowercase(), "phase" to phase.name,
            "policy" to policy.name, "act" to act.name, "why" to why)
    }

    // ---- state of the card ------------------------------------------------------------------------------------

    private var cardSays: List<Any?> = emptyList()   // what the card on screen was made from
    private var cardFrozen = false   // while a flip edge is being decided: no card changes, act first

    private fun refresh() {
        main.removeCallbacks(poll)
        val now = System.currentTimeMillis()
        val shown = try { activeNotifications?.toList().orEmpty() } catch (e: Exception) { emptyList() }
        val sbns = shown.filter { watched(it) }
        shownKeys = sbns.map { it.key }.toSet()
        val snaps = sbns.map(::snapshot)
        val audio = inCallAudio()
        val classified = snaps.map { CallModel.classify(it, snaps, now) }
        val raw = sbns.zip(classified).mapNotNull { (sbn, c) -> c?.let { Call(it, sbn) } }
        val shownOngoing = raw.filter { it.phase == Phase.ONGOING }.map { it.owner }.toSet()
        val calls = raw.map { c -> repostAsOngoing(c, audio, shownOngoing) }
        val reposts = raw.zip(calls).filter { (a, b) -> a.phase != b.phase }.map { it.first.key }.toSet()
        sbns.indices.forEach { auditNotif(sbns[it], snaps[it], classified[it], snaps, sbns[it].key in reposts) }
        // A real call ends the test: a test angle must never answer or end it (12-18 10:54, a call during the bench).
        if (testAngle && calls.any { it.posted != TEST_PKG && !testLine(it) }) TestLease.end(this, R.string.log_test_off, "real_call")
        handled.keys.retainAll(calls.map { it.key }.toSet())
        unpressed.retainAll(handled.keys)
        takenAsRepost.retainAll(shownKeys)
        openToAnswer.retainAll(calls.map(::callId).toSet())
        val ringingBefore = ringingKeys
        ringingKeys = calls.filter { it.phase == Phase.INCOMING }.map { it.key }.toSet()
        ringingFrom = calls.filter { it.phase == Phase.INCOMING }.associate { it.key to it.posted }
        if (!ringingBefore.containsAll(ringingKeys)) Accessories.askCar(this)   // a new call: is a car there now?
        // A key ringing again after more than a blink is a next call on it (the dialer and others post every call under one
        // key), not the last one back: the last one's card does not stay for it. Told by when the key stopped ringing,
        // not by when this ran last: with no look between, the card's stay ran on into the next call, and our card came
        // up beside the app's pop-up (12-24 13:40:20: a call with the card ended at 13:40:04, the next on its key rang).
        val nowE = android.os.SystemClock.elapsedRealtime()
        (ringingBefore - ringingKeys).forEach { ringEnded[it] = nowE }
        ringingKeys.forEach { k -> ringEnded.remove(k)?.let { if (FlipPolicy.nextCallOnKey(it, nowE, CARD_BLINK_MS)) {
            cardFor.remove(k); popUps.forget { it == k }; overInTelecom.remove(k) } } }
        // Over in Telecom: so until its notification has been gone longer than a blink, or a call of its app rings there.
        overInTelecom.keys.removeIf { it !in ringingKeys && nowE - (ringEnded[it] ?: 0L) > CARD_BLINK_MS }
        ringEnded.values.removeIf { nowE - it > CARD_STAYS_MS }
        dndLogged.retainAll(ringingKeys)
        calls.filter { it.phase == Phase.INCOMING }.forEach { ringSince.getOrPut(it.key) { android.os.SystemClock.elapsedRealtime() } }
        // Lit when the call was first seen: dark, Android opens the app's full-screen call screen instead of a pop-up (О16),
        // even if the screen is lit by the time the ranking is there (our card may have woken it: review 12-23).
        calls.filter { it.phase == Phase.INCOMING }.forEach { seenLit.getOrPut(it.key) { interactive() } }
        ringSince.keys.retainAll(calls.filter { it.phase == Phase.INCOMING }.map { it.key }.toSet())
        // After ringSince: a key that stopped ringing loses its "lit" too, so a next call on the same key is seen anew
        // (review 12-24). The card's stay ends with its call: answered / declined, or gone longer than a blink (the
        // dialer and others post every call under one key — a next call there must get the pop-up rule again).
        seenLit.keys.retainAll(ringSince.keys)
        cardFor.entries.removeIf { (k, at) -> k in handled || (k !in ringSince && nowE - at > CARD_BLINK_MS) }
        popUps.forget { it in handled || (it !in ringSince && nowE - (ringEnded[it] ?: 0L) > CARD_BLINK_MS) }
        calls.filter { it.phase == Phase.INCOMING && it.key !in popupChecked }.forEach(::appPopsUp)
        popupChecked.retainAll(ringSince.keys); ownPopup.keys.retainAll(ringSince.keys); popupLogged.retainAll(ringSince.keys)
        cameBack.keys.retainAll(ringSince.keys)
        startedAgain.keys.retainAll(ringSince.keys)
        // Closed unless known open: with the cover dark the displays tell nothing (null), and taken for open that dropped the
        // pop-up's hold at the power key, and our card came up beside it once lit (12-24 13:42:07, bench).
        if (ownPopup.isNotEmpty() && !FlipPolicy.ownPopupStill(true, closed = !Decide.unfolded(lockClosedNow(), angle))) {
            ownPopup.clear(); popUps.opened() }
        holdCoverLit(ownPopup.keys.any { it in ringSince && it !in handled })
        awake.keep(calls.filter { it.phase == Phase.INCOMING && ringAge(it) < Decide.RING_MAX_MS }
            .map { KeepAwake.Ringing(it.pkg, it.posted) }.toSet())
        // Said once: this ringing notification no longer counts as a call (no card, nothing answered by the flip).
        calls.filter { it.phase == Phase.INCOMING && ringAge(it) >= Decide.RING_MAX_MS && leftovers.add(it.key) }
            .forEach { EventLog.add(this, R.string.log_ring_leftover, appRef(it.pkg), Decide.RING_MAX_MS / 1000) }
        leftovers.retainAll(ringSince.keys)
        // Answered calls: over once nothing of theirs is left and call audio has stopped (after it had time to start),
        // or at once when their call in progress was seen and is gone.
        // Seen in progress by a notification of its own: a repost that goes says nothing about the call.
        answered.entries.forEach { e -> if (!e.value.talked && e.key in shownOngoing) e.setValue(e.value.copy(talked = true)) }
        fun shownFor(owner: String, a: Answered) = calls.any { it.owner == owner && Decide.ofAnswered(it.phase, it.key, a.key) }
        answered.entries.removeIf { (owner, a) -> Decide.answeredOver(age(a), shownFor(owner, a), a.talked, audio) }
        orphan = answered.entries.firstOrNull { (owner, a) ->
            Decide.orphan(age(a), shownFor(owner, a), a.end != null, audio) }?.toPair()

        // Not followed at all: a ringing notification left over from a call long gone (an app frozen while it rang,
        // 12-22 12:28: 7 minutes) and a call Do Not Disturb keeps quiet and out of sight. Followed, they kept the card,
        // the flip and the car from a real call ringing after them (matrix А17, А19).
        dropped.clear()
        val live = calls.filter { c ->
            val beside = Decide.besideCall(audio, orphan?.first == c.owner,
                calls.any { it.phase == Phase.ONGOING && it.owner != c.owner })
            val why = Decide.dropped(c.phase == Phase.INCOMING, ringAge(c), beside) { hiddenByDnd(c) }
            if (why != null) { dropped[c.key] = why; cardAudit(c.key, "hide", why) }
            why == null
        }
        if (live.none { it.phase == Phase.INCOMING }) Ringer.restore(this)   // a ring we silenced is over: the ringer as it was
        val prev = call
        if (live.none { it.key == acting && it.phase == Phase.INCOMING }) acting = null
        val lastAnswered = answered.maxByOrNull { it.value.at }?.key
        val next = CallModel.pick(live.map { it.model }, prev?.key, handled.keys, acting, lastAnswered)
            ?.let { m -> live.first { it.key == m.key } }
        call = next
        waiting = CallModel.waiting(live.map { it.model }, next?.model, handled.keys)?.let { m -> live.first { it.key == m.key } }
        // Once said, it holds for the whole call: the "in call" notification may not say it. Kept by the caller across
        // the gap between the ringing and the in-call notification too (Telegram cancels 203 before it posts 201: for a
        // moment there is no call at all; 12-29 21:0x, bench В6: the video call was taken for a voice call and ended
        // on closing).
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val carried = videoOf?.takeIf { nowMs - it.second < VIDEO_CARRY_MS }?.first
        video = when {
            next != null -> CallModel.isVideo(next.model.snapshot) || (next.phase == Phase.ONGOING &&
                ((video && (prev == null || prev.owner == next.owner)) || next.owner == carried))
            else -> video && orphan != null
        }
        videoOf = when {
            video && next != null -> next.owner to nowMs
            next?.phase == Phase.INCOMING -> null   // a new call that is not one: nothing carried to its answer
            else -> videoOf
        }
        if (next?.key != prev?.key || next?.phase != prev?.phase) {
            if (next == null) EventLog.add(this, R.string.log_call_ended, appRef(prev!!.pkg))
            else {
                val n = next.sbn.notification
                EventLog.add(this, R.string.log_call_state, appRef(next.pkg), Msg(phaseWord(next.phase)),
                    if (next.model.kind == Kind.OTHER_ACCOUNT) Msg(R.string.log_other_account_suffix) else "",
                    fmt(angle), buttons(n), if (next.model.snapshot.callStyleType != null) ", CallStyle" else "")
                seen = if (prev?.phase == Phase.INCOMING && next.phase == Phase.ONGOING && prev.owner == next.owner)
                    FlipPolicy.answered(seen, lid()) else FlipPolicy.start(lid())
            }
        }
        if (next == null && prev != null && orphan?.first == prev.owner) seen = FlipPolicy.answered(seen, lid())
        // The call is over: so is the mark of its screen on the cover — the next call, even one not answered by us (from
        // the car), gets its own (review 2026-12-23).
        if (next == null && orphan == null) {
            if (audioHold.held != null) leadAudit("call_over")
            seen = FlipPolicy.Seen(); routes.clear(); releaseHold(); coverScreenFor = null
        }
        val talking = next?.phase == Phase.ONGOING || (next == null && orphan != null)
        if (!talking) talkSince = 0L else if (talkSince == 0L) talkSince = android.os.SystemClock.elapsedRealtime()
        if (talking) sampleRoute()
        followHold(next?.takeIf { it.phase == Phase.ONGOING }?.owner ?: orphan?.first)
        speakerNow()
        if (!cardFrozen) carScreenOnCover(next)
        if (!cardFrozen) updateCard(next, live)
        if (!cardFrozen && talking) appScreenOnCover(next)
        cardLog.retain(calls.map { it.key }.toSet() + setOfNotNull(CallerCard.current?.key))
        val liveRing = next?.phase == Phase.INCOMING && next.key !in handled && ringAge(next) < Decide.RING_MAX_MS
        val every = when {
            liveRing || waiting != null || CallerCard.current != null -> POLL_MS
            talking || answered.isNotEmpty() || awake.holding -> ROUTE_POLL_MS
            else -> return
        }
        main.postDelayed(poll, Decide.nextLook(every, graceEnds, android.os.SystemClock.elapsedRealtime()))
    }

    /**
     * Our call screen while a call rings on the closed flip. The app's own notification is never hidden: snoozing it
     * (0.3–0.7) lost the app's cancel and update, brought dead calls back as ghosts and kept a new call with the same
     * notification id hidden (on-device stand, 2026-12-16 14:41). On the open phone the app's own notification is there.
     */
    private fun updateCard(next: Call?, calls: List<Call>) {
        val cur0 = CallerCard.current
        val now = android.os.SystemClock.elapsedRealtime()
        graceEnds = 0L
        // Not one we answered / declined (by key: the app may re-post it, 10:57). [calls] are the live ones: no leftover
        // ringing forever, nothing Do Not Disturb hides.
        // Nor one that Telecom says stopped ringing, its notification still up ([telecomRingOver]).
        val ringing = listOfNotNull(next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled }, waiting)
            .firstOrNull { it.key !in overInTelecom }
        // Every other call ringing now gets no card of its own.
        calls.filter { it.phase == Phase.INCOMING && it.key != ringing?.key && it.key != next?.key }
            .forEach { cardAudit(it.key, "hide", if (it.key in handled) "handled" else "another_call") }
        if (cur0?.demo == true && ringing == null) { cardAudit(null, "keep", "demo_card"); return }   // an example on screen: only a real call replaces it
        // A ringing notification that blinks out (withdrawn and posted again) is not the end of the call: keep the
        // screen a moment instead of closing and reopening it (the 10:57 flapping, on either display).
        val (since, waits) = Decide.blink(ringing != null, cur0 != null && !cur0.demo && cur0.key !in handled &&
            Prefs.get(this, Prefs.CARD) && calls.none { it.key == cur0.key }, goneAt, now,
            over = cur0?.key in overInTelecom)
        goneAt = since
        if (waits && cur0 != null) {
            graceEnds = since + Decide.GONE_GRACE_MS
            cardAudit(cur0.key, "keep", "blink_grace", CallerCard.displayId(this, cur0)); return }
        // Between closed and fully open (flex / tent) what is lit counts: opened from closed to 90° is the inner screen.
        // [Decide.card]: only on the closed flip; with the inner display lit nothing of ours.
        val closed = coverClosed()
        val innerLit = litClosed() == false
        val cur = CallerCard.current
        // In the car the phone app's own call screen is on the cover instead ([carScreenOnCover]). The app's own call
        // pop-up on the cover: kept through a lock and a dark cover, dropped in [refresh] once opened
        // ([FlipPolicy.ownPopupStill]). Call waiting on the phone app: it brings its own call screen with the waiting
        // call to the front of the cover, above our card (12-24 00:17, matrix И14). The flip still acts as for any call.
        val verdict = Decide.card(Decide.CardPicture(Prefs.get(this, Prefs.CARD), ringing != null, lidClosed(), closed,
            innerLit, carScreen = ringing != null && carScreenFor == ringing.key,
            appPopup = ringing != null && ringing.key in ownPopup, waitingInApp = ringing != null && phoneCallWaiting(ringing)))
        if (ringing == null) { noRinging(next, cur); return }
        val reason = verdict.name.lowercase()
        when (verdict) {
            Decide.Card.SHOW, Decide.Card.NONE_RINGING -> {}
            Decide.Card.CARD_OFF, Decide.Card.INNER_LIT, Decide.Card.LID_UNKNOWN, Decide.Card.LID_OPEN -> {
                hideCard(ringing.key, reason, "closed" to closed, "innerLit" to innerLit); return }
            Decide.Card.CAR_SCREEN -> { hideCard(ringing.key, reason); return }
            Decide.Card.APP_POPUP -> {
                val importance = ownPopup[ringing.key]
                if (popupLogged.add(ringing.key)) EventLog.add(this, R.string.log_own_popup, appRef(ringing.pkg), importance)
                hideCard(ringing.key, reason, "importance" to importance); return }
            Decide.Card.CALL_WAITING_IN_APP -> {
                if (popupLogged.add(ringing.key)) EventLog.add(this, R.string.log_waiting_in_app, appRef(ringing.pkg))
                hideCard(ringing.key, reason); return }
        }
        // Our card for this call, decided with the app's pop-up rule known: it stays ([appPopsUp]). Not when shown before
        // that (the ranking not there yet): then the rule may still hand the call to the app's pop-up.
        if (ringing.key in popupChecked) cardFor[ringing.key] = android.os.SystemClock.elapsedRealtime()
        cardFrom = ringing.posted
        val cover = true
        // Who and what the card says: an app may post the number first and the name a moment later, under the same key.
        val s = ringing.model.snapshot
        val openOnly = callId(ringing) in openToAnswer
        val says = listOf(s.personName, s.title, s.text.takeIf { CallModel.isAccountTitle(s.title) }, CallModel.isVideo(s),
            ringing.model.kind, ringing.model.answer != null, openOnly)
        if (cur?.key != ringing.key || cur.cover != cover || says != cardSays) {
            cardSays = says
            val reason = if (cur?.key == ringing.key) "updated" else "new"
            try {
                LockscreenCalls.learn(this, ringing.posted, ringing.sbn.notification.channelId)
                val info = CallerCard.infoFrom(this, ringing.model, ringing.sbn.notification, true).copy(cover = cover).let {
                    if (openOnly) it.copy(canAnswer = false, note = getString(R.string.note_open_to_answer)) else it }
                val failed = CallerCard.show(this, if (cur?.key == ringing.key) info.copy(since = cur.since) else info)
                cardAudit(ringing.key, "show", reason, CallerCard.displayId(this, info), failed?.let { "failed:$it" } ?: "started",
                    "openOnly" to openOnly)
            } catch (e: Exception) {
                cardAudit(ringing.key, "hide", "show_failed", null, "failed:${e.javaClass.simpleName}")
                throw e
            }
            EventLog.add(this, when { openOnly -> R.string.log_card_shown_open; cover -> R.string.log_card_shown
                else -> R.string.log_card_shown_inner }, appRef(ringing.pkg))
        } else cardAudit(ringing.key, "keep", "unchanged", CallerCard.displayId(this, cur))
    }

    private val cameBack = mutableMapOf<String, Int>()   // ringing call → how often its card was put back on top
    private val uncover = Runnable { safe { putCardBack() } }

    /**
     * Our card screen is no longer on top ([CardActivity]): looked at once that has settled — or at once, when the screen
     * over it is the ringing messenger's own. That is its full-screen call screen, which Android starts again when the
     * messenger posts its ringing notification anew (a "blink"; research 12-29: the keyguard occluded by our card makes it a
     * launch on the cover, and it lands there because the messenger's task already is). The power key starts no screen of
     * an app, so a cover put to sleep is never lit again by this; it waits the settle time as before.
     */
    fun cardCovered() {
        main.removeCallbacks(uncover); main.removeCallbacks(lookOver)
        coveredAt = System.currentTimeMillis(); looks = 0
        main.postDelayed(uncover, Decide.COVERED_SETTLE_MS)
        if (InFront.allowed(this)) main.postDelayed(lookOver, Decide.COVERED_LOOK_MS)
    }

    private var coveredAt = 0L
    private var looks = 0
    private val lookOver: Runnable = Runnable { safe {
        val info = CallerCard.current?.takeIf { it.screen && !it.demo } ?: return@safe
        // The app whose screen it would be: the one that posted the ringing notification (the test messenger posts for
        // the apps it imitates; its key is "user|package|id|tag|uid")
        val pkg = call?.takeIf { it.key == info.key }?.posted ?: info.key?.split('|')?.getOrNull(1) ?: info.pkg
        // Usage events are stamped by the wall clock as our pause was: a little slack for the two stamps
        if (InFront.now(this, pkg, coveredAt - Decide.COVERED_LOOK_MS)) {
            main.removeCallbacks(uncover)
            android.util.Log.i("FlipCalls", "the messenger's own call screen came over the card: put back at once")
            putCardBack()
        } else if (++looks < Decide.COVERED_SETTLE_MS / Decide.COVERED_LOOK_MS - 1) main.postDelayed(lookOver, Decide.COVERED_LOOK_MS)
    } }

    /** Another app's window over the card of a ringing call: the card goes back on top ([Decide.comeBack]). */
    private fun putCardBack() {
        refresh()   // only a card still wanted: the flip closed, its call ringing
        val info = CallerCard.current?.takeIf { it.screen && !it.demo } ?: return
        val key = info.key?.takeIf { it in ringingKeys } ?: return   // not while it waits out a blink
        val times = cameBack[key] ?: 0
        if (!Decide.comeBack(CardActivity.onTop(), CallerCard.cover(this)?.state, times)) return
        cameBack[key] = times + 1
        val failed = CallerCard.raise(this)
        cardAudit(key, "show", "covered", CallerCard.displayId(this, info), failed?.let { "failed:$it" } ?: "started",
            "times" to times + 1)
        android.util.Log.i("FlipCalls", "card put back over another window (${times + 1} of ${Decide.COVERED_MAX})")
    }

    private val startedAgain = mutableMapOf<String, Int>()   // ringing call → how often its card was started anew

    /**
     * The card is up but the system never showed it ([CardActivity]: no entrance, no focus): it is started anew, as a new
     * window the system shows — at most [Decide.SHOWN_RETRY_MAX] times a ring.
     */
    fun cardNotShown(card: CardActivity) {
        val info = CallerCard.current?.takeIf { it.screen && !it.demo } ?: return
        val key = info.key?.takeIf { it in ringingKeys } ?: return
        val times = startedAgain[key] ?: 0
        if (times >= Decide.SHOWN_RETRY_MAX) return
        startedAgain[key] = times + 1
        card.finish()
        val failed = CallerCard.raise(this)
        cardAudit(key, "show", "not_shown", CallerCard.displayId(this, info), failed?.let { "failed:$it" } ?: "started",
            "times" to times + 1)
        android.util.Log.i("FlipCalls", "the card was not shown by the system: started again (${times + 1} of ${Decide.SHOWN_RETRY_MAX})")
    }

    /** Why calls ringing now were dropped before the card was decided (see [refresh]). */
    private val dropped = mutableMapOf<String, String>()

    /** No call rings that our card could be for: it goes; said for the call followed, or the one the card was up for. */
    private fun noRinging(next: Call?, up: CallerCard.Info?) {
        val key = next?.key ?: up?.key
        if (key == null && up == null) { CallerCard.hide(this); return }   // nothing rang, nothing up: no decision
        hideCard(key, dropped[key] ?: when {
            key in overInTelecom && key !in handled -> "telecom_disconnected"
            next == null -> "call_gone"
            next.phase == Phase.ONGOING -> "call_in_progress"
            next.key in handled -> "handled"
            else -> "call_gone"
        })
    }

    /** Closed, for what goes on the cover: between closed and fully open (flex / tent) what is lit counts. */
    private fun coverClosed(): Boolean? = Decide.coverClosed(angle, lidClosed(), litClosed())

    /** The ringing call of the phone app whose own call screen went on the cover for the car ([carScreenOnCover]). */
    private var carScreenFor: String? = null

    /**
     * In a car on the closed flip the phone app's ringing call gets its own call screen on the cover, so that the car's
     * Answer button, which starts that very screen, finds it there and answers ([FlipPolicy.carRingScreen]; left alone,
     * the start goes to the closed inner display and is dropped). Once per call, whatever the
     * card setting: it is about the car's button, not our card, which stays away for that call ([updateCard]). Not for
     * call waiting: the app's screen is in front already (И14). Not when its screen is in front for this call already.
     */
    private fun carScreenOnCover(next: Call?) {
        val c = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled }
        if (c == null) { carScreenFor = null; return }
        if (!Decide.carScreen(carScreenFor == c.key, phoneCallWaiting(c), c.pkg in PHONE,
                Accessories.car(this), coverClosed(), litClosed() == false)) return
        val n = c.sbn.notification
        val intent = n.fullScreenIntent ?: n.contentIntent ?: return
        carScreenFor = c.key
        if (InFront.now(this, c.posted, c.sbn.postTime)) return
        main.post { if (openScreen(c, intent, onCover = true, by = "car")) EventLog.add(this, R.string.log_car_ring_screen, appRef(c.pkg)) }
    }

    /**
     * A call screen put on the cover: the app, the flip's edge and the answer (when it was answered; null: not by us). Once
     * per answer and closing. Not per app and closing: a second call answered on the cover with the flip not moved in
     * between got no screen (bench 12-23 09:06, after a call at 09:06:07). Not per notification either: Telegram posts its
     * call in progress under a new key 0.3 s after it withdraws the ringing one (12-22 22:04).
     */
    private data class CoverMark(val owner: String, val edge: Int, val answer: Long?)
    private var coverScreenFor: CoverMark? = null

    /**
     * A call in progress on the closed flip: the messenger's own call screen on the cover — its timer, its speaker, mute
     * and end buttons — never one of Flip Calls (the user, 12-22: "show the app's own call, not a screen of ours"). Opened once
     * per call and closing: as soon as the call is on if it was answered on the cover; once the flip has been still for
     * [COVER_SCREEN_SETTLE_MS] if it was closed during the call (kept on the speaker or Bluetooth). Followed by app, not by
     * notification: Telegram withdraws its ringing notification 0.3 s before it posts the call in progress (12-22 22:04,
     * the screen was never opened). Not when its screen is in front already (Telegram opens its own). Regular calls too:
     * the dialer does not bring its call screen up by itself (12-23 08:18). When: [FlipPolicy.coverScreen].
     */
    private fun appScreenOnCover(next: Call?) {
        val c = next ?: return
        val a = answered[c.owner]
        val mark = CoverMark(c.owner, edgeGen, a?.at)
        if (coverScreenFor == mark) return
        val onCover = a != null && a.onCover && a.at >= lastEdgeAt
        if (!FlipPolicy.coverScreen(c.phase, lidClosed() == true, litClosed() == false, onCover,
                android.os.SystemClock.elapsedRealtime() - lastEdgeAt, COVER_SCREEN_SETTLE_MS)) return
        coverScreenFor = mark
        // Its screen already up for this call (Telegram opens its own): not twice. One from before the call does not count.
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val since = a?.let { System.currentTimeMillis() - (elapsed - it.rang) } ?: c.sbn.postTime
        if (InFront.now(this, c.posted, since)) return
        val intent = c.sbn.notification.contentIntent ?: c.sbn.notification.fullScreenIntent ?: return
        val by = if (onCover) a?.by ?: "other" else "close"
        main.post { if (openScreen(c, intent, onCover = true, by = by)) EventLog.add(this, R.string.log_opened_call_screen_cover, appRef(c.pkg)) }
    }

    private fun snapshot(sbn: StatusBarNotification): CallModel.Snapshot {
        val n = sbn.notification
        val x = n.extras
        val style = x.getString("android.template") == "android.app.Notification\$CallStyle"
        @Suppress("DEPRECATION")
        val person = if (Build.VERSION.SDK_INT >= 33) x.getParcelable(EXTRA_CALL_PERSON, Person::class.java)
            else x.getParcelable(EXTRA_CALL_PERSON) as? Person
        return CallModel.Snapshot(
            pkg = appOf(sbn), apart = Identity.owner(sbn.packageName, appOf(sbn)).takeIf(Identity::isImitation), key = sbn.key, tag = sbn.tag, channel = n.channelId, category = n.category,
            ongoing = (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0,
            fullScreen = n.fullScreenIntent != null,
            callStyleType = if (style) x.getInt(EXTRA_CALL_TYPE, 0) else null,
            hasAnswerIntent = pending(x, EXTRA_ANSWER_INTENT) != null,
            hasDeclineIntent = pending(x, EXTRA_DECLINE_INTENT) != null,
            hasHangUpIntent = pending(x, EXTRA_HANG_UP_INTENT) != null,
            actions = n.actions.orEmpty().map { CallModel.Action(it.title?.toString().orEmpty(), it.actionIntent?.isActivity == true) },
            title = x.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = x.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            personName = person?.name?.toString(),
            postTime = sbn.postTime,
            video = x.getBoolean("android.callIsVideo"),
        )
    }

    // ---- flip ---------------------------------------------------------------------------------------------------

    private fun lid(): FlipPolicy.Lid? = when (lidClosed()) {
        true -> FlipPolicy.Lid.CLOSED
        false -> FlipPolicy.Lid.OPEN
        null -> null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (testAngle && Prefs.test(this)) return   // a test gives the angle
        if (testAngle) TestLease.check(this)   // its lease ran out before its alarm came: the hinge again
        hingeAt(event.values[0])
    }

    /** The hinge at [a] degrees, from the sensor or from a test: the one way an angle gets in. */
    private fun hingeAt(a: Float) = safe { onAngle(a) }

    /** The last fully open or closed angle of the real hinge, for the next start: a test's is not kept. */
    private fun saveAngle(a: Float) { if (!testAngle) Prefs.setLastAngle(this, a) }

    /** Test hook: another app's channels, as the listener sees them. */
    fun logChannels(pkg: String) = safe {
        val chs = try { getNotificationChannels(pkg, android.os.Process.myUserHandle()) } catch (e: Exception) {
            EventLog.add(this, R.string.log_channels_failed, pkg, e.javaClass.simpleName, e.message?.take(120)); return@safe }
        for (ch in chs) EventLog.add(this, R.string.log_channel, pkg, ch.id, ch.name, ch.importance, ch.lockscreenVisibility)
    }

    private val heldForTest by lazy { KeepAwake(this) }
    /** Test hook: [pkg] kept awake as while its call rings (an empty name lets it go), apart from the real calls. */
    fun testAwake(pkg: String) = safe {
        heldForTest.keep(if (pkg.isEmpty()) emptySet() else setOf(KeepAwake.Ringing(pkg, pkg))) }

    private var testAngle = false   // the angle comes from a test, not from the hinge sensor
    private val traceToken = Any()  // the angles of a test's trace still to come

    /**
     * Test mode is over: nothing about a test imitation is kept. What is kept by notification key goes with its
     * notification, no longer followed, at the next look.
     */
    fun forgetImitations() = safe {
        answered.keys.removeAll(Identity::isImitation)
        if (orphan?.first?.let(Identity::isImitation) == true) orphan = null
        if (holdFor?.let(Identity::isImitation) == true) releaseHold()
        if (routed?.c?.owner?.let(Identity::isImitation) == true) releaseTelecom()
        if (coverScreenFor?.owner?.let(Identity::isImitation) == true) coverScreenFor = null
    }

    /** Test hook (adb, DUMP): the hinge at [a] degrees, or back to the real sensor when [a] is null. */
    fun simulate(a: Float?) {
        main.removeCallbacksAndMessages(traceToken)
        if (a == null) {
            if (!testAngle) return
            testAngle = false; flip = flip.copy(angle = Float.NaN, settled = null)   // real state: from the displays, until
            stopSensor(); startSensor()   // the sensor reports the real angle right after registering
            // 12-18 10:47: left unknown after a test, the call channels stayed visible until the next call came.
            return
        }
        testAngle = true
        hingeAt(a)
    }

    /**
     * Test hook (adb, DUMP): the hinge as in [points] (ms from now, degrees), on the app's own handler — a flip opened or
     * closed with the timing of a real one. A new angle or trace, the sensor given back or test mode's end drops the rest.
     */
    fun trace(points: List<Pair<Long, Float>>) {
        main.removeCallbacksAndMessages(traceToken)
        testAngle = true
        val start = android.os.SystemClock.uptimeMillis()
        android.util.Log.i("FlipCalls", "test trace: ${points.size} angles over ${points.last().first} ms")
        points.forEachIndexed { i, (ms, deg) ->
            main.postAtTime({
                if (!Prefs.test(this)) { TestLease.check(this); return@postAtTime }
                hingeAt(deg)
                if (i == points.lastIndex) android.util.Log.i("FlipCalls", "test trace: done")
            }, traceToken, start + ms)
        }
    }

    private fun onAngle(a: Float) {
        val t = android.os.SystemClock.elapsedRealtime()
        val r = Decide.report(flip, a, t, ::litClosed)
        flip = r.hinge
        val now = r.lid
        // The lock screen and the card follow the hinge being shut and what is lit, and either may change between
        // edges: opened half from closed, the inner display lights while the hinge still reads shut, and the hinge
        // leaves 15° a moment later (12-29 21:19: then nothing followed, the call's banner stayed hidden on the lit
        // inner screen, matrix А8, Б6). Followed on every report, not only on an edge.
        val lockNow = lockClosedNow()
        if (lockNow != null && lockNow != lockClosed) {
            syncLockscreen()
            if (call != null || CallerCard.current != null) refresh()
        }
        if (r.turn == Decide.Turn.SETTLING) {
            // Right after registering: the current state, not a movement. Note it, act on nothing.
            if (now != null) saveAngle(a)
            if (now != null) syncLockscreen()   // started with a stale saved angle: the channels follow the real one
            if (call != null) seen = FlipPolicy.start(now)
            auditFlipState()
            refresh()
            return
        }
        auditFlipState()
        if (r.turn != Decide.Turn.EDGE || now == null) return
        saveAngle(a)
        syncLockscreen()   // closed: the apps' call banners off the lock screen; open: back
        val edgeAt = t
        lastEdgeAt = edgeAt
        val gen = ++edgeGen
        acting = null   // a new movement: whatever the last one was doing is over
        // What it had not pressed yet it never will: the call is not answered or declined, and gets its card again
        // (matrix И10: opened and closed again before Answer was pressed, it rang on with no card).
        handled.keys.removeAll(unpressed); unpressed.clear()
        showing = null
        // Open: the speaker is let go, the messenger leads its call audio again (the earpiece at the ear). The car or
        // Bluetooth stays: let go, the call would drop to the earpiece and closing again would end a call of the car.
        if (now == FlipPolicy.Lid.OPEN && audioHold.onSpeaker()) { leadAudit("opened"); releaseHold() }
        if (now == FlipPolicy.Lid.OPEN) followTelecom()   // the same for a call Telecom routes: its speaker let go
        // Decide on the call as it is now, but act before any card changes.
        cardFrozen = true
        try { refresh() } finally { cardFrozen = false }
        val c = call ?: run { orphanOnLid(now, edgeAt); refresh(); return }
        val keep = if (c.phase == Phase.ONGOING && now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
        // Only a call the user could have seen, one not kept out of sight, never an emergency call ([Decide.edge]).
        val v = Decide.edge(c.phase, now, seen, Prefs.get(this, Prefs.ANSWER), Prefs.get(this, Prefs.HANG_UP), keep,
            ringSince[c.key], flip.moveStart, { hiddenByDnd(c) }, { emergency(c) })
        seen = v.seen
        val act0 = v.policy
        val act = v.act
        if (v.why == "came_while_moving") EventLog.add(this, R.string.log_came_while_moving, appRef(c.pkg))
        if (v.why == "emergency") EventLog.add(this, R.string.log_emergency_kept, appRef(c.pkg))
        flipAudit(c.key, now, c.phase, act0, act, v.why)
        val phone = c.pkg in PHONE
        // Regular calls: Motorola answers / ends them itself; we step in only if it has not after a moment.
        val wait = if (phone) PHONE_GRACE_MS else 0L
        when (act) {
            FlipPolicy.Act.ANSWER -> {
                claim(c.key)   // no stand-in card for it
                acting = c.key
                main.postDelayed({ if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING)) answerVerified(c, 0, gen)
                    else { flipAudit(c.key, now, c.phase, act0, FlipPolicy.Act.NONE, "no_longer_ringing")
                        if (phone) EventLog.add(this, R.string.log_motorola_answered, appRef(c.pkg)); acted(c) } }, wait)
            }
            FlipPolicy.Act.DECLINE -> {
                claim(c.key)
                acting = c.key
                main.postDelayed({ if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING)) decline(c, Msg(R.string.log_did_decline_close), by = "close")
                    else flipAudit(c.key, now, c.phase, act0, FlipPolicy.Act.NONE, "no_longer_ringing")
                    acted(c) }, wait)   // another call still ringing gets its card now
            }
            FlipPolicy.Act.HANG_UP -> { coverScreenFor = CoverMark(c.owner, gen, answered[c.owner]?.at)   // being ended: its call screen not put on the cover
                main.postDelayed({ if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.ONGOING)) hangUp(c, Msg(R.string.log_did_hang_up_close))
                    else flipAudit(c.key, now, c.phase, act0, FlipPolicy.Act.NONE, "no_longer_in_call") }, wait) }
            FlipPolicy.Act.KEPT -> kept(c.pkg, keep)
            FlipPolicy.Act.NONE -> {}
        }
        refresh()
        // On a closed flip the call screen of the dialer does not come up by itself: open it once the flip is open.
        if (phone && now == FlipPolicy.Lid.OPEN) main.postDelayed({ if (gen == edgeGen) showCallScreen() }, wait + 600)
    }

    /**
     * An incoming-shaped notification of an app whose call we just answered, under another key, is that call reposted
     * (WhatsApp 15:31) — unless the app already shows the answered call in progress (then it is call waiting).
     */
    private fun repostAsOngoing(c: Call, audio: Boolean, shownOngoing: Set<String>): Call {
        val a = answered[c.owner] ?: return c
        val same = CallModel.sameCaller(a.caller, CallModel.caller(c.model.snapshot, c.model.kind))
        if (!Decide.repost(c.phase, c.key, a.key, age(a), audio, c.owner in shownOngoing, same, c.key in takenAsRepost)) return c
        takenAsRepost += c.key
        val m = c.model
        return c.copy(model = m.copy(phase = Phase.ONGOING, hangUp = m.hangUp ?: m.decline ?: CallModel.STYLE))
    }

    /** Flip Calls leads the call audio only while the flip is closed: it lets go when the flip opens and when the call ends. */
    private fun releaseHold() {
        holdFor = null
        if (audioHold.held == null) return
        audioHold.release()
        actAudit(holdKey, "earpiece", if (lidClosed() == false) "open" else "other", to = "app")
        EventLog.add(this, R.string.log_audio_released)
    }

    /**
     * A call's audio is on. While Flip Calls itself leads the call audio ([CallAudio]) the mode is its own, so then the
     * messenger's call counts as on while call audio is being recorded (all of them record VOICE_COMMUNICATION).
     */
    private fun inCallAudio(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (audioHold.held != null) return try {
            am.activeRecordingConfigurations.any { it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION }
        } catch (_: Exception) { true }
        return am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
    }

    /**
     * An emergency call: Flip Calls never ends it (matrix В9). Told by its number as the phone app's notification shows
     * it (the call's person link, title or text), or by the name Android gives an emergency number, which is what the
     * dialer shows instead of the digits ("Číslo tísňové linky", "Emergency number": Android's own string
     * emergency_call_dialog_number_for_display, 12-24 13:07 — the digits were nowhere, and closing ended a call from 112
     * on the bench). In the phone's language, Flip Calls' and English. A messenger's call never is one.
     */
    private fun emergency(c: Call): Boolean {
        if (c.pkg !in PHONE) return false
        val tm = getSystemService(android.telephony.TelephonyManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val person = if (Build.VERSION.SDK_INT >= 33) c.sbn.notification.extras.getParcelable(EXTRA_CALL_PERSON, Person::class.java)
            else c.sbn.notification.extras.getParcelable(EXTRA_CALL_PERSON) as? Person
        val s = c.model.snapshot
        if (FlipPolicy.emergencyByName(listOfNotNull(s.title, s.personName, person?.name?.toString()), emergencyNames())) return true
        return listOfNotNull(person?.uri?.substringAfter(':'), s.title, s.text, s.personName)
            .map { t -> t.filter { it.isDigit() || it == '+' } }.filter { it.length in 2..15 }
            .any { n -> try { tm.isEmergencyNumber(n) } catch (_: Exception) { false } }
    }

    /** Android's name for an emergency number, in the phone's language, Flip Calls' and English (see [emergency]). */
    @android.annotation.SuppressLint("DiscouragedApi")   // a string of Android itself: no R field for it, nothing of ours to shrink
    private fun emergencyNames(): Set<String> {
        val sys = android.content.res.Resources.getSystem()
        val id = sys.getIdentifier("emergency_call_dialog_number_for_display", "string", "android")
        if (id == 0) return emptySet()
        fun inLocale(l: java.util.Locale) = try {
            createConfigurationContext(android.content.res.Configuration(sys.configuration).apply { setLocale(l) }).resources.getString(id)
        } catch (_: Exception) { null }
        return setOfNotNull(try { sys.getString(id) } catch (_: Exception) { null }, try { resources.getString(id) } catch (_: Exception) { null },
            inLocale(java.util.Locale.ENGLISH))
    }

    /**
     * A ringing call of the phone app shown in its notification of the call in progress: call waiting. A new call alone
     * comes on the incoming-call channel with a full-screen intent; the waiting one on the ongoing-call channel without
     * (12-24 00:17: "Příchozí hovor…" on phone_ongoing_call, fullscreenIntent=null, ONGOING_EVENT).
     */
    private fun phoneCallWaiting(c: Call): Boolean = c.sbn.notification.let { n ->
        FlipPolicy.phoneCallWaiting(c.pkg in PHONE, c.phase == Phase.INCOMING, n.fullScreenIntent != null,
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0, n.channelId) }

    /** The flip moved while the only call is one we answered that has no notification (see [Orphan]). */
    private fun orphanOnLid(now: FlipPolicy.Lid, edgeAt: Long) {
        val (owner, a) = orphan ?: return
        val pkg = Identity.appIn(owner)
        // Over already — unless just answered: the call audio needs a moment to start ([ORPHAN_SETTLE_MS]).
        if (!inCallAudio() && age(a) > Decide.ORPHAN_SETTLE_MS) { answered.remove(owner); orphan = null; return }
        val keep = if (now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
        val (act, next) = FlipPolicy.onLid(Phase.ONGOING, now, seen,
            FlipPolicy.Ctx(Prefs.get(this, Prefs.ANSWER), Prefs.get(this, Prefs.HANG_UP), keep != null))
        seen = next
        flipAudit(a.key, now, Phase.ONGOING, act, act, keep?.takeIf { act == FlipPolicy.Act.KEPT }?.name?.lowercase())
        when (act) {
            FlipPolicy.Act.HANG_UP -> { answered.remove(owner); orphan = null
                send(pkg, a.end ?: return, Msg(R.string.log_did_hang_up_orphan), Msg(R.string.log_how_decline_incoming), a.key, "end", "close") }
            FlipPolicy.Act.KEPT -> kept(pkg, keep)
            else -> {}
        }
    }

    private val dndLogged = mutableSetOf<String>()   // ringing calls already logged as hidden by Do Not Disturb

    /**
     * Once per ringing call, when it is first seen: does Android pop up the app's own call notification now
     * ([FlipPolicy.appPopsUp])? Decided then and kept: a pop-up Android did not show when the call came does not come
     * later, on an unlock — dropping our card then would leave no call screen at all. The importance is the
     * notification's ranking, i.e. what Android decided with, not the channel as we last set it: our change to the
     * default dialer's channel is dropped without an error. Logged when it keeps the card away ([updateCard]).
     * Looked at again until its ranking is there (a call found by the poll may come before it). A blink of its
     * notification asks again: see [Decide.PopUps].
     */
    private fun appPopsUp(c: Call) {
        val r = Ranking()
        val found = try { currentRanking?.getRanking(c.key, r) == true } catch (_: Exception) { false }
        if (!found) return   // its ranking not there yet: at the next look (within a second)
        popupChecked += c.key
        // Our card was up for this call already: it stays. The app's pop-up may not be there to stand in for it — the
        // card came up before the ranking did, or after a lock or a dark cover, and the app's notification blinked out
        // and back since (review 12-23: else the card goes and no call screen is left).
        cardFor.entries.removeIf { android.os.SystemClock.elapsedRealtime() - it.value > CARD_STAYS_MS }
        if (c.key in cardFor || popUps.without(c.key, callId(c))) return
        val channel = c.sbn.notification.channelId
        val loud = c.pkg in PHONE || LockscreenCalls.keptLoud(this, c.posted, channel)   // read before learn() lowers it
        LockscreenCalls.learn(this, c.posted, channel)   // for the next call (Telegram's new channels)
        // With the inner display of the shut phone woken by an app, a new pop-up may be where nobody sees it: the card.
        // A call that popped up before (its notification blinked out and is back) pops up again where it did. That call,
        // not the next one on its key: the next caller on the dialer's one key, within [CARD_BLINK_MS] of the last, was
        // taken for the last one back, the inner display woken or not (matrix О29).
        val lit = interactive() && seenLit[c.key] != false && (popUps.with(c.key, callId(c)) || !innerWoken())
        val popsUp = FlipPolicy.appPopsUp(lockClosedNow(), locked(), lit, r.importance, loud)
        if (popsUp) ownPopup[c.key] = r.importance
        popUps.decided(c.key, callId(c), popsUp)
    }

    private fun innerWoken() = Decide.wokenInner(
        getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state, Decide.shut(flip))

    /** Calls our card was shown for, and when: within [CARD_STAYS_MS] the app's pop-up rule is not taken for them again. */
    private val cardFor = mutableMapOf<String, Long>()
    /** Whether the screen was lit when each ringing call was first seen. */
    private val seenLit = mutableMapOf<String, Boolean>()

    private fun interactive() = getSystemService(android.os.PowerManager::class.java)?.isInteractive != false

    /**
     * Do Not Disturb keeps this ringing call quiet and its call screen away (the notification does not match the
     * interruption filter, and the settings suppress full-screen intents for such notifications) — as for the
     * messenger's own call screen, so for ours: no card lighting up the cover, and the flip neither answers nor
     * declines a call the user was never shown (opened to look at the time, it would have answered it).
     */
    private fun hiddenByDnd(c: Call): Boolean {
        val r = Ranking()
        val found = try { currentRanking?.getRanking(c.key, r) == true } catch (_: Exception) { false }
        val hidden = Decide.dndHidden(found, r.matchesInterruptionFilter(), r.suppressedVisualEffects)
        if (hidden && dndLogged.add(c.key)) EventLog.add(this, R.string.log_dnd_hidden, appRef(c.pkg))
        return hidden
    }

    private fun kept(pkg: String, keep: Route?) =
        EventLog.add(this, R.string.log_kept, appRef(pkg), keep?.let { Msg(it.label) } ?: "?")

    private fun stillThe(c: Call, phase: Phase) = call?.let {
        it.phase == phase && when {
            c.pkg in PHONE -> it.key == c.key && it.sbn.notification.`when` == c.sbn.notification.`when`
            phase == Phase.INCOMING -> it.key == c.key
            else -> it.key == c.key || it.owner == c.owner
        }
    } == true

    /**
     * Presses Answer once the inner display is on, then checks that the call was really picked up, and tries again.
     * 2026-12-16 13:35: Signal's Answer opens its call screen; pressed while Motorola was still switching displays,
     * Android dropped the start ("Cannot launch … on default display") and the call kept ringing.
     */
    private fun answerVerified(c: Call, attempt: Int, gen: Int) {
        val dm = getSystemService(DisplayManager::class.java)
        fun innerOn() = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
        fun valid() = gen == edgeGen && lidClosed() == false && stillThe(c, Phase.INCOMING)   // closed again: stop
        val start = android.os.SystemClock.elapsedRealtime()
        val go = object : Runnable {
            override fun run() {
                if (!valid()) { if (gen == edgeGen) acted(c); return }
                if (!innerOn()) {
                    if (android.os.SystemClock.elapsedRealtime() - start < 3_000) main.postDelayed(this, 100)
                    else giveBack(c, Msg(R.string.log_inner_off), "inner_off", "open")
                    return
                }
                val cur = call ?: return
                whenShown(cur, ::valid, gone = { if (gen == edgeGen) acted(c) }) {
                    if (!answer(cur, opened = true, by = "open")) { acted(c); return@whenShown }
                    main.postDelayed({
                        if (!valid()) { if (gen == edgeGen) acted(c); return@postDelayed }
                        if (attempt < 2) {
                            EventLog.add(this@CallListener, R.string.log_retry, appRef(cur.pkg))
                            answerVerified(cur, attempt + 1, gen)
                        } else giveBack(cur, Msg(R.string.log_never_accepted), "never_accepted", "open")
                    }, VERIFY_MS)
                }
            }
        }
        main.post(go)
    }

    /** Answering did not take: let the user answer by hand (the app's own call screen; ours again if the flip closes). */
    private fun giveBack(c: Call, why: Msg, code: String, by: String) {
        actAudit(c.key, "answer", by, "failed:$code")
        EventLog.add(this, R.string.log_app_msg, appRef(c.pkg), why)
        handled.remove(c.key)
        unpressed -= c.key
        if (acting == c.key) acting = null
        answered.remove(c.owner)   // it is ringing again: a card, the usual ringing rules
        if (holdFor == c.owner) releaseHold()
        if (routed?.c?.owner == c.owner) releaseTelecom()
        refresh()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---- actions ------------------------------------------------------------------------------------------------

    /** Opens the calling app's own call screen (its notification's full-screen or tap action), over the lock screen. */
    private fun showCallScreen(what: Int = R.string.log_opened_call_screen, onCover: Boolean = false) {
        val c = call ?: return
        val intent = screenIntent(c) ?: return
        if (openScreen(c, intent, onCover, by = "open")) EventLog.add(this, what, appRef(c.pkg))
    }

    /** The app's own call screen: its full-screen intent, else its tap action. */
    private fun screenIntent(c: Call): PendingIntent? = c.sbn.notification.let { it.fullScreenIntent ?: it.contentIntent }

    private fun openScreen(c: Call, intent: PendingIntent, onCover: Boolean = false, by: String): Boolean = try {
        val o = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 34) o.setPendingIntentBackgroundActivityStartMode(
            if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
            else @Suppress("DEPRECATION") ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        // On the closed phone the cover, named: left to Android the screen goes to the inner display, which is off,
        // and the start is dropped ("Cannot launch … on default display", 2026-12-21).
        if (onCover) CallerCard.cover(this)?.let { o.setLaunchDisplayId(it.displayId) }
        intent.send(this, 0, null, null, null, null, o.toBundle())
        actAudit(c.key, "open_screen", by)
        true
    } catch (e: Exception) {
        actAudit(c.key, "open_screen", by, "failed:${e.javaClass.simpleName}")
        EventLog.add(this, R.string.log_call_screen_failed, appRef(c.pkg), e.javaClass.simpleName)
        false
    }

    private fun locked() = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /** The call whose own screen we wait for before pressing Answer (one wait per call). */
    private var showing: String? = null

    /**
     * Runs [then], which presses Answer, once the app can take the call. On a locked phone an Answer that goes to a
     * screen of the app (Telegram's) must find that app on screen, see [InFront]: its call screen (shown over the lock
     * screen) is opened first and Answer waits until it is in front, then [SHOWN_MARGIN_MS] more. Not in front within
     * [SHOW_WAIT_MS]: the call screen stays for the user and nothing is pressed (pressing would crash Telegram and lose
     * the call). No usage access: Answer [SHOW_GUESS_MS] after opening the screen. [valid] false (the flip moved, the
     * call is gone): stop and run [gone].
     */
    private fun whenShown(c: Call, valid: () -> Boolean, gone: () -> Unit, fromCard: Boolean = false, by: String = "open",
                          then: () -> Unit) {
        val answer = c.model.answer?.let { intentOf(c, it, decline = false) }
        val screen = screenIntent(c)
        val cover = fromCard && lidClosed() == true
        // On the closed phone always the app's screen first, unlocked too: Android starts nothing on the dark inner
        // display, and an Answer that is a screen needs its app shown (matrix А3а).
        // A regular call needs no screen at all: Android's call service takes it (from the card, and on opening too).
        if (!Decide.screenFirst(telecomAnswers(c), locked(), cover, answer?.isActivity == true, screen != null) || screen == null) {
            then(); return }
        showing = c.key
        fun finish() { if (showing == c.key) showing = null; if (valid()) then() else gone() }
        if (InFront.now(this, c.posted)) { main.postDelayed({ finish() }, SHOWN_MARGIN_MS); return }
        // On the closed phone a guess is no good: pressed with the screen not up, Answer does nothing (the dialer) or
        // costs Telegram the microphone. Without usage access, say to open the phone instead.
        if (cover && !InFront.allowed(this)) { showing = null; openToAnswer += callId(c); giveBack(c, Msg(R.string.log_no_usage_cover), "no_usage_cover", by); return }
        if (!openScreen(c, screen, onCover = cover, by = by)) {
            showing = null
            // Not opened: on the closed phone never pressed blind (Telegram would lose the call), say to open the phone.
            if (cover) { openToAnswer += callId(c); Prefs.setCoverRefused(this, c.posted, true); giveBack(c, Msg(R.string.log_screen_not_on_cover), "screen_not_on_cover", by) } else then()
            return
        }
        if (!InFront.allowed(this)) {
            EventLog.add(this, R.string.log_screen_guess, appRef(c.pkg), SHOW_GUESS_MS)
            main.postDelayed({ finish() }, SHOW_GUESS_MS)
            return
        }
        EventLog.add(this, R.string.log_screen_first, appRef(c.pkg))
        val start = android.os.SystemClock.elapsedRealtime()
        main.post(object : Runnable {
            override fun run() {
                if (!valid()) { if (showing == c.key) showing = null; gone(); return }
                val took = android.os.SystemClock.elapsedRealtime() - start
                if (InFront.now(this@CallListener, c.posted)) {
                    if (cover) Prefs.setCoverRefused(this@CallListener, c.posted, false)
                    EventLog.add(this@CallListener, R.string.log_screen_shown, appRef(c.pkg), took)
                    main.postDelayed({ finish() }, SHOWN_MARGIN_MS)
                } else if (took < SHOW_WAIT_MS) main.postDelayed(this, SHOW_POLL_MS)
                else {
                    if (showing == c.key) showing = null
                    // On the closed phone the app's screen did not come up on the cover (Motorola keeps apps that are
                    // not allowed there off it): our card comes back, saying that opening the phone answers.
                    if (cover) { openToAnswer += callId(c); Prefs.setCoverRefused(this@CallListener, c.posted, true); giveBack(c, Msg(R.string.log_screen_not_on_cover), "screen_not_on_cover", by) }
                    else giveBack(c, Msg(R.string.log_screen_not_shown), "screen_not_shown", by)
                }
            }
        })
    }

    /** Answer / Decline pressed on our card, for the call with [key] (ignored if that call is gone or another one). */
    fun fromCard(key: String?, answer: Boolean) = safe {
        val by = "card"
        val c = call?.takeIf { it.phase == Phase.INCOMING && (key == null || it.key == key) }
            ?: waiting?.takeIf { key == null || it.key == key } ?: run {
            actAudit(key, if (answer) "answer" else "decline", by, "failed:call_gone")
            hideCard(key, "card_call_gone"); EventLog.add(this, R.string.log_card_call_gone); return@safe
        }
        val gen = edgeGen
        // Ours goes first: if Answer cannot be pressed here, the card that says to open the phone comes back at once.
        hideCard(c.key, if (answer) "answer_pressed" else "decline_pressed")
        if (answer) {
            if (showing == c.key) return@safe   // already waiting for its own screen: one press is enough
            acting = c.key   // no card for another ringing call until this one is picked up
            claim(c.key)   // nor ours again for it while its screen comes up
            // A call waiting during another call is no longer [waiting] once handled: it counts while it still rings.
            whenShown(c, { gen == edgeGen && (stillThe(c, Phase.INCOMING) || c.key in ringingKeys) },
                gone = { if (gen == edgeGen) acted(c) }, fromCard = true, by = by) {
                // Not taken on the closed flip (Signal's opens a screen; the dialer's never comes up): the card comes
                // back saying to open the phone, not with the same Answer again.
                fun failed() { if (lidClosed() == true) openToAnswer += callId(c); giveBack(c, Msg(R.string.log_card_answer_failed), "card_answer_failed", by) }
                if (answer(c, opened = false, by = by)) main.postDelayed({
                    if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING) || c.key in ringingKeys) failed() else acted(c)
                }, VERIFY_MS)
                else if (gen == edgeGen && c.key in ringingKeys) failed() else if (acting == c.key) acting = null
            }
        } else decline(c, by = by)
        main.postDelayed({ refresh() }, 500)
    }

    /** true if Answer itself was pressed (worth checking that it took). */
    private fun answer(c: Call, opened: Boolean, by: String): Boolean {
        pressing(c.key)
        val m = c.model
        if (m.kind == Kind.OTHER_ACCOUNT) {
            // Cannot be answered here; on an open phone switch the app to that account so it can be answered there.
            if (opened && m.switchAccount != null) press(c, m.switchAccount, Msg(R.string.log_did_switch_account), "switch_account", by)
            else { actAudit(c.key, "answer", by, "failed:other_account"); EventLog.add(this, R.string.log_other_account, appRef(c.pkg)) }
            return false
        }
        val did = Msg(if (opened) R.string.log_did_answer_open else R.string.log_did_answer_card)
        fun done(ok: Boolean): Boolean {
            if (ok) { val t = android.os.SystemClock.elapsedRealtime()
                answered[c.owner] = Answered(c.key, t, intentOf(c, m.decline ?: CallModel.STYLE, decline = true),
                    onCover = !opened && lidClosed() == true, rang = ringSince[c.key] ?: t, by = by,
                    caller = CallModel.caller(m.snapshot, m.kind)) }
            if (ok && !opened && lidClosed() == true) speakerSoon(c, by)
            return ok
        }
        // From the card and on opening: the dialer's own Answer is a screen, which on the locked phone did not come up
        // within 3 s of opening, and the call kept ringing (12-24 08:58:45, test line; Motorola answers on a real
        // opening, 12-23 23:30:15, but Flip Calls' "Answer on opening" must not rest on it). Answered already by
        // Motorola: the call is no longer ringing (valid() checks it just before), nothing is pressed.
        if (telecomAnswers(c)) return done(telecomAnswer(c, did, by))
        val a = m.answer ?: run { actAudit(c.key, "answer", by, "failed:no_button")
            EventLog.add(this, R.string.log_no_answer_button, appRef(c.pkg), buttons(c.sbn.notification)); return false }
        return done(press(c, a, did, "answer", by))
    }

    private fun decline(c: Call, what: Msg = Msg(R.string.log_did_decline_card), by: String) {
        pressing(c.key)
        val d = c.model.decline
        if (d == null) { actAudit(c.key, "decline", by, "failed:no_button")
            EventLog.add(this, R.string.log_no_decline_button, appRef(c.pkg), buttons(c.sbn.notification)); return }
        press(c, d, what, "decline", by, decline = true)
    }

    /** Why closing must not end the call, or null ([Decide.keepReason]). */
    private fun keepReason(edgeAt: Long): Route? = Decide.keepReason(Decide.Closing(Prefs.get(this, Prefs.KEEP_ON_SPEAKER),
        Accessories.car(this), video, audioRoute(), edgeAt, flip.moveStart, flip.leftOpenAt, talkSince, routes.toList()))

    /** Notes where call audio goes, while the flip is open and not moving. */
    private fun sampleRoute() {
        // Only on a fully open flip: while it closes, Motorola already moves call audio to the speaker.
        // Also in tent / flex mode, as long as the flip stands still (a route choice made there counts too).
        val open = Decide.routeCounts(angle, lidClosed(), android.os.SystemClock.elapsedRealtime() - flip.lastAngleAt)
        if ((call?.phase != Phase.ONGOING && orphan == null) || !open) return
        val t = android.os.SystemClock.elapsedRealtime()
        val r = audioRoute()
        if (routes.isEmpty() || routes.last().second != r) {
            routes.addLast(t to r)
            EventLog.add(this, R.string.log_call_audio, Msg(r?.label ?: R.string.route_earpiece_call))
        }
        while (routes.size > 20) routes.removeFirst()
    }

    private fun hangUp(c: Call, what: Msg) {
        val h = c.model.hangUp
        if (h == null) { actAudit(c.key, "end", "close", "failed:no_button")
            EventLog.add(this, R.string.log_no_hang_up_button, appRef(c.pkg), buttons(c.sbn.notification)); return }
        press(c, h, what, "end", "close")
    }

    /**
     * A regular call is answered through Android's call service when Flip Calls may ("Answer calls"): it needs no call
     * screen, which on the closed, locked phone never comes up for the dialer (2026-12-19 08:09). Messengers' calls are
     * not Android's calls: their own buttons as before.
     */
    private fun telecomAnswers(c: Call) = c.pkg in PHONE && c.phase == Phase.INCOMING &&
        checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED

    // Only after [telecomAnswers] checked ANSWER_PHONE_CALLS; a SecurityException all the same is caught below.
    @android.annotation.SuppressLint("MissingPermission")
    private fun telecomAnswer(c: Call, what: Msg, by: String): Boolean = try {
        @Suppress("DEPRECATION")   // still the call service's way for an app with ANSWER_PHONE_CALLS that is no dialer
        getSystemService(TelecomManager::class.java).acceptRingingCall()
        actAudit(c.key, "answer", by)
        EventLog.add(this, R.string.log_pressed, appRef(c.pkg), what, "Telecom")
        true
    } catch (e: Exception) {
        actAudit(c.key, "answer", by, "failed:${e.javaClass.simpleName}")
        EventLog.add(this, R.string.log_press_failed, appRef(c.pkg), "Telecom", e.javaClass.simpleName)
        false
    }

    /** One call, not its notification key: apps post every call under the same key; the dialer keeps `when` per call. */
    private fun callId(c: Call) = "${c.key}@${c.sbn.notification.`when`}"

    /** Presses [which]: [CallModel.STYLE] = the CallStyle intent for the call's phase, else the button with that index. */
    private fun press(c: Call, which: Int, what: Msg, act: String, by: String, decline: Boolean = false): Boolean {
        val n = c.sbn.notification
        val intent = intentOf(c, which, decline)
        val how: Any = if (which == CallModel.STYLE) "CallStyle"
            else n.actions?.getOrNull(which)?.let { Msg(R.string.log_how_button, Msg(R.string.quoted, it.title)) } ?: "?"
        if (intent == null) { actAudit(c.key, act, by, "failed:button_gone")
            EventLog.add(this, R.string.log_button_gone, appRef(c.pkg), how); return false }
        return send(c.pkg, intent, what, how, c.key, act, by)
    }

    private fun intentOf(c: Call, which: Int, decline: Boolean): android.app.PendingIntent? {
        val n = c.sbn.notification
        if (which != CallModel.STYLE) return n.actions?.getOrNull(which)?.actionIntent
        val x = n.extras
        val key = when {
            c.phase == Phase.ONGOING -> if (pending(x, EXTRA_HANG_UP_INTENT) != null) EXTRA_HANG_UP_INTENT else EXTRA_DECLINE_INTENT
            decline -> if (pending(x, EXTRA_DECLINE_INTENT) != null) EXTRA_DECLINE_INTENT else EXTRA_HANG_UP_INTENT
            else -> EXTRA_ANSWER_INTENT
        }
        return pending(x, key)
    }

    private fun send(pkg: String, intent: android.app.PendingIntent, what: Msg, how: Any,
                     key: String, act: String, by: String): Boolean {
        return try {
            // Some buttons open the app's call screen (an activity). From the background Android allows that only
            // with "display over other apps" granted to this app; pass that right on.
            val o = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 36) o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
            else if (Build.VERSION.SDK_INT >= 34) @Suppress("DEPRECATION") o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            // A button that opens a screen, on the closed phone: on the cover (the inner display is dark, nothing starts there).
            if (intent.isActivity && lidClosed() == true) CallerCard.cover(this)?.let { o.setLaunchDisplayId(it.displayId) }
            val options = o.toBundle()
            intent.send(this, 0, null, null, null, null, options)
            actAudit(key, act, by)
            EventLog.add(this, R.string.log_pressed, appRef(pkg), what, how)
            true
        } catch (e: Exception) {
            actAudit(key, act, by, "failed:${e.javaClass.simpleName}")
            EventLog.add(this, R.string.log_press_failed, appRef(pkg), how, e.javaClass.simpleName)
            false
        }
    }

    /**
     * Answered on the closed flip: the earpiece is inside it, so the call must not stay there. With a car, a headset or
     * Bluetooth connected the messenger moves its call there by itself a moment after answering (Telegram, Signal):
     * then nothing is done. Whether it did is judged by where the audio really is, not by what is connected: an idle
     * Bluetooth device (a watch) that the messenger does not use must not leave the call on the earpiece. If it stayed
     * there: to the car's or Bluetooth device, else the speaker — by leading the call audio while the flip is closed
     * ([CallAudio]): Android takes no other app's choice of device (2026-12-22 22:04).
     */
    private fun speakerSoon(c: Call, by: String) {
        if (!Prefs.get(this, Prefs.SPEAKER_WHEN_CLOSED)) return
        // A regular call: Android's call service leads its audio and outranks every app; the phone app decides.
        if (c.pkg in PHONE) { EventLog.add(this, R.string.log_speaker_phone_app, appRef(c.pkg)); return }
        val away = elsewhere()
        if (away != null) EventLog.add(this, R.string.log_speaker_not_needed, appRef(c.pkg), Msg(away.label))
        // Once the call is on: a messenger that sets its call mode as the call connects (Signal) would lead again after
        // a hold taken while it still rang. Tried from the first moment the call is on, a few seconds at most. Not later
        // than needed (real Telegram call 12-23 22:09: the first try at 1.5 s left the start of the call — Telegram's
        // "connecting" tone — on the earpiece inside the closed phone; Telegram sets its call mode ~0.1 s after Answer and
        // its call is on ~0.2 s after it, so a try at 0.4 s leads before Telegram plays anything).
        // Tried the moment the call is on — its call notification, or its call mode set (Signal: ringing id 71 gives way
        // to the call's id 70 as it connects, 1.5 s after Answer; tried on timers only, the call sat on the earpiece
        // until the 3.5 s try, bench 12-29 20:35) — and on timers as well, up to 10 s.
        speakerWant = SpeakerWant(c, by, away, android.os.SystemClock.elapsedRealtime())
        // The last, past the 10.5 s, only gives the wish up and says so for a call Telecom never had on.
        for (delay in listOf(400L, 800L, 1_500L, 3_500L, 6_000L, 10_000L, 10_600L)) main.postDelayed({ speakerNow() }, delay)
    }

    /** A call answered on the closed flip that is to go on the speaker ([speakerSoon]); since: the answer's moment. */
    private class SpeakerWant(val c: Call, val by: String, val away: Route?, val since: Long)
    private var speakerWant: SpeakerWant? = null

    /** [speakerSoon]'s try, now: nothing while the call still rings or once the hold is taken, given up or 10.5 s passed. */
    private fun speakerNow() {
        val w = speakerWant ?: return
        val c = w.c; val by = w.by; val away = w.away
        val since = android.os.SystemClock.elapsedRealtime() - w.since
        // Run by Android's call service (by the package that holds the call there): its route, not our hold.
        val telecom = SpeakerInCallService.instance?.takeIf { it.has(c.posted) }
        if (since > 10_500L || instance !== this) {
            speakerWant = null
            if (telecom != null && instance === this && lidClosed() == true) telecomTooLate(w, telecom)
            return
        }
        if (lidClosed() != true) return
        if (telecom != null) { askTelecom(w, telecom, since); return }
        if (audioRoute() != null || audioHold.held != null) return
        if (away != null && since < Decide.ELSEWHERE_WAIT_MS) return   // still time for the messenger to move it there
        val on = call?.let { it.owner == c.owner && it.phase == Phase.ONGOING } ?: (orphan?.first == c.owner && inCallAudio())
        if (!on) return   // still ringing, or over already
        speakerWant = null
        run {
            val am = getSystemService(AudioManager::class.java) ?: return
            val bt = Accessories.bluetoothDevice(am)
            val to = bt ?: am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            holdFor = c.owner
            holdKey = c.key
            if (to == null || !audioHold.hold(to)) {
                holdFor = null
                actAudit(c.key, "speaker", by, if (to == null) "failed:no_device" else "failed:refused")
                EventLog.add(this, R.string.log_speaker_failed, appRef(c.pkg), Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
                return
            }
            // Android makes Flip Calls the call's lead once its call audio plays, and the audio chip switches a moment
            // later: on this phone ~0.45 s from the request to Android's "communication device changed" (12-23 22:09,
            // the hardware log: voip_playback -> speaker). Checked a few times, not once at a fixed moment that may come
            // just before the switch; a Bluetooth call link takes longer to come up.
            // Not taken after all the looks: asked once more, as a lost lead is ([CallAudio.retake]: the mode again, which
            // makes ours the latest, and the device again). 12-30 12:54, bench, once in 7: Signal's call kept the earpiece
            // for the whole 2 s after its call was reposted, and the speaker was given up.
            fun check(left: Int, again: Boolean = false) {
                if (instance !== this || audioHold.held == null || holdFor != c.owner) return
                val ok = audioHold.took()
                if (!ok && left > 0) { main.postDelayed({ check(left - 1, again) }, 400L); return }
                if (!ok && !again) {
                    audioHold.retake()
                    actAudit(c.key, "speaker", by, "asked_again", AuditJson.route(audioHold.held?.type))
                    main.postDelayed({ check(if (bt != null) 2 else 4, true) }, 400L)
                    return
                }
                actAudit(c.key, "speaker", by, if (ok) "sent" else "failed:did_not_take",
                    AuditJson.route(audioHold.held?.type))
                if (!ok) releaseHold()
                EventLog.add(this, when { bt != null && ok -> R.string.log_moved_to; ok -> R.string.log_speaker_on
                    else -> R.string.log_speaker_failed }, appRef(c.pkg), Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
            }
            main.postDelayed({ check(if (bt != null) 2 else 4) }, if (bt != null) 2_000L else 400L)
            lookAgain()
        }
    }

    /**
     * The hold follows its call: let go once that call is no longer the one going on (another may ring or go on: its own
     * audio); else as [followLead].
     */
    private fun followHold(talking: String?) {
        // Another call is the one going on now: Telecom's route is not steered any longer.
        routed?.let { if (talking != null && talking != it.c.owner) dropTelecom("other_call") else followTelecom() }
        if (audioHold.held == null) return
        if (talking == null || talking != holdFor) { leadAudit(if (talking == null) "no_call" else "other_call"); releaseHold() }
        else followLead()
    }

    /**
     * The messenger set its call mode again and leads: the call falls back to the earpiece inside the closed phone, and
     * the lead is taken back at once — at every change of audio mode or device that Android reports, and at every poll.
     * Let go when its choice is a real place (Bluetooth, a headset, its speaker), when the speaker may not be used (the
     * flip opening, flex / tent: at the ear), and when taking it back does not work ([Decide.lead]).
     */
    private fun followLead() {
        if (audioHold.held == null) return
        val app = appRef(holdFor?.let(Identity::appIn) ?: return)
        when (audioHold.judge(audioRoute() != null, lidClosed() == true)) {
            Decide.Lead.KEEP -> {}
            Decide.Lead.LET_GO -> { leadAudit("let_go", audioHold.judged); releaseHold() }
            Decide.Lead.RETAKE -> {
                if (audioHold.retake()) {
                    actAudit(holdKey, "speaker", "other", to = AuditJson.route(audioHold.held?.type))
                    EventLog.add(this, R.string.log_audio_retaken, app)
                }
                lookAgain()
            }
            Decide.Lead.GIVE_UP -> {
                leadAudit("give_up", audioHold.judged)
                actAudit(holdKey, "speaker", "other", "failed:lost")
                EventLog.add(this, R.string.log_speaker_failed, app, Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
                releaseHold()
            }
        }
    }

    // ---- the speaker through Telecom --------------------------------------------------------------------------

    /*
     * A messenger's call that Android's call service runs itself (Core-Telecom) is put on the speaker through
     * [SpeakerInCallService]: the same wish ([speakerWant]) and the same rules, another way there. Audit: "speaker" /
     * "earpiece" with via=telecom.
     */

    /** A call of [c] that we asked Telecom to move; [error]: Telecom's last refusal. */
    private class TelecomRouted(val c: Call, val by: String, val state: Decide.Routed) {
        var said = false            // that it is there
        var error: String? = null
    }
    private var routed: TelecomRouted? = null
    private val routedAgain = Runnable { safe { followTelecom() } }

    private var ringingFrom: Map<String, String> = emptyMap()   // ringing notification key → the package that posted it
    private var cardFrom: String? = null                        // the package of the call the card was last up for
    private val overInTelecom = mutableMapOf<String, String>()  // ringing key that Telecom says is over → its package

    /**
     * The last ringing call of [pkg] in Telecom is over (the caller gave up, answered elsewhere…): our card for it goes
     * now, not when its notification does and the wait for a blink after that ([Decide.blink]).
     */
    fun telecomRingOver(pkg: String) {
        main.post { if (instance === this) safe {
            val card = CallerCard.current?.takeIf { !it.demo }?.key
            val from = cardFrom
            val rang = if (card != null && from != null) ringingFrom + (card to from) else ringingFrom
            val over = Decide.ringOverKeys(pkg, rang)
            if (over.isEmpty()) return@safe
            over.forEach { overInTelecom[it] = pkg }
            android.util.Log.i("FlipCalls", "telecom: $pkg stopped ringing")
            refresh()
        } }
    }

    /** A call of [pkg] rings in Telecom: a new one, whatever was over before. */
    fun telecomRings(pkg: String) {
        main.post { if (instance === this) safe { if (overInTelecom.values.removeAll { it == pkg }) refresh() } }
    }

    /** A call or its route changed in Telecom. */
    fun telecomChanged() {
        main.post { if (instance === this) safe { followTelecom(); speakerNow() } }
    }

    private fun askTelecom(w: SpeakerWant, s: SpeakerInCallService, since: Long) {
        val am = getSystemService(AudioManager::class.java) ?: return
        val to = Decide.telecomAsk(Decide.Wanted(s.active(w.c.posted), lidClosed() == true && litClosed() != false,
            audioRoute(), s.at(), s.others, w.away != null, since, Accessories.bluetoothDevice(am) != null)) ?: return
        speakerWant = null
        val r = TelecomRouted(w.c, w.by, Decide.Routed(to, android.os.SystemClock.elapsedRealtime()))
        val why = s.request(to) { r.error = it }
        if (why != null) { telecomFailed(r, why); return }
        routed = r
        lookAtTelecomAgain()
    }

    /** The time for the speaker is up and Telecom never had the call on: said, unless it is elsewhere already. */
    private fun telecomTooLate(w: SpeakerWant, s: SpeakerInCallService) {
        val why = when {
            !s.active(w.c.posted) -> "not_active"
            s.at() == Decide.At.UNKNOWN -> "no_route_told"
            s.others > 0 -> "other_call"
            else -> return
        }
        telecomFailed(TelecomRouted(w.c, w.by, Decide.Routed(Decide.At.SPEAKER, w.since)), why)
    }

    /**
     * As [followLead], for a call Telecom routes: at every change Telecom tells of, at every poll and at a flip edge.
     * Back on the earpiece of the closed phone: asked again, at most [Decide.RETAKE_MAX] times in the window.
     */
    private fun followTelecom() {
        val r = routed ?: return
        val s = SpeakerInCallService.instance
        if (s == null || !s.has(r.c.posted)) { dropTelecom("call_over"); return }   // Telecom's route ends with it
        val at = s.at()
        val now = android.os.SystemClock.elapsedRealtime()
        val closed = lidClosed() == true
        val verdict = r.state.judge(at, s.active(r.c.posted), s.others, closed, closed && litClosed() != false, now)
        if (at == r.state.target && !r.said) {
            r.said = true
            actAudit(r.c.key, "speaker", r.by, "sent", telecomPlace(at), "telecom")
            EventLog.add(this, if (at == Decide.At.SPEAKER) R.string.log_speaker_on else R.string.log_moved_to,
                appRef(r.c.pkg), Msg(if (at == Decide.At.SPEAKER) R.string.route_speaker else R.string.route_bluetooth))
        }
        when (verdict) {
            Decide.Lead.KEEP -> {}
            Decide.Lead.LET_GO -> releaseTelecom()
            Decide.Lead.RETAKE -> {
                if (r.state.retake(now)) {
                    actAudit(r.c.key, "speaker", "other", to = telecomPlace(r.state.target), via = "telecom")
                    EventLog.add(this, R.string.log_audio_retaken, appRef(r.c.pkg))
                }
                val why = s.request(r.state.target) { r.error = it }
                if (why != null) r.error = why
                lookAtTelecomAgain()
            }
            Decide.Lead.GIVE_UP -> {
                routed = null
                telecomFailed(r, if (r.said) "lost" else r.error ?: "did_not_take")
            }
        }
    }

    /** Not followed any more, Telecom's route left as it is. A request never seen to take still gets its result. */
    private fun dropTelecom(why: String) {
        val r = routed ?: return
        routed = null
        main.removeCallbacks(routedAgain)
        if (!r.said) actAudit(r.c.key, "speaker", r.by, "failed:${r.error ?: why}", via = "telecom")
    }

    /**
     * No longer steered by us. The flip opened (or the inner display lit) with the call on the speaker we put it on:
     * back to the earpiece, as letting go of our own hold does. A headset or Bluetooth chosen meanwhile stays.
     */
    private fun releaseTelecom() {
        val r = routed ?: return
        routed = null
        main.removeCallbacks(routedAgain)
        val s = SpeakerInCallService.instance?.takeIf { it.has(r.c.posted) } ?: return
        if (!r.said) actAudit(r.c.key, "speaker", r.by, "failed:${r.error ?: "let_go"}", via = "telecom")
        if (!r.state.backToEarpiece(s.at(), s.others)) return
        // A video call stays where it is: on the speaker, as the messengers put one (the app's own hold lets the
        // messenger lead its audio then, and it keeps a video call on the speaker).
        if (video) return
        val by = if (lidClosed() == false) "open" else "other"
        val why = s.request(Decide.At.EARPIECE) { actAudit(r.c.key, "earpiece", by, "failed:$it", via = "telecom") }
        actAudit(r.c.key, "earpiece", by, if (why == null) "sent" else "failed:$why", "earpiece", "telecom")
        EventLog.add(this, R.string.log_audio_released)
    }

    private fun telecomFailed(r: TelecomRouted, why: String) {
        actAudit(r.c.key, "speaker", r.by, "failed:$why", via = "telecom")
        EventLog.add(this, R.string.log_speaker_failed, appRef(r.c.pkg), Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
    }

    private fun telecomPlace(at: Decide.At) = at.name.lowercase()

    private fun lookAtTelecomAgain() {
        main.removeCallbacks(routedAgain)
        main.postDelayed(routedAgain, Decide.RETAKE_CHECK_MS)
    }

    /**
     * Whether Telecom binds [SpeakerInCallService] (the MANAGE_ONGOING_CALLS app-op): recorded at every start of the
     * listener, and said when it does not, with the command that allows it.
     */
    private fun sayTelecomAccess() = safe {
        val allowed = SpeakerInCallService.allowed(this)
        audit { Audit.add(this, "envcheck", "item" to "permission", "name" to "manage_ongoing_calls", "ok" to allowed) }
        if (!allowed) EventLog.add(this, R.string.log_no_ongoing_calls,
            "adb shell appops set --uid $packageName MANAGE_ONGOING_CALLS allow")
    }

    /** The lead was just asked for: looked at once more a moment later, whether or not Android reports a change. */
    private fun lookAgain() {
        main.removeCallbacks(followAgain)
        main.postDelayed(followAgain, Decide.RETAKE_CHECK_MS)
    }

    /** The held call audio followed a device that came or went ([CallAudio]): said in the journal. */
    private fun audioMoved(d: AudioDeviceInfo?) {
        val app = appRef(call?.pkg ?: orphan?.first?.let(Identity::appIn) ?: return)
        if (d == null) { actAudit(holdKey, "earpiece", "other", to = "app"); EventLog.add(this, R.string.log_audio_released); return }
        actAudit(holdKey, "speaker", "other", to = AuditJson.route(d.type))
        val r = route(Accessories.kindOf(d.type))
        EventLog.add(this, if (r == null) R.string.log_speaker_on else R.string.log_moved_to, app, Msg((r ?: Route.SPEAKER).label))
    }

    /** Where call audio goes, if not the earpiece: then closing the flip keeps the call (Motorola's rule). */
    private fun audioRoute(): Route? {
        val type = getSystemService(AudioManager::class.java)?.communicationDevice?.type ?: return null
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) return Route.SPEAKER
        return route(Accessories.kindOf(type))
    }

    private fun route(k: Accessories.Kind?): Route? = when (k) {
        Accessories.Kind.BLUETOOTH -> Route.BLUETOOTH
        Accessories.Kind.HEADSET -> Route.HEADSET
        Accessories.Kind.CAR -> Route.CAR
        null -> null
    }

    /**
     * Where a call answered on the closed flip should be heard instead of the speaker: Android Auto, or a headset,
     * Bluetooth or car audio that is connected — also before the messenger has moved its call there (it does so by
     * itself, a moment after answering; Telegram and Signal pick Bluetooth, then a wired headset).
     */
    private fun elsewhere(): Route? {
        if (Accessories.car(this)) return Route.ANDROID_AUTO
        return route(getSystemService(AudioManager::class.java)?.let(Accessories::callDevice))
    }

    private fun startSensor() {
        if (listening) return
        val s = hinge ?: return
        flip = flip.copy(sensorSince = android.os.SystemClock.elapsedRealtime())
        listening = sensors?.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL) == true
        if (!listening) EventLog.add(this, R.string.log_sensor_failed)
    }

    private fun stopSensor() {
        if (!listening) return
        sensors?.unregisterListener(this)
        listening = false
        seen = FlipPolicy.Seen()
    }

    @Suppress("DEPRECATION")
    private fun pending(x: Bundle, key: String): PendingIntent? =
        if (Build.VERSION.SDK_INT >= 33) x.getParcelable(key, PendingIntent::class.java)
        else x.getParcelable(key) as? PendingIntent

    private fun buttons(n: Notification) = Dyn { c ->
        n.actions.orEmpty().joinToString(", ") { c.getString(R.string.quoted, it.title) }.ifEmpty { c.getString(R.string.word_none) } }
    private fun fmt(a: Float) = if (a.isNaN()) "?" else "${a.toInt()}°"
}
