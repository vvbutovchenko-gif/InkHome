package app.inkhome.integration.settings

import android.app.Activity
import android.app.AlertDialog
import app.inkhome.contracts.Section
import app.inkhome.feature.resume.BootBookResumeStore
import app.inkhome.i18n.I18n

/** Activity-scoped settings. No global input listeners or power management. */
internal class ReaderControls(
    private val host: Activity,
    private val settings: SettingsSession,
    private val applyGestures: (GestureConfig) -> Unit,
    private val open: (Section) -> Unit
) {
    private var dialog: AlertDialog? = null

    fun close() {
        dialog?.dismiss()
        dialog = null
    }

    private fun show(builder: AlertDialog.Builder) {
        close()
        if (!host.isDestroyed && !host.isFinishing) dialog = builder.show()
    }

    fun hardware() {
        val resumeOn = BootBookResumeStore.isEnabled(host)
        val resumeLabel = if (resumeOn) {
            I18n.tr("Возврат в книгу после включения: вкл.", "Resume book after power-on: on")
        } else {
            I18n.tr("Возврат в книгу после включения: выкл.", "Resume book after power-on: off")
        }
        val sections = listOf(Section.POWER, Section.KEYS, Section.GESTURES, Section.SYSTEM)
        val titles = arrayOf(
            resumeLabel,
            I18n.tr("Сон и автовыключение", "Sleep & auto power-off"),
            I18n.tr("Кнопки ридера", "Hardware keys"),
            I18n.tr("Жесты системы", "System gestures"),
            I18n.tr("Все настройки устройства", "All device settings")
        )
        show(AlertDialog.Builder(host).setTitle(I18n.tr("Настройки ридера", "Device settings"))
            .setItems(titles) { _, i ->
                if (i == 0) {
                    BootBookResumeStore.setEnabled(host, !resumeOn)
                    hardware()
                    return@setItems
                }
                val sec = sections[i - 1]
                if (sec == Section.POWER) {
                    val p = settings.adapter.observePowerPolicy()
                    settings.trace("timeoutMs=${p.screenOffTimeoutMs} shutdownRaw=${p.shutdownTimeoutRaw}")
                }
                open(sec)
            }.setNegativeButton(I18n.tr("Закрыть", "Close"), null))
    }

    fun gestures() {
        val config = settings.gestureStore.load()
        val directions = GestureDirection.entries
        val names = listOf(
            I18n.tr("Вверх", "Up"),
            I18n.tr("Вниз", "Down"),
            I18n.tr("Влево", "Left"),
            I18n.tr("Вправо", "Right")
        )
        fun save(next: GestureConfig) {
            settings.gestureStore.save(next)
            applyGestures(next)
            gestures()
        }
        val labels = buildList {
            add(if (config.enabled) I18n.tr("Отключить жесты", "Disable gestures") else I18n.tr("Включить жесты", "Enable gestures"))
            if (config.enabled) directions.forEachIndexed { i, dir ->
                add(names[i] + " · " + config.actionFor(dir).label)
            }
            add(I18n.tr("Восстановить исходные жесты", "Restore default gestures"))
        }
        show(AlertDialog.Builder(host).setTitle(I18n.tr("Жесты InkHome", "InkHome Gestures"))
            .setItems(labels.toTypedArray()) { _, i ->
                when (i) {
                    0 -> save(config.copy(enabled = !config.enabled))
                    labels.lastIndex -> {
                        applyGestures(settings.gestureStore.reset())
                        gestures()
                    }
                    else -> {
                        val dir = directions[i - 1]
                        val actions = InkHomeGestureAction.entries
                        show(AlertDialog.Builder(host).setTitle(I18n.tr("Свайп · ", "Swipe · ") + names[i - 1])
                            .setSingleChoiceItems(actions.map { it.label }.toTypedArray(),
                                config.actionFor(dir).ordinal) { _, j -> save(config.withAction(dir, actions[j])) }
                            .setNegativeButton(I18n.tr("Отмена", "Cancel")) { _, _ -> gestures() })
                    }
                }
            }.setNegativeButton(I18n.tr("Закрыть", "Close"), null))
    }
}
