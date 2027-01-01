package app.inkhome

import app.inkhome.integration.cloudsync.CloudSyncWindow
import app.inkhome.integration.diagnostics.CrashLogReporter
import app.inkhome.integration.diagnostics.CrashLogWindow
import app.inkhome.integration.settings.*
import app.inkhome.integration.update.AppUpdateWindow
import app.inkhome.feature.wallpaper.*
import app.inkhome.data.catalog.LocalCatalog
import app.inkhome.feature.home.*
import app.inkhome.integration.light.LightSession
import app.inkhome.integration.light.LightWindow
import app.inkhome.integration.refresh.RefreshSession
import app.inkhome.integration.refresh.RefreshWindow
import app.inkhome.feature.resume.BootBookResumeStore
import app.inkhome.feature.resume.BootResumeTarget
import app.inkhome.feature.resume.WakeActivity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowInsets
import android.widget.Toast
import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.Access
import app.inkhome.contracts.OpenResult
import app.inkhome.feature.reader.AndroidBookOpener
import app.inkhome.feature.panel.InkHomePanelContainer
import app.inkhome.feature.panel.PanelConfig
import app.inkhome.feature.library.LibraryActivity
import app.inkhome.feature.library.openCatalogBook

private const val LIBRARY_REQUEST = 109
private const val MAX_BOOT_RESUME_ATTEMPTS = 12
private const val BOOT_RESUME_RETRY_DELAY_MS = 1500L

class HomeActivity : MainActivity() {
    override val homeEntry = true
}

open class MainActivity : WakeActivity() {
    override val panelHandlesScreenEvents = true
    private lateinit var panel: InkHomePanelContainer
    private lateinit var desktop: HomeDesktop
    private val syncWindow by lazy {
        CloudSyncWindow(this, desktop.view::bindSync,
            { handleHomeAction(HomeAction.WifiSettings) }, desktop::resume)
    }
    private val crashLogWindow by lazy { CrashLogWindow(this) }
    private val updateWindow by lazy {
        AppUpdateWindow(this) { rel -> desktop.view.bindUpdate(rel?.version) }
    }
    private var opening = false
    private var bootResumeInFlight = false
    private var bootResumeAttempt = 0
    private val bootResumeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var bootResumeRetryRunnable: Runnable? = null
    private var leftForOtherScreen = false
    private var suppressNextShadeStep = false
    private var lastShadeExpanded = false
    protected open val homeEntry = false

    private val refresh by lazy { RefreshSession.get(this) }
    private val refreshWindow by lazy { RefreshWindow(this, "desktop") }
    private val light by lazy { LightSession(applicationContext) }
    private lateinit var lightWindow: LightWindow
    private val settings by lazy { SettingsSession(this) }
    private val wifiToggle by lazy { WifiToggleController(this) }
    private val fallback = DevicePort { ActionResult.Unsupported(getString(R.string.unsupported)) }
    private val device by lazy {
        val sections = settings.wrapDevicePort(fallback) { result ->
            if (result.usedFallback) result.hint?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        }
        light.wrapDevicePort(refresh.wrapDevicePort(sections))
    }
    private val panelPort = DevicePort { action ->
        when (action) {
            DeviceAction.Settings(Section.WALLPAPER) -> {
                showWallpaper()
                ActionResult.Done
            }
            DeviceAction.Settings(Section.WIFI) -> {
                if (wifiToggle.toggle()) {
                    panel.controller.refreshStatus()
                    ActionResult.Done
                } else device.perform(action)
            }
            else -> device.perform(action)
        }
    }
    private val controls by lazy {
        ReaderControls(this, settings, panel::configureGestures) { section ->
            show(device.perform(DeviceAction.Settings(section)))
        }
    }
    private var wallpaper: WallpaperHost? = null

    private fun createWallpaper(retained: WallpaperSession? = null): WallpaperHost {
        val app = applicationContext
        return WallpaperHost(this, device, WallpaperCoverSource {
            LocalCatalog.get(app).rows().map { it.book }.toWallpaperCovers()
        }, retained).also { wallpaper = it }
    }

    private fun showWallpaper() {
        refreshWindow.recordInteractiveStep()
        (wallpaper ?: createWallpaper()).show()
    }

    @Deprecated("Retain only the wallpaper session without the previous Activity")
    override fun onRetainNonConfigurationInstance(): Any? = wallpaper?.retain()

    private fun gesture(action: InkHomeGestureAction) {
        when (action) {
            InkHomeGestureAction.OPEN_APPS -> desktop.apps()
            InkHomeGestureAction.OPEN_SHADE -> panel.controller.expand()
            InkHomeGestureAction.OPEN_LIBRARY -> handleHomeAction(HomeAction.Library)
            InkHomeGestureAction.SHELF_NEXT_BOOK, InkHomeGestureAction.SHELF_PREVIOUS_BOOK -> {
                desktop.step(action)
                refreshWindow.recordInteractiveStep()
            }
            InkHomeGestureAction.NONE -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogReporter.install(this)
        noteDesktopEntry(homeEntry, savedInstanceState != null)
        desktop = HomeDesktop(this, homeEntry, ::handleHomeAction)
        val probe = refresh.coordinator.probe()
        refresh.trace("manual=${probe.manualInApp} auto=${probe.automaticInApp} targets=${probe.settingsTargets} interval=${refresh.coordinator.state.interval}")
        panel = InkHomePanelContainer.wrap(
            this, desktop.view, panelPort,
            PanelConfig.desktop(probe.canAttemptManualRefresh, probe.canAttemptAutoRefresh, probe.settingsActionAvailable, wallpaper = true),
            onRefreshIntervalChanged = refresh::syncInterval,
            onFullRefreshConfirmed = { refresh.coordinator.notifyManualRefreshConfirmed() }
        ).apply {
            onDisplayEvent = { action ->
                if (action == Intent.ACTION_SCREEN_OFF) leftForOtherScreen = false
                if (action == Intent.ACTION_SCREEN_ON) {
                    desktop.view.bindDate(app.inkhome.feature.panel.PanelTimeFormatter.formatDate(System.currentTimeMillis()))
                }
                handleDisplayEvent(action)
            }
            onDesktopGesture = ::gesture
            // Android 15+ draws the content under system bars by default.
            if (Build.VERSION.SDK_INT >= 35) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            }
        }
        panel.controller.openSystemRefreshFrequency = {
            refresh.adapter.openSystemRefreshFrequencySettings().toActionResult()
        }
        panel.controller.addListener { state ->
            val expanded = state.isExpanded
            if (expanded != lastShadeExpanded) {
                lastShadeExpanded = expanded
                if (expanded) {
                    val (hasSys, sysFreq) = refresh.observeSystemRefresh()
                    panel.controller.syncSystemRefresh(hasSys, sysFreq)
                }
                if (suppressNextShadeStep) suppressNextShadeStep = false
                else if (state.isScreenVisible) refreshWindow.recordInteractiveStep()
            }
        }
        lightWindow = LightWindow(panel.controller) { light.controller }
        setContentView(panel)
        bindPanelBack()
        @Suppress("DEPRECATION")
        (lastNonConfigurationInstance as? WallpaperSession)?.let { createWallpaper(it) }
        if (!hasPendingWake() && savedInstanceState?.getBoolean("wallpaperVisible") == true) showWallpaper()
    }

    private fun bindPanelBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val callback = android.window.OnBackInvokedCallback { panel.handleBackPress() }
        var registered = false
        panel.controller.addListener { state ->
            if (state.isExpanded != registered) {
                if (state.isExpanded) {
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback
                    )
                } else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
                registered = state.isExpanded
            }
        }
    }

    // API 30–32 (including the E6) still dispatch here. API 33+ uses bindPanelBack above.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back dispatch on E6")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!panel.handleBackPress()) super.onBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when {
            intent.hasCategory(Intent.CATEGORY_HOME) -> {
                explicitHome()
                showShelfAfterWake()
            }
            intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) -> {
                explicitPreview()
            }
        }
    }

    override fun showShelfAfterWake() {
        leftForOtherScreen = false
        suppressNextShadeStep = panel.controller.state.isExpanded
        syncWindow.close()
        updateWindow.close()
        crashLogWindow.close()
        controls.close()
        wallpaper?.dismiss()
        desktop.closeMenu()
        desktop.view.scrollTo(0, 0)
        panel.controller.collapse()
        panel.controller.clearFeedback()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        refreshWindow.focus(hasFocus)
        if (::lightWindow.isInitialized) lightWindow.focus(hasFocus)
    }

    override fun onPause() {
        cancelBootResumeRetry()
        bootResumeInFlight = false
        wifiToggle.stopObserving()
        syncWindow.pause()
        updateWindow.pause()
        lightWindow.pause()
        desktop.pause()
        refreshWindow.pause()
        super.onPause()
    }

    override fun onStop() {
        val power = getSystemService(android.os.PowerManager::class.java)
        if (!isChangingConfigurations && power.isInteractive && !hasPendingWake()) {
            leftForOtherScreen = true
        } else {
            leftForOtherScreen = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (leftForOtherScreen && !hasPendingWake()) {
            leftForOtherScreen = false
            refreshWindow.expectScreen()
        }
        panel.configureGestures(settings.gestureStore.load())
        refreshWindow.resume()
        val (hasSysRefresh, sysRefreshFreq) = refresh.observeSystemRefresh()
        panel.controller.syncSystemRefresh(hasSysRefresh, sysRefreshFreq)
        lightWindow.resume(hasWindowFocus())
        desktop.view.bindDate(app.inkhome.feature.panel.PanelTimeFormatter.formatDate(System.currentTimeMillis()))
        desktop.resume()
        syncWindow.resume()
        updateWindow.resume()
        wifiToggle.startObserving { enabled ->
            desktop.view.bindWifi(enabled)
            panel.controller.refreshStatus()
            updateWindow.onWifiChanged(enabled)
        }
        scheduleBootBookResume(initialDelayMs = 650L)
    }

    private fun cancelBootResumeRetry() {
        bootResumeRetryRunnable?.let { bootResumeHandler.removeCallbacks(it) }
        bootResumeRetryRunnable = null
    }

    private fun abortPendingBootResumeOnUserAction() {
        cancelBootResumeRetry()
        bootResumeInFlight = false
        if (BootBookResumeStore.peekPendingBootResume(this, homeEntry) != null) {
            BootBookResumeStore.markBootResumeFinished(this, keepActiveForNextBoot = false)
        }
    }

    private fun scheduleBootBookResume(initialDelayMs: Long) {
        if (bootResumeInFlight || opening) return
        val target = BootBookResumeStore.peekPendingBootResume(this, homeEntry)
        if (target == null) {
            BootBookResumeStore.clearIfSameBoot(this)
            return
        }
        cancelBootResumeRetry()
        val runnable = Runnable { attemptBootBookResume(target) }
        bootResumeRetryRunnable = runnable
        bootResumeHandler.postDelayed(runnable, initialDelayMs)
    }

    private fun attemptBootBookResume(target: BootResumeTarget) {
        if (isDestroyed || isFinishing || bootResumeInFlight || opening) return
        // Ensure we are still eligible and the user has unlocked the device.
        val currentTarget = BootBookResumeStore.peekPendingBootResume(this, homeEntry) ?: return
        val unlocked = runCatching {
            getSystemService(android.os.UserManager::class.java).isUserUnlocked
        }.getOrDefault(true)
        if (!unlocked) {
            retryOrFallbackBootResume(currentTarget)
            return
        }
        when (currentTarget) {
            is BootResumeTarget.ReaderApp -> {
                val launched = launch(desktop.launchApp(currentTarget.readerPackage)) is ActionResult.Done
                if (launched) {
                    BootBookResumeStore.markBootResumeFinished(this, keepActiveForNextBoot = true)
                } else {
                    retryOrFallbackBootResume(currentTarget)
                }
            }
            is BootResumeTarget.Book -> {
                bootResumeInFlight = true
                val appCtx = applicationContext
                app.inkhome.data.catalog.LibraryIO.submit {
                    val entry = runCatching {
                        LocalCatalog.get(appCtx).rows().firstOrNull { it.book.id == currentTarget.bookId }
                    }.getOrNull()
                    runOnUiThread {
                        if (isDestroyed || isFinishing) {
                            bootResumeInFlight = false
                            return@runOnUiThread
                        }
                        if (entry == null || entry.book.access != Access.READABLE) {
                            bootResumeInFlight = false
                            retryOrFallbackBootResume(currentTarget)
                            return@runOnUiThread
                        }
                        opening = true
                        openCatalogBook(entry) { reason ->
                            opening = false
                            bootResumeInFlight = false
                            if (reason == null) {
                                bootResumeAttempt = 0
                                BootBookResumeStore.markBootResumeFinished(this, keepActiveForNextBoot = true)
                            } else {
                                retryOrFallbackBootResume(currentTarget)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun retryOrFallbackBootResume(target: BootResumeTarget) {
        // On Meebook E6, ExternalStorageProvider often mounts 5-10 seconds after HomeActivity first resumes.
        if (bootResumeAttempt < MAX_BOOT_RESUME_ATTEMPTS) {
            bootResumeAttempt++
            scheduleBootBookResume(initialDelayMs = BOOT_RESUME_RETRY_DELAY_MS)
            return
        }
        bootResumeAttempt = 0
        val fallbackPkg = (target as? BootResumeTarget.Book)?.fallbackReaderPackage?.takeIf { it.isNotBlank() }
        if (fallbackPkg != null && launch(desktop.launchApp(fallbackPkg)) is ActionResult.Done) {
            BootBookResumeStore.markBootResumeFinished(this, keepActiveForNextBoot = true)
        } else {
            BootBookResumeStore.markBootResumeFinished(this, keepActiveForNextBoot = false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("wallpaperVisible", wallpaper?.isShowing() == true)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        cancelBootResumeRetry()
        syncWindow.close()
        updateWindow.close()
        crashLogWindow.close()
        controls.close()
        wallpaper?.destroy(isChangingConfigurations)
        wallpaper = null
        lightWindow.destroy()
        desktop.closeMenu()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun handleHomeAction(action: HomeAction) {
        abortPendingBootResumeOnUserAction()
        when (action) {
            is HomeAction.Read -> {
                if (opening) return
                opening = true
                openCatalogBook(action.entry) { reason ->
                    opening = false
                    if (reason != null) show(ActionResult.Failure(reason))
                }
            }
            HomeAction.Library -> startActivityForResult(Intent(this, LibraryActivity::class.java), LIBRARY_REQUEST)
            HomeAction.Wifi -> {
                if (!wifiToggle.toggle()) show(device.perform(DeviceAction.Settings(Section.WIFI)))
            }
            HomeAction.WifiSettings -> show(device.perform(DeviceAction.Settings(Section.WIFI)))
            HomeAction.Light, HomeAction.ControlPanel -> panel.controller.expand()
            HomeAction.Gestures -> controls.gestures()
            HomeAction.Hardware -> controls.hardware()
            HomeAction.Wallpaper -> showWallpaper()
            HomeAction.Diagnostics -> crashLogWindow.show()
            HomeAction.Sync -> syncWindow.tap()
            HomeAction.SyncSettings -> syncWindow.settings()
            HomeAction.Updates -> updateWindow.show()
            HomeAction.AllApps -> desktop.apps()
            HomeAction.Customize -> desktop.customize()
            HomeAction.SystemHome -> show(device.perform(DeviceAction.Settings(Section.HOME)))
            HomeAction.Close -> if (!homeEntry) finish()
            is HomeAction.App -> when (action.key) {
                FILES -> show(launch(desktop.launchSystemFileManager()) )
                DEVICE -> show(device.perform(DeviceAction.Settings(Section.SYSTEM)))
                else -> {
                    val configuredReader = HomePreferences(this).read().reader
                    val launched = launch(desktop.launchApp(action.key))
                    if (launched is ActionResult.Done && BootBookResumeStore.isReaderPackage(action.key, configuredReader)) {
                        BootBookResumeStore.markReaderAppOpened(this, action.key)
                    }
                    show(launched)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pickBook() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        try {
            startActivityForResult(picker, 100)
        } catch (_: ActivityNotFoundException) {
            show(ActionResult.Unsupported(getString(R.string.unsupported)))
        }
    }

    @Deprecated("Framework callback for the document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (wallpaper?.onActivityResult(requestCode, resultCode, data) == true) return
        if (syncWindow.onActivityResult(requestCode, resultCode, data)) return
        if (requestCode == LIBRARY_REQUEST && resultCode == RESULT_OK) refreshWindow.expectScreen()
        if (requestCode != 100 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (uri.scheme != "content") return
        val launchAllowed = captureLaunch()
        Thread {
            val result = try {
                val column = OpenableColumns.DISPLAY_NAME
                val name = contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: uri.lastPathSegment.orEmpty()
                val ref = BookRef(uri.toString(), uri.toString(), name,
                    contentResolver.getType(uri).orEmpty(), System.currentTimeMillis(), Access.READABLE)
                AndroidBookOpener(this, launchAllowed = launchAllowed).open(ref)
            } catch (_: RuntimeException) {
                OpenResult.Failure("Не удалось открыть выбранный документ")
            }
            if (result is OpenResult.Failure) runOnUiThread {
                if (!isDestroyed && launchAllowed()) show(ActionResult.Failure(result.reason))
            }
        }.start()
    }

    private fun launch(intent: Intent?): ActionResult {
        val missing = ActionResult.Unsupported(getString(R.string.unsupported))
        if (intent == null) return missing
        return try {
            startActivity(intent)
            ActionResult.Done
        } catch (_: ActivityNotFoundException) {
            missing
        } catch (_: SecurityException) {
            ActionResult.Failure(getString(R.string.access_denied))
        }
    }

    private fun show(result: ActionResult) {
        val message = when (result) {
            is ActionResult.Unsupported -> result.reason
            is ActionResult.Failure -> result.reason
            else -> return
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
