package app.inkhome.feature.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.inkhome.data.catalog.Entry
import app.inkhome.feature.panel.*
import app.inkhome.i18n.I18n

internal data class Shortcut(val title: String, val icon: Drawable? = null, val missing: Boolean = false)

@android.annotation.SuppressLint("ViewConstructor") // Created exclusively in code with bound data.
internal class HomeView(context: Context, private val send: (HomeAction) -> Unit) : ScrollView(context) {
    private val wide = resources.configuration.screenWidthDp > resources.configuration.screenHeightDp
    private val narrow = resources.configuration.screenWidthDp < 420
    private val column = box(true)
    private val gap = if (narrow) 16 else 22
    private val widthDp = resources.configuration.screenWidthDp - 2 * gap
    private val ink = PanelColors.INK
    private fun px(n: Int) = context.dp(n)
    private fun box(vertical: Boolean = false) = LinearLayout(context).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    init {
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Color.WHITE)
        column.setPadding(px(gap), px(8), px(gap), px(if (wide) 10 else 16))
        addView(column, LayoutParams(-1, -2))
    }

    private fun LinearLayout.place(child: View, weight: Float = 0f, w: Int = -1, h: Int = -2, top: Int = 0, left: Int = 0) {
        addView(child, LinearLayout.LayoutParams(
            if (w >= 0) px(w) else w, if (h >= 0) px(h) else h, weight
        ).apply {
            topMargin = px(top)
            marginStart = px(left)
        })
    }

    private fun label(value: String, size: Int, lines: Int = 1, serif: Boolean = false) = TextView(context).apply {
        text = value
        setTextColor(ink)
        textSize = size.toFloat()
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        if (serif) typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        includeFontPadding = false
    }

    private fun LinearLayout.rule() = addView(View(context).apply { setBackgroundColor(ink) },
        LinearLayout.LayoutParams(-1, px(1)))

    private fun glyph(kind: Glyph, size: Int = 27) = HomeGlyph(kind, px(size))

    private fun button(title: String, icon: Drawable, action: HomeAction, stacked: Boolean = false) =
        label(title, if (stacked) 14 else if (narrow) 14 else 16).apply {
            minHeight = px(if (stacked) 72 else 54)
            gravity = Gravity.CENTER
            setPadding(px(3), px(5), px(3), px(5))
            compoundDrawablePadding = px(if (narrow) 4 else 7)
            if (stacked) {
                icon.setBounds(0, 0, px(27), px(27))
                setCompoundDrawables(null, icon, null, null)
            }
            else setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            contentDescription = title
            setOnClickListener { send(action) }
        }

    private var syncTitle = I18n.tr("Синхронизация\nкниг с облаком", "Book sync\nwith cloud")
    private var syncTitleView: TextView? = null
    private var syncSubtitleView: TextView? = null
    private var syncClickBox: View? = null
    private var updateBadge: app.inkhome.integration.update.UpdateBadge =
        app.inkhome.integration.update.UpdateBadge.UpToDate
    private var updateContainer: LinearLayout? = null
    private var updateText: TextView? = null
    private var dateLabel = PanelTimeFormatter.formatDate(System.currentTimeMillis())
    private var dateTextView: TextView? = null
    private var wifiEnabled: Boolean? = null
    private var wifiSwitchDrawable: EInkSwitchDrawable? = null
    private var wifiToggleView: View? = null

    private var lastShelfTitleView: TextView? = null
    private var lastBooksContainer: LinearLayout? = null
    private var lastLayoutKey: Any? = null

    fun bindDate(label: String) {
        dateLabel = label
        dateTextView?.let { if (it.text != label) it.text = label }
    }

    fun bindWifi(enabled: Boolean?) {
        wifiEnabled = enabled
        wifiSwitchDrawable?.checked = enabled
        wifiToggleView?.contentDescription = wifiContentDescription(enabled)
    }

    private fun wifiContentDescription(enabled: Boolean?): String = when (enabled) {
        true -> I18n.tr("Wi-Fi, включён", "Wi-Fi, on")
        false -> I18n.tr("Wi-Fi, выключен", "Wi-Fi, off")
        null -> "Wi-Fi"
    }

    private fun wifiToggleControl(): View {
        val sw = EInkSwitchDrawable(context).apply { checked = wifiEnabled }
        wifiSwitchDrawable = sw
        return box().apply {
            minimumHeight = px(54)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(4), px(6), px(6), px(6))
            place(label("Wi-Fi", if (narrow) 14 else 16), w = -2)
            addView(android.widget.ImageView(context).apply {
                setImageDrawable(sw)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(sw.intrinsicWidth, sw.intrinsicHeight).apply {
                marginStart = px(if (narrow) 6 else 8)
            })
            contentDescription = wifiContentDescription(wifiEnabled)
            setOnClickListener { send(HomeAction.Wifi) }
            setOnLongClickListener {
                send(HomeAction.WifiSettings)
                true
            }
            wifiToggleView = this
        }
    }

    fun bindSync(label: String) {
        syncTitle = label
        applySyncLabel()
    }

    private fun applySyncLabel() {
        val titleTv = syncTitleView ?: return
        val subTv = syncSubtitleView ?: return
        val clickBox = syncClickBox
        val parts = syncTitle.split('\n', limit = 2)
        val mainText = parts[0].trim()
        val subText = parts.getOrNull(1)?.trim().orEmpty()
        if (titleTv.text != mainText) titleTv.text = mainText
        if (subText.isNotEmpty()) {
            if (subTv.text != subText) subTv.text = subText
            subTv.visibility = View.VISIBLE
            titleTv.textSize = (if (narrow) 13f else 14f)
        } else {
            subTv.visibility = View.GONE
            titleTv.textSize = (if (narrow) 13f else 15f)
        }
        clickBox?.contentDescription = if (subText.isNotEmpty()) "$mainText $subText" else mainText
    }

    fun bindUpdate(badge: app.inkhome.integration.update.UpdateBadge) {
        updateBadge = badge
        applyUpdatePillStyle()
    }

    private fun applyUpdatePillStyle() {
        val container = updateContainer ?: return
        val tv = updateText ?: return
        val badge = updateBadge
        val iconSize = px(if (narrow) 18 else 20)
        when (badge) {
            is app.inkhome.integration.update.UpdateBadge.Available -> {
                container.background = roundedBoxDrawable(context, fillColor = ink, radiusDp = 13f, strokeDp = 1.8f)
                tv.text = I18n.tr("Обновление · ${badge.version}", "Update · ${badge.version}")
                tv.setTextColor(Color.WHITE)
                tv.contentDescription = I18n.tr("Доступно обновление ${badge.version}", "Update ${badge.version} available")
                tv.compoundDrawablePadding = px(6)
                tv.setCompoundDrawablesWithIntrinsicBounds(HomeGlyph(Glyph.DOWNLOAD, iconSize, Color.WHITE), null, null, null)
            }
            app.inkhome.integration.update.UpdateBadge.CheckFailed -> {
                container.background = roundedBoxDrawable(context, fillColor = Color.WHITE, radiusDp = 13f, strokeDp = 1.8f)
                tv.text = I18n.tr("Обновление", "Updates")
                tv.setTextColor(ink)
                tv.contentDescription = I18n.tr("Ошибка проверки обновлений", "Update check failed")
                tv.compoundDrawablePadding = px(6)
                tv.setCompoundDrawablesWithIntrinsicBounds(HomeGlyph(Glyph.WARNING, iconSize, ink), null, null, null)
            }
            app.inkhome.integration.update.UpdateBadge.UpToDate -> {
                container.background = roundedBoxDrawable(context, fillColor = Color.WHITE, radiusDp = 13f, strokeDp = 1.8f)
                tv.text = I18n.tr("Обновление", "Updates")
                tv.setTextColor(ink)
                tv.contentDescription = I18n.tr("Текущая версия актуальна, проверить обновления", "Up to date, check for updates")
                tv.compoundDrawablePadding = px(6)
                tv.setCompoundDrawablesWithIntrinsicBounds(HomeGlyph(Glyph.CHECK_CIRCLE, iconSize, ink), null, null, null)
            }
        }
    }

    private fun populateBooks(
        books: LinearLayout,
        shelf: Shelf,
        covers: Map<String, Bitmap?>,
        options: HomeOptions,
        failed: Boolean
    ) {
        books.removeAllViews()
        val entries = shelf.entries
        if (entries.isEmpty()) books.place(emptyShelf(shelf.hasCatalog, failed))
        else when {
            options.mode == ShelfMode.EQUAL -> {
                val row = box().apply { gravity = Gravity.TOP }
                val width = minOf((widthDp / 3) - 16, if (wide) 103 else 137).coerceAtLeast(56)
                entries.forEach { row.place(tile(it, covers, width, true), 1f, 0) }
                books.place(row)
            }
            options.mode == ShelfMode.SINGLE && !wide -> {
                books.place(tile(entries.first(), covers, minOf(184, widthDp / 2), true, true))
            }
            else -> {
                val main = tile(entries.first(), covers, when {
                    wide -> 117
                    narrow -> 100
                    entries.size == 1 -> 171
                    else -> 141
                }, false, true)
                val lower = box(wide)
                entries.drop(1).forEach {
                    val tile = tile(it, covers, if (narrow) 45 else 59, false)
                    if (wide) lower.place(tile) else lower.place(tile, 1f, 0)
                }
                if (wide && entries.size > 1) {
                    val row = box()
                    row.place(main, 1.3f, 0)
                    row.place(lower, 1f, 0, left = 14)
                    books.place(row)
                } else {
                    books.place(main)
                    if (entries.size > 1) {
                        books.rule()
                        books.place(lower)
                    }
                }
            }
        }
    }

    fun render(
        shelf: Shelf, covers: Map<String, Bitmap?>, options: HomeOptions,
        shortcuts: Map<String, Shortcut>, failed: Boolean
    ) {
        val layoutKey = listOf(options.hidden, options.pins, shortcuts.entries.map { it.key to it.value.title to it.value.missing })
        val existingBooks = lastBooksContainer
        if (existingBooks != null && lastLayoutKey == layoutKey) {
            lastShelfTitleView?.let { if (it.text != shelf.title) it.text = shelf.title }
            populateBooks(existingBooks, shelf, covers, options, failed)
            return
        }
        lastLayoutKey = layoutKey
        column.removeAllViews()
        syncTitleView = null
        syncSubtitleView = null
        syncClickBox = null
        updateContainer = null
        updateText = null
        dateTextView = null
        wifiSwitchDrawable = null
        wifiToggleView = null
        val header = box()
        val titleBlock = box(true).apply { gravity = Gravity.START }
        val titleView = label(shelf.title, if (narrow) 21 else 27, 2, true)
        lastShelfTitleView = titleView
        titleBlock.place(titleView)
        val dateView = label(dateLabel, if (narrow) 13 else 15).apply {
            setTextColor(0xff444444.toInt())
        }
        dateTextView = dateView
        titleBlock.place(dateView, top = 4)
        header.place(titleBlock, 1f, 0)
        header.place(button("", glyph(Glyph.SLIDERS, 27), HomeAction.Customize).apply {
            contentDescription = I18n.tr("Настроить главный экран", "Customize home screen")
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(px(16), 0, 0, 0)
        }, w = 48)
        column.place(header)
        val books = box(true)
        lastBooksContainer = books
        populateBooks(books, shelf, covers, options, failed)
        column.place(books, 1f)
        if (Strip.QUICK !in options.hidden) {
            column.rule()
            val quick = box()
            val size = if (narrow) 19 else 25
            quick.place(wifiToggleControl(), w = -2)
            quick.place(box(), 1f, 0)
            quick.place(button(I18n.tr("Экран", "Screen"), glyph(Glyph.SCREEN, size), HomeAction.Light), w = -2)
            quick.place(box(), 1f, 0)
            quick.place(button(I18n.tr("Библиотека", "Library"), glyph(Glyph.SHELF, size), HomeAction.Library), w = -2)
            column.place(quick)
        }
        if (Strip.APPS !in options.hidden) {
            column.rule()
            val apps = box()
            for (key in options.pins) {
                val item = shortcuts.getValue(key)
                val icon = item.icon ?: when (key) {
                    READER -> glyph(Glyph.BOOK)
                    FILES -> glyph(Glyph.FOLDER)
                    DEVICE -> glyph(Glyph.GEAR)
                    else -> glyph(Glyph.GRID)
                }
                apps.place(button(item.title, icon, HomeAction.App(key), true).apply {
                    if (item.missing) {
                        setTextColor(0xff606060.toInt())
                        contentDescription = item.title + I18n.tr(", приложение недоступно", ", app unavailable")
                    }
                }, 1f, 0)
            }
            apps.place(button(I18n.tr("Приложения", "Apps"), glyph(Glyph.GRID), HomeAction.AllApps, true), 1f, 0)
            column.place(apps)
        }
        if (Strip.SYNC !in options.hidden) {
            val bottomRow = box()
            bottomRow.gravity = Gravity.CENTER_VERTICAL

            // Left half: Cloud Book Sync + settings menu (⋮)
            val sync = box()
            sync.gravity = Gravity.CENTER
            sync.background = roundedBoxDrawable(context, radiusDp = 13f, strokeDp = 1.8f)
            val syncCol = box(true).apply {
                minimumHeight = px(54)
                gravity = Gravity.CENTER
                setPadding(px(8), px(4), px(6), px(4))
                setOnClickListener { send(HomeAction.Sync) }
            }
            val primaryTitle = label("", if (narrow) 13 else 14, 1).apply {
                gravity = Gravity.CENTER
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            }
            val primarySub = label("", if (narrow) 11 else 12, 1).apply {
                gravity = Gravity.CENTER
                setTextColor(0xff444444.toInt())
            }
            syncCol.place(primaryTitle)
            syncCol.place(primarySub, top = 2)
            syncTitleView = primaryTitle
            syncSubtitleView = primarySub
            syncClickBox = syncCol
            applySyncLabel()
            sync.place(syncCol, weight = 1f, w = 0)
            sync.addView(View(context).apply { setBackgroundColor(ink) },
                LinearLayout.LayoutParams(px(1), px(26)))
            sync.place(button("", glyph(Glyph.MORE_VERT, 21), HomeAction.SyncSettings).apply {
                contentDescription = I18n.tr("Настройки синхронизации книг", "Book sync settings")
                compoundDrawablePadding = 0
                setPadding(px(10), 0, px(10), 0)
            }, w = 44)
            bottomRow.place(sync, weight = 1f, w = 0)

            // Right half: App Updates button (changes style automatically when a new release is detected)
            val updBox = box().apply {
                gravity = Gravity.CENTER
                setOnClickListener { send(HomeAction.Updates) }
            }
            val updLabel = label(I18n.tr("Обновление", "Updates"), if (narrow) 13 else 15, 1).apply {
                minHeight = px(54)
                gravity = Gravity.CENTER
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(px(10), px(4), px(10), px(4))
            }
            updBox.place(updLabel, w = -2)
            updateContainer = updBox
            updateText = updLabel
            applyUpdatePillStyle()
            bottomRow.place(updBox, weight = 1f, w = 0, left = 8)

            column.place(bottomRow, top = 8)
        }
    }

    private fun emptyShelf(hasBooks: Boolean, failed: Boolean) = box(true).apply {
        gravity = Gravity.CENTER
        setPadding(0, px(12), 0, px(14))
        val title = when {
            failed -> I18n.tr("Не удалось загрузить полку", "Could not load shelf")
            hasBooks -> I18n.tr("Выберите первую книгу", "Choose your first book")
            else -> I18n.tr("Добавьте книги на полку", "Add books to your shelf")
        }
        val hint = when {
            failed -> I18n.tr("Проверьте доступ к папкам в библиотеке.", "Check folder access in the library.")
            hasBooks -> I18n.tr("Здесь появятся последние открытые книги.", "Recently opened books will appear here.")
            else -> I18n.tr("Выберите папку в библиотеке и откройте книгу.", "Pick a folder in the library and open a book.")
        }
        place(label(title, if (narrow) 20 else 23, 2, true).apply {
            gravity = Gravity.CENTER
            compoundDrawablePadding = px(15)
            setCompoundDrawablesWithIntrinsicBounds(null, glyph(Glyph.EMPTY, if (wide) 47 else 72), null, null)
        })
        place(label(hint, 16, 3).apply { gravity = Gravity.CENTER }, top = 9)
        place(label(I18n.tr("Открыть библиотеку", "Open library"), 16).apply {
            gravity = Gravity.CENTER
            setPadding(px(22), 0, px(22), 0)
            minHeight = px(50)
            background = roundedBoxDrawable(context, fillColor = ink, radiusDp = 12f)
            setTextColor(Color.WHITE)
            setOnClickListener { send(HomeAction.Library) }
        }, w = -2, top = if (wide) 14 else 24)
    }

    private fun tile(entry: Entry, covers: Map<String, Bitmap?>, width: Int, vertical: Boolean, large: Boolean = false) =
        box(vertical).apply {
            val pad = if (large && !wide) 18 else 11
            setPadding(0, px(pad), 0, px(pad))
            if (vertical) gravity = Gravity.CENTER_HORIZONTAL
            val book = entry.book
            val author = book.author?.takeIf { it.isNotBlank() }
            val percent = entry.progress
            val subtitle = author ?: book.fileName.takeUnless { it == entry.title }
            val cover = Cover(context, covers[book.id], book.id.hashCode())
            place(cover, w = width, h = (width * 1.38).toInt())
            val description = box(true)
            val titleSize = if (large) (if (narrow) 22 else 27) else if (narrow) 15 else 18
            val align = if (vertical) Gravity.CENTER else Gravity.START
            description.place(label(entry.title, titleSize, if (large) 3 else 2, true).apply { gravity = align })
            if (subtitle != null) {
                description.place(label(subtitle, if (large) 17 else 14, if (large) 2 else 1).apply {
                    gravity = align
                }, top = if (large) 7 else 4)
            }
            if (percent != null) {
                val track = box()
                track.background = roundedBoxDrawable(context, strokeDp = 1f, radiusDp = 5f)
                if (percent > 0) {
                    track.weightSum = 100f
                    track.place(View(context).apply {
                        background = GradientDrawable().apply {
                            cornerRadius = px(5).toFloat()
                            setColor(PanelColors.INK)
                        }
                    }, percent.toFloat(), 0, 7)
                }
                description.place(track, h = 7, top = if (large) 17 else 8)
                description.place(label(if (large) I18n.tr("$percent% прочитано", "$percent% read") else "$percent%", if (large) 16 else 14)
                    .apply { gravity = align }, top = 5)
            }
            if (vertical) {
                description.setPadding(px(4), 0, px(4), 0)
                place(description, top = 14)
            } else {
                description.setPadding(0, 0, px(6), 0)
                place(description, 1f, 0, left = if (large) 20 else 11)
            }
            contentDescription = listOfNotNull(entry.title, author, percent?.let { "$it%" }).joinToString(", ")
            setOnClickListener { send(HomeAction.Read(entry)) }
        }
}
