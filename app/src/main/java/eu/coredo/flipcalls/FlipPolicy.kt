package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Phase

/**
 * What opening or closing the flip does to a call — pure logic, covered by unit tests. The same for every app.
 *
 *  - Ringing, flip seen closed → opening answers.
 *  - Ringing, flip seen open (it rang on an open phone, or opening did not answer) → closing declines.
 *  - Call in progress, flip seen open → closing hangs up, unless the call is on the speaker, a headset, Bluetooth,
 *    USB or car audio, or in Android Auto ([Ctx.keep]).
 * "Seen" means during this call, so a flip that is just lying closed never ends anything.
 */
object FlipPolicy {
    enum class Lid { OPEN, CLOSED }
    enum class Act { NONE, ANSWER, DECLINE, HANG_UP, KEPT }

    /** What the flip has done during the current call (and its current phase). */
    data class Seen(val open: Boolean = false, val closed: Boolean = false)

    data class Ctx(val answerOnOpen: Boolean = true, val endOnClose: Boolean = true, val keep: Boolean = false)

    /** The flip state when a call starts or changes phase (null = unknown: nothing armed). */
    fun start(lid: Lid?): Seen = Seen(open = lid == Lid.OPEN, closed = lid == Lid.CLOSED)

    /** The call moved from ringing to talking: what was seen of the flip still counts for closing. */
    fun answered(s: Seen, lid: Lid?): Seen = Seen(open = s.open || lid == Lid.OPEN, closed = false)

    /** The flip reached [lid] (an edge, not a repeat): the action and what is seen now. */
    fun onLid(phase: Phase, lid: Lid, s: Seen, ctx: Ctx): Pair<Act, Seen> {
        val now = if (lid == Lid.OPEN) s.copy(open = true) else s.copy(closed = true)
        val act = when (phase) {
            Phase.INCOMING -> when {
                lid == Lid.OPEN && s.closed && ctx.answerOnOpen -> Act.ANSWER
                lid == Lid.CLOSED && s.open && ctx.endOnClose -> Act.DECLINE
                else -> Act.NONE
            }
            Phase.ONGOING -> when {
                lid == Lid.CLOSED && s.open && ctx.endOnClose -> if (ctx.keep) Act.KEPT else Act.HANG_UP
                else -> Act.NONE
            }
        }
        // After answering, the flip counts as "seen closed → opened" no more: a later close may end the call.
        return act to if (act == Act.ANSWER) Seen(open = true) else now
    }

    /**
     * Whether the calling app's own call screen goes on the cover now (the user, 12-22: during a call the cover shows the
     * app's call screen, never one of Flip Calls). For a call in progress on the closed flip whose inner screen is dark:
     * at once if it was answered on the cover since the flip last moved ([answeredOnCover]), else once the flip has been
     * still for [settleMs] (closed during a call kept on the speaker or Bluetooth).
     *
     * The same for every app, the phone app included: after an answer from the card the dialer's call screen does not
     * come up by itself (12-23 08:18, a SIM call — the cover stayed on Motorola's clock), and Motorola lets it on the
     * cover (12-23 08:44: started there, shown at 1080×923). There is no app here on purpose.
     */
    fun coverScreen(phase: Phase, closed: Boolean, innerLit: Boolean, answeredOnCover: Boolean, sinceEdgeMs: Long,
                    settleMs: Long): Boolean =
        phase == Phase.ONGOING && closed && !innerLit && (answeredOnCover || sinceEdgeMs >= settleMs)

    /**
     * Whether Android pops up the ringing app's own call notification on the cover (a heads-up) when the call comes —
     * then our card would be a second call screen next to it (12-23 16:02, in the car: closed, unlocked, the dialer's
     * pop-up and our card both, answered in the pop-up). All of it must hold, when the call is first seen:
     * - [closed]: on the open phone nothing of ours is shown, and a call first seen open gets its card if it is closed
     *   later without being declined (from tent, "end on close" off): its pop-up is not shown again on the cover;
     * - not [locked]: locked, the call channels are off the lock screen and nothing pops up ([LockscreenCalls]);
     * - [interactive]: with the screen off Android starts the app's full-screen call screen instead of a pop-up, and
     *   that one does not come to the cover by itself (О16);
     * - [importance] (the notification's ranking, null if unknown) HIGH or more;
     * - [keptLoud]: a channel we cannot quiet — the default dialer's (Android keeps its importance whatever we set) or
     *   one that is no call channel to us. A messenger's call channel is quieted while closed and unlocked; one that is
     *   still loud when the call comes is a race (Telegram makes a new channel), and dropping the card for it could
     *   leave no call screen at all.
     */
    fun appPopsUp(closed: Boolean?, locked: Boolean, interactive: Boolean, importance: Int?, keptLoud: Boolean): Boolean =
        closed == true && !locked && interactive && importance != null && importance >= IMPORTANCE_HIGH && keptLoud

    /**
     * The phone app's ringing call is call waiting: it shows it in its notification of the call in progress (ongoing-call
     * channel, ongoing, no full-screen intent) and its own call screen with the waiting call comes to the front of the
     * cover. A new call alone has the incoming-call channel and a full-screen intent (12-24 00:17, the real dialer).
     */
    fun phoneCallWaiting(phoneApp: Boolean, ringing: Boolean, fullScreen: Boolean, ongoing: Boolean, channel: String?): Boolean =
        phoneApp && ringing && !fullScreen && ongoing && channel?.contains("ongoing", ignoreCase = true) == true

    /**
     * The phone app's own call screen goes on the cover while its call rings, in place of our card: in a car (Android
     * Auto) on the closed flip. The car's Answer button is the phone app's own: Android Auto starts the app's call screen
     * on the inner display, which is closed, and Android drops that start ("Cannot launch … on default display", result
     * 102); the call rang on, with Flip Calls off as well (car emulator, 2026-12-28 13:45:18 and 13:45:49). With that
     * screen already open on the cover the start reaches it and the call is answered (13:53:00). The steering wheel's
     * call key answers either way (13:44:58). Messengers' calls do not come to the car's screen as calls at all.
     */
    fun carRingScreen(phoneApp: Boolean, ringing: Boolean, car: Boolean, closed: Boolean?, innerLit: Boolean): Boolean =
        phoneApp && ringing && car && closed == true && !innerLit

    /** A lease taken in start [bootThen] of the phone, running to [until] (elapsed time), still holds at [now] in start
     *  [bootNow]: elapsed time starts again at each start, so a lease from an earlier one has ended (see Prefs.test). */
    fun leaseLive(bootThen: Int, bootNow: Int, until: Long, now: Long): Boolean = bootThen == bootNow && now < until

    /** A key that stopped ringing at [endedAt] rings again at [now]: a next call on it, not a blink of the last one. */
    fun nextCallOnKey(endedAt: Long, now: Long, blinkMs: Long): Boolean = now - endedAt > blinkMs

    /** The call shows Android's name for an emergency number (whole, case and spaces aside) — see CallListener.emergency. */
    fun emergencyByName(shown: List<String>, names: Set<String>): Boolean {
        val n = names.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        return shown.any { it.trim().lowercase() in n }
    }

    /**
     * The app's pop-up, decided at the call's start ([appPopsUp]), still stands in for our card while the flip stays
     * closed — through a lock and a dark cover too: the pop-up stays then, and our card come back beside it made two
     * call screens (12-24 13:35:53: the real dialer's pop-up with its buttons, above our card, after the power key
     * while it rang; 13:30:51 the test messenger's). Up to then the card came back on a lock or a dark cover (review
     * 12-23 took the pop-up for gone with them; it is not). One way: once the flip was opened ([had] false from then
     * on), the card stays for that call — opening answers it anyway.
     */
    fun ownPopupStill(had: Boolean, closed: Boolean): Boolean = had && closed

    /**
     * A test's angle trace, "<ms>:<degrees>,…": times in ms from its start, ascending, up to [TRACE_MAX_MS]; angles 0–360.
     * null if it is anything else.
     */
    fun parseTrace(s: String): List<Pair<Long, Float>>? {
        var last = 0L
        val out = s.split(',').map { p ->
            val ms = p.substringBefore(':', "").trim().toLongOrNull() ?: return null
            val deg = p.substringAfter(':', "").trim().toFloatOrNull() ?: return null
            if (ms < last || ms > TRACE_MAX_MS || !(deg >= 0f && deg <= 360f)) return null
            last = ms
            ms to deg
        }
        return out.takeIf { it.size <= TRACE_MAX_POINTS }
    }
    private const val TRACE_MAX_MS = 60_000L
    private const val TRACE_MAX_POINTS = 500

    /** [android.app.NotificationManager.IMPORTANCE_HIGH], here so that the tests run without Android. */
    const val IMPORTANCE_HIGH = 4
}
