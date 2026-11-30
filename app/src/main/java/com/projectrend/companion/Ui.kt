package com.projectrend.companion

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Rend's default dark theme tokens (src/index.css :root), as literal colors because the app has no
 * theme switcher. Each name matches the desktop token it carries.
 */
object Tokens {
    val background = Color.rgb(0, 0, 0)
    val foreground = Color.rgb(250, 250, 250)
    val card = Color.rgb(12, 13, 16)
    val muted = Color.rgb(32, 33, 40)
    val mutedForeground = Color.rgb(161, 161, 170)
    val border = Color.rgb(32, 33, 40)
    val primary = Color.rgb(127, 54, 251)
    val primaryForeground = Color.rgb(250, 250, 250)
    val success = Color.rgb(0, 255, 170)
    val destructive = Color.rgb(239, 68, 68)
    val highlight = Color.rgb(56, 189, 248)
    /** Tailwind amber-500: the stale / attention state of the status dot and notices. */
    val amber = Color.rgb(245, 158, 11)
    /** The logo's gradient: indigo at the stem, lavender toward the white. Brand marks only. */
    val brandIndigo = Color.rgb(88, 76, 232)
    val brandLavender = Color.rgb(196, 190, 250)

    fun alpha(color: Int, a: Float): Int = Color.argb((a * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    /** System stand-ins for Geist and Geist Mono. Every figure is mono. */
    val sans: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val sansSemibold: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val mono: Typeface = Typeface.MONOSPACE
    val monoSemibold: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
}

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density
fun Context.dpi(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** The live status dot: solid core, and a ping ring only while something is updating right now. */
class StatusDot(context: Context) : View(context) {
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var animator: ValueAnimator? = null

    var color: Int = Tokens.mutedForeground
        set(v) { field = v; invalidate() }

    var live: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) startPing() else stopPing()
            invalidate()
        }

    private fun startPing() {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun stopPing() {
        animator?.cancel()
        animator = null
        phase = 0f
    }

    override fun onDetachedFromWindow() {
        stopPing()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (live && animator == null) startPing()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = context.dp(4f)
        if (live) {
            ring.color = Tokens.alpha(color, 0.75f * (1f - phase))
            canvas.drawCircle(cx, cy, r * (1f + phase), ring)
        }
        core.color = color
        canvas.drawCircle(cx, cy, r, core)
    }
}

/**
 * The readings runway: the last two hours on one track, a tick where each export was recorded and
 * a pulsing dot at now. A gap in the ticks is a stretch where the game wrote nothing or the app
 * could not read it. Time before this session started is a dashed track, not an empty one, so it
 * never reads as missed exports.
 */
class ReadingsRunway(context: Context) : View(context) {
    var windowMs: Long = 2 * 60 * 60 * 1000L
    var readings: List<Long> = emptyList()
        set(v) { field = v; invalidate() }
    var sessionStart: Long = 0
        set(v) { field = v; invalidate() }
    var now: Long = System.currentTimeMillis()
        set(v) { field = v; invalidate() }
    var live: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            if (v) start() else { pulse?.cancel(); pulse = null }
            invalidate()
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Tokens.alpha(Tokens.muted, 0.9f) }
    private val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Tokens.border
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1f)
        pathEffect = DashPathEffect(floatArrayOf(context.dp(3f), context.dp(3f)), 0f)
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Tokens.primary }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var pulse: ValueAnimator? = null

    private fun start() {
        pulse = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        pulse?.cancel()
        pulse = null
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (live && pulse == null) start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), context.dpi(28))
    }

    override fun onDraw(canvas: Canvas) {
        val pad = context.dp(6f)
        val left = pad
        val right = width - pad
        val cy = height / 2f
        val h = context.dp(6f)
        val from = now - windowMs
        fun x(t: Long) = left + (right - left) * ((t - from).toFloat() / windowMs).coerceIn(0f, 1f)

        val sessionX = if (sessionStart > 0) x(sessionStart) else right
        if (sessionX > left) {
            val p = Path().apply { moveTo(left, cy); lineTo(sessionX, cy) }
            canvas.drawPath(p, dashed)
        }
        canvas.drawRoundRect(RectF(sessionX, cy - h / 2, right, cy + h / 2), h / 2, h / 2, track)

        val tw = context.dp(2f)
        val th = context.dp(16f)
        for (t in readings) {
            if (t < from) continue
            val tx = x(t)
            canvas.drawRoundRect(RectF(tx - tw / 2, cy - th / 2, tx + tw / 2, cy + th / 2), tw / 2, tw / 2, tick)
        }

        val r = context.dp(4.5f)
        if (live) {
            dot.color = Tokens.alpha(Tokens.primary, 0.75f * (1f - phase))
            canvas.drawCircle(right, cy, r * (1f + phase), dot)
        }
        dot.color = if (live) Tokens.primary else Tokens.mutedForeground
        canvas.drawCircle(right, cy, r, dot)
    }
}

/**
 * The cover's accent wash: one radial gradient out of the top-left corner, in the live color.
 * A background drawable, so it takes the cover's size and never sets it.
 */
class AccentWash : Drawable() {
    private val paint = Paint()

    override fun onBoundsChange(bounds: Rect) {
        val radius = maxOf(bounds.width() * 1.2f, bounds.height() * 1.3f).coerceAtLeast(1f)
        paint.shader = RadialGradient(
            bounds.left.toFloat(), bounds.top.toFloat(), radius,
            intArrayOf(Tokens.alpha(Tokens.primary, 0.16f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f), Shader.TileMode.CLAMP,
        )
    }

    override fun draw(canvas: Canvas) {
        canvas.drawRect(bounds, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
