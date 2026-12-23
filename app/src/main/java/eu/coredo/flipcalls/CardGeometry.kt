package eu.coredo.flipcalls

import kotlin.math.roundToInt

/**
 * Where everything goes on the caller card, from the screen alone: its size, density, system bars and the cameras'
 * cut-out. Plain arithmetic, unit-tested for the razr cover displays ([CardGeometryTest]), so the card is laid out
 * once, in one pass, and nothing moves after its first frame. (0.16 placed it twice — from the display's size, then
 * from the window's — and moved the caller block after layout: the jumps the owner saw as jerky, 2026-12-22.)
 *
 * Top to bottom: the caller (avatar, name, a note), the two buttons, and a band for which app is calling. Where the
 * cameras cut into the screen (razr 60 ultra: the bottom-right corner, 495×349 px of 1080×1272) the band is as tall as
 * they are and the app's name sits beside them — that corner was left empty before; elsewhere it is a short band across.
 */
object CardGeometry {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        fun intersects(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
        fun contains(o: Box) = o.left >= left && o.right <= right && o.top >= top && o.bottom <= bottom
    }

    data class Plan(
        val caller: Box,          // avatar, name and note, centred in it
        val avatar: Int,          // avatar diameter
        val nameSp: Float,        // the name's largest text size; on the cover it shrinks to fit one line
        val buttons: Box,         // the two buttons: swipe hint above, circle, label below
        val button: Int,          // circle diameter
        val hint: Int,            // height of the swipe hint above each circle
        val badge: Box,           // the calling app: icon, name, kind of call
        val badgeCentered: Boolean,
        val small: Boolean,       // a cover display
    )

    /** A photo is never blown up more than this, unless the avatar would then be smaller than [MIN_AVATAR_DP]. */
    const val MAX_UPSCALE = 3
    const val MIN_AVATAR_DP = 132f

    /**
     * [w]×[h] px at [density] (px per dp); [barTop] / [barBottom]: system bars; [cams]: the camera cut-out in the
     * same coordinates, if any; [photoPx]: the smaller side of the caller's photo, null without one.
     */
    fun plan(w: Int, h: Int, density: Float, barTop: Int = 0, barBottom: Int = 0, cams: Box? = null, photoPx: Int? = null): Plan {
        fun dp(v: Float) = (v * density).roundToInt()
        val small = h / density < 700f   // razr covers are 565 or 474 dp tall, the inner screen about 1000
        val pad = maxOf(dp(20f), (w * 0.06f).roundToInt())
        val gap = dp(12f)
        val topEdge = maxOf(barTop, pad)
        val bottomEdge = h - maxOf(barBottom, dp(8f))
        val cut = cams?.takeIf { it.width in 1 until w && it.height in 1 until h / 2 }
        val atBottom = cut != null && cut.bottom >= h - dp(2f)
        val atTop = cut != null && !atBottom && cut.top <= dp(2f)
        val onRight = cut != null && cut.left >= w - cut.right   // more room on its left than on its right

        val badge: Box
        val contentTop: Int
        val contentBottom: Int
        val centered: Boolean
        if (cut != null && (atBottom || atTop)) {
            val left = if (onRight) pad else cut.right + gap
            val right = if (onRight) cut.left - gap else w - pad
            badge = if (atBottom) Box(left, cut.top, right, bottomEdge) else Box(left, topEdge, right, maxOf(cut.bottom, topEdge + dp(48f)))
            contentTop = if (atBottom) topEdge else badge.bottom + gap
            contentBottom = if (atBottom) cut.top - gap else bottomEdge
            centered = false
        } else {
            val band = (h * if (small) 0.15f else 0.09f).roundToInt().coerceIn(dp(56f), dp(96f))
            badge = Box(pad, bottomEdge - band, w - pad, bottomEdge)
            contentTop = topEdge
            contentBottom = badge.top - gap
            centered = true
        }

        val button = (w * 0.17f).roundToInt().coerceIn(dp(60f), dp(84f))
        val hint = dp(24f)
        val label = dp(30f)
        val buttons = Box(pad, contentBottom - hint - button - label, w - pad, contentBottom)
        val caller = Box(pad, contentTop, w - pad, buttons.top - gap)

        val nameSp = if (small) 30f else 34f
        val texts = dp(nameSp * 1.3f) + dp(14f) + dp(24f)   // the name's line, the gap above it, a note's line
        val most = minOf((w * 0.42f).roundToInt(), dp(200f), caller.height - texts).coerceAtLeast(dp(48f))
        val avatar = if (photoPx == null) most else minOf(most, maxOf(photoPx * MAX_UPSCALE, dp(MIN_AVATAR_DP)))
        return Plan(caller, avatar, nameSp, buttons, button, hint, badge, centered, small)
    }
}
