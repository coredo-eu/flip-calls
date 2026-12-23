package eu.coredo.flipcalls

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder

/**
 * While an app's call rings, keeps that app running as its own call screen would.
 *
 * Telegram (13.4 on Android 17) rings from a process Android counts as idle: no service of its own, only its
 * notification and the ringtone. On the open phone its call screen comes up and puts it in front; on the closed phone
 * that screen never comes up (our card stands in for it), so Android cuts the app's network about 20 s into the ring and
 * freezes it at 30 s. From then on Telegram never hears that the call was answered on another device or given up by the
 * caller: its notification and our card stay (2026-12-22 12:28, answered on another device: our card up for 150 s,
 * Telegram's notification still there 7 minutes later). The same happens on an open phone in use, where only the
 * pop-up shows. Bound by Flip Calls, the app counts as in use until its call stops ringing.
 *
 * Only for apps known to ring this way, through a service of theirs that any app may bind and that does nothing more
 * than hand out its interface. WhatsApp and Signal ring from a phone-call service of their own and need nothing.
 */
class KeepAwake(private val ctx: Context) {
    companion object {
        /** App → its service and the action it expects. */
        private val SERVICES = mapOf(
            // Telegram's AuthenticatorService.onBind hands out its account authenticator for exactly this action.
            "org.telegram.messenger" to ("org.telegram.messenger.AuthenticatorService" to "android.accounts.AccountAuthenticator"),
            "org.telegram.messenger.web" to ("org.telegram.messenger.AuthenticatorService" to "android.accounts.AccountAuthenticator"),
            CallListener.TEST_PKG to ("eu.coredo.flipcalls.testcaller.Awake" to "eu.coredo.flipcalls.testcaller.AWAKE"),
        )
    }

    private class Hold : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
        override fun onServiceDisconnected(name: ComponentName) {}   // the app died: Android binds it again by itself
        override fun onNullBinding(name: ComponentName) {}
    }

    // App → its binding; null: binding failed for this ring, not tried again until the app stops ringing.
    private val held = mutableMapOf<String, Hold?>()

    val holding get() = held.isNotEmpty()

    /** From now on exactly the apps in [ringing] that need it are kept awake. */
    fun keep(ringing: Set<String>) {
        for (pkg in held.keys - ringing) held.remove(pkg)?.let(::release)
        for (pkg in ringing) {
            if (pkg in held) continue
            val (cls, action) = SERVICES[pkg] ?: continue
            val hold = Hold()
            val why = try {
                if (ctx.bindService(Intent(action).setClassName(pkg, cls), hold, Context.BIND_AUTO_CREATE)) null
                else { release(hold); "not found" }
            } catch (e: Exception) { e.javaClass.simpleName }
            held[pkg] = if (why == null) hold else null
            if (why == null) EventLog.add(ctx, R.string.log_kept_awake, CallListener.appRef(pkg))
            else EventLog.add(ctx, R.string.log_keep_awake_failed, CallListener.appRef(pkg), why)
        }
    }

    private fun release(hold: Hold) { try { ctx.unbindService(hold) } catch (_: Exception) {} }
}
