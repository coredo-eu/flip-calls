package eu.coredo.flipcalls

import android.content.Context
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.InCallService
import android.telecom.TelecomManager
import android.util.Log
import eu.coredo.flipcalls.Decide.At

/**
 * The way to the speaker for a messenger's call that Android's call service runs itself (self-managed: Signal on
 * androidx Core-Telecom). Telecom is the privileged leader of such a call's audio, so the app's own hold ([CallAudio])
 * is ignored (measured 12-29 20:4x: Signal's imitation on Core-Telecom stayed on the earpiece, 9 samples of 9).
 * Telecom takes a route from any InCallService it has bound.
 *
 * This one has no UI and **never answers, holds, ends or otherwise acts on a call**: it follows the state of the
 * messengers' self-managed calls, tells [CallListener] when one stops ringing (its card goes at once) and asks for a
 * route when [CallListener] says so (by [Decide.telecomAsk]). Of every other call (SIM, other apps) it keeps a count and nothing else: no reference, no log.
 *
 * What it relies on (read in AOSP android17-release source; not yet seen on a device):
 *  - InCallController.getInCallServiceType: a service with no UI is type NON_UI if its app holds the
 *    MANAGE_ONGOING_CALLS app-op (protection "signature|appop");
 *  - InCallController.bindToServices: NON_UI services are bound for self-managed calls too, if they declare
 *    android.telecom.INCLUDE_SELF_MANAGED_CALLS;
 *  - InCallAdapter.setAudioRoute / requestCallEndpointChange check no caller type and go to CallAudioManager
 *    (USER_SWITCH_SPEAKER), and Telecom's route is the one AudioService applies for its calls;
 *  - a transactional call is shown to InCallServices unless its app set
 *    EXTRA_ADD_SELF_MANAGED_CALLS_TO_INCALLSERVICE to false; androidx core-telecom does not.
 * developer.android.com/reference/android/telecom/InCallService, "Access to InCallService for Wearable Devices": a
 * non-UI InCallService needs MANAGE_ONGOING_CALLS. A new grant applies from the next time Telecom binds its services.
 *
 * Telecom binds it while there are calls; everything here runs on the main thread.
 */
class SpeakerInCallService : InCallService() {

    private val mine = LinkedHashMap<Call, String>()   // the calls followed → their app's package
    private val ringing = HashSet<Call>()              // those of [mine] that ring
    /** Calls in Telecom that are none of ours to follow: their number only. */
    var others = 0
        private set
    private var endpoints: List<CallEndpoint> = emptyList()   // API 34+: what Telecom last offered

    private val changes = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = safe { ring(call, state); changed() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        mine.keys.forEach { it.unregisterCallback(changes) }
        mine.clear(); ringing.clear(); others = 0; endpoints = emptyList()
        if (instance === this) instance = null
        changed()
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) = safe {
        val d = call.details
        val pkg = d.accountHandle?.componentName?.packageName
        val watched = CallListener.MESSENGERS + if (Prefs.test(this)) setOf(CallListener.TEST_PKG) else emptySet()
        if (pkg != null && Decide.telecomTakes(d.hasProperty(Call.Details.PROPERTY_SELF_MANAGED), pkg, watched)) {
            mine[call] = pkg
            call.registerCallback(changes)
            Log.i("FlipCalls", "telecom: following a self-managed call of $pkg")
            ring(call, d.state)
        } else others++
        changed()
    }

    override fun onCallRemoved(call: Call) = safe {
        ring(call, Call.STATE_DISCONNECTED)   // removed while ringing: the same as disconnected
        if (mine.remove(call) != null) call.unregisterCallback(changes) else if (others > 0) others--
        changed()
    }

    /** Whether a followed call rings; when the last one of its app stops ringing, said to [CallListener] at once. */
    private fun ring(call: Call, state: Int) {
        val pkg = mine[call] ?: return
        val was = call in ringing
        val now = Decide.telecomRing(was, when (state) {
            Call.STATE_RINGING -> Decide.Line.RINGING
            Call.STATE_DISCONNECTING -> Decide.Line.ENDING
            Call.STATE_DISCONNECTED -> Decide.Line.ENDED
            else -> Decide.Line.ON
        })
        if (now.rings) ringing += call else ringing -= call
        if (now.rings && !was) CallListener.instance?.telecomRings(pkg)
        if (now.gaveUp && ringing.none { mine[it] == pkg }) CallListener.instance?.telecomRingOver(pkg)
    }

    // API 34+
    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) = safe {
        endpoints = availableEndpoints.toList()
        changed()
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = safe { changed() }

    // Below 34, and on 34+ what is told at binding before any endpoint is.
    @Deprecated("Deprecated in Java")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) = safe { changed() }

    /** Whether a call of [pkg] is in Telecom: then its audio is Telecom's to route. */
    fun has(pkg: String): Boolean = pkg in mine.values

    fun active(pkg: String): Boolean = mine.any { (call, p) -> p == pkg && call.details.state == Call.STATE_ACTIVE }

    /** For dumpsys. */
    fun summary(): String = "messenger calls=${mine.size}, other calls=$others, route=${at().name.lowercase()}"

    /** Where the call is heard, by Telecom. */
    @Suppress("DEPRECATION")
    fun at(): At {
        if (Build.VERSION.SDK_INT >= 34) currentCallEndpoint?.let { return when (it.endpointType) {
            CallEndpoint.TYPE_EARPIECE -> At.EARPIECE
            CallEndpoint.TYPE_SPEAKER -> At.SPEAKER
            CallEndpoint.TYPE_BLUETOOTH -> At.BLUETOOTH
            CallEndpoint.TYPE_WIRED_HEADSET -> At.HEADSET
            CallEndpoint.TYPE_UNKNOWN -> At.UNKNOWN
            else -> At.OTHER
        } }
        val state = callAudioState ?: return At.UNKNOWN
        return when (state.route) {
            CallAudioState.ROUTE_EARPIECE -> At.EARPIECE
            CallAudioState.ROUTE_SPEAKER -> At.SPEAKER
            CallAudioState.ROUTE_BLUETOOTH -> At.BLUETOOTH
            CallAudioState.ROUTE_WIRED_HEADSET -> At.HEADSET
            else -> At.OTHER
        }
    }

    /**
     * Asks Telecom to put the call audio on [to]: the only thing this service ever asks. Null if asked, else why not;
     * [failed]: Telecom's refusal, later (API 34+). The endpoint of that kind as Telecom last offered it
     * (requestCallEndpointChange); none offered (below 34, or not told yet): setAudioRoute, the same request by route.
     */
    @Suppress("DEPRECATION")
    fun request(to: At, failed: (String) -> Unit): String? = try {
        val route = when (to) {
            At.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            At.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            At.EARPIECE -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
            else -> null
        }
        val offered = callAudioState?.supportedRouteMask
        when {
            route == null -> "no_route"
            requestEndpoint(to, failed) -> null
            offered != null && offered and route == 0 -> "no_device"
            else -> {
                setAudioRoute(route)
                Log.i("FlipCalls", "telecom: asked for the ${to.name.lowercase()} (route)")
                null
            }
        }
    } catch (e: Exception) { e.javaClass.simpleName }

    /** requestCallEndpointChange, API 34+. false below that, and if no endpoint of that kind has been offered. */
    private fun requestEndpoint(to: At, failed: (String) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val type = when (to) {
            At.SPEAKER -> CallEndpoint.TYPE_SPEAKER
            At.BLUETOOTH -> CallEndpoint.TYPE_BLUETOOTH
            At.EARPIECE -> CallEndpoint.TYPE_EARPIECE
            else -> return false
        }
        val endpoint = endpoints.firstOrNull { it.endpointType == type } ?: return false
        requestCallEndpointChange(endpoint, mainExecutor, object : OutcomeReceiver<Void, CallEndpointException> {
            override fun onResult(result: Void?) {}
            override fun onError(error: CallEndpointException) = safe {
                failed(when (error.code) {
                    CallEndpointException.ERROR_ENDPOINT_DOES_NOT_EXIST -> "no_device"
                    CallEndpointException.ERROR_REQUEST_TIME_OUT -> "timeout"
                    CallEndpointException.ERROR_ANOTHER_REQUEST -> "another_request"
                    else -> "refused"
                })
            }
        })
        Log.i("FlipCalls", "telecom: asked for the ${to.name.lowercase()} (endpoint)")
        return true
    }

    private fun changed() { CallListener.instance?.telecomChanged() }

    /** Telecom's callbacks must never take the app down: the notification listener runs in the same process. */
    private inline fun safe(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            EventLog.add(this, R.string.log_error, e.javaClass.simpleName, e.message?.take(100))
        }
    }

    companion object {
        /** The service while Telecom has it bound. */
        @Volatile var instance: SpeakerInCallService? = null
            private set

        /** Whether Telecom binds [SpeakerInCallService]: the MANAGE_ONGOING_CALLS app-op, or the permission itself. */
        fun allowed(c: Context): Boolean =
            try { c.getSystemService(TelecomManager::class.java)?.hasManageOngoingCallsPermission() == true }
            catch (_: Exception) { false }
    }
}
