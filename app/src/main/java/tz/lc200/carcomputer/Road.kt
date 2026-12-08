package tz.lc200.carcomputer

import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.location.Location
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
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

/** Feels sharp up-and-down jolts with the phone's accelerometer. */
class BumpDetector(private val onBump: (Double) -> Unit) : SensorEventListener {
    private val g = DoubleArray(3)
    private var started = false
    private var last = 0L

    /** Jolt size (m/s²) that counts as a bump. Raise it if you get false alarms. */
    var threshold = 4.0

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0].toDouble()
        val ay = e.values[1].toDouble()
        val az = e.values[2].toDouble()
        if (!started) {
            g[0] = ax; g[1] = ay; g[2] = az
            started = true
            return
        }
        // Slowly track the direction of gravity, so the phone can sit at any angle.
        val k = 0.02
        g[0] += k * (ax - g[0]); g[1] += k * (ay - g[1]); g[2] += k * (az - g[2])
        val gm = sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2])
        if (gm < 5) return
        val vertical = (ax * g[0] + ay * g[1] + az * g[2]) / gm - gm
        val now = System.currentTimeMillis()
        if (abs(vertical) > threshold && now - last > 1500) {
            last = now
            onBump(abs(vertical))
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

data class Bump(val lat: Double, val lon: Double, var severity: Double, var hits: Int, var lastHit: Long) {
    fun key() = String.format(Locale.US, "%.5f,%.5f", lat, lon)
}

/** Your own bump map: every bump you hit, saved on the phone. */
class BumpStore(private val file: File) {
    val bumps = ArrayList<Bump>()

    init {
        if (file.exists()) {
            file.readLines().drop(1).forEach { line ->
                val p = line.split(',')
                if (p.size >= 5) {
                    val lat = p[0].toDoubleOrNull()
                    val lon = p[1].toDoubleOrNull()
                    if (lat != null && lon != null) {
                        bumps.add(Bump(lat, lon, p[2].toDoubleOrNull() ?: 0.0, p[3].toIntOrNull() ?: 1, p[4].toLongOrNull() ?: 0L))
                    }
                }
            }
        }
    }

    fun add(lat: Double, lon: Double, severity: Double): Bump {
        val now = System.currentTimeMillis()
        val near = bumps.firstOrNull { Geo.dist(lat, lon, it.lat, it.lon) < 25 }
        val b = if (near != null) {
            near.hits++
            near.severity = max(near.severity, severity)
            near.lastHit = now
            near
        } else {
            Bump(lat, lon, severity, 1, now).also { bumps.add(it) }
        }
        save()
        return b
    }

    fun nearestAhead(lat: Double, lon: Double, heading: Double, maxDist: Double): Pair<Bump, Double>? {
        var best: Pair<Bump, Double>? = null
        for (b in bumps) {
            val d = Geo.dist(lat, lon, b.lat, b.lon)
            if (d > maxDist || d < 15) continue
            if (!Geo.isAhead(lat, lon, heading, b.lat, b.lon)) continue
            if (best == null || d < best.second) best = Pair(b, d)
        }
        return best
    }

    fun save() {
        val text = buildString {
            append("lat,lon,severity,hits,last_hit\n")
            for (b in bumps) append(String.format(Locale.US, "%.6f,%.6f,%.1f,%d,%d\n", b.lat, b.lon, b.severity, b.hits, b.lastHit))
        }
        file.writeText(text)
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

    fun rangeKm(): Double = (tankL - usedL).coerceAtLeast(0.0) / avgL100() * 100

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
        writer.write("time_utc,lat,lon,gps_kmh,obd_kmh,rpm,coolant_c,volts,fuel_lph,fuel_trim\n")
    }

    fun write(loc: Location?, gpsKmh: Double, d: ObdData, lph: Double?) {
        fun f(v: Double?, n: Int) = if (v == null) "" else String.format(Locale.US, "%.${n}f", v)
        val row = listOf(
            timeFmt.format(Date()),
            f(loc?.latitude, 6), f(loc?.longitude, 6),
            f(gpsKmh, 1), d.speed?.toString() ?: "", d.rpm?.toString() ?: "",
            d.coolant?.toString() ?: "", f(d.volts, 1), f(lph, 2), f(d.totalTrim(), 1),
        ).joinToString(",")
        writer.write(row + "\n")
        if (++lines % 30 == 0) writer.flush()
    }

    fun close() {
        try { writer.flush(); writer.close() } catch (_: Exception) {}
    }
}
