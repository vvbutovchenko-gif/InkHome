package app.inkhome.integration.cloudsync

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.inkhome.feature.panel.dp
import app.inkhome.i18n.I18n

/**
 * Self-contained E-Ink UI for one-way cloud book sync (Yandex Disk & Google Drive).
 * Supports browser OAuth 2.0 sign-in, visual remote folder browsing, Yandex public
 * links without login, and Android SAF local folder selection. Zero FolderSync dependency.
 */
@SuppressLint("SetTextI18n")
internal class CloudSyncWindow(
    private val host: Activity,
    private val bindButton: (String) -> Unit,
    private val openWifi: () -> Unit,
    private val reloadShelf: () -> Unit
) {
    private val cloud = CloudSyncSession.get(host)
    private var dialog: AlertDialog? = null
    private var progressView: TextView? = null
    private var pendingDraft: CloudSyncConfig? = null

    fun resume() {
        CloudAuthActivity.lastHostClass = host.javaClass
        refreshButtonLabel()
        cloud.setAuthListener(::onOAuthDelivery)
        if (dialog == null) {
            val yandexDraft = cloud.pendingYandexCodeDraft()
            if (yandexDraft != null) {
                val cid = cloud.effectiveClientId(CloudProvider.YANDEX_DISK, yandexDraft)
                openYandexCodeSignIn(yandexDraft, cid)
            }
        }
    }

    fun close() {
        dialog?.dismiss()
        dialog = null
        progressView = null
    }

    fun pause() {
        cloud.setAuthListener(null)
        close()
    }

    fun tap() {
        val active = cloud.loadActiveConfigs()
        if (active.isNotEmpty()) {
            runCloudSync()
        } else {
            editCloudSync(cloud.loadConfig())
        }
    }

    fun settings() {
        showOptionsMenu()
    }

    @Suppress("DEPRECATION")
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_CLOUD_FOLDER) return false
        val draft = pendingDraft ?: cloud.loadConfig()
        pendingDraft = null
        if (resultCode != Activity.RESULT_OK) {
            editCloudSync(draft)
            return true
        }
        val uri = data?.data
        val persisted = uri?.let { cloud.persistFolderChoice(it) }
        if (persisted == null) {
            notifyUser(I18n.tr("Не удалось получить доступ на запись к выбранной папке", "Could not get write access to the selected folder"))
            editCloudSync(draft)
            return true
        }
        editCloudSync(
            draft.copy(
                localTreeUri = persisted.first,
                localFolderLabel = persisted.second
            )
        )
        return true
    }

    private fun onOAuthDelivery(delivery: OAuthDelivery) {
        if (host.isFinishing || host.isDestroyed) return
        when (delivery) {
            is OAuthDelivery.Completed -> {
                notifyUser(I18n.tr("Вход в ${delivery.draft.provider.displayName} выполнен", "Signed in to ${delivery.draft.provider.displayName}"))
                editCloudSync(delivery.draft)
            }
            is OAuthDelivery.Failed -> {
                notifyUser(delivery.message)
                editCloudSync(delivery.draft)
            }
        }
    }

    private fun refreshButtonLabel() {
        val active = cloud.loadActiveConfigs()
        val label = when (active.size) {
            0 -> I18n.tr("Облако книг\nнастроить", "Cloud books\nset up")
            else -> I18n.tr("Синхронизация\nкниг с облаком", "Book sync\nwith cloud")
        }
        bindButton(label)
    }

    private fun show(builder: AlertDialog.Builder): AlertDialog {
        dialog?.dismiss()
        progressView = null
        return builder.create().also { next ->
            dialog = next
            next.setOnDismissListener {
                if (dialog === next) {
                    dialog = null
                    progressView = null
                }
            }
            next.show()
        }
    }

    private fun notifyUser(message: String) = Toast.makeText(host, message, Toast.LENGTH_LONG).show()

    private fun providerStatusBadge(cfg: CloudSyncConfig): String = when {
        cfg.isConfigured && cfg.enabled -> I18n.tr("включён", "enabled")
        cfg.isConfigured && !cfg.enabled -> I18n.tr("выкл.", "off")
        cfg.hasCredential -> I18n.tr("вход выполнен", "signed in")
        else -> I18n.tr("не настроен", "not set up")
    }

    private fun showOptionsMenu() {
        val yandex = cloud.loadProviderConfig(CloudProvider.YANDEX_DISK)
        val google = cloud.loadProviderConfig(CloudProvider.GOOGLE_DRIVE)
        val webdav = cloud.loadProviderConfig(CloudProvider.WEBDAV)
        val all = listOf(yandex, google, webdav)
        val active = all.filter { it.enabled && it.isConfigured }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (active.size >= 2) {
            val names = active.joinToString(" + ") { it.provider.displayName }
            items += I18n.tr("Синхронизировать все ($names)", "Sync all ($names)") to { runCloudSync() }
            for (cfg in active) {
                items += I18n.tr("Только ${cfg.provider.displayName}", "Sync ${cfg.provider.displayName} only") to {
                    runCloudSync(cfg.provider)
                }
            }
        } else if (active.size == 1) {
            items += I18n.tr("Синхронизировать сейчас (${active[0].provider.displayName})", "Sync now (${active[0].provider.displayName})") to { runCloudSync() }
        }
        items += I18n.tr("Настроить Яндекс Диск (${providerStatusBadge(yandex)})", "Configure Yandex Disk (${providerStatusBadge(yandex)})") to { editCloudSync(yandex) }
        items += I18n.tr("Настроить Google Диск (${providerStatusBadge(google)})", "Configure Google Drive (${providerStatusBadge(google)})") to { editCloudSync(google) }
        items += I18n.tr("Настроить WebDAV (${providerStatusBadge(webdav)})", "Configure WebDAV (${providerStatusBadge(webdav)})") to { editCloudSync(webdav) }
        items += I18n.tr("Проверить книги на устройстве", "Rescan local books") to {
            cloud.rescanLocalBooks { message ->
                if (!host.isFinishing && !host.isDestroyed) {
                    reloadShelf()
                    notifyUser(message)
                }
            }
        }
        if (all.any { it.isConfigured || it.hasCredential }) {
            items += I18n.tr("Сбросить настройки всех облаков", "Reset all cloud accounts") to {
                show(
                    AlertDialog.Builder(host)
                        .setTitle(I18n.tr("Сбросить синхронизацию?", "Reset cloud sync?"))
                        .setMessage(I18n.tr(
                            "Настройки Яндекса, Google и WebDAV будут очищены. Локальные книги и файлы в облаке не будут удалены.",
                            "Yandex, Google, and WebDAV settings will be cleared. Local books and cloud files will not be deleted."
                        ))
                        .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
                        .setPositiveButton(I18n.tr("Сбросить", "Reset")) { _, _ ->
                            cloud.clearConfig()
                            refreshButtonLabel()
                            notifyUser(I18n.tr("Настройки облаков сброшены", "Cloud settings cleared"))
                        }
                )
            }
        }

        val title = when {
            active.size >= 2 -> active.joinToString(" + ") { it.provider.displayName }
            active.size == 1 -> "${active[0].provider.displayName}: ${active[0].displayRemoteLabel()} → ${active[0].localFolderLabel.ifBlank { I18n.tr("папка", "folder") }}"
            else -> I18n.tr("Синхронизация книг", "Book sync")
        }
        show(
            AlertDialog.Builder(host)
                .setTitle(title)
                .setItems(items.map { it.first }.toTypedArray()) { _, index -> items[index].second() }
                .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
        )
    }

    private fun runCloudSync(onlyProvider: CloudProvider? = null) {
        if (cloud.isRunning()) {
            notifyUser(I18n.tr("Синхронизация уже выполняется", "Sync is already running"))
            return
        }
        val statusText = TextView(host).apply {
            text = I18n.tr("Подготовка к синхронизации...", "Preparing sync…")
            setTextColor(Color.BLACK)
            textSize = 16f
            setPadding(host.dp(24), host.dp(16), host.dp(24), host.dp(12))
        }
        val dlg = show(
            AlertDialog.Builder(host)
                .setTitle(onlyProvider?.let { I18n.tr("Синхронизация · ${it.displayName}", "Sync · ${it.displayName}") } ?: I18n.tr("Синхронизация книг", "Book sync"))
                .setView(statusText)
                .setCancelable(false)
                .setNegativeButton(I18n.tr("Отмена", "Cancel")) { _, _ ->
                    cloud.cancel()
                    statusText.text = I18n.tr("Отмена синхронизации...", "Cancelling sync…")
                }
        )
        progressView = statusText

        val started = cloud.startSync(
            onlyProvider = onlyProvider,
            onProgress = { progress ->
                if (!host.isFinishing && !host.isDestroyed) {
                    progressView?.text = progress.phase
                }
            },
            onFinished = { outcome ->
                if (host.isFinishing || host.isDestroyed) return@startSync
                if (dialog === dlg) dlg.dismiss()
                handleCloudOutcome(outcome, onlyProvider)
            }
        )
        if (!started) {
            dlg.dismiss()
            notifyUser(I18n.tr("Синхронизация уже выполняется", "Sync is already running"))
        }
    }

    private fun handleCloudOutcome(outcome: CloudSyncOutcome, onlyProvider: CloudProvider? = null) {
        when (outcome) {
            is CloudSyncOutcome.Completed -> {
                if (outcome.catalogUpdated) reloadShelf()
                val msg = buildString {
                    if (outcome.providerReports.size > 1) {
                        outcome.providerReports.forEachIndexed { idx, report ->
                            if (idx > 0) append("\n")
                            append(report.provider.displayName).append(": ")
                            when (val sub = report.outcome) {
                                is CloudSyncOutcome.Completed -> {
                                    if (sub.totalFound == 0) {
                                        append(I18n.tr("книг не найдено", "no books found"))
                                    } else {
                                        append(I18n.tr("скачано ${sub.downloaded}, уже есть ${sub.skipped}", "downloaded ${sub.downloaded}, skipped ${sub.skipped}"))
                                        if (sub.failed > 0) append(I18n.tr(", ошибок ${sub.failed}", ", failed ${sub.failed}"))
                                    }
                                }
                                is CloudSyncOutcome.Failure -> append(I18n.tr("ошибка (${sub.message})", "error (${sub.message})"))
                                is CloudSyncOutcome.AuthRequired -> append(I18n.tr("требуется повторный вход (${sub.message})", "sign-in required (${sub.message})"))
                                is CloudSyncOutcome.ConfigurationError -> append(sub.message)
                                is CloudSyncOutcome.NetworkUnavailable -> append(I18n.tr("нет сети", "offline"))
                                is CloudSyncOutcome.Cancelled -> append(I18n.tr("отменено", "cancelled"))
                            }
                        }
                    } else if (outcome.totalFound == 0) {
                        append(I18n.tr("В облачной папке не найдено книг поддерживаемых форматов.", "No supported books found in the cloud folder."))
                    } else {
                        append(I18n.tr("Скачано: ${outcome.downloaded}\n", "Downloaded: ${outcome.downloaded}\n"))
                        append(I18n.tr("Уже на устройстве: ${outcome.skipped}", "Already on device: ${outcome.skipped}"))
                        if (outcome.failed > 0) append(I18n.tr("\nОшибок загрузки: ${outcome.failed}", "\nDownload errors: ${outcome.failed}"))
                    }
                    if (outcome.catalogUpdated) append(I18n.tr("\nБиблиотека обновлена.", "\nLibrary updated."))
                    outcome.catalogMessage?.let { append("\n$it") }
                }
                val reauthReport = outcome.providerReports.firstOrNull { it.outcome is CloudSyncOutcome.AuthRequired }
                val dlgBuilder = AlertDialog.Builder(host)
                    .setTitle(I18n.tr("Синхронизация завершена", "Sync complete"))
                    .setMessage(msg)
                    .setPositiveButton(I18n.tr("Готово", "Done"), null)
                if (reauthReport != null) {
                    dlgBuilder.setNeutralButton(I18n.tr("Войти в ${reauthReport.provider.displayName}", "Sign in to ${reauthReport.provider.displayName}")) { _, _ ->
                        startQuickReauth(reauthReport.provider)
                    }
                }
                show(dlgBuilder)
            }
            is CloudSyncOutcome.AuthRequired -> {
                show(
                    AlertDialog.Builder(host)
                        .setTitle(I18n.tr("Требуется повторный вход · ${outcome.provider.displayName}", "Sign-in required · ${outcome.provider.displayName}"))
                        .setMessage(outcome.message)
                        .setPositiveButton(I18n.tr("Войти снова", "Sign in again")) { _, _ ->
                            startQuickReauth(outcome.provider)
                        }
                        .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
                )
            }
            is CloudSyncOutcome.Cancelled -> {
                if (outcome.downloaded > 0) reloadShelf()
                notifyUser(I18n.tr("Отменено (скачано: ${outcome.downloaded}, пропущено: ${outcome.skipped})", "Cancelled (downloaded: ${outcome.downloaded}, skipped: ${outcome.skipped})"))
            }
            is CloudSyncOutcome.NetworkUnavailable -> {
                show(
                    AlertDialog.Builder(host)
                        .setTitle(I18n.tr("Нет подключения к сети", "No internet connection"))
                        .setMessage(outcome.message)
                        .setPositiveButton(I18n.tr("Открыть Wi-Fi", "Open Wi-Fi")) { _, _ -> openWifi() }
                        .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
                )
            }
            is CloudSyncOutcome.ConfigurationError -> {
                show(
                    AlertDialog.Builder(host)
                        .setTitle(I18n.tr("Требуется настройка облака", "Cloud setup required"))
                        .setMessage(outcome.message)
                        .setPositiveButton(I18n.tr("Настроить", "Configure")) { _, _ ->
                            editCloudSync(onlyProvider?.let { cloud.loadProviderConfig(it) } ?: cloud.loadConfig())
                        }
                        .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
                )
            }
            is CloudSyncOutcome.Failure -> {
                show(
                    AlertDialog.Builder(host)
                        .setTitle(I18n.tr("Ошибка синхронизации", "Sync error"))
                        .setMessage(outcome.message)
                        .setPositiveButton(I18n.tr("Повторить", "Retry")) { _, _ -> runCloudSync(onlyProvider) }
                        .setNegativeButton(I18n.tr("Закрыть", "Close"), null)
                )
            }
        }
    }

    private fun startQuickReauth(provider: CloudProvider) {
        val current = cloud.loadProviderConfig(provider)
        when (provider) {
            CloudProvider.YANDEX_DISK -> {
                val cid = cloud.effectiveClientId(CloudProvider.YANDEX_DISK, current)
                openYandexCodeSignIn(current, cid)
            }
            CloudProvider.GOOGLE_DRIVE -> {
                val cid = cloud.effectiveClientId(CloudProvider.GOOGLE_DRIVE, current)
                if (cid.isNotEmpty()) {
                    launchBrowserOAuth(provider, cid, current)
                } else {
                    promptClientIdAndLaunchBrowser(current, forcePrompt = true)
                }
            }
            CloudProvider.WEBDAV -> editCloudSync(current)
        }
    }

    @Suppress("DEPRECATION")
    private fun editCloudSync(initial: CloudSyncConfig) {
        var draft = initial

        val yandexRadio = RadioButton(host).apply {
            id = View.generateViewId()
            text = CloudProvider.YANDEX_DISK.displayName
            setTextColor(Color.BLACK)
            minHeight = host.dp(44)
        }
        val googleRadio = RadioButton(host).apply {
            id = View.generateViewId()
            text = CloudProvider.GOOGLE_DRIVE.displayName
            setTextColor(Color.BLACK)
            minHeight = host.dp(44)
        }
        val webdavRadio = RadioButton(host).apply {
            id = View.generateViewId()
            text = CloudProvider.WEBDAV.displayName
            setTextColor(Color.BLACK)
            minHeight = host.dp(44)
        }
        val group = RadioGroup(host).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(yandexRadio)
            addView(googleRadio)
            addView(webdavRadio)
            check(
                when (draft.provider) {
                    CloudProvider.YANDEX_DISK -> yandexRadio.id
                    CloudProvider.GOOGLE_DRIVE -> googleRadio.id
                    CloudProvider.WEBDAV -> webdavRadio.id
                }
            )
        }

        val enabledCheck = CheckBox(host).apply {
            text = I18n.tr("Участвует в общей синхронизации", "Include in one-tap sync")
            setTextColor(Color.BLACK)
            textSize = 15f
            isChecked = draft.enabled
            minHeight = host.dp(44)
        }

        val step1Status = TextView(host).apply {
            setTextColor(Color.BLACK)
            textSize = 15f
            setPadding(0, host.dp(6), 0, host.dp(4))
        }
        val browserLoginBtn = Button(host).apply {
            text = I18n.tr("Войти через браузер", "Sign in via browser")
            isAllCaps = false
            minHeight = host.dp(48)
        }
        val googleNoteView = TextView(host).apply {
            setTextColor(0xFF444444.toInt())
            textSize = 13f
            setPadding(0, host.dp(4), 0, host.dp(4))
        }
        val customClientBtn = Button(host).apply {
            text = I18n.tr("Свой Client ID (если исчерпан лимит Google)", "Custom Client ID (if Google limit reached)")
            isAllCaps = false
            minHeight = host.dp(44)
        }
        val manualCredBtn = Button(host).apply {
            text = I18n.tr("Ввести токен / API-ключ вручную", "Enter token / API key manually")
            isAllCaps = false
            minHeight = host.dp(44)
        }

        // Dedicated WebDAV fields
        val webDavUrlInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("HTTPS-адрес (напр. https://webdav.yandex.ru)", "HTTPS URL (e.g. https://webdav.yandex.ru)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(draft.webDavUrl)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val webDavUserInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("Логин / email", "Username / email")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(draft.webDavUsername)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val webDavPassInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("Пароль приложения", "App password")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(if (draft.provider == CloudProvider.WEBDAV) draft.credential else "")
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val webDavPresetsRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            for (preset in WebDavPreset.values()) {
                val btn = Button(host).apply {
                    text = when (preset) {
                        WebDavPreset.YANDEX -> I18n.tr("Яндекс", "Yandex")
                        WebDavPreset.MAIL_RU -> "Mail.ru"
                        WebDavPreset.CUSTOM -> I18n.tr("Свой", "Custom")
                    }
                    isAllCaps = false
                    textSize = 13f
                    minHeight = host.dp(40)
                    setOnClickListener {
                        if (preset.baseUrl.isNotEmpty()) {
                            webDavUrlInput.setText(preset.baseUrl)
                        } else {
                            webDavUrlInput.setText("https://")
                            webDavUrlInput.setSelection(webDavUrlInput.text.length)
                        }
                    }
                }
                addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        val webDavNoteView = TextView(host).apply {
            text = I18n.tr(
                "Без консолей разработчика и лимитов: создайте «пароль приложения» в настройках Яндекс ID, Mail.ru или Nextcloud.",
                "No developer console or user limits: create an App Password in Yandex ID, Mail.ru, or Nextcloud settings."
            )
            setTextColor(0xFF444444.toInt())
            textSize = 13f
            setPadding(0, host.dp(4), 0, host.dp(4))
        }
        val webDavBox = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(webDavPresetsRow)
            addView(webDavUrlInput)
            addView(webDavUserInput)
            addView(webDavPassInput)
            addView(webDavNoteView)
        }

        val step2Label = TextView(host).apply {
            setTextColor(Color.BLACK)
            textSize = 15f
            setPadding(0, host.dp(10), 0, host.dp(4))
        }
        val browseCloudBtn = Button(host).apply {
            text = I18n.tr("Выбрать папку в облаке", "Browse cloud folder")
            isAllCaps = false
            minHeight = host.dp(48)
        }
        val remoteInput = EditText(host).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(draft.remoteFolder)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }

        val step3Label = TextView(host).apply {
            setTextColor(Color.BLACK)
            textSize = 15f
            setPadding(0, host.dp(10), 0, host.dp(4))
        }
        val pickLocalBtn = Button(host).apply {
            isAllCaps = false
            minHeight = host.dp(48)
        }
        val reuseOtherLocalBtn = Button(host).apply {
            isAllCaps = false
            minHeight = host.dp(44)
        }

        fun otherProviderWithLocal(): CloudSyncConfig? =
            CloudProvider.values()
                .filter { it != draft.provider }
                .map { cloud.loadProviderConfig(it) }
                .firstOrNull { it.localTreeUri.isNotBlank() && it.localTreeUri != draft.localTreeUri }

        fun syncUi() {
            val isYandex = draft.provider == CloudProvider.YANDEX_DISK
            val isGoogle = draft.provider == CloudProvider.GOOGLE_DRIVE
            val isWebDav = draft.provider == CloudProvider.WEBDAV
            val publicYandexLink = isYandex && CloudInputParser.isYandexPublicLink(remoteInput.text.toString())
            val publicGoogleLink = isGoogle && cloud.hasBuiltInGooglePublicApiKey() &&
                CloudInputParser.isGoogleDrivePublicLink(remoteInput.text.toString())
            enabledCheck.isChecked = draft.enabled

            browserLoginBtn.visibility = if (isWebDav) View.GONE else View.VISIBLE
            manualCredBtn.visibility = if (isWebDav) View.GONE else View.VISIBLE
            webDavBox.visibility = if (isWebDav) View.VISIBLE else View.GONE
            googleNoteView.visibility = if (isGoogle) View.VISIBLE else View.GONE
            customClientBtn.visibility = if (isGoogle) View.VISIBLE else View.GONE

            if (isGoogle) {
                val hasCustomGoogleId = draft.googleClientId.trim().isNotEmpty()
                val hasBuiltInAndroid = cloud.builtInGoogleAndroidClientId().isNotEmpty()
                val hasPublicKey = cloud.hasBuiltInGooglePublicApiKey()
                val publicHint = if (hasPublicKey) {
                    I18n.tr(
                        "Без входа и без лимита: откройте папку в Google Диске («Все, у кого есть ссылка → Читатель») и вставьте ссылку ниже.\n",
                        "No sign-in or user limit: share a Google Drive folder (\"Anyone with the link → Viewer\") and paste its link below.\n"
                    )
                } else {
                    ""
                }
                googleNoteView.text = publicHint + when {
                    hasCustomGoogleId -> I18n.tr(
                        "Для личных папок используется ваш собственный OAuth Client ID (без лимита 100 пользователей).",
                        "Private folders use your custom OAuth Client ID (no 100-user limit)."
                    )
                    hasBuiltInAndroid -> I18n.tr(
                        "Для личной папки: вход через встроенный ключ InkHome (при первом входе нажмите «Дополнительно → Перейти в InkHome», лимит Google ~100 пользователей; если исчерпан — укажите свой Client ID).",
                        "For private folders: built-in Android Client ID (on first sign-in tap Advanced → Go to InkHome; ~100-user Google limit; enter your own Client ID if full)."
                    )
                    else -> I18n.tr(
                        "Для личной папки укажите свой OAuth Client ID (инструкция: docs/CLOUD-SYNC.md).",
                        "For private folders, enter your OAuth Client ID (guide: docs/CLOUD-SYNC.en.md)."
                    )
                }
            }

            step1Status.text = when {
                isWebDav -> I18n.tr("1. Сервер и пароль приложения WebDAV:", "1. WebDAV server & app password:")
                draft.hasCredential -> I18n.tr("1. Аккаунт: вход выполнен (${draft.provider.displayName})", "1. Account: signed in (${draft.provider.displayName})")
                publicYandexLink || publicGoogleLink -> I18n.tr("1. Аккаунт: не требуется (публичная ссылка)", "1. Account: not required (public link)")
                isYandex -> I18n.tr("1. Аккаунт: войдите через браузер или вставьте публичную ссылку ниже", "1. Account: sign in via browser or paste a public link below")
                cloud.hasBuiltInGooglePublicApiKey() -> I18n.tr("1. Аккаунт: войдите через браузер или вставьте публичную ссылку Google Диска ниже", "1. Account: sign in via browser or paste a public Google Drive folder link below")
                else -> I18n.tr("1. Аккаунт: войдите через браузер (Google Диск)", "1. Account: sign in via browser (Google Drive)")
            }
            browserLoginBtn.text = if (draft.hasCredential) {
                I18n.tr("Сменить аккаунт через браузер", "Switch account via browser")
            } else {
                I18n.tr("Войти через браузер (${draft.provider.displayName})", "Sign in via browser (${draft.provider.displayName})")
            }
            remoteInput.hint = when {
                isYandex -> I18n.tr("Публичная ссылка https://disk.yandex.ru/d/... или /Книги", "Public link https://disk.yandex.ru/d/... or /Books")
                isWebDav -> I18n.tr("Путь на сервере (например, / или /Книги)", "Server folder path (e.g. / or /Books)")
                else -> I18n.tr("Публичная ссылка https://drive.google.com/drive/folders/... или «Выбрать папку»", "Public link https://drive.google.com/drive/folders/... or Browse")
            }
            step2Label.text = I18n.tr("2. Папка в облаке: ${draft.displayRemoteLabel()}", "2. Cloud folder: ${draft.displayRemoteLabel()}")
            step3Label.text = if (draft.localTreeUri.isNotBlank()) {
                I18n.tr("3. Папка на устройстве: ${draft.localFolderLabel.ifBlank { "выбрана" }}", "3. Local folder: ${draft.localFolderLabel.ifBlank { "selected" }}")
            } else {
                I18n.tr("3. Папка на устройстве: не выбрана", "3. Local folder: not selected")
            }
            pickLocalBtn.text = if (draft.localTreeUri.isNotBlank()) {
                I18n.tr("Сменить папку на устройстве (отдельная)", "Change local folder (separate)")
            } else {
                I18n.tr("Выбрать папку на устройстве", "Choose local folder")
            }
            val other = otherProviderWithLocal()
            reuseOtherLocalBtn.visibility = if (other != null) View.VISIBLE else View.GONE
            if (other != null) {
                val lbl = other.localFolderLabel.ifBlank { I18n.tr("папка", "folder") }
                reuseOtherLocalBtn.text = I18n.tr("Использовать общую папку ($lbl)", "Use shared folder ($lbl)")
            }
        }
        syncUi()

        enabledCheck.setOnCheckedChangeListener { _, isChecked ->
            draft = draft.copy(enabled = isChecked)
        }

        reuseOtherLocalBtn.setOnClickListener {
            val other = otherProviderWithLocal()
            if (other != null) {
                draft = draft.copy(
                    localTreeUri = other.localTreeUri,
                    localFolderLabel = other.localFolderLabel
                )
                syncUi()
            }
        }

        group.setOnCheckedChangeListener { _, checkedId ->
            val nextProvider = when (checkedId) {
                googleRadio.id -> CloudProvider.GOOGLE_DRIVE
                webdavRadio.id -> CloudProvider.WEBDAV
                else -> CloudProvider.YANDEX_DISK
            }
            if (nextProvider != draft.provider) {
                draft = cloud.loadProviderDraft(nextProvider, draft)
                remoteInput.setText(draft.remoteFolder)
                if (nextProvider == CloudProvider.WEBDAV) {
                    webDavUrlInput.setText(draft.webDavUrl)
                    webDavUserInput.setText(draft.webDavUsername)
                    webDavPassInput.setText(draft.credential)
                    if (draft.remoteFolder.isBlank()) remoteInput.setText("/")
                }
                syncUi()
            }
        }

        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(8), host.dp(20), host.dp(8))
            addView(group)
            addView(enabledCheck)
            addView(step1Status)
            addView(browserLoginBtn)
            addView(googleNoteView)
            addView(customClientBtn)
            addView(manualCredBtn)
            addView(webDavBox)
            addView(step2Label)
            addView(browseCloudBtn)
            addView(remoteInput)
            addView(step3Label)
            addView(pickLocalBtn)
            addView(reuseOtherLocalBtn)
        }

        val editor = show(
            AlertDialog.Builder(host)
                .setTitle(I18n.tr("Облачная синхронизация", "Cloud sync"))
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isScrollbarFadingEnabled = false
                    addView(body)
                })
                .setNeutralButton(I18n.tr("Сбросить облако", "Reset cloud"), null)
                .setNegativeButton(I18n.tr("Отмена", "Cancel"), null)
                .setPositiveButton(I18n.tr("Сохранить", "Save"), null)
        )
        editor.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        fun snapshotDraft(): CloudSyncConfig {
            val typedRemote = remoteInput.text.toString().trim()
            val label = if (typedRemote == draft.remoteFolder) draft.remoteFolderLabel else ""
            return if (draft.provider == CloudProvider.WEBDAV) {
                draft.copy(
                    enabled = enabledCheck.isChecked,
                    webDavUrl = webDavUrlInput.text.toString().trim(),
                    webDavUsername = webDavUserInput.text.toString().trim(),
                    credential = webDavPassInput.text.toString(),
                    remoteFolder = typedRemote.ifBlank { "/" },
                    remoteFolderLabel = label
                )
            } else {
                draft.copy(
                    enabled = enabledCheck.isChecked,
                    remoteFolder = typedRemote,
                    remoteFolderLabel = label
                )
            }
        }

        editor.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val targetProvider = draft.provider
            show(
                AlertDialog.Builder(host)
                    .setTitle(I18n.tr("Сбросить ${targetProvider.displayName}?", "Reset ${targetProvider.displayName}?"))
                    .setMessage(I18n.tr("Настройки остальных облаков и локальные книги сохранятся.", "Other cloud accounts and local books will remain untouched."))
                    .setNegativeButton(I18n.tr("Отмена", "Cancel")) { _, _ -> editCloudSync(snapshotDraft()) }
                    .setPositiveButton(I18n.tr("Сбросить", "Reset")) { _, _ ->
                        cloud.clearProviderConfig(targetProvider)
                        refreshButtonLabel()
                        notifyUser(I18n.tr("Настройка сброшена: ${targetProvider.displayName}", "Cleared: ${targetProvider.displayName}"))
                    }
            )
        }

        browserLoginBtn.setOnClickListener {
            val current = snapshotDraft()
            editor.dismiss()
            if (current.provider == CloudProvider.YANDEX_DISK) {
                val cid = cloud.effectiveClientId(CloudProvider.YANDEX_DISK, current)
                openYandexCodeSignIn(current, cid)
            } else if (current.provider == CloudProvider.GOOGLE_DRIVE) {
                val cid = cloud.effectiveClientId(CloudProvider.GOOGLE_DRIVE, current)
                if (cid.isNotEmpty()) {
                    launchBrowserOAuth(current.provider, cid, current)
                } else {
                    promptClientIdAndLaunchBrowser(current, forcePrompt = true)
                }
            }
        }

        customClientBtn.setOnClickListener {
            val current = snapshotDraft()
            editor.dismiss()
            promptClientIdAndLaunchBrowser(current, forcePrompt = true)
        }

        manualCredBtn.setOnClickListener {
            val current = snapshotDraft()
            editor.dismiss()
            editManualCredential(current)
        }

        browseCloudBtn.setOnClickListener {
            val current = snapshotDraft()
            val isYandexPublic = current.provider == CloudProvider.YANDEX_DISK &&
                CloudInputParser.isYandexPublicLink(current.remoteFolder)
            val isGooglePublic = current.provider == CloudProvider.GOOGLE_DRIVE &&
                cloud.hasBuiltInGooglePublicApiKey() &&
                CloudInputParser.isGoogleDrivePublicLink(current.remoteFolder)
            if (!current.hasCredential && !isYandexPublic && !isGooglePublic) {
                val msg = if (current.provider == CloudProvider.WEBDAV) {
                    I18n.tr("Сначала укажите HTTPS-адрес, логин и пароль приложения WebDAV", "Enter WebDAV HTTPS URL, username, and app password first")
                } else {
                    I18n.tr("Сначала выполните вход через браузер (или введите публичную ссылку на папку)", "Sign in via browser first (or enter a public folder link)")
                }
                notifyUser(msg)
                return@setOnClickListener
            }
            editor.dismiss()
            val startId = when {
                isGooglePublic -> CloudInputParser.extractGoogleDriveFolderId(current.remoteFolder) ?: "root"
                current.provider == CloudProvider.YANDEX_DISK || current.provider == CloudProvider.WEBDAV -> "/"
                else -> "root"
            }
            val startLabel = when {
                isGooglePublic -> I18n.tr("Публичная папка", "Shared folder")
                current.provider == CloudProvider.YANDEX_DISK || current.provider == CloudProvider.WEBDAV -> "/"
                else -> I18n.tr("Мой диск", "My Drive")
            }
            openRemoteFolderBrowser(current, listOf(startId to startLabel))
        }

        pickLocalBtn.setOnClickListener {
            pendingDraft = snapshotDraft()
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            editor.dismiss()
            try {
                host.startActivityForResult(intent, REQUEST_CLOUD_FOLDER)
            } catch (_: ActivityNotFoundException) {
                pendingDraft = null
                notifyUser(I18n.tr("На устройстве нет системного выбора папок", "No system folder picker found on this device"))
            }
        }

        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val candidate = snapshotDraft()
            val err = cloud.saveConfig(candidate)
            if (err != null) {
                notifyUser(err)
            } else {
                editor.dismiss()
                refreshButtonLabel()
                notifyUser(I18n.tr("Сохранено: ${candidate.provider.displayName}", "Saved: ${candidate.provider.displayName}"))
            }
        }
    }

    private fun promptClientIdAndLaunchBrowser(draft: CloudSyncConfig, forcePrompt: Boolean = false) {
        val provider = draft.provider
        val effectiveId = cloud.effectiveClientId(provider, draft)
        if (provider == CloudProvider.YANDEX_DISK) {
            openYandexCodeSignIn(draft, effectiveId)
            return
        }
        val builtIn = cloud.builtInClientId(provider)
        if (!forcePrompt && builtIn.isNotBlank()) {
            launchBrowserOAuth(provider, builtIn, draft)
            return
        }
        val redirectUri = CloudOAuthFlow.redirectUriFor(provider)
        val input = EditText(host).apply {
            setSingleLine()
            hint = "OAuth Client ID"
            setText(draft.googleClientId.trim())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val secretInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("OAuth Client Secret (для Google Desktop app)", "OAuth Client Secret (for Google Desktop app)")
            setText(draft.googleClientSecret.trim())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(8))
            addView(TextView(host).apply {
                text = GOOGLE_OAUTH_GUIDE
                setTextColor(Color.BLACK)
                textSize = 14f
            })
            addView(TextView(host).apply {
                text = "Redirect URI: $redirectUri"
                setTextColor(Color.BLACK)
                textSize = 14f
                setPadding(0, host.dp(6), 0, host.dp(8))
            })
            addView(input)
            addView(secretInput, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(8) })
        }
        val dlg = show(
            AlertDialog.Builder(host)
                .setTitle(I18n.tr("Вход через браузер · ${provider.displayName}", "Browser sign-in · ${provider.displayName}"))
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isScrollbarFadingEnabled = false
                    addView(body)
                })
                .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> editCloudSync(draft) }
                .setPositiveButton(I18n.tr("Открыть браузер", "Open browser"), null)
        )
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val clientId = input.text.toString().trim()
            val clientSecret = secretInput.text.toString().trim()
            if (clientId.isEmpty() || clientId.any { it <= ' ' }) {
                notifyUser(I18n.tr("Введите корректный Client ID без пробелов", "Enter a valid Client ID without spaces"))
            } else {
                cloud.saveClientCredentials(provider, clientId, clientSecret)
                val updatedDraft = draft.copy(
                    googleClientId = clientId,
                    googleClientSecret = clientSecret
                )
                dlg.dismiss()
                launchBrowserOAuth(provider, clientId, updatedDraft)
            }
        }
    }

    private fun openYandexCodeSignIn(draft: CloudSyncConfig, builtInClientId: String) {
        val hasBuiltIn = cloud.builtInClientId(CloudProvider.YANDEX_DISK).isNotBlank()
        val existingSecret = cloud.effectiveClientSecret(CloudProvider.YANDEX_DISK, draft)
        val clientIdInput = if (hasBuiltIn) null else EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("Client ID приложения (oauth.yandex.ru)", "App Client ID (oauth.yandex.ru)")
            setText(builtInClientId.ifBlank { draft.yandexClientId })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val clientSecretInput = if (hasBuiltIn) null else EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("Client Secret (опционально)", "Client Secret (optional)")
            setText(existingSecret)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val codeInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("Код подтверждения из браузера", "Verification code from browser")
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val pasteBtn = Button(host).apply {
            text = I18n.tr("Вставить код из буфера", "Paste code from clipboard")
            isAllCaps = false
            minHeight = host.dp(44)
            setOnClickListener {
                val cm = host.getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip
                val raw = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(host)?.toString().orEmpty()
                } else {
                    ""
                }
                val cleaned = raw.filterNot { it.isWhitespace() }
                if (cleaned.isEmpty()) {
                    notifyUser(I18n.tr("Буфер обмена пуст — скопируйте код в браузере", "Clipboard is empty — copy the code in your browser"))
                } else {
                    codeInput.setText(cleaned)
                    codeInput.setSelection(cleaned.length)
                }
            }
        }
        val statusText = TextView(host).apply {
            text = if (hasBuiltIn) {
                I18n.tr(
                    "1. Нажмите «Открыть Яндекс» и войдите по номеру телефона или почте.\n" +
                        "2. Скопируйте код подтверждения на экране (буквы и цифры), вернитесь назад и нажмите «Вставить код из буфера» или введите вручную.",
                    "1. Tap \"Open Yandex\" and sign in with your phone or email.\n" +
                        "2. Copy the verification code shown on screen, return here, and tap \"Paste code from clipboard\" or enter it manually."
                )
            } else {
                I18n.tr(
                    "1. Укажите Client ID с oauth.yandex.ru (Redirect URI: ${CloudOAuthFlow.REDIRECT_YANDEX_CODE}, " +
                        "права cloud_api:disk.read и cloud_api:disk.info).\n" +
                        "2. Нажмите «Открыть Яндекс», войдите и вставьте показанный код подтверждения ниже.",
                    "1. Enter your Client ID from oauth.yandex.ru (Redirect URI: ${CloudOAuthFlow.REDIRECT_YANDEX_CODE}, " +
                        "scopes cloud_api:disk.read & cloud_api:disk.info).\n" +
                        "2. Tap \"Open Yandex\", sign in, and enter the verification code below."
                )
            }
            setTextColor(Color.BLACK)
            textSize = 14f
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(8))
            addView(statusText)
            if (clientIdInput != null) {
                addView(clientIdInput, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = host.dp(8) })
            }
            if (clientSecretInput != null) {
                addView(clientSecretInput, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = host.dp(8) })
            }
            addView(codeInput, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(10) })
            addView(pasteBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(8) })
        }

        val dlg = show(
            AlertDialog.Builder(host)
                .setTitle(I18n.tr("Вход в Яндекс Диск", "Sign in to Yandex Disk"))
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isScrollbarFadingEnabled = false
                    addView(body)
                })
                .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ ->
                    cloud.clearPendingYandexCode()
                    editCloudSync(draft)
                }
                .setNeutralButton(I18n.tr("Открыть Яндекс", "Open Yandex"), null)
                .setPositiveButton(I18n.tr("Подтвердить код", "Confirm code"), null)
        )
        dlg.setOnCancelListener { cloud.clearPendingYandexCode() }
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (!cloud.isNetworkConnected()) {
                notifyUser(I18n.tr("Включите Wi-Fi для входа в Яндекс", "Turn on Wi-Fi to sign in to Yandex"))
                return@setOnClickListener
            }
            val cid = if (hasBuiltIn) builtInClientId else clientIdInput?.text?.toString()?.trim().orEmpty()
            val csec = if (hasBuiltIn) "" else clientSecretInput?.text?.toString()?.trim().orEmpty()
            if (cid.isEmpty() || cid.any { it <= ' ' }) {
                notifyUser(I18n.tr("Введите Client ID без пробелов", "Enter Client ID without spaces"))
                return@setOnClickListener
            }
            if (!hasBuiltIn) {
                cloud.saveClientCredentials(CloudProvider.YANDEX_DISK, cid, csec)
            }
            val authUrl = try {
                cloud.startYandexCodeAuth(cid, draft)
            } catch (e: IllegalArgumentException) {
                notifyUser(e.message ?: I18n.tr("Некорректный Client ID", "Invalid Client ID"))
                return@setOnClickListener
            }
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            try {
                host.startActivity(browserIntent)
            } catch (_: ActivityNotFoundException) {
                notifyUser(I18n.tr("На устройстве не найден браузер для входа", "No web browser found on this device"))
            }
        }

        val confirmBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        confirmBtn.setOnClickListener {
            val code = codeInput.text.toString().filterNot { it.isWhitespace() }
            if (code.length < 4) {
                notifyUser(I18n.tr("Введите код подтверждения из браузера", "Enter the verification code from browser"))
                return@setOnClickListener
            }
            if (!cloud.isNetworkConnected()) {
                notifyUser(I18n.tr("Включите Wi-Fi для подтверждения кода", "Turn on Wi-Fi to verify the code"))
                return@setOnClickListener
            }
            confirmBtn.isEnabled = false
            statusText.text = I18n.tr("Проверяем код Яндекса…", "Verifying Yandex code…")
            cloud.submitYandexCode(code) { delivery ->
                if (host.isFinishing || host.isDestroyed) return@submitYandexCode
                when (delivery) {
                    is OAuthDelivery.Completed -> {
                        dlg.dismiss()
                        notifyUser(I18n.tr("Вход выполнен: Яндекс Диск", "Signed in: Yandex Disk"))
                        editCloudSync(delivery.draft)
                    }
                    is OAuthDelivery.Failed -> {
                        confirmBtn.isEnabled = true
                        statusText.text = delivery.message
                        notifyUser(delivery.message)
                    }
                }
            }
        }
    }

    private fun launchBrowserOAuth(provider: CloudProvider, clientId: String, draft: CloudSyncConfig) {
        if (!cloud.isNetworkConnected()) {
            show(
                AlertDialog.Builder(host)
                    .setTitle(I18n.tr("Нет подключения к сети", "No internet connection"))
                    .setMessage(I18n.tr("Включите Wi-Fi для входа через браузер", "Turn on Wi-Fi to sign in via browser"))
                    .setPositiveButton(I18n.tr("Открыть Wi-Fi", "Open Wi-Fi")) { _, _ -> openWifi() }
                    .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> editCloudSync(draft) }
            )
            return
        }
        val authUrl = try {
            cloud.startBrowserAuth(provider, clientId, draft)
        } catch (e: Exception) {
            notifyUser(e.message ?: I18n.tr("Не удалось подготовить вход через браузер", "Could not start browser sign-in"))
            editCloudSync(draft)
            return
        }
        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            host.startActivity(browserIntent)
        } catch (_: ActivityNotFoundException) {
            notifyUser(I18n.tr("На устройстве не найден браузер для входа", "No web browser found on this device"))
            editCloudSync(draft)
        }
    }

    private fun editManualCredential(draft: CloudSyncConfig) {
        val credInput = EditText(host).apply {
            setSingleLine()
            hint = if (draft.provider == CloudProvider.YANDEX_DISK) {
                I18n.tr("OAuth-токен Яндекс Диска", "Yandex Disk OAuth token")
            } else {
                I18n.tr("API-ключ (AIza...) или OAuth-токен Google", "Google API key (AIza...) or OAuth token")
            }
            setText(draft.credential)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val clientIdInput = EditText(host).apply {
            setSingleLine()
            hint = I18n.tr("OAuth Client ID (для входа через браузер, необязательно)", "OAuth Client ID (for browser sign-in, optional)")
            setText(draft.clientIdFor())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setTextColor(Color.BLACK)
        }
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(8))
            addView(credInput)
            addView(clientIdInput)
        }
        val dlg = show(
            AlertDialog.Builder(host)
                .setTitle(I18n.tr("Ключ или токен · ${draft.provider.displayName}", "Key or token · ${draft.provider.displayName}"))
                .setView(body)
                .setNegativeButton(I18n.tr("Отмена", "Cancel")) { _, _ -> editCloudSync(draft) }
                .setPositiveButton(I18n.tr("Применить", "Apply")) { _, _ ->
                    val cid = clientIdInput.text.toString().trim()
                    val updated = when (draft.provider) {
                        CloudProvider.YANDEX_DISK -> draft.copy(
                            credential = CloudInputParser.cleanCredential(credInput.text.toString()),
                            yandexClientId = cid
                        )
                        CloudProvider.GOOGLE_DRIVE -> draft.copy(
                            credential = CloudInputParser.cleanCredential(credInput.text.toString()),
                            googleClientId = cid
                        )
                        CloudProvider.WEBDAV -> draft
                    }
                    editCloudSync(updated)
                }
        )
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun openRemoteFolderBrowser(
        draft: CloudSyncConfig,
        stack: List<Pair<String, String>>
    ) {
        val current = stack.last()
        show(
            AlertDialog.Builder(host)
                .setTitle("${draft.provider.displayName}: ${current.second}")
                .setMessage(I18n.tr("Загрузка списка папок...", "Loading folders…"))
                .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> editCloudSync(draft) }
        )
        cloud.loadSubfolders(draft, current.first) { result ->
            if (host.isFinishing || host.isDestroyed) return@loadSubfolders
            when (result) {
                is FolderBrowseResult.NetworkUnavailable -> {
                    show(
                        AlertDialog.Builder(host)
                            .setTitle(I18n.tr("Нет подключения к сети", "No internet connection"))
                            .setMessage(result.message)
                            .setPositiveButton(I18n.tr("Открыть Wi-Fi", "Open Wi-Fi")) { _, _ -> openWifi() }
                            .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> editCloudSync(draft) }
                    )
                }
                is FolderBrowseResult.Failure -> {
                    show(
                        AlertDialog.Builder(host)
                            .setTitle(I18n.tr("Не удалось открыть папки", "Could not load folders"))
                            .setMessage(result.message)
                            .setPositiveButton(I18n.tr("Повторить", "Retry")) { _, _ -> openRemoteFolderBrowser(draft, stack) }
                            .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> editCloudSync(draft) }
                    )
                }
                is FolderBrowseResult.Loaded -> {
                    val activeDraft = result.updatedConfig
                    val rows = mutableListOf<Pair<String, () -> Unit>>()
                    if (stack.size > 1) {
                        rows += I18n.tr("↑ Назад", "↑ Up") to {
                            openRemoteFolderBrowser(activeDraft, stack.dropLast(1))
                        }
                    }
                    for (folder in result.folders) {
                        rows += "📁 ${folder.name}" to {
                            openRemoteFolderBrowser(activeDraft, stack + (folder.id to folder.name))
                        }
                    }
                    val builder = AlertDialog.Builder(host)
                        .setTitle("${activeDraft.provider.displayName}: ${current.second}")
                        .setNegativeButton(I18n.tr("Отмена", "Cancel")) { _, _ -> editCloudSync(activeDraft) }
                        .setPositiveButton(I18n.tr("Выбрать эту папку", "Select this folder")) { _, _ ->
                            val chosenRemote = if (
                                activeDraft.provider == CloudProvider.YANDEX_DISK &&
                                CloudInputParser.isYandexPublicLink(activeDraft.remoteFolder)
                            ) {
                                activeDraft.remoteFolder
                            } else {
                                current.first
                            }
                            editCloudSync(
                                activeDraft.copy(
                                    remoteFolder = chosenRemote,
                                    remoteFolderLabel = current.second
                                )
                            )
                        }
                    if (rows.isEmpty()) {
                        builder.setMessage(I18n.tr(
                            "Подпапок нет. Нажмите «Выбрать эту папку», чтобы использовать текущую.",
                            "No subfolders. Tap \"Select this folder\" to use the current folder."
                        ))
                    } else {
                        builder.setItems(rows.map { it.first }.toTypedArray()) { _, idx ->
                            rows[idx].second()
                        }
                    }
                    show(builder)
                }
            }
        }
    }

    companion object {
        private const val REQUEST_CLOUD_FOLDER = 102
        private val GOOGLE_OAUTH_GUIDE: String
            get() = I18n.tr(
                "Для входа через браузер укажите свой OAuth Client ID (Google Cloud Console, Drive API readonly, используется PKCE). Его нужно ввести один раз.",
                "To sign in via browser, enter your OAuth Client ID (Google Cloud Console, Drive API readonly, PKCE). Only needed once."
            )
    }
}
