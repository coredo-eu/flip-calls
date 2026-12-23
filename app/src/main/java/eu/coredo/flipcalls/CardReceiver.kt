package eu.coredo.flipcalls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Answer / Decline buttons of the caller card's notification (the quiet one under our screen, or the pop-up when the
 * screen did not come up). A broadcast, not an activity: a notification button that opens an activity asks for the PIN
 * on the lock screen, a broadcast works on the locked (closed) phone straight away.
 *
 * A tap there neither answers nor declines: a single touch in a pocket must not (matrix А6, as on the screen itself,
 * where it takes a swipe up). It brings our screen back.
 */
class CardReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != CallerCard.ACTION_ANSWER && i.action != CallerCard.ACTION_DECLINE) return
        CallerCard.reopen(c)
    }
}
