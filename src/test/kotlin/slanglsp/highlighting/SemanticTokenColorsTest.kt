package slanglsp.highlighting

import com.intellij.openapi.util.TextRange
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokensLegend
import org.eclipse.lsp4j.SymbolKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

internal class SemanticTokenColorsTest {
    @Test
    fun colorsSimpleFieldsAndRepairsAFunctionTokenWithoutDocumentSymbols() {
        val source = "struct Material { float roughness : TEXCOORD0; }; [Differentiable] float shade(float x) { return x; }"
        val field = TextRange.from(source.indexOf("roughness"), "roughness".length)
        val function = TextRange.from(source.indexOf("shade"), "shade".length)
        val legend = SemanticTokensLegend(listOf("variable", "type"), emptyList())
        val data = listOf(
            0, field.startOffset, field.length, 0, 0,
            0, function.startOffset - field.startOffset, "shade(float x)".length, 1, 0,
        )

        assertEquals(
            mapOf(field to SyntaxColors.FIELD, function to SyntaxColors.FUNCTION),
            localSemanticHighlights(source, legend, data),
        )
    }

    @Test
    fun defersConditionalFieldsAndUserFunctionsThatShadowCallableOperators() {
        val legend = SemanticTokensLegend(listOf("function"), emptyList())
        val conditional = "struct Material {\n#if HAS_FIELD\nfloat roughness;\n#endif\n};"
        assertNull(localSemanticHighlights(conditional, legend, emptyList()))
        assertNull(localSemanticHighlights("struct Material { float values[4]; };", legend, emptyList()))

        val source = "float bwd_diff(float x) { return x; }"
        assertNull(localSemanticHighlights(source, legend, listOf(0, source.indexOf("bwd_diff"), 8, 0, 0)))
    }

    @Test
    fun clipsOversizedServerFieldSelectionsAndRejectsAPrefixMatch() {
        val source = "struct Material { float roughness; float otherField; };"
        fun field(name: String, sourceName: String): DocumentSymbol {
            val start = source.indexOf(sourceName)
            val selection = Range(Position(0, start), Position(0, source.indexOf(';', start) + 1))
            return DocumentSymbol(name, SymbolKind.Field, selection, selection)
        }
        val legend = SemanticTokensLegend(listOf("variable"), emptyList())
        val symbols = listOf(field("roughness", "roughness"), field("other", "otherField"), field("Field", "Field"))
        val colors = semanticHighlights(source, legend, emptyList(), symbols)

        assertEquals(mapOf(TextRange.from(source.indexOf("roughness"), 9) to SyntaxColors.FIELD), colors)
    }

    @Test
    fun keepsValueReceiversAcrossTriviaAndReadsTheReadonlyModifierBit() {
        val source = "value /* receiver */ .first.second + Namespace.item + readonlyValue"
        val legend = SemanticTokensLegend(listOf("variable", "namespace"), listOf("declaration", "readonly"))
        var previous = 0
        val data = buildList {
            for (name in listOf("value", "first", "second", "Namespace", "item", "readonlyValue")) {
                val start = source.indexOf(name)
                add(0)
                add(start - previous)
                add(name.length)
                add(if (name == "Namespace") 1 else 0)
                add(if (name == "readonlyValue") 2 else 1)
                previous = start
            }
        }

        val colors = semanticHighlights(source, legend, data, emptyList())
        fun color(name: String) = colors[TextRange.from(source.indexOf(name), name.length)]

        assertEquals(SyntaxColors.VARIABLE, color("value"))
        assertEquals(SyntaxColors.FIELD, color("first"))
        assertEquals(SyntaxColors.FIELD, color("second"))
        assertEquals(SyntaxColors.NAMESPACE, color("Namespace"))
        assertEquals(SyntaxColors.VARIABLE, color("item"))
        assertEquals(SyntaxColors.CONSTANT, color("readonlyValue"))
    }
}
