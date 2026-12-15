package org.nitri.opentopo.util

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Diagnostic code only. Never used by production readers or to bypass validation. */
internal object LocalPackageProfileProbe {
    fun emit(label: String, data: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("stream", "PROFILE $label $data\n")
        })
    }

    fun memory(collect: Boolean = false): JSONObject {
        if (collect) {
            Runtime.getRuntime().gc()
            System.runFinalization()
            Thread.sleep(150)
            Runtime.getRuntime().gc()
            Thread.sleep(150)
        }
        val runtime = Runtime.getRuntime()
        val info = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        return JSONObject().put("javaUsed", runtime.totalMemory() - runtime.freeMemory())
            .put("javaCommitted", runtime.totalMemory()).put("heapLimit", runtime.maxMemory())
            .put("nativeAllocated", Debug.getNativeHeapAllocatedSize())
            .put("pssKiB", info.totalPss).put("runtime", JSONObject(Debug.getRuntimeStats() as Map<*, *>))
    }

    fun baseline(context: Context): JSONObject {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return memory(true).put("memoryClassMiB", manager.memoryClass)
            .put("largeMemoryClassMiB", manager.largeMemoryClass)
            .put("isLowRamDevice", manager.isLowRamDevice)
            .also { emit("baseline", it) }
    }

    // Separate stack frame: generator ZipOutputStream's central-directory objects cannot
    // accidentally remain live in the enclosing benchmark's locals after close().
    fun writeFixture(source: File, tiles: List<ByteArray>, count: Int) {
        val crcs = tiles.map { bytes -> CRC32().apply { update(bytes) }.value }
        ZipOutputStream(source.outputStream().buffered(256 * 1024)).use { zip ->
            repeat(count) { i ->
                val bytes = tiles[i % tiles.size]
                zip.putNextEntry(ZipEntry("10/${i % 512}/${i / 512}.png").apply {
                    method = ZipEntry.STORED; size = bytes.size.toLong()
                    compressedSize = size; crc = crcs[i % crcs.size]
                })
                zip.write(bytes); zip.closeEntry()
                if (i % 50_000 == 0) emit("generation", JSONObject().put("entries", i))
            }
        }
    }

    /** Sample without PSS calls to quantify the original sampler's native allocation effect. */
    class HeapSampler : java.io.Closeable {
        private val running = AtomicBoolean(true)
        val javaPeak = AtomicLong()
        val nativePeak = AtomicLong()
        private val thread = Thread {
            while (running.get()) {
                val runtime = Runtime.getRuntime()
                javaPeak.accumulateAndGet(runtime.totalMemory() - runtime.freeMemory(), ::maxOf)
                nativePeak.accumulateAndGet(Debug.getNativeHeapAllocatedSize(), ::maxOf)
                try { Thread.sleep(100) } catch (_: InterruptedException) { }
            }
        }.apply { start() }
        override fun close() { running.set(false); thread.interrupt(); thread.join() }
        fun json() = JSONObject().put("javaPeak", javaPeak.get()).put("nativePeak", nativePeak.get())
    }

    // Same production constructor and random-read path, with no reader escaping this frame.
    suspend fun actualReopen(repo: LocalPackageRepository, id: String, bank: List<ByteArray>, count: Int): JSONObject {
        val result = JSONObject()
        val start = SystemClock.elapsedRealtimeNanos()
        HeapSampler().use { sampler ->
            repo.open(id)!!.use { reader ->
                result.put("ms", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                check(reader.tileCount == count)
                val random = java.util.Random(99)
                val readAt = SystemClock.elapsedRealtimeNanos()
                repeat(1000) {
                    val i = random.nextInt(count)
                    check(bank[i % bank.size].contentEquals(reader.read(10, i % 512, i / 512)))
                }
                result.put("read1000Ms", (SystemClock.elapsedRealtimeNanos() - readAt) / 1e6)
                result.put("openCollected", memory(true))
                check(reader.tiles.size == count) // Keep the live index rooted through the snapshot.
            }
            result.put("peaksWithoutPssSampler", sampler.json())
        }
        return result.also { emit("actualReopen", it) }
    }

    private class State { var index: XyzZipIndex? = null }
    private fun buildIndex(state: State, zip: ZipFile) { state.index = XyzZipIndex.read(zip) }
    private fun finishInitialization(state: State): Int {
        val index = requireNotNull(state.index)
        val zooms = index.summary.zoomLevels.toSortedSet()
        val minimum = zooms.first()
        val maximum = zooms.last()
        val view = java.util.Collections.unmodifiableSet(index.tiles)
        return minimum + maximum + view.size
    }

    fun verifyPackedNames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "packed-name-probe-${java.util.UUID.randomUUID()}.zip")
        val bitmap = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
        val payload = try { java.io.ByteArrayOutputStream().also {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }.toByteArray() } finally { bitmap.recycle() }
        TilePngValidator.validate(payload)
        val layouts = listOf(
            listOf("0/0/0.png", "02/01/01.png", "29/536870911/536870911.png"),
            listOf("OpenTopoMap/2/1/1.png"),
            listOf("other-root/2/1/1.png"),
            listOf("kaart-é/02/01/01.png")
        )
        try {
            for (paths in layouts) {
                ZipOutputStream(file.outputStream()).use { zip ->
                    paths.forEach { path ->
                        zip.putNextEntry(ZipEntry(path)); zip.write(payload); zip.closeEntry()
                    }
                }
                ZipEnvelope.validate(file)
                ZipFile(file).use { zip ->
                    val compact = XyzZipIndex.read(zip)
                    for (path in paths) {
                        val parts = path.split('/').takeLast(3)
                        val name = compact.entryName(parts[0].toInt(), parts[1].toInt(), parts[2].removeSuffix(".png").toInt())
                        check(name == path)
                        check(payload.contentEquals(zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }))
                    }
                }
            }
            emit("packedLayouts", JSONObject().put("archives", layouts.size).put("exactNamesPreserved", true))
        } finally { file.delete() }
    }


    /** Real provider and MapView draw, isolated preferences/store; no user selection changes. */
    suspend fun renderedMap(repo: LocalPackageRepository, id: String): JSONObject {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val raw = context.getSharedPreferences("compact-render-" + java.util.UUID.randomUUID(), 0)
        val prefs = LocalMapPreferences(raw)
        lateinit var map: org.osmdroid.views.MapView
        lateinit var layer: org.nitri.opentopo.overlay.LocalMapLayer
        lateinit var pixels: android.graphics.Bitmap
        fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
        val before = memory(true)
        val readers = java.util.concurrent.CopyOnWriteArrayList<LocalXyzArchive>()
        val openCount = java.util.concurrent.atomic.AtomicInteger()
        val closeCounts = java.util.IdentityHashMap<LocalXyzArchive, Int>()
        val start = SystemClock.elapsedRealtimeNanos()
        main {
            map = org.osmdroid.views.MapView(context)
            map.setUseDataConnection(false)
            map.layout(0, 0, 1000, 1000)
            map.controller.setZoom(10.0)
            map.controller.setCenter(org.osmdroid.util.GeoPoint(
                Math.toDegrees(kotlin.math.atan(kotlin.math.sinh(Math.PI * (1 - 2 * 100.5 / 1024)))),
                100.5 / 1024 * 360 - 180))
            layer = org.nitri.opentopo.overlay.LocalMapLayer(map, { 17.0 }, {}, {}, prefs, repo,
                openArchive = { packageId ->
                    openCount.incrementAndGet()
                    repo.open(packageId)?.also { readers.add(it) }
                },
                closeArchive = { local ->
                    closeCounts[local] = (closeCounts[local] ?: 0) + 1
                    local.close()
                })
            prefs.select(id); layer.refresh()
            pixels = android.graphics.Bitmap.createBitmap(1000, 1000, android.graphics.Bitmap.Config.ARGB_8888)
        }
        suspend fun awaitRenderedTile() {
            kotlinx.coroutines.withTimeout(60000) {
                while (true) {
                    var loaded = false
                    main {
                        val provider = layer.javaClass.getDeclaredField("provider").apply { isAccessible = true }
                            .get(layer) as? org.osmdroid.tileprovider.MapTileProviderArray
                        loaded = provider?.getMapTile(org.osmdroid.util.MapTileIndex.getTileIndex(10,100,100)) != null
                        map.draw(android.graphics.Canvas(pixels))
                    }
                    if (loaded) break
                    kotlinx.coroutines.delay(20)
                }
            }

        }
        try {
            awaitRenderedTile()
            val result = JSONObject().put("before", before)
                .put("openAndFirstRenderedTileMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                .put("renderedCollected", memory(true))
                .put("offscreenMapView", true)
            main { check(!pixels.isRecycled); map.draw(android.graphics.Canvas(pixels)) }
            val original = readers.single()
            main { layer.pause(); check(!original.isClosed) }
            result.put("pausedCollected", memory(true))
            var resumeAt = SystemClock.elapsedRealtimeNanos()
            main { layer.resume() }
            result.put("resumeAttachMs", (SystemClock.elapsedRealtimeNanos() - resumeAt) / 1e6)
            awaitRenderedTile()
            result.put("resumeFirstRenderedTileMs", (SystemClock.elapsedRealtimeNanos() - resumeAt) / 1e6)
                .put("resumedCollected", memory(true))
            check(readers.size == 1 && !original.isClosed)
            val cycles = org.json.JSONArray()
            repeat(10) { cycle ->
                main { layer.pause() }
                val pausedMemory = memory(true)
                resumeAt = SystemClock.elapsedRealtimeNanos()
                main { layer.resume() }
                awaitRenderedTile()
                val timing = (SystemClock.elapsedRealtimeNanos() - resumeAt) / 1e6
                val resumedMemory = memory(true)
                check(readers.size == 1 && !original.isClosed)
                cycles.put(JSONObject().put("cycle", cycle + 1).put("resumeFirstTileMs", timing)
                    .put("paused", pausedMemory).put("resumed", resumedMemory).put("readerCount", readers.size))
            }
            result.put("cycles", cycles).put("opensBeforeExpiry", openCount.get())
            emit("retentionBeforeExpiry", result)
            main { layer.pause() }
            kotlinx.coroutines.delay(30_250)
            check(original.isClosed)
            result.put("expiredCollected", memory(true))
            resumeAt = SystemClock.elapsedRealtimeNanos()
            main { layer.resume() }
            awaitRenderedTile()
            result.put("expiredResumeFirstRenderedTileMs", (SystemClock.elapsedRealtimeNanos() - resumeAt) / 1e6)
                .put("expiredResumeCollected", memory(true))
            check(readers.size == 2 && readers.last() !== original && !readers.last().isClosed)
            main { layer.pause(); layer.releaseForMemoryPressure() }
            result.put("pressureReleasedCollected", memory(true))
            check(readers.all { it.isClosed })
            main { layer.destroy() }
            result.put("totalOpens", openCount.get()).put("totalClosed", readers.count { it.isClosed })
                .put("exactlyOnceControllerClose", closeCounts.size == 2 && closeCounts.values.all { it == 1 })
            check(closeCounts.size == 2 && closeCounts.values.all { it == 1 })
            return result.also { emit("renderedMap", it) }
        } finally {
            main { layer.destroy(); map.onDetach(); pixels.recycle() }
            raw.edit().clear().commit()
        }
    }

    fun stagedReopen(file: File, bank: List<ByteArray>, count: Int): JSONObject {
        val result = JSONObject().put("before", memory(true))
        val beforeStats = Debug.getRuntimeStats()
        var start = SystemClock.elapsedRealtimeNanos()
        // All normal production security checks run, with unchanged production limits.
        ZipEnvelope.validate(file)
        result.put("envelopeMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
            .put("afterEnvelopeTransient", memory()).put("afterEnvelopeCollected", memory(true))
        start = SystemClock.elapsedRealtimeNanos()
        val zip = ZipFile(file)
        result.put("zipFileMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
            .put("afterZipCollected", memory(true))
        try {
            val state = State()
            start = SystemClock.elapsedRealtimeNanos()
            HeapSampler().use { sampler ->
                buildIndex(state, zip)
                result.put("indexMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                result.put("directIndexPeaks", sampler.json())
            }
            result
                .put("afterIndexTransient", memory()).put("afterIndexCollected", memory(true))
            start = SystemClock.elapsedRealtimeNanos()
            check(finishInitialization(state) == count + 20)
            result.put("remainingMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
            emit("stages", result)
            val compact = requireNotNull(state.index)
            result.put("directCompactCollected", memory(true))
            val random = java.util.Random(99)
            start = SystemClock.elapsedRealtimeNanos()
            repeat(1000) {
                val i = random.nextInt(count)
                val name = requireNotNull(compact.entryName(10, i % 512, i / 512))
                val bytes = zip.getInputStream(zip.getEntry(name)).use { it.readNBytesCompat(LocalPackageLimits.TILE_BYTES) }
                check(bank[i % bank.size].contentEquals(bytes))
            }
            result.put("packedRead1000Ms", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                .put("runtimeStatsBefore", JSONObject(beforeStats as Map<*, *>))
                .put("runtimeStatsAfter", JSONObject(Debug.getRuntimeStats() as Map<*, *>))
        } finally { zip.close() }
        return result.also { emit("stagedReopen", it) }
    }
}
