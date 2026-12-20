package app.inkhome.feature.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import app.inkhome.contracts.Access
import app.inkhome.contracts.BookOpener
import app.inkhome.contracts.BookRef
import app.inkhome.contracts.OpenResult
import app.inkhome.feature.home.HomePreferences
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

internal const val REASON_REVOKED = "Разрешение отозвано. Выберите книгу заново"
internal const val REASON_REVOKED_FOLDER = "Разрешение отозвано. Выберите папку заново"
internal const val REASON_STORAGE_OFFLINE = "Хранилище недоступно. Проверьте папку и карту памяти"
internal const val REASON_MISSING_FILE = "Файл не найден. Проверьте папку и карту памяти"
internal const val REASON_IO_UNAVAILABLE = "Файл недоступен. Проверьте папку и карту памяти"
internal const val REASON_UNREADABLE = "Не удалось прочитать файл"
internal const val REASON_NON_CONTENT_URI = "Выберите файл через системное меню"
internal const val REASON_CANCELLED = "Запуск отменён"
internal const val REASON_NO_READER = "Установите приложение для чтения"
internal const val REASON_INVALID_FILE = "Этот файл недоступен"

internal val DECLARED_QUERY_MIMES: Set<String> = setOf(
    "application/epub+zip",
    "application/x-fb2",
    "application/pdf",
    "text/plain"
)

internal fun readerMime(fileName: String, reported: String): String {
    val name = fileName.trim().lowercase(Locale.ROOT)
    return when {
        name.endsWith(".fb2.zip") -> "application/fb2+zip"
        name.endsWith(".epub") -> "application/epub+zip"
        name.endsWith(".fb2") -> "application/x-fb2"
        name.endsWith(".txt") -> "text/plain"
        name.endsWith(".pdf") -> "application/pdf"
        else -> reported.trim().ifBlank { "application/octet-stream" }
    }
}

internal fun candidateReaderMimes(fileName: String, reported: String): List<String> {
    val name = fileName.trim().lowercase(Locale.ROOT)
    val primary = readerMime(fileName, reported)
    val extras = when {
        name.endsWith(".fb2.zip") -> listOf("application/x-fictionbook+xml", "application/zip")
        name.endsWith(".fb2") -> listOf("application/x-fictionbook+xml", "application/x-fictionbook", "text/xml")
        name.endsWith(".pdf") -> listOf("application/x-pdf")
        name.endsWith(".djvu") || name.endsWith(".djv") ->
            listOf("image/vnd.djvu", "image/x-djvu", "application/djvu", "application/x-djvu")
        name.endsWith(".mobi") || name.endsWith(".azw3") || name.endsWith(".prc") ->
            listOf("application/x-mobipocket-ebook", "application/octet-stream")
        name.endsWith(".rtf") -> listOf("application/rtf", "text/rtf")
        name.endsWith(".doc") -> listOf("application/msword")
        name.endsWith(".docx") ->
            listOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        else -> emptyList()
    }
    return buildList {
        add(primary)
        for (alt in extras) {
            if (alt !in this) add(alt)
        }
        val rep = reported.trim()
        if (rep.isNotEmpty() && rep != "*/*" && rep !in this) add(rep)
    }
}

internal fun shouldRecordDirectOpen(result: OpenResult, chooserShown: Boolean): Boolean =
    result !is OpenResult.Failure && !chooserShown

internal enum class OpenDispatchKind {
    NONE,
    DIRECT,
    CHOOSER
}

internal sealed class ReadCheck {
    object Readable : ReadCheck()
    data class Failed(val reason: String) : ReadCheck()
}

internal sealed class StartOutcome {
    object Started : StartOutcome()
    object NoHandler : StartOutcome()
    data class Failed(val reason: String) : StartOutcome()
}

internal interface BookOpenGateway {
    fun isContentUriWithAuthority(uri: String): Boolean
    fun checkReadable(uri: String): ReadCheck
    fun canLaunchNow(): Boolean

    /**
     * Returns true/false when the manifest <queries> covers [mime] and fallback availability can be
     * verified without broad package visibility; returns null when visibility is not declared.
     */
    fun hasDeclaredFallbackHandler(uri: String, mime: String): Boolean?

    fun startDirect(uri: String, mime: String, readerPackage: String): StartOutcome
    fun startChooser(uri: String, mime: String): StartOutcome
}

internal class BookOpenDispatcher(
    private val readerPackage: String,
    private val gateway: BookOpenGateway
) : BookOpener {
    var chooserShown: Boolean = false
        private set

    var lastDispatchKind: OpenDispatchKind = OpenDispatchKind.NONE
        private set

    override fun open(book: BookRef): OpenResult {
        chooserShown = false
        lastDispatchKind = OpenDispatchKind.NONE

        when (book.access) {
            Access.PERMISSION_REQUIRED -> return OpenResult.Failure(REASON_REVOKED_FOLDER)
            Access.STORAGE_OFFLINE -> return OpenResult.Failure(REASON_STORAGE_OFFLINE)
            Access.MISSING -> return OpenResult.Failure(REASON_MISSING_FILE)
            Access.READABLE -> Unit
        }

        val uri = book.uri.trim()
        if (!gateway.isContentUriWithAuthority(uri)) {
            return OpenResult.Failure(REASON_NON_CONTENT_URI)
        }

        when (val check = gateway.checkReadable(uri)) {
            ReadCheck.Readable -> Unit
            is ReadCheck.Failed -> return OpenResult.Failure(check.reason)
        }

        val mime = readerMime(book.fileName, book.mime)
        if (!gateway.canLaunchNow()) return OpenResult.Failure(REASON_CANCELLED)

        val targetReader = readerPackage.trim()
        if (targetReader.isNotEmpty()) {
            for (candidateMime in candidateReaderMimes(book.fileName, book.mime)) {
                when (val direct = gateway.startDirect(uri, candidateMime, targetReader)) {
                    StartOutcome.Started -> {
                        lastDispatchKind = OpenDispatchKind.DIRECT
                        return OpenResult.Sent
                    }
                    is StartOutcome.Failed -> return OpenResult.Failure(direct.reason)
                    StartOutcome.NoHandler -> Unit
                }
            }
        }

        if (!gateway.canLaunchNow()) return OpenResult.Failure(REASON_CANCELLED)
        if (gateway.hasDeclaredFallbackHandler(uri, mime) == false) {
            return OpenResult.Failure(REASON_NO_READER)
        }

        return when (val fallback = gateway.startChooser(uri, mime)) {
            StartOutcome.Started -> {
                chooserShown = true
                lastDispatchKind = OpenDispatchKind.CHOOSER
                OpenResult.Sent
            }
            StartOutcome.NoHandler -> OpenResult.Failure(REASON_NO_READER)
            is StartOutcome.Failed -> OpenResult.Failure(fallback.reason)
        }
    }
}

private class AndroidBookOpenGateway(
    private val activity: Activity,
    private val launchAllowed: () -> Boolean
) : BookOpenGateway {
    override fun isContentUriWithAuthority(uri: String): Boolean {
        if (uri.isBlank()) return false
        val parsed = Uri.parse(uri)
        return parsed.scheme.equals("content", ignoreCase = true) && !parsed.authority.isNullOrBlank()
    }

    override fun checkReadable(uri: String): ReadCheck = try {
        val descriptor = activity.contentResolver.openFileDescriptor(Uri.parse(uri), "r")
            ?: return ReadCheck.Failed(REASON_UNREADABLE)
        descriptor.close()
        ReadCheck.Readable
    } catch (_: SecurityException) {
        ReadCheck.Failed(REASON_REVOKED)
    } catch (_: FileNotFoundException) {
        ReadCheck.Failed(REASON_MISSING_FILE)
    } catch (_: IOException) {
        ReadCheck.Failed(REASON_IO_UNAVAILABLE)
    } catch (_: IllegalArgumentException) {
        ReadCheck.Failed(REASON_INVALID_FILE)
    }

    override fun canLaunchNow(): Boolean =
        !activity.isFinishing && !activity.isDestroyed && launchAllowed()

    override fun hasDeclaredFallbackHandler(uri: String, mime: String): Boolean? {
        if (mime !in DECLARED_QUERY_MIMES) return null
        val view = buildViewIntent(uri, mime)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.packageManager.queryIntentActivities(view, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            activity.packageManager.queryIntentActivities(view, 0)
        }
        return matches.isNotEmpty()
    }

    override fun startDirect(uri: String, mime: String, readerPackage: String): StartOutcome =
        dispatch(buildViewIntent(uri, mime).setPackage(readerPackage))

    override fun startChooser(uri: String, mime: String): StartOutcome =
        dispatch(Intent.createChooser(buildViewIntent(uri, mime), "Открыть книгу с помощью"))

    private fun buildViewIntent(uri: String, mime: String): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(uri), mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun dispatch(intent: Intent): StartOutcome = try {
        activity.startActivity(intent)
        StartOutcome.Started
    } catch (_: ActivityNotFoundException) {
        StartOutcome.NoHandler
    } catch (_: SecurityException) {
        StartOutcome.Failed(REASON_REVOKED)
    } catch (_: IllegalArgumentException) {
        StartOutcome.Failed(REASON_INVALID_FILE)
    }
}

class AndroidBookOpener(
    private val activity: Activity,
    private val reader: String = HomePreferences(activity).read().reader,
    private val launchAllowed: () -> Boolean = { true }
) : BookOpener {
    private val dispatcher = BookOpenDispatcher(
        readerPackage = reader,
        gateway = AndroidBookOpenGateway(activity, launchAllowed)
    )

    val chooserShown: Boolean
        get() = dispatcher.chooserShown

    // Call on an IO thread. A successful dispatch is not confirmation from the reader.
    override fun open(book: BookRef): OpenResult = dispatcher.open(book)
}
