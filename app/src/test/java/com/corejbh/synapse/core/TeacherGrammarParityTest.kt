package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The grammar the sampler is given and the schema the parser enforces must be
 * the same string, or every answer becomes a malformed one.
 *
 * They live in two languages on purpose: Kotlin re-checks ranges and cross-field
 * rules that GBNF cannot express, while C++ hands the grammar to llama.cpp. The
 * C++ gate (`native-tests/teacher_prompt_test.cpp`) proves its copy is intact;
 * this test proves the **Kotlin** copy still matches the C++ one, by reading the
 * literal out of `teacher_prompt.cpp` and comparing it byte for byte.
 *
 * The unit test's working directory is the `app/` module, so the source is at a
 * known relative path. A missing file fails the test rather than skipping it: a
 * parity check that silently does nothing is worse than none.
 */
class TeacherGrammarParityTest {

    @Test
    fun theKotlinSchemaEqualsTheGrammarHandedToLlamaCpp() {
        val source = File("src/main/cpp/teacher_prompt.cpp")
        assertTrue("teacher_prompt.cpp not found at ${source.absolutePath}", source.isFile)
        val cpp = readGrammarLiteral(source.readText())

        assertEquals(
            "Kotlin's TEACHER_VERDICT_GBNF drifted from the grammar the sampler uses",
            TeacherVerdictSchema.GBNF,
            cpp,
        )
        //…and the schema really is the constant, not a second copy.
        assertEquals(TEACHER_VERDICT_GBNF, TeacherVerdictSchema.GBNF)
    }

    @Test
    fun theGrammarNamesAllFiveFieldsInOrder() {
        val gbnf = TeacherVerdictSchema.GBNF
        var cursor = -1
        for (field in TeacherVerdictSchema.REQUIRED_FIELDS) {
            val at = gbnf.indexOf("\\\"$field\\\"")
            assertTrue("$field is missing from the grammar", at >= 0)
            assertTrue("$field is out of order in the grammar", at > cursor)
            cursor = at
        }
    }

    /**
     * Reads the C++ `kGrammar` definition — a run of adjacent string literals —
     * and turns it back into plain text (the compiler's `\n`, `\"` and `\\`
     * escapes undone).
     */
    private fun readGrammarLiteral(source: String): String {
        val start = source.indexOf("kGrammar =")
        assertTrue("kGrammar is not defined in teacher_prompt.cpp", start >= 0)
        val end = source.indexOf(";", start)
        assertTrue("kGrammar has no terminating semicolon", end > start)
        val block = source.substring(start + "kGrammar =".length, end)

        val literal = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(block)
            .map { it.groupValues[1] }
            .toList()
        assertTrue("kGrammar has no string literal", literal.isNotEmpty())

        val text = literal.joinToString("")
        val unescaped = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (text[i + 1]) {
                    'n' -> { unescaped.append('\n'); i += 2 }
                    't' -> { unescaped.append('\t'); i += 2 }
                    'r' -> { unescaped.append('\r'); i += 2 }
                    '"' -> { unescaped.append('"'); i += 2 }
                    '\\' -> { unescaped.append('\\'); i += 2 }
                    else -> { unescaped.append(c); i++ }
                }
            } else {
                unescaped.append(c)
                i++
            }
        }
        return unescaped.toString()
    }
}
