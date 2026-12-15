package org.nitri.opentopo.util

import java.io.InputStream
import java.io.OutputStream

/** No size claim can bypass the streaming cap. Counts never narrow to Int. */
internal fun copyLocalArchive(
    input: InputStream, output: OutputStream, limit: Long,
    checkActive: () -> Unit = {}, progress: (Long) -> Unit = {}
): Long {
    require(limit >= 0)
    val buffer = ByteArray(64 * 1024)
    var bytes = 0L
    while (true) {
        checkActive()
        val remaining = limit - bytes
        val length = if (remaining >= buffer.size) buffer.size else (remaining + 1).toInt()
        val count = input.read(buffer, 0, length)
        if (count < 0) break
        importRequire(count.toLong() <= remaining, LocalRejection.ARCHIVE_SIZE, limit) { "Archive byte limit exceeded" }
        output.write(buffer, 0, count)
        bytes += count
        progress(bytes)
    }
    checkActive()
    return bytes
}

/** Separate Long accounting from the per-entry Int buffer limit. */
internal class InflatedBudget(private val limit: Long) {
    var used: Long = 0
        private set
    init { require(limit >= 0) }
    fun remaining(entryLimit: Int): Int = minOf(entryLimit.toLong(), limit - used).toInt()
    fun add(bytes: Int) {
        importRequire(bytes >= 0 && bytes.toLong() <= limit - used, LocalRejection.INFLATED_SIZE, limit) { "Total inflated byte limit exceeded" }
        used += bytes
    }
}
