package eu.coredo.flipcalls

import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri

/**
 * What the phone's calls are connected to besides its own earpiece and speaker: a car, a headset.
 *
 * Android Auto no longer puts Android into car mode (since Android 12; on the owner's razr 2026-12-22 17:12–17:18 the
 * system logged mCarMode=false all along). It is asked the way androidx.car.app's CarConnection does: the car host's
 * provider "androidx.car.app.connection" (on this phone Android Auto's ProjectionStateProvider), column
 * CarConnectionState — 0 no car, 1 a car running Android itself, 2 Android Auto.
 * https://developer.android.com/reference/androidx/car/app/connection/CarConnection
 *
 * The provider lives in another app, which may have to start first: never asked on the main thread (a wait there would
 * hold the cover card and the flip). Asked in the background when the listener starts, when Android Auto announces a
 * change (the broadcast CarConnection listens to; its name is in Android Auto's own code on the owner's phone,
 * 2026-12-22) and when a call starts ringing; [car] answers from what was last heard.
 */
object Accessories {
    private val CAR_CONNECTION: Uri = Uri.parse("content://androidx.car.app.connection")
    private const val CAR_STATE = "CarConnectionState"
    private const val CAR_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"

    @Volatile private var carState = 0
    /** Test hook (adb): a car connected (true) or not (false) whatever the phone says; null: the phone's word. */
    @Volatile var testCar: Boolean? = null
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var receiver: BroadcastReceiver? = null

    /** Kinds of call audio device that are not the phone itself. */
    enum class Kind { BLUETOOTH, HEADSET, CAR }

    /** A car is connected: Android Auto (wired or wireless), a car running Android, or car mode set by another app. The
     *  test hook only while test mode holds: left set when the bench lost the phone, it must not decide real calls. */
    fun car(c: Context): Boolean = testCar?.takeIf { Prefs.test(c) }
        ?: (c.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_CAR || carState != 0)

    /** Asks the car host again, in the background; [car] has the answer once it comes. */
    fun askCar(c: Context) {
        val app = c.applicationContext
        io.execute {
            carState = try {
                app.contentResolver.query(CAR_CONNECTION, arrayOf(CAR_STATE), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getInt(0) else 0 } ?: 0
            } catch (_: Exception) { 0 }   // no Android Auto on the phone, or it said no
        }
    }

    /** Follow Android Auto's announcements from now on (the call listener, while it runs). */
    fun watch(c: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() { override fun onReceive(x: Context, i: Intent) = askCar(x) }
        try { c.registerReceiver(r, IntentFilter(CAR_UPDATED), Context.RECEIVER_EXPORTED); receiver = r } catch (_: Exception) {}
        askCar(c)
    }

    fun unwatch(c: Context) {
        receiver?.let { try { c.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
    }

    /** A car or Bluetooth device that can take calls is connected: where a ringing call should be seen too. */
    fun carOrBluetooth(c: Context): Boolean = car(c) ||
        c.getSystemService(AudioManager::class.java)?.let(::callDevice).let { it == Kind.BLUETOOTH || it == Kind.CAR }

    /** The device a call should go to instead of the closed phone's earpiece: a car's or Bluetooth device, if any. */
    fun bluetoothDevice(am: AudioManager): AudioDeviceInfo? = try {
        am.availableCommunicationDevices.firstOrNull { kindOf(it.type).let { k -> k == Kind.BLUETOOTH || k == Kind.CAR } }
    } catch (_: Exception) { null }

    /** What an audio device of this [type] is, for calls; null: the phone's own earpiece or speaker, or nothing. */
    fun kindOf(type: Int?): Kind? = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> Kind.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> Kind.HEADSET
        AudioDeviceInfo.TYPE_BUS -> Kind.CAR
        else -> null
    }

    /**
     * A device that call audio can go to now besides the phone itself (a car's Bluetooth is a Bluetooth device here),
     * whether or not the call uses it yet: a messenger moves its call there by itself a moment after answering.
     */
    fun callDevice(am: AudioManager): Kind? = try {
        am.availableCommunicationDevices.firstNotNullOfOrNull { kindOf(it.type) }
    } catch (_: Exception) { null }
}
