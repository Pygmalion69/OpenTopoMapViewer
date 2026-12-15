package org.nitri.opentopo.util

internal enum class LocalRejection { ARCHIVE_SIZE, ENTRIES, DIRECTORY_SIZE, INFLATED_SIZE, UNSUPPORTED, CORRUPT, SPACE, DOCUMENT, STORAGE }
internal class LocalImportFailure(
    val reason: LocalRejection, val limit: Long = 0, message: String = reason.name
) : IllegalArgumentException(message)

internal inline fun importRequire(condition: Boolean, reason: LocalRejection, limit: Long = 0, message: () -> String) {
    if (!condition) throw LocalImportFailure(reason, limit, message())
}

internal class LocalStorageFull : java.io.IOException("Insufficient staging storage")
