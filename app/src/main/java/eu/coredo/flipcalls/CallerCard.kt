package eu.coredo.flipcalls

import android.Manifest
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import android.view.Display

/**
 * "Who is calling" on the closed (locked) phone, without revealing any other notification.
 *
 * Android hides notification content on the lock screen ("sensitive content" off), the caller's name in WhatsApp /
 * Telegram / Signal call notifications included. A notification listener still sees the original, so while a call
 * rings on a closed flip this shows:
 *  1. [CardActivity] — a full-screen incoming-call screen started straight on the cover display, over the lock screen,
 *     with the caller's photo, name, the app and Answer / Decline;
 *  2. a call notification marked PUBLIC with the same name and buttons, as a quiet backup on the lock screen; it
 *     pops up as a heads-up card only if the full-screen screen did not come up.
 * Removed as soon as the call is answered, declined, missed, or the flip is opened. Nothing leaves the phone;
 * the event log never gets names.
 */
object CallerCard {
    data class Info(
        val pkg: String,
        val app: String,
        val name: String,
        val photo: Bitmap?,          // best picture found, full resolution as given
        val video: Boolean = false,
        val demo: Boolean = false,
        val note: String? = null,    // replaces "Incoming call" under the name
        val canAnswer: Boolean = true,
        val key: String? = null,     // the call's notification key: buttons act only on that call
        val screen: Boolean = true,  // full-screen on the closed flip; false = a call notification on the open phone
        val cover: Boolean = true,   // the screen goes on the cover display; false = the inner one (open, locked)
        val since: Long = SystemClock.elapsedRealtime(),
    )

    private const val CHANNEL_QUIET = "caller_card_quiet"   // while the full-screen screen is up
    private const val CHANNEL_ALERT = "caller_card"         // heads-up backup when it is not
    private const val ID = 7001
    private const val BACKUP_AFTER_MS = 1500L
    const val ACTION_ANSWER = "eu.coredo.flipcalls.ANSWER"
    const val ACTION_DECLINE = "eu.coredo.flipcalls.DECLINE"

    @Volatile var current: Info? = null
        private set
    @Volatile var screenShown = false   // set by CardActivity once it is on screen
    private val main = Handler(Looper.getMainLooper())

    /** Brand colour of the calling app. */
    fun color(pkg: String): Int = when {
        pkg.startsWith("org.thoughtcrime") -> 0xFF3A76F0.toInt()
        pkg.startsWith("org.telegram") -> 0xFF2AABEE.toInt()
        pkg.startsWith("com.whatsapp") -> 0xFF25D366.toInt()
        pkg == "com.viber.voip" -> 0xFF7360F2.toInt()
        pkg in CallListener.PHONE -> 0xFF1A73E8.toInt()
        else -> 0xFF1E88E5.toInt()
    }

    // ---- caller info --------------------------------------------------------------------------------------------

    /** Name, picture and call type from the calling app's own (unredacted) notification, then from Contacts. */
    @Suppress("DEPRECATION")
    fun infoFrom(ctx: Context, call: CallModel.Call, n: Notification, screen: Boolean): Info {
        val x = n.extras
        val pkg = call.pkg
        val s = call.snapshot
        val person = if (Build.VERSION.SDK_INT >= 33) x.getParcelable("android.callPerson", Person::class.java)
            else x.getParcelable("android.callPerson") as? Person
        val name = CallModel.callerName(s, call.kind, ctx.getString(R.string.unknown_caller)) { hasContact(ctx, it) }
            .ifBlank { x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty() }
            .ifBlank { ctx.getString(R.string.unknown_number) }
        val video = x.getBoolean("android.callIsVideo") || CallModel.isVideo(s)
        val other = call.kind == CallModel.Kind.OTHER_ACCOUNT
        val note = if (other) CallModel.accountOf(s)?.let { ctx.getString(R.string.note_account, it) } ?: ctx.getString(R.string.note_other_account) else null
        val canAnswer = !other && call.answer != null
        if (other) return Info(pkg, CallListener.appName(ctx, pkg), name, contactPhoto(ctx, null, name), video, note = note,
            canAnswer = false, key = call.key, screen = screen)

        // Pictures the app put into the notification; the largest wins.
        val icons = listOfNotNull(
            person?.icon,
            n.getLargeIcon(),
            if (Build.VERSION.SDK_INT >= 33) x.getParcelable(Notification.EXTRA_LARGE_ICON_BIG, Icon::class.java)
                else x.getParcelable(Notification.EXTRA_LARGE_ICON_BIG) as? Icon,
        )
        val fromApp = icons.mapNotNull { bitmap(ctx, it) }.maxByOrNull { it.width * it.height }
        // Contacts usually have a sharper photo (up to 720 px) — use it if the app's is small or missing.
        val fromContacts = if (fromApp == null || fromApp.width < 400) contactPhoto(ctx, person, name) else null
        val photo = listOfNotNull(fromApp, fromContacts).maxByOrNull { it.width * it.height }
        // Where the picture came from (no names), so a missing photo can be traced: icon kinds, sizes, contact match.
        fun kind(i: Icon?): Any = when (i?.type) { null -> Msg(R.string.word_none); Icon.TYPE_BITMAP -> "bitmap"; Icon.TYPE_ADAPTIVE_BITMAP -> "adaptive"
            Icon.TYPE_URI, Icon.TYPE_URI_ADAPTIVE_BITMAP -> "uri"; Icon.TYPE_RESOURCE -> "res"; else -> Msg(R.string.log_icon_type, i.type) }
        EventLog.add(ctx, R.string.log_photo, CallListener.appRef(pkg), kind(person?.icon),
            person?.icon?.let { i -> bitmap(ctx, i)?.let { " ${it.width}px" } ?: Msg(R.string.log_photo_not_opened) } ?: "",
            kind(n.getLargeIcon()), Msg(if (person?.uri != null) R.string.word_present else R.string.word_absent),
            Msg(if (n.shortcutId != null) R.string.word_present else R.string.word_absent),
            fromContacts?.let { "${it.width}px" } ?: Msg(R.string.word_none),
            photo?.let { "${it.width}px" } ?: Msg(R.string.log_photo_none))
        return Info(pkg, CallListener.appName(ctx, pkg), name, photo, video, canAnswer = canAnswer, key = call.key, screen = screen)
    }

    private fun bitmap(ctx: Context, icon: Icon): Bitmap? = try {
        when (val d = icon.loadDrawable(ctx)) {
            null -> null
            is BitmapDrawable -> d.bitmap
            else -> {
                val w = d.intrinsicWidth.takeIf { it > 0 } ?: 256
                val h = d.intrinsicHeight.takeIf { it > 0 } ?: 256
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> d.setBounds(0, 0, w, h); d.draw(Canvas(b)) }
            }
        }
    } catch (_: Exception) { null }   // e.g. a content:// avatar this app may not read

    /** A contact with exactly this name exists (to find the caller's name inside a sentence). */
    fun hasContact(ctx: Context, name: String): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            ctx.contentResolver.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts._ID),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} = ?", arrayOf(name), null)?.use { it.count > 0 } == true
        } catch (_: Exception) { false }
    }

    /** Photo of the contact by the call's person link (phone / e-mail / contact) or by exact name. Needs READ_CONTACTS. */
    fun contactPhoto(ctx: Context, person: Person?, name: String): Bitmap? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val cr = ctx.contentResolver
        return try {
            val uri = person?.uri?.let(Uri::parse)
            val id: Long? = when {
                uri?.scheme == "tel" -> cr.query(
                    Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(uri.schemeSpecificPart)),
                    arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else null }
                uri?.scheme == "mailto" -> cr.query(
                    Uri.withAppendedPath(ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI, Uri.encode(uri.schemeSpecificPart)),
                    arrayOf(ContactsContract.CommonDataKinds.Email.CONTACT_ID), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else null }
                uri?.authority == ContactsContract.AUTHORITY -> ContactsContract.Contacts.lookupContact(cr, uri)
                    ?.let { cr.query(it, arrayOf(ContactsContract.Contacts._ID), null, null, null)?.use { c -> if (c.moveToFirst()) c.getLong(0) else null } }
                else -> null
            } ?: cr.query(ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts._ID),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} = ? AND ${ContactsContract.Contacts.PHOTO_ID} IS NOT NULL",
                arrayOf(name), null)?.use { if (it.count == 1 && it.moveToFirst()) it.getLong(0) else null }   // only an unambiguous name
            id ?: return null
            ContactsContract.Contacts.openContactPhotoInputStream(cr,
                ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, id), true)?.use(BitmapFactory::decodeStream)
        } catch (_: Exception) { null }
    }

    // ---- show / hide --------------------------------------------------------------------------------------------

    fun show(ctx: Context, info: Info) {
        if (current != null && current?.cover != info.cover) CardActivity.closeAll()   // moving to the other display
        current = info
        screenShown = false
        main.removeCallbacksAndMessages(null)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        channels(ctx, nm)
        if (!info.screen) {   // open phone: a regular call notification standing in for the app's hidden one
            post(ctx, nm, info, CHANNEL_ALERT)
            CardActivity.closeAll()
            return
        }
        post(ctx, nm, info, CHANNEL_QUIET)
        openScreen(ctx)
        // Backup: if the full-screen screen did not appear, pop the card up as a heads-up notification.
        main.postDelayed({
            if (current === info && !screenShown) post(ctx, nm, info, CHANNEL_ALERT)
        }, BACKUP_AFTER_MS)
    }

    private fun post(ctx: Context, nm: NotificationManager, info: Info, channel: String) {
        try { nm.notify(ID, notification(ctx, info, channel)) }
        catch (e: Exception) { EventLog.add(ctx, R.string.log_card_failed, e.javaClass.simpleName, e.message?.take(80)) }
    }

    fun hide(ctx: Context) {
        main.removeCallbacksAndMessages(null)
        current = null
        screenShown = false
        ctx.getSystemService(NotificationManager::class.java).cancel(ID)   // also one left from before a restart
        CardActivity.closeAll()
    }

    /** Brings the screen back to the front, e.g. after the app's own call screen came up over it. */

    /**
     * Starts the incoming-call screen on the cover display. Chosen by what it is (the built-in display that is not the
     * main one), not by whether it is lit yet: on a sleeping closed phone the messenger's wake-up races with us.
     */
    private fun openScreen(ctx: Context) {
        try {
            val dm = ctx.getSystemService(DisplayManager::class.java)
            val target = if (current?.cover == false) dm.getDisplay(Display.DEFAULT_DISPLAY)
                else dm.displays.filter { it.displayId != Display.DEFAULT_DISPLAY && it.flags and Display.FLAG_PRESENTATION == 0 }
                    .minByOrNull { if (it.state != Display.STATE_OFF) 0 else 1 }
            // Our own entrance animation runs inside; the window itself just fades in (no system slide or zoom).
            val opts = ActivityOptions.makeCustomAnimation(ctx, android.R.anim.fade_in, 0).apply {
                target?.let { launchDisplayId = it.displayId }
                if (Build.VERSION.SDK_INT >= 34) setPendingIntentBackgroundActivityStartMode(
                    if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }
            ctx.startActivity(Intent(ctx, CardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
                opts.toBundle())
        } catch (e: Exception) {
            EventLog.add(ctx, R.string.log_screen_failed, e.javaClass.simpleName)
        }
    }

    private fun channels(ctx: Context, nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ALERT) == null) nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, ctx.getString(R.string.channel_alert), NotificationManager.IMPORTANCE_HIGH).apply {
                description = ctx.getString(R.string.channel_alert_desc)
                setSound(null, null); enableVibration(false)   // the calling app rings itself
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            })
        if (nm.getNotificationChannel(CHANNEL_QUIET) == null) nm.createNotificationChannel(
            NotificationChannel(CHANNEL_QUIET, ctx.getString(R.string.channel_quiet), NotificationManager.IMPORTANCE_LOW).apply {
                description = ctx.getString(R.string.channel_quiet_desc)
                setSound(null, null); enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            })
    }

    private fun notification(ctx: Context, info: Info, channel: String): Notification {
        val full = PendingIntent.getActivity(ctx, 0, Intent(ctx, CardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val answer = broadcast(ctx, ACTION_ANSWER, 1, info.key)
        val decline = broadcast(ctx, ACTION_DECLINE, 2, info.key)
        val avatar = info.photo?.let { scaled(it, 256) }
        val person = Person.Builder().setName(info.name).setImportant(true)
            .apply { avatar?.let { setIcon(Icon.createWithBitmap(it)) } }.build()
        val declineLabel = ctx.getString(R.string.card_decline)
        val answerLabel = ctx.getString(R.string.card_answer)
        val what = ctx.getString(if (info.video) R.string.notif_video else R.string.notif_incoming)
        val builder = Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(info.name)
            .setContentText(ctx.getString(R.string.notif_text, info.app, what))
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(color(info.pkg))
            .setOngoing(true)
            .setOnlyAlertOnce(channel == CHANNEL_QUIET)
            .setShowWhen(false)
            .setContentIntent(full)
            .apply { if (info.screen) setFullScreenIntent(full, true) }   // open phone: a plain card, never full screen
            .setExtras(Bundle().apply { putBoolean("eu.coredo.flipcalls.card", true) })
        // CallStyle needs a full-screen intent (or a foreground service): on the open phone a plain card with buttons.
        // 2026-12-16 13:58: a CallStyle without one was refused and crashed the app as the flip opened.
        if (!info.screen && info.canAnswer) return builder
            .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_call_end), declineLabel, decline).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_call), answerLabel, answer).build())
            .build()
        if (!info.canAnswer) return builder.setContentText(ctx.getString(R.string.notif_text, info.app, info.note ?: what))
            .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_call_end), declineLabel, decline).build())
            .build()
        return try {
            builder.setStyle(Notification.CallStyle.forIncomingCall(person, decline, answer).setIsVideo(info.video)).build()
        } catch (_: Exception) {
            builder.setStyle(null)
                .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_call_end), declineLabel, decline).build())
                .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_call), answerLabel, answer).build())
                .build()
        }
    }

    private fun scaled(b: Bitmap, max: Int): Bitmap {
        val s = max.toFloat() / maxOf(b.width, b.height)
        return if (s >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true)
    }

    const val EXTRA_KEY = "key"

    private fun broadcast(ctx: Context, action: String, req: Int, key: String?): PendingIntent =
        PendingIntent.getBroadcast(ctx, req, Intent(ctx, CardReceiver::class.java).setAction(action).putExtra(EXTRA_KEY, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
