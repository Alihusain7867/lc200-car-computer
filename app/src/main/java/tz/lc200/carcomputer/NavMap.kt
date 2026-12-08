package tz.lc200.carcomputer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.io.File

/**
 * The driving map: tilted 3D view, turned so the road ahead is "up", your vehicle near the bottom,
 * and bumps shown as red (yours) and orange (OpenStreetMap) dots.
 */
class NavMap(private val mapView: MapView) {
    private var map: MapLibreMap? = null
    private var style: Style? = null
    private var carSource: GeoJsonSource? = null
    private var bumpSource: GeoJsonSource? = null
    private var lastCar: Feature? = null
    private var lastBumps: FeatureCollection? = null
    private var destSource: GeoJsonSource? = null
    private var dest: Pair<Double, Double>? = null
    private var lastPos: Pair<Double, Double>? = null
    private var lastSpeed = 0.0

    /** True: north stays at the top and only the arrow turns. False: the map turns with you. */
    var northUp = false
    private var lastHeadingAt = 0L
    private var lastHeadingSent = Double.NaN

    /** Added to the automatic zoom by the + and − buttons. */
    var zoomOffset = 0.0
        private set
    private var mapFile: File? = null
    private var night = false

    /** Left part of the map hidden behind the side panel, in pixels. */
    var leftInset = 0

    /** False after you drag the map; the recenter button turns it back on. */
    var following = true
        private set
    var onFollowChanged: ((Boolean) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    /** Where the map is looking now, for the map check screen. */
    fun cameraText(): String {
        val c = map?.cameraPosition ?: return "Map not started"
        val t = c.target ?: return "Map not started"
        return String.format(java.util.Locale.US, "%.4f, %.4f at zoom %.1f", t.latitude, t.longitude, c.zoom)
    }

    /** What the map engine can see right now, for the map check screen. */
    fun diagnostics(): String {
        val m = map ?: return "Map engine not started"
        val st = style
        val sb = StringBuilder()
        sb.append("Style loaded: ").append(if (st != null && st.isFullyLoaded) "yes" else "no")
        sb.append("\nMap source: ").append(if (st?.getSource("openmaptiles") != null) "present" else "missing")
        val w = mapView.width.toFloat()
        val h = mapView.height.toFloat()
        val n = try { m.queryRenderedFeatures(android.graphics.RectF(0f, 0f, w, h)).size } catch (e: Exception) { -1 }
        sb.append("\nMap features on screen: ").append(n)
        return sb.toString()
    }

    /** Loads MapLibre's public demo map over the internet, to test that the engine draws at all. */
    fun showOnlineTest() {
        val m = map ?: return
        following = false
        onFollowChanged?.invoke(false)
        m.setStyle(Style.Builder().fromUri("https://demotiles.maplibre.org/style.json"))
        m.animateCamera(CameraUpdateFactory.newCameraPosition(
            CameraPosition.Builder().target(LatLng(-6.5, 35.0)).zoom(4.0).tilt(0.0).bearing(0.0).build()), 800)
    }

    fun reloadOffline() = applyStyle()

    fun showDarEsSalaam() {
        following = false
        onFollowChanged?.invoke(false)
        map?.animateCamera(CameraUpdateFactory.newCameraPosition(
            CameraPosition.Builder().target(LatLng(-6.8161, 39.2803)).zoom(14.0).tilt(45.0).bearing(0.0).build()), 1500)
    }

    fun start(file: File?, night: Boolean) {
        mapFile = file
        this.night = night
        mapView.addOnDidFailLoadingMapListener { msg -> onError?.invoke(msg) }
        mapView.getMapAsync { m ->
            map = m
            m.uiSettings.isCompassEnabled = false
            m.uiSettings.isLogoEnabled = false
            m.uiSettings.isTiltGesturesEnabled = true
            m.uiSettings.attributionGravity = Gravity.BOTTOM or Gravity.END
            m.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE && following) {
                    following = false
                    onFollowChanged?.invoke(false)
                }
            }
            m.cameraPosition = CameraPosition.Builder()
                .target(LatLng(-6.7924, 39.2083)) // Dar es Salaam until GPS locks
                .zoom(14.0).tilt(55.0).build()
            applyStyle()
        }
    }

    fun setMapFile(file: File?) {
        mapFile = file
        applyStyle()
    }

    fun setNight(n: Boolean) {
        if (n == night) return
        night = n
        applyStyle()
    }

    private fun applyStyle() {
        val m = map ?: return
        val path = mapFile?.takeIf { it.exists() }?.absolutePath
        m.setStyle(Style.Builder().fromJson(MapStyle.json(path, night))) { st ->
            style = st
            st.addImage("car", carIcon())
            st.addImage("pin", pinIcon())
            val dests = GeoJsonSource("dest", FeatureCollection.fromFeatures(emptyList()))
            st.addSource(dests)
            val cars = GeoJsonSource("car", FeatureCollection.fromFeatures(emptyList()))
            val bumps = GeoJsonSource("bumps", FeatureCollection.fromFeatures(emptyList()))
            st.addSource(bumps)
            st.addSource(cars)
            st.addLayer(
                CircleLayer("bump-dots", "bumps").withProperties(
                    PropertyFactory.circleColor(Expression.toColor(Expression.get("color"))),
                    PropertyFactory.circleRadius(
                        Expression.interpolate(Expression.linear(), Expression.zoom(),
                            Expression.stop(12, 3f), Expression.stop(17, 9f))
                    ),
                    PropertyFactory.circleStrokeColor(if (night) "#0E1A24" else "#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(2f),
                    PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
                )
            )
            st.addLayer(
                SymbolLayer("dest-pin", "dest").withProperties(
                    PropertyFactory.iconImage("pin"),
                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                )
            )
            st.addLayer(
                SymbolLayer("car-icon", "car").withProperties(
                    PropertyFactory.iconImage("car"),
                    PropertyFactory.iconRotate(Expression.get("bearing")),
                    PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                    PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                )
            )
            destSource = dests
            dest?.let { (la, lo) -> dests.setGeoJson(Feature.fromGeometry(Point.fromLngLat(lo, la))) }
            carSource = cars
            bumpSource = bumps
            lastCar?.let { cars.setGeoJson(it) }
            lastBumps?.let { bumps.setGeoJson(it) }
        }
    }

    /** A blue navigation arrow with a white edge, like the one in Google Maps. */
    private fun carIcon(): Bitmap {
        val d = mapView.resources.displayMetrics.density
        val s = (44 * d).toInt()
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.argb(60, 47, 111, 228)
        c.drawCircle(s / 2f, s / 2f, s / 2f, p)
        val path = Path().apply {
            moveTo(s * 0.5f, s * 0.14f)
            lineTo(s * 0.78f, s * 0.82f)
            lineTo(s * 0.5f, s * 0.66f)
            lineTo(s * 0.22f, s * 0.82f)
            close()
        }
        p.color = Color.WHITE
        p.style = Paint.Style.STROKE
        p.strokeWidth = 4 * d
        p.strokeJoin = Paint.Join.ROUND
        c.drawPath(path, p)
        p.style = Paint.Style.FILL
        p.color = Color.parseColor("#2F6FE4")
        c.drawPath(path, p)
        return bmp
    }

    /** Move the vehicle and, when following, glide the camera to keep the road ahead in view. */
    fun update(lat: Double, lon: Double, heading: Double?, speedKmh: Double) {
        val car = Feature.fromGeometry(Point.fromLngLat(lon, lat))
        car.addNumberProperty("bearing", heading ?: 0.0)
        lastPos = Pair(lat, lon)
        lastCar = car
        carSource?.setGeoJson(car)

        val m = map ?: return
        if (!following) return
        if (speedKmh >= 0) lastSpeed = speedKmh
        val sp = lastSpeed
        val zoom = when {
            sp > 90 -> 15.3
            sp > 50 -> 15.9
            sp > 20 -> 16.4
            else -> 16.8
        }
        val h = mapView.height.toDouble()
        val z = (zoom + zoomOffset).coerceIn(5.0, 19.0)
        val pos = CameraPosition.Builder()
            .target(LatLng(lat, lon))
            .zoom(z)
            .tilt(if (sp > 5) 58.0 else 45.0)
            .bearing(if (northUp) 0.0 else (heading ?: m.cameraPosition.bearing))
            // Push the vehicle low on screen (more road ahead) and clear of the side panel.
            .padding(leftInset.toDouble(), h * 0.42, 0.0, 0.0)
            .build()
        m.easeCamera(CameraUpdateFactory.newCameraPosition(pos), 900)
    }

    /**
     * Turn the arrow (and the map, unless north-up) to [heading] without moving the camera's position.
     * Used for the compass when stopped or before GPS locks. Limited to a few updates a second.
     */
    fun turnTo(heading: Double) {
        val now = System.currentTimeMillis()
        if (now - lastHeadingAt < 200) return
        if (!lastHeadingSent.isNaN() && angleDelta(heading, lastHeadingSent) < 2.0) return
        lastHeadingAt = now
        lastHeadingSent = heading
        val pos = lastPos
        if (pos != null) {
            val car = Feature.fromGeometry(Point.fromLngLat(pos.second, pos.first))
            car.addNumberProperty("bearing", heading)
            lastCar = car
            carSource?.setGeoJson(car)
        }
        val m = map ?: return
        if (following && !northUp) m.easeCamera(CameraUpdateFactory.bearingTo(heading), 250)
    }

    private fun angleDelta(a: Double, b: Double): Double {
        val d = Math.abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }

    /** + / − buttons: adjust the zoom but keep following. */
    fun zoomBy(delta: Double) {
        zoomOffset = (zoomOffset + delta).coerceIn(-8.0, 3.0)
        val m = map ?: return
        if (!following) {
            m.animateCamera(CameraUpdateFactory.zoomBy(delta), 300)
        } else {
            lastPos?.let { (la, lo) -> update(la, lo, m.cameraPosition.bearing, -1.0) }
        }
    }

    fun setDestination(lat: Double?, lon: Double?) {
        dest = if (lat != null && lon != null) Pair(lat, lon) else null
        val src = destSource ?: return
        if (dest == null) src.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        else src.setGeoJson(Feature.fromGeometry(Point.fromLngLat(lon!!, lat!!)))
    }

    /** Zoom out flat to show both you and the destination (or Tanzania-wide if no GPS yet). */
    fun overview() {
        val m = map ?: return
        val d = dest
        val me = lastPos
        following = false
        onFollowChanged?.invoke(false)
        if (d != null && me != null) {
            val b = LatLngBounds.Builder().include(LatLng(me.first, me.second)).include(LatLng(d.first, d.second)).build()
            val pad = (60 * mapView.resources.displayMetrics.density).toInt()
            m.animateCamera(CameraUpdateFactory.newLatLngBounds(b, leftInset + pad, pad * 2, pad * 2, pad), 1200)
            m.animateCamera(CameraUpdateFactory.tiltTo(0.0), 1200)
        } else if (me != null) {
            m.animateCamera(CameraUpdateFactory.newCameraPosition(
                CameraPosition.Builder().target(LatLng(me.first, me.second)).zoom(11.0).tilt(0.0).bearing(0.0).build()), 1200)
        }
    }

    /** A red map pin. */
    private fun pinIcon(): Bitmap {
        val d = mapView.resources.displayMetrics.density
        val w = (36 * d).toInt()
        val h = (48 * d).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val path = Path().apply {
            moveTo(w / 2f, h.toFloat())
            cubicTo(w * 0.1f, h * 0.55f, 0f, h * 0.42f, 0f, w / 2f)
            arcTo(0f, 0f, w.toFloat(), w.toFloat(), 180f, 180f, false)
            cubicTo(w.toFloat(), h * 0.42f, w * 0.9f, h * 0.55f, w / 2f, h.toFloat())
            close()
        }
        p.color = Color.parseColor("#E5383B")
        c.drawPath(path, p)
        p.color = Color.WHITE
        c.drawCircle(w / 2f, w / 2f, w * 0.18f, p)
        return bmp
    }

    fun recenter() {
        following = true
        onFollowChanged?.invoke(true)
    }

    /** Show bumps near you: [mine] are yours (red), [mapped] come from OpenStreetMap (orange). */
    fun setBumps(mine: List<Pair<Double, Double>>, mapped: List<Pair<Double, Double>>) {
        val features = ArrayList<Feature>()
        for ((lat, lon) in mapped) features.add(Feature.fromGeometry(Point.fromLngLat(lon, lat)).also { it.addStringProperty("color", "#F29900") })
        for ((lat, lon) in mine) features.add(Feature.fromGeometry(Point.fromLngLat(lon, lat)).also { it.addStringProperty("color", "#E5383B") })
        val fc = FeatureCollection.fromFeatures(features)
        lastBumps = fc
        bumpSource?.setGeoJson(fc)
    }

    fun setAttributionMargins(left: Int, bottom: Int, right: Int) {
        map?.uiSettings?.setAttributionMargins(left, 0, right, bottom)
    }
}
