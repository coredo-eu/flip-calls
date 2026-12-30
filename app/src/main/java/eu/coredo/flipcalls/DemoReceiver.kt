package eu.coredo.flipcalls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Example caller card without a real call, for checking how it looks (also on the closed phone).
 * Only adb can send it: the sender must hold DUMP, which apps do not get.
 *   adb shell am broadcast -n eu.coredo.flipcalls/.DemoReceiver [--es name "Jane Doe"] [--es pkg org.telegram.messenger]
 *       [--ez video true] [--es photo jane.jpg]
 * A photo is a file in the app's own external folder (adb push jane.jpg /sdcard/Android/data/eu.coredo.flipcalls/files/).
 */
class DemoReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val pkg = i.getStringExtra("pkg") ?: "org.thoughtcrime.securesms"
        if (i.getBooleanExtra("hide", false)) { audit(c, "hide", "demo_hide", CallerCard.current); CallerCard.hide(c); return }
        val name = i.getStringExtra("name") ?: c.getString(R.string.demo_name)
        // Screenshots off the phone (an emulator the size of a cover display): --es cams 495x349 lays the card out
        // around cameras of that size in the bottom-right corner, as on the razr 60 ultra.
        CardActivity.testCams = i.getStringExtra("cams")?.split('x')?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.size == 2 }?.let { android.graphics.Point(it[0], it[1]) }
        // A given picture (screenshots), else a contact's photo by exact name.
        val photo = i.getStringExtra("photo")?.let { f ->
            c.getExternalFilesDir(null)?.let { java.io.File(it, java.io.File(f).name) }?.takeIf { it.isFile }
                ?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
        } ?: CallerCard.contactPhoto(c, null, name)
        EventLog.add(c, R.string.log_demo_photo, photo?.let { "${it.width}×${it.height}" } ?: Msg(R.string.word_none))
        val info = CallerCard.Info(pkg, CallListener.appName(c, pkg), name, photo,
            video = i.getBooleanExtra("video", false), demo = true,
            note = i.getStringExtra("account")?.let { c.getString(R.string.note_account, it) }, canAnswer = !i.hasExtra("account"))
        val failed = CallerCard.show(c, info)
        audit(c, "show", "demo", info, failed?.let { "failed:$it" } ?: "started")
        // This example only: one shown later keeps its own 30 s (12-23: the first one's timer hid the sixth).
        Handler(Looper.getMainLooper()).postDelayed({
            if (CallerCard.current === info) { audit(c, "hide", "demo_timeout", info); CallerCard.hide(c) } }, 30_000)
    }

    private fun audit(c: Context, action: String, reason: String, info: CallerCard.Info?, result: String? = null) =
        Audit.add(c, "card", "key" to null, "action" to action, "reason" to reason,
            "display" to info?.let { CallerCard.displayId(c, it) }, "result" to result)
}
