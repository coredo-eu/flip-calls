package eu.coredo.flipcalls

import eu.coredo.flipcalls.CardGeometry.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The caller card on the razr cover displays (sizes from the phone itself and from the makers' specs). */
class CardGeometryTest {
    private fun dp(v: Float, d: Float) = (v * d).toInt()

    private fun sane(p: CardGeometry.Plan, w: Int, h: Int, cams: Box?) {
        val screen = Box(0, 0, w, h)
        for ((name, b) in listOf("caller" to p.caller, "buttons" to p.buttons, "badge" to p.badge)) {
            assertTrue("$name inside the screen: $b", screen.contains(b))
            assertTrue("$name not empty: $b", b.width > 0 && b.height > 0)
            if (cams != null) assertFalse("$name clear of the cameras: $b", b.intersects(cams))
        }
        assertFalse(p.caller.intersects(p.buttons))
        assertFalse(p.caller.intersects(p.badge))
        assertFalse(p.buttons.intersects(p.badge))
        assertTrue("avatar fits: ${p.avatar} in ${p.caller}", p.avatar <= p.caller.height && p.avatar <= p.caller.width)
    }

    @Test fun razr60UltraCover() {
        // 1080×1272 px at 360 dpi; the cameras take the bottom-right 495×349 px (Motorola's own config on the phone).
        val d = 2.25f
        val cams = Box(1080 - 495, 1272 - 349, 1080, 1272)
        val p = CardGeometry.plan(1080, 1272, d, cams = cams)
        sane(p, 1080, 1272, cams)
        assertTrue(p.small)
        // The app's name beside the cameras, in their band; nothing left empty under the buttons.
        assertFalse(p.badgeCentered)
        assertEquals(cams.top, p.badge.top)
        assertTrue(p.badge.right <= cams.left)
        assertTrue(p.buttons.bottom >= cams.top - dp(16f, d))
        assertTrue("a big avatar without a photo: ${p.avatar}", p.avatar >= dp(140f, d))
    }

    @Test fun smallPhotoIsNotBlownUpPastThreeTimes() {
        val d = 2.25f
        val cams = Box(1080 - 495, 1272 - 349, 1080, 1272)
        val big = CardGeometry.plan(1080, 1272, d, cams = cams, photoPx = 720)
        val tiny = CardGeometry.plan(1080, 1272, d, cams = cams, photoPx = 84)   // Telegram's 84 px (2026-12-22 17:19)
        assertTrue(tiny.avatar < big.avatar)
        assertEquals(dp(CardGeometry.MIN_AVATAR_DP, d).toFloat(), tiny.avatar.toFloat(), 1f)
    }

    @Test fun squareCoverWithoutCutout() {
        // razr 2024 / 2025 / 2026 and razr+ 2023: 1056×1066 px; the band runs across the bottom.
        val p = CardGeometry.plan(1056, 1066, 2.25f)
        sane(p, 1056, 1066, null)
        assertTrue(p.badgeCentered)
        assertTrue(p.avatar >= dp(100f, 2.25f))
    }

    @Test fun camerasOnTheOtherSideOrOnTop() {
        val d = 2.25f
        val left = Box(0, 1066 - 300, 420, 1066)
        sane(CardGeometry.plan(1056, 1066, d, cams = left), 1056, 1066, left)
        assertTrue(CardGeometry.plan(1056, 1066, d, cams = left).badge.left >= left.right)
        val top = Box(1056 - 400, 0, 1056, 280)
        val p = CardGeometry.plan(1056, 1066, d, cams = top)
        sane(p, 1056, 1066, top)
        assertTrue(p.caller.top >= top.bottom)
    }

    @Test fun innerScreenWithBars() {
        // The open phone (demo): 1224×2992 px at 480 dpi, status and navigation bars.
        val p = CardGeometry.plan(1224, 2992, 3f, barTop = 135, barBottom = 72)
        sane(p, 1224, 2992, null)
        assertFalse(p.small)
        assertTrue(p.caller.top >= 135 && p.badge.bottom <= 2992 - 72)
    }

    @Test fun strangeCutoutIsIgnored() {
        // A cut-out over half the screen is no camera band: laid out as without one.
        val p = CardGeometry.plan(1080, 1272, 2.25f, cams = Box(0, 0, 1080, 900))
        assertTrue(p.badgeCentered)
    }
}
