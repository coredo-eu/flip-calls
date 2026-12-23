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
}
