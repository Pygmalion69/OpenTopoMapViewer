package org.nitri.opentopo.overlay

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.nitri.opentopo.util.*
import org.osmdroid.views.MapView
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalReaderRetentionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun archive(layer: LocalMapLayer) = layer.javaClass.getDeclaredField("archive")
        .apply { isAccessible = true }.get(layer) as? LocalXyzArchive
    private fun provider(layer: LocalMapLayer) = layer.javaClass.getDeclaredField("provider")
        .apply { isAccessible = true }.get(layer)
    private fun callbacks(layer: LocalMapLayer) = layer.javaClass.getDeclaredField("memoryCallbacks")
        .apply { isAccessible = true }.get(layer) as ComponentCallbacks2

    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) delay(10)
    }
    private fun bytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(256,256,Bitmap.Config.ARGB_8888)
        val png = try { ByteArrayOutputStream().also {
            check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))
        }.toByteArray() } finally { bitmap.recycle() }
        return ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("2/1/1.png")); it.write(png); it.closeEntry()
        } }.toByteArray()
    }

    private inner class Fixture {
        val key = "retention-test-" + UUID.randomUUID()
        val root = File(context.noBackupFilesDir,key)
        val raw = context.getSharedPreferences(key,0)
        val prefs = LocalMapPreferences(raw)
        val repo = LocalPackageRepository(root,{})
        lateinit var a: LocalPackage
        lateinit var b: LocalPackage
        lateinit var map: MapView
        lateinit var layer: LocalMapLayer
        val opened = CopyOnWriteArrayList<LocalXyzArchive>()
        val closes = java.util.IdentityHashMap<LocalXyzArchive,Int>()
        val openCount = AtomicInteger()
        suspend fun create(timeout: Long = 250, gate: (suspend () -> Unit)? = null) {
            val payload = bytes()
            a = repo.import("a",{ ByteArrayInputStream(payload) })
            b = repo.import("b",{ ByteArrayInputStream(payload) })
            main {
                map = MapView(context); map.setUseDataConnection(false); map.layout(0,0,500,500)
                layer = LocalMapLayer(map,{17.0},{},{},prefs,repo,timeout,
                    openArchive = { id ->
                        openCount.incrementAndGet()
                        val local = repo.open(id)
                        if (local != null) opened.add(local)
                        if (gate != null) withContext(NonCancellable) { gate() }
                        local
                    },
                    closeArchive = { local ->
                        closes[local] = (closes[local] ?: 0) + 1
                        local.close()
                    })
                prefs.select(a.id)
            }
        }
        suspend fun ready(id: String = a.id): LocalXyzArchive {
            await {
                var ready = false
                main { ready = archive(layer)?.sourceId == id && provider(layer) != null }
                ready
            }
            var result: LocalXyzArchive? = null
            main { result = archive(layer) }
            return requireNotNull(result)
        }
        fun finish() {
            main { layer.destroy(); layer.destroy(); map.onDetach() }
            raw.edit().clear().commit(); root.deleteRecursively()
        }
    }

    @Test fun rapidResumeReusesOneReaderAndOldTimeoutCannotCloseIt() = runBlocking {
        val f = Fixture()
        try {
            f.create()
            val original = f.ready()
            repeat(10) {
                main {
                    f.layer.pause()
                    assertNull(provider(f.layer))
                    assertSame(original,archive(f.layer))
                    assertFalse(original.isClosed)
                    f.layer.resume()
                    assertSame(original,archive(f.layer))
                }
            }
            delay(400) // Past every cancelled timeout.
            main {
                assertSame(original,archive(f.layer))
                assertFalse(original.isClosed)
                assertEquals(1,f.openCount.get())
                f.layer.destroy(); f.layer.destroy()
                assertTrue(original.isClosed)
                assertEquals(1,f.closes[original])
            }
        } finally { f.finish() }
    }

    @Test fun repeatedPauseDoesNotExtendTimeoutAndExpiryRequiresFreshOpen() = runBlocking {
        val f = Fixture()
        try {
            f.create(timeout = 300)
            val first = f.ready()
            main { f.layer.pause() }
            delay(180)
            main { f.layer.pause() }
            delay(180)
            await { first.isClosed }
            main { assertNull(archive(f.layer)); f.layer.resume() }
            val second = f.ready()
            assertNotSame(first,second)
            assertEquals(2,f.openCount.get())
            assertEquals(1,f.closes[first])
        } finally { f.finish() }
    }

    @Test fun resumeChecksElapsedDeadlineEvenIfTimeoutCallbackIsDelayed() = runBlocking {
        val f = Fixture()
        try {
            f.create(timeout = 100)
            val first = f.ready()
            main {
                f.layer.pause()
                Thread.sleep(150) // Simulate a delayed Main callback.
                f.layer.resume()
                assertTrue(first.isClosed)
            }
            assertNotSame(first,f.ready())
        } finally { f.finish() }
    }

    @Test fun switchingAndHidingWhilePausedReleaseImmediatelyWithoutOpening() = runBlocking {
        val f = Fixture()
        try {
            f.create()
            val first = f.ready()
            main { f.layer.pause(); f.prefs.select(f.b.id) }
            await { first.isClosed }
            assertEquals(1,f.openCount.get())
            main { f.layer.resume() }
            val second = f.ready(f.b.id)
            main { f.layer.pause(); f.prefs.show(false) }
            await { second.isClosed }
            main { f.layer.resume(); assertNull(archive(f.layer)) }
            assertEquals(2,f.openCount.get())
            assertEquals(1,f.closes[first]); assertEquals(1,f.closes[second])
        } finally { f.finish() }
    }

    @Test fun removalWhilePausedNeverResurrectsReader() = runBlocking {
        val f = Fixture()
        try {
            f.create()
            val first = f.ready()
            main { f.layer.pause() }
            f.repo.remove(f.a.id)
            assertTrue(first.isClosed)
            main { f.layer.resume() }
            await { f.prefs.id == null }
            main { assertNull(archive(f.layer)); assertNull(provider(f.layer)) }
            assertEquals(1,f.openCount.get()) // Missing metadata rejects before open.
        } finally { f.finish() }
    }

    @Test fun memoryNotificationsReleasePausedAndActiveReadersAndDestroyUnregisters() = runBlocking {
        val f = Fixture()
        try {
            f.create(timeout = 1000)
            val first = f.ready()
            main {
                f.layer.pause()
                callbacks(f.layer).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                assertFalse(first.isClosed)
                callbacks(f.layer).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            }
            await { first.isClosed }
            main { f.layer.resume() }
            val second = f.ready()
            main { callbacks(f.layer).onLowMemory() }
            await { second.isClosed }
            main { f.layer.resume() }
            val third = f.ready()
            main {
                f.layer.pause(); f.layer.destroy(); f.layer.destroy()
                callbacks(f.layer).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
                f.prefs.select(f.b.id); f.layer.resume()
            }
            assertTrue(third.isClosed)
            delay(100)
            assertEquals(3,f.openCount.get())
            assertTrue(f.closes.values.all { it == 1 })
        } finally { f.finish() }
    }

    @Test fun pendingOpenCannotSurviveDestructionOrReplaceNewSelection() = runBlocking {
        for (destroy in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val f = Fixture()
            try {
                f.create(gate = { entered.complete(Unit); release.await() })
                entered.await()
                val old = f.opened.first()
                main {
                    if (destroy) f.layer.destroy() else f.prefs.select(f.b.id)
                }
                release.complete(Unit)
                await { old.isClosed }
                if (!destroy) {
                    val replacement = f.ready(f.b.id)
                    delay(400)
                    main { assertSame(replacement,archive(f.layer)); assertFalse(replacement.isClosed) }
                } else main { assertNull(archive(f.layer)); assertNull(provider(f.layer)) }
                main { assertEquals(1,f.closes[old]) }
            } finally { release.complete(Unit); f.finish() }
        }
    }

    @Test fun pendingNonCooperativeOpenIsClosedAfterPauseAndNeverAdopted() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val f = Fixture()
        try {
            f.create(gate = { entered.complete(Unit); release.await() })
            entered.await()
            main { f.layer.pause() }
            release.complete(Unit)
            await { f.opened.single().isClosed }
            main {
                assertNull(archive(f.layer)); assertNull(provider(f.layer))
                assertEquals(1,f.closes[f.opened.single()])
            }
        } finally { release.complete(Unit); f.finish() }
    }
}
