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
import app.inkhome.i18n.I18n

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
    private val onRequestPickWallpaperFolder: () -> Unit = {},
    private val onClose: () -> Unit
) : FrameLayout(context) {

    private val sleepCard: SlotCardViews
    private val powerOffCard: SlotCardViews
    private val handoffText: TextView
    private val openSettingsButton: Button

    // Dynamic wallpaper mode state (IH-26)
    private var dynamicConfig: DynamicWallpaperConfig = DynamicWallpaperStore.load(context)
    private val hasMeeOsWallpaper: Boolean = DynamicWallpaperEngine.hasMeeOsWallpaper(context)
    private var sleepSyncBusy: Boolean = false
    private var powerOffSyncBusy: Boolean = false
    private var sleepSyncError: String? = null
    private var powerOffSyncError: String? = null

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

    fun onWallpaperFolderGranted() {
        dynamicConfig = DynamicWallpaperStore.load(context)
        if (dynamicConfig.sleepMode == SleepWallpaperMode.CURRENT_BOOK_COVER) {
            triggerAutoCoverSync(WallpaperSlot.SLEEP, dynamicConfig.sleepCoverScale)
        }
        if (dynamicConfig.powerOffMode == PowerOffWallpaperMode.CURRENT_BOOK_COVER) {
            triggerAutoCoverSync(WallpaperSlot.POWER_OFF, dynamicConfig.powerOffCoverScale)
        }
        render(controller.state)
    }

    private fun render(state: WallpaperUiState) {
        dynamicConfig = DynamicWallpaperStore.load(context)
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
        val isSleep = slotState.slot == WallpaperSlot.SLEEP
        val isCustom = if (isSleep) {
            dynamicConfig.sleepMode == SleepWallpaperMode.CUSTOM_IMAGE
        } else {
            dynamicConfig.powerOffMode == PowerOffWallpaperMode.CUSTOM_IMAGE
        }
        val isCover = if (isSleep) {
            dynamicConfig.sleepMode == SleepWallpaperMode.CURRENT_BOOK_COVER
        } else {
            dynamicConfig.powerOffMode == PowerOffWallpaperMode.CURRENT_BOOK_COVER
        }
        val isPage = isSleep && dynamicConfig.sleepMode == SleepWallpaperMode.CURRENT_PAGE

        stylePill(card.modeCustomButton, selected = isCustom, enabled = true)
        stylePill(card.modeCoverButton, selected = isCover, enabled = true)
        card.modePageButton?.let { stylePill(it, selected = isPage, enabled = true) }

        val customVis = if (isCustom) VISIBLE else GONE
        if (card.customBodyRow.visibility != customVis) card.customBodyRow.visibility = customVis
        val dynamicVis = if (isCustom) GONE else VISIBLE
        if (card.dynamicPanel.visibility != dynamicVis) card.dynamicPanel.visibility = dynamicVis

        if (!isCustom) {
            if (card.detailsText.visibility != GONE) card.detailsText.visibility = GONE
            if (isPage) {
                val status = if (hasMeeOsWallpaper) {
                    I18n.tr("Прозрачный сон MEE OS активен", "MEE OS transparent sleep active")
                } else {
                    I18n.tr("Режим «Страница книги»", "Current page mode")
                }
                if (card.statusText.text != status) card.statusText.text = status
                if (card.dynamicScaleRow.visibility != GONE) card.dynamicScaleRow.visibility = GONE
                if (card.dynamicFolderButton.visibility != GONE) card.dynamicFolderButton.visibility = GONE
                if (card.dynamicRefreshButton.visibility != GONE) card.dynamicRefreshButton.visibility = GONE
                val hint = if (hasMeeOsWallpaper) {
                    I18n.tr(
                        "Во время сна на экране остаётся текущая открытая страница книги (Moon+ Reader, AlReaderX и др.). Настраивать файл в «Обоях» не требуется.",
                        "Sleep keeps the currently open book page on screen (Moon+ Reader, AlReaderX, etc.). No image setup in system Wallpapers needed."
                    )
                } else {
                    I18n.tr(
                        "Прозрачный сон зависит от прошивки устройства. Откройте системный раздел «Обои» и включите прозрачный режим, если он поддерживается.",
                        "Transparent sleep depends on device firmware. Open system Wallpapers and enable transparent standby if supported."
                    )
                }
                if (card.dynamicInfoText.text != hint) card.dynamicInfoText.text = hint
            } else {
                val busy = if (isSleep) sleepSyncBusy else powerOffSyncBusy
                val err = if (isSleep) sleepSyncError else powerOffSyncError
                val lastTitle = if (isSleep) dynamicConfig.lastSleepBookTitle else dynamicConfig.lastPowerOffBookTitle
                val scale = if (isSleep) dynamicConfig.sleepCoverScale else dynamicConfig.powerOffCoverScale
                val fileName = DynamicWallpaperEngine.fileNameFor(slotState.slot)
                val hasFolder = DynamicWallpaperEngine.hasWritableWallpaperFolder(context)
                val folderLabel = DynamicWallpaperEngine.displayFolderLabel(context)

                val status = when {
                    busy -> I18n.tr("Обновляю обложку книги…", "Updating book cover…")
                    !err.isNullOrBlank() -> err
                    hasMeeOsWallpaper && !hasFolder -> I18n.tr(
                        "Шаг 1: подключите папку Wallpaper",
                        "Step 1: connect the Wallpaper folder"
                    )
                    lastTitle.isNotBlank() -> I18n.tr("Автообложка · «$lastTitle»", "Auto cover · \"$lastTitle\"")
                    else -> I18n.tr("Автообложка активна · откройте книгу", "Auto cover active · open a book")
                }
                if (card.statusText.text != status) card.statusText.text = status
                if (card.dynamicScaleRow.visibility != VISIBLE) card.dynamicScaleRow.visibility = VISIBLE
                if (card.dynamicFolderButton.visibility != VISIBLE) card.dynamicFolderButton.visibility = VISIBLE
                if (card.dynamicRefreshButton.visibility != VISIBLE) card.dynamicRefreshButton.visibility = VISIBLE
                val folderBtnLabel = if (hasFolder) {
                    I18n.tr("Папка обоев: $folderLabel (сменить)", "Wallpaper folder: $folderLabel (change)")
                } else {
                    I18n.tr("Подключить папку Wallpaper", "Connect Wallpaper folder")
                }
                if (card.dynamicFolderButton.text != folderBtnLabel) card.dynamicFolderButton.text = folderBtnLabel
                stylePill(card.dynamicFitButton, selected = scale == ScaleMode.FIT, enabled = !busy)
                stylePill(card.dynamicCropButton, selected = scale == ScaleMode.CROP, enabled = !busy)
                stylePill(card.dynamicFolderButton, selected = hasMeeOsWallpaper && !hasFolder, enabled = !busy)
                stylePill(card.dynamicRefreshButton, selected = false, enabled = !busy)

                val hint = if (hasMeeOsWallpaper && !hasFolder) {
                    I18n.tr(
                        "MEE OS «Обои» ищет пользовательские файлы в папке Wallpaper.\n" +
                            "1) Нажмите «Подключить папку Wallpaper» и подтвердите выбор.\n" +
                            "2) Откройте «Обои» внизу и один раз выберите $fileName на 2-й странице списка.",
                        "MEE OS Wallpapers scans user images in the Wallpaper folder.\n" +
                            "1) Tap \"Connect Wallpaper folder\" and confirm.\n" +
                            "2) Open system Wallpapers below and select $fileName once (page 2)."
                    )
                } else {
                    I18n.tr(
                        "Файл: $folderLabel/$fileName\n" +
                            "Выберите этот файл один раз в системных «Обоях» (на 2-й странице) — InkHome будет автоматически обновлять его при открытии каждой книги.",
                        "File: $folderLabel/$fileName\n" +
                            "Select this file once in system Wallpapers (page 2) — InkHome will automatically update it whenever you open a book."
                    )
                }
                if (card.dynamicInfoText.text != hint) card.dynamicInfoText.text = hint
            }
            return
        }

        val statusLabel = when (slotState.phase) {
            SlotPhase.IDLE -> when {
                slotState.saved == null -> WallpaperStrings.STATUS_EMPTY
                savedPreview == null -> I18n.tr("Последняя копия · без предпросмотра", "Saved copy · no preview")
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

    private fun selectSleepMode(mode: SleepWallpaperMode) {
        sleepSyncError = null
        val next = DynamicWallpaperStore.load(context).copy(sleepMode = mode)
        DynamicWallpaperStore.save(context, next)
        dynamicConfig = next
        DynamicWallpaperEngine.applyMeeOsStandbyMode(context, mode)
        render(controller.state)
        if (mode == SleepWallpaperMode.CURRENT_BOOK_COVER) {
            triggerAutoCoverSync(WallpaperSlot.SLEEP, next.sleepCoverScale)
        }
    }

    private fun selectPowerOffMode(mode: PowerOffWallpaperMode) {
        powerOffSyncError = null
        val next = DynamicWallpaperStore.load(context).copy(powerOffMode = mode)
        DynamicWallpaperStore.save(context, next)
        dynamicConfig = next
        render(controller.state)
        if (mode == PowerOffWallpaperMode.CURRENT_BOOK_COVER) {
            triggerAutoCoverSync(WallpaperSlot.POWER_OFF, next.powerOffCoverScale)
        }
    }

    private fun selectDynamicCoverScale(slot: WallpaperSlot, scale: ScaleMode) {
        val current = DynamicWallpaperStore.load(context)
        val next = when (slot) {
            WallpaperSlot.SLEEP -> current.copy(sleepCoverScale = scale)
            WallpaperSlot.POWER_OFF -> current.copy(powerOffCoverScale = scale)
        }
        DynamicWallpaperStore.save(context, next)
        dynamicConfig = next
        render(controller.state)
        triggerAutoCoverSync(slot, scale)
    }

    private fun triggerAutoCoverSync(slot: WallpaperSlot, scale: ScaleMode) {
        if (slot == WallpaperSlot.SLEEP) {
            if (sleepSyncBusy) return
            sleepSyncBusy = true
            sleepSyncError = null
        } else {
            if (powerOffSyncBusy) return
            powerOffSyncBusy = true
            powerOffSyncError = null
        }
        render(controller.state)
        DynamicWallpaperEngine.syncLatestBookCoverNow(context, slot, scale) { _, error ->
            post {
                if (slot == WallpaperSlot.SLEEP) {
                    sleepSyncBusy = false
                    sleepSyncError = error
                } else {
                    powerOffSyncBusy = false
                    powerOffSyncError = error
                }
                render(controller.state)
            }
        }
    }

    private fun buildSlotDetails(slotState: SlotUiState): String {
        val parts = mutableListOf<String>()
        val draft = slotState.draft
        if (draft != null) {
            parts.add(
                "${draft.outputWidth} × ${draft.outputHeight}, " +
                    "${formatSize(draft.outputBytesCount)}, " +
                    I18n.tr("режим «${draft.mode.label}»", "mode \"${draft.mode.label}\"")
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

        // Source mode selector row (IH-26)
        val sourceModeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val compactLabelSp = if (slot == WallpaperSlot.SLEEP) 13f else 14f
        val modeCustomButton = createPillButton(I18n.tr("Изображение", "Image")).apply {
            textSize = compactLabelSp
            setOnClickListener {
                if (slot == WallpaperSlot.SLEEP) selectSleepMode(SleepWallpaperMode.CUSTOM_IMAGE)
                else selectPowerOffMode(PowerOffWallpaperMode.CUSTOM_IMAGE)
            }
        }
        val modeCoverButton = createPillButton(
            if (slot == WallpaperSlot.SLEEP) I18n.tr("Обложка", "Cover")
            else I18n.tr("Обложка книги", "Book cover")
        ).apply {
            textSize = compactLabelSp
            setOnClickListener {
                if (slot == WallpaperSlot.SLEEP) selectSleepMode(SleepWallpaperMode.CURRENT_BOOK_COVER)
                else selectPowerOffMode(PowerOffWallpaperMode.CURRENT_BOOK_COVER)
            }
        }
        sourceModeRow.addView(modeCustomButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f))
        sourceModeRow.addView(modeCoverButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f).apply {
            marginStart = context.wpDp(6)
        })
        val modePageButton = if (slot == WallpaperSlot.SLEEP) {
            createPillButton(I18n.tr("Страница", "Page")).apply {
                textSize = compactLabelSp
                setOnClickListener { selectSleepMode(SleepWallpaperMode.CURRENT_PAGE) }
            }.also {
                sourceModeRow.addView(it, LinearLayout.LayoutParams(0, context.wpDp(48), 1f).apply {
                    marginStart = context.wpDp(6)
                })
            }
        } else null
        root.addView(sourceModeRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.wpDp(10)
        })

        // Dynamic mode panel (Book cover / Current page)
        val dynamicPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
        }
        val dynamicScaleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val dynamicFitButton = createPillButton(ScaleMode.FIT.label).apply {
            setOnClickListener { selectDynamicCoverScale(slot, ScaleMode.FIT) }
        }
        val dynamicCropButton = createPillButton(ScaleMode.CROP.label).apply {
            setOnClickListener { selectDynamicCoverScale(slot, ScaleMode.CROP) }
        }
        dynamicScaleRow.addView(dynamicFitButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f))
        dynamicScaleRow.addView(dynamicCropButton, LinearLayout.LayoutParams(0, context.wpDp(48), 1f).apply {
            marginStart = context.wpDp(8)
        })
        dynamicPanel.addView(dynamicScaleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val dynamicFolderButton = createPillButton(I18n.tr("Подключить папку Wallpaper", "Connect Wallpaper folder")).apply {
            setOnClickListener { onRequestPickWallpaperFolder() }
        }
        dynamicPanel.addView(dynamicFolderButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(48)).apply {
            topMargin = context.wpDp(6)
        })

        val dynamicRefreshButton = createPillButton(I18n.tr("Обновить обложку сейчас", "Update cover now")).apply {
            setOnClickListener {
                val cfg = DynamicWallpaperStore.load(context)
                val scale = if (slot == WallpaperSlot.SLEEP) cfg.sleepCoverScale else cfg.powerOffCoverScale
                triggerAutoCoverSync(slot, scale)
            }
        }
        dynamicPanel.addView(dynamicRefreshButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.wpDp(48)).apply {
            topMargin = context.wpDp(6)
        })

        val dynamicInfoText = TextView(context).apply {
            setTextColor(WallpaperColors.INK)
            textSize = 14f
        }
        dynamicPanel.addView(dynamicInfoText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.wpDp(8)
        })
        root.addView(dynamicPanel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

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
            modeCustomButton = modeCustomButton,
            modeCoverButton = modeCoverButton,
            modePageButton = modePageButton,
            customBodyRow = bodyRow,
            dynamicPanel = dynamicPanel,
            dynamicScaleRow = dynamicScaleRow,
            dynamicFitButton = dynamicFitButton,
            dynamicCropButton = dynamicCropButton,
            dynamicFolderButton = dynamicFolderButton,
            dynamicRefreshButton = dynamicRefreshButton,
            dynamicInfoText = dynamicInfoText,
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
        val modeCustomButton: Button,
        val modeCoverButton: Button,
        val modePageButton: Button?,
        val customBodyRow: LinearLayout,
        val dynamicPanel: LinearLayout,
        val dynamicScaleRow: LinearLayout,
        val dynamicFitButton: Button,
        val dynamicCropButton: Button,
        val dynamicFolderButton: Button,
        val dynamicRefreshButton: Button,
        val dynamicInfoText: TextView,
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
