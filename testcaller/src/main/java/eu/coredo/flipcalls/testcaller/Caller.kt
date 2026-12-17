package eu.coredo.flipcalls.testcaller

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log

/**
 * One fake call at a time. Shapes:
 *  - style=callstyle  CallStyle (Telegram / Signal / current WhatsApp); same notification turns into the call (Signal)
 *                     or, with newid=true, the call gets a new notification (Telegram)
 *  - style=plain      WhatsApp's older plain notification: tag …ringing_call…, buttons Odmítnout / Přijmout
 *  - answer=activity  Answer opens a screen (Signal), else a broadcast
 *  - fail=N           ignore the first N Answer presses (an app that does not pick up)
 *  - noongoing=true   answered: no "in progress" notification, only call audio (Telegram 15:30); Decline ends it
 *  - repost=true      answered: also a second incoming-shaped notification for 2 s (WhatsApp 15:31)
 */
object Caller {
    const val TAG = "FakeCaller"
    private const val CH = "fake_calls"
    private const val RING_ID = 1
    private const val CALL_ID = 2
    private var style = "callstyle"
    private var newId = false
    private var answerActivity = false
    private var failLeft = 0
    private var name = "Test Caller"
    private var noOngoing = false
    private var repost = false
    private var speaker = false
    private var ownScreen = false   // the full-screen intent opens our own call screen (as WhatsApp does)
    private var inCall = false
    private const val REPOST_ID = 3
    private const val SILENT = "silent_notifications_9"

    fun log(msg: String) = Log.i(TAG, msg)

    fun ring(c: Context, x: Bundle) {
        style = x.getString("style") ?: "callstyle"
        newId = x.getBoolean("newid", false)
        answerActivity = x.getString("answer") == "activity"
        failLeft = x.getInt("fail", 0)
        name = x.getString("name") ?: "Test Caller"
        noOngoing = x.getBoolean("noongoing", false)
        repost = x.getBoolean("repost", false)
        speaker = x.getBoolean("speaker", false)
        ownScreen = x.getBoolean("ownscreen", false)
        audio(c, false)
        nm(c).cancelAll()
        nm(c).notify(tag(true), RING_ID, incoming(c))
        log("ring style=$style newid=$newId answer=${if (answerActivity) "activity" else "broadcast"} fail=$failLeft")
    }

    fun answer(c: Context, how: String) {
        if (failLeft > 0) { failLeft--; log("ANSWER ignored ($how)"); return }
        log("ANSWER ($how)")
        CallScreen.close()
        if (noOngoing) { nm(c).cancelAll(); audio(c, true); return }
        if (speaker) {   // a video call: audio on the speaker from the start and for good
            audio(c, true)
            val am = c.getSystemService(android.media.AudioManager::class.java)
            am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { log("speaker: " + am.setCommunicationDevice(it)) }
        }
        if (repost) {
            nm(c).notify(REPOST_ID, Notification.Builder(c, SILENT).setSmallIcon(android.R.drawable.sym_action_call)
                .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setFullScreenIntent(screen(c, "noop", 9), true)
                .setStyle(Notification.CallStyle.forIncomingCall(person(), act(c, "decline", 4), act(c, "answer", 5))).build())
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ nm(c).cancel(REPOST_ID) }, 2000)
        }
        if (newId) { nm(c).cancel(tag(true), RING_ID); nm(c).notify(tag(false), CALL_ID, ongoing(c)) }
        else nm(c).notify(tag(true), RING_ID, ongoing(c))   // same notification becomes the call
    }

    fun end(c: Context, what: String) {
        log(if (inCall) "$what (in call)" else what)
        if (speaker) try { c.getSystemService(android.media.AudioManager::class.java).clearCommunicationDevice() } catch (_: Exception) {}
        audio(c, false); nm(c).cancelAll(); CallScreen.close()
    }

    /** The ringing notification is withdrawn and posted again a moment later (the dialer, 12-17 10:57). */
    fun blink(c: Context) {
        nm(c).cancel(tag(true), RING_ID)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ nm(c).notify(tag(true), RING_ID, incoming(c)); log("blinked") }, 400)
    }

    /** The call's audio: Flip Calls takes MODE_IN_COMMUNICATION as "a call is going on". */
    private fun audio(c: Context, on: Boolean) {
        if (inCall == on) return
        inCall = on
        try { c.getSystemService(android.media.AudioManager::class.java).mode =
            if (on) android.media.AudioManager.MODE_IN_COMMUNICATION else android.media.AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }

    private fun tag(ringing: Boolean) = if (style == "plain") (if (ringing) "AB12ringing_callCD34" else "AB12ongoing_callCD34") else null

    private fun nm(c: Context): NotificationManager {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(
            NotificationChannel(CH, "Fake calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        if (nm.getNotificationChannel(SILENT) == null) nm.createNotificationChannel(
            NotificationChannel(SILENT, "Silent", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        return nm
    }

    private fun act(c: Context, a: String, req: Int) = PendingIntent.getBroadcast(c, req,
        Intent(c, Act::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun screen(c: Context, a: String, req: Int) = PendingIntent.getActivity(c, req,
        Intent(c, AnswerActivity::class.java).setAction(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun person() = Person.Builder().setName(name).setImportant(true).build()

    private fun base(c: Context) = Notification.Builder(c, CH)
        .setSmallIcon(android.R.drawable.sym_action_call)
        .setCategory(Notification.CATEGORY_CALL)
        .setOngoing(true)
        .setFullScreenIntent(if (ownScreen) own(c) else screen(c, "noop", 9), true)

    private fun own(c: Context) = PendingIntent.getActivity(c, 10,
        Intent(c, CallScreen::class.java).putExtra("stay", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun incoming(c: Context): Notification {
        val answer = if (answerActivity) screen(c, "answer", 1) else act(c, "answer", 1)
        val decline = act(c, "decline", 2)
        return if (style == "plain") base(c).setContentTitle(name).setContentText("Příchozí hlasový hovor")
            .addAction(Notification.Action.Builder(null, "Odmítnout", decline).build())
            .addAction(Notification.Action.Builder(null, "Přijmout", answer).build()).build()
        else base(c).setStyle(Notification.CallStyle.forIncomingCall(person(), decline, answer)).build()
    }

    private fun ongoing(c: Context): Notification {
        val hangUp = act(c, "hangup", 3)
        return if (style == "plain") base(c).setContentTitle(name).setContentText("Probíhající hovor")
            .setUsesChronometer(true).addAction(Notification.Action.Builder(null, "Zavěsit", hangUp).build()).build()
        else base(c).setStyle(Notification.CallStyle.forOngoingCall(person(), hangUp)).setUsesChronometer(true).build()
    }
}

/** adb: am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do ring|cancel|answered [--es style plain] … */
class Cmd : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getStringExtra("do")) {
            "ring" -> Caller.ring(c, i.extras ?: Bundle())
            "cancel" -> Caller.end(c, "caller hung up")
            "answered" -> Caller.answer(c, "elsewhere")
            "blink" -> Caller.blink(c)
        }
    }
}

class Act : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "answer" -> Caller.answer(c, "button")
            "decline" -> Caller.end(c, "DECLINE")
            "hangup" -> Caller.end(c, "HANGUP")
        }
    }
}

class AnswerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == "answer") Caller.answer(this, "screen on display ${display?.displayId}")
        finish()
    }
}

/**
 * An opaque call screen of the calling app itself, shown over the lock screen. Started by adb it closes by itself
 * after 6 s; as the call's full-screen intent ("stay") it stays until the call is answered or ends.
 */
class CallScreen : Activity() {
    companion object {
        private var open: java.lang.ref.WeakReference<CallScreen>? = null
        fun close() { open?.get()?.finish(); open = null }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true); setTurnScreenOn(true)
        setContentView(android.widget.TextView(this).apply { text = "Test messenger: its own call screen (not Flip Calls)"; textSize = 28f })
        android.util.Log.i("FakeCaller", "own call screen shown")
        open = java.lang.ref.WeakReference(this)
        if (!intent.getBooleanExtra("stay", false)) window.decorView.postDelayed({ finish() }, 6_000)
    }
}
