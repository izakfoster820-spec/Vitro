package com.izakfoster.vitro.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Crash-safe atomic file writer (§1.3, §5.1, Guardrail #5).
 *
 * Writes `<name>.tmp` in the target's directory, flushes and calls `fd.sync()`, closes the
 * descriptor, and atomically replaces the target via POSIX rename (`ATOMIC_MOVE`). Any failure
 * deletes the temporary file and leaves any existing target file intact.
 */
object AtomicFile {

    fun writeBytes(target: File, bytes: ByteArray) {
        write(target) { out -> out.write(bytes) }
    }

    fun writeText(target: File, text: String) {
        writeBytes(target, text.toByteArray(Charsets.UTF_8))
    }

    fun write(target: File, writer: (OutputStream) -> Unit) {
        val parent = target.parentFile
            ?: throw IOException("Target file has no parent directory: ${target.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Unable to create parent directory: ${parent.path}")
        }

        val tmp = File(parent, "${target.name}.tmp")
        var moved = false
        try {
            FileOutputStream(tmp).use { fos ->
                writer(fos)
                fos.flush()
                fos.fd.sync()
            }
            moveAtomically(tmp, target)
            moved = true
        } finally {
            if (!moved) {
                tmp.delete()
            }
        }
    }

    internal fun moveAtomically(source: File, target: File) {
        val srcPath = source.toPath()
        val dstPath = target.toPath()
        try {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
