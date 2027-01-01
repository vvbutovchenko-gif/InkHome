package app.inkhome.integration.update

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal zero-dependency read-only ContentProvider that exposes only verified APK files
 * inside `cacheDir/updates/` to the Android package installer.
 */
class ApkUpdateFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = APK_MIME

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = resolveSafeApk(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only provider")
        val file = resolveSafeApk(uri) ?: throw FileNotFoundException("Update APK not found")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun resolveSafeApk(uri: Uri): File? {
        val ctx = context ?: return null
        val seg = uri.lastPathSegment?.trim().orEmpty()
        if (seg.isEmpty() || seg.contains('/') || seg.contains('\\') || seg.contains("..") || !seg.endsWith(".apk")) {
            return null
        }
        val updatesDir = updatesDir(ctx).canonicalFile
        val target = File(updatesDir, seg).canonicalFile
        if (target.parentFile != updatesDir || !target.isFile) return null
        return target
    }

    companion object {
        const val APK_MIME = "application/vnd.android.package-archive"

        fun updatesDir(context: Context): File = File(context.applicationContext.cacheDir, "updates")

        fun uriFor(context: Context, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority("${context.applicationContext.packageName}.updateprovider")
                .appendPath(file.name)
                .build()
    }
}
