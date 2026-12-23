package eu.coredo.flipcalls

/**
 * Whose picture goes on the card: only one that is surely of the caller.
 *
 * Why (2026-12-22 22:04): a Telegram caller who is not in the contacts got the photo of a contact with the same name.
 * Telegram's own picture of the caller (106 px) was there, but the contact found by name had a larger one (288 px), and
 * the larger won. A name is no identity: two people share it, and an app shows its own name for someone not in the
 * contacts.
 *
 *  1. Sure: the app's own picture of the caller (the call's person icon, its large icon) and a contact the call itself
 *     links to (the person's link: tel:, mailto:, a contact — Signal, the phone app). Both are this caller; the sharper
 *     one wins.
 *  2. Only when the call has neither: the one contact with exactly this name that is on the calling app too — the app
 *     keeps its own entry in that contact (WhatsApp, Telegram, Signal sync theirs). For the phone app, whose names are
 *     the contacts' own, the one contact with exactly this name.
 *  3. Else none: no face is better than someone else's.
 */
object PhotoPick {
    enum class Source(val word: String) { APP("app"), LINK("contact link"), NAME_ON_APP("same name, on the app"), NAME("same name") }

    /** Sizes in pixels of what was found (null: nothing there); where the card's picture comes from, or null. */
    fun pick(app: Long?, link: Long?, nameOnApp: Long?, name: Long?, phoneApp: Boolean): Source? = when {
        app != null || link != null -> if ((link ?: -1) > (app ?: -1)) Source.LINK else Source.APP
        nameOnApp != null -> Source.NAME_ON_APP
        phoneApp && name != null -> Source.NAME
        else -> null
    }
}
