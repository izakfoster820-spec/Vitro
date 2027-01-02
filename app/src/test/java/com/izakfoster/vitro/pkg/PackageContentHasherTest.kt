package com.izakfoster.vitro.pkg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class PackageContentHasherTest {

    @Test
    fun producesIdenticalLowercase64CharHexRegardlessOfCollectionOrder() {
        val entriesA = linkedMapOf(
            "paths/lite.frag" to "lite".toByteArray(Charsets.UTF_8),
            "manifest.json" to "{\"schema\":2}".toByteArray(Charsets.UTF_8),
            "paths/high.frag" to "high".toByteArray(Charsets.UTF_8),
        )
        val entriesB = linkedMapOf(
            "manifest.json" to "{\"schema\":2}".toByteArray(Charsets.UTF_8),
            "paths/high.frag" to "high".toByteArray(Charsets.UTF_8),
            "paths/lite.frag" to "lite".toByteArray(Charsets.UTF_8),
        )

        val hashA = PackageContentHasher.hash(entriesA)
        val hashB = PackageContentHasher.hash(entriesB)
        assertEquals(hashA, hashB)
        assertTrue("Expected 64-char lowercase hex, got $hashA", Regex("^[0-9a-f]{64}$").matches(hashA))
    }

    @Test
    fun matchesExactBigEndianFramedSha256VectorAndPreventsConcatenationAmbiguity() {
        val expectedDigest = MessageDigest.getInstance("SHA-256")
        val path = "paths/a.frag".toByteArray(Charsets.UTF_8)
        val content = "xyz".toByteArray(Charsets.UTF_8)
        expectedDigest.update(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(path.size).array())
        expectedDigest.update(path)
        expectedDigest.update(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(content.size.toLong()).array())
        expectedDigest.update(content)
        val expectedHex = expectedDigest.digest().joinToString("") { b -> "%02x".format(java.util.Locale.ROOT, b) }

        assertEquals(expectedHex, PackageContentHasher.hash(mapOf("paths/a.frag" to content)))

        // Length framing distinguishes ("a", "bc") from ("ab", "c").
        assertNotEquals(
            PackageContentHasher.hash(mapOf("a" to "bc".toByteArray(Charsets.UTF_8))),
            PackageContentHasher.hash(mapOf("ab" to "c".toByteArray(Charsets.UTF_8))),
        )
    }

    @Test
    fun distinguishesDifferentPathsBytesAndHandlesEmptyContentDeterministically() {
        val base = PackageContentHasher.hash(mapOf("scene.frag" to "abc".toByteArray(Charsets.UTF_8)))
        val diffPath = PackageContentHasher.hash(mapOf("other.frag" to "abc".toByteArray(Charsets.UTF_8)))
        val diffBytes = PackageContentHasher.hash(mapOf("scene.frag" to "abd".toByteArray(Charsets.UTF_8)))
        val emptyFile = PackageContentHasher.hash(mapOf("scene.frag" to ByteArray(0)))
        val emptyPkg = PackageContentHasher.hash(emptyMap())

        assertNotEquals(base, diffPath)
        assertNotEquals(base, diffBytes)
        assertNotEquals(base, emptyFile)
        assertNotEquals(emptyFile, emptyPkg)
        assertEquals(emptyPkg, PackageContentHasher.hash(emptyList()))
        assertTrue(Regex("^[0-9a-f]{64}$").matches(emptyPkg))
    }

    @Test
    fun sortsUtf8PathsByUnsignedBytewiseLexicographicalOrder() {
        // U+E000 (BMP, UTF-16 0xE000 < 0xD83D? No: surrogate 0xD83D < 0xE000 in UTF-16,
        // while in UTF-8: U+E000 starts with 0xEE, U+1F600 starts with 0xF0, U+00E9 starts with 0xC3).
        val bmpPrivate = "\uE000"    // UTF-8: EE 80 80 (unsigned 0xEE)
        val supplementary = "\uD83D\uDE00" // U+1F600, UTF-8: F0 9F 98 80 (unsigned 0xF0)
        val latin = "\u00E9"         // UTF-8: C3 A9 (unsigned 0xC3)

        val expected = MessageDigest.getInstance("SHA-256")
        for (p in listOf(latin, bmpPrivate, supplementary)) {
            val pb = p.toByteArray(Charsets.UTF_8)
            val cb = byteArrayOf(1)
            expected.update(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(pb.size).array())
            expected.update(pb)
            expected.update(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(cb.size.toLong()).array())
            expected.update(cb)
        }
        val expectedHex = expected.digest().joinToString("") { b -> "%02x".format(java.util.Locale.ROOT, b) }

        val actual = PackageContentHasher.hash(
            listOf(
                supplementary to byteArrayOf(1),
                latin to byteArrayOf(1),
                bmpPrivate to byteArrayOf(1),
            ),
        )
        assertEquals(expectedHex, actual)
    }

    @Test
    fun rejectsAllInvalidPathsAndDuplicates() {
        val invalidPaths = listOf(
            "",
            "/",
            "/manifest.json",
            "paths/",
            "paths\\high.frag",
            "..",
            "../secret",
            "paths/../high.frag",
            ".",
            "./manifest.json",
            "paths/./high.frag",
            "paths//high.frag",
            "paths/\u0000.frag",
        )
        for (bad in invalidPaths) {
            var threw = false
            try {
                PackageContentHasher.hash(listOf(bad to ByteArray(0)))
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected rejection for invalid path '$bad'", threw)
        }

        var duplicateThrew = false
        try {
            PackageContentHasher.hash(
                listOf(
                    "manifest.json" to byteArrayOf(1),
                    "manifest.json" to byteArrayOf(2),
                ),
            )
        } catch (_: IllegalArgumentException) {
            duplicateThrew = true
        }
        assertTrue("Expected rejection for duplicate path", duplicateThrew)
    }
}
