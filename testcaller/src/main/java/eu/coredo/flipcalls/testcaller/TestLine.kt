package eu.coredo.flipcalls.testcaller

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

/**
 * The bench's test line: a phone account of the test messenger — a call provider, not self-managed — so that a test
 * call rings through Android's own call service and the default dialer, as a regular (SIM) call does: the dialer's own
 * ringing notification (whose importance Android lets no app lower), its pop-up, its in-call screen, Telecom's answer
 * and audio routing. No second phone, no SIM. adb (Cmd):
 *   --es do tel_register    the account; then once: adb shell telecom set-phone-account-enabled
 *                           eu.coredo.flipcalls.testcaller/.TestLine flipcheck 0
 *   --es do tel_ring        a call from a fictional number, +1 555-555-0100 (--es n 1: …0101, a second caller);
 *                           the 555-0100…0199 numbers are reserved for fiction, no real line has them
 *   --es do tel_cancel      the caller hangs up (every test-line call)
 *   --es do tel_answer      the ringing calls become active, as answered in the dialer's own window on the open phone
 *   --es do tel_earpiece    the calls' audio to the earpiece, as a call held at the ear (Telecom routes it; on the
 *                           phone physically shut Android puts it back on the speaker at once, 12-24 10:59:04)
 *   --es do tel_unregister  the account goes
 * Never rings or vibrates (EXTRA_CALL_HAS_IN_BAND_RINGTONE): only real calls do.
 * Never in the call log, so no missed-call notice either: each call asks Telecom not to log it (EXTRA_DO_NOT_LOG_CALL,
 * CallLogManager.shouldLogDisconnectedCall). Audio mode VoIP (MODE_IN_COMMUNICATION): no voice path of the modem.
 */
class TestLine : ConnectionService() {
    override fun onCreateIncomingConnection(mgr: PhoneAccountHandle?, req: ConnectionRequest?): Connection {
        @Suppress("DEPRECATION") val n = req?.extras?.getParcelable<Uri>(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS) ?: number(0)
        val c = Line()
        c.setAddress(n, TelecomManager.PRESENTATION_ALLOWED)
        c.connectionCapabilities = Connection.CAPABILITY_HOLD or Connection.CAPABILITY_SUPPORT_HOLD or Connection.CAPABILITY_MUTE
        c.setAudioModeIsVoip(true)
        c.putExtras(Bundle().apply { putBoolean(DO_NOT_LOG, true) })
        c.setRinging()
        lines += c
        Caller.log("line: ringing ${n.schemeSpecificPart}")
        return c
    }

    override fun onCreateIncomingConnectionFailed(mgr: PhoneAccountHandle?, req: ConnectionRequest?) {
        Caller.log("line: incoming call refused by Android")
    }

    class Line : Connection() {
        override fun onAnswer() { setActive(); Caller.log("line: ANSWER") }
        override fun onAnswer(videoState: Int) = onAnswer()
        override fun onReject() { Caller.log("line: DECLINE"); end(DisconnectCause.REJECTED) }
        override fun onDisconnect() { Caller.log("line: HANGUP"); end(DisconnectCause.LOCAL) }
        override fun onAbort() = end(DisconnectCause.CANCELED)
        override fun onHold() { setOnHold(); Caller.log("line: HOLD") }
        override fun onUnhold() { setActive(); Caller.log("line: UNHOLD") }
        override fun onSilence() { Caller.log("line: ring silenced") }
        fun end(code: Int) { setDisconnected(DisconnectCause(code)); destroy(); lines -= this }
    }

    companion object {
        private const val ID = "flipcheck"
        private const val DO_NOT_LOG = "android.telecom.extra.DO_NOT_LOG_CALL"   // TelecomManager, @hide
        private const val IN_BAND_RINGTONE = "android.telecom.extra.CALL_HAS_IN_BAND_RINGTONE"   // TelecomManager, @SystemApi
        private val lines = mutableListOf<Line>()
        private fun tm(c: Context) = c.getSystemService(TelecomManager::class.java)
        private fun handle(c: Context) = PhoneAccountHandle(ComponentName(c, TestLine::class.java), ID)
        private fun number(n: Int) = Uri.fromParts("tel", "+1555555010$n", null)

        fun register(c: Context) {
            tm(c).registerPhoneAccount(PhoneAccount.builder(handle(c), "Flip Calls test line")
                .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER).addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
                .setShortDescription("Flip Calls bench, fictional numbers only").build())
            Caller.log("line: registered")   // (whether it is enabled: getPhoneAccount needs READ_PHONE_NUMBERS — dumpsys telecom)
            lease(c)
        }

        /**
         * The line goes away by itself [LEASE_MS] after the bench's last command: a call provider, it could make the dialer
         * ask which account to call from. The bench takes it away at its end, but not when adb is lost in the middle of a
         * run (12-24 16:14: the phone left the Wi-Fi, the line stayed registered till 21:36). Renewed by every command.
         */
        fun lease(c: Context) {
            val am = c.getSystemService(android.app.AlarmManager::class.java) ?: return
            am.set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + LEASE_MS, expiry(c))
        }
        private fun expiry(c: Context) = android.app.PendingIntent.getBroadcast(c, 7, Intent(c, LineLease::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        private const val LEASE_MS = 15 * 60_000L

        /** A call on the line from +1 555-555-010[n], or — only for the emergency rule's scenario — from the number [from]
         *  (112: an incoming call shown with an emergency number; nothing is dialled, the call exists only here). */
        fun ring(c: Context, n: Int, from: String? = null) = try {
            val uri = if (from == "112") Uri.fromParts("tel", from, null) else number(n)
            // "The call rings by itself" (in-band ringtone): Telecom then neither rings nor vibrates for it (Ringer.startRinging
            // ends early on hasExternalRinger). Only real calls vibrate — the owner, 12-24; every test-line call had
            // vibrated (dumpsys vibrator_manager: usage RINGTONE, com.android.server.telecom).
            tm(c).addNewIncomingCall(handle(c), Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, uri)
                putBoolean(IN_BAND_RINGTONE, true)
            })
        } catch (e: Exception) { Caller.log("line: ring failed ${e.javaClass.simpleName}") }

        fun answer() { lines.filter { it.state == Connection.STATE_RINGING }.forEach { it.setActive(); Caller.log("line: answered in the dialer") } }

        fun cancel() { lines.toList().forEach { Caller.log("line: caller hung up"); it.end(DisconnectCause.REMOTE) } }

        @Suppress("DEPRECATION")   // requestCallEndpointChange needs the endpoint object; the route is enough here
        fun earpiece() { lines.forEach { it.setAudioRoute(android.telecom.CallAudioState.ROUTE_EARPIECE) }; Caller.log("line: to the earpiece") }

        fun unregister(c: Context) {
            cancel(); tm(c).unregisterPhoneAccount(handle(c)); Caller.log("line: unregistered")
            c.getSystemService(android.app.AlarmManager::class.java)?.cancel(expiry(c))
        }
    }
}

/** The test line's lease ran out (see [TestLine.lease]): the line goes, and so does the bench's hold on the cover. */
class LineLease : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Caller.log("line: lease over, no command for 15 min")
        TestLine.unregister(c); Lit.set(c, false)
    }
}
