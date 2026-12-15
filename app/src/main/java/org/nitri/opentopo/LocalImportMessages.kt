package org.nitri.opentopo

import org.nitri.opentopo.util.*

internal data class LocalImportMessage(val resource: Int, val limit: Long = 0, val guide: Boolean = false)
internal fun localImportMessage(error: Throwable): LocalImportMessage {
    val causes = generateSequence(error) { it.cause }.take(16).toList()
    val typed = causes.filterIsInstance<LocalImportFailure>().firstOrNull()
    val errno = causes.filterIsInstance<android.system.ErrnoException>().firstOrNull()
    val reason = when {
        causes.any { it is DocumentUnavailable } -> LocalRejection.DOCUMENT
        errno != null -> if (errno.errno == android.system.OsConstants.ENOSPC) LocalRejection.SPACE else LocalRejection.STORAGE
        typed != null -> typed.reason
        causes.any { it is LocalStorageFull } -> LocalRejection.SPACE
        error is InvalidLocalPackage -> LocalRejection.CORRUPT
        else -> LocalRejection.STORAGE
    }
    val id = when (reason) {
        LocalRejection.ARCHIVE_SIZE -> R.string.local_archive_limit
        LocalRejection.ENTRIES -> R.string.local_entry_limit
        LocalRejection.DIRECTORY_SIZE -> R.string.local_directory_limit
        LocalRejection.INFLATED_SIZE -> R.string.local_inflated_limit
        LocalRejection.UNSUPPORTED -> R.string.local_unsupported
        LocalRejection.CORRUPT -> R.string.local_corrupt
        LocalRejection.SPACE -> R.string.local_space
        LocalRejection.DOCUMENT -> R.string.local_open_error
        LocalRejection.STORAGE -> R.string.local_storage_error
    }
    return LocalImportMessage(id, typed?.limit ?: 0, reason in setOf(LocalRejection.ARCHIVE_SIZE,
        LocalRejection.ENTRIES, LocalRejection.DIRECTORY_SIZE, LocalRejection.INFLATED_SIZE, LocalRejection.UNSUPPORTED))
}
