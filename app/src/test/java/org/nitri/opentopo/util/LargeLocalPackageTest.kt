package org.nitri.opentopo.util

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.*
import javax.imageio.ImageIO

class LargeLocalPackageTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun png() = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB), "png", it)
    }.toByteArray()
    private fun zip() = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("2/1/1.png")); zip.write(png()); zip.closeEntry()
        }
    }.toByteArray()

    @Test fun productionLimitsAndLongCopyAccountingAtExactBoundary() {
        assertEquals(4_294_967_296L, LocalPackageLimits.ARCHIVE_BYTES)
        assertEquals(8_589_934_592L, LocalPackageLimits.TOTAL_BYTES)
        assertEquals(250_000, LocalPackageLimits.ENTRIES)
        assertEquals(2_097_152, LocalPackageLimits.TILE_BYTES)
        assertEquals(65_536, LocalPackageLimits.METADATA_BYTES)
        fun source(size: Long) = object : InputStream() {
            var remaining = size
            override fun read(): Int = error("bulk reads only")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0L) return -1
                val count = minOf(length.toLong(), remaining).toInt()
                remaining -= count
                return count
            }
        }
        val sink = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }
        var progress = 0L
        assertEquals(LocalPackageLimits.ARCHIVE_BYTES,
            copyLocalArchive(source(LocalPackageLimits.ARCHIVE_BYTES), sink, LocalPackageLimits.ARCHIVE_BYTES,
                progress = { assertTrue(it >= progress); progress = it }))
        assertEquals(LocalPackageLimits.ARCHIVE_BYTES, progress)
        assertThrows(IllegalArgumentException::class.java) {
            copyLocalArchive(source(LocalPackageLimits.ARCHIVE_BYTES + 1), sink, LocalPackageLimits.ARCHIVE_BYTES)
        }
        val budget = InflatedBudget(LocalPackageLimits.TOTAL_BYTES)
        repeat(4096) { budget.add(LocalPackageLimits.TILE_BYTES) }
        assertEquals(LocalPackageLimits.TOTAL_BYTES, budget.used)
        assertEquals(0, budget.remaining(LocalPackageLimits.TILE_BYTES))
        assertThrows(IllegalArgumentException::class.java) { budget.add(1) }
    }

    @Test fun sparseZipExactlyFourGiBAndOneByteTooLarge() {
        val a = Zip64Fixture.create(forced = true)
        val base = LocalPackageLimits.ARCHIVE_BYTES - a.bytes.size
        val bytes = a.bytes.copyOf()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(a.locator + 8, base + a.end64)
        b.putLong(a.end64 + 48, base + a.central)
        b.putLong(a.central + 46 + 9 + 4 + 16, base)
        val file = temporary.newFile()
        RandomAccessFile(file, "rw").use { it.seek(base); it.write(bytes) }
        ZipEnvelope.validate(file)
        RandomAccessFile(file, "rw").use { it.setLength(LocalPackageLimits.ARCHIVE_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(file) }
    }

    @Test fun knownSizeStorageAndInaccurateSizeNeverDamageInstalledPackages() = runBlocking {
        val root = temporary.newFolder()
        val bytes = zip()
        val repo = LocalPackageRepository(root, {})
        val kept = repo.import("kept", { ByteArrayInputStream(bytes) })
        var opened = false
        try {
            repo.import("oversize", { opened = true; ByteArrayInputStream(bytes) },
                knownSize = LocalPackageLimits.ARCHIVE_BYTES + 1)
            fail()
        } catch (_: IllegalArgumentException) { }
        assertFalse(opened)
        for (available in listOf(0L, bytes.size.toLong() - 1, bytes.size.toLong() + 15)) {
            val constrained = LocalPackageRepository(root, {}, availableBytes = { available }, storageReserve = 16)
            try {
                constrained.import("no-space", { opened = true; ByteArrayInputStream(bytes) },
                    knownSize = bytes.size.toLong())
                fail()
            } catch (_: IOException) { }
            assertFalse(opened)
            assertEquals(listOf(kept), repo.list())
        }
        val exact = LocalPackageRepository(root, {}, availableBytes = { bytes.size.toLong() + 16 }, storageReserve = 16)
        val p = exact.import("exact-space", { ByteArrayInputStream(bytes) }, knownSize = bytes.size.toLong())
        exact.open(p.id)!!.use { assertArrayEquals(png(), it.read(2, 1, 1)) }
        for (size in listOf<Long?>(null, -1, 1, bytes.size.toLong() + 100)) {
            val imported = repo.import("size", { ByteArrayInputStream(bytes) }, knownSize = size)
            repo.remove(imported.id)
        }
        val limited = LocalPackageRepository(root, {}, archiveLimit = bytes.size.toLong() - 1)
        for (claim in listOf<Long?>(null, 1)) {
            try { limited.import("too-big", { ByteArrayInputStream(bytes) }, knownSize = claim); fail() }
            catch (_: IllegalArgumentException) { }
        }
        // An actual output failure after copying still preserves the installed catalog.
        try {
            repo.import("write-failure", { ByteArrayInputStream(bytes) }) { validating, _, _ ->
                if (validating) File(File(root, "staging").listFiles()!!.single(), "metadata.properties").mkdir()
            }
            fail()
        } catch (_: IOException) { }
        assertEquals(setOf(kept.id, p.id), repo.list().map { it.id }.toSet())
        assertTrue(File(root, "staging").listFiles()!!.isEmpty())
    }

    @Test fun cancellationInsideCopyAndPngLoops() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            copyLocalArchive(ByteArrayInputStream(ByteArray(200_000)), ByteArrayOutputStream(), 200_000,
                checkActive = { if (++calls == 3) throw CancellationException("copy") })
        }
        val bytes = png()
        TilePngValidator.Workspace().use { workspace ->
            repeat(2) { TilePngValidator.validate(bytes, workspace) }
            calls = 0
            assertThrows(CancellationException::class.java) {
                TilePngValidator.validate(bytes, workspace) { if (++calls == 3) throw CancellationException("PNG chunks") }
            }
            calls = 0
            assertThrows(CancellationException::class.java) {
                TilePngValidator.validate(bytes, workspace) { if (++calls == 20) throw CancellationException("PNG scanlines") }
            }
            TilePngValidator.validate(bytes, workspace)
        }
    }
}
