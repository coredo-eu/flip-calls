package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Phase
import eu.coredo.flipcalls.Decide.Route

/**
 * A phone for the property tests: the hinge, the two displays, the notifications of calls and what the user does to
 * them, and around the pure decisions ([Decide], [FlipPolicy], [CallModel]) the bookkeeping CallListener does with them,
 * in its order (refresh, updateCard, onAngle, answering). The bookkeeping is a model of CallListener, not CallListener:
 * a change there that is not a change of a decision must be made here too.
 *
 * Time goes in 50 ms steps; after each the matrix rows (FLIP-CALLS.md) are checked against what the phone really did,
 * told apart from what Flip Calls thinks: the physical angle, what the user chose, when a call came.
 */
object Sim {
    const val TG = "telegram"      // shows no notification of a call in progress (matrix В11)
    const val WA = "whatsapp"
    const val PHONE = "phone"      // the dialer: every call under one key

    sealed interface Ev
    data class Move(val to: Int, val ms: Int) : Ev
    data class Wobble(val reports: Int) : Ev
    data class Wait(val ms: Int) : Ev
    data class Ring(val app: String, val video: Boolean = false, val emergency: Boolean = false) : Ev
    data object CallerGivesUp : Ev       // or answered / declined on another device
    data object OtherSideEnds : Ev
    data object AnsweredInApp : Ev
    data object CardAnswer : Ev
    data object CardDecline : Ev
    data class Blink(val ms: Int) : Ev   // the ringing notification withdrawn and posted again
    data object Repost : Ev              // the answered call posted anew as an incoming one (WhatsApp)
    data object Chatter : Ev             // a message notification of a messenger: CallListener looks again
    data class Locked(val on: Boolean) : Ev
    data class Dnd(val on: Boolean) : Ev
    data class Car(val on: Boolean) : Ev
    data class Screen(val on: Boolean) : Ev
    data object AppWakesInner : Ev       // an app's wake lock lights the inner display of the closed phone (О29)
    data class Output(val route: Route?) : Ev   // the user picks where the call sounds

    data class Prefs(val card: Boolean = true, val answer: Boolean = true, val hangUp: Boolean = true,
                     val keepSpeaker: Boolean = true)

    /** [justStarted]: the flip has not moved yet since the service registered the hinge sensor. */
    data class Scenario(val angle: Int, val locked: Boolean, val prefs: Prefs, val events: List<Ev>,
                        val justStarted: Boolean = false) {
        override fun toString() = "start at $angle°, ${if (locked) "locked" else "unlocked"}" +
            (if (justStarted) ", the service just started" else "") +
            (if (prefs == Prefs()) "" else ", $prefs") + ": " + events.joinToString(" → ")
    }

    class Result(val violations: Map<String, String>, val checked: Map<String, Int>)

    fun run(s: Scenario): Result = Phone(s).run()

    private const val STEP = 50L
    private const val INNER_FROM = 30f   // the razr lights the inner display from about here

    private class Note(val key: String, val app: String, var phase: Phase, val posted: Long, val video: Boolean,
                       val emergency: Boolean, val repost: Boolean = false, val caller: String)

    private data class Ans(val key: String, val at: Long, val onCover: Boolean, val talked: Boolean, val rang: Long,
                           val caller: String?)

    /** What the sim itself knows about a ringing call, independent of Flip Calls. */
    private class Truth(var rang: Long, var popup: Boolean, var carScreen: Boolean, var hidden: Boolean = false,
                        var everHidden: Boolean = false,
                        /**
                         * Whether the pop-up is still there cannot be said for sure: posted within a blink of the last call
                         * on its key, or the flip was part open since.
                         */
                        var unsure: Boolean = false,
                        /** An app's wake lock lit the inner display while it rang. */
                        var woken: Boolean = false,
                        /** Flip Calls opened the phone app's own call screen on the cover for it (in a car). */
                        var carOpened: Boolean = false,
                        /** The flip was fully opened while it rang: closed again, И10. */
                        var opened: Boolean = false)

    private class Phone(private val s: Scenario) {
        private val prefs = s.prefs
        private var t = 100_000L
        private val violations = linkedMapOf<String, String>()
        private val checked = mutableMapOf<String, Int>()
        private var eventNo = -1

        // ---- the physical phone -------------------------------------------------------------------------------
        private var angle = s.angle.toFloat()
        private var locked = s.locked
        private var screenOn = true
        private var wake = false
        private var dnd = false
        private var car = false
        private var userRoute: Route? = null
        private var routeSince = t
        private var motoSpeaker = false
        private var openSince = if (s.angle >= 150) t else Long.MAX_VALUE   // fully open and still since
        private var reportedAt = 0L
        private val notes = linkedMapOf<String, Note>()
        private val talking = mutableSetOf<String>()      // owners whose call audio runs
        private val truth = mutableMapOf<String, Truth>() // by key, while ringing
        private val goneAt = mutableMapOf<String, Long>() // keys whose notification went, and when
        private var serial = 0
        private var callers = 0   // every call from a caller of its own; the answered one posted anew keeps its caller

        // ---- Flip Calls' state, as CallListener keeps it ------------------------------------------------------
        private var flip = Decide.lidAt(angle).let { Decide.Hinge(angle = angle,
            settled = it?.let { l -> l == FlipPolicy.Lid.CLOSED }, sensorSince = t) }
        private var seen = FlipPolicy.Seen()
        private var call: CallModel.Call? = null
        private var waiting: CallModel.Call? = null
        private var video = false
        private var acting: String? = null
        private val handled = mutableSetOf<String>()
        private val unpressed = mutableSetOf<String>()
        private fun claim(key: String) { handled += key; unpressed += key }
        private fun pressing(key: String) { handled += key; unpressed -= key }
        private val answered = mutableMapOf<String, Ans>()
        private var orphan: Pair<String, Ans>? = null
        private val ringSince = mutableMapOf<String, Long>()
        private val popupChecked = mutableSetOf<String>()
        private val ownPopup = mutableSetOf<String>()
        private val popUps = Decide.PopUps()
        private val takenAsRepost = mutableSetOf<String>()
        /** [CallListener.callId]: the key and the notification's `when`, which a blink keeps and a next call does not. */
        private fun callId(key: String) = "$key@${notes[key]?.posted}"
        private var card: String? = null
        private var cardShows = 0
        private var cardGoneAt = 0L
        private var graceEnds = 0L
        private val cardFor = mutableMapOf<String, Long>()
        private val ringEnded = mutableMapOf<String, Long>()
        private var ringingKeys = emptySet<String>()
        /** What the user declined or answered on the card, or a closing declined. */
        private val dealt = mutableSetOf<String>()
        /** Apps of which a second call began ringing while their first one was on. */
        private val secondRang = mutableSetOf<String>()
        /** Apps whose call now on was answered through Flip Calls (by the flip or the card). */
        private val viaUs = mutableSetOf<String>()
        /**
         * Ringing calls Flip Calls once took for the answered call posted anew, though they are calls of their own (В8, a
         * row of its own): what follows from that is not counted against other rows.
         */
        private val misread = mutableSetOf<String>()
        private var carScreenFor: String? = null
        private val routes = ArrayDeque<Pair<Long, Route?>>()
        private var talkSince = 0L
        private var edgeGen = 0
        private var frozen = false
        private var pollAt = Long.MAX_VALUE
        private val tasks = mutableListOf<Pair<Long, () -> Unit>>()

        /** A decision the flip made, with what was true when its movement began. */
        private data class Done(val act: FlipPolicy.Act, val key: String, val owner: String)
        private val done = mutableListOf<Done>()

        private class Before(val still: Long, val openFor: Long, val closed: Boolean, val shown: Pair<String, Long>?,
                             val ring: Pair<String, Long>?, val talk: String?, val talking: Boolean, val start: Long,
                             val route: Route?,
                             val routeFor: Long, val car: Boolean, val video: Boolean, val emergency: Boolean)
        private var move: Before? = null

        fun run(): Result {
            sensor()
            pass(3_000)
            if (!s.justStarted) {   // a first movement, there and back, so that the next one is told from standing
                val at = angle
                for (a in listOf(if (at >= 150f) at - 10 else at + 10, at)) { angle = a; sensor(); pass(1_000) }
            }
            s.events.forEachIndexed { i, e -> eventNo = i; apply(e); pass(STEP) }
            eventNo = s.events.size
            pass(3_000)
            return Result(violations, checked)
        }

        // ---- the displays -------------------------------------------------------------------------------------
        private val unfolded get() = angle >= INNER_FROM
        private fun innerState() = when {
            unfolded -> if (screenOn) 2 else 3          // ON, or the always-on clock (DOZE)
            wake -> 2
            else -> 1
        }
        private fun coverState() = if (!unfolded && screenOn) 2 else 1
        private fun litClosed() = Decide.litClosed(innerState(), coverState(), Decide.shut(flip))
        private fun lidClosed() = Decide.lidClosed(flip.angle, flip.settled, ::litClosed)
        private fun lid() = lidClosed()?.let { if (it) FlipPolicy.Lid.CLOSED else FlipPolicy.Lid.OPEN }
        private fun coverClosed() = Decide.coverClosed(flip.angle, lidClosed(), litClosed())
        private fun route(): Route? = userRoute ?: if (motoSpeaker) Route.SPEAKER else null

        // ---- what happens -------------------------------------------------------------------------------------
        private fun apply(e: Ev) {
            when (e) {
                is Move -> move(e.to.toFloat(), e.ms)
                is Wobble -> repeat(e.reports) { i ->
                    pass(100)
                    val base = angle
                    val w = base + if (i % 2 == 0) 1.5f else -1.5f
                    // a wobble does not take the flip over a threshold
                    angle = if ((w <= 15f) == (base <= 15f) && (w >= 150f) == (base >= 150f)) w.coerceIn(0f, 360f) else base
                    sensor()
                    angle = base
                }
                is Wait -> pass(e.ms.toLong())
                is Ring -> ring(e)
                CallerGivesUp -> ringing().lastOrNull { !it.repost }?.let { remove(it.key); refresh() }
                OtherSideEnds -> {
                    val owner = notes.values.firstOrNull { it.phase == Phase.ONGOING }?.app ?: talking.firstOrNull() ?: return
                    notes.values.filter { it.app == owner && (it.phase == Phase.ONGOING || it.repost) }.map { it.key }.forEach(::remove)
                    talking -= owner
                    viaUs -= owner
                    if (owner == PHONE) remove("$PHONE-waiting")   // the dialer posts it as a call of its own: a new ring
                    refresh()
                }
                AnsweredInApp -> ringing().lastOrNull()?.let { n ->
                    // A new call starts with a route of its own, as in [picked]: a speaker chosen in a call that is
                    // over was taken for chosen in this one, and В2 wanted it kept.
                    if (talking.isEmpty()) { userRoute = null; routeSince = t }
                    if (n.app == TG) remove(n.key) else { n.phase = Phase.ONGOING; talking += n.app; truth.remove(n.key) }
                    refresh()
                }
                CardAnswer -> card?.let { k -> notes[k]?.takeIf { angle <= 15f && it.phase == Phase.INCOMING } }?.let { n ->
                    pressing(n.key)
                    dealt += n.key
                    card = null   // the card goes first ([CallListener.fromCard])
                    picked(n, onCover = true)
                }
                CardDecline -> card?.let { k -> notes[k]?.takeIf { angle <= 15f && it.phase == Phase.INCOMING } }?.let { n ->
                    pressing(n.key)
                    dealt += n.key
                    card = null
                    remove(n.key)
                    refresh()
                }
                // (in a car the dialer's screen takes the card's place when its call is posted anew: matrix Д9)
                is Blink -> ringing().lastOrNull { !it.repost && !(car && it.app == PHONE) && t - (truth[it.key]?.rang ?: t) < 100_000 }
                    ?.let { blink(it, e.ms.toLong()) }
                Chatter -> if (call != null || answered.isNotEmpty() || card != null) refresh()
                Repost -> repost()
                is Locked -> locked = e.on
                is Dnd -> dnd = e.on
                is Car -> { car = e.on; if (talking.isNotEmpty()) refresh() }
                is Screen -> { screenOn = e.on; if (!e.on) wake = false }
                AppWakesInner -> if (!unfolded) wake = true
                is Output -> if (talking.isNotEmpty()) { userRoute = e.route; routeSince = t; sampleRoute() }
            }
        }

        private fun ringing() = notes.values.filter { it.phase == Phase.INCOMING }

        private fun ring(e: Ring) {
            val waitingCall = e.app == PHONE && notes.values.any { it.app == PHONE && it.phase == Phase.ONGOING }
            val key = if (e.app == PHONE) { if (waitingCall) "$PHONE-waiting" else PHONE } else "${e.app}-${++serial}"
            if (key in notes) return   // the dialer's one key is taken
            notes[key] = Note(key, e.app, Phase.INCOMING, t, e.video && e.app != PHONE, e.emergency && e.app == PHONE,
                caller = "caller ${++callers}")
            val goneBefore = goneAt.remove(key)
            since.keys.removeIf { it.endsWith(" $key") }   // the timers of the last call on this key are not this one's
            val closed = angle <= 15f
            truth[key] = Truth(t, popup = e.app == PHONE && !unfolded && !locked && screenOn && !wake,
                carScreen = e.app == PHONE && car && closed,
                unsure = !closed || goneBefore != null && t - goneBefore <= 3_000)
            if (e.app in talking) secondRang += e.app
            refresh()                       // the first look finds the screen as it was: dark stays dark for the pop-up rule
            if (!dnd) screenOn = true
        }

        private fun remove(key: String) {
            notes.remove(key)
            truth.remove(key)
            goneAt[key] = t
        }

        private fun blink(n: Note, ms: Long) {
            val before = card == n.key
            val shows = cardShows
            val since = truth[n.key]
            notes.remove(n.key)
            refresh()
            pass(ms)
            notes[n.key] = n
            goneAt.remove(n.key)
            // the dialer's pop-up went with its notification: posted again, it pops up only if it would now
            // a repost is the app alive, not a ghost; a pop-up can be lost by it, not counted as gained
            since?.let { it.rang = t; it.popup = it.popup && !locked && screenOn; truth[n.key] = it }
            refresh()
            // Not while Do Not Disturb hides the call: А18 wants that card gone, and it goes at the next look, which the
            // blink is (the card was up only because Do Not Disturb came on a moment ago).
            if (before && ms < 900 && angle <= 15f && !wake && !dnd && ringing().size == 1) check("А14", card == n.key && cardShows == shows) {
                "a ${ms} ms blink of the notification: the card ${if (card != n.key) "went away" else "was drawn anew"}" }
        }

        private fun repost() {
            val a = answered[WA] ?: return
            if (t - a.at > 5_000 || WA !in talking || ringing().any { it.app == WA }) return
            notes.values.filter { it.app == WA && it.phase == Phase.ONGOING }.forEach { remove(it.key) }
            val key = "$WA-${++serial}"
            notes[key] = Note(key, WA, Phase.INCOMING, t, false, false, repost = true, caller = a.caller!!)
            refresh()
        }

        private fun move(to: Float, ms: Int) {
            val from = angle
            if (to == from) return
            val m = before(from)
            move = m
            val first = done.size
            val steps = maxOf(1, (ms / STEP).toInt())
            for (i in 1..steps) {
                pass(STEP)
                val was = unfolded
                angle = from + (to - from) * i / steps
                if (!was && unfolded) { screenOn = true; wake = false }
                if (to < from && angle < 80f && talking.isNotEmpty() && userRoute == null) motoSpeaker = true
                if (angle >= 80f) motoSpeaker = false
                openSince = if (angle >= 150f) minOf(openSince, t) else Long.MAX_VALUE
                sensor()
                if (talking.isNotEmpty()) sampleRoute()
            }
            after(m, done.drop(first), to)
            move = null
        }

        // ---- Flip Calls ---------------------------------------------------------------------------------------
        private fun model(n: Note, phase: Phase) = CallModel.Call(
            CallModel.Snapshot(n.app, n.key, postTime = n.posted, video = n.video, personName = n.caller), phase,
            CallModel.Kind.NORMAL,
            answer = CallModel.STYLE, decline = CallModel.STYLE, hangUp = CallModel.STYLE)

        private fun dndHidden() = Decide.dndHidden(true, !dnd, if (dnd) 4 else 0)
        private fun age(a: Ans) = t - a.at

        private fun refresh() {
            val audio = talking.isNotEmpty()
            val shownOngoing = notes.values.filter { it.phase == Phase.ONGOING }.map { it.app }.toSet()
            val calls = notes.values.map { n ->
                val a = answered[n.app]
                val asRepost = a != null && Decide.repost(n.phase, n.key, a.key, age(a), audio, n.app in shownOngoing,
                    CallModel.sameCaller(a.caller, CallModel.caller(model(n, n.phase).snapshot, CallModel.Kind.NORMAL)),
                    n.key in takenAsRepost)
                if (asRepost) takenAsRepost += n.key
                if (asRepost && !n.repost) misread += n.key
                model(n, if (asRepost) Phase.ONGOING else n.phase)
            }
            handled.retainAll(notes.keys)
            unpressed.retainAll(handled)
            takenAsRepost.retainAll(notes.keys)
            val ring = calls.filter { it.phase == Phase.INCOMING }
            val before = ringingKeys
            ringingKeys = ring.map { it.key }.toSet()
            (before - ringingKeys).forEach { ringEnded[it] = t }
            ringingKeys.forEach { k -> ringEnded.remove(k)?.let { if (FlipPolicy.nextCallOnKey(it, t, 3_000)) {
                cardFor.remove(k); popUps.forget { it == k } } } }
            ring.forEach { ringSince.getOrPut(it.key) { t } }
            ringSince.keys.retainAll(ring.map { it.key }.toSet())
            cardFor.entries.removeIf { (k, at) -> k in handled || (k !in ringSince && t - at > 3_000) }
            popUps.forget { it in handled || (it !in ringSince && t - (ringEnded[it] ?: 0L) > 3_000) }
            ring.filter { it.key !in popupChecked }.forEach { c ->
                popupChecked += c.key
                cardFor.entries.removeIf { t - it.value > 120_000 }
                val id = callId(c.key)
                if (c.key !in cardFor && !popUps.without(c.key, id)) {
                    val popsUp = FlipPolicy.appPopsUp(Decide.lockClosed(lidClosed(), litClosed()), locked,
                        screenOn && (popUps.with(c.key, id) || !Decide.wokenInner(innerState(), Decide.shut(flip))),
                        FlipPolicy.IMPORTANCE_HIGH, c.pkg == PHONE)
                    if (popsUp) ownPopup += c.key
                    popUps.decided(c.key, id, popsUp)
                }
            }
            popupChecked.retainAll(ringSince.keys); ownPopup.retainAll(ringSince.keys)
            if (ownPopup.isNotEmpty() && !FlipPolicy.ownPopupStill(true,
                    !Decide.unfolded(Decide.lockClosed(lidClosed(), litClosed()), flip.angle))) {
                ownPopup.clear(); popUps.opened() }
            answered.entries.forEach { e -> if (!e.value.talked && e.key in shownOngoing) e.setValue(e.value.copy(talked = true)) }
            fun shownFor(owner: String, a: Ans) = calls.any { it.snapshot.owner == owner && Decide.ofAnswered(it.phase, it.key, a.key) }
            answered.entries.removeIf { (owner, a) -> Decide.answeredOver(age(a), shownFor(owner, a), a.talked, audio) }
            orphan = answered.entries.firstOrNull { (owner, a) ->
                Decide.orphan(age(a), shownFor(owner, a), true, audio) }?.toPair()
            val live = calls.filter { c ->
                Decide.dropped(c.phase == Phase.INCOMING, t - (ringSince[c.key] ?: t),
                    Decide.besideCall(audio, orphan?.first == c.snapshot.owner,
                        calls.any { it.phase == Phase.ONGOING && it.snapshot.owner != c.snapshot.owner })) { dndHidden() } == null }
            val prev = call
            if (live.none { it.key == acting && it.phase == Phase.INCOMING }) acting = null
            val lastAnswered = answered.maxByOrNull { it.value.at }?.key
            val next = CallModel.pick(live, prev?.key, handled, acting, lastAnswered)
            call = next
            waiting = CallModel.waiting(live, next, handled)
            video = if (next != null) CallModel.isVideo(next.snapshot) ||
                (video && next.phase == Phase.ONGOING && (prev == null || prev.snapshot.owner == next.snapshot.owner))
                else video && orphan != null
            if (next != null && (next.key != prev?.key || next.phase != prev.phase))
                seen = if (prev?.phase == Phase.INCOMING && next.phase == Phase.ONGOING && prev.snapshot.owner == next.snapshot.owner)
                    FlipPolicy.answered(seen, lid()) else FlipPolicy.start(lid())
            if (next == null && prev != null && orphan?.first == prev.snapshot.owner) seen = FlipPolicy.answered(seen, lid())
            if (next == null && orphan == null) { seen = FlipPolicy.Seen(); routes.clear() }
            val talk = next?.phase == Phase.ONGOING || (next == null && orphan != null)
            if (!talk) talkSince = 0L else if (talkSince == 0L) talkSince = t
            if (talk) sampleRoute()
            if (!frozen) carScreen(next)
            if (!frozen) updateCard(next, live)
            val liveRing = next?.phase == Phase.INCOMING && next.key !in handled
            val every = when {
                liveRing || waiting != null || card != null -> 1_000L
                talk || answered.isNotEmpty() || ring.any { it.pkg == TG } -> 2_000L   // TG: KeepAwake holds
                else -> null
            }
            pollAt = if (every == null) Long.MAX_VALUE else t + Decide.nextLook(every, graceEnds, t)
        }

        private fun carScreen(next: CallModel.Call?) {
            val c = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled }
            if (c == null) { carScreenFor = null; return }
            if (!Decide.carScreen(carScreenFor == c.key, waitingInApp(c), c.pkg == PHONE, car, coverClosed(),
                    litClosed() == false)) return
            carScreenFor = c.key
            // The phone app's screen is on the cover from now on: a window for this call, wherever between closed and
            // fully open it was opened (on a lit cover and a dark inner display, at 16° too; [look] noted it only at
            // 15° or less, and then asked for our card beside it). Matrix Д9, [FlipPolicy.carRingScreen].
            truth[c.key]?.let { it.carScreen = true; it.carOpened = true }
        }

        private fun updateCard(next: CallModel.Call?, live: List<CallModel.Call>) {
            val up = card
            graceEnds = 0L
            val ringing = next?.takeIf { it.phase == Phase.INCOMING && it.key !in handled } ?: waiting
            val (since, waits) = Decide.blink(ringing != null,
                up != null && up !in handled && prefs.card && live.none { it.key == up }, cardGoneAt, t)
            cardGoneAt = since
            if (waits && up != null) { graceEnds = since + Decide.GONE_GRACE_MS; return }
            val verdict = Decide.card(Decide.CardPicture(prefs.card, ringing != null, lidClosed(), coverClosed(),
                litClosed() == false, carScreen = ringing != null && carScreenFor == ringing.key,
                appPopup = ringing != null && ringing.key in ownPopup,
                waitingInApp = ringing != null && waitingInApp(ringing)))
            if (verdict != Decide.Card.SHOW) { card = null; return }
            if (ringing!!.key in popupChecked) cardFor[ringing.key] = t
            if (card != ringing.key) {
                card = ringing.key; cardShows++
                check("Б1", angle < 150f) { "the card of ${ringing.key} drawn with the flip fully open" }
            }
        }

        private fun waitingInApp(c: CallModel.Call) = c.key == "$PHONE-waiting"

        private fun sampleRoute() {
            if ((call?.phase != Phase.ONGOING && orphan == null) ||
                !Decide.routeCounts(flip.angle, lidClosed(), t - flip.lastAngleAt)) return
            val r = route()
            if (routes.isEmpty() || routes.last().second != r) routes.addLast(t to r)
            while (routes.size > 20) routes.removeFirst()
        }

        private fun keepReason(edgeAt: Long) = Decide.keepReason(Decide.Closing(prefs.keepSpeaker, car, video, route(),
            edgeAt, flip.moveStart, flip.leftOpenAt, talkSince, routes.toList()))

        private fun sensor() {
            reportedAt = t
            val r = Decide.report(flip, angle, t, ::litClosed)
            flip = r.hinge
            val now = r.lid
            if (r.turn == Decide.Turn.SETTLING) {
                if (call != null) seen = FlipPolicy.start(now)
                refresh()
                return
            }
            if (r.turn != Decide.Turn.EDGE || now == null) return
            val edgeAt = t
            val gen = ++edgeGen
            acting = null
            handled.removeAll(unpressed); unpressed.clear()
            frozen = true
            refresh()
            frozen = false
            val c = call ?: run { orphanOnLid(now, edgeAt); refresh(); return }
            val id = callId(c.key)
            val keep = if (c.phase == Phase.ONGOING && now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
            val v = Decide.edge(c.phase, now, seen, prefs.answer, prefs.hangUp, keep, ringSince[c.key], flip.moveStart,
                { dndHidden() }, { notes[c.key]?.emergency == true })
            seen = v.seen
            if (v.act != FlipPolicy.Act.NONE) decided(v.act, c.key, c.snapshot.owner, now)
            val wait = if (c.pkg == PHONE) 1_200L else 0L
            when (v.act) {
                FlipPolicy.Act.ANSWER -> {
                    claim(c.key)
                    acting = c.key
                    // then the app's call screen first (locked: it takes longer), then Answer
                    later(wait + if (locked) 800 else 200) {
                        val n = notes[c.key]
                        if (gen == edgeGen) {
                            if (n == null || !stillThe(c, id, Phase.INCOMING) || lidClosed() != false) {
                                if (acting == c.key) { acting = null; refresh() }
                            } else if (innerState() != 2) { handled -= c.key; unpressed -= c.key; acting = null; refresh() }
                            else picked(n, onCover = false)
                        }
                    }
                }
                FlipPolicy.Act.DECLINE -> {
                    claim(c.key)
                    dealt += c.key
                    acting = c.key
                    later(wait) { if (gen == edgeGen) {
                        if (stillThe(c, id, Phase.INCOMING)) { pressing(c.key); remove(c.key) }
                        acting = null
                        refresh() } }
                }
                FlipPolicy.Act.HANG_UP -> later(wait) {
                    if (gen == edgeGen && stillThe(c, id, Phase.ONGOING)) {
                        notes.values.filter { it.app == c.snapshot.owner }.map { it.key }.forEach(::remove)
                        talking -= c.snapshot.owner
                        viaUs -= c.snapshot.owner
                        answered.remove(c.snapshot.owner)
                        refresh()
                    }
                }
                else -> {}
            }
            refresh()
        }

        /**
         * [CallListener.stillThe]: whether the call followed is still the one a flip edge decided on, when its delayed press
         * comes. The dialer's calls by key and `when` (it posts every call under one key: a press meant for a caller who
         * gave up landed on the next one, seed 31); a ringing call of a messenger by key; one in progress by key or app.
         */
        private fun stillThe(c: CallModel.Call, id: String, phase: Phase) = call?.let {
            it.phase == phase && when {
                c.pkg == PHONE -> it.key == c.key && callId(it.key) == id
                phase == Phase.INCOMING -> it.key == c.key
                else -> it.key == c.key || it.snapshot.owner == c.snapshot.owner
            }
        } == true

        private fun orphanOnLid(now: FlipPolicy.Lid, edgeAt: Long) {
            val (owner, a) = orphan ?: return
            val keep = if (now == FlipPolicy.Lid.CLOSED) keepReason(edgeAt) else null
            val (act, next) = FlipPolicy.onLid(Phase.ONGOING, now, seen,
                FlipPolicy.Ctx(prefs.answer, prefs.hangUp, keep != null))
            seen = next
            if (act != FlipPolicy.Act.NONE) decided(act, a.key, owner, now)
            if (act == FlipPolicy.Act.HANG_UP) { answered.remove(owner); orphan = null; talking -= owner; viaUs -= owner }
        }

        /** The call is answered (by the flip or the card). */
        private fun picked(n: Note, onCover: Boolean) {
            pressing(n.key)
            val rang = ringSince[n.key] ?: t
            answered[n.app] = Ans(n.key, t, onCover, false, rang, CallModel.caller(model(n, n.phase).snapshot, CallModel.Kind.NORMAL))
            if (n.app == TG) remove(n.key) else { n.phase = Phase.ONGOING; truth.remove(n.key) }
            if (talking.isEmpty()) { userRoute = null; routeSince = t }
            talking += n.app
            viaUs += n.app
            // WhatsApp starts an answered call on the speaker for half a second
            if (n.app == WA) { userRoute = Route.SPEAKER; routeSince = t
                later(500) { if (userRoute == Route.SPEAKER && routeSince <= t - 500) { userRoute = null; routeSince = t; sampleRoute() } } }
            refresh()
        }

        private fun later(ms: Long, f: () -> Unit) { tasks += (t + ms) to f }

        private fun pass(ms: Long) {
            var left = ms
            while (left > 0) {
                t += STEP
                left -= STEP
                while (true) {
                    val due = tasks.firstOrNull { it.first <= t } ?: break
                    tasks.remove(due)
                    due.second()
                }
                if (pollAt <= t) refresh()
                look()
            }
        }

        // ---- the matrix ---------------------------------------------------------------------------------------
        private inline fun check(row: String, ok: Boolean, what: () -> String) {
            checked.merge(row, 1, Int::plus)
            if (!ok && row !in violations) violations[row] = "after event ${eventNo + 1}: ${what()}"
        }

        private val since = mutableMapOf<String, Long>()
        /** How long [cond] has held without a break. */
        private fun held(name: String, cond: Boolean): Long =
            if (!cond) { since.remove(name); -1 } else t - since.getOrPut(name) { t }

        /** Rules about what is on the screens, after every step. */
        private fun look() {
            val closed = angle <= 15f
            val open = angle >= 150f && reportedAt != 0L
            val ringKeys = ringing().filter { !it.repost }.map { it.key }.toSet()
            truth.forEach { (k, tr) ->
                tr.hidden = dnd
                if (dnd) tr.everHidden = true
                if (unfolded) tr.unsure = true
                if (open) { tr.popup = false; tr.opened = true }
                if (wake) tr.woken = true
                if (car && closed && k == PHONE) tr.carScreen = true
            }
            // Calls the matrix wants our card for, on the closed flip.
            val talkApps = notes.values.filter { it.phase == Phase.ONGOING }.map { it.app }.toSet() + talking
            val eligible = ringKeys.filter { k ->
                val tr = truth[k] ?: return@filter false
                val app = notes.getValue(k).app
                !tr.everHidden && t - tr.rang < 150_000 && k !in dealt && k !in misread &&
                    app !in talkApps &&                                     // В8: the messenger's own window; И14
                    answered[app].let { it == null || t - it.at > 8_000 }   // Б5
            }
            // one call window is enough (И): the dialer's pop-up or its screen for the car is one
            val otherWindow = "$PHONE-waiting" in ringKeys ||
                ringKeys.any { truth[it]?.let { tr -> !tr.hidden && (tr.popup || tr.carScreen) } == true }
            // (a declined SIM call leaves after [PHONE_GRACE_MS], 1.2 s: another ringing call's card waits for that)
            val must = closed && prefs.card && eligible.isNotEmpty() && !otherWindow && ringKeys.none { it in dealt }
            val there = card != null && (card in ringKeys || card in goneAt)
            val row = when { wake -> "О29"; eligible.all { it in handled || truth.getValue(it).opened } -> "И10"; else -> "А1" }
            listOf("А1", "О29", "И10").forEach { if (it != row) held("must $it", false) }
            if (held("must $row", must) >= 1_000) check(row, there) {
                "closed, ${eligible.joinToString()} ringing for over 1 s, no card (inner display ${if (innerState() == 2) "lit" else "dark"}, " +
                    "cover ${if (coverState() == 2) "lit" else "dark"}${if (eligible.all { it in handled }) ", taken as answered" else ""})" }
            // Each timer is told every step whether its condition holds, its gate included: one asked only while the gate
            // held kept its start from the last time, and 50 ms of one stretch plus 50 ms of a later one "held" for
            // however long lay between (Do Not Disturb on, off and on again: А18 broken at once).
            val openLong = held("Б1", open) >= 1_000
            val openCard = held("Б1 card", openLong && card != null)
            if (openLong) check("Б1", openCard < 2_000) { "the flip fully open, the card of $card still up after 2 s" }
            val tent = held("А8", angle > 15f && angle < 150f && unfolded && flip.settled == false) >= 1_000
            val tentCard = held("А8 card", tent && card != null)
            if (tent) check("А8", tentCard < 2_000) { "tent with the inner display lit, the card of $card still up after 2 s" }
            card?.let { k ->
                val gone = goneAt[k]
                if (k !in notes && gone != null) check("А12", t - gone <= 1_000) {
                    "the card of $k still up ${t - gone} ms after its notification went" }
            }
            truth.forEach { (k, tr) ->
                val age = t - tr.rang
                if (k in misread) return@forEach
                val ghost = held("А17 $k", age >= 150_000 && card == k)
                if (age >= 150_000) check("А17", ghost < 2_500) { "the card of $k, ringing for ${age / 1000} s" }
                val quiet = held("А18 $k", tr.hidden && card == k)
                if (tr.hidden) check("А18", quiet < 3_000) { "the card of $k, which Do Not Disturb hides" }
                val beside = tr.popup && !tr.unsure && closed
                val wokenBeside = held("И4-О29 $k", beside && tr.woken && card == k)
                val plainBeside = held("И4 $k", beside && !tr.woken && card == k)
                if (beside && tr.woken) check("И4-О29", wokenBeside < 1_000) {
                    "our card beside the dialer's own pop-up, after a wake lock lit the inner display" }
                if (beside && !tr.woken) check("И4", plainBeside < 1_000) { "our card beside the dialer's own pop-up" }
                // Asked for by the fixed sequences only (as "В8-after"): over random ones it also fails when another
                // app's call is answered, or the car goes and the notification blinks, and the card comes up after all;
                // whether the phone app's screen is still to be seen on the cover then was never observed.
                val twice = held("Д9 $k", tr.carOpened && closed && card == k)
                if (tr.carOpened && closed) check("Д9", twice < 1_000) { "our card beside the phone app's screen for the car" }
            }
            notes.values.filter { it.repost }.forEach { n ->
                check("Б5", card != n.key) { "a card for the answered call posted anew (${n.key})" } }
            if (notes.containsKey("$PHONE-waiting"))
                check("И14", card != "$PHONE-waiting") { "a card for SIM call waiting" }
        }

        private fun decided(act: FlipPolicy.Act, key: String, owner: String, lid: FlipPolicy.Lid) {
            done += Done(act, key, owner)
            val m = move
            val tr = truth[key]
            val n = notes[key]
            if (act == FlipPolicy.Act.ANSWER) check("А9", angle >= 150f) { "answered at ${angle.toInt()}°" }
            if (act == FlipPolicy.Act.DECLINE || act == FlipPolicy.Act.HANG_UP)
                check("А9", angle <= 15f) { "${act.name} at ${angle.toInt()}°" }
            if (act == FlipPolicy.Act.ANSWER || act == FlipPolicy.Act.DECLINE) {
                check("А10", tr != null && m != null && tr.rang <= m.start) { "${act.name} of a call that came while the flip was moving" }
                check("А18", tr?.hidden != true) { "${act.name} of a call Do Not Disturb hides" }
                check("А17", tr != null && t - tr.rang < 150_000) { "${act.name} of a ghost call" }
            }
            if (act == FlipPolicy.Act.HANG_UP) {
                val first = answered[owner]
                check("В8", n == null || n.repost || n.phase == Phase.ONGOING && first == null ||
                    first == null || n.posted <= first.at) {
                    "closing pressed on $key, a second call of $owner that began ringing during the first" }
                check("В9", n?.emergency != true) { "an emergency call ended" }
            }
        }

        /** Rules about what a whole movement of the flip must have done. */
        private fun after(m: Before, did: List<Done>, to: Float) {
            if (m.still < 1_000) return   // the flip was standing when the user took it
            val shown = m.shown
            if (m.closed && to >= 150f && prefs.answer && !dnd && shown != null && m.start - shown.second >= 1_000 &&
                t - shown.second < 150_000 && !m.talking && ringing().none { it.app in answered })
                check("А7", did.any { it.act == FlipPolicy.Act.ANSWER && it.key == shown.first }) {
                    "opened fully with the card of ${shown.first} up: not answered ${did.map { it.act to it.key }}" }
            if (m.openFor < 2_500 || to > 15f || !prefs.hangUp) return
            val ring = m.ring
            if (ring != null && ring.first !in misread && !m.talking && !dnd && m.start - ring.second >= 1_000 && t - ring.second < 150_000)
                check("Б2", did.any { it.act == FlipPolicy.Act.DECLINE && it.key == ring.first }) {
                    "closed on the ringing call ${ring.first}: not declined ${did.map { it.act to it.key }}" }
            val talk = m.talk ?: return
            if (m.ring != null || ringing().isNotEmpty()) return
            val ended = did.any { it.act == FlipPolicy.Act.HANG_UP && it.owner == talk }
            val chosen = m.route != null && m.routeFor >= 2_500
            if (m.route == null && m.routeFor >= 2_500 && !m.car && !car && !m.video && !m.emergency)
                check(if (talk in secondRang) "В8-after" else "В1", ended) { "closed on the $talk call, sound in the earpiece: not ended ${did.map { it.act to it.key }}" }
            if (m.emergency) check("В9", !ended) { "an emergency call ended" }
            if (!prefs.keepSpeaker) return
            if (chosen && m.route == Route.SPEAKER) check("В2", !ended) { "speaker chosen before closing, the call ended" }
            if (chosen && m.route == Route.HEADSET) check("В3", !ended) { "a headset in use, the call ended" }
            if (chosen && m.route == Route.BLUETOOTH) check("В4", !ended) { "Bluetooth in use, the call ended" }
            if (m.car && car) check("В5", !ended) { "Android Auto connected, the call ended" }
            if (m.video) check("В6", !ended) { "a video call ended" }
        }

        /** Before a movement: what a user would say of the phone and its calls. */
        private fun before(from: Float): Before {
            val ring = ringing().singleOrNull()?.takeIf { !it.repost && it.key !in dealt && truth[it.key]?.everHidden == false }
            val talk = talking.singleOrNull()?.takeIf { o ->
                (notes.values.any { it.app == o && it.phase == Phase.ONGOING } || o in viaUs) &&
                    answered[o].let { it == null || t - it.at >= 3_000 } }
            val talkNote = notes.values.firstOrNull { it.app == talk && it.phase == Phase.ONGOING }
            return Before(if (reportedAt == 0L) Long.MAX_VALUE else t - reportedAt,
                if (openSince == Long.MAX_VALUE) 0 else t - openSince, from <= 15f,
                card?.takeIf { it !in misread }?.let { k -> truth[k]?.takeIf { from <= 15f && !it.everHidden }?.let { k to it.rang } }, ring?.let { it.key to truth.getValue(it.key).rang },
                talk, talking.isNotEmpty(), t + STEP, userRoute, t - routeSince, car,
                video || talkNote?.video == true, talkNote?.emergency == true)
        }
    }
}
