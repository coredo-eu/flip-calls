package eu.coredo.flipcalls

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Full-screen incoming-call screen over the lock screen, made for the razr cover display (1080×1272 px, cameras
 * cutting into the bottom-right corner; the whole display, see moto_cli_fullscreen_mode in the manifest) and still fine on
 * the main display.
 *
 * - The caller's photo as a crisp round avatar (never enlarged more than 1.6×) on a calm gradient in the photo's
 *   main colour; initials on the app's colour without a photo. Only a really big photo fills the whole screen.
 * - Which messenger: a white pill with its icon and name in its colour on top.
 * - Centred: avatar, name, "Incoming call" / "Video call"; Decline / Answer below; the ring timer on the main display. Buttons stay clear of the camera cut-out.
 * - Closes itself when the call stops ringing or the flip opens.
 */
class CardActivity : Activity() {
    companion object {
        private var open: WeakReference<CardActivity>? = null
        fun closeAll() { open?.get()?.let { a -> a.runOnUiThread { a.finish() } } }
        // A photo fills the screen only when it is really big (a "poster"); contact photos are usually 96–720 px,
        // and stretched or blurred they look cheap — Apple and Google show those as a round avatar instead.
        private const val POSTER_PX = 900
    }

    private val anims = mutableListOf<ValueAnimator>()
    private var timer: TextView? = null
    private val tick = object : Runnable {
        override fun run() {
            val info = CallerCard.current ?: return
            val s = ((SystemClock.elapsedRealtime() - info.since) / 1000).coerceAtLeast(0)
            timer?.text = "%d:%02d".format(s / 60, s % 60)
            timer?.postDelayed(this, 1000)
        }
    }

    // The app's own language (Android's per-app language): Motorola leaves it out of windows on the cover display,
    // so the card would speak the phone's language while the rest of the app speaks the chosen one.
    override fun attachBaseContext(base: android.content.Context) {
        val chosen = if (android.os.Build.VERSION.SDK_INT < 33) null   // per-app languages came with Android 13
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
        val info = CallerCard.current ?: run { finish(); return }
        open = WeakReference(this)
        show(info)
    }

    private var shownInfo: CallerCard.Info? = null

    /** (Re)builds the screen for [info] — the screen is reused when another call takes over. */
    private fun show(info: CallerCard.Info) {
        anims.forEach { it.cancel() }; anims.clear()
        timer?.removeCallbacks(tick); timer = null
        val first = shownInfo == null
        shownInfo = info
        val root = build(info)
        setContentView(root)
        entrance(root, first)
    }

    // On the locked cover the window becomes visible only when the keyguard "occlude" transition ends — an entrance
    // started in onCreate was over by then (recorded 15:37: the screen popped up in one frame). Start it when shown.
    private var pending: (() -> Unit)? = null
    private val fallback = Runnable { pending?.invoke() }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        pending?.invoke()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.postDelayed(fallback, 120)
    }

    /**
     * Calm entrance: the background fades in, then the caller and the buttons settle in (0.7 popped up at once).
     * A changed call on a screen already up only cross-fades its content.
     */
    private fun entrance(root: View, first: Boolean) {
        val ease = android.view.animation.DecelerateInterpolator(1.6f)
        val caller = root.findViewWithTag<View>("caller")
        val buttons = root.findViewWithTag<View>("buttons")
        val bg = root.background
        val top = root.findViewWithTag<View>("top")
        if (first) { bg?.alpha = 0; top?.alpha = 0f }
        caller?.apply { alpha = 0f; scaleX = 0.92f; scaleY = 0.92f }
        buttons?.apply { alpha = 0f; translationY = dp(26f).toFloat() }
        val run = {
            pending = null
            window.decorView.removeCallbacks(fallback)
            if (first && bg != null) android.animation.ValueAnimator.ofInt(0, 255).apply {
                duration = 280; interpolator = ease; addUpdateListener { bg.alpha = it.animatedValue as Int }; start()
            }
            if (first) top?.animate()?.alpha(1f)?.setStartDelay(120)?.setDuration(420)?.setInterpolator(ease)?.start()
            caller?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setStartDelay(if (first) 120 else 0)
                ?.setDuration(420)?.setInterpolator(ease)?.start()
            buttons?.animate()?.alpha(1f)?.translationY(0f)?.setStartDelay(if (first) 240 else 60)
                ?.setDuration(420)?.setInterpolator(ease)?.start()
            Unit
        }
        if (first) pending = run else run()
    }

    override fun onResume() {
        super.onResume()
        val info = CallerCard.current ?: run { finish(); return }
        if (info !== shownInfo) show(info)
        resumed = true
        CallerCard.screenShown = true
        timer?.removeCallbacks(tick); tick.run()
        if (pending != null) window.decorView.postDelayed(fallback, 900)   // never left invisible
    }

    override fun onPause() {
        resumed = false
        timer?.removeCallbacks(tick)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val info = CallerCard.current ?: run { finish(); return }
        if (info !== shownInfo) show(info)
        if (resumed) CallerCard.screenShown = true   // a resumed screen gets no onResume for a new call (audit #6)
    }

    private var resumed = false

    override fun onDestroy() {
        anims.forEach { it.cancel() }
        if (open?.get() === this) open = null
        super.onDestroy()
    }

    private fun press(v: View, answer: Boolean) {
        v.performHapticFeedback(if (answer) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT)
        val info = shownInfo
        if (info != null && !info.demo) CallListener.instance?.fromCard(info.key, answer)
        CallerCard.hide(this)
        finish()
    }

    // ---- layout -------------------------------------------------------------------------------------------------

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun build(info: CallerCard.Info): View {
        val accent = CallerCard.color(info.pkg)
        val photo = info.photo
        val poster = photo != null && minOf(photo.width, photo.height) >= POSTER_PX
        val small = resources.configuration.screenHeightDp < 600   // the cover display

        val root = FrameLayout(this).apply { clipChildren = false }
        if (poster) {
            root.setBackgroundColor(Color.BLACK)
            root.addView(ImageView(this).apply { setImageBitmap(photo); scaleType = ImageView.ScaleType.CENTER_CROP },
                FrameLayout.LayoutParams(-1, -1))
            root.addView(View(this).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x8C000000.toInt(), 0x00000000, 0xD9000000.toInt()))
            }, FrameLayout.LayoutParams(-1, -1))
        } else {
            // A calm tonal background in the photo's main colour (or the app's), smooth at any size.
            val base = photo?.let(::mainColor) ?: accent
            root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(tone(base, 0.46f), tone(base, 0.26f), tone(base, 0.10f)))
        }

        // Top bar: app badge (left) and ring timer (right).
        val top = LinearLayout(this).apply { tag = "top"; orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(appBadge(info))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        timer = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt()); textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
        }
        top.addView(timer)

        // Caller: avatar (unless the photo already fills the screen), name, call type.
        val caller = LinearLayout(this).apply {
            tag = "caller"
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false   // the pulsing ring grows past the avatar
        }
        val texts = caller
        // Never enlarge a photo more than 1.6×: a small one stays a smaller, crisp circle.
        val avatarMax = dp(if (small) 112f else 140f)
        // On the cover the avatar is the main thing to see: always full size there.
        val avatarSize = if (small) dp(100f)
            else photo?.let { minOf(avatarMax, maxOf(dp(64f), (minOf(it.width, it.height) * 1.6f).toInt())) } ?: avatarMax
        if (!poster) caller.addView(avatar(info, accent, avatarSize), LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
            bottomMargin = dp(if (small) 14f else 24f)
        })
        texts.addView(TextView(this).apply {
            text = info.name
            setTextColor(Color.WHITE); textSize = if (small) 28f else 34f; gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = -0.01f
            maxLines = if (small) 1 else 2; ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(8f).toFloat(), 0f, 0f, 0x66000000)
            // Cover: one line; a long name gets a smaller font before it is cut.
            if (small) setAutoSizeTextTypeUniformWithConfiguration(17, 28, 1, TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(-1, -2).apply { if (small) height = dp(40f) })

        texts.addView(TextView(this).apply {
            val what = when {
                info.note != null -> info.note
                info.video -> getString(R.string.card_video)
                else -> getString(R.string.card_incoming)
            }
            text = what
            setTextColor(0xD9FFFFFF.toInt()); textSize = if (small) 15f else 16f; gravity = Gravity.CENTER
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4f), 0, 0)
        }, LinearLayout.LayoutParams(-2, -2))

        // Buttons.
        // Not clipped: the breathing Answer button grows past its own bounds (0.7: its top was cut flat on the cover).
        val buttons = LinearLayout(this).apply {
            tag = "buttons"
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP; clipChildren = false; clipToPadding = false
            forceHasOverlappingRendering(false)   // while fading in, a layer of its own size would cut the button too
        }
        val btn = dp(if (small) 60f else 76f)
        val decline = roundButton(R.drawable.ic_call_end, 0xFFE5484D.toInt(), getString(R.string.card_decline), btn) { press(it, false) }
        val answer = if (info.canAnswer) roundButton(if (info.video) R.drawable.ic_videocam else R.drawable.ic_call,
            0xFF30A46C.toInt(), getString(R.string.card_answer), btn) { press(it, true) }
        // Cannot be answered from the closed phone (WhatsApp's second account): say how instead.
        else roundButton(R.drawable.ic_call, 0x33FFFFFF, getString(R.string.card_open_phone), btn) {
            it.performHapticFeedback(HapticFeedbackConstants.REJECT)
        }
        buttons.addView(decline)
        buttons.addView(answer)
        if (info.canAnswer) breathe(answer.getChildAt(0))

        if (small) {   // the cover display: just the messenger badge, centred; no timer
            top.removeViewAt(1); top.removeView(timer); timer = null
            top.gravity = Gravity.CENTER
        }
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(caller, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(buttons, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))

        // Centre the caller block between the badge and the buttons by their real, laid-out positions.
        if (small && !poster) root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val upper = top.bottom; val lower = buttons.top
            if (lower > upper && caller.height > 0) {
                val want = upper + (lower - upper - caller.height) / 2f
                if (kotlin.math.abs(caller.translationY - (want - caller.top)) > 1f) caller.translationY = want - caller.top
            }
        }
        // Place everything around the system bars and the camera cut-out.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            val pad = dp(if (small) 18f else 28f)
            val h = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            // The razr cover display: the cameras cut into its bottom, so everything stays above them.
            val cut: Rect? = insets.displayCutout?.boundingRectBottom?.takeIf { !it.isEmpty } ?: coverCameras(root)
            val bottomSafe = maxOf(bars.bottom, pad, cut?.let { h - it.top + dp(8f) } ?: 0)

            (top.layoutParams as FrameLayout.LayoutParams).setMargins(pad, maxOf(bars.top, pad), pad, 0)

            val bp = buttons.layoutParams as FrameLayout.LayoutParams
            val cp = caller.layoutParams as FrameLayout.LayoutParams
            val gap = dp(if (small) 22f else 40f)
            // Buttons spread across the bottom, caller block above them.
            bp.width = -1
            bp.setMargins(pad, 0, pad, bottomSafe + dp(12f))
            bp.gravity = Gravity.BOTTOM
            for (i in 0 until buttons.childCount) (buttons.getChildAt(i).layoutParams as LinearLayout.LayoutParams).apply {
                width = 0; weight = 1f
            }
            cp.setMargins(pad, 0, pad, bottomSafe + btn + dp(12f + 26f) + gap)
            // Centred in the space between the app badge and the buttons, not pressed onto the buttons.
            cp.topMargin = maxOf(bars.top, pad) + dp(34f) + dp(if (small) 8f else 16f)
            cp.bottomMargin = bottomSafe + btn + dp(12f + 26f) + dp(if (small) 8f else 16f)
            cp.gravity = Gravity.CENTER
            caller.layoutParams = cp
            top.requestLayout()
            WindowInsets.CONSUMED
        }
        root.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) v.requestApplyInsets()   // re-place once the real size is known
        }
        return root
    }

    /** Which messenger is calling, at a glance: a white pill with the app's icon and its name in the app's colour. */
    private fun appBadge(info: CallerCard.Info): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(Color.WHITE) }
        elevation = dp(4f).toFloat()
        setPadding(dp(5f), dp(5f), dp(14f), dp(5f))
        val icon = appIcon(info.pkg)
        if (icon != null) addView(ImageView(this@CardActivity).apply { setImageDrawable(icon) },
            LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { marginEnd = dp(7f) })
        addView(TextView(this@CardActivity).apply {
            text = info.app; setTextColor(readable(CallerCard.color(info.pkg))); textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })
    }

    /** The app's colour darkened until it reads well on white (WhatsApp green is too light as is). */
    private fun readable(c: Int): Int {
        val hsv = FloatArray(3).also { Color.colorToHSV(c, it) }
        hsv[2] = minOf(hsv[2], 0.62f)
        return Color.HSVToColor(hsv)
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

    private fun avatar(info: CallerCard.Info, accent: Int, size: Int): View {
        val face: View = if (info.photo != null) ImageView(this).apply {
            setImageBitmap(info.photo); scaleType = ImageView.ScaleType.CENTER_CROP
        } else TextView(this).apply {
            text = initials(info.name); gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = size / resources.displayMetrics.density * 0.36f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(blend(accent, 0.9f)) }
        }
        face.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        face.clipToOutline = true
        face.elevation = dp(8f).toFloat()
        // A soft ring that pulses around the avatar while it rings.
        val holder = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        val ring = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(2f), 0x99FFFFFF.toInt()) }
            alpha = 0f
        }
        holder.addView(ring, FrameLayout.LayoutParams(size, size))
        holder.addView(face, FrameLayout.LayoutParams(size, size))
        anims += ObjectAnimator.ofPropertyValuesHolder(ring,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.35f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.35f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.9f, 0f)).apply {
            duration = 1600; repeatCount = ValueAnimator.INFINITE; start()
        }
        return holder
    }

    private fun roundButton(icon: Int, color: Int, label: String, size: Int, onClick: (View) -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            clipChildren = false
            val circle = ImageView(this@CardActivity).apply {
                setImageResource(icon)
                val p = (size * 0.27f).toInt(); setPadding(p, p, p, p)
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
                elevation = dp(6f).toFloat()
                contentDescription = label
                setOnClickListener { onClick(it) }
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(90).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    }
                    false
                }
            }
            addView(circle, LinearLayout.LayoutParams(size, size))
            addView(TextView(this@CardActivity).apply {
                text = label; setTextColor(0xF2FFFFFF.toInt()); textSize = 13f; gravity = Gravity.CENTER
                setPadding(0, dp(7f), 0, 0)
                setShadowLayer(dp(4f).toFloat(), 0f, 0f, 0x80000000.toInt())
            }, LinearLayout.LayoutParams(-2, -2))
        }

    /** Gentle "breathing" of the Answer button, so it reads as the main action. */
    private fun breathe(v: View) {
        anims += ObjectAnimator.ofPropertyValuesHolder(v,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.08f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.08f)).apply {
            duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE; start()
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
     * Where the cameras cut into the razr cover display, in [root]'s coordinates, or null. Motorola reports this cut-out
     * only to com.android., com.motorola. and com.google. apps (zz_moto_config_cli_packages_use_displaycutout), so take
     * its size from the system's own config and place it as Motorola does (com.motorola.server.cli.CliDisplayCutout:
     * the bottom-right corner in the natural orientation; 495×349 px on the razr 60 ultra).
     */
    private fun coverCameras(root: View): Rect? {
        val d = display ?: return null
        if (d.displayId == android.view.Display.DEFAULT_DISPLAY || d.rotation != android.view.Surface.ROTATION_0) return null
        val r = android.content.res.Resources.getSystem()
        fun int(name: String) = r.getIdentifier(name, "integer", "android").takeIf { it != 0 }?.let { r.getInteger(it) } ?: 0
        val cw = int("config_cli_display_cutout_camera_width"); val ch = int("config_cli_display_cutout_camera_height")
        val screen = windowManager.maximumWindowMetrics.bounds
        if (cw <= 0 || ch <= 0 || cw >= screen.width() || ch >= screen.height()) return null
        val at = IntArray(2).also { root.getLocationOnScreen(it) }
        val cams = Rect(screen.right - cw, screen.bottom - ch, screen.right, screen.bottom).apply { offset(-at[0], -at[1]) }
        return cams.takeIf { it.intersect(0, 0, root.width, root.height) }   // not over a window that stops above them
    }
}
