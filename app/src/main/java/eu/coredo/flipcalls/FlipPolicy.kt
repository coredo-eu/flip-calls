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
}
