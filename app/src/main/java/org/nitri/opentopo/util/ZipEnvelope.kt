package org.nitri.opentopo.util

import java.io.File
import java.io.RandomAccessFile

/** Bounds work before ZipFile builds its index. Limits are injectable, never inferred from ZIP fields. */
internal object ZipEnvelope {
    data class Limits(
        val archiveBytes: Long = LocalPackageLimits.ARCHIVE_BYTES,
        val entries: Int = LocalPackageLimits.ENTRIES,
        val directoryBytes: Long = 32L * 1024 * 1024
    ) {
        init { require(archiveBytes >= 22 && entries > 0 && directoryBytes >= 0) }
    }

    /**
     * Fixed 32 KiB cache for the alternating central/local header walks. A logical cursor
     * avoids a native seek/read for every integer byte. Buffers are fixed-size and
     * are never allocated using sizes supplied by the archive.
     */
    private class EnvelopeReader(private val file: RandomAccessFile) {
        private class Page {
            val bytes = ByteArray(8192)
            var start = -1L
            var used = 0L
            var size = 0
        }
        private val pages = Array(4) { Page() }
        private val fileLength = file.length()
        private var position = 0L
        private var clock = 0L
        val filePointer get() = position
        fun length() = fileLength
        fun seek(offset: Long) { require(offset >= 0); position = offset }
        private fun page(): Page {
            if (position >= fileLength) throw java.io.EOFException("Truncated ZIP envelope")
            val start = position / 8192 * 8192
            val page = pages.firstOrNull { it.start == start } ?: pages.minBy { it.used }.also {
                it.start = start
                it.size = minOf(8192L, fileLength - start).toInt()
                file.seek(start)
                file.readFully(it.bytes, 0, it.size)
            }
            page.used = ++clock
            return page
        }
        fun readUnsignedByte(): Int {
            val page = page()
            return page.bytes[(position++ - page.start).toInt()].toInt() and 255
        }
        fun readFully(bytes: ByteArray) {
            var written = 0
            while (written < bytes.size) {
                val page = page()
                val offset = (position - page.start).toInt()
                val count = minOf(bytes.size - written, page.size - offset)
                page.bytes.copyInto(bytes, written, offset, offset + count)
                position += count
                written += count
            }
        }
    }

    /** In-place heapsort keeps memory bounded and supports cancellation during sorting. */
    private fun validateDisjointRanges(starts: LongArray, ends: LongArray, checkActive: () -> Unit) {
        fun swap(a: Int, b: Int) {
            val start = starts[a]; starts[a] = starts[b]; starts[b] = start
            val end = ends[a]; ends[a] = ends[b]; ends[b] = end
        }
        fun sift(from: Int, size: Int) {
            var root = from
            while (root < size / 2) {
                checkActive()
                var child = root * 2 + 1
                if (child + 1 < size && starts[child + 1] > starts[child]) child++
                if (starts[root] >= starts[child]) break
                swap(root, child)
                root = child
            }
        }
        for (root in starts.size / 2 - 1 downTo 0) sift(root, starts.size)
        for (last in starts.lastIndex downTo 1) {
            checkActive()
            swap(0, last)
            sift(0, last)
        }
        for (index in 1 until starts.size) {
            checkActive()
            require(starts[index] >= ends[index - 1]) { "Overlapping ZIP entry ranges" }
        }
    }

    private const val U32 = 0xffffffffL
    private const val U16 = 0xffffL

    fun validate(file: File, limits: Limits = Limits(), checkActive: () -> Unit = {}) {
        RandomAccessFile(file, "r").use { source ->
            val input = EnvelopeReader(source)
            fun u16(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            fun u32(): Long = u16().toLong() or (u16().toLong() shl 16)
            fun u64(): Long {
                val low = u32()
                val high = u32()
                require(high <= Int.MAX_VALUE.toLong()) { "ZIP64 value exceeds signed range" }
                return low or (high shl 32)
            }
            // Subtraction avoids wraparound even for adversarial ZIP64 offsets.
            fun range(offset: Long, size: Long, end: Long) {
                require(offset >= 0 && size >= 0 && offset <= end && size <= end - offset) {
                    "ZIP range outside archive"
                }
            }
            val length = input.length()
            require(length >= 22) { "Truncated ZIP envelope" }
            importRequire(length <= limits.archiveBytes, LocalRejection.ARCHIVE_SIZE, limits.archiveBytes) { "Archive byte limit exceeded" }
            var eocd = length - 22
            val earliest = maxOf(0, eocd - 65535)
            var found = false
            while (eocd >= earliest) {
                checkActive()
                input.seek(eocd)
                if (u32() == 0x06054b50L) {
                    input.seek(eocd + 20)
                    if (u16().toLong() == length - eocd - 22) { found = true; break }
                }
                eocd--
            }
            require(found) { "Missing ZIP directory" }
            input.seek(eocd + 4)
            importRequire(u16() == 0 && u16() == 0, LocalRejection.UNSUPPORTED) { "Split ZIP unsupported" }
            val diskCount = u16().toLong()
            val ordinaryCount = u16().toLong()
            val ordinarySize = u32()
            val ordinaryOffset = u32()
            var count = ordinaryCount
            var size = ordinarySize
            var offset = ordinaryOffset
            var directoryEnd = eocd
            val locator = eocd - 20
            val hasLocator = if (locator >= 0) {
                input.seek(locator)
                u32() == 0x07064b50L
            } else false
            if (hasLocator) {
                importRequire(u32() == 0L, LocalRejection.UNSUPPORTED) { "Split ZIP64 unsupported" }
                val record = u64()
                importRequire(u32() == 1L, LocalRejection.UNSUPPORTED) { "Split ZIP64 unsupported" }
                range(record, 56, locator)
                input.seek(record)
                require(u32() == 0x06064b50L) { "Missing ZIP64 directory" }
                val recordSize = u64()
                require(recordSize >= 44 && recordSize == locator - record - 12) { "Invalid ZIP64 record size" }
                // Extensible data is skipped, never allocated.
                u16()
                u16() // required version; supported features are checked explicitly
                importRequire(u32() == 0L && u32() == 0L, LocalRejection.UNSUPPORTED) { "Split ZIP64 unsupported" }
                val countOnDisk = u64()
                count = u64()
                size = u64()
                offset = u64()
                importRequire(countOnDisk == count, LocalRejection.UNSUPPORTED) { "Split ZIP64 unsupported" }
                fun consistent(ordinary: Long, actual: Long, sentinel: Long) =
                    ordinary == sentinel || ordinary == actual
                require(consistent(diskCount, count, U16) &&
                    consistent(ordinaryCount, count, U16) &&
                    consistent(ordinarySize, size, U32) &&
                    consistent(ordinaryOffset, offset, U32)) { "Inconsistent ZIP64 directory" }
                directoryEnd = record
            } else {
                require(diskCount == count && size != U32 && offset != U32) {
                    "Missing ZIP64 locator"
                }
            }
            require(count >= 1) { "Invalid ZIP entry count" }
            importRequire(count <= limits.entries.toLong(), LocalRejection.ENTRIES, limits.entries.toLong()) { "Entry limit exceeded" }
            importRequire(size <= limits.directoryBytes, LocalRejection.DIRECTORY_SIZE, limits.directoryBytes) { "Central directory byte limit exceeded" }
            range(offset, size, directoryEnd)
            require(size == directoryEnd - offset) { "Invalid ZIP directory" }
            require(count <= size / 46) { "Invalid ZIP entry count" }

            // Resolve ZIP64 fields in specification order. Unknown extra fields remain opaque,
            // but their TLV boundaries are checked. Only one ZIP64 field is allowed.
            fun extra(end: Long, rawSize: Long, rawCompressed: Long, rawOffset: Long?, rawDisk: Long?): LongArray {
                var inflated = rawSize
                var compressed = rawCompressed
                var local = rawOffset ?: 0L
                var disk = rawDisk ?: 0L
                var seen64 = false
                var size64 = rawSize == U32 || rawCompressed == U32
                val needed = rawSize == U32 || rawCompressed == U32 || rawOffset == U32 || rawDisk == U16
                while (input.filePointer < end) {
                    checkActive()
                    range(input.filePointer, 4, end)
                    val tag = u16()
                    val bytes = u16().toLong()
                    val start = input.filePointer
                    range(start, bytes, end)
                    val next = start + bytes
                    if (tag == 1) {
                        require(!seen64) { "Duplicate ZIP64 extra field" }
                        seen64 = true
                        fun value64(): Long { range(input.filePointer, 8, next); return u64() }
                        if (needed) {
                            if (rawSize == U32) inflated = value64()
                            if (rawCompressed == U32) compressed = value64()
                            if (rawOffset == U32) local = value64()
                            if (rawDisk == U16) { range(input.filePointer, 4, next); disk = u32() }
                            require(input.filePointer == next) { "Invalid ZIP64 extra field length" }
                        } else {
                            // Some writers redundantly include the size pair (and optionally
                            // offset/disk) without sentinel fields. Accept only consistent values.
                            require(bytes == 0L || bytes == 16L ||
                                (rawOffset != null && (bytes == 24L || bytes == 28L))) { "Invalid ZIP64 extra field length" }
                            if (bytes >= 16) {
                                size64 = true
                                require(value64() == inflated && value64() == compressed) { "Inconsistent ZIP64 sizes" }
                            }
                            if (bytes >= 24) require(value64() == local) { "Inconsistent ZIP64 offset" }
                            if (bytes == 28L) require(u32() == disk) { "Inconsistent ZIP64 disk" }
                        }
                    }
                    input.seek(next)
                }
                require(!needed || seen64) { "Missing ZIP64 extra field" }
                importRequire(disk == 0L, LocalRejection.UNSUPPORTED) { "Split ZIP entry unsupported" }
                return longArrayOf(inflated, compressed, local, if (size64) 1L else 0L)
            }

            // Descriptors are required for bit 3. Do not infer their width from the
            // archive-level ZIP64 record: count-only ZIP64 can use ordinary descriptors.
            fun descriptorEnd(start: Long, crc: Long, compressed: Long, inflated: Long, size64: Boolean): Long {
                val available = minOf(24L, offset - start).toInt()
                val bytes = ByteArray(available)
                input.seek(start)
                input.readFully(bytes)
                fun value(at: Int, width: Int): Long {
                    var value = 0L
                    repeat(width) { value = value or ((bytes[at + it].toLong() and 255) shl (8 * it)) }
                    return value
                }
                var matched = 0
                for (width in intArrayOf(8, 4)) {
                    if (width == 4 && size64) continue
                    for (signature in 0..1) {
                        checkActive()
                        val base = signature * 4
                        val length = base + 4 + 2 * width
                        if (length > available) continue
                        if (signature == 1 && value(0, 4) != 0x08074b50L) continue
                        // Try unsigned too, even when the CRC equals the optional signature.
                        if (value(base, 4) == crc &&
                            value(base + 4, width) == compressed &&
                            value(base + 4 + width, width) == inflated) matched = maxOf(matched, length)
                    }
                }
                require(matched != 0) { "Missing, truncated or inconsistent ZIP data descriptor" }
                return start + matched
            }

            // Two primitive arrays, 16 bytes/entry (3.8 MiB at 250,000 entries).
            // Allocation happens only after both count and directory-size checks.
            val starts = LongArray(count.toInt())
            val ends = LongArray(count.toInt())
            input.seek(offset)
            repeat(count.toInt()) { entryIndex ->
                checkActive()
                val start = input.filePointer
                range(start, 46, directoryEnd)
                require(u32() == 0x02014b50L) { "Invalid ZIP entry" }
                u16() // creator version
                u16() // required version
                val flags = u16()
                importRequire(flags.and(0x2041) == 0, LocalRejection.UNSUPPORTED) { "Encrypted ZIP unsupported" }
                val method = u16()
                importRequire(method == 0 || method == 8, LocalRejection.UNSUPPORTED) { "Unsupported compression" }
                u32() // time/date
                val crc = u32()
                val rawCompressed = u32()
                val rawSize = u32()
                val nameSize = u16()
                val extraSize = u16()
                val commentSize = u16()
                val disk = u16().toLong()
                u16(); u32() // attributes
                val rawLocal = u32()
                val variableBytes = nameSize.toLong() + extraSize + commentSize
                range(input.filePointer, variableBytes, directoryEnd)
                val name = ByteArray(nameSize).also { input.readFully(it) }
                val extraEnd = input.filePointer + extraSize
                val values = extra(extraEnd, rawSize, rawCompressed, rawLocal, disk)
                val next = extraEnd + commentSize
                val inflated = values[0]
                val compressed = values[1]
                val local = values[2]
                if (method == 0) require(compressed == inflated) { "Invalid stored size" }

                // Validate local headers too: ZipFile uses them to locate compressed data.
                range(local, 30, offset)
                input.seek(local)
                require(u32() == 0x04034b50L) { "Invalid local ZIP header" }
                u16() // required version
                require(u16() == flags && u16() == method) { "Inconsistent local ZIP header" }
                u32()
                val localCrc = u32()
                val localCompressed = u32()
                val localSize = u32()
                val localNameSize = u16()
                val localExtraSize = u16()
                require(localNameSize == nameSize) { "Inconsistent ZIP name" }
                range(input.filePointer, localNameSize.toLong() + localExtraSize, offset)
                val localName = ByteArray(localNameSize).also { input.readFully(it) }
                require(name.contentEquals(localName)) { "Inconsistent ZIP name" }
                val localValues = extra(input.filePointer + localExtraSize, localSize, localCompressed, null, null)
                if (flags.and(8) == 0) {
                    require(localCrc == crc && localValues[0] == inflated && localValues[1] == compressed) {
                        "Inconsistent local ZIP sizes or CRC"
                    }
                } else {
                    // With a data descriptor, local fields may be zero placeholders.
                    require((localCrc == 0L || localCrc == crc) &&
                        (localValues[0] == 0L || localValues[0] == inflated) &&
                        (localValues[1] == 0L || localValues[1] == compressed)) { "Inconsistent local ZIP descriptor sizes" }
                }
                range(input.filePointer, compressed, offset)
                val payloadEnd = input.filePointer + compressed
                starts[entryIndex] = local
                ends[entryIndex] = if (flags.and(8) != 0)
                    descriptorEnd(payloadEnd, crc, compressed, inflated, values[3] != 0L || localValues[3] != 0L)
                else payloadEnd
                input.seek(next)
            }
            require(input.filePointer == directoryEnd) { "ZIP entry count mismatch" }
            validateDisjointRanges(starts, ends, checkActive)
            checkActive()
        }
    }
}
