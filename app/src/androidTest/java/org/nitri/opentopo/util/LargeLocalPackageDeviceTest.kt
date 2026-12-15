package org.nitri.opentopo.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Debug
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Opt in with -e largeXyz true. Generates real PNG payloads, never changes the user's package store. */
class LargeLocalPackageDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun report(message: String) {
        Log.i("LargeXyzPerf", message)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("stream", message + "\n")
        })
    }
    private fun tile(seed: Int, block: Int, levels: Int): ByteArray {
        val random = java.util.Random(seed.toLong())
        val pixels = IntArray(256 * 256)
        for (y in 0 until 256 step block) for (x in 0 until 256 step block) {
            val value = random.nextInt(levels) * 255 / (levels - 1)
            val color = 0xff000000.toInt() or (value shl 16) or (value shl 8) or value
            for (dy in y until minOf(y + block, 256)) for (dx in x until minOf(x + block, 256))
                pixels[dy * 256 + dx] = color
        }
        val bitmap = Bitmap.createBitmap(pixels, 256, 256, Bitmap.Config.ARGB_8888)
        return try { ByteArrayOutputStream().also {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }.toByteArray() } finally { bitmap.recycle() }
    }

    private class Sampler : java.io.Closeable {
        private val running = AtomicBoolean(true)
        val javaBytes = AtomicLong()
        val nativeBytes = AtomicLong()
        val pssKiB = AtomicLong()
        private val thread = Thread {
            while (running.get()) {
                val runtime = Runtime.getRuntime()
                javaBytes.accumulateAndGet(runtime.totalMemory() - runtime.freeMemory(), ::maxOf)
                nativeBytes.accumulateAndGet(Debug.getNativeHeapAllocatedSize(), ::maxOf)
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                pssKiB.accumulateAndGet(info.totalPss.toLong(), ::maxOf)
                try { Thread.sleep(250) } catch (_: InterruptedException) { }
            }
        }.apply { name = "LocalXYZ-memory-sampler"; start() }
        override fun close() { running.set(false); thread.interrupt(); thread.join() }
        fun json() = JSONObject().put("sampledJavaBytes", javaBytes.get())
            .put("sampledNativeBytes", nativeBytes.get()).put("sampledPssKiB", pssKiB.get())
    }

    @Test fun largePngArchiveImportReopenCancellationAndRemoval() = runBlocking {
        assumeTrue("Opt-in large on-device test", InstrumentationRegistry.getArguments().getString("largeXyz") == "true")
        val root = File(context.noBackupFilesDir, "local-xyz-large-test-${UUID.randomUUID()}").apply { mkdirs() }
        val result = JSONObject().put("api", android.os.Build.VERSION.SDK_INT).put("model", android.os.Build.MODEL)
        val profile = InstrumentationRegistry.getArguments().getString("profileXyz") == "true"
        val small = profile && InstrumentationRegistry.getArguments().getString("profileSmallTiles") == "true"
        result.put("reducedCorpusForStorage", small)
        if (profile) {
            result.put("baseline", LocalPackageProfileProbe.baseline(context))
            LocalPackageProfileProbe.emit("root", JSONObject().put("path", root.absolutePath))
        }
        try {
            var bank: List<ByteArray>? = if (small) (1..8).map { tile(it, 64, 2) } else null
            if (small) result.put("block", 64).put("levels", 2)
            outer@ for (block in listOf(4, 3, 2)) for (levels in listOf(64, 256, 32)) {
                if (bank != null) break@outer
                val first = tile(1, block, levels)
                if (first.size in 9_000..15_000) {
                    bank = (1..8).map { tile(it, block, levels) }
                    result.put("block", block).put("levels", levels)
                    break@outer
                }
            }
            val tiles = requireNotNull(bank) { "Could not generate a bounded, nontrivial PNG corpus" }
            val count = 250_000
            val estimated = tiles.sumOf { it.size.toLong() } / tiles.size * count + 32L * 1024 * 1024
            assumeTrue("Need source + installed + cancelled staging + margin", root.usableSpace > 3 * estimated + 256L * 1024 * 1024)
            assertTrue("Fixture must fit the production archive cap", estimated < LocalPackageLimits.ARCHIVE_BYTES)
            val source = File(root, "source.zip")
            val startGeneration = System.nanoTime()
            LocalPackageProfileProbe.writeFixture(source, tiles, count)
            if (profile) result.put("afterGenerationCollected", LocalPackageProfileProbe.memory(true))
            result.put("generationMs", (System.nanoTime() - startGeneration) / 1_000_000)
                .put("archiveBytes", source.length()).put("entries", count)
            if (!small) assertTrue(source.length() > Int.MAX_VALUE.toLong())
            report("Fixture ready: $result")
            val store = File(root, "store")
            val repo = LocalPackageRepository(store, { bytes ->
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                try { check(bitmap.width == 256 && bitmap.height == 256) } finally { bitmap.recycle() }
            })
            var lastLog = 0L
            suspend fun performImport(): LocalPackage = repo.import("large PNG test", { source.inputStream() }, knownSize = source.length()) { phase, done, total ->
                val now = System.nanoTime()
                if (now - lastLog > 10_000_000_000L) {
                    report("phase=${if (phase) "validate" else "copy"} completed=$done total=$total")
                    lastLog = now
                }
            }
            val start = System.nanoTime()
            val imported = if (profile) {
                LocalPackageProfileProbe.HeapSampler().use { memory ->
                    val p = performImport()
                    result.put("importMs", (System.nanoTime() - start) / 1_000_000)
                        .put("importHeapPeaksWithoutPssSampler", memory.json())
                    p
                }
            } else {
                Sampler().use { memory ->
                    val p = performImport()
                    result.put("importMs", (System.nanoTime() - start) / 1_000_000).put("importMemory", memory.json())
                    p
                }
            }
            assertEquals(count, imported.tileCount)
            if (profile) {
                result.put("afterImportTransient", LocalPackageProfileProbe.memory())
                    .put("afterImportCollected", LocalPackageProfileProbe.memory(true))
                LocalPackageProfileProbe.emit("import", result)
                result.put("actualReopenProfile", LocalPackageProfileProbe.actualReopen(repo, imported.id, tiles, count))
                result.put("afterActualReopenCollected", LocalPackageProfileProbe.memory(true))
                result.put("stageProfile", LocalPackageProfileProbe.stagedReopen(
                    File(store, "packages/${imported.id}/tiles.zip"), tiles, count))
                result.put("afterProfileCollected", LocalPackageProfileProbe.memory(true))
                result.put("renderedMap", LocalPackageProfileProbe.renderedMap(repo, imported.id))
            } else {
                val openedAt = System.nanoTime()
                Sampler().use { memory ->
                    repo.open(imported.id)!!.use { reader ->
                        result.put("reopenMs", (System.nanoTime() - openedAt) / 1_000_000)
                        assertEquals(count, reader.tileCount)
                        val random = java.util.Random(99)
                        repeat(1000) {
                            val i = random.nextInt(count)
                            assertArrayEquals(tiles[i % tiles.size], reader.read(10, i % 512, i / 512))
                        }
                    }
                    result.put("reopenMemory", memory.json())
                }
            }
            // Cancel during both streamed copy and payload validation; installed package must survive.
            for (phase in listOf(false, true)) {
                report("Testing cancellation: validating=$phase")
                val reached = CompletableDeferred<Unit>()
                val job = launch(Dispatchers.IO) {
                    repo.import("cancel", { source.inputStream() }, knownSize = source.length()) { validating, _, _ ->
                        if (validating == phase) {
                            reached.complete(Unit)
                        }
                    }
                }
                // Cancel externally after the first callback for the chosen phase.
                reached.await()
                val cancelledAt = System.nanoTime()
                job.cancelAndJoin()
                result.put(if (phase) "payloadCancelMs" else "copyCancelMs", (System.nanoTime() - cancelledAt) / 1_000_000)
                assertEquals(listOf(imported.id), repo.list().map { it.id })
                assertTrue(File(store, "staging").listFiles()!!.isEmpty())
            }
            val opening = launch(Dispatchers.IO) { repo.open(imported.id)?.close() }
            delay(50)
            val cancelledAt = System.nanoTime()
            opening.cancelAndJoin()
            result.put("reopenCancelMs", (System.nanoTime() - cancelledAt) / 1_000_000)
            repo.remove(imported.id)
            assertTrue(repo.list().isEmpty())
            result.put("success", true)
            report("RESULT $result")
        } finally { root.deleteRecursively() }
        Unit
    }
}
