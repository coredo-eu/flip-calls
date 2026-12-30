package eu.coredo.flipcalls.testcaller

import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.function.Consumer

/**
 * The Telecom half of the Signal profile with `--ez telecom true`: a self-managed call, registered for the ring and
 * answered or ended through Telecom, so that Android Auto or a headset can act on it.
 *
 * Signal [V]: Core-Telecom (`CallsManager.addCall`), ringing starts only after Telecom accepts the call, address
 * `sip:signalcall` or `tel:+E164`. On, on the owner's razr [R-own].
 *
 * No AndroidX here (the build is offline and has no core-telecom), and no ConnectionService: on Android 14+ this is the
 * platform API Core-Telecom itself stands on (TelecomManager.addCall, CallControl) — unverified in doc 2, which only
 * names the library. Below Android 14 Signal does not use Telecom either [V: minimum SDK 34].
 *
 * Telecom is not expected to ring or vibrate for a self-managed call: the app rings by itself (unverified on this phone).
 */
internal object SignalTelecom {
    private const val ACCOUNT = "signal"

    private var control: CallControl? = null
    private var current = 0          // which call the callbacks belong to: those of an earlier call are ignored
    private var endpoints: List<CallEndpoint> = emptyList()
    private var wantSpeaker = false
    private var answerAsked: Int? = null   // the video state, when Answer came before Telecom gave the control
    private var app: Context? = null

    private fun event(what: String, more: String = "") = ProfileCall.event(what, more)

    /** [added]: Telecom has the call. [failed]: it does not, and why. Exactly one of them, unless [disconnect] comes first. */
    fun add(c: Context, name: String, video: Boolean, added: () -> Unit, failed: (String) -> Unit) {
        val call = ++current
        app = c.applicationContext
        control = null; endpoints = emptyList(); wantSpeaker = false; answerAsked = null
        if (Build.VERSION.SDK_INT < 34) { failed("sdk_${Build.VERSION.SDK_INT}"); return }
        try { addCall(c.applicationContext, call, name, video, added, failed) }
        catch (e: Exception) { failed(e.javaClass.simpleName) }
    }

    @TargetApi(34)
    private fun addCall(c: Context, call: Int, name: String, video: Boolean, added: () -> Unit, failed: (String) -> Unit) {
        val tm = c.getSystemService(TelecomManager::class.java)
        val handle = PhoneAccountHandle(ComponentName(c.packageName, c.packageName), ACCOUNT)
        tm.registerPhoneAccount(PhoneAccount.builder(handle, "Test messenger (Signal)")
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED or PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS)
            .addSupportedUriScheme("sip").build())
        val attributes = CallAttributes.Builder(handle, CallAttributes.DIRECTION_INCOMING, name, Uri.parse("sip:signalcall"))
            .setCallType(callType(video)).setCallCapabilities(CallAttributes.SUPPORTS_SET_INACTIVE).build()

        val requests = object : CallControlCallback {
            // Android Auto or a headset answers: Signal accepts, screen or no screen [V].
            override fun onAnswer(videoState: Int, done: Consumer<Boolean>) {
                if (call != current) { done.accept(false); return }
                event("telecom_on_answer")
                done.accept(ProfileCall.telecomAnswer(c))
            }
            // ... or declines / hangs up.
            override fun onDisconnect(cause: DisconnectCause, done: Consumer<Boolean>) {
                done.accept(true)
                if (call != current) return
                event("telecom_on_disconnect", "cause=${cause(cause.code)}")
                forget()
                ProfileCall.telecomDisconnect(c)
            }
            override fun onSetActive(done: Consumer<Boolean>) { event("telecom_on_set_active"); done.accept(true) }
            override fun onSetInactive(done: Consumer<Boolean>) { event("telecom_on_set_inactive"); done.accept(true) }
            override fun onCallStreamingStarted(done: Consumer<Boolean>) { done.accept(false) }
        }
        val changes = object : CallEventCallback {
            override fun onCallEndpointChanged(endpoint: CallEndpoint) {
                if (call == current) event("telecom_endpoint", "type=${endpoint.endpointType}")
            }
            override fun onAvailableCallEndpointsChanged(available: List<CallEndpoint>) {
                if (call != current) return
                endpoints = available
                if (wantSpeaker) route()
            }
            override fun onMuteStateChanged(muted: Boolean) { if (call == current) event("telecom_mute", "on=$muted") }
            override fun onCallStreamingFailed(reason: Int) {}
            override fun onEvent(event: String, extras: Bundle) {}
        }

        tm.addCall(attributes, c.mainExecutor, object : OutcomeReceiver<CallControl, CallException> {
            override fun onResult(result: CallControl) {
                // Ended before Telecom took it.
                if (call != current) { end(c, result, DisconnectCause.LOCAL); return }
                control = result
                added()
                answerAsked?.let { answerAsked = null; answer(it == CallAttributes.VIDEO_CALL) }
            }
            override fun onError(error: CallException) { if (call == current) failed("code_${error.code}") }
        }, requests, changes)
    }

    @android.annotation.SuppressLint("InlinedApi")   // constants only
    private fun callType(video: Boolean) = if (video) CallAttributes.VIDEO_CALL else CallAttributes.AUDIO_CALL

    /** Answered in the app: Telecom is told. */
    fun answer(video: Boolean) {
        val c = app ?: return
        if (Build.VERSION.SDK_INT < 34) return
        val ctl = control ?: run { answerAsked = callType(video); return }
        ctl.answer(callType(video), c.mainExecutor, outcome("answer") { event("telecom_active") })
    }

    /** Signal routes a Telecom call by its endpoints, not by AudioManager (unverified). */
    fun speaker() { wantSpeaker = true; route() }

    private fun route() {
        val c = app ?: return
        if (Build.VERSION.SDK_INT < 34) return
        val ctl = control ?: return
        val to = endpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_SPEAKER } ?: return
        wantSpeaker = false
        ctl.requestCallEndpointChange(to, c.mainExecutor, outcome("speaker") {})
    }

    /** The app ended the call: Telecom is told ([code]: a DisconnectCause; LOCAL, REMOTE, REJECTED or MISSED). */
    fun disconnect(code: Int) {
        val ctl = control
        val c = app
        forget()
        if (ctl != null && c != null && Build.VERSION.SDK_INT >= 34) end(c, ctl, code)
    }

    private fun forget() { current++; control = null; answerAsked = null; wantSpeaker = false }

    @TargetApi(34)
    private fun end(c: Context, ctl: CallControl, code: Int) = ctl.disconnect(DisconnectCause(code), c.mainExecutor,
        outcome("disconnect") { event("telecom_disconnected", "cause=${cause(code)}") })

    @TargetApi(34)
    private fun outcome(op: String, done: () -> Unit) = object : OutcomeReceiver<Void, CallException> {
        override fun onResult(result: Void?) = done()
        override fun onError(error: CallException) = event("telecom_request_failed", "op=$op code=${error.code}")
    }

    private fun cause(code: Int) = when (code) {
        DisconnectCause.LOCAL -> "local"
        DisconnectCause.REMOTE -> "remote"
        DisconnectCause.REJECTED -> "rejected"
        DisconnectCause.MISSED -> "missed"
        else -> "$code"
    }
}
