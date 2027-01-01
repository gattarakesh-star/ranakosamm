package com.tanakosam.downloader.data.update

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Arrays

/**
 * Applies a standard BSDIFF40 binary patch (the format produced by bsdiff / Python bsdiff4)
 * to the installed base APK. Used for small app updates: the user downloads only the patch,
 * then this rebuilds the exact new APK locally and the update manager verifies its SHA-256
 * and signing certificate before opening Android's installer.
 */
object ApkPatch {
    private const val MAGIC = "BSDIFF40"
    private const val HEADER_SIZE = 32
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_NEW_SIZE = 512L * 1024 * 1024

    fun apply(oldFile: File, patchFile: File, outFile: File) {
        if (!oldFile.isFile) throw IOException("Installed app file not found")
        if (!patchFile.isFile) throw IOException("Update patch not found")
        val patchSize = patchFile.length()
        if (patchSize < HEADER_SIZE + 16L) throw IOException("Update patch is invalid")
        try {
            applyInternal(oldFile, patchFile, patchSize, outFile)
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
    }

    private fun applyInternal(oldFile: File, patchFile: File, patchSize: Long, outFile: File) {
        val header = ByteArray(HEADER_SIZE)
        FileInputStream(patchFile).use { input ->
            readFully(input, header, 0, HEADER_SIZE)
        }
        if (String(header, 0, MAGIC.length, Charsets.US_ASCII) != MAGIC) {
            throw IOException("Unsupported update patch format")
        }
        val ctrlLen = readOffset(header, 8)
        val diffLen = readOffset(header, 16)
        val newSize = readOffset(header, 24)
        if (ctrlLen < 0 || diffLen < 0 || newSize <= 0 || newSize > MAX_NEW_SIZE) {
            throw IOException("Update patch header is invalid")
        }
        val diffStart = HEADER_SIZE.toLong() + ctrlLen
        val extraStart = diffStart + diffLen
        if (diffStart < HEADER_SIZE || extraStart < diffStart || extraStart > patchSize) {
            throw IOException("Update patch is truncated")
        }
        val extraLen = patchSize - extraStart
        val ctrl = openBzip2(patchFile, HEADER_SIZE.toLong(), ctrlLen)
        val diff = openBzip2(patchFile, diffStart, diffLen)
        val extra = openBzip2(patchFile, extraStart, extraLen)
        RandomAccessFile(oldFile, "r").use { oldRaf ->
            val oldSize = oldRaf.length()
            val out = BufferedOutputStream(FileOutputStream(outFile), BUFFER_SIZE)
            val ctrlRecord = ByteArray(24)
            val oldBuf = ByteArray(BUFFER_SIZE)
            val diffBuf = ByteArray(BUFFER_SIZE)
            val extraBuf = ByteArray(BUFFER_SIZE)
            try {
                var oldPos = 0L
                var newPos = 0L
                while (newPos < newSize) {
                    readFully(ctrl, ctrlRecord, 0, ctrlRecord.size)
                    val addLen = readOffset(ctrlRecord, 0)
                    val copyLen = readOffset(ctrlRecord, 8)
                    val seekLen = readOffset(ctrlRecord, 16)
                    if (addLen < 0 || copyLen < 0) throw IOException("Update patch is corrupt")
                    if (addLen > newSize - newPos || copyLen > newSize - newPos - addLen) {
                        throw IOException("Update patch is corrupt")
                    }
                    var remaining = addLen
                    while (remaining > 0L) {
                        val chunk = minOf(remaining, BUFFER_SIZE.toLong()).toInt()
                        readFully(diff, diffBuf, 0, chunk)
                        readOldRange(oldRaf, oldSize, oldPos, oldBuf, chunk)
                        for (i in 0 until chunk) {
                            val sum = ((oldBuf[i].toInt() and 0xFF) + (diffBuf[i].toInt() and 0xFF)) and 0xFF
                            oldBuf[i] = sum.toByte()
                        }
                        out.write(oldBuf, 0, chunk)
                        oldPos += chunk
                        newPos += chunk
                        remaining -= chunk
                    }
                    remaining = copyLen
                    while (remaining > 0L) {
                        val chunk = minOf(remaining, BUFFER_SIZE.toLong()).toInt()
                        readFully(extra, extraBuf, 0, chunk)
                        out.write(extraBuf, 0, chunk)
                        newPos += chunk
                        remaining -= chunk
                    }
                    oldPos = Math.addExact(oldPos, seekLen)
                }
                out.flush()
            } finally {
                runCatching { out.close() }
                runCatching { ctrl.close() }
                runCatching { diff.close() }
                runCatching { extra.close() }
            }
        }
    }

    private fun readOldRange(
        oldRaf: RandomAccessFile,
        oldSize: Long,
        oldPos: Long,
        dst: ByteArray,
        len: Int
    ) {
        Arrays.fill(dst, 0, len, 0.toByte())
        if (oldPos >= oldSize) return
        val zeroPrefix = if (oldPos < 0L) minOf(-oldPos, len.toLong()).toInt() else 0
        if (zeroPrefix >= len) return
        val readOldPos = oldPos + zeroPrefix
        if (readOldPos >= oldSize) return
        val available = len - zeroPrefix
        val toRead = minOf(available.toLong(), oldSize - readOldPos).toInt()
        if (toRead <= 0) return
        oldRaf.seek(readOldPos)
        oldRaf.readFully(dst, zeroPrefix, toRead)
    }

    private fun openBzip2(file: File, offset: Long, length: Long): InputStream {
        val raw = FileInputStream(file)
        runCatching { raw.channel.position(offset) }.onFailure {
            runCatching { raw.close() }
            throw it
        }
        val limited = LimitedInputStream(raw, length)
        val buffered = BufferedInputStream(limited, 16 * 1024)
        return try {
            BZip2CompressorInputStream(buffered, false)
        } catch (t: Throwable) {
            runCatching { buffered.close() }
            throw t
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var read = 0
        while (read < len) {
            val n = input.read(buf, off + read, len - read)
            if (n < 0) throw EOFException("Update patch ended unexpectedly")
            if (n == 0) continue
            read += n
        }
    }

    private fun readOffset(buf: ByteArray, off: Int): Long {
        var value = buf[off + 7].toLong() and 0x7FL
        for (i in 6 downTo 0) {
            value = (value shl 8) or (buf[off + i].toLong() and 0xFFL)
        }
        return if ((buf[off + 7].toInt() and 0x80) != 0) -value else value
    }

    private class LimitedInputStream(
        private val input: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = input.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = input.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun close() = input.close()
    }
}
