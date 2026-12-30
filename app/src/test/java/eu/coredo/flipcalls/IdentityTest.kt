package eu.coredo.flipcalls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A test imitation goes through the real app's entries; what touches the process stays with the test messenger. */
class IdentityTest {
    private val test = CallListener.TEST_PKG
    private fun appOf(posted: String, claimed: String?, on: Boolean = true) =
        Identity.appOf(posted, claimed, on, CallListener.APPS)

    @Test fun whoANotificationIsTakenFor() {
        for (real in CallListener.MESSENGERS) assertEquals(real, appOf(test, real))
        // Never a phone app: an imitated dialer would answer a real SIM call through Android's call service.
        for (phone in CallListener.PHONE) assertEquals(test, appOf(test, phone))
        assertEquals(test, appOf(test, null))
        assertEquals(test, appOf(test, "org.telegram.messenger", on = false))   // only in test mode
        assertEquals(test, appOf(test, "com.example.other"))                    // no app we follow
        assertEquals(test, appOf(test, test))
        // Only the test messenger may stand in for another.
        assertEquals("com.example.other", appOf("com.example.other", "org.telegram.messenger"))
        assertEquals("com.whatsapp", appOf("com.whatsapp", "org.thoughtcrime.securesms"))
    }

    @Test fun anImitationSharesNoStateWithTheRealApp() {
        val wa = "com.whatsapp"
        assertEquals(wa, Identity.owner(wa, wa))
        val imitation = Identity.owner(test, wa)
        assertNotEquals(wa, imitation)
        assertNotEquals(test, imitation)
        assertEquals(wa, Identity.appIn(imitation))
        assertEquals(wa, Identity.appIn(wa))
        assertTrue(Identity.isImitation(imitation))
        assertFalse(Identity.isImitation(wa))
        assertFalse(Identity.isImitation(Identity.owner(test, test)))
    }

    /** The imitated WhatsApp call in progress and a real WhatsApp call ringing next are two apps' calls. */
    @Test fun theModelGroupsByOwner() {
        val now = 1_000_000L
        fun call(owner: String, key: String, phase: CallModel.Phase, posted: Long = now) =
            CallModel.Call(CallModel.Snapshot("com.whatsapp", key, apart = owner.takeIf(Identity::isImitation), postTime = posted), phase, CallModel.Kind.NORMAL)
        val imitated = call(Identity.owner(test, "com.whatsapp"), "t", CallModel.Phase.ONGOING)
        val real = call("com.whatsapp", "r", CallModel.Phase.INCOMING)
        assertEquals(real, CallModel.waiting(listOf(imitated, real), imitated, emptySet()))
        val older = call("com.whatsapp", "o", CallModel.Phase.ONGOING, posted = now - 5)
        assertEquals(older, CallModel.pick(listOf(imitated, older), "t", lastAnswered = "com.whatsapp"))
        // A real missed-call notice does not end the imitation's ringing call.
        val ringing = CallModel.Snapshot("com.whatsapp", "t", tag = "ringing_call", apart = imitated.snapshot.owner, postTime = now)
        val missed = CallModel.Snapshot("com.whatsapp", "m", tag = "missed_call", postTime = now)
        assertFalse(CallModel.ringOver(ringing, listOf(ringing, missed), now))
        assertTrue(CallModel.ringOver(ringing, listOf(ringing, missed.copy(apart = ringing.apart)), now))
    }

    @Test fun theRealTablesHoldNoTestEntries() {
        assertFalse(test in CallListener.APPS)
        assertFalse(LockscreenCalls.isIncomingCallChannel("fake_calls"))
    }

    @Test fun keptAwakeByTheAppBoundInThePoster() {
        val telegram = KeepAwake.service("org.telegram.messenger", "org.telegram.messenger")
        assertEquals("org.telegram.messenger.AuthenticatorService", telegram!!.first)
        val imitated = KeepAwake.service("org.telegram.messenger", test)
        assertEquals("eu.coredo.flipcalls.testcaller.Awake", imitated!!.first)
        assertNotNull(KeepAwake.service(test, test))   // standing in for no app: as before
        for (app in listOf("org.thoughtcrime.securesms", "com.whatsapp", "com.viber.voip")) {
            assertNull(KeepAwake.service(app, app))
            assertNull(KeepAwake.service(app, test))
        }
    }

    @Test fun plainTestChannelIsTheTestMessengersOnly() {
        assertTrue(LockscreenCalls.isCallChannel(test, "fake_calls"))
        assertFalse(LockscreenCalls.isCallChannel("com.whatsapp", "fake_calls"))
        assertTrue(LockscreenCalls.isCallChannel(test, "calls_v4"))
    }

    @Test fun realIncomingCallChannels() {
        for (id in listOf("incoming_calls40", "incoming_calls42", "calls_v3", "calls_v4", "voip_notification_3",
            "viber_incoming_calls", "phone_incoming_call"))
            assertTrue(id, LockscreenCalls.isIncomingCallChannel(id))
        for (id in listOf("call_status", "silent_notifications_3", "Other3", "phone_ongoing_call", "missed_calls"))
            assertFalse(id, LockscreenCalls.isIncomingCallChannel(id))
    }
}
