package tz.lc200.carcomputer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        /** The open dashboard, so the charger watcher can tell it when the car turns off or on. */
        @Volatile var current: MainActivity? = null
        private const val REQ_PERMS = 1
        private const val REQ_PLACES = 12
        private const val REQ_MODEL = 13
        private const val UPDATE_CHECK_MS = 6 * 3600_000L
        private val TABS = listOf("Engine", "Fuel", "Trip", "Car")
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    // Screen parts
    private lateinit var root: FrameLayout
    private lateinit var leftCol: LinearLayout
    private lateinit var rightCol: LinearLayout
    private lateinit var centre: FrameLayout
    private lateinit var gauge: GaugeView
    private lateinit var tileFuelLevel: TileView
    private lateinit var tileRange: TileView
    private val tiles = ArrayList<TileView>()
    private val tabViews = ArrayList<TextView>()
    private var tab = 0
    private lateinit var alertView: AlertBannerView
    private lateinit var btnMenu: RoundButton
    private lateinit var tvGear: TextView
    private lateinit var tvRange: TextView
    private lateinit var tvHeading: TextView
    private lateinit var angles: AngleOverlay
    private lateinit var tvHeight: TextView
    private lateinit var tvCredit: TextView
    private lateinit var tvLevelHint: TextView
    private var cutLeft = 0
    private var cutRight = 0

    // 3D car
    private var scene: CarScene? = null
    private lateinit var surface: SurfaceView

    // Voice
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // Data
    private lateinit var places: PlaceStore
    private lateinit var fuel: FuelTracker
    private lateinit var alerts: AlertEngine
    private lateinit var tripStats: TripStats
    private lateinit var history: TripHistory
    private lateinit var drive: DriveEstimator
    private lateinit var attitude: Attitude
    private var trip: TripLog? = null
    private lateinit var updater: Updater
    private var lastUpdateCheck = 0L

    // Car and position
    private var obd: ObdSession? = null
    @Volatile private var obdData = ObdData()
    private var lastLoc: Location? = null
    private var heading: Double? = null
    private var gpsSpeedKmh = 0.0
    private var gpsStarted = false
    private var lastGpsFix = 0L
    private var autoConnectTried = false
    private var sensorManager: SensorManager? = null

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun customModel() = File(filesDir, "custom_car.glb")

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        current = this
        prefs = getSharedPreferences("lc200", Context.MODE_PRIVATE)
        Pal.setNight(isNightNow())
        buildScreen()
        goFullScreen()

        places = PlaceStore(File(filesDir, "places.csv"))
        fuel = FuelTracker(prefs)
        alerts = AlertEngine { text, level -> say(text, level) }
        history = TripHistory(File(filesDir, "trips.jsonl"))
        tripStats = TripStats(prefs, history)
        drive = DriveEstimator(prefs)
        @Suppress("DEPRECATION")
        attitude = Attitude(prefs) { windowManager.defaultDisplay.rotation }
        trip = try { TripLog(File(getExternalFilesDir(null) ?: filesDir, "trips")) } catch (_: Exception) { null }
        updater = Updater(this)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                ttsReady = true
            }
        }

        startScene()

        val filter = IntentFilter(Updater.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(installReceiver, filter)

        askPermissions()
        ui.post(tick)
        if (CarPowerService.enabled(this)) CarPowerService.start(this)
        ui.postDelayed({ checkStartWithCarSetup() }, 4000)
    }

    // ---------- Screen ----------

    private fun text(sizeSp: Float, bold: Boolean = false): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = if (bold) Pal.condensedBold else Pal.condensed
        setTextColor(Pal.TEXT)
    }

    private fun chip(t: TextView) {
        t.background = GradientDrawable().apply {
            setColor(Pal.PANEL)
            cornerRadius = dp(14f).toFloat()
        }
        t.setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
    }

    /** Landscape: speed and fuel on the left, the 3D car in the middle, readings on the right. */
    private fun buildScreen() {
        root = FrameLayout(this)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(row, FrameLayout.LayoutParams(-1, -1))

        // Left: speed gauge, fuel level and range
        leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        gauge = GaugeView(this)
        leftCol.addView(gauge, LinearLayout.LayoutParams(-1, 0, 1f))
        val fuelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tileFuelLevel = TileView(this).apply { label = "Fuel left" }
        tileRange = TileView(this).apply { label = "Range" }
        fuelRow.addView(tileFuelLevel, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(6f) })
        fuelRow.addView(tileRange, LinearLayout.LayoutParams(0, -1, 1f))
        leftCol.addView(fuelRow, LinearLayout.LayoutParams(-1, dp(62f)))
        row.addView(leftCol, LinearLayout.LayoutParams(0, -1, 0.27f))

        // Middle: the 3D car with its angle, gear and heading
        centre = FrameLayout(this)
        surface = SurfaceView(this)
        centre.addView(surface, FrameLayout.LayoutParams(-1, -1))
        tvGear = text(20f, true).also { chip(it) }
        tvRange = text(14f).also { chip(it) }
        val topLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(tvGear)
            addView(tvRange, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6f); gravity = Gravity.CENTER_VERTICAL })
        }
        centre.addView(topLeft, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f), dp(10f), 0, 0) })
        tvHeading = text(14f).also { chip(it) }
        centre.addView(tvHeading, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(12f), dp(8f), 0) })
        angles = AngleOverlay(this)
        centre.addView(angles, FrameLayout.LayoutParams(-1, -1))
        tvHeight = text(14f, true).also { chip(it) }
        tvHeight.setOnClickListener { cycleHeight() }
        centre.addView(tvHeight, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(20f) })
        tvCredit = text(9f)
        centre.addView(tvCredit, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(4f) })
        tvLevelHint = text(12f).also { chip(it) }
        tvLevelHint.text = "Parked on flat ground? Menu, Set level"
        centre.addView(tvLevelHint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(58f) })
        row.addView(centre, LinearLayout.LayoutParams(0, -1, 0.39f))

        // Right: tabs and eight reading tiles
        rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        TABS.forEachIndexed { i, name ->
            val t = text(14f, true)
            t.text = name
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(8f), 0, dp(8f))
            t.setOnClickListener {
                tab = i
                prefs.edit().putInt("tab", i).apply()
                tabHoldUntil = System.currentTimeMillis() + 30_000 // you picked a page: stay on it for 30 s
                styleTabs()
                onTick()
            }
            tabViews.add(t)
            tabRow.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        }
        btnMenu = RoundButton(this).apply { icon = RoundButton.Icon.MENU }
        tabRow.addView(btnMenu, LinearLayout.LayoutParams(dp(44f), dp(44f)).apply { marginStart = dp(4f) })
        rightCol.addView(tabRow, LinearLayout.LayoutParams(-1, -2))
        for (r in 0 until 4) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val t = TileView(this)
                tiles.add(t)
                line.addView(t, LinearLayout.LayoutParams(0, -1, 1f).apply { if (c == 0) marginEnd = dp(6f) })
            }
            rightCol.addView(line, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6f) })
        }
        row.addView(rightCol, LinearLayout.LayoutParams(0, -1, 0.34f))

        alertView = AlertBannerView(this)
        root.addView(alertView, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        setContentView(root)
        tab = prefs.getInt("tab", 0).coerceIn(0, TABS.size - 1)
        btnMenu.setOnClickListener { menuDialog() }
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= 28) {
                val c = insets.displayCutout
                cutLeft = c?.safeInsetLeft ?: 0
                cutRight = c?.safeInsetRight ?: 0
            }
            positionChrome()
            insets
        }
        root.post { positionChrome() }
        applyTheme()
    }

    private fun positionChrome() {
        leftCol.setPadding(dp(10f) + cutLeft, dp(4f), dp(6f), dp(10f))
        rightCol.setPadding(dp(6f), dp(2f), dp(10f) + cutRight, dp(10f))
        val w = if (root.width > 0) root.width else resources.displayMetrics.widthPixels
        alertView.layoutParams = (alertView.layoutParams as FrameLayout.LayoutParams).apply {
            setMargins((w * 0.24).toInt(), dp(56f), (w * 0.30).toInt(), 0)
        }
        root.requestLayout()
    }

    private fun styleTabs() {
        tabViews.forEachIndexed { i, t ->
            t.setTextColor(if (i == tab) Pal.ACCENT else Pal.MUTED)
            t.background = if (i == tab) GradientDrawable().apply {
                setColor(Pal.TILE)
                cornerRadius = dp(10f).toFloat()
            } else null
        }
    }

    /** "auto" follows sunset and sunrise; "light" and "dark" stay fixed. Set in the menu. */
    private fun isNightNow(): Boolean {
        when (prefs.getString("theme", "auto")) {
            "light" -> return false
            "dark" -> return true
        }
        // Tanzania is near the equator: sunrise about 6:30, sunset about 18:45 all year.
        val c = Calendar.getInstance()
        val minutes = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        return minutes < 6 * 60 + 30 || minutes >= 18 * 60 + 45
    }

    private fun applyTheme() {
        root.setBackgroundColor(Pal.BG)
        leftCol.background = GradientDrawable().apply {
            setColor(Pal.PANEL)
            val r = dp(26f).toFloat()
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        for (t in listOf(tvGear, tvRange, tvHeading, tvHeight, tvLevelHint)) {
            chip(t)
            t.setTextColor(Pal.STRONG)
        }
        tvLevelHint.setTextColor(Pal.CAUTION)
        tvCredit.setTextColor(Pal.MUTED)
        styleTabs()
        (listOf<View>(gauge, tileFuelLevel, tileRange, alertView, btnMenu) + tiles).forEach { it.invalidate() }
        scene?.setBackground(Color.red(Pal.BG) / 255f, Color.green(Pal.BG) / 255f, Color.blue(Pal.BG) / 255f)
    }

    // ---------- 3D car ----------

    private fun startScene() {
        try {
            val s = CarScene(this, surface)
            scene = s
            loadCarModel()
            applyTheme()
        } catch (e: Throwable) {
            tvCredit.text = "3D view unavailable: ${e.message?.take(60)}"
        }
    }

    private fun loadCarModel() {
        val s = scene ?: return
        s.yawFix = prefs.getFloat("modelYaw", 0f)
        s.standUp = prefs.getBoolean("modelStandUp", false)
        val custom = customModel().takeIf { it.exists() }
        val credit = try {
            s.load(custom)
        } catch (e: Throwable) {
            flash("Couldn't load that car model, ${e.message?.take(60)}")
            customModel().delete()
            s.load(null)
        }
        tvCredit.text = if (custom != null) prefs.getString("modelCredit", "") ?: "" else credit
        s.onFrame = {
            angles.geom = s.angleGeom()
            angles.pitch = attitude.pitch
            angles.roll = attitude.roll
            angles.gForward = attitude.gForward
            angles.gSide = attitude.gSide
            s.gForward = attitude.gForward.toFloat()
            s.gSide = attitude.gSide.toFloat()
            angles.invalidate()
        }
        showHeight()
        val colour = CarScene.COLOURS[prefs.getString("bodyColour", "Black")] ?: CarScene.COLOURS.values.first()
        s.setBodyColour(colour)
    }

    // ---------- Start and stop with the car ----------

    private var closeDialog: AlertDialog? = null
    private val closeNow = Runnable { closeForCarOff() }

    /** Charging stopped: the car is off. Close after a minute unless you tap Keep open. */
    fun onCarOff() = ui.post {
        if (closeDialog?.isShowing == true) return@post
        closeDialog = AlertDialog.Builder(this)
            .setTitle("Car switched off")
            .setMessage("Closing in 60 seconds.")
            .setPositiveButton("Close now") { _, _ -> closeForCarOff() }
            .setNegativeButton("Keep open") { _, _ -> ui.removeCallbacks(closeNow) }
            .setCancelable(false)
            .show()
        ui.postDelayed(closeNow, 60_000)
    }

    /** Charging started again (car back on) before we closed. */
    fun onCarOn() = ui.post {
        ui.removeCallbacks(closeNow)
        closeDialog?.dismiss()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (obd == null) { autoConnectTried = false; autoConnect() }
    }

    private fun closeForCarOff() {
        ui.removeCallbacks(closeNow)
        closeDialog?.dismiss()
        obd?.stop()
        obd = null
        fuel.save()
        tripStats.finish()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        finishAndRemoveTask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("carOn", false)) onCarOn()
    }

    /** One-time setup so Android lets the app open itself and keep watching the charger. */
    private fun checkStartWithCarSetup(force: Boolean = false) {
        if (!CarPowerService.enabled(this)) return
        if (!force && prefs.getBoolean("askedStartWithCar", false)) return
        val needOverlay = !android.provider.Settings.canDrawOverlays(this)
        val pm = getSystemService(android.os.PowerManager::class.java)
        val needBattery = pm != null && !pm.isIgnoringBatteryOptimizations(packageName)
        if (!needOverlay && !needBattery) return
        prefs.edit().putBoolean("askedStartWithCar", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Start with the car")
            .setMessage(
                "So the app can open by itself when you start the car, Android needs two settings:\n\n" +
                    (if (needOverlay) "1. Appear on top: switch it on for LC200 Car Computer.\n" else "") +
                    (if (needBattery) "2. Battery: allow it to run in the background.\n" else "") +
                    "\nKeep the phone switched on (asleep is fine) and plugged into the car's USB."
            )
            .setPositiveButton("Set up") { _, _ ->
                if (needBattery) try {
                    @SuppressLint("BatteryLife")
                    val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName"))
                    startActivity(i)
                } catch (_: Exception) {}
                if (needOverlay) try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
                } catch (_: Exception) {}
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        goFullScreen()
        scene?.resume()
        if (!gpsStarted && granted(Manifest.permission.ACCESS_FINE_LOCATION)) startGps()
        if (obd == null && hasBtPerms()) autoConnect()
    }

    override fun onPause() {
        scene?.pause()
        tripStats.save()
        super.onPause()
    }

    override fun onDestroy() {
        if (current === this) current = null
        ui.removeCallbacksAndMessages(null)
        try { unregisterReceiver(installReceiver) } catch (_: Exception) {}
        obd?.stop()
        sensorManager?.let { attitude.unregister(it) }
        if (gpsStarted) getSystemService(LocationManager::class.java)?.removeUpdates(gpsListener)
        trip?.close()
        fuel.save()
        tripStats.save()
        tts?.shutdown()
        scene?.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun goFullScreen() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goFullScreen()
    }

    // ---------- Permissions ----------

    private fun neededPerms(): Array<String> {
        val list = arrayListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        return list.toTypedArray()
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun hasBtPerms() = Build.VERSION.SDK_INT < 31 ||
        (granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN))

    private fun askPermissions() {
        val missing = neededPerms().filter { !granted(it) }
        if (missing.isEmpty()) onPermsReady() else requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) onPermsReady()
    }

    private fun onPermsReady() {
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) startGps()
        startSensors()
        if (hasBtPerms()) autoConnect()
    }

    private fun startSensors() {
        if (sensorManager != null) return
        val sm = getSystemService(SensorManager::class.java) ?: return
        attitude.register(sm)
        sensorManager = sm
    }

    // ---------- Once-a-second update ----------

    private val tick = object : Runnable {
        override fun run() {
            try { onTick() } catch (_: Exception) {}
            ui.postDelayed(this, 1000)
        }
    }

    private var lastThemeCheck = 0L
    private var tabHoldUntil = 0L
    private var lastTabTurn = 0L

    // ---------- Suspension height (AHC) ----------

    private val heights = listOf("Lo" to -0.05f, "N" to 0f, "Hi" to 0.06f)

    /** Until the car's own height data is decoded, tap the chip to match the AHC switch. */
    private fun cycleHeight() {
        val i = (heights.indexOfFirst { it.first == prefs.getString("ahc", "N") } + 1) % heights.size
        prefs.edit().putString("ahc", heights[i].first).apply()
        showHeight()
    }

    private fun showHeight() {
        val s = scene
        val h = heights.firstOrNull { it.first == prefs.getString("ahc", "N") } ?: heights[1]
        s?.bodyLiftM = h.second
        tvHeight.visibility = if (s?.canLift == true) View.VISIBLE else View.GONE
        tvHeight.text = "Height  ${h.first}"
        tvHeight.setTextColor(if (h.first == "N") Pal.STRONG else Pal.CAUTION)
    }
    private var lastTickT = 0L

    private data class Reading(val label: String, val value: String, val unit: String, val state: Int, val bar: Float? = null)

    private fun f0(v: Double?) = v?.roundToInt()?.toString() ?: "--"
    private fun f1(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it) } ?: "--"

    private fun tempState(v: Double?, warn: Double, bad: Double) = when {
        v == null -> Pal.MUTED; v >= bad -> Pal.URGENT; v >= warn -> Pal.CAUTION; else -> Pal.OK
    }

    private fun duration(s: Double): String {
        val m = (s / 60).toInt()
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    private fun lph(d: ObdData): Double? = d.fuelRate ?: d.maf?.let { FuelTracker.mafToLph(it) }

    private fun onTick() {
        val now = System.currentTimeMillis()
        val dt = if (lastTickT == 0L) 1.0 else ((now - lastTickT) / 1000.0).coerceIn(0.2, 3.0)
        lastTickT = now
        if (now - lastThemeCheck > 60_000) {
            lastThemeCheck = now
            val night = isNightNow()
            if (night != Pal.night) {
                Pal.setNight(night)
                applyTheme()
            }
        }
        if (now - lastUpdateCheck > UPDATE_CHECK_MS) {
            lastUpdateCheck = now
            updater.check { v ->
                btnMenu.badge = true
                say("App update ready. Open the menu to install version $v", 0)
            }
        }

        val d = obdData
        val speedKmh = d.speed?.toDouble() ?: gpsSpeedKmh
        val gpsOk = now - lastGpsFix < 5_000
        attitude.speedMps = speedKmh / 3.6
        val obdText = when {
            d.connected -> "iCar connected"
            d.status.contains("connecting") -> "iCar connecting"
            else -> "iCar not connected"
        }
        gauge.update(speedKmh.toFloat(), d.rpm, obdText + if (gpsOk) "   GPS locked" else "   GPS searching", d.connected)

        // Fuel
        val rate = lph(d)
        if (d.connected) fuel.update(rate, speedKmh, dt)
        val level = d.fuelLevel
        val litres = fuel.litresLeft(level)
        tileFuelLevel.set(
            if (level != null) "${level.roundToInt()}%" else f0(litres),
            if (level != null) "${litres.roundToInt()} L" else "L",
            when { litres < 12 -> Pal.URGENT; litres < 25 -> Pal.CAUTION; else -> Pal.OK },
            (litres / fuel.tankL).toFloat(),
        )
        val range = fuel.rangeKm(level)
        tileRange.set(range.roundToInt().toString(), "km", when { range < 60 -> Pal.URGENT; range < 150 -> Pal.CAUTION; else -> Pal.OK })

        // Gear and 4WD range
        drive.update(d.rpm, d.speed, d.throttle)
        val gearText = drive.gearText(d.rpm, d.speed)
        tvGear.text = gearText
        tvRange.text = drive.rangeText()
        tvRange.setTextColor(if (drive.lowRange) Pal.CAUTION else Pal.STRONG)

        // Car angle
        val p = attitude.pitch
        val r = attitude.roll
        scene?.let {
            it.pitch = p.toFloat()
            it.roll = r.toFloat()
            it.speedKmh = speedKmh.toFloat()
            it.heading = heading?.toFloat()
            it.maxPitch = tripStats.maxPitch.toFloat()
            it.maxRoll = tripStats.maxRoll.toFloat()
        }
        val tiltBad = abs(r) >= 30 || abs(p) >= 35
        val tiltWarn = abs(r) >= 20 || abs(p) >= 25
        val tiltColour = if (tiltBad) Pal.URGENT else if (tiltWarn) Pal.CAUTION else Pal.STRONG
        if (tiltBad && speedKmh < 40) alerts.fire("tilt", "Steep angle. Take it slowly", 60_000, true)
        else if (tiltColour == Pal.CAUTION && speedKmh < 40) alerts.fire("tiltw", "Car leaning ${maxOf(abs(r), abs(p)).roundToInt()} degrees", 120_000)
        tvLevelHint.visibility = if (attitude.calibrated) View.GONE else View.VISIBLE

        val loc = lastLoc
        val h = heading
        tvHeading.text = listOfNotNull(
            h?.let { "${it.roundToInt()}°" },
            loc?.takeIf { it.hasAltitude() }?.let { "${it.altitude.roundToInt()} m" },
        ).joinToString("  ·  ").ifEmpty { "No GPS" }

        // Trip
        if (d.connected || gpsOk) tripStats.update(dt, speedKmh, d.rpm, rate, d.coolant, d.atfPan, p, r)

        // Pages turn by themselves every 6 seconds, unless you picked one in the last 30 seconds
        if (now > tabHoldUntil && now - lastTabTurn > 6000) {
            if (lastTabTurn > 0) { tab = (tab + 1) % TABS.size; styleTabs() }
            lastTabTurn = now
        }
        // Tiles for the open tab
        val list = when (tab) {
            0 -> engineReadings(d)
            1 -> fuelReadings(d, rate, speedKmh)
            2 -> tripReadings()
            else -> carReadings(loc)
        }
        list.take(tiles.size).forEachIndexed { i, rd ->
            tiles[i].label = rd.label
            tiles[i].set(rd.value, rd.unit, rd.state, rd.bar)
            tiles[i].invalidate()
        }
        for (i in list.size until tiles.size) { tiles[i].label = ""; tiles[i].set("", "", Pal.MUTED) }

        alerts.checkEngine(d)
        trip?.write(lastLoc, gpsSpeedKmh, d, rate, p, r, gearText)
    }

    private fun na(d: ObdData, pid: String) = if (d.connected && !d.has(pid)) "not given" else ""

    private fun engineReadings(d: ObdData): List<Reading> {
        val running = (d.rpm ?: 0) > 500
        val v = d.volts
        val bat = when {
            v == null -> Pal.MUTED
            running && v in 13.2..15.0 -> Pal.OK
            !running && v >= 12.2 -> Pal.OK
            v < 11.9 || v > 15.2 -> Pal.URGENT
            else -> Pal.CAUTION
        }
        val atfUnit = if (d.atfAvailable == false) "not given" else "°C"
        return listOf(
            Reading("Coolant", f0(d.coolant?.toDouble()), "°C", tempState(d.coolant?.toDouble(), 98.0, 105.0), d.coolant?.let { (it - 60) / 55f }),
            Reading("Gearbox oil", f0(d.atfPan), atfUnit, tempState(d.atfPan, 110.0, 125.0), d.atfPan?.let { ((it - 40) / 90).toFloat() }),
            Reading("Torque converter", f0(d.atfConverter), atfUnit, tempState(d.atfConverter, 115.0, 130.0)),
            Reading("Intake air", f0(d.iat?.toDouble()), "°C".takeIf { d.iat != null } ?: na(d, "0F").ifEmpty { "°C" }, tempState(d.iat?.toDouble(), 55.0, 70.0)),
            Reading(if (running) "Battery (charging)" else "Battery", f1(v), "V", bat),
            Reading("Engine load", f0(d.load?.toDouble()), "%", if (d.load == null) Pal.MUTED else Pal.OK, d.load?.let { it / 100f }),
            Reading("Throttle", f0(d.throttle?.toDouble()), "%", if (d.throttle == null) Pal.MUTED else Pal.OK, d.throttle?.let { it / 100f }),
            if (d.oilTemp != null) Reading("Engine oil", f0(d.oilTemp.toDouble()), "°C", tempState(d.oilTemp.toDouble(), 120.0, 135.0))
            else Reading("Ignition timing", f1(d.timing), "°", if (d.timing == null) Pal.MUTED else Pal.OK),
        )
    }

    private fun fuelReadings(d: ObdData, rate: Double?, speedKmh: Double): List<Reading> {
        val trim = d.totalTrim()
        val tl100 = tripStats.l100
        return listOf(
            Reading("Using now", fuel.nowText(rate, speedKmh).substringBefore(' '), fuel.nowText(rate, speedKmh).substringAfter(' ', ""), if (rate == null) Pal.MUTED else Pal.OK),
            Reading("This trip", f1(tl100), "L/100km", if (tl100 == null) Pal.MUTED else Pal.OK),
            Reading("Since fill-up", f1(fuel.avgL100()), "L/100km", Pal.OK),
            Reading("Used this trip", f1(tripStats.fuelL), "L", Pal.OK),
            Reading("Km since fill-up", f0(fuel.kmSinceFill), "km", Pal.OK),
            Reading("Fuel gauge", d.fuelLevel?.let { "${it.roundToInt()}%" } ?: "--", if (d.fuelLevel == null && d.connected && !d.has("2F")) "not given" else "", if (d.fuelLevel == null) Pal.MUTED else Pal.OK, d.fuelLevel?.let { (it / 100).toFloat() }),
            Reading("Fuel trim", trim?.let { String.format(Locale.US, "%+.0f", it) } ?: "--", "%", if (trim == null) Pal.MUTED else if (abs(trim) > 15) Pal.CAUTION else Pal.OK),
            Reading("Airflow", f1(d.maf), "g/s", if (d.maf == null) Pal.MUTED else Pal.OK),
        )
    }

    private fun tripReadings(): List<Reading> {
        val t = tripStats
        return listOf(
            Reading("Distance", f1(t.km), "km", Pal.OK),
            Reading("Driving time", duration(t.driveS), "", Pal.OK),
            Reading("Average speed", f0(t.avgSpeed), "km/h", Pal.OK),
            Reading("Top speed", t.maxSpeed.toString(), "km/h", if (t.maxSpeed > 120) Pal.CAUTION else Pal.OK),
            Reading("Idling", duration(t.idleS), "", if (t.idleS > 900) Pal.CAUTION else Pal.OK),
            Reading("Highest coolant", if (t.maxCoolant > 0) t.maxCoolant.toString() else "--", "°C", tempState(t.maxCoolant.toDouble().takeIf { it > 0 }, 98.0, 105.0)),
            Reading("Hottest gearbox", if (t.maxAtf > 0) t.maxAtf.roundToInt().toString() else "--", "°C", tempState(t.maxAtf.takeIf { it > 0 }, 110.0, 125.0)),
            Reading("Highest RPM", if (t.maxRpm > 0) String.format(Locale.US, "%,d", t.maxRpm) else "--", "rpm", if (t.maxRpm > 5000) Pal.CAUTION else Pal.OK),
        )
    }

    private fun carReadings(loc: Location?): List<Reading> {
        val a = attitude
        fun deg(v: Double) = "${abs(v).roundToInt()}°"
        return listOf(
            Reading(if (a.pitch >= 0) "Nose up" else "Nose down", deg(a.pitch), "", tempState(abs(a.pitch), 25.0, 35.0)),
            Reading(if (a.roll >= 0) "Lean (left down)" else "Lean (right down)", deg(a.roll), "", tempState(abs(a.roll), 20.0, 30.0)),
            Reading("Steepest this trip", deg(tripStats.maxPitch), "", Pal.OK),
            Reading("Most lean this trip", deg(tripStats.maxRoll), "", Pal.OK),
            Reading(if (a.gForward >= 0) "Speeding up" else "Braking", String.format(Locale.US, "%.2f", abs(a.gForward)), "g", if (abs(a.gForward) > 0.5) Pal.CAUTION else Pal.OK),
            Reading(if (a.gSide >= 0) "Cornering right" else "Cornering left", String.format(Locale.US, "%.2f", abs(a.gSide)), "g", if (abs(a.gSide) > 0.4) Pal.CAUTION else Pal.OK),
            Reading("Altitude", loc?.takeIf { it.hasAltitude() }?.altitude?.roundToInt()?.toString() ?: "--", "m", if (loc == null) Pal.MUTED else Pal.OK),
            Reading("Outside air", obdData.ambient?.toString() ?: "--", if (obdData.ambient == null && obdData.connected && !obdData.has("46")) "not given" else "°C", if (obdData.ambient == null) Pal.MUTED else Pal.OK),
        )
    }

    // ---------- Alerts ----------

    private fun splitAlert(text: String): Pair<String, String> {
        val i = listOf(". ", ", ").map { text.indexOf(it) }.filter { it > 0 }.minOrNull()
        return if (i == null) Pair(text, "") else Pair(text.substring(0, i), text.substring(i + 2))
    }

    private fun iconFor(text: String): AlertBannerView.Icon {
        val t = text.lowercase()
        return when {
            t.contains("temperature") || t.contains("hot") -> AlertBannerView.Icon.TEMP
            t.contains("petrol") || t.contains("mosque") -> AlertBannerView.Icon.TOWN
            t.contains("battery") || t.contains("charging") || t.contains("voltage") -> AlertBannerView.Icon.BATTERY
            t.contains("engine") || t.contains("fault") -> AlertBannerView.Icon.ENGINE
            t.contains("angle") || t.contains("leaning") -> AlertBannerView.Icon.ROUGH
            else -> AlertBannerView.Icon.INFO
        }
    }

    private fun flash(text: String) {
        val (title, sub) = splitAlert(text)
        alertView.show(title, sub, Pal.INFO, AlertBannerView.Icon.INFO, 3500)
    }

    /** level: 0 information, 1 caution, 2 urgent. Shown as a road-sign banner and spoken. */
    private fun say(text: String, level: Int) {
        val (title, sub) = splitAlert(text)
        val color = when (level) { 2 -> Pal.URGENT; 1 -> Pal.CAUTION; else -> Pal.INFO }
        alertView.show(title, sub, color, iconFor(text))
        if (ttsReady) {
            tts?.speak(text, if (level == 2) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
        }
    }

    // ---------- GPS (speed backup, heading, altitude, petrol and mosque notices) ----------

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocation(location)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (gpsStarted) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
            gpsStarted = true
        } catch (e: Exception) {
            flash("GPS error: ${e.message}")
        }
    }

    private fun onLocation(loc: Location) {
        lastGpsFix = System.currentTimeMillis()
        lastLoc = loc
        gpsSpeedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
        if (loc.hasBearing() && loc.speed > 3) heading = loc.bearing.toDouble()
        checkAhead(loc, obdData.speed?.toDouble() ?: gpsSpeedKmh)
    }

    private fun distanceWords(d: Double): String = when {
        d < 1000 -> "${((d / 50).roundToInt() * 50).coerceAtLeast(50)} metres"
        d < 10_000 -> String.format(Locale.US, "%.1f kilometres", d / 1000)
        else -> "${(d / 1000).roundToInt()} kilometres"
    }

    private fun notifyOn(key: String) = prefs.getBoolean("n_$key", true)

    private fun checkAhead(loc: Location, speedKmh: Double) {
        val h = heading ?: return
        if (speedKmh < 15) return
        if (notifyOn("fuel")) places.nearestAhead("fuel", loc.latitude, loc.longitude, h, 3000.0, 20.0)?.let { (p, d) ->
            val name = if (p.name.isNotEmpty()) "${p.name}, " else ""
            alerts.fireInfo("f:" + p.key(), "Petrol station ahead, $name${distanceWords(d)}", 3_600_000)
        }
        if (notifyOn("mosque")) places.nearestAhead("mosque", loc.latitude, loc.longitude, h, 1500.0, 25.0)?.let { (p, d) ->
            val name = if (p.name.isNotEmpty()) "${p.name}, " else ""
            alerts.fireInfo("m:" + p.key(), "Mosque ahead, $name${distanceWords(d)}", 3_600_000)
        }
    }

    // ---------- Menu ----------

    private fun menuDialog() {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (updater.available > 0) actions.add(Pair("Install app update (version ${updater.available})") { installUpdate() })
        actions.add(Pair("Connect OBD (iCar Pro)") { pickObdDevice() })
        actions.add(Pair("Filled up: full tank") { fullTankDialog() })
        actions.add(Pair("Engine fault codes") { showCodes() })
        actions.add(Pair("Statistics and past trips") { statsDialog() })
        actions.add(Pair("Set level (car parked on flat ground)") {
            attitude.setLevel()
            flash("Level set. Angles now read from here")
        })
        actions.add(Pair("3D car: model and colour") { modelDialog() })
        actions.add(Pair("Screen colours: " + when (prefs.getString("theme", "auto")) {
            "light" -> "always light"; "dark" -> "always dark"; else -> "automatic (dark after sunset)"
        }) { themeDialog() })
        actions.add(Pair("Notices: petrol stations and mosques") { notificationsDialog() })
        val withCar = CarPowerService.enabled(this)
        actions.add(Pair(if (withCar) "Start with the car: ON (tap to turn off)" else "Start with the car: OFF (tap to turn on)") {
            prefs.edit().putBoolean("startWithCar", !withCar).apply()
            if (!withCar) {
                CarPowerService.start(this)
                checkStartWithCarSetup(force = true)
                flash("The app will open when the car charger switches on")
            } else {
                stopService(Intent(this, CarPowerService::class.java))
                flash("Start with the car is off")
            }
        })
        actions.add(Pair("Setup: places file and Toyota data scan") { setupDialog() })
        if (updater.available == 0) actions.add(Pair("Check for app update") {
            flash("Checking for updates")
            updater.check { v -> btnMenu.badge = true; say("App update ready. Open the menu to install version $v", 0) }
        })
        AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun themeDialog() {
        val keys = arrayOf("auto", "light", "dark")
        val names = arrayOf("Automatic (dark after sunset)", "Always light", "Always dark")
        val cur = keys.indexOf(prefs.getString("theme", "auto")).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Screen colours")
            .setSingleChoiceItems(names, cur) { d, i ->
                prefs.edit().putString("theme", keys[i]).apply()
                Pal.setNight(isNightNow())
                applyTheme()
                d.dismiss()
            }
            .show()
    }

    private fun notificationsDialog() {
        val keys = arrayOf("fuel", "mosque")
        val names = arrayOf("Petrol stations ahead", "Mosques ahead")
        val checked = keys.map { notifyOn(it) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Tell me about")
            .setMultiChoiceItems(names, checked) { _, i, on -> prefs.edit().putBoolean("n_${keys[i]}", on).apply() }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun modelDialog() {
        val s = scene
        if (s == null) { flash("The 3D view isn't working on this phone"); return }
        val items = arrayListOf<Pair<String, () -> Unit>>()
        items.add(Pair("Load a car model file (.glb)…") { pickFile(REQ_MODEL) })
        if (customModel().exists()) items.add(Pair("Go back to the built-in car") {
            customModel().delete()
            prefs.edit().remove("modelYaw").remove("modelStandUp").apply()
            loadCarModel()
        })
        items.add(Pair("Turn the model 90° (if it faces the wrong way)") {
            val y = (prefs.getFloat("modelYaw", 0f) + 90f) % 360f
            prefs.edit().putFloat("modelYaw", y).apply()
            s.yawFix = y
        })
        items.add(Pair("Stand the model up (if it lies on its side)") {
            val v = !prefs.getBoolean("modelStandUp", false)
            prefs.edit().putBoolean("modelStandUp", v).apply()
            s.standUp = v
        })
        if (s.canRecolour) items.add(Pair("Body colour") {
            val names = CarScene.COLOURS.keys.toTypedArray()
            AlertDialog.Builder(this).setTitle("Body colour").setItems(names) { _, i ->
                prefs.edit().putString("bodyColour", names[i]).apply()
                s.setBodyColour(CarScene.COLOURS.getValue(names[i]))
            }.show()
        })
        items.add(Pair("Reset the view") { s.goHome() })
        AlertDialog.Builder(this)
            .setTitle("3D car")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun statsDialog() {
        val all = history.all()
        val totalKm = all.sumOf { it.optDouble("km", 0.0) } + tripStats.km
        val totalL = all.sumOf { it.optDouble("fuelL", 0.0) } + tripStats.fuelL
        val totalS = all.sumOf { it.optDouble("driveS", 0.0) } + tripStats.driveS
        val fmt = SimpleDateFormat("EEE d MMM, HH:mm", Locale.UK)
        val msg = buildString {
            append("ALL TRIPS (${all.size + 1})\n")
            append(String.format(Locale.US, "Distance: %,.0f km\n", totalKm))
            append(String.format(Locale.US, "Fuel used: %,.0f L", totalL))
            if (totalKm > 20 && totalL > 0) append(String.format(Locale.US, "  (%.1f L/100km)", totalL / totalKm * 100))
            append("\nDriving time: ").append(duration(totalS))
            val withAvg = all.filter { it.optDouble("km", 0.0) > 15 && it.optDouble("fuelL", 0.0) > 0 }
            if (withAvg.isNotEmpty()) {
                val best = withAvg.minByOrNull { it.optDouble("fuelL") / it.optDouble("km") }!!
                append(String.format(Locale.US, "\nBest trip: %.1f L/100km", best.optDouble("fuelL") / best.optDouble("km") * 100))
            }
            append("\n\nRECENT TRIPS\n")
            if (all.isEmpty()) append("None finished yet. A trip is saved when the car switches off.\n")
            for (t in all.takeLast(15).reversed()) {
                val km = t.optDouble("km", 0.0)
                val l = t.optDouble("fuelL", 0.0)
                append(fmt.format(Date(t.optLong("start"))))
                append(String.format(Locale.US, "\n   %.1f km, %s", km, duration(t.optDouble("driveS", 0.0))))
                if (km > 2 && l > 0) append(String.format(Locale.US, ", %.1f L/100km", l / km * 100))
                append(", top ${t.optInt("maxSpeed")} km/h")
                if (t.optDouble("maxAtf", 0.0) > 0) append(", gearbox max ${t.optDouble("maxAtf").roundToInt()}°C")
                append("\n")
            }
        }
        val tv = TextView(this).apply {
            text = msg
            setPadding(dp(22f), dp(10f), dp(22f), dp(10f))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        AlertDialog.Builder(this)
            .setTitle("Statistics")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Close", null)
            .setNeutralButton("Start a new trip") { _, _ -> tripStats.finish(); attitude.resetMax(); flash("New trip started") }
            .show()
    }

    // ---------- Updates ----------

    /** Downloads the update with a progress window, then explains the install step before Android's installer opens. */
    private fun installUpdate() {
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val txt = TextView(this).apply { text = "Starting…"; setPadding(0, dp(8f), 0, 0) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(12f), dp(24f), dp(4f))
            addView(bar); addView(txt)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Downloading version ${updater.available}")
            .setView(box)
            .setCancelable(false)
            .create()
        updater.onPercent = { pct ->
            if (pct >= 0) { bar.isIndeterminate = false; bar.progress = pct; txt.text = "$pct%" }
            else { bar.isIndeterminate = true; txt.text = "Downloading…" }
        }
        var shown = false
        updater.install { msg ->
            when {
                msg.startsWith("Downloading") -> { if (!shown) { dlg.show(); shown = true } }
                msg.startsWith("Tap Update") -> {
                    dlg.dismiss()
                    Toast.makeText(this, "Tap Update. If it sits on \"Installing\" for over a minute, Play Protect is checking it: see the notification bar.", Toast.LENGTH_LONG).show()
                }
                else -> { dlg.dismiss(); flash(msg) }
            }
        }
    }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (confirm != null) startActivity(confirm)
                }
                PackageInstaller.STATUS_SUCCESS -> flash("App updated")
                else -> flash("Update not installed: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled"))
            }
        }
    }

    // ---------- OBD ----------

    private fun looksLikeObd(name: String?): Boolean {
        val n = (name ?: return false).lowercase()
        return listOf("obd", "vgate", "icar", "vlink", "v-link", "elm327", "elm 327").any { n.contains(it) }
    }

    /** Connect to the iCar by itself: the saved one, else any paired or nearby adapter with an OBD-like name. */
    @SuppressLint("MissingPermission")
    private fun autoConnect() {
        if (autoConnectTried || obd != null) return
        autoConnectTried = true
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) {
            try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) {}
            autoConnectTried = false
            return
        }
        val addr = prefs.getString("obd", null)
        if (addr != null) {
            try { connectObd(adapter.getRemoteDevice(addr)); return } catch (_: Exception) {}
        }
        adapter.bondedDevices?.firstOrNull { looksLikeObd(it.name) }?.let {
            flash("Connecting to ${it.name}")
            connectObd(it)
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                if (obd == null && looksLikeObd(d.name)) {
                    try { scanner.stopScan(this) } catch (_: Exception) {}
                    flash("Found ${d.name}, connecting")
                    connectObd(d)
                }
            }
        }
        try { scanner.startScan(scan) } catch (_: Exception) { return }
        ui.postDelayed({ try { scanner.stopScan(scan) } catch (_: Exception) {} }, 15_000)
    }

    private fun connectObd(device: BluetoothDevice) {
        prefs.edit().putString("obd", device.address).apply()
        obd?.stop()
        obd = ObdSession(this, device) { data -> obdData = data }.also { it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun pickObdDevice() {
        if (!hasBtPerms()) {
            askPermissions()
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            flash("Turn on Bluetooth first")
            return
        }
        val devices = ArrayList<BluetoothDevice>(adapter.bondedDevices)
        fun label(d: BluetoothDevice) = (d.name ?: "Unknown") + "  (" + d.address + ")"
        val names = ArrayList<String>(devices.map { label(it) })
        val listAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, names)
        val scanner = adapter.bluetoothLeScanner
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device
                if (d.name != null && devices.none { it.address == d.address }) {
                    devices.add(d)
                    names.add(label(d) + "  BLE")
                    listAdapter.notifyDataSetChanged()
                }
            }
        }
        val stopScan = { try { scanner?.stopScan(scan) } catch (_: Exception) {} }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Choose the iCar Pro (searching…)")
            .setAdapter(listAdapter) { _, which ->
                stopScan()
                connectObd(devices[which])
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnDismissListener { stopScan() }
        try { scanner?.startScan(scan) } catch (_: Exception) {}
        ui.postDelayed({ stopScan() }, 10_000)
        dialog.show()
    }

    private fun showCodes() {
        val d = obdData
        if (!d.connected) {
            flash("Connect the OBD adapter first")
            return
        }
        obd?.requestCodes()
        val msg = if (d.codes.isEmpty()) "No fault codes stored." else
            "Stored fault codes:\n\n" + d.codes.joinToString("\n") + "\n\nLook these up before clearing anything."
        AlertDialog.Builder(this).setTitle("Engine fault codes").setMessage(msg).setPositiveButton("OK", null).show()
    }

    // ---------- Fuel ----------

    private fun fullTankDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(fuel.tankL.roundToInt().toString())
        }
        AlertDialog.Builder(this)
            .setTitle("Filled up to full?")
            .setMessage("Tank size in litres (93 for the main tank; add the sub tank if you filled both):")
            .setView(input)
            .setPositiveButton("Yes, full") { _, _ ->
                val t = input.text.toString().toDoubleOrNull() ?: fuel.tankL
                fuel.fullTank(t)
                flash("Fuel counter reset to a full ${t.roundToInt()} L")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Setup ----------

    private fun setupDialog() {
        val items = arrayOf(
            "Load places for notices (places.csv)",
            "Toyota data scan (finds extra readings like AHC height, about 10 minutes)",
            "Loaded: ${places.count("fuel")} petrol stations, ${places.count("mosque")} mosques",
        )
        AlertDialog.Builder(this)
            .setTitle("Setup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickFile(REQ_PLACES)
                    1 -> toyotaScan()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Lists every Toyota data group the car answers, and saves it to a file to send for decoding. */
    private fun toyotaScan() {
        val o = obd
        if (o == null || !obdData.connected) { flash("Connect the iCar first, with the engine running"); return }
        val tv = TextView(this).apply {
            text = "Starting…"
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Toyota data scan")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Close", null)
            .show()
        o.requestToyotaScan { textNow, done ->
            ui.post {
                tv.text = textNow
                if (done) {
                    val dir = getExternalFilesDir(null) ?: filesDir
                    val f = File(dir, "toyota_scan_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.txt")
                    try { f.writeText(textNow) } catch (_: Exception) {}
                    dialog.setTitle("Scan finished: screenshot this")
                }
            }
        }
    }

    private fun pickFile(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, req)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val target = when (requestCode) {
            REQ_PLACES -> File(filesDir, "places.csv")
            REQ_MODEL -> customModel()
            else -> return
        }
        flash("Copying file, please wait…")
        Thread {
            try {
                val tmp = File(target.path + ".tmp")
                val input = contentResolver.openInputStream(uri) ?: throw Exception("can't open file")
                input.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out, 1 shl 16) } }
                if (requestCode == REQ_MODEL) {
                    val magic = tmp.inputStream().use { val b = ByteArray(4); it.read(b); String(b, Charsets.US_ASCII) }
                    if (magic != "glTF") { tmp.delete(); throw Exception("that isn't a .glb file. On Sketchfab choose the glTF / GLB download") }
                }
                if (!tmp.renameTo(target)) throw Exception("can't save file")
                if (requestCode == REQ_PLACES) places.load()
                ui.post {
                    if (requestCode == REQ_MODEL) {
                        prefs.edit().remove("modelYaw").remove("modelStandUp").apply()
                        askCredit()
                        loadCarModel()
                    } else {
                        flash("Loaded ${places.count("fuel")} petrol stations, ${places.count("mosque")} mosques")
                    }
                }
            } catch (e: Exception) {
                ui.post { flash("Loading failed: ${e.message}") }
            }
        }.start()
    }

    /** Free models usually ask to credit their maker: this line shows under the car. */
    private fun askCredit() {
        val input = EditText(this).apply { setText(prefs.getString("modelCredit", "Model by …, CC BY 4.0")) }
        AlertDialog.Builder(this)
            .setTitle("Credit for this model")
            .setMessage("Shown small under the car, as the model's licence asks.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putString("modelCredit", input.text.toString()).apply()
                tvCredit.text = input.text.toString()
            }
            .show()
    }
}
