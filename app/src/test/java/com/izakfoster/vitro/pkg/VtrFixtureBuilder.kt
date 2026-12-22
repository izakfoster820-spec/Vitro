package com.izakfoster.vitro.pkg

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds `.vtr` ZIP archives on the fly from `app/src/test/resources/vtr/` source directories
 * and programmatic ZIP/PNG security test cases (zero large binary blobs checked into git).
 */
object VtrFixtureBuilder {

    fun buildFixture(name: String, outFile: File): File = when (name) {
        "valid_full" -> buildDirWithEntries(
            dirName = "valid_full",
            outFile = outFile,
            extraEntries = mapOf(
                "textures/plasma.png" to createSolidPng(16, 16, 255, 160, 80, 255),
                "textures/noise.png" to createSolidPng(16, 16, 128, 128, 128, 0),
            ),
        )
        "texture_over_budget" -> {
            // 5 x 2048x2048 mipmapped textures = 5 * 21.33 MiB = 106.67 MiB > 96 MiB
            val png2048 = createSolidPng(2048, 2048, 64, 128, 192, 255)
            buildDirWithEntries(
                dirName = "texture_over_budget",
                outFile = outFile,
                extraEntries = mapOf(
                    "textures/tex_a.png" to png2048,
                    "textures/tex_b.png" to png2048,
                    "textures/tex_c.png" to png2048,
                    "textures/tex_d.png" to png2048,
                    "textures/tex_e.png" to png2048,
                ),
            )
        }
        "macosx_junk" -> buildDirWithEntries(
            dirName = "macosx_junk",
            outFile = outFile,
            extraEntries = mapOf(
                "__MACOSX/._manifest.json" to byteArrayOf(0x00, 0x05, 0x16, 0x07),
                "__MACOSX/textures/._a.png" to byteArrayOf(0x00, 0x05, 0x16, 0x07),
                ".DS_Store" to byteArrayOf(0x42, 0x75, 0x64, 0x31),
                "textures/.DS_Store" to byteArrayOf(0x42, 0x75, 0x64, 0x31),
            ),
        )
        "zip_slip" -> buildZip(
            outFile,
            baseMinEntries() + ("../evil.txt" to "pwn".toByteArray()),
        )
        "abs_path" -> buildZip(
            outFile,
            baseMinEntries() + ("/manifest.json" to "{}".toByteArray()),
        )
        "backslash_path" -> buildZip(
            outFile,
            baseMinEntries() + ("textures\\noise.png" to createSolidPng(4, 4, 1, 2, 3, 255)),
        )
        "duplicate_entry" -> buildDuplicateEntryZip(outFile)
        "too_many_entries" -> {
            val entries = LinkedHashMap<String, ByteArray>(baseMinEntries())
            for (i in 1..47) {
                entries["textures/tex_$i.png"] = byteArrayOf(1, 2, 3, 4)
            }
            buildZip(outFile, entries)
        }
        "zip_bomb_ratio" -> {
            // 2 MiB of zeros deflates to ~2 KiB (> 1000:1 compression ratio >> 200:1 cap)
            val zeros = ByteArray(2 * 1024 * 1024)
            buildZip(
                outFile,
                baseMinEntries() + ("textures/bomb.png" to zeros),
            )
        }
        else -> buildDirWithEntries(dirName = name, outFile = outFile, extraEntries = emptyMap())
    }

    fun buildNormalizedDuplicateZip(outFile: File): File {
        val entries = baseMinEntries()
        return buildZip(
            outFile,
            linkedMapOf(
                "manifest.json" to entries.getValue("manifest.json"),
                "./manifest.json" to entries.getValue("manifest.json"),
                "scene.frag" to entries.getValue("scene.frag"),
            ),
        )
    }

    fun buildCustomZip(outFile: File, entries: Map<String, ByteArray>): File =
        buildZip(outFile, entries)

    fun readFixtureResourceText(dirName: String, fileName: String): String {
        val path = "vtr/$dirName/$fileName"
        val stream = checkNotNull(VtrFixtureBuilder::class.java.classLoader?.getResourceAsStream(path)) {
            "Missing test resource: $path"
        }
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    fun createSolidPng(
        width: Int,
        height: Int,
        r: Int,
        g: Int,
        b: Int,
        a: Int,
        bitDepth: Int = 8,
    ): ByteArray {
        val bytesPerPixel = if (bitDepth == 16) 8 else 4
        val raw = ByteArray(height * (1 + width * bytesPerPixel))
        var pos = 0
        for (y in 0 until height) {
            raw[pos++] = 0 // Filter: None
            for (x in 0 until width) {
                if (bitDepth == 16) {
                    raw[pos++] = r.toByte(); raw[pos++] = 0
                    raw[pos++] = g.toByte(); raw[pos++] = 0
                    raw[pos++] = b.toByte(); raw[pos++] = 0
                    raw[pos++] = a.toByte(); raw[pos++] = 0
                } else {
                    raw[pos++] = r.toByte()
                    raw[pos++] = g.toByte()
                    raw[pos++] = b.toByte()
                    raw[pos++] = a.toByte()
                }
            }
        }
        val compressed = deflate(raw)

        val baos = ByteArrayOutputStream()
        val out = DataOutputStream(baos)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(width)
                writeInt(height)
                writeByte(bitDepth)
                writeByte(6) // RGBA
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", compressed)
        writePngChunk(out, "IEND", ByteArray(0))
        out.flush()
        return baos.toByteArray()
    }

    private fun baseMinEntries(): Map<String, ByteArray> = linkedMapOf(
        "manifest.json" to readFixtureResourceText("valid_min", "manifest.json").toByteArray(Charsets.UTF_8),
        "scene.frag" to readFixtureResourceText("valid_min", "scene.frag").toByteArray(Charsets.UTF_8),
    )

    private fun buildDirWithEntries(
        dirName: String,
        outFile: File,
        extraEntries: Map<String, ByteArray>,
    ): File {
        val url = checkNotNull(VtrFixtureBuilder::class.java.classLoader?.getResource("vtr/$dirName")) {
            "Missing fixture directory vtr/$dirName"
        }
        val dir = File(url.toURI())
        val entries = LinkedHashMap<String, ByteArray>()
        dir.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(dir).path }
            .forEach { file ->
                val rel = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                entries[rel] = file.readBytes()
            }
        entries.putAll(extraEntries)
        return buildZip(outFile, entries)
    }

    private fun buildZip(outFile: File, entries: Map<String, ByteArray>): File {
        outFile.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return outFile
    }

    /**
     * Produces a real ZIP archive containing TWO central-directory entries with the exact
     * identical filename `"manifest.json"` (bypassing ZipOutputStream's duplicate-name guard
     * by patching a single ASCII filename byte in both local and central directory headers).
     */
    private fun buildDuplicateEntryZip(outFile: File): File {
        val manifestBytes = readFixtureResourceText("valid_min", "manifest.json").toByteArray(Charsets.UTF_8)
        val fragBytes = readFixtureResourceText("valid_min", "scene.frag").toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestBytes)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("manifes2.json"))
            zos.write(manifestBytes)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("scene.frag"))
            zos.write(fragBytes)
            zos.closeEntry()
        }
        val zipBytes = baos.toByteArray()
        val needle = "manifes2.json".toByteArray(Charsets.US_ASCII)
        val replacement = "manifest.json".toByteArray(Charsets.US_ASCII)
        var patched = 0
        for (i in 0..(zipBytes.size - needle.size)) {
            var match = true
            for (j in needle.indices) {
                if (zipBytes[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                System.arraycopy(replacement, 0, zipBytes, i, replacement.size)
                patched++
            }
        }
        check(patched == 2) { "Expected 2 header occurrences (local + central dir), patched $patched" }
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(zipBytes)
        return outFile
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun writePngChunk(out: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.writeInt(data.size)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }
        out.writeInt(crc.value.toInt())
    }
}
