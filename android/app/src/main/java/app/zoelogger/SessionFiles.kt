package app.zoelogger

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

object SessionFiles {
    private val NAME = Regex("""zoe_(\d{8}_\d{6})\.ndjson""")

    /** Session start from the file name (zoe_yyyyMMdd_HHmmss.ndjson), else the file's last change. */
    fun startOf(f: File): Long = NAME.matchEntire(f.name)?.groupValues?.get(1)
        ?.let { runCatching { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(it)?.time }.getOrNull() }
        ?: f.lastModified()

    /** Sessions that started more than [days] days before [now]; never the one being written. */
    fun olderThan(files: Collection<File>, days: Int, now: Long, active: File?): List<File> =
        files.filter { it != active && startOf(it) < now - days * 86_400_000L }

    /** Last line of a file, however long. The end record can exceed 100 KB after a full sweep (error counts). */
    fun lastLine(f: File): String = java.io.RandomAccessFile(f, "r").use { raf ->
        var size = 8192L
        while (true) {
            val n = minOf(raf.length(), size)
            raf.seek(raf.length() - n)
            val buf = ByteArray(n.toInt()); raf.readFully(buf)
            val text = String(buf, Charsets.UTF_8).trimEnd()
            val nl = text.lastIndexOf('\n')
            if (nl >= 0 || n == raf.length()) return text.substring(nl + 1)
            size *= 4
        }
        @Suppress("UNREACHABLE_CODE") ""
    }

    /** Deletes the given files except the active one; returns how many were deleted. */
    fun delete(files: Collection<File>, active: File?): Int = files.count { it != active && it.delete() }
}
