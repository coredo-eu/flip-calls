package eu.coredo.flipcalls

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper

/**
 * Where a messenger's call is heard while the flip is closed: the speaker (or the car's / Bluetooth device), never the
 * earpiece inside the closed phone.
 *
 * Why this way (2026-12-22 22:04, Telegram answered on the cover, Android 17): Android takes the call audio device only
 * from the app that leads the call — the last app in MODE_IN_COMMUNICATION whose call audio is playing or recording
 * (AOSP AudioService.getAudioModeOwnerHandler / updateAudioModeHandlers); any other app's setCommunicationDevice is kept
 * but not used (AudioDeviceBroker.topCommunicationRouteClient). Flip Calls' speaker request was logged by Android as
 * "preferredCommunicationDevice: null" and the call stayed on the earpiece.
 *
 * So while the flip is closed Flip Calls itself leads: MODE_IN_COMMUNICATION plus a silent call-audio stream of its own
 * — exactly what Android looks at — and then the device. The messenger's own audio follows that device (all call audio
 * goes to the one communication device). Released when the flip opens or the call ends: the messenger leads again and
 * its own choice (the earpiece at the ear) comes back. If Flip Calls dies meanwhile, Android drops its mode and its
 * stream with the process.
 *
 * While it holds, a device that comes or goes is followed: Bluetooth or the car connected → there, gone → the speaker; a
 * headset plugged in → let go, the messenger's own routing takes it there. The messenger's own speaker button does not
 * work meanwhile (Android ignores its choice while Flip Calls leads); opening the flip gives it back.
 *
 * Not for regular (SIM) calls: Android's call service leads those and outranks every app.
 */
class CallAudio(private val ctx: Context) {
    private val am get() = ctx.getSystemService(AudioManager::class.java)
    private var track: AudioTrack? = null

    /** The device held now, or null. */
    var held: AudioDeviceInfo? = null
        private set

    /** Told when the device changed by itself, after [follow]: the new one, or null when let go. */
    var onChange: ((AudioDeviceInfo?) -> Unit)? = null

    /** Whether the speaker may be used now (the flip closed, the inner display dark): else a hold on it is let go. */
    var speakerOk: () -> Boolean = { true }

    private var heldAt = 0L
    /** How many times the lead was taken again during this hold ([retake]). */
    var retakes = 0
        private set

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = follow()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = follow()
    }
    private var watching = false

    /** Leads the call audio and puts it on [to]. true if Android took it (checked by the caller a moment later). */
    fun hold(to: AudioDeviceInfo): Boolean {
        val am = am ?: return false
        return try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (track == null) track = silence().also { it.play() }
            held = to
            heldAt = android.os.SystemClock.elapsedRealtime()
            if (!watching) { am.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper())); watching = true }
            am.setCommunicationDevice(to)
        } catch (e: Exception) {
            EventLog.add(ctx, R.string.log_audio_hold_failed, e.javaClass.simpleName)
            release(); false
        }
    }

    /** Whether the call audio is on the held device now. */
    fun took(): Boolean = held?.let { am?.communicationDevice?.type == it.type } == true

    /** Held, but the call audio has been elsewhere past the first moments: the messenger set its mode again and leads. */
    fun lost(): Boolean = held != null && !took() && android.os.SystemClock.elapsedRealtime() - heldAt > LOST_AFTER_MS

    /**
     * Takes the lead back: a messenger that sets MODE_IN_COMMUNICATION again (Signal as the call connects, any of them on
     * a reconnect) becomes the most recent and leads again. Setting the same mode again renews ours (AOSP
     * SetModeDeathHandler.setMode updates its time; the owner is the most recent active one).
     */
    fun retake(): Boolean {
        val to = held ?: return false
        val am = am ?: return false
        retakes++
        heldAt = android.os.SystemClock.elapsedRealtime()
        return try { am.mode = AudioManager.MODE_IN_COMMUNICATION; am.setCommunicationDevice(to) } catch (_: Exception) { false }
    }

    /** Lets go: the messenger leads its call audio again. */
    fun release() {
        if (held == null && track == null) return
        held = null
        retakes = 0
        if (watching) { try { am?.unregisterAudioDeviceCallback(devices) } catch (_: Exception) {}; watching = false }
        try { am?.clearCommunicationDevice() } catch (_: Exception) {}
        track?.let { t -> try { t.stop() } catch (_: Exception) {}; t.release() }
        track = null
        try { am?.mode = AudioManager.MODE_NORMAL } catch (_: Exception) {}
    }

    /**
     * The place for the call while held: a headset belongs to the messenger's own routing (let go), then Bluetooth or the
     * car, then the speaker. Android calls this once at registration with what is there: then nothing changes.
     */
    private fun follow() {
        val cur = held ?: return
        val am = am ?: return
        val list = try { am.availableCommunicationDevices } catch (_: Exception) { return }
        if (list.any { Accessories.kindOf(it.type) == Accessories.Kind.HEADSET }) { release(); onChange?.invoke(null); return }
        val to = list.firstOrNull { Accessories.kindOf(it.type).let { k -> k == Accessories.Kind.BLUETOOTH || k == Accessories.Kind.CAR } }
            ?: list.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: return
        if (to.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && !speakerOk()) { release(); onChange?.invoke(null); return }
        if (to.id == cur.id) return
        held = to
        heldAt = android.os.SystemClock.elapsedRealtime()
        try { am.setCommunicationDevice(to) } catch (_: Exception) {}
        onChange?.invoke(to)
    }

    /** Whether the speaker is what is held. */
    fun onSpeaker(): Boolean = held?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    private companion object { const val LOST_AFTER_MS = 2_000L }

    /** A call-audio stream of silence, looping: "call audio playing" for Android, nothing to hear. */
    private fun silence(): AudioTrack {
        val rate = 16_000
        val frames = rate / 5   // 200 ms, looped
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(frames * 2)
            .build()
        t.write(ShortArray(frames), 0, frames)
        t.setLoopPoints(0, frames, -1)
        return t
    }
}

/**
 * The ring silenced by the volume or power key on our ringing card (matrix А11), as Android does for its own calls and
 * the messengers' own call screens do (Telegram VoIPFragment: a volume key while ringing → stopRinging). Flip Calls
 * cannot stop another app's ringtone, so the phone goes to vibrate for this ring and back to normal afterwards. Normal →
 * vibrate is no Do Not Disturb change and needs no special access (AOSP AudioService.wouldToggleZenMode). Recorded, so
 * a restart in between still puts it back; left as it is if the user changed the ringer meanwhile.
 */
object Ringer {
    private const val KEY = "ring_silenced_from"   // the ringer mode before, while silenced by us

    private fun p(c: Context) = c.getSharedPreferences("flipcalls", Context.MODE_PRIVATE)

    fun silence(c: Context, app: Any) {
        val am = c.getSystemService(AudioManager::class.java) ?: return
        if (p(c).contains(KEY) || am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        try {
            am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
            p(c).edit().putInt(KEY, AudioManager.RINGER_MODE_NORMAL).apply()
            EventLog.add(c, R.string.log_ring_silenced, app)
        } catch (e: Exception) { EventLog.add(c, R.string.log_ring_silence_failed, app, e.javaClass.simpleName) }
    }

    fun restore(c: Context) {
        val was = p(c).getInt(KEY, -1)
        if (was < 0) return
        p(c).edit().remove(KEY).apply()
        val am = c.getSystemService(AudioManager::class.java) ?: return
        if (am.ringerMode == AudioManager.RINGER_MODE_VIBRATE) try { am.ringerMode = was } catch (_: Exception) {}
    }
}
