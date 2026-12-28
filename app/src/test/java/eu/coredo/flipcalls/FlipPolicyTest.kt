package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Phase
import eu.coredo.flipcalls.FlipPolicy.Act
import eu.coredo.flipcalls.FlipPolicy.Ctx
import eu.coredo.flipcalls.FlipPolicy.Lid
import org.junit.Assert.assertEquals
import org.junit.Test

/** The scenarios from real calls on 2026-12-16 and the full matrix around them. */
class FlipPolicyTest {
    private val on = Ctx()

    @Test fun ringsClosedOpenAnswersThenCloseHangsUp() {
        var s = FlipPolicy.start(Lid.CLOSED)
        val (a1, s1) = FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, s, on); assertEquals(Act.ANSWER, a1); s = s1
        s = FlipPolicy.answered(s, Lid.OPEN)
        assertEquals(Act.HANG_UP, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, s, on).first)
    }

    @Test fun openingDidNotAnswerThenClosingDeclines() {   // Signal 13:35: answer failed, closing must end the ring
        var s = FlipPolicy.start(Lid.CLOSED)
        s = FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, s, on).second   // answer sent, app did not pick up: still INCOMING
        assertEquals(Act.DECLINE, FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, s, on).first)
    }

    @Test fun ringsOnOpenPhoneClosingDeclines() {
        assertEquals(Act.DECLINE, FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, FlipPolicy.start(Lid.OPEN), on).first)
    }

    @Test fun ringsOnOpenPhoneClosedThenReopenedAnswersIfStillRinging() {
        // Open → close declines; nothing further.
        val s = FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, FlipPolicy.start(Lid.OPEN), on).second
        assertEquals(Act.ANSWER, FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, s, on).first)   // only if still ringing
    }

    @Test fun unknownLidArmsNothing() {
        val s = FlipPolicy.start(null)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, s, on).first)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, s, on).first)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, s, on).first)
    }

    @Test fun callAnsweredOnClosedFlipDoesNotEndWhenItStaysClosed() {
        val s = FlipPolicy.answered(FlipPolicy.start(Lid.CLOSED), Lid.CLOSED)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, s, on).first)
        val opened = FlipPolicy.onLid(Phase.ONGOING, Lid.OPEN, s, on).second
        assertEquals(Act.HANG_UP, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, opened, on).first)
    }

    @Test fun speakerHeadsetCarKeepTheCall() {
        val s = FlipPolicy.start(Lid.OPEN)
        assertEquals(Act.KEPT, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, s, Ctx(keep = true)).first)
        // Keeping applies to calls in progress, not to a ringing call being declined.
        assertEquals(Act.DECLINE, FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, s, Ctx(keep = true)).first)
    }

    @Test fun switchesOff() {
        val closed = FlipPolicy.start(Lid.CLOSED); val open = FlipPolicy.start(Lid.OPEN)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, closed, Ctx(answerOnOpen = false)).first)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.INCOMING, Lid.CLOSED, open, Ctx(endOnClose = false)).first)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.ONGOING, Lid.CLOSED, open, Ctx(endOnClose = false)).first)
    }

    @Test fun openingAnOpenPhoneDoesNothing() {
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.INCOMING, Lid.OPEN, FlipPolicy.start(Lid.OPEN), on).first)
        assertEquals(Act.NONE, FlipPolicy.onLid(Phase.ONGOING, Lid.OPEN, FlipPolicy.start(Lid.OPEN), on).first)
    }

    // The calling app's own screen on the cover (FlipPolicy.coverScreen): no app goes in, so the phone app gets it too.
    private fun cover(phase: Phase = Phase.ONGOING, closed: Boolean = true, lit: Boolean = false, onCover: Boolean = false,
                      since: Long = 0) = FlipPolicy.coverScreen(phase, closed, lit, onCover, since, 2_000)

    @Test fun answeredOnTheCoverShowsTheAppsCallScreenAtOnce() {   // 12-23 08:18: a SIM call, the dialer never came up
        assertEquals(true, cover(onCover = true))
    }

    @Test fun closedDuringTheCallShowsItOnceTheFlipRests() {
        assertEquals(false, cover(since = 1_999)); assertEquals(true, cover(since = 2_000))
    }

    @Test fun notWhileRingingNorOnTheOpenPhone() {
        assertEquals(false, cover(phase = Phase.INCOMING, onCover = true))
        assertEquals(false, cover(closed = false, onCover = true))
        assertEquals(false, cover(lit = true, onCover = true, since = 9_000))   // tent: the inner screen is lit
    }
    // 12-23 16:02, in the car: closed, unlocked (the Phone app left on the cover), screen on, a SIM call. The dialer's
    // channel is importance-locked by Android, so it stayed HIGH and popped up next to our card (matrix И6, О20).
    private fun pops(closed: Boolean? = true, locked: Boolean = false, interactive: Boolean = true, importance: Int? = 4,
                     loud: Boolean = true) = FlipPolicy.appPopsUp(closed, locked, interactive, importance, loud)

    @Test fun dialerOnTheClosedUnlockedLitPhonePopsUpSoNoCard() = assertEquals(true, pops())
    @Test fun openOrTentAtTheStartKeepsTheCardForLater() {   // review 12-23: closed later from tent, no pop-up on the cover
        assertEquals(false, pops(closed = false)); assertEquals(false, pops(closed = null)) }
    @Test fun lockedNeverPopsUpOverTheCard() = assertEquals(false, pops(locked = true, importance = 5))
    @Test fun screenOffMeansTheFullScreenCallNotAPopUp() = assertEquals(false, pops(interactive = false))
    @Test fun quietedChannelDoesNotPopUp() = assertEquals(false, pops(importance = 3))
    @Test fun unknownImportanceKeepsTheCard() = assertEquals(false, pops(importance = null))
    @Test fun messengerChannelWeQuietKeepsTheCard() = assertEquals(false, pops(loud = false))   // a race, not a sure pop-up
    @Test fun onlyOpeningGivesTheCardBackForGood() {
        // Unlocked at the start (the app's pop-up), locked or dark: still the pop-up; opened: the card, for good.
        var had = true
        // Locked or dark while it rings: the pop-up stays on the cover, so it still stands in (12-24 13:35:53, О26)
        had = FlipPolicy.ownPopupStill(had, closed = true); assertEquals(true, had)
        had = FlipPolicy.ownPopupStill(had, closed = false); assertEquals(false, had)   // a look inside
        had = FlipPolicy.ownPopupStill(had, closed = true); assertEquals(false, had)    // closed again: the card, for good
    }

    @Test fun nextCallOnTheSameKey() {   // 12-24 13:40:04 ended, 13:40:20 the next call on its key: a new call
        assertEquals(true, FlipPolicy.nextCallOnKey(endedAt = 1_000, now = 17_000, blinkMs = 3_000))
        assertEquals(false, FlipPolicy.nextCallOnKey(endedAt = 1_000, now = 2_500, blinkMs = 3_000))   // a blink: the same call
        assertEquals(false, FlipPolicy.nextCallOnKey(endedAt = 1_000, now = 4_000, blinkMs = 3_000))
    }

    @Test fun carCallEnd() {   // 12-28 11:34:17: Telegram answered on the phone, its call under a new key
        assertEquals(FlipPolicy.BridgeEnd.ANSWERED, FlipPolicy.bridgeEnd(ongoingSameKey = false, ongoingSameApp = true, handled = false))
        assertEquals(FlipPolicy.BridgeEnd.ANSWERED, FlipPolicy.bridgeEnd(ongoingSameKey = true, ongoingSameApp = true, handled = true))
        assertEquals(FlipPolicy.BridgeEnd.LOCAL, FlipPolicy.bridgeEnd(ongoingSameKey = false, ongoingSameApp = false, handled = true))
        assertEquals(FlipPolicy.BridgeEnd.MISSED, FlipPolicy.bridgeEnd(ongoingSameKey = false, ongoingSameApp = false, handled = false))
    }

    @Test fun testModeLease() {   // 12-24 16:14 adb lost mid-run: test mode must end by itself
        assertEquals(true, FlipPolicy.leaseLive(bootThen = 7, bootNow = 7, until = 900_000, now = 899_999))
        assertEquals(false, FlipPolicy.leaseLive(bootThen = 7, bootNow = 7, until = 900_000, now = 900_000))   // ran out
        assertEquals(false, FlipPolicy.leaseLive(bootThen = 7, bootNow = 8, until = 900_000, now = 10_000))   // restarted since
        assertEquals(false, FlipPolicy.leaseLive(bootThen = -1, bootNow = 0, until = 0, now = 10_000))   // never taken
    }

    @Test fun emergencyByAndroidsName() {   // matrix В9: the dialer shows "Číslo tísňové linky" for 112, no digits (12-24 13:07)
        val names = setOf("Číslo tísňové linky", "Emergency number")
        assertEquals(true, FlipPolicy.emergencyByName(listOf("Číslo tísňové linky"), names))
        assertEquals(true, FlipPolicy.emergencyByName(listOf("x", " emergency number "), names))
        assertEquals(false, FlipPolicy.emergencyByName(listOf("Probíhající hovor v síti Flip Calls test line"), names))
        assertEquals(false, FlipPolicy.emergencyByName(listOf("Emergency numbers of the family"), names))   // a contact's name
        assertEquals(false, FlipPolicy.emergencyByName(listOf("Číslo tísňové linky"), emptySet()))          // Android has no such string
        assertEquals(false, FlipPolicy.emergencyByName(listOf(""), setOf("")))
    }

    @Test fun carRingScreen() {   // car emulator 2026-12-28: the car's Answer works only with the app's screen on the cover
        assertEquals(true, FlipPolicy.carRingScreen(phoneApp = true, ringing = true, car = true, closed = true, innerLit = false))
        // no car, the phone open (or its inner screen lit), the closed state unknown: our card as ever
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = true, ringing = true, car = false, closed = true, innerLit = false))
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = true, ringing = true, car = true, closed = false, innerLit = false))
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = true, ringing = true, car = true, closed = null, innerLit = false))
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = true, ringing = true, car = true, closed = true, innerLit = true))
        // a messenger's call (the car does not show it as a call), the call in progress
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = false, ringing = true, car = true, closed = true, innerLit = false))
        assertEquals(false, FlipPolicy.carRingScreen(phoneApp = true, ringing = false, car = true, closed = true, innerLit = false))
    }

    @Test fun callWaitingOfThePhoneApp() {   // matrix И14, the dialer's notifications 12-24 00:17
        assertEquals(true, FlipPolicy.phoneCallWaiting(true, true, fullScreen = false, ongoing = true, channel = "phone_ongoing_call"))
        // a new call alone: incoming-call channel, full-screen intent — our card as ever
        assertEquals(false, FlipPolicy.phoneCallWaiting(true, true, fullScreen = true, ongoing = true, channel = "phone_incoming_call"))
        assertEquals(false, FlipPolicy.phoneCallWaiting(true, true, fullScreen = false, ongoing = true, channel = "phone_incoming_call"))
        // a messenger's call, or the call in progress itself: never
        assertEquals(false, FlipPolicy.phoneCallWaiting(false, true, fullScreen = false, ongoing = true, channel = "ongoing_calls"))
        assertEquals(false, FlipPolicy.phoneCallWaiting(true, false, fullScreen = false, ongoing = true, channel = "phone_ongoing_call"))
        assertEquals(false, FlipPolicy.phoneCallWaiting(true, true, fullScreen = false, ongoing = false, channel = "phone_ongoing_call"))
        assertEquals(false, FlipPolicy.phoneCallWaiting(true, true, fullScreen = false, ongoing = true, channel = null))
    }
}
