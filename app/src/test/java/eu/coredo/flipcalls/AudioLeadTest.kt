package eu.coredo.flipcalls

import eu.coredo.flipcalls.Decide.Lead
import org.junit.Assert.assertEquals
import org.junit.Test

/** The call audio while Flip Calls holds it (matrix Г2, О21). */
class AudioLeadTest {

    /** A held speaker on the closed flip, the messenger's VoIP call on, one thing changed at a time. */
    private fun lead(onHeld: Boolean = false, speaker: Boolean = true, closed: Boolean = true, speakerOk: Boolean = true,
                     voip: Boolean = true, elsewhere: Boolean = false, taken: Boolean = true, since: Long = 60_000L,
                     asked: Long = 60_000L, recent: Int = 0, unheard: Long = 0L) =
        Decide.lead(Decide.Held(onHeld, speaker, closed, speakerOk, voip, elsewhere, taken, since, asked, recent, unheard))

    @Test fun takenBackWhenTheSoundFallsToTheEarpiece() {
        assertEquals(Lead.RETAKE, lead())
        // Also before the speaker was ever heard: the messenger led before Android had switched.
        assertEquals(Lead.RETAKE, lead(taken = false, since = 100))
        assertEquals(Lead.KEEP, lead(onHeld = true))
    }

    @Test fun aRealPlaceChosenByTheMessengerStands() {
        assertEquals(Lead.LET_GO, lead(elsewhere = true))
        // Not yet heard on our device and only just asked for: it may be the place from before.
        assertEquals(Lead.KEEP, lead(elsewhere = true, taken = false, since = 0))
        assertEquals(Lead.KEEP, lead(elsewhere = true, taken = false, since = Decide.SWITCH_MS))
        assertEquals(Lead.LET_GO, lead(elsewhere = true, taken = false, since = Decide.SWITCH_MS + 1))
        assertEquals(Lead.LET_GO, lead(elsewhere = true, taken = true, since = 0))
    }

    @Test fun neverOnTheOpenPhone() {
        assertEquals(Lead.LET_GO, lead(closed = false, speakerOk = false))
        assertEquals(Lead.LET_GO, lead(onHeld = true, speakerOk = false))
        // Bluetooth or the car stays held on the open flip, but is not fought for there.
        assertEquals(Lead.KEEP, lead(onHeld = true, speaker = false, closed = false, speakerOk = false))
        assertEquals(Lead.LET_GO, lead(speaker = false, closed = false, speakerOk = false))
        assertEquals(Lead.RETAKE, lead(speaker = false, speakerOk = false))
    }

    @Test fun aRingOrAPhoneCallIsNotTakenOver() {
        assertEquals(Lead.KEEP, lead(voip = false))
        assertEquals(Lead.KEEP, lead(voip = false, elsewhere = true))
    }

    @Test fun notTwoRequestsOfOursAtOnce() {
        assertEquals(Lead.KEEP, lead(asked = Decide.RETAKE_GAP_MS - 1))
        assertEquals(Lead.RETAKE, lead(asked = Decide.RETAKE_GAP_MS))
        // Looked at again after it: by then the last request has arrived.
        assertEquals(true, Decide.RETAKE_CHECK_MS > Decide.RETAKE_GAP_MS)
    }

    @Test fun givesUpInsteadOfFightingForEver() {
        assertEquals(Lead.RETAKE, lead(recent = Decide.RETAKE_MAX - 1))
        assertEquals(Lead.GIVE_UP, lead(recent = Decide.RETAKE_MAX))
        assertEquals(Lead.RETAKE, lead(recent = 1, unheard = Decide.UNHEARD_MS))
        assertEquals(Lead.GIVE_UP, lead(recent = 1, unheard = Decide.UNHEARD_MS + 1))
    }

    /**
     * Android 17's choice of the call audio device, as far as it matters here (android-17.0.0_r1): the leader is a
     * privileged app in the mode stack, else the last one to set the mode whose call audio plays
     * (AudioService.getAudioModeOwnerHandler, SetModeDeathHandler.setMode / isActive); the device is the leader's own
     * choice, the earpiece if it made none (RouteSelectionStack.topClient).
     */
    private class Android {
        private val order = ArrayList<String>()   // apps in MODE_IN_COMMUNICATION with call audio, last set last
        val choice = HashMap<String, String>()
        var telecom: String? = null               // the device of a Telecom call: privileged, leads whatever others do
        fun setMode(app: String) { order.remove(app); order.add(app) }
        fun leave(app: String) { order.remove(app); choice.remove(app) }
        fun device(): String = telecom ?: order.lastOrNull()?.let { choice[it] ?: EAR } ?: EAR
    }

    /** Flip Calls holding the speaker, judging at every change, as CallListener and CallAudio do. */
    private class Holder(val android: Android) {
        // The order of the fields matters: [take] in init reads [now].
        var held = true
        var retakes = 0
        private var now = 0L
        private val at = ArrayList<Long>()
        private var taken = false
        private var unheardSince: Long? = null
        private var askedAt = 0L
        init { take() }
        private fun take() { askedAt = now; android.setMode(US); android.choice[US] = SPEAKER }
        fun change(after: Long = 100) {
            now += after
            if (!held) return
            val on = android.device() == SPEAKER
            if (on) { taken = true; unheardSince = null }
            at.removeAll { now - it >= Decide.RETAKE_WINDOW_MS }
            when (Decide.lead(Decide.Held(on, true, true, true, true, android.device() == BT, taken, now,
                    now - askedAt, at.size, unheardSince?.let { now - it } ?: 0L))) {
                Lead.KEEP -> {}
                Lead.RETAKE -> { retakes++; at += now; if (unheardSince == null) unheardSince = now; take(); if (android.device() == SPEAKER) change(0) }
                Lead.LET_GO, Lead.GIVE_UP -> { held = false; android.leave(US) }
            }
        }
    }

    @Test fun theMessengerSettingItsModeAtConnectAndAgainLater() {
        val a = Android(); val f = Holder(a); f.change()
        assertEquals(SPEAKER, a.device())
        // Connected: the messenger leads, and asks for no device of its own — the earpiece.
        a.setMode(MSG); assertEquals(EAR, a.device()); f.change(Decide.RETAKE_CHECK_MS)
        assertEquals(SPEAKER, a.device())
        // Reconnects through a long call: every time.
        repeat(20) { a.setMode(MSG); a.choice[MSG] = EAR; f.change(30_000); assertEquals(SPEAKER, a.device()) }
        assertEquals(true, f.held)
    }

    @Test fun bluetoothChosenByTheMessengerIsLeftAlone() {
        val a = Android(); val f = Holder(a); f.change()
        a.setMode(MSG); a.choice[MSG] = BT; f.change()
        assertEquals(false, f.held)
        assertEquals(BT, a.device())
    }

    @Test fun aMessengerThatAnswersEveryRetakeIsGivenUpOn() {
        val a = Android(); val f = Holder(a); f.change()
        repeat(100) { a.setMode(MSG); f.change(Decide.RETAKE_CHECK_MS) }
        assertEquals(false, f.held)
        assertEquals(Decide.RETAKE_MAX, f.retakes)
    }

    @Test fun aTelecomCallIsNotFoughtForEver() {
        val a = Android().apply { telecom = EAR }
        val f = Holder(a)
        repeat(10) { f.change(2_000) }
        assertEquals(false, f.held)
    }

    private companion object {
        const val US = "flipcalls"; const val MSG = "messenger"
        const val EAR = "earpiece"; const val SPEAKER = "speaker"; const val BT = "bluetooth"
    }
}
