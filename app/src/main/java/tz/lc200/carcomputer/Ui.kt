package tz.lc200.carcomputer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Button
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The app's palette. Light by day, dark at night; call [setNight] to switch, then redraw. */
object Pal {
    var night = false
        private set

    var BG = 0; var PANEL = 0; var TILE = 0; var TRACK = 0; var RING = 0
    var TEXT = 0; var STRONG = 0; var MUTED = 0; var TICK = 0; var RPM = 0; var ACCENT = 0
    var OK = 0; var CAUTION = 0; var URGENT = 0; var INFO = 0
    var ALERT_BG = 0; var ALERT_SUB = 0
    val SIGN_INK = Color.parseColor("#0F172A")

    // Kept for code that still uses the old names.
    val NIGHT get() = BG
    val INSTRUMENT get() = TEXT

    init { setNight(false) }

    fun setNight(n: Boolean) {
        night = n
        fun c(s: String) = Color.parseColor(s)
        if (!n) {
            BG = c("#EEF2F6"); PANEL = c("#FFFFFF"); TILE = c("#F2F5F9"); TRACK = c("#E3E8EF"); RING = c("#EDF1F6")
            TEXT = c("#1F2A37"); STRONG = c("#0F172A"); MUTED = c("#6B7785"); TICK = c("#A3AEBC"); RPM = c("#8FB3E8")
            ACCENT = c("#2F6FE4"); OK = c("#2E9E5B"); CAUTION = c("#D98E04"); URGENT = c("#E5383B"); INFO = c("#2F6FE4")
            ALERT_BG = Color.argb(248, 255, 255, 255); ALERT_SUB = c("#4B5563")
        } else {
            BG = c("#0E1A24"); PANEL = c("#132231"); TILE = c("#1A2C40"); TRACK = c("#22364D"); RING = c("#1A2B3F")
            TEXT = c("#CFE8FF"); STRONG = c("#FFFFFF"); MUTED = c("#7F97AD"); TICK = c("#4C6680"); RPM = c("#5F86AD")
            ACCENT = c("#8EC5FF"); OK = c("#7BC67E"); CAUTION = c("#E0A94A"); URGENT = c("#FF4D4D"); INFO = c("#6FA8DC")
            ALERT_BG = Color.argb(248, 14, 26, 36); ALERT_SUB = c("#9FB4C7")
        }
    }

    val condensed: Typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    val condensedBold: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
}

private fun View.dp(v: Float) = v * resources.displayMetrics.density
private fun View.sp(v: Float) = v * resources.displayMetrics.scaledDensity

/** Rounded pill style for the bottom buttons. */
fun stylePill(b: Button) {
    val d = b.resources.displayMetrics.density
    b.background = GradientDrawable().apply {
        setColor(Pal.TILE)
        cornerRadius = 12 * d
    }
    b.setTextColor(Pal.TEXT)
    b.typeface = Pal.condensed
    b.isAllCaps = false
    b.stateListAnimator = null
    b.minHeight = 0
    b.minimumHeight = 0
    b.setPadding((2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt())
}

/** The speed gauge: 270° arc, RPM as a thin outer ring, an ochre notch at the 50 km/h town limit. */
class GaugeView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private var target = 0f
    private var shown = 0f
    private var rpm: Int? = null
    private var status = "Connecting…"
    private var statusOk = false

    private val maxSpeed = 160f
    private val maxRpm = 6000f
    private val start = 135f
    private val sweep = 270f

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val oval = RectF()

    fun update(speedKmh: Float, rpmNow: Int?, statusText: String, ok: Boolean) {
        target = speedKmh.coerceAtLeast(0f)
        rpm = rpmNow
        status = statusText
        statusOk = ok
        postInvalidateOnAnimation()
    }

    private fun pt(cx: Float, cy: Float, r: Float, deg: Float): Pair<Float, Float> {
        val a = Math.toRadians(deg.toDouble())
        return Pair(cx + r * cos(a).toFloat(), cy + r * sin(a).toFloat())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        // As big as the column allows: arc on top, speed, rpm and status underneath.
        val r = min(w * 0.47f, (h - dp(22f)) / 1.92f)
        val cx = w / 2
        val cy = r * 1.18f + dp(4f)
        val band = r * 0.13f
        val outer = r + band * 1.1f

        // Ease the needle toward the real speed (like a number ticker), then stop redrawing.
        shown += (target - shown) * 0.2f
        if (abs(target - shown) < 0.3f) shown = target else postInvalidateOnAnimation()

        // Tracks
        arcPaint.strokeWidth = band
        arcPaint.color = Pal.TRACK
        oval.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(oval, start, sweep, false, arcPaint)
        arcPaint.strokeWidth = band * 0.25f
        arcPaint.color = Pal.RING
        oval.set(cx - outer, cy - outer, cx + outer, cy + outer)
        c.drawArc(oval, start, sweep, false, arcPaint)

        // RPM ring
        rpm?.let {
            arcPaint.color = Pal.RPM
            c.drawArc(oval, start, sweep * (it / maxRpm).coerceIn(0.002f, 1f), false, arcPaint)
        }

        // Ticks and numbers every 20 km/h
        text.typeface = Pal.condensed
        text.textSize = r * 0.11f
        text.color = Pal.TICK
        linePaint.color = Pal.TICK
        linePaint.strokeWidth = dp(1.5f)
        var s = 0
        while (s <= maxSpeed) {
            val d = start + sweep * s / maxSpeed
            val (x0, y0) = pt(cx, cy, r - band * 0.9f, d)
            val (x1, y1) = pt(cx, cy, r - band * 1.4f, d)
            c.drawLine(x0, y0, x1, y1, linePaint)
            val (tx, ty) = pt(cx, cy, r - band * 2.3f, d)
            c.drawText(s.toString(), tx, ty + text.textSize * 0.35f, text)
            s += 20
        }

        // Town limit notch at 50
        val d50 = start + sweep * 50f / maxSpeed
        val (n0x, n0y) = pt(cx, cy, r - band * 0.75f, d50)
        val (n1x, n1y) = pt(cx, cy, r + band * 0.75f, d50)
        linePaint.color = Pal.CAUTION
        linePaint.strokeWidth = dp(3f)
        c.drawLine(n0x, n0y, n1x, n1y, linePaint)

        // Speed arc
        arcPaint.strokeWidth = band
        arcPaint.color = if (shown >= 100f) Pal.CAUTION else Pal.ACCENT
        oval.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(oval, start, sweep * (shown / maxSpeed).coerceIn(0.003f, 1f), false, arcPaint)

        // Digital speed
        text.typeface = Pal.condensedBold
        text.color = Pal.STRONG
        text.textSize = r * 0.78f
        c.drawText(shown.toInt().toString(), cx, cy + text.textSize * 0.34f, text)
        text.typeface = Pal.condensed
        text.textSize = r * 0.14f
        text.color = Pal.MUTED
        c.drawText("km/h", cx, cy + r * 0.50f, text)
        text.color = Pal.MUTED
        c.drawText(rpm?.let { String.format("%,d rpm", it) } ?: "-- rpm", cx, cy + r * 0.68f, text)

        // Connection status at the bottom
        text.textSize = sp(12f)
        text.color = if (statusOk) Pal.OK else Pal.CAUTION
        c.drawText(status, cx, h - dp(6f), text)
    }
}

/** A small reading tile: label, big value, unit, a status strip on the left and an optional level bar. */
class TileView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var label = ""
    private var value = "--"
    private var unit = ""
    private var state = Pal.MUTED
    private var bar: Float? = null

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun set(value: String, unit: String, state: Int, bar: Float? = null) {
        if (value == this.value && unit == this.unit && state == this.state && bar == this.bar) return
        this.value = value
        this.unit = unit
        this.state = state
        this.bar = bar
        invalidate()
    }

    /** Cuts text with "…" so it fits in [room] pixels with the paint's current size. */
    private fun fit(t: String, room: Float): String {
        if (p.measureText(t) <= room) return t
        var n = t.length
        while (n > 1 && p.measureText(t.substring(0, n) + "…") > room) n--
        return t.substring(0, n).trimEnd() + "…"
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.style = Paint.Style.FILL
        p.color = Pal.TILE
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, dp(10f), dp(10f), p)

        p.color = state
        rect.set(0f, dp(8f), dp(3f), h - dp(8f))
        c.drawRoundRect(rect, dp(2f), dp(2f), p)

        val left = dp(12f)
        val room = w - left - dp(8f)
        p.typeface = Pal.condensed
        p.textSize = sp(11f)
        p.color = Pal.MUTED
        c.drawText(fit(label, room), left, dp(6f) + p.textSize, p)

        // Value and unit on one line. The value gets smaller (down to 55%) so the unit fits beside it;
        // if it still doesn't, the unit is shortened. Nothing is drawn on top of the label.
        val hasBar = bar != null
        val base = h - (if (hasBar) dp(13f) else dp(8f))
        p.typeface = Pal.condensed
        p.textSize = sp(12f)
        val gap = if (unit.isEmpty()) 0f else dp(4f)
        val uw = p.measureText(unit)
        p.typeface = Pal.condensedBold
        var size = min(sp(22f), h * 0.42f)
        p.textSize = size
        while (size > sp(12f) && p.measureText(value) + gap + uw > room) {
            size *= 0.92f
            p.textSize = size
        }
        p.color = Pal.STRONG
        val shownValue = fit(value, room)
        c.drawText(shownValue, left, base, p)
        val vw = p.measureText(shownValue)
        if (unit.isNotEmpty()) {
            p.typeface = Pal.condensed
            p.textSize = sp(12f)
            p.color = Pal.MUTED
            val ur = room - vw - gap
            if (ur > sp(10f)) c.drawText(fit(unit, ur), left + vw + gap, base, p)
        }

        bar?.let {
            val y = h - dp(8f)
            p.color = Pal.TRACK
            rect.set(left, y, w - dp(10f), y + dp(3f))
            c.drawRoundRect(rect, dp(2f), dp(2f), p)
            p.color = state
            rect.set(left, y, left + (w - dp(10f) - left) * it.coerceIn(0f, 1f), y + dp(3f))
            c.drawRoundRect(rect, dp(2f), dp(2f), p)
        }
    }
}

/** Alerts shaped like a road warning sign, with a light sweeping around the edge. */
class AlertBannerView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    enum class Icon { BUMP, ROUGH, TEMP, TOWN, BATTERY, ENGINE, SCHOOL, INFO }

    private var title = ""
    private var sub = ""
    private var accent = Pal.URGENT
    private var icon = Icon.INFO
    private var angle = 0f

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()
    private val matrix = Matrix()
    private val hide = Runnable { visibility = GONE; spin.cancel() }
    private val spin = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    fun show(title: String, sub: String, accent: Int, icon: Icon, millis: Long = 5000) {
        this.title = title
        this.sub = sub
        this.accent = accent
        this.icon = icon
        visibility = VISIBLE
        if (!spin.isRunning) spin.start()
        removeCallbacks(hide)
        postDelayed(hide, millis)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(88f).toInt())
    }

    override fun onDetachedFromWindow() {
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val rad = dp(14f)

        p.shader = null
        p.style = Paint.Style.FILL
        if (!Pal.night) {
            p.color = Color.argb(40, 15, 23, 42)
            rect.set(0f, dp(3f), w, h)
            c.drawRoundRect(rect, rad, rad, p)
        }
        p.color = Pal.ALERT_BG
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, rad, rad, p)

        // Sweeping border light
        val clear = Color.TRANSPARENT
        val sg = SweepGradient(w / 2, h / 2, intArrayOf(clear, clear, accent, clear), floatArrayOf(0f, 0.7f, 0.85f, 1f))
        matrix.setRotate(angle, w / 2, h / 2)
        sg.setLocalMatrix(matrix)
        p.shader = sg
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(3f)
        rect.set(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f))
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null

        // Warning-sign triangle
        val sx = dp(16f)
        val sy = dp(14f)
        val sw = dp(64f)
        val sh = dp(58f)
        path.reset()
        path.moveTo(sx + sw / 2, sy)
        path.lineTo(sx + sw, sy + sh)
        path.lineTo(sx, sy + sh)
        path.close()
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        c.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = dp(5f)
        p.color = accent
        c.drawPath(path, p)
        drawIcon(c, sx, sy, sw, sh)

        // Text
        p.style = Paint.Style.FILL
        val tx = sx + sw + dp(16f)
        p.typeface = Pal.condensedBold
        p.textSize = sp(28f)
        p.color = Pal.STRONG
        c.drawText(fit(title, w - tx - dp(12f)), tx, h / 2 + dp(2f), p)
        p.typeface = Pal.condensed
        p.textSize = sp(17f)
        p.color = Pal.ALERT_SUB
        c.drawText(fit(sub, w - tx - dp(12f)), tx, h / 2 + sp(24f), p)
    }

    /** Shorten text with an ellipsis if it is wider than [maxW] at the current paint size. */
    private fun fit(t: String, maxW: Float): String {
        if (p.measureText(t) <= maxW) return t
        var n = t.length
        while (n > 1 && p.measureText(t.substring(0, n) + "…") > maxW) n--
        return t.substring(0, n) + "…"
    }

    private fun drawIcon(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(3.5f)
        p.strokeCap = Paint.Cap.ROUND
        p.color = Pal.SIGN_INK
        val b = y + h - dp(6f)
        path.reset()
        when (icon) {
            Icon.BUMP -> {
                path.moveTo(x + w * 0.24f, b); path.quadTo(x + w / 2, b - h * 0.45f, x + w * 0.76f, b)
            }
            Icon.ROUGH -> {
                path.moveTo(x + w * 0.22f, b); path.lineTo(x + w * 0.35f, b - h * 0.2f); path.lineTo(x + w * 0.45f, b - h * 0.05f)
                path.lineTo(x + w * 0.57f, b - h * 0.28f); path.lineTo(x + w * 0.66f, b - h * 0.08f); path.lineTo(x + w * 0.78f, b - h * 0.18f)
            }
            Icon.TEMP -> {
                path.moveTo(x + w / 2, b - h * 0.42f); path.lineTo(x + w / 2, b - h * 0.08f)
                path.moveTo(x + w * 0.38f, b); path.lineTo(x + w * 0.62f, b)
            }
            Icon.TOWN -> {
                path.moveTo(x + w * 0.32f, b); path.lineTo(x + w * 0.32f, b - h * 0.22f); path.lineTo(x + w / 2, b - h * 0.36f)
                path.lineTo(x + w * 0.68f, b - h * 0.22f); path.lineTo(x + w * 0.68f, b); path.close()
            }
            Icon.BATTERY -> {
                path.addRect(x + w * 0.3f, b - h * 0.26f, x + w * 0.7f, b, Path.Direction.CW)
                path.moveTo(x + w * 0.42f, b - h * 0.3f); path.lineTo(x + w * 0.42f, b - h * 0.26f)
                path.moveTo(x + w * 0.58f, b - h * 0.3f); path.lineTo(x + w * 0.58f, b - h * 0.26f)
            }
            Icon.SCHOOL -> {
                path.moveTo(x + w * 0.42f, b); path.lineTo(x + w * 0.42f, b - h * 0.2f)
                path.moveTo(x + w * 0.58f, b); path.lineTo(x + w * 0.58f, b - h * 0.2f)
                path.addCircle(x + w * 0.42f, b - h * 0.3f, dp(3f), Path.Direction.CW)
                path.addCircle(x + w * 0.58f, b - h * 0.3f, dp(3f), Path.Direction.CW)
            }
            Icon.ENGINE, Icon.INFO -> {
                path.moveTo(x + w / 2, b - h * 0.42f); path.lineTo(x + w / 2, b - h * 0.14f)
                path.addCircle(x + w / 2, b - h * 0.02f, dp(2f), Path.Direction.CW)
            }
        }
        c.drawPath(path, p)
    }
}

/** Round floating button with a drawn icon (recenter, bump, menu). */
class RoundButton @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    enum class Icon { RECENTER, BUMP, MENU, SEARCH, PLUS, MINUS }

    var icon = Icon.MENU
    var primary = false
    var badge = false
        set(v) { field = v; invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    init {
        isClickable = true
        isFocusable = true
        elevation = dp(6f)
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2
        val cy = h / 2
        val r = min(w, h) / 2
        p.style = Paint.Style.FILL
        p.color = if (primary) Pal.ACCENT else Pal.PANEL
        if (isPressed) p.alpha = 200
        c.drawCircle(cx, cy, r, p)
        p.alpha = 255

        val ink = if (primary) (if (Pal.night) Pal.SIGN_INK else Color.WHITE) else Pal.ACCENT
        p.color = ink
        p.style = Paint.Style.STROKE
        p.strokeWidth = r * 0.11f
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        path.reset()
        when (icon) {
            Icon.RECENTER -> {
                // Navigation arrow
                path.moveTo(cx, cy - r * 0.45f)
                path.lineTo(cx + r * 0.34f, cy + r * 0.38f)
                path.lineTo(cx, cy + r * 0.18f)
                path.lineTo(cx - r * 0.34f, cy + r * 0.38f)
                path.close()
                p.style = Paint.Style.FILL
            }
            Icon.BUMP -> {
                // Bump with a plus: "mark a bump here"
                path.moveTo(cx - r * 0.5f, cy + r * 0.3f)
                path.quadTo(cx - r * 0.1f, cy - r * 0.35f, cx + r * 0.3f, cy + r * 0.3f)
                path.moveTo(cx + r * 0.38f, cy - r * 0.48f)
                path.lineTo(cx + r * 0.38f, cy - r * 0.12f)
                path.moveTo(cx + r * 0.2f, cy - r * 0.3f)
                path.lineTo(cx + r * 0.56f, cy - r * 0.3f)
            }
            Icon.SEARCH -> {
                path.addCircle(cx - r * 0.08f, cy - r * 0.08f, r * 0.3f, Path.Direction.CW)
                path.moveTo(cx + r * 0.14f, cy + r * 0.14f)
                path.lineTo(cx + r * 0.42f, cy + r * 0.42f)
            }
            Icon.PLUS -> {
                path.moveTo(cx - r * 0.36f, cy); path.lineTo(cx + r * 0.36f, cy)
                path.moveTo(cx, cy - r * 0.36f); path.lineTo(cx, cy + r * 0.36f)
            }
            Icon.MINUS -> {
                path.moveTo(cx - r * 0.36f, cy); path.lineTo(cx + r * 0.36f, cy)
            }
            Icon.MENU -> {
                for (k in -1..1) {
                    path.moveTo(cx - r * 0.38f, cy + k * r * 0.26f)
                    path.lineTo(cx + r * 0.38f, cy + k * r * 0.26f)
                }
            }
        }
        c.drawPath(path, p)

        if (badge) {
            p.style = Paint.Style.FILL
            p.color = Pal.URGENT
            c.drawCircle(cx + r * 0.62f, cy - r * 0.62f, r * 0.2f, p)
        }
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }
}

/** One rounded control with + on top and − below, like Google Maps. */
class ZoomPillView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var onZoom: ((Double) -> Unit)? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var pressedHalf = 0 // 1 = top, -1 = bottom

    init {
        isClickable = true
        elevation = dp(6f)
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.width / 2f)
            }
        }
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        val top = e.y < height / 2f
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { pressedHalf = if (top) 1 else -1; invalidate() }
            android.view.MotionEvent.ACTION_UP -> {
                if (pressedHalf != 0) onZoom?.invoke(if (top) 1.0 else -1.0)
                pressedHalf = 0; invalidate(); performClick()
            }
            android.view.MotionEvent.ACTION_CANCEL -> { pressedHalf = 0; invalidate() }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.style = Paint.Style.FILL
        p.color = Pal.PANEL
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, w / 2, w / 2, p)
        if (pressedHalf != 0) {
            p.color = Pal.TILE
            c.save()
            c.clipRect(0f, if (pressedHalf == 1) 0f else h / 2, w, if (pressedHalf == 1) h / 2 else h)
            c.drawRoundRect(rect, w / 2, w / 2, p)
            c.restore()
        }
        p.color = Pal.TRACK
        p.strokeWidth = dp(1.5f)
        c.drawLine(w * 0.25f, h / 2, w * 0.75f, h / 2, p)
        p.color = Pal.ACCENT
        p.strokeWidth = dp(3f)
        p.strokeCap = Paint.Cap.ROUND
        val s = w * 0.2f
        val cy1 = h * 0.25f
        val cy2 = h * 0.75f
        c.drawLine(w / 2 - s, cy1, w / 2 + s, cy1, p)
        c.drawLine(w / 2, cy1 - s, w / 2, cy1 + s, p)
        c.drawLine(w / 2 - s, cy2, w / 2 + s, cy2, p)
    }
}

/**
 * Draws the car's angles on top of the 3D car: dashed level lines and the car's own lines,
 * with an arc and the number of degrees between them. Nose up/down along the side,
 * leaning left/right across the front.
 */
class AngleOverlay(ctx: android.content.Context) : View(ctx) {
    var geom: CarScene.AngleGeom? = null
    var pitch = 0.0
    var roll = 0.0
    var gForward = 0.0
    var gSide = 0.0

    private val dash = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val label = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Pal.condensedBold
        textAlign = android.graphics.Paint.Align.CENTER
    }
    private val pill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val path = android.graphics.Path()

    private fun colourFor(v: Double, warn: Double, bad: Double) =
        if (kotlin.math.abs(v) >= bad) Pal.URGENT else if (kotlin.math.abs(v) >= warn) Pal.CAUTION else Pal.ACCENT

    override fun onDraw(c: android.graphics.Canvas) {
        val g = geom ?: return
        val d = resources.displayMetrics.density
        dash.strokeWidth = 1.5f * d
        dash.color = Pal.MUTED
        dash.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f)
        line.strokeWidth = 3f * d
        label.textSize = 17f * d
        // Compass ring on the ground, with N E S W turned to the real directions
        if (g.ring.size > 1) {
            path.reset()
            path.moveTo(g.ring[0][0], g.ring[0][1])
            for (pt in g.ring.drop(1)) path.lineTo(pt[0], pt[1])
            dash.pathEffect = null
            dash.alpha = 110
            c.drawPath(path, dash)
            for ((a, b) in g.ticks) c.drawLine(a[0], a[1], b[0], b[1], dash)
            dash.alpha = 255
            dash.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f)
            label.textSize = 12f * d
            for ((name, pt) in g.compass) {
                label.color = if (name == "N") Pal.URGENT else Pal.MUTED
                c.drawText(name, pt[0], pt[1] + 4 * d, label)
            }
        }
        // Speeding up / braking / cornering arrow from the car's centre on the ground
        val gTotal = Math.hypot(gForward, gSide)
        if (gTotal > 0.05) {
            val col = if (gTotal > 0.5) Pal.URGENT else if (gTotal > 0.3) Pal.CAUTION else Pal.ACCENT
            arrow(c, g.gFrom, g.gTo, col, d)
            label.textSize = 12f * d
            label.color = col
            val txt = String.format(java.util.Locale.US, "%.2f g", gTotal)
            c.drawText(txt, g.gTo[0], g.gTo[1] - 8 * d, label)
        }
        // The trip's steepest angles: faint dotted lines
        dash.alpha = 140
        dash.pathEffect = android.graphics.DashPathEffect(floatArrayOf(2 * d, 4 * d), 0f)
        c.drawLine(g.pitchMax.first[0], g.pitchMax.first[1], g.pitchMax.second[0], g.pitchMax.second[1], dash)
        c.drawLine(g.rollMax.first[0], g.rollMax.first[1], g.rollMax.second[0], g.rollMax.second[1], dash)
        dash.alpha = 255
        dash.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f)
        label.textSize = 17f * d
        draw(c, g.pitchLevel, g.pitchCar, g.pitchArc, pitch, colourFor(pitch, 25.0, 35.0), d, true)
        draw(c, g.rollLevel, g.rollCar, g.rollArc, roll, colourFor(roll, 20.0, 30.0), d, false)
    }

    private fun arrow(c: android.graphics.Canvas, a: FloatArray, b: FloatArray, colour: Int, d: Float) {
        line.color = colour
        line.alpha = 220
        line.strokeWidth = 3f * d
        c.drawLine(a[0], a[1], b[0], b[1], line)
        val ang = Math.atan2((b[1] - a[1]).toDouble(), (b[0] - a[0]).toDouble())
        val hl = 9 * d
        for (s in listOf(2.6, -2.6)) {
            c.drawLine(b[0], b[1], (b[0] + hl * Math.cos(ang + s)).toFloat(), (b[1] + hl * Math.sin(ang + s)).toFloat(), line)
        }
    }

    private fun draw(
        c: android.graphics.Canvas, level: Pair<FloatArray, FloatArray>, car: Pair<FloatArray, FloatArray>,
        arc: List<FloatArray>, deg: Double, colour: Int, d: Float, slope: Boolean,
    ) {
        c.drawLine(level.first[0], level.first[1], level.second[0], level.second[1], dash)
        line.color = colour
        line.alpha = 230
        c.drawLine(car.first[0], car.first[1], car.second[0], car.second[1], line)
        if (arc.size > 1 && kotlin.math.abs(deg) >= 1) {
            path.reset()
            path.moveTo(arc[0][0], arc[0][1])
            for (p in arc.drop(1)) path.lineTo(p[0], p[1])
            line.alpha = 160
            line.strokeWidth = 2f * d
            c.drawPath(path, line)
            line.strokeWidth = 3f * d
        }
        // The number sits just past the end of the arc, on a small pill so it reads over the car.
        val end = arc.lastOrNull() ?: car.second
        val dx = car.second[0] - level.first[0]
        val dy = car.second[1] - level.first[1]
        val l = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val x = end[0] + dx / l * 26 * d
        val y = end[1] + dy / l * 26 * d
        val a = kotlin.math.abs(deg)
        val text = "${a.roundToInt()}°"
        // Under the degrees: the slope as a percentage (nose), or which side is lower (lean)
        val sub = if (slope) "${(Math.tan(Math.toRadians(a)) * 100).roundToInt()}%"
            else if (a < 1) "" else if (deg > 0) "left low" else "right low"
        val tw = maxOf(label.measureText(text), label.measureText(sub) * 0.65f)
        pill.color = Pal.PANEL
        pill.alpha = 235
        val bottom = if (sub.isEmpty()) 9 * d else 22 * d
        c.drawRoundRect(x - tw / 2 - 7 * d, y - 13 * d, x + tw / 2 + 7 * d, y + bottom, 11 * d, 11 * d, pill)
        label.color = if (colour == Pal.ACCENT) Pal.STRONG else colour
        c.drawText(text, x, y + 3 * d, label)
        if (sub.isNotEmpty()) {
            val big = label.textSize
            label.textSize = big * 0.62f
            label.color = Pal.MUTED
            c.drawText(sub, x, y + 17 * d, label)
            label.textSize = big
        }
    }
}
