package eu.coredo.flipcalls

import java.util.Locale

/**
 * Recognising a messenger's call notification — pure logic, no Android types, covered by unit tests.
 *
 * Signals, strongest first, so that it keeps working for any messenger, any number of accounts and any UI language:
 *  1. Notification.CallStyle (Telegram, Signal, newer WhatsApp): call type and the answer / decline / hang-up
 *     intents are explicit.
 *  2. Structure: category "call", a full-screen intent, an ongoing flag, the app's tag ("…ringing_call…",
 *     "…ongoing_call…", "…missed_call…" in WhatsApp), an account shown as "[…]" in the title or a channel for
 *     inactive accounts, whether a button opens a screen.
 *  3. Button labels in many languages — only to tell buttons apart, never alone to decide that something is a call.
 * A guess that would press the wrong button is never made: a button whose label means "decline" is never pressed
 * as "answer", and the reverse.
 */
object CallModel {
    enum class Phase { INCOMING, ONGOING }

    /** NORMAL: can be answered here. OTHER_ACCOUNT: rings for an account that is not the active one — no Answer
     *  button; the app offers "switch account" instead (WhatsApp with two accounts). */
    enum class Kind { NORMAL, OTHER_ACCOUNT }

    data class Action(val label: String, val opensScreen: Boolean)

    /** What a notification looks like, without names or text beyond what is needed to find the caller. */
    data class Snapshot(
        val pkg: String,
        val key: String,
        val tag: String? = null,
        val channel: String? = null,
        val category: String? = null,
        val ongoing: Boolean = false,
        val fullScreen: Boolean = false,
        /** Notification.CallStyle call type; null when the notification is not a CallStyle. 0 = unknown. */
        val callStyleType: Int? = null,
        val hasAnswerIntent: Boolean = false,
        val hasDeclineIntent: Boolean = false,
        val hasHangUpIntent: Boolean = false,
        val actions: List<Action> = emptyList(),
        val title: String? = null,
        val text: String? = null,
        val personName: String? = null,
        val postTime: Long = 0,
        /** The notification itself says it is a video call (CallStyle). */
        val video: Boolean = false,
        /** Set for a test imitation of [pkg], which belongs apart from it ([Identity.owner]). */
        val apart: String? = null,
    ) {
        /** Which notifications belong together: the app's own, a test imitation of it on its own. */
        val owner get() = apart ?: pkg
    }

    /** Which button does what: [STYLE] = the CallStyle intent, a number = index of the notification button, null = none. */
    data class Call(
        val snapshot: Snapshot,
        val phase: Phase,
        val kind: Kind,
        val answer: Int? = null,
        val decline: Int? = null,
        val hangUp: Int? = null,
        val switchAccount: Int? = null,
    ) {
        val key get() = snapshot.key
        val pkg get() = snapshot.pkg
    }

    const val STYLE = -1
    const val CALL_TYPE_INCOMING = 1
    const val CALL_TYPE_ONGOING = 2
    const val CALL_TYPE_SCREENING = 3

    /** A plain (non-CallStyle) ringing notification older than this is a leftover, not a ringing call. */
    const val RING_MAX_MS = 90_000L

    // Labels, lower case; matched as prefixes. Several languages, so it does not hinge on the phone's or app's language.
    private val ANSWER = listOf(
        "answer", "accept", "pick up", "přijmout", "prijmout", "odpovědět", "odpovedet", "prijať", "prijat",
        "ответить", "принять", "відповісти", "прийняти", "annehmen", "odbierz", "rispondi", "accetta",
        "responder", "contestar", "aceptar", "atender", "répondre", "repondre", "accepter", "opnemen", "aannemen",
    )
    private val DECLINE = listOf(
        "decline", "reject", "ignore", "dismiss", "odmítnout", "odmitnout", "ignorovat", "odmietnuť", "odmietnut",
        "отклонить", "сбросить", "игнорировать", "відхилити", "ablehnen", "ignorieren", "odrzuć", "odrzuc",
        "rifiuta", "ignora", "rechazar", "recusar", "refuser", "ignorer", "weigeren", "negeren",
    )
    private val HANG_UP = listOf(
        "hang up", "end call", "end", "leave", "zavěsit", "zavesit", "ukončit", "ukoncit", "zložiť", "zlozit",
        "завершить", "положить трубку", "покинуть", "завершити", "auflegen", "beenden", "rozłącz", "rozlacz",
        "zakończ", "zakoncz", "riaggancia", "termina", "colgar", "finalizar", "raccrocher", "terminer", "ophangen",
    )
    private val SWITCH = listOf(
        "switch", "přepnout", "prepnout", "prepnúť", "prepnut", "переключ", "перейти", "wechseln", "przełącz",
        "przelacz", "cambia", "changer",
    )
    // "Voice call from <name>" in several languages: the caller follows the last of these words.
    private val FROM = listOf(
        "od uživatele", "od užívateľa", "from", "от", "від", "von", "od", "da", "de", "van",
    )

    fun norm(s: String?) = s?.trim()?.lowercase(Locale.ROOT).orEmpty()
    fun isAnswer(label: String) = norm(label).let { l -> ANSWER.any { l.startsWith(it) } } && !isDecline(label)
    fun isDecline(label: String) = norm(label).let { l -> DECLINE.any { l.startsWith(it) } }
    fun isHangUp(label: String) = norm(label).let { l -> HANG_UP.any { l == it || l.startsWith("$it ") } }
    fun isSwitch(label: String) = norm(label).let { l -> SWITCH.any { l.startsWith(it) } }

    /** "[+420 …]" or "[Work]": the app shows which of its accounts is meant, not who calls. */
    fun isAccountTitle(title: String?) = title != null && Regex("^\\s*\\[.+]\\s*$").matches(title)

    /**
     * The call this notification stands for, or null if it is not a call (or a leftover of one).
     * [all] are the other notifications of the same moment (to spot a newer missed-call notice); [now] in ms.
     */
    fun classify(s: Snapshot, all: List<Snapshot>, now: Long): Call? {
        s.callStyleType?.let { type -> return fromCallStyle(s, type) }

        val callLike = s.category == "call" || s.fullScreen || s.ongoing
        if (!callLike) return null
        val labels = s.actions.map { it.label }
        val tag = norm(s.tag)
        if ("missed" in tag) return null

        val answer = labels.indexOfFirst(::isAnswer).takeIf { it >= 0 }
        val decline = labels.indexOfFirst(::isDecline).takeIf { it >= 0 }
        val hangUp = labels.indexOfFirst(::isHangUp).takeIf { it >= 0 && it != decline }
        val switch = labels.indexOfFirst(::isSwitch).takeIf { it >= 0 }
        val otherAccount = answer == null &&
            (isAccountTitle(s.title) || "inactive_account" in norm(s.channel) ||
                (switch != null && "ringing" in tag))

        val ringingHint = "ringing" in tag || "incoming" in tag || s.fullScreen
        val ongoingHint = "ongoing" in tag || hangUp != null
        val phase = when {
            answer != null || otherAccount -> Phase.INCOMING
            ringingHint && !ongoingHint -> Phase.INCOMING
            ongoingHint -> Phase.ONGOING
            else -> return null
        }
        if (phase == Phase.INCOMING && ringOver(s, all, now)) return null

        if (otherAccount) {
            // Ignore / Switch account. "Switch" is the one that opens a screen or says so; the other one declines.
            val sw = switch ?: s.actions.indexOfFirst { it.opensScreen && !isDecline(it.label) }.takeIf { it >= 0 }
            val dec = decline ?: s.actions.indices.firstOrNull { it != sw && !isAnswer(labels[it]) }
            return Call(s, phase, Kind.OTHER_ACCOUNT, decline = dec, switchAccount = sw)
        }
        if (phase == Phase.ONGOING) return Call(s, phase, Kind.NORMAL, hangUp = hangUp)

        // Ringing. Labels first; with exactly two unknown buttons the Android convention is Decline, Answer —
        // but never press a button whose label says the opposite.
        var a = answer
        var d = decline
        if (s.actions.size == 2) {
            if (a == null && d != 1) a = 1
            if (d == null && a != 0) d = 0
        }
        return Call(s, phase, Kind.NORMAL, answer = a, decline = d)
    }

    private fun fromCallStyle(s: Snapshot, type: Int): Call? {
        val phase = when {
            type == CALL_TYPE_INCOMING || type == CALL_TYPE_SCREENING -> Phase.INCOMING
            type == CALL_TYPE_ONGOING -> Phase.ONGOING
            s.hasAnswerIntent -> Phase.INCOMING
            s.hasHangUpIntent -> Phase.ONGOING
            else -> return null
        }
        return if (phase == Phase.INCOMING) Call(s, phase, Kind.NORMAL,
            answer = if (s.hasAnswerIntent) STYLE else null,
            decline = if (s.hasDeclineIntent || s.hasHangUpIntent) STYLE else null)
        else Call(s, phase, Kind.NORMAL,
            hangUp = if (s.hasHangUpIntent) STYLE else s.actions.indexOfFirst { isHangUp(it.label) }.takeIf { it >= 0 })
    }

    /** A plain ringing notification is a leftover once a newer missed-call notice of the app exists, or after a while. */
    fun ringOver(s: Snapshot, all: List<Snapshot>, now: Long): Boolean {
        if (s.postTime > 0 && now - s.postTime > RING_MAX_MS) return true
        return all.any { it.owner == s.owner && it.key != s.key && "missed" in norm(it.tag) && it.postTime >= s.postTime }
    }

    /**
     * The caller's name. The CallStyle person or the title — unless the title is an account marker "[…]"; then
     * the text ("Voice call from Jane Doe"): a contact name at its end if [isContact] knows one, else the words
     * after "from" in any of several languages, else the whole text. [unknown] (already translated) if there is nothing at all.
     */
    fun callerName(s: Snapshot, kind: Kind, unknown: String = "", isContact: (String) -> Boolean = { false }): String {
        s.personName?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        val title = s.title?.trim().orEmpty()
        if (kind == Kind.NORMAL && title.isNotEmpty() && !isAccountTitle(title)) return title
        val text = s.text?.trim().orEmpty()
        if (text.isEmpty()) return title.trim('[', ']', ' ').ifEmpty { unknown }
        val words = text.split(Regex("\\s+"))
        for (n in minOf(4, words.size - 1) downTo 1) {
            val tail = words.takeLast(n).joinToString(" ")
            if (isContact(tail)) return tail
        }
        val lower = text.lowercase(Locale.ROOT)
        // The longest, most specific phrase first, its first occurrence: "od uživatele Maria de la Cruz" → "Maria de la Cruz".
        for (w in FROM.sortedByDescending { it.length }) {
            val end = Regex("(?:^|\\s)${Regex.escape(w)}\\s+").find(lower)?.range?.last ?: continue
            text.substring(end + 1).trim().takeIf { it.isNotEmpty() }?.let { return it }
        }
        return text
    }

    /** Who [s] says is calling, to tell a call posted anew from another call; null if it names nobody. */
    fun caller(s: Snapshot, kind: Kind): String? = norm(callerName(s, kind)).takeIf { it.isNotEmpty() }

    /** Whether two calls may be from one caller ([caller]): the same name, or one of them unnamed. */
    fun sameCaller(a: String?, b: String?): Boolean = a == null || b == null || a == b

    /** The account the call is for, from a title like "[+420 …]". */
    fun accountOf(s: Snapshot) = s.title?.takeIf(::isAccountTitle)?.trim()?.trim('[', ']')?.trim()

    fun isVideo(s: Snapshot) = s.video || listOf("video", "vidéo", "vídeo", "wideo", "видео", "відео").any { it in norm(s.text) || it in norm(s.channel) }

    /**
     * Which call to follow. A call in progress always wins over a ringing one (after answering, Telegram shows the
     * call in a separate notification while the ringing one may still linger). Within the same phase [currentKey]
     * is kept while it is there, so the screen and its buttons never jump to another call; else the newest.
     * [acting]: the call the flip is being applied to right now — still the one to follow, though already handled
     * (2026-12-18: with two calls ringing, opening switched to the other one and answered neither).
     */
    fun pick(calls: List<Call>, currentKey: String?, handled: Set<String> = emptySet(), acting: String? = null,
             lastAnswered: String? = null): Call? {
        for (phase in listOf(Phase.ONGOING, Phase.INCOMING)) {
            var same = calls.filter { it.phase == phase }
            // A ringing call we already answered / declined / ended yields to any other ringing call (13:41: a hung-up
            // Telegram call still lingering hid a new WhatsApp call for 2 s).
            if (phase == Phase.INCOMING) same = same.filter { it.key !in handled || it.key == acting }.ifEmpty { same }
            // Two calls in progress: the one of the app answered last ([lastAnswered]) is the call the user is on — one
            // answered from the card while another went on (review 2026-12-23). Its screen, speaker and flip follow it.
            if (phase == Phase.ONGOING) same.filter { it.snapshot.owner == lastAnswered }.takeIf { it.isNotEmpty() }?.let { s ->
                return s.firstOrNull { it.key == currentKey } ?: s.maxByOrNull { it.snapshot.postTime } }
            if (same.isNotEmpty()) return same.firstOrNull { it.key == currentKey } ?: same.maxByOrNull { it.snapshot.postTime }
        }
        return null
    }

    /**
     * A new call ringing in another app while [current] is in progress (kept on Bluetooth with the flip closed, say).
     * Only another app: the same app's ringing notification may be a leftover of the very call that was answered.
     */
    fun waiting(calls: List<Call>, current: Call?, handled: Set<String>): Call? =
        if (current?.phase != Phase.ONGOING) null
        else calls.filter { it.phase == Phase.INCOMING && it.snapshot.owner != current.snapshot.owner && it.key !in handled }
            .maxByOrNull { it.snapshot.postTime }
}
