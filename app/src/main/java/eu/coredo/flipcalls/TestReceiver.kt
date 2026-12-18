package eu.coredo.flipcalls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * On-device test hooks, only for adb (the sender must hold DUMP, which apps do not get):
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true|false        follow the test messenger
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 0|180           the flip, through the real code path
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez sensor true           back to the real hinge sensor
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es pref <key> --ez value true|false
 */
class TestReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.hasExtra("on")) {
            val on = i.getBooleanExtra("on", false)
            Prefs.setTest(c, on)
            CallListener.instance?.syncLockscreen()
            if (!on) CallListener.instance?.simulate(null)
            EventLog.add(c, if (on) R.string.log_test_on else R.string.log_test_off)
        }
        if (i.hasExtra("pref")) Prefs.set(c, i.getStringExtra("pref") ?: return, i.getBooleanExtra("value", true))
        if (i.getBooleanExtra("sensor", false)) CallListener.instance?.simulate(null)
        if (i.hasExtra("channels")) CallListener.instance?.logChannels(i.getStringExtra("channels")!!)
        if (i.hasExtra("angle") && Prefs.test(c)) {   // only in test mode: it can answer and end calls
            val l = CallListener.instance ?: run { EventLog.add(c, R.string.log_test_no_service); return }
            l.simulate(i.getFloatExtra("angle", 0f))
        }
    }
}
