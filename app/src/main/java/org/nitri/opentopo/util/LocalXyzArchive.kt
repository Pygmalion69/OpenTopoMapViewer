package org.nitri.opentopo.util

import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile

/** Indexed reads share exactly the same path rules as managed-package validation. */
internal class LocalXyzArchive(
    file: File,
    val sourceId: String = "local-xyz",
    limits: ZipEnvelope.Limits = ZipEnvelope.Limits(),
    checkActive: () -> Unit = {}
) : Closeable {
    private val zip = run {
        ZipEnvelope.validate(file, limits, checkActive)
        checkActive()
        ZipFile(file)
    }
    private var index: XyzZipIndex? = try { XyzZipIndex.read(zip, limits.entries, checkActive) }
        catch (e: Exception) { zip.close(); throw e }
    @Volatile private var closed = false
    val isClosed: Boolean get() = closed
    val zoomLevels = index!!.summary.zoomLevels.toSortedSet()
    val minZoom = zoomLevels.first()
    val maxZoom = zoomLevels.last()
    val tileCount = index!!.tiles.size
    // Immutable view of the one retained index; no duplicate coordinate hash table.
    val tiles: Set<XyzTile> @Synchronized get() = index?.tiles ?: emptySet()

    @Synchronized fun read(z: Int, x: Int, y: Int): ByteArray? {
        if (closed) return null
        val name = index?.entryName(z, x, y) ?: return null
        val entry = zip.getEntry(name) ?: return null
        return zip.getInputStream(entry).use { input ->
            val bytes = input.readNBytesCompat(LocalPackageLimits.TILE_BYTES)
            bytes
        }
    }

    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            index?.release(); index = null
            zip.close()
        }
    }
}
