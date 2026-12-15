package org.nitri.opentopo.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class ZipEnvelopeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val expanded = ZipEnvelope.Limits(entries = 250_000)
    private fun file(bytes: ByteArray): File = temporary.newFile().apply { writeBytes(bytes) }
    private fun edit(a: Zip64Fixture.Archive, offset: Int, value: Long, width: Int = 8): ByteArray =
        a.bytes.copyOf().also { bytes ->
            repeat(width) { bytes[offset + it] = (value ushr (8 * it)).toByte() }
        }
    private fun reject(bytes: ByteArray, limits: ZipEnvelope.Limits = expanded) {
        assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(file(bytes), limits) }
    }

    @Test fun ordinaryAndCountOnlyAndForcedZip64AreReadable() {
        for (a in listOf(Zip64Fixture.create(zip64 = false), Zip64Fixture.create(),
            Zip64Fixture.create(forced = true))) {
            val f = file(a.bytes)
            ZipEnvelope.validate(f)
            ZipFile(f).use { zip ->
                assertEquals(1, zip.size())
                assertArrayEquals(byteArrayOf(1, 2, 3), zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
                assertEquals(1, XyzZipIndex.read(zip).tiles.size)
            }
        }
    }

    @Test fun zip64ExtraFieldsCanReplaceIndependentSentinels() {
        for (centralMask in 0..15) for (localMask in 0..3) {
            val a = Zip64Fixture.create(forced = true, centralMask = centralMask, localMask = localMask)
            val f = file(a.bytes)
            ZipEnvelope.validate(f)
            // Desktop ZipFile rejects some disk-sentinel-only combinations. They are
            // structurally valid; the platform reader still determines final compatibility.
            if (centralMask and 8 == 0 || centralMask == 15) ZipFile(f).use { zip ->
                assertArrayEquals(byteArrayOf(1, 2, 3),
                    zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
            }
        }
    }

    @Test fun localAndCentralZip64ExtrasDoNotRequireZip64EndRecordsForSmallArchives() {
        for ((central, local) in listOf(0 to 3, 3 to 3, 4 to 0)) {
            val f = file(Zip64Fixture.create(zip64 = false, centralMask = central, localMask = local).bytes)
            ZipEnvelope.validate(f)
            ZipFile(f).use { zip ->
                assertArrayEquals(byteArrayOf(1, 2, 3),
                    zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
            }
        }
    }

    @Test fun bufferedTraversalHandlesLongExtrasAndMaximumComment() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.setComment("x".repeat(65535))
                val entry = ZipEntry("root/2/1/1.png")
                entry.extra = ByteArray(17004).also {
                    it[0] = 0xef.toByte(); it[1] = 0xbe.toByte()
                    it[2] = 0x68; it[3] = 0x42 // unknown extra with a 17,000-byte body
                }
                zip.putNextEntry(entry); zip.write(byteArrayOf(1, 2, 3)); zip.closeEntry()
            }
        }.toByteArray()
        ZipEnvelope.validate(file(bytes))
        reject(bytes.copyOf(bytes.size - 1))
    }

    @Test fun ordinaryDeflateDescriptorsDirectoriesAndCommentsRemainSupported() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.setComment("comment with PK signatures")
                for (path in listOf("root/", "root/2/1/1.png", "attribution.txt")) {
                    zip.putNextEntry(ZipEntry(path))
                    if (!path.endsWith("/")) zip.write(byteArrayOf(1, 2, 3))
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val f = file(bytes)
        ZipEnvelope.validate(f)
        ZipFile(f).use { assertEquals(1, XyzZipIndex.read(it).tiles.size) }
    }

    @Test fun zip64CountBoundariesAndProductionLimit() {
        for (count in listOf(65_534, 65_535, 65_536, 250_000)) {
            val f = file(Zip64Fixture.create(count).bytes)
            ZipEnvelope.validate(f, expanded)
            ZipFile(f).use { assertEquals(count, it.size()) }
            assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(f, expanded.copy(entries = 50_000)) }
            assertThrows(IllegalArgumentException::class.java) {
                ZipEnvelope.validate(f, expanded.copy(entries = count - 1))
            }
        }
    }

    @Test fun ordinaryExactly65535EntriesWithoutLocatorRequiresExactDirectory() {
        val a = Zip64Fixture.create(count = 65_535, zip64 = false)
        val f = file(a.bytes)
        ZipEnvelope.validate(f, expanded)
        ZipFile(f).use { assertEquals(65_535, it.size()) }
        assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(f, expanded.copy(entries = 50_000)) }
        // Understated counts and saturated counts with too few/many records must fail.
        reject(edit(a, a.end + 8, 65_534, 2))
        val small = Zip64Fixture.create(count = 2, zip64 = false)
        val claims65535 = edit(small, small.end + 8, 65_535, 2)
        ByteBuffer.wrap(claims65535).order(ByteOrder.LITTLE_ENDIAN).putShort(small.end + 10, (-1).toShort())
        reject(claims65535)
        reject(Zip64Fixture.create(count = 65_536, zip64 = false).bytes)
        // Removing the locator from real ZIP64 must not turn it into ordinary ZIP.
        val zip64 = Zip64Fixture.create(count = 65_535)
        reject(edit(zip64, zip64.locator, 0, 4))
    }

    @Test fun reorderedDirectoriesRemainReadableIncludingDescriptorRanges() {
        for (forced in listOf(false, true)) for (descriptor in listOf(false, true)) {
            val a = Zip64Fixture.create(count = 5, forced = forced, descriptor = descriptor,
                reverseDirectory = true)
            val f = file(a.bytes)
            ZipEnvelope.validate(f)
            ZipFile(f).use { zip ->
                assertEquals(5, zip.size())
                assertArrayEquals(byteArrayOf(1, 2, 3),
                    zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
            }
        }
        // Exercise the bounded sort at the anticipated Step 2 entry limit.
        ZipEnvelope.validate(file(Zip64Fixture.create(count = 250_000, reverseDirectory = true).bytes), expanded)
    }

    @Test fun overlappingHeadersPayloadsAndAliasesAreRejected() {
        for (reverse in listOf(false, true)) {
            val a = Zip64Fixture.create(count = 3, zip64 = false, reverseDirectory = reverse)
            val bytes = a.bytes.copyOf()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val firstCentral = if (reverse) a.end - 55 else a.central
            // First payload extends into the next local header; all individual bounds fit.
            b.putInt(18, 8); b.putInt(22, 8)
            b.putInt(firstCentral + 20, 8); b.putInt(firstCentral + 24, 8)
            val error = assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(file(bytes)) }
            assertEquals("Overlapping ZIP entry ranges", error.message)
        }
        val a = Zip64Fixture.create(count = 2, zip64 = false)
        val firstCentral = a.bytes.copyOfRange(a.central, a.central + 55)
        // Two central entries alias the same header and payload (different physical order is irrelevant).
        val aliased = a.bytes.copyOfRange(0, a.central) + firstCentral + firstCentral +
            a.bytes.copyOfRange(a.end, a.bytes.size)
        val b = ByteBuffer.wrap(aliased).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(aliased.size - 22 + 12, 110)
        reject(aliased)

        // A valid nested local header inside another entry's stored payload must not be accepted.
        val nested = Zip64Fixture.create(count = 2, zip64 = false, payload = ByteArray(100))
        val bytes = nested.bytes.copyOf()
        val secondHeader = bytes.copyOfRange(nested.locals[1], nested.central)
        secondHeader.copyInto(bytes, 39 + 8)
        val crc = java.util.zip.CRC32().apply { update(bytes, 39, 100) }.value.toInt()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(14, crc); bb.putInt(nested.central + 16, crc)
        bb.putInt(nested.central + 55 + 42, 39 + 8)
        val error = assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(file(bytes)) }
        assertEquals("Overlapping ZIP entry ranges", error.message)
    }

    @Test fun localHeaderEmbeddedInAnotherHeadersExtraFieldIsRejected() {
        val a = Zip64Fixture.create(count = 2, zip64 = false, payload = byteArrayOf())
        val nestedHeader = a.bytes.copyOfRange(a.locals[1], a.central)
        // A well-formed opaque extra field contains an otherwise valid second header.
        val extra = byteArrayOf(0xef.toByte(), 0xbe.toByte(), nestedHeader.size.toByte(), 0) + nestedHeader
        val bytes = a.bytes.copyOfRange(0, 39) + extra + a.bytes.copyOfRange(39, a.bytes.size)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(28, extra.size.toShort())
        b.putInt(a.central + extra.size + 55 + 42, 43)
        b.putInt(a.end + extra.size + 16, a.central + extra.size)
        val error = assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(file(bytes)) }
        assertEquals("Overlapping ZIP entry ranges", error.message)
    }

    @Test fun ordinaryAndZip64DescriptorsWithBothSignaturesAreSupported() {
        for (forced in listOf(false, true)) for (signature in listOf(false, true))
            for (deflated in listOf(false, true)) {
            val a = Zip64Fixture.create(count = 2, forced = forced, descriptor = true,
                descriptorSignature = signature, deflated = deflated)
            val f = file(a.bytes)
            ZipEnvelope.validate(f)
            ZipFile(f).use { zip ->
                assertArrayEquals(byteArrayOf(1, 2, 3),
                    zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
            }
        }
        // Count-only ZIP64 does not require ZIP64 entry descriptors.
        ZipEnvelope.validate(file(Zip64Fixture.create(count = 65_536, descriptor = true).bytes), expanded)
        // A writer may explicitly choose 64-bit descriptors for small values.
        ZipEnvelope.validate(file(Zip64Fixture.create(descriptor = true, descriptor64 = true).bytes))
    }

    @Test fun missingTruncatedAndInconsistentDescriptorsAreRejected() {
        for (forced in listOf(false, true)) for (signature in listOf(false, true)) {
            val a = Zip64Fixture.create(forced = forced, descriptor = true, descriptorSignature = signature)
            val d = a.descriptors[0]
            val crcOffset = d + if (signature) 4 else 0
            reject(edit(a, crcOffset, 0, 4))
            reject(edit(a, crcOffset + 4, 4, if (forced) 8 else 4))
            reject(edit(a, crcOffset + 4 + (if (forced) 8 else 4), 4, if (forced) 8 else 4))
            if (forced) reject(edit(a, crcOffset + 4, Long.MIN_VALUE))
            // Move the entire directory/end structure left, keeping its offsets consistent.
            // Every truncated descriptor prefix, including a missing descriptor, must fail.
            for (kept in 0 until a.central - d) {
                val removed = a.central - d - kept
                val bytes = a.bytes.copyOfRange(0, d + kept) + a.bytes.copyOfRange(a.central, a.bytes.size)
                val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                b.putLong(a.locator - removed + 8, (a.end64 - removed).toLong())
                b.putLong(a.end64 - removed + 48, (a.central - removed).toLong())
                if (!forced) b.putInt(a.end - removed + 16, a.central - removed)
                reject(bytes)
            }
        }
    }

    @Test fun cancellationIsCheckedDuringRangeSorting() {
        val f = file(Zip64Fixture.create(count = 5, zip64 = false, reverseDirectory = true).bytes)
        var calls = 0
        assertThrows(CancellationException::class.java) {
            // One EOCD probe, five entry checks, then the first heap-sort check.
            ZipEnvelope.validate(f) { if (++calls == 7) throw CancellationException("sorting") }
        }
        assertEquals(7, calls)
    }

    @Test fun unsignedDescriptorCrcMayEqualTheOptionalSignature() {
        val a = Zip64Fixture.create(descriptor = true, descriptorSignature = false)
        val bytes = a.bytes.copyOf()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // This is a structural fixture: the importer's independent payload CRC check remains mandatory.
        b.putInt(a.central + 16, 0x08074b50)
        b.putInt(a.descriptors[0], 0x08074b50)
        ZipEnvelope.validate(file(bytes))
    }

    @Test fun zip64OffsetsBeyondUnsigned32BitAreNotNarrowed() {
        val a = Zip64Fixture.create(forced = true)
        val base = 1L shl 32
        val bytes = a.bytes.copyOf()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(a.locator + 8, base + a.end64)
        b.putLong(a.end64 + 48, base + a.central)
        b.putLong(a.central + 46 + 9 + 4 + 16, base)
        val f = temporary.newFile()
        // A sparse file exercises real 64-bit seeks without writing four GiB.
        java.io.RandomAccessFile(f, "rw").use { output ->
            output.seek(base)
            output.write(bytes)
        }
        ZipEnvelope.validate(f, expanded.copy(archiveBytes = f.length()))
        assertThrows(IllegalArgumentException::class.java) { ZipEnvelope.validate(f) }
    }

    @Test fun exactResourceLimitsAreInclusive() {
        val a = Zip64Fixture.create(forced = true)
        val f = file(a.bytes)
        val size = (a.end64 - a.central).toLong()
        ZipEnvelope.validate(f, expanded.copy(entries = 1, archiveBytes = f.length(), directoryBytes = size))
        reject(a.bytes, expanded.copy(archiveBytes = f.length() - 1))
        reject(a.bytes, expanded.copy(directoryBytes = size - 1))
        // A forged large count must be rejected before attempting to open/index entries.
        val tooMany = edit(a, a.end64 + 32, 250_001)
        ByteBuffer.wrap(tooMany).order(ByteOrder.LITTLE_ENDIAN).putLong(a.end64 + 24, 250_001)
        val error = assertThrows(IllegalArgumentException::class.java) {
            ZipEnvelope.validate(file(tooMany), expanded)
        }
        assertEquals("Entry limit exceeded", error.message)
    }

    @Test fun rejectsMalformedEndRecordsAndOverflowWithoutAllocatingFromClaims() {
        val a = Zip64Fixture.create(forced = true)
        val mutations = listOf(
            edit(a, a.end + 4, 1, 2), // ordinary disk
            edit(a, a.end + 8, 2, 2), // non-sentinel count disagreement
            edit(a, a.end + 12, 1, 4), // non-sentinel directory size disagreement
            edit(a, a.end + 16, 1, 4), // non-sentinel directory offset disagreement
            edit(a, a.locator, 0, 4), // missing locator
            edit(a, a.locator + 4, 1, 4),
            edit(a, a.locator + 16, 2, 4),
            edit(a, a.locator + 8, Long.MAX_VALUE),
            edit(a, a.locator + 8, Long.MIN_VALUE),
            edit(a, a.end64, 0, 4),
            edit(a, a.end64 + 4, 43),
            edit(a, a.end64 + 4, Long.MAX_VALUE),
            edit(a, a.end64 + 16, 1, 4),
            edit(a, a.end64 + 20, 1, 4),
            edit(a, a.end64 + 24, 2),
            edit(a, a.end64 + 24, 0),
            edit(a, a.end64 + 32, Long.MAX_VALUE),
            edit(a, a.end64 + 32, Long.MIN_VALUE),
            edit(a, a.end64 + 40, Long.MAX_VALUE),
            edit(a, a.end64 + 48, Long.MAX_VALUE),
            edit(a, a.end64 + 48, Long.MIN_VALUE),
            a.bytes.copyOf(a.bytes.size - 1),
            byteArrayOf(1, 2, 3)
        )
        mutations.forEach { reject(it) }
        val ordinary = Zip64Fixture.create(zip64 = false)
        reject(edit(ordinary, ordinary.end + 8, 65535, 2))
        reject(edit(ordinary, ordinary.end + 10, 0, 2))
        reject(edit(ordinary, ordinary.end + 12, 0xffffffffL, 4))
        reject(edit(ordinary, ordinary.central, 0, 4))
    }

    @Test fun rejectsInvalidEntryExtrasHeadersAndPayloadRanges() {
        val a = Zip64Fixture.create(forced = true)
        val extra = a.central + 46 + "2/1/1.png".length
        val localExtra = 30 + "2/1/1.png".length
        val mutations = listOf(
            edit(a, a.central + 8, 1, 2), // encryption
            edit(a, a.central + 8, 64, 2), // strong encryption
            edit(a, a.central + 8, 8192, 2), // encrypted directory
            edit(a, a.central + 10, 12, 2), // unsupported compression
            edit(a, a.central + 28, 65535, 2), // filename beyond directory
            edit(a, a.central + 30, 65535, 2), // extras beyond directory
            edit(a, extra, 2, 2), // required ZIP64 field absent
            edit(a, extra + 2, 27, 2), // truncated ZIP64 field
            edit(a, extra + 4, Long.MIN_VALUE),
            edit(a, extra + 12, Long.MAX_VALUE),
            edit(a, extra + 20, Long.MAX_VALUE),
            edit(a, extra + 28, 1, 4), // ZIP64 entry disk
            edit(a, 0, 0, 4),
            edit(a, 6, 8, 2), // local flags mismatch
            edit(a, 8, 8, 2), // local method mismatch
            edit(a, 14, 0, 4), // CRC disagreement
            edit(a, 30, 'x'.code.toLong(), 1), // local name mismatch
            edit(a, localExtra, 2, 2),
            edit(a, localExtra + 4, 4),
            edit(a, localExtra + 12, Long.MAX_VALUE)
        )
        mutations.forEach { reject(it) }
        val ordinary = Zip64Fixture.create(zip64 = false)
        reject(edit(ordinary, ordinary.central + 34, 1, 2)) // ordinary entry disk
        reject(edit(ordinary, ordinary.central + 20, 4, 4)) // stored size mismatch
    }

    @Test fun extraTlvBoundariesAndDuplicateZip64AreChecked() {
        val a = Zip64Fixture.create(forced = true)
        val extra = a.central + 46 + 9
        // Remove all central sentinels, allowing a redundant size-pair extra.
        val bytes = a.bytes.copyOf()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(a.central + 20, 3); b.putInt(a.central + 24, 3)
        b.putShort(a.central + 34, 0); b.putInt(a.central + 42, 0)
        b.putShort(extra + 2, 16)
        // The remaining 12 bytes form a second ZIP64 TLV.
        b.putShort(extra + 20, 1); b.putShort(extra + 22, 8)
        reject(bytes)
        b.putShort(extra + 20, 123); b.putShort(extra + 22, 9)
        reject(bytes) // unknown field running past extra boundary
        b.putShort(extra + 22, 8)
        ZipEnvelope.validate(file(bytes), expanded) // well-formed unknown extra is allowed
    }

    @Test fun cancellationReachesEnvelopeAndIndexAndRuntimeReopening() {
        val f = file(Zip64Fixture.create(count = 10).bytes)
        var calls = 0
        assertThrows(CancellationException::class.java) {
            ZipEnvelope.validate(f) { if (++calls == 5) throw CancellationException("test") }
        }
        ZipFile(f).use { zip ->
            calls = 0
            assertThrows(CancellationException::class.java) {
                XyzZipIndex.read(zip) { if (++calls == 5) throw CancellationException("test") }
            }
        }
        assertThrows(CancellationException::class.java) {
            LocalXyzArchive(f, checkActive = { throw CancellationException("test") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalXyzArchive(f, limits = expanded.copy(entries = 9))
        }
    }

    @Test fun forcedZip64ImportsReopensAndChecksPayloadCrcAtomically() = runBlocking {
        val png = ByteArrayOutputStream().also {
            ImageIO.write(BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB), "png", it)
        }.toByteArray()
        val a = Zip64Fixture.create(forced = true, payload = png)
        val root = temporary.newFolder()
        val repo = LocalPackageRepository(root, {})
        val installed = repo.import("forced", { ByteArrayInputStream(a.bytes) })
        repo.open(installed.id)!!.use { assertArrayEquals(png, it.read(2, 1, 1)) }
        val corrupt = a.bytes.copyOf().also { it[30 + 9 + 20 + 20] = (it[30 + 9 + 20 + 20].toInt() xor 1).toByte() }
        try {
            repo.import("corrupt", { ByteArrayInputStream(corrupt) })
            fail("Accepted corrupt payload")
        } catch (_: InvalidLocalPackage) { }
        assertEquals(listOf(installed), repo.list())
        assertTrue(File(root, "staging").listFiles()!!.isEmpty())
    }
}
