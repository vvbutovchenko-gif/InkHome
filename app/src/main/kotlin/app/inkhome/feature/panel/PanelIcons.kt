package app.inkhome.feature.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import kotlin.math.roundToInt

internal object PanelColors {
    const val WHITE: Int = Color.WHITE
    const val INK: Int = 0xFF111111.toInt()
    const val BORDER: Int = 0xFF222222.toInt()
    const val MUTED: Int = 0xFF767676.toInt()
    const val MUTED_BORDER: Int = 0xFF9A9A9A.toInt()
    const val DIALOG_SCRIM: Int = 0xCCFFFFFF.toInt()
    const val FEEDBACK_BG: Int = 0xFFF2F2F2.toInt()
}

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.dpF(value: Float): Float = value * resources.displayMetrics.density

internal fun roundedBoxDrawable(
    context: Context,
    fillColor: Int = PanelColors.WHITE,
    strokeColor: Int = PanelColors.BORDER,
    strokeDp: Float = 1.5f,
    radiusDp: Float = 14f
): GradientDrawable = GradientDrawable().apply {
    setColor(fillColor)
    setStroke(context.dpF(strokeDp).roundToInt().coerceAtLeast(1), strokeColor)
    cornerRadius = context.dpF(radiusDp)
}

internal enum class PanelIconKind {
    HOME,
    BACK,
    REFRESH,
    LIGHT,
    RECENTS,
    SETTINGS,
    WIFI,
    WALLPAPER,
    CHEVRON_UP
}

/**
 * Crisp monochrome vector drawables matching the InkHome-v03.png stroke geometry
 * on a 24x24 virtual canvas without requiring external XML assets.
 */
internal class PanelIconDrawable(
    private val kind: PanelIconKind,
    private val sizePx: Int,
    color: Int = PanelColors.INK
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    fun setInkColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
        val h = b.height().toFloat().takeIf { it > 0f } ?: sizePx.toFloat()
        val scale = minOf(w, h) / 24f
        val dx = b.left + (w - 24f * scale) / 2f
        val dy = b.top + (h - 24f * scale) / 2f

        // Canvas is scaled by `scale` below, so strokeWidth stays in the 24x24 virtual grid (matching HomeGlyph).
        paint.strokeWidth = 1.7f

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        when (kind) {
            PanelIconKind.HOME -> drawHome(canvas)
            PanelIconKind.BACK -> drawBack(canvas)
            PanelIconKind.REFRESH -> drawRefresh(canvas)
            PanelIconKind.LIGHT -> drawLight(canvas)
            PanelIconKind.RECENTS -> drawRecents(canvas)
            PanelIconKind.SETTINGS -> drawSettings(canvas)
            PanelIconKind.WIFI -> drawWifi(canvas)
            PanelIconKind.WALLPAPER -> drawWallpaper(canvas)
            PanelIconKind.CHEVRON_UP -> drawChevronUp(canvas)
        }
        canvas.restore()
    }

    private fun drawHome(canvas: Canvas) {
        val roof = Path().apply {
            moveTo(2f, 11f)
            lineTo(12f, 3f)
            lineTo(22f, 11f)
        }
        val body = Path().apply {
            moveTo(5f, 10f)
            lineTo(5f, 21f)
            lineTo(10f, 21f)
            lineTo(10f, 14f)
            lineTo(14f, 14f)
            lineTo(14f, 21f)
            lineTo(19f, 21f)
            lineTo(19f, 10f)
        }
        canvas.drawPath(roof, paint)
        canvas.drawPath(body, paint)
    }

    private fun drawBack(canvas: Canvas) {
        canvas.drawLine(21f, 12f, 3f, 12f, paint)
        val head = Path().apply {
            moveTo(11f, 4f)
            lineTo(3f, 12f)
            lineTo(11f, 20f)
        }
        canvas.drawPath(head, paint)
    }

    private fun drawRefresh(canvas: Canvas) {
        val arrow = Path().apply {
            moveTo(20f, 5f)
            lineTo(20f, 11f)
            lineTo(14f, 11f)
        }
        canvas.drawPath(arrow, paint)
        val oval = RectF(4f, 4f, 20f, 20f)
        canvas.drawArc(oval, 35f, 305f, false, paint)
    }

    private fun drawLight(canvas: Canvas) {
        val bulb = Path().apply {
            moveTo(9f, 17f)
            cubicTo(9f, 14f, 5f, 13f, 5f, 8f)
            arcTo(RectF(5f, 1f, 19f, 15f), 180f, 180f, false)
            cubicTo(19f, 13f, 15f, 14f, 15f, 17f)
            close()
        }
        canvas.drawPath(bulb, paint)
        canvas.drawLine(9f, 20f, 15f, 20f, paint)
        canvas.drawLine(11f, 23f, 13f, 23f, paint)
        canvas.drawLine(12f, 16f, 12f, 10f, paint)
        canvas.drawLine(12f, 10f, 9f, 7f, paint)
        canvas.drawLine(12f, 10f, 15f, 7f, paint)
    }

    private fun drawRecents(canvas: Canvas) {
        canvas.drawRect(8f, 8f, 21f, 21f, paint)
        val back = Path().apply {
            moveTo(4f, 16f)
            lineTo(3f, 16f)
            lineTo(3f, 3f)
            lineTo(16f, 3f)
            lineTo(16f, 4f)
        }
        canvas.drawPath(back, paint)
    }

    private fun drawSettings(canvas: Canvas) {
        val teeth = 6
        val rOuter = 9.9f
        val rRoot = 7.1f
        val path = Path()
        for (i in 0 until teeth) {
            val baseDeg = i * 60.0 - 90.0
            val pts = listOf(
                rRoot to (baseDeg - 16.0),
                rOuter to (baseDeg - 9.5),
                rOuter to (baseDeg + 9.5),
                rRoot to (baseDeg + 16.0),
                rRoot to (baseDeg + 30.0)
            )
            for ((idx, pair) in pts.withIndex()) {
                val rad = Math.toRadians(pair.second)
                val x = (12.0 + pair.first * Math.cos(rad)).toFloat()
                val y = (12.0 + pair.first * Math.sin(rad)).toFloat()
                if (i == 0 && idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
        }
        path.close()
        canvas.drawPath(path, paint)
        canvas.drawCircle(12f, 12f, 3.1f, paint)
    }

    private fun drawWifi(canvas: Canvas) {
        val arc1 = Path().apply {
            moveTo(2f, 8f)
            quadTo(12f, -1f, 22f, 8f)
        }
        val arc2 = Path().apply {
            moveTo(5f, 12f)
            quadTo(12f, 5f, 19f, 12f)
        }
        val arc3 = Path().apply {
            moveTo(8f, 16f)
            quadTo(12f, 12f, 16f, 16f)
        }
        canvas.drawPath(arc1, paint)
        canvas.drawPath(arc2, paint)
        canvas.drawPath(arc3, paint)
        canvas.drawPoint(12f, 20f, paint)
    }

    private fun drawWallpaper(canvas: Canvas) {
        canvas.drawRect(3f, 3f, 21f, 21f, paint)
        val hill = Path().apply {
            moveTo(4f, 18f)
            lineTo(11f, 11f)
            lineTo(15f, 15f)
            lineTo(18f, 12f)
            lineTo(21f, 15f)
        }
        canvas.drawPath(hill, paint)
        canvas.drawCircle(8.5f, 7.5f, 1.2f, paint)
    }

    private fun drawChevronUp(canvas: Canvas) {
        val chevron = Path().apply {
            moveTo(6f, 15f)
            lineTo(12f, 9f)
            lineTo(18f, 15f)
        }
        canvas.drawPath(chevron, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class BatteryIconDrawable(
    private val widthPx: Int,
    private val heightPx: Int
) : Drawable() {
    var percent: Int? = null
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = PanelColors.INK
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PanelColors.INK
    }

    override fun getIntrinsicWidth(): Int = widthPx
    override fun getIntrinsicHeight(): Int = heightPx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat().takeIf { it > 0f } ?: widthPx.toFloat()
        val h = b.height().toFloat().takeIf { it > 0f } ?: heightPx.toFloat()
        val sx = w / 29f
        val sy = h / 16f
        val scale = minOf(sx, sy)
        val dx = b.left + (w - 29f * scale) / 2f
        val dy = b.top + (h - 16f * scale) / 2f

        strokePaint.strokeWidth = 2f * scale

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        // Outer shell
        canvas.drawRoundRect(RectF(1f, 1f, 25f, 15f), 3f, 3f, strokePaint)
        // Terminal cap
        canvas.drawRect(26.5f, 5f, 29f, 11f, fillPaint)
        // Fill level proportional to percent
        val pct = percent
        if (pct != null && pct > 0) {
            val fillWidth = (18f * (pct.coerceIn(0, 100) / 100f)).coerceAtLeast(1.5f)
            canvas.drawRect(4f, 4f, 4f + fillWidth, 12f, fillPaint)
        }

        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * High-contrast monochrome E-Ink toggle switch drawable (zero animations).
 * OFF: white pill with crisp border and dark knob on the left.
 * ON: solid ink pill with white knob on the right.
 */
internal class EInkSwitchDrawable(context: Context) : Drawable() {
    private val widthPx = context.dp(42)
    private val heightPx = context.dp(24)
    private val strokePx = context.dpF(1.75f).coerceAtLeast(1.5f)
    private val insetPx = context.dpF(3.5f)

    var checked: Boolean? = null
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    private val trackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val halfStroke = strokePx / 2f
        rect.set(
            b.left + halfStroke,
            b.top + halfStroke,
            b.right - halfStroke,
            b.bottom - halfStroke
        )
        val radius = rect.height() / 2f
        val state = checked
        if (state == true) {
            trackFill.color = PanelColors.INK
            canvas.drawRoundRect(rect, radius, radius, trackFill)
            knobPaint.color = PanelColors.WHITE
            val knobR = (rect.height() / 2f - insetPx).coerceAtLeast(3f)
            canvas.drawCircle(rect.right - radius, rect.centerY(), knobR, knobPaint)
        } else {
            trackFill.color = PanelColors.WHITE
            trackStroke.color = if (state == false) PanelColors.INK else PanelColors.MUTED_BORDER
            canvas.drawRoundRect(rect, radius, radius, trackFill)
            canvas.drawRoundRect(rect, radius, radius, trackStroke)
            knobPaint.color = if (state == false) PanelColors.INK else PanelColors.MUTED
            val knobR = if (state == false) {
                (rect.height() / 2f - insetPx).coerceAtLeast(3f)
            } else {
                (rect.height() / 2f - insetPx * 1.4f).coerceAtLeast(2.5f)
            }
            val cx = if (state == false) rect.left + radius else rect.centerX()
            canvas.drawCircle(cx, rect.centerY(), knobR, knobPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        trackFill.alpha = alpha
        trackStroke.alpha = alpha
        knobPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        trackFill.colorFilter = colorFilter
        trackStroke.colorFilter = colorFilter
        knobPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = widthPx
    override fun getIntrinsicHeight(): Int = heightPx
}
