package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Phase

/**
 * What Flip Calls decides, over an explicit picture of the phone and the call — pure, no Android types, covered by unit
 * and property tests (the rows of the matrix in FLIP-CALLS.md). [CallListener] gathers the picture and does what is
 * decided. The older rules are in [FlipPolicy].
 */
object Decide {
    const val OPEN_DEG = 150f    // razr: fully open ≈ 180°
    const val CLOSED_DEG = 15f   // razr: closed ≈ 0°
    const val FLEX_DEG = 45f            // a still flip from here up: its call audio route counts
    const val UNFOLD_DEG = 30f          // razr: unfolding lights the inner display from about here
    const val STILL_MS = 700L           // no hinge report this long: the flip stands still
    const val JITTER_DEG = 3f           // the hinge's wobble in a hand or flex mode: no movement
    const val SETTLE_MS = 2_000L        // sensor reports this soon after registering are the current state
    const val ROUTE_SETTLE_MS = 800L    // route changes this close to the closing edge are Motorola's
    const val MOVE_MARGIN_MS = 300L     // and this close before the movement began
    const val STARTUP_ROUTE_MS = 1_500L // an answered call's first route may be the app's own blip
    const val RING_MAX_MS = 150_000L    // a "ringing" notification older than this is a leftover
    const val GONE_GRACE_MS = 900L      // the shown call's notification may blink out this long
    const val REPOST_MS = 8_000L        // after we answered: the app's reposts are not a new call
    const val ANSWERED_MAX_MS = 6 * 3600_000L
    const val ORPHAN_SETTLE_MS = 6_000L // after answering: time for the call audio to start
    const val COVERED_SETTLE_MS = 500L  // our card lost the top: looked at after this, by when a cover put to sleep is dark
    const val COVERED_MAX = 5           // and put back on top at most this often a ring
    const val COVERED_LOOK_MS = 50L     // meanwhile looked at this often: is the window over it the messenger's own
    const val SHOWN_CHECK_MS = 1_000L   // a card the system has not shown by then (no entrance, no focus) starts anew;
                                        // shown ones took the focus 0.03–0.65 s after resuming (12-29, 25 cards)
    const val SHOWN_RETRY_MAX = 2       // at most this often a ring

    // android.view.Display.STATE_*
    const val STATE_UNKNOWN = 0
    const val STATE_OFF = 1
    const val STATE_ON = 2
    // android.app.NotificationManager.Policy.SUPPRESSED_EFFECT_FULL_SCREEN_INTENT
    private const val SUPPRESSES_FULL_SCREEN = 4

    // ---- the flip ---------------------------------------------------------------------------------------------

    /**
     * Closed (true) or open by which display is lit; null if that says nothing. [inner], [cover]: Display states.
     * [shut] ([shut]): the hinge itself says the flip is shut, and then it is, whatever is lit: an app's wake lock
     * lights the inner display of the closed phone (Signal's "signal:full-wakeup" on a cold start, 12-29 09:29: no
     * card at all, matrix О29).
     */
    fun litClosed(inner: Int?, cover: Int?, shut: Boolean = false): Boolean? = when {
        shut -> true
        // Not only ON: the open phone's inner screen dozes (always-on clock, DOZE / DOZE_SUSPEND) when a call comes
        // in — that is still the open phone (12-17 14:27, our card went to the dark cover of an open phone).
        inner != null && inner != STATE_OFF && inner != STATE_UNKNOWN -> false
        inner == STATE_OFF && cover != null && cover != STATE_OFF -> true
        else -> null
    }

    /** The angle's own word: closed, open, or null in between (and for no angle). */
    fun lidAt(angle: Float): FlipPolicy.Lid? = when {
        angle <= CLOSED_DEG -> FlipPolicy.Lid.CLOSED
        angle >= OPEN_DEG -> FlipPolicy.Lid.OPEN
        else -> null
    }

    /**
     * The flip is physically shut: at [CLOSED_DEG] or less, as reported since the sensor was registered. Not by the
     * angle saved from before a restart ([Hinge.lastAngleAt] 0): the phone may have been opened since.
     */
    fun shut(h: Hinge): Boolean = h.lastAngleAt > 0 && lidAt(h.angle) == FlipPolicy.Lid.CLOSED

    /** The inner display of a shut flip lit by an app's wake lock: what Android pops up then may go there, unseen. */
    fun wokenInner(inner: Int?, shut: Boolean): Boolean = shut && litClosed(inner, null) == false

    /**
     * The flip was unfolded — the end of the app's pop-up on the cover ([FlipPolicy.ownPopupStill]): it is taken to be
     * open ([closed] false) and the hinge is past where unfolding lights the inner display. Below that a lit inner
     * display is an app's wake lock, which changes nothing about the pop-up (matrix И4, О29).
     */
    fun unfolded(closed: Boolean?, angle: Float): Boolean = closed == false && !(angle <= UNFOLD_DEG)

    /** Between closed and fully open: flex or tent. */
    fun between(angle: Float): Boolean = angle > CLOSED_DEG && angle < OPEN_DEG

    /** true closed, false open, null unknown: the hinge angle (with [settled] in between), else which display is lit. */
    fun lidClosed(angle: Float, settled: Boolean?, litClosed: () -> Boolean?): Boolean? =
        if (angle.isNaN()) litClosed() else lidAt(angle)?.let { it == FlipPolicy.Lid.CLOSED } ?: settled

    /** Closed, for what goes on the cover: between closed and fully open (flex / tent) what is lit counts. */
    fun coverClosed(angle: Float, lidClosed: Boolean?, litClosed: Boolean?): Boolean? =
        if (between(angle)) litClosed ?: lidClosed else lidClosed

    /** Closed, for the lock screen: the inner screen lit means open; else the flip. */
    fun lockClosed(lidClosed: Boolean?, litClosed: Boolean?): Boolean? = if (litClosed == false) false else lidClosed

    /**
     * The hinge and what it did lately (elapsed times, ms). [settled]: the last fully open or closed, kept in between
     * (hysteresis), so a half-open flip, a wobble around 150° or a closing that started half-way is no new edge.
     * [stand]: where the flip stands, give or take [JITTER_DEG], since [standSince]. [moveStart]: the first report of the
     * current movement, after [STILL_MS] without one. [lastAngleAt]: the last report, 0 before any. [sensorSince]: when
     * the sensor was registered.
     */
    data class Hinge(
        val angle: Float = Float.NaN,
        val settled: Boolean? = null,
        val stand: Float = Float.NaN,
        val standSince: Long = 0L,
        val moveStart: Long = 0L,
        val lastAngleAt: Long = 0L,
        val leftOpenAt: Long = 0L,
        val sensorSince: Long = 0L,
    )

    /** What a hinge report is: the state right after registering, a movement with no new side, or an edge to [Report.lid]. */
    enum class Turn { SETTLING, MOVING, EDGE }
    data class Report(val hinge: Hinge, val turn: Turn, val lid: FlipPolicy.Lid?)

    fun report(h: Hinge, a: Float, t: Long, litClosed: () -> Boolean?): Report {
        val now = lidAt(a)
        val side = now?.let { it == FlipPolicy.Lid.CLOSED }
        val settling = t - h.sensorSince < SETTLE_MS
        // A movement starts when the angle leaves where the flip stood by more than the hinge's wobble: in a hand or in
        // flex mode it reports a degree either way all the time, which kept the flip "moving" — and a call that came
        // in meanwhile would never be answered or declined (matrix А10). Where it stands is noted from the very first
        // report on, the one after registering too: else the first movement after a start had no beginning, and every
        // call counted as come while it was moving (matrix А7). A first report of all that is no such state: before it
        // the hinge was still, so a movement begins with it.
        var stand = h.stand
        var standSince = h.standSince
        var moveStart = h.moveStart
        if (stand.isNaN()) {
            stand = a; standSince = t
            if (!settling) moveStart = t
        } else if (kotlin.math.abs(a - stand) >= JITTER_DEG) {
            if (t - h.lastAngleAt > STILL_MS || t - standSince > STILL_MS) moveStart = t
            stand = a; standSince = t
        }
        // Right after registering: the current state, not a movement to act on. (2026-12-16 13:26: an update restarted
        // the service during a Signal call, the saved angle said open, the first report said closed, and the call was
        // ended.)
        if (settling) return Report(h.copy(angle = a, settled = side ?: h.settled, stand = stand, standSince = standSince,
            moveStart = moveStart, lastAngleAt = t), Turn.SETTLING, now)
        val before = lidClosed(h.angle, h.settled, litClosed)
        var leftOpenAt = h.leftOpenAt
        if (a < OPEN_DEG && (h.angle.isNaN() || h.angle >= OPEN_DEG)) leftOpenAt = t
        if (a >= OPEN_DEG) leftOpenAt = 0
        val next = Hinge(a, side ?: h.settled, stand, standSince, moveStart, t, leftOpenAt, h.sensorSince)
        return Report(next, if (side == null || side == before) Turn.MOVING else Turn.EDGE, now)
    }

    // ---- displays ---------------------------------------------------------------------------------------------

    /**
     * A display as the choice of the cover sees it; [private]: an app's own display (Display.FLAG_PRIVATE: Android Auto's
     * virtual displays, a virtual device's), never the phone's panel; [builtIn]: one of the phone's own panels, as far as
     * Android says. Not FLAG_PRESENTATION: the razr's cover has it (12-29 20:30: the cover left out by it, the messengers'
     * call screens were started on the dark inner display and refused).
     */
    data class Screen(val id: Int, val state: Int, val private: Boolean = false, val builtIn: Boolean = true)

    /** The display the card is started on: the inner one (id 0) or the cover. */
    fun cardDisplay(cover: Boolean, screens: List<Screen>): Int? = if (!cover) 0 else coverDisplay(screens)

    /**
     * The cover display: the phone's own panel that is not the inner one, lit or not. Never chosen by what is lit: in a
     * car Android Auto's virtual display (id 180) was lit while the cover slept, and the card was started there and
     * refused (12-29 15:27, matrix О31). The phone's panels are there from its start, so they have the lowest ids;
     * displays made later come after them.
     */
    fun coverDisplay(screens: List<Screen>): Int? =
        screens.filter { it.id != 0 && it.builtIn && !it.private }.minOfOrNull { it.id }

    // ---- which calls count ------------------------------------------------------------------------------------

    /** Do Not Disturb keeps this call quiet and its full screen away (by the notification's ranking, if there is one). */
    fun dndHidden(ranked: Boolean, matchesFilter: Boolean, suppressedEffects: Int): Boolean =
        ranked && !matchesFilter && (suppressedEffects and SUPPRESSES_FULL_SCREEN) != 0

    /**
     * Whether a call we answered that has no notification ([ofOrphan]: the ringing one is its app's) is to be taken for
     * going on beside a new one. Call audio is all there is to tell, and it does not say whose: with another app's call
     * in progress ([otherAppOn]) it may well be that one's. A Telegram call over within [ORPHAN_SETTLE_MS], the next
     * app's call answered before that ran out, was taken for going on for as long as that call lasted, and a new
     * Telegram call got no card (matrix А1). Not sure, the card: never no call screen at all.
     */
    fun besideCall(callAudio: Boolean, ofOrphan: Boolean, otherAppOn: Boolean): Boolean =
        callAudio && ofOrphan && !otherAppOn

    /**
     * Why a ringing call is not followed at all (matrix А17, А19, В8), or null: it is. [besideCall]: another call of its
     * app, answered by us, goes on and has no notification — the new one is the app's to show and the user's to decide,
     * as beside a call with a notification; followed, it would take the flip from the call going on.
     */
    fun dropped(ringing: Boolean, ringAgeMs: Long, besideCall: Boolean = false, dndHidden: () -> Boolean): String? = when {
        !ringing -> null
        ringAgeMs >= RING_MAX_MS -> "stale_ring"
        besideCall -> "call_waiting_in_app"
        dndHidden() -> "dnd_hidden"
        else -> null
    }

    /**
     * An incoming-shaped notification of an app whose call we answered [ageMs] ago, under another key than that call's,
     * is that call reposted (WhatsApp 15:31) — if it says the same caller ([sameCaller], [CallModel.sameCaller]):
     * another caller is another call, call waiting (matrix В8). The same one: right after answering, whatever else the
     * app shows; later only while call audio runs and the app shows no call in progress ([showsOngoing]).
     *
     * One taken for the repost at an earlier look ([takenBefore]) does not stop being it because the app now shows a
     * call in progress: that is a second call, answered in the app. It turned back into a ringing call then: a card for
     * the answered call (matrix Б5), and closing ended the second call, the only one still taken for in progress (В8).
     * With no call audio it is let go as before.
     */
    fun repost(phase: Phase, key: String, answeredKey: String, ageMs: Long, callAudio: Boolean, showsOngoing: Boolean,
               sameCaller: Boolean = true, takenBefore: Boolean = false): Boolean =
        phase == Phase.INCOMING && key != answeredKey && sameCaller &&
            !(ageMs > REPOST_MS && (!callAudio || showsOngoing && !takenBefore))

    /**
     * A notification of the app that stands for the call we answered: its call in progress (or a repost taken for it),
     * or the answered one still ringing under its key. Another ringing one is another call.
     */
    fun ofAnswered(phase: Phase, key: String, answeredKey: String): Boolean = phase == Phase.ONGOING || key == answeredKey

    /** A call we answered is over: nothing of the app's left and no call audio, or its call in progress came and went. */
    fun answeredOver(ageMs: Long, hasCall: Boolean, talked: Boolean, callAudio: Boolean): Boolean =
        ageMs > ANSWERED_MAX_MS || (!hasCall && (talked || (ageMs > ORPHAN_SETTLE_MS && !callAudio)))

    /** A call we answered that has no notification (Telegram), still going: closing must end it (matrix В11). */
    fun orphan(ageMs: Long, hasCall: Boolean, canEnd: Boolean, callAudio: Boolean): Boolean =
        !hasCall && canEnd && (callAudio || ageMs <= ORPHAN_SETTLE_MS)

    // ---- the app's own pop-up ---------------------------------------------------------------------------------

    /**
     * What was decided of each ringing call's pop-up ([FlipPolicy.appPopsUp]), by notification key; [call]: the call on
     * that key, its key and `when` (the dialer posts every call under one key).
     *
     * Both answers are kept through a blink of the notification. A call seen with the pop-up is judged again, and may
     * lose it (locked meanwhile, the screen off). A call seen without it is not: whether Android pops the dialer's call
     * up once more when its notification is posted anew was never seen; not sure, the card — else our card, not yet up
     * for it (another call's is, or the flip closed a moment ago), never came, and there was no call screen at all.
     */
    class PopUps {
        private val popped = mutableMapOf<String, String>()
        private val none = mutableMapOf<String, String>()

        /** [call] was seen without the pop-up: it does not get one later. */
        fun without(key: String, call: String) = none[key] == call

        /** [call] popped up before: it pops up again where it did, the inner display woken meanwhile or not. */
        fun with(key: String, call: String) = popped[key] == call

        fun decided(key: String, call: String, popsUp: Boolean) {
            if (popsUp) { popped[key] = call; none.remove(key) } else none[key] = call
        }

        /** The flip was opened: the pop-ups are gone and do not come back ([FlipPolicy.ownPopupStill]). */
        fun opened() { none.putAll(popped); popped.clear() }

        /** The calls on the keys [over] are over: the next call on such a key is judged anew. */
        fun forget(over: (String) -> Boolean) { popped.keys.removeIf(over); none.keys.removeIf(over) }
    }

    // ---- the card ---------------------------------------------------------------------------------------------

    /**
     * The ringing notification the card is up for is gone: since when ([goneAt], 0 it is there), and whether the card
     * still waits for it (matrix А14). [waitable]: our own card is up for a call that is gone and was not answered by us.
     * [over]: Telecom said that call stopped ringing ([telecomRing]): no blink, nothing to wait for.
     */
    fun blink(ringing: Boolean, waitable: Boolean, goneAt: Long, now: Long, over: Boolean = false): Pair<Long, Boolean> = when {
        ringing -> 0L to false
        !waitable || over -> goneAt to false
        else -> { val since = if (goneAt == 0L) now else goneAt; since to (now - since < GONE_GRACE_MS) }
    }

    /**
     * When to look at the calls again: [every] ms on, or when the wait for a gone notification runs out ([due], 0 no
     * wait) if that is sooner. Each look puts the next one off, so a look [every] ms on came 1.0–1.9 s after the
     * notification went: the card of a caller who gave up stayed over a second (matrix А12).
     */
    fun nextLook(every: Long, due: Long, now: Long): Long = if (due > now) minOf(every, due - now) else every

    /**
     * [ringing]: a call rings that the card could be for. [lidClosed]: what the flip says; [coverClosed]: what counts for
     * the cover; [innerLit]: the inner display is lit and says open ([litClosed] false: never of a shut flip).
     * [carScreen], [appPopup], [waitingInApp]: another call screen is on the cover for this call — the phone app's in a
     * car, the app's own pop-up, the phone app's call waiting.
     */
    data class CardPicture(
        val cardOn: Boolean,
        val ringing: Boolean,
        val lidClosed: Boolean?,
        val coverClosed: Boolean?,
        val innerLit: Boolean,
        val carScreen: Boolean = false,
        val appPopup: Boolean = false,
        val waitingInApp: Boolean = false,
    )

    /** The card: shown, or why not; the name in lower case is the audit's reason. */
    enum class Card { SHOW, NONE_RINGING, CARD_OFF, INNER_LIT, LID_UNKNOWN, LID_OPEN, CAR_SCREEN, APP_POPUP, CALL_WAITING_IN_APP }

    fun card(p: CardPicture): Card = when {
        !p.ringing -> Card.NONE_RINGING
        !p.cardOn -> Card.CARD_OFF
        // Only on the closed flip, on the cover. The open phone is the apps' own: nothing of ours there, ever. With the
        // inner display lit and the flip not shut (tent, a saved angle not yet confirmed) it is taken to be open in
        // someone's hands.
        p.innerLit && p.lidClosed != false -> Card.INNER_LIT
        p.coverClosed == null -> Card.LID_UNKNOWN
        !p.coverClosed -> Card.LID_OPEN
        p.innerLit -> Card.INNER_LIT
        p.carScreen -> Card.CAR_SCREEN
        p.appPopup -> Card.APP_POPUP
        p.waitingInApp -> Card.CALL_WAITING_IN_APP
        else -> Card.SHOW
    }

    /**
     * Our card lost the top of the cover while its call rings: another app's window came over it (a messenger's own
     * full-screen call window, started by its notification 0.18 s after the card, 12-29). It is put back — on the closed
     * phone only the card is on the cover while it rings — unless it is on top after all ([onTop]); not once the cover
     * is dark (the power key: putting it back would light it again); and only [COVERED_MAX] times a ring ([times] so
     * far), so that two windows taking the top from each other end there.
     */
    fun comeBack(onTop: Boolean, coverState: Int?, times: Int): Boolean =
        !onTop && coverState == STATE_ON && times < COVERED_MAX

    /** The phone app's own call screen goes on the cover for the car's Answer button (see [FlipPolicy.carRingScreen]). */
    fun carScreen(already: Boolean, waitingInApp: Boolean, phoneApp: Boolean, car: Boolean,
                  coverClosed: Boolean?, innerLit: Boolean): Boolean =
        !already && !waitingInApp && FlipPolicy.carRingScreen(phoneApp, true, car, coverClosed, innerLit)

    // ---- answering --------------------------------------------------------------------------------------------

    /**
     * Before Answer, the app's own call screen is brought up: its Answer is a screen itself, and the phone is locked or
     * answering on the cover (matrix А3а, А7). A call Android's call service takes needs no screen.
     */
    fun screenFirst(telecom: Boolean, locked: Boolean, onCover: Boolean, answerIsScreen: Boolean, hasScreen: Boolean): Boolean =
        !telecom && (locked || onCover) && answerIsScreen && hasScreen

    // ---- the flip during a call -------------------------------------------------------------------------------

    /** Where call audio goes, if not the earpiece; and the other reasons closing does not end a call. */
    enum class Route { SPEAKER, BLUETOOTH, HEADSET, CAR, ANDROID_AUTO, VIDEO }

    /** Whether the route now says what the user chose: a fully open flip, or a still one in tent / flex mode. */
    fun routeCounts(angle: Float, lidClosed: Boolean?, sinceLastReportMs: Long): Boolean =
        if (angle.isNaN()) lidClosed == false
        else angle >= OPEN_DEG || (angle >= FLEX_DEG && sinceLastReportMs > STILL_MS)

    /**
     * What is known at a closing: [route] now; [samples] of the route noted while open (time, route), oldest first;
     * [talkSince] when the call began.
     */
    data class Closing(
        val keepOn: Boolean,
        val car: Boolean,
        val video: Boolean,
        val route: Route?,
        val edgeAt: Long,
        val moveStart: Long,
        val leftOpenAt: Long,
        val talkSince: Long,
        val samples: List<Pair<Long, Route?>>,
    )

    /**
     * Why closing must not end the call, or null: the speaker chosen while the flip was open (Motorola itself switches
     * to it as the flip closes, so the route right now says nothing about it); a headset, Bluetooth, USB or car audio
     * right now; Android Auto; a video call (matrix В1–В6).
     */
    fun keepReason(c: Closing): Route? {
        if (!c.keepOn) return null
        if (c.car) return Route.ANDROID_AUTO
        if (c.video) return Route.VIDEO   // wherever its sound goes
        if (c.route != null && c.route != Route.SPEAKER) return c.route
        // The route a moment before the flip started closing, not the speaker Motorola switches to while it closes.
        // Before the closing movement began — from wherever the flip stood still (fully open or in tent/flex mode).
        val moved = if (c.moveStart > 0) c.moveStart else c.leftOpenAt
        val cut = minOf(c.edgeAt - ROUTE_SETTLE_MS, if (moved > 0) moved - MOVE_MARGIN_MS else Long.MAX_VALUE)
        // Not the app's own start-up route: WhatsApp starts an answered call on the speaker for ~0.5 s, then moves it
        // to the earpiece (15:55:52); closed soon after answering (15:43) that blip read as "the user chose speaker".
        // Only a blip: followed by another route within the window, or the closing began before it could be told apart.
        // A call that stays on the speaker (video calls) keeps it (audit 12-17 #1).
        val usable = c.samples.filterIndexed { i, (t, r) ->
            val blip = r == Route.SPEAKER && t < c.talkSince + STARTUP_ROUTE_MS &&
                ((c.samples.getOrNull(i + 1)?.first ?: Long.MAX_VALUE) < t + STARTUP_ROUTE_MS || cut < t + STARTUP_ROUTE_MS)
            !blip }
        return (usable.lastOrNull { it.first <= cut } ?: usable.firstOrNull())?.second
    }

    // The call audio while Flip Calls holds it ([CallAudio], matrix Г2, О21). Android takes the device from the app that
    // leads the call only, and the lead goes to whoever set its call mode last, so a messenger takes it back whenever it
    // sets its mode again.
    const val SWITCH_MS = 2_000L          // a device just asked for may not be where the call is heard yet
    const val RETAKE_WINDOW_MS = 10_000L
    const val RETAKE_MAX = 10             // taken back this often within the window: somebody answers each time, let be
    const val UNHEARD_MS = 5_000L         // taken back and still not heard for this long: somebody outranks us
    // Not two requests of ours at once: AudioService.setMode posts its update with SENDMSG_REPLACE, and one more call of
    // the app that already leads (no change of leader) would replace the pending one that carried the change.
    const val RETAKE_GAP_MS = 300L
    const val RETAKE_CHECK_MS = 700L      // after our request: looked at again, change reported or not
    const val ELSEWHERE_WAIT_MS = 3_500L  // answered with a headset, Bluetooth or a car there: the app's time to move it

    /**
     * A hold as it is now: [onHeld] the call is heard on the held device; [speaker] that device is the speaker;
     * [closed] the flip; [speakerOk] the speaker may be used; [voip] the audio mode is a messenger call's (not a ring,
     * not a phone call); [elsewhere] the call is heard on a real place, not the earpiece; [taken] it has been heard on
     * the held device before; [sinceMs] since that device was chosen; [askedMs] since Flip Calls last set the mode;
     * [recent] retakes within the window; [unheardMs] since the first retake the held device has not been heard since.
     */
    data class Held(
        val onHeld: Boolean,
        val speaker: Boolean,
        val closed: Boolean,
        val speakerOk: Boolean,
        val voip: Boolean,
        val elsewhere: Boolean,
        val taken: Boolean,
        val sinceMs: Long,
        val askedMs: Long,
        val recent: Int,
        val unheardMs: Long,
    )

    enum class Lead { KEEP, RETAKE, LET_GO, GIVE_UP }

    /**
     * What to do about it. Back on the earpiece of the closed phone: taken again. A speaker, Bluetooth or headset the
     * messenger chose itself stands; on the open flip nothing is fought for.
     */
    fun lead(h: Held): Lead = when {
        h.speaker && !h.speakerOk -> Lead.LET_GO
        h.onHeld || !h.voip -> Lead.KEEP
        h.elsewhere -> if (h.taken || h.sinceMs > SWITCH_MS) Lead.LET_GO else Lead.KEEP
        !h.closed -> Lead.LET_GO
        h.askedMs < RETAKE_GAP_MS -> Lead.KEEP
        h.recent >= RETAKE_MAX || h.unheardMs > UNHEARD_MS -> Lead.GIVE_UP
        else -> Lead.RETAKE
    }

    // ---- a call Android's call service leads (a messenger on Core-Telecom) ----------------------------------------

    // Telecom is the privileged leader of such a call's audio, so [CallAudio] cannot take it. Its route is asked for
    // through an InCallService instead ([SpeakerInCallService]), by the same rules.

    /** Where Telecom says a call is heard. UNKNOWN: not told. */
    enum class At { EARPIECE, SPEAKER, BLUETOOTH, HEADSET, OTHER, UNKNOWN }

    /**
     * Whether the in-call service follows a call: only a self-managed one of a watched messenger ([pkg]: its phone
     * account's package). SIM calls and other apps' calls are none of its business.
     */
    fun telecomTakes(selfManaged: Boolean, pkg: String?, messengers: Set<String>): Boolean =
        selfManaged && pkg != null && pkg in messengers

    /**
     * A call answered on the closed flip that is to go on the speaker, as Telecom has it: [active] STATE_ACTIVE;
     * [closed] the flip; [route] where the audio already is, if not the earpiece; [at] what Telecom says; [others] calls
     * in Telecom that are not followed (SIM, other apps); [away] a headset, Bluetooth or car was there at the answer,
     * [sinceMs] ago; [bluetooth] a Bluetooth or car device can take the call now.
     */
    data class Wanted(
        val active: Boolean,
        val closed: Boolean,
        val route: Route?,
        val at: At,
        val others: Int,
        val away: Boolean,
        val sinceMs: Long,
        val bluetooth: Boolean,
    )

    /**
     * What Telecom is to be asked for now, or null: nothing (yet). Only a call on the earpiece is moved, never beside a
     * call that is not ours to steer. With something connected at the answer the app gets its time to move the call
     * there; left on the earpiece, it goes to the Bluetooth or car device, else the speaker, as with our own hold.
     */
    fun telecomAsk(w: Wanted): At? = when {
        !w.closed || !w.active || w.others > 0 -> null
        w.route != null || w.at != At.EARPIECE -> null
        w.away && w.sinceMs < ELSEWHERE_WAIT_MS -> null
        w.bluetooth -> At.BLUETOOTH
        else -> At.SPEAKER
    }

    /** A followed call's state in Telecom: ringing, being disconnected, disconnected (or removed), anything else. */
    enum class Line { RINGING, ENDING, ENDED, ON }

    /** [rings]: it is a ringing call. [gaveUp]: it just ended while ringing. */
    data class Ring(val rings: Boolean, val gaveUp: Boolean)

    /**
     * A followed call, ringing before or not ([rang]), is now at [line]. A call that ends while it rings is over at once:
     * unlike its notification it does not blink ([blink]), so its card waits for nothing (bench 12-29 21:24: the card
     * stayed 1.13 s after the caller gave up, Telecom had said so within 5 ms).
     */
    fun telecomRing(rang: Boolean, line: Line): Ring = when (line) {
        Line.RINGING -> Ring(rings = true, gaveUp = false)
        Line.ENDING -> Ring(rings = rang, gaveUp = false)
        Line.ENDED -> Ring(rings = false, gaveUp = rang)
        Line.ON -> Ring(rings = false, gaveUp = false)
    }

    /**
     * The ringing notifications ([ringing]: key to the package that posted it) that are over once Telecom says a call of
     * [pkg] stopped ringing: matched by the package only, Telecom knows nothing of notifications.
     */
    fun ringOverKeys(pkg: String, ringing: Map<String, String>): Set<String> = ringing.filterValues { it == pkg }.keys

    /** A call Telecom leads that we asked onto [target] at [since] (elapsed ms): followed by the rules of [lead]. */
    class Routed(val target: At, private val since: Long) {
        private var taken = false                  // heard on [target] at least once
        private val retakes = ArrayDeque<Long>()
        private var unheardSince = 0L              // the first retake it has not been heard since; 0: none
        private var askedAt = since

        /**
         * What to do now. A call on hold or beside one that is not ours ([others]) is left alone, but the speaker is
         * let go of all the same once it may not be used ([speakerOk]).
         */
        fun judge(at: At, active: Boolean, others: Int, closed: Boolean, speakerOk: Boolean, now: Long): Lead {
            val on = at == target
            if (on) { taken = true; unheardSince = 0L }
            while (retakes.isNotEmpty() && now - retakes.first() >= RETAKE_WINDOW_MS) retakes.removeFirst()
            val elsewhere = !on && at != At.EARPIECE && at != At.UNKNOWN
            return lead(Held(on, target == At.SPEAKER, closed, speakerOk, active && others == 0, elsewhere, taken,
                now - since, now - askedAt, retakes.size, if (unheardSince == 0L) 0L else now - unheardSince))
        }

        /** Asked again. True if it had been heard there and this is the first try since: a loss to be told of, once. */
        fun retake(now: Long): Boolean {
            val news = taken && unheardSince == 0L
            if (unheardSince == 0L) unheardSince = now
            retakes.addLast(now)
            askedAt = now
            return news
        }

        /**
         * Letting go: whether the earpiece is to be asked for. Only if we put the call on the speaker (or are about to),
         * it has not gone to a real place since, and no call that is not ours is there.
         */
        fun backToEarpiece(at: At, others: Int): Boolean =
            target == At.SPEAKER && others == 0 && (at == At.SPEAKER || at == At.EARPIECE || at == At.UNKNOWN)
    }

    /** What a flip edge does to the call followed: [policy] by [FlipPolicy], [act] what is done, [why] they differ. */
    data class Verdict(val policy: FlipPolicy.Act, val act: FlipPolicy.Act, val seen: FlipPolicy.Seen, val why: String?)

    /**
     * The flip reached [lid] with a call. [rangSince]: when it was first seen ringing; [moveStart]: when this movement
     * began. Only a call the user could have seen is answered or declined: one ringing before the movement began
     * (matrix А10). A call Do Not Disturb keeps out of sight: never (matrix А18). An emergency call is never ended (В9).
     */
    fun edge(phase: Phase, lid: FlipPolicy.Lid, seen: FlipPolicy.Seen, answerOn: Boolean, hangUpOn: Boolean, keep: Route?,
             rangSince: Long?, moveStart: Long, dndHidden: () -> Boolean, emergency: () -> Boolean): Verdict {
        val (policy, next) = FlipPolicy.onLid(phase, lid, seen, FlipPolicy.Ctx(answerOn, hangUpOn, keep != null))
        val ringOrAnswer = policy == FlipPolicy.Act.ANSWER || policy == FlipPolicy.Act.DECLINE
        val why = when {
            ringOrAnswer && dndHidden() -> "dnd_hidden"
            ringOrAnswer && (rangSince == null || rangSince >= moveStart) -> "came_while_moving"
            policy == FlipPolicy.Act.HANG_UP && emergency() -> "emergency"
            else -> null
        }
        return Verdict(policy, if (why == null) policy else FlipPolicy.Act.NONE, next,
            why ?: keep?.takeIf { policy == FlipPolicy.Act.KEPT }?.name?.lowercase())
    }
}
