package app.inkhome.integration.update

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.inkhome.BuildConfig
import app.inkhome.feature.panel.PanelColors
import app.inkhome.feature.panel.dp
import app.inkhome.feature.panel.roundedBoxDrawable
import app.inkhome.i18n.I18n
import java.io.File
import java.util.Locale

/**
 * Full-screen E-Ink Update window ("Обновление InkHome").
 * Never shown automatically; opened explicitly by tapping the Update button on Home or in Settings.
 */
internal class AppUpdateWindow(
    private val host: Activity,
    private val onBadgeForHome: (UpdateBadge) -> Unit
) {
    private val session = AppUpdateSession.get(host)
    private var dialog: Dialog? = null
    private var pendingInstallAfterPermission: File? = null
    private var wifiEnabled: Boolean? = null

    private var statusTitleView: TextView? = null
    private var statusDetailsView: TextView? = null
    private var notesCard: LinearLayout? = null
    private var notesTextView: TextView? = null
    private var primaryBtn: Button? = null
    private var secondaryBtn: Button? = null
    private var autoToggleBtn: Button? = null

    private val listener: (AppUpdateState) -> Unit = { state ->
        onBadgeForHome(session.homeBadge(wifiEnabled))
        if (dialog?.isShowing == true) {
            render(state)
        }
    }

    fun resume() {
        session.addListener(listener)
        val pendingFile = pendingInstallAfterPermission
        if (pendingFile != null && canInstallPackages()) {
            pendingInstallAfterPermission = null
            launchApkInstaller(pendingFile)
        }
    }

    fun pause() {
        session.removeListener(listener)
    }

    fun onWifiChanged(enabled: Boolean?) {
        wifiEnabled = enabled
        if (enabled == true) {
            session.maybeCheckSilently()
        }
        onBadgeForHome(session.homeBadge(wifiEnabled))
    }

    fun close() {
        dialog?.dismiss()
        dialog = null
        clearViews()
    }

    fun show() {
        if (host.isFinishing || host.isDestroyed) return
        if (dialog?.isShowing == true) {
            render(session.state())
            return
        }
        val content = buildContentView()
        val created = Dialog(host, app.inkhome.R.style.InkTheme).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCancelable(true)
            setOnDismissListener {
                if (dialog === this) {
                    dialog = null
                    clearViews()
                }
            }
            window?.apply {
                setWindowAnimations(0)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
        dialog = created
        created.show()
        render(session.state())
    }

    private fun clearViews() {
        statusTitleView = null
        statusDetailsView = null
        notesCard = null
        notesTextView = null
        primaryBtn = null
        secondaryBtn = null
        autoToggleBtn = null
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(host).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            setBackgroundColor(Color.WHITE)
            if (Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            }
        }
        val col = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(18), host.dp(14), host.dp(18), host.dp(18))
        }
        scroll.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Header
        val header = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(host).apply {
            text = I18n.tr("Обновление InkHome", "InkHome Updates")
            setTextColor(PanelColors.INK)
            textSize = 24f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            includeFontPadding = false
        })
        titleCol.addView(TextView(host).apply {
            text = I18n.tr("Текущая версия: ${BuildConfig.VERSION_NAME}", "Current version: ${BuildConfig.VERSION_NAME}")
            setTextColor(PanelColors.MUTED)
            textSize = 14f
            includeFontPadding = false
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(4)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(pillButton(I18n.tr("Закрыть", "Close"), filled = false) { close() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48)))
        col.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(View(host).apply { setBackgroundColor(PanelColors.INK) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(1)).apply {
                topMargin = host.dp(10)
                bottomMargin = host.dp(14)
            })

        // Status card
        val statusCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBoxDrawable(host, radiusDp = 16f, strokeDp = 1.5f)
            setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        }
        val titleView = TextView(host).apply {
            setTextColor(PanelColors.INK)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
        }
        val detailsView = TextView(host).apply {
            setTextColor(PanelColors.MUTED)
            textSize = 15f
        }
        statusCard.addView(titleView)
        statusCard.addView(detailsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(6)
        })
        statusTitleView = titleView
        statusDetailsView = detailsView
        col.addView(statusCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Action buttons
        val primary = pillButton(I18n.tr("Проверить обновления", "Check for updates"), filled = true) {}
        primaryBtn = primary
        col.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(52)).apply {
            topMargin = host.dp(12)
        })

        val secondary = pillButton(I18n.tr("Проверить повторно", "Check again"), filled = false) {}
        secondary.visibility = View.GONE
        secondaryBtn = secondary
        col.addView(secondary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(48)).apply {
            topMargin = host.dp(8)
        })

        // Release notes card
        val notesBox = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBoxDrawable(host, radiusDp = 16f, strokeDp = 1.25f)
            setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(14))
            visibility = View.GONE
        }
        notesBox.addView(TextView(host).apply {
            text = I18n.tr("Что нового в релизе", "Release notes")
            setTextColor(PanelColors.INK)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        val notesTv = TextView(host).apply {
            setTextColor(PanelColors.INK)
            textSize = 14.5f
        }
        notesBox.addView(notesTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(6)
        })
        notesCard = notesBox
        notesTextView = notesTv
        col.addView(notesBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(12)
        })

        // Auto-check toggle card
        val autoCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBoxDrawable(host, radiusDp = 16f, strokeDp = 1.25f)
            setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(14))
        }
        val autoBtn = pillButton("", filled = false) {
            session.setAutoCheckEnabled(!session.isAutoCheckEnabled())
            render(session.state())
        }
        autoToggleBtn = autoBtn
        autoCard.addView(autoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(48)))
        autoCard.addView(TextView(host).apply {
            text = I18n.tr(
                "Тихая проверка при включённом Wi-Fi (не чаще раза в 12 часов, без всплывающих окон и фоновых служб). Перед установкой проверяется SHA-256.",
                "Silent check when Wi-Fi is on (at most once per 12 hours, zero popups or background services). SHA-256 is verified before install."
            )
            setTextColor(PanelColors.MUTED)
            textSize = 13.5f
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(8)
        })
        col.addView(autoCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = host.dp(14)
        })

        return scroll
    }

    private fun render(state: AppUpdateState) {
        val titleTv = statusTitleView ?: return
        val detailsTv = statusDetailsView ?: return
        val pBtn = primaryBtn ?: return
        val sBtn = secondaryBtn ?: return
        val nCard = notesCard ?: return
        val nText = notesTextView ?: return
        val aBtn = autoToggleBtn ?: return

        val autoOn = session.isAutoCheckEnabled()
        aBtn.text = if (autoOn) {
            I18n.tr("Автопроверка при Wi-Fi: вкл.", "Auto-check on Wi-Fi: on")
        } else {
            I18n.tr("Автопроверка при Wi-Fi: выкл.", "Auto-check on Wi-Fi: off")
        }

        val releaseForNotes: GitHubReleaseInfo? = when (state) {
            is AppUpdateState.UpdateAvailable -> state.release
            is AppUpdateState.Downloading -> state.release
            is AppUpdateState.ReadyToInstall -> state.release
            is AppUpdateState.Error -> state.knownRelease
            else -> null
        }
        val notes = releaseForNotes?.releaseNotes?.trim().orEmpty()
        if (notes.isNotEmpty()) {
            nCard.visibility = View.VISIBLE
            nText.text = formatReleaseNotes(notes)
        } else {
            nCard.visibility = View.GONE
        }

        when (state) {
            AppUpdateState.Idle -> {
                titleTv.text = I18n.tr("Проверка не выполнялась", "Not checked yet")
                detailsTv.text = I18n.tr(
                    "Нажмите «Проверить обновления», чтобы узнать о новых версиях на GitHub.",
                    "Tap \"Check for updates\" to check GitHub Releases."
                )
                styleButton(pBtn, I18n.tr("Проверить обновления", "Check for updates"), filled = true, enabled = true) {
                    session.checkNow()
                }
                sBtn.visibility = View.GONE
            }
            AppUpdateState.Checking -> {
                titleTv.text = I18n.tr("Проверяю GitHub Releases…", "Checking GitHub Releases…")
                detailsTv.text = I18n.tr("Запрос информации о последнем релизе.", "Fetching latest release info.")
                styleButton(pBtn, I18n.tr("Проверка…", "Checking…"), filled = false, enabled = false) {}
                sBtn.visibility = View.GONE
            }
            is AppUpdateState.UpToDate -> {
                titleTv.text = I18n.tr("Установлена последняя версия", "You're up to date")
                detailsTv.text = I18n.tr(
                    "InkHome ${BuildConfig.VERSION_NAME} · проверено ${formatTime(state.checkedAtMillis)}",
                    "InkHome ${BuildConfig.VERSION_NAME} · checked ${formatTime(state.checkedAtMillis)}"
                )
                styleButton(pBtn, I18n.tr("Проверить обновления", "Check for updates"), filled = false, enabled = true) {
                    session.checkNow()
                }
                sBtn.visibility = View.GONE
            }
            is AppUpdateState.UpdateAvailable -> {
                val r = state.release
                titleTv.text = I18n.tr("Доступна версия ${r.version}", "Version ${r.version} available")
                val sizeStr = if (r.apkSizeBytes > 0L) " · ${formatSize(r.apkSizeBytes)}" else ""
                val shaStr = if (r.sha256Url != null) I18n.tr(" · проверка SHA-256", " · SHA-256 verified") else ""
                detailsTv.text = "${r.apkName}$sizeStr$shaStr"
                styleButton(pBtn, I18n.tr("Скачать и установить ${r.version}", "Download & install ${r.version}"), filled = true, enabled = true) {
                    session.downloadUpdate(r)
                }
                sBtn.visibility = View.VISIBLE
                styleButton(sBtn, I18n.tr("Проверить повторно", "Check again"), filled = false, enabled = true) {
                    session.checkNow()
                }
            }
            is AppUpdateState.Downloading -> {
                val r = state.release
                titleTv.text = I18n.tr("Загрузка версии ${r.version}…", "Downloading version ${r.version}…")
                detailsTv.text = if (state.totalBytes > 0L) {
                    val pct = ((state.downloadedBytes * 100L) / state.totalBytes).coerceIn(0L, 100L)
                    "${formatSize(state.downloadedBytes)} / ${formatSize(state.totalBytes)} ($pct%)"
                } else {
                    formatSize(state.downloadedBytes)
                }
                styleButton(pBtn, I18n.tr("Отменить загрузку", "Cancel download"), filled = false, enabled = true) {
                    session.cancelDownload()
                }
                sBtn.visibility = View.GONE
            }
            is AppUpdateState.ReadyToInstall -> {
                val r = state.release
                titleTv.text = I18n.tr("Готово к установке · ${r.version}", "Ready to install · ${r.version}")
                detailsTv.text = I18n.tr(
                    "Файл загружен и проверен (SHA-256). Настройки, книги и синхронизация сохранятся.",
                    "APK downloaded and verified (SHA-256). Settings, library, and cloud sync will be preserved."
                )
                val apkFile = File(state.apkPath)
                styleButton(pBtn, I18n.tr("Установить ${r.version}", "Install ${r.version}"), filled = true, enabled = true) {
                    installOrRequestPermission(apkFile)
                }
                sBtn.visibility = View.VISIBLE
                styleButton(sBtn, I18n.tr("Проверить повторно", "Check again"), filled = false, enabled = true) {
                    session.checkNow()
                }
            }
            is AppUpdateState.Error -> {
                titleTv.text = if (state.silent) {
                    I18n.tr("Ошибка автопроверки", "Auto-check failed")
                } else {
                    I18n.tr("Ошибка обновления", "Update error")
                }
                detailsTv.text = state.message
                val known = state.knownRelease
                if (known != null) {
                    styleButton(pBtn, I18n.tr("Повторить загрузку ${known.version}", "Retry download ${known.version}"), filled = true, enabled = true) {
                        session.downloadUpdate(known)
                    }
                    sBtn.visibility = View.VISIBLE
                    styleButton(sBtn, I18n.tr("Проверить повторно", "Check again"), filled = false, enabled = true) {
                        session.checkNow()
                    }
                } else {
                    styleButton(pBtn, I18n.tr("Повторить проверку", "Retry check"), filled = true, enabled = true) {
                        session.checkNow()
                    }
                    sBtn.visibility = View.GONE
                }
            }
        }
    }

    private fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || host.packageManager.canRequestPackageInstalls()

    private fun installOrRequestPermission(apkFile: File) {
        if (!apkFile.isFile) {
            session.checkNow()
            return
        }
        if (!canInstallPackages()) {
            pendingInstallAfterPermission = apkFile
            Toast.makeText(
                host,
                I18n.tr(
                    "Разрешите установку обновлений для InkHome и вернитесь назад",
                    "Allow app installs for InkHome, then return"
                ),
                Toast.LENGTH_LONG
            ).show()
            try {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${host.packageName}"))
                host.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                pendingInstallAfterPermission = null
                launchApkInstaller(apkFile)
            }
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        if (!apkFile.isFile) return
        val contentUri = ApkUpdateFileProvider.uriFor(host, apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, ApkUpdateFileProvider.APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            host.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                host,
                I18n.tr("Системный установщик APK недоступен на устройстве", "System APK installer unavailable"),
                Toast.LENGTH_LONG
            ).show()
        } catch (_: SecurityException) {
            Toast.makeText(
                host,
                I18n.tr("Нет разрешения на установку APK", "Install permission denied"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun pillButton(label: String, filled: Boolean, onClick: () -> Unit): Button =
        Button(host).apply {
            isAllCaps = false
            textSize = 15f
            minHeight = host.dp(48)
            minimumHeight = host.dp(48)
            stateListAnimator = null
            setPadding(host.dp(14), 0, host.dp(14), 0)
            styleButton(this, label, filled, enabled = true, onClick = onClick)
        }

    private fun styleButton(btn: Button, label: String, filled: Boolean, enabled: Boolean, onClick: () -> Unit) {
        btn.text = label
        btn.isEnabled = enabled
        val bg = if (enabled && filled) PanelColors.INK else Color.WHITE
        val fg = when {
            !enabled -> PanelColors.MUTED
            filled -> Color.WHITE
            else -> PanelColors.INK
        }
        btn.setTextColor(fg)
        btn.background = roundedBoxDrawable(host, fillColor = bg, radiusDp = 14f, strokeDp = 1.4f)
        btn.setOnClickListener { if (enabled) onClick() }
    }

    private fun formatTime(millis: Long): String =
        if (millis <= 0L) "" else DateFormat.format("dd.MM HH:mm", millis).toString()

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000L -> String.format(Locale.US, "%.2f %s", bytes / 1_000_000.0, I18n.tr("МБ", "MB"))
        bytes >= 1_000L -> "${(bytes + 500L) / 1_000L} ${I18n.tr("КБ", "KB")}"
        else -> "$bytes ${I18n.tr("Б", "B")}"
    }

    private fun formatReleaseNotes(raw: String): String {
        val cleaned = raw
            .replace(Regex("""(?m)^#{1,6}\s+"""), "")
            .replace("**", "")
            .replace("`", "")
            .trim()
        return if (cleaned.length > 900) cleaned.take(900).trimEnd() + "…" else cleaned
    }
}
