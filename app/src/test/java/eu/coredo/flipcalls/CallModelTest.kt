package eu.coredo.flipcalls

import eu.coredo.flipcalls.CallModel.Action
import eu.coredo.flipcalls.CallModel.Kind
import eu.coredo.flipcalls.CallModel.Phase
import eu.coredo.flipcalls.CallModel.STYLE
import eu.coredo.flipcalls.CallModel.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Shapes seen on the razr (2026-12-16) and the variants the logic must survive. */
class CallModelTest {
    private val now = 1_000_000_000L
    private fun classify(s: Snapshot, vararg others: Snapshot) = CallModel.classify(s, listOf(s) + others, now)

    // ---- Telegram / Signal: CallStyle --------------------------------------------------------------------------

    private val telegramRinging = Snapshot("org.telegram.messenger", "tg1", category = "call", fullScreen = true,
        callStyleType = 1, hasAnswerIntent = true, hasDeclineIntent = true,
        actions = listOf(Action("Odmítnout", false), Action("Přijmout", true)), title = "Jana Novakova",
        personName = "Jana Novakova", postTime = now - 3_000)

    @Test fun callStyleRinging() {
        val c = classify(telegramRinging)!!
        assertEquals(Phase.INCOMING, c.phase); assertEquals(Kind.NORMAL, c.kind)
        assertEquals(STYLE, c.answer); assertEquals(STYLE, c.decline)
    }

    @Test fun callStyleRingingIsNeverStale() {   // CallStyle tells its own state; no time limit
        assertEquals(Phase.INCOMING, classify(telegramRinging.copy(postTime = now - 10 * 60_000))!!.phase)
    }

    @Test fun callStyleOngoing() {
        val c = classify(telegramRinging.copy(callStyleType = 2, hasAnswerIntent = false, hasDeclineIntent = false,
            hasHangUpIntent = true))!!
        assertEquals(Phase.ONGOING, c.phase); assertEquals(STYLE, c.hangUp)
    }

    @Test fun callStyleUnknownTypeFallsBackToIntents() {
        assertEquals(Phase.INCOMING, classify(telegramRinging.copy(callStyleType = 0))!!.phase)
        assertNull(classify(telegramRinging.copy(callStyleType = 0, hasAnswerIntent = false, hasDeclineIntent = false)))
    }

    // ---- WhatsApp: plain notifications --------------------------------------------------------------------------

    private val waRinging = Snapshot("com.whatsapp", "wa1", tag = "ABC123ringing_callXYZ", channel = "voip_notification",
        category = "call", ongoing = true, actions = listOf(Action("Odmítnout", false), Action("Přijmout", true)),
        title = "Jana Novakova", text = "Příchozí hlasový hovor", postTime = now - 2_000)

    @Test fun whatsAppPrimaryAccountCzech() {
        val c = classify(waRinging)!!
        assertEquals(Phase.INCOMING, c.phase); assertEquals(Kind.NORMAL, c.kind)
        assertEquals(1, c.answer); assertEquals(0, c.decline)
        assertEquals("Jana Novakova", CallModel.callerName(waRinging, c.kind))
    }

    @Test fun whatsAppPrimaryAccountUnknownLanguageUsesOrder() {
        val c = classify(waRinging.copy(actions = listOf(Action("Ablehnen?", false), Action("Annehmen", true))))!!
        assertEquals(Kind.NORMAL, c.kind); assertEquals(1, c.answer); assertEquals(0, c.decline)
        val unknown = classify(waRinging.copy(actions = listOf(Action("Xyz", false), Action("Qwe", true))))!!
        assertEquals(Kind.NORMAL, unknown.kind); assertEquals(1, unknown.answer); assertEquals(0, unknown.decline)
    }

    @Test fun neverAnswerWithADeclineButton() {
        // Answer first, Decline second (reversed order): labels win over the convention.
        val c = classify(waRinging.copy(actions = listOf(Action("Answer", true), Action("Decline", false))))!!
        assertEquals(0, c.answer); assertEquals(1, c.decline)
        // Only the second label known and it means decline: the first is not blindly "decline" too.
        val d = classify(waRinging.copy(actions = listOf(Action("Qwe", true), Action("Decline", false))))!!
        assertNull(d.answer); assertEquals(1, d.decline)
    }

    private val waOtherAccount = Snapshot("com.whatsapp", "wa2", tag = "00C79DA1ringing_callc5615f55", channel = "critical_app_alerts@1",
        category = "call", ongoing = true, actions = listOf(Action("Ignorovat", false), Action("Přepnout účet", true)),
        title = "[+420 555 010 020]", text = "Hlasový hovor od uživatele Jana Novakova", postTime = now - 2_000)

    @Test fun whatsAppSecondAccount() {
        val c = classify(waOtherAccount)!!
        assertEquals(Phase.INCOMING, c.phase); assertEquals(Kind.OTHER_ACCOUNT, c.kind)
        assertNull(c.answer); assertEquals(0, c.decline); assertEquals(1, c.switchAccount)
        assertEquals("Jana Novakova", CallModel.callerName(waOtherAccount, c.kind))
        assertEquals("+420 555 010 020", CallModel.accountOf(waOtherAccount))
    }

    @Test fun secondAccountInOtherLanguagesAndWithoutBrackets() {
        val en = waOtherAccount.copy(actions = listOf(Action("Ignore", false), Action("Switch account", true)),
            text = "Voice call from Jane Doe")
        assertEquals(Kind.OTHER_ACCOUNT, classify(en)!!.kind)
        assertEquals("Jane Doe", CallModel.callerName(en, Kind.OTHER_ACCOUNT))
        val ru = waOtherAccount.copy(actions = listOf(Action("Игнорировать", false), Action("Сменить аккаунт", true)),
            text = "Голосовой звонок от Иван Петров")
        val r = classify(ru)!!
        assertEquals(Kind.OTHER_ACCOUNT, r.kind); assertEquals(0, r.decline); assertEquals(1, r.switchAccount)
        assertEquals("Иван Петров", CallModel.callerName(ru, Kind.OTHER_ACCOUNT))
        // Account marker only in the channel, unknown labels: the button that opens a screen is "switch".
        val noBrackets = waOtherAccount.copy(title = "WhatsApp", channel = "inactive_accounts",
            actions = listOf(Action("Xyz", false), Action("Qwe", true)))
        val n = classify(noBrackets)!!
        assertEquals(Kind.OTHER_ACCOUNT, n.kind); assertEquals(1, n.switchAccount); assertEquals(0, n.decline)
    }

    @Test fun nameWithParticlesWithoutContact() {
        assertEquals("Maria de la Cruz", CallModel.callerName(
            waOtherAccount.copy(text = "Hlasový hovor od uživatele Maria de la Cruz"), Kind.OTHER_ACCOUNT))
        assertEquals("Jan van Dijk", CallModel.callerName(
            waOtherAccount.copy(text = "Voice call from Jan van Dijk"), Kind.OTHER_ACCOUNT))
    }

    @Test fun nameFromContactsWinsOverWordGuess() {
        val s = waOtherAccount.copy(text = "Hlasový hovor od uživatele Maria de la Cruz")
        assertEquals("Maria de la Cruz", CallModel.callerName(s, Kind.OTHER_ACCOUNT) { it == "Maria de la Cruz" })
    }

    @Test fun singleAccountLaterStillNormal() {
        // Same app, one account again: no brackets, real answer button → normal call.
        assertEquals(Kind.NORMAL, classify(waRinging)!!.kind)
    }

    @Test fun leftoverRingingNotificationIsNotACall() {
        assertNull(classify(waOtherAccount.copy(postTime = now - 5 * 60_000)))
        val missed = Snapshot("com.whatsapp", "wa3", tag = "missed_callsc5615f55", category = null, postTime = now - 1_000)
        assertNull(classify(waOtherAccount, missed))
        // A missed-call notice of another app does not end it.
        assertEquals(Phase.INCOMING, classify(waOtherAccount, missed.copy(pkg = "com.whatsapp.w4b"))!!.phase)
        // The missed-call notice itself is not a call.
        assertNull(classify(missed.copy(category = "call", ongoing = true)))
    }

    @Test fun whatsAppOngoing() {
        val c = classify(waRinging.copy(tag = "ABCongoing_callXYZ", actions = listOf(Action("Zavěsit", false))))!!
        assertEquals(Phase.ONGOING, c.phase); assertEquals(0, c.hangUp)
    }

    @Test fun notACall() {
        assertNull(classify(Snapshot("com.whatsapp", "m1", category = "msg", actions = listOf(Action("Odpovědět", false)))))
        // A plain ongoing notification (backup, location sharing) without call hints is ignored.
        assertNull(classify(Snapshot("org.telegram.messenger", "m2", ongoing = true, actions = listOf(Action("Stop", false)))))
    }

    // ---- choosing among several calls -------------------------------------------------------------------------

    @Test fun pickKeepsTheCurrentCallAndPrefersOngoing() {
        val a = classify(telegramRinging.copy(key = "a", postTime = now - 5_000))!!
        val b = classify(waRinging.copy(key = "b", postTime = now - 1_000))!!
        assertEquals("b", CallModel.pick(listOf(a, b), null)!!.key)        // newest ringing
        assertEquals("a", CallModel.pick(listOf(a, b), "a")!!.key)         // stays on the shown one
        val o = classify(telegramRinging.copy(key = "o", callStyleType = 2, hasHangUpIntent = true))!!
        assertEquals("o", CallModel.pick(listOf(a, b, o), null)!!.key)     // a call in progress wins
        assertEquals("o", CallModel.pick(listOf(a, o), "a")!!.key)         // even over the ringing one shown (Telegram after answering)
        assertEquals("b", CallModel.pick(listOf(a, b), "a", setOf("a"))!!.key)  // a call we already handled yields to a new one
        assertEquals("a", CallModel.pick(listOf(a), "a", setOf("a"))!!.key)     // but is still followed while alone
        // Being answered / declined right now: followed until that is done, whoever else rings (2026-12-18).
        assertEquals("a", CallModel.pick(listOf(a, b), "a", setOf("a"), acting = "a")!!.key)
        assertEquals("o", CallModel.pick(listOf(a, b, o), "a", setOf("a"), acting = "a")!!.key)   // answered: the call in progress
        // Two in progress, the second answered from the card: the user is on that one (review 2026-12-23).
        val w = classify(telegramRinging.copy(pkg = "com.whatsapp", key = "w", callStyleType = 2, hasHangUpIntent = true))!!
        assertEquals("o", CallModel.pick(listOf(o, w), "o")!!.key)
        assertEquals("w", CallModel.pick(listOf(o, w), "o", lastAnswered = "com.whatsapp")!!.key)
        assertEquals("o", CallModel.pick(listOf(o, w), "o", lastAnswered = "org.thoughtcrime.securesms")!!.key)
    }

    @Test fun aCallWaitingInAnotherApp() {
        val ring = classify(telegramRinging.copy(key = "t"))!!
        val talk = classify(telegramRinging.copy(pkg = "com.whatsapp", key = "w", callStyleType = 2, hasHangUpIntent = true))!!
        assertEquals("t", CallModel.waiting(listOf(ring, talk), talk, emptySet())!!.key)
        assertNull(CallModel.waiting(listOf(ring, talk), talk, setOf("t")))     // already declined
        assertNull(CallModel.waiting(listOf(ring), ring, emptySet()))           // nothing in progress: the ordinary card
        val same = classify(telegramRinging.copy(key = "t2", callStyleType = 2, hasHangUpIntent = true))!!
        assertNull(CallModel.waiting(listOf(ring, same), same, emptySet()))     // same app: may be the answered call's leftover
    }

    @Test fun oneCallerOrAnother() {   // В8: a call posted anew says the same caller
        val named = telegramRinging.copy(personName = "Jana Nováková")
        assertEquals("jana nováková", CallModel.caller(named, Kind.NORMAL))
        assertNull(CallModel.caller(telegramRinging.copy(personName = null, title = null, text = null), Kind.NORMAL))
        assertEquals(true, CallModel.sameCaller("jana", "jana"))
        assertEquals(false, CallModel.sameCaller("jana", "petr"))
        assertEquals(true, CallModel.sameCaller(null, "petr"))
        assertEquals(true, CallModel.sameCaller("jana", null))
    }

    @Test fun videoCalls() {
        assertEquals(true, CallModel.isVideo(telegramRinging.copy(video = true)))
        for (t in listOf("Incoming video call", "Appel vidéo entrant", "Rozmowa wideo", "Видеозвонок", "Відеодзвінок", "Videollamada"))
            assertEquals(t, true, CallModel.isVideo(telegramRinging.copy(text = t)))
        assertEquals(false, CallModel.isVideo(waRinging))
    }

    @Test fun labels() {
        assertEquals(true, CallModel.isAnswer("PŘIJMOUT"))
        assertEquals(false, CallModel.isAnswer("Odmítnout"))
        assertEquals(true, CallModel.isHangUp("End call"))
        assertEquals(false, CallModel.isHangUp("Endless"))
        assertEquals(true, CallModel.isAccountTitle("[Work]"))
        assertEquals(false, CallModel.isAccountTitle("Jana [Work]"))
    }
}
