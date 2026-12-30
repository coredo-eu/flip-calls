package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Phase
import eu.coredo.flipcalls.Decide.Card
import eu.coredo.flipcalls.Decide.CardPicture
import eu.coredo.flipcalls.Decide.Closing
import eu.coredo.flipcalls.Decide.Hinge
import eu.coredo.flipcalls.Decide.Route
import eu.coredo.flipcalls.Decide.Screen
import eu.coredo.flipcalls.Decide.Turn
import eu.coredo.flipcalls.FlipPolicy.Act
import eu.coredo.flipcalls.FlipPolicy.Lid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decisions at their edges. The numbers are written out: they are the matrix's (FLIP-CALLS.md), not the code's. */
class DecideTest {
    private val none: () -> Boolean? = { null }

    // ---- displays and the flip --------------------------------------------------------------------------------

    @Test fun whichDisplayIsLitSaysClosedOrOpen() {   // Display states: 0 unknown, 1 off, 2 on, 3 doze, 4 doze suspend
        for (inner in listOf(2, 3, 4)) assertEquals(false, Decide.litClosed(inner, 2))
        assertEquals(true, Decide.litClosed(1, 2))
        assertEquals(true, Decide.litClosed(1, 3))
        assertNull(Decide.litClosed(1, 1))
        assertNull(Decide.litClosed(1, null))
        assertNull(Decide.litClosed(0, 2))
        assertNull(Decide.litClosed(null, 2))
    }

    @Test fun aShutFlipIsClosedWhateverIsLit() {   // О29: an app's wake lock lights the inner display
        for (inner in listOf(1, 2, 3, 4)) assertEquals(true, Decide.litClosed(inner, 2, shut = true))
        assertEquals(true, Decide.litClosed(2, 1, shut = true))
        assertEquals(true, Decide.litClosed(null, null, shut = true))
        assertEquals(false, Decide.litClosed(2, 1, shut = false))
    }

    @Test fun shutIsSaidOnlyByTheHingeItself() {   // 15° and less, reported since the sensor was registered
        assertTrue(Decide.shut(Hinge(angle = 0f, lastAngleAt = 1)))
        assertTrue(Decide.shut(Hinge(angle = 15f, lastAngleAt = 1)))
        assertFalse(Decide.shut(Hinge(angle = 16f, lastAngleAt = 1)))
        assertFalse(Decide.shut(Hinge(angle = 180f, lastAngleAt = 1)))
        assertFalse(Decide.shut(Hinge(angle = Float.NaN, lastAngleAt = 1)))
        assertFalse(Decide.shut(Hinge(angle = 0f)))   // the angle saved from before a restart
    }

    @Test fun theInnerDisplayOfAShutFlipLitByAnAppIsWoken() {
        for (inner in listOf(2, 3, 4)) assertTrue(Decide.wokenInner(inner, shut = true))
        assertFalse(Decide.wokenInner(1, shut = true))
        assertFalse(Decide.wokenInner(null, shut = true))
        assertFalse(Decide.wokenInner(2, shut = false))   // open: its own display
    }

    @Test fun unfoldedIsOpenPastWhereTheInnerDisplayLights() {   // 30°
        assertTrue(Decide.unfolded(false, 31f))
        assertTrue(Decide.unfolded(false, 180f))
        assertTrue(Decide.unfolded(false, Float.NaN))   // no angle: the displays said open
        assertFalse(Decide.unfolded(false, 30f))
        assertFalse(Decide.unfolded(false, 16f))
        assertFalse(Decide.unfolded(true, 180f))
        assertFalse(Decide.unfolded(null, 180f))
    }

    @Test fun theAngleClosedOpenAndBetween() {
        assertEquals(Lid.CLOSED, Decide.lidAt(0f))
        assertEquals(Lid.CLOSED, Decide.lidAt(15f))
        assertNull(Decide.lidAt(16f))
        assertNull(Decide.lidAt(149f))
        assertEquals(Lid.OPEN, Decide.lidAt(150f))
        assertNull(Decide.lidAt(Float.NaN))
        assertFalse(Decide.between(15f))
        assertTrue(Decide.between(16f))
        assertTrue(Decide.between(149f))
        assertFalse(Decide.between(150f))
    }

    @Test fun inBetweenTheFlipKeepsItsSide_andWithoutAnAngleTheDisplaysSpeak() {
        assertEquals(true, Decide.lidClosed(10f, false, none))
        assertEquals(false, Decide.lidClosed(170f, true, none))
        assertEquals(true, Decide.lidClosed(80f, true, { false }))
        assertEquals(false, Decide.lidClosed(80f, false, { true }))
        assertEquals(true, Decide.lidClosed(Float.NaN, false, { true }))
        assertNull(Decide.lidClosed(Float.NaN, true, none))
    }

    @Test fun forTheCoverAHalfOpenFlipIsWhatIsLit() {
        assertEquals(false, Decide.coverClosed(90f, true, false))
        assertEquals(true, Decide.coverClosed(90f, true, null))
        assertEquals(true, Decide.coverClosed(5f, true, false))
        assertEquals(false, Decide.coverClosed(170f, false, true))
    }

    @Test fun forTheLockScreenALitInnerDisplayMeansOpen() {
        assertEquals(false, Decide.lockClosed(true, false))
        assertEquals(true, Decide.lockClosed(true, true))
        assertEquals(true, Decide.lockClosed(true, null))
        assertNull(Decide.lockClosed(null, null))
    }

    // ---- the hinge --------------------------------------------------------------------------------------------

    private fun hinge(angle: Float, at: Long, stand: Float = angle) =
        Hinge(angle, angle <= 15f, stand, standSince = at, moveStart = 0, lastAngleAt = at, sensorSince = 0)

    @Test fun reportsRightAfterRegisteringAreTheStateNotAMovement() {
        val r = Decide.report(Hinge(angle = 180f, settled = false, sensorSince = 1_000), 0f, 2_999, none)
        assertEquals(Turn.SETTLING, r.turn); assertEquals(Lid.CLOSED, r.lid)
        assertEquals(true, r.hinge.settled); assertEquals(0f, r.hinge.angle)
        assertEquals(Turn.EDGE, Decide.report(Hinge(angle = 180f, settled = false, sensorSince = 1_000), 0f, 3_000, none).turn)
        // half-way: the side stays as it was
        assertEquals(false, Decide.report(Hinge(angle = 180f, settled = false, sensorSince = 1_000), 90f, 1_500, none).hinge.settled)
    }

    @Test fun anEdgeIsANewSide() {
        val h = hinge(0f, 5_000)
        assertEquals(Turn.MOVING, Decide.report(h, 90f, 9_000, none).turn)
        assertEquals(Turn.MOVING, Decide.report(h, 10f, 9_000, none).turn)
        assertEquals(Turn.EDGE, Decide.report(h, 150f, 9_000, none).turn)
        assertEquals(Turn.EDGE, Decide.report(hinge(180f, 5_000), 15f, 9_000, none).turn)
        // unknown until now (nothing lit, no angle): the first side is an edge
        assertEquals(Turn.EDGE, Decide.report(Hinge(), 0f, 9_000, none).turn)
    }

    @Test fun aMovementBeginsAfterStillnessAndBeyondTheWobble() {
        val h = hinge(0f, 5_000)
        assertEquals(9_000L, Decide.report(h, 3f, 9_000, none).hinge.moveStart)
        Decide.report(h, 2f, 9_000, none).hinge.let { assertEquals(0L, it.moveStart); assertEquals(0f, it.stand); assertEquals(9_000L, it.lastAngleAt) }
        Decide.report(hinge(30f, 5_000), 27f, 9_000, none).hinge.let { assertEquals(9_000L, it.moveStart); assertEquals(27f, it.stand) }
        // 700 ms is not yet stillness
        assertEquals(0L, Decide.report(h, 40f, 5_700, none).hinge.moveStart)
        assertEquals(5_701L, Decide.report(h, 40f, 5_701, none).hinge.moveStart)
        // reports went on all along (a wobble), but the flip stood where it was for longer than that
        val wobbling = h.copy(lastAngleAt = 8_900)
        assertEquals(9_000L, Decide.report(wobbling, 40f, 9_000, none).hinge.moveStart)
        assertEquals(0L, Decide.report(wobbling.copy(standSince = 8_800), 40f, 9_000, none).hinge.moveStart)
    }

    @Test fun theFirstMovementAfterTheSensorWasRegisteredHasABeginning() {   // А7
        val saved = Hinge(angle = 0f, settled = true, sensorSince = 1_000)
        // the state the sensor reports on registering: where the flip stands, no movement
        val state = Decide.report(saved, 0f, 1_100, none).hinge
        assertEquals(0f, state.stand); assertEquals(1_100L, state.standSince); assertEquals(0L, state.moveStart)
        assertEquals(1_100L, state.lastAngleAt)
        assertEquals(9_000L, Decide.report(state, 40f, 9_000, none).hinge.moveStart)
        // no report of the state at all: the first report is the movement
        assertEquals(9_000L, Decide.report(saved, 40f, 9_000, none).hinge.moveStart)
        // a movement begun while still settling, after the flip had stood
        assertEquals(1_900L, Decide.report(state, 40f, 1_900, none).hinge.moveStart)
    }

    @Test fun aFlipThatHasDoneNothingYetHasNoTimes() {   // 0 means never: keepReason reads only times above it
        assertEquals(0L, Hinge().moveStart)
        assertEquals(0L, Hinge().leftOpenAt)
    }

    @Test fun whenTheFlipLeftFullyOpenIsNoted() {
        assertEquals(9_000L, Decide.report(hinge(180f, 5_000), 149f, 9_000, none).hinge.leftOpenAt)
        assertEquals(9_000L, Decide.report(hinge(150f, 5_000), 100f, 9_000, none).hinge.leftOpenAt)
        assertEquals(9_000L, Decide.report(Hinge(), 100f, 9_000, none).hinge.leftOpenAt)
        assertEquals(6_000L, Decide.report(hinge(100f, 5_000).copy(leftOpenAt = 6_000), 90f, 9_000, none).hinge.leftOpenAt)
        assertEquals(0L, Decide.report(hinge(100f, 5_000).copy(leftOpenAt = 6_000), 150f, 9_000, none).hinge.leftOpenAt)
    }

    // ---- displays ---------------------------------------------------------------------------------------------

    private val inner = Screen(0, 1)
    private fun cover(state: Int) = Screen(1, state)
    private val autoDisplay = Screen(180, 2)

    @Test fun theCardGoesOnTheCoverOrTheInnerDisplay() {
        assertEquals(1, Decide.cardDisplay(true, listOf(Screen(0, 2), cover(2))))
        assertEquals(1, Decide.cardDisplay(true, listOf(inner, cover(1))))
        assertEquals(0, Decide.cardDisplay(false, listOf(inner, cover(2))))
        assertNull(Decide.cardDisplay(true, listOf(inner)))
        // the phone's own panel, lit or not: not a display made later, not one Android does not call built in
        assertEquals(4, Decide.cardDisplay(true, listOf(inner, Screen(4, 1), Screen(5, 2))))
        assertEquals(4, Decide.cardDisplay(true, listOf(inner, Screen(5, 2), Screen(4, 1))))
        assertEquals(5, Decide.cardDisplay(true, listOf(inner, Screen(4, 2, builtIn = false), Screen(5, 1))))
        assertNull(Decide.cardDisplay(true, listOf(inner, Screen(4, 2, builtIn = false))))
        // an app's own display (private) is never the cover
        assertEquals(1, Decide.cardDisplay(true, listOf(inner, Screen(7, 2, private = true), cover(1))))
    }

    /** The razr 60 ultra as dumpsys display lists it in a car (12-29 19:1x): the cover is a presentation display
     *  (FLAG_PRESENTATION) and still the cover; Android Auto's displays are private, one of them presentation too. */
    @Test fun `the razr's cover is a presentation display and is the cover`() {
        val razr = listOf(Screen(0, 1), Screen(1, 1), Screen(203, 2, private = true), Screen(205, 2, private = true),
            Screen(207, 2, private = true), Screen(208, 2, private = true), Screen(209, 2, private = true))
        assertEquals(1, Decide.coverDisplay(razr))
        assertEquals(1, Decide.cardDisplay(true, razr))
    }

    /** О31: a car's virtual display is lit while the cover sleeps — the card is for the cover all the same. */
    @Test fun `А1 О31 the card goes to the cover even while it sleeps and Android Auto's display is lit`() {
        assertEquals(1, Decide.cardDisplay(true, listOf(inner, cover(1), autoDisplay)))
    }

    @Test fun theCoverIsTheOtherDisplay() {
        assertEquals(1, Decide.coverDisplay(listOf(Screen(0, 2), cover(1), autoDisplay)))
        assertNull(Decide.coverDisplay(listOf(inner)))
        assertEquals(1, Decide.coverDisplay(listOf(inner, Screen(7, 2, private = true), cover(1))))
    }

    // ---- which calls count ------------------------------------------------------------------------------------

    @Test fun doNotDisturbHidesWhatItMayNotShowFullScreen() {   // SUPPRESSED_EFFECT_FULL_SCREEN_INTENT = 4
        assertTrue(Decide.dndHidden(true, false, 4))
        assertTrue(Decide.dndHidden(true, false, 6))
        assertFalse(Decide.dndHidden(true, false, 3))
        assertFalse(Decide.dndHidden(true, true, 4))
        assertFalse(Decide.dndHidden(false, false, 4))
    }

    @Test fun ghostsAndHiddenCallsAreNotFollowed() {
        assertNull(Decide.dropped(true, 149_999) { false })
        assertEquals("stale_ring", Decide.dropped(true, 150_000) { true })
        assertEquals("dnd_hidden", Decide.dropped(true, 0) { true })
        assertNull(Decide.dropped(false, 999_999) { true })
    }

    @Test fun theAnsweredCallPostedAnewIsNotANewOne() {
        assertTrue(Decide.repost(Phase.INCOMING, "b", "a", 1_000, callAudio = false, showsOngoing = true))
        assertTrue(Decide.repost(Phase.INCOMING, "b", "a", 8_000, callAudio = false, showsOngoing = true))
        assertFalse(Decide.repost(Phase.INCOMING, "b", "a", 8_001, callAudio = false, showsOngoing = false))
        assertFalse(Decide.repost(Phase.INCOMING, "b", "a", 8_001, callAudio = true, showsOngoing = true))
        assertTrue(Decide.repost(Phase.INCOMING, "b", "a", 8_001, callAudio = true, showsOngoing = false))
        // another caller is another call, however soon and whatever the app shows (В8)
        for (age in listOf(1_000L, 8_001L))
            assertFalse(Decide.repost(Phase.INCOMING, "b", "a", age, callAudio = true, showsOngoing = false, sameCaller = false))
        assertFalse(Decide.repost(Phase.INCOMING, "a", "a", 1_000, callAudio = true, showsOngoing = false))
        assertFalse(Decide.repost(Phase.ONGOING, "b", "a", 1_000, callAudio = true, showsOngoing = false))
    }

    @Test fun anotherRingingCallIsNotTheAnsweredOne() {   // В8
        assertTrue(Decide.ofAnswered(Phase.ONGOING, "b", "a"))
        assertTrue(Decide.ofAnswered(Phase.INCOMING, "a", "a"))
        assertFalse(Decide.ofAnswered(Phase.INCOMING, "b", "a"))
    }

    @Test fun aSecondCallBesideAnAnsweredOneWithoutANotificationIsTheApps() {   // В8
        assertEquals("call_waiting_in_app", Decide.dropped(true, 0, besideCall = true) { true })
        assertEquals("stale_ring", Decide.dropped(true, 150_000, besideCall = true) { false })
        assertNull(Decide.dropped(false, 0, besideCall = true) { false })
    }

    @Test fun anAnsweredCallIsOver() {
        assertFalse(Decide.answeredOver(6_000, hasCall = false, talked = false, callAudio = false))
        assertTrue(Decide.answeredOver(6_001, hasCall = false, talked = false, callAudio = false))
        assertFalse(Decide.answeredOver(6_001, hasCall = false, talked = false, callAudio = true))
        assertFalse(Decide.answeredOver(6_001, hasCall = true, talked = false, callAudio = false))
        assertTrue(Decide.answeredOver(100, hasCall = false, talked = true, callAudio = true))
        assertFalse(Decide.answeredOver(6 * 3600_000L, hasCall = true, talked = true, callAudio = true))
        assertTrue(Decide.answeredOver(6 * 3600_000L + 1, hasCall = true, talked = true, callAudio = true))
    }

    @Test fun anAnsweredCallWithoutANotification() {
        assertTrue(Decide.orphan(60_000, hasCall = false, canEnd = true, callAudio = true))
        assertTrue(Decide.orphan(6_000, hasCall = false, canEnd = true, callAudio = false))
        assertFalse(Decide.orphan(6_001, hasCall = false, canEnd = true, callAudio = false))
        assertFalse(Decide.orphan(100, hasCall = true, canEnd = true, callAudio = true))
        assertFalse(Decide.orphan(100, hasCall = false, canEnd = false, callAudio = true))
    }

    // ---- the card ---------------------------------------------------------------------------------------------

    @Test fun theShownNotificationMayBlinkFor900ms() {
        assertEquals(0L to false, Decide.blink(true, true, 500, 1_000))
        assertEquals(1_000L to true, Decide.blink(false, true, 0, 1_000))
        assertEquals(1_000L to true, Decide.blink(false, true, 1_000, 1_899))
        assertEquals(1_000L to false, Decide.blink(false, true, 1_000, 1_900))
        assertEquals(500L to false, Decide.blink(false, false, 500, 1_000))
    }

    @Test fun theNextLookIsNoLaterThanTheEndOfTheWait() {   // А12
        assertEquals(900L, Decide.nextLook(1_000, due = 5_900, now = 5_000))
        assertEquals(1L, Decide.nextLook(1_000, due = 5_001, now = 5_000))
        assertEquals(1_000L, Decide.nextLook(1_000, due = 5_000, now = 5_000))
        assertEquals(1_000L, Decide.nextLook(1_000, due = 0, now = 5_000))
        assertEquals(1_000L, Decide.nextLook(1_000, due = 7_000, now = 5_000))
    }

    @Test fun aCardCoveredByAnotherWindowComesBack() {   // А1: nothing over the card while it rings
        assertTrue(Decide.comeBack(onTop = false, coverState = 2, times = 0))
        assertTrue(Decide.comeBack(onTop = false, coverState = 2, times = 4))
        assertFalse(Decide.comeBack(onTop = false, coverState = 2, times = 5))
        assertFalse(Decide.comeBack(onTop = true, coverState = 2, times = 0))
        for (dark in listOf(null, 0, 1, 3, 4)) assertFalse(Decide.comeBack(onTop = false, coverState = dark, times = 0))
    }

    private val closedRinging = CardPicture(cardOn = true, ringing = true, lidClosed = true, coverClosed = true, innerLit = false)

    @Test fun theCardOrWhyNot() {
        assertEquals(Card.SHOW, Decide.card(closedRinging))
        assertEquals(Card.NONE_RINGING, Decide.card(closedRinging.copy(ringing = false, cardOn = false)))
        assertEquals(Card.CARD_OFF, Decide.card(closedRinging.copy(cardOn = false, innerLit = true)))
        // О29: an app's wake lock lights the inner display of the shut phone - the card all the same
        val woken = Decide.litClosed(inner = 2, cover = 1, shut = true)
        assertEquals(Card.SHOW, Decide.card(closedRinging.copy(innerLit = woken == false)))
        // lit on a flip that does not say shut: the open phone, nothing of ours
        assertEquals(Card.INNER_LIT, Decide.card(closedRinging.copy(innerLit = true)))
        assertEquals(Card.INNER_LIT, Decide.card(closedRinging.copy(innerLit = true, lidClosed = null, coverClosed = null)))
        // a fully open phone says so, though its inner display is lit
        assertEquals(Card.LID_OPEN, Decide.card(closedRinging.copy(innerLit = true, lidClosed = false, coverClosed = false)))
        assertEquals(Card.LID_UNKNOWN, Decide.card(closedRinging.copy(lidClosed = null, coverClosed = null)))
        assertEquals(Card.LID_OPEN, Decide.card(closedRinging.copy(coverClosed = false)))
        assertEquals(Card.INNER_LIT, Decide.card(closedRinging.copy(innerLit = true, lidClosed = false)))
        assertEquals(Card.CAR_SCREEN, Decide.card(closedRinging.copy(carScreen = true, appPopup = true)))
        assertEquals(Card.APP_POPUP, Decide.card(closedRinging.copy(appPopup = true, waitingInApp = true)))
        assertEquals(Card.CALL_WAITING_IN_APP, Decide.card(closedRinging.copy(waitingInApp = true)))
    }

    @Test fun theDialersScreenForTheCar() {   // Д9
        fun car(already: Boolean = false, waiting: Boolean = false, phone: Boolean = true,
                car: Boolean = true, closed: Boolean? = true, innerLit: Boolean = false) =
            Decide.carScreen(already, waiting, phone, car, closed, innerLit)
        assertTrue(car())
        assertFalse(car(already = true)); assertFalse(car(waiting = true))
        assertFalse(car(phone = false)); assertFalse(car(car = false)); assertFalse(car(closed = false))
        assertFalse(car(closed = null)); assertFalse(car(innerLit = true))
    }

    @Test fun theAppsScreenBeforeAnswer() {   // А3а, А7
        fun first(telecom: Boolean = false, locked: Boolean = true, cover: Boolean = false, isScreen: Boolean = true,
                  has: Boolean = true) = Decide.screenFirst(telecom, locked, cover, isScreen, has)
        assertTrue(first())
        assertTrue(first(locked = false, cover = true))
        assertFalse(first(locked = false)); assertFalse(first(telecom = true)); assertFalse(first(isScreen = false))
        assertFalse(first(has = false))
    }

    // ---- the flip during a call -------------------------------------------------------------------------------

    @Test fun theRouteCountsFullyOpenOrStandingStill() {
        assertTrue(Decide.routeCounts(150f, false, 0))
        assertFalse(Decide.routeCounts(149f, false, 700))
        assertTrue(Decide.routeCounts(149f, false, 701))
        assertTrue(Decide.routeCounts(45f, true, 701))
        assertFalse(Decide.routeCounts(44f, false, 10_000))
        assertTrue(Decide.routeCounts(Float.NaN, false, 0))
        assertFalse(Decide.routeCounts(Float.NaN, true, 10_000))
        assertFalse(Decide.routeCounts(Float.NaN, null, 10_000))
    }

    private val open = Closing(keepOn = true, car = false, video = false, route = null, edgeAt = 20_000, moveStart = 19_500,
        leftOpenAt = 19_600, talkSince = 1_000, samples = listOf(5_000L to null))

    @Test fun whatKeepsACallOnClosing() {   // В1–В6
        assertNull(Decide.keepReason(open))
        assertEquals(Route.ANDROID_AUTO, Decide.keepReason(open.copy(car = true, video = true)))
        assertEquals(Route.VIDEO, Decide.keepReason(open.copy(video = true, route = Route.HEADSET)))
        for (r in listOf(Route.BLUETOOTH, Route.HEADSET, Route.CAR)) assertEquals(r, Decide.keepReason(open.copy(route = r)))
        assertNull(Decide.keepReason(open.copy(keepOn = false, car = true, video = true, route = Route.BLUETOOTH)))
        // the speaker right now is Motorola's doing as the flip closes: what was chosen while open counts
        assertNull(Decide.keepReason(open.copy(route = Route.SPEAKER)))
        assertEquals(Route.SPEAKER, Decide.keepReason(open.copy(samples = listOf(5_000L to null, 9_000L to Route.SPEAKER))))
        assertNull(Decide.keepReason(open.copy(samples = listOf(5_000L to Route.SPEAKER, 9_000L to null))))
    }

    @Test fun theRouteAsItWasBeforeTheFlipMoved() {
        fun speakerAt(t: Long, c: Closing) = Decide.keepReason(c.copy(samples = listOf(5_000L to null, t to Route.SPEAKER)))
        // the movement began at 19 500: 300 ms before it is the last that counts (before 800 ms before the edge)
        assertEquals(Route.SPEAKER, speakerAt(19_200, open))
        assertNull(speakerAt(19_201, open))
        // a long movement-free closing: 800 ms before the edge
        val late = open.copy(moveStart = 19_900, leftOpenAt = 0)
        assertEquals(Route.SPEAKER, speakerAt(19_200, late))
        assertNull(speakerAt(19_201, late))
        // no movement noted: from leaving fully open
        val left = open.copy(moveStart = 0, leftOpenAt = 15_000)
        assertEquals(Route.SPEAKER, speakerAt(14_700, left))
        assertNull(speakerAt(14_701, left))
        assertEquals(Route.SPEAKER, speakerAt(19_200, open.copy(moveStart = 0, leftOpenAt = 0)))
        assertNull(speakerAt(19_201, open.copy(moveStart = 0, leftOpenAt = 0)))
        // a long movement: it is its start that counts, not the edge
        val slow = open.copy(moveStart = 15_000, leftOpenAt = 0)
        assertEquals(Route.SPEAKER, speakerAt(14_700, slow))
        assertNull(speakerAt(14_701, slow))
        // nothing from before: the first noted stands for it
        assertEquals(Route.SPEAKER, Decide.keepReason(open.copy(samples = listOf(19_900L to Route.SPEAKER))))
        assertNull(Decide.keepReason(open.copy(samples = emptyList())))
    }

    @Test fun theAppsOwnStartOnTheSpeakerIsNoChoice() {   // within 1.5 s of the call's start
        val c = open.copy(talkSince = 10_000)
        // followed by another route within 1.5 s
        assertNull(Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER, 10_600L to null))))
        assertNull(Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER, 11_599L to null), edgeAt = 30_000, moveStart = 29_900)))
        // it stayed for 1.5 s and more: chosen
        assertEquals(Route.SPEAKER, Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER, 11_900L to null),
            edgeAt = 12_500, moveStart = 12_000)))
        // the closing began before the two could be told apart
        assertNull(Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER), edgeAt = 12_399, moveStart = 0, leftOpenAt = 0)))
        assertEquals(Route.SPEAKER, Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER), edgeAt = 12_400, moveStart = 0, leftOpenAt = 0)))
        // the call stays on the speaker (a video call shown as none): kept
        assertEquals(Route.SPEAKER, Decide.keepReason(c.copy(samples = listOf(10_100L to Route.SPEAKER))))
        // later than the call's start, a short stay on the speaker is a choice
        assertEquals(Route.SPEAKER, Decide.keepReason(c.copy(samples = listOf(11_500L to Route.SPEAKER, 11_600L to null),
            edgeAt = 12_350, moveStart = 0, leftOpenAt = 0)))
    }

    private fun edge(phase: Phase, lid: Lid, seen: FlipPolicy.Seen, keep: Route? = null, rang: Long? = 100, moved: Long = 200,
                     hidden: Boolean = false, emergency: Boolean = false, answerOn: Boolean = true, hangUpOn: Boolean = true) =
        Decide.edge(phase, lid, seen, answerOn, hangUpOn, keep, rang, moved, { hidden }, { emergency })

    private val wasClosed = FlipPolicy.Seen(closed = true)
    private val wasOpen = FlipPolicy.Seen(open = true)

    @Test fun onlyACallTheUserCouldSeeIsAnsweredOrDeclined() {   // А10, А18
        assertEquals(Act.ANSWER, edge(Phase.INCOMING, Lid.OPEN, wasClosed).act)
        assertEquals(Act.DECLINE, edge(Phase.INCOMING, Lid.CLOSED, wasOpen).act)
        for ((lid, seen) in listOf(Lid.OPEN to wasClosed, Lid.CLOSED to wasOpen)) {
            edge(Phase.INCOMING, lid, seen, hidden = true).let { assertEquals(Act.NONE, it.act); assertEquals("dnd_hidden", it.why) }
            for (v in listOf(edge(Phase.INCOMING, lid, seen, rang = 200), edge(Phase.INCOMING, lid, seen, rang = 201),
                    edge(Phase.INCOMING, lid, seen, rang = null))) {
                assertEquals(Act.NONE, v.act); assertEquals("came_while_moving", v.why)
            }
            assertEquals(v(lid), edge(Phase.INCOMING, lid, seen, rang = 199).act)
        }
        assertEquals(Act.NONE, edge(Phase.INCOMING, Lid.OPEN, wasClosed, answerOn = false).act)
        assertNull(edge(Phase.INCOMING, Lid.OPEN, FlipPolicy.Seen(), hidden = true).why)
    }

    private fun v(lid: Lid) = if (lid == Lid.OPEN) Act.ANSWER else Act.DECLINE

    @Test fun aFlipSeenOpenStaysSeenOpenThroughAnswering() {   // Г4: then closing ends the call
        assertEquals(wasOpen, FlipPolicy.answered(wasOpen, Lid.CLOSED))
        assertEquals(wasOpen, FlipPolicy.answered(wasClosed, Lid.OPEN))
        assertEquals(FlipPolicy.Seen(), FlipPolicy.answered(wasClosed, Lid.CLOSED))
    }

    @Test fun theLimitsOfATestTrace() {   // times 0 to 60 000 ms, angles 0 to 360, at most 500 points
        assertNull(FlipPolicy.parseTrace("-1:10"))
        assertEquals(listOf(60_000L to 360f), FlipPolicy.parseTrace("60000:360"))
        assertNull(FlipPolicy.parseTrace("60001:0"))
        assertNull(FlipPolicy.parseTrace("0:361"))
        fun points(n: Int) = List(n) { "$it:0" }.joinToString(",")
        assertEquals(500, FlipPolicy.parseTrace(points(500))?.size)
        assertNull(FlipPolicy.parseTrace(points(501)))
    }

    @Test fun closingInACall() {   // В1, В2, В9
        edge(Phase.ONGOING, Lid.CLOSED, wasOpen, rang = null).let { assertEquals(Act.HANG_UP, it.act); assertNull(it.why) }
        edge(Phase.ONGOING, Lid.CLOSED, wasOpen, keep = Route.SPEAKER).let { assertEquals(Act.KEPT, it.act); assertEquals("speaker", it.why) }
        edge(Phase.ONGOING, Lid.CLOSED, wasOpen, emergency = true).let {
            assertEquals(Act.HANG_UP, it.policy); assertEquals(Act.NONE, it.act); assertEquals("emergency", it.why) }
        assertEquals(Act.NONE, edge(Phase.ONGOING, Lid.CLOSED, wasOpen, hangUpOn = false).act)
        assertNull(edge(Phase.ONGOING, Lid.OPEN, wasClosed, keep = Route.SPEAKER).why)
        assertEquals(FlipPolicy.Seen(open = true, closed = true), edge(Phase.ONGOING, Lid.CLOSED, wasOpen).seen)
    }

    @Test fun aRepostStaysOneWhileASecondCallIsInProgress() {   // Б5, В8
        fun judged(age: Long, audio: Boolean, key: String = "b", same: Boolean = true, phase: Phase = Phase.INCOMING) =
            Decide.repost(phase, key, "a", age, audio, showsOngoing = true, sameCaller = same, takenBefore = true)
        assertTrue(judged(8_001, audio = true))
        assertTrue(judged(3_600_000, audio = true))
        assertFalse(judged(8_001, audio = false))        // the call audio over: let go
        assertTrue(judged(8_000, audio = false))         // just answered: as ever
        assertFalse(judged(9_000, audio = true, same = false))
        assertFalse(judged(9_000, audio = true, key = "a"))
        assertFalse(judged(9_000, audio = true, phase = Phase.ONGOING))
    }

    @Test fun anOrphanIsNotTakenForGoingOnByAnotherAppsCallAudio() {   // А1, В8
        assertTrue(Decide.besideCall(callAudio = true, ofOrphan = true, otherAppOn = false))
        assertFalse(Decide.besideCall(callAudio = true, ofOrphan = true, otherAppOn = true))
        assertFalse(Decide.besideCall(callAudio = false, ofOrphan = true, otherAppOn = false))
        assertFalse(Decide.besideCall(callAudio = true, ofOrphan = false, otherAppOn = false))
    }

    @Test fun thePopUpOfACallIsKeptThroughABlink() {   // А1, И4, О29
        val p = Decide.PopUps()
        assertFalse(p.without("phone", "phone@1"))
        assertFalse(p.with("phone", "phone@1"))
        p.decided("phone", "phone@1", popsUp = false)
        assertTrue(p.without("phone", "phone@1"))
        assertFalse(p.with("phone", "phone@1"))
        assertFalse(p.without("phone", "phone@2"))   // the next call on the dialer's one key is judged anew
        p.decided("phone", "phone@2", popsUp = true)
        assertTrue(p.with("phone", "phone@2"))
        assertFalse(p.with("phone", "phone@3"))
        assertFalse(p.without("phone", "phone@2"))
        p.decided("phone", "phone@2", popsUp = false)   // lost by a lock: not got back
        assertTrue(p.without("phone", "phone@2"))
        p.decided("other", "other@1", popsUp = true)
        p.opened()                                      // the flip opened: no pop-up comes back
        assertTrue(p.without("other", "other@1"))
        assertFalse(p.with("other", "other@1"))
        p.forget { it == "other" }
        assertFalse(p.without("other", "other@1"))
        assertTrue(p.without("phone", "phone@2"))
    }
}
