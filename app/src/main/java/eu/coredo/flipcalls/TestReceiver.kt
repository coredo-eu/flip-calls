package eu.coredo.flipcalls

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * On-device test hooks, only for adb (the sender must hold DUMP, which apps do not get):
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez on true|false        follow the test messenger
 *        [--el lease <ms>]   test mode ends by itself this long after the last command (default 15 min, see [TestLease])
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ef angle 0|180           the hinge at that angle: taken as the
 *        sensor's reports are, which are ignored from then on. The displays are not switched: that is the system's
 *        (`cmd device_state state 5|0` on the razr).
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es trace "0:0,60:12,…"   angles as <ms>:<degrees>, played with
 *        that timing (ms from the command, ascending; see [FlipPolicy.parseTrace]; test mode)
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez sensor true           back to the real hinge sensor
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es pref <key> --ez value true|false
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es awake <package>|""    keep an app awake as while it rings
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --ez car true|false          act as if a car were connected (test mode)
 *   am broadcast -n eu.coredo.flipcalls/.TestReceiver --es do envcheck               the environment check (test mode, [EnvCheck])
 */
class TestReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.hasExtra("on")) {
            val on = i.getBooleanExtra("on", false)
            if (on) {
                val lease = i.getLongExtra("lease", TestLease.MS).coerceIn(1_000, TestLease.MS)
                Prefs.setTest(c, true, lease)
                Audit.add(c, "test", "on" to true, "lease" to lease, "why" to "command")
                CallListener.instance?.syncLockscreen()
                EventLog.add(c, R.string.log_test_on)
            } else TestLease.end(c, R.string.log_test_off, "command")
        }
        TestLease.renew(c)   // every command keeps test mode on
        if (i.hasExtra("car")) Accessories.testCar = if (i.getBooleanExtra("car", false) && Prefs.test(c)) true else null
        if (i.hasExtra("pref")) Prefs.set(c, i.getStringExtra("pref") ?: return, i.getBooleanExtra("value", true))
        if (i.getBooleanExtra("sensor", false)) CallListener.instance?.simulate(null)
        if (i.hasExtra("awake")) CallListener.instance?.testAwake(i.getStringExtra("awake").orEmpty())
        if (i.hasExtra("channels")) CallListener.instance?.logChannels(i.getStringExtra("channels")!!)
        if (i.getStringExtra("do") == "envcheck" && Prefs.test(c)) EnvCheck.run(c)
        if (i.hasExtra("angle") && Prefs.test(c)) {   // only in test mode: it can answer and end calls
            val l = CallListener.instance ?: run { EventLog.add(c, R.string.log_test_no_service); return }
            l.simulate(i.getFloatExtra("angle", 0f))
        }
        if (i.hasExtra("trace") && Prefs.test(c)) {
            val points = FlipPolicy.parseTrace(i.getStringExtra("trace").orEmpty())
            val l = CallListener.instance ?: run { EventLog.add(c, R.string.log_test_no_service); return }
            if (points == null) Log.w("FlipCalls", "test trace: not <ms>:<degrees>,… ascending") else l.trace(points)
        }
    }
}

/**
 * Test mode's lease (see [Prefs.test]): every bench command renews it; when it runs out, the alarm turns test mode off
 * here as the bench would — the test messenger is no longer followed and the real hinge drives the flip again.
 */
object TestLease {
    const val MS = 15 * 60_000L

    fun renew(c: Context) {
        val until = Prefs.renewTest(c) ?: return
        // Waking the phone, also in Doze: a plain alarm waited for the phone to wake on its own — closed on the table, the
        // 6 s lease of the bench was not over after 30 s (12-28 14:09). Test mode itself is off at the time anyway
        // ([Prefs.test]); the alarm puts back what it left (the flip, the lock-screen channels, the car) and says so.
        // Not exact: no permission needed, and Android may move it by a few minutes on a long lease.
        c.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, until + 500, expiry(c))
    }

    /** Test mode off, for the bench's command or its lease run out. */
    fun end(c: Context, why: Int, code: String) {
        Prefs.setTest(c, false)
        Audit.add(c, "test", "on" to false, "lease" to 0, "why" to code)
        c.getSystemService(AlarmManager::class.java)?.cancel(expiry(c))
        CallListener.instance?.let { it.simulate(null); it.forgetImitations(); it.syncLockscreen() }
        Accessories.testCar = null
        EventLog.add(c, why)
    }

    /** At the service's start: test mode left on from before a restart of the phone, or past its lease, ends now. */
    fun check(c: Context) { if (Prefs.testSet(c) && !Prefs.test(c)) end(c, R.string.log_test_lease_over, "lease_over") }

    private fun expiry(c: Context) = PendingIntent.getBroadcast(c, 11, Intent(c, TestLeaseOver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

/** The test mode lease's alarm (see [TestLease]): not exported, only this app's own alarm reaches it. */
class TestLeaseOver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = TestLease.check(c)
}
