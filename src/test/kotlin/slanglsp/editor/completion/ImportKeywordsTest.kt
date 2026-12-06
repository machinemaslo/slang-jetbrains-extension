package slanglsp.editor.completion

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import slanglsp.editor.NativeServerSupport

internal class ImportKeywordsTest {
    @Test
    fun updatesBothKeywordListsAfterOverlappingAndDisjointEdits() {
        val fixture = NativeServerSupport.isolatedFixture("SlangImportKeywordEdits")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val tracker = service<ImportKeywords>()
                val document = EditorFactory.getInstance().createDocument(
                    "im_porX first;\nmod_ule main;\n" + "// import module\n".repeat(1024),
                )
                fun offsets() = tracker.offsets(document, document.immutableCharSequence)
                val initial = offsets()
                val original = document.text

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    fun replace(old: String, new: String) {
                        val offset = document.text.indexOf(old)
                        document.replaceString(offset, offset + old.length, new)
                    }

                    replace("porX", "port")
                    replace("im_port", "import")
                    replace("mod_ule", "module")
                    document.insertString(0, "module new;\n")
                }

                fun hits(text: String, keyword: String) = Regex(keyword).findAll(text).map { it.range.first }.toList()

                val updated = offsets()
                assertEquals(hits(document.text, "import"), updated.imports)
                assertEquals(hits(document.text, "module"), updated.modules)
                assertEquals(hits(original, "import"), initial.imports)
                assertEquals(hits(original, "module"), initial.modules)

                WriteCommandAction.runWriteCommandAction(fixture.project) {
                    document.insertString(document.textLength, "impo")
                    document.insertString(document.textLength, "rt second;")
                    document.deleteString(0, "module new;\n".length)
                }
                val changed = offsets()
                assertEquals(hits(document.text, "import"), changed.imports)
                assertEquals(hits(document.text, "module"), changed.modules)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
