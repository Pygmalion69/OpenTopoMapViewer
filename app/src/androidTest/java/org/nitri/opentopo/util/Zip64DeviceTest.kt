package org.nitri.opentopo.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** Run explicitly with am instrument; never uninstalls the app or touches its real package store. */
class Zip64DeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
    }

    @Test fun platformReadsOrdinaryCountOnlyAndForcedZip64() {
        val directory = File(context.cacheDir, "zip64-reader-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            for ((name, archive) in listOf(
                "ordinary" to Zip64Fixture.create(zip64 = false),
                "ordinary-65535" to Zip64Fixture.create(count = 65_535, zip64 = false),
                "reordered" to Zip64Fixture.create(count = 3, reverseDirectory = true),
                "local-only" to Zip64Fixture.create(zip64 = false, localMask = 3),
                "size-pair" to Zip64Fixture.create(zip64 = false, centralMask = 3, localMask = 3),
                "count-only" to Zip64Fixture.create(count = 65_536),
                "forced" to Zip64Fixture.create(forced = true)
            )) {
                val file = File(directory, "$name.zip").apply { writeBytes(archive.bytes) }
                val limits = ZipEnvelope.Limits(entries = 250_000)
                ZipEnvelope.validate(file, limits)
                ZipFile(file).use { zip ->
                    assertEquals(when (name) { "count-only" -> 65_536; "ordinary-65535" -> 65_535; "reordered" -> 3; else -> 1 }, zip.size())
                    assertArrayEquals(byteArrayOf(1, 2, 3),
                        zip.getInputStream(zip.getEntry("2/1/1.png")).use { it.readBytes() })
                }
                LocalXyzArchive(file, limits = limits).use {
                    assertEquals(1, it.tileCount)
                    assertArrayEquals(byteArrayOf(1, 2, 3), it.read(2, 1, 1))
                }
                Log.i("Zip64DeviceTest", "$name read successfully on API ${android.os.Build.VERSION.SDK_INT}")
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun platformReadsSignedAndUnsignedOrdinaryAndZip64Descriptors() {
        val directory = File(context.cacheDir, "zip64-descriptors-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            for (forced in listOf(false, true)) for (signature in listOf(false, true))
                for (deflated in listOf(false, true)) {
                val archive = Zip64Fixture.create(count = 3, forced = forced, descriptor = true,
                    descriptorSignature = signature, reverseDirectory = true, deflated = deflated)
                val file = File(directory, "test.zip").apply { writeBytes(archive.bytes) }
                LocalXyzArchive(file).use {
                    assertArrayEquals(byteArrayOf(1, 2, 3), it.read(2, 1, 1))
                }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun platformImportsValidatesAndReopensForcedAndCountOnlyZip64() = runBlocking {
        val directory = File(context.cacheDir, "zip64-import-${UUID.randomUUID()}").apply { mkdirs() }
        val payload = png()
        try {
            for (forced in listOf(true, false)) {
                val root = File(directory, if (forced) "forced" else "count-only")
                val repo = LocalPackageRepository(root, { bytes ->
                    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                    try { require(bitmap.width == 256 && bitmap.height == 256) } finally { bitmap.recycle() }
                }, envelopeLimits = ZipEnvelope.Limits(entries = 250_000))
                val source = File(directory, "source.zip").apply {
                    writeBytes(Zip64Fixture.create(count = if (forced) 1 else 65_536,
                        forced = forced, payload = payload).bytes)
                }
                val start = System.nanoTime()
                val metadata = repo.import("test", { source.inputStream() })
                assertEquals(1, metadata.tileCount)
                repo.open(metadata.id)!!.use { assertArrayEquals(payload, it.read(2, 1, 1)) }
                repo.remove(metadata.id)
                assertTrue(repo.list().isEmpty())
                Log.i("Zip64DeviceTest", "Import/reopen forced=$forced completed in ${(System.nanoTime() - start) / 1_000_000} ms")
            }
        } finally { directory.deleteRecursively() }
    }
}
