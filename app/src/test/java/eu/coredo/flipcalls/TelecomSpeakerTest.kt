package eu.coredo.flipcalls

import eu.coredo.flipcalls.Decide.At
import eu.coredo.flipcalls.Decide.Lead
import eu.coredo.flipcalls.Decide.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A messenger's call that Android's call service runs, put on the speaker through Telecom (matrix Г2, Г3). */
class TelecomSpeakerTest {
    private val messengers = CallListener.MESSENGERS

    @Test fun onlySelfManagedCallsOfWatchedMessengers() {
        assertTrue(Decide.telecomTakes(true, "org.thoughtcrime.securesms", messengers))
        // A SIM call, also of an app that is watched.
        assertFalse(Decide.telecomTakes(false, "org.thoughtcrime.securesms", messengers))
        assertFalse(Decide.telecomTakes(true, "com.google.android.dialer", messengers))
        assertFalse(Decide.telecomTakes(true, "com.example.meet", messengers))
        // Flip Calls' own package and the test messenger outside test mode.
        assertFalse(Decide.telecomTakes(true, "eu.coredo.flipcalls", messengers))
        assertFalse(Decide.telecomTakes(true, CallListener.TEST_PKG, messengers))
        assertTrue(Decide.telecomTakes(true, CallListener.TEST_PKG, messengers + CallListener.TEST_PKG))
        assertFalse(Decide.telecomTakes(true, null, messengers))
        for (phone in CallListener.PHONE) assertFalse(phone in messengers)
    }

    /** An answered call, active, on the earpiece of the closed phone, one thing changed at a time. */
    private fun ask(active: Boolean = true, closed: Boolean = true, route: Route? = null, at: At = At.EARPIECE,
                    others: Int = 0, away: Boolean = false, since: Long = 400, bluetooth: Boolean = false) =
        Decide.telecomAsk(Decide.Wanted(active, closed, route, at, others, away, since, bluetooth))

    @Test fun theSpeakerIsAskedForOnceTheCallIsOnOnTheClosedFlip() {
        assertEquals(At.SPEAKER, ask())
        assertNull(ask(active = false))
        assertNull(ask(closed = false))
    }

    @Test fun notWhenTheCallIsElsewhereAlready() {
        for (r in Route.entries) assertNull(ask(route = r))
        for (at in At.entries - At.EARPIECE) assertNull("$at", ask(at = at))
    }

    @Test fun neverBesideACallThatIsNotOurs() {
        assertNull(ask(others = 1))
        assertNull(ask(others = 2))
    }

    @Test fun somethingConnectedGivesTheAppItsTime() {
        assertNull(ask(away = true, since = 0))
        assertNull(ask(away = true, since = Decide.ELSEWHERE_WAIT_MS - 1))
        assertEquals(At.SPEAKER, ask(away = true, since = Decide.ELSEWHERE_WAIT_MS))
        assertEquals(3_500L, Decide.ELSEWHERE_WAIT_MS)
        // Still on the earpiece after that: to the Bluetooth or car device, as with our own hold.
        assertEquals(At.BLUETOOTH, ask(away = true, since = Decide.ELSEWHERE_WAIT_MS, bluetooth = true))
        assertEquals(At.BLUETOOTH, ask(bluetooth = true))
    }

    private fun Decide.Routed.at(where: At, now: Long, active: Boolean = true, others: Int = 0, closed: Boolean = true,
                                 speakerOk: Boolean = true) = judge(where, active, others, closed, speakerOk, now)

    private val start = 100_000L
    private fun onSpeaker() = Decide.Routed(At.SPEAKER, start).also { assertEquals(Lead.KEEP, it.at(At.SPEAKER, start + 100)) }

    @Test fun askedAgainWhenTheCallFallsBackToTheEarpiece() {
        val r = onSpeaker()
        assertEquals(Lead.RETAKE, r.at(At.EARPIECE, start + 5_000))
        assertTrue("the first loss is told", r.retake(start + 5_000))
        // Not two requests at once.
        assertEquals(Lead.KEEP, r.at(At.EARPIECE, start + 5_000 + Decide.RETAKE_GAP_MS - 1))
        assertEquals(Lead.RETAKE, r.at(At.EARPIECE, start + 5_000 + Decide.RETAKE_GAP_MS))
        assertFalse("told once", r.retake(start + 5_000 + Decide.RETAKE_GAP_MS))
        // Heard again, lost again: a new loss.
        assertEquals(Lead.KEEP, r.at(At.SPEAKER, start + 8_000))
        assertTrue(r.retake(start + 9_000))
    }

    @Test fun atMostTenRetakesInTenSeconds() {
        val r = onSpeaker()
        var now = start + 1_000
        repeat(Decide.RETAKE_MAX) {
            assertEquals("retake ${it + 1}", Lead.RETAKE, r.at(At.EARPIECE, now))
            r.retake(now)
            assertEquals(Lead.KEEP, r.at(At.SPEAKER, now + 100))
            now += 500
        }
        assertEquals(10, Decide.RETAKE_MAX)
        assertEquals(10_000L, Decide.RETAKE_WINDOW_MS)
        assertEquals(Lead.GIVE_UP, r.at(At.EARPIECE, now))
        // The first retake, at start + 1000, leaves the window 10 s on.
        assertEquals(Lead.GIVE_UP, r.at(At.EARPIECE, start + 1_000 + Decide.RETAKE_WINDOW_MS - 1))
        assertEquals(Lead.RETAKE, r.at(At.EARPIECE, start + 1_000 + Decide.RETAKE_WINDOW_MS))
    }

    @Test fun aRequestThatNeverTakesIsGivenUpOn() {
        val r = Decide.Routed(At.SPEAKER, start)
        assertEquals(Lead.KEEP, r.at(At.EARPIECE, start))
        assertEquals(Lead.RETAKE, r.at(At.EARPIECE, start + Decide.RETAKE_CHECK_MS))
        assertFalse("never there: no loss to tell of", r.retake(start + Decide.RETAKE_CHECK_MS))
        assertEquals(Lead.RETAKE, r.at(At.EARPIECE, start + Decide.RETAKE_CHECK_MS + Decide.UNHEARD_MS))
        assertEquals(Lead.GIVE_UP, r.at(At.EARPIECE, start + Decide.RETAKE_CHECK_MS + Decide.UNHEARD_MS + 1))
    }

    @Test fun aRealPlaceChosenSinceStands() {
        for (at in listOf(At.BLUETOOTH, At.HEADSET, At.OTHER)) assertEquals(Lead.LET_GO, onSpeaker().at(at, start + 200))
        assertEquals(Lead.LET_GO, Decide.Routed(At.BLUETOOTH, start).also { it.at(At.BLUETOOTH, start) }.at(At.SPEAKER, start + 1))
        // Just asked and not heard yet: it may be the place from before.
        val r = Decide.Routed(At.SPEAKER, start)
        assertEquals(Lead.KEEP, r.at(At.BLUETOOTH, start + Decide.SWITCH_MS))
        assertEquals(Lead.LET_GO, r.at(At.BLUETOOTH, start + Decide.SWITCH_MS + 1))
        // Not told: no place at all, so asked again.
        assertEquals(Lead.RETAKE, onSpeaker().at(At.UNKNOWN, start + 1_000))
    }

    @Test fun aCallOnHoldOrBesideAnotherIsLeftAlone() {
        assertEquals(Lead.KEEP, onSpeaker().at(At.EARPIECE, start + 1_000, active = false))
        assertEquals(Lead.KEEP, onSpeaker().at(At.EARPIECE, start + 1_000, others = 1))
        assertEquals(Lead.KEEP, onSpeaker().at(At.BLUETOOTH, start + 1_000, others = 1))
    }

    @Test fun openingLetsGoOfTheSpeaker() {
        val open = onSpeaker()
        assertEquals(Lead.LET_GO, open.at(At.SPEAKER, start + 1_000, closed = false, speakerOk = false))
        assertTrue(open.backToEarpiece(At.SPEAKER, 0))
        // Opened before it was heard there: the request is taken back all the same.
        assertTrue(Decide.Routed(At.SPEAKER, start).backToEarpiece(At.EARPIECE, 0))
        assertTrue(Decide.Routed(At.SPEAKER, start).backToEarpiece(At.UNKNOWN, 0))
        // Flex or tent with the inner display lit, and a call on hold: let go too.
        assertEquals(Lead.LET_GO, onSpeaker().at(At.SPEAKER, start + 1_000, speakerOk = false))
        assertEquals(Lead.LET_GO, onSpeaker().at(At.SPEAKER, start + 1_000, active = false, speakerOk = false))
    }

    @Test fun theEarpieceIsAskedForOnlyIfWePutItOnTheSpeaker() {
        for (at in listOf(At.BLUETOOTH, At.HEADSET, At.OTHER)) assertFalse("$at", onSpeaker().backToEarpiece(at, 0))
        assertFalse("another call there", onSpeaker().backToEarpiece(At.SPEAKER, 1))
        for (at in At.entries) assertFalse("$at", Decide.Routed(At.BLUETOOTH, start).backToEarpiece(at, 0))
        // On Bluetooth the call stays there when the flip opens, as our own hold does.
        val bt = Decide.Routed(At.BLUETOOTH, start).also { it.at(At.BLUETOOTH, start) }
        assertEquals(Lead.KEEP, bt.at(At.BLUETOOTH, start + 1_000, closed = false, speakerOk = false))
    }

    // ---- a ringing call that ends in Telecom --------------------------------------------------------------------

    @Test fun aCallThatEndsWhileRingingIsOverAtOnce() {
        var ring = Decide.telecomRing(false, Decide.Line.RINGING)
        assertEquals(Decide.Ring(rings = true, gaveUp = false), ring)
        // Disconnecting first, then disconnected: said once, when it is over.
        ring = Decide.telecomRing(ring.rings, Decide.Line.ENDING)
        assertEquals(Decide.Ring(rings = true, gaveUp = false), ring)
        ring = Decide.telecomRing(ring.rings, Decide.Line.ENDED)
        assertEquals(Decide.Ring(rings = false, gaveUp = true), ring)
        // Removed after that: not said again.
        assertEquals(Decide.Ring(rings = false, gaveUp = false), Decide.telecomRing(ring.rings, Decide.Line.ENDED))
    }

    @Test fun anAnsweredCallThatEndsIsNoGivenUpRing() {
        val answered = Decide.telecomRing(true, Decide.Line.ON)
        assertEquals(Decide.Ring(rings = false, gaveUp = false), answered)
        assertEquals(Decide.Ring(rings = false, gaveUp = false), Decide.telecomRing(answered.rings, Decide.Line.ENDED))
        assertEquals(Decide.Ring(rings = false, gaveUp = false), Decide.telecomRing(false, Decide.Line.ENDING))
    }

    @Test fun onlyTheRingingCallsOfThatMessengerAreOver() {
        val ringing = mapOf("s" to "org.thoughtcrime.securesms", "w" to "com.whatsapp")
        assertEquals(setOf("s"), Decide.ringOverKeys("org.thoughtcrime.securesms", ringing))
        assertEquals(emptySet<String>(), Decide.ringOverKeys("org.telegram.messenger", ringing))
        assertEquals(emptySet<String>(), Decide.ringOverKeys("com.whatsapp", emptyMap()))
    }

    @Test fun theCardGoesAtOnceButStillWaitsOutABlink() {
        val now = 50_000L
        // The notification withdrawn, nothing said by Telecom: a blink, the card stays.
        assertEquals(now to true, Decide.blink(ringing = false, waitable = true, goneAt = 0L, now = now))
        // Telecom said the ringing call is over: no wait, with the notification gone or in the middle of a wait.
        assertEquals(0L to false, Decide.blink(ringing = false, waitable = true, goneAt = 0L, now = now, over = true))
        assertFalse(Decide.blink(ringing = false, waitable = true, goneAt = now - 100, now = now, over = true).second)
        // Another call rings for the card: nothing to do with waiting.
        assertEquals(0L to false, Decide.blink(ringing = true, waitable = true, goneAt = 0L, now = now, over = true))
    }
}
