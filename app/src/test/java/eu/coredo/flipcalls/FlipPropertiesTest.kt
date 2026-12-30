package eu.coredo.flipcalls

import eu.coredo.flipcalls.Decide.Route
import eu.coredo.flipcalls.Sim.AnsweredInApp
import eu.coredo.flipcalls.Sim.AppWakesInner
import eu.coredo.flipcalls.Sim.Blink
import eu.coredo.flipcalls.Sim.CallerGivesUp
import eu.coredo.flipcalls.Sim.Car
import eu.coredo.flipcalls.Sim.CardAnswer
import eu.coredo.flipcalls.Sim.CardDecline
import eu.coredo.flipcalls.Sim.Chatter
import eu.coredo.flipcalls.Sim.Dnd
import eu.coredo.flipcalls.Sim.Ev
import eu.coredo.flipcalls.Sim.Locked
import eu.coredo.flipcalls.Sim.Move
import eu.coredo.flipcalls.Sim.OtherSideEnds
import eu.coredo.flipcalls.Sim.Output
import eu.coredo.flipcalls.Sim.PHONE
import eu.coredo.flipcalls.Sim.Repost
import eu.coredo.flipcalls.Sim.Ring
import eu.coredo.flipcalls.Sim.Scenario
import eu.coredo.flipcalls.Sim.Screen
import eu.coredo.flipcalls.Sim.TG
import eu.coredo.flipcalls.Sim.WA
import eu.coredo.flipcalls.Sim.Wait
import eu.coredo.flipcalls.Sim.Wobble
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * Rows of the matrix (FLIP-CALLS.md) held against thousands of random event sequences on [Sim]. A failure names the row
 * and the shortest sequence found that breaks it.
 */
class FlipPropertiesTest {
    companion object {
        // FLIP_SEED: another set of random sequences (the default one is what the build checks)
        private val SEED = System.getenv("FLIP_SEED")?.toIntOrNull() ?: 20261229
        private const val RUNS = 6_000

        private val scenarios by lazy { Random(SEED).let { r -> List(RUNS) { scenario(r) } } }
        private val results by lazy { scenarios.map(Sim::run) }

        private fun <T> Random.of(vararg xs: T) = xs[nextInt(xs.size)]
        private fun Random.mostly() = nextInt(8) != 0

        private fun move(r: Random) = Sim.Move(r.of(0, 0, 0, 10, 15, 16, 40, 60, 100, 149, 150, 180, 180, 180),
            r.of(100, 300, 500, 1000, 2000))
        private fun wait(r: Random) = Sim.Wait(if (r.nextInt(60) == 0) 155_000 else r.of(100, 400, 800, 1200, 2600, 3500, 9000))
        private fun ring(r: Random) = Sim.Ring(r.of(Sim.TG, Sim.TG, Sim.WA, Sim.WA, Sim.PHONE, Sim.PHONE),
            video = r.nextInt(8) == 0, emergency = r.nextInt(10) == 0)

        private fun event(r: Random): Ev = when (r.nextInt(40)) {
            in 0..8 -> move(r)
            in 9..15 -> wait(r)
            in 16..20 -> ring(r)
            21 -> Sim.CallerGivesUp
            22 -> Sim.OtherSideEnds
            23 -> Sim.AnsweredInApp
            24, 25 -> Sim.CardAnswer
            26 -> Sim.CardDecline
            27 -> Sim.Blink(r.of(50, 300, 800))
            28 -> Sim.Repost
            29 -> Sim.Locked(r.nextBoolean())
            30 -> Sim.Dnd(r.nextInt(3) == 0)
            31 -> Sim.Car(r.nextInt(3) == 0)
            32 -> Sim.Screen(r.nextBoolean())
            33 -> Sim.AppWakesInner
            37 -> Sim.Chatter
            34, 35 -> Sim.Output(r.of(null, Route.SPEAKER, Route.SPEAKER, Route.BLUETOOTH, Route.HEADSET))
            36 -> Sim.Wobble(r.of(3, 10, 30))
            else -> wait(r)
        }

        /**
         * A random life of the phone. A third start anywhere, a third with a call ringing and the flip moved, a third
         * with a call answered and settled (and then, often, closed), so that calls in progress are common.
         */
        private fun scenario(r: Random): Scenario {
            // The fifth draw was a setting since removed: drawn still, so that every sequence stays as it was.
            val prefs = Sim.Prefs(r.mostly(), r.mostly(), r.mostly(), r.mostly()).also { r.mostly() }
            val angle = r.of(0, 0, 180, 180, 100)
            val start = when (r.nextInt(3)) {
                0 -> emptyList()
                1 -> listOf(Sim.Wait(3000), ring(r), wait(r), Sim.Move(if (angle == 0) 180 else 0, r.of(300, 1000)), Sim.Wait(3500))
                else -> listOfNotNull(if (angle == 180) Sim.Move(0, 500) else null, Sim.Wait(1200), ring(r), Sim.Wait(1200),
                    Sim.Move(180, r.of(300, 1000)), Sim.Wait(3500),
                    when (r.nextInt(8)) {
                        in 0..3 -> Sim.Output(r.of(Route.SPEAKER, Route.BLUETOOTH, Route.HEADSET))
                        4 -> Sim.Car(true)
                        else -> null
                    },
                    Sim.Wait(3500), if (r.mostly()) Sim.Move(0, r.of(300, 1000)) else null)
            }
            return Scenario(angle, r.nextBoolean(), prefs, start + List(5 + r.nextInt(30)) { event(r) })
        }

        /** Events taken out one by one, then simpler settings, while [row] still breaks. */
        private fun shrink(s: Scenario, row: String): Scenario {
            fun breaks(x: Scenario) = row in Sim.run(x).violations
            var best = s
            while (true) {
                val smaller = best.events.indices.asSequence()
                    .map { i -> best.copy(events = best.events.filterIndexed { j, _ -> j != i }) }
                    .plus(sequenceOf(best.copy(prefs = Sim.Prefs()), best.copy(locked = false), best.copy(angle = 0)))
                    .firstOrNull { it != best && breaks(it) } ?: return best
                best = smaller
            }
        }
    }

    /** [row] held in every sequence, and was put to the test in enough of them. */
    private fun holds(row: String, atLeast: Int = 100) {
        val broken = results.indices.filter { row in results[it].violations }
        if (broken.isNotEmpty()) {
            // tools/mutate.py only asks whether a row broke
            if (System.getenv("FLIP_NO_SHRINK") != null) fail("$row broken in ${broken.size} of $RUNS sequences")
            val small = broken.asSequence().take(40).map { shrink(scenarios[it], row) }.minBy { it.events.size }
            fail("$row broken in ${broken.size} of $RUNS sequences. Shortest: $small\n  ${Sim.run(small).violations[row]}")
        }
        val tried = results.count { row in it.checked }
        assertTrue("$row was checked in only $tried sequences", tried >= atLeast)
    }

    @Test fun `А1 closed and ringing - the card within 1 s`() = holds("А1")
    @Test fun `А1 О29 closed with the inner display lit by a wake lock - the card all the same`() = holds("О29")
    @Test fun `А7 opened fully with the card up - answered`() = holds("А7")
    @Test fun `А7 the first movement after the service started answers too`() {
        val s = Scenario(0, false, Sim.Prefs(), listOf(Sim.Ring(Sim.TG), Sim.Wait(2600), Sim.Move(180, 1000)), justStarted = true)
        Sim.run(s).violations["А7"]?.let { fail("$s\n  $it") }
    }
    @Test fun `А8 tent with the inner display lit - no card`() = holds("А8")
    @Test fun `А9 a flip that does not go all the way answers, declines and ends nothing`() = holds("А9")
    @Test fun `А10 a call that came while the flip was moving is not acted on`() = holds("А10")
    @Test fun `А12 the caller gives up - the card goes within 1 s`() = holds("А12")
    @Test fun `А14 a blink of the notification - the card stays, not drawn again`() = holds("А14")
    @Test fun `А17 a ghost call gets no card and is not acted on`() = holds("А17")
    @Test fun `А18 a call Do Not Disturb hides - no card, no answer, no decline`() = holds("А18")
    @Test fun `Б1 fully open - nothing of ours`() = holds("Б1")
    @Test fun `Б2 closed on a call ringing on the open phone - declined`() = holds("Б2")
    @Test fun `Б5 the answered call posted anew is no new call`() = holds("Б5", atLeast = 30)
    @Test fun `В1 sound in the earpiece and closed - ended`() = holds("В1")
    @Test fun `В2 speaker chosen before closing - kept`() = holds("В2", atLeast = 30)
    @Test fun `В3 headset - kept`() = holds("В3", atLeast = 10)
    @Test fun `В4 Bluetooth - kept`() = holds("В4", atLeast = 10)
    @Test fun `В5 Android Auto - kept`() = holds("В5", atLeast = 10)
    @Test fun `В6 a video call - kept`() = holds("В6", atLeast = 10)
    @Test fun `В8 a second call of the same messenger is never ended as the first`() = holds("В8")
    @Test fun `В8 В1 a second call of the same messenger that comes and goes does not take the first with it`() {
        val s = Scenario(0, false, Sim.Prefs(), listOf(Sim.Ring(Sim.TG), Sim.Move(180, 300), Sim.Wait(3500), Sim.Ring(Sim.TG),
            Sim.CallerGivesUp, Sim.Move(0, 2000)))
        Sim.run(s).violations["В8-after"]?.let { fail("$s\n  $it") }
    }
    @Test fun `В9 an emergency call is never ended`() = holds("В9", atLeast = 10)
    @Test fun `И4 the dialer's own pop-up - no card beside it`() = holds("И4")
    @Test fun `И4 О29 after a wake lock on the closed phone, still no card beside the dialer's pop-up`() = holds("И4-О29", atLeast = 0)
    @Test fun `И10 opened and closed again before Answer was pressed - the card`() = holds("И10")
    @Test fun `И14 SIM call waiting - no card`() = holds("И14", atLeast = 30)

    // ---- sequences that broke a row, shortest found (FLIP_SEED 1..30), each held for good -------------------------------

    /** No row broken in any of [sequences], and [row] was put to the test in each. */
    private fun stays(row: String, vararg sequences: Scenario) = sequences.forEach { s ->
        val r = Sim.run(s)
        assertTrue("$s\n  ${r.violations}", r.violations.isEmpty())
        assertTrue("$row was not checked: $s", row in r.checked)
    }

    /**
     * The pop-up rule was asked again after the blink, and the card, not yet up (another call's was, or the flip had
     * just closed), never came: see [Decide.PopUps].
     */
    @Test fun `А1 И10 О29 a blink of the dialer's notification does not hand a call to a pop-up it did not have`() {
        stays("А1",
            // seed 12
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Screen(false), Ring(PHONE), Blink(300), CardAnswer)),
            // seed 13
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(100, 1000), Ring(PHONE), Move(0, 300), Blink(800))),
            // seed 16
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(149, 2000), Ring(PHONE), Move(15, 500), Blink(300))),
            // seed 23
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(60, 500), Ring(PHONE), Move(15, 500), Blink(800))),
            // seed 25
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(40, 100), Ring(PHONE), Move(0, 300), Blink(800))),
            // seed 26
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA, emergency=true), Move(100, 300), Ring(PHONE), Move(0, 2000), Blink(50), CardAnswer)),
            // seed 30
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(149, 2000), Ring(PHONE, video=true), Move(0, 300), Blink(50))),
            // a shifted generator
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(149, 300), Ring(PHONE), Wait(3500), Move(10, 1000), Blink(800))),
        )
        stays("И10",
            // seed 3
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(180, 500), Ring(WA), Ring(PHONE), Move(15, 300), Blink(800), CardAnswer)),
            // seed 28
            Scenario(100, false, Sim.Prefs(), listOf(
                Move(0, 500), Ring(WA), Move(180, 100), Ring(PHONE), Move(10, 100), Blink(50), CardAnswer)),
        )
        stays("О29",
            // seed 18
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(100, 1000), Ring(PHONE), Move(0, 100), Blink(300), AppWakesInner)),
            // seed 19
            Scenario(0, false, Sim.Prefs(), listOf(
                AppWakesInner, Dnd(true), Ring(PHONE), Move(40, 300), Move(0, 1000), Blink(300), Dnd(false),
                AppWakesInner, Ring(TG), CallerGivesUp, Ring(WA, video=true))),
        )
    }

    /**
     * A caller gives up, an app wakes the inner display, the next call rings within a blink's time: the pop-up of the
     * last call was taken for this one's. A call is its key and `when`.
     */
    @Test fun `О29 the next call on the dialer's one key is not the last one back`() {
        stays("О29",
            // seed 5, 21, 28, 29
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(PHONE), CallerGivesUp, AppWakesInner, Ring(PHONE))),
            // seed 14
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(PHONE), AppWakesInner, CallerGivesUp, Ring(PHONE))),
        )
    }

    /** See [Decide.besideCall]. */
    @Test fun `А1 an ended Telegram call is not taken for going on by another app's call audio`() {
        stays("А1",
            // seed 21
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), CardAnswer, Ring(WA), OtherSideEnds, Ring(TG), CardAnswer, Wait(9000))),
            // seed 22
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Ring(WA), CardAnswer, Wait(3500), CardAnswer, Repost, Ring(TG), OtherSideEnds, Move(16, 100),
                Move(0, 2000), Wait(1200))),
            // seed 27
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), CardAnswer, Ring(WA), OtherSideEnds, Wait(2600), CardAnswer, Wait(2600), Ring(TG), Wait(400),
                Move(0, 500))),
        )
        stays("И10",
            // seed 19
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Move(180, 300), Wait(3500), OtherSideEnds, Ring(WA, video=true), Ring(TG), Ring(WA),
                AnsweredInApp, Blink(300), Move(10, 2000))),
            // seed 30
            Scenario(0, true, Sim.Prefs(), listOf(
                Ring(TG), CardAnswer, OtherSideEnds, Ring(PHONE, emergency=true), CardAnswer, Wait(9000), Ring(TG),
                Move(180, 100), Move(0, 300))),
        )
        stays("О29",
            // seed 17
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), CardAnswer, Output(Route.SPEAKER), Car(false), Output(Route.SPEAKER), Chatter, Wait(2600),
                Output(Route.SPEAKER), Ring(TG), Output(Route.BLUETOOTH), Ring(WA), Output(Route.SPEAKER),
                OtherSideEnds, Wait(1200), Move(10, 1000), Output(Route.SPEAKER), Locked(true),
                Ring(WA, emergency=true), AppWakesInner, CardAnswer, Move(0, 100), Move(10, 100))),
            // seed 26
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Move(180, 1000), Ring(WA), Move(149, 1000), Move(0, 300), CardAnswer, Ring(TG),
                AppWakesInner, Wait(3500), Repost, Blink(800), OtherSideEnds)),
        )
    }

    /**
     * See [Decide.repost], takenBefore.
     */
    @Test fun `Б5 В8 the answered call posted anew stays that when a second call of the app is on`() {
        stays("Б5",
            // seed 10
            Scenario(0, true, Sim.Prefs(), listOf(
                Ring(WA), CardAnswer, Repost, Ring(WA), Wait(9000), AnsweredInApp, Ring(PHONE), CardAnswer)),
            // seed 17
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), Move(180, 300), Wait(3500), Repost, Ring(PHONE, video=true), Output(Route.BLUETOOTH),
                Move(15, 100), Wait(2600), CardAnswer, Ring(WA), AnsweredInApp)),
            // seed 24
            Scenario(0, false, Sim.Prefs(card=true, answer=true, hangUp=false, keepSpeaker=true), listOf(
                Ring(WA), CardAnswer, Repost, Ring(PHONE), Move(149, 2000), Wait(1200), Ring(WA), Move(180, 2000),
                Move(0, 1000), CardAnswer, AnsweredInApp)),
            // seed 26
            Scenario(0, true, Sim.Prefs(), listOf(
                Ring(WA, video=true), Ring(WA, video=true), CardDecline, CardAnswer, Repost, Ring(WA), Wait(1200),
                Wait(1200), Wait(2600), Move(15, 1000), AnsweredInApp, Ring(PHONE, video=true), CardAnswer)),
        )
        stays("В8",
            // seed 11
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), CardAnswer, Repost, Ring(WA), AnsweredInApp, Dnd(false), Move(100, 500), Move(180, 2000),
                Wait(3500), Move(0, 2000))),
            // seed 13
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), Move(180, 1000), Repost, Ring(WA), Wait(2600), Wobble(30), AnsweredInApp, Wait(1200),
                Move(60, 2000), Move(0, 1000))),
            // seed 19
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), Move(180, 1000), Wait(3500), Repost, Ring(WA), AnsweredInApp, Wait(3500),
                Ring(WA, emergency=true), Blink(800), Move(0, 300))),
            // seed 26
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), Move(180, 300), Wait(3500), Repost, Ring(WA), Screen(false), Wait(3500), Move(180, 100),
                Wait(800), AnsweredInApp, Move(0, 500))),
        )
    }

    /**
     * The sim's truth, not the app: it noted that screen only at 15° or less. No card beside it (Д9).
     */
    @Test fun `А1 the car's call screen opened between closed and open is the call's window`() {
        stays("Д9",
            // seed 8
            Scenario(0, false, Sim.Prefs(), listOf(
                Car(true), Move(16, 100), Locked(true), Ring(PHONE), Car(false), Move(10, 500))),
            // seed 17
            Scenario(0, false, Sim.Prefs(), listOf(
                Move(100, 2000), Ring(PHONE, video=true), Car(true), Move(16, 1000), Car(false), Move(10, 300))),
        )
    }

    /**
     * The sim, not the app: a call answered in the app kept the route of the one before it. Closing ends it (А9 is
     * checked only when something is declined or ended).
     */
    @Test fun `В2 a speaker chosen in a call that is over is not chosen in the next`() {
        stays("А9",
            // seed 13
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Move(180, 1000), Wait(3500), Output(Route.SPEAKER), OtherSideEnds, Wait(800), Wait(2600),
                Wait(400), Ring(PHONE), AnsweredInApp, Move(15, 1000))),
        )
    }

    /**
     * The oracle: А14 against А18. The card of a call Do Not Disturb hides goes; the blink is only the first look at
     * the call after it came on.
     */
    @Test fun `А14 a blink while Do Not Disturb has just hidden the call takes the card away`() {
        stays("А18",
            // seed 2
            Scenario(0, true, Sim.Prefs(), listOf(
                Ring(WA), Ring(PHONE, video=true), CardAnswer, Wait(400), Dnd(true), Wobble(10), Blink(300))),
            // seed 4
            Scenario(180, false, Sim.Prefs(card=true, answer=true, hangUp=false, keepSpeaker=true), listOf(
                Ring(PHONE), Move(0, 1000), Wait(3500), Dnd(true), Wait(400), Blink(800))),
            // seed 6
            Scenario(100, false, Sim.Prefs(), listOf(
                Ring(PHONE), Move(0, 1000), Dnd(true), Chatter, Chatter, Blink(800))),
            // seed 24
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(WA), Dnd(true), Blink(800), Blink(300))),
            // seed 25
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Dnd(true), Blink(800), Blink(300))),
            // seed 29
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(PHONE), Locked(true), Blink(50), Dnd(true), Blink(800), Blink(800))),
        )
    }

    /**
     * The oracle: the timer kept its start from the first time Do Not Disturb was on.
     */
    /**
     * The model of the listener pressed Decline 1.2 s after closing on whatever rang on the dialer's key by then: the next
     * caller, the first having given up. The listener itself checks the call's `when` too ([Sim] `stillThe`).
     */
    @Test fun `А7 a press meant for a dialer call that is over does not land on the next one`() {
        stays("А7",
            // seed 31
            Scenario(180, true, Sim.Prefs(), listOf(
                Ring(PHONE, emergency = true), Move(0, 1000), CallerGivesUp, Ring(PHONE), Wait(800), Ring(PHONE),
                Move(180, 2000))),
        )
    }

    @Test fun `А18 Do Not Disturb on, off and on again is not on all along`() {
        stays("А18",
            // seed 10
            Scenario(100, false, Sim.Prefs(), listOf(
                Move(16, 100), Ring(PHONE), Dnd(true), Dnd(false), Wait(2600), Dnd(true))),
            // seed 19
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG, video=true), Dnd(true), Dnd(false), Wait(9000), Dnd(true))),
            // seed 26
            Scenario(0, false, Sim.Prefs(), listOf(
                Ring(TG), Dnd(true), Dnd(false), Wait(2600), Dnd(true))),
        )
    }
}
