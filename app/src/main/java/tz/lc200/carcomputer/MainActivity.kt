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
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import java.io.File
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        /** The open dashboard, so the charger watcher can tell it when the car turns off or on. */
        @Volatile var current: MainActivity? = null
        private const val REQ_PERMS = 1
        private const val REQ_MAP = 11
        private const val REQ_PLACES = 12
        private const val UPDATE_CHECK_MS = 6 * 3600_000L
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    // Screen parts
    private lateinit var root: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var gauge: GaugeView
    private lateinit var tileCoolant: TileView
    private lateinit var tileBattery: TileView
    private lateinit var tileFuel: TileView
    private lateinit var tileRange: TileView
    private lateinit var alertView: AlertBannerView
    private lateinit var tvNoMap: TextView
    private lateinit var destCard: LinearLayout
    private lateinit var destName: TextView
    private lateinit var destInfo: TextView
    private lateinit var destClear: TextView
    private lateinit var fabs: LinearLayout
    private lateinit var fabsTop: LinearLayout
    private lateinit var zoomPill: ZoomPillView
    private lateinit var btnMenu: RoundButton
    private lateinit var btnSearch: RoundButton
    private lateinit var btnRecenter: RoundButton
    private lateinit var btnBump: RoundButton
    private var cutLeft = 0
    private var cutRight = 0

    // Map
    private lateinit var mapView: MapView
    private lateinit var navMap: NavMap
    private var lastMarkerCenter: Location? = null

    // Voice
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // Data
    private lateinit var bumps: BumpStore
    private lateinit var places: PlaceStore
    private lateinit var fuel: FuelTracker
    private lateinit var alerts: AlertEngine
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
    @Volatile private var satsUsed = 0
    @Volatile private var satsSeen = 0
    private var gnssCallback: Any? = null
    private var autoConnectTried = false

    // Destination
    private var destLat: Double? = null
    private var destLon: Double? = null
    private var destLabel = ""

    private var sensorManager: SensorManager? = null
    private var compassHeading: Double? = null
    private var compassX = 0.0
    private var compassY = 0.0

    /** Phone compass: which way the car points, from the rotation sensor. Works upright or flat. */
    private val compass = object : android.hardware.SensorEventListener {
        private val r = FloatArray(9)
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            SensorManager.getRotationMatrixFromVector(r, e.values)
            // World axes: x = east, y = north, z = up. Column k of r is device axis k in world coordinates.
            val backZ = -r[8]
            val (vx, vy) = if (kotlin.math.abs(backZ) < 0.75) {
                // Phone standing up on the dash: the back of the phone points forward.
                Pair(-r[2].toDouble(), -r[5].toDouble())
            } else {
                // Phone lying flat: the top of the screen points forward.
                @Suppress("DEPRECATION")
                val rot = windowManager.defaultDisplay.rotation
                when (rot) {
                    android.view.Surface.ROTATION_90 -> Pair(r[0].toDouble(), r[3].toDouble())
                    android.view.Surface.ROTATION_270 -> Pair(-r[0].toDouble(), -r[3].toDouble())
                    android.view.Surface.ROTATION_180 -> Pair(-r[1].toDouble(), -r[4].toDouble())
                    else -> Pair(r[1].toDouble(), r[4].toDouble())
                }
            }
            val len = kotlin.math.sqrt(vx * vx + vy * vy)
            if (len < 0.2) return
            // Smooth it so the arrow doesn't jitter
            compassX = compassX * 0.85 + vx / len * 0.15
            compassY = compassY * 0.85 + vy / len * 0.15
            val h = (Math.toDegrees(kotlin.math.atan2(compassX, compassY)) + 360) % 360
            compassHeading = h
            if (!movingWithGps()) navMap.turnTo(h)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    /** True when GPS gives a fresh direction of travel (moving faster than ~10 km/h). */
    private fun movingWithGps(): Boolean =
        System.currentTimeMillis() - lastGpsFix < 3000 && gpsSpeedKmh > 10
    private val detector = BumpDetector { severity -> ui.post { onBumpHit(severity) } }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun mapFile() = File(filesDir, "tanzania.pmtiles")

    /** True if [f] starts like a PMTiles map (the 3D map), not the old tanzania.map. */
    private fun isPmtiles(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(7); it.read(b) == 7 && String(b, Charsets.US_ASCII) == "PMTiles" }
    } catch (_: Exception) { false }

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        // Keep the map engine's warnings and errors so Map check can show them.
        org.maplibre.android.log.Logger.setLoggerDefinition(MapLog)
        org.maplibre.android.log.Logger.setVerbosity(org.maplibre.android.log.Logger.WARN)
        if (Build.VERSION.SDK_INT >= 28) {
            // Draw into the camera-hole strip too, so the edge of the screen isn't left empty.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // When the car turns on, light up the screen and show over the lock screen.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        current = this
        setContentView(R.layout.activity_main)
        goFullScreen()
        prefs = getSharedPreferences("lc200", Context.MODE_PRIVATE)
        Pal.setNight(isNightNow())

        root = findViewById(R.id.root)
        panel = findViewById(R.id.panel)
        gauge = findViewById(R.id.gauge)
        tileCoolant = findViewById<TileView>(R.id.tileCoolant).apply { label = "Coolant" }
        tileBattery = findViewById<TileView>(R.id.tileBattery).apply { label = "Battery" }
        tileFuel = findViewById<TileView>(R.id.tileFuel).apply { label = "Fuel now" }
        tileRange = findViewById<TileView>(R.id.tileRange).apply { label = "Range" }
        alertView = findViewById(R.id.alert)
        tvNoMap = findViewById(R.id.noMap)
        destCard = findViewById(R.id.destCard)
        destName = findViewById(R.id.destName)
        destInfo = findViewById(R.id.destInfo)
        destClear = findViewById(R.id.destClear)
        fabs = findViewById(R.id.fabs)
        fabsTop = findViewById(R.id.fabsTop)
        zoomPill = findViewById(R.id.zoomPill)
        btnMenu = findViewById<RoundButton>(R.id.btnMenu).apply { icon = RoundButton.Icon.MENU }
        btnSearch = findViewById<RoundButton>(R.id.btnSearch).apply { icon = RoundButton.Icon.SEARCH }
        btnRecenter = findViewById<RoundButton>(R.id.btnRecenter).apply { icon = RoundButton.Icon.RECENTER }
        btnBump = findViewById<RoundButton>(R.id.btnBump).apply { icon = RoundButton.Icon.BUMP; primary = true }

        // Map
        mapView = MapView(this)
        mapView.onCreate(savedInstanceState)
        findViewById<FrameLayout>(R.id.mapContainer).addView(
            mapView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        navMap = NavMap(mapView)
        navMap.northUp = prefs.getBoolean("northUp", false)
        navMap.onFollowChanged = { following -> btnRecenter.visibility = if (following) View.GONE else View.VISIBLE }
        navMap.onError = { msg -> flash("Map problem, ${msg.take(80)}") }
        val goodMap = mapFile().exists() && isPmtiles(mapFile())
        navMap.start(mapFile().takeIf { goodMap }, Pal.night)
        if (mapFile().exists() && !goodMap) tvNoMap.text = "The loaded map is the old kind.\nOpen the menu, Setup, and load tanzania.pmtiles"
        tvNoMap.visibility = if (goodMap) View.GONE else View.VISIBLE

        bumps = BumpStore(File(filesDir, "bumps.csv"))
        places = PlaceStore(File(filesDir, "places.csv"))
        fuel = FuelTracker(prefs)
        alerts = AlertEngine { text, level -> say(text, level) }
        trip = try { TripLog(File(getExternalFilesDir(null) ?: filesDir, "trips")) } catch (_: Exception) { null }
        updater = Updater(this)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                ttsReady = true
            }
        }

        btnMenu.setOnClickListener { menuDialog() }
        btnSearch.setOnClickListener { searchDialog() }
        zoomPill.onZoom = { d -> navMap.zoomBy(d) }
        btnRecenter.setOnClickListener { navMap.recenter() }
        btnBump.setOnClickListener { markBumpManually() }
        destCard.setOnClickListener { navMap.overview() }
        destClear.setOnClickListener { setDestination(null, null, "") }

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

        // Restore a saved destination
        val dLat = prefs.getFloat("destLat", Float.NaN)
        val dLon = prefs.getFloat("destLon", Float.NaN)
        if (!dLat.isNaN() && !dLon.isNaN()) setDestination(dLat.toDouble(), dLon.toDouble(), prefs.getString("destName", "") ?: "", false)

        val filter = IntentFilter(Updater.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(installReceiver, filter)

        askPermissions()
        ui.post(tick)
        if (CarPowerService.enabled(this)) CarPowerService.start(this)
        ui.postDelayed({ checkStartWithCarSetup() }, 4000)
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
        val needOverlay = Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)
        val pm = getSystemService(android.os.PowerManager::class.java)
        val needBattery = Build.VERSION.SDK_INT >= 23 && pm != null && !pm.isIgnoringBatteryOptimizations(packageName)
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

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() {
        super.onResume()
        mapView.onResume()
        goFullScreen()
        if (!gpsStarted && granted(Manifest.permission.ACCESS_FINE_LOCATION)) startGps()
        if (obd == null && hasBtPerms()) autoConnect()
    }
    override fun onPause() { mapView.onPause(); super.onPause() }
    override fun onStop() { mapView.onStop(); super.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView.onLowMemory() }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); mapView.onSaveInstanceState(outState) }

    override fun onDestroy() {
        if (current === this) current = null
        ui.removeCallbacksAndMessages(null)
        try { unregisterReceiver(installReceiver) } catch (_: Exception) {}
        obd?.stop()
        sensorManager?.unregisterListener(detector)
        sensorManager?.unregisterListener(compass)
        if (gpsStarted) getSystemService(LocationManager::class.java)?.let { lm ->
            lm.removeUpdates(gpsListener)
            lm.removeUpdates(roughListener)
            if (Build.VERSION.SDK_INT >= 24) (gnssCallback as? android.location.GnssStatus.Callback)?.let { lm.unregisterGnssStatusCallback(it) }
        }
        trip?.close()
        fuel.save()
        tts?.shutdown()
        mapView.onDestroy()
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

    // ---------- Layout and theme ----------

    /** Size the side panel (about a third of the screen) and keep everything clear of the camera hole. */
    private fun positionChrome() {
        val w = if (root.width > 0) root.width else resources.displayMetrics.widthPixels
        val panelW = (w * 0.36).toInt()
        panel.layoutParams = (panel.layoutParams as FrameLayout.LayoutParams).apply { width = panelW + cutLeft }
        panel.setPadding(dp(14f) + cutLeft, dp(4f), dp(12f), dp(10f))

        val left = panelW + cutLeft + dp(14f)
        val rightGap = dp(82f) + cutRight
        alertView.layoutParams = (alertView.layoutParams as FrameLayout.LayoutParams).apply {
            setMargins(left, dp(12f), rightGap, 0)
        }
        destCard.layoutParams = (destCard.layoutParams as FrameLayout.LayoutParams).apply {
            setMargins(left, 0, rightGap, dp(14f))
        }
        for (v in listOf<View>(fabs, fabsTop, zoomPill)) {
            v.layoutParams = (v.layoutParams as FrameLayout.LayoutParams).apply { marginEnd = dp(16f) + cutRight }
        }
        tvNoMap.layoutParams = (tvNoMap.layoutParams as FrameLayout.LayoutParams).apply {
            marginStart = panelW + cutLeft
        }
        navMap.leftInset = panelW + cutLeft
        navMap.setAttributionMargins(left, dp(6f), rightGap)
        root.requestLayout()
    }

    private fun isNightNow(): Boolean {
        // Tanzania is near the equator: sunrise about 6:30, sunset about 18:45 all year.
        val c = Calendar.getInstance()
        val minutes = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        return minutes < 6 * 60 + 30 || minutes >= 18 * 60 + 45
    }

    private fun applyTheme() {
        root.setBackgroundColor(Pal.BG)
        val r = dp(30f).toFloat()
        panel.background = GradientDrawable().apply {
            setColor(Pal.PANEL)
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        destCard.background = GradientDrawable().apply {
            setColor(Pal.PANEL)
            cornerRadius = dp(18f).toFloat()
        }
        destName.setTextColor(Pal.STRONG)
        destInfo.setTextColor(Pal.MUTED)
        destClear.setTextColor(Pal.MUTED)
        tvNoMap.setTextColor(Pal.MUTED)
        listOf<View>(gauge, tileCoolant, tileBattery, tileFuel, tileRange, alertView,
            btnMenu, btnSearch, zoomPill, btnRecenter, btnBump).forEach { it.invalidate() }
        navMap.setNight(Pal.night)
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
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            startGps()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Precise location is off")
                .setMessage("Satellite GPS needs precise location. Tap Open settings, then Permissions, Location, and switch on Use precise location.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                }
                .setNegativeButton("Later", null)
                .show()
        }
        startSensors()
        if (hasBtPerms()) autoConnect()
    }

    // ---------- Once-a-second update ----------

    private val tick = object : Runnable {
        override fun run() {
            try { onTick() } catch (_: Exception) {}
            ui.postDelayed(this, 1000)
        }
    }

    private var lastThemeCheck = 0L

    private fun onTick() {
        val now = System.currentTimeMillis()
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
        val gpsOk = System.currentTimeMillis() - lastGpsFix < 5_000
        val obdText = when {
            d.connected -> "iCar connected"
            d.status.contains("connecting") -> "iCar connecting"
            else -> "iCar not connected"
        }
        val gpsText = when {
            gpsOk -> "   GPS locked"
            lastLoc != null -> "   GPS approximate ($satsUsed/$satsSeen sat)"
            else -> "   GPS searching ($satsUsed/$satsSeen sat)"
        }
        gauge.update(speedKmh.toFloat(), d.rpm, obdText + gpsText, d.connected && gpsOk)

        val cool = d.coolant
        tileCoolant.set(
            cool?.toString() ?: "--", "°C",
            when { cool == null -> Pal.MUTED; cool >= 105 -> Pal.URGENT; cool >= 98 -> Pal.CAUTION; else -> Pal.OK },
            cool?.let { ((it - 60) / 55f) },
        )

        val v = d.volts
        val running = (d.rpm ?: 0) > 500
        val batState = when {
            v == null -> Pal.MUTED
            running && v in 13.2..15.0 -> Pal.OK
            !running && v >= 12.2 -> Pal.OK
            v < 11.9 || v > 15.2 -> Pal.URGENT
            else -> Pal.CAUTION
        }
        tileBattery.set(
            v?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
            if (v == null) "V" else if (running) "V charging" else "V",
            batState,
        )

        val lph = d.maf?.let { FuelTracker.mafToLph(it) }
        if (d.connected) fuel.update(lph, speedKmh, 1.0)
        val nowFuel = fuel.nowText(lph, speedKmh).split(" ")
        val trim = d.totalTrim()
        val fuelState = when {
            d.codes.isNotEmpty() -> Pal.URGENT
            trim != null && abs(trim) > 15 -> Pal.CAUTION
            lph != null -> Pal.OK
            else -> Pal.MUTED
        }
        tileFuel.set(nowFuel[0], (nowFuel.getOrNull(1) ?: "") + (if (d.codes.isNotEmpty()) "  ${d.codes.size} fault" else ""), fuelState)

        val range = fuel.rangeKm()
        tileRange.set(
            range.roundToInt().toString(), "km",
            when { range < 60 -> Pal.URGENT; range < 150 -> Pal.CAUTION; else -> Pal.OK },
            (range / (fuel.tankL / fuel.avgL100() * 100)).toFloat(),
        )

        alerts.checkEngine(d)
        trip?.write(lastLoc, gpsSpeedKmh, d, lph)
    }

    // ---------- Alerts ----------

    private fun splitAlert(text: String): Pair<String, String> {
        val i = listOf(". ", ", ").map { text.indexOf(it) }.filter { it > 0 }.minOrNull()
        return if (i == null) Pair(text, "") else Pair(text.substring(0, i), text.substring(i + 2))
    }

    private fun iconFor(text: String): AlertBannerView.Icon {
        val t = text.lowercase()
        return when {
            t.contains("rough") -> AlertBannerView.Icon.ROUGH
            t.contains("bump") -> AlertBannerView.Icon.BUMP
            t.contains("temperature") -> AlertBannerView.Icon.TEMP
            t.contains("town") || t.contains("ahead") && !t.contains("school") -> AlertBannerView.Icon.TOWN
            t.contains("school") -> AlertBannerView.Icon.SCHOOL
            t.contains("battery") || t.contains("charging") || t.contains("voltage") -> AlertBannerView.Icon.BATTERY
            t.contains("engine") || t.contains("fault") -> AlertBannerView.Icon.ENGINE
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
        val icon = if (level == 0 && !text.lowercase().contains("ahead")) AlertBannerView.Icon.INFO else iconFor(text)
        alertView.show(title, sub, color, icon)
        if (ttsReady) {
            tts?.speak(text, if (level == 2) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
        }
    }

    // ---------- GPS ----------

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLocation(location)
        }
    }

    /** Satellite GPS for driving, plus Wi-Fi/network position while the satellites lock. */
    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (gpsStarted) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled) {
            AlertDialog.Builder(this)
                .setTitle("Location is switched off")
                .setMessage("Turn on Location so the map can show where you are.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton("Later", null)
                .show()
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
            gpsStarted = true
        } catch (e: Exception) {
            flash("GPS error: ${e.message}")
        }
        for (prov in listOf(LocationManager.NETWORK_PROVIDER, "fused")) {
            try {
                if (lm.allProviders.contains(prov)) lm.requestLocationUpdates(prov, 2000L, 0f, roughListener, Looper.getMainLooper())
            } catch (_: Exception) {}
        }
        // Show where you were last, straight away
        val last = listOf(LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER)
            .mapNotNull { try { lm.getLastKnownLocation(it) } catch (_: Exception) { null } }
            .maxByOrNull { it.time }
        if (last != null && lastLoc == null) onRoughLocation(last)
        if (Build.VERSION.SDK_INT >= 24) {
            val cb = object : android.location.GnssStatus.Callback() {
                override fun onSatelliteStatusChanged(status: android.location.GnssStatus) {
                    var used = 0
                    for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
                    satsUsed = used
                    satsSeen = status.satelliteCount
                }
            }
            try {
                lm.registerGnssStatusCallback(cb, ui)
                gnssCallback = cb
            } catch (_: Exception) {}
        }
    }

    /** Approximate position (Wi-Fi, mobile network, last known), used only until satellite GPS locks. */
    private val roughListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onRoughLocation(location)
        }
    }

    private fun onRoughLocation(loc: Location) {
        if (System.currentTimeMillis() - lastGpsFix < 10_000) return // satellite GPS is working: ignore
        lastLoc = loc
        navMap.update(loc.latitude, loc.longitude, compassHeading ?: heading, 0.0)
        refreshMarkers(false)
        updateDestination(loc)
    }

    private fun onLocation(loc: Location) {
        lastGpsFix = System.currentTimeMillis()
        lastLoc = loc
        gpsSpeedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
        heading = if (loc.hasBearing() && loc.speed > 3) loc.bearing.toDouble() else (compassHeading ?: heading)
        val speed = obdData.speed?.toDouble() ?: gpsSpeedKmh
        navMap.update(loc.latitude, loc.longitude, heading, speed)
        refreshMarkers(false)
        checkAhead(loc, speed)
        updateDestination(loc)
    }

    private fun round50(d: Double) = ((d / 50).roundToInt() * 50).coerceAtLeast(50)

    private fun distanceWords(d: Double): String = when {
        d < 1000 -> "${round50(d)} metres"
        d < 10_000 -> String.format(Locale.US, "%.1f kilometres", d / 1000)
        else -> "${(d / 1000).roundToInt()} kilometres"
    }

    private fun notifyOn(key: String) = prefs.getBoolean("n_$key", true)

    private fun checkAhead(loc: Location, speedKmh: Double) {
        val h = heading ?: return
        if (speedKmh < 15) return
        val lat = loc.latitude
        val lon = loc.longitude
        val warnDist = (speedKmh / 3.6 * 8).coerceIn(100.0, 450.0)

        // Bumps (always on)
        val mine = bumps.nearestAhead(lat, lon, h, warnDist)
        val mapped = places.nearestAhead("bump", lat, lon, h, warnDist)
        if (mine != null && (mapped == null || mine.second <= mapped.second)) {
            val what = if (mine.first.hits > 1) "Rough spot ahead" else "Bump ahead"
            alerts.fire("b:" + mine.first.key(), "$what, ${round50(mine.second)} metres", 120_000, true)
        } else if (mapped != null) {
            alerts.fire("o:" + mapped.first.key(), "Speed bump ahead, ${round50(mapped.second)} metres", 120_000, true)
        }

        if (notifyOn("school")) places.nearestAhead("school", lat, lon, h, 300.0)?.let {
            alerts.fire("s:" + it.first.key(), "School ahead. Watch for bumps and children", 300_000)
        }

        // Upcoming places (information)
        if (notifyOn("town")) places.nearestAhead("town", lat, lon, h, 10_000.0, 15.0)?.let { (p, d) ->
            if (d > 1500) alerts.fireInfo("t:" + p.key(), "${p.name.ifEmpty { "Town" }} ahead, ${distanceWords(d)}", 3_600_000)
        }
        if (notifyOn("fuel")) places.nearestAhead("fuel", lat, lon, h, 3000.0, 20.0)?.let { (p, d) ->
            val name = if (p.name.isNotEmpty()) "${p.name}, " else ""
            alerts.fireInfo("f:" + p.key(), "Petrol station ahead, $name${distanceWords(d)}", 3_600_000)
        }
        if (notifyOn("mosque")) places.nearestAhead("mosque", lat, lon, h, 1500.0, 25.0)?.let { (p, d) ->
            val name = if (p.name.isNotEmpty()) "${p.name}, " else ""
            alerts.fireInfo("m:" + p.key(), "Mosque ahead, $name${distanceWords(d)}", 3_600_000)
        }

        if (speedKmh > 55 && places.inTown(lat, lon)) {
            alerts.fire("town", "Town area. Speed limit fifty", 90_000)
        }
    }

    // ---------- Destination ----------

    private fun setDestination(lat: Double?, lon: Double?, label: String, announce: Boolean = true) {
        destLat = lat
        destLon = lon
        destLabel = label
        navMap.setDestination(lat, lon)
        if (lat == null || lon == null) {
            prefs.edit().remove("destLat").remove("destLon").remove("destName").apply()
            destCard.visibility = View.GONE
            return
        }
        prefs.edit().putFloat("destLat", lat.toFloat()).putFloat("destLon", lon.toFloat()).putString("destName", label).apply()
        destName.text = label.ifEmpty { "Destination" }
        destCard.visibility = View.VISIBLE
        lastLoc?.let { updateDestination(it) } ?: run { destInfo.text = "Waiting for GPS" }
        if (announce) {
            navMap.overview()
            ui.postDelayed({ navMap.recenter() }, 8000)
        }
    }

    private fun updateDestination(loc: Location) {
        val la = destLat ?: return
        val lo = destLon ?: return
        val d = Geo.dist(loc.latitude, loc.longitude, la, lo)
        if (d < 300) {
            alerts.fireInfo("arrived", "You have arrived, ${destLabel.ifEmpty { "destination" }}", 600_000)
            setDestination(null, null, "")
            return
        }
        val dir = Geo.compass(Geo.bearing(loc.latitude, loc.longitude, la, lo))
        val km = if (d < 10_000) String.format(Locale.US, "%.1f km", d / 1000) else "${(d / 1000).roundToInt()} km"
        destInfo.text = "$km $dir, in a straight line"
    }

    private fun searchDialog() {
        if (places.places.isEmpty()) {
            flash("Load places.csv first. Menu, then Setup")
            return
        }
        val input = EditText(this).apply {
            hint = "Town, village, petrol station, mosque, or -6.80, 39.28"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val results = ArrayList<Place>()
        val labels = ArrayList<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val list = ListView(this).apply { this.adapter = adapter }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(input)
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230f)))
        }
        val typeName = mapOf("town" to "town", "village" to "village", "fuel" to "petrol station", "mosque" to "mosque", "school" to "school")
        val coords = Regex("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)\\s*$")
        val dialog = AlertDialog.Builder(this)
            .setTitle("Where to?")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .create()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString() ?: ""
                results.clear()
                labels.clear()
                val m = coords.find(q)
                if (m != null) {
                    val la = m.groupValues[1].toDouble()
                    val lo = m.groupValues[2].toDouble()
                    results.add(Place("coords", la, lo, String.format(Locale.US, "%.5f, %.5f", la, lo)))
                    labels.add("Go to these coordinates")
                } else {
                    val loc = lastLoc
                    for (p in places.search(q, loc?.latitude, loc?.longitude)) {
                        results.add(p)
                        val dist = loc?.let { "  ·  ${(Geo.dist(it.latitude, it.longitude, p.lat, p.lon) / 1000).roundToInt()} km" } ?: ""
                        labels.add("${p.name}  —  ${typeName[p.type] ?: p.type}$dist")
                    }
                }
                adapter.notifyDataSetChanged()
            }
        })
        list.setOnItemClickListener { _, _, pos, _ ->
            val p = results[pos]
            dialog.dismiss()
            setDestination(p.lat, p.lon, p.name)
        }
        dialog.show()
        input.requestFocus()
    }

    // ---------- Bumps ----------

    private fun startSensors() {
        if (sensorManager != null) return
        val sm = getSystemService(SensorManager::class.java) ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sm.registerListener(detector, acc, SensorManager.SENSOR_DELAY_GAME)
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(compass, it, SensorManager.SENSOR_DELAY_UI) }
        sensorManager = sm
    }

    private fun currentPosition(): Pair<Double, Double>? {
        val loc = lastLoc ?: return null
        val ageS = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1e9
        if (ageS > 5) return null
        val h = heading ?: return Pair(loc.latitude, loc.longitude)
        val speedMps = (obdData.speed?.toDouble() ?: gpsSpeedKmh) / 3.6
        return Geo.offset(loc.latitude, loc.longitude, h, speedMps * ageS)
    }

    private fun onBumpHit(severity: Double) {
        val speed = obdData.speed?.toDouble() ?: gpsSpeedKmh
        if (speed < 8) return
        val pos = currentPosition() ?: return
        val b = bumps.add(pos.first, pos.second, severity)
        flash(if (b.hits > 1) "Bump logged, hit ${b.hits} times" else "Bump logged")
        refreshMarkers(true)
    }

    private fun markBumpManually() {
        val pos = currentPosition()
        if (pos == null) {
            flash("No GPS position yet")
            return
        }
        bumps.add(pos.first, pos.second, 0.0)
        flash("Bump marked here")
        refreshMarkers(true)
    }

    /** Send nearby bumps (within 15 km) to the map. */
    private fun refreshMarkers(force: Boolean) {
        val loc = lastLoc ?: return
        val prev = lastMarkerCenter
        if (!force && prev != null && prev.distanceTo(loc) < 1000) return
        lastMarkerCenter = loc
        val lat = loc.latitude
        val lon = loc.longitude
        val mine = bumps.bumps.filter { Geo.dist(lat, lon, it.lat, it.lon) < 15_000 }.map { Pair(it.lat, it.lon) }
        val mapped = places.places.filter {
            it.type == "bump" && abs(it.lat - lat) < 0.15 && abs(it.lon - lon) < 0.15
        }.map { Pair(it.lat, it.lon) }
        navMap.setBumps(mine, mapped)
    }

    // ---------- Menu ----------

    private fun menuDialog() {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (updater.available > 0) actions.add(Pair("Install app update (version ${updater.available})") { installUpdate() })
        actions.add(Pair("Connect OBD (iCar Pro)") { pickObdDevice() })
        actions.add(Pair("Filled up: full tank") { fullTankDialog() })
        actions.add(Pair("Engine fault codes") { showCodes() })
        actions.add(Pair("Show whole route (zoom out)") { navMap.overview() })
        actions.add(Pair(if (navMap.northUp) "Map turns with the car" else "Keep north at the top") {
            navMap.northUp = !navMap.northUp
            prefs.edit().putBoolean("northUp", navMap.northUp).apply()
            flash(if (navMap.northUp) "North stays at the top" else "Map turns with the car")
        })
        actions.add(Pair("Notifications") { notificationsDialog() })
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
        actions.add(Pair("Setup: load map and places") { setupDialog() })
        if (updater.available == 0) actions.add(Pair("Check for app update") {
            flash("Checking for updates")
            updater.check { v -> btnMenu.badge = true; say("App update ready. Open the menu to install version $v", 0) }
        })
        AlertDialog.Builder(this)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun notificationsDialog() {
        val keys = arrayOf("town", "fuel", "mosque", "school")
        val names = arrayOf("Upcoming towns", "Petrol stations", "Mosques", "Schools")
        val checked = keys.map { notifyOn(it) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Tell me about")
            .setMultiChoiceItems(names, checked) { _, i, on -> prefs.edit().putBoolean("n_${keys[i]}", on).apply() }
            .setPositiveButton("Done", null)
            .show()
    }

    // ---------- Updates ----------

    private fun installUpdate() {
        updater.install { msg -> flash(msg) }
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
            autoConnectTried = false // try again when we come back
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
        // Not paired yet: look for it nearby for 15 seconds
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

    // ---------- Setup (one-time files) ----------

    private fun setupDialog() {
        val items = arrayOf(
            "Load offline map (tanzania.pmtiles)",
            "Load places: bumps, towns, petrol, mosques (places.csv)",
            "Map check (if the map looks blank)",
            "Saved by you: ${bumps.bumps.size} bumps. From OpenStreetMap: ${places.count("bump")} bumps, " +
                "${places.count("fuel")} petrol stations, ${places.count("mosque")} mosques",
        )
        AlertDialog.Builder(this)
            .setTitle("Setup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickFile(REQ_MAP)
                    1 -> pickFile(REQ_PLACES)
                    2 -> mapCheckDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun mapCheckDialog() {
        val f = mapFile()
        val glyphs = try { assets.list("glyphs/NotoSans-Regular")?.size ?: 0 } catch (_: Exception) { 0 }
        val loc = lastLoc
        val msg = buildString {
            append("Map file: ")
            append(if (!f.exists()) "not loaded" else "${f.length() / 1048576} MB, " + (if (isPmtiles(f)) "valid 3D map" else "WRONG FILE (old map)"))
            append("\nLabel fonts in app: ").append(if (glyphs > 0) "yes ($glyphs files)" else "missing")
            append("\nMap camera: ").append(navMap.cameraText())
            append("\nGPS: ").append(if (loc == null) "no position yet" else String.format(Locale.US, "%.4f, %.4f (%s)", loc.latitude, loc.longitude, if (System.currentTimeMillis() - lastGpsFix < 5000) "satellite fix" else "approximate"))
            append("\nSatellites: $satsUsed used, $satsSeen seen")
            append("\nPrecise location allowed: ").append(if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) "yes" else "NO")
            append("\nCompass: ").append(compassHeading?.let { "${it.roundToInt()}° (${Geo.compass(it)})" } ?: "no reading")
            append("\nApp version: ").append(packageManager.getPackageInfo(packageName, 0).versionName)
            append("\n\n").append(navMap.diagnostics())
            val errs = MapLog.recent()
            append("\n\nMap engine messages:\n").append(if (errs.isEmpty()) "none" else errs.takeLast(8).joinToString("\n"))
        }
        AlertDialog.Builder(this)
            .setTitle("Map check")
            .setMessage(msg)
            .setPositiveButton("Show Dar es Salaam") { _, _ -> navMap.showDarEsSalaam() }
            .setNeutralButton("Online test map") { _, _ ->
                flash("Loading the online test map. Reopen the app to return to your map")
                navMap.showOnlineTest()
            }
            .setNegativeButton("Close", null)
            .show()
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
            REQ_MAP -> mapFile()
            REQ_PLACES -> File(filesDir, "places.csv")
            else -> return
        }
        flash("Copying file, please wait…")
        Thread {
            try {
                val tmp = File(target.path + ".tmp")
                val input = contentResolver.openInputStream(uri) ?: throw Exception("can't open file")
                input.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out, 1 shl 16) } }
                if (requestCode == REQ_MAP && !isPmtiles(tmp)) {
                    tmp.delete()
                    throw Exception("that isn't the 3D map. Choose tanzania.pmtiles, not tanzania.map")
                }
                if (!tmp.renameTo(target)) throw Exception("can't save file")
                if (requestCode == REQ_PLACES) places.load()
                ui.post {
                    if (requestCode == REQ_MAP) {
                        navMap.setMapFile(target)
                        tvNoMap.visibility = View.GONE
                        flash("Map loaded")
                    } else {
                        flash(
                            "Loaded ${places.count("bump")} speed bumps, ${places.count("fuel")} petrol stations, " +
                                "${places.count("mosque")} mosques, ${places.count("town") + places.count("village")} towns and villages"
                        )
                        refreshMarkers(true)
                    }
                }
            } catch (e: Exception) {
                ui.post { flash("Loading failed: ${e.message}") }
            }
        }.start()
    }
}

/** Keeps the map engine's recent warnings and errors in memory. */
object MapLog : org.maplibre.android.log.LoggerDefinition {
    private val lines = ArrayDeque<String>()

    @Synchronized fun recent(): List<String> = lines.toList()

    @Synchronized private fun add(level: String, msg: String?, tr: Throwable? = null) {
        lines.addLast("$level: ${msg ?: ""}${tr?.let { " (" + it.message + ")" } ?: ""}".take(240))
        while (lines.size > 40) lines.removeFirst()
    }

    override fun v(tag: String, msg: String) {}
    override fun v(tag: String, msg: String, tr: Throwable) {}
    override fun d(tag: String, msg: String) {}
    override fun d(tag: String, msg: String, tr: Throwable) {}
    override fun i(tag: String, msg: String) {}
    override fun i(tag: String, msg: String, tr: Throwable) {}
    override fun w(tag: String, msg: String) = add("Warning", msg)
    override fun w(tag: String, msg: String, tr: Throwable) = add("Warning", msg, tr)
    override fun e(tag: String, msg: String) = add("Error", msg)
    override fun e(tag: String, msg: String, tr: Throwable) = add("Error", msg, tr)
}
