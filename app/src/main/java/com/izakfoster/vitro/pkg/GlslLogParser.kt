package com.izakfoster.vitro.pkg

data class ParsedGlslError(
    val line: Int?,
    val column: Int?,
    val summary: String?,
)

/**
 * Pure GLSL ES 3.00 driver compiler/linker log parser (§6.2).
 *
 * Extracts 1-based line (and optional column) numbers from Adreno, Mali, Mesa, PowerVR,
 * SwiftShader, and generic compiler diagnostics while callers always preserve the full raw log.
 */
object GlslLogParser {
    // Mesa: `0:12(16): error: ...`
    private val MESA_REGEX = Regex("""(?i)\b\d+:(\d+)\((\d+)\)\s*:\s*(?:error|warning)?\s*:?\s*(.*)""")

    // Adreno / SwiftShader / Mali / PowerVR: `ERROR: 0:12: ...` or `0:12: L0001: ...`
    private val COLON_PAIR_REGEX = Regex("""(?i)(?:(?:ERROR|WARNING)\s*:\s*)?\b\d+:(\d+)\s*:\s*(.*)""")

    // Generic prose: `line 19, column 4: ...` or `line 19: ...`
    private val LINE_WORD_REGEX = Regex("""(?i)\bline\s+(\d+)(?:\s*,\s*col(?:umn)?\s+(\d+))?\s*:?\s*(.*)""")

    // Fallback: any `source:line` pair
    private val BARE_PAIR_REGEX = Regex("""\b\d+:(\d+)\b""")

    private val WARNING_LINE_REGEX = Regex("""(?i)^\s*WARNING\b|:\s*warning\s*:""")
    private val ERROR_LINE_REGEX = Regex("""(?i)\bERROR\b|\bL\d{4}\b|\bS\d{4}\b|\bP\d{4}\b""")

    fun parse(rawLog: String): ParsedGlslError {
        val lines = rawLog.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) {
            return ParsedGlslError(line = null, column = null, summary = null)
        }

        // First pass: prefer explicit error lines (skip WARNING lines if an error follows).
        val errorLines = lines.filter { !WARNING_LINE_REGEX.containsMatchIn(it) && ERROR_LINE_REGEX.containsMatchIn(it) }
        for (entry in errorLines) {
            parseSingleLine(entry)?.let { return it }
        }

        // Second pass: non-warning lines with line numbers.
        val nonWarningLines = lines.filter { !WARNING_LINE_REGEX.containsMatchIn(it) }
        for (entry in nonWarningLines) {
            parseSingleLine(entry)?.let { return it }
        }

        // Third pass: any line with a line number.
        for (entry in lines) {
            parseSingleLine(entry)?.let { return it }
        }

        return ParsedGlslError(line = null, column = null, summary = nonWarningLines.firstOrNull() ?: lines.first())
    }

    private fun parseSingleLine(lineText: String): ParsedGlslError? {
        MESA_REGEX.find(lineText)?.let { m ->
            val line = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val col = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            val msg = m.groupValues[3].trim().ifEmpty { lineText }
            if (line != null) return ParsedGlslError(line = line, column = col, summary = msg)
        }

        COLON_PAIR_REGEX.find(lineText)?.let { m ->
            val line = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val msg = m.groupValues[2].trim().ifEmpty { lineText }
            if (line != null) return ParsedGlslError(line = line, column = null, summary = msg)
        }

        LINE_WORD_REGEX.find(lineText)?.let { m ->
            val line = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val col = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            val msg = m.groupValues[3].trim().ifEmpty { lineText }
            if (line != null) return ParsedGlslError(line = line, column = col, summary = msg)
        }

        BARE_PAIR_REGEX.find(lineText)?.let { m ->
            val line = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            if (line != null) return ParsedGlslError(line = line, column = null, summary = lineText)
        }

        return null
    }
}
