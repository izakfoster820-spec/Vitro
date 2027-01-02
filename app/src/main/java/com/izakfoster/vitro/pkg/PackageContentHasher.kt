package com.izakfoster.vitro.pkg

import java.security.MessageDigest

/**
 * Deterministic Pure JVM in-memory SHA-256 content hasher for package entries.
 *
 * Canonical framing per entry sorted by unsigned UTF-8 bytewise lexicographical path order:
 * 1. Path byte length: 4-byte big-endian unsigned integer.
 * 2. UTF-8 path bytes.
 * 3. Content byte length: 8-byte big-endian integer.
 * 4. Exact content bytes.
 *
 * Future integration runs once inside `PackageStore.loadMultiPathPackage()` on `ioThread` only;
 * this utility performs no filesystem I/O.
 */
object PackageContentHasher {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun hash(entries: Map<String, ByteArray>): String {
        return hash(entries.entries.map { it.key to it.value })
    }

    fun hash(entries: Iterable<Pair<String, ByteArray>>): String {
        val seenPaths = HashSet<String>()
        val validated = ArrayList<EncodedEntry>()

        for ((path, content) in entries) {
            validateCanonicalRelativePath(path)
            if (!seenPaths.add(path)) {
                throw IllegalArgumentException("Duplicate canonical path: '$path'")
            }
            validated.add(EncodedEntry(path.toByteArray(Charsets.UTF_8), content))
        }

        validated.sortWith { a, b -> compareUnsignedLex(a.pathBytes, b.pathBytes) }

        val digest = MessageDigest.getInstance("SHA-256")
        val lengthBuf = ByteArray(8)

        for (entry in validated) {
            val pathLen = entry.pathBytes.size
            writeIntBigEndian(lengthBuf, pathLen)
            digest.update(lengthBuf, 0, 4)
            digest.update(entry.pathBytes)

            writeLongBigEndian(lengthBuf, entry.content.size.toLong())
            digest.update(lengthBuf, 0, 8)
            digest.update(entry.content)
        }

        return toLowerHex(digest.digest())
    }

    fun validateCanonicalRelativePath(path: String) {
        if (path.isEmpty()) {
            throw IllegalArgumentException("Package path must not be empty")
        }
        if (path.startsWith('/')) {
            throw IllegalArgumentException("Package path must not start with '/': '$path'")
        }
        if (path.endsWith('/')) {
            throw IllegalArgumentException("Package path must not end with '/': '$path'")
        }
        if ('\\' in path) {
            throw IllegalArgumentException("Package path must not contain backslashes: '$path'")
        }
        if ('\u0000' in path) {
            throw IllegalArgumentException("Package path must not contain NUL characters: '$path'")
        }
        val segments = path.split('/')
        for (segment in segments) {
            if (segment.isEmpty()) {
                throw IllegalArgumentException("Package path must not contain empty segments: '$path'")
            }
            if (segment == "." || segment == "..") {
                throw IllegalArgumentException("Package path must not contain '.' or '..' segments: '$path'")
            }
        }
    }

    private fun compareUnsignedLex(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private fun writeIntBigEndian(dest: ByteArray, value: Int) {
        dest[0] = (value ushr 24).toByte()
        dest[1] = (value ushr 16).toByte()
        dest[2] = (value ushr 8).toByte()
        dest[3] = value.toByte()
    }

    private fun writeLongBigEndian(dest: ByteArray, value: Long) {
        dest[0] = (value ushr 56).toByte()
        dest[1] = (value ushr 48).toByte()
        dest[2] = (value ushr 40).toByte()
        dest[3] = (value ushr 32).toByte()
        dest[4] = (value ushr 24).toByte()
        dest[5] = (value ushr 16).toByte()
        dest[6] = (value ushr 8).toByte()
        dest[7] = value.toByte()
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private class EncodedEntry(
        val pathBytes: ByteArray,
        val content: ByteArray,
    )
}
