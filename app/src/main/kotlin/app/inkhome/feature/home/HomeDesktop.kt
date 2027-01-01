package app.inkhome.feature.home

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.widget.Toast
import app.inkhome.R
import app.inkhome.integration.settings.InkHomeGestureAction
import app.inkhome.integration.settings.ShelfFocusNavigator
import app.inkhome.data.catalog.LibraryIO
import app.inkhome.data.catalog.LocalCatalog
import app.inkhome.feature.panel.dp
import app.inkhome.i18n.AppLanguagePreference
import app.inkhome.i18n.AppLanguageStore
import app.inkhome.i18n.I18n

/** Activity-scoped shelf. Does no package enumeration until an app list is requested. */
internal class HomeDesktop(
    private val host: Activity,
    private val homeEntry: Boolean,
    private val send: (HomeAction) -> Unit
) {
    val view = HomeView(host, send)
    private val prefs = HomePreferences(host)
    private var options = prefs.read()
    private var generation = 0
    private data class CoverKey(val path: String, val timestamp: Long, val bytes: Long)
    // Access only from the serial LibraryIO queue. At most three current thumbnails.
    private val cache = mutableMapOf<CoverKey, Bitmap>()
    private var window: android.app.Dialog? = null
    private val pm = host.packageManager
    private val deviceProfile by lazy { app.inkhome.integration.device.EinkDeviceProfileRegistry.current(host) }
    private val usable get() = !host.isDestroyed && !host.isFinishing

    private var browse: ((InkHomeGestureAction) -> Unit)? = null

    fun step(action: InkHomeGestureAction) { browse?.invoke(action) }

    fun resume() {
        browse = null
        val token = ++generation
        var state = prefs.read()
        val migrated = migrateLegacyFilesPin(state)
        if (migrated != state) {
            prefs.save(migrated)
            state = migrated
        }
        options = state
        LibraryIO.submit {
            val result = runCatching { homeShelf(LocalCatalog.get(host).rows(), ShelfMode.FEATURED) }
            val shelf = result.getOrDefault(Shelf(emptyList(), false))
            val paths = shelf.entries.associate { entry ->
                val key = entry.book.coverUri?.let { uri ->
                    runCatching {
                        val file = File(requireNotNull(Uri.parse(uri).path))
                        if (file.isFile) CoverKey(file.path, file.lastModified(), file.length()) else null
                    }.getOrNull()
                }
                entry.book.id to key
            }
            cache.keys.retainAll(paths.values.filterNotNull().toSet())
            val bitmaps = paths.mapValues { (_, key) ->
                if (key == null) null else cache[key] ?: runCatching {
                    BitmapFactory.decodeFile(key.path)?.also { cache[key] = it }
                }.getOrNull()
            }
            val buttons = state.pins.associateWith { shortcut(it, state.reader) }
            host.runOnUiThread {
                if (!usable || generation != token) return@runOnUiThread
                var index = 0
                fun render() = view.render(shelf.atIndex(index, state.mode), bitmaps, state, buttons, result.isFailure)
                render()
                browse = { action ->
                    val next = ShelfFocusNavigator.step(index, shelf.entries.size, action)
                    if (next >= 0 && next != index && generation == token) {
                        index = next
                        render()
                    }
                }
            }
        }
    }

    fun pause() { generation++ }
    fun closeMenu() {
        window?.dismiss()
        window = null
    }

    private fun update(next: HomeOptions) {
        prefs.save(next)
        resume()
    }

    private fun dialog(title: String) = AlertDialog.Builder(host).setTitle(title).setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
    private fun show(builder: AlertDialog.Builder) {
        if (!usable) return
        closeMenu()
        window = builder.show()
    }

    private fun pick(title: String, names: List<String>, choose: (Int) -> Unit) {
        show(dialog(title).setItems(names.toTypedArray()) { _, index -> choose(index) })
    }

    private data class SettingsTile(
        val title: String,
        val subtitle: String,
        val glyph: Glyph,
        val onClick: () -> Unit
    )

    private fun shelfModeShortLabel(mode: ShelfMode): String = when (mode) {
        ShelfMode.FEATURED -> I18n.tr("1 крупная + 2", "1 large + 2")
        ShelfMode.SINGLE -> I18n.tr("Одна книга", "Single book")
        ShelfMode.EQUAL -> I18n.tr("3 в ряд", "3 in a row")
    }

    private fun chooseLanguage() {
        val current = AppLanguageStore.loadPreference(host)
        show(
            dialog(I18n.tr("Язык интерфейса", "Interface language")).setSingleChoiceItems(
                AppLanguageStore.optionLabels(),
                current.ordinal
            ) { d, i ->
                d.dismiss()
                val next = AppLanguagePreference.entries[i]
                if (next != current) {
                    AppLanguageStore.savePreference(host, next)
                    host.recreate()
                }
            }
        )
    }

    fun customize() {
        if (!usable) return
        val readerName = shortcut(READER, options.reader).title
        val diagReporter = app.inkhome.integration.diagnostics.CrashLogReporter.get(host)
        val diagSubtitle = when {
            diagReporter.hasSavedReport() -> I18n.tr("Есть отчёт о сбое", "Crash report saved")
            diagReporter.isEnabled() -> I18n.tr("Лог сбоя: вкл.", "Crash log: on")
            else -> I18n.tr("Лог сбоя: выкл.", "Crash log: off")
        }
        val tiles = mutableListOf(
            SettingsTile(I18n.tr("Экран", "Screen"), I18n.tr("Свет и обновление", "Light & refresh"), Glyph.SCREEN) { send(HomeAction.ControlPanel) },
            SettingsTile(I18n.tr("Макет полки", "Shelf layout"), shelfModeShortLabel(options.mode), Glyph.LAYOUT) {
                show(dialog(I18n.tr("Макет полки на главном экране", "Home shelf layout")).setSingleChoiceItems(
                    ShelfMode.entries.map { it.label }.toTypedArray(), options.mode.ordinal
                ) { d, i ->
                    d.dismiss()
                    update(options.copy(mode = ShelfMode.entries[i]))
                })
            },
            SettingsTile(I18n.tr("Читалка", "Reader"), readerName, Glyph.BOOK) { chooseReader() },
            SettingsTile(I18n.tr("Быстрые ярлыки", "Quick shortcuts"), I18n.tr("Нижний ряд", "Bottom row"), Glyph.PINS) { choosePin() },
            SettingsTile(I18n.tr("Блоки экрана", "Home blocks"), I18n.tr("Показать / скрыть", "Show / hide"), Glyph.EYE) { visibility() },
            SettingsTile(I18n.tr("Жесты экрана", "Home gestures"), I18n.tr("Свайпы на главном", "Home swipes"), Glyph.GESTURE) { send(HomeAction.Gestures) },
            SettingsTile(I18n.tr("Питание и кнопки", "Power & keys"), I18n.tr("Сон, клавиши, жесты", "Sleep, keys, gestures"), Glyph.POWER) { send(HomeAction.Hardware) },
            SettingsTile(I18n.tr("Заставки", "Wallpapers"), I18n.tr("Сон и выключение", "Sleep & power-off"), Glyph.WALLPAPER) { send(HomeAction.Wallpaper) },
            SettingsTile(I18n.tr("Библиотека", "Library"), I18n.tr("Все книги и папки", "All books & folders"), Glyph.SHELF) { send(HomeAction.Library) },
            SettingsTile(I18n.tr("Диагностика", "Diagnostics"), diagSubtitle, Glyph.DOC) { send(HomeAction.Diagnostics) },
            SettingsTile(deviceProfile.systemSettingsTitle, I18n.tr("Система ридера", "Device system"), Glyph.GEAR) { send(HomeAction.App(DEVICE)) },
            SettingsTile(I18n.tr("Домашний экран", "Home screen"), I18n.tr("Выбор лаунчера", "Choose launcher"), Glyph.HOME) { send(HomeAction.SystemHome) }
        )
        if (!homeEntry) {
            tiles += SettingsTile(I18n.tr("Закрыть InkHome", "Close InkHome"), I18n.tr("Выйти из просмотра", "Exit preview"), Glyph.CLOSE) { send(HomeAction.Close) }
        }
        showSettingsGrid(tiles)
    }

    private fun showSettingsGrid(tiles: List<SettingsTile>) {
        if (!usable) return
        closeMenu()
        val wide = host.resources.configuration.screenWidthDp > host.resources.configuration.screenHeightDp
        val narrow = host.resources.configuration.screenWidthDp < 420
        val columns = when {
            wide -> 4
            narrow -> 2
            else -> 3
        }
        val root = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(host.dp(18), host.dp(14), host.dp(18), host.dp(14))
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                    )
                    v.setPadding(bars.left + host.dp(18), bars.top + host.dp(14), bars.right + host.dp(18), bars.bottom + host.dp(14))
                    insets
                }
            }
        }
        val header = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val titleCol = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        titleCol.addView(android.widget.TextView(host).apply {
            text = I18n.tr("Настройки InkHome", "InkHome Settings")
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            textSize = 25f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        })
        titleCol.addView(android.widget.TextView(host).apply {
            text = "InkHome ${app.inkhome.BuildConfig.VERSION_NAME}"
            setTextColor(app.inkhome.feature.panel.PanelColors.MUTED)
            textSize = 13f
            includeFontPadding = false
        }, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = host.dp(3) })
        header.addView(titleCol, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val langBtn = android.widget.Button(host).apply {
            text = AppLanguageStore.shortBadge(AppLanguageStore.loadPreference(host))
            isAllCaps = false
            textSize = 14.5f
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            stateListAnimator = null
            minHeight = host.dp(46)
            minimumHeight = host.dp(46)
            setPadding(host.dp(12), 0, host.dp(12), 0)
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, radiusDp = 14f, strokeDp = 1.25f)
            contentDescription = I18n.tr("Язык интерфейса", "Interface language")
            setOnClickListener { chooseLanguage() }
        }
        header.addView(langBtn, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, host.dp(46)
        ).apply { marginEnd = host.dp(8) })

        val closeBtn = android.widget.Button(host).apply {
            text = I18n.tr("Закрыть", "Close")
            isAllCaps = false
            textSize = 15f
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            stateListAnimator = null
            minHeight = host.dp(46)
            minimumHeight = host.dp(46)
            setPadding(host.dp(14), 0, host.dp(14), 0)
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, radiusDp = 14f, strokeDp = 1.25f)
            setOnClickListener { closeMenu() }
        }
        header.addView(closeBtn, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, host.dp(46)
        ))
        root.addView(header, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        root.addView(android.view.View(host).apply {
            setBackgroundColor(app.inkhome.feature.panel.PanelColors.INK)
        }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, host.dp(1)).apply {
            topMargin = host.dp(10)
            bottomMargin = host.dp(14)
        })

        val grid = android.widget.GridView(host).apply {
            numColumns = columns
            verticalSpacing = host.dp(10)
            horizontalSpacing = host.dp(10)
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isScrollbarFadingEnabled = false
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = tiles.size
                override fun getItem(position: Int): Any = tiles[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val card = (convertView as? android.widget.LinearLayout) ?: android.widget.LinearLayout(host).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        gravity = android.view.Gravity.CENTER
                        setPadding(host.dp(8), host.dp(10), host.dp(8), host.dp(8))
                        minimumHeight = host.dp(if (wide) 106 else 112)
                        background = app.inkhome.feature.panel.roundedBoxDrawable(host, radiusDp = 14f, strokeDp = 1.25f)
                        addView(android.widget.ImageView(host).apply {
                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }, android.widget.LinearLayout.LayoutParams(host.dp(32), host.dp(32)))
                        addView(android.widget.TextView(host).apply {
                            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
                            textSize = 14.5f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = android.view.Gravity.CENTER_HORIZONTAL
                            includeFontPadding = false
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = host.dp(8) })
                        addView(android.widget.TextView(host).apply {
                            setTextColor(app.inkhome.feature.panel.PanelColors.MUTED)
                            textSize = 12f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = android.view.Gravity.CENTER_HORIZONTAL
                            includeFontPadding = false
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = host.dp(4) })
                    }
                    val item = tiles[position]
                    val iconView = card.getChildAt(0) as android.widget.ImageView
                    val titleView = card.getChildAt(1) as android.widget.TextView
                    val subView = card.getChildAt(2) as android.widget.TextView
                    iconView.setImageDrawable(HomeGlyph(item.glyph, host.dp(32)))
                    titleView.text = item.title
                    subView.text = item.subtitle
                    card.contentDescription = "${item.title}, ${item.subtitle}"
                    return card
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                val chosen = tiles[position]
                closeMenu()
                chosen.onClick()
            }
        }
        root.addView(grid, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val availableUpdate = app.inkhome.integration.update.AppUpdateSession.get(host).availableRelease()
        val hasUpdate = availableUpdate != null
        val updateFg = if (hasUpdate) android.graphics.Color.WHITE else app.inkhome.feature.panel.PanelColors.INK
        val updateBg = if (hasUpdate) app.inkhome.feature.panel.PanelColors.INK else android.graphics.Color.WHITE
        val updateBar = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            minimumHeight = host.dp(48)
            setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(6))
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, fillColor = updateBg, radiusDp = 14f, strokeDp = 1.4f)
            val icon = HomeGlyph(Glyph.DOWNLOAD, host.dp(20), updateFg)
            val tv = android.widget.TextView(host).apply {
                text = if (hasUpdate) {
                    I18n.tr("Доступно обновление · InkHome ${availableUpdate!!.version}", "Update available · InkHome ${availableUpdate!!.version}")
                } else {
                    I18n.tr("Обновление InkHome · v${app.inkhome.BuildConfig.VERSION_NAME}", "InkHome Updates · v${app.inkhome.BuildConfig.VERSION_NAME}")
                }
                setTextColor(updateFg)
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                compoundDrawablePadding = host.dp(8)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            }
            addView(tv)
            setOnClickListener {
                closeMenu()
                send(HomeAction.Updates)
            }
        }
        root.addView(updateBar, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, host.dp(48)
        ).apply { topMargin = host.dp(10) })

        val created = android.app.Dialog(host, R.style.InkTheme).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCancelable(true)
            setOnDismissListener { if (this@HomeDesktop.window === this) this@HomeDesktop.window = null }
            this.window?.apply {
                setWindowAnimations(0)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        }
        window = created
        created.show()
    }

    private fun visibility() {
        val visible = Strip.entries.map { it !in options.hidden }.toBooleanArray()
        show(dialog(I18n.tr("Видимые панели", "Visible sections"))
            .setMultiChoiceItems(Strip.entries.map { it.label }.toTypedArray(), visible) { _, i, on -> visible[i] = on }
            .setPositiveButton(I18n.tr("Сохранить", "Save")) { _, _ ->
                update(options.copy(hidden = Strip.entries.filterNot { visible[it.ordinal] }.toSet()))
            })
    }

    private fun describeApp(packageName: String, className: String): String = when {
        packageName == "com.haoqing.app.hqreader" && className.contains("Setting", ignoreCase = true) ->
            I18n.tr("Полные настройки MEE OS (экран, жесты, питание)", "Full MEE OS settings (display, gestures, power)")
        packageName == "com.haoqing.app.hqreader" && className.contains("Dict", ignoreCase = true) ->
            I18n.tr("Словарь MEE OS", "MEE OS Dictionary")
        packageName == "com.haoqing.app.hqreader" && className.contains("Schedule", ignoreCase = true) ->
            I18n.tr("Календарь и расписание MEE OS", "MEE OS Calendar & Schedule")
        packageName == "com.haoqing.app.hqreader" && className.contains("File", ignoreCase = true) ->
            I18n.tr("Файлы MEE OS (встроенный проводник)", "MEE OS Files (built-in file manager)")
        packageName == "com.haoqing.app.hqreader" && className.contains("Books", ignoreCase = true) ->
            I18n.tr("Штатная библиотека Meebook", "Stock Meebook Library")
        packageName == "com.haoqing.app.hqreader" && className.contains("Store", ignoreCase = true) ->
            I18n.tr("Книжный магазин Meebook", "Meebook Book Store")
        packageName == "com.haoqing.app.hqreader" -> I18n.tr("Штатная оболочка Meebook", "Stock Meebook launcher")
        packageName == "com.android.settings" -> I18n.tr("Системные настройки Android", "Android System Settings")
        packageName == "com.haoqing.app.fileCloud" -> I18n.tr("Облачные файлы MEE OS", "MEE OS Cloud Files")
        packageName == "com.haoqing.appstore" -> I18n.tr("Магазин приложений Meebook", "Meebook App Store")
        packageName == "com.haoqing.floatingbutton" -> I18n.tr("Плавающая кнопка MEE OS", "MEE OS Floating Button")
        packageName == "com.haoqing.wifitransfer" -> I18n.tr("Передача файлов по Wi-Fi (MEE OS)", "Wi-Fi File Transfer (MEE OS)")
        packageName == "com.android.documentsui" -> I18n.tr("Системный проводник Android", "Android File Manager")
        packageName == ALREADER -> I18n.tr("Читалка AlReaderX", "AlReaderX Reader")
        packageName == "info.plateaukao.einkbro" -> I18n.tr("Браузер для E-Ink", "E-Ink Web Browser")
        packageName == "com.android.vending" -> I18n.tr("Магазин приложений Google Play", "Google Play Store")
        packageName == "com.android.deskclock" -> I18n.tr("Часы и будильник", "Clock & Alarm")
        packageName == "com.android.gallery3d" -> I18n.tr("Галерея изображений", "Image Gallery")
        packageName == "com.android.music" -> I18n.tr("Аудиоплеер", "Music Player")
        packageName.contains("calculator", ignoreCase = true) -> I18n.tr("Калькулятор", "Calculator")
        packageName == "com.DeviceTest" -> I18n.tr("Служебный тест устройства", "Device Diagnostics")
        else -> I18n.tr("Приложение · $packageName", "App · $packageName")
    }

    private fun describePinKey(key: String): String = when (key) {
        READER -> I18n.tr("ярлык InkHome · читалка", "InkHome shortcut · reader")
        FILES -> I18n.tr("ярлык InkHome · выбор файла", "InkHome shortcut · files")
        DEVICE -> I18n.tr("ярлык InkHome · базовые настройки Android", "InkHome shortcut · Android settings")
        else -> ComponentName.unflattenFromString(key)?.let {
            describeApp(it.packageName, it.className)
        } ?: I18n.tr("приложение", "app")
    }

    private fun resolveSystemFileManagerKey(exclude: Set<String> = emptySet()): String? {
        for (key in deviceProfile.preferredFileManagers) {
            if (key in exclude) continue
            val comp = ComponentName.unflattenFromString(key) ?: continue
            val ok = runCatching { pm.getActivityInfo(comp, 0).exported }.getOrDefault(false)
            if (ok) return key
        }
        val dynamic = runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES)
            pm.queryIntentActivities(intent, 0).firstOrNull { info ->
                val act = info.activityInfo ?: return@firstOrNull false
                act.exported && act.packageName != host.packageName &&
                    ComponentName(act.packageName, act.name).flattenToString() !in exclude
            }?.activityInfo?.let { ComponentName(it.packageName, it.name).flattenToString() }
        }.getOrNull()
        return dynamic
    }

    private fun migrateLegacyFilesPin(state: HomeOptions): HomeOptions {
        val idx = state.pins.indexOf(FILES)
        if (idx < 0) return state
        val replacement = resolveSystemFileManagerKey(exclude = state.pins.toSet()) ?: return state
        val nextPins = state.pins.toMutableList()
        nextPins[idx] = replacement
        return state.copy(pins = nextPins)
    }

    fun launchSystemFileManager(): Intent? {
        val key = resolveSystemFileManagerKey() ?: return null
        return launchApp(key)
    }

    private fun choosePin() {
        val names = options.pins.mapIndexed { i, key ->
            "${i + 1}. ${shortcut(key, options.reader).title} — ${describePinKey(key)}"
        }
        pick(I18n.tr("Выберите место в ряду", "Choose shortcut slot"), names + I18n.tr("Восстановить исходный ряд", "Restore default row")) { slot ->
            if (slot == 3) {
                val restored = migrateLegacyFilesPin(options.copy(pins = defaultPins))
                update(restored)
            } else apps(slot)
        }
    }

    private fun shortcut(key: String, reader: String): Shortcut {
        if (key == FILES) return Shortcut(I18n.tr("Файлы", "Files"))
        if (key == DEVICE) return Shortcut(I18n.tr("Настройки", "Settings"))
        if (key == READER && reader == ALREADER) return Shortcut("AlReaderX")
        return try {
            if (key == READER) {
                val info = pm.getApplicationInfo(reader, 0)
                Shortcut(info.loadLabel(pm).toString())
            } else {
                val info = pm.getActivityInfo(requireNotNull(ComponentName.unflattenFromString(key)), 0)
                val icon = info.loadIcon(pm).mutate()
                icon.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                icon.setBounds(0, 0, host.dp(27), host.dp(27))
                Shortcut(info.loadLabel(pm).toString(), icon)
            }
        } catch (_: Exception) { Shortcut(I18n.tr("Недоступно", "Unavailable"), missing = true) }
    }

    fun launchApp(key: String): Intent? {
        if (key == READER) return pm.getLaunchIntentForPackage(options.reader)
        val component = ComponentName.unflattenFromString(key) ?: return null
        return Intent.makeMainActivity(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private data class Choice(
        val key: String,
        val title: String,
        val icon: android.graphics.drawable.Drawable? = null,
        val subtitle: String = "",
        val isHeader: Boolean = false
    )

    private fun discover(readers: Boolean, loadIcons: Boolean = false, done: (List<Choice>) -> Unit) {
        val token = generation
        LibraryIO.submit {
            val gray = if (loadIcons) ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) else null
            val list = runCatching {
                val intents = if (readers) {
                    listOf("application/epub+zip", "application/x-fb2", "application/pdf", "text/plain").map { mime ->
                        Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://app.inkhome/sample"), mime)
                            .addCategory(Intent.CATEGORY_DEFAULT)
                    }
                } else listOf(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
                intents.flatMap { pm.queryIntentActivities(it, 0) }.mapNotNull { item ->
                    val info = item.activityInfo
                    if (!info.exported || info.packageName == host.packageName) return@mapNotNull null
                    val key = if (readers) info.packageName else ComponentName(info.packageName, info.name).flattenToString()
                    val icon = if (loadIcons) runCatching {
                        item.loadIcon(pm).mutate().apply { colorFilter = gray }
                    }.getOrNull() else null
                    Choice(
                        key = key,
                        title = item.loadLabel(pm).toString(),
                        icon = icon,
                        subtitle = describeApp(info.packageName, info.name)
                    )
                }.distinctBy { it.key }.sortedBy { it.title.lowercase() }
            }.getOrDefault(emptyList())
            host.runOnUiThread { if (token == generation && usable) done(list) }
        }
    }

    private fun chooseReader() = discover(true) { readers ->
        val choices = listOf(Choice(ALREADER, "AlReaderX")) + readers.filterNot { it.key == ALREADER }
        show(dialog(I18n.tr("Открывать книги в приложении", "Open books with")).setSingleChoiceItems(
            choices.map { it.title }.toTypedArray(), choices.indexOfFirst { it.key == options.reader }
        ) { d, i ->
            d.dismiss()
            update(options.copy(reader = choices[i].key))
        })
    }

    fun apps(slot: Int? = null) = discover(readers = false, loadIcons = true) { apps ->
        if (slot == null) {
            if (apps.isEmpty()) {
                Toast.makeText(host, I18n.tr("Нет доступных приложений", "No available apps"), Toast.LENGTH_SHORT).show()
            } else {
                showAppsGrid(apps)
            }
            return@discover
        }
        val readerName = shortcut(READER, options.reader).title
        val rows = buildList {
            add(Choice("", I18n.tr("Встроенные ярлыки InkHome", "Built-in InkHome shortcuts"), isHeader = true))
            add(Choice(READER, I18n.tr("Выбранная читалка ($readerName)", "Selected reader ($readerName)"), HomeGlyph(Glyph.BOOK, host.dp(32)), I18n.tr("InkHome · открывает текущую читалку", "InkHome · opens your selected reader")))
            add(Choice(DEVICE, I18n.tr("Настройки Android", "Android Settings"), HomeGlyph(Glyph.GEAR, host.dp(32)), I18n.tr("InkHome · базовые настройки системы", "InkHome · basic system settings")))
            if (apps.isNotEmpty()) {
                add(Choice("", I18n.tr("Установленные приложения", "Installed apps"), isHeader = true))
                addAll(apps)
            }
        }
        showPinPicker(slot, rows)
    }

    private fun showPinPicker(slot: Int, rows: List<Choice>) {
        if (!usable) return
        closeMenu()
        val currentKey = options.pins.getOrNull(slot)
        val root = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(host.dp(18), host.dp(14), host.dp(18), host.dp(14))
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                    )
                    v.setPadding(bars.left + host.dp(18), bars.top + host.dp(14), bars.right + host.dp(18), bars.bottom + host.dp(14))
                    insets
                }
            }
        }
        val header = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(android.widget.TextView(host).apply {
            text = I18n.tr("Ярлык · место ${slot + 1}", "Shortcut · slot ${slot + 1}")
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            textSize = 24f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
        }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(android.widget.Button(host).apply {
            text = I18n.tr("Закрыть", "Close")
            isAllCaps = false
            textSize = 15f
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            stateListAnimator = null
            minHeight = host.dp(46)
            minimumHeight = host.dp(46)
            setPadding(host.dp(14), 0, host.dp(14), 0)
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, radiusDp = 14f, strokeDp = 1.25f)
            contentDescription = I18n.tr("Закрыть", "Close")
            setOnClickListener { closeMenu() }
        }, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, host.dp(46)
        ))
        root.addView(header, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(android.view.View(host).apply {
            setBackgroundColor(app.inkhome.feature.panel.PanelColors.INK)
        }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, host.dp(1)).apply {
            topMargin = host.dp(10)
            bottomMargin = host.dp(8)
        })

        val listView = android.widget.ListView(host).apply {
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isScrollbarFadingEnabled = false
            divider = android.graphics.drawable.ColorDrawable(0xFFE0E0E0.toInt())
            dividerHeight = host.dp(1)
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = rows.size
                override fun getItem(position: Int): Any = rows[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getViewTypeCount(): Int = 2
                override fun getItemViewType(position: Int): Int = if (rows[position].isHeader) 0 else 1
                override fun isEnabled(position: Int): Boolean = !rows[position].isHeader

                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val item = rows[position]
                    if (item.isHeader) {
                        val tv = (convertView as? android.widget.TextView) ?: android.widget.TextView(host).apply {
                            setTextColor(app.inkhome.feature.panel.PanelColors.MUTED)
                            textSize = 13f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setPadding(host.dp(4), host.dp(14), host.dp(4), host.dp(6))
                        }
                        tv.text = item.title.uppercase()
                        return tv
                    }
                    val row = (convertView as? android.widget.LinearLayout) ?: android.widget.LinearLayout(host).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(host.dp(6), host.dp(10), host.dp(6), host.dp(10))
                        minimumHeight = host.dp(60)
                        addView(android.widget.ImageView(host).apply {
                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }, android.widget.LinearLayout.LayoutParams(host.dp(34), host.dp(34)).apply {
                            marginEnd = host.dp(14)
                        })
                        val textCol = android.widget.LinearLayout(host).apply {
                            orientation = android.widget.LinearLayout.VERTICAL
                            addView(android.widget.TextView(host).apply {
                                setTextColor(app.inkhome.feature.panel.PanelColors.INK)
                                textSize = 16.5f
                                typeface = android.graphics.Typeface.DEFAULT_BOLD
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            })
                            addView(android.widget.TextView(host).apply {
                                setTextColor(app.inkhome.feature.panel.PanelColors.MUTED)
                                textSize = 13.5f
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            })
                        }
                        addView(textCol, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        addView(android.widget.TextView(host).apply {
                            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
                            textSize = 18f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setPadding(host.dp(10), 0, host.dp(4), 0)
                        })
                    }
                    val iconView = row.getChildAt(0) as android.widget.ImageView
                    val textCol = row.getChildAt(1) as android.widget.LinearLayout
                    val titleView = textCol.getChildAt(0) as android.widget.TextView
                    val subView = textCol.getChildAt(1) as android.widget.TextView
                    val checkView = row.getChildAt(2) as android.widget.TextView
                    iconView.setImageDrawable(item.icon ?: HomeGlyph(Glyph.GRID, host.dp(32)))
                    titleView.text = item.title
                    subView.text = item.subtitle
                    checkView.text = if (item.key == currentKey) "✓" else ""
                    row.contentDescription = "${item.title}, ${item.subtitle}"
                    return row
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                val chosen = rows[position]
                if (!chosen.isHeader) {
                    closeMenu()
                    update(options.pin(slot, chosen.key))
                }
            }
        }
        root.addView(listView, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val created = android.app.Dialog(host, R.style.InkTheme).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCancelable(true)
            setOnDismissListener { if (this@HomeDesktop.window === this) this@HomeDesktop.window = null }
            this.window?.apply {
                setWindowAnimations(0)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        }
        window = created
        created.show()
    }

    private fun showAppsGrid(apps: List<Choice>) {
        if (!usable) return
        closeMenu()
        val wide = host.resources.configuration.screenWidthDp > host.resources.configuration.screenHeightDp
        val root = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(host.dp(18), host.dp(14), host.dp(18), host.dp(14))
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
                    )
                    v.setPadding(bars.left + host.dp(18), bars.top + host.dp(14), bars.right + host.dp(18), bars.bottom + host.dp(14))
                    insets
                }
            }
        }
        val header = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(android.widget.TextView(host).apply {
            text = I18n.tr("Приложения", "Apps")
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            textSize = 26f
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
        }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = android.widget.Button(host).apply {
            text = I18n.tr("Закрыть", "Close")
            isAllCaps = false
            textSize = 15f
            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
            stateListAnimator = null
            minHeight = host.dp(46)
            minimumHeight = host.dp(46)
            setPadding(host.dp(14), 0, host.dp(14), 0)
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, radiusDp = 14f, strokeDp = 1.25f)
            setOnClickListener { closeMenu() }
        }
        header.addView(closeBtn, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, host.dp(46)
        ))
        root.addView(header, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        root.addView(android.view.View(host).apply {
            setBackgroundColor(app.inkhome.feature.panel.PanelColors.INK)
        }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, host.dp(1)).apply {
            topMargin = host.dp(10)
            bottomMargin = host.dp(14)
        })

        val grid = android.widget.GridView(host).apply {
            numColumns = if (wide) 5 else 4
            verticalSpacing = host.dp(14)
            horizontalSpacing = host.dp(8)
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isScrollbarFadingEnabled = false
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = apps.size
                override fun getItem(position: Int): Any = apps[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val cell = (convertView as? android.widget.LinearLayout) ?: android.widget.LinearLayout(host).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        gravity = android.view.Gravity.CENTER_HORIZONTAL
                        setPadding(host.dp(4), host.dp(8), host.dp(4), host.dp(8))
                        minimumHeight = host.dp(92)
                        addView(android.widget.ImageView(host).apply {
                            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }, android.widget.LinearLayout.LayoutParams(host.dp(48), host.dp(48)))
                        addView(android.widget.TextView(host).apply {
                            setTextColor(app.inkhome.feature.panel.PanelColors.INK)
                            textSize = 13.5f
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = android.view.Gravity.CENTER_HORIZONTAL
                            includeFontPadding = false
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = host.dp(6) })
                    }
                    val app = apps[position]
                    val iconView = cell.getChildAt(0) as android.widget.ImageView
                    val titleView = cell.getChildAt(1) as android.widget.TextView
                    iconView.setImageDrawable(app.icon ?: HomeGlyph(Glyph.GRID, host.dp(44)))
                    titleView.text = app.title
                    cell.contentDescription = app.title
                    return cell
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                val chosen = apps[position]
                closeMenu()
                send(HomeAction.App(chosen.key))
            }
        }
        root.addView(grid, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val availableUpdate = app.inkhome.integration.update.AppUpdateSession.get(host).availableRelease()
        val hasUpdate = availableUpdate != null
        val updateFg = if (hasUpdate) android.graphics.Color.WHITE else app.inkhome.feature.panel.PanelColors.INK
        val updateBg = if (hasUpdate) app.inkhome.feature.panel.PanelColors.INK else android.graphics.Color.WHITE
        val updateBar = android.widget.LinearLayout(host).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            minimumHeight = host.dp(48)
            setPadding(host.dp(14), host.dp(6), host.dp(14), host.dp(6))
            background = app.inkhome.feature.panel.roundedBoxDrawable(host, fillColor = updateBg, radiusDp = 14f, strokeDp = 1.4f)
            val icon = HomeGlyph(Glyph.DOWNLOAD, host.dp(20), updateFg)
            val tv = android.widget.TextView(host).apply {
                text = if (hasUpdate) {
                    I18n.tr("Доступно обновление · InkHome ${availableUpdate!!.version}", "Update available · InkHome ${availableUpdate!!.version}")
                } else {
                    I18n.tr("Обновление InkHome · v${app.inkhome.BuildConfig.VERSION_NAME}", "InkHome Updates · v${app.inkhome.BuildConfig.VERSION_NAME}")
                }
                setTextColor(updateFg)
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                compoundDrawablePadding = host.dp(8)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            }
            addView(tv)
            setOnClickListener {
                closeMenu()
                send(HomeAction.Updates)
            }
        }
        root.addView(updateBar, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, host.dp(48)
        ).apply { topMargin = host.dp(10) })

        val created = android.app.Dialog(host, R.style.InkTheme).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCancelable(true)
            setOnDismissListener { if (this@HomeDesktop.window === this) this@HomeDesktop.window = null }
            this.window?.apply {
                setWindowAnimations(0)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        }
        window = created
        created.show()
    }
}
