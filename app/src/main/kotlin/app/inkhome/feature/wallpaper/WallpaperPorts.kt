package app.inkhome.feature.wallpaper

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

class CancellationFlag {
    private enum class Phase { ACTIVE, CANCELLED, PUBLISHING }
    private val phase = AtomicReference(Phase.ACTIVE)

    fun cancel(): Boolean = phase.compareAndSet(Phase.ACTIVE, Phase.CANCELLED)
    fun isCancelled(): Boolean = phase.get() == Phase.CANCELLED
    internal fun beginPublication(): Boolean = phase.compareAndSet(Phase.ACTIVE, Phase.PUBLISHING)
}

interface WallpaperInputData : Closeable {
    val byteCount: Long
    fun openStream(): InputStream
}

class ByteArrayInputData(
    private val bytes: ByteArray
) : WallpaperInputData {
    override val byteCount: Long = bytes.size.toLong()
    override fun openStream(): InputStream = bytes.inputStream()
    override fun close() = Unit
}

sealed interface ReadOutcome {
    data class Success(val data: WallpaperInputData) : ReadOutcome
    data class Failure(val error: WallpaperError) : ReadOutcome
}

fun interface WallpaperSourceReader {
    fun readBounded(
        source: WallpaperSource,
        limits: WallpaperLimits,
        cancellation: CancellationFlag
    ): ReadOutcome
}

/**
 * Streams bytes from [input] into [sink] while strictly enforcing [maxBytes] regardless of
 * whether the source declared its size, returned unknown length (-1 / null), or lied about it.
 */
object BoundedInputReader {
    private const val BUFFER_SIZE = 16 * 1024

    sealed interface CopyResult {
        data class Completed(val bytesRead: Long) : CopyResult
        data class Failed(val error: WallpaperError) : CopyResult
    }

    fun copyBounded(
        input: InputStream,
        sink: OutputStream,
        maxBytes: Long,
        cancellation: CancellationFlag
    ): CopyResult {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            if (cancellation.isCancelled()) {
                return CopyResult.Failed(WallpaperError.Cancelled)
            }
            val read = try {
                input.read(buffer)
            } catch (_: SecurityException) {
                return CopyResult.Failed(WallpaperError.AccessDenied)
            } catch (_: IOException) {
                return CopyResult.Failed(WallpaperError.ReadFailed)
            }
            if (read == -1) break
            if (read == 0) return CopyResult.Failed(WallpaperError.ReadFailed)
            total += read.toLong()
            if (total > maxBytes) {
                return CopyResult.Failed(WallpaperError.InputTooLarge(maxBytes, total))
            }
            try {
                sink.write(buffer, 0, read)
            } catch (_: IOException) {
                return CopyResult.Failed(WallpaperError.ReadFailed)
            }
        }
        if (cancellation.isCancelled()) {
            return CopyResult.Failed(WallpaperError.Cancelled)
        }
        if (total == 0L) {
            return CopyResult.Failed(WallpaperError.EmptyInput)
        }
        return CopyResult.Completed(total)
    }
}

interface WallpaperPreviewHandle {
    val width: Int
    val height: Int
    fun release()
}

interface WallpaperEncodedPayload {
    val byteCount: Long
    val mimeType: String
    val sha256: String
    fun openStream(): InputStream
    fun release()
}

class ByteArrayEncodedPayload(
    private val bytes: ByteArray,
    override val mimeType: String = "image/png",
    override val sha256: String = computeSha256Hex(bytes)
) : WallpaperEncodedPayload {
    override val byteCount: Long = bytes.size.toLong()
    override fun openStream(): InputStream = bytes.inputStream()
    override fun release() = Unit
}

data class RenderedWallpaperOutput(
    val outputWidth: Int,
    val outputHeight: Int,
    val preview: WallpaperPreviewHandle,
    val payload: WallpaperEncodedPayload
) {
    fun releaseResources() {
        preview.release()
        payload.release()
    }
}

sealed interface RenderOutcome {
    data class Success(val output: RenderedWallpaperOutput) : RenderOutcome
    data class Failure(val error: WallpaperError) : RenderOutcome
}

interface WallpaperImageCodec {
    fun inspectBounds(input: WallpaperInputData): ImageBounds?

    fun detectOrientationFallback(input: WallpaperInputData): ExifOrientation = ExifOrientation.NORMAL

    fun renderMonochrome(
        input: WallpaperInputData,
        plan: RenderPlan,
        cancellation: CancellationFlag
    ): RenderOutcome
}

sealed interface SaveOutcome {
    data class Saved(val record: SavedWallpaperRecord) : SaveOutcome
    data class Failure(val error: WallpaperError) : SaveOutcome
}

interface WallpaperCopyStore {
    val relativeFolder: String

    fun existingFileNames(): Set<String> = emptySet()

    fun saveCopy(
        slot: WallpaperSlot,
        fileName: String,
        mode: ScaleMode,
        width: Int,
        height: Int,
        payload: WallpaperEncodedPayload,
        savedAtMillis: Long,
        cancellation: CancellationFlag
    ): SaveOutcome
}

interface WallpaperStateStore {
    fun load(slot: WallpaperSlot): SavedWallpaperRecord?
    fun save(record: SavedWallpaperRecord)
}

fun interface WallpaperExecutor {
    fun execute(task: Runnable)
}

fun interface MainThreadDispatcher {
    fun post(task: Runnable)
}

internal fun computeSha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        sb.append(((b.toInt() ushr 4) and 0xF).toString(16))
        sb.append((b.toInt() and 0xF).toString(16))
    }
    return sb.toString()
}

internal fun computeSha256Hex(stream: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(16 * 1024)
    while (true) {
        val read = stream.read(buf)
        if (read == -1) break
        if (read > 0) md.update(buf, 0, read)
    }
    val digest = md.digest()
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        sb.append(((b.toInt() ushr 4) and 0xF).toString(16))
        sb.append((b.toInt() and 0xF).toString(16))
    }
    return sb.toString()
}
