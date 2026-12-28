package eu.coredo.flipcalls

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.NotificationManager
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

    /** Where call audio goes, if not the earpiece; [label] is how the journal names it. */
    private enum class Route(val label: Int) {
        SPEAKER(R.string.route_speaker), BLUETOOTH(R.string.route_bluetooth), HEADSET(R.string.route_headset),
        CAR(R.string.route_car), ANDROID_AUTO(R.string.route_android_auto), VIDEO(R.string.notif_video)
    }

    private data class Call(val model: CallModel.Call, val sbn: StatusBarNotification) {
        val key get() = model.key
        val pkg get() = model.pkg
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
                private const val REPOST_MS = 8_000L          // after we answered: the app's reposts are not a new call
        private const val ANSWERED_MAX_MS = 6 * 3600_000L
        private const val RING_MAX_MS = 150_000L    // a "ringing" notification older than this is a leftover
        private const val CARD_STAYS_MS = 120_000L  // a ring lasts a minute or so: a card shown in it stays for it
        private const val GONE_GRACE_MS = 900L      // the shown call's notification may blink out this long
        private const val CARD_BLINK_MS = 3_000L    // a card's call gone longer than this is over (see cardFor)
        private const val STILL_MS = 700L           // no hinge report this long: the flip stands still
        private const val FLEX_DEG = 45f            // a still flip from here up: its call audio route counts
        private const val STARTUP_ROUTE_MS = 1_500L    // an answered call's first route may be the app's own blip
        private const val ORPHAN_SETTLE_MS = 6_000L   // after answering: time for the call audio to start
        private const val PHONE_GRACE_MS = 1_200L   // regular calls: give Motorola's own flip handling this long
        private const val MAX_RETAKES = 3                  // the messenger took the call audio back: taken again this often
        private const val JITTER_DEG = 3f                  // the hinge's wobble in a hand or flex mode: no movement
        private const val COVER_SCREEN_SETTLE_MS = 2_000L   // closed during a call: the app's call screen once still this long
        private const val VERIFY_MS = 2_500L        // after Answer: the call must have become a call in progress
        private const val SHOW_WAIT_MS = 3_000L     // locked phone: how long the app's call screen may take to come up
        private const val SHOW_POLL_MS = 50L
        private const val SHOWN_MARGIN_MS = 250L    // shown: a moment more before Answer, so the screen is surely visible
        private const val SHOW_GUESS_MS = 1_500L    // no usage access: Answer this long after opening the call screen
        private const val ROUTE_SETTLE_MS = 800L    // route changes this close to the closing edge are Motorola's
        private const val SETTLE_MS = 2_000L        // sensor reports this soon after registering are the current state
        private const val ROUTE_POLL_MS = 2_000L   // during a call on the open flip: note the audio route
        const val OPEN_DEG = 150f    // razr: fully open ≈ 180°
        const val CLOSED_DEG = 15f   // razr: closed ≈ 0°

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
    private var angle = Float.NaN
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
     *    call in progress, not as a new call (no card, closing hangs up / keeps by the usual rules);
     *  - with no notification at all (Telegram 15:30: none after answering) the call still exists while call audio
     *    runs, and closing ends it with the incoming call's Decline, which Telegram also applies to a running call
     *    (VoIPActionsReceiver DECLINE_CALL → declineIncomingCall).
     * Dropped when the answer did not take ([giveBack]) or once call audio is over.
     */
    // [talked]: its call in progress has been seen. Once that is gone the call is over, settle time or not: a new call of
    // the app a few seconds later is a new call, not a repost of this one (2026-12-21, s_blink then s_two_ringing_open).
    // [onCover]: answered on the closed flip (the card, the car): its own call screen goes on the cover ([appScreenOnCover]).
    private data class Answered(val key: String, val at: Long, val end: PendingIntent?, val talked: Boolean = false,
        val onCover: Boolean = false, val rang: Long = at)   // rang: when it began ringing (elapsed)
    private val answered = mutableMapOf<String, Answered>()
    private val ringSince = mutableMapOf<String, Long>()   // key → when first seen ringing (elapsed)
    private val ringEnded = mutableMapOf<String, Long>()   // key → when it stopped ringing (elapsed): a blink, or a next call
    private fun ringAge(c: Call) = android.os.SystemClock.elapsedRealtime() - (ringSince[c.key] ?: android.os.SystemClock.elapsedRealtime())
    private var goneAt = 0L   // when the shown call's notification went missing (elapsed), 0 if it is there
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
            if (on && !l.isHeld) { l.acquire(RING_MAX_MS); android.util.Log.i("FlipCalls", "cover kept lit while the app's pop-up rings") }
            else if (!on && l.isHeld) { l.release(); android.util.Log.i("FlipCalls", "cover let go") }
        } catch (_: Exception) {}
    }
    private val leftovers = mutableSetOf<String>()   // ringing notifications already logged as leftovers
    // Ringing calls looked at when first seen: whether the app pops up its own call there ([appPopsUp], matrix А2б).
    private val popupChecked = mutableSetOf<String>()
    private val ownPopup = mutableMapOf<String, Int>()   // key → the notification's importance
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
    private var holdFor: String? = null   // the app whose call the hold is for
    private var lastEdgeAt = 0L        // the last open / closed edge (elapsed)
    private val deviceListener = AudioManager.OnCommunicationDeviceChangedListener { safe { sampleRoute() } }
    // When the sensor was registered. Right after that it reports the current angle — not a movement. 2026-12-16
    // 13:26: an update restarted the service during a Signal call, the saved angle said open, the first report said
    // closed, and the call was ended. Such a report only sets the angle.
    private var sensorSince = 0L

    // ---- lifecycle --------------------------------------------------------------------------------------------

    override fun onListenerConnected() {
        instance = this
        sensors = getSystemService(SensorManager::class.java)
        hinge = sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE, true) ?: sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        angle = Prefs.lastAngle(this)
        settled = if (angle <= CLOSED_DEG) true else if (angle >= OPEN_DEG) false else null
        TestLease.check(this)
        EventLog.add(this, R.string.log_service_on, hinge?.name ?: Msg(R.string.word_none_caps), fmt(angle))
        CallerCard.hide(this)   // a card left from before a restart
        Bridge.end(this, android.telecom.DisconnectCause.LOCAL)   // and a call shown to the car
        Accessories.watch(this)
        Ringer.restore(this)   // a ring silenced by us before a restart
        try { getSystemService(DisplayManager::class.java)?.registerDisplayListener(displays, main) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.addOnCommunicationDeviceChangedListener(mainExecutor, deviceListener) } catch (_: Exception) {}
        startSensor()
        try {
            registerReceiver(keyguard, android.content.IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        } catch (e: Exception) { android.util.Log.w("FlipCalls", e) }
        syncLockscreen()
        safe { refresh() }
    }

    private fun watchedPkgs() = APPS + if (Prefs.test(this)) setOf(TEST_PKG) else emptySet()

    /**
     * Incoming-call channels off the lock screen only while the flip is closed and our caller screen is on (see
     * [LockscreenCalls]); on the open phone the apps' call notifications are theirs as usual. Unknown flip: as it is.
     */
    fun syncLockscreen() = safe {
        // A simulated flip (test) on a physically closed phone: the lock screen is the cover's, so what is lit decides —
        // else a simulated "open" lays Motorola's redacted call banner over the cover (12-17 13:54). The inner screen lit
        // is the open phone whatever the angle (tent / flex mode coming from closed, matrix А8): the apps' own call
        // notifications must be there, as our card is not.
        val closed = lockClosedNow() ?: return@safe
        lockClosed = closed
        LockscreenCalls.sync(this, watchedPkgs(), Prefs.get(this, Prefs.CARD) && closed)
        followKeyguard(KEYGUARD_SETTLE_MS)   // just closed, the phone locks itself a few seconds later
    }

    /** Closed for the lock screen: the inner screen lit means open; else the flip (a test: what is lit). */
    private fun lockClosedNow(): Boolean? {
        val lit = litClosed()
        return if (lit == false) false else if (simulated) lit else lidClosed()
    }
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
        main.removeCallbacks(poll); main.removeCallbacks(onKeyguard)
        try { unregisterReceiver(keyguard) } catch (_: Exception) {}
        try { getSystemService(AudioManager::class.java)?.removeOnCommunicationDeviceChangedListener(deviceListener) } catch (_: Exception) {}
        try { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displays) } catch (_: Exception) {}
        stopSensor()
        awake.keep(emptySet()); heldForTest.keep(emptySet()); holdCoverLit(false)
        CallerCard.hide(this)
        Bridge.end(this, android.telecom.DisconnectCause.LOCAL)
        Accessories.unwatch(this)
        audioHold.release()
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
        if (!watched(sbn.packageName)) return
        val n0 = sbn.notification
        val callish = n0.category == Notification.CATEGORY_CALL || n0.fullScreenIntent != null ||
            n0.extras.getString("android.template") == "android.app.Notification\$CallStyle" ||
            (n0.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE)) != 0
        // A message while no call is going on: nothing to look at (saves a read of every notification per message).
        if (!callish && call == null && answered.isEmpty() && CallerCard.current == null) return
        safe { refresh() }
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
        if (watched(sbn.packageName)) safe { refresh() }
    }

    /**
     * `adb shell dumpsys activity service eu.coredo.flipcalls/.CallListener`: the state and the event log, for looking at
     * a call afterwards (a call in the car, 12-28). Android lets only holders of DUMP (adb, the system) call this.
     */
    override fun dump(fd: java.io.FileDescriptor?, writer: java.io.PrintWriter, args: Array<out String>?) {
        writer.println("Flip Calls ${packageManager.getPackageInfo(packageName, 0).versionName}: ${statusLine()}")
        writer.println("not allowed on the cover screen: ${Prefs.coverRefused(this).joinToString().ifEmpty { "none seen" }}")
        writer.println(EventLog.read(this))
    }

    fun statusLine(): String {
        val c = call ?: return getString(R.string.now_no_call)
        return getString(R.string.now_call, appName(this, c.pkg), getString(phaseWord(c.phase)), fmt(angle))
    }

    private fun phaseWord(p: Phase) = if (p == Phase.INCOMING) R.string.phase_incoming else R.string.phase_in_call

    // ---- state ------------------------------------------------------------------------------------------------

    /**
     * The flip as last fully open or closed: an angle in between keeps the previous state (hysteresis), so a half-open
     * flip, a wobble around 150° or a closing that started half-way is no new edge (audit 2026-12-16).
     */
    private var settled: Boolean? = null
    private var leftOpenAt = 0L
    private var lastAngleAt = 0L   // last hinge report (elapsed)
    // Where the flip stands, give or take [JITTER_DEG], and since when (elapsed).
    private var standAngle = Float.NaN
    private var standSince = 0L
    private var moveStart = 0L     // first report of the current movement (after ≥ STILL_MS without one)
    private var talkSince = 0L

    /** true closed, false open, null unknown: the hinge angle (with [settled] in between), else which display is lit. */
    private fun lidClosed(): Boolean? {
        if (!angle.isNaN()) return if (angle <= CLOSED_DEG) true else if (angle >= OPEN_DEG) false else settled
        return litClosed()
    }

    /** Closed / open by which display is lit, null if that says nothing (both off). */
    private fun litClosed(): Boolean? {
        val dm = getSystemService(DisplayManager::class.java) ?: return null
        val inner = dm.getDisplay(Display.DEFAULT_DISPLAY)?.state
        val cover = dm.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }?.state
        return when {
            // Not only ON: the open phone's inner screen dozes (always-on clock, DOZE / DOZE_SUSPEND) when a call comes
            // in — that is still the open phone (12-17 14:27, our card went to the dark cover of an open phone).
            inner != null && inner != Display.STATE_OFF && inner != Display.STATE_UNKNOWN -> false
            inner == Display.STATE_OFF && cover != null && cover != Display.STATE_OFF -> true
            else -> null
        }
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

    /** Nothing in here may take the app down: a crash stops the listener for every later call. */
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            EventLog.add(this, R.string.log_error, e.javaClass.simpleName, e.message?.take(100))
        }
    }

    private var cardSays: List<Any?> = emptyList()   // what the card on screen was made from
    private var cardFrozen = false   // while a flip edge is being decided: no card changes, act first

    private fun refresh() {
        main.removeCallbacks(poll)
        val now = System.currentTimeMillis()
        val shown = try { activeNotifications?.toList().orEmpty() } catch (e: Exception) { emptyList() }
        val sbns = shown.filter { watched(it.packageName) }
        val snaps = sbns.map(::snapshot)
        val audio = inCallAudio()
        val raw = sbns.zip(snaps).mapNotNull { (sbn, s) -> CallModel.classify(s, snaps, now)?.let { Call(it, sbn) } }
        val shownOngoing = raw.filter { it.phase == Phase.ONGOING }.map { it.pkg }.toSet()
        val calls = raw.map { c -> repostAsOngoing(c, audio, shownOngoing) }
        // A real call ends the test: a simulated flip must never answer or end it (12-18 10:54, a call during the bench).
        if (simulated && calls.any { it.pkg != TEST_PKG && !testLine(it) }) TestLease.end(this, R.string.log_test_off)
        handled.keys.retainAll(calls.map { it.key }.toSet())
        openToAnswer.retainAll(calls.map(::callId).toSet())
        val ringingBefore = ringingKeys
        ringingKeys = calls.filter { it.phase == Phase.INCOMING }.map { it.key }.toSet()
        if (!ringingBefore.containsAll(ringingKeys)) Accessories.askCar(this)   // a new call: is a car there now?
        // A key ringing again after more than a blink is a next call on it (the dialer and others post every call under one
        // key), not the last one back: the last one's card does not stay for it. Told by when the key stopped ringing,
        // not by when this ran last: with no look between, the card's stay ran on into the next call, and our card came
        // up beside the app's pop-up (12-24 13:40:20: a call with the card ended at 13:40:04, the next on its key rang).
        val nowE = android.os.SystemClock.elapsedRealtime()
        (ringingBefore - ringingKeys).forEach { ringEnded[it] = nowE }
        ringingKeys.forEach { k -> ringEnded.remove(k)?.let { if (FlipPolicy.nextCallOnKey(it, nowE, CARD_BLINK_MS)) cardFor.remove(k) } }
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
        calls.filter { it.phase == Phase.INCOMING && it.key !in popupChecked }.forEach(::appPopsUp)
        popupChecked.retainAll(ringSince.keys); ownPopup.keys.retainAll(ringSince.keys); popupLogged.retainAll(ringSince.keys)
        // Closed unless known open: with the cover dark the displays tell nothing (null), and taken for open that dropped the
        // pop-up's hold at the power key, and our card came up beside it once lit (12-24 13:42:07, bench).
        if (ownPopup.isNotEmpty() && !FlipPolicy.ownPopupStill(true, closed = lockClosedNow() != false)) ownPopup.clear()
        holdCoverLit(ownPopup.keys.any { it in ringSince && it !in handled })
        awake.keep(calls.filter { it.phase == Phase.INCOMING && ringAge(it) < RING_MAX_MS }.map { it.pkg }.toSet())
        // Said once: this ringing notification no longer counts as a call (no card, nothing answered by the flip).
        calls.filter { it.phase == Phase.INCOMING && ringAge(it) >= RING_MAX_MS && leftovers.add(it.key) }
            .forEach { EventLog.add(this, R.string.log_ring_leftover, appRef(it.pkg), RING_MAX_MS / 1000) }
        leftovers.retainAll(ringSince.keys)
        // Answered calls: over once nothing of theirs is left and call audio has stopped (after it had time to start),
        // or at once when their call in progress was seen and is gone.
        answered.entries.forEach { e -> if (!e.value.talked && calls.any { it.pkg == e.key && it.phase == Phase.ONGOING })
            e.setValue(e.value.copy(talked = true)) }
        answered.entries.removeIf { (pkg, a) -> age(a) > ANSWERED_MAX_MS ||
            (calls.none { it.pkg == pkg } && (a.talked || (age(a) > ORPHAN_SETTLE_MS && !audio))) }
        orphan = answered.entries.firstOrNull { (pkg, a) -> calls.none { it.pkg == pkg } && a.end != null &&
            (audio || age(a) <= ORPHAN_SETTLE_MS) }?.toPair()

        // Not followed at all: a ringing notification left over from a call long gone (an app frozen while it rang,
        // 12-22 12:28: 7 minutes) and a call Do Not Disturb keeps quiet and out of sight. Followed, they kept the card,
        // the flip and the car from a real call ringing after them (matrix А17, А19).
        val live = calls.filter { it.phase != Phase.INCOMING || (ringAge(it) < RING_MAX_MS && !hiddenByDnd(it)) }
        if (live.none { it.phase == Phase.INCOMING }) Ringer.restore(this)   // a ring we silenced is over: the ringer as it was
        val prev = call
        if (live.none { it.key == acting && it.phase == Phase.INCOMING }) acting = null
        val lastAnswered = answered.maxByOrNull { it.value.at }?.key
        val next = CallModel.pick(live.map { it.model }, prev?.key, handled.keys, acting, lastAnswered)
            ?.let { m -> live.first { it.key == m.key } }
        call = next
        waiting = CallModel.waiting(live.map { it.model }, next?.model, handled.keys)?.let { m -> live.first { it.key == m.key } }
        video = when {   // once said, it holds for the whole call: the "in call" notification may not say it
            next != null -> CallModel.isVideo(next.model.snapshot) ||
                (video && next.phase == Phase.ONGOING && (prev == null || prev.pkg == next.pkg))
            else -> video && orphan != null
        }
        if (next?.key != prev?.key || next?.phase != prev?.phase) {
            if (next == null) EventLog.add(this, R.string.log_call_ended, appRef(prev!!.pkg))
            else {
                val n = next.sbn.notification
                EventLog.add(this, R.string.log_call_state, appRef(next.pkg), Msg(phaseWord(next.phase)),
                    if (next.model.kind == Kind.OTHER_ACCOUNT) Msg(R.string.log_other_account_suffix) else "",
                    fmt(angle), buttons(n), if (next.model.snapshot.callStyleType != null) ", CallStyle" else "")
                seen = if (prev?.phase == Phase.INCOMING && next.phase == Phase.ONGOING && prev.pkg == next.pkg)
                    FlipPolicy.answered(seen, lid()) else FlipPolicy.start(lid())
            }
        }
        if (next == null && prev != null && orphan?.first == prev.pkg) seen = FlipPolicy.answered(seen, lid())
        // The call is over: so is the mark of its screen on the cover — the next call, even one not answered by us (from
        // the car), gets its own (review 2026-12-23).
        if (next == null && orphan == null) { seen = FlipPolicy.Seen(); routes.clear(); releaseHold(); coverScreenFor = null }
        val talking = next?.phase == Phase.ONGOING || (next == null && orphan != null)
        if (!talking) talkSince = 0L else if (talkSince == 0L) talkSince = android.os.SystemClock.elapsedRealtime()
        if (talking) sampleRoute()
        followHold(next?.takeIf { it.phase == Phase.ONGOING }?.pkg ?: orphan?.first)
        if (!cardFrozen) carScreenOnCover(next)
        if (!cardFrozen) updateCard(next, live)
        if (!cardFrozen && talking) appScreenOnCover(next)
        updateBridge(next, live)
        val liveRing = next?.phase == Phase.INCOMING && next.key !in handled && ringAge(next) < RING_MAX_MS
        if (liveRing || waiting != null || CallerCard.current != null) main.postDelayed(poll, POLL_MS)
        else if (talking || answered.isNotEmpty() || awake.holding) main.postDelayed(poll, ROUTE_POLL_MS)
    }

    /**
     * Our call screen while a call rings on the closed flip. The app's own notification is never hidden: snoozing it
     * (0.3–0.7) lost the app's cancel and update, brought dead calls back as ghosts and kept a new call with the same
     * notification id hidden (on-device stand, 2026-12-16 14:41). On the open phone the app's own notification is there.
     */
    private fun updateCard(next: Call?, calls: List<Call>) {
        val cur0 = CallerCard.current
        val now = android.os.SystemClock.elapsedRealtime()
        // Not one we answered / declined (by key: the app may re-post it, 10:57). [calls] are the live ones: no leftover
        // ringing forever, nothing Do Not Disturb hides.
        val ringing = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled } ?: waiting
        if (cur0?.demo == true && ringing == null) return   // an example on screen: only a real call replaces it
        // A ringing notification that blinks out (withdrawn and posted again) is not the end of the call: keep the
        // screen a moment instead of closing and reopening it (the 10:57 flapping, on either display).
        if (ringing != null) goneAt = 0L
        else if (cur0 != null && !cur0.demo && cur0.key !in handled && Prefs.get(this, Prefs.CARD) &&
            calls.any { it.key == cur0.key } .not()) {
            if (goneAt == 0L) goneAt = now
            if (now - goneAt < GONE_GRACE_MS) return
        }
        // Only on the closed flip, on the cover. The open phone is the apps' own: nothing of ours there, ever (the user,
        // 12-17 13:4x) — their call notifications are on the lock screen again while open ([syncLockscreen]).
        // Between closed and fully open (flex / tent) what is lit counts: opened from closed to 90° is the inner screen.
        val closed = coverClosed()
        // Whatever the angle says (a test included): with the inner display lit the phone is open in someone's hands.
        val innerLit = litClosed() == false
        val cur = CallerCard.current
        if (!Prefs.get(this, Prefs.CARD) || closed != true || innerLit) { CallerCard.hide(this); return }
        if (ringing == null) { CallerCard.hide(this); return }
        // In the car the phone app's own call screen is on the cover instead ([carScreenOnCover]): one call screen, not two.
        if (carScreenFor == ringing.key) { CallerCard.hide(this); return }
        // The app's own call pop-up is on the cover: one call screen, not two. The flip still answers and declines.
        // Kept through a lock and a dark cover (the pop-up stays); dropped in [refresh] for good once opened ([FlipPolicy.ownPopupStill]).
        ownPopup[ringing.key]?.let { importance ->
            if (popupLogged.add(ringing.key)) EventLog.add(this, R.string.log_own_popup, appRef(ringing.pkg), importance)
            CallerCard.hide(this); return
        }
        // Call waiting on the phone app: it shows the second call in its notification of the call in progress (same key,
        // ongoing-call channel, no full-screen intent) and brings its own call screen with the waiting call to the front
        // of the cover — above our card, which lay hidden under it (12-24 00:17, test line through the real dialer).
        // So no card at all (matrix И14). The flip still acts as for any call.
        if (phoneCallWaiting(ringing)) {
            if (popupLogged.add(ringing.key)) EventLog.add(this, R.string.log_waiting_in_app, appRef(ringing.pkg))
            CallerCard.hide(this); return
        }
        // Our card for this call, decided with the app's pop-up rule known: it stays ([appPopsUp]). Not when shown before
        // that (the ranking not there yet): then the rule may still hand the call to the app's pop-up.
        if (ringing.key in popupChecked) cardFor[ringing.key] = android.os.SystemClock.elapsedRealtime()
        val cover = true
        // Who and what the card says: an app may post the number first and the name a moment later, under the same key.
        val s = ringing.model.snapshot
        val openOnly = callId(ringing) in openToAnswer
        val says = listOf(s.personName, s.title, s.text.takeIf { CallModel.isAccountTitle(s.title) }, CallModel.isVideo(s),
            ringing.model.kind, ringing.model.answer != null, openOnly)
        if (cur?.key != ringing.key || cur.cover != cover || says != cardSays) {
            cardSays = says
            LockscreenCalls.learn(this, ringing.pkg, ringing.sbn.notification.channelId)
            val info = CallerCard.infoFrom(this, ringing.model, ringing.sbn.notification, true).copy(cover = cover).let {
                if (openOnly) it.copy(canAnswer = false, note = getString(R.string.note_open_to_answer)) else it }
            CallerCard.show(this, if (cur?.key == ringing.key) info.copy(since = cur.since) else info)
            EventLog.add(this, when { openOnly -> R.string.log_card_shown_open; cover -> R.string.log_card_shown
                else -> R.string.log_card_shown_inner }, appRef(ringing.pkg))
        }
    }

    /** Closed, for what goes on the cover: between closed and fully open (flex / tent) what is lit counts. */
    private fun coverClosed(): Boolean? =
        if (!angle.isNaN() && angle > CLOSED_DEG && angle < OPEN_DEG && !simulated) litClosed() ?: lidClosed() else lidClosed()

    /** The ringing call of the phone app whose own call screen went on the cover for the car ([carScreenOnCover]). */
    private var carScreenFor: String? = null

    /**
     * In a car on the closed flip the phone app's ringing call gets its own call screen on the cover, so that the car's
     * Answer button, which starts that very screen, finds it there and answers ([FlipPolicy.carRingScreen]; left alone,
     * the start goes to the closed inner display and is dropped). Once per call, with "Calls in the car" on, whatever the
     * card setting: it is about the car's button, not our card, which stays away for that call ([updateCard]). Not for
     * call waiting: the app's screen is in front already (И14). Not when its screen is in front for this call already.
     */
    private fun carScreenOnCover(next: Call?) {
        val c = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled }
        if (c == null) { carScreenFor = null; return }
        if (carScreenFor == c.key || phoneCallWaiting(c) || !Prefs.get(this, Prefs.CAR)) return
        if (!FlipPolicy.carRingScreen(c.pkg in PHONE, true, Accessories.car(this), coverClosed(), litClosed() == false)) return
        val n = c.sbn.notification
        val intent = n.fullScreenIntent ?: n.contentIntent ?: return
        carScreenFor = c.key
        if (InFront.now(this, c.pkg, c.sbn.postTime)) return
        main.post { if (openScreen(c, intent, onCover = true)) EventLog.add(this, R.string.log_car_ring_screen, appRef(c.pkg)) }
    }

    /**
     * A call screen put on the cover: the app, the flip's edge and the answer (when it was answered; null: not by us). Once
     * per answer and closing. Not per app and closing: a second call answered on the cover with the flip not moved in
     * between got no screen (bench 12-23 09:06, after a call at 09:06:07). Not per notification either: Telegram posts its
     * call in progress under a new key 0.3 s after it withdraws the ringing one (12-22 22:04).
     */
    private data class CoverMark(val pkg: String, val edge: Int, val answer: Long?)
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
        val a = answered[c.pkg]
        val mark = CoverMark(c.pkg, edgeGen, a?.at)
        if (coverScreenFor == mark) return
        val onCover = a != null && a.onCover && a.at >= lastEdgeAt
        if (!FlipPolicy.coverScreen(c.phase, lidClosed() == true, litClosed() == false, onCover,
                android.os.SystemClock.elapsedRealtime() - lastEdgeAt, COVER_SCREEN_SETTLE_MS)) return
        coverScreenFor = mark
        // Its screen already up for this call (Telegram opens its own): not twice. One from before the call does not count.
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val since = a?.let { System.currentTimeMillis() - (elapsed - it.rang) } ?: c.sbn.postTime
        if (InFront.now(this, c.pkg, since)) return
        val intent = c.sbn.notification.contentIntent ?: c.sbn.notification.fullScreenIntent ?: return
        main.post { if (openScreen(c, intent, onCover = true)) EventLog.add(this, R.string.log_opened_call_screen_cover, appRef(c.pkg)) }
    }

    /**
     * The ringing call, also in Android's call service while a car or Bluetooth device that takes calls is connected:
     * the car and headsets show only calls Android knows of, and these messengers never tell it ([Bridge]). Open or
     * closed alike — nothing of it is on the phone's own screens.
     */
    private fun updateBridge(next: Call?, calls: List<Call>) {
        // Only a messenger's call that is the only call (another one ringing — a SIM call — or going on would make the
        // car's Answer ambiguous and could silence the other's ring), and nothing in call audio.
        val c = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled && it.pkg in Bridge.APPS }
            ?.takeIf { n -> calls.none { it.key != n.key && (it.phase == Phase.INCOMING || it.phase == Phase.ONGOING) } }
            ?.takeIf { !inCallAudio() && Prefs.get(this, Prefs.CAR) && Accessories.carOrBluetooth(this) }
        val now = android.os.SystemClock.elapsedRealtime()
        if (c != null) { bridgeGoneAt = 0L; val s = c.model.snapshot
            Bridge.ring(this, c.key, c.pkg, s.personName ?: s.title, appName(this, c.pkg)); return }
        val w = Bridge.wanted ?: return
        // Its notification blinked out (withdrawn and posted again, 10:57): not the end of the call, as for the card.
        if (calls.none { it.key == w } && w !in handled) {
            if (bridgeGoneAt == 0L) bridgeGoneAt = now
            if (now - bridgeGoneAt < GONE_GRACE_MS) { main.postDelayed({ refresh() }, GONE_GRACE_MS); return }
        }
        bridgeGoneAt = 0L
        val app = Bridge.pkg
        Bridge.end(this, when (FlipPolicy.bridgeEnd(calls.any { it.key == w && it.phase == Phase.ONGOING },
            calls.any { it.pkg == app && it.phase == Phase.ONGOING }, w in handled)) {
            FlipPolicy.BridgeEnd.ANSWERED -> android.telecom.DisconnectCause.ANSWERED_ELSEWHERE
            FlipPolicy.BridgeEnd.LOCAL -> android.telecom.DisconnectCause.LOCAL
            FlipPolicy.BridgeEnd.MISSED -> android.telecom.DisconnectCause.MISSED
        })
    }
    private var bridgeGoneAt = 0L

    private fun snapshot(sbn: StatusBarNotification): CallModel.Snapshot {
        val n = sbn.notification
        val x = n.extras
        val style = x.getString("android.template") == "android.app.Notification\$CallStyle"
        @Suppress("DEPRECATION")
        val person = if (Build.VERSION.SDK_INT >= 33) x.getParcelable(EXTRA_CALL_PERSON, Person::class.java)
            else x.getParcelable(EXTRA_CALL_PERSON) as? Person
        return CallModel.Snapshot(
            pkg = sbn.packageName, key = sbn.key, tag = sbn.tag, channel = n.channelId, category = n.category,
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
        if (simulated && Prefs.test(this)) return   // a test drives the flip
        if (simulated) TestLease.check(this)   // its lease ran out before its alarm came: the hinge again
        safe { onAngle(event.values[0]) }
    }

    /** Test hook: another app's channels, as the listener sees them. */
    fun logChannels(pkg: String) = safe {
        val chs = try { getNotificationChannels(pkg, android.os.Process.myUserHandle()) } catch (e: Exception) {
            EventLog.add(this, R.string.log_channels_failed, pkg, e.javaClass.simpleName, e.message?.take(120)); return@safe }
        for (ch in chs) EventLog.add(this, R.string.log_channel, pkg, ch.id, ch.name, ch.importance, ch.lockscreenVisibility)
    }

    private val heldForTest by lazy { KeepAwake(this) }
    /** Test hook: [pkg] kept awake as while its call rings (an empty name lets it go), apart from the real calls. */
    fun testAwake(pkg: String) = safe { heldForTest.keep(if (pkg.isEmpty()) emptySet() else setOf(pkg)) }

    private var simulated = false

    /** Test hook (adb, DUMP): the flip at [a] degrees, or back to the real sensor when [a] is null. */
    fun simulate(a: Float?) {
        if (a == null) {
            if (!simulated) return
            simulated = false; angle = Float.NaN; settled = null   // real state: from the displays, until
            stopSensor(); startSensor()   // the sensor reports the real angle right after registering
            // 12-18 10:47: left unknown after a test, the call channels stayed visible until the next call came.
            return
        }
        simulated = true
        safe { onAngle(a) }
    }

    private fun onAngle(a: Float) {
        val now = when { a <= CLOSED_DEG -> FlipPolicy.Lid.CLOSED; a >= OPEN_DEG -> FlipPolicy.Lid.OPEN; else -> null }
        if (android.os.SystemClock.elapsedRealtime() - sensorSince < SETTLE_MS) {
            // Right after registering: the current state, not a movement. Note it, act on nothing.
            angle = a
            if (now != null) settled = now == FlipPolicy.Lid.CLOSED
            if (now != null) if (!simulated) Prefs.setLastAngle(this, a)
            if (now != null) syncLockscreen()   // started with a stale saved angle: the channels follow the real one
            if (call != null) seen = FlipPolicy.start(now)
            refresh()
            return
        }
        val tA = android.os.SystemClock.elapsedRealtime()
        // A movement starts when the angle leaves where the flip stood by more than the hinge's wobble: in a hand or in
        // flex mode it reports a degree either way all the time, which kept the flip "moving" — and a call that came
        // in meanwhile would never be answered or declined (matrix А10).
        if (standAngle.isNaN()) { standAngle = a; standSince = tA }
        if (kotlin.math.abs(a - standAngle) >= JITTER_DEG) {
            if (tA - lastAngleAt > STILL_MS || tA - standSince > STILL_MS) moveStart = tA
            standAngle = a; standSince = tA
        }
        lastAngleAt = tA
        val before = lid()
        if (a < OPEN_DEG && (angle.isNaN() || angle >= OPEN_DEG)) leftOpenAt = android.os.SystemClock.elapsedRealtime()
        if (a >= OPEN_DEG) leftOpenAt = 0
        angle = a
        if (now == null || now == before) { if (now != null) settled = now == FlipPolicy.Lid.CLOSED; return }
        settled = now == FlipPolicy.Lid.CLOSED
        if (!simulated) Prefs.setLastAngle(this, a)
        syncLockscreen()   // closed: the apps' call banners off the lock screen; open: back
        val edgeAt = android.os.SystemClock.elapsedRealtime()
        lastEdgeAt = edgeAt
        val gen = ++edgeGen
        acting = null   // a new movement: whatever the last one was doing is over
        // Open: the speaker is let go, the messenger leads its call audio again (the earpiece at the ear). The car or
        // Bluetooth stays: let go, the call would drop to the earpiece and closing again would end a call of the car.
        if (now == FlipPolicy.Lid.OPEN && audioHold.onSpeaker()) releaseHold()
        // Decide on the call as it is now, but act before any card changes.
        cardFrozen = true
        try { refresh() } finally { cardFrozen = false }
        val c = call ?: run { orphanOnLid(now, edgeAt); refresh(); return }
        val keep = if (c.phase == Phase.ONGOING && now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
        val (act0, next) = FlipPolicy.onLid(c.phase, now, seen,
            FlipPolicy.Ctx(Prefs.get(this, Prefs.ANSWER), Prefs.get(this, Prefs.HANG_UP), keep != null))
        seen = next
        // Only a call the user could have seen: one that was ringing before this movement of the flip began. A call that
        // came in while the flip was already moving is neither answered nor declined by it (matrix А10); the next
        // movement decides. A call the system keeps quiet and out of sight: never (matrix А18).
        val ringOrAnswer = act0 == FlipPolicy.Act.ANSWER || act0 == FlipPolicy.Act.DECLINE
        val rangSince = ringSince[c.key]
        val act = when {
            ringOrAnswer && hiddenByDnd(c) -> FlipPolicy.Act.NONE
            ringOrAnswer && (rangSince == null || rangSince >= moveStart) -> {
                EventLog.add(this, R.string.log_came_while_moving, appRef(c.pkg)); FlipPolicy.Act.NONE }
            act0 == FlipPolicy.Act.HANG_UP && emergency(c) -> {
                EventLog.add(this, R.string.log_emergency_kept, appRef(c.pkg)); FlipPolicy.Act.NONE }
            else -> act0
        }
        val phone = c.pkg in PHONE
        // Regular calls: Motorola answers / ends them itself; we step in only if it has not after a moment.
        val wait = if (phone) PHONE_GRACE_MS else 0L
        when (act) {
            FlipPolicy.Act.ANSWER -> {
                handled[c.key] = android.os.SystemClock.elapsedRealtime()   // no stand-in card for it
                acting = c.key
                main.postDelayed({ if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING)) answerVerified(c, 0, gen)
                    else { if (phone) EventLog.add(this, R.string.log_motorola_answered, appRef(c.pkg)); acted(c) } }, wait)
            }
            FlipPolicy.Act.DECLINE -> {
                handled[c.key] = android.os.SystemClock.elapsedRealtime()
                acting = c.key
                main.postDelayed({ if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING)) decline(c, Msg(R.string.log_did_decline_close))
                    acted(c) }, wait)   // another call still ringing gets its card now
            }
            FlipPolicy.Act.HANG_UP -> { coverScreenFor = CoverMark(c.pkg, gen, answered[c.pkg]?.at)   // being ended: its call screen not put on the cover
                main.postDelayed({ if (gen == edgeGen && stillThe(c, Phase.ONGOING)) hangUp(c, Msg(R.string.log_did_hang_up_close)) }, wait) }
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
        val a = answered[c.pkg] ?: return c
        if (c.phase != Phase.INCOMING || c.key == a.key) return c
        // Right after answering: a repost, whatever else the app shows (WhatsApp 15:31). Later only while the app shows no
        // call in progress: with one shown, its new incoming call is call waiting, not the answered call (matrix В8).
        if (age(a) > REPOST_MS && (!audio || c.pkg in shownOngoing)) return c
        val m = c.model
        return c.copy(model = m.copy(phase = Phase.ONGOING, hangUp = m.hangUp ?: m.decline ?: CallModel.STYLE))
    }

    /** Flip Calls leads the call audio only while the flip is closed: it lets go when the flip opens and when the call ends. */
    private fun releaseHold() {
        holdFor = null
        if (audioHold.held == null) return
        audioHold.release()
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
        val (pkg, a) = orphan ?: return
        // Over already — unless just answered: the call audio needs a moment to start ([ORPHAN_SETTLE_MS]).
        if (!inCallAudio() && age(a) > ORPHAN_SETTLE_MS) { answered.remove(pkg); orphan = null; return }
        val keep = if (now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
        val (act, next) = FlipPolicy.onLid(Phase.ONGOING, now, seen,
            FlipPolicy.Ctx(Prefs.get(this, Prefs.ANSWER), Prefs.get(this, Prefs.HANG_UP), keep != null))
        seen = next
        when (act) {
            FlipPolicy.Act.HANG_UP -> { answered.remove(pkg); orphan = null
                send(pkg, a.end ?: return, Msg(R.string.log_did_hang_up_orphan), Msg(R.string.log_how_decline_incoming)) }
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
     * Looked at again until its ranking is there (a call found by the poll may come before it).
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
        if (c.key in cardFor) return
        val channel = c.sbn.notification.channelId
        val loud = c.pkg in PHONE || LockscreenCalls.keptLoud(this, c.pkg, channel)   // read before learn() lowers it
        LockscreenCalls.learn(this, c.pkg, channel)   // for the next call (Telegram's new channels)
        val lit = interactive() && seenLit[c.key] != false
        if (FlipPolicy.appPopsUp(lockClosedNow(), locked(), lit, r.importance, loud)) ownPopup[c.key] = r.importance
    }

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
        val hidden = found && !r.matchesInterruptionFilter() &&
            (r.suppressedVisualEffects and NotificationManager.Policy.SUPPRESSED_EFFECT_FULL_SCREEN_INTENT) != 0
        if (hidden && dndLogged.add(c.key)) EventLog.add(this, R.string.log_dnd_hidden, appRef(c.pkg))
        return hidden
    }

    private fun kept(pkg: String, keep: Route?) =
        EventLog.add(this, R.string.log_kept, appRef(pkg), keep?.let { Msg(it.label) } ?: "?")

    private fun stillThe(c: Call, phase: Phase) = call?.let {
        it.phase == phase && when {
            c.pkg in PHONE -> it.key == c.key && it.sbn.notification.`when` == c.sbn.notification.`when`
            phase == Phase.INCOMING -> it.key == c.key
            else -> it.key == c.key || it.pkg == c.pkg
        }
    } == true

    /**
     * Presses Answer once the inner display is on, then checks that the call was really picked up, and tries again.
     * 2026-12-16 13:35: Signal's Answer opens its call screen; pressed while Motorola was still switching displays,
     * Android dropped the start ("Cannot launch … on default display") and the call kept ringing.
     */
    private fun answerVerified(c: Call, attempt: Int, gen: Int) {
        val dm = getSystemService(DisplayManager::class.java)
        fun innerOn() = simulated || dm?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON
        fun valid() = gen == edgeGen && lidClosed() == false && stillThe(c, Phase.INCOMING)   // closed again: stop
        val start = android.os.SystemClock.elapsedRealtime()
        val go = object : Runnable {
            override fun run() {
                if (!valid()) { if (gen == edgeGen) acted(c); return }
                if (!innerOn()) {
                    if (android.os.SystemClock.elapsedRealtime() - start < 3_000) main.postDelayed(this, 100)
                    else giveBack(c, Msg(R.string.log_inner_off))
                    return
                }
                val cur = call ?: return
                whenShown(cur, ::valid, gone = { if (gen == edgeGen) acted(c) }) {
                    if (!answer(cur, opened = true)) { acted(c); return@whenShown }
                    main.postDelayed({
                        if (!valid()) { if (gen == edgeGen) acted(c); return@postDelayed }
                        if (attempt < 2) {
                            EventLog.add(this@CallListener, R.string.log_retry, appRef(cur.pkg))
                            answerVerified(cur, attempt + 1, gen)
                        } else giveBack(cur, Msg(R.string.log_never_accepted))
                    }, VERIFY_MS)
                }
            }
        }
        main.post(go)
    }

    /** Answering did not take: let the user answer by hand (the app's own call screen; ours again if the flip closes). */
    private fun giveBack(c: Call, why: Msg) {
        EventLog.add(this, R.string.log_app_msg, appRef(c.pkg), why)
        handled.remove(c.key)
        if (acting == c.key) acting = null
        answered.remove(c.pkg)   // it is ringing again: a card, the usual ringing rules
        if (holdFor == c.pkg) releaseHold()
        refresh()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---- actions ------------------------------------------------------------------------------------------------

    /** Opens the calling app's own call screen (its notification's full-screen or tap action), over the lock screen. */
    private fun showCallScreen(what: Int = R.string.log_opened_call_screen, onCover: Boolean = false) {
        val c = call ?: return
        val intent = screenIntent(c) ?: return
        if (openScreen(c, intent, onCover)) EventLog.add(this, what, appRef(c.pkg))
    }

    /** The app's own call screen: its full-screen intent, else its tap action. */
    private fun screenIntent(c: Call): PendingIntent? = c.sbn.notification.let { it.fullScreenIntent ?: it.contentIntent }

    private fun openScreen(c: Call, intent: PendingIntent, onCover: Boolean = false): Boolean = try {
        val o = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 34) o.setPendingIntentBackgroundActivityStartMode(
            if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
            else @Suppress("DEPRECATION") ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        // On the closed phone the cover, named: left to Android the screen goes to the inner display, which is off,
        // and the start is dropped ("Cannot launch … on default display", 2026-12-21).
        if (onCover) coverDisplayId()?.let { o.setLaunchDisplayId(it) }
        intent.send(this, 0, null, null, null, null, o.toBundle())
        true
    } catch (e: Exception) {
        EventLog.add(this, R.string.log_call_screen_failed, appRef(c.pkg), e.javaClass.simpleName)
        false
    }

    private fun locked() = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /** The cover display: the one that is not the inner (default) display. */
    private fun coverDisplayId(): Int? = getSystemService(DisplayManager::class.java)?.displays
        ?.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }?.displayId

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
    private fun whenShown(c: Call, valid: () -> Boolean, gone: () -> Unit, fromCard: Boolean = false, then: () -> Unit) {
        val answer = c.model.answer?.let { intentOf(c, it, decline = false) }
        val screen = screenIntent(c)
        val cover = fromCard && lidClosed() == true
        // On the closed phone always the app's screen first, unlocked too: Android starts nothing on the dark inner
        // display, and an Answer that is a screen needs its app shown (matrix А3а).
        // A regular call needs no screen at all: Android's call service takes it (from the card, and on opening too).
        if (telecomAnswers(c) || (!locked() && !cover) || answer?.isActivity != true || screen == null) { then(); return }
        showing = c.key
        fun finish() { if (showing == c.key) showing = null; if (valid()) then() else gone() }
        if (InFront.now(this, c.pkg)) { main.postDelayed({ finish() }, SHOWN_MARGIN_MS); return }
        // On the closed phone a guess is no good: pressed with the screen not up, Answer does nothing (the dialer) or
        // costs Telegram the microphone. Without usage access, say to open the phone instead.
        if (cover && !InFront.allowed(this)) { showing = null; openToAnswer += callId(c); giveBack(c, Msg(R.string.log_no_usage_cover)); return }
        if (!openScreen(c, screen, onCover = cover)) {
            showing = null
            // Not opened: on the closed phone never pressed blind (Telegram would lose the call), say to open the phone.
            if (cover) { openToAnswer += callId(c); Prefs.setCoverRefused(this, c.pkg, true); giveBack(c, Msg(R.string.log_screen_not_on_cover)) } else then()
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
                if (InFront.now(this@CallListener, c.pkg)) {
                    if (cover) Prefs.setCoverRefused(this@CallListener, c.pkg, false)
                    EventLog.add(this@CallListener, R.string.log_screen_shown, appRef(c.pkg), took)
                    main.postDelayed({ finish() }, SHOWN_MARGIN_MS)
                } else if (took < SHOW_WAIT_MS) main.postDelayed(this, SHOW_POLL_MS)
                else {
                    if (showing == c.key) showing = null
                    // On the closed phone the app's screen did not come up on the cover (Motorola keeps apps that are
                    // not allowed there off it): our card comes back, saying that opening the phone answers.
                    if (cover) { openToAnswer += callId(c); Prefs.setCoverRefused(this@CallListener, c.pkg, true); giveBack(c, Msg(R.string.log_screen_not_on_cover)) }
                    else giveBack(c, Msg(R.string.log_screen_not_shown))
                }
            }
        })
    }

    /** Answer / Decline pressed on our card, for the call with [key] (ignored if that call is gone or another one). */
    fun fromCard(key: String?, answer: Boolean) = safe {
        val c = call?.takeIf { it.phase == Phase.INCOMING && (key == null || it.key == key) }
            ?: waiting?.takeIf { key == null || it.key == key } ?: run {
            CallerCard.hide(this); EventLog.add(this, R.string.log_card_call_gone); return@safe
        }
        val gen = edgeGen
        // Ours goes first: if Answer cannot be pressed here, the card that says to open the phone comes back at once.
        CallerCard.hide(this)
        // Shown to the car too: it goes now, the car stops ringing while the messenger's screen comes up.
        if (Bridge.wanted == c.key) Bridge.end(this, if (answer) android.telecom.DisconnectCause.ANSWERED_ELSEWHERE
            else android.telecom.DisconnectCause.REJECTED)
        if (answer) {
            if (showing == c.key) return@safe   // already waiting for its own screen: one press is enough
            acting = c.key   // no card for another ringing call until this one is picked up
            handled[c.key] = android.os.SystemClock.elapsedRealtime()   // nor ours again for it while its screen comes up
            // A call waiting during another call is no longer [waiting] once handled: it counts while it still rings.
            whenShown(c, { gen == edgeGen && (stillThe(c, Phase.INCOMING) || c.key in ringingKeys) },
                gone = { if (gen == edgeGen) acted(c) }, fromCard = true) {
                // Not taken on the closed flip (Signal's opens a screen; the dialer's never comes up): the card comes
                // back saying to open the phone, not with the same Answer again.
                fun failed() { if (lidClosed() == true) openToAnswer += callId(c); giveBack(c, Msg(R.string.log_card_answer_failed)) }
                if (answer(c, opened = false)) main.postDelayed({
                    if (gen != edgeGen) return@postDelayed
                    if (stillThe(c, Phase.INCOMING) || c.key in ringingKeys) failed() else acted(c)
                }, VERIFY_MS)
                else if (gen == edgeGen && c.key in ringingKeys) failed() else if (acting == c.key) acting = null
            }
        } else decline(c)
        main.postDelayed({ refresh() }, 500)
    }

    /** true if Answer itself was pressed (worth checking that it took). */
    private fun answer(c: Call, opened: Boolean): Boolean {
        handled[c.key] = android.os.SystemClock.elapsedRealtime()
        val m = c.model
        if (m.kind == Kind.OTHER_ACCOUNT) {
            // Cannot be answered here; on an open phone switch the app to that account so it can be answered there.
            if (opened && m.switchAccount != null) press(c, m.switchAccount, Msg(R.string.log_did_switch_account))
            else EventLog.add(this, R.string.log_other_account, appRef(c.pkg))
            return false
        }
        val did = Msg(if (opened) R.string.log_did_answer_open else R.string.log_did_answer_card)
        fun done(ok: Boolean): Boolean {
            if (ok) { val t = android.os.SystemClock.elapsedRealtime()
                answered[c.pkg] = Answered(c.key, t, intentOf(c, m.decline ?: CallModel.STYLE, decline = true),
                    onCover = !opened && lidClosed() == true, rang = ringSince[c.key] ?: t) }
            if (ok && !opened && lidClosed() == true) speakerSoon(c)
            return ok
        }
        // From the card and on opening: the dialer's own Answer is a screen, which on the locked phone did not come up
        // within 3 s of opening, and the call kept ringing (12-24 08:58:45, test line; Motorola answers on a real
        // opening, 12-23 23:30:15, but Flip Calls' "Answer on opening" must not rest on it). Answered already by
        // Motorola: the call is no longer ringing (valid() checks it just before), nothing is pressed.
        if (telecomAnswers(c)) return done(telecomAnswer(c, did))
        val a = m.answer ?: run { EventLog.add(this, R.string.log_no_answer_button, appRef(c.pkg), buttons(c.sbn.notification)); return false }
        // Shown to the car: ours leaves Android's call service first. While it rang, Telecom held the call audio focus,
        // which no other app can take; the messenger asks for it as it answers. Pressed once Telecom has let it go —
        // "pressed" is told now, the check after VERIFY_MS sees whether it took.
        if (Bridge.wanted == c.key) Bridge.end(this, android.telecom.DisconnectCause.ANSWERED_ELSEWHERE)
        if (Bridge.settling()) { Bridge.whenReleased(this) { safe { done(press(c, a, did)) } }; return true }
        return done(press(c, a, did))
    }

    private fun decline(c: Call, what: Msg = Msg(R.string.log_did_decline_card)) {
        handled[c.key] = android.os.SystemClock.elapsedRealtime()
        val d = c.model.decline
        if (Bridge.wanted == c.key) Bridge.end(this, android.telecom.DisconnectCause.REJECTED)
        if (d == null) { EventLog.add(this, R.string.log_no_decline_button, appRef(c.pkg), buttons(c.sbn.notification)); return }
        press(c, d, what, decline = true)
    }

    /**
     * Why closing must not end the call, or null: the speaker chosen while the flip was open (Motorola itself
     * switches to it as the flip closes, so the route right now says nothing about it); a headset, Bluetooth, USB or
     * car audio right now; Android Auto.
     */
    private fun keepReason(edgeAt: Long): Route? {
        if (!Prefs.get(this, Prefs.KEEP_ON_SPEAKER)) return null
        if (Accessories.car(this)) return Route.ANDROID_AUTO
        if (video) return Route.VIDEO   // wherever its sound goes
        audioRoute()?.takeIf { it != Route.SPEAKER }?.let { return it }
        // The route a moment before the flip started closing, not the speaker Motorola switches to while it closes.
        // Before the closing movement began — from wherever the flip stood still (fully open or in tent/flex mode).
        val cut = minOf(edgeAt - ROUTE_SETTLE_MS, if (moveStart > 0 && !simulated) moveStart - 300
            else if (leftOpenAt > 0) leftOpenAt - 300 else Long.MAX_VALUE)
        // Not the app's own start-up route: WhatsApp starts an answered call on the speaker for ~0.5 s, then moves it
        // to the earpiece (15:55:52); closed soon after answering (15:43) that blip read as "the user chose speaker".
        // Only a blip: followed by another route within the window, or the closing began before it could be told apart.
        // A call that stays on the speaker (video calls) keeps it (audit 12-17 #1).
        val list = routes.toList()
        val usable = list.filterIndexed { i, (t, r) ->
            val blip = r == Route.SPEAKER && t < talkSince + STARTUP_ROUTE_MS &&
                ((list.getOrNull(i + 1)?.first ?: Long.MAX_VALUE) < t + STARTUP_ROUTE_MS || cut < t + STARTUP_ROUTE_MS)
            !blip }
        val before = usable.lastOrNull { it.first <= cut } ?: usable.firstOrNull()
        return before?.second
    }

    /** Notes where call audio goes, while the flip is open and not moving. */
    private fun sampleRoute() {
        // Only on a fully open flip: while it closes, Motorola already moves call audio to the speaker.
        // Also in tent / flex mode, as long as the flip stands still (a route choice made there counts too).
        val still = android.os.SystemClock.elapsedRealtime() - lastAngleAt > STILL_MS
        val open = if (angle.isNaN()) lidClosed() == false else angle >= OPEN_DEG || (angle >= FLEX_DEG && still)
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
        if (h == null) { EventLog.add(this, R.string.log_no_hang_up_button, appRef(c.pkg), buttons(c.sbn.notification)); return }
        press(c, h, what)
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
    private fun telecomAnswer(c: Call, what: Msg): Boolean = try {
        @Suppress("DEPRECATION")   // still the call service's way for an app with ANSWER_PHONE_CALLS that is no dialer
        getSystemService(TelecomManager::class.java).acceptRingingCall()
        EventLog.add(this, R.string.log_pressed, appRef(c.pkg), what, "Telecom")
        true
    } catch (e: Exception) {
        EventLog.add(this, R.string.log_press_failed, appRef(c.pkg), "Telecom", e.javaClass.simpleName)
        false
    }

    /** One call, not its notification key: apps post every call under the same key; the dialer keeps `when` per call. */
    private fun callId(c: Call) = "${c.key}@${c.sbn.notification.`when`}"

    /** Presses [which]: [CallModel.STYLE] = the CallStyle intent for the call's phase, else the button with that index. */
    private fun press(c: Call, which: Int, what: Msg, decline: Boolean = false): Boolean {
        val n = c.sbn.notification
        val intent = intentOf(c, which, decline)
        val how: Any = if (which == CallModel.STYLE) "CallStyle"
            else n.actions?.getOrNull(which)?.let { Msg(R.string.log_how_button, Msg(R.string.quoted, it.title)) } ?: "?"
        if (intent == null) { EventLog.add(this, R.string.log_button_gone, appRef(c.pkg), how); return false }
        return send(c.pkg, intent, what, how)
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

    private fun send(pkg: String, intent: android.app.PendingIntent, what: Msg, how: Any): Boolean {
        return try {
            // Some buttons open the app's call screen (an activity). From the background Android allows that only
            // with "display over other apps" granted to this app; pass that right on.
            val o = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 36) o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
            else if (Build.VERSION.SDK_INT >= 34) @Suppress("DEPRECATION") o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            // A button that opens a screen, on the closed phone: on the cover (the inner display is dark, nothing starts there).
            if (intent.isActivity && lidClosed() == true) coverDisplayId()?.let { o.setLaunchDisplayId(it) }
            val options = o.toBundle()
            intent.send(this, 0, null, null, null, null, options)
            EventLog.add(this, R.string.log_pressed, appRef(pkg), what, how)
            true
        } catch (e: Exception) {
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
    private fun speakerSoon(c: Call) {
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
        for (delay in listOf(400L, 800L, 1_500L, 3_500L, 6_000L, 10_000L)) main.postDelayed({
            if (instance !== this || lidClosed() != true || audioRoute() != null || audioHold.held != null) return@postDelayed
            if (away != null && delay < 3_500L) return@postDelayed   // still time for the messenger to move it there
            val on = call?.let { it.pkg == c.pkg && it.phase == Phase.ONGOING } ?: (orphan?.first == c.pkg && inCallAudio())
            if (!on) return@postDelayed   // still ringing, or over already
            val am = getSystemService(AudioManager::class.java) ?: return@postDelayed
            val bt = Accessories.bluetoothDevice(am)
            val to = bt ?: am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            holdFor = c.pkg
            if (to == null || !audioHold.hold(to)) {
                holdFor = null
                EventLog.add(this, R.string.log_speaker_failed, appRef(c.pkg), Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
                return@postDelayed
            }
            // Android makes Flip Calls the call's lead once its call audio plays, and the audio chip switches a moment
            // later: on this phone ~0.45 s from the request to Android's "communication device changed" (12-23 22:09,
            // the hardware log: voip_playback -> speaker). Checked a few times, not once at a fixed moment that may come
            // just before the switch; a Bluetooth call link takes longer to come up.
            fun check(left: Int) {
                if (instance !== this || audioHold.held == null || holdFor != c.pkg) return
                val ok = audioHold.took()
                if (!ok && left > 0) { main.postDelayed({ check(left - 1) }, 400L); return }
                if (!ok) releaseHold()
                EventLog.add(this, when { bt != null && ok -> R.string.log_moved_to; ok -> R.string.log_speaker_on
                    else -> R.string.log_speaker_failed }, appRef(c.pkg), Msg(audioRoute()?.label ?: R.string.route_earpiece_near))
            }
            main.postDelayed({ check(if (bt != null) 2 else 4) }, if (bt != null) 2_000L else 400L)
        }, delay)
    }

    /**
     * The hold follows its call: let go once that call is no longer the one going on (another may ring or go on: its own
     * audio), or the speaker once the inner display is lit (flex / tent: at the ear); taken back when the messenger took
     * the lead again, at most [MAX_RETAKES] times a call.
     */
    private fun followHold(talkPkg: String?) {
        if (audioHold.held == null) return
        when {
            talkPkg == null || talkPkg != holdFor -> releaseHold()
            audioHold.onSpeaker() && (lidClosed() != true || litClosed() == false) -> releaseHold()
            // The messenger set its call mode again and leads: back to the earpiece inside the closed phone, taken back;
            // to a real place (Bluetooth, a headset, its own speaker) its choice stands — let go.
            audioHold.lost() && audioRoute() != null -> releaseHold()
            audioHold.lost() && audioHold.retakes < MAX_RETAKES -> if (audioHold.retake())
                EventLog.add(this, R.string.log_audio_retaken, appRef(talkPkg))
            audioHold.lost() -> { EventLog.add(this, R.string.log_speaker_failed, appRef(talkPkg),
                Msg(audioRoute()?.label ?: R.string.route_earpiece_near)); releaseHold() }
        }
    }

    /** The held call audio followed a device that came or went ([CallAudio]): said in the journal. */
    private fun audioMoved(d: AudioDeviceInfo?) {
        val app = appRef(call?.pkg ?: orphan?.first ?: return)
        if (d == null) { EventLog.add(this, R.string.log_audio_released); return }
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
        sensorSince = android.os.SystemClock.elapsedRealtime()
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
