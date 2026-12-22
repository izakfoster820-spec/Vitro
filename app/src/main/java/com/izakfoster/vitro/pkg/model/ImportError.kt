package com.izakfoster.vitro.pkg.model

/**
 * Structured import diagnostic model (§6.1).
 *
 * Code ranges:
 * - E1xx: archive / ZIP security
 * - E2xx: manifest schema & constraints (exact JSON path included)
 * - E3xx: GLSL source rules
 * - E4xx: GLSL compile / link
 * - E5xx: GLSL uniform / output reflection
 * - E6xx: texture bounds, decode budget & format
 * - E7xx: driver crash sentinel / trial render budget
 * - W5xx / W7xx: non-blocking warnings
 */
enum class Stage {
    ARCHIVE,
    MANIFEST,
    SOURCE,
    COMPILE,
    LINK,
    REFLECT,
    TEXTURE,
    TRIAL,
}

data class ImportError(
    val code: String,
    val stage: Stage,
    val message: String,
    val file: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val excerpt: List<Pair<Int, String>>? = null,
    val rawLog: String? = null,
    val jsonPath: String? = null,
)

data class ImportWarning(
    val code: String,
    val stage: Stage,
    val message: String,
    val file: String? = null,
)

object SourceExcerpt {
    /**
     * Extracts up to `+/- radius` lines around the 1-based [line] number.
     */
    fun around(source: String, line: Int, radius: Int = 2): List<Pair<Int, String>>? {
        if (line < 1) return null
        val lines = source.split('\n').map { it.trimEnd('\r') }
        if (lines.isEmpty()) return null
        val center = line.coerceIn(1, lines.size)
        val start = (center - radius).coerceAtLeast(1)
        val end = (center + radius).coerceAtMost(lines.size)
        val result = ArrayList<Pair<Int, String>>(end - start + 1)
        for (lineNo in start..end) {
            result.add(lineNo to lines[lineNo - 1])
        }
        return result
    }
}
