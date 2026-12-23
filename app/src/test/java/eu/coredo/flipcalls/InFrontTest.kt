package eu.coredo.flipcalls

import android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED
import android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
import android.app.usage.UsageEvents.Event.ACTIVITY_STOPPED
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Is one of an app's screens in front, from its usage events (Telegram 2026-12-18 12:57: Answer only then). */
class InFrontTest {
    private val launch = "org.telegram.ui.LaunchActivity"
    private val other = "org.telegram.ui.PhotoViewer"

    @Test fun nothing() = assertFalse(InFront.resumed(emptyList()))

    @Test fun shown() = assertTrue(InFront.resumed(listOf(ACTIVITY_RESUMED to launch)))

    @Test fun shownThenPaused() = assertFalse(InFront.resumed(listOf(ACTIVITY_RESUMED to launch, ACTIVITY_PAUSED to launch)))

    @Test fun pausedAndShownAgain() = assertTrue(InFront.resumed(listOf(
        ACTIVITY_RESUMED to launch, ACTIVITY_PAUSED to launch, ACTIVITY_STOPPED to launch, ACTIVITY_RESUMED to launch)))

    /** A second screen of the same app comes up before the first is paused and stopped: still in front. */
    @Test fun secondScreenOverFirst() = assertTrue(InFront.resumed(listOf(
        ACTIVITY_RESUMED to launch, ACTIVITY_RESUMED to other, ACTIVITY_PAUSED to launch, ACTIVITY_STOPPED to launch)))

    /** Telegram's chats left in front from before the call (the same LaunchActivity as its call screen): not counted. */
    @Test fun screenFromBeforeTheCallDoesNotCount() {
        assertFalse(InFront.resumedSince(listOf(Triple(ACTIVITY_RESUMED, launch, 1_000L)), since = 5_000L))
        assertTrue(InFront.resumedSince(listOf(Triple(ACTIVITY_RESUMED, launch, 1_000L), Triple(ACTIVITY_PAUSED, launch, 2_000L),
            Triple(ACTIVITY_RESUMED, launch, 6_000L)), since = 5_000L))
    }

    @Test fun bothGone() = assertFalse(InFront.resumed(listOf(
        ACTIVITY_RESUMED to launch, ACTIVITY_RESUMED to other, ACTIVITY_PAUSED to launch, ACTIVITY_PAUSED to other)))
}
