package slanglsp.editor.folding

import com.intellij.codeInsight.folding.CodeFoldingManager
import com.intellij.openapi.util.TextRange
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class SourceFoldingTest {
    @Test
    fun buildsNativeFoldsForBracesBranchesCommentsAndDependencies() = withEditor("""
        module sample;
        import first.path; // note
        import "second";

        __include leaves.first;
        __include "leaves/second";
        __exported import exports.first;
        __exported import "exports/second";
        #include "options.slangh"
        #include <utility.slangh>

        // region Example
        // First line
        // Second line
        /**
         * Documentation
         */
        struct Surface
        {
            int scale;
        };
        int shade()
        {
        #if MODE == 0 \
            || BACKUP
            return 0;
        #elif MODE == 1
            if (true)
            {
                return 1;
            }
        #else
            #ifdef DEBUG
            return 2;
            #endif
            return 3;
        #endif
        }
        // endregion
    """) { fixture ->
        val folds = folds(fixture)
        assertEquals(listOf(
            Fold("import ...", "import first.path; // note\nimport \"second\";"),
            Fold("__include ...", "__include leaves.first;\n__include \"leaves/second\";"),
            Fold("__exported import ...", "__exported import exports.first;\n__exported import \"exports/second\";"),
            Fold("#include ...", "#include \"options.slangh\"\n#include <utility.slangh>"),
        ), folds.take(4))
        assertTrue(folds.any { it.placeholder == "Example" &&
            it.text.startsWith("// region Example\n") && it.text.endsWith("// endregion") })
        assertTrue(Fold("// ...", "// First line\n// Second line") in folds)
        assertTrue(Fold("/**...*/", "/**\n * Documentation\n */") in folds)
        assertEquals(3, folds.count { it.placeholder == "{...}" })
        assertEquals(
            listOf("return 0;", "if (true)", "#ifdef DEBUG", "return 2;"),
            folds.filter { it.placeholder == " ..." }.map { it.text.trimStart().lineSequence().first() },
        )
        val editor = fixture.editor
        val firstArm = editor.foldingModel.allFoldRegions.single {
            editor.document.getText(TextRange(it.startOffset, it.endOffset)).trim() == "return 0;"
        }
        assertEquals('\n', editor.document.charsSequence[firstArm.startOffset])
        assertEquals('\n', editor.document.charsSequence[firstArm.endOffset])
        assertTrue(firstArm.isExpanded)
        editor.foldingModel.runBatchFoldingOperation { firstArm.isExpanded = false }
        assertFalse(firstArm.isExpanded)
    }

    @Test
    fun ignoresBracesInStringsMacrosAndOtherBranchesAndSupportsEditorFoldComments() = withEditor("""
        // <editor-fold desc="Examples">
        int valid()
        {
            let message = R"raw(an embedded "quote"
            {
            #if FAKE
            })raw";
            // trailing backslash \
            } ignored by the lexer;
            #define BRACES \
                } {
            return 0;
        }
        #if A
        {
        #else
        }
        #endif
        #if 1
        #endif
        // </editor-fold>
    """) { fixture ->
        val folds = folds(fixture)
        assertEquals(1, folds.count { it.placeholder == "{...}" })
        assertEquals(listOf("{", "}"), folds.filter { it.placeholder == " ..." }.map { it.text.trim() })
        assertTrue(folds.any { it.placeholder == "Examples" })
    }

    @Test
    fun keepsMarkersFromOtherProvidersOutOfLanguageFolds() = withEditor("""
        // region Example
        // endregion
        // First line
        // Second line
        // <editor-fold desc="Unmatched">
        // Third line
        // Fourth line
        // </editor-fold>
        // Fifth line
        // Sixth line
    """) { fixture ->
        assertEquals(
            listOf(
                Fold("Example", "// region Example\n// endregion"),
                Fold("// ...", "// First line\n// Second line"),
                Fold("// ...", "// Third line\n// Fourth line"),
                Fold("// ...", "// Fifth line\n// Sixth line"),
            ),
            folds(fixture),
        )
    }

    private fun withEditor(source: String, test: (CodeInsightTestFixture) -> Unit) = runInEdtAndWait {
        val fixture = NativeServerSupport.isolatedFixture("SlangFolding")
        fixture.setUp()
        try {
            NativeServerSupport.disable(fixture.project)
            fixture.configureByText("folding.slang", source.trimIndent())
            test(fixture)
        } finally {
            fixture.tearDown()
        }
    }

    private fun folds(fixture: CodeInsightTestFixture): List<Fold> {
        val editor = fixture.editor
        CodeFoldingManager.getInstance(fixture.project).updateFoldRegions(editor)
        val text = editor.document.text
        return editor.foldingModel.allFoldRegions.sortedBy { it.startOffset }.map {
            Fold(it.placeholderText, text.substring(it.startOffset, it.endOffset))
        }
    }

    private data class Fold(val placeholder: String, val text: String)
}
