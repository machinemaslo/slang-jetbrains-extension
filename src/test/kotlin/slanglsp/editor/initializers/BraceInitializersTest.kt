package slanglsp.editor.initializers

import com.intellij.codeInsight.hints.declarative.HintFontSize
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.PresentationTreeBuilder
import com.intellij.lang.parameterInfo.CreateParameterInfoContext
import com.intellij.lang.parameterInfo.ParameterInfoUIContext
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.impl.DocumentMarkupModel
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.runInEdtAndWait
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.editor.documentation.CallParameterInfo
import slanglsp.highlighting.SyntaxColors

internal class BraceInitializersTest {
    @Test
    fun showsNativeParameterInfoAndMovesTheActiveFieldPastNestedCommas() {
        val fixture = NativeServerSupport.isolatedFixture("SlangInitializerPopup")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = """
                    struct Material
                    {
                        float roughness;
                        static const float scale = 2.0;
                        float Metallic;
                        float helper() { return 1.0; }
                    }
                    float combine(float x, float y) { return x * y; }
                    void evaluate() { Material material = {combine(0.5, 0.5), 0.75}; }
                """.trimIndent()
                val file = fixture.configureByText("material.slang", source)
                val model = DocumentMarkupModel.forDocument(fixture.editor.document, file.project, true)
                for (field in listOf("roughness", "Metallic")) {
                    val start = source.indexOf(field)
                    model.addRangeHighlighter(
                        SyntaxColors.CONSTANT, start, start + field.length,
                        HighlighterLayer.ADDITIONAL_SYNTAX, HighlighterTargetArea.EXACT_RANGE,
                    )
                }
                val opening = source.indexOf("{combine")
                val second = source.indexOf("0.75")
                var items = emptyArray<Any>()
                var hintOffset: Int? = null
                val create = proxy<CreateParameterInfoContext> { method, args ->
                    when (method) {
                        "getFile" -> file
                        "getProject" -> file.project
                        "getEditor" -> fixture.editor
                        "getOffset" -> opening + 1
                        "getParameterListStart" -> opening
                        "getItemsToShow" -> items
                        "setItemsToShow" -> {
                            items = (args!![0] as Array<*>).filterNotNull().toTypedArray()
                            null
                        }
                        "showHint" -> {
                            hintOffset = args!![1] as Int
                            null
                        }
                        else -> error(method)
                    }
                }
                val handler = CallParameterInfo()
                val owner = checkNotNull(handler.findElementForParameterInfo(create))
                val item = items.single() as CallParameterInfo.Item
                handler.showParameterInfo(owner, create)
                assertEquals(opening, hintOffset)
                assertHighlightedField(handler, item, "roughness", SyntaxColors.CONSTANT)
                val colored = item.state.presentation.signatures.single().coloredParameters

                val update = proxy<UpdateParameterInfoContext> { method, _ ->
                    when (method) {
                        "getFile" -> file
                        "getProject" -> file.project
                        "getEditor" -> fixture.editor
                        "getOffset" -> second
                        "getObjectsToView" -> items
                        "getParameterListStart" -> opening
                        else -> error(method)
                    }
                }
                assertNotNull(handler.findElementForUpdatingParameterInfo(update))
                assertHighlightedField(handler, item, "Metallic", SyntaxColors.CONSTANT)
                assertSame(colored, item.state.presentation.signatures.single().coloredParameters)
                assertNull(BraceInitializers.slotAt(file, source.indexOf("0.5,") + 4))
                assertNull(BraceInitializers.slotAt(file, source.indexOf("}; }") + 1))
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun resolvesImportedStructFieldsInsideAnEmptyInitializer() {
        val fixture = NativeServerSupport.isolatedFixture("SlangImportedInitializer")
        runInEdtAndWait { fixture.setUp() }
        try {
            val source = "import materials;\nvoid evaluate() { PlaygroundMaterial some = ; }\n"
            val opening = source.indexOf(';', source.indexOf('='))
            lateinit var file: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject(
                        "materials.slang",
                        "module materials;\npublic struct PlaygroundMaterial { public float roughness; public float metallic; }\n",
                    )
                    file = fixture.addFileToProject("consumer.slang", source)
                    file.virtualFile.parent.path
                }
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                editor = fixture.editor
                editor.caretModel.moveToOffset(opening)
                fixture.type('{')
                PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
                assertEquals("{}", editor.document.text.substring(opening, opening + 2))
                assertEquals(opening + 1, editor.caretModel.offset)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            runReadActionBlocking {
                val slot = checkNotNull(BraceInitializers.slotAt(file, opening + 1))
                assertNull(BraceInitializers.localFields(file, slot))
                var items = emptyArray<Any>()
                val create = proxy<CreateParameterInfoContext> { method, args ->
                    when (method) {
                        "getFile" -> file
                        "getProject" -> file.project
                        "getEditor" -> editor
                        "getOffset" -> opening + 1
                        "setItemsToShow" -> {
                            items = (args!![0] as Array<*>).filterNotNull().toTypedArray()
                            null
                        }
                        else -> error(method)
                    }
                }
                val handler = CallParameterInfo()
                assertNotNull(handler.findElementForParameterInfo(create))
                assertHighlightedField(handler, items.single() as CallParameterInfo.Item, "roughness")
                assertNull(BraceInitializers.slotAt(file, opening + 2))
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun showsFieldHelpForABareInitializerPassedToAnImportedFunction() {
        val fixture = NativeServerSupport.isolatedFixture("SlangArgumentInitializer")
        runInEdtAndWait { fixture.setUp() }
        try {
            val source = """
                import materials;
                struct DifferentMaterial { float value; }
                float ambiguous(PlaygroundMaterial mat) { return 1; }
                float ambiguous(DifferentMaterial mat) { return 2; }
                void evaluate() {
                    materialWeightSingle();
                    materialWeight(2, {min(0.5, 0.25), 0.75});
                    ambiguous({});
                }
            """.trimIndent()
            val empty = source.indexOf("materialWeightSingle();") + "materialWeightSingle(".length
            lateinit var file: PsiFile
            lateinit var library: PsiFile
            lateinit var editor: Editor
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    library = fixture.addFileToProject(
                        "materials.slang",
                        """
                        module materials;
                        public struct PlaygroundMaterial { public float roughness; public float metallic; }
                        public float materialWeight(float factor, PlaygroundMaterial mat) { return factor * mat.roughness; }
                        public func materialWeightSingle(mat : PlaygroundMaterial) -> float { return mat.roughness; }
                        """.trimIndent(),
                    )
                    file = fixture.addFileToProject("consumer.slang", source)
                    file.virtualFile.parent.path
                }
                fixture.configureFromExistingVirtualFile(file.virtualFile)
                editor = fixture.editor
                editor.caretModel.moveToOffset(empty)
                fixture.type('{')
                PsiDocumentManager.getInstance(fixture.project).commitDocument(editor.document)
                assertEquals("{}", editor.document.text.substring(empty, empty + 2))
                assertEquals(empty + 1, editor.caretModel.offset)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            val handler = CallParameterInfo()
            val text = runReadActionBlocking { editor.document.text }
            fun itemAt(opening: Int): CallParameterInfo.Item? =
                runReadActionBlocking {
                    var items = emptyArray<Any>()
                    var anchor: Int? = null
                    val context = proxy<CreateParameterInfoContext> { method, args ->
                        when (method) {
                            "getFile" -> file
                            "getProject" -> file.project
                            "getEditor" -> editor
                            "getOffset" -> opening + 1
                            "getItemsToShow" -> items
                            "setItemsToShow" -> {
                                items = (args!![0] as Array<*>).filterNotNull().toTypedArray()
                                null
                            }
                            "showHint" -> {
                                anchor = args!![1] as Int
                                null
                            }
                            else -> error(method)
                        }
                    }
                    val owner = handler.findElementForParameterInfo(context) ?: return@runReadActionBlocking null
                    handler.showParameterInfo(owner, context)
                    assertEquals(opening, anchor)
                    items.single() as CallParameterInfo.Item
                }

            // Live symbols for the consumer don't guarantee that the closed module's snapshot is ready.
            fun awaitItem(opening: Int) = checkNotNull(NativeServerSupport.awaitResult { itemAt(opening) }) {
                "No parameter info for imported initializer at offset $opening in $text"
            }

            val first = awaitItem(empty)
            val filled = text.indexOf("{min")
            val item = awaitItem(filled)
            runReadActionBlocking {
                assertHighlightedField(handler, first, "roughness")
                val update = proxy<UpdateParameterInfoContext> { method, _ ->
                    when (method) {
                        "getFile" -> file
                        "getProject" -> file.project
                        "getEditor" -> editor
                        "getOffset" -> text.indexOf("0.75")
                        "getObjectsToView" -> arrayOf(item)
                        "getParameterListStart" -> filled
                        else -> error(method)
                    }
                }
                assertNotNull(handler.findElementForUpdatingParameterInfo(update))
                assertHighlightedField(handler, item, "metallic")
            }
            assertNull(itemAt(text.indexOf("ambiguous({") + "ambiguous(".length))
            runInEdtAndWait {
                assertFalse(FileEditorManager.getInstance(fixture.project).isFileOpen(library.virtualFile))
            }
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun addsFieldLabelsWithoutDotsOrChangesToTheSource() {
        val fixture = NativeServerSupport.isolatedFixture("SlangInitializerInlays")
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                val source = """
                    struct Material { float roughness; float metallic; }
                    struct Custom { float result; __init(float value) { this.result = value; } }
                    void evaluate()
                    {
                        let material : Material = { /* start */ 0.25, 0.75 };
                        Custom custom = {1.5};
                        float values[2] = {1.0, 2.0};
                        Material alreadyClear = {roughness, /* metallic = */ 0.625};
                        Material unfinished = {0.125}
                    }
                """.trimIndent()
                val file = fixture.configureByText("material.slang", source)
                val hints = mutableListOf<Pair<Int, String>>()
                val sink = proxy<InlayTreeSink> { method, args ->
                    check(method == "addPresentation")
                    val offset = (args!![0] as InlineInlayPosition).offset
                    val format = args.filterIsInstance<HintFormat>().single()
                    assertEquals(HintFontSize.ABitSmallerThanInEditor, format.fontSize)
                    val tree = proxy<PresentationTreeBuilder> { operation, content ->
                        check(operation == "text")
                        hints.add(offset to (content!![0] as String))
                        null
                    }
                    @Suppress("UNCHECKED_CAST")
                    (args.last() as (PresentationTreeBuilder) -> Unit)(tree)
                    null
                }
                InitializerInlayHints().createCollector(file, fixture.editor).collectHintsForFile(file, sink)
                assertEquals(
                    listOf(
                        source.indexOf("0.25") to "roughness:",
                        source.indexOf("0.75") to "metallic:",
                        source.indexOf("0.125") to "roughness:",
                    ),
                    hints,
                )

                fixture.doHighlighting()
                val offsets = fixture.editor.inlayModel.getInlineElementsInRange(0, source.length).map { it.offset }
                assertEquals(hints.map { it.first }, offsets)
                assertEquals(source, fixture.editor.document.text)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun assertHighlightedField(
        handler: CallParameterInfo, item: CallParameterInfo.Item, field: String, key: TextAttributesKey = SyntaxColors.VARIABLE,
    ) {
        var html = ""
        val presentation = proxy<ParameterInfoUIContext> { method, args ->
            check(method == "setupRawUIComponentPresentation")
            html = args!![0] as String
            null
        }
        handler.updateUI(item, presentation)
        val fields = html.split(", ")
        assertEquals(2, fields.size, html)
        val scheme = EditorColorsManager.getInstance().globalScheme
        val attributes = checkNotNull(scheme.getAttributes(key))
        val expectedName = HtmlSyntaxInfoUtil.appendStyledSpan(StringBuilder(), attributes, field, 1f).toString()
        val active = fields.single { it.startsWith("<b>") && it.endsWith("</b>") }
        assertTrue(active.contains(expectedName), html)
        val type = checkNotNull(scheme.getAttributes(SyntaxColors.TYPE_NAME))
        val expectedType = HtmlSyntaxInfoUtil.appendStyledSpan(StringBuilder(), type, "float", 1f).toString()
        assertTrue(fields.all { it.contains("$expectedType&#32;") }, html)
        assertTrue(fields.first().contains("{"), html)
        assertTrue(fields.last().contains("}"), html)
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<Any?>?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args)
        } as T
}
