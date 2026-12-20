package app.inkhome.feature.wallpaper

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import app.inkhome.contracts.Access
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.DevicePort
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Helper converting catalog [BookRef] entries into explicit opt-in [CatalogCoverItem] choices.
 * Deliberately ignores reading progress and AlReaderX state.
 */
fun List<BookRef>.toWallpaperCovers(): List<CatalogCoverItem> = asSequence()
    .filter { it.access == Access.READABLE && !it.coverUri.isNullOrBlank() }
    .map { book ->
        CatalogCoverItem(
            bookId = book.id,
            title = book.title?.takeIf { it.isNotBlank() } ?: book.fileName,
            author = book.author?.takeIf { it.isNotBlank() },
            coverUri = book.coverUri.orEmpty()
        )
    }
    .sortedBy { it.title.lowercase() }
    .toList()

/**
 * Standard Android intents and result parsing for picking wallpaper images without extra permissions.
 */
object WallpaperIntents {
    fun createOpenImageIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "image/*"
        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        putExtra(
            Intent.EXTRA_MIME_TYPES,
            arrayOf("image/png", "image/jpeg", "image/webp", "image/bmp")
        )
    }

    // Do not block on provider metadata in onActivityResult. The worker limits actual bytes.
    fun resolvePickedSource(uri: Uri): WallpaperSource? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) return null
        return WallpaperSource(uri.toString(), "image", uri.toString())
    }
}

internal class TempFileInputData(
    private val file: File,
    override val byteCount: Long
) : WallpaperInputData {
    override fun openStream(): InputStream = FileInputStream(file)

    override fun close() {
        runCatching { file.delete() }
    }
}

internal class TempFileEncodedPayload(
    private val file: File,
    override val byteCount: Long,
    override val mimeType: String,
    override val sha256: String
) : WallpaperEncodedPayload {
    override fun openStream(): InputStream = FileInputStream(file)

    override fun release() {
        runCatching { file.delete() }
    }
}

class AndroidPreviewHandle internal constructor(
    bitmap: Bitmap
) : WallpaperPreviewHandle {
    @Volatile
    private var bitmapRef: Bitmap? = bitmap

    override val width: Int = bitmap.width
    override val height: Int = bitmap.height

    fun bitmapOrNull(): Bitmap? = bitmapRef?.takeUnless { it.isRecycled }

    override fun release() {
        val current = bitmapRef
        bitmapRef = null
        if (current != null && !current.isRecycled) {
            current.recycle()
        }
    }
}

/**
 * Streams input images from `content://` or private `file://` URIs into a bounded temporary cache
 * file without loading large raw payloads into Java heap and without mutating originals.
 */
class AndroidWallpaperSourceReader(context: Context) : WallpaperSourceReader {
    private val appContext = context.applicationContext
    private val tempDir = File(appContext.cacheDir, "inkhome-wallpaper-tmp")

    override fun readBounded(
        source: WallpaperSource,
        limits: WallpaperLimits,
        cancellation: CancellationFlag
    ): ReadOutcome {
        if (cancellation.isCancelled()) return ReadOutcome.Failure(WallpaperError.Cancelled)

        val uri = try {
            Uri.parse(source.uri)
        } catch (_: RuntimeException) {
            return ReadOutcome.Failure(WallpaperError.ReadFailed)
        }

        val inputStream = try {
            when (uri.scheme) {
                ContentResolver.SCHEME_CONTENT -> appContext.contentResolver.openInputStream(uri)
                ContentResolver.SCHEME_FILE -> {
                    val path = uri.path ?: return ReadOutcome.Failure(WallpaperError.ReadFailed)
                    val file = File(path)
                    if (!file.isFile) return ReadOutcome.Failure(WallpaperError.ReadFailed)
                    FileInputStream(file)
                }
                else -> return ReadOutcome.Failure(WallpaperError.AccessDenied)
            }
        } catch (_: SecurityException) {
            return ReadOutcome.Failure(WallpaperError.AccessDenied)
        } catch (_: IOException) {
            return ReadOutcome.Failure(WallpaperError.ReadFailed)
        } ?: return ReadOutcome.Failure(WallpaperError.ReadFailed)

        if (!tempDir.exists() && !tempDir.mkdirs()) {
            runCatching { inputStream.close() }
            return ReadOutcome.Failure(WallpaperError.ReadFailed)
        }
        val tempFile = File(tempDir, "src-${UUID.randomUUID()}.bin")
        val copyResult = try {
            inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    BoundedInputReader.copyBounded(input, output, limits.maxInputBytes, cancellation)
                }
            }
        } catch (_: SecurityException) {
            runCatching { tempFile.delete() }
            return ReadOutcome.Failure(WallpaperError.AccessDenied)
        } catch (_: IOException) {
            runCatching { tempFile.delete() }
            return ReadOutcome.Failure(WallpaperError.ReadFailed)
        }

        return when (copyResult) {
            is BoundedInputReader.CopyResult.Completed ->
                ReadOutcome.Success(TempFileInputData(tempFile, copyResult.bytesRead))
            is BoundedInputReader.CopyResult.Failed -> {
                runCatching { tempFile.delete() }
                ReadOutcome.Failure(copyResult.error)
            }
        }
    }
}

/**
 * Android API 30+ bitmap codec implementing subsampled decode, EXIF orientation transform,
 * alpha-over-white compositing, FIT/CROP to exact 1072 x 1448 monochrome PNG, and a memory-safe
 * preview bitmap derived directly from the exact rendered output.
 */
class AndroidWallpaperImageCodec(context: Context) : WallpaperImageCodec {
    private val appContext = context.applicationContext
    private val tempDir = File(appContext.cacheDir, "inkhome-wallpaper-tmp")

    override fun inspectBounds(input: WallpaperInputData): ImageBounds? {
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            input.openStream().use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        } catch (_: IOException) {
            return null
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return ImageBounds(options.outWidth, options.outHeight)
    }

    override fun renderMonochrome(
        input: WallpaperInputData,
        plan: RenderPlan,
        cancellation: CancellationFlag
    ): RenderOutcome {
        if (cancellation.isCancelled()) return RenderOutcome.Failure(WallpaperError.Cancelled)

        val decodeOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = plan.sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        val decoded = try {
            input.openStream().use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        } catch (_: IOException) {
            return RenderOutcome.Failure(WallpaperError.ReadFailed)
        } ?: return RenderOutcome.Failure(WallpaperError.CorruptedImage)

        if (cancellation.isCancelled()) {
            decoded.recycle()
            return RenderOutcome.Failure(WallpaperError.Cancelled)
        }

        val targetBitmap = try {
            Bitmap.createBitmap(plan.targetWidth, plan.targetHeight, Bitmap.Config.ARGB_8888)
        } catch (oom: OutOfMemoryError) {
            decoded.recycle()
            throw oom
        }

        try {
            val canvas = Canvas(targetBitmap)
            canvas.drawColor(Color.WHITE)

            val matrix = buildTransformMatrix(
                decodedWidth = decoded.width,
                decodedHeight = decoded.height,
                orientation = plan.orientation,
                targetWidth = plan.targetWidth,
                targetHeight = plan.targetHeight,
                mode = plan.mode
            )

            val grayscalePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
            canvas.drawBitmap(decoded, matrix, grayscalePaint)
        } finally {
            decoded.recycle()
        }

        if (cancellation.isCancelled()) {
            targetBitmap.recycle()
            return RenderOutcome.Failure(WallpaperError.Cancelled)
        }

        if (!tempDir.exists() && !tempDir.mkdirs()) {
            targetBitmap.recycle()
            return RenderOutcome.Failure(WallpaperError.WriteFailed)
        }

        val draftFile = File(tempDir, "draft-${UUID.randomUUID()}.png")
        try {
            val encodedOk = FileOutputStream(draftFile).use { out ->
                targetBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!encodedOk || !draftFile.isFile || draftFile.length() <= 0L) {
                runCatching { draftFile.delete() }
                return RenderOutcome.Failure(WallpaperError.WriteFailed)
            }
            if (cancellation.isCancelled()) {
                runCatching { draftFile.delete() }
                return RenderOutcome.Failure(WallpaperError.Cancelled)
            }

            val sha256 = FileInputStream(draftFile).use { computeSha256Hex(it) }
            val previewWidth = (plan.targetWidth / PREVIEW_DOWNSCALE).coerceAtLeast(1)
            val previewHeight = (plan.targetHeight / PREVIEW_DOWNSCALE).coerceAtLeast(1)
            val previewBitmap = Bitmap.createScaledBitmap(targetBitmap, previewWidth, previewHeight, true)
            val payload = TempFileEncodedPayload(
                file = draftFile,
                byteCount = draftFile.length(),
                mimeType = "image/png",
                sha256 = sha256
            )
            return RenderOutcome.Success(
                RenderedWallpaperOutput(
                    outputWidth = plan.targetWidth,
                    outputHeight = plan.targetHeight,
                    preview = AndroidPreviewHandle(previewBitmap),
                    payload = payload
                )
            )
        } catch (_: IOException) {
            runCatching { draftFile.delete() }
            return RenderOutcome.Failure(WallpaperError.WriteFailed)
        } finally {
            targetBitmap.recycle()
        }
    }

    private fun buildTransformMatrix(
        decodedWidth: Int,
        decodedHeight: Int,
        orientation: ExifOrientation,
        targetWidth: Int,
        targetHeight: Int,
        mode: ScaleMode
    ): Matrix {
        val w = decodedWidth.toFloat()
        val h = decodedHeight.toFloat()
        val matrix = Matrix()
        when (orientation) {
            ExifOrientation.NORMAL -> Unit
            ExifOrientation.FLIP_HORIZONTAL -> {
                matrix.setScale(-1f, 1f)
                matrix.postTranslate(w, 0f)
            }
            ExifOrientation.ROTATE_180 -> {
                matrix.setRotate(180f)
                matrix.postTranslate(w, h)
            }
            ExifOrientation.FLIP_VERTICAL -> {
                matrix.setScale(1f, -1f)
                matrix.postTranslate(0f, h)
            }
            ExifOrientation.TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifOrientation.ROTATE_90 -> {
                matrix.setRotate(90f)
                matrix.postTranslate(h, 0f)
            }
            ExifOrientation.TRANSVERSE -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
                matrix.postTranslate(h, w)
            }
            ExifOrientation.ROTATE_270 -> {
                matrix.setRotate(270f)
                matrix.postTranslate(0f, w)
            }
        }

        val oriented = WallpaperGeometry.orientedDimensions(decodedWidth, decodedHeight, orientation)
        val placement = WallpaperGeometry.computePlacement(
            orientedWidth = oriented.width,
            orientedHeight = oriented.height,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            mode = mode
        )
        when (mode) {
            ScaleMode.FIT -> {
                val sx = placement.destRect.width.toFloat() / oriented.width.toFloat()
                val sy = placement.destRect.height.toFloat() / oriented.height.toFloat()
                matrix.postScale(sx, sy)
                matrix.postTranslate(placement.destRect.left.toFloat(), placement.destRect.top.toFloat())
            }
            ScaleMode.CROP -> {
                val src = placement.sourceCropRect
                val sx = targetWidth.toFloat() / src.width
                val sy = targetHeight.toFloat() / src.height
                matrix.postTranslate(-src.left, -src.top)
                matrix.postScale(sx, sy)
            }
        }
        return matrix
    }

    companion object {
        private const val PREVIEW_DOWNSCALE = 4
    }
}

/**
 * Exports prepared wallpaper copies via Android 11+ MediaStore Scoped Storage under
 * `Pictures/InkHome/Wallpaper` with zero manifest permissions and `IS_PENDING` atomic publishing.
 * On cancellation or any write/finalize error, the pending row is deleted cleanly.
 */
@android.annotation.SuppressLint("InlinedApi")
class MediaStoreWallpaperCopyStore(
    context: Context,
    override val relativeFolder: String = WallpaperStrings.DEFAULT_RELATIVE_FOLDER
) : WallpaperCopyStore {
    private val resolver = context.applicationContext.contentResolver

    override fun existingFileNames(): Set<String> {
        val names = HashSet<String>()
        val normalizedPath = if (relativeFolder.endsWith('/')) relativeFolder else "$relativeFolder/"
        val selection = "${MediaStore.Images.Media.RELATIVE_PATH} = ?"
        runCatching {
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media.DISPLAY_NAME),
                selection,
                arrayOf(normalizedPath),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) {
                        names.add(cursor.getString(0))
                    }
                }
            }
        }
        return names
    }

    override fun saveCopy(
        slot: WallpaperSlot,
        fileName: String,
        mode: ScaleMode,
        width: Int,
        height: Int,
        payload: WallpaperEncodedPayload,
        savedAtMillis: Long,
        cancellation: CancellationFlag
    ): SaveOutcome {
        if (cancellation.isCancelled()) return SaveOutcome.Failure(WallpaperError.Cancelled)

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, payload.mimeType)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                relativeFolder.ifBlank { "${Environment.DIRECTORY_PICTURES}/InkHome/Wallpaper" }
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val targetUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (_: SecurityException) {
            return SaveOutcome.Failure(WallpaperError.AccessDenied)
        } catch (_: RuntimeException) {
            return SaveOutcome.Failure(WallpaperError.WriteFailed)
        } ?: return SaveOutcome.Failure(WallpaperError.WriteFailed)

        try {
            val written = writeAllBytes(targetUri, payload, cancellation)
            if (cancellation.isCancelled()) {
                cleanupPending(targetUri)
                return SaveOutcome.Failure(WallpaperError.Cancelled)
            }
            if (written != payload.byteCount) {
                cleanupPending(targetUri)
                return SaveOutcome.Failure(WallpaperError.WriteFailed)
            }

            val digest = resolver.openInputStream(targetUri)?.use { computeSha256Hex(it) }
            if (digest != payload.sha256) {
                cleanupPending(targetUri)
                return SaveOutcome.Failure(WallpaperError.WriteFailed)
            }
            if (!cancellation.beginPublication()) {
                cleanupPending(targetUri)
                return SaveOutcome.Failure(WallpaperError.Cancelled)
            }
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            val updated = resolver.update(targetUri, publishValues, null, null)
            if (updated <= 0) {
                cleanupPending(targetUri)
                return SaveOutcome.Failure(WallpaperError.WriteFailed)
            }

            val actualDisplayName = queryDisplayName(targetUri) ?: fileName
            return SaveOutcome.Saved(
                SavedWallpaperRecord(
                    slot = slot,
                    fileName = actualDisplayName,
                    uri = targetUri.toString(),
                    relativeFolder = relativeFolder,
                    mode = mode,
                    width = width,
                    height = height,
                    byteSize = written,
                    sha256 = payload.sha256,
                    savedAtMillis = savedAtMillis
                )
            )
        } catch (_: SecurityException) {
            cleanupPending(targetUri)
            return SaveOutcome.Failure(WallpaperError.AccessDenied)
        } catch (_: IOException) {
            cleanupPending(targetUri)
            return SaveOutcome.Failure(WallpaperError.WriteFailed)
        } catch (_: RuntimeException) {
            cleanupPending(targetUri)
            return SaveOutcome.Failure(WallpaperError.WriteFailed)
        }
    }

    private fun writeAllBytes(
        uri: Uri,
        payload: WallpaperEncodedPayload,
        cancellation: CancellationFlag
    ): Long {
        val output = resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open output stream")
        var written = 0L
        output.use { out ->
            payload.openStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    if (cancellation.isCancelled()) return written
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) throw IOException("Empty read")
                if (read > 0) {
                        out.write(buffer, 0, read)
                        written += read.toLong()
                    }
                }
            }
            out.flush()
        }
        return written
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun cleanupPending(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }
}

class SharedPrefsWallpaperStateStore(context: Context) : WallpaperStateStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(slot: WallpaperSlot): SavedWallpaperRecord? {
        val prefix = slot.name + "_"
        val fileName = prefs.getString(prefix + "fileName", null)?.takeIf { it.isNotBlank() } ?: return null
        val uri = prefs.getString(prefix + "uri", null)?.takeIf { it.isNotBlank() } ?: return null
        val folder = prefs.getString(prefix + "folder", null)
            ?.takeIf { it.isNotBlank() }
            ?: WallpaperStrings.DEFAULT_RELATIVE_FOLDER
        val mode = prefs.getString(prefix + "mode", null)
            ?.let { raw -> ScaleMode.entries.firstOrNull { it.name == raw } }
            ?: ScaleMode.FIT
        val width = prefs.getInt(prefix + "width", 0)
        val height = prefs.getInt(prefix + "height", 0)
        val byteSize = prefs.getLong(prefix + "byteSize", 0L)
        val sha256 = prefs.getString(prefix + "sha256", null).orEmpty()
        val savedAt = prefs.getLong(prefix + "savedAt", 0L)
        if (width <= 0 || height <= 0 || byteSize <= 0L) return null
        return SavedWallpaperRecord(
            slot = slot,
            fileName = fileName,
            uri = uri,
            relativeFolder = folder,
            mode = mode,
            width = width,
            height = height,
            byteSize = byteSize,
            sha256 = sha256,
            savedAtMillis = savedAt
        )
    }

    override fun save(record: SavedWallpaperRecord) {
        val prefix = record.slot.name + "_"
        prefs.edit()
            .putString(prefix + "fileName", record.fileName)
            .putString(prefix + "uri", record.uri)
            .putString(prefix + "folder", record.relativeFolder)
            .putString(prefix + "mode", record.mode.name)
            .putInt(prefix + "width", record.width)
            .putInt(prefix + "height", record.height)
            .putLong(prefix + "byteSize", record.byteSize)
            .putString(prefix + "sha256", record.sha256)
            .putLong(prefix + "savedAt", record.savedAtMillis)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "inkhome_wallpaper_prefs"
    }
}

/**
 * Application-context factory creating a ready-to-use [WallpaperController] backed by Android 11+
 * Scoped Storage, bounded temp files, a single background worker thread, and main-thread dispatch.
 */
class WallpaperSession(
    context: Context,
    devicePort: DevicePort,
    coverSource: WallpaperCoverSource? = null,
    limits: WallpaperLimits? = null
) {
    private val appContext = context.applicationContext
    private val resolvedLimits: WallpaperLimits = limits ?: run {
        val dm = appContext.resources.displayMetrics
        val (targetW, targetH) = app.inkhome.integration.device.EinkDeviceProfileRegistry.wallpaperTargetSize(
            dm.widthPixels,
            dm.heightPixels
        )
        WallpaperLimits(targetWidth = targetW, targetHeight = targetH)
    }
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "inkhome-wallpaper-worker").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    val controller: WallpaperController = WallpaperController(
        pipeline = WallpaperPipeline(
            sourceReader = AndroidWallpaperSourceReader(appContext),
            codec = AndroidWallpaperImageCodec(appContext),
            limits = resolvedLimits
        ),
        copyStore = MediaStoreWallpaperCopyStore(appContext),
        stateStore = SharedPrefsWallpaperStateStore(appContext),
        devicePort = devicePort,
        executor = WallpaperExecutor { task -> worker.execute(task) },
        mainThread = MainThreadDispatcher { task ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                task.run()
            } else {
                mainHandler.post(task)
            }
        },
        catalogExecutor = WallpaperExecutor { job -> app.inkhome.data.catalog.LibraryIO.submit { job.run() } },
        coverSource = coverSource
    )

    init {
        controller.restorePreviews { record ->
            val uri = Uri.parse(record.uri)
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != MediaStore.AUTHORITY) {
                return@restorePreviews null
            }
            val thumbnail = if (android.os.Build.VERSION.SDK_INT >= 29) {
                appContext.contentResolver.loadThumbnail(uri, android.util.Size(268, 362), null)
            } else {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, BitmapFactory.Options().apply { inSampleSize = 4 })
                } ?: return@restorePreviews null
            }
            AndroidPreviewHandle(thumbnail)
        }
    }

    fun dispose() {
        controller.dispose()
        worker.shutdown()
    }
}
