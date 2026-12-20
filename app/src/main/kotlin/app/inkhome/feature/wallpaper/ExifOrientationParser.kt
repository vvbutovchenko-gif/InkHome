package app.inkhome.feature.wallpaper

import java.io.InputStream

/**
 * Pure-Kotlin EXIF orientation parser supporting JPEG APP1, PNG eXIf, and WebP EXIF chunks.
 * Works identically on JVM tests and Android without requiring external libraries.
 * Always returns [ExifOrientation.NORMAL] for missing, truncated, or invalid EXIF metadata.
 */
object ExifOrientationParser {

    private const val MAX_HEADER_SCAN_BYTES = 512 * 1024
    private const val TAG_ORIENTATION = 0x0112

    fun parse(stream: InputStream): ExifOrientation {
        val header = readUpTo(stream, MAX_HEADER_SCAN_BYTES)
        return parse(header)
    }

    fun parse(bytes: ByteArray): ExifOrientation {
        if (bytes.size < 12) return ExifOrientation.NORMAL
        return when {
            isJpeg(bytes) -> parseJpeg(bytes)
            isPng(bytes) -> parsePng(bytes)
            isWebp(bytes) -> parseWebp(bytes)
            else -> ExifOrientation.NORMAL
        }
    }

    private fun isJpeg(b: ByteArray): Boolean =
        (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xFF) == 0xD8

    private fun isPng(b: ByteArray): Boolean =
        b.size >= 8 &&
            (b[0].toInt() and 0xFF) == 0x89 &&
            b[1].toInt() == 0x50 &&
            b[2].toInt() == 0x4E &&
            b[3].toInt() == 0x47 &&
            b[4].toInt() == 0x0D &&
            b[5].toInt() == 0x0A &&
            b[6].toInt() == 0x1A &&
            b[7].toInt() == 0x0A

    private fun isWebp(b: ByteArray): Boolean =
        b.size >= 12 &&
            b[0].toInt() == 'R'.code &&
            b[1].toInt() == 'I'.code &&
            b[2].toInt() == 'F'.code &&
            b[3].toInt() == 'F'.code &&
            b[8].toInt() == 'W'.code &&
            b[9].toInt() == 'E'.code &&
            b[10].toInt() == 'B'.code &&
            b[11].toInt() == 'P'.code

    private fun parseJpeg(b: ByteArray): ExifOrientation {
        var pos = 2
        while (pos + 1 < b.size) {
            if ((b[pos].toInt() and 0xFF) != 0xFF) return ExifOrientation.NORMAL
            while (pos < b.size && (b[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= b.size) return ExifOrientation.NORMAL
            val marker = b[pos].toInt() and 0xFF
            pos++

            if (marker == 0xD9 || marker == 0xDA) {
                // EOI or Start Of Scan
                return ExifOrientation.NORMAL
            }
            if (marker == 0x01 || marker in 0xD0..0xD8) {
                continue
            }
            if (pos + 2 > b.size) return ExifOrientation.NORMAL
            val segLen = readU16BE(b, pos)
            if (segLen < 2) return ExifOrientation.NORMAL
            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            if (payloadStart + payloadLen > b.size) return ExifOrientation.NORMAL

            if (marker == 0xE1 && payloadLen >= 14 && hasExifPrefix(b, payloadStart)) {
                val found = parseTiff(b, payloadStart + 6, payloadLen - 6)
                if (found != null) return found
            }
            pos = payloadStart + payloadLen
        }
        return ExifOrientation.NORMAL
    }

    private fun parsePng(b: ByteArray): ExifOrientation {
        var pos = 8
        while (pos + 12 <= b.size) {
            val chunkLen = readU32BE(b, pos)
            if (chunkLen < 0L || chunkLen > Int.MAX_VALUE) return ExifOrientation.NORMAL
            val dataStart = pos + 8
            val nextPos = dataStart.toLong() + chunkLen + 4L
            if (nextPos > b.size.toLong()) return ExifOrientation.NORMAL

            val isExif = b[pos + 4].toInt() == 'e'.code &&
                b[pos + 5].toInt() == 'X'.code &&
                b[pos + 6].toInt() == 'I'.code &&
                b[pos + 7].toInt() == 'f'.code
            if (isExif) {
                val found = parseTiff(b, dataStart, chunkLen.toInt())
                if (found != null) return found
            }
            val isEnd = b[pos + 4].toInt() == 'I'.code &&
                b[pos + 5].toInt() == 'E'.code &&
                b[pos + 6].toInt() == 'N'.code &&
                b[pos + 7].toInt() == 'D'.code
            if (isEnd) return ExifOrientation.NORMAL
            pos = nextPos.toInt()
        }
        return ExifOrientation.NORMAL
    }

    private fun parseWebp(b: ByteArray): ExifOrientation {
        var pos = 12
        while (pos + 8 <= b.size) {
            val chunkLen = readU32LE(b, pos + 4)
            if (chunkLen < 0L || chunkLen > Int.MAX_VALUE) return ExifOrientation.NORMAL
            val dataStart = pos + 8
            val paddedLen = chunkLen + (chunkLen and 1L)
            val nextPos = dataStart.toLong() + paddedLen
            if (nextPos > b.size.toLong()) return ExifOrientation.NORMAL

            val isExif = b[pos].toInt() == 'E'.code &&
                b[pos + 1].toInt() == 'X'.code &&
                b[pos + 2].toInt() == 'I'.code &&
                b[pos + 3].toInt() == 'F'.code
            if (isExif) {
                val tiffStart = if (chunkLen >= 6L && hasExifPrefix(b, dataStart)) dataStart + 6 else dataStart
                val tiffLen = chunkLen.toInt() - (tiffStart - dataStart)
                val found = parseTiff(b, tiffStart, tiffLen)
                if (found != null) return found
            }
            pos = nextPos.toInt()
        }
        return ExifOrientation.NORMAL
    }

    private fun hasExifPrefix(b: ByteArray, offset: Int): Boolean =
        b[offset].toInt() == 'E'.code &&
            b[offset + 1].toInt() == 'x'.code &&
            b[offset + 2].toInt() == 'i'.code &&
            b[offset + 3].toInt() == 'f'.code &&
            b[offset + 4].toInt() == 0 &&
            b[offset + 5].toInt() == 0

    private fun parseTiff(b: ByteArray, tiffStart: Int, tiffLen: Int): ExifOrientation? {
        if (tiffLen < 8 || tiffStart < 0 || tiffStart + tiffLen > b.size) return null
        val littleEndian = when {
            b[tiffStart].toInt() == 'I'.code && b[tiffStart + 1].toInt() == 'I'.code -> true
            b[tiffStart].toInt() == 'M'.code && b[tiffStart + 1].toInt() == 'M'.code -> false
            else -> return null
        }
        val magic = readU16(b, tiffStart + 2, littleEndian)
        if (magic != 42) return null

        val ifdOffset = readU32(b, tiffStart + 4, littleEndian)
        if (ifdOffset < 8L || ifdOffset + 2L > tiffLen.toLong()) return null

        val ifdStart = tiffStart + ifdOffset.toInt()
        val entryCount = readU16(b, ifdStart, littleEndian)
        val entriesStart = ifdStart + 2

        for (i in 0 until entryCount) {
            val entryOffset = entriesStart + i * 12
            if (entryOffset + 12 > tiffStart + tiffLen) break
            val tag = readU16(b, entryOffset, littleEndian)
            if (tag == TAG_ORIENTATION) {
                val type = readU16(b, entryOffset + 2, littleEndian)
                val count = readU32(b, entryOffset + 4, littleEndian)
                if (type == 3 && count >= 1L) {
                    val value = readU16(b, entryOffset + 8, littleEndian)
                    return ExifOrientation.fromExifCode(value)
                }
            }
        }
        return null
    }

    private fun readU16BE(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)

    private fun readU16LE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU16(b: ByteArray, offset: Int, littleEndian: Boolean): Int =
        if (littleEndian) readU16LE(b, offset) else readU16BE(b, offset)

    private fun readU32BE(b: ByteArray, offset: Int): Long =
        ((b[offset].toInt() and 0xFF).toLong() shl 24) or
            ((b[offset + 1].toInt() and 0xFF).toLong() shl 16) or
            ((b[offset + 2].toInt() and 0xFF).toLong() shl 8) or
            (b[offset + 3].toInt() and 0xFF).toLong()

    private fun readU32LE(b: ByteArray, offset: Int): Long =
        (b[offset].toInt() and 0xFF).toLong() or
            ((b[offset + 1].toInt() and 0xFF).toLong() shl 8) or
            ((b[offset + 2].toInt() and 0xFF).toLong() shl 16) or
            ((b[offset + 3].toInt() and 0xFF).toLong() shl 24)

    private fun readU32(b: ByteArray, offset: Int, littleEndian: Boolean): Long =
        if (littleEndian) readU32LE(b, offset) else readU32BE(b, offset)

    private fun readUpTo(stream: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = stream.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }
}
