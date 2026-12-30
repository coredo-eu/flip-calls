package eu.coredo.flipcalls

import android.content.ComponentName
import android.content.Context
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

/**
 * Flip Calls puts no call of its own into Android's call service (Telecom). Versions up to 1.0.2 did, to show a ringing
 * WhatsApp or Telegram call to a car or headset: while such a call rang, a regular call that came second got no ring from
 * Android (Telecom's log on the test phone, 2026-12-30 00:03). Do not bring it back.
 *
 * The phone account those versions registered stays on an updated phone until it is unregistered: done here, once.
 */
object OldPhoneAccount {
    // The service class is gone. A handle is only these two names and the phone's user: Android needs no class for it,
    // and no permission to unregister an app's own account. Unregistering one that is not there does nothing.
    private const val SERVICE = "eu.coredo.flipcalls.BridgeService"
    private const val ID = "messengers"

    fun remove(c: Context) {
        if (Prefs.oldAccountRemoved(c)) return
        try {
            val tm = c.getSystemService(TelecomManager::class.java) ?: return
            tm.unregisterPhoneAccount(PhoneAccountHandle(ComponentName(c.packageName, SERVICE), ID))
            Prefs.setOldAccountRemoved(c)
        } catch (e: Exception) { Log.w("FlipCalls", "old phone account: ${e.javaClass.simpleName}") }   // tried again next start
    }
}
