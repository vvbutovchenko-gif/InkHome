package app.inkhome.feature.wallpaper

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Generates clear, distinguishable, collision-safe filenames for exported wallpaper copies.
 * Never returns the raw original filename so originals and third-party files are never overwritten.
 */
object WallpaperFileNaming {

    private val timestampFormat: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    private const val MAX_STEM_LENGTH = 20

    fun createDistinctFileName(
        slot: WallpaperSlot,
        mode: ScaleMode,
        sourceDisplayName: String,
        timestampMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        existingNames: Set<String> = emptySet(),
        extension: String = "png"
    ): String {
        val stamp = timestampFormat.format(Instant.ofEpochMilli(timestampMillis).atZone(zoneId))
        val stem = sanitizeStem(sourceDisplayName)
        val safeExt = extension.lowercase(Locale.US).filter { it in 'a'..'z' || it in '0'..'9' }.ifBlank { "png" }
        val base = buildString {
            append(slot.filePrefix)
            append('-')
            append(mode.fileToken)
            if (stem.isNotEmpty()) {
                append('-')
                append(stem)
            }
            append('-')
            append(stamp)
        }

        val normalizedExisting = existingNames.mapTo(HashSet()) { it.lowercase(Locale.US) }
        val candidate = "$base.$safeExt"
        if (candidate.lowercase(Locale.US) !in normalizedExisting) {
            return candidate
        }
        var suffix = 2
        while (true) {
            val numbered = "$base-$suffix.$safeExt"
            if (numbered.lowercase(Locale.US) !in normalizedExisting) {
                return numbered
            }
            suffix++
        }
    }

    internal fun sanitizeStem(rawName: String): String {
        val lastSegment = rawName.substringAfterLast('/').substringAfterLast('\\')
        val withoutExt = lastSegment.substringBeforeLast('.', lastSegment)
        val out = StringBuilder()
        var lastWasDash = false
        for (ch in withoutExt) {
            val lower = ch.lowercaseChar()
            val valid = lower in 'a'..'z' || lower in '0'..'9'
            if (valid) {
                out.append(lower)
                lastWasDash = false
            } else if (!lastWasDash && out.isNotEmpty()) {
                out.append('-')
                lastWasDash = true
            }
            if (out.length >= MAX_STEM_LENGTH) break
        }
        return out.toString().trim('-')
    }
}
