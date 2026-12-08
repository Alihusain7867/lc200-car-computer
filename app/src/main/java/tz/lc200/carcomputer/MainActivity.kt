package tz.lc200.carcomputer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import org.mapsforge.core.graphics.Paint
import org.mapsforge.core.graphics.Style
import org.mapsforge.core.model.LatLong
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.android.util.AndroidUtil
import org.mapsforge.map.android.view.MapView
import org.mapsforge.map.layer.overlay.Circle
import org.mapsforge.map.layer.renderer.TileRendererLayer
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.XmlRenderTheme
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_MAP = 11
        private const val REQ_PLACES = 12
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private lateinit var gauge: GaugeView
    private lateinit var tileCoolant: TileView
    private lateinit var tileBattery: TileView
    private lateinit var tileFuel: TileView
    private lateinit var tileRange: TileView
    private lateinit var alertView: AlertBannerView
    private lateinit var mapDim: View
    private lateinit var tvNoMap: TextView
    private lateinit var mapHolder: FrameLayout

    private var mapView: MapView? = null
    private var posCircle: Circle? = null
    private val markerLayers = ArrayList<Circle>()
    private var lastMarkerCenter: Location? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private lateinit var bumps: BumpStore
    private lateinit var places: PlaceStore
    private lateinit var fuel: FuelTracker
    private lateinit var alerts: AlertEngine
    private var trip: TripLog? = null

    private var obd: ObdSession? = null
    @Volatile private var obdData = ObdData()

    private var lastLoc: Location? = null
    private var heading: Double? = null
    private var gpsSpeedKmh = 0.0
    private var gpsStarted = false
    private var autoConnectTried = false

    private var sensorManager: SensorManager? = null
    private val detector = BumpDetector { severity -> ui.post { onBumpHit(severity) } }

    // ---------- Lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidGraphicFactory.createInstance(application)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        goFullScreen()
        prefs = getSharedPreferences("lc200", Context.MODE_PRIVATE)

        gauge = findViewById(R.id.gauge)
        tileCoolant = findViewById<TileView>(R.id.tileCoolant).apply { label = "Coolant" }
        tileBattery = findViewById<TileView>(R.id.tileBattery).apply { label = "Battery" }
        tileFuel = findViewById<TileView>(R.id.tileFuel).apply { label = "Fuel now" }
        tileRange = findViewById<TileView>(R.id.tileRange).apply { label = "Range" }
        alertView = findViewById(R.id.alert)
        mapDim = findViewById(R.id.mapDim)
        tvNoMap = findViewById(R.id.noMap)
        mapHolder = findViewById(R.id.mapHolder)
        mapHolder.background = GradientDrawable().apply {
            setColor(Pal.PANEL)
            cornerRadius = 12 * resources.displayMetrics.density
        }
        mapHolder.clipToOutline = true

        bumps = BumpStore(File(filesDir, "bumps.csv"))
        places = PlaceStore(File(filesDir, "places.csv"))
        fuel = FuelTracker(prefs)
        alerts = AlertEngine { text, urgent -> say(text, urgent) }
        trip = try { TripLog(File(getExternalFilesDir(null) ?: filesDir, "trips")) } catch (_: Exception) { null }

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.UK
                ttsReady = true
            }
        }

        val buttons = mapOf(
            R.id.btnObd to { pickObdDevice() },
            R.id.btnFull to { fullTankDialog() },
            R.id.btnBump to { markBumpManually() },
            R.id.btnCodes to { showCodes() },
            R.id.btnSetup to { setupDialog() },
        )
        for ((id, action) in buttons) {
            findViewById<Button>(id).apply {
                stylePill(this)
                setOnClickListener { action() }
            }
        }

        initMap()
        askPermissions()
        ui.post(tick)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        obd?.stop()
        sensorManager?.unregisterListener(detector)
        if (gpsStarted) getSystemService(LocationManager::class.java)?.removeUpdates(gpsListener)
        trip?.close()
        fuel.save()
        tts?.shutdown()
        mapView?.destroyAll()
        AndroidGraphicFactory.clearResourceMemoryCache()
        super.onDestroy()
    }

    /** Hide the status and navigation bars so the gauge gets the whole screen height. */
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
        if (granted(Manifest.permission.ACCESS_FINE_LOCATION)) startGps() else flash("Location permission is needed for GPS")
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

    private fun onTick() {
        val d = obdData
        val speedKmh = d.speed?.toDouble() ?: gpsSpeedKmh
        val gpsOk = lastLoc != null
        val obdText = when {
            d.connected -> "iCar connected"
            d.status.contains("connecting") -> "iCar connecting"
            else -> "iCar not connected"
        }
        gauge.update(speedKmh.toFloat(), d.rpm, obdText + (if (gpsOk) "   GPS locked" else "   GPS searching"), d.connected && gpsOk)

        // Coolant: green normal, ochre warm, red hot
        val cool = d.coolant
        tileCoolant.set(
            cool?.toString() ?: "--", "°C",
            when { cool == null -> Pal.MUTED; cool >= 105 -> Pal.URGENT; cool >= 98 -> Pal.CAUTION; else -> Pal.OK },
            cool?.let { ((it - 60) / 55f) },
        )

        // Battery: charging when the engine runs at 13.2–15 V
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

        // Fuel now (with fault-code count, if any)
        val lph = d.maf?.let { FuelTracker.mafToLph(it) }
        if (d.connected) fuel.update(lph, speedKmh, 1.0)
        val now = fuel.nowText(lph, speedKmh).split(" ")
        val trim = d.totalTrim()
        val fuelState = when {
            d.codes.isNotEmpty() -> Pal.URGENT
            trim != null && abs(trim) > 15 -> Pal.CAUTION
            lph != null -> Pal.OK
            else -> Pal.MUTED
        }
        tileFuel.set(now[0], (now.getOrNull(1) ?: "") + (if (d.codes.isNotEmpty()) "  ${d.codes.size} fault" else ""), fuelState)

        // Range left since the last Full tank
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

    /** Split a spoken sentence into a short title and a detail line for the road-sign banner. */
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
            t.contains("town") -> AlertBannerView.Icon.TOWN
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

    private fun say(text: String, urgent: Boolean) {
        val (title, sub) = splitAlert(text)
        alertView.show(title, sub, if (urgent) Pal.URGENT else Pal.CAUTION, iconFor(text))
        if (ttsReady) {
            tts?.speak(text, if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
        }
    }

    // ---------- GPS ----------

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
        lastLoc = loc
        gpsSpeedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else 0.0
        if (loc.hasBearing() && loc.speed > 2) heading = loc.bearing.toDouble()
        updateMapPosition(loc)
        checkAhead(loc, obdData.speed?.toDouble() ?: gpsSpeedKmh)
    }

    private fun round50(d: Double) = ((d / 50).roundToInt() * 50).coerceAtLeast(50)

    private fun checkAhead(loc: Location, speedKmh: Double) {
        val h = heading ?: return
        if (speedKmh < 15) return
        val lat = loc.latitude
        val lon = loc.longitude
        val warnDist = (speedKmh / 3.6 * 8).coerceIn(100.0, 450.0)

        val mine = bumps.nearestAhead(lat, lon, h, warnDist)
        val mapped = places.nearestAhead("bump", lat, lon, h, warnDist)
        if (mine != null && (mapped == null || mine.second <= mapped.second)) {
            val what = if (mine.first.hits > 1) "Rough spot ahead" else "Bump ahead"
            alerts.fire("b:" + mine.first.key(), "$what, ${round50(mine.second)} metres", 120_000, true)
        } else if (mapped != null) {
            alerts.fire("o:" + mapped.first.key(), "Speed bump ahead, ${round50(mapped.second)} metres", 120_000, true)
        }

        places.nearestAhead("school", lat, lon, h, 300.0)?.let {
            alerts.fire("s:" + it.first.key(), "School ahead. Watch for bumps and children", 300_000)
        }

        if (speedKmh > 55 && places.inTown(lat, lon)) {
            alerts.fire("town", "Town area. Speed limit fifty", 90_000)
        }
    }

    // ---------- Bump detection ----------

    private fun startSensors() {
        if (sensorManager != null) return
        val sm = getSystemService(SensorManager::class.java) ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sm.registerListener(detector, acc, SensorManager.SENSOR_DELAY_GAME)
        sensorManager = sm
    }

    /** Where we probably are right now (GPS updates once a second, so move the last fix forward). */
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
        if (speed < 8) return // ignore doors closing, people getting in, etc.
        val pos = currentPosition() ?: return
        val b = bumps.add(pos.first, pos.second, severity)
        flash(if (b.hits > 1) "Bump logged (hit ${b.hits} times)" else "Bump logged")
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

    // ---------- OBD ----------

    @SuppressLint("MissingPermission")
    private fun autoConnect() {
        if (autoConnectTried) return
        autoConnectTried = true
        val addr = prefs.getString("obd", null) ?: return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return
        try { connectObd(adapter.getRemoteDevice(addr)) } catch (_: Exception) {}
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
            "Load offline map (tanzania.map)",
            "Load speed bumps, schools and towns (places.csv)",
            "Saved by you: ${bumps.bumps.size} bumps  ·  From OpenStreetMap: ${places.count("bump")} bumps",
        )
        AlertDialog.Builder(this)
            .setTitle("Setup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickFile(REQ_MAP)
                    1 -> pickFile(REQ_PLACES)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------- Files (map and OSM data) ----------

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
            REQ_MAP -> File(filesDir, "tanzania.map")
            REQ_PLACES -> File(filesDir, "places.csv")
            else -> return
        }
        flash("Copying file, please wait…")
        Thread {
            try {
                val tmp = File(target.path + ".tmp")
                val input = contentResolver.openInputStream(uri) ?: throw Exception("can't open file")
                input.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out, 1 shl 16) } }
                if (!tmp.renameTo(target)) throw Exception("can't save file")
                if (requestCode == REQ_PLACES) places.load()
                ui.post {
                    if (requestCode == REQ_MAP) {
                        reloadMap()
                        flash("Map loaded")
                    } else {
                        flash(
                            "Loaded ${places.count("bump")} speed bumps, ${places.count("school")} schools, " +
                                "${places.count("town") + places.count("village")} towns and villages"
                        )
                        refreshMarkers(true)
                    }
                }
            } catch (e: Exception) {
                ui.post { flash("Loading failed: ${e.message}") }
            }
        }.start()
    }

    // ---------- Map ----------

    /** A built-in map style, preferring a dark one for night driving. Returns the style and whether it is dark. */
    private fun mapTheme(): Pair<XmlRenderTheme, Boolean> {
        // The class holding the built-in styles moved between mapsforge versions; try both.
        val classes = listOf(
            "org.mapsforge.map.rendertheme.internal.MapsforgeThemes",
            "org.mapsforge.map.rendertheme.InternalRenderTheme",
        )
        for (field in listOf("MOTORIDER_DARK", "DARK", "DEFAULT")) {
            for (n in classes) {
                try {
                    val theme = Class.forName(n).getField(field).get(null) as XmlRenderTheme
                    return Pair(theme, field != "DEFAULT")
                } catch (_: Throwable) {
                }
            }
        }
        throw IllegalStateException("built-in map style not found")
    }

    private fun initMap() {
        val f = File(filesDir, "tanzania.map")
        if (!f.exists()) {
            tvNoMap.visibility = View.VISIBLE
            return
        }
        try {
            val mv = MapView(this)
            mv.isClickable = true
            mv.mapScaleBar.isVisible = true
            mv.setBuiltInZoomControls(true)
            val cache = AndroidUtil.createTileCache(
                this, "mapcache", mv.model.displayModel.tileSize, 1f, mv.model.frameBufferModel.overdrawFactor
            )
            val layer = TileRendererLayer(cache, MapFile(f), mv.model.mapViewPosition, AndroidGraphicFactory.INSTANCE)
            val (theme, dark) = mapTheme()
            layer.setXmlRenderTheme(theme)
            mv.layerManager.layers.add(layer)
            // If only the light style exists, dim it so it doesn't glare at night.
            mapDim.visibility = if (dark) View.GONE else View.VISIBLE
            val start = lastLoc
            mv.setCenter(if (start != null) LatLong(start.latitude, start.longitude) else LatLong(-6.7924, 39.2083))
            mv.setZoomLevel(15.toByte())
            mapHolder.addView(mv, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            mapView = mv
            tvNoMap.visibility = View.GONE
        } catch (e: Exception) {
            tvNoMap.text = "Map error: ${e.message}"
            tvNoMap.visibility = View.VISIBLE
        }
    }

    private fun reloadMap() {
        mapView?.let {
            mapHolder.removeView(it)
            it.destroyAll()
        }
        mapView = null
        posCircle = null
        markerLayers.clear()
        lastMarkerCenter = null
        initMap()
        lastLoc?.let { updateMapPosition(it) }
    }

    private fun paint(color: Int, fill: Boolean): Paint = AndroidGraphicFactory.INSTANCE.createPaint().apply {
        setColor(color)
        setStyle(if (fill) Style.FILL else Style.STROKE)
        setStrokeWidth(3f)
    }

    private fun updateMapPosition(loc: Location) {
        val mv = mapView ?: return
        val ll = LatLong(loc.latitude, loc.longitude)
        val c = posCircle
        if (c == null) {
            posCircle = Circle(ll, 14f, paint(Pal.INSTRUMENT, true), paint(Pal.NIGHT, false))
                .also { mv.layerManager.layers.add(it) }
        } else {
            c.setLatLong(ll)
            c.requestRedraw()
        }
        mv.setCenter(ll)
        refreshMarkers(false)
    }

    /** Draw saved bumps (red) and OpenStreetMap bumps (orange) within 3 km. */
    private fun refreshMarkers(force: Boolean) {
        val mv = mapView ?: return
        val loc = lastLoc ?: return
        val prev = lastMarkerCenter
        if (!force && prev != null && prev.distanceTo(loc) < 1000) return
        lastMarkerCenter = loc
        val layers = mv.layerManager.layers
        markerLayers.forEach { layers.remove(it) }
        markerLayers.clear()
        val red = paint(Pal.URGENT, true)
        val orange = paint(Pal.CAUTION, true)
        val edge = paint(Pal.NIGHT, false)
        val lat = loc.latitude
        val lon = loc.longitude
        for (b in bumps.bumps) {
            if (Geo.dist(lat, lon, b.lat, b.lon) < 3000) markerLayers.add(Circle(LatLong(b.lat, b.lon), 10f, red, edge))
        }
        for (p in places.places) {
            if (p.type != "bump" || abs(p.lat - lat) > 0.03 || abs(p.lon - lon) > 0.03) continue
            if (Geo.dist(lat, lon, p.lat, p.lon) < 3000) markerLayers.add(Circle(LatLong(p.lat, p.lon), 10f, orange, edge))
        }
        markerLayers.forEach { layers.add(it) }
        posCircle?.let {
            layers.remove(it)
            layers.add(it)
        }
    }
}
