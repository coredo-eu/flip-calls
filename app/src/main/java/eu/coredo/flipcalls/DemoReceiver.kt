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
        if (i.getBooleanExtra("hide", false)) { CallerCard.hide(c); return }
        val name = i.getStringExtra("name") ?: c.getString(R.string.demo_name)
        // A given picture (screenshots), else a contact's photo by exact name.
        val photo = i.getStringExtra("photo")?.let { f ->
            c.getExternalFilesDir(null)?.let { java.io.File(it, java.io.File(f).name) }?.takeIf { it.isFile }
                ?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
        } ?: CallerCard.contactPhoto(c, null, name)
        EventLog.add(c, R.string.log_demo_photo, photo?.let { "${it.width}×${it.height}" } ?: Msg(R.string.word_none))
        CallerCard.show(c, CallerCard.Info(pkg, CallListener.appName(c, pkg), name, photo,
            video = i.getBooleanExtra("video", false), demo = true,
            note = i.getStringExtra("account")?.let { c.getString(R.string.note_account, it) }, canAnswer = !i.hasExtra("account")))
        Handler(Looper.getMainLooper()).postDelayed({ if (CallerCard.current?.demo == true) CallerCard.hide(c) }, 30_000)
    }
}
