package app.inkhome.feature.wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Connectable Android Views screen for IH-12 ("Заставки").
 *
 * Designed for Meebook E6 (1072 x 1448, 320 dpi, monochrome E-Ink):
 * - No separate Activity required.
 * - Two independent cards: "Сон" and "Выключение", soft rounded corners, >= 48dp touch targets.
 * - Independent mode selector ("Вписать" / "Обрезать"), monochrome preview, explicit save & cancel.
 * - Zero animations, high contrast, honest separation of export vs opening system wallpaper settings.
 */
@SuppressLint("ViewConstructor")
class WallpaperView(
    context: Context,
    private val controller: WallpaperController,
    private val onRequestPickImage: (WallpaperSlot) -> Unit,
    private val onClose: () -> Unit
) : FrameLayout(context) {

    private val sleepCard: SlotCardViews
    private val powerOffCard: SlotCardViews
    private val handoffText: TextView
    private val openSettingsButton: Button

    // Inline E-Ink catalog cover picker overlay (zero window animations).
    private val coverPickerScrim: FrameLayout
    private val coverPickerList: android.widget.ListView
    private val coverPickerEmpty: TextView
    private var lastRenderedCovers: List<CatalogCoverItem> = emptyList()
    private var lastCoverPickerSlot: WallpaperSlot? = null

    private val stateListener: (WallpaperUiState) -> Unit = { render(it) }
    private var attachedToController = false

    init {
        setBackgroundColor(WallpaperColors.WHITE)
        isClickable = true
        isFocusable = true

        val scrollView = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isScrollbarFadingEnabled = false
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.wpDp(18), context.wpDp(12), context.wpDp(18), context.wpDp(12))
        }
        scrollView.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Header: title + close button
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = WallpaperStrings.SCREEN_TITLE
            setTextColor(WallpaperColors.INK)
            textSize = 26f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        val closeButton = createPillButton(WallpaperStrings.ACTION_CLOSE).apply {
            setOnClickListener { onClose() }
        }
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.wpDp(48)))
        column.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val subtitleView = TextView(context).apply {
            text = WallpaperStrings.SUBTITLE
            setTextColor(WallpaperColors.MUTED)
            textSize = 15f
        }
        column.addView(subtitleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(4)
            bottomMargin = context.wpDp(10)
        })

        // 2. Two independent cards: "Сон" & "Выключение"
        sleepCard = createSlotCard(WallpaperSlot.SLEEP)
        powerOffCard = createSlotCard(WallpaperSlot.POWER_OFF)

        column.addView(sleepCard.root, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.wpDp(10)
        })
        column.addView(powerOffCard.root, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.wpDp(10)
        })

        // 3. System wallpaper settings handoff card
        val handoffCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = wallpaperBoxDrawable(
                context = context,
                fillColor = WallpaperColors.WHITE,
                strokeColor = WallpaperColors.BORDER,
                strokeDp = 1.5f,
                radiusDp = 16f
            )
            setPadding(context.wpDp(14), context.wpDp(10), context.wpDp(14), context.wpDp(12))
        }
        handoffCard.addView(TextView(context).apply {
            text = WallpaperStrings.HANDOFF_TITLE
            setTextColor(WallpaperColors.INK)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        handoffText = TextView(context).apply {
            text = WallpaperStrings.HANDOFF_IDLE_HINT
            setTextColor(WallpaperColors.INK)
            textSize = 14f
        }
        handoffCard.addView(handoffText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(4)
            bottomMargin = context.wpDp(8)
        })
        openSettingsButton = createPillButton(WallpaperStrings.ACTION_OPEN_SETTINGS).apply {
            setOnClickListener { controller.openWallpaperSettings() }
        }
        handoffCard.addView(openSettingsButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(48)))
        column.addView(handoffCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 4. Inline catalog cover picker overlay (opaque white, zero animations/scrollbars)
        coverPickerScrim = FrameLayout(context).apply {
            setBackgroundColor(WallpaperColors.WHITE)
            visibility = GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { controller.dismissCatalogCoverPicker() }
        }
        val pickerCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = wallpaperBoxDrawable(
                context = context,
                fillColor = WallpaperColors.WHITE,
                strokeColor = WallpaperColors.INK,
                strokeDp = 1.5f,
                radiusDp = 16f
            )
            setPadding(context.wpDp(18), context.wpDp(16), context.wpDp(18), context.wpDp(16))
            isClickable = true
        }
        val pickerHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pickerHeader.addView(TextView(context).apply {
            text = WallpaperStrings.COVER_PICKER_TITLE
            setTextColor(WallpaperColors.INK)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val pickerCancel = createPillButton(WallpaperStrings.ACTION_CANCEL).apply {
            setOnClickListener { controller.dismissCatalogCoverPicker() }
        }
        pickerHeader.addView(pickerCancel, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.wpDp(48)))
        pickerCard.addView(pickerHeader)

        coverPickerEmpty = TextView(context).apply {
            text = WallpaperStrings.COVER_PICKER_EMPTY
            setTextColor(WallpaperColors.MUTED)
            textSize = 15f
            visibility = GONE
        }
        pickerCard.addView(coverPickerEmpty, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(12)
        })

        coverPickerList = android.widget.ListView(context).apply {
            overScrollMode = OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isScrollbarFadingEnabled = false
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        }
        pickerCard.addView(coverPickerList, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(320)).apply {
            topMargin = context.wpDp(12)
        })

        coverPickerScrim.addView(pickerCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            marginStart = context.wpDp(20)
            marginEnd = context.wpDp(20)
        })
        addView(coverPickerScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attach()
    }

    override fun onDetachedFromWindow() {
        detach()
        super.onDetachedFromWindow()
    }

    fun attach() {
        if (!attachedToController) {
            attachedToController = true
            controller.addListener(stateListener)
        }
    }

    fun detach() {
        if (attachedToController) {
            attachedToController = false
            controller.removeListener(stateListener)
        }
    }

    fun handleBackPress(): Boolean {
        if (controller.state.coverPickerSlot != null) {
            controller.dismissCatalogCoverPicker()
            return true
        }
        return false
    }

    private fun render(state: WallpaperUiState) {
        renderSlot(sleepCard, state.sleep, controller.savedPreviewFor(WallpaperSlot.SLEEP))
        renderSlot(powerOffCard, state.powerOff, controller.savedPreviewFor(WallpaperSlot.POWER_OFF))

        val handoffMsg = WallpaperStrings.formatHandoffMessage(state.handoff)
        if (handoffText.text != handoffMsg) handoffText.text = handoffMsg

        val pickerSlot = state.coverPickerSlot
        if (pickerSlot == null) {
            if (coverPickerScrim.visibility != GONE) coverPickerScrim.visibility = GONE
            lastCoverPickerSlot = null
            lastRenderedCovers = emptyList()
            if (coverPickerList.adapter != null) coverPickerList.adapter = null
            coverPickerList.onItemClickListener = null
        } else {
            if (coverPickerScrim.visibility != VISIBLE) coverPickerScrim.visibility = VISIBLE
            if (lastCoverPickerSlot != pickerSlot || lastRenderedCovers != state.availableCovers) {
                lastCoverPickerSlot = pickerSlot
                lastRenderedCovers = state.availableCovers
                rebuildCoverPickerList(pickerSlot, state.availableCovers)
            }
        }
    }

    private fun renderSlot(
        card: SlotCardViews,
        slotState: SlotUiState,
        savedPreview: WallpaperPreviewHandle?
    ) {
        val statusLabel = when (slotState.phase) {
            SlotPhase.IDLE -> when {
                slotState.saved == null -> WallpaperStrings.STATUS_EMPTY
                savedPreview == null -> "Последняя копия · без предпросмотра"
                else -> WallpaperStrings.STATUS_SAVED
            }
            SlotPhase.PROCESSING -> WallpaperStrings.STATUS_PROCESSING
            SlotPhase.PREVIEW_READY -> WallpaperStrings.STATUS_PREVIEW
            SlotPhase.SAVING -> WallpaperStrings.STATUS_SAVING
            SlotPhase.ERROR -> slotState.lastError?.message ?: WallpaperStrings.STATUS_EMPTY
        }
        if (card.statusText.text != statusLabel) card.statusText.text = statusLabel

        val previewHandle = slotState.draft?.preview ?: savedPreview
        val previewBitmap = (previewHandle as? AndroidPreviewHandle)?.bitmapOrNull()
        card.previewBox.bindBitmap(previewBitmap, slotState.phase == SlotPhase.PROCESSING)

        val detailLabel = buildSlotDetails(slotState)
        if (detailLabel.isEmpty()) {
            if (card.detailsText.visibility != GONE) card.detailsText.visibility = GONE
        } else {
            if (card.detailsText.text != detailLabel) card.detailsText.text = detailLabel
            if (card.detailsText.visibility != VISIBLE) card.detailsText.visibility = VISIBLE
        }

        val busySaving = slotState.phase == SlotPhase.SAVING
        stylePill(card.fitButton, selected = slotState.selectedMode == ScaleMode.FIT, enabled = !busySaving)
        stylePill(card.cropButton, selected = slotState.selectedMode == ScaleMode.CROP, enabled = !busySaving)

        stylePill(card.pickFileButton, selected = false, enabled = !busySaving)
        val pickCoverVis = if (controller.hasCatalogCoverSource()) VISIBLE else GONE
        if (card.pickCoverButton.visibility != pickCoverVis) card.pickCoverButton.visibility = pickCoverVis
        stylePill(card.pickCoverButton, selected = false, enabled = !busySaving)

        val saveVis = if (slotState.canSave || busySaving) VISIBLE else GONE
        if (card.saveButton.visibility != saveVis) card.saveButton.visibility = saveVis
        stylePill(card.saveButton, selected = slotState.canSave, enabled = slotState.canSave)

        val cancelVis = if (slotState.canCancel) VISIBLE else GONE
        if (card.cancelButton.visibility != cancelVis) card.cancelButton.visibility = cancelVis
        stylePill(card.cancelButton, selected = false, enabled = slotState.canCancel)
    }

    private fun buildSlotDetails(slotState: SlotUiState): String {
        val parts = mutableListOf<String>()
        val draft = slotState.draft
        if (draft != null) {
            parts.add(
                "${draft.outputWidth} × ${draft.outputHeight}, " +
                    "${formatSize(draft.outputBytesCount)}, режим «${draft.mode.label}»"
            )
        }
        val saved = slotState.saved
        if (saved != null) {
            parts.add(
                "${saved.fileName} · ${formatSize(saved.byteSize)}"
            )
        }
        return parts.joinToString("\n")
    }

    private fun rebuildCoverPickerList(slot: WallpaperSlot, covers: List<CatalogCoverItem>) {
        coverPickerEmpty.visibility = if (covers.isEmpty()) VISIBLE else GONE
        coverPickerList.visibility = if (covers.isEmpty()) GONE else VISIBLE
        coverPickerList.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = covers.size
            override fun getItem(position: Int) = covers[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: android.view.ViewGroup): View {
                val row = recycled as? TextView ?: TextView(context).apply {
                    minimumHeight = context.wpDp(56)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.wpDp(8), context.wpDp(8), context.wpDp(8), context.wpDp(8))
                    setTextColor(WallpaperColors.INK)
                    textSize = 16f
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                }
                val item = covers[position]
                row.text = listOfNotNull(item.title, item.author).joinToString("\n")
                return row
            }
        }
        coverPickerList.setOnItemClickListener { _, _, index, _ ->
            controller.importFromCatalogCover(slot, covers[index])
        }
    }

    private fun createSlotCard(slot: WallpaperSlot): SlotCardViews {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = wallpaperBoxDrawable(
                context = context,
                fillColor = WallpaperColors.WHITE,
                strokeColor = WallpaperColors.BORDER,
                strokeDp = 1.5f,
                radiusDp = 16f
            )
            setPadding(context.wpDp(14), context.wpDp(10), context.wpDp(14), context.wpDp(12))
        }

        val header = TextView(context).apply {
            text = slot.title
            setTextColor(WallpaperColors.INK)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(header)

        val statusText = TextView(context).apply {
            text = WallpaperStrings.STATUS_EMPTY
            setTextColor(WallpaperColors.MUTED)
            textSize = 14f
        }
        root.addView(statusText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(2)
            bottomMargin = context.wpDp(8)
        })

        // Content row: monochrome 1072:1448 preview box on the left, controls on the right
        val bodyRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        val previewWidth = context.wpDp(if (resources.configuration.screenWidthDp < 460) 80 else 104)
        val previewHeight = (previewWidth * WallpaperLimits.TARGET_HEIGHT.toFloat() /
            WallpaperLimits.TARGET_WIDTH.toFloat()).toInt()
        val previewBox = WallpaperPreviewBox(context).apply {
            contentDescription = slot.title
        }
        bodyRow.addView(previewBox, LinearLayout.LayoutParams(previewWidth, previewHeight))

        val controlsColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Mode selector row: "Вписать" / "Обрезать"
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val fitButton = createPillButton(ScaleMode.FIT.label).apply {
            setOnClickListener { controller.setScaleMode(slot, ScaleMode.FIT) }
        }
        val cropButton = createPillButton(ScaleMode.CROP.label).apply {
            setOnClickListener { controller.setScaleMode(slot, ScaleMode.CROP) }
        }
        modeRow.addView(fitButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f))
        modeRow.addView(cropButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f).apply {
            marginStart = context.wpDp(8)
        })
        controlsColumn.addView(modeRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Import buttons: "Выбрать файл" + optional "Обложка книги"
        val pickFileButton = createPillButton(WallpaperStrings.ACTION_PICK_FILE).apply {
            setOnClickListener { onRequestPickImage(slot) }
        }
        controlsColumn.addView(pickFileButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(48)).apply {
            topMargin = context.wpDp(6)
        })

        val pickCoverButton = createPillButton(WallpaperStrings.ACTION_PICK_COVER).apply {
            visibility = GONE
            setOnClickListener { controller.openCatalogCoverPicker(slot) }
        }
        controlsColumn.addView(pickCoverButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(48)).apply {
            topMargin = context.wpDp(6)
        })

        // Explicit Save + Cancel row
        val commitRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val saveButton = createPillButton(WallpaperStrings.ACTION_SAVE).apply {
            visibility = GONE
            setOnClickListener { controller.saveCopy(slot) }
        }
        val cancelButton = createPillButton(WallpaperStrings.ACTION_CANCEL).apply {
            visibility = GONE
            setOnClickListener { controller.cancelSlot(slot) }
        }
        commitRow.addView(saveButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1.3f))
        commitRow.addView(cancelButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f).apply {
            marginStart = context.wpDp(8)
        })
        controlsColumn.addView(commitRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(10)
        })

        bodyRow.addView(controlsColumn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = context.wpDp(14)
        })
        root.addView(bodyRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val detailsText = TextView(context).apply {
            setTextColor(WallpaperColors.INK)
            textSize = 14f
            visibility = GONE
        }
        root.addView(detailsText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(12)
        })

        return SlotCardViews(
            root = root,
            statusText = statusText,
            previewBox = previewBox,
            detailsText = detailsText,
            fitButton = fitButton,
            cropButton = cropButton,
            pickFileButton = pickFileButton,
            pickCoverButton = pickCoverButton,
            saveButton = saveButton,
            cancelButton = cancelButton
        )
    }

    private fun createPillButton(label: String): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        minHeight = context.wpDp(48)
        minimumHeight = context.wpDp(48)
        minimumWidth = context.wpDp(48)
        stateListAnimator = null
        setPadding(context.wpDp(10), 0, context.wpDp(10), 0)
        stylePill(this, selected = false, enabled = true)
    }

    private fun stylePill(button: Button, selected: Boolean, enabled: Boolean) {
        val styleKey = (if (selected) 2 else 0) or (if (enabled) 1 else 0)
        if (button.tag == styleKey) return
        button.tag = styleKey
        button.isEnabled = enabled
        val bg = if (enabled && selected) WallpaperColors.INK else WallpaperColors.WHITE
        val fg = when {
            !enabled -> WallpaperColors.MUTED_BORDER
            selected -> WallpaperColors.WHITE
            else -> WallpaperColors.INK
        }
        val border = if (enabled) WallpaperColors.BORDER else WallpaperColors.MUTED_BORDER
        button.setTextColor(fg)
        button.background = wallpaperBoxDrawable(
            context = context,
            fillColor = bg,
            strokeColor = border,
            strokeDp = 1.25f,
            radiusDp = 14f
        )
    }

    private data class SlotCardViews(
        val root: LinearLayout,
        val statusText: TextView,
        val previewBox: WallpaperPreviewBox,
        val detailsText: TextView,
        val fitButton: Button,
        val cropButton: Button,
        val pickFileButton: Button,
        val pickCoverButton: Button,
        val saveButton: Button,
        val cancelButton: Button
    )
}

/**
 * Rounded high-contrast 1072:1448 monochrome preview frame. Draws the exact prepared preview
 * bitmap without altering its aspect ratio or adding animations.
 */
internal class WallpaperPreviewBox(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var loading: Boolean = false

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = WallpaperColors.BORDER
        strokeWidth = context.wpDpF(1.25f)
    }
    private val placeholderBgPaint = Paint().apply {
        style = Paint.Style.FILL
        color = WallpaperColors.SURFACE_TINT
    }
    private val placeholderLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = WallpaperColors.MUTED
        strokeWidth = context.wpDpF(1.2f)
    }
    private val frameRect = RectF()
    private val bitmapRect = RectF()
    private val cornerRadius = context.wpDpF(10f)

    fun bindBitmap(next: Bitmap?, isLoading: Boolean) {
        if (bitmap !== next || loading != isLoading) {
            bitmap = next
            loading = isLoading
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = borderPaint.strokeWidth / 2f
        frameRect.set(inset, inset, w - inset, h - inset)
        val bmpInset = borderPaint.strokeWidth + context.wpDpF(1f)
        bitmapRect.set(bmpInset, bmpInset, (w - bmpInset).coerceAtLeast(bmpInset), (h - bmpInset).coerceAtLeast(bmpInset))
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap?.takeUnless { it.isRecycled }
        if (bmp != null) {
            canvas.drawRoundRect(frameRect, cornerRadius, cornerRadius, whiteFillPaint)
            // Draw directly without clipPath to avoid E-Ink re-dither flicker while scrolling.
            canvas.drawBitmap(bmp, null, bitmapRect, bitmapPaint)
        } else {
            canvas.drawRoundRect(frameRect, cornerRadius, cornerRadius, placeholderBgPaint)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.14f
            if (!loading) {
                canvas.drawCircle(cx, cy - r * 0.7f, r * 0.55f, placeholderLinePaint)
                canvas.drawLine(cx - r * 1.4f, cy + r * 1.2f, cx - r * 0.3f, cy + r * 0.1f, placeholderLinePaint)
                canvas.drawLine(cx - r * 0.3f, cy + r * 0.1f, cx + r * 0.4f, cy + r * 0.7f, placeholderLinePaint)
                canvas.drawLine(cx + r * 0.4f, cy + r * 0.7f, cx + r * 1.3f, cy - r * 0.2f, placeholderLinePaint)
            } else {
                canvas.drawLine(cx - r, cy, cx + r, cy, placeholderLinePaint)
            }
        }
        canvas.drawRoundRect(frameRect, cornerRadius, cornerRadius, borderPaint)
    }

    private val whiteFillPaint = Paint().apply {
        style = Paint.Style.FILL
        color = WallpaperColors.WHITE
    }
}
