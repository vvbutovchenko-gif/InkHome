package app.inkhome.feature.home

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.View
import app.inkhome.feature.panel.dp
import app.inkhome.feature.panel.PanelColors

internal enum class Glyph {
    BOOK, FOLDER, SHELF, GRID, GEAR, SUN, SCREEN, EMPTY, SLIDERS, WIFI, SYNC,
    LAYOUT, PINS, EYE, GESTURE, POWER, WALLPAPER, HOME, CLOSE, MORE_VERT, DOC,
    DOWNLOAD, CHECK_CIRCLE, WARNING
}

internal class HomeGlyph(
    private val kind: Glyph,
    private val size: Int,
    color: Int = PanelColors.INK
) : Drawable() {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = if (kind == Glyph.EMPTY) 1.1f else 1.7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { pen.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { pen.colorFilter = filter }
    @Deprecated("Legacy drawable property")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    override fun draw(canvas: Canvas) = with(canvas) {
        save()
        translate(bounds.left.toFloat(), bounds.top.toFloat())
        scale(bounds.width() / 24f, bounds.height() / 24f)
        when (kind) {
            Glyph.BOOK, Glyph.EMPTY -> {
                if (kind == Glyph.EMPTY) {
                    drawLine(12f, 1f, 12f, 4f, pen)
                    drawLine(7f, 2.5f, 8.5f, 5f, pen)
                    drawLine(17f, 2.5f, 15.5f, 5f, pen)
                    translate(0f, 4f)
                    scale(1f, .86f)
                }
                drawPath(Path().apply {
                    moveTo(2f, 5f)
                    quadTo(7f, 3f, 12f, 6f)
                    quadTo(17f, 3f, 22f, 5f)
                    lineTo(22f, 19f)
                    quadTo(17f, 17f, 12f, 20f)
                    quadTo(7f, 17f, 2f, 19f)
                    close()
                }, pen)
                drawLine(12f, 6f, 12f, 20f, pen)
            }
            Glyph.SLIDERS -> {
                drawLine(3f, 7f, 12f, 7f, pen)
                drawLine(18f, 7f, 21f, 7f, pen)
                drawCircle(15f, 7f, 3f, pen)
                drawLine(3f, 17f, 6f, 17f, pen)
                drawLine(12f, 17f, 21f, 17f, pen)
                drawCircle(9f, 17f, 3f, pen)
            }
            Glyph.WIFI -> {
                for (i in 0..2) {
                    val r = 15f - 4f * i
                    drawArc(12f - r, 20f - r, 12f + r, 20f + r, 228f, 84f, false, pen)
                }
                drawPoint(12f, 19.5f, pen)
            }
            Glyph.SYNC -> repeat(2) {
                drawArc(3f, 3f, 21f, 21f, 207f, 126f, false, pen)
                drawLine(20f, 3f, 20f, 8f, pen)
                drawLine(15f, 8f, 20f, 8f, pen)
                rotate(180f, 12f, 12f)
            }
            Glyph.FOLDER -> drawPath(Path().apply {
                moveTo(2f, 5f)
                lineTo(9f, 5f)
                lineTo(12f, 8f)
                lineTo(22f, 8f)
                lineTo(22f, 20f)
                lineTo(2f, 20f)
                close()
            }, pen)
            Glyph.SHELF -> {
                drawRoundRect(2f, 4f, 7f, 20f, 1f, 1f, pen)
                drawRoundRect(8f, 4f, 13f, 20f, 1f, 1f, pen)
                rotate(-14f, 20f, 19f)
                drawRoundRect(16f, 4f, 21f, 20f, 1f, 1f, pen)
            }
            Glyph.GRID -> for (x in listOf(3f, 14f)) for (y in listOf(3f, 14f)) {
                drawRoundRect(x, y, x + 7, y + 7, 1f, 1f, pen)
            }
            Glyph.SCREEN -> {
                drawRoundRect(3f, 4f, 21f, 17.5f, 2f, 2f, pen)
                drawLine(8.5f, 20.5f, 15.5f, 20.5f, pen)
                drawLine(12f, 17.5f, 12f, 20.5f, pen)
                drawCircle(12f, 10.75f, 2.4f, pen)
            }
            Glyph.SUN -> {
                drawCircle(12f, 12f, 4.5f, pen)
                repeat(8) {
                    drawLine(12f, 1.6f, 12f, 4.5f, pen)
                    rotate(45f, 12f, 12f)
                }
            }
            Glyph.GEAR -> drawCogOutline(this, pen)
            Glyph.MORE_VERT -> {
                val prevStyle = pen.style
                pen.style = Paint.Style.FILL
                drawCircle(12f, 6f, 1.6f, pen)
                drawCircle(12f, 12f, 1.6f, pen)
                drawCircle(12f, 18f, 1.6f, pen)
                pen.style = prevStyle
            }
            Glyph.DOC -> {
                drawPath(Path().apply {
                    moveTo(6f, 3f)
                    lineTo(14.5f, 3f)
                    lineTo(19f, 7.5f)
                    lineTo(19f, 21f)
                    lineTo(6f, 21f)
                    close()
                }, pen)
                drawLine(14f, 3f, 14f, 8f, pen)
                drawLine(14f, 8f, 19f, 8f, pen)
                drawLine(9f, 12f, 16f, 12f, pen)
                drawLine(9f, 16f, 15f, 16f, pen)
            }
            Glyph.LAYOUT -> {
                drawRoundRect(3f, 3f, 21f, 12f, 1.8f, 1.8f, pen)
                drawRoundRect(3f, 15f, 10.5f, 21f, 1.5f, 1.5f, pen)
                drawRoundRect(13.5f, 15f, 21f, 21f, 1.5f, 1.5f, pen)
            }
            Glyph.PINS -> {
                drawRoundRect(2.5f, 7f, 7.5f, 17f, 1.5f, 1.5f, pen)
                drawRoundRect(9.5f, 7f, 14.5f, 17f, 1.5f, 1.5f, pen)
                drawRoundRect(16.5f, 7f, 21.5f, 17f, 1.5f, 1.5f, pen)
                drawLine(5f, 4f, 19f, 4f, pen)
            }
            Glyph.EYE -> {
                drawPath(Path().apply {
                    moveTo(2f, 12f)
                    quadTo(12f, 4f, 22f, 12f)
                    quadTo(12f, 20f, 2f, 12f)
                    close()
                }, pen)
                drawCircle(12f, 12f, 3f, pen)
            }
            Glyph.GESTURE -> {
                drawLine(12f, 3f, 12f, 21f, pen)
                drawLine(8.5f, 6.5f, 12f, 3f, pen)
                drawLine(15.5f, 6.5f, 12f, 3f, pen)
                drawLine(8.5f, 17.5f, 12f, 21f, pen)
                drawLine(15.5f, 17.5f, 12f, 21f, pen)
                drawLine(3f, 12f, 21f, 12f, pen)
                drawLine(6.5f, 8.5f, 3f, 12f, pen)
                drawLine(6.5f, 15.5f, 3f, 12f, pen)
                drawLine(17.5f, 8.5f, 21f, 12f, pen)
                drawLine(17.5f, 15.5f, 21f, 12f, pen)
            }
            Glyph.POWER -> {
                drawLine(12f, 3f, 12f, 11f, pen)
                drawArc(4.5f, 5.5f, 19.5f, 20.5f, -55f, 290f, false, pen)
            }
            Glyph.WALLPAPER -> {
                drawRoundRect(3f, 3f, 21f, 21f, 2f, 2f, pen)
                drawPath(Path().apply {
                    moveTo(4f, 18f)
                    lineTo(10.5f, 11.5f)
                    lineTo(14.5f, 15.5f)
                    lineTo(17.5f, 12.5f)
                    lineTo(20.5f, 15.5f)
                }, pen)
                drawCircle(8.5f, 7.5f, 1.3f, pen)
            }
            Glyph.HOME -> {
                drawPath(Path().apply {
                    moveTo(2.5f, 11f)
                    lineTo(12f, 3f)
                    lineTo(21.5f, 11f)
                }, pen)
                drawPath(Path().apply {
                    moveTo(5f, 10f)
                    lineTo(5f, 21f)
                    lineTo(10f, 21f)
                    lineTo(10f, 14.5f)
                    lineTo(14f, 14.5f)
                    lineTo(14f, 21f)
                    lineTo(19f, 21f)
                    lineTo(19f, 10f)
                }, pen)
            }
            Glyph.CLOSE -> {
                drawRoundRect(3f, 3f, 21f, 21f, 2.5f, 2.5f, pen)
                drawLine(8.5f, 8.5f, 15.5f, 15.5f, pen)
                drawLine(15.5f, 8.5f, 8.5f, 15.5f, pen)
            }
            Glyph.DOWNLOAD -> {
                drawLine(12f, 4f, 12f, 15f, pen)
                drawLine(7.5f, 10.5f, 12f, 15f, pen)
                drawLine(16.5f, 10.5f, 12f, 15f, pen)
                drawPath(Path().apply {
                    moveTo(4f, 16f)
                    lineTo(4f, 19.5f)
                    lineTo(20f, 19.5f)
                    lineTo(20f, 16f)
                }, pen)
            }
            Glyph.CHECK_CIRCLE -> {
                drawCircle(12f, 12f, 9f, pen)
                drawPath(Path().apply {
                    moveTo(8f, 12.2f)
                    lineTo(10.8f, 15f)
                    lineTo(16.2f, 9.2f)
                }, pen)
            }
            Glyph.WARNING -> {
                drawPath(Path().apply {
                    moveTo(12f, 3.2f)
                    lineTo(21.2f, 19.6f)
                    lineTo(2.8f, 19.6f)
                    close()
                }, pen)
                drawLine(12f, 9.2f, 12f, 13.8f, pen)
                val prevStyle = pen.style
                pen.style = Paint.Style.FILL
                drawCircle(12f, 16.8f, 1.15f, pen)
                pen.style = prevStyle
            }
        }
        restore()
    }

    private fun drawCogOutline(canvas: Canvas, paint: Paint) {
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
}

/** A local cover or a monochrome landscape. Never stretches or crops the cover image. */
@android.annotation.SuppressLint("ViewConstructor") // Created exclusively in code with bound data.
internal class Cover(context: Context, private val image: Bitmap?, seed: Int) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PanelColors.INK
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1).toFloat()
    }
    private val frame = RectF()
    private val clip = Path()
    private val destination = RectF()
    private val variant = Math.floorMod(seed, 3)
    private val beacon = Path().apply {
        moveTo(0f, 124f)
        lineTo(38f, 111f)
        lineTo(44f, 48f)
        lineTo(56f, 48f)
        lineTo(62f, 111f)
        lineTo(100f, 124f)
        lineTo(100f, 138f)
        lineTo(0f, 138f)
        close()
    }
    private val roof = Path().apply {
        moveTo(35f, 34f)
        lineTo(50f, 22f)
        lineTo(65f, 34f)
        close()
    }
    private val hills = Path().apply {
        moveTo(0f, 107f)
        lineTo(36f, 60f)
        lineTo(58f, 87f)
        lineTo(74f, 69f)
        lineTo(100f, 100f)
        lineTo(100f, 138f)
        lineTo(0f, 138f)
        close()
    }
    private val snow = Path().apply {
        moveTo(26f, 77f)
        lineTo(36f, 64f)
        lineTo(46f, 77f)
        lineTo(37f, 73f)
        close()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = border.strokeWidth / 2
        frame.set(inset, inset, w - inset, h - inset)
        val r = w * .07f
        clip.reset()
        clip.addRoundRect(frame, r, r, Path.Direction.CW)
        if (image != null) {
            val scale = minOf(frame.width() / image.width, frame.height() / image.height)
            val dx = (w - image.width * scale) / 2
            val dy = (h - image.height * scale) / 2
            destination.set(dx, dy, w - dx, h - dy)
        }
    }

    override fun onDraw(canvas: Canvas) = with(canvas) {
        save()
        clipPath(clip)
        if (image != null) drawBitmap(image, null, destination, ink)
        else {
            scale(this@Cover.width / 100f, this@Cover.height / 138f)
            drawColor(0xfff5f5f5.toInt())
            ink.color = PanelColors.INK
            if (variant == 1) {
                drawCircle(50f, 56f, 28f, ink)
                ink.color = Color.WHITE
                drawCircle(61f, 47f, 23f, ink)
                ink.color = PanelColors.INK
                for (i in 0..4) drawRect(12f + i * 6, 96f + i * 6, 88f - i * 6, 98f + i * 6, ink)
            } else if (variant == 2) {
                drawPath(beacon, ink)
                drawPath(roof, ink)
                drawRect(41f, 34f, 59f, 47f, ink)
                drawRect(36f, 46f, 64f, 50f, ink)
                drawRect(12f, 39f, 32f, 41f, ink)
                drawRect(68f, 39f, 88f, 41f, ink)
                ink.color = Color.WHITE
                drawRect(46f, 36f, 54f, 44f, ink)
                drawRect(39f, 63f, 61f, 71f, ink)
                drawRect(38f, 88f, 62f, 96f, ink)
            } else {
                drawCircle(67f, 38f, 14f, ink)
                drawPath(hills, ink)
                ink.color = Color.WHITE
                drawPath(snow, ink)
                for (i in 0..2) drawRect(22f + i * 7, 108f + i * 6, 78f - i * 7, 110f + i * 6, ink)
            }
        }
        restore()
        drawPath(clip, border)
    }
}
