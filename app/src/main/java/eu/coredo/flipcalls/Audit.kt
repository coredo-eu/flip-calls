package eu.coredo.flipcalls

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.PrintWriter
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Executor
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The audit: a persistent record of what Flip Calls saw, decided and did, for checking real calls afterwards. One JSON
 * object per line, English, never a caller's name, number or any message text. About [Audit.MAX] records are kept in the
 * app's own files (the oldest dropped), across restarts. Read with
 *
 *     adb shell dumpsys activity service eu.coredo.flipcalls/.CallListener audit [sinceEpochMs]
 *
 * Not the journal the user sees ([EventLog]).
 *
 * Every record: `t` (epoch ms), `ev`. `key` is a short stand-in for the notification key, the same for the same key on
 * this install and not to be turned back ([AuditHash]; null: no call). Unknown is JSON null. Records are written when
 * something changes, not on every look: a repeated identical `notif` (its `posted` aside) or `card` decision is not
 * written again. Written and read on a thread of the audit's own, in the order they were made ([AuditLog]).
 *
 * `notif` — a call notification posted or updated:
 *  - `pkg` posting package; `as` the real app it imitates (test imitation only, else absent);
 *  - `key`, `id`, `ch` channel id (scrubbed, see [AuditChannel]);
 *  - `phase` INCOMING|ONGOING|ENDED|OTHER; `repost` true (only then present): an incoming-shaped repost of a call we
 *    answered, taken as the call in progress;
 *  - `ongoing`, `fgs`, `summary` (group summary), `cat` category or null;
 *  - `style` call|none; `fsi` activity|none; `posted` postTime;
 *  - `acts` [{`kind` activity|broadcast|service|fgservice|unknown, `sem` answer|decline|hangup|switch|other}].
 *
 * `gone` — a recorded notification removed: `key`, `reason` (the listener's removal reason, see [AuditJson.removal]).
 *
 * `env` — at every flip transition, before every `card` record, and when a display changes during a call:
 *  - `lid` closed|open|between|unknown; `lidClosed` true|false|null: what the app acts on (with hysteresis in between);
 *  - `angle`, `angleSrc` sensor|test; `inner`, `cover` ON|OFF|DOZE|DOZE_SUSPEND|UNKNOWN;
 *  - `locked`; `dnd` all|priority|none|alarms|unknown; `car`; `route` call audio device or null.
 *
 * `card` — our caller card: `key`, `action` show|hide|keep, `display` (display id, null if none), `reason`:
 *  - show: new, updated, reopen (tap on its notification), covered (another app's window came over the card of a ringing
 *    call: put back on top; `times` this ring), demo. `result` started|failed:<exception> (only that the start was asked
 *    for: `card_up` says it came up);
 *  - keep: unchanged, blink_grace (the ringing notification is gone for a moment), demo_card;
 *  - back_ignored: back (an edge swipe or the back key) on the card of a ringing call, which does nothing; `display`;
 *  - hide (also: not shown):
 *    card_off (setting), lid_open, lid_unknown, inner_lit (the inner display is lit on a flip that does not say open);
 *    with these `closed` (for the cover) and `innerLit`;
 *    dnd_hidden, stale_ring (rang too long: a leftover), another_call (the card is for another ringing call),
 *    car_screen (the phone app's own screen is on the cover), app_popup (`importance`), call_waiting_in_app (the phone
 *    app's, or a second call of a messenger beside its answered one that has no notification),
 *    handled (answered / declined by Flip Calls), call_in_progress, call_gone, telecom_disconnected (a messenger's
 *    ringing call ended in Android's call service, [SpeakerInCallService]), show_failed (`result`),
 *    answer_pressed, decline_pressed, card_call_gone, demo_button, button_no_service,
 *    service_start, service_stop, demo_hide, demo_timeout.
 *
 * `card_up` — the card screen really came up: `key`, `display`.
 *
 * `act` — something Flip Calls did, or tried: `key`, `what` answer|decline|end|speaker|earpiece|open_screen|silence|
 * switch_account, `by` open|close|card|volume|car|other, `result` sent|failed:<why>; `to` (speaker / earpiece: the audio
 * device, `app` when the call audio is given back to the app); `via` telecom (only then present): a call Android's call
 * service runs, routed through [SpeakerInCallService] (to then: speaker / bluetooth / earpiece). `result` asked_again:
 * the speaker after answering on the closed phone was still not heard after every look, and was asked for once more.
 *
 * `lead` — Flip Calls stops holding the call audio on the device it chose (after answering on the closed phone): `key`,
 * `why` no_call|other_call|let_go|give_up|call_over|opened. With let_go and give_up, what the rule was told
 * ([Decide.Held]: `onHeld`, `speaker`, `closed`, `speakerOk`, `voip`, `elsewhere`, `taken`, `sinceMs`, `askedMs`,
 * `recent`, `unheardMs`) and `lid`, `lit`, `route`. Not written when the hold ends because a device came or went.
 *
 * `flip` — the flip moved during a call: `key`, `edge` open|closed, `phase`, `policy` (what [FlipPolicy] says), `act`
 * NONE|ANSWER|DECLINE|HANG_UP|KEPT (what is done), `why` (null, or dnd_hidden, came_while_moving, emergency,
 * no_longer_ringing, no_longer_in_call, or the audio route that keeps the call).
 *
 * `test` — test mode: `on`, `lease` (ms), `why` command|lease_over|real_call.
 *
 * `envcheck` — one item of the environment check ([EnvCheck]): `item` self|permission|app|channel|channels|keep_awake, with
 * the fields of that item. The permission manage_ongoing_calls is also recorded at every start of the listener.
 */
object Audit {
    const val MAX = 3000
    private const val SLACK = 300
    private const val FILE = "audit.jsonl"
    private val thread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "audit").apply { isDaemon = true } }
    private var log: AuditLog? = null

    private fun log(c: Context): AuditLog = synchronized(this) {
        log ?: (c.applicationContext ?: c).let { app ->
            AuditLog(thread, { AuditRing(File(app.filesDir, FILE), MAX, SLACK) }, { AuditHash(secret(app)) },
                { Log.w("FlipCalls", "audit: ${it.javaClass.simpleName}") })
        }.also { log = it }
    }

    /** This install's own random secret for [AuditHash], made at the first record. Read and made on the audit thread. */
    @android.annotation.SuppressLint("ApplySharedPref")   // off the main thread; on disk before a record is made with it
    private fun secret(c: Context): ByteArray {
        val p = c.getSharedPreferences("flipcalls_audit", Context.MODE_PRIVATE)
        p.getString("secret", null)?.let { return Base64.getDecoder().decode(it) }
        val new = ByteArray(32).also { SecureRandom().nextBytes(it) }
        p.edit().putString("secret", Base64.getEncoder().encodeToString(new)).commit()
        return new
    }

    /**
     * Writes one record, later, on the audit thread; [then] gets its line there. Never throws: recording must not
     * disturb a call. [fields] must not change after the call.
     */
    fun add(c: Context, ev: String, vararg fields: Pair<String, Any?>, then: ((String) -> Unit)? = null) {
        try { log(c).add(System.currentTimeMillis(), ev, fields.toList(), then) }
        catch (e: Exception) { Log.w("FlipCalls", "audit: ${e.javaClass.simpleName}") }
    }

    /**
     * The records from [since] on, for `dumpsys`. A service's dump runs on the main thread: the records are not read
     * there but on the audit thread, after those still to be written, into a copy of dumpsys' own pipe, which dumpsys
     * reads until it is closed.
     */
    fun dump(c: Context, since: Long, fd: FileDescriptor?, writer: PrintWriter) {
        try {
            val out = ParcelFileDescriptor.dup(fd ?: throw IOException("no descriptor"))
            writer.flush()
            log(c).read(since) { lines ->
                ParcelFileDescriptor.AutoCloseOutputStream(out).bufferedWriter().use { w ->
                    lines().forEach { w.write(it); w.write("\n") } }
            }
        } catch (e: Exception) { writer.println("audit: cannot write (${e.javaClass.simpleName})") }
    }
}

/**
 * The records on their way to the ring, on [thread] only (one thread: the order of [add] is kept, a [read] sees every
 * record added before it). Nothing here runs on the caller's thread. Pure: covered by unit tests.
 */
class AuditLog(private val thread: Executor, ring: () -> AuditRing, hash: () -> AuditHash,
               private val failed: (Exception) -> Unit = {}) {
    private val ring by lazy(ring)
    private val hash by lazy(hash)

    fun add(t: Long, ev: String, fields: List<Pair<String, Any?>>, then: ((String) -> Unit)? = null) = run {
        val line = AuditJson.line(t, ev, fields, hash)
        ring.append(line)
        then?.invoke(line)
    }

    /** [sink] gets a way to read the lines; it is called even if reading fails, so that it can close what it holds. */
    fun read(since: Long, sink: (() -> List<String>) -> Unit) = run { sink { ring.lines(since) } }

    private fun run(task: () -> Unit) = thread.execute { try { task() } catch (e: Exception) { failed(e) } }
}

/** A notification key in a record: written as its [AuditHash], never as it is (it holds the app's tag). */
data class AuditKey(val raw: String?)

/**
 * A channel id in a record. Call channels are plain names with a short counter; an app may make other channels per chat,
 * with a number or an address in the id: long digit runs become "#", an id that is no plain name its [AuditHash].
 */
data class AuditChannel(val raw: String?)

/** A short stand-in for a string that must not be written: HMAC-SHA256 under this install's secret, 48 bits of it. */
class AuditHash(secret: ByteArray) {
    private val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }

    @Synchronized fun of(s: String): String =
        mac.doFinal(s.toByteArray()).take(6).joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
}

/**
 * The last [max] lines in [file]. Appends; once [slack] lines over, rewrites the file with the last [max] (through a
 * second file, so that a process killed meanwhile loses nothing). A line cut short by such a death is left out.
 */
class AuditRing(private val file: File, private val max: Int, private val slack: Int) {
    private var count = -1   // lines in the file; -1: not looked yet

    @Synchronized fun append(line: String) {
        if (count < 0) {
            val text = if (file.exists()) file.readText() else ""
            if (text.isNotEmpty() && !text.endsWith('\n')) file.appendText("\n")
            count = if (file.exists()) file.useLines { it.count() } else 0
        }
        file.appendText(line + "\n")
        if (++count > max + slack) compact()
    }

    /** The records kept, oldest first, from [since] (epoch ms) on. */
    @Synchronized fun lines(since: Long = 0L): List<String> =
        if (!file.exists()) emptyList()
        else file.readLines().filter { it.startsWith("{") && it.endsWith("}") }.takeLast(max)
            .filter { since <= 0L || (AuditJson.time(it) ?: 0L) >= since }

    private fun compact() {
        val keep = file.readLines().takeLast(max)
        val next = File(file.path + ".new")
        next.writeText(keep.joinToString("") { it + "\n" })
        next.renameTo(file)
        count = keep.size   // also if the rename failed: tried again [slack] records on, not at every one
    }
}

/** Which values changed: a record is written only when what it says is new. */
class Changes {
    private val last = HashMap<String, String>()
    operator fun contains(slot: String) = slot in last
    operator fun get(slot: String): String? = last[slot]
    fun isNew(slot: String, value: String): Boolean = last.put(slot, value) != value
    fun forget(slot: String) { last.remove(slot) }
    fun retain(slots: Set<String>) { last.keys.retainAll(slots) }
    fun clear() = last.clear()
}

/** Which `card` decisions are news: per call, a repeated one is not; neither is "unchanged" right after a show. */
class CardLog {
    private val said = Changes()

    /** True if this decision for [key] is to be written. A show is always written: the screen was started again. */
    fun news(key: String?, action: String, reason: String, display: Int?, result: String? = null): Boolean {
        val slot = key.orEmpty()
        if (action == "keep" && reason == "unchanged" && said[slot]?.startsWith("show|") == true) return false
        // A hide's display is the card's that was taken away: the same decision once it is gone.
        val where = display.takeUnless { action == "hide" }
        return said.isNew(slot, "$action|$reason|$where|$result") || action == "show"
    }

    /** Calls no longer there are forgotten: the next one under the same key is recorded anew. */
    fun retain(keys: Set<String>) = said.retain(keys + "")
    fun clear() = said.clear()
}

/** The records' text: pure, covered by unit tests. */
object AuditJson {
    fun line(t: Long, ev: String, fields: List<Pair<String, Any?>>, hash: AuditHash): String =
        value(linkedMapOf<String, Any?>("t" to t, "ev" to ev).apply { fields.forEach { put(it.first, it.second) } }, hash)

    private fun value(v: Any?, hash: AuditHash): String = when (v) {
        null -> "null"
        is Boolean, is Int, is Long -> v.toString()
        is Float -> if (v.isNaN() || v.isInfinite()) "null" else v.toString()
        is Double -> if (v.isNaN() || v.isInfinite()) "null" else v.toString()
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { quote(it.key.toString()) + ":" + value(it.value, hash) }
        is Iterable<*> -> v.joinToString(",", "[", "]") { value(it, hash) }
        is AuditKey -> v.raw?.let { quote(hash.of(it)) } ?: "null"
        is AuditChannel -> v.raw?.let { quote(channel(it, hash)) } ?: "null"
        else -> quote(v.toString())
    }

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' || c == '\u2028' || c == '\u2029' -> append(String.format(Locale.ROOT, "\\u%04x", c.code))
            else -> append(c)
        }
        append('"')
    }

    /** The `t` of a line written by [line]. */
    fun time(line: String): Long? = line.removePrefix("{\"t\":").substringBefore(',').toLongOrNull()

    private val PLAIN_ID = Regex("[A-Za-z0-9_.\\-]{1,64}")
    private val LONG_NUMBER = Regex("\\d{5,}")

    private fun channel(id: String, hash: AuditHash) =
        if (PLAIN_ID.matches(id)) LONG_NUMBER.replace(id, "#") else "other:${hash.of(id)}"

    /** What of a `notif` record makes it news: everything but when it was posted (a repost that changes nothing). */
    fun signature(fields: List<Pair<String, Any?>>): String = fields.filterNot { it.first == "posted" }.toString()

    /** A notice that a call was missed, by its tag or channel. */
    fun missed(s: CallModel.Snapshot) = "missed" in CallModel.norm(s.tag) || "missed" in CallModel.norm(s.channel)

    /** The `phase` of a `notif` record: what [CallModel] made of it ([c]), else a call that is over, or no call. */
    fun phase(s: CallModel.Snapshot, c: CallModel.Call?, all: List<CallModel.Snapshot>, now: Long): String {
        c?.let { return it.phase.name }
        if (missed(s)) return "ENDED"
        val tag = CallModel.norm(s.tag)
        val rang = s.fullScreen || "ringing" in tag || "incoming" in tag
        return if (rang && CallModel.ringOver(s, all, now)) "ENDED" else "OTHER"
    }

    /** What a button does: by the call-style intent it is ([role]), else by its label. The label is not recorded. */
    fun sem(label: String, role: String? = null): String = role ?: when {
        CallModel.isAnswer(label) -> "answer"
        CallModel.isDecline(label) -> "decline"
        CallModel.isHangUp(label) -> "hangup"
        CallModel.isSwitch(label) -> "switch"
        else -> "other"
    }

    data class Button(val kind: String, val sem: String)

    /** The fields of a `notif` record: nothing of the caller is taken from [s], only its app, channel and tag's shape. */
    fun notif(s: CallModel.Snapshot, posted: String, id: Int, phase: String, repost: Boolean, ongoing: Boolean,
              fgs: Boolean, summary: Boolean, category: String?, buttons: List<Button>): List<Pair<String, Any?>> =
        buildList {
            add("pkg" to posted)
            if (s.pkg != posted) add("as" to s.pkg)
            add("key" to AuditKey(s.key)); add("id" to id); add("ch" to AuditChannel(s.channel)); add("phase" to phase)
            if (repost) add("repost" to true)
            add("ongoing" to ongoing); add("fgs" to fgs); add("summary" to summary); add("cat" to category)
            add("style" to if (s.callStyleType != null) "call" else "none")
            add("acts" to buttons.map { linkedMapOf("kind" to it.kind, "sem" to it.sem) })
            add("fsi" to if (s.fullScreen) "activity" else "none")
            add("posted" to s.postTime)
        }

    /** NotificationListenerService.REASON_* by number. */
    private val REMOVAL = listOf("click", "cancel", "cancel_all", "error", "package_changed", "user_stopped",
        "package_banned", "app_cancel", "app_cancel_all", "listener_cancel", "listener_cancel_all",
        "group_summary_canceled", "group_optimization", "package_suspended", "profile_turned_off", "unautobundled",
        "channel_banned", "snoozed", "timeout", "channel_removed", "clear_data", "assistant_cancel", "lockdown")

    fun removal(reason: Int): String = REMOVAL.getOrNull(reason - 1) ?: "reason_$reason"

    /** Display.STATE_* */
    fun display(state: Int?): String = when (state) { 1 -> "OFF"; 2, 5, 6 -> "ON"; 3 -> "DOZE"; 4 -> "DOZE_SUSPEND"; else -> "UNKNOWN" }

    /** NotificationListenerService.INTERRUPTION_FILTER_* */
    fun dnd(filter: Int): String = when (filter) { 1 -> "all"; 2 -> "priority"; 3 -> "none"; 4 -> "alarms"; else -> "unknown" }

    /** AudioDeviceInfo.TYPE_* of a call audio device. */
    fun route(type: Int?): String? = when (type) {
        null -> null
        1 -> "earpiece"; 2, 24 -> "speaker"; 3 -> "wired_headset"; 4 -> "wired_headphones"; 7 -> "bluetooth_sco"
        8 -> "bluetooth_a2dp"; 11 -> "usb_device"; 21 -> "bus"; 22 -> "usb_headset"; 23 -> "hearing_aid"
        26 -> "ble_headset"; 27 -> "ble_speaker"
        else -> "type_$type"
    }
}
