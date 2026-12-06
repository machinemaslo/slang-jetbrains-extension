package slanglsp.editor.typing

import com.intellij.application.options.CodeStyle
import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.codeInsight.editorActions.SmartBackspaceMode
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.highlighter.HighlighterIterator
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider.Companion.getInstance
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.psi.codeStyle.CodeStyleSettingsManager
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.copyText
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLanguage
import slanglsp.useTemporarySettings

internal class IndentationTest {
    @Test
    fun reusesComparisonCheckpointsUntilTheirGenericClassificationChanges() = runInEdtAndWait {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createCodeInsightFixture(
            factory.createLightFixtureBuilder("ComparisonIndentation").getFixture(), TempDirTestFixtureImpl(),
        )
        fixture.setUp()
        try {
            val settings = CodeStyle.createTestSettings()
            val indent = settings.getIndentOptions(SlangFileType)
            indent.INDENT_SIZE = 4
            indent.CONTINUATION_INDENT_SIZE = 8
            indent.USE_TAB_CHARACTER = false
            CodeStyleSettingsManager.getInstance(fixture.project).useTemporarySettings(settings)

            val comparisons = "    bool less = left < right;\n".repeat(80)
            val file = fixture.configureByText("comparisons.slang", "void work() {\n$comparisons    lookup<value;\n\n}\n")
            val editor = fixture.editor as EditorEx
            val document = editor.document
            val line = document.lineCount - 3
            val delegate = EditorHighlighterFactory.getInstance().createEditorHighlighter(fixture.project, file.virtualFile)
            var retreats = 0
            editor.highlighter = object : EditorHighlighter by delegate {
                override fun setText(text: CharSequence) = delegate.setText(text)

                override fun setColorScheme(scheme: EditorColorsScheme) = delegate.setColorScheme(scheme)

                override fun beforeDocumentChange(event: DocumentEvent) = delegate.beforeDocumentChange(event)

                override fun documentChanged(event: DocumentEvent) = delegate.documentChanged(event)

                override fun bulkUpdateStarting(document: Document) = delegate.bulkUpdateStarting(document)

                override fun bulkUpdateFinished(document: Document) = delegate.bulkUpdateFinished(document)

                @Suppress("JavaDefaultMethodsNotOverriddenByDelegation") // The scan does not use highlighting attributes.
                override fun createIterator(startOffset: Int): HighlighterIterator {
                    val iterator = delegate.createIterator(startOffset)
                    return object : HighlighterIterator by iterator {
                        override fun retreat() {
                            retreats++
                            iterator.retreat()
                        }
                    }
                }
            }

            val provider = EditorIndentProvider()
            fun indentLine() = provider.getLineIndent(
                fixture.project, editor, SlangLanguage.INSTANCE, document.getLineStartOffset(line),
            )

            Assertions.assertEquals("    ", indentLine())
            retreats = 0
            Assertions.assertEquals("    ", indentLine())
            Assertions.assertTrue(retreats < 16, "The next lookup should use the nearby checkpoint")

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.insertString(document.getLineStartOffset(line), " ")
            }
            retreats = 0
            Assertions.assertEquals("    ", indentLine())
            Assertions.assertTrue(retreats < 16, "A whitespace edit after the checkpoint leaves its syntax current")

            WriteCommandAction.runWriteCommandAction(fixture.project) {
                document.insertString(document.textLength, "func lookup<T>() {}\n")
            }
            Assertions.assertEquals("            ", indentLine(), "A later declaration can turn an operator into a generic opener")
        } finally {
            CodeStyleSettingsManager.getInstance(fixture.project).dropTemporarySettings()
            fixture.tearDown()
        }
    }

    @Test
    @Throws(Exception::class)
    fun nativeBackspaceAndEnterUseSlangIndentation() {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture =
            factory.createCodeInsightFixture(
                factory.createLightFixtureBuilder("IndentationTest").getFixture(), TempDirTestFixtureImpl())
        runInEdtAndWait { fixture.setUp() }

        try {
            runInEdtAndWait {
                val settings = CodeInsightSettings.getInstance()
                val oldMode = settings.backspaceMode
                val oldPairBrackets = settings.AUTOINSERT_PAIR_BRACKET
                val oldPairQuotes = settings.AUTOINSERT_PAIR_QUOTE
                val oldSmartIndent = settings.SMART_INDENT_ON_ENTER
                val oldCloseComment = settings.CLOSE_COMMENT_ON_ENTER
                val oldSurround = settings.SURROUND_SELECTION_ON_QUOTE_TYPED
                val oldTabOut = settings.TAB_EXITS_BRACKETS_AND_QUOTES
                val oldInsertBrace = settings.INSERT_BRACE_ON_ENTER
                val oldReformatBrace = settings.REFORMAT_BLOCK_ON_RBRACE
                val oldPaste = settings.REFORMAT_ON_PASTE

                val style = CodeStyle.createTestSettings()
                style.copyFrom(CodeStyle.getSettings(fixture.project))
                CodeStyleSettingsManager.getInstance(fixture.project).useTemporarySettings(style)

                val options = style.getIndentOptions(SlangFileType)
                options.INDENT_SIZE = 4
                options.CONTINUATION_INDENT_SIZE = 8
                options.TAB_SIZE = 4
                options.USE_TAB_CHARACTER = false
                try {
                    settings.AUTOINSERT_PAIR_BRACKET = true
                    settings.AUTOINSERT_PAIR_QUOTE = true
                    settings.SMART_INDENT_ON_ENTER = true
                    settings.CLOSE_COMMENT_ON_ENTER = true
                    settings.SURROUND_SELECTION_ON_QUOTE_TYPED = true
                    settings.TAB_EXITS_BRACKETS_AND_QUOTES = true
                    settings.INSERT_BRACE_ON_ENTER = true
                    settings.REFORMAT_BLOCK_ON_RBRACE = true
                    settings.backspaceMode = SmartBackspaceMode.AUTOINDENT
                    backspace(fixture, "void f()\n    <caret>{}", "void f()\n<caret>{}")
                    backspace(fixture, "void f()\n<caret>{}", "void f() <caret>{}")
                    backspace(
                        fixture,
                        "void f() {\n    object\n        <caret>.call();\n}",
                        "void f() {\n    object<caret>.call();\n}")
                    backspace(fixture, "void f() {\n        <caret>work();\n}", "void f() {\n    <caret>work();\n}")
                    backspace(fixture, "void f() {\n    <caret>work();\n}", "void f() { <caret>work();\n}")
                    backspace(fixture, "call(\n        <caret>value);", "call(<caret>value);")
                    backspace(
                        fixture,
                        "void f() {\n    call(\n            <caret>value);\n}",
                        "void f() {\n    call(<caret>value);\n}")
                    backspace(fixture, "void f() {\n    work();\n    <caret>}", "void f() {\n    work();\n<caret>}")
                    backspace(fixture, "void f() {\n    \n    <caret>work();\n}", "void f() {\n    <caret>work();\n}")
                    backspace(
                        fixture,
                        "void f() {\n    if (ready)\n        <caret>work();\n}",
                        "void f() {\n    if (ready) <caret>work();\n}")
                    backspace(
                        fixture,
                        "void f() {\n    string s = \"{\";\n        <caret>work();\n}",
                        "void f() {\n    string s = \"{\";\n    <caret>work();\n}")
                    backspace(fixture, "    <caret>value;", "<caret>value;")
                    backspace(fixture, "// comment\n    <caret>value;", "// comment\n   <caret>value;")
                    backspace(fixture, "/* comment\n    <caret>text\n*/", "/* comment\n   <caret>text\n*/")
                    backspace(fixture, "#define VALUE 1\n    <caret>value;", "#define VALUE 1\n   <caret>value;")
                    backspace(
                        fixture, "void f() {\n    <selection>work</selection>();\n}", "void f() {\n    <caret>();\n}")
                    backspace(
                        fixture,
                        "void f() {\n        <caret>a();\n        <caret>b();\n}",
                        "void f() {\n    <caret>a();\n    <caret>b();\n}")

                    options.USE_TAB_CHARACTER = true
                    backspace(fixture, "void f() {\n\t\t<caret>work();\n}", "void f() {\n\t<caret>work();\n}")
                    backspace(fixture, "void f() {\n\t<caret>work();\n}", "void f() { <caret>work();\n}")
                    options.USE_TAB_CHARACTER = false

                    val body = "        work();\n".repeat(80)
                    fixture.configureByText("test.slang", "switch (value) {\n    case 1:\n$body<caret>\n}")
                    val editor = fixture.editor
                    val document = editor.document
                    val provider = EditorIndentProvider()
                    fun indentLastLine(): String? = provider.getLineIndent(
                        fixture.project, editor, SlangLanguage.INSTANCE,
                        document.getLineStartOffset(document.lineCount - 2),
                    )
                    Assertions.assertEquals("        ", indentLastLine())
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.insertString(editor.caretModel.offset, "        work();\n")
                    }
                    Assertions.assertEquals("        ", indentLastLine())
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        document.deleteString(document.getLineStartOffset(1), document.getLineStartOffset(2))
                    }
                    Assertions.assertEquals("    ", indentLastLine())

                    settings.backspaceMode = SmartBackspaceMode.INDENT
                    backspace(fixture, "void f() {\n    <caret>work();\n}", "void f() {\n<caret>work();\n}")

                    settings.backspaceMode = SmartBackspaceMode.OFF
                    backspace(fixture, "void f() {\n    <caret>work();\n}", "void f() {\n   <caret>work();\n}")
                    backspace(fixture, "void f() {\n\t<caret>work();\n}", "void f() {\n<caret>work();\n}")

                    fixture.configureByText("test.slang", "void f() {<caret>")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("void f() {\n    <caret>\n}")

                    fixture.configureByText("test.slang", "call(<caret>")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("call(\n        <caret>")

                    fixture.configureByText("test.slang", "void text() {<caret>}")
                    fixture.type("return")
                    fixture.checkResult("void text() {return<caret>}")
                    fixture.type(';')
                    fixture.checkResult("void text() {return;<caret>}")

                    fixture.configureByText("test.slang", "void text() {<caret>}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.type("return;")
                    fixture.checkResult("void text() {\n    return;<caret>\n}")

                    fixture.configureByText("test.slang", "void text() {<caret> return;\n}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("void text() {\n    <caret>return;\n}")

                    fixture.configureByText("test.slang", "void text() {\n    if (true) {<caret>}\n}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("void text() {\n    if (true) {\n        <caret>\n    }\n}")

                    fixture.configureByText("test.slang", "void text() { return;<caret>}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("void text() {\n    return;<caret>\n}")

                    enter(
                        fixture,
                        "void f() {\n    if (ready)<caret>\n}",
                        "void f() {\n    if (ready)\n        <caret>\n}")
                    enter(
                        fixture,
                        "void f() {\n    if (ready)\n        work();<caret>\n}",
                        "void f() {\n    if (ready)\n        work();\n    <caret>\n}")
                    enter(
                        fixture,
                        "void f() {\n    switch (x) {\n        case 1:<caret>\n    }\n}",
                        "void f() {\n    switch (x) {\n        case 1:\n            <caret>\n    }\n}")
                    enter(
                        fixture, "void f() {\n    value =<caret>\n}", "void f() {\n    value =\n            <caret>\n}")
                    enter(fixture, "/**<caret>", "/**\n * <caret>\n */")
                    enter(fixture, "    /// Description<caret>", "    /// Description\n    /// <caret>")
                    enter(fixture, "void f() {return;<caret>}", "void f() {\n    return;<caret>\n}")
                    enter(fixture, "void f() { return;<caret>   }", "void f() {\n    return;<caret>\n}")
                    enter(fixture, "void f() { <caret>return; }", "void f() {\n    <caret>return;\n}")
                    enter(fixture, "void f() {<caret>return;}", "void f() {\n    <caret>return;\n}")
                    fixture.configureByText("test.slang", "<caret>")
                    fixture.type("void test() {return;")
                    fixture.checkResult("void test() {return;<caret>}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    fixture.checkResult("void test() {\n    return;<caret>\n}")
                    enter(fixture, "void f() {a();<caret>b();}", "void f() {\n    a();\n    <caret>b();\n}")
                    enter(
                        fixture,
                        "void f() {\n    while (\n        ready)<caret>\n}",
                        "void f() {\n    while (\n        ready)\n        <caret>\n}")

                    options.USE_TAB_CHARACTER = true
                    enter(fixture, "void f() {return;<caret>}", "void f() {\n\treturn;<caret>\n}")
                    options.USE_TAB_CHARACTER = false

                    fixture.configureByText("test.slang", "void f() {\n        return;\n    <caret>}")
                    fixture.type('}')
                    fixture.checkResult("void f() {\n    return;\n}<caret>")

                    val block = """
                        void f() {
                         if (ready) {
                          Optional<
                          vector<float, 4>
                          > value;
                        #define KEEP 1
                         string text = "}";
                          if (ready)
                          work();
                         }
                         }
                    """.trimIndent()
                    fixture.configureByText("test.slang", block)
                    val sequential = fixture.editor
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        for (line in 1 until sequential.document.lineCount) {
                            EditorIndent.adjustLine(fixture.project, sequential, line)
                        }
                    }
                    val expected = sequential.document.text
                    fixture.configureByText("test.slang", block)
                    val batch = fixture.editor
                    WriteCommandAction.runWriteCommandAction(fixture.project) {
                        EditorIndent.adjustLines(fixture.project, batch, 1 until batch.document.lineCount)
                    }
                    Assertions.assertEquals(expected, batch.document.text)
                    Assertions.assertTrue("        Optional<\n                vector<float, 4>\n        > value;" in expected)
                    Assertions.assertTrue("#define KEEP 1\n string text" in expected)

                    fixture.configureByText(
                        "test.slang",
                        "void f() {\n    switch (x) {\n        case 1:\n            break;\n            case 2<caret>\n    }\n}")
                    fixture.type(':')
                    fixture.checkResult(
                        "void f() {\n    switch (x) {\n        case 1:\n            break;\n        case 2:<caret>\n    }\n}")

                    fixture.configureByText("test.slang", "void f() {return;<caret>}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
                    val undo = UndoManager.getInstance(fixture.project)
                    val textEditor = getInstance().getTextEditor(fixture.editor)
                    undo.undo(textEditor)
                    fixture.checkResult("void f() {return;<caret>}")
                    undo.redo(textEditor)
                    fixture.checkResult("void f() {\n    return;<caret>\n}")

                    fixture.configureByText("test.slang", "<caret>")
                    fixture.type("/*")
                    fixture.checkResult("/*<caret>*/")

                    fixture.configureByText("test.slang", "<selection>value</selection>")
                    fixture.type('(')
                    fixture.checkResult("(<selection>value</selection>)")

                    fixture.configureByText("test.slang", "<selection>value</selection>")
                    fixture.type('"')
                    fixture.checkResult("\"<selection>value</selection>\"")

                    settings.REFORMAT_ON_PASTE = CodeInsightSettings.INDENT_EACH_LINE
                    fixture.configureByText("test.slang", "void f() {\n<caret>\n}")
                    CopyPasteManager.getInstance().copyText("if (ready) {\nwork();\n}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_PASTE)
                    Assertions.assertEquals(
                        "void f() {\n    if (ready) {\n        work();\n    }\n}", fixture.editor.document.text)
                    fixture.checkResult("void f() {\n    if (ready) {\n        work();\n    }<caret>\n}")

                    settings.REFORMAT_ON_PASTE = CodeInsightSettings.INDENT_BLOCK
                    fixture.configureByText("test.slang", "void f() {\n<caret>\n}")
                    CopyPasteManager.getInstance().copyText("if (ready) {\n  work();\n}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_PASTE)
                    fixture.checkResult("void f() {\n    if (ready) {\n      work();\n    }<caret>\n}")

                    settings.REFORMAT_ON_PASTE = CodeInsightSettings.NO_REFORMAT
                    fixture.configureByText("test.slang", "void f() {\n<caret>\n}")
                    fixture.performEditorAction(IdeActions.ACTION_EDITOR_PASTE)
                    fixture.checkResult("void f() {\nif (ready) {\n  work();\n}<caret>\n}")

                    enter(
                        fixture,
                        "void a() {return;<caret>}\nvoid b() {return;<caret>}",
                        "void a() {\n    return;<caret>\n}\nvoid b() {\n    return;<caret>\n}")

                    fixture.configureByText("test.slang", "string s = \"a\\<caret>\";")
                    fixture.type('"')
                    fixture.checkResult("string s = \"a\\\"<caret>\";")

                    fixture.configureByText("test.slang", "// <caret>")
                    fixture.type('"')
                    fixture.checkResult("// \"<caret>")

                    settings.SMART_INDENT_ON_ENTER = false
                    enter(fixture, "void f() {return;<caret>}", "void f() {return;\n<caret>}")
                    settings.SMART_INDENT_ON_ENTER = true

                    for (pair in arrayOf("{}", "()", "[]", "\"\"", "''")) {
                        fixture.configureByText("test.slang", "<caret>")
                        fixture.type(pair[0])
                        fixture.checkResult(pair[0].toString() + "<caret>" + pair[1])
                        fixture.performEditorAction(IdeActions.ACTION_EDITOR_BACKSPACE)
                        fixture.checkResult("<caret>")

                        fixture.type(pair[0])
                        fixture.type(pair[1])
                        fixture.checkResult("$pair<caret>")

                        fixture.configureByText("test.slang", "<caret>")
                        fixture.type(pair[0])
                        fixture.performEditorAction(IdeActions.ACTION_BRACE_OR_QUOTE_OUT)
                        fixture.checkResult("$pair<caret>")
                    }

                    fixture.configureByText("test.slang", "// <caret>")
                    fixture.type('(')
                    fixture.checkResult("// (<caret>")

                    fixture.configureByText("test.slang", "string s = \"<caret>\";")
                    fixture.type('[')
                    fixture.checkResult("string s = \"[<caret>\";")

                    settings.AUTOINSERT_PAIR_BRACKET = false
                    fixture.configureByText("test.slang", "<caret>")
                    fixture.type('(')
                    fixture.checkResult("(<caret>")
                    settings.AUTOINSERT_PAIR_QUOTE = false
                    fixture.configureByText("test.slang", "<caret>")
                    fixture.type('"')
                    fixture.checkResult("\"<caret>")
                } finally {
                    settings.REFORMAT_BLOCK_ON_RBRACE = oldReformatBrace
                    settings.INSERT_BRACE_ON_ENTER = oldInsertBrace
                    settings.TAB_EXITS_BRACKETS_AND_QUOTES = oldTabOut
                    settings.REFORMAT_ON_PASTE = oldPaste
                    settings.SURROUND_SELECTION_ON_QUOTE_TYPED = oldSurround
                    settings.CLOSE_COMMENT_ON_ENTER = oldCloseComment
                    settings.SMART_INDENT_ON_ENTER = oldSmartIndent
                    settings.AUTOINSERT_PAIR_QUOTE = oldPairQuotes
                    settings.AUTOINSERT_PAIR_BRACKET = oldPairBrackets
                    settings.backspaceMode = oldMode
                    CodeStyleSettingsManager.getInstance(fixture.project).dropTemporarySettings()
                }
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    companion object {
        private fun backspace(fixture: CodeInsightTestFixture, before: String, after: String) {
            fixture.configureByText("test.slang", before)
            fixture.performEditorAction(IdeActions.ACTION_EDITOR_BACKSPACE)
            fixture.checkResult(after)
        }

        private fun enter(fixture: CodeInsightTestFixture, before: String, after: String) {
            fixture.configureByText("test.slang", before)
            fixture.performEditorAction(IdeActions.ACTION_EDITOR_ENTER)
            Assertions.assertEquals(after.replace("<caret>", ""), fixture.editor.document.text)
            fixture.checkResult(after)
        }
    }
}
