package eu.coredo.flipcalls

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Answer / Decline buttons of the caller card. A broadcast, not an activity: a notification button that opens an
 * activity asks for the PIN on the lock screen, a broadcast works on the locked (closed) phone straight away.
 */
class CardReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val answer = when (i.action) {
            CallerCard.ACTION_ANSWER -> true
            CallerCard.ACTION_DECLINE -> false
            else -> return
        }
        if (CallerCard.current?.demo != true) CallListener.instance?.fromCard(i.getStringExtra(CallerCard.EXTRA_KEY), answer)
        CallerCard.hide(c)
    }
}
