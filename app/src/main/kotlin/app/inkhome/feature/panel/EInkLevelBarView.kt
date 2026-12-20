package app.inkhome.feature.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * E-Ink optimized horizontal level bar (0..100%) with no animations or ripples.
 * Provides a generous vertical touch target while keeping crisp monochrome visuals.
 */
internal class EInkLevelBarView(context: Context) : View(context) {
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.5f)
        color = PanelColors.BORDER
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PanelColors.WHITE
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = PanelColors.INK
    }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private val barHeightPx = context.dpF(14f)

    private var currentPercent: Int = 0
    private var minPercent: Int = 0
    private var stepPercent: Int = 5
    private var interactive: Boolean = true
    private var pendingPercent: Int? = null

    var onLevelPreview: ((Int?) -> Unit)? = null
    var onLevelSelected: ((Int) -> Unit)? = null

    init {
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        contentDescription = PanelStrings.SECTION_LIGHT
    }

    fun bind(percent: Int?, step: Int, enabled: Boolean, min: Int = 0) {
        val clampedMin = min.coerceIn(0, 100)
        val normalized = (percent ?: 0).coerceIn(0, 100)
        val changed = currentPercent != normalized || stepPercent != step || interactive != enabled || minPercent != clampedMin
        currentPercent = normalized
        minPercent = clampedMin
        stepPercent = step.coerceIn(1, 50)
        interactive = enabled
        isEnabled = enabled
        borderPaint.color = if (enabled) PanelColors.BORDER else PanelColors.MUTED_BORDER
        fillPaint.color = if (enabled) PanelColors.INK else PanelColors.MUTED
        if (changed) invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = maxOf(minimumHeight, paddingTop + paddingBottom + context.dp(48))
        val width = resolveSize(context.dp(180), widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft.toFloat() + borderPaint.strokeWidth / 2f
        val right = (width - paddingRight).toFloat() - borderPaint.strokeWidth / 2f
        if (right <= left) return

        val centerY = height / 2f
        val top = centerY - barHeightPx / 2f
        val bottom = centerY + barHeightPx / 2f
        val radius = barHeightPx / 2f

        trackRect.set(left, top, right, bottom)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        val shown = pendingPercent ?: currentPercent
        if (shown > 0) {
            val fillWidth = (right - left) * (shown / 100f)
            fillRect.set(left, top, (left + fillWidth).coerceAtMost(right), bottom)
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
        }

        canvas.drawRoundRect(trackRect, radius, radius, borderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val next = computePercent(event.x)
                pendingPercent = next
                onLevelPreview?.invoke(next)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val next = computePercent(event.x)
                if (next != pendingPercent) {
                    pendingPercent = next
                    onLevelPreview?.invoke(next)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val chosen = computePercent(event.x)
                pendingPercent = null
                onLevelPreview?.invoke(null)
                invalidate()
                performClick()
                onLevelSelected?.invoke(chosen)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pendingPercent = null
                onLevelPreview?.invoke(null)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun computePercent(x: Float): Int {
        val left = paddingLeft.toFloat()
        val usable = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val ratio = ((x - left) / usable).coerceIn(0f, 1f)
        val raw = (ratio * 100f).roundToInt()
        val snapped = ((raw + stepPercent / 2) / stepPercent) * stepPercent
        return snapped.coerceIn(minPercent, 100)
    }
}
