package tz.lc200.carcomputer

import android.content.SharedPreferences
import android.location.Location
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    fun dist(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val x = Math.toRadians(lon2 - lon1) * cos(Math.toRadians((lat1 + lat2) / 2))
        val y = Math.toRadians(lat2 - lat1)
        return sqrt(x * x + y * y) * 6_371_000.0
    }

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }

    fun offset(lat: Double, lon: Double, bearingDeg: Double, distM: Double): Pair<Double, Double> {
        val b = Math.toRadians(bearingDeg)
        val dLat = distM * cos(b) / 111_320.0
        val dLon = distM * sin(b) / (111_320.0 * cos(Math.toRadians(lat)))
        return Pair(lat + dLat, lon + dLon)
    }

    /** True if the point is ahead of us (within 25° of our heading). */
    fun isAhead(lat: Double, lon: Double, heading: Double, pLat: Double, pLon: Double, maxAngle: Double = 25.0): Boolean =
        angleDiff(bearing(lat, lon, pLat, pLon), heading) <= maxAngle

    /** Compass direction in words, e.g. "north-west". */
    fun compass(deg: Double): String {
        val names = listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")
        return names[(((deg % 360) + 360 + 22.5) / 45).toInt() % 8]
    }
}

data class Place(val type: String, val lat: Double, val lon: Double, val name: String = "") {
    fun key() = String.format(Locale.US, "%.5f,%.5f", lat, lon)
}

/** Speed bumps, schools, towns and villages from OpenStreetMap (places.csv). */
class PlaceStore(private val file: File) {
    var places: List<Place> = emptyList()
        private set

    init { load() }

    fun load() {
        places = if (!file.exists()) emptyList() else file.readLines().mapNotNull { line ->
            val p = line.split(',')
            if (p.size < 3) return@mapNotNull null
            val lat = p[1].toDoubleOrNull()
            val lon = p[2].toDoubleOrNull()
            if (lat == null || lon == null) null else Place(p[0].trim(), lat, lon, if (p.size > 3) p.subList(3, p.size).joinToString(" ").trim() else "")
        }
    }

    fun count(type: String) = places.count { it.type == type }

    fun nearestAhead(type: String, lat: Double, lon: Double, heading: Double, maxDist: Double, maxAngle: Double = 25.0): Pair<Place, Double>? {
        val box = maxDist / 100_000.0
        var best: Pair<Place, Double>? = null
        for (p in places) {
            if (p.type != type) continue
            if (abs(p.lat - lat) > box || abs(p.lon - lon) > box) continue
            val d = Geo.dist(lat, lon, p.lat, p.lon)
            if (d > maxDist || d < 15) continue
            if (!Geo.isAhead(lat, lon, heading, p.lat, p.lon, maxAngle)) continue
            if (best == null || d < best.second) best = Pair(p, d)
        }
        return best
    }

    /** Named places matching [query], best matches first (name starts with it, bigger places, nearer). */
    fun search(query: String, lat: Double?, lon: Double?, limit: Int = 40): List<Place> {
        val q = query.trim().lowercase()
        if (q.length < 2) return emptyList()
        val rank = mapOf("town" to 0, "village" to 1, "fuel" to 2, "mosque" to 3, "school" to 4)
        return places.asSequence()
            .filter { it.name.isNotEmpty() && it.type in rank && it.name.lowercase().contains(q) }
            .sortedWith(compareBy<Place>(
                { if (it.name.lowercase().startsWith(q)) 0 else 1 },
                { rank[it.type] ?: 9 },
                { if (lat != null && lon != null) Geo.dist(lat, lon, it.lat, it.lon) else 0.0 },
            ))
            .take(limit)
            .toList()
    }

    fun inTown(lat: Double, lon: Double): Boolean = places.any {
        abs(it.lat - lat) < 0.02 && abs(it.lon - lon) < 0.02 && when (it.type) {
            "town" -> Geo.dist(lat, lon, it.lat, it.lon) < 1500
            "village" -> Geo.dist(lat, lon, it.lat, it.lon) < 600
            else -> false
        }
    }
}

/** Fuel used since the last "Full tank", and how far you can still go. */
class FuelTracker(private val prefs: SharedPreferences) {
    var tankL = prefs.getFloat("tank", 93f).toDouble()
    private var usedL = prefs.getFloat("used", 0f).toDouble()
    private var km = prefs.getFloat("km", 0f).toDouble()
    private var lastSave = 0L

    companion object {
        /** Petrol: litres per hour from the engine's airflow (g/s). */
        fun mafToLph(maf: Double) = maf * 3600.0 / (14.7 * 745.0)
    }

    fun update(lph: Double?, speedKmh: Double, dtS: Double) {
        if (lph != null) usedL += lph * dtS / 3600.0
        km += speedKmh * dtS / 3600.0
        if (System.currentTimeMillis() - lastSave > 30_000) save()
    }

    fun fullTank(tank: Double) {
        tankL = tank
        usedL = 0.0
        km = 0.0
        save()
    }

    /** Your average after 30 km; a typical LC200 petrol figure before that. */
    fun avgL100(): Double = if (km > 30 && usedL > 0) usedL / km * 100 else 18.0

    fun rangeKm(): Double = litresLeft(null) / avgL100() * 100

    /** Litres left: from the car's fuel gauge when it gives one, else counted since the last full tank. */
    fun litresLeft(levelPct: Double?): Double =
        if (levelPct != null) tankL * levelPct / 100 else (tankL - usedL).coerceAtLeast(0.0)

    fun rangeKm(levelPct: Double?): Double = litresLeft(levelPct) / avgL100() * 100
    val usedSinceFill get() = usedL
    val kmSinceFill get() = km

    fun nowText(lph: Double?, speedKmh: Double): String = when {
        lph == null -> "--"
        speedKmh < 5 -> String.format(Locale.US, "%.1f L/h", lph)
        else -> String.format(Locale.US, "%.1f L/100km", lph / speedKmh * 100)
    }

    fun save() {
        prefs.edit().putFloat("used", usedL.toFloat()).putFloat("km", km.toFloat()).putFloat("tank", tankL.toFloat()).apply()
        lastSave = System.currentTimeMillis()
    }
}

/** Spoken and on-screen warnings, each with a cool-down so they don't repeat. */
/** Levels: 0 = information (blue), 1 = caution (ochre), 2 = urgent (red). */
class AlertEngine(private val speak: (String, Int) -> Unit) {
    private val last = HashMap<String, Long>()
    private var trimBadSince = 0L

    fun fire(key: String, text: String, cooldownMs: Long, urgent: Boolean = false): Boolean =
        fireLevel(key, text, cooldownMs, if (urgent) 2 else 1)

    fun fireInfo(key: String, text: String, cooldownMs: Long): Boolean = fireLevel(key, text, cooldownMs, 0)

    private fun fireLevel(key: String, text: String, cooldownMs: Long, level: Int): Boolean {
        val now = System.currentTimeMillis()
        val t = last[key]
        if (t != null && now - t < cooldownMs) return false
        last[key] = now
        speak(text, level)
        return true
    }

    fun checkEngine(d: ObdData) {
        if (!d.connected) return
        val now = System.currentTimeMillis()
        val rpm = d.rpm ?: 0
        d.coolant?.let { if (it >= 105) fire("coolant", "Engine temperature high, $it degrees", 120_000, true) }
        d.volts?.let { v ->
            if (rpm > 500 && v < 13.0) fire("charge", "Battery not charging", 300_000)
            if (rpm < 100 && v < 11.9) fire("lowbat", "Battery voltage low", 600_000)
            if (v > 15.2) fire("overv", "Charging voltage too high", 300_000)
        }
        d.atfPan?.let {
            if (it >= 125) fire("atf", "Gearbox oil very hot, ${it.toInt()} degrees. Slow down and let it cool", 120_000, true)
            else if (it >= 110) fire("atf", "Gearbox oil hot, ${it.toInt()} degrees", 600_000)
        }
        val trim = d.totalTrim()
        if (trim != null && rpm > 500 && abs(trim) > 15) {
            if (trimBadSince == 0L) trimBadSince = now
            else if (now - trimBadSince > 60_000) fire(
                "trim",
                if (trim > 0) "Engine running lean. Possible bad fuel or an air leak" else "Engine running rich. Check fuel and sensors",
                900_000,
            )
        } else {
            trimBadSince = 0L
        }
        if (d.codes.isNotEmpty()) {
            val spoken = d.codes.joinToString(", ") { it.toCharArray().joinToString(" ") }
            fire("dtc:" + d.codes.joinToString(), "Engine fault code $spoken", 3_600_000, true)
        }
    }
}

/** One CSV per trip: time, position, speed and engine readings. Used later to match dashcam footage. */
class TripLog(dir: File) {
    val file: File
    private val writer: BufferedWriter
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private var lines = 0

    init {
        dir.mkdirs()
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        file = File(dir, "trip_$name.csv")
        writer = file.bufferedWriter()
        writer.write("time_utc,lat,lon,alt_m,gps_kmh,obd_kmh,rpm,coolant_c,atf_c,volts,fuel_lph,fuel_trim,pitch_deg,roll_deg,gear\n")
    }

    fun write(loc: Location?, gpsKmh: Double, d: ObdData, lph: Double?, pitch: Double, roll: Double, gear: String) {
        fun f(v: Double?, n: Int) = if (v == null) "" else String.format(Locale.US, "%.${n}f", v)
        val row = listOf(
            timeFmt.format(Date()),
            f(loc?.latitude, 6), f(loc?.longitude, 6), f(loc?.takeIf { it.hasAltitude() }?.altitude, 0),
            f(gpsKmh, 1), d.speed?.toString() ?: "", d.rpm?.toString() ?: "",
            d.coolant?.toString() ?: "", f(d.atfPan, 0), f(d.volts, 1), f(lph, 2), f(d.totalTrim(), 1),
            f(pitch, 1), f(roll, 1), gear,
        ).joinToString(",")
        writer.write(row + "\n")
        if (++lines % 30 == 0) writer.flush()
    }

    fun close() {
        try { writer.flush(); writer.close() } catch (_: Exception) {}
    }
}


/**
 * Works out the gear and the 4WD range (high or low) from engine speed versus road speed.
 * The LC200's 6-speed automatic has fixed ratios, and low range multiplies them by 2.618,
 * so the ratio of RPM to km/h tells which gear is in. It learns your tyre size as you drive.
 */
class DriveEstimator(private val prefs: SharedPreferences) {
    private val gears = doubleArrayOf(3.333, 1.960, 1.353, 1.000, 0.728, 0.588)
    private val low = 2.618
    /** RPM per km/h for a gear ratio of 1 (final drive and tyre size). Starts from 3.909 and 285/60R18. */
    private var k = prefs.getFloat("gearK", 25.9f).toDouble()
    private var lowSince = 0L
    private var highSince = 0L
    var gear: Int? = null; private set
    var lowRange = false; private set
    private var lastSave = 0L

    fun update(rpm: Int?, speedKmh: Int?, throttle: Int?) {
        if (rpm == null || speedKmh == null || speedKmh < 6 || rpm < 600) { gear = null; return }
        val ratio = rpm / speedKmh.toDouble() / k
        // Closest match among high-range and low-range gears
        var best = 0; var bestLow = false; var err = 9.0
        for (i in gears.indices) for (lo in listOf(false, true)) {
            val g = gears[i] * (if (lo) low else 1.0)
            val e = abs(Math.log(ratio / g))
            if (e < err) { err = e; best = i; bestLow = lo }
        }
        if (err > 0.08) { gear = null; return } // between gears or the torque converter slipping
        val now = System.currentTimeMillis()
        // Low range only counts when it's clear (gears that high range can't explain) and steady.
        val clearLow = bestLow && (best <= 1 || best == 3) && speedKmh < 60
        if (clearLow) { if (lowSince == 0L) lowSince = now; highSince = 0L } else if (!bestLow) { if (highSince == 0L) highSince = now; lowSince = 0L }
        if (lowSince > 0 && now - lowSince > 5000) lowRange = true
        if (highSince > 0 && now - highSince > 5000) lowRange = false
        gear = best + 1
        // Learn the tyre/axle constant in steady high-range cruising in 4th to 6th
        if (!bestLow && best >= 3 && err < 0.04 && (throttle ?: 100) < 40) {
            val kNow = rpm / speedKmh.toDouble() / gears[best]
            k = k * 0.995 + kNow * 0.005
            if (now - lastSave > 60_000) { prefs.edit().putFloat("gearK", k.toFloat()).apply(); lastSave = now }
        }
    }

    fun gearText(rpm: Int?, speedKmh: Int?): String = when {
        rpm == null -> "--"
        (speedKmh ?: 0) < 3 -> if (rpm > 400) "Stopped" else "Engine off"
        gear == null -> "D"
        else -> "D$gear"
    }

    fun rangeText(): String = if (lowRange) "4L  Low range" else "4H  High range"
}

/** Running totals for one trip. Kept in settings while driving so a restart doesn't lose it. */
class TripStats(private val prefs: SharedPreferences, private val history: TripHistory) {
    var start = System.currentTimeMillis()
    var last = start
    var km = 0.0
    var driveS = 0.0
    var idleS = 0.0
    var fuelL = 0.0
    var maxSpeed = 0
    var maxRpm = 0
    var maxCoolant = 0
    var maxAtf = 0.0
    var maxPitch = 0.0
    var maxRoll = 0.0
    private var lastSave = 0L

    init {
        val saved = prefs.getString("curTrip", null)
        if (saved != null) {
            try {
                val o = JSONObject(saved)
                if (System.currentTimeMillis() - o.getLong("last") < 20 * 60_000) read(o)
                else history.add(o) // the last trip ended while the app was closed
            } catch (_: Exception) {}
        }
    }

    private fun read(o: JSONObject) {
        start = o.getLong("start"); last = o.getLong("last"); km = o.getDouble("km")
        driveS = o.getDouble("driveS"); idleS = o.getDouble("idleS"); fuelL = o.getDouble("fuelL")
        maxSpeed = o.getInt("maxSpeed"); maxRpm = o.getInt("maxRpm"); maxCoolant = o.getInt("maxCoolant")
        maxAtf = o.getDouble("maxAtf"); maxPitch = o.getDouble("maxPitch"); maxRoll = o.getDouble("maxRoll")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("start", start).put("last", last).put("km", km).put("driveS", driveS).put("idleS", idleS)
        .put("fuelL", fuelL).put("maxSpeed", maxSpeed).put("maxRpm", maxRpm).put("maxCoolant", maxCoolant)
        .put("maxAtf", maxAtf).put("maxPitch", maxPitch).put("maxRoll", maxRoll)

    fun update(dtS: Double, speedKmh: Double, rpm: Int?, lph: Double?, coolant: Int?, atf: Double?, pitch: Double, roll: Double) {
        last = System.currentTimeMillis()
        km += speedKmh * dtS / 3600
        if (speedKmh > 2) driveS += dtS else if ((rpm ?: 0) > 400) idleS += dtS
        if (lph != null) fuelL += lph * dtS / 3600
        maxSpeed = maxOf(maxSpeed, speedKmh.toInt())
        rpm?.let { maxRpm = maxOf(maxRpm, it) }
        coolant?.let { maxCoolant = maxOf(maxCoolant, it) }
        atf?.let { maxAtf = maxOf(maxAtf, it) }
        if (speedKmh > 2) {
            if (abs(pitch) > abs(maxPitch)) maxPitch = pitch
            if (abs(roll) > abs(maxRoll)) maxRoll = roll
        }
        if (last - lastSave > 30_000) save()
    }

    fun save() {
        prefs.edit().putString("curTrip", toJson().toString()).apply()
        lastSave = System.currentTimeMillis()
    }

    /** The car switched off: file this trip in the history and start a fresh one. */
    fun finish() {
        history.add(toJson())
        prefs.edit().remove("curTrip").apply()
        start = System.currentTimeMillis(); last = start
        km = 0.0; driveS = 0.0; idleS = 0.0; fuelL = 0.0
        maxSpeed = 0; maxRpm = 0; maxCoolant = 0; maxAtf = 0.0; maxPitch = 0.0; maxRoll = 0.0
    }

    val avgSpeed get() = if (driveS > 60) km / (driveS / 3600) else 0.0
    val l100 get() = if (km > 2 && fuelL > 0) fuelL / km * 100 else null
}

/** Every finished trip, one JSON line each, kept on the phone. */
class TripHistory(private val file: File) {
    fun add(o: JSONObject) {
        if (o.optDouble("km", 0.0) < 0.3) return
        try { file.appendText(o.toString() + "\n") } catch (_: Exception) {}
    }

    fun all(): List<JSONObject> = try {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { try { JSONObject(it) } catch (_: Exception) { null } }
    } catch (_: Exception) { emptyList() }
}
