package dev.narratr.data

import android.system.Os
import android.system.OsConstants
import java.io.File

/** Make newly created or renamed chunk entries durable before committing their paths in Room. */
internal fun syncDirectory(directory: File) {
    val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(descriptor)
    } finally {
        Os.close(descriptor)
    }
}
