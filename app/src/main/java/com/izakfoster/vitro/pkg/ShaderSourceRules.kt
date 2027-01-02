package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.SourceExcerpt
import com.izakfoster.vitro.pkg.model.Stage
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

sealed interface SourceValidationResult {
    data class Valid(val source: String) : SourceValidationResult
    data class Invalid(val error: ImportError) : SourceValidationResult
}

/**
 * Pure static GLSL ES 3.00 source validator (§2.3, Guardrail #2).
 *
 * Enforces:
 * - Source size <= 128 KB and valid UTF-8 (`E304`)
 * - First non-empty line is exactly `#version 300 es` (`E301`)
 * - No second `#version` directive (`E302`)
 * - No `#extension` directive (`E303`)
 * - No multiple fragment `out` variable declarations (`E504`), avoiding false positives
 *   inside comments, function parameter lists, or identifiers containing `out`
 */
object ShaderSourceRules {
    const val MAX_SOURCE_BYTES: Int = 128 * 1024
    private const val EXPECTED_VERSION_LINE = "#version 300 es"

    private val VERSION_DIRECTIVE_REGEX = Regex("^\\s*#\\s*version\\b")
    private val EXTENSION_DIRECTIVE_REGEX = Regex("^\\s*#\\s*extension\\b")
    private val LAYOUT_PREFIX_REGEX = Regex("\\blayout\\s*\\(([^)]*)\\)")
    private val LAYOUT_LOCATION_REGEX = Regex("\\blocation\\s*=\\s*(-?\\d+)")
    private val IDENT_WORD_REGEX = Regex("\\b[A-Za-z_][A-Za-z0-9_]*\\b")

    private val NON_TYPE_QUALIFIERS = setOf(
        "out", "flat", "smooth", "centroid", "highp", "mediump", "lowp", "invariant",
    )

    fun validate(
        sourceBytes: ByteArray,
        fileName: String = "scene.frag",
    ): SourceValidationResult {
        if (sourceBytes.size > MAX_SOURCE_BYTES) {
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E304",
                    stage = Stage.SOURCE,
                    message = "$fileName size (${sourceBytes.size} bytes) exceeds the 128 KB limit.",
                    file = fileName,
                ),
            )
        }

        val source = decodeStrictUtf8(sourceBytes)
            ?: return SourceValidationResult.Invalid(
                ImportError(
                    code = "E304",
                    stage = Stage.SOURCE,
                    message = "$fileName is not valid UTF-8.",
                    file = fileName,
                ),
            )

        val rawLines = source.split('\n').map { it.trimEnd('\r') }

        // Rule 1: First non-empty line must be exactly `#version 300 es` (E301).
        val firstNonEmptyIdx = rawLines.indexOfFirst { it.isNotBlank() }
        if (firstNonEmptyIdx < 0) {
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E301",
                    stage = Stage.SOURCE,
                    message = "$fileName is empty; first non-empty line must be '#version 300 es'.",
                    file = fileName,
                    line = 1,
                    excerpt = SourceExcerpt.around(source, 1),
                ),
            )
        }
        if (rawLines[firstNonEmptyIdx].trim() != EXPECTED_VERSION_LINE) {
            val lineNo = firstNonEmptyIdx + 1
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E301",
                    stage = Stage.SOURCE,
                    message = "First non-empty line of $fileName must be exactly '#version 300 es'.",
                    file = fileName,
                    line = lineNo,
                    excerpt = SourceExcerpt.around(source, lineNo),
                ),
            )
        }

        // Strip comments preserving exact newline counts so line numbers remain identical.
        val stripped = stripCommentsPreservingLines(source)
        val strippedLines = stripped.split('\n')

        // Rule 2 & 3: No second #version (E302) and no #extension (E303), including line-spliced directives.
        var lineIndex = 0
        while (lineIndex < strippedLines.size) {
            val startLineNo = lineIndex + 1
            val logicalLine = StringBuilder(strippedLines[lineIndex])
            while (logicalLine.endsWith("\\") && lineIndex + 1 < strippedLines.size) {
                logicalLine.setLength(logicalLine.length - 1)
                lineIndex++
                logicalLine.append(strippedLines[lineIndex])
            }
            val directiveText = logicalLine.toString()

            if (startLineNo > firstNonEmptyIdx + 1 && VERSION_DIRECTIVE_REGEX.containsMatchIn(directiveText)) {
                return SourceValidationResult.Invalid(
                    ImportError(
                        code = "E302",
                        stage = Stage.SOURCE,
                        message = "Duplicate #version directive on line $startLineNo is not allowed.",
                        file = fileName,
                        line = startLineNo,
                        excerpt = SourceExcerpt.around(source, startLineNo),
                    ),
                )
            }
            if (EXTENSION_DIRECTIVE_REGEX.containsMatchIn(directiveText)) {
                return SourceValidationResult.Invalid(
                    ImportError(
                        code = "E303",
                        stage = Stage.SOURCE,
                        message = "#extension directive on line $startLineNo is prohibited for cross-GPU portability.",
                        file = fileName,
                        line = startLineNo,
                        excerpt = SourceExcerpt.around(source, startLineNo),
                    ),
                )
            }
            lineIndex++
        }

        // Guardrail #2: Verify fragment outputs statically (exactly one `fragColor` at location 0 -> E504).
        val outputs = findFragmentOutputDeclarations(stripped)
        if (outputs.isEmpty()) {
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E504",
                    stage = Stage.REFLECT,
                    message = "$fileName must declare 'out vec4 fragColor;' at location 0.",
                    file = fileName,
                ),
            )
        }
        if (outputs.size > 1) {
            val extra = outputs[1]
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E504",
                    stage = Stage.REFLECT,
                    message = "$fileName declares multiple fragment outputs (${outputs.joinToString { it.name }}); only 'fragColor' at location 0 is allowed.",
                    file = fileName,
                    line = extra.line,
                    excerpt = SourceExcerpt.around(source, extra.line),
                ),
            )
        }
        val singleOutput = outputs[0]
        if (singleOutput.name != "fragColor") {
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E504",
                    stage = Stage.REFLECT,
                    message = "Fragment output must be named 'fragColor', found '${singleOutput.name}'.",
                    file = fileName,
                    line = singleOutput.line,
                    excerpt = SourceExcerpt.around(source, singleOutput.line),
                ),
            )
        }
        if (singleOutput.layoutLocation != null && singleOutput.layoutLocation != 0) {
            return SourceValidationResult.Invalid(
                ImportError(
                    code = "E504",
                    stage = Stage.REFLECT,
                    message = "Fragment output 'fragColor' must be bound to location 0 (found location ${singleOutput.layoutLocation}).",
                    file = fileName,
                    line = singleOutput.line,
                    excerpt = SourceExcerpt.around(source, singleOutput.line),
                ),
            )
        }

        return SourceValidationResult.Valid(source)
    }

    internal data class FragmentOutputDecl(
        val name: String,
        val line: Int,
        val layoutLocation: Int? = null,
    )

    /**
     * Strips `//` and `/* ... */` GLSL comments while preserving every `\n` character so
     * 1-based line numbers remain exact.
     */
    internal fun stripCommentsPreservingLines(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            if (c == '\r') {
                i++
                continue
            }
            if (c == '/' && i + 1 < n) {
                val next = source[i + 1]
                if (next == '/') {
                    i += 2
                    while (i < n && source[i] != '\n') {
                        i++
                    }
                    continue
                }
                if (next == '*') {
                    i += 2
                    while (i < n) {
                        if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            i += 2
                            break
                        }
                        if (source[i] == '\n') {
                            out.append('\n')
                        } else {
                            out.append(' ')
                        }
                        i++
                    }
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * Scans top-level global statements (brace depth 0, ignoring preprocessor lines and
     * function parameter lists) for fragment `out` variable declarations.
     */
    internal fun findFragmentOutputDeclarations(commentStrippedSource: String): List<FragmentOutputDecl> {
        val result = ArrayList<FragmentOutputDecl>()
        val noPreprocessor = removePreprocessorLinesPreservingNewlines(commentStrippedSource)

        var braceDepth = 0
        var parenDepth = 0
        var currentLine = 1
        val stmt = StringBuilder()
        var stmtStartLine = 1

        var i = 0
        val n = noPreprocessor.length
        while (i < n) {
            val c = noPreprocessor[i]
            if (c == '\n') {
                currentLine++
                if (braceDepth == 0 && stmt.isNotEmpty()) {
                    stmt.append(' ')
                }
                i++
                continue
            }

            if (c == '{') {
                braceDepth++
                stmt.clear()
                i++
                continue
            }
            if (c == '}') {
                braceDepth = (braceDepth - 1).coerceAtLeast(0)
                stmt.clear()
                i++
                continue
            }

            if (braceDepth > 0) {
                i++
                continue
            }

            if (c == '(') parenDepth++
            if (c == ')') parenDepth = (parenDepth - 1).coerceAtLeast(0)

            if (c == ';' && parenDepth == 0) {
                parseTopLevelOutStatement(stmt.toString(), stmtStartLine, result)
                stmt.clear()
                i++
                continue
            }

            if (stmt.isEmpty() && !c.isWhitespace()) {
                stmtStartLine = currentLine
            }
            if (stmt.isNotEmpty() || !c.isWhitespace()) {
                stmt.append(c)
            }
            i++
        }

        return result
    }

    private fun parseTopLevelOutStatement(
        statement: String,
        line: Int,
        outDecls: MutableList<FragmentOutputDecl>,
    ) {
        val trimmed = statement.trim()
        if (trimmed.isEmpty()) return

        var layoutLocation: Int? = null
        for (layoutMatch in LAYOUT_PREFIX_REGEX.findAll(trimmed)) {
            val locMatch = LAYOUT_LOCATION_REGEX.find(layoutMatch.groupValues[1])
            if (locMatch != null) {
                layoutLocation = locMatch.groupValues[1].toIntOrNull()
            }
        }

        // Strip `layout(...)` qualifiers; any remaining `(` means a function prototype, not an output var.
        val withoutLayout = LAYOUT_PREFIX_REGEX.replace(trimmed, " ").trim()
        if (withoutLayout.contains('(')) return

        // Check leading qualifiers before the first declarator for exact keyword `out`.
        val commaParts = withoutLayout.split(',')
        val firstPart = commaParts[0].substringBefore('=').trim()
        val firstWords = IDENT_WORD_REGEX.findAll(firstPart).map { it.value }.toList()
        if ("out" !in firstWords) return

        // In GLSL ES 3.00, the declaration syntax is: [qualifiers] <type> <name>[array] (, <name2>[array])*
        // Skip leading qualifiers + 1 type token to find the first variable name.
        var idx = 0
        while (idx < firstWords.size && firstWords[idx] in NON_TYPE_QUALIFIERS) {
            idx++
        }
        // `idx` is the type token (e.g. vec4); `idx + 1` is the variable identifier.
        if (idx + 1 < firstWords.size) {
            outDecls.add(FragmentOutputDecl(name = firstWords[idx + 1], line = line, layoutLocation = layoutLocation))
        }
        for (p in 1 until commaParts.size) {
            val extraName = IDENT_WORD_REGEX.find(commaParts[p].substringBefore('='))?.value
            if (extraName != null) {
                outDecls.add(FragmentOutputDecl(name = extraName, line = line, layoutLocation = layoutLocation))
            }
        }
    }

    private fun removePreprocessorLinesPreservingNewlines(source: String): String {
        val lines = source.split('\n')
        val out = StringBuilder(source.length)
        var inContinuation = false
        for ((index, line) in lines.withIndex()) {
            val isDirective = inContinuation || line.trimStart().startsWith("#")
            if (isDirective) {
                inContinuation = line.trimEnd().endsWith("\\")
            } else {
                out.append(line)
            }
            if (index + 1 < lines.size) {
                out.append('\n')
            }
        }
        return out.toString()
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? {
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
