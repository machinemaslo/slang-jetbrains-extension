package slanglsp.language

import java.nio.CharBuffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.language.generics.GenericContext
import slanglsp.language.generics.GenericSource
import slanglsp.language.generics.GenericTokens

internal class GenericSourceTest {
    @Test
    fun searchesShiftedChunksByOffsetIncludingTheirGaps() {
        val original = List(410) { index -> CodeToken("name$index", index * 12 + 3, SlangLexer.VARIABLE) }
        val first = 127
        val last = 132
        val replacement = listOf(CodeToken("longerName", original[first].start, SlangLexer.VARIABLE))
        val shift = -29
        val tape = GenericTokens(original)
        val edited = tape.replace(first, last, GenericTokens(replacement), shift)
        val expected = buildList {
            addAll(original.subList(0, first))
            addAll(replacement)
            for (token in original.subList(last, original.size)) {
                add(token.copy(start = token.start + shift))
            }
        }
        val offsets = buildList {
            add(Int.MIN_VALUE)
            add(Int.MAX_VALUE)
            addAll(-1..(original.last().end + 1))
        }

        for ((tokens, starts) in listOf(tape to original, edited to expected, GenericTokens(emptyList()) to emptyList())) {
            assertEquals(starts.size, tokens.size)
            for ((index, token) in starts.withIndex()) {
                assertEquals(token.type, tokens.type(index))
                assertEquals(token.text, tokens.text(index))
                assertEquals(token.start, tokens.start(index))
                assertEquals(token.end, tokens.end(index))
            }
            for (offset in offsets) {
                val found = starts.binarySearchBy(offset, selector = CodeToken::start)
                val lowerBound = if (found >= 0) found else -found - 1
                val candidate = if (found >= 0) found else lowerBound - 1
                val containing = if (starts.getOrNull(candidate)?.let { offset < it.end } == true) candidate else -1
                assertEquals(lowerBound, tokens.lowerBound(offset), "Insertion point at offset $offset")
                assertEquals(containing, tokens.tokenAt(offset), "Containing token at offset $offset")
            }
        }
    }

    @Test
    fun keepsWideLexemesExactAcrossTranslatedChunksAndLocalEdits() {
        val literal = "R\"tag(${"🦎 λ; <}\n".repeat(128)})tag\""
        val number = "1234567890".repeat(12)
        val source = "module κοινό.工具;\n" + "float x;\n".repeat(128) +
            "import $literal;\n" +
            "#${" ".repeat(80)}if Φ<int>\n" +
            "struct Φ<Τ> {};\nΦ<int> τιμή;\nfloat count = $number;\n"
        val text = CharBuffer.wrap(source)
        val packed = GenericTokens.lex(text)
        for ((index, token) in sourceTokens(text).withIndex()) {
            assertEquals(token.type, packed.type(index))
            assertEquals(token.text, packed.text(index))
            assertEquals(token.start, packed.start(index))
            assertEquals(token.end, packed.end(index))
        }

        val before = GenericSource(text)
        val shiftedText = " \t$source"
        val shifted = CharBuffer.wrap(shiftedText)
        val translated = before.edited(shifted, SourceEdit(0, 0, 2))
        val literalOffset = source.indexOf(literal) + 2
        val lambda = literalOffset + literal.indexOf('λ')
        val edited = CharBuffer.wrap(shiftedText.replaceRange(lambda, lambda + 1, "π"))
        val after = translated.edited(edited, SourceEdit(lambda, lambda + 1, lambda + 1))

        assertEquals(setOf(literal), translated.context.imports())
        assertEquals(setOf(literal.replaceFirst('λ', 'π')), after.context.imports())
        val formatter = GenericContext(edited, sourceTokens(edited).toList())
        for (parsed in listOf(after.context, formatter)) {
            assertEquals("κοινό.工具", parsed.moduleName())
            assertEquals(setOf(":Φ"), parsed.genericDeclarations())
            assertEquals(parsed.tokenAt(literalOffset), parsed.tokenAt(literalOffset + literal.length - 1))
            assertFalse(parsed.isOpening(parsed.tokenAt(source.indexOf("Φ<int>") + 3)))
            assertTrue(parsed.isOpening(parsed.tokenAt(source.lastIndexOf("Φ<int>") + 3)))
        }
    }

    @Test
    fun keepsFullParseResultsAcrossLocalEditsAndLexerStateChanges() {
        val source = """
            module example;
            import example.support;
            struct Box<each T> { U pick<U>(U value); }
            void use(float x) {
                Box<Optional<float>, int> value;
                value.pick<float>(x);
                Optional<float> other;
                // keep ;
                float tail = x < 2;
            }
        """.trimIndent()
        val revisions = listOf(
            source.replace("value.pick", "value .pick"),
            source.replace("value.pick<float>", "value.pick<"),
            source.replace("Box<Optional<float>, int>", "Box<Optional<float>"),
            source.replace("import example.support;", "import /* keep ; */ example.other;\nimport new.support;"),
            source.replace("Optional<float> other;", "let text = R\"tag( ; <\n )tag\";\nOptional<float> other;"),
            source.replace("// keep ;", "/* unterminated ;"),
            source.replace("// keep ;", "// keep ; \\\nOptional<float> hidden;"),
            source.replace("float tail = x < 2;", "#if Optional<float>\nfloat tail = x < 2;\n#endif"),
            source.replace("void use(float x)", "void use(float Optional)"),
            source,
        )
        var incremental = GenericSource(source)
        for (text in revisions) {
            incremental = incremental.edited(text)
            val fresh = GenericContext(text)
            val reused = incremental.context
            assertEquals(fresh.moduleName(), reused.moduleName())
            assertEquals(fresh.imports(), reused.imports())
            assertEquals(fresh.genericDeclarations(), reused.genericDeclarations())
            for ((offset, character) in text.withIndex()) {
                val index = fresh.tokenAt(offset)
                assertEquals(index, reused.tokenAt(offset), "Token at $offset in $text")
                if (character == '<') {
                    val opens = fresh.isOpening(index)
                    assertEquals(opens, reused.isOpening(index), "Opening at $offset in $text")
                    if (opens) {
                        assertEquals(fresh.needsClosing(index), reused.needsClosing(index))
                        assertEquals(fresh.closingIndex(index), reused.closingIndex(index))
                    }
                } else if (character == '>') {
                    assertEquals(fresh.isClosing(index), reused.isClosing(index), "Closing at $offset in $text")
                }
            }
        }
    }

    @Test
    fun updatesShiftedChunksAndReclassifiesAnAngleMovedOffADirectiveLine() {
        var text = "#if Optional<int>\n" + "Optional<float> value;\n".repeat(128)
        var source = GenericSource(text)
        val firstAngle = text.indexOf('<')
        assertFalse(source.context.isOpening(source.context.tokenAt(firstAngle)))

        repeat(64) { index ->
            val offset = if (index == 0) text.indexOf("Optional") else text.length / 2 + index
            val fragment = if (index == 0) "\n" else " \n"
            val edit = SourceEdit(offset, offset, offset + fragment.length)
            text = text.substring(0, offset) + fragment + text.substring(offset)
            source = source.edited(text, edit)

            val fresh = GenericContext(text)
            for (position in text.indices) {
                val token = source.context.tokenAt(position)
                assertEquals(fresh.tokenAt(position), token)
                if (text[position] == '<') {
                    assertEquals(fresh.isOpening(token), source.context.isOpening(token))
                }
            }
        }
        val angle = source.context.tokenAt(firstAngle + 1)
        assertTrue(source.context.isOpening(angle))
    }

    @Test
    fun resolvesGenericReceiversFromTheirLexicalAnglePairs() {
        val source = """
            struct Box<each T> { U pick<U>(U value); }
            Box<Optional<float>, Optional<int>> value;
            void use() {
                value.pick<float>(1);
                float value;
                value.pick < 1;
            }
        """.trimIndent()
        val context = GenericSource(source).context
        assertTrue(context.isOpening(context.tokenAt(source.indexOf("<float>(1)"))))
        assertFalse(context.isOpening(context.tokenAt(source.indexOf("< 1"))))
    }

    @Test
    fun updatesBindingsAndShiftsLaterScopesWithoutBuildingAnotherWholeFileIndex() {
        var text = """
            struct Box<T> { U pick<U>(U value); }
            void use() {
                int count = 3;
                Box<int> value;
                value.pick<int>(count);
                int Optional;
                Optional < 2;
                Optional;
            }
        """.trimIndent()
        var context = GenericContext(text)
        var source = GenericSource(text)

        fun edit(old: String, replacement: String) {
            val start = text.indexOf(old)
            val oldEnd = start + old.length
            val next = text.replaceRange(start, oldEnd, replacement)
            val newEnd = start + replacement.length
            val tape = GenericTokens(sourceTokens(next).toList())
            val newFirst = tape.lowerBound(start)
            assertEquals(newFirst, context.tokenAt(start))
            val oldSize = sourceTokens(old).count()
            val newSize = sourceTokens(replacement).count()
            context = checkNotNull(context.withChangedTokens(next, tape, newFirst, newFirst + oldSize, newFirst + newSize))
            source = source.edited(next, SourceEdit(start, oldEnd, newEnd))

            val fresh = GenericContext(next)
            for (candidate in listOf(context, source.context)) {
                assertEquals(fresh.genericDeclarations(), candidate.genericDeclarations())
                for ((offset, character) in next.withIndex()) {
                    if (character != '<' && character != '>') continue
                    val token = candidate.tokenAt(offset)
                    assertEquals(fresh.tokenAt(offset), token)
                    assertEquals(fresh.isOpening(token), candidate.isOpening(token))
                    assertEquals(fresh.isClosing(token), candidate.isClosing(token))
                    if (fresh.isOpening(token)) assertEquals(fresh.closingIndex(token), candidate.closingIndex(token))
                }
            }
            text = next
        }

        edit("3", "3 + 4")
        edit("Optional;", "unrelated;")
        edit("3 + 4", "5")
        edit("pick<U>", "take<U>")
        edit("pick<int>", "take<int>")

        val offset = text.lastIndexOf("Optional;") + "Optional".length
        val next = text.replaceRange(offset, offset, "<")
        val index = context.tokenAt(offset)
        val tape = GenericTokens(sourceTokens(next).toList())
        val edited = checkNotNull(context.withChangedTokens(next, tape, index, index, index + 1))
        val changed = source.edited(next, SourceEdit(offset, offset, offset + 1)).context
        for (candidate in listOf(edited, changed)) {
            assertTrue(candidate.isOpening(candidate.tokenAt(offset)))
            assertTrue(candidate.needsClosing(candidate.tokenAt(offset)))
        }
    }
}
