package com.izakfoster.vitro.ui.common

import com.izakfoster.vitro.pkg.model.ImportError
import com.izakfoster.vitro.pkg.model.Stage

/**
 * Pure JVM formatter for `ImportErrorDialog` headings and Markdown diagnostic reports (§6.3).
 */
fun stageDisplayName(stage: Stage): String = when (stage) {
    Stage.ARCHIVE -> "Archive"
    Stage.MANIFEST -> "Manifest"
    Stage.SOURCE -> "Shader source"
    Stage.COMPILE -> "Compile"
    Stage.LINK -> "Link"
    Stage.REFLECT -> "Uniform reflection"
    Stage.TEXTURE -> "Textures"
    Stage.TRIAL -> "Trial render"
}

fun buildImportErrorReport(
    error: ImportError,
    glRenderer: String?,
    appVersion: String,
): String = buildString {
    appendLine("## Vitro import error")
    appendLine("- **Code:** `${error.code}`")
    appendLine("- **Stage:** ${stageDisplayName(error.stage)}")
    if (!error.file.isNullOrBlank()) {
        val location = buildString {
            append(error.file)
            if (error.line != null) {
                append(":${error.line}")
                if (error.column != null) {
                    append(":${error.column}")
                }
            }
        }
        appendLine("- **File:** `$location`")
    }
    if (!error.jsonPath.isNullOrBlank()) {
        appendLine("- **JSON path:** `${error.jsonPath}`")
    }
    appendLine("- **GL_RENDERER:** ${glRenderer?.takeIf { it.isNotBlank() } ?: "Unavailable"}")
    appendLine("- **Vitro:** $appVersion")
    appendLine()
    appendLine(error.message)

    val excerpt = error.excerpt
    if (!excerpt.isNullOrEmpty()) {
        appendLine()
        appendLine("```glsl")
        for ((lineNo, text) in excerpt) {
            val marker = if (lineNo == error.line) ">" else " "
            appendLine("$marker $lineNo | $text")
        }
        appendLine("```")
    }

    val rawLog = error.rawLog?.trim()
    if (!rawLog.isNullOrEmpty()) {
        appendLine()
        appendLine("```text")
        appendLine(rawLog)
        appendLine("```")
    }
}.trimEnd()
