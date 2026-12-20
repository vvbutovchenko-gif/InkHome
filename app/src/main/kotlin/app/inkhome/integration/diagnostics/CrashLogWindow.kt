package app.inkhome.integration.diagnostics

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.inkhome.BuildConfig
import app.inkhome.feature.panel.dp
import app.inkhome.i18n.I18n

/**
 * Optional E-Ink diagnostic & crash-report UI accessible from InkHome Settings.
 * Sends logs only on explicit user action (email client, share sheet, or clipboard).
 */
@SuppressLint("SetTextI18n")
internal class CrashLogWindow(private val host: Activity) {
    private val reporter = CrashLogReporter.get(host)
    private var dialog: AlertDialog? = null

    fun close() {
        dialog?.dismiss()
        dialog = null
    }

    fun show() {
        if (host.isFinishing || host.isDestroyed) return
        val enabledCheck = CheckBox(host).apply {
            text = I18n.tr("Сохранять лог при падении приложения", "Save crash log on unexpected crash")
            setTextColor(Color.BLACK)
            textSize = 15.5f
            isChecked = reporter.isEnabled()
            minHeight = host.dp(46)
        }
        val privacyHint = TextView(host).apply {
            text = I18n.tr(
                "Опционально. Ничего не отправляется автоматически. Токены, ключи и пути к книгам вырезаются из отчёта.",
                "Optional. Nothing is sent automatically. Tokens, secrets, and book paths are stripped from reports."
            )
            setTextColor(0xFF555555.toInt())
            textSize = 13.5f
            setPadding(0, host.dp(4), 0, host.dp(10))
        }
        val statusText = TextView(host).apply {
            setTextColor(Color.BLACK)
            textSize = 15f
            setPadding(0, host.dp(2), 0, host.dp(8))
        }
        val emailLabel = TextView(host).apply {
            text = I18n.tr("Почта разработчика (необязательно):", "Developer email (optional):")
            setTextColor(Color.BLACK)
            textSize = 14f
        }
        val emailInput = EditText(host).apply {
            setSingleLine()
            hint = "developer@example.com"
            setText(reporter.developerEmail())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setTextColor(Color.BLACK)
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }

        val viewLogBtn = Button(host).apply {
            text = I18n.tr("Просмотреть последний лог сбоя", "View last crash report")
            isAllCaps = false
            minHeight = host.dp(46)
        }
        val sendCrashBtn = Button(host).apply {
            text = I18n.tr("Отправить лог сбоя на почту", "Email crash report")
            isAllCaps = false
            minHeight = host.dp(46)
        }
        val sendSummaryBtn = Button(host).apply {
            text = I18n.tr("Сформировать и отправить системную сводку", "Generate & send system summary")
            isAllCaps = false
            minHeight = host.dp(46)
        }
        val clearLogBtn = Button(host).apply {
            text = I18n.tr("Удалить сохранённый лог", "Delete saved log")
            isAllCaps = false
            minHeight = host.dp(44)
        }

        fun refreshState() {
            val hasCrash = reporter.hasSavedReport()
            statusText.text = if (hasCrash) {
                I18n.tr("Статус: есть сохранённый отчёт о последнем сбое", "Status: saved crash report available")
            } else {
                I18n.tr("Статус: сохранённых отчётов о сбоях нет", "Status: no saved crash reports")
            }
            val vis = if (hasCrash) View.VISIBLE else View.GONE
            viewLogBtn.visibility = vis
            sendCrashBtn.visibility = vis
            clearLogBtn.visibility = vis
        }
        refreshState()

        enabledCheck.setOnCheckedChangeListener { _, isChecked ->
            reporter.setEnabled(isChecked)
        }

        viewLogBtn.setOnClickListener {
            val text = reporter.readSavedReport()
            if (text == null) {
                Toast.makeText(host, I18n.tr("Сохранённый лог не найден", "No saved crash report found"), Toast.LENGTH_SHORT).show()
                refreshState()
            } else {
                showPreview(I18n.tr("Отчёт о сбое", "Crash report"), text, emailInput.text.toString().trim())
            }
        }

        sendCrashBtn.setOnClickListener {
            val email = emailInput.text.toString().trim()
            reporter.setDeveloperEmail(email)
            val text = reporter.readSavedReport()
            if (text == null) {
                Toast.makeText(host, I18n.tr("Сохранённый лог не найден", "No saved crash report found"), Toast.LENGTH_SHORT).show()
                refreshState()
            } else {
                dispatchEmail(email, I18n.tr("InkHome ${BuildConfig.VERSION_NAME} — отчёт о сбое", "InkHome ${BuildConfig.VERSION_NAME} — crash report"), text)
            }
        }

        sendSummaryBtn.setOnClickListener {
            val email = emailInput.text.toString().trim()
            reporter.setDeveloperEmail(email)
            val summary = reporter.buildSystemSummary()
            showPreview(I18n.tr("Системная сводка", "System summary"), summary, email)
        }

        clearLogBtn.setOnClickListener {
            reporter.clearSavedReport()
            refreshState()
            Toast.makeText(host, I18n.tr("Лог сбоя удалён", "Crash report deleted"), Toast.LENGTH_SHORT).show()
        }

        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(10))
            addView(enabledCheck)
            addView(privacyHint)
            addView(statusText)
            addView(emailLabel)
            addView(emailInput)
            addView(viewLogBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(10) })
            addView(sendCrashBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(6) })
            addView(sendSummaryBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(6) })
            addView(clearLogBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(6) })
        }

        present(
            AlertDialog.Builder(host)
                .setTitle(I18n.tr("Диагностика и лог сбоя", "Diagnostics & crash log"))
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isScrollbarFadingEnabled = false
                    addView(body)
                })
                .setPositiveButton(I18n.tr("Закрыть", "Close")) { _, _ ->
                    reporter.setDeveloperEmail(emailInput.text.toString().trim())
                }
        )
    }

    private fun showPreview(title: String, report: String, email: String) {
        val tv = TextView(host).apply {
            text = report
            setTextColor(Color.BLACK)
            textSize = 12.5f
            setPadding(host.dp(18), host.dp(12), host.dp(18), host.dp(12))
            setTextIsSelectable(true)
        }
        present(
            AlertDialog.Builder(host)
                .setTitle(title)
                .setView(ScrollView(host).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    isScrollbarFadingEnabled = false
                    addView(tv)
                })
                .setPositiveButton(I18n.tr("Отправить на почту", "Email report")) { _, _ ->
                    dispatchEmail(email, "InkHome ${BuildConfig.VERSION_NAME} — $title", report)
                }
                .setNeutralButton(I18n.tr("Копировать", "Copy")) { _, _ ->
                    val cm = host.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("InkHome Log", report))
                    Toast.makeText(host, I18n.tr("Лог скопирован в буфер обмена", "Log copied to clipboard"), Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(I18n.tr("Назад", "Back")) { _, _ -> show() }
        )
    }

    private fun dispatchEmail(email: String, subject: String, body: String) {
        val mailtoUri = Uri.parse("mailto:" + Uri.encode(email))
        val mailIntent = Intent(Intent.ACTION_SENDTO, mailtoUri)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body)
        try {
            host.startActivity(mailIntent)
            return
        } catch (_: ActivityNotFoundException) {
            // Fall back to generic plain-text share sheet when no dedicated mail client is installed.
        }
        val shareIntent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, subject)
            .putExtra(Intent.EXTRA_TEXT, body)
        if (email.isNotBlank()) {
            shareIntent.putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
        }
        try {
            host.startActivity(Intent.createChooser(shareIntent, I18n.tr("Отправить лог InkHome", "Send InkHome log")))
        } catch (_: ActivityNotFoundException) {
            val cm = host.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("InkHome Log", body))
            Toast.makeText(
                host,
                I18n.tr("Почтовый клиент не найден — лог скопирован в буфер", "No email app found — log copied to clipboard"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun present(builder: AlertDialog.Builder) {
        dialog?.dismiss()
        dialog = builder.create().also { next ->
            next.setOnDismissListener { if (dialog === next) dialog = null }
            next.show()
        }
    }
}
