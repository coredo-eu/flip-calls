package eu.coredo.flipcalls

import android.content.Context
import android.content.res.Configuration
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
    const val CAR = "show_in_car"   // messengers' ringing calls also in Android's call service, for the car and headsets

    private fun p(c: Context) = c.getSharedPreferences("flipcalls", Context.MODE_PRIVATE)
    fun get(c: Context, key: String) = p(c).getBoolean(key, true)
    fun set(c: Context, key: String, value: Boolean) = p(c).edit().putBoolean(key, value).apply()

    /** On-device tests over adb: follow the test messenger too. */
    fun test(c: Context) = p(c).getBoolean("test", false)
    fun setTest(c: Context, on: Boolean) = p(c).edit().putBoolean("test", on).apply()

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
    private const val MAX = 80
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
