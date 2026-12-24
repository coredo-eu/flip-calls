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
 *  - answer=screen    Telegram (12-18 12:57): Answer goes to the same screen as the call screen ([TgScreen]), which
 *                     answers at once, shown or not; the call screen (full-screen and tap intent) is that screen too
 *  - mic=true         answering starts a foreground service with the microphone (Telegram's VoIPService): the log
 *                     says "mic FGS allowed" or "mic FGS DENIED" (Android refused it the microphone: Telegram crashes)
 *  - fail=N           ignore the first N Answer presses (an app that does not pick up)
 *  - noongoing=true   answered: no "in progress" notification, only call audio (Telegram 15:30); Decline ends it
 *  - repost=true      answered: also a second incoming-shaped notification for 2 s (WhatsApp 15:31)
 *  - channel=locked   rings on a call channel Flip Calls leaves as it is (a name it does not take for a call channel),
 *                     HIGH: as the default dialer's, whose importance Android does not let anyone lower (2026-12-23)
 *  - endafter=N       N s into the ring the app itself ends the call, as Telegram does when its server says the call
 *                     was answered on another device or given up (2026-12-22): only if Android lets the app run then
 *  - who=NAME         who calls, for Android only (legacy EXTRA_PEOPLE "flipcheck:NAME", default "bench"; Flip Calls
 *                     reads only the people list, so the card does not change). Do Not Disturb lets a repeat caller
 *                     through: Android records the callers of a call notification when it goes (NMS
 *                     recordCallerLocked on cancel) and passes a call from one of them within the threshold, 15 min
 *                     (ZenModeFiltering.RepeatCallers, policy repeatCallers=allow). So under the night mode the bench
 *                     can still ring: one call to record the caller, then every call passes — real ones stay silenced.
 *                     A NAME of its own each time: a caller Do Not Disturb silences (s_dnd_quiet).
 */
object Caller {
    const val TAG = "FakeCaller"
    private const val CH = "fake_calls"
    private const val LOCKED = "dialer_like_ring"   // see channel=locked
    private var chan = CH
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
    private var video = false
    private var tg = false
    private var mic = false
    private var who = "flipcheck:bench"   // see who=NAME
    private var avatar = false   // a picture of the caller: CallStyle's person (adaptive, as Telegram), plain: large icon
    private const val RING2_ID = 7
    private const val REPOST_ID = 3
    private const val SILENT = "silent_notifications_9"
    private const val MSG = "fake_messages"
    private const val MSG_ID = 8

    fun log(msg: String) = Log.i(TAG, msg)
    private val later = android.os.Handler(android.os.Looper.getMainLooper())

    fun ring(c: Context, x: Bundle) {
        style = x.getString("style") ?: "callstyle"
        chan = if (x.getString("channel") == "locked") LOCKED else CH
        newId = x.getBoolean("newid", false)
        answerActivity = x.getString("answer") == "activity"
        tg = x.getString("answer") == "screen"
        mic = x.getBoolean("mic", false)
        failLeft = x.getInt("fail", 0)
        name = x.getString("name") ?: "Test Caller"
        noOngoing = x.getBoolean("noongoing", false)
        repost = x.getBoolean("repost", false)
        speaker = x.getBoolean("speaker", false)
        ownScreen = x.getBoolean("ownscreen", false)
        video = x.getBoolean("video", false)
        avatar = x.getBoolean("avatar", false)
        who = "flipcheck:" + (x.getString("who") ?: "bench")
        audio(c, false)
        later.removeCallbacksAndMessages(null)
        nm(c).cancelAll()
        nm(c).notify(tag(true), RING_ID, incoming(c))
        val endAfter = x.getInt("endafter", 0)
        if (endAfter > 0) later.postDelayed({ end(c, "ended by the app itself") }, endAfter * 1000L)
        log("ring style=$style newid=$newId answer=${if (tg) "screen" else if (answerActivity) "activity" else "broadcast"} mic=$mic fail=$failLeft")
    }

    /** An outgoing call being dialled (matrix В10): the app's call in progress and its call audio, no ringing before it —
     *  as a messenger shows a call it places. */
    fun dial(c: Context, x: Bundle) {
        style = x.getString("style") ?: "callstyle"; name = x.getString("name") ?: "Test Caller"; speaker = false; newId = true
        later.removeCallbacksAndMessages(null); nm(c).cancelAll()
        audio(c, true); nm(c).notify(tag(false), CALL_ID, ongoing(c)); log("dialing")
    }

    /** A message, not a call (matrix Е7): a chat notification of the same app, on its message channel. */
    fun message(c: Context) {
        nm(c)
        val n = c.getSystemService(NotificationManager::class.java)
        if (n.getNotificationChannel(MSG) == null) n.createNotificationChannel(
            NotificationChannel(MSG, "Fake messages", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        n.notify(MSG_ID, Notification.Builder(c, MSG).setSmallIcon(android.R.drawable.sym_action_chat)
            .setCategory(Notification.CATEGORY_MESSAGE).addExtras(people("flipcheck:bench"))
            .setStyle(Notification.MessagingStyle(Person.Builder().setName("Me").build())
                .addMessage("Test message", System.currentTimeMillis(), person())).build())
        log("message")
    }

    /** Another caller rings at the same time, with buttons of its own. */
    fun ring2(c: Context) {
        nm(c).notify(RING2_ID, Notification.Builder(c, CH).setSmallIcon(android.R.drawable.sym_action_call)
            // a caller Do Not Disturb lets through (the bench's own, not the first call's)
            .setCategory(Notification.CATEGORY_CALL).addExtras(people("flipcheck:bench")).setOngoing(true).setFullScreenIntent(screen(c, "noop", 9), true)
            .setStyle(Notification.CallStyle.forIncomingCall(Person.Builder().setName("Second Caller").setImportant(true).build(),
                act(c, "decline2", 12), act(c, "answer2", 11))).build())
        log("ring2")
    }

    fun second(c: Context, what: String) { log(what); nm(c).cancel(RING2_ID) }

    /** Only the first call is declined; a second one goes on ringing. */
    fun declineFirst(c: Context) {
        if (nm(c).activeNotifications.none { it.id == RING2_ID }) { end(c, "DECLINE"); return }
        log("DECLINE"); nm(c).cancel(tag(true), RING_ID); CallScreen.close()
    }

    /** The app learns the caller's name a moment later and updates the same notification. */
    fun rename(c: Context, to: String) { name = to; nm(c).notify(tag(true), RING_ID, incoming(c)); log("renamed") }

    fun answer(c: Context, how: String) {
        if (failLeft > 0) { failLeft--; log("ANSWER ignored ($how)"); return }
        log("ANSWER ($how)")
        if (mic) MicService.start(c)
        CallScreen.close()
        if (noOngoing) { nm(c).cancelAll(); audio(c, true); return }
        // Call audio from the answer on, as every real messenger has: it leads the call's audio then (12-23 00:01: it
        // started only without a notification or on the speaker, so the bench never had a messenger that leads).
        audio(c, true)
        if (speaker) {   // a video call: audio on the speaker from the start and for good
            val am = c.getSystemService(android.media.AudioManager::class.java)
            am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { log("speaker: " + am.setCommunicationDevice(it)) }
        }
        if (repost) {
            nm(c).notify(REPOST_ID, Notification.Builder(c, SILENT).setSmallIcon(android.R.drawable.sym_action_call)
                .setCategory(Notification.CATEGORY_CALL).addExtras(people()).setOngoing(true).setFullScreenIntent(screen(c, "noop", 9), true)
                .setStyle(Notification.CallStyle.forIncomingCall(person(), act(c, "decline", 4), act(c, "answer", 5))).build())
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ nm(c).cancel(REPOST_ID) }, 2000)
        }
        if (newId) { nm(c).cancel(tag(true), RING_ID); nm(c).notify(tag(false), CALL_ID, ongoing(c)) }
        else nm(c).notify(tag(true), RING_ID, ongoing(c))   // same notification becomes the call
    }

    fun end(c: Context, what: String) {
        log(if (inCall) "$what (in call)" else what)
        if (speaker) try { c.getSystemService(android.media.AudioManager::class.java).clearCommunicationDevice() } catch (_: Exception) {}
        later.removeCallbacksAndMessages(null)
        audio(c, false); nm(c).cancelAll(); CallScreen.close(); TgScreen.close()
        c.stopService(Intent(c, MicService::class.java))
    }

    /** The ringing notification is withdrawn and posted again a moment later (the dialer, 12-17 10:57). */
    fun blink(c: Context) {
        nm(c).cancel(tag(true), RING_ID)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ nm(c).notify(tag(true), RING_ID, incoming(c)); log("blinked") }, 400)
    }

    /**
     * The call's audio, as a real messenger has it: MODE_IN_COMMUNICATION and call audio playing (silence here). Only
     * with the audio playing does Android take this app as the one leading the call, whose choice of device counts —
     * without it the bench saw the speaker go on where a real Telegram call stayed on the earpiece (2026-12-22 22:04).
     * With the microphone allowed, a call recording too (read and thrown away), as real calls have: while Flip Calls
     * leads the call audio it tells a call still going by that recording.
     */
    private var voice: android.media.AudioTrack? = null
    @Volatile private var callMic: android.media.AudioRecord? = null
    private fun audio(c: Context, on: Boolean) {
        if (inCall == on) return
        inCall = on
        val am = c.getSystemService(android.media.AudioManager::class.java)
        try { am.mode = if (on) android.media.AudioManager.MODE_IN_COMMUNICATION else android.media.AudioManager.MODE_NORMAL } catch (_: Exception) {}
        if (on) try {
            val frames = 3200   // 200 ms at 16 kHz, looped
            voice = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16_000).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(frames * 2).build()
                .also { it.write(ShortArray(frames), 0, frames); it.setLoopPoints(0, frames, -1); it.play() }
            log("call audio playing")
        } catch (e: Exception) { log("call audio failed: ${e.javaClass.simpleName}") }
        else voice?.let { v -> try { v.stop() } catch (_: Exception) {}; v.release(); voice = null }
        if (on && c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) try {
            val size = android.media.AudioRecord.getMinBufferSize(16_000, android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
            @Suppress("MissingPermission")
            val r = android.media.AudioRecord(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000,
                android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, size)
            r.startRecording(); callMic = r
            Thread { val b = ShortArray(size / 2); while (callMic === r) { if (r.read(b, 0, b.size) < 0) break } }.start()
            log("call mic recording")
        } catch (e: Exception) { log("call mic failed: ${e.javaClass.simpleName}") }
        else if (!on) callMic?.let { r -> callMic = null; try { r.stop() } catch (_: Exception) {}; r.release() }
    }

    private fun tag(ringing: Boolean) = if (style == "plain") (if (ringing) "AB12ringing_callCD34" else "AB12ongoing_callCD34") else null

    /** WhatsApp deletes its call channel between calls and makes the same one again. */
    fun channel(c: Context, there: Boolean) { if (there) nm(c) else c.getSystemService(NotificationManager::class.java).deleteNotificationChannel(CH) }

    private fun nm(c: Context): NotificationManager {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(
            NotificationChannel(CH, "Fake calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        if (nm.getNotificationChannel(LOCKED) == null) nm.createNotificationChannel(
            NotificationChannel(LOCKED, "Dialer-like calls", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        if (nm.getNotificationChannel(SILENT) == null) nm.createNotificationChannel(
            NotificationChannel(SILENT, "Silent", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        return nm
    }

    private fun act(c: Context, a: String, req: Int) = PendingIntent.getBroadcast(c, req,
        Intent(c, Act::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun screen(c: Context, a: String, req: Int) = PendingIntent.getActivity(c, req,
        Intent(c, AnswerActivity::class.java).setAction(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun person() = Person.Builder().setName(name).setImportant(true)
        .apply { if (avatar) setIcon(android.graphics.drawable.Icon.createWithAdaptiveBitmap(face())) }.build()

    /** The caller's picture: a round face of 160 px on transparency, as Telegram makes its callers' (photo_small). */
    private fun face(): android.graphics.Bitmap {
        val b = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFF2F80ED.toInt(); cv.drawCircle(80f, 80f, 80f, p)
        p.color = 0xFFFFFFFF.toInt(); cv.drawCircle(80f, 62f, 26f, p); cv.drawCircle(80f, 140f, 46f, p)
        return b
    }

    /** Who calls, for Do Not Disturb (who=NAME). */
    private fun people(w: String = who) = Bundle().apply { putStringArray(Notification.EXTRA_PEOPLE, arrayOf(w)) }

    private fun base(c: Context) = Notification.Builder(c, chan)
        .setSmallIcon(android.R.drawable.sym_action_call)
        .setCategory(Notification.CATEGORY_CALL).addExtras(people())
        .setOngoing(true)
        .setFullScreenIntent(if (tg) tgScreen(c, "show", 14) else if (ownScreen) own(c) else screen(c, "noop", 9), true)
        .apply { if (tg) setContentIntent(tgScreen(c, "show", 15)) }   // Telegram: both open its call screen ("voip")

    private fun tgScreen(c: Context, a: String, req: Int) = PendingIntent.getActivity(c, req,
        Intent(c, TgScreen::class.java).setAction(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun own(c: Context) = PendingIntent.getActivity(c, 10,
        Intent(c, CallScreen::class.java).putExtra("stay", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun incoming(c: Context): Notification {
        val answer = if (tg) tgScreen(c, "answer", 13) else if (answerActivity) screen(c, "answer", 1) else act(c, "answer", 1)
        val decline = act(c, "decline", 2)
        return if (style == "plain") base(c).setContentTitle(name).setContentText("Příchozí hlasový hovor")
            .apply { if (avatar) setLargeIcon(face()) }
            .addAction(Notification.Action.Builder(null, "Odmítnout", decline).build())
            .addAction(Notification.Action.Builder(null, "Přijmout", answer).build()).build()
        else base(c).setStyle(Notification.CallStyle.forIncomingCall(person(), decline, answer).setIsVideo(video)).build()
    }

    private fun ongoing(c: Context): Notification {
        val hangUp = act(c, "hangup", 3)
        return if (style == "plain") base(c).setContentTitle(name).setContentText("Probíhající hovor")
            .setUsesChronometer(true).addAction(Notification.Action.Builder(null, "Zavěsit", hangUp).build()).build()
        else base(c).setStyle(Notification.CallStyle.forOngoingCall(person(), hangUp)).setUsesChronometer(true).build()
    }
}

/**
 * The bench keeps the cover of the closed, unlocked phone lit between scenarios: its timeout of a few seconds locked the
 * phone before the next scenario began, and the unlocked ones were skipped (12-24 13:53). At most 30 s; let go at any
 * call, so that what holds the cover then is the call's own (Flip Calls' card, or its hold for the app's pop-up).
 */
object Lit {
    private var lock: android.os.PowerManager.WakeLock? = null
    @Suppress("DEPRECATION")
    fun set(c: Context, on: Boolean) {
        lock?.let { if (it.isHeld) it.release() }; lock = null
        if (!on) return
        lock = c.getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "testcaller:bench")?.apply { acquire(30_000L) }
        Caller.log("cover held lit for the bench")
    }
}

/** adb: am broadcast -n eu.coredo.flipcalls.testcaller/.Cmd --es do ring|cancel|answered [--es style plain] … */
class Cmd : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val d = i.getStringExtra("do")
        if (d in setOf("ring", "ring2", "dial", "blink", "tel_ring")) Lit.set(c, false)
        if (d != "tel_unregister") TestLine.lease(c)   // the bench is still at work: the line stays (if it is there)
        when (d) {
            "lit" -> Lit.set(c, i.getBooleanExtra("on", false))
            "ring" -> Caller.ring(c, i.extras ?: Bundle())
            "cancel" -> Caller.end(c, "caller hung up")
            "answered" -> Caller.answer(c, "elsewhere")
            "blink" -> Caller.blink(c)
            "ring2" -> Caller.ring2(c)
            "dial" -> Caller.dial(c, i.extras ?: Bundle())
            "message" -> Caller.message(c)
            "tel_register" -> TestLine.register(c)
            "tel_ring" -> TestLine.ring(c, i.getStringExtra("n")?.toIntOrNull() ?: 0, i.getStringExtra("from"))
            "tel_cancel" -> TestLine.cancel()
            "tel_earpiece" -> TestLine.earpiece()
            "tel_answer" -> TestLine.answer()
            // A string of Android itself, in the phone's language and in English: --es name emergency_call_dialog_number_for_display
            "sysstr" -> i.getStringExtra("name")?.let { n ->
                val r = android.content.res.Resources.getSystem(); val id = r.getIdentifier(n, "string", "android")
                val en = c.createConfigurationContext(android.content.res.Configuration(r.configuration).apply { setLocale(java.util.Locale.ENGLISH) }).resources
                Caller.log(if (id == 0) "sysstr $n: none" else "sysstr $n: '${r.getString(id)}' / '${en.getString(id)}'") }
            "tel_unregister" -> TestLine.unregister(c)
            "nochannel" -> Caller.channel(c, false)
            "channel" -> Caller.channel(c, true)
            "rename" -> Caller.rename(c, i.getStringExtra("name") ?: "Renamed")
        }
    }
}

class Act : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "answer" -> Caller.answer(c, "button")
            "decline" -> Caller.declineFirst(c)
            "answer2" -> Caller.second(c, "SECOND ANSWER")
            "decline2" -> Caller.second(c, "SECOND DECLINE")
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

/**
 * Stands for Telegram's LaunchActivity (12-18 12:57): one screen for the call screen ("show": its full-screen and tap
 * intent; over the lock screen only then, as Telegram's call window) and for Answer ("answer": handled at once in
 * onCreate / onNewIntent, shown or not, and starts the microphone service right away, as VoIPPreNotificationService
 * .answer does).
 */
class TgScreen : Activity() {
    companion object {
        private var open: java.lang.ref.WeakReference<TgScreen>? = null
        fun close() { open?.get()?.finish(); open = null }
    }
    private var shown = false
    private var wasThere = false
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); open = java.lang.ref.WeakReference(this); handle(intent) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); wasThere = true; handle(intent) }
    private fun handle(i: Intent) {
        when (i.action) {
            "show" -> {
                shown = true
                setShowWhenLocked(true); setTurnScreenOn(true)
                setContentView(android.widget.TextView(this).apply { text = "Test messenger: call screen (as Telegram)"; textSize = 28f })
                Caller.log("tg call screen shown")
            }
            "answer" -> { Caller.answer(this, "tg screen, shown=$shown, new=${!wasThere}"); if (!shown) finish() }
            // adb (am start -a idle, phone locked): the app was used before, its screen is alive and stopped — as
            // Telegram's LaunchActivity was at 12:57, so Answer reaches it through onNewIntent
            "idle" -> Caller.log("tg screen idle behind the lock screen")   // started on the locked phone: created, stopped
        }
    }
}

/** Stands for Telegram's VoIPService: a foreground service with the microphone, started as the call is answered. */
class MicService : android.app.Service() {
    companion object {
        fun start(c: Context) = try { c.startForegroundService(Intent(c, MicService::class.java)) }
            catch (e: Exception) { Caller.log("mic FGS start refused: ${e.javaClass.simpleName}") }
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("mic") == null)
            nm.createNotificationChannel(NotificationChannel("mic", "Test call microphone", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "mic").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Test call").build()
        try {
            startForeground(4, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            Caller.log("mic FGS allowed")
        } catch (e: SecurityException) {
            Caller.log("mic FGS DENIED: ${e.message?.substringBefore(" requires")?.take(90)}")
            stopSelf()
        }
        return START_NOT_STICKY
    }
}

/**
 * adb: am start -n eu.coredo.flipcalls.testcaller/.ClipActivity --es text … [--ez sensitive true]. Copies from the app in
 * front, as a person copying does (Android shows its copy panel only then; AirSync's clipboard service goes by that
 * panel). sensitive: marked as a password manager or a "Copy code" button marks it.
 */
class ClipActivity : Activity() {
    override fun onResume() {
        super.onResume()
        val clip = android.content.ClipData.newPlainText("test", intent.getStringExtra("text") ?: "test")
        val secret = intent.getBooleanExtra("sensitive", false)
        if (secret) clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
        Caller.log("copied in front (sensitive=$secret)")
        window.decorView.postDelayed({ finish() }, 400)
    }
}

/** Bound by Flip Calls while a test call rings, as it binds Telegram (KeepAwake): does nothing but say so. */
class Awake : android.app.Service() {
    override fun onBind(intent: Intent?): android.os.IBinder { Caller.log("kept awake"); return android.os.Binder() }
    override fun onUnbind(intent: Intent?): Boolean { Caller.log("let go"); return false }
}

/** The launcher entry (see the manifest): says what this app is, nothing else. */
class Home : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(android.widget.TextView(this).apply {
            text = "Test messenger: a stand-in messenger for the Flip Calls test bench (tools/flipcheck.sh). It makes no calls of its own."
            textSize = 18f; setPadding(48, 160, 48, 48)
        })
    }
}
