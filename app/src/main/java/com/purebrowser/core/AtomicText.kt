package com.purebrowser.core

import android.util.AtomicFile
import java.io.File

/** Propagate a failed rename and keep the preceding complete file until its replacement is ready. */
internal inline fun AtomicFile.writeChecked(write: (java.io.FileOutputStream) -> Unit) {
    val stream = startWrite()
    try {
        write(stream)
        finishWrite(stream)
    } catch (error: Exception) {
        failWrite(stream)
        throw error
    }
    val pending = File(baseFile.path + ".new")
    if (pending.exists()) {
        java.nio.file.Files.move(pending.toPath(), baseFile.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun AtomicFile.writeUtf8(text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    writeChecked { it.write(bytes) }
}
