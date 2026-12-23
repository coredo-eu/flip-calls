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
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es awake <package>|""    keep an app awake as while it rings
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge true|false       act as if a car were connected (test mode)
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez bridge_answer true       Answer, as the car's would come (test mode)
 */
class TestReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.hasExtra("on")) {
            val on = i.getBooleanExtra("on", false)
            Prefs.setTest(c, on)
            CallListener.instance?.syncLockscreen()
            if (!on) { CallListener.instance?.simulate(null); Accessories.testCar = null }
            EventLog.add(c, if (on) R.string.log_test_on else R.string.log_test_off)
        }
        if (i.hasExtra("bridge")) Accessories.testCar = if (i.getBooleanExtra("bridge", false) && Prefs.test(c)) true else null
        if (i.getBooleanExtra("bridge_answer", false) && Prefs.test(c)) Bridge.live?.onAnswer()
        if (i.hasExtra("pref")) Prefs.set(c, i.getStringExtra("pref") ?: return, i.getBooleanExtra("value", true))
        if (i.getBooleanExtra("sensor", false)) CallListener.instance?.simulate(null)
        if (i.hasExtra("awake")) CallListener.instance?.testAwake(i.getStringExtra("awake").orEmpty())
        if (i.hasExtra("channels")) CallListener.instance?.logChannels(i.getStringExtra("channels")!!)
        if (i.hasExtra("angle") && Prefs.test(c)) {   // only in test mode: it can answer and end calls
            val l = CallListener.instance ?: run { EventLog.add(c, R.string.log_test_no_service); return }
            l.simulate(i.getFloatExtra("angle", 0f))
        }
    }
}
