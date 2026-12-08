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
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The app's palette: an instrument cluster that reads at night and in harsh sun. */
object Pal {
    val NIGHT = Color.parseColor("#0E1A24")     // background
    val PANEL = Color.parseColor("#16263A")     // tiles, buttons
    val TRACK = Color.parseColor("#1F3350")     // empty gauge track
    val INSTRUMENT = Color.parseColor("#CFE8FF") // readings
    val MUTED = Color.parseColor("#7F97AD")     // labels
    val TICK = Color.parseColor("#4C6680")
    val RPM = Color.parseColor("#5F86AD")
    val OK = Color.parseColor("#7BC67E")        // savanna green
    val CAUTION = Color.parseColor("#E0A94A")   // murram ochre
    val URGENT = Color.parseColor("#FF4D4D")    // signal red
    val INFO = Color.parseColor("#6FA8DC")

    val condensed: Typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    val condensedBold: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
}

private fun View.dp(v: Float) = v * resources.displayMetrics.density
private fun View.sp(v: Float) = v * resources.displayMetrics.scaledDensity

/** Rounded pill style for the bottom buttons. */
fun stylePill(b: Button) {
    val d = b.resources.displayMetrics.density
    b.background = GradientDrawable().apply {
        setColor(Pal.PANEL)
        cornerRadius = 12 * d
    }
    b.setTextColor(Pal.INSTRUMENT)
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
    private var statusColor = Pal.MUTED

    private val maxSpeed = 160f
    private val maxRpm = 6000f
    private val start = 135f
    private val sweep = 270f

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val oval = RectF()

    fun update(speedKmh: Float, rpmNow: Int?, statusText: String, statusOk: Boolean) {
        target = speedKmh.coerceAtLeast(0f)
        rpm = rpmNow
        status = statusText
        statusColor = if (statusOk) Pal.OK else Pal.CAUTION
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
        arcPaint.color = Color.parseColor("#1A2B3F")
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
        text.color = Color.parseColor("#5F7A94")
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
        arcPaint.color = if (shown >= 100f) Pal.CAUTION else Pal.INSTRUMENT
        oval.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(oval, start, sweep * (shown / maxSpeed).coerceIn(0.003f, 1f), false, arcPaint)

        // Digital speed
        text.typeface = Pal.condensedBold
        text.color = Color.WHITE
        text.textSize = r * 0.78f
        c.drawText(shown.toInt().toString(), cx, cy + text.textSize * 0.34f, text)
        text.typeface = Pal.condensed
        text.textSize = r * 0.14f
        text.color = Pal.MUTED
        c.drawText("km/h", cx, cy + r * 0.50f, text)
        text.color = Color.parseColor("#9FB4C7")
        c.drawText(rpm?.let { String.format("%,d rpm", it) } ?: "-- rpm", cx, cy + r * 0.68f, text)

        // Connection status at the bottom
        text.textSize = sp(12f)
        text.color = statusColor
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

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        p.style = Paint.Style.FILL
        p.color = Pal.PANEL
        rect.set(0f, 0f, w, h)
        c.drawRoundRect(rect, dp(10f), dp(10f), p)

        p.color = state
        rect.set(0f, dp(8f), dp(3f), h - dp(8f))
        c.drawRoundRect(rect, dp(2f), dp(2f), p)

        val left = dp(12f)
        p.typeface = Pal.condensed
        p.textSize = sp(11f)
        p.color = Pal.MUTED
        c.drawText(label, left, dp(6f) + p.textSize, p)

        val hasBar = bar != null
        val base = h - (if (hasBar) dp(13f) else dp(8f))
        p.typeface = Pal.condensedBold
        p.textSize = min(sp(22f), h * 0.42f)
        p.color = Pal.INSTRUMENT
        c.drawText(value, left, base, p)
        val vw = p.measureText(value)
        p.typeface = Pal.condensed
        p.textSize = sp(12f)
        p.color = Pal.MUTED
        if (left + vw + dp(3f) + p.measureText(unit) <= w - dp(6f)) {
            c.drawText(unit, left + vw + dp(3f), base, p)
        } else {
            p.textAlign = Paint.Align.RIGHT
            c.drawText(unit, w - dp(8f), dp(6f) + sp(11f), p)
            p.textAlign = Paint.Align.LEFT
        }

        bar?.let {
            val y = h - dp(8f)
            p.color = Color.parseColor("#22364D")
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
        p.color = Color.argb(245, 14, 26, 36)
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
        p.color = Color.WHITE
        c.drawText(fit(title, w - tx - dp(12f)), tx, h / 2 + dp(2f), p)
        p.typeface = Pal.condensed
        p.textSize = sp(17f)
        p.color = Color.parseColor("#9FB4C7")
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
        p.color = Pal.NIGHT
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
