package app.inkhome.feature.panel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Embedded InkHome top strip matching InkHome-v03.png.
 *
 * Left: Home, Back, Full Refresh, Light.
 * Right: Battery icon + percentage, HH:mm clock (no seconds), divider, Recents.
 *
 * Automatically hides itself ([View.GONE]) in [TopBarMode.NATIVE_SYSTEM_BAR] so
 * it never duplicates the stock Meebook E6 top bar.
 */
@SuppressLint("ViewConstructor")
class TopPanelBarView(
    context: Context,
    private val controller: PanelController
) : LinearLayout(context) {

    private val homeButton: ImageButton
    private val backButton: ImageButton
    private val refreshButton: ImageButton
    private val lightButton: ImageButton
    private val recentsButton: ImageButton

    private val homeIcon = PanelIconDrawable(PanelIconKind.HOME, context.dp(24))
    private val backIcon = PanelIconDrawable(PanelIconKind.BACK, context.dp(24))
    private val refreshIcon = PanelIconDrawable(PanelIconKind.REFRESH, context.dp(24))
    private val lightIcon = PanelIconDrawable(PanelIconKind.LIGHT, context.dp(24))
    private val recentsIcon = PanelIconDrawable(PanelIconKind.RECENTS, context.dp(24))
    private val batteryDrawable = BatteryIconDrawable(context.dp(28), context.dp(15))

    private val statusArea: LinearLayout
    private val batteryText: TextView
    private val clockText: TextView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(PanelColors.WHITE)
        minimumHeight = context.dp(52)
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))

        homeButton = iconButton(homeIcon, PanelStrings.ACTION_HOME) { controller.onHomePressed() }
        backButton = iconButton(backIcon, PanelStrings.ACTION_BACK) { controller.onBackPressed() }
        refreshButton = iconButton(refreshIcon, PanelStrings.ACTION_REFRESH) { controller.onFullRefreshPressed() }
        lightButton = iconButton(lightIcon, PanelStrings.ACTION_LIGHT) { controller.onLightPanelPressed() }

        addView(homeButton)
        addView(backButton)
        addView(refreshButton)
        addView(lightButton)

        // Spacer pushes status cluster & Recents to the right edge.
        addView(View(context), LayoutParams(0, 1, 1f))

        statusArea = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            setPadding(context.dp(8), 0, context.dp(8), 0)
            contentDescription = PanelStrings.ACTION_OPEN_SHADE
            setOnClickListener { controller.toggle() }
        }

        val batteryIconView = ImageView(context).apply {
            setImageDrawable(batteryDrawable)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        statusArea.addView(batteryIconView, LayoutParams(context.dp(28), context.dp(16)).apply {
            marginEnd = context.dp(5)
        })

        batteryText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 16f
            text = PanelStrings.VALUE_UNKNOWN
        }
        statusArea.addView(batteryText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = context.dp(10)
        })

        clockText = TextView(context).apply {
            setTextColor(PanelColors.INK)
            textSize = 16f
            text = PanelStrings.VALUE_UNKNOWN
        }
        statusArea.addView(clockText)
        addView(statusArea)

        // Vertical divider between clock and Recents (matches InkHome-v03.png).
        addView(View(context).apply {
            setBackgroundColor(PanelColors.INK)
        }, LayoutParams(context.dp(1).coerceAtLeast(1), context.dp(24)).apply {
            marginStart = context.dp(4)
            marginEnd = context.dp(4)
        })

        recentsButton = iconButton(recentsIcon, PanelStrings.ACTION_RECENTS) { controller.onRecentsPressed() }
        addView(recentsButton)
    }

    fun render(state: PanelState) {
        val shouldShow = state.topBarMode == TopBarMode.EMBEDDED_BAR
        visibility = if (shouldShow) VISIBLE else GONE
        if (!shouldShow) return

        applyButtonState(homeButton, homeIcon, state.capabilities.isInteractive(PanelActionKey.HOME))
        // Back is always active while the shade or custom interval dialog is open.
        val backActive = state.isExpanded || state.isCustomIntervalDialogOpen ||
            state.capabilities.isInteractive(PanelActionKey.BACK)
        applyButtonState(backButton, backIcon, backActive)
        applyButtonState(refreshButton, refreshIcon, state.capabilities.isInteractive(PanelActionKey.FULL_REFRESH))
        applyButtonState(lightButton, lightIcon, state.capabilities.isInteractive(PanelActionKey.LIGHT_PANEL))
        applyButtonState(recentsButton, recentsIcon, state.capabilities.isInteractive(PanelActionKey.RECENTS))

        batteryDrawable.percent = state.status.batteryPercent
        batteryText.text = state.batteryText()
        clockText.text = state.status.timeText
    }

    private fun iconButton(
        drawable: PanelIconDrawable,
        description: String,
        onClick: () -> Unit
    ): ImageButton = ImageButton(context).apply {
        setImageDrawable(drawable)
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER
        stateListAnimator = null
        background = GradientDrawable().apply {
            setColor(PanelColors.WHITE)
            cornerRadius = context.dpF(10f)
        }
        layoutParams = LayoutParams(context.dp(50), context.dp(48))
        setOnClickListener { onClick() }
    }

    private fun applyButtonState(button: ImageButton, icon: PanelIconDrawable, available: Boolean) {
        button.isEnabled = available
        icon.setInkColor(if (available) PanelColors.INK else PanelColors.MUTED_BORDER)
    }
}
