package tz.lc200.carcomputer

import android.content.Context
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceView
import com.google.android.filament.IndirectLight
import com.google.android.filament.utils.Manipulator
import com.google.android.filament.utils.ModelViewer
import com.google.android.filament.utils.Utils
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.cos
import kotlin.math.sin

/**
 * The 3D car in the middle of the screen. It leans and tilts with the real car
 * (pitch and roll from [Attitude]), and you can drag to look around it; it eases back after a while.
 */
class CarScene(private val ctx: Context, val surface: SurfaceView) : Choreographer.FrameCallback {
    companion object {
        init { Utils.init() }
        const val BUILT_IN = "car.glb"
        const val BUNDLED_LC200 = "lc200.glb"
        const val BUNDLED_CREDIT = "Toyota Land Cruiser 200 model by xray collection (Sketchfab), CC BY 4.0"

        /** Colours for the built-in car's body (sRGB). */
        val COLOURS = linkedMapOf(
            "White pearl" to floatArrayOf(0.93f, 0.93f, 0.91f),
            "Silver" to floatArrayOf(0.70f, 0.72f, 0.74f),
            "Grey" to floatArrayOf(0.40f, 0.42f, 0.44f),
            "Black" to floatArrayOf(0.05f, 0.05f, 0.055f),
            "Beige" to floatArrayOf(0.78f, 0.72f, 0.60f),
            "Dark blue" to floatArrayOf(0.10f, 0.16f, 0.30f),
            "Dark red" to floatArrayOf(0.42f, 0.06f, 0.07f),
        )

        fun hasAsset(ctx: Context, name: String) = try { ctx.assets.open(name).close(); true } catch (_: Exception) { false }
    }

    private val choreographer = Choreographer.getInstance()
    private val manipulator = Manipulator.Builder()
        .targetPosition(0f, 0f, 0f)
        .orbitHomePosition(2.6f, 1.15f, 3.1f)
        .viewport(1, 1)
        .build(Manipulator.Mode.ORBIT)
    private val viewer = ModelViewer(surface, manipulator = manipulator)
    private var running = false
    private var lastTouch = 0L
    private var frame = 0

    /** Angles to show, in degrees: nose up is positive pitch, left side down is positive roll. */
    var pitch = 0f
    var roll = 0f
    private var shownPitch = 0f
    private var shownRoll = 0f

    /** Extra turn for models that face another way (degrees), and a fix for models lying on their side. */
    var yawFix = 0f
    var standUp = false

    var loaded: String = ""
        private set

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { goHome(); return true }
    })

    init {
        // Soft light from all around, plus the viewer's sun (turned to shine from the front left).
        val e = viewer.engine
        viewer.scene.indirectLight = IndirectLight.Builder()
            .irradiance(1, floatArrayOf(1f, 1f, 1f))
            .intensity(32_000f)
            .build(e)
        val lm = e.lightManager
        val li = lm.getInstance(viewer.light)
        lm.setDirection(li, -0.45f, -0.75f, -0.5f)
        lm.setIntensity(li, 90_000f)
        setBackground(0.93f, 0.95f, 0.97f)
        surface.setOnTouchListener { v, ev ->
            lastTouch = System.currentTimeMillis()
            gestures.onTouchEvent(ev)
            viewer.onTouch(v, ev)
        }
    }

    /** Background colour (sRGB, 0..1) so the 3D view blends into the dashboard. */
    fun setBackground(r: Float, g: Float, b: Float) {
        fun lin(c: Float) = Math.pow(c.toDouble(), 2.2).toFloat()
        val opts = viewer.renderer.clearOptions
        opts.clear = true
        opts.clearColor = floatArrayOf(lin(r), lin(g), lin(b), 1f)
        viewer.renderer.clearOptions = opts
    }

    fun goHome() {
        manipulator.jumpToBookmark(manipulator.homeBookmark)
    }

    /** Loads the car: your own file if given, else the bundled Land Cruiser, else the built-in SUV. Returns the credit line. */
    fun load(custom: File?): String {
        val buf: ByteBuffer
        var credit = ""
        if (custom != null && custom.exists()) {
            buf = mapFile(custom)
            loaded = "custom"
        } else if (hasAsset(ctx, BUNDLED_LC200)) {
            buf = readAsset(BUNDLED_LC200)
            loaded = BUNDLED_LC200
            credit = BUNDLED_CREDIT
        } else {
            buf = readAsset(BUILT_IN)
            loaded = BUILT_IN
        }
        viewer.destroyModel()
        viewer.loadModelGlb(buf)
        applyTransform()
        return credit
    }

    /** Recolours the paint of the built-in models (material "Body"). Your own files keep their paint. */
    val canRecolour get() = loaded == BUILT_IN || loaded == BUNDLED_LC200

    fun setBodyColour(rgb: FloatArray) {
        if (!canRecolour) return
        val asset = viewer.asset ?: return
        try {
            for (mi in asset.instance.materialInstances) {
                if (mi.name == "Body") mi.setParameter(
                    "baseColorFactor", com.google.android.filament.Colors.RgbaType.SRGB, rgb[0], rgb[1], rgb[2], 1f,
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun readAsset(name: String): ByteBuffer {
        val bytes = ctx.assets.open(name).use { it.readBytes() }
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
    }

    private fun mapFile(f: File): ByteBuffer =
        RandomAccessFile(f, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }

    // ---- Frame loop ----

    fun resume() {
        if (running) return
        running = true
        choreographer.postFrameCallback(this)
    }

    fun pause() {
        running = false
        choreographer.removeFrameCallback(this)
    }

    fun destroy() {
        pause()
        try { viewer.destroyModel() } catch (_: Throwable) {}
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        choreographer.postFrameCallback(this)
        // 30 frames a second is plenty and keeps the phone cooler on the dash.
        if (frame++ % 2 == 1) return
        shownPitch += (pitch - shownPitch) * 0.15f
        shownRoll += (roll - shownRoll) * 0.15f
        if (lastTouch > 0 && System.currentTimeMillis() - lastTouch > 20_000) {
            lastTouch = 0
            goHome()
        }
        applyTransform()
        try { viewer.render(frameTimeNanos) } catch (_: Throwable) {}
    }

    /** Places the model: centred, sized to fit, turned to face forward, then tilted like the real car. */
    private fun applyTransform() {
        val asset = viewer.asset ?: return
        val box = asset.boundingBox
        val c = box.center
        val h = box.halfExtent
        val s = 1.9f / (2f * maxOf(h[0], h[1], h[2]).coerceAtLeast(1e-4f))
        // Applied right to left: centre, stand up, turn, scale, tilt.
        var m = M4.translate(-c[0], -c[1], -c[2])
        if (standUp) m = M4.mul(M4.rotX(-90f), m)
        m = M4.mul(M4.rotY(yawFix), m)
        m = M4.mul(M4.scale(s), m)
        // The car faces +Z; its right side is -X. Nose up = turn about X, left side down = turn about Z.
        m = M4.mul(M4.rotX(-shownPitch), m)
        m = M4.mul(M4.rotZ(-shownRoll), m)
        val tm = viewer.engine.transformManager
        tm.setTransform(tm.getInstance(asset.root), m)
    }
}

/** Tiny 4x4 matrix helpers, column-major like Filament expects. */
object M4 {
    fun identity() = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

    fun mul(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (col in 0..3) for (row in 0..3) {
            var v = 0f
            for (k in 0..3) v += a[k * 4 + row] * b[col * 4 + k]
            r[col * 4 + row] = v
        }
        return r
    }

    fun translate(x: Float, y: Float, z: Float) = identity().also { it[12] = x; it[13] = y; it[14] = z }
    fun scale(s: Float) = identity().also { it[0] = s; it[5] = s; it[10] = s }

    private fun rad(d: Float) = Math.toRadians(d.toDouble())

    fun rotX(d: Float): FloatArray {
        val c = cos(rad(d)).toFloat(); val s = sin(rad(d)).toFloat()
        return floatArrayOf(1f, 0f, 0f, 0f, 0f, c, s, 0f, 0f, -s, c, 0f, 0f, 0f, 0f, 1f)
    }

    fun rotY(d: Float): FloatArray {
        val c = cos(rad(d)).toFloat(); val s = sin(rad(d)).toFloat()
        return floatArrayOf(c, 0f, -s, 0f, 0f, 1f, 0f, 0f, s, 0f, c, 0f, 0f, 0f, 0f, 1f)
    }

    fun rotZ(d: Float): FloatArray {
        val c = cos(rad(d)).toFloat(); val s = sin(rad(d)).toFloat()
        return floatArrayOf(c, s, 0f, 0f, -s, c, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    }
}
