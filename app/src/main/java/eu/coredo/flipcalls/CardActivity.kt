package eu.coredo.flipcalls

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.TransitionDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * Full-screen incoming-call screen over the lock screen, made for the razr cover displays (all of them: laid out from
 * the screen's own size and camera cut-out by [CardGeometry]) and still fine on the main display.
 *
 * - The caller first: a large round avatar (a photo is never blown up into mush, see [CardGeometry.MAX_UPSCALE]) on a
 *   calm gradient in the photo's main colour; initials without a photo. Only a really big photo fills the screen.
 * - Decline / Answer are taken by a swipe up, as Motorola's own call screen on the cover does: a touch in a pocket or a
 *   bag must not answer or decline (0.16 acted on one tap). A tap only says how.
 * - Which app is calling, and how (voice / video), beside the cameras, where nothing was before.
 * - One calm rhythm: the ring around the avatar and the swipe hints move together. A name or photo that arrives later
 *   changes in place, the screen is not built again. Closes with a fade when the call stops ringing or the flip opens.
 * - A volume key while it rings silences the ring ([Ringer]), as on Android's own call screens.
 */
class CardActivity : Activity() {
    companion object {
        private var open: WeakReference<CardActivity>? = null
        fun closeAll() { open?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
        /** Whether the card screen is the one on top of its display now. */
        fun onTop(): Boolean = open?.get()?.let { it.resumed && !it.isFinishing } == true
        // A photo fills the screen only when it is really big (a "poster"); contact photos are usually 96–720 px,
        // and stretched or blurred they look cheap — Apple and Google show those as a round avatar instead.
        private const val POSTER_PX = 900
        private const val BEAT_MS = 2_400L   // one rhythm for everything that moves while it rings
        private const val ABOVE_CHECK_MS = 400L
        /** The card's view in its window above other apps' ([place]): one at a time, whichever screen added it. */
        private var above: WeakReference<View>? = null
        /** Test hook (DemoReceiver, adb only): camera cut-out of this size (px) in the bottom-right corner. */
        @Volatile var testCams: Point? = null
    }

    private val anims = mutableListOf<ValueAnimator>()
    private val ease = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)   // Material's emphasized decelerate
    private var timer: TextView? = null
    private var kindText = ""
    private var beat = 0L   // when the common rhythm started: later animations join it in step
    private var ringAnim: ValueAnimator? = null   // the ring around the avatar
    private val tick = object : Runnable {
        override fun run() {
            val info = CallerCard.current ?: return
            val s = ((SystemClock.elapsedRealtime() - info.since) / 1000).coerceAtLeast(0)
            timer?.text = getString(R.string.card_kind_time, kindText, "%d:%02d".format(s / 60, s % 60))
            timer?.postDelayed(this, 1000)
        }
    }

    // The app's own language (Android's per-app language): Motorola leaves it out of windows on the cover display,
    // so the card would speak the phone's language while the rest of the app speaks the chosen one.
    override fun attachBaseContext(base: Context) {
        val chosen = if (Build.VERSION.SDK_INT < 33) null   // per-app languages came with Android 13
            else base.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales
        super.attachBaseContext(if (chosen == null || chosen.isEmpty) base else
            base.createConfigurationContext(android.content.res.Configuration(base.resources.configuration).apply { setLocales(chosen) }))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))   // no light flash first
        // Leaves with a fade, not the system's slide.
        if (Build.VERSION.SDK_INT >= 34) overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, android.R.anim.fade_out)
        if (Build.VERSION.SDK_INT >= 33)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                back as android.window.OnBackInvokedCallback)
        val info = CallerCard.current ?: run { finish(); return }
        open = WeakReference(this)
        show(info)
    }

    /**
     * Back — the gesture from a screen edge or the key — while the call rings: nothing, as Android's own call screen
     * does (AOSP Dialer, `InCallActivity.onBackPressed`: ignored while a call rings). 12-31 08:45, a real call on the
     * closed phone: picking it up, a thumb on the cover's edge made a back gesture, Android's default for it closed the
     * card, and the call rang on behind the lock screen with none. An example card, or one whose call is over, goes.
     */
    private val back: Any? = if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { onBack() } else null

    private fun onBack() {
        val info = shownInfo
        if (info == null || !keepOnBack()) { finish(); return }
        Audit.add(this, "card", "key" to AuditKey(info.key), "action" to "back_ignored", "display" to display?.displayId)
        android.util.Log.i("FlipCalls", "back on the card while it rings: ignored")
    }

    /** Whether a back key is ignored now ([onBack]); before predictive back (Android 16) back comes as this key. */
    private fun keepOnBack(): Boolean = shownInfo?.let { !it.demo && CallerCard.current?.key == it.key } == true

    override fun finish() {
        removeAbove()   // goes with this screen, at once: never left above everything
        super.finish()
        @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT < 34) overridePendingTransition(0, android.R.anim.fade_out)
    }

    private var shownInfo: CallerCard.Info? = null
    private var card: CardLayout? = null

    /** Shows [info]: the same call (a name or photo that came later) changes in place; another call gets a new screen. */
    private fun show(info: CallerCard.Info) {
        val was = shownInfo
        shownInfo = info
        val c = card
        // In place only when the buttons stay as they are: Answer possible or not, voice or video.
        if (c != null && was != null && was.key == info.key && was.pkg == info.pkg && was.demo == info.demo &&
            was.canAnswer == info.canAnswer && was.video == info.video) { update(c, info); return }
        anims.forEach { it.cancel() }; anims.clear()
        timer?.removeCallbacks(tick); timer = null
        if (!info.demo) testCams = null   // the test cut-out is for examples only, never for a real call
        fired = false
        val root = build(info)
        card = root
        place(root, info)
        entrance(root, was == null)
    }

    /**
     * Where the card is drawn. With "display over other apps" allowed (the card asks for it anyway, to come up from the
     * background; Android then lists Flip Calls as displaying over other apps while the card is up), in a window above every app's
     * window of its display; this screen stays under it, black: it keeps the lock screen occluded, the display on and the
     * key presses. The point: a messenger that posts its ringing call anew gets its own call screen started by Android
     * (the card occludes the lock screen, so the full-screen intent opens, on the display its task last was: the cover),
     * and it came over the card for the 0.06–0.1 s this screen took to come back (matrix А14, 12-30). Now it comes up
     * under the card. Without the permission, for an example card, or if Android does not show that window: the card is
     * drawn in this screen, as before ([checkAbove]).
     */
    private fun place(root: View, info: CallerCard.Info) {
        removeAbove()
        if (info.demo || !android.provider.Settings.canDrawOverlays(this)) { setContentView(root); return }
        @Suppress("DEPRECATION")   // for a window that is not an activity's, still what lets it show over the lock screen
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        // Exactly where this screen is. Motorola gives a window of another app only the cover above the cameras (923 of
        // 1272 px, 12-30): this screen gets all of it by its manifest key; a window above other apps by its own size, with
        // no limits (MATCH_PARENT stays 923 px; measured).
        val b = windowManager.currentWindowMetrics.bounds
        val p = WindowManager.LayoutParams(b.width(), b.height(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, android.graphics.PixelFormat.OPAQUE).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = b.left; y = b.top
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0   // the card places itself around the bars and the cut-out ([CardLayout])
            title = "Flip Calls card"
        }
        try {
            setContentView(View(this))   // the card's view is the other window's: this screen shows its black background
            windowManager.addView(root, p)
            above = WeakReference(root)
            android.util.Log.i("FlipCalls", "card drawn above other apps")
            root.postDelayed({ checkAbove(root) }, ABOVE_CHECK_MS)
        } catch (e: Exception) {
            android.util.Log.w("FlipCalls", "card above other apps: ${e.javaClass.simpleName}")
            above = null
            setContentView(root)
        }
    }

    /** Android shows that window: else the card comes into this screen, so it is never left with no card at all. */
    private fun checkAbove(root: View) {
        if (above?.get() !== root || isFinishing) return
        if (root.windowVisibility == View.VISIBLE && root.isShown) return
        android.util.Log.i("FlipCalls", "card above other apps not shown by the system: drawn in its own screen")
        removeAbove()
        setContentView(root)
    }

    private fun removeAbove() {
        val v = above?.get() ?: return
        above = null
        try { windowManager.removeViewImmediate(v) } catch (_: Exception) {}
    }

    // On the locked cover the window becomes visible only when the keyguard "occlude" transition ends — an entrance
    // started in onCreate was over by then (recorded 15:37: the screen popped up in one frame). Start it when shown.
    private var pending: (() -> Unit)? = null
    private val fallback = Runnable { pending?.invoke() }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        seen("enter")
        pending?.invoke()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { seen("focus"); window.decorView.postDelayed(fallback, 120) }
    }

    /**
     * Whether the system has shown this window: its entrance ran, or it took the input focus. Started as the cover turns
     * on (closed again from half-open while it rings, 12-29 23:20, 3 times in 4), the window manager may draw it and
     * never show it ("Surface: shown=false mDrawState=READY_TO_SHOW", focus on the inner display's app): the cover shows
     * what lies under the card until it next goes dark and on again. Then the card is started anew ([notShown]).
     */
    private var shownBy: String? = null
    private fun seen(how: String) { if (shownBy == null) shownBy = how }
    private val notShown = Runnable {
        if (resumed && !isFinishing && shownBy == null) CallListener.instance?.cardNotShown(this)
    }

    /** One movement in: the background, then the caller, the buttons and the app's name rise in, slightly staggered. */
    private fun entrance(root: CardLayout, first: Boolean) {
        val lift = dp(18f).toFloat()
        val parts = listOf(root.caller to 40L, root.buttons to 110L, root.badge to 180L)
        if (first) root.background?.alpha = 0
        for ((v, _) in parts) { v.alpha = 0f; v.translationY = lift }
        val run = {
            pending = null
            window.decorView.removeCallbacks(fallback)
            val bg = root.background
            if (first && bg != null) ValueAnimator.ofInt(0, 255).apply {
                duration = 260; interpolator = ease; addUpdateListener { bg.alpha = it.animatedValue as Int }; start()
            }
            for ((v, delay) in parts) v.animate().alpha(1f).translationY(0f).setStartDelay(if (first) delay else delay / 2)
                .setDuration(460).setInterpolator(ease).withLayer().start()
            Unit
        }
        if (first) pending = run else run()
    }

    override fun onResume() {
        super.onResume()
        val info = CallerCard.current ?: run { finish(); return }
        if (info !== shownInfo) show(info)
        resumed = true
        up(info)
        timer?.removeCallbacks(tick); tick.run()
        if (pending != null) window.decorView.postDelayed(fallback, 900)   // never left invisible
        window.decorView.removeCallbacks(notShown)
        if (shownBy == null) window.decorView.postDelayed(notShown, Decide.SHOWN_CHECK_MS)
    }

    override fun onPause() {
        resumed = false
        window.decorView.removeCallbacks(notShown)
        timer?.removeCallbacks(tick)
        super.onPause()
        lostTop()
    }

    // Also when another window came before this one was ever resumed: then there is no pause.
    override fun onStop() {
        super.onStop()
        lostTop()
    }

    /** Not on top any more, and not on our own way out: the listener looks whether another app's window is over the card. */
    private fun lostTop() {
        if (!isFinishing && !isChangingConfigurations && shownInfo?.demo == false) CallListener.instance?.cardCovered()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val info = CallerCard.current ?: run { finish(); return }
        if (info !== shownInfo) show(info)
        if (resumed) up(info)   // a resumed screen gets no onResume for a new call (audit #6)
    }

    private var resumed = false

    /** The card is on screen: said once per start of it ([CallerCard.show] starts anew). */
    private fun up(info: CallerCard.Info) {
        if (!CallerCard.screenShown) Audit.add(this, "card_up", "key" to AuditKey(info.key), "display" to display?.displayId)
        CallerCard.screenShown = true
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) (back as? android.window.OnBackInvokedCallback)?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        if (above?.get()?.context === this) removeAbove()
        anims.forEach { it.cancel() }
        if (open?.get() === this) open = null
        super.onDestroy()
    }

    /**
     * Answer / Decline swiped for the call with [key] — the one the buttons were made for, not whatever is shown by the
     * time the button's flight ends (another call may have replaced it in those 140 ms).
     */
    private fun act(key: String?, demo: Boolean, answer: Boolean) {
        val l = CallListener.instance
        // The listener hides the card first and may show it again at once, saying to open the phone: not hidden here
        // after it (review 2026-12-23: it went for half a second). A null key would mean "any call".
        if (!demo && key != null && l != null) l.fromCard(key, answer) else {
            Audit.add(this, "card", "key" to AuditKey(key), "action" to "hide",
                "reason" to if (demo) "demo_button" else "button_no_service", "display" to display?.displayId)
            CallerCard.hide(this)
        }
        finish()
    }

    /** A volume key while the call rings: the ring goes quiet, the volume stays as it was (matrix А11). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && keepOnBack()) return true
        val info = shownInfo
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && info != null) {
            if (!info.demo) Ringer.silence(this, CallListener.appRef(info.pkg), info.key)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Its key-up too: else the volume panel or a volume change could still follow. */
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (keyCode == KeyEvent.KEYCODE_BACK && keepOnBack()) { onBack(); true }
        else if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && shownInfo != null) true
        else super.onKeyUp(keyCode, event)

    /** One of the card's buttons has acted: the other one no longer can (two fingers, one on each). */
    private var fired = false

    // ---- layout -------------------------------------------------------------------------------------------------

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    /** The card's blocks, laid out once from [CardGeometry]: nothing is placed again or moved after the first frame. */
    private inner class CardLayout : ViewGroup(this@CardActivity) {
        var backdrop: List<View> = emptyList()
        lateinit var caller: LinearLayout
        lateinit var buttons: LinearLayout
        lateinit var badge: LinearLayout
        var poster = false
        var photoSide: Int? = null
        var fit: (CardGeometry.Plan) -> Unit = {}
        private var barTop = 0
        private var barBottom = 0
        private var cut: Rect? = null
        private var plan: CardGeometry.Plan? = null

        init { clipChildren = false; clipToPadding = false }

        // Above other apps, the window may be hidden later: any app can have Android hide such windows while one of its
        // own shows (HIDE_OVERLAY_WINDOWS, on any display). The card then comes into its own screen at once.
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility != View.VISIBLE && above?.get() === this) post { checkAbove(this) }
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            val c = insets.displayCutout?.boundingRectBottom?.takeIf { !it.isEmpty }
            if (bars.top != barTop || bars.bottom != barBottom || c != cut) {
                barTop = bars.top; barBottom = bars.bottom; cut = c
                requestLayout()
            }
            return WindowInsets.CONSUMED
        }

        override fun onMeasure(ws: Int, hs: Int) {
            val w = MeasureSpec.getSize(ws)
            val h = MeasureSpec.getSize(hs)
            val cams = (cut ?: coverCameras(this, w, h))?.let { CardGeometry.Box(it.left, it.top, it.right, it.bottom) }
            val p = CardGeometry.plan(w, h, resources.displayMetrics.density, barTop, barBottom, cams, photoSide)
            plan = p
            fit(p)
            for (v in backdrop) v.measure(exactly(w), exactly(h))
            caller.measure(exactly(p.caller.width), MeasureSpec.makeMeasureSpec(p.caller.height, MeasureSpec.AT_MOST))
            buttons.measure(exactly(p.buttons.width), exactly(p.buttons.height))
            badge.measure(MeasureSpec.makeMeasureSpec(p.badge.width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(p.badge.height, MeasureSpec.AT_MOST))
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val p = plan ?: return
            for (v in backdrop) v.layout(0, 0, r - l, b - t)
            val ch = caller.measuredHeight
            val ct = if (poster) p.caller.bottom - ch else p.caller.top + (p.caller.height - ch) / 2
            caller.layout(p.caller.left, ct, p.caller.right, ct + ch)
            buttons.layout(p.buttons.left, p.buttons.top, p.buttons.right, p.buttons.bottom)
            val bw = badge.measuredWidth
            val bh = badge.measuredHeight
            val bl = if (p.badgeCentered) p.badge.left + (p.badge.width - bw) / 2 else p.badge.left
            val bt = p.badge.top + (p.badge.height - bh) / 2
            badge.layout(bl, bt, bl + bw, bt + bh)
        }

        private fun exactly(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY)
    }

    // The parts that change in place when the same call's notification changes (a name that came after the number).
    private var nameView: TextView? = null
    private var noteView: TextView? = null
    private var avatarHolder: FrameLayout? = null
    private var kindView: TextView? = null

    private fun build(info: CallerCard.Info): CardLayout {
        val accent = CallerCard.color(info.pkg)
        val photo = info.photo
        val poster = photo != null && minOf(photo.width, photo.height) >= POSTER_PX
        val root = CardLayout()
        root.poster = poster
        root.photoSide = photo?.let { minOf(it.width, it.height) }

        if (poster) {
            root.setBackgroundColor(Color.BLACK)
            val img = ImageView(this).apply { setImageBitmap(photo); scaleType = ImageView.ScaleType.CENTER_CROP }
            val scrim = View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x8C000000.toInt(), 0x00000000, 0xE6000000.toInt()))
            }
            root.addView(img); root.addView(scrim)
            root.backdrop = listOf(img, scrim)
        } else root.background = backgroundFor(photo, accent)

        // Caller: avatar (unless the photo fills the screen), name, a note when there is something to say.
        val caller = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false   // the pulsing ring grows past the avatar
        }
        val holder = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        avatarHolder = holder
        if (!poster) {
            fillAvatar(holder, info, accent)
            caller.addView(holder, LinearLayout.LayoutParams(1, 1))
        }
        val name = TextView(this).apply {
            text = info.name
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = -0.01f
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(8f).toFloat(), 0f, 0f, 0x66000000)
        }
        nameView = name
        caller.addView(name, LinearLayout.LayoutParams(-1, 1).apply { topMargin = dp(14f) })
        val note = TextView(this).apply {
            setTextColor(0xE6FFFFFF.toInt()); textSize = 15f; gravity = Gravity.CENTER
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4f), 0, 0)
            text = info.note; visibility = if (info.note == null) View.GONE else View.VISIBLE
        }
        noteView = note
        caller.addView(note, LinearLayout.LayoutParams(-1, -2))
        root.caller = caller

        // Buttons: swipe up to act.
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false
        }
        val key = info.key; val demo = info.demo
        val decline = SwipeButton(R.drawable.ic_call_end, 0xFFE5484D.toInt(), getString(R.string.card_decline), true) { act(key, demo, false) }
        val answer = if (info.canAnswer) SwipeButton(if (info.video) R.drawable.ic_videocam else R.drawable.ic_call,
            0xFF30A46C.toInt(), getString(R.string.card_answer), true) { act(key, demo, true) }
            // Cannot be answered from the closed phone (another account, or the app's screen cannot come up here): say how.
            else SwipeButton(R.drawable.ic_call, 0x33FFFFFF, getString(R.string.card_open_phone), false) {}
        buttons.addView(decline.column, LinearLayout.LayoutParams(0, -1, 1f))
        buttons.addView(answer.column, LinearLayout.LayoutParams(0, -1, 1f))
        root.buttons = buttons

        // Which app and what kind of call — beside the cameras on the cover.
        root.badge = badge(info)
        root.addView(caller); root.addView(buttons); root.addView(root.badge)

        // Sizes inside the blocks, from the plan; called in each measure pass, before the blocks are measured. Layout
        // params are changed in place (setting them would ask for another layout from inside this one, every frame).
        var nameSp = 0f
        root.fit = { p ->
            if (!poster) size(holder, p.avatar, p.avatar)
            for (i in 0 until holder.childCount) size(holder.getChildAt(i), p.avatar, p.avatar)
            name.layoutParams.height = dp(p.nameSp * 1.3f)
            if (p.nameSp != nameSp) {
                nameSp = p.nameSp
                name.setAutoSizeTextTypeUniformWithConfiguration(17, p.nameSp.toInt(), 1, TypedValue.COMPLEX_UNIT_SP)
            }
            for (b in listOf(decline, answer)) b.size(p.button, p.hint)
            badgeFit(root.badge, p)
        }

        // One rhythm: the ring around the avatar and both swipe hints, started together.
        beat = SystemClock.uptimeMillis()
        holder.getChildAt(0)?.let { pulse(it, beat) }
        decline.float(beat); answer.float(beat)
        return root
    }

    private fun size(v: View, w: Int, h: Int) { v.layoutParams.width = w; v.layoutParams.height = h }

    /** A calm tonal background in the photo's main colour (or the app's), smooth at any size. */
    private fun backgroundFor(photo: Bitmap?, accent: Int): GradientDrawable {
        val base = photo?.let(::mainColor) ?: accent
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(tone(base, 0.46f), tone(base, 0.26f), tone(base, 0.10f)))
    }

    /** The same call, changed (name, note, photo): in place, with a short cross-fade — not a new screen. */
    private fun update(root: CardLayout, info: CallerCard.Info) {
        if (root.poster != (info.photo != null && minOf(info.photo.width, info.photo.height) >= POSTER_PX)) {
            anims.forEach { it.cancel() }; anims.clear()
            val fresh = build(info); card = fresh; place(fresh, info); entrance(fresh, false); return
        }
        kindText = kindOf(info)
        kindView?.text = kindText
        if (timer != null) { timer?.removeCallbacks(tick); tick.run() }
        val side = info.photo?.let { minOf(it.width, it.height) }
        val newPhoto = side != root.photoSide && !root.poster
        // Initials follow the name: the name may come a moment after the call (matrix А15; 12-29 21:3x, bench: the name
        // changed in place and the initials of the first one stayed).
        val renamed = info.photo == null && !root.poster && nameView?.text?.toString() != info.name
        // The caller block dips out and back in with the new name or photo; the rest of the screen stays still.
        root.caller.animate().cancel()
        root.caller.animate().alpha(0f).setDuration(120).setInterpolator(ease).withEndAction {
            nameView?.text = info.name
            noteView?.apply { text = info.note; visibility = if (info.note == null) View.GONE else View.VISIBLE }
            if (newPhoto || renamed) {
                val accent = CallerCard.color(info.pkg)
                avatarHolder?.let { h -> h.removeAllViews(); fillAvatar(h, info, accent); h.getChildAt(0)?.let { pulse(it, beat) } }
            }
            if (newPhoto) {
                root.photoSide = side
                val accent = CallerCard.color(info.pkg)
                val old = root.background
                val now = backgroundFor(info.photo, accent)
                root.background = if (old == null) now else TransitionDrawable(arrayOf<android.graphics.drawable.Drawable>(old, now))
                    .apply { isCrossFadeEnabled = true; startTransition(320) }
            }
            // translationY too: the cancel above may have stopped the entrance half way up.
            root.caller.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(ease).start()
        }.start()
    }

    private fun kindOf(info: CallerCard.Info) = getString(if (info.video) R.string.card_video else R.string.card_incoming)

    /** Which messenger is calling, and how: its icon, its name, "Incoming call" / "Video call". */
    private fun badge(info: CallerCard.Info): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        appIcon(info.pkg)?.let { icon -> addView(ImageView(this@CardActivity).apply { setImageDrawable(icon); tag = "icon" }) }
        val texts = LinearLayout(this@CardActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this@CardActivity).apply {
            text = info.app; setTextColor(Color.WHITE); tag = "app"
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-2, -2))   // wrap_content: a longer text (the ring timer) gets a new measure
        kindText = kindOf(info)
        val kind = TextView(this@CardActivity).apply {
            text = kindText; setTextColor(0xCCFFFFFF.toInt()); tag = "kind"
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
        }
        kindView = kind
        texts.addView(kind, LinearLayout.LayoutParams(-2, -2))
        addView(texts)
    }

    /** The badge sized to its band: a larger icon and text beside the cameras, a ring timer on the main display. */
    private fun badgeFit(badge: LinearLayout, p: CardGeometry.Plan) {
        val icon = minOf((p.badge.height * 0.42f).toInt(), dp(if (p.small) 46f else 40f)).coerceAtLeast(dp(28f))
        badge.findViewWithTag<View>("icon")?.let { v -> size(v, icon, icon)
            // A margin at the end, set in place inside a measure pass, becomes a right (or left) margin only once Android
            // resolves the params again. A card shown after another never did: the icon touched the app name (12-23,
            // Telegram and Signal cards shown after WhatsApp's). Resolved here, at once.
            (v.layoutParams as LinearLayout.LayoutParams).apply { marginEnd = dp(12f); resolveLayoutDirection(badge.layoutDirection) } }
        // The text beside the icon, made smaller until it fits, not cut: "WhatsApp Business" was "WhatsApp B…" (12-23).
        val room = p.badge.width - icon - dp(12f)
        badge.findViewWithTag<TextView>("app")?.let { fitText(it, if (p.small) 20f else 17f, 13f, room) }
        val kind = badge.findViewWithTag<TextView>("kind")
        kind?.let { fitText(it, if (p.small) 15f else 14f, 12f, room) }
        // The time it has been ringing, on the main display only; started here, once the label exists in its place.
        val want = if (p.small) null else kind
        if (want !== timer) { timer?.removeCallbacks(tick); timer = want; want?.post(tick) }
    }

    /** [t] at [max] sp, or smaller (down to [min]) until its text fits [room] px on one line. */
    private fun fitText(t: TextView, max: Float, min: Float, room: Int) {
        var sp = max
        t.textSize = sp
        while (sp > min && t.paint.measureText(t.text.toString()) > room) { sp -= 0.5f; t.textSize = sp }
    }

    private fun appIcon(pkg: String) = try { packageManager.getApplicationIcon(pkg) } catch (_: Exception) { null }

    /** Main colour of a photo: the most common saturated hue, averaged; neutral slate for a grey photo. */
    private fun mainColor(b: Bitmap): Int {
        val small = try {
            Bitmap.createScaledBitmap(if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b, 32, 32, true)
        } catch (_: Exception) { return 0xFF5B6B7F.toInt() }
        val px = IntArray(32 * 32).also { small.getPixels(it, 0, 32, 0, 0, 32, 32) }
        val hsv = FloatArray(3)
        val weight = FloatArray(12); val r = FloatArray(12); val g = FloatArray(12); val bl = FloatArray(12)
        for (c in px) {
            Color.colorToHSV(c, hsv)
            if (hsv[2] < 0.15f || hsv[2] > 0.97f) continue          // skip near-black and blown-out pixels
            val w = hsv[1] * hsv[1] * hsv[2]
            val k = ((hsv[0] / 30f).toInt()).coerceIn(0, 11)
            weight[k] += w; r[k] += Color.red(c) * w; g[k] += Color.green(c) * w; bl[k] += Color.blue(c) * w
        }
        val k = weight.indices.maxBy { weight[it] }
        if (weight[k] < 8f) return 0xFF5B6B7F.toInt()                  // mostly grey: slate
        return Color.rgb((r[k] / weight[k]).toInt(), (g[k] / weight[k]).toInt(), (bl[k] / weight[k]).toInt())
    }

    /** The colour at a given brightness, saturation softened — readable under white text. */
    private fun tone(c: Int, v: Float): Int {
        val hsv = FloatArray(3).also { Color.colorToHSV(c, it) }
        hsv[1] = minOf(hsv[1], 0.62f); hsv[2] = v
        return Color.HSVToColor(hsv)
    }

    /** The ring (first child) and the round photo or initials into [holder]; sizes come from the plan. */
    private fun fillAvatar(holder: FrameLayout, info: CallerCard.Info, accent: Int) {
        val face: View = if (info.photo != null) ImageView(this).apply {
            setImageBitmap(info.photo); scaleType = ImageView.ScaleType.CENTER_CROP
        } else object : TextView(this) {
            override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
                super.onSizeChanged(w, h, ow, oh)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, h * 0.36f)   // initials in proportion to the avatar
            }
        }.apply {
            text = initials(info.name); gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(blend(accent, 0.9f)) }
        }
        face.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        face.clipToOutline = true
        face.elevation = dp(8f).toFloat()
        val ring = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(2f), 0x99FFFFFF.toInt()) }
            alpha = 0f
        }
        holder.addView(ring, FrameLayout.LayoutParams(1, 1))
        holder.addView(face, FrameLayout.LayoutParams(1, 1))
    }

    /** The soft ring that grows out of the avatar while it rings, on the common beat. */
    private fun pulse(ring: View, t0: Long) {
        ringAnim?.let { it.cancel(); anims.remove(it) }   // the old avatar's ring, if the photo changed
        ringAnim = ObjectAnimator.ofPropertyValuesHolder(ring,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.28f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.28f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.75f, 0f)).apply {
            duration = BEAT_MS; repeatCount = ValueAnimator.INFINITE
            interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
            startDelay = (BEAT_MS - (SystemClock.uptimeMillis() - t0) % BEAT_MS) % BEAT_MS
            start()
        }.also { anims += it }
    }

    /**
     * A round button that acts when swiped up past [threshold] (Motorola's own cover call screen answers by a swipe
     * up too): a touch in a pocket does nothing. A tap shakes it and says "swipe up". TalkBack's double tap acts at once.
     */
    private inner class SwipeButton(icon: Int, color: Int, private val label: String, private val enabled: Boolean,
                                    private val onAct: () -> Unit) {
        val column = LinearLayout(this@CardActivity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false
        }
        private val hint = Chevron()
        private val circle = ImageView(this@CardActivity).apply {
            setImageResource(icon)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            elevation = dp(6f).toFloat()
            contentDescription = label
        }
        private val text = TextView(this@CardActivity).apply {
            this.text = label; setTextColor(0xF2FFFFFF.toInt()); textSize = 14f; gravity = Gravity.CENTER
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8f), 0, 0)
            setShadowLayer(dp(4f).toFloat(), 0f, 0f, 0x80000000.toInt())
        }
        private val threshold get() = maxOf(dp(56f), (circle.height * 0.7f).toInt()).toFloat()
        private var y0 = 0f
        private var armed = false
        private var done = false
        private var many = false   // a second finger came down: this touch no longer counts (a pocket, a palm)

        init {
            hint.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
            column.addView(hint, LinearLayout.LayoutParams(dp(28f), dp(24f)))
            column.addView(circle, LinearLayout.LayoutParams(dp(72f), dp(72f)))
            column.addView(text, LinearLayout.LayoutParams(-1, -2))
            circle.setOnTouchListener { v, e -> touch(v, e) }
            circle.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                    info.isClickable = true
                }
                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action == AccessibilityNodeInfo.ACTION_CLICK) { if (enabled) fire() else nudge(); return true }
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }

        fun size(button: Int, hintH: Int) {
            size(circle, button, button)
            val p = (button * 0.27f).toInt(); circle.setPadding(p, p, p, p)
            size(hint, (hintH * 1.2f).toInt(), hintH)
        }

        /** The hint above the button rises and fades on the common beat. */
        fun float(t0: Long) {
            if (!enabled) return
            anims += ObjectAnimator.ofPropertyValuesHolder(hint,
                PropertyValuesHolder.ofFloat(View.TRANSLATION_Y, 0f, -dp(7f).toFloat(), 0f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.35f, 0.95f, 0.35f)).apply {
                duration = BEAT_MS; repeatCount = ValueAnimator.INFINITE
                interpolator = PathInterpolator(0.4f, 0f, 0.6f, 1f)
                startDelay = (BEAT_MS - (SystemClock.uptimeMillis() - t0) % BEAT_MS) % BEAT_MS
                start()
            }
        }

        private fun touch(v: View, e: MotionEvent): Boolean {
            if (done || fired) return true
            if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) { many = true; back(v); return true }
            if (many && e.actionMasked != MotionEvent.ACTION_DOWN) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    y0 = e.rawY; armed = false; many = false
                    v.animate().cancel()
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                }
                MotionEvent.ACTION_MOVE -> if (enabled) {
                    val dy = (y0 - e.rawY).coerceAtLeast(0f)
                    val t = threshold
                    // Follows the finger up to the threshold, then only a little further (a soft stop).
                    v.translationY = -(if (dy <= t) dy else t + (dy - t) * 0.25f)
                    val now = dy >= t
                    if (now != armed) {
                        armed = now
                        v.performHapticFeedback(when {
                            Build.VERSION.SDK_INT < 34 -> HapticFeedbackConstants.CLOCK_TICK
                            now -> HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                            else -> HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
                        })
                        v.animate().scaleX(if (now) 1.06f else 0.94f).scaleY(if (now) 1.06f else 0.94f).setDuration(120).start()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(y0 - e.rawY)
                    if (enabled && armed) fire()
                    else { back(v); if (moved < dp(12f)) nudge() }
                }
                MotionEvent.ACTION_CANCEL -> back(v)
            }
            return true
        }

        private fun back(v: View) {
            armed = false
            v.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(260)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
        }

        /** Done: the button flies on up and fades, then the call is answered or declined. */
        private fun fire() {
            if (done || fired) return
            done = true; fired = true
            circle.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            circle.animate().translationY(circle.translationY - dp(40f)).alpha(0f).setDuration(140)
                .setInterpolator(ease).withEndAction { onAct() }.start()
        }

        /** A tap: a small shake, and the label says how for a moment. */
        private fun nudge() {
            circle.performHapticFeedback(HapticFeedbackConstants.REJECT)
            val d = dp(6f).toFloat()
            ObjectAnimator.ofFloat(circle, View.TRANSLATION_X, 0f, -d, d, -d / 2, d / 2, 0f).setDuration(300).start()
            if (!enabled) return
            text.text = getString(R.string.card_swipe_hint)
            text.removeCallbacks(restore); text.postDelayed(restore, 1_600)
            hint.animate().translationY(-dp(10f).toFloat()).alpha(1f).setDuration(160).withEndAction {
                hint.animate().translationY(0f).setDuration(260).start() }.start()
        }

        private val restore = Runnable { text.text = label }
    }

    /** "^" — swipe up. */
    private inner class Chevron : View(this@CardActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            paint.strokeWidth = maxOf(2f, h * 0.12f)
            path.reset()
            path.moveTo(w * 0.22f, h * 0.68f); path.lineTo(w * 0.5f, h * 0.34f); path.lineTo(w * 0.78f, h * 0.68f)
            canvas.drawPath(path, paint)
        }
    }

    private fun initials(name: String): String {
        val words = name.split(' ', '-', '_').filter { it.isNotBlank() && it[0].isLetter() }
        return when {
            words.size >= 2 -> "${words[0][0]}${words[1][0]}".uppercase()
            words.size == 1 -> words[0].take(1).uppercase()
            else -> "#"
        }
    }

    /** The accent mixed with near-black: f=1 is the accent itself. */
    private fun blend(c: Int, f: Float): Int {
        val b = 0x0A
        fun m(x: Int) = (b + (x - b) * f).toInt().coerceIn(0, 255)
        return Color.rgb(m(Color.red(c)), m(Color.green(c)), m(Color.blue(c)))
    }

    /**
     * Where the cameras cut into the razr cover display, in [v]'s coordinates ([w]×[h]), or null. Motorola reports this
     * cut-out only to com.android., com.motorola. and com.google. apps (zz_moto_config_cli_packages_use_displaycutout), so
     * take its size from the system's own config and place it as Motorola does (com.motorola.server.cli.CliDisplayCutout:
     * the bottom-right corner in the natural orientation; 495×349 px on the razr 60 ultra).
     */
    private fun coverCameras(v: View, w: Int, h: Int): Rect? {
        testCams?.let { return Rect(w - it.x, h - it.y, w, h) }
        val d = display ?: return null
        if (d.displayId == android.view.Display.DEFAULT_DISPLAY || d.rotation != android.view.Surface.ROTATION_0) return null
        val r = android.content.res.Resources.getSystem()
        fun int(name: String) = r.getIdentifier(name, "integer", "android").takeIf { it != 0 }?.let { r.getInteger(it) } ?: 0
        val cw = int("config_cli_display_cutout_camera_width"); val ch = int("config_cli_display_cutout_camera_height")
        val screen = windowManager.maximumWindowMetrics.bounds
        if (cw <= 0 || ch <= 0 || cw >= screen.width() || ch >= screen.height()) return null
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        val cams = Rect(screen.right - cw, screen.bottom - ch, screen.right, screen.bottom).apply { offset(-at[0], -at[1]) }
        return cams.takeIf { it.intersect(0, 0, w, h) }   // not over a window that stops above them
    }
}
