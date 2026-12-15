package org.nitri.opentopo.util

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class CompactXyzIndexDeviceTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun archive(paths: List<String>, reverse: Boolean = false): java.io.File {
        val file = temporary.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            paths.forEachIndexed { i, path ->
                zip.putNextEntry(ZipEntry(path)); zip.write(byteArrayOf(i.toByte())); zip.closeEntry()
            }
        }
        if (reverse) {
            val bytes = file.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val end = bytes.size - 22
            var at = b.getInt(end + 16)
            val start = at
            val records = ArrayList<ByteArray>()
            while (at < end) {
                val length = 46 + (b.getShort(at + 28).toInt() and 65535) +
                    (b.getShort(at + 30).toInt() and 65535) + (b.getShort(at + 32).toInt() and 65535)
                records.add(bytes.copyOfRange(at, at + length)); at += length
            }
            at = start
            records.asReversed().forEach { it.copyInto(bytes, at); at += it.size }
            file.writeBytes(bytes)
        }
        ZipEnvelope.validate(file)
        return file
    }

    @Test fun exactNamesSparseZoomsAndMaximumCoordinatesInEitherDirectoryOrder() {
        for (root in listOf("", "OpenTopoMap/", "kaart-é/")) for (reverse in listOf(false, true)) {
            val paths = listOf("${root}29/536870911/536870911.png", "${root}02/01/01.png",
                "${root}0/0/0.png", "${root}02/3/0.png")
            val file = archive(paths, reverse)
            ZipFile(file).use { zip ->
                val index = XyzZipIndex.read(zip)
                assertEquals(paths[0], index.entryName(29, 536870911, 536870911))
                assertEquals(paths[1], index.entryName(2, 1, 1))
                assertEquals(listOf(0, 2, 29), index.summary.zoomLevels)
                assertEquals(listOf(XyzTile(0,0,0), XyzTile(2,1,1), XyzTile(2,3,0),
                    XyzTile(29,536870911,536870911)), index.tiles.toList())
                assertNull(index.entryName(2, 0, 0))
                assertNull(index.entryName(29, 1 shl 29, 0))
                assertNull(index.entryName(-1, 0, 0))
                assertEquals(XyzZipIndex.inspect(zip), index.summary)
            }
            LocalXyzArchive(file).use { reader ->
                assertArrayEquals(byteArrayOf(0), reader.read(29,536870911,536870911))
                assertArrayEquals(byteArrayOf(1), reader.read(2,1,1))
                assertNull(reader.read(2,0,0))
            }
        }
    }

    @Test fun ordinaryCountOnlyForcedZip64AndReversedDirectory() {
        for (zip64 in listOf(false,true)) for (forced in listOf(false,true)) {
            if (forced && !zip64) continue
            val file = temporary.newFile().apply { writeBytes(Zip64Fixture.create(
                count = 10, zip64 = zip64, forced = forced, reverseDirectory = true).bytes) }
            ZipEnvelope.validate(file)
            LocalXyzArchive(file).use { assertArrayEquals(byteArrayOf(1,2,3), it.read(2,1,1)) }
        }
    }

    @Test fun duplicateNumericSpellingsRejectedByBothScans() {
        val file = archive(listOf("2/1/1.png", "02/01/01.png"), true)
        ZipFile(file).use { zip ->
            assertThrows(IllegalArgumentException::class.java) { XyzZipIndex.read(zip) }
            assertThrows(IllegalArgumentException::class.java) { XyzZipIndex.inspect(zip) }
        }
    }

    @Test fun immutableViewIsClearedEvenWhenClosedReaderIsRetained() {
        val reader = LocalXyzArchive(archive(listOf("2/1/1.png")))
        val view = reader.tiles
        assertEquals(1, view.size)
        assertThrows(UnsupportedOperationException::class.java) { (view as java.util.Set<XyzTile>).clear() }
        reader.close(); reader.close()
        assertTrue(view.isEmpty())
        assertTrue(reader.tiles.isEmpty())
        assertNull(reader.read(2,1,1))
    }

    @Test fun cancellationDuringScanSortAndDuplicateWalk() {
        val file = archive((0 until 100).map { "7/${it}/0.png" }, true)
        ZipFile(file).use { zip ->
            var total = 0
            XyzZipIndex.read(zip) { total++ }
            // Initial check, each entry, pre-sort, heap construction, extraction, duplicate walk.
            for (stop in listOf(1, 50, 103, 175, total)) {
                var calls = 0
                assertThrows(CancellationException::class.java) {
                    XyzZipIndex.read(zip) { if (++calls == stop) throw CancellationException("phase") }
                }
                assertEquals(stop, calls)
            }
        }
    }

    @Test fun pathSafetyAndAncillaryLayoutsPreserved() {
        for (path in listOf("../x", "a//b", "a/./b", "a/../b", "/a", "a:b", "a\\\\b", "2/x/1.png", "01/readme")) {
            ZipFile(archive(listOf("2/1/1.png", path))).use { zip ->
                assertThrows(IllegalArgumentException::class.java) { XyzZipIndex.read(zip) }
            }
        }
        ZipFile(archive(listOf("root///", "README.txt", "root/2/1/1.png"))).use { zip ->
            assertEquals(1, XyzZipIndex.read(zip).tiles.size)
        }
    }

    @Test fun hashDistributionAndEquality() {
        val buckets = IntArray(1 shl 19)
        val hashes = HashSet<Int>()
        repeat(250_000) {
            val coordinate = XyzTile(10, it % 512, it / 512)
            val h = coordinate.hashCode()
            assertEquals(coordinate, coordinate.copy())
            assertEquals(h, coordinate.copy().hashCode())
            hashes.add(h)
            buckets[(h xor (h ushr 16)) and buckets.lastIndex]++
        }
        assertTrue(hashes.size > 249_000)
        assertTrue(buckets.max() < 12)
        assertNotEquals(XyzTile(2,1,1), XyzTile(2,1,2))
    }
}
