package app.inkhome.feature.wallpaper

import app.inkhome.contracts.ActionResult
import app.inkhome.contracts.DeviceAction
import app.inkhome.contracts.DevicePort
import app.inkhome.contracts.Section
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pure-Kotlin state machine for IH-12 ("Заставки").
 *
 * Key invariants:
 * - [WallpaperSlot.SLEEP] and [WallpaperSlot.POWER_OFF] have completely independent drafts,
 *   scale modes, operation epochs, cancellation flags, and saved copy records.
 * - Importing an image ONLY generates a monochrome preview off the UI thread; it NEVER saves
 *   a file or opens system wallpaper settings automatically.
 * - Saving requires an explicit [saveCopy] command and writes the exact prepared bytes to a
 *   distinct non-colliding copy without mutating originals or previous saved copies.
 * - Opening system wallpaper settings ALWAYS goes through the injected [DevicePort] via
 *   [DeviceAction.Settings] with [Section.WALLPAPER], and NEVER fabricates confirmation of
 *   system-level wallpaper assignment.
 * - Detached views / screen rotations safely reconnect via [addListener]/[removeListener],
 *   while [dispose] cancels in-flight work, releases handles, and discards late completions.
 */
class WallpaperController(
    private val pipeline: WallpaperPipeline,
    private val copyStore: WallpaperCopyStore,
    private val stateStore: WallpaperStateStore,
    private var devicePort: DevicePort,
    private val executor: WallpaperExecutor,
    private val mainThread: MainThreadDispatcher,
    private val coverSource: WallpaperCoverSource? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val catalogExecutor: WallpaperExecutor = executor
) {
    internal fun bindDevice(port: DevicePort) { devicePort = port }

    private val listeners = CopyOnWriteArrayList<(WallpaperUiState) -> Unit>()
    private val activeFlags = mutableMapOf<WallpaperSlot, CancellationFlag>()
    private val activeSources = mutableMapOf<WallpaperSlot, WallpaperSource>()
    private val savedPreviews = mutableMapOf<WallpaperSlot, WallpaperPreviewHandle>()
    private var lastSavedSlot: WallpaperSlot? = null
    private var operationSeq: Long = 0L

    var state: WallpaperUiState = loadInitialState()
        private set

    private fun loadInitialState(): WallpaperUiState {
        val sleepSaved = runCatching { stateStore.load(WallpaperSlot.SLEEP) }.getOrNull()
        val powerOffSaved = runCatching { stateStore.load(WallpaperSlot.POWER_OFF) }.getOrNull()
        lastSavedSlot = when {
            sleepSaved != null && powerOffSaved != null ->
                if (sleepSaved.savedAtMillis >= powerOffSaved.savedAtMillis) WallpaperSlot.SLEEP else WallpaperSlot.POWER_OFF
            sleepSaved != null -> WallpaperSlot.SLEEP
            powerOffSaved != null -> WallpaperSlot.POWER_OFF
            else -> null
        }
        return WallpaperUiState(
            sleep = SlotUiState(
                slot = WallpaperSlot.SLEEP,
                selectedMode = sleepSaved?.mode ?: ScaleMode.FIT,
                saved = sleepSaved
            ),
            powerOff = SlotUiState(
                slot = WallpaperSlot.POWER_OFF,
                selectedMode = powerOffSaved?.mode ?: ScaleMode.FIT,
                saved = powerOffSaved
            )
        )
    }

    fun savedPreviewFor(slot: WallpaperSlot): WallpaperPreviewHandle? = savedPreviews[slot]

    internal fun restorePreviews(load: (SavedWallpaperRecord) -> WallpaperPreviewHandle?) {
        if (state.isDisposed) return
        val pending = WallpaperSlot.entries.mapNotNull { slot ->
            val record = state.slot(slot).saved ?: return@mapNotNull null
            if (slot in savedPreviews) return@mapNotNull null
            slot to record
        }
        if (pending.isEmpty()) return
        // Load all saved previews in a single batch to prevent double E-Ink flashes on open.
        executor.execute {
            val loaded = pending.map { (slot, record) ->
                Triple(slot, record, runCatching { load(record) }.getOrNull())
            }
            mainThread.post {
                var changed = false
                for ((slot, record, preview) in loaded) {
                    if (state.isDisposed || state.slot(slot).saved != record || slot in savedPreviews) {
                        preview?.release()
                    } else if (preview != null) {
                        savedPreviews[slot] = preview
                        changed = true
                    }
                }
                if (changed && !state.isDisposed) updateState { this }
            }
        }
    }

    fun addListener(listener: (WallpaperUiState) -> Unit) {
        if (state.isDisposed) return
        listeners.addIfAbsent(listener)
        listener(state)
    }

    fun removeListener(listener: (WallpaperUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun setScaleMode(slot: WallpaperSlot, mode: ScaleMode) {
        if (state.isDisposed) return
        val currentSlot = state.slot(slot)
        if (currentSlot.selectedMode == mode || currentSlot.phase == SlotPhase.SAVING) return

        updateState { withSlot(currentSlot.copy(selectedMode = mode)) }

        val sourceToReprocess = currentSlot.draft?.source ?: activeSources[slot]
        if (sourceToReprocess != null && currentSlot.phase != SlotPhase.SAVING) {
            importImage(slot, sourceToReprocess)
        }
    }

    fun importImage(slot: WallpaperSlot, source: WallpaperSource) {
        if (state.isDisposed) return
        val currentSlot = state.slot(slot)
        if (currentSlot.phase == SlotPhase.SAVING) return
        dismissCatalogCoverPicker()
        val mode = currentSlot.selectedMode

        activeFlags[slot]?.cancel()
        val flag = CancellationFlag()
        activeFlags[slot] = flag
        activeSources[slot] = source

        val previousDraft = currentSlot.draft
        val opId = ++operationSeq

        updateState {
            copy(coverPickerSlot = if (coverPickerSlot == slot) null else coverPickerSlot).withSlot(
                currentSlot.copy(
                    phase = SlotPhase.PROCESSING,
                    draft = null,
                    lastError = null,
                    activeOperationId = opId
                )
            )
        }
        if (previousDraft != null && currentSlot.phase != SlotPhase.SAVING) {
            previousDraft.releaseResources()
        }

        executor.execute {
            val outcome = try {
                pipeline.prepare(slot, source, mode, flag)
            } catch (_: SecurityException) {
                PrepareOutcome.Failure(WallpaperError.AccessDenied)
            } catch (_: java.io.IOException) {
                PrepareOutcome.Failure(WallpaperError.ReadFailed)
            } catch (_: RuntimeException) {
                PrepareOutcome.Failure(WallpaperError.ReadFailed)
            }
            mainThread.post {
                onPrepareFinished(slot, opId, outcome)
            }
        }
    }

    private fun onPrepareFinished(slot: WallpaperSlot, opId: Long, outcome: PrepareOutcome) {
        if (state.isDisposed) {
            if (outcome is PrepareOutcome.Success) {
                outcome.prepared.releaseResources()
            }
            return
        }
        val currentSlot = state.slot(slot)
        if (currentSlot.activeOperationId != opId) {
            // Stale completion from an older import/mode-switch/cancelled job.
            if (outcome is PrepareOutcome.Success) {
                outcome.prepared.releaseResources()
            }
            return
        }

        when (outcome) {
            is PrepareOutcome.Success -> {
                updateState {
                    withSlot(
                        currentSlot.copy(
                            phase = SlotPhase.PREVIEW_READY,
                            draft = outcome.prepared,
                            lastError = null
                        )
                    )
                }
            }
            is PrepareOutcome.Failure -> {
                if (outcome.error is WallpaperError.Cancelled) {
                    activeSources.remove(slot)
                    updateState {
                        withSlot(
                            currentSlot.copy(
                                phase = SlotPhase.IDLE,
                                draft = null,
                                lastError = null
                            )
                        )
                    }
                } else {
                    activeSources.remove(slot)
                    updateState {
                        withSlot(
                            currentSlot.copy(
                                phase = SlotPhase.ERROR,
                                draft = null,
                                lastError = outcome.error
                            )
                        )
                    }
                }
            }
        }
    }

    fun cancelSlot(slot: WallpaperSlot) {
        if (state.isDisposed) return
        val currentSlot = state.slot(slot)
        if (activeFlags[slot]?.cancel() == false && currentSlot.phase == SlotPhase.SAVING) return
        activeFlags.remove(slot)
        activeSources.remove(slot)
        val previousDraft = currentSlot.draft
        val opId = ++operationSeq

        updateState {
            copy(coverPickerSlot = if (coverPickerSlot == slot) null else coverPickerSlot).withSlot(
                currentSlot.copy(
                    phase = SlotPhase.IDLE,
                    draft = null,
                    lastError = null,
                    activeOperationId = opId
                )
            )
        }
        if (previousDraft != null && currentSlot.phase != SlotPhase.SAVING) {
            previousDraft.releaseResources()
        }
    }

    fun saveCopy(slot: WallpaperSlot) {
        if (state.isDisposed) return
        val currentSlot = state.slot(slot)
        val draft = currentSlot.draft ?: return
        if (currentSlot.phase != SlotPhase.PREVIEW_READY) return

        activeFlags[slot]?.cancel()
        val flag = CancellationFlag()
        activeFlags[slot] = flag
        val opId = ++operationSeq
        val now = clock()

        val savedNames = listOfNotNull(state.sleep.saved?.fileName, state.powerOff.saved?.fileName)

        updateState {
            withSlot(
                currentSlot.copy(
                    phase = SlotPhase.SAVING,
                    lastError = null,
                    activeOperationId = opId
                )
            )
        }

        executor.execute {
            val outcome = try {
                val knownNames = buildSet {
                    addAll(runCatching { copyStore.existingFileNames() }.getOrDefault(emptySet()))
                    addAll(savedNames)
                }
                val extension = if (draft.mimeType.equals("image/jpeg", ignoreCase = true)) "jpg" else "png"
                val fileName = WallpaperFileNaming.createDistinctFileName(
                    slot = slot,
                    mode = draft.mode,
                    sourceDisplayName = draft.source.displayName,
                    timestampMillis = now,
                    zoneId = zoneId,
                    existingNames = knownNames,
                    extension = extension
                )
                copyStore.saveCopy(
                    slot = slot,
                    fileName = fileName,
                    mode = draft.mode,
                    width = draft.outputWidth,
                    height = draft.outputHeight,
                    payload = draft.payload,
                    savedAtMillis = now,
                    cancellation = flag
                )
            } catch (_: SecurityException) {
                SaveOutcome.Failure(WallpaperError.AccessDenied)
            } catch (_: RuntimeException) {
                SaveOutcome.Failure(WallpaperError.WriteFailed)
            }
            if (outcome is SaveOutcome.Saved) runCatching { stateStore.save(outcome.record) }
            mainThread.post {
                onSaveFinished(slot, opId, draft, outcome)
            }
        }
    }

    private fun onSaveFinished(
        slot: WallpaperSlot,
        opId: Long,
        draft: PreparedWallpaper,
        outcome: SaveOutcome
    ) {
        if (state.isDisposed) {
            draft.releaseResources()
            return
        }
        val currentSlot = state.slot(slot)
        if (currentSlot.activeOperationId != opId) {
            // Stale save result after cancel/re-import; worker finished, safe to release draft now.
            draft.releaseResources()
            return
        }

        when (outcome) {
            is SaveOutcome.Saved -> {
                // Transfer preview ownership to savedPreviews and release encoded payload temp data.
                val previousSavedPreview = savedPreviews.put(slot, draft.preview)
                if (previousSavedPreview !== draft.preview) {
                    previousSavedPreview?.release()
                }
                draft.payload.release()
                activeSources.remove(slot)
                lastSavedSlot = slot

                updateState {
                    copy(
                        handoff = WallpaperHandoffState.ExportedNotAssigned(
                            slot = slot,
                            fileName = outcome.record.fileName,
                            relativeFolder = outcome.record.relativeFolder
                        )
                    ).withSlot(
                        currentSlot.copy(
                            phase = SlotPhase.IDLE,
                            draft = null,
                            saved = outcome.record,
                            lastError = null
                        )
                    )
                }
            }
            is SaveOutcome.Failure -> {
                if (outcome.error is WallpaperError.Cancelled) {
                    updateState {
                        withSlot(
                            currentSlot.copy(
                                phase = SlotPhase.IDLE,
                                draft = null,
                                lastError = null
                            )
                        )
                    }
                    draft.releaseResources()
                    activeSources.remove(slot)
                } else {
                    // Preserve previous saved copy and keep error visible without corrupting state.
                    updateState {
                        withSlot(
                            currentSlot.copy(
                                phase = SlotPhase.ERROR,
                                draft = null,
                                lastError = outcome.error
                            )
                        )
                    }
                    draft.releaseResources()
                    activeSources.remove(slot)
                }
            }
        }
    }

    fun openWallpaperSettings(preferredSlot: WallpaperSlot? = null): ActionResult {
        if (state.isDisposed) {
            return ActionResult.Failure("Экран заставок закрыт")
        }
        val targetSlot = preferredSlot ?: lastSavedSlot
        val record = targetSlot?.let { state.slot(it).saved }
            ?: state.sleep.saved
            ?: state.powerOff.saved

        val result = try {
            devicePort.perform(DeviceAction.Settings(Section.WALLPAPER))
        } catch (_: SecurityException) {
            ActionResult.Failure("Нет доступа к системному разделу обоев")
        } catch (_: RuntimeException) {
            ActionResult.Failure("Системный раздел обоев недоступен")
        }

        val nextHandoff = when (result) {
            ActionResult.SettingsOpened,
            ActionResult.Done -> WallpaperHandoffState.SettingsOpenedUnconfirmed(
                slot = record?.slot ?: targetSlot,
                fileName = record?.fileName,
                relativeFolder = record?.relativeFolder
            )
            is ActionResult.Unsupported -> WallpaperHandoffState.ManualRequired(
                slot = record?.slot ?: targetSlot,
                fileName = record?.fileName,
                relativeFolder = record?.relativeFolder,
                reason = result.reason
            )
            is ActionResult.Failure -> WallpaperHandoffState.OpenFailed(
                slot = record?.slot ?: targetSlot,
                fileName = record?.fileName,
                relativeFolder = record?.relativeFolder,
                reason = result.reason
            )
        }
        updateState { copy(handoff = nextHandoff) }
        return result
    }

    fun hasCatalogCoverSource(): Boolean = coverSource != null

    private var coverRequest = 0L

    fun openCatalogCoverPicker(slot: WallpaperSlot) {
        if (state.isDisposed) return
        val source = coverSource ?: return
        val request = ++coverRequest
        catalogExecutor.execute {
            val covers = runCatching { source.availableCovers() }.getOrDefault(emptyList())
            mainThread.post {
                if (!state.isDisposed && coverRequest == request) {
                    updateState { copy(availableCovers = covers, coverPickerSlot = slot) }
                }
            }
        }
    }

    fun dismissCatalogCoverPicker() {
        coverRequest++
        if (state.isDisposed) return
        if (state.coverPickerSlot == null) return
        updateState { copy(coverPickerSlot = null, availableCovers = emptyList()) }
    }

    fun importFromCatalogCover(slot: WallpaperSlot, cover: CatalogCoverItem) {
        if (state.isDisposed) return
        dismissCatalogCoverPicker()
        importImage(slot, cover.toWallpaperSource())
    }

    fun dispose() {
        if (state.isDisposed) return
        activeFlags.values.forEach { it.cancel() }
        activeFlags.clear()
        activeSources.clear()
        operationSeq++

        val sleepSaving = state.sleep.phase == SlotPhase.SAVING
        val powerOffSaving = state.powerOff.phase == SlotPhase.SAVING
        val sleepDraft = state.sleep.draft
        val powerOffDraft = state.powerOff.draft
        val previewsToRelease = savedPreviews.values.toList()
        savedPreviews.clear()

        state = state.copy(
            sleep = state.sleep.copy(
                phase = SlotPhase.IDLE,
                draft = null,
                activeOperationId = operationSeq
            ),
            powerOff = state.powerOff.copy(
                phase = SlotPhase.IDLE,
                draft = null,
                activeOperationId = operationSeq
            ),
            coverPickerSlot = null,
            isDisposed = true
        )
        listeners.clear()

        if (!sleepSaving) sleepDraft?.releaseResources()
        if (!powerOffSaving) powerOffDraft?.releaseResources()
        previewsToRelease.forEach { it.release() }
    }

    private fun updateState(transform: WallpaperUiState.() -> WallpaperUiState) {
        if (state.isDisposed) return
        val next = state.transform()
        state = next
        for (listener in listeners) {
            listener(next)
        }
    }
}
