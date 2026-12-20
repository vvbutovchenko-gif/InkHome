package app.inkhome.feature.panel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.inkhome.contracts.Section
import app.inkhome.i18n.I18n

/**
 * Full-surface E-Ink control shade ("Шторка раскрыта") matching InkHome-v03.png.
 *
 * Displays date, Wi-Fi state, backlight controls, full E-Ink refresh interval presets
 * (3, 5, 10, 20, Off, Custom), manual refresh trigger, Wi-Fi & Wallpaper shortcuts,
 * system settings shortcut, and collapse handle. Zero animations.
 */
@SuppressLint("ViewConstructor")
class ControlShadeView(
    context: Context,
    private val controller: PanelController
) : FrameLayout(context) {

    private val manualRefreshIcon = PanelIconDrawable(PanelIconKind.REFRESH, context.dp(24))
    private val chevronUpIcon = PanelIconDrawable(PanelIconKind.CHEVRON_UP, context.dp(22))

    // Only the shade viewport owns vertical scrolling. TextView ranges (even in a
    // hidden dialog) do not say whether another page of controls is below us.
    private val scrollView = ScrollView(context).apply {
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isScrollbarFadingEnabled = false
    }
    internal fun canScrollContentDown(): Boolean = scrollView.canScrollVertically(1)

    private val lightValueText: TextView
    private val lightPowerButton: Button
    private val lightMinusButton: Button
    private val lightBarView: EInkLevelBarView
    private val lightPlusButton: Button
    private val lightControls: LinearLayout
    private val fallbackLabel: TextView
    private val lightFallbackRow: LinearLayout
    private val lightFallbackButton: Button

    private val refreshSettingsButton: Button
    private val manualRefreshButton: ImageButton
    private val refreshSummaryText: TextView
    private val presetRow1: LinearLayout
    private val presetRow2: LinearLayout
    private val systemRefreshControls: LinearLayout
    private val systemFreqButton: Button
    private val systemAppSpeedButton: Button
    private val presetButtons = linkedMapOf<Int, Button>()
    private val refreshOffButton: Button
    private val refreshCustomButton: Button

    private val feedbackText: TextView
    private val collapseRow: LinearLayout

    // Inline E-Ink modal overlay for "Своё число" (no window animations).
    private val customDialogScrim: FrameLayout
    private val customInput: EditText
    private val customErrorText: TextView
    private var lastDialogOpened: Boolean = false

    init {
        setBackgroundColor(PanelColors.WHITE)
        // Consume all touches so content behind the shade never scrolls or receives accidental clicks.
        isClickable = true
        isFocusable = true

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(16))
        }
        scrollView.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Header: "Экран" + top-right "Закрыть" pill matching other fullscreen panels
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(context).apply {
            text = PanelStrings.TITLE_CONTROL
            setTextColor(PanelColors.INK)
            textSize = 27f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val closeButton = Button(context).apply {
            text = I18n.tr("Закрыть", "Close")
            isAllCaps = false
            textSize = 15f
            setTextColor(PanelColors.INK)
            stateListAnimator = null
            minHeight = context.dp(46)
            minimumHeight = context.dp(46)
            setPadding(context.dp(14), 0, context.dp(14), 0)
            background = roundedBoxDrawable(context, radiusDp = 14f, strokeDp = 1.25f)
            contentDescription = I18n.tr("Закрыть", "Close")
            setOnClickListener { controller.collapse() }
        }
        headerRow.addView(closeButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(46)))
        column.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(16)
        })

        // 2. Backlight card ("Подсветка")
        val lightBox = createCardBox()
        val lightHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lightHeader.addView(TextView(context).apply {
            text = PanelStrings.SECTION_LIGHT
            setTextColor(PanelColors.INK)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        lightValueText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 18f
        }
        lightHeader.addView(lightValueText)
        lightPowerButton = createPillButton(I18n.tr("Выкл.", "Off")).apply {
            setOnClickListener { controller.toggleLight() }
        }
        lightHeader.addView(lightPowerButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(48)).apply {
            marginStart = context.dp(12)
        })
        lightBox.addView(lightHeader)

        lightControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lightMinusButton = createPillButton("−").apply {
            contentDescription = PanelStrings.LIGHT_DECREASE
            textSize = 22f
            setOnClickListener { controller.stepLight(-1) }
        }
        lightBarView = EInkLevelBarView(context).apply {
            onLevelPreview = { preview ->
                lightValueText.text = preview?.let { "$it%" } ?: controller.state.lightValueText()
            }
            onLevelSelected = { percent -> controller.setLight(percent) }
        }
        lightPlusButton = createPillButton("+").apply {
            contentDescription = PanelStrings.LIGHT_INCREASE
            textSize = 22f
            setOnClickListener { controller.stepLight(+1) }
        }
        lightControls.addView(lightMinusButton, LinearLayout.LayoutParams(context.dp(56), context.dp(48)))
        lightControls.addView(lightBarView, LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
            marginStart = context.dp(12)
            marginEnd = context.dp(12)
        })
        lightControls.addView(lightPlusButton, LinearLayout.LayoutParams(context.dp(56), context.dp(48)))
        lightBox.addView(lightControls, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        })

        // Honest fallback row shown only when direct SetLight is unavailable.
        lightFallbackRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
        }
        fallbackLabel = TextView(context).apply {
            text = PanelStrings.LIGHT_UNAVAILABLE_HINT
            setTextColor(PanelColors.MUTED)
            textSize = 14f
        }
        lightFallbackButton = createPillButton(PanelStrings.LIGHT_OPEN_SYSTEM).apply {
            textSize = 14f
            minHeight = context.dp(44)
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
            setOnClickListener { controller.onLightPanelPressed() }
        }
        lightFallbackRow.addView(fallbackLabel, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = context.dp(8)
        })
        lightFallbackRow.addView(lightFallbackButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(44)))
        lightBox.addView(lightFallbackRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })

        column.addView(lightBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(16)
        })

        // 4. Full refresh card ("Полное обновление")
        val refreshBox = createCardBox()
        val refreshHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        refreshHeader.addView(TextView(context).apply {
            text = PanelStrings.SECTION_REFRESH
            setTextColor(PanelColors.INK)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        refreshSettingsButton = createPillButton(I18n.tr("Настройки экрана", "Display settings")).apply {
            setOnClickListener { controller.openSettings(Section.REFRESH) }
        }
        refreshHeader.addView(refreshSettingsButton)
        manualRefreshButton = ImageButton(context).apply {
            setImageDrawable(manualRefreshIcon)
            contentDescription = PanelStrings.ACTION_REFRESH
            scaleType = ImageView.ScaleType.CENTER
            stateListAnimator = null
            setBackgroundColor(PanelColors.WHITE)
            setOnClickListener { controller.onFullRefreshPressed() }
        }
        refreshHeader.addView(manualRefreshButton, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
        refreshBox.addView(refreshHeader)

        refreshSummaryText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 16f
        }
        refreshBox.addView(refreshSummaryText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(4)
            bottomMargin = context.dp(14)
        })

        // Row 1: 3, 5, 10, 20 (shown only when device has no system refresh frequency screen)
        presetRow1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        RefreshInterval.PRESET_VALUES.forEachIndexed { index, value ->
            val btn = createPillButton(value.toString()).apply {
                setOnClickListener { controller.selectRefreshInterval(RefreshInterval.Every(value)) }
            }
            presetButtons[value] = btn
            presetRow1.addView(btn, LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
                if (index > 0) marginStart = context.dp(10)
            })
        }
        refreshBox.addView(presetRow1, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Row 2: Выкл., Своё число
        presetRow2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        refreshOffButton = createPillButton(PanelStrings.REFRESH_OFF).apply {
            setOnClickListener { controller.selectRefreshInterval(RefreshInterval.Off) }
        }
        refreshCustomButton = createPillButton(PanelStrings.REFRESH_CUSTOM).apply {
            setOnClickListener { controller.openCustomIntervalDialog() }
        }
        presetRow2.addView(refreshOffButton, LinearLayout.LayoutParams(0, context.dp(48), 1f))
        presetRow2.addView(refreshCustomButton, LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
            marginStart = context.dp(10)
        })
        refreshBox.addView(presetRow2, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })

        // System-wide refresh controls (MEE OS frequency + per-app speed settings)
        systemRefreshControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = GONE
        }
        systemFreqButton = createPillButton(I18n.tr("Частота полного обновления (MEE OS)", "Full refresh frequency (MEE OS)")).apply {
            textSize = 15.5f
            setOnClickListener { controller.onSystemRefreshFrequencyPressed() }
        }
        systemAppSpeedButton = createPillButton(I18n.tr("Скорость обновления приложений (MEE OS)", "Per-app refresh speed (MEE OS)")).apply {
            textSize = 15.5f
            setOnClickListener { controller.openSettings(Section.REFRESH) }
        }
        systemRefreshControls.addView(systemFreqButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(48)))
        systemRefreshControls.addView(systemAppSpeedButton, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dp(48)).apply {
            topMargin = context.dp(10)
        })
        refreshBox.addView(systemRefreshControls, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        column.addView(refreshBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(16)
        })

        // 5. Inline status / error feedback (shown only when an action reports info/unsupported/failure)
        feedbackText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 15f
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            background = roundedBoxDrawable(
                context = context,
                fillColor = PanelColors.FEEDBACK_BG,
                strokeColor = PanelColors.BORDER,
                strokeDp = 1f,
                radiusDp = 10f
            )
            visibility = GONE
            setOnClickListener { controller.clearFeedback() }
        }
        column.addView(feedbackText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        })

        // Spacer so "Свернуть" sits cleanly near the bottom on 1072x1448 screens.
        column.addView(View(context), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 7. Collapse control ("^ Свернуть")
        collapseRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = context.dp(52)
            contentDescription = PanelStrings.ACTION_COLLAPSE
            setOnClickListener { controller.collapse() }
        }
        collapseRow.addView(ImageView(context).apply {
            setImageDrawable(chevronUpIcon)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(context.dp(22), context.dp(22)).apply {
            marginEnd = context.dp(8)
        })
        collapseRow.addView(TextView(context).apply {
            text = PanelStrings.ACTION_COLLAPSE
            setTextColor(PanelColors.INK)
            textSize = 18f
        })
        column.addView(collapseRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(12)
        })

        // 8. Inline Custom Interval Modal Overlay ("Свой интервал")
        customDialogScrim = FrameLayout(context).apply {
            setBackgroundColor(PanelColors.DIALOG_SCRIM)
            visibility = GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { controller.dismissCustomIntervalDialog() }
        }
        val dialogCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBoxDrawable(
                context = context,
                fillColor = PanelColors.WHITE,
                strokeColor = PanelColors.INK,
                strokeDp = 1.5f,
                radiusDp = 16f
            )
            setPadding(context.dp(20), context.dp(18), context.dp(20), context.dp(18))
            isClickable = true
        }
        dialogCard.addView(TextView(context).apply {
            text = PanelStrings.CUSTOM_DIALOG_TITLE
            setTextColor(PanelColors.INK)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
        })
        dialogCard.addView(TextView(context).apply {
            text = PanelStrings.CUSTOM_DIALOG_HINT
            setTextColor(PanelColors.INK)
            textSize = 16f
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
            bottomMargin = context.dp(12)
        })

        customInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(PanelColors.INK)
            textSize = 18f
            minHeight = context.dp(48)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = roundedBoxDrawable(
                context = context,
                fillColor = PanelColors.WHITE,
                strokeColor = PanelColors.INK,
                strokeDp = 1.5f,
                radiusDp = 10f
            )
            contentDescription = PanelStrings.CUSTOM_DIALOG_HINT
        }
        dialogCard.addView(customInput, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        customErrorText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            visibility = GONE
        }
        dialogCard.addView(customErrorText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })

        val dialogActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelButton = createPillButton(PanelStrings.CUSTOM_DIALOG_CANCEL).apply {
            setOnClickListener { controller.dismissCustomIntervalDialog() }
        }
        val applyButton = createPillButton(PanelStrings.CUSTOM_DIALOG_APPLY).apply {
            setOnClickListener { controller.submitCustomInterval(customInput.text?.toString().orEmpty()) }
        }
        stylePill(applyButton, selected = true, enabled = true)
        dialogActions.addView(cancelButton, LinearLayout.LayoutParams(0, context.dp(48), 1f))
        dialogActions.addView(applyButton, LinearLayout.LayoutParams(0, context.dp(48), 1f).apply {
            marginStart = context.dp(12)
        })
        dialogCard.addView(dialogActions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(16)
        })

        customDialogScrim.addView(dialogCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            marginStart = context.dp(24)
            marginEnd = context.dp(24)
        })
        addView(customDialogScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun render(state: PanelState) {
        if (lastDialogOpened && !state.isCustomIntervalDialogOpen) {
            customInput.clearFocus()
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(windowToken, 0)
        }
        visibility = if (state.isExpanded) VISIBLE else GONE
        if (!state.isExpanded) {
            customDialogScrim.visibility = GONE
            lastDialogOpened = false
            return
        }

        // Backlight card
        val setLightAvailable = state.capabilities.isInteractive(PanelActionKey.SET_LIGHT)
        val lightPanelAvailable = state.capabilities.isInteractive(PanelActionKey.LIGHT_PANEL)
        lightControls.visibility = if (setLightAvailable) VISIBLE else GONE
        lightValueText.text = state.lightValueText()
        val canToggle = setLightAvailable && state.canSwitchLightOff && state.lightPercent != null
        lightPowerButton.visibility = if (canToggle) VISIBLE else GONE
        lightPowerButton.text = if (state.lightPercent == 0) I18n.tr("Вкл.", "On") else I18n.tr("Выкл.", "Off")
        stylePill(lightPowerButton, selected = false, enabled = canToggle)
        fallbackLabel.text = if (lightPanelAvailable) PanelStrings.LIGHT_UNAVAILABLE_HINT
            else I18n.tr(
                "Нажмите лампу в верхней строке или откройте системные настройки подсветки.",
                "Use the system top-bar light control or system display settings."
            )
        lightFallbackButton.visibility = if (lightPanelAvailable) VISIBLE else GONE
        stylePill(lightMinusButton, selected = false, enabled = setLightAvailable)
        stylePill(lightPlusButton, selected = false, enabled = setLightAvailable)
        lightBarView.bind(
            state.lightPercent,
            step = controller.lightStepPercent,
            enabled = setLightAvailable,
            min = if (state.canSwitchLightOff) 0 else 1
        )
        lightFallbackRow.visibility = if (setLightAvailable) GONE else VISIBLE
        stylePill(lightFallbackButton, selected = false, enabled = lightPanelAvailable)

        // Full refresh card
        val manualRefreshAvailable = state.capabilities.isInteractive(PanelActionKey.FULL_REFRESH)
        manualRefreshButton.isEnabled = manualRefreshAvailable
        manualRefreshIcon.setInkColor(if (manualRefreshAvailable) PanelColors.INK else PanelColors.MUTED_BORDER)
        val hasAppRefreshSettings = state.capabilities.isInteractive(PanelActionKey.REFRESH_SETTINGS)
        if (state.systemRefreshManaged) {
            refreshSettingsButton.visibility = View.GONE
            presetRow1.visibility = View.GONE
            presetRow2.visibility = View.GONE
            systemRefreshControls.visibility = View.VISIBLE
            systemAppSpeedButton.visibility = if (hasAppRefreshSettings) View.VISIBLE else View.GONE
            val freq = state.systemRefreshFrequency
            refreshSummaryText.text = when {
                freq == null -> I18n.tr("Управляется настройками системы MEE OS", "Managed by MEE OS system settings")
                freq <= 0 -> I18n.tr("Системная частота MEE OS: отключено (Никогда)", "MEE OS system frequency: off (Never)")
                else -> I18n.tr("Системная частота MEE OS: каждые $freq переходов", "MEE OS system frequency: every $freq turns")
            }
        } else {
            systemRefreshControls.visibility = View.GONE
            presetRow1.visibility = View.VISIBLE
            presetRow2.visibility = View.VISIBLE
            refreshSettingsButton.visibility = if (hasAppRefreshSettings) View.VISIBLE else View.GONE
            val automatic = state.capabilities.isInteractive(PanelActionKey.AUTO_REFRESH)
            refreshSummaryText.text = buildString {
                append(state.refreshSummaryText())
                if (!automatic && state.refreshInterval != RefreshInterval.Off) {
                    append(I18n.tr("\nАвтообновление недоступно. Выбор сохранён.", "\nAuto-refresh unavailable. Selection saved."))
                }
                if (!manualRefreshAvailable) {
                    append(I18n.tr("\nВручную — значком обновления в верхней строке.", "\nUse the system top-bar icon for manual refresh."))
                }
            }

            val activeInterval = state.refreshInterval
            presetButtons.forEach { (value, button) ->
                val selected = activeInterval is RefreshInterval.Every && activeInterval.transitions == value
                stylePill(button, selected = selected, enabled = true)
            }
            stylePill(refreshOffButton, selected = activeInterval == RefreshInterval.Off, enabled = true)
            stylePill(refreshCustomButton, selected = state.isCustomIntervalSelected, enabled = true)
        }

        // Feedback banner
        val feedbackMessage = when (val fb = state.feedback) {
            PanelFeedback.None -> null
            is PanelFeedback.Info -> fb.message
            is PanelFeedback.Unsupported -> fb.reason
            is PanelFeedback.Failure -> fb.reason
        }
        if (feedbackMessage.isNullOrBlank()) {
            feedbackText.visibility = GONE
        } else {
            feedbackText.text = feedbackMessage
            feedbackText.visibility = VISIBLE
        }

        // Custom interval dialog overlay
        if (state.isCustomIntervalDialogOpen) {
            customDialogScrim.visibility = VISIBLE
            if (!lastDialogOpened) {
                val prefill = state.lastCustomInterval.toString()
                customInput.setText(prefill)
                customInput.selectAll()
                lastDialogOpened = true
            }
            val err = state.customIntervalError
            if (err.isNullOrBlank()) {
                customErrorText.visibility = GONE
            } else {
                customErrorText.text = err
                customErrorText.visibility = VISIBLE
            }
        } else {
            customDialogScrim.visibility = GONE
            lastDialogOpened = false
        }
    }

    private fun createCardBox(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBoxDrawable(
            context = context,
            fillColor = PanelColors.WHITE,
            strokeColor = PanelColors.BORDER,
            strokeDp = 1.5f,
            radiusDp = 16f
        )
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(16))
    }

    private fun createPillButton(label: String): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 17f
        minHeight = context.dp(48)
        minimumHeight = context.dp(48)
        minimumWidth = context.dp(48)
        stateListAnimator = null
        setPadding(context.dp(10), 0, context.dp(10), 0)
        stylePill(this, selected = false, enabled = true)
    }

    private fun stylePill(button: Button, selected: Boolean, enabled: Boolean) {
        val styleKey = (if (selected) 2 else 0) or (if (enabled) 1 else 0)
        if (button.tag == styleKey) return
        button.tag = styleKey
        button.isEnabled = enabled
        val bg = when {
            !enabled -> PanelColors.WHITE
            selected -> PanelColors.INK
            else -> PanelColors.WHITE
        }
        val fg = when {
            !enabled -> PanelColors.MUTED_BORDER
            selected -> PanelColors.WHITE
            else -> PanelColors.INK
        }
        val border = if (enabled) PanelColors.BORDER else PanelColors.MUTED_BORDER
        button.setTextColor(fg)
        button.background = roundedBoxDrawable(
            context = context,
            fillColor = bg,
            strokeColor = border,
            strokeDp = 1.25f,
            radiusDp = 14f
        )
    }
}
