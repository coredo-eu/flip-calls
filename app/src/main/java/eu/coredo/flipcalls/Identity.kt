package eu.coredo.flipcalls

/**
 * Which app a notification is taken for. Normally the package that posted it. In test mode the test messenger may say it
 * stands in for a real app ([EXTRA_AS]): then every *table lookup* (watched apps, kind of app, keep-awake
 * choice, name) is that app's, so that a test call goes the same way as that app's call. What touches the actual process
 * or window — binding its service, whether its screen is in front, its channels, its intents — stays with the posting
 * package.
 */
object Identity {
    const val EXTRA_AS = "eu.coredo.flipcalls.as"

    /**
     * [posted] posted it, its extras say [claimed]; [known]: the apps that may be stood in for. Never a phone app: its
     * calls are answered through Android's call service, which would answer a real SIM call.
     */
    fun appOf(posted: String, claimed: String?, test: Boolean, known: Set<String>): String =
        if (test && posted == CallListener.TEST_PKG && claimed != null && claimed in known && claimed !in CallListener.PHONE)
            claimed else posted

    /**
     * What state about a call is kept under (an answered call, the audio hold, a screen opened…): the app, and for an
     * imitation the posting package with it, so that a test call never passes for the real app's or the other way round.
     */
    fun owner(posted: String, app: String): String = if (posted == app) app else "$posted>$app"
    fun appIn(owner: String): String = owner.substringAfter('>')
    fun isImitation(owner: String) = '>' in owner
}

/**
 * The test messenger's own calls, the ones that stand in for no app: what the bench's older scenarios still rely on.
 * Kept out of the real apps' tables, here in one place; to be deleted once every scenario imitates a real app.
 */
object PlainTest {
    private const val CALL_CHANNEL = "fake_calls"

    /** Its incoming-call channel, for [LockscreenCalls]. */
    fun callChannel(pkg: String, channel: String) = pkg == CallListener.TEST_PKG && channel == CALL_CHANNEL
}
