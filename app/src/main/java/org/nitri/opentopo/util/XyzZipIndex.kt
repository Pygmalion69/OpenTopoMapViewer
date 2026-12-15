package org.nitri.opentopo.util

import kotlin.math.*
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class XyzTile(val z: Int, val x: Int, val y: Int) {
    override fun hashCode(): Int {
        var h = z * -1640531527 xor x
        h = (h xor (h ushr 16)) * -2048144789
        h = h xor y
        h = (h xor (h ushr 13)) * -1028477387
        return h xor (h ushr 16)
    }
}
internal data class XyzSummary(
    val zoomLevels: List<Int>, val tileCount: Int,
    val west: Double, val south: Double, val east: Double, val north: Double,
    val attributionName: String?
)
internal class XyzZipIndex private constructor(
    private var keys: LongArray, private var names: Array<String?>,
    @Volatile private var count: Int, val attributionEntry: ZipEntry?, val summary: XyzSummary
) {
    val tiles: Set<XyzTile> = object : AbstractSet<XyzTile>() {
        override val size: Int get() = count
        override fun contains(element: XyzTile): Boolean = entryName(element.z, element.x, element.y) != null
        override fun iterator(): Iterator<XyzTile> = object : Iterator<XyzTile> {
            private var at = 0
            override fun hasNext() = at < count
            override fun next(): XyzTile = synchronized(this@XyzZipIndex) {
                if (!hasNext()) throw NoSuchElementException()
                val key = keys[at++]
                XyzTile((key ushr 58).toInt(), ((key ushr 29) and 0x1fffffff).toInt(),
                    (key and 0x1fffffff).toInt())
            }
        }
    }

    @Synchronized fun entryName(z: Int, x: Int, y: Int): String? {
        if (z !in 0..29 || x < 0 || y < 0 || x.toLong() >= (1L shl z) || y.toLong() >= (1L shl z)) return null
        val at = java.util.Arrays.binarySearch(keys, 0, count, pack(z, x, y))
        return if (at >= 0) names[at] else null
    }

    // Also releases arrays when a client still holds the lazy coordinate view.
    @Synchronized fun release() { count = 0; keys = LongArray(0); names = emptyArray() }

    companion object {
        private fun pack(z: Int, x: Int, y: Int) =
            (z.toLong() shl 58) or (x.toLong() shl 29) or y.toLong()

        private fun sort(keys: LongArray, names: Array<String?>, count: Int, checkActive: () -> Unit) {
            fun swap(a: Int, b: Int) {
                val key = keys[a]; keys[a] = keys[b]; keys[b] = key
                val name = names[a]; names[a] = names[b]; names[b] = name
            }
            fun sift(from: Int, size: Int) {
                var root = from
                while (root < size / 2) {
                    var child = root * 2 + 1
                    if (child + 1 < size && keys[child + 1] > keys[child]) child++
                    if (keys[root] >= keys[child]) break
                    swap(root, child); root = child
                }
            }
            for (root in count / 2 - 1 downTo 0) { checkActive(); sift(root, count) }
            for (last in count - 1 downTo 1) { checkActive(); swap(0, last); sift(0, last) }
            for (i in 1 until count) {
                checkActive()
                require(keys[i - 1] != keys[i]) { "Duplicate XYZ" }
            }
        }

        // Same component rules as trimEnd('/').split('/'), without per-entry lists.
        private fun safePath(name: String): Boolean {
            if (name.length > 1024 || name.isEmpty() || name[0] == '/') return false
            var end = name.length
            while (end > 0 && name[end - 1] == '/') end--
            var start = 0
            for (i in name.indices) {
                val c = name[i]
                if (c == '\\' || c == ':' || c.code < 32) return false
                if (i < end && c == '/') {
                    if (i == start || i - start == 1 && name[start] == '.' ||
                        i - start == 2 && name.regionMatches(start, "..", 0, 2)) return false
                    start = i + 1
                }
            }
            return end > start && !(end - start == 1 && name[start] == '.') &&
                !(end - start == 2 && name.regionMatches(start, "..", 0, 2))
        }

        private val tilePath = Regex("(?:([^/]+)/)?([0-9]+)/([0-9]+)/([0-9]+)\\.png")
        fun read(zip: ZipFile, maxEntries: Int = LocalPackageLimits.ENTRIES,
                 checkActive: () -> Unit = {}): XyzZipIndex = scan(zip, maxEntries, true, checkActive)

        fun inspect(zip: ZipFile, maxEntries: Int = LocalPackageLimits.ENTRIES,
                    checkActive: () -> Unit = {}): XyzSummary = scan(zip, maxEntries, false, checkActive).summary

        private fun scan(zip: ZipFile, maxEntries: Int, retainEntries: Boolean,
                         checkActive: () -> Unit): XyzZipIndex {
            checkActive()
            require(maxEntries >= 0 && zip.size() <= maxEntries) { "Entry limit exceeded" }
            // ZipFile's bounded entry count is an upper bound; ancillary entries leave unused slots.
            val capacity = if (retainEntries) zip.size() else 0
            val keys = LongArray(capacity)
            val entryNames = arrayOfNulls<String>(capacity)
            val coordinates = if (retainEntries) null else HashSet<XyzTile>()
            var tileCount = 0
            var zoomMask = 0
            var west = Double.POSITIVE_INFINITY
            var south = Double.POSITIVE_INFINITY
            var east = Double.NEGATIVE_INFINITY
            var north = Double.NEGATIVE_INFINITY
            var root: String? = null
            var attribution: ZipEntry? = null
            val names = HashSet<String>()
            var count = 0
            zip.entries().asSequence().forEach { entry ->
                checkActive()
                require(++count <= maxEntries) { "Entry limit exceeded" }
                val name = entry.name
                require(safePath(name)) { "Unsafe ZIP path" }
                require(names.add(name)) { "Duplicate entry" }
                if (entry.isDirectory) return@forEach
                val match = tilePath.matchEntire(name)
                if (match == null) {
                    // PNG-looking or numeric tile paths must never be silently skipped.
                    importRequire(!name.endsWith(".png", true) &&
                        name.split('/').none { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }, LocalRejection.UNSUPPORTED) { "Invalid tile path" }
                    if (name == "attribution.txt") attribution = entry
                    return@forEach
                }
                val prefix = match.groupValues[1]
                importRequire(root == null || root == prefix, LocalRejection.UNSUPPORTED) { "Mixed tile roots" }
                root = prefix
                val z = match.groupValues[2].toIntOrNull() ?: error("Invalid zoom")
                importRequire(z in 0..29, LocalRejection.UNSUPPORTED) { "Unsupported zoom" }
                val x = match.groupValues[3].toIntOrNull() ?: error("Invalid x")
                val y = match.groupValues[4].toIntOrNull() ?: error("Invalid y")
                require(x.toLong() in 0 until (1L shl z) && y.toLong() in 0 until (1L shl z)) {
                    "Out of range XYZ"
                }
                if (retainEntries) {
                    keys[tileCount] = pack(z, x, y)
                    entryNames[tileCount] = name
                } else require(coordinates!!.add(XyzTile(z, x, y))) { "Duplicate XYZ" }
                tileCount++
                zoomMask = zoomMask or (1 shl z)
                val n = (1L shl z).toDouble()
                west = minOf(west, x / n * 360.0 - 180.0)
                east = maxOf(east, (x.toLong() + 1) / n * 360.0 - 180.0)
                north = maxOf(north, atan(sinh(PI * (1.0 - 2.0 * y / n))) * 180.0 / PI)
                south = minOf(south, atan(sinh(PI * (1.0 - 2.0 * (y.toLong() + 1) / n))) * 180.0 / PI)
            }
            importRequire(tileCount > 0, LocalRejection.UNSUPPORTED) { "No XYZ tiles" }
            checkActive()
            if (retainEntries) sort(keys, entryNames, tileCount, checkActive)
            return XyzZipIndex(keys, entryNames, if (retainEntries) tileCount else 0, attribution,
                XyzSummary((0..29).filter { zoomMask and (1 shl it) != 0 }, tileCount,
                    west, south, east, north, attribution?.name))
        }
    }
}
