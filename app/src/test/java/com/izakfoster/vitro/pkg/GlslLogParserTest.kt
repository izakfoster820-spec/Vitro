package com.izakfoster.vitro.pkg

import com.izakfoster.vitro.pkg.model.SourceExcerpt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GlslLogParserTest {

    @Test
    fun parsesAdrenoLog() {
        val raw = "ERROR: 0:12: 'undeclaredIdentifier' : undeclared identifier\n" +
            "ERROR: 0:12: 'assign' : cannot convert from 'highp float' to 'highp 3-component vector of float'"
        val parsed = GlslLogParser.parse(raw)
        assertEquals(12, parsed.line)
        assertNull(parsed.column)
        assertEquals("'undeclaredIdentifier' : undeclared identifier", parsed.summary)
    }

    @Test
    fun parsesMaliLogs() {
        val maliL = "0:12: L0001: Typename expected, found 'undeclaredIdentifier'"
        val parsedL = GlslLogParser.parse(maliL)
        assertEquals(12, parsedL.line)
        assertNull(parsedL.column)
        assertEquals("L0001: Typename expected, found 'undeclaredIdentifier'", parsedL.summary)

        val maliErr = "ERROR: 0:27: S0001: Syntax error"
        val parsedErr = GlslLogParser.parse(maliErr)
        assertEquals(27, parsedErr.line)
        assertNull(parsedErr.column)
        assertEquals("S0001: Syntax error", parsedErr.summary)
    }

    @Test
    fun parsesMesaLogWithColumnNumber() {
        val raw = "0:12(16): error: `undeclaredIdentifier' undeclared\n" +
            "0:12(16): error: operands to arithmetic operators must be numeric"
        val parsed = GlslLogParser.parse(raw)
        assertEquals(12, parsed.line)
        assertEquals(16, parsed.column)
        assertEquals("`undeclaredIdentifier' undeclared", parsed.summary)
    }

    @Test
    fun parsesPowerVrAndGenericLineFormats() {
        val pvr = "Compile failed.\nERROR: 0:12: 'foo' : syntax error"
        val parsedPvr = GlslLogParser.parse(pvr)
        assertEquals(12, parsedPvr.line)

        val genericLine = "Shader compilation failed on line 19, column 4: unexpected token"
        val parsedGeneric = GlslLogParser.parse(genericLine)
        assertEquals(19, parsedGeneric.line)
        assertEquals(4, parsedGeneric.column)

        val barePair = "0:8: undeclared identifier 'bar'"
        val parsedBare = GlslLogParser.parse(barePair)
        assertEquals(8, parsedBare.line)
    }

    @Test
    fun prioritizesErrorLineOverPrecedingWarningLine() {
        val raw = "WARNING: 0:3: unused variable 'temp'\n" +
            "ERROR: 0:12: 'undeclaredIdentifier' : undeclared identifier"
        val parsed = GlslLogParser.parse(raw)
        assertEquals(12, parsed.line)
    }

    @Test
    fun handlesUnparseableLogGracefullyAndBuildsSourceExcerpt() {
        val raw = "Internal driver compiler failure"
        val parsed = GlslLogParser.parse(raw)
        assertNull(parsed.line)
        assertNull(parsed.column)
        assertEquals("Internal driver compiler failure", parsed.summary)

        val frag = VtrFixtureBuilder.readFixtureResourceText("compile_error_line_12", "scene.frag")
        val excerpt = SourceExcerpt.around(frag, 12)
        assertEquals(
            listOf(
                10 to "",
                11 to "void main() {",
                12 to "    vec3 col = undeclaredIdentifier * 0.5;",
                13 to "    fragColor = vec4(col, 1.0);",
                14 to "}",
            ),
            excerpt,
        )
    }
}
