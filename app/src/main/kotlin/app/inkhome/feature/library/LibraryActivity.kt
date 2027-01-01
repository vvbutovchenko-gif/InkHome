package app.inkhome.feature.library

import app.inkhome.integration.refresh.RefreshWindow
import app.inkhome.feature.resume.BootBookResumeStore
import app.inkhome.feature.resume.WakeActivity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import app.inkhome.R
import app.inkhome.contracts.*
import app.inkhome.data.catalog.*
import app.inkhome.feature.home.Glyph
import app.inkhome.feature.home.HomeGlyph
import app.inkhome.feature.reader.AndroidBookOpener
import app.inkhome.feature.wallpaper.DynamicWallpaperEngine
import app.inkhome.i18n.I18n
import kotlin.math.roundToInt

internal fun WakeActivity.openCatalogBook(entry: Entry, after: (String?) -> Unit) {
    val catalog = LocalCatalog.get(this)
    val launchAllowed = captureLaunch()
    LibraryIO.submit {
        val message = try {
            val opener = AndroidBookOpener(this, launchAllowed = launchAllowed)
            val result = opener.open(entry.book)
            if (result is OpenResult.Failure) result.reason
            else {
                // The user can dismiss a chooser without sending the book to a reader.
                if (!opener.chooserShown) {
                    catalog.record(entry.book.id, result)
                    val configuredReader = app.inkhome.feature.home.HomePreferences(this).read().reader
                    BootBookResumeStore.markBookOpened(this, entry.book.id, configuredReader)
                    DynamicWallpaperEngine.onBookOpened(this, entry)
                }
                null
            }
        } catch (_: Exception) { I18n.tr("Не удалось открыть книгу или обновить историю", "Failed to open book or update history") }
        runOnUiThread { if (!isDestroyed && !isFinishing) after(message.takeIf { launchAllowed() }) }
    }
}

class LibraryActivity : WakeActivity() {
    private var dialog: AlertDialog? = null

    private fun AlertDialog.Builder.showInLibrary() {
        if (isFinishing || isDestroyed) return
        dialog?.dismiss()
        dialog = create().also { next ->
            next.setOnDismissListener { if (dialog === next) dialog = null }
            next.show()
        }
    }

    private val refreshWindow by lazy { RefreshWindow(this, "library") }
    private val catalog by lazy { LocalCatalog.get(this) }
    private val prefs by lazy { getSharedPreferences("library", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var version = 0
    private var page = 0
    private var size = 4
    private var order = SortBy.NAME
    private var desc = false
    private var filter = ReadingFilter.ALL
    private var sources = listOf<String>()
    private var matches = listOf<Entry>()
    private var scanning = false
    private var opening = false
    private var message = ""
    private lateinit var list: LinearLayout
    private lateinit var root: LinearLayout
    private lateinit var query: EditText
    private lateinit var status: TextView
    private lateinit var prev: Button
    private lateinit var next: Button
    private lateinit var counter: TextView
    private lateinit var refresh: Button
    private lateinit var folder: Button
    private lateinit var sort: Button
    private lateinit var direction: Button
    private lateinit var byProgress: Button

    private val sorts get() = listOf(
        I18n.tr("Название", "Title"),
        I18n.tr("Добавление", "Added"),
        I18n.tr("Прогресс", "Progress"),
        I18n.tr("Автор", "Author"),
        I18n.tr("Открытие", "Opened")
    )
    private val filters get() = listOf(
        I18n.tr("Все", "All"),
        I18n.tr("Не начаты", "Unread"),
        I18n.tr("Читаю", "Reading"),
        I18n.tr("Прочитаны", "Finished"),
        I18n.tr("Нет данных", "No data")
    )
    private val delayedSearch = Runnable { load() }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun box(vertical: Boolean = false) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun LinearLayout.place(child: View, weight: Float = 0f, gap: Int = 0, height: Int = -2) {
        val column = orientation == LinearLayout.VERTICAL
        val w = if (column) -1 else if (weight > 0) 0 else -2
        val h = if (column && weight > 0) 0 else height
        addView(child, LinearLayout.LayoutParams(w, h, weight).apply {
            if (column) topMargin = dp(gap) else marginStart = dp(gap)
        })
    }
    private fun label(str: String, sp: Float, bold: Boolean = false) = TextView(this).apply {
        text = str
        setTextColor(Color.BLACK)
        textSize = sp
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun shape(color: Int, line: Boolean = true) = GradientDrawable().apply {
        setColor(color)
        if (line) setStroke(dp(1), Color.BLACK)
        cornerRadius = dp(12).toFloat()
    }
    private fun clickShape(outlined: Boolean = true) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), shape(0xffcccccc.toInt(), outlined))
        addState(intArrayOf(), shape(Color.WHITE, outlined))
    }
    private fun btn(str: String, action: () -> Unit) = Button(this).apply {
        text = str
        setTextColor(Color.BLACK)
        isAllCaps = false
        stateListAnimator = null
        background = clickShape()
        setPadding(dp(6), 0, dp(6), 0)
        minWidth = dp(46)
        minimumWidth = dp(46)
        minHeight = dp(46)
        minimumHeight = dp(46)
        textSize = 15f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { action() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app.inkhome.integration.diagnostics.CrashLogReporter.install(this)
        if (savedInstanceState == null) refreshWindow.expectScreen() else setResult(RESULT_OK)
        page = savedInstanceState?.getInt("page") ?: 0
        order = SortBy.entries.getOrNull(prefs.getInt("order", 0)) ?: SortBy.NAME
        desc = prefs.getBoolean("desc", false)
        filter = ReadingFilter.entries.getOrNull(savedInstanceState?.getInt("filter") ?: 0) ?: ReadingFilter.ALL
        root = box(true).apply {
            isFocusableInTouchMode = true
            setPadding(dp(16), dp(10), dp(16), dp(10))
            if (Build.VERSION.SDK_INT >= 35) setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left+dp(16), bars.top+dp(10), bars.right+dp(16), bars.bottom+dp(10))
                insets
            }
        }
        val heading = box()
        heading.place(label(I18n.tr("Библиотека", "Library"), 25f).apply {
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }, 1f)
        folder = btn(I18n.tr("Папки библиотеки", "Library folders")) { chooseFolders() }.apply {
            textSize = 14.5f
            setPadding(dp(12), 0, dp(12), 0)
        }
        heading.place(folder, gap = 8)
        heading.place(btn(I18n.tr("Закрыть", "Close")) { finish() }.apply {
            contentDescription = I18n.tr("Закрыть", "Close")
            setPadding(dp(14), 0, dp(14), 0)
        }, gap = 8)
        root.place(heading)
        query = EditText(this).apply {
            setSingleLine()
            setText(savedInstanceState?.getString("text").orEmpty())
            hint = I18n.tr("Название, автор или файл", "Title, author, or file")
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            textSize = 16f
            background = shape(Color.WHITE)
            setPadding(dp(14), 0, dp(8), 0)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            setOnEditorActionListener { _, _, _ ->
                finishSearchEditing()
                true
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    page = 0
                    message = ""
                    handler.removeCallbacks(delayedSearch)
                    handler.postDelayed(delayedSearch, 240)
                }
            })
        }
        val search = box()
        search.place(query, 1f, height=dp(46))
        search.place(btn("×") { query.text.clear() }.apply { contentDescription = I18n.tr("Очистить поиск", "Clear search") }, gap=6)
        root.place(search, gap=10)
        val options = box()
        sort = btn("") {
            AlertDialog.Builder(this).setTitle(I18n.tr("Сортировка", "Sort by")).setItems(
                arrayOf(
                    I18n.tr("Название или имя файла", "Title or filename"),
                    I18n.tr("Дата добавления", "Date added"),
                    I18n.tr("Прогресс чтения", "Reading progress"),
                    I18n.tr("Автор", "Author"),
                    I18n.tr("Последнее открытие", "Last opened")
                )
            ) { _, which -> order = SortBy.entries[which]; changeOrder() }.showInLibrary()
        }
        direction = btn("") { desc = !desc; changeOrder() }
        byProgress = btn("") {
            AlertDialog.Builder(this).setTitle(I18n.tr("Статус чтения", "Reading status")).setItems(filters.toTypedArray()) { _, which ->
                filter = ReadingFilter.entries[which]; changeOrder()
            }.showInLibrary()
        }
        options.place(sort, 1.15f)
        options.place(direction, gap=6)
        options.place(byProgress, 1f, 6)
        root.place(options, gap=8)
        status = label(I18n.tr("Загрузка…", "Loading…"), 14f)
        root.place(status, gap=7)
        list = box(true)
        root.place(list, 1f, 2)
        val nav = box()
        prev = btn("‹") { changePage(-1) }.apply { contentDescription = I18n.tr("Предыдущая страница", "Previous page") }
        next = btn("›") { changePage(1) }.apply { contentDescription = I18n.tr("Следующая страница", "Next page") }
        counter = label("", 15f).apply { gravity = Gravity.CENTER }
        refresh = btn(I18n.tr("Проверить устройство", "Rescan device")) { if (sources.isEmpty()) pickFolder() else scanFolders() }
        nav.place(prev)
        nav.place(counter, 0.6f)
        nav.place(next)
        nav.place(refresh, 1.55f, 8)
        root.place(nav, gap=6)
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val count = (list.height / dp(87)).coerceIn(1, 6)
            if (count != size) {
                val first = page * size
                size = count
                page = first / size
                // Replacing children during layout can leave them unmeasured when the keyboard closes.
                list.post { if (!isDestroyed) render() }
            }
        }
        setContentView(root)
        root.requestFocus()
    }

    private fun finishSearchEditing() {
        // Back can hide the keyboard without clearing the editor focus. Keep the
        // query, but leave no active editor for Android to reopen on reader return.
        if (!query.hasFocus()) return
        root.requestFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)
    }

    override fun showShelfAfterWake() {
        dialog?.dismiss()
        // This private activity is always launched for result from the desktop.
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        BootBookResumeStore.clearIfSameBoot(this)
        refreshWindow.resume()
        if (!scanning) load()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        refreshWindow.focus(hasFocus)
    }

    override fun onPause() {
        refreshWindow.pause()
        super.onPause()
    }
    override fun onDestroy() {
        dialog?.dismiss()
        handler.removeCallbacks(delayedSearch)
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("text", query.text.toString())
        outState.putInt("filter", filter.ordinal)
        outState.putInt("page", page)
        super.onSaveInstanceState(outState)
    }

    private fun changeOrder() {
        prefs.edit().putInt("order", order.ordinal).putBoolean("desc", desc).apply()
        page = 0
        message = ""
        load()
    }

    private fun load() {
        val request = ++version
        val params = Query(query.text.toString(), order, desc, filter)
        LibraryIO.submit {
            val result = runCatching { catalog.folders() to catalog.rows().select(params) }
            runOnUiThread {
                if (isDestroyed || isFinishing || request != version) return@runOnUiThread
                result.onSuccess { sources = it.first; matches = it.second }
                    .onFailure { message = I18n.tr("Ошибка чтения каталога", "Catalog read error") }
                render()
            }
        }
    }

    private fun changePage(step: Int) {
        if (page + step in 0..matches.lastIndex / size && matches.isNotEmpty()) {
            val from = page
            page += step
            render()
            refreshWindow.pageChanged(from, page) { page }
        }
    }
    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (!query.hasFocus() && (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN)) {
            if (event.repeatCount == 0) changePage(if (code == KeyEvent.KEYCODE_PAGE_UP) -1 else 1)
            return true
        }
        return super.onKeyDown(code, event)
    }

    private fun render() {
        val window = matches.pageAt(page, size)
        val pages = window.total
        page = window.index
        sort.text = getString(R.string.library_dropdown, sorts[order.ordinal])
        direction.text = if (desc) "↓" else "↑"
        direction.contentDescription = if (desc) I18n.tr("По убыванию", "Descending") else I18n.tr("По возрастанию", "Ascending")
        byProgress.text = getString(R.string.library_dropdown, filters[filter.ordinal])
        folder.text = if (sources.isEmpty()) I18n.tr("Папки библиотеки", "Library folders") else I18n.tr("Папки библиотеки · ${sources.size}", "Library folders · ${sources.size}")
        status.text = when {
            scanning -> I18n.tr("Проверяю папки…", "Scanning folders…")
            message.isNotBlank() -> message
            query.text.isNotBlank() || filter != ReadingFilter.ALL -> I18n.tr("Найдено: ${matches.size}", "Found: ${matches.size}")
            else -> I18n.tr("В библиотеке: ${matches.size}", "In library: ${matches.size}")
        }
        status.setOnClickListener {
            if (message.isNotBlank()) AlertDialog.Builder(this).setMessage(message).setPositiveButton(I18n.tr("ОК", "OK"), null).showInLibrary()
        }
        prev.isEnabled = page > 0
        next.isEnabled = page + 1 < pages
        prev.alpha = if (prev.isEnabled) 1f else .4f
        next.alpha = if (next.isEnabled) 1f else .4f
        counter.text = getString(R.string.library_pages, page + 1, pages)
        list.removeAllViews()
        if (matches.isEmpty()) {
            val empty = box(true).apply { gravity = Gravity.CENTER }
            val noFolders = sources.isEmpty()
            val noFilter = query.text.isBlank() && filter == ReadingFilter.ALL
            val caption = when {
                scanning -> I18n.tr("Поиск книг…", "Searching books…")
                noFolders -> I18n.tr("Добавьте папку с книгами", "Add a books folder")
                noFilter -> I18n.tr("Книг пока нет", "No books yet")
                else -> I18n.tr("Ничего не найдено", "Nothing found")
            }
            empty.place(label(caption, 20f, true).apply { gravity = Gravity.CENTER; maxLines = 2 })
            val detail = when {
                noFolders -> I18n.tr("Укажите папку на ридере или карте памяти.\nФайлы останутся на месте.", "Select a folder on internal storage or SD card.\nYour files will stay untouched.")
                noFilter -> I18n.tr("Проверьте доступ к папкам и наличие книг.", "Check folder permissions and book files.")
                else -> I18n.tr("Измените запрос или статус чтения.", "Change the search query or reading filter.")
            }
            empty.place(label(detail, 15f).apply { gravity = Gravity.CENTER; maxLines = 3 }, gap=8)
            if (!scanning) {
                val control = if (noFilter) btn(I18n.tr("Добавить папку", "Add folder")) { pickFolder() }
                else btn(I18n.tr("Сбросить поиск и фильтр", "Reset search & filter")) { filter = ReadingFilter.ALL; query.text.clear(); changeOrder() }
                empty.addView(control, LinearLayout.LayoutParams(dp(240), dp(48)).apply { topMargin = dp(18) })
            }
            list.place(empty, 1f)
        } else {
            for (e in window.items) {
                list.place(View(this).apply { setBackgroundColor(Color.LTGRAY) }, height=dp(1))
                list.place(row(e), 1f)
            }
            val blanks = size - window.items.size
            if (blanks > 0) list.place(View(this), blanks.toFloat())
        }
    }

    private fun row(entry: Entry): LinearLayout {
        val line = box()
        val book = entry.book
        val frame = FrameLayout(this)
        val placeholder = label(book.fileName.substringAfterLast('.').uppercase().take(4), 12f, true)
        placeholder.gravity = Gravity.CENTER
        placeholder.background = shape(0xfff3f3f3.toInt())
        frame.addView(placeholder)
        line.addView(frame, LinearLayout.LayoutParams(dp(48),dp(67)))
        book.coverUri?.let { uri ->
            LibraryIO.submit {
                val bmp = runCatching { BitmapFactory.decodeFile(Uri.parse(uri).path) }.getOrNull()
                if (bmp != null) runOnUiThread {
                    if (frame.isAttachedToWindow) {
                        frame.removeAllViews()
                        frame.addView(ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER })
                    }
                }
            }
        }
        val text = box(true)
        text.place(label(entry.title, 17f, true))
        val subtitle = when (book.access) {
            Access.PERMISSION_REQUIRED -> I18n.tr("Нужен доступ к папке", "Folder permission required")
            Access.STORAGE_OFFLINE -> I18n.tr("Носитель недоступен", "Storage unavailable")
            Access.MISSING -> I18n.tr("Файл не найден", "File not found")
            Access.READABLE -> book.author ?: if (book.title != null) book.fileName else
                (Uri.parse(book.uri).lastPathSegment?.substringBeforeLast('/', "")?.ifEmpty { null } ?: I18n.tr("Локальный файл", "Local file"))
        }
        text.place(label(subtitle, 14f), gap=3)
        if (order == SortBy.ADDED || order == SortBy.LAST_OPENED) {
            val stamp = if (order == SortBy.ADDED) book.firstSeenAtMillis else entry.opened
            text.place(label(stamp?.let { android.text.format.DateFormat.format("dd.MM.yyyy  HH:mm", it).toString() }
                ?: I18n.tr("Не открывали здесь", "Not opened here"), 13f), gap=2)
        }
        line.place(text, 1f, 12)
        val progress = entry.progress?.let { "$it%" } ?: "—"
        line.place(label(progress, 15f).apply {
            if (entry.progress == null) contentDescription = I18n.tr("Прогресс неизвестен", "Progress unknown")
        }, gap = 6)
        val menuBtn = ImageButton(this).apply {
            setImageDrawable(HomeGlyph(Glyph.MORE_VERT, dp(20)))
            contentDescription = I18n.tr("Меню книги ${entry.title}", "Book menu ${entry.title}")
            scaleType = ImageView.ScaleType.CENTER
            background = clickShape(false)
            stateListAnimator = null
            setOnClickListener { showBookMenu(entry, progress) }
        }
        line.addView(menuBtn, LinearLayout.LayoutParams(dp(44), dp(48)).apply { marginStart = dp(4) })
        line.setPadding(dp(2), 0, dp(2), 0)
        line.background = clickShape(false)
        line.isFocusable = true
        line.setOnLongClickListener {
            showBookMenu(entry, progress)
            true
        }
        line.setOnClickListener { openBookEntry(entry) }
        return line
    }

    private fun openBookEntry(entry: Entry) {
        if (opening || scanning) return
        opening = true
        finishSearchEditing()
        openCatalogBook(entry) { error ->
            opening = false
            message = error.orEmpty()
            if (error != null) {
                AlertDialog.Builder(this).setTitle(I18n.tr("Книга недоступна", "Book unavailable")).setMessage(error)
                    .setPositiveButton(I18n.tr("Проверить папки", "Rescan folders")) { _, _ -> scanFolders() }
                    .setNegativeButton(I18n.tr("Закрыть", "Close"), null).showInLibrary()
            }
            load()
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 0L -> I18n.tr("неизвестно", "unknown")
        bytes < 1024L -> I18n.tr("$bytes Б", "$bytes B")
        bytes < 1024L * 1024L -> I18n.tr("${(bytes / 1024.0).roundToInt()} КБ", "${(bytes / 1024.0).roundToInt()} KB")
        else -> String.format(java.util.Locale.US, I18n.tr("%.1f МБ", "%.1f MB"), bytes / (1024.0 * 1024.0))
    }

    private fun showBookMenu(entry: Entry, progress: String) {
        val actions = arrayOf(
            I18n.tr("Открыть", "Open"),
            I18n.tr("Информация о книге", "Book info"),
            I18n.tr("Удалить файл", "Delete file")
        )
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openBookEntry(entry)
                    1 -> showBookInfo(entry, progress)
                    2 -> confirmDeleteBook(entry)
                }
            }
            .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
            .showInLibrary()
    }

    private fun showBookInfo(entry: Entry, progress: String) {
        val book = entry.book
        val ext = book.fileName.substringAfterLast('.', "").uppercase().ifBlank { "—" }
        val added = android.text.format.DateFormat.format("dd.MM.yyyy HH:mm", book.firstSeenAtMillis).toString()
        val opened = entry.opened?.let {
            android.text.format.DateFormat.format("dd.MM.yyyy HH:mm", it).toString()
        } ?: I18n.tr("не открывали", "not opened")
        val details = listOfNotNull(
            book.author?.takeIf { it.isNotBlank() }?.let { I18n.tr("Автор: $it", "Author: $it") },
            I18n.tr("Файл: ${book.fileName}", "File: ${book.fileName}"),
            I18n.tr("Формат: $ext · Размер: ${formatBytes(entry.bytes)}", "Format: $ext · Size: ${formatBytes(entry.bytes)}"),
            Uri.parse(book.uri).lastPathSegment?.let { I18n.tr("Путь: $it", "Path: $it") },
            I18n.tr("Добавлено: $added", "Added: $added"),
            I18n.tr("Открывали: $opened", "Last opened: $opened"),
            I18n.tr("Статус: ${filters[entry.status.ordinal]} · Прогресс: $progress", "Status: ${filters[entry.status.ordinal]} · Progress: $progress")
        ).joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setMessage(details)
            .setPositiveButton(I18n.tr("Закрыть", "Close"), null)
            .showInLibrary()
    }

    private fun confirmDeleteBook(entry: Entry) {
        AlertDialog.Builder(this)
            .setTitle(I18n.tr("Удалить файл книги?", "Delete book file?"))
            .setMessage(I18n.tr(
                "«${entry.title}» (${entry.book.fileName}) будет удалён с устройства. Действие нельзя отменить.",
                "\"${entry.title}\" (${entry.book.fileName}) will be permanently deleted from your device."
            ))
            .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
            .setPositiveButton(I18n.tr("Удалить", "Delete")) { _, _ ->
                if (scanning) return@setPositiveButton
                scanning = true
                LibraryIO.submit {
                    val err = catalog.deleteBook(entry)
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        scanning = false
                        if (err != null) {
                            AlertDialog.Builder(this)
                                .setTitle(I18n.tr("Не удалось удалить", "Delete failed"))
                                .setMessage(err)
                                .setPositiveButton(I18n.tr("Закрыть", "Close"), null)
                                .showInLibrary()
                        } else {
                            setResult(RESULT_OK)
                            message = I18n.tr("Удалено: ${entry.book.fileName}", "Deleted: ${entry.book.fileName}")
                            load()
                        }
                    }
                }
            }
            .showInLibrary()
    }

    @Suppress("DEPRECATION")
    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        try { startActivityForResult(intent, 61) }
        catch (_: android.content.ActivityNotFoundException) {
            message = I18n.tr("На устройстве нет выбора папок", "No folder picker available on this device")
            render()
        }
    }

    @Deprecated("Framework callback for the folder picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 61 && resultCode == RESULT_OK) data?.data?.let { scanFolders(add = it) }
    }

    private fun chooseFolders() {
        if (sources.isEmpty()) return pickFolder()
        val snapshot = sources
        val names = snapshot.map { DocumentsContract.getTreeDocumentId(Uri.parse(it)) }
        AlertDialog.Builder(this).setTitle(I18n.tr("Папки библиотеки", "Library folders"))
            .setItems((names + I18n.tr("＋ Добавить папку", "＋ Add folder")).toTypedArray()) { _, which ->
                if (which == snapshot.size) pickFolder()
                else AlertDialog.Builder(this).setTitle(names[which])
                    .setMessage(I18n.tr(
                        "При отключении папки её книги пропадут из списка. Сами файлы и история сохранятся.",
                        "Detaching this folder hides its books from the library. Files and reading history remain intact."
                    ))
                    .setPositiveButton(I18n.tr("Отключить папку", "Detach folder")) { _, _ -> scanFolders(remove = snapshot[which]) }
                    .setNeutralButton(I18n.tr("Вернуть доступ", "Grant access")) { _, _ -> pickFolder() }
                    .setNegativeButton(I18n.tr("Отмена", "Cancel"), null).showInLibrary()
            }.showInLibrary()
    }

    private fun scanFolders(add: Uri? = null, remove: String? = null) {
        if (scanning) return
        scanning = true
        folder.isEnabled = false
        refresh.isEnabled = false
        render()
        LibraryIO.submit {
            val note = try {
                if (add != null) catalog.attach(add)
                if (remove != null) catalog.detach(remove)
                val c = catalog.rescan()
                when {
                    c.offline > 0 -> I18n.tr(
                        "Недоступно папок: ${c.offline}. Проверьте доступ и карту памяти.",
                        "Unavailable folders: ${c.offline}. Check permissions and storage."
                    )
                    c.fallback > 0 -> I18n.tr(
                        "Без метаданных: ${c.fallback}. Добавлено: ${c.added}",
                        "No metadata: ${c.fallback}. Added: ${c.added}"
                    )
                    else -> I18n.tr(
                        "Новых: ${c.added}   Обновлено: ${c.updated}   Без изменений: ${c.skipped}",
                        "New: ${c.added}   Updated: ${c.updated}   Unchanged: ${c.skipped}"
                    )
                }
            } catch (_: SecurityException) {
                I18n.tr("Нет доступа. Выберите папку повторно.", "Permission denied. Select the folder again.")
            } catch (_: Exception) {
                I18n.tr("Не удалось проверить папки. Повторите попытку.", "Failed to scan folders. Try again.")
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                message = note
                scanning = false
                folder.isEnabled = true
                refresh.isEnabled = true
                load()
            }
        }
    }
}
