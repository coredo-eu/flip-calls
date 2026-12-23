package eu.coredo.flipcalls

import android.content.ComponentName
import android.content.Context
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
 * A ringing messenger call shown to the car and to Bluetooth headsets, which know only the calls of Android's call
 * service (Telecom). WhatsApp and Telegram never tell Telecom about their calls (no phone account of theirs on the
 * owner's phone, `dumpsys telecom` 2026-12-22; Telegram's code turns it off: VoIPService
 * isDeviceCompatibleWithConnectionServiceAPI → false). So in the car (2026-12-22 17:19, a Telegram call, the car's
 * Bluetooth connected) the call rang only on the phone's own speaker and the car showed nothing.
 *
 * While such a call rings and a car or a Bluetooth headset is connected, Flip Calls adds it to Telecom as a call of its
 * own ("self-managed"). The phone's Bluetooth service passes those on to the car or headset (its BluetoothInCallService
 * declares android.telecom.INCLUDE_SELF_MANAGED_CALLS, read from the phone's Bluetooth app 2026-12-22), so they show who
 * is calling, ring, and offer Answer / Decline:
 *  - Answer → the messenger's Answer is pressed, exactly as from our cover card; our call ends "answered elsewhere";
 *  - Decline → the messenger's Decline;
 *  - the messenger's call stops ringing (answered, declined, given up, missed) → ours ends with it.
 * Ours never becomes a call in progress: the conversation is the messenger's own, which moves its sound to the car's or
 * the headset's Bluetooth by itself (Telegram and Signal do; WhatsApp not yet seen).
 *
 * Not for apps that tell Telecom about their calls themselves (Signal, the phone app): the car would get the call twice.
 * Not for Viber yet: whether it does is not known (not on the owner's phone).
 * What Telecom does while ours rings (emulator, Android 16 image, 2026-12-22 20:54, `dumpsys telecom` / `dumpsys audio`):
 * no ringtone and no vibration of its own (no START_RINGER / vibrator event); it takes transient audio focus for the
 * ringtone and sets MODE_RINGTONE (music pauses, as for any phone call), routes ringing audio (speaker there; with a
 * car or headset presumably to it) and lets all of it go (MODE_NORMAL, UNFOCUSED) the moment ours ends — before the
 * messenger's answered call takes the audio. The messenger's own ringtone is not stopped by it unless the messenger
 * itself stops on a transient focus loss: still to be seen in the car with WhatsApp and Telegram.
 * Such calls are not written to the phone's call log (no EXTRA_LOG_SELF_MANAGED_CALLS).
 */
object Bridge {
    /** Apps whose calls Telecom never hears of. */
    val APPS = setOf("com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.telegram.messenger.web",
        CallListener.TEST_PKG)

    private const val ACCOUNT = "messengers"
    const val EXTRA_KEY = "eu.coredo.flipcalls.key"
    const val EXTRA_PKG = "eu.coredo.flipcalls.pkg"
    const val EXTRA_NAME = "eu.coredo.flipcalls.name"
    const val EXTRA_TOKEN = "eu.coredo.flipcalls.token"

    /** The call that is (being) added to Telecom: its notification key; null if none. */
    @Volatile var wanted: String? = null
        private set
    /** Its app. */
    @Volatile var pkg: String? = null
        private set
    @Volatile var live: BridgeConnection? = null
    private var shown: String? = null
    /** The one request Telecom may still turn into our call: an older one (a blink, a quick repost) gets a failed one. */
    @Volatile var token: String? = null
    private var releasedAt = 0L
    private const val RELEASE_MAX_MS = 700L

    /** Ours just left Telecom: its call audio focus may not be let go yet. */
    fun settling() = android.os.SystemClock.elapsedRealtime() - releasedAt < RELEASE_MAX_MS

    /**
     * [then] once Telecom has let go of the ringing state it held for ours (it leaves MODE_RINGTONE, and gives up the
     * call audio focus with it; ~10 ms on the emulator), at most [RELEASE_MAX_MS] after ours ended.
     */
    fun whenReleased(c: Context, then: () -> Unit) {
        val am = c.getSystemService(android.media.AudioManager::class.java)
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        fun check() {
            if (!settling() || am == null || am.mode != android.media.AudioManager.MODE_RINGTONE) then()
            else h.postDelayed({ check() }, 30)
        }
        h.postDelayed({ check() }, 30)
    }

    private fun handle(c: Context) = PhoneAccountHandle(ComponentName(c, BridgeService::class.java), ACCOUNT)

    private fun telecom(c: Context) = c.getSystemService(TelecomManager::class.java)

    /**
     * From now on the call with [key] rings in the car / headset (null: none). [name] is what they show; [app] the
     * messenger's name, added to it so it is clear which app is calling.
     */
    fun ring(c: Context, key: String?, pkg: String?, name: String?, app: String?) {
        val text = if (app.isNullOrBlank() || name.isNullOrBlank()) name ?: app ?: "" else "$name ($app)"
        if (key == wanted) {
            // The same call: an app may post the number first and the name a moment later.
            if (text != shown) live?.let { shown = text; it.setCallerDisplayName(text, TelecomManager.PRESENTATION_ALLOWED)
                it.setAddress(Uri.fromParts(PhoneAccount.SCHEME_SIP, text, null), TelecomManager.PRESENTATION_ALLOWED) }
            return
        }
        end(c, DisconnectCause.MISSED)
        wanted = key; this.pkg = pkg; shown = text
        if (key == null || pkg == null) return
        val t = java.util.UUID.randomUUID().toString().also { token = it }
        try {
            val tm = telecom(c) ?: return
            val h = handle(c)
            tm.registerPhoneAccount(PhoneAccount.builder(h, c.getString(R.string.app_name))
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_SIP, PhoneAccount.SCHEME_TEL))
                .build())
            // Refused or failed: said once, not tried again for this call ([wanted] stays until it stops ringing).
            if (!tm.isIncomingCallPermitted(h)) { EventLog.add(c, R.string.log_bridge_refused, CallListener.appRef(pkg)); return }
            tm.addNewIncomingCall(h, Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts(PhoneAccount.SCHEME_SIP, text, null))
                putString(EXTRA_KEY, key); putString(EXTRA_PKG, pkg); putString(EXTRA_NAME, text); putString(EXTRA_TOKEN, t)
            })
        } catch (e: Exception) {
            EventLog.add(c, R.string.log_bridge_failed, CallListener.appRef(pkg), e.javaClass.simpleName)
        }
    }

    /** Our call in Telecom ends, for [cause]; the call stays [wanted] no more. */
    fun end(c: Context, cause: Int) {
        wanted = null; pkg = null; shown = null; token = null
        live?.let { releasedAt = android.os.SystemClock.elapsedRealtime(); it.gone(cause) }
        live = null
    }
}

/** Telecom's side of [Bridge]: makes the call Telecom asked for, if it is still the one wanted. */
class BridgeService : ConnectionService() {
    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection {
        val x = request?.extras
        val key = x?.getString(Bridge.EXTRA_KEY)
        val pkg = x?.getString(Bridge.EXTRA_PKG)
        // Stopped ringing while Telecom was busy making it, or an older request for it: nothing to show.
        if (key == null || pkg == null || key != Bridge.wanted || x.getString(Bridge.EXTRA_TOKEN) != Bridge.token || Bridge.live != null)
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.MISSED))
        Bridge.token = null   // made: a second request with it gets nothing
        val c = BridgeConnection(applicationContext, key, pkg).apply {
            connectionProperties = Connection.PROPERTY_SELF_MANAGED
            setAddress(request.address, TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(x.getString(Bridge.EXTRA_NAME), TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
        }
        Bridge.live = c
        EventLog.add(this, R.string.log_bridge_ringing, CallListener.appRef(pkg))
        return c
    }

    override fun onCreateIncomingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) {
        val pkg = request?.extras?.getString(Bridge.EXTRA_PKG) ?: return
        if (request.extras?.getString(Bridge.EXTRA_TOKEN) == Bridge.token && Bridge.token != null)
            EventLog.add(this, R.string.log_bridge_refused, CallListener.appRef(pkg))
    }
}

/** The messenger's ringing call as Telecom (and through it the car or headset) sees it. */
class BridgeConnection(private val ctx: Context, private val key: String, private val pkg: String) : Connection() {
    @Volatile var live = true

    override fun onAnswer() = act(true)
    override fun onAnswer(videoState: Int) = act(true)
    override fun onReject() = act(false)
    override fun onReject(rejectReason: Int) = act(false)
    override fun onReject(replyMessage: String?) = act(false)

    /** Ended from Telecom's side without Answer / Decline (another call took over): only ours goes. */
    override fun onDisconnect() = gone(DisconnectCause.LOCAL)
    override fun onAbort() = gone(DisconnectCause.CANCELED)

    // The messenger shows its own screen and notification; ours is the cover card. Nothing more to show here.
    override fun onShowIncomingCallUi() {}

    private fun act(answer: Boolean) {
        if (!live) return
        EventLog.add(ctx, if (answer) R.string.log_bridge_answer else R.string.log_bridge_decline, CallListener.appRef(pkg))
        // As our card's buttons: ours leaves Telecom first, and Answer is pressed once Telecom has let the call audio
        // focus go (CallListener.answer), so the messenger gets it.
        CallListener.instance?.fromCard(key, answer)
        gone(if (answer) DisconnectCause.ANSWERED_ELSEWHERE else DisconnectCause.REJECTED)   // if that call was gone
    }

    fun gone(cause: Int) {
        if (!live) return
        live = false
        setDisconnected(DisconnectCause(cause))
        destroy()
        if (Bridge.live === this) Bridge.live = null
        EventLog.add(ctx, R.string.log_bridge_ended, CallListener.appRef(pkg))
    }
}
