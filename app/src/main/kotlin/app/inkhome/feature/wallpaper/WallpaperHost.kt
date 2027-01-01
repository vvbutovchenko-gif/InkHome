package app.inkhome.feature.wallpaper

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.Toast
import app.inkhome.contracts.DevicePort

/**
 * Connectable host dialog for IH-12 ("Заставки") that attaches [WallpaperView] to an existing
 * [Activity] without adding a separate Activity to AndroidManifest.xml.
 *
 * Host Activity integration requires only:
 * 1) `wallpaperHost.show()` when the user opens "Заставки",
 * 2) forwarding `onActivityResult` to `wallpaperHost.onActivityResult(requestCode, resultCode, data)`,
 * 3) calling `wallpaperHost.destroy()` in `Activity.onDestroy()`.
 */
class WallpaperHost(
    private val activity: Activity,
    devicePort: DevicePort,
    coverSource: WallpaperCoverSource? = null,
    retained: WallpaperSession? = null,
    private val requestCodeSleep: Int = DEFAULT_REQUEST_CODE_SLEEP,
    private val requestCodePowerOff: Int = DEFAULT_REQUEST_CODE_POWER_OFF,
    private val requestCodeWallpaperFolder: Int = DEFAULT_REQUEST_CODE_WALLPAPER_TREE
) {
    private val session = retained ?: WallpaperSession(
        context = activity.applicationContext,
        devicePort = devicePort,
        coverSource = coverSource
    )

    val controller: WallpaperController
        get() = session.controller

    init { controller.bindDevice(devicePort) }

    fun retain(): WallpaperSession {
        controller.bindDevice(DevicePort { app.inkhome.contracts.ActionResult.Unsupported("Экран закрыт") })
        return session
    }

    private var dialog: Dialog? = null
    private var view: WallpaperView? = null

    fun show() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (dialog?.isShowing == true) return

        val contentView = WallpaperView(
            context = activity,
            controller = session.controller,
            onRequestPickImage = ::launchSystemPicker,
            onRequestPickWallpaperFolder = ::launchWallpaperFolderPicker,
            onClose = ::dismiss
        ).apply {
            if (Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { v, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            }
        }
        view = contentView

        val createdDialog = Dialog(activity, app.inkhome.R.style.InkTheme).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(contentView)
            setCancelable(true)
            setOnCancelListener { this@WallpaperHost.dismiss() }
            setOnKeyListener { _, keyCode, event ->
                keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP &&
                    contentView.handleBackPress()
            }
            window?.apply {
                setWindowAnimations(0)
                clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0f)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
        }
        dialog = createdDialog
        createdDialog.show()
        if (Build.VERSION.SDK_INT >= 33) {
            createdDialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { if (!contentView.handleBackPress()) dismiss() }
        }
    }

    fun dismiss() {
        detachWindow()
        controller.dismissCatalogCoverPicker()
        for (slot in WallpaperSlot.entries) {
            if (controller.state.slot(slot).phase != SlotPhase.SAVING) controller.cancelSlot(slot)
        }
    }

    private fun detachWindow() {
        view?.detach()
        view = null
        dialog?.dismiss()
        dialog = null
    }

    fun isShowing(): Boolean = dialog?.isShowing == true

    @Suppress("DEPRECATION")
    private fun launchSystemPicker(slot: WallpaperSlot) {
        if (activity.isFinishing || activity.isDestroyed) return
        val requestCode = when (slot) {
            WallpaperSlot.SLEEP -> requestCodeSleep
            WallpaperSlot.POWER_OFF -> requestCodePowerOff
        }
        try {
            activity.startActivityForResult(WallpaperIntents.createOpenImageIntent(), requestCode)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "Системный выбор файлов недоступен.", Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(activity, "Нет доступа к системному выбору файлов.", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun launchWallpaperFolderPicker() {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            activity.startActivityForResult(
                DynamicWallpaperEngine.createPickWallpaperFolderIntent(),
                requestCodeWallpaperFolder
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, app.inkhome.i18n.I18n.tr("Выбор папок недоступен на устройстве.", "Folder picker unavailable on this device."), Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(activity, app.inkhome.i18n.I18n.tr("Нет доступа к выбору папок.", "No access to folder picker."), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Routes the host Activity's `onActivityResult` back to the corresponding wallpaper slot.
     * Returns `true` if the requestCode belonged to IH-12 (including user cancellation).
     */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode == requestCodeWallpaperFolder) {
            if (resultCode != Activity.RESULT_OK) return true
            val treeUri = data?.data ?: return true
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                activity.contentResolver.takePersistableUriPermission(treeUri, flags)
            }
            val current = DynamicWallpaperStore.load(activity)
            DynamicWallpaperStore.save(activity, current.copy(wallpaperFolderUri = treeUri.toString()))
            view?.onWallpaperFolderGranted()
            return true
        }
        val slot = when (requestCode) {
            requestCodeSleep -> WallpaperSlot.SLEEP
            requestCodePowerOff -> WallpaperSlot.POWER_OFF
            else -> return false
        }
        if (resultCode != Activity.RESULT_OK) {
            // User cancelled system picker: do not modify existing draft, saved copy, or other slot.
            return true
        }
        val uri = data?.data ?: return true
        if (!isShowing()) return true
        val source = WallpaperIntents.resolvePickedSource(uri) ?: run {
            Toast.makeText(activity, "Выберите локальный файл через системное меню", Toast.LENGTH_SHORT).show()
            return true
        }
        session.controller.importImage(slot, source)
        return true
    }

    /**
     * Releases dialog views and disposes the underlying [WallpaperSession].
     * Safe to call multiple times (e.g. from Activity.onDestroy).
     */
    fun destroy(retaining: Boolean = false) {
        detachWindow()
        if (!retaining) session.dispose()
    }

    companion object {
        const val DEFAULT_REQUEST_CODE_SLEEP: Int = 1201
        const val DEFAULT_REQUEST_CODE_POWER_OFF: Int = 1202
        const val DEFAULT_REQUEST_CODE_WALLPAPER_TREE: Int = 1203
    }
}
