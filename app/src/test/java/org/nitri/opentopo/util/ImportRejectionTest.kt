package org.nitri.opentopo.util

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.nitri.opentopo.*
import kotlinx.coroutines.runBlocking
import java.io.*
import java.util.zip.*

class ImportRejectionTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun typedMappingDoesNotInspectExceptionMessages() {
        val expected = listOf(R.string.local_archive_limit,R.string.local_entry_limit,R.string.local_directory_limit,
            R.string.local_inflated_limit,R.string.local_unsupported,R.string.local_corrupt,R.string.local_space,
            R.string.local_open_error,R.string.local_storage_error)
        LocalRejection.entries.forEachIndexed { index, reason ->
            val mapped = localImportMessage(LocalImportFailure(reason,123,"misleading message"))
            assertEquals(expected[index],mapped.resource)
            assertEquals(123,mapped.limit)
        }
        assertEquals(R.string.local_corrupt,localImportMessage(InvalidLocalPackage(IllegalArgumentException("Entry limit exceeded"))).resource)
        assertEquals(R.string.local_open_error,localImportMessage(DocumentUnavailable(IOException())).resource)
        assertEquals(R.string.local_space,localImportMessage(LocalStorageFull()).resource)
        assertEquals(R.string.local_storage_error,localImportMessage(IOException()).resource)
    }
    @Test fun knownAndStreamedOversizeAreTypedBeforePublication() = runBlocking {
        val repo = LocalPackageRepository(temporary.newFolder(),{},archiveLimit=100)
        var opened = false
        try { repo.import("x",{opened=true; ByteArrayInputStream(ByteArray(101))},knownSize=101); fail() }
        catch(e: LocalImportFailure) { assertEquals(LocalRejection.ARCHIVE_SIZE,e.reason); assertEquals(100,e.limit) }
        assertFalse(opened)
        try { repo.import("x",{ByteArrayInputStream(ByteArray(101))}); fail() }
        catch(e: LocalImportFailure) { assertEquals(LocalRejection.ARCHIVE_SIZE,e.reason) }
        assertTrue(repo.list().isEmpty())
    }
    @Test fun incompatibleAndCorruptAreDistinctAndCacheLayoutsOverlap() = runBlocking {
        fun zip(name: String) = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry(name)); it.write(byteArrayOf(1)); it.closeEntry()
        } }.toByteArray()
        val repo = LocalPackageRepository(temporary.newFolder(),{})
        try { repo.import("x",{ByteArrayInputStream(zip("README.txt"))}); fail() }
        catch(e: InvalidLocalPackage) { assertEquals(R.string.local_unsupported,localImportMessage(e).resource) }
        try { repo.import("x",{ByteArrayInputStream(byteArrayOf(1,2))}); fail() }
        catch(e: InvalidLocalPackage) { assertEquals(R.string.local_corrupt,localImportMessage(e).resource) }
        for(name in listOf("2/1/1.png","OpenTopoMap/02/01/01.png")) {
            assertEquals(XyzTile(2,1,1),cacheTileCoordinates(name))
            val f=temporary.newFile().apply { writeBytes(zip(name)) }
            ZipFile(f).use { assertEquals(1,XyzZipIndex.read(it).tiles.size) }
        }
        assertNull(cacheTileCoordinates("custom/2/1/1.png"))
        // Preserve the insertion parser's existing case-sensitive numeric suffix behavior.
        assertNull(cacheTileCoordinates("2/1/1.PNG"))
        assertTrue(repo.list().isEmpty())
    }
}
