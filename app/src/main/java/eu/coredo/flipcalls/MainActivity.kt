package eu.coredo.flipcalls

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * The settings screen: a status card (ready / what is missing), the switches grouped by when they apply, an example
 * call for the cover screen, and the local event log folded away at the bottom. Built in code, no support libraries.
 */
class MainActivity : Activity() {
    private companion object { const val ASK_NOTIFICATIONS = 1; const val ASK_CONTACTS = 2; const val ASK_ANSWER = 3 }

    private lateinit var statusCard: LinearLayout
    private lateinit var log: TextView
    private lateinit var logBox: LinearLayout
    private lateinit var logToggle: TextView
    private lateinit var overlayState: TextView
    private lateinit var contactsState: TextView
    private lateinit var batteryGroup: LinearLayout

    private val night get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val bg get() = if (night) 0xFF0F1115.toInt() else 0xFFF6F7F9.toInt()
    private val surface get() = if (night) 0xFF1B1F26.toInt() else Color.WHITE
    private val text1 get() = if (night) 0xFFECEFF4.toInt() else 0xFF14171C.toInt()
    private val text2 get() = if (night) 0xFFA0A7B4.toInt() else 0xFF5B6472.toInt()
    private val line get() = if (night) 0xFF2A2F38.toInt() else 0xFFE6E9EE.toInt()
    private val accent = 0xFF1E88E5.toInt()
    private val green = 0xFF2E9D5B.toInt()
    private val amber = 0xFFE0912B.toInt()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()   // the header below carries the name
        OldPhoneAccount.remove(this)   // also where notification access is off, so the listener never starts
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(header())
        statusCard = card().also { root.addView(it, margins(top = 20)) }

        root.addView(section(R.string.section_flip))
        root.addView(group(
            toggleRow(R.string.sw_answer, R.string.desc_answer, Prefs.ANSWER),
            toggleRow(R.string.sw_hang_up, R.string.desc_hang_up, Prefs.HANG_UP),
            toggleRow(R.string.sw_keep_on_speaker, R.string.desc_keep, Prefs.KEEP_ON_SPEAKER),
        ))
        root.addView(section(R.string.section_closed))
        root.addView(group(
            toggleRow(R.string.sw_card, R.string.desc_card, Prefs.CARD),
            toggleRow(R.string.sw_speaker_when_closed, R.string.desc_speaker, Prefs.SPEAKER_WHEN_CLOSED),
        ))
        root.addView(primaryButton(getString(R.string.btn_demo)) { demo() }, margins(top = 16))

        // Messengers with restricted battery use lose the internet in battery saver: their calls may never arrive.
        root.addView(section(R.string.section_battery))
        root.addView(TextView(this).apply {
            text = getString(R.string.desc_battery); textSize = 13f; setTextColor(text2); setPadding(dp(4), 0, dp(4), dp(10))
        })
        batteryGroup = group().also { root.addView(it) }

        root.addView(section(R.string.section_more))
        overlayState = TextView(this).apply { textSize = 14f; setTextColor(text2) }
        contactsState = TextView(this).apply { textSize = 14f; setTextColor(text2) }
        root.addView(group(
            linkRow(R.string.btn_overlay, R.string.desc_overlay, overlayState) { openOverlaySettings() },
            linkRow(R.string.btn_contacts, R.string.desc_contacts, contactsState) {
                if (granted(Manifest.permission.READ_CONTACTS)) openAppSettings()
                else requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), ASK_CONTACTS)
            },
        ))

        logToggle = textButton(getString(R.string.btn_show_log)) {
            logBox.visibility = if (logBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            logToggle.text = getString(if (logBox.visibility == View.VISIBLE) R.string.btn_hide_log else R.string.btn_show_log)
        }
        root.addView(logToggle, margins(top = 20))
        logBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        logBox.addView(TextView(this).apply { text = getString(R.string.log_note); textSize = 13f; setTextColor(text2) })
        logBox.addView(LinearLayout(this).apply {
            addView(textButton(getString(R.string.btn_refresh)) { render() })
            addView(textButton(getString(R.string.btn_clear_log)) { EventLog.clear(this@MainActivity); render() })
        })
        log = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(text2); setTextIsSelectable(true)
            background = rounded(surface, 14); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        logBox.addView(log, margins(top = 8))
        root.addView(logBox)

        val scroll = ScrollView(this).apply { addView(root); clipToPadding = false; setBackgroundColor(bg) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(dp(20) + bars.left, dp(16) + bars.top, dp(20) + bars.right, dp(24) + bars.bottom)
            insets
        }
        setContentView(scroll)
    }

    /** Example card (no real call): checks how it looks on the cover screen; its buttons only close it. */
    private fun demo() {
        val info = CallerCard.Info("org.thoughtcrime.securesms", "Signal", getString(R.string.demo_name), null, demo = true)
        CallerCard.show(this, info)
        log.postDelayed({ if (CallerCard.current === info) CallerCard.hide(this) }, 30_000)   // a later example keeps its own 30 s
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val access = getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, CallListener::class.java))
        val hinge = getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)
        // The next thing missing: text, button, what it does. A fresh install has none of these (2026-12-18); without
        // the last two the caller card depends on what Android lets an app in the background show.
        val card = Prefs.get(this, Prefs.CARD)
        val step: Triple<Int, Int, () -> Unit>? = when {
            !access -> Triple(R.string.status_setup_sub, R.string.btn_notification_access, ::openListenerSettings)
            card && !notificationsOn() -> Triple(R.string.status_notifications_sub, R.string.btn_notifications, ::askNotifications)
            card && !Settings.canDrawOverlays(this) -> Triple(R.string.status_overlay_sub, R.string.btn_overlay, ::openOverlaySettings)
            !InFront.allowed(this) -> Triple(R.string.status_usage_sub, R.string.btn_usage, ::openUsageSettings)
            // Last: only regular calls need it, and refusing it must not hide the usage access step.
            card && !granted(Manifest.permission.ANSWER_PHONE_CALLS) ->
                Triple(R.string.status_answer_calls_sub, R.string.btn_answer_calls, ::askAnswerCalls)
            else -> null
        }
        val ready = step == null && hinge != null
        statusCard.removeAllViews()
        statusCard.background = rounded(if (ready) tint(green) else tint(amber), 20)
        statusCard.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(View(this@MainActivity).apply { background = oval(if (ready) green else amber) }, LinearLayout.LayoutParams(dp(10), dp(10)))
            addView(TextView(this@MainActivity).apply {
                text = getString(if (ready) R.string.status_ready else R.string.status_setup)
                textSize = 18f; setTypeface(typeface, Typeface.BOLD); setTextColor(text1); setPadding(dp(10), 0, 0, 0)
            })
        })
        statusCard.addView(TextView(this).apply {
            text = getString(if (hinge == null) R.string.status_no_hinge else step?.first ?: R.string.status_ready_sub)
            textSize = 14f; setTextColor(text2); setPadding(0, dp(4), 0, 0)
        })
        if (step != null) statusCard.addView(primaryButton(getString(step.second)) { step.third() }, margins(top = 12))
        if (access) statusCard.addView(TextView(this).apply {
            text = getString(R.string.status_now, CallListener.instance?.statusLine() ?: getString(R.string.now_not_connected))
            textSize = 12f; setTextColor(text2); setPadding(0, dp(6), 0, 0)
        })
        overlayState.text = getString(if (Settings.canDrawOverlays(this)) R.string.word_yes else R.string.word_no)
        contactsState.text = getString(if (granted(Manifest.permission.READ_CONTACTS)) R.string.word_yes else R.string.word_no)
        log.text = EventLog.read(this).lines().reversed().joinToString("\n")
        renderBattery()
    }

    /**
     * Each installed messenger and whether Android lets it use the battery without restriction. Only such apps keep
     * the internet in battery saver (Android's power-save allowlist; NetworkPolicyManagerService blocks the others
     * with BLOCKED_REASON_BATTERY_SAVER), so with a restricted one a call may not reach the phone at all
     * (the owner, 2026-12-22: no calls in battery saver). A tap opens the app's info, where its battery use is set.
     */
    private fun renderBattery() {
        val pm = getSystemService(PowerManager::class.java)
        val apps = CallListener.MESSENGERS.filter { installed(it) }
        val refused = Prefs.coverRefused(this)
        batteryGroup.removeAllViews()
        apps.forEachIndexed { i, pkg ->
            val free = try { pm.isIgnoringBatteryOptimizations(pkg) } catch (_: Exception) { true }
            if (i > 0) batteryGroup.addView(View(this).apply { setBackgroundColor(line) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(18) })
            batteryGroup.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(14))
                try { addView(ImageView(this@MainActivity).apply { setImageDrawable(packageManager.getApplicationIcon(pkg)) },
                    LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) }) } catch (_: Exception) {}
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@MainActivity).apply { text = CallListener.appName(this@MainActivity, pkg); textSize = 16f; setTextColor(text1) })
                    // Its Answer opens its call screen, which Motorola let on the cover only for allowed apps: say so
                    // (Signal and Viber on a razr 50 ultra, 12-25: the caller card worked for Telegram only).
                    if (pkg in refused) addView(TextView(this@MainActivity).apply {
                        text = getString(R.string.cover_not_allowed, CallListener.appName(this@MainActivity, pkg))
                        textSize = 13f; setTextColor(amber); setPadding(0, dp(2), dp(8), 0)
                    })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply {
                    text = getString(if (free) R.string.battery_unrestricted else R.string.battery_restricted)
                    textSize = 14f; setTextColor(if (free) green else amber); setTypeface(typeface, if (free) Typeface.NORMAL else Typeface.BOLD)
                })
                setOnClickListener { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))) }
            })
        }
        batteryGroup.visibility = if (apps.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun installed(pkg: String) = try { packageManager.getApplicationInfo(pkg, 0).enabled } catch (_: Exception) { false }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun notificationsOn() = getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFICATIONS)
        else openNotificationSettings()
    }

    private fun askAnswerCalls() = requestPermissions(arrayOf(Manifest.permission.ANSWER_PHONE_CALLS), ASK_ANSWER)

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val p = permissions.firstOrNull() ?: return   // cancelled
        // Refused for good: Android shows no dialog any more, only its settings can change it.
        if (!granted(p) && !shouldShowRequestPermissionRationale(p))
            if (code == ASK_NOTIFICATIONS) openNotificationSettings() else openAppSettings()
        render()
    }

    private fun openNotificationSettings() =
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    private fun openAppSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    private fun openOverlaySettings() =
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    private fun openUsageSettings() {
        try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) {} }
    }

    private fun openListenerSettings() {
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
            ComponentName(this, CallListener::class.java).flattenToString(),
        )
        try { startActivity(detail) } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    // ---- building blocks ------------------------------------------------------------------------------------------

    private fun header() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_app) }, LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.app_name); textSize = 26f; setTypeface(typeface, Typeface.BOLD); setTextColor(text1)
            })
            addView(TextView(this@MainActivity).apply { text = getString(R.string.app_tagline); textSize = 14f; setTextColor(text2) })
        })
    }

    private fun section(title: Int) = TextView(this).apply {
        text = getString(title); textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(accent)
        setPadding(dp(4), dp(24), 0, dp(8))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(16))
    }

    /** Rows on one rounded surface, with hairlines between them. */
    private fun group(vararg rows: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = rounded(surface, 20)
        rows.forEachIndexed { i, r ->
            if (i > 0) addView(View(this@MainActivity).apply { setBackgroundColor(line) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { marginStart = dp(18) })
            addView(r)
        }
    }

    private fun texts(title: Int, desc: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(this@MainActivity).apply { text = getString(title); textSize = 16f; setTextColor(text1) })
        addView(TextView(this@MainActivity).apply { text = getString(desc); textSize = 13f; setTextColor(text2); setPadding(0, dp(2), 0, 0) })
    }

    @Suppress("DEPRECATION")
    private fun toggleRow(title: Int, desc: Int, key: String): View {
        val sw = Switch(this).apply {
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(states, intArrayOf(accent, if (night) 0xFFB8BEC8.toInt() else Color.WHITE))
            trackTintList = android.content.res.ColorStateList(states, intArrayOf(if (night) 0xFF3B6EA0.toInt() else 0xFF9CC8F2.toInt(), line))
            isChecked = Prefs.get(this@MainActivity, key)
            setOnCheckedChangeListener { _, on ->
                Prefs.set(this@MainActivity, key, on)
                if (key == Prefs.CARD) { CallListener.instance?.syncLockscreen(); render() }
            }
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(14), dp(12), dp(14))
            addView(texts(title, desc), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
            setOnClickListener { sw.toggle() }
        }
    }

    private fun linkRow(title: Int, desc: Int, state: TextView, onClick: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(14))
        addView(texts(title, desc), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(state.apply { setPadding(dp(12), 0, 0, 0) })
        setOnClickListener { onClick() }
    }

    private fun primaryButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE); stateListAnimator = null
        background = rounded(accent, 26); minHeight = dp(52); setOnClickListener { onClick() }
    }

    private fun textButton(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 15f; setTextColor(accent); setPadding(dp(4), dp(10), dp(16), dp(10))
        setOnClickListener { onClick() }
    }

    private fun margins(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
    /** The colour as a soft card background for the current day / night mode. */
    private fun tint(c: Int): Int {
        val a = if (night) 0.22f else 0.12f
        fun mix(ch: Int, base: Int) = (base + (ch - base) * a).toInt()
        val base = if (night) 0x1B else 0xFF
        return Color.rgb(mix(Color.red(c), base), mix(Color.green(c), base), mix(Color.blue(c), base))
    }
}
