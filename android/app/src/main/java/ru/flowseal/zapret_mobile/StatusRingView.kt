package ru.flowseal.zapret_mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import androidx.annotation.AttrRes

/**
 * Circular connect/disconnect control in the visual language of amnezia-client:
 * a dark disc with a glowing ring.
 *
 * - OFF: dim grey full ring
 * - CONNECTING: sweeping amber arc + soft glow
 * - ON: full amber ring + soft glow
 */
class StatusRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Style { OFF, CONNECTING, ON }

    var style: Style = Style.OFF
        set(value) {
            if (field != value) {
                field = value
                if (value == Style.CONNECTING) startAnimation() else stopAnimation()
                invalidate()
            }
        }

    private var sweep = 0f
    private val density: Float = resources.displayMetrics.density
    private val animHandler = Handler(Looper.getMainLooper())
    private val animRunnable = object : Runnable {
        override fun run() {
            sweep = (sweep + 6f) % 360f
            invalidate()
            animHandler.postDelayed(this, 33L)
        }
    }

    private fun startAnimation() {
        stopAnimation()
        sweep = 100f
        animHandler.post(animRunnable)
    }

    private fun stopAnimation() {
        animHandler.removeCallbacks(animRunnable)
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = (240 * density).toInt()
        val parentWidth = MeasureSpec.getSize(widthMeasureSpec)
        val size = minOf(defaultSize, parentWidth).coerceAtLeast((160 * density).toInt())
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val pad = 18f * density
        val radius = minOf(width, height) / 2f - pad
        if (radius <= 0f) return

        val accent = Color.parseColor("#FDBA74")
        val accentGlow = Color.parseColor("#FBB751")
        val gray = Color.parseColor("#52525B")
        val grayTrack = Color.parseColor("#2A2A30")

        val ringThickness = 7f * density

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Soft radial glow behind the ring (ON / CONNECTING)
        if (style != Style.OFF) {
            val glowRadius = radius + 34f * density
            paint.shader = RadialGradient(
                cx, cy, glowRadius,
                Color.argb(96, Color.red(accentGlow), Color.green(accentGlow), Color.blue(accentGlow)),
                Color.argb(0, Color.red(accentGlow), Color.green(accentGlow), Color.blue(accentGlow)),
                Shader.TileMode.CLAMP
            )
            paint.style = Paint.Style.FILL
            paint.strokeWidth = 0f
            canvas.drawCircle(cx, cy, glowRadius, paint)
            paint.shader = null
        }

        // Dark disc with a subtle vertical gradient
        val discRadius = radius - ringThickness - 2f * density
        if (discRadius > 0f) {
            paint.shader = android.graphics.LinearGradient(
                cx, cy - discRadius, cx, cy + discRadius,
                intArrayOf(Color.parseColor("#1E1E23"), Color.parseColor("#17171A")),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, discRadius, paint)
            paint.shader = null
        }

        // Track ring (always)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.BUTT
        paint.strokeWidth = ringThickness
        paint.color = grayTrack
        canvas.drawCircle(cx, cy, radius, paint)

        // Progress arc
        paint.strokeCap = Paint.Cap.ROUND
        if (style == Style.OFF) {
            paint.color = gray
            paint.strokeWidth = ringThickness * 0.55f
            canvas.drawCircle(cx, cy, radius, paint)
        } else {
            paint.color = accent
            paint.strokeWidth = ringThickness
            val startAngle = if (style == Style.ON) 100f else sweep
            val arcSweep = if (style == Style.ON) 360f else 160f
            canvas.drawArc(
                RectF(cx - radius, cy - radius, cx + radius, cy + radius),
                startAngle, arcSweep, false, paint
            )
        }
    }
}
