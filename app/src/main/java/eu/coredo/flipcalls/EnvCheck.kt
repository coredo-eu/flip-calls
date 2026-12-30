package eu.coredo.flipcalls

import android.app.NotificationManager
import android.companion.CompanionDeviceManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log

/**
 * What the app finds around it on this phone, one `envcheck` record ([Audit]) and one logcat line per item: its own
 * permissions and states, and for every installed watched app its version, its channels as the listener sees them (ids
 * scrubbed, no channel names) and whether the service Flip Calls would bind while its call rings resolves. Changes
 * nothing. Asked over adb in test mode ([TestReceiver], `--es do envcheck`).
 */
object EnvCheck {
    fun run(c: Context) {
        val listener = CallListener.instance
        val pm = c.packageManager
        own(c, listener != null)
        for (app in CallListener.APPS.sorted()) {
            val info = installed(pm, app) ?: continue
            item(c, "app", "app" to app, "version" to info.versionName, "versionCode" to info.longVersionCode)
            channels(c, listener, app)
            keepAwake(c, app)
        }
    }

    private fun item(c: Context, item: String, vararg fields: Pair<String, Any?>) {
        Audit.add(c, "envcheck", "item" to item, *fields) { Log.i("FlipCalls", "envcheck $it") }
    }

    private fun own(c: Context, bound: Boolean) {
        val nm = c.getSystemService(NotificationManager::class.java)
        item(c, "self", "version" to installed(c.packageManager, c.packageName)?.versionName, "sdk" to Build.VERSION.SDK_INT)
        fun state(name: String, ok: () -> Boolean?, vararg more: Pair<String, Any?>) {
            var error: String? = null
            val value = try { ok() } catch (e: Exception) { error = e.javaClass.simpleName; null }
            item(c, "permission", "name" to name, "ok" to value, *more, *(error?.let { arrayOf("error" to it) } ?: emptyArray()))
        }
        fun granted(p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        state("notification_listener", { nm.isNotificationListenerAccessGranted(ComponentName(c, CallListener::class.java)) },
            "bound" to bound)
        state("overlay", { Settings.canDrawOverlays(c) })
        state("usage_access", { InFront.allowed(c) })
        state("full_screen_intent", { Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent() })
        state("companion_association", {
            val cdm = c.getSystemService(CompanionDeviceManager::class.java)
            if (cdm == null) false
            else if (Build.VERSION.SDK_INT >= 33) cdm.myAssociations.isNotEmpty()
            else @Suppress("DEPRECATION") cdm.associations.isNotEmpty()
        })
        state("post_notifications", { nm.areNotificationsEnabled() })
        state("read_contacts", { granted(android.Manifest.permission.READ_CONTACTS) })
        state("answer_phone_calls", { granted(android.Manifest.permission.ANSWER_PHONE_CALLS) })
        state("manage_ongoing_calls", { SpeakerInCallService.allowed(c) })
    }

    private fun installed(pm: PackageManager, pkg: String): PackageInfo? =
        try { pm.getPackageInfo(pkg, 0) } catch (_: PackageManager.NameNotFoundException) { null }

    private fun channels(c: Context, listener: CallListener?, app: String) {
        if (listener == null) { item(c, "channels", "app" to app, "result" to "failed:no_listener"); return }
        val channels = try { listener.getNotificationChannels(app, Process.myUserHandle()) } catch (e: Exception) {
            item(c, "channels", "app" to app, "result" to "failed:${e.javaClass.simpleName}"); return }
        for (ch in channels) item(c, "channel", "app" to app, "ch" to AuditChannel(ch.id), "importance" to ch.importance,
            "lockscreen" to ch.lockscreenVisibility, "incoming" to LockscreenCalls.isIncomingCallChannel(ch.id))
        item(c, "channels", "app" to app, "result" to "ok", "n" to channels.size)
    }

    private fun keepAwake(c: Context, app: String) {
        val service = KeepAwake.service(app, app)
        if (service == null) { item(c, "keep_awake", "app" to app, "service" to null, "resolves" to null); return }
        val (cls, action) = service
        val resolves = try {
            c.packageManager.queryIntentServices(Intent(action).setPackage(app), 0).any { it.serviceInfo.name == cls }
        } catch (_: Exception) { null }
        item(c, "keep_awake", "app" to app, "service" to cls, "resolves" to resolves)
    }
}
