package eu.coredo.flipcalls

import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings (all on by default). */
object Prefs {
    const val ANSWER = "answer_on_open"
    const val HANG_UP = "hang_up_on_close"
    const val CARD = "caller_card"                  // closed flip: own lock-screen card with the caller's name
    const val KEEP_ON_SPEAKER = "keep_on_speaker"   // Motorola rule: closing does not end a call on speaker/Bluetooth/headset
    const val SPEAKER_WHEN_CLOSED = "speaker_when_closed"   // answered on the closed flip: put the call on the speaker

    private fun p(c: Context) = c.getSharedPreferences("flipcalls", Context.MODE_PRIVATE)
    fun get(c: Context, key: String) = p(c).getBoolean(key, true)
    fun set(c: Context, key: String, value: Boolean) = p(c).edit().putBoolean(key, value).apply()

    /**
     * On-device tests over adb: follow the test messenger too. Only while the bench keeps sending commands: test mode
     * ends by itself [TestLease.MS] after the last one, and at a restart of the phone. The bench turns it off at its end,
     * but not when adb is lost in the middle of a run (12-24 16:14: the phone left the Wi-Fi, test mode stayed on until
     * 21:36, and a simulated flip with it until the phone restarted).
     */
    fun test(c: Context) = p(c).let { s ->
        s.getBoolean("test", false) &&
            FlipPolicy.leaseLive(s.getInt("test_boot", -1), boot(c), s.getLong("test_until", 0), SystemClock.elapsedRealtime())
    }
    /** Test mode was turned on and has not been turned off: [test] says whether its lease still holds. */
    fun testSet(c: Context) = p(c).getBoolean("test", false)
    fun setTest(c: Context, on: Boolean, leaseMs: Long = TestLease.MS) = p(c).edit().apply {
        putBoolean("test", on)
        if (on) putInt("test_boot", boot(c)).putLong("test_lease", leaseMs).putLong("test_until", SystemClock.elapsedRealtime() + leaseMs)
        else remove("test_boot").remove("test_lease").remove("test_until")
    }.apply()
    /** A bench command while test mode holds: its lease starts again. The time it now runs to, or null if not on. */
    fun renewTest(c: Context): Long? {
        if (!test(c)) return null
        val until = SystemClock.elapsedRealtime() + p(c).getLong("test_lease", TestLease.MS)
        p(c).edit().putLong("test_until", until).apply()
        return until
    }
    /** Which start of the phone this is: a lease from an earlier one has ended. */
    private fun boot(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0)

    /** Apps whose call screen did not come up on the cover screen (Motorola lets only allowed apps there): the main
     *  screen says to allow them. Cleared when one comes up there. */
    fun coverRefused(c: Context): Set<String> = p(c).getStringSet("cover_refused", emptySet()) ?: emptySet()
    fun setCoverRefused(c: Context, pkg: String, refused: Boolean) {
        val now = coverRefused(c)
        if ((pkg in now) != refused) p(c).edit().putStringSet("cover_refused", if (refused) now + pkg else now - pkg).apply()
    }

    /** The phone account older versions registered is gone (see [OldPhoneAccount]). */
    fun oldAccountRemoved(c: Context) = p(c).getBoolean("old_account_removed", false)
    fun setOldAccountRemoved(c: Context) = p(c).edit().putBoolean("old_account_removed", true).apply()

    /** Last settled hinge angle: the sensor reports only on movement, so after a restart this is the best guess. */
    fun lastAngle(c: Context) = p(c).getFloat("last_angle", Float.NaN)
    fun setLastAngle(c: Context, a: Float) { if (p(c).getFloat("last_angle", Float.NaN) != a) p(c).edit().putFloat("last_angle", a).apply() }
}

/** A text that is only known in a locale: a string resource with format args, or a function of the context. */
sealed class Txt {
    abstract fun get(c: Context): String

    companion object {
        /** [x] as text: a [Txt] resolved in [c]'s locale, anything else as it is. */
        fun of(c: Context, x: Any?): String = if (x is Txt) x.get(c) else x.toString()
    }
}

/** A string resource plus format args; an arg that is itself a [Txt] is resolved the same way, in the same locale. */
class Msg(val id: Int, vararg val args: Any?) : Txt() {
    override fun get(c: Context): String = c.getString(id, *args.map { if (it is Txt) it.get(c) else it }.toTypedArray())
}

/** Text built from the context's resources, for what a format string cannot say (lists). */
class Dyn(private val f: (Context) -> String) : Txt() {
    override fun get(c: Context): String = f(c)
}

/**
 * Short local event log (last 80 lines): app, phase, angle, button label, result. Never names or message text.
 * The journal shown in the app is in the app's language; logcat always gets the English text, so that the on-device
 * test bench (tools/flipcheck.sh) works whatever language the phone's owner picked for the app.
 */
object EventLog {
    // A few days of calls: a call in the car is looked at only later, from this log (12-28: 80 lines were not enough).
    private const val MAX = 400
    private fun p(c: Context) = c.getSharedPreferences("flipcalls_log", Context.MODE_PRIVATE)

    fun add(c: Context, id: Int, vararg args: Any?) = add(c, Msg(id, *args))

    fun add(c: Context, msg: Txt) {
        Log.i("FlipCalls", msg.get(english(c)))
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        val lines = read(c).lines().filter { it.isNotBlank() }.takeLast(MAX - 1) + "$ts ${msg.get(c)}"
        p(c).edit().putString("log", lines.joinToString("\n")).apply()
    }

    /** [c] with the default (English) resources, whatever the app's language is. */
    private fun english(c: Context): Context =
        c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.ENGLISH) })

    fun read(c: Context): String = p(c).getString("log", "") ?: ""
    fun clear(c: Context) = p(c).edit().remove("log").apply()
}
