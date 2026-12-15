package org.nitri.opentopo.util

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import androidx.preference.PreferenceManager
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.modules.SqlTileWriter
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CacheImportGuidanceDeviceTest {
    @Test fun mixedAndPartialImportCountsRemainCompatible() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val before = prefs.all.toMap()
        val config = Configuration.getInstance()
        val base = config.osmdroidBasePath
        val max = config.tileFileSystemCacheMaxBytes
        val trim = config.tileFileSystemCacheTrimBytes
        try {
            config.osmdroidBasePath = context.cacheDir
            for (which in 0..2) {
                val test = MapCacheTest()
                test.setup()
                try {
                    when(which) {
                        0 -> test.importReportsSeparatePhasesAndPartialResults()
                        1 -> test.metadataEntriesDoNotFailImport()
                        else -> test.rejectedSqliteWriteIsReportedAsTileFailure()
                    }
                } finally { test.cleanup() }
            }
        } finally {
            config.osmdroidBasePath = base
            config.tileFileSystemCacheMaxBytes = max
            config.tileFileSystemCacheTrimBytes = trim
            val editor = prefs.edit()
            (prefs.all.keys + before.keys).forEach { key ->
                when(val value = before[key]) {
                    null -> editor.remove(key)
                    is String -> editor.putString(key,value)
                    is Boolean -> editor.putBoolean(key,value)
                    is Int -> editor.putInt(key,value)
                    is Long -> editor.putLong(key,value)
                    is Float -> editor.putFloat(key,value)
                    is Set<*> -> { @Suppress("UNCHECKED_CAST") editor.putStringSet(key,value as Set<String>) }
                }
            }
            check(editor.commit())
        }
        assertEquals(before,prefs.all)
    }

    @Test fun incompatibleAndCorruptDocumentsDoNotChangeSettingsOrRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir,"import-guidance-" + UUID.randomUUID()).apply { mkdirs() }
        val config = Configuration.getInstance()
        val original = config.osmdroidTileCache
        val max = config.tileFileSystemCacheMaxBytes
        val trim = config.tileFileSystemCacheTrimBytes
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val before = prefs.all.toMap()
        SqlTileWriter.setCleanupOnStart(false)
        SqlTileWriter().refreshDb()
        config.osmdroidTileCache = File(root,"cache")
        try {
            val db = MapCache.GuardedWriter().activeDatabase()!!
            db.execSQL("INSERT OR REPLACE INTO tiles (key,provider,tile,expires) VALUES (123,'fixture',X'0102',123)")
            fun rows() = db.rawQuery("SELECT count(*) FROM tiles",null).use { it.moveToFirst();it.getInt(0) }
            val file = File(root,"input.zip")
            for (paths in listOf(listOf("README.txt"),listOf("historical/2/1/1.png"),listOf("2/1/1.PNG"))) {
                ZipOutputStream(file.outputStream()).use { zip ->
                    paths.forEach { zip.putNextEntry(ZipEntry(it));zip.write(1);zip.closeEntry() }
                }
                val result = importOpenTopoMapZipToSqliteCache(context,Uri.fromFile(file))
                assertEquals(TileImportFailure.INCOMPATIBLE,result.failure)
                assertEquals(0,result.imported)
                assertEquals(1,rows())
                assertEquals(before,prefs.all)
                assertEquals(max,config.tileFileSystemCacheMaxBytes)
                assertEquals(trim,config.tileFileSystemCacheTrimBytes)
            }
            file.writeBytes(byteArrayOf(1,2))
            assertEquals(TileImportFailure.INVALID_ZIP,importOpenTopoMapZipToSqliteCache(context,Uri.fromFile(file)).failure)
            assertEquals(TileImportFailure.DOCUMENT,importOpenTopoMapZipToSqliteCache(context,Uri.fromFile(File(root,"missing"))).failure)
            assertEquals(1,rows())
            assertEquals(before,prefs.all)
        } finally {
            SqlTileWriter().refreshDb()
            config.osmdroidTileCache = original
            SqlTileWriter.setCleanupOnStart(true)
            root.deleteRecursively()
        }
    }
}

