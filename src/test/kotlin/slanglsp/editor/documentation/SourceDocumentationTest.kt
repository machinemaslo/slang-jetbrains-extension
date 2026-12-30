package slanglsp.editor.documentation

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import slanglsp.SlangBundle
import slanglsp.TestDependencies
import slanglsp.editor.NativeServerSupport
import slanglsp.highlighting.SyntaxColors
import slanglsp.highlighting.sourceColors
import slanglsp.highlighting.syntaxHtml
import slanglsp.server.nativeclient.runningSlangClient

internal class SourceDocumentationTest {
    private fun assertFileBadge(file: PsiFile, offset: Int, html: String) {
        val rendered = runReadActionBlocking {
            assertEquals(1, NativeDocumentationTargetProvider().documentationTargets(file, offset).size)
            html + documentationFooter(file.name)
        }
        assertTrue("<code>${file.name}</code>" in rendered, rendered)
        assertFalse(html.contains("<div class=\"bottom\">"), html)
    }

    @Test
    fun showsDerivativeSignaturesDescriptionsAndFunctionColors() {
        val fixture = NativeServerSupport.isolatedFixture("SlangDerivativeDocumentation")
        val source = """
            [Differentiable]
            float squaredLength(float2 position) { return dot(position, position); }

            [ForwardDerivativeOf(squaredLength)]
            DifferentialPair<float> forwardSquaredLength(DifferentialPair<float2> position)
            {
                return diffPair(squaredLength(position.p), 2.0 * dot(position.p, position.d));
            }

            void kernel() {}

            float2 gradient(float2 position)
            {
                let forward = fwd_diff(squaredLength)(diffPair(position, float2(1.0, 0.0)));
                var backward = diffPair(position);
                bwd_diff(squaredLength)(backward, 1.0);
                __bwd_diff(squaredLength)(backward, 1.0);
                __dispatch_kernel(kernel, uint3(1), uint3(1));
                return float2(forward.d, backward.d.y);
            }
        """.trimIndent()
        lateinit var file: PsiFile
        runInEdtAndWait { fixture.setUp() }
        try {
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd())
                file = fixture.addFileToProject("autodiff.slang", source)
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            fun definition(operator: String, mode: String): String {
                val page = checkNotNull(NativeHoverDocumentation.page(file, source.indexOf(operator) + 2))
                val html = page.html
                assertFileBadge(file, source.indexOf(operator) + 2, html)
                assertTrue(html.contains(styledSpan(SyntaxColors.KEYWORD, "func")), html)
                assertTrue(html.contains(styledSpan(SyntaxColors.KEYWORD, operator)), html)
                assertEquals(SlangBundle.message("documentation.operator"), plainText(definitionLines(html).first()))
                assertTrue(html.contains(styledSpan(SyntaxColors.FUNCTION, "squaredLength")), html)
                assertTrue(plainText(html).contains("Invokes the $mode-mode derivative of a differentiable function."), html)
                assertEquals(
                    "https://docs.shader-slang.org/en/latest/auto-diff-tutorial-1.html#$mode-mode-differentiation",
                    page.externalUrl,
                )
                return definitionLines(html).joinToString(" ", transform = ::plainText).also {
                    assertTrue(it.contains("$operator(squaredLength)"), it)
                }
            }

            val forward = definition("fwd_diff", "forward")
            assertTrue(forward.endsWith("-> DifferentialPair<float>"), forward)
            val backward = definition("bwd_diff", "backward")
            assertTrue(backward.contains("inout DifferentialPair"), backward)
            assertTrue(backward.contains("resultGradient: float"), backward)
            definition("__bwd_diff", "backward")

            val custom = checkNotNull(NativeHoverDocumentation.html(file, source.indexOf("forwardSquaredLength") + 2))
            assertTrue(custom.contains(styledSpan(SyntaxColors.FUNCTION, "squaredLength")), custom)

            val dispatch = checkNotNull(NativeHoverDocumentation.html(file, source.indexOf("__dispatch_kernel") + 2))
            assertTrue(dispatch.contains(styledSpan(SyntaxColors.FUNCTION, "kernel")), dispatch)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun showsSourceDeclarationForGlobalVariablesOnlyAtFileScope() {
        withVariableHovers {
            val struct = hover("MaterialConstants")
            assertTrue("<b>Size:</b>" in struct && "Size: 8" in plainText(struct), struct)
            assertTrue("<b>Alignment:</b>" in struct && "Alignment: 4" in plainText(struct), struct)
            val global = "static MaterialConstants materiall"
            checkVariable("materiall", "global variable", global)
            checkVariable("materiall", "global variable", global, last = true)
            checkVariable("foldedGlobal", "global variable", "static const int foldedGlobal = (2 + 3) * 4", value = "20", size = 4)
            checkVariable("globalSize", "global variable", "static const uint globalSize = sizeof(MaterialConstants)", value = "8", size = 4)
            checkVariable(
                "measuredTotal", "global variable", "static const uint64_t measuredTotal = uint64_t(sizeof(MaterialConstants)) * 3",
                value = "24", size = 8,
            )
            assertFalse(hover("argument").contains("global variable"))
            assertFalse(hover("localMaterial", last = true).contains("global variable"))
        }
    }

    @Test
    fun showsLocalDeclarationsAndOnlyDisplaysVerifiedConstValues() {
        withVariableHovers {
            val declaration = "const MaterialConstants material = {0.25, 0.75}"
            val value = "MaterialConstants{roughness=0.25, metallic=0.75}"
            checkVariable("material =", "local variable", declaration, value = value)
            checkVariable("material.", "local variable", declaration, last = true, value = value)
            checkVariable("localMaterial", "local variable", "MaterialConstants localMaterial = {0.5, 1.0}", last = true)
            checkVariable("folded", "local variable", "const int folded = 1 + 2", last = true, value = "3", size = 4)
            checkVariable("runtime", "local variable", "const float runtime = argument + second", last = true)
            checkVariable("localSize", "local variable", "const uint localSize = sizeof(MaterialConstants)", value = "8", size = 4)
            val expression = plainText(hover("sizeof", last = true))
            assertTrue(expression.contains("sizeof(MaterialConstants)"), expression)
            assertTrue(expression.contains("Size: 8"), expression)
            checkVariable("halfSize", "local variable", "const uint halfSize = sizeof(MaterialConstants) / 2", value = "4", size = 4)
            val wrapped = definitionLines(hover("longValue")).drop(1).map { plainText(it).trim() }
            assertTrue(wrapped.size > 2, wrapped.toString())
            assertEquals("var longValue : float = ${"argument + ".repeat(24)}second", wrapped.joinToString(" "))
            checkVariable("omittedValue", "local variable", "var omittedValue : float")
            assertFalse(hover("argument").contains("<pre>local variable<br>"))
        }
    }

    private fun withVariableHovers(verify: VariableHovers.() -> Unit) {
        val fixture = NativeServerSupport.isolatedFixture("SlangVariableDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val code = """
                struct MaterialConstants
                {
                    float roughness;
                    float metallic;
                }
                static MaterialConstants materiall;
                static const int foldedGlobal = (2 + 3) * 4;
                static const uint globalSize = sizeof(MaterialConstants);
                static const uint64_t measuredTotal = uint64_t(sizeof(MaterialConstants)) * 3;
                float evaluate(float argument, float second)
                {
                    MaterialConstants localMaterial = {0.5, 1.0};
                    const MaterialConstants material = {0.25, 0.75};
                    const int folded = 1 + 2;
                    const float runtime = argument + second;
                    const uint halfSize = sizeof(MaterialConstants) / 2;
                    const uint localSize = sizeof(MaterialConstants);
                    var longValue = ${"argument + ".repeat(24)}second;
                    var omittedValue = ${"argument + ".repeat(110)}second;
                    return runtime + folded + materiall.metallic + localMaterial.roughness + material.roughness;
                }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("variables.slang", code)
                    file.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)
            verify(VariableHovers(file, code))
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private inner class VariableHovers(private val file: PsiFile, private val code: String) {
        fun hover(name: String, last: Boolean = false): String {
            val offset = if (last) code.lastIndexOf(name) else code.indexOf(name)
            return checkNotNull(NativeHoverDocumentation.html(file, offset))
        }

        fun checkVariable(
            probe: String, title: String, signature: String, last: Boolean = false, value: String? = null, size: Int? = null,
        ) {
            val html = hover(probe, last)
            val lines = definitionLines(html)
            val (heading, declaration) = lines
            assertEquals(title, plainText(heading))
            assertEquals(signature, plainText(declaration))
            val details = lines.drop(2).map(::plainText).filter { it.isNotBlank() }
            assertEquals(listOfNotNull(value?.let { "Value: $it" }, size?.let { "Size: $it" }), details)
            val name = probe.takeWhile { it.isLetterOrDigit() || it == '_' }
            val styledName = styledSpan(SyntaxColors.VARIABLE, name)
            assertTrue(declaration.contains("<b>$styledName</b>"), html)
        }
    }

    @Test
    fun showsMemberKindAndStructOwnerAtDeclarationsAndUses() {
        val fixture = NativeServerSupport.isolatedFixture("SlangMemberDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val code = """
                public struct MaterialConstants
                {
                    /** Surface roughness. */
                    public float roughness;
                    public static float metallic = 0.5;
                    public static float someFunction() { return 1.0; }
                    private float hidden;
                    private static const float hiddenScale = 2.0;
                    public func readHidden() -> float { return hidden * hiddenScale; }
                }
                float evaluate(MaterialConstants material)
                {
                    return material.roughness + MaterialConstants.metallic + MaterialConstants.someFunction();
                }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    file = fixture.addFileToProject("members.slang", code)
                    file.virtualFile.parent.path
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            fun checkMember(offset: Int, title: String, signature: String): String {
                val html = checkNotNull(NativeHoverDocumentation.html(file, offset))
                val (heading, declaration, owner) = definitionLines(html)
                assertEquals(title, plainText(heading))
                assertEquals(signature, plainText(declaration))
                assertEquals("  in struct MaterialConstants", plainText(owner))

                val name = code.substring(offset).takeWhile { it.isLetterOrDigit() || it == '_' }
                val declarationOffset = code.indexOf(signature.substringBefore(" = ")) + signature.indexOf(name)
                val styledName = runReadActionBlocking {
                    val colors = sourceColors(file.project, file.viewProvider.document, declarationOffset, name)
                    colors.spans.syntaxHtml(colors.scheme)
                }
                assertTrue(declaration.contains("<b>$styledName</b>"), html)
                val structKeyword = styledSpan(SyntaxColors.KEYWORD, "struct")
                assertTrue(owner.contains("in $structKeyword MaterialConstants"), html)
                return html
            }

            val field = code.indexOf("float roughness") + "float ".length
            val fieldHover = checkMember(field, "public field", "float roughness")
            assertTrue(fieldHover.contains("Surface roughness."))
            assertFileBadge(file, field, fieldHover)
            checkMember(code.lastIndexOf("roughness"), "public field", "float roughness")
            val metallic = checkMember(code.indexOf("metallic"), "public field", "static float metallic = 0.5")
            assertTrue(metallic.contains(styledSpan(SyntaxColors.KEYWORD, "static")), metallic)
            checkMember(code.lastIndexOf("metallic"), "public field", "static float metallic = 0.5")
            checkMember(code.indexOf("someFunction"), "public method", "static float someFunction()")
            checkMember(code.lastIndexOf("someFunction"), "public method", "static float someFunction()")
            checkMember(code.indexOf("hidden *"), "private field", "float hidden")
            checkMember(code.lastIndexOf("hiddenScale"), "private field", "static const float hiddenScale = 2.0")
            checkMember(code.indexOf("readHidden"), "public method", "func readHidden() -> float")
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun styledSpan(color: TextAttributesKey, text: String): String {
        val attributes = checkNotNull(EditorColorsManager.getInstance().globalScheme.getAttributes(color))
        return HtmlSyntaxInfoUtil.appendStyledSpan(StringBuilder(), attributes, text, 1f).toString()
    }

    @Test
    fun rendersTheSameTaggedCommentInlineAndOnHoverAtACall() {
        val fixture = NativeServerSupport.isolatedFixture("SlangSourceDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val code = """
                import lighting;

                /* An ordinary block comment without documentation tags. */
                struct PlaygroundMaterial { float roughness; };

                /*
                 * \brief Look up *surface roughness*.
                 * \param [in] value The material <value>.
                 * @param scale A multiplier.
                 *   This can span several lines.
                 * \return The scaled roughness.
                 * \note Values are not clamped.
                 * */
                float getRoughness(PlaygroundMaterial value, float scale) { return value.roughness * scale; }
                float use(PlaygroundMaterial material) { return getRoughness(material, 0.5); }
                func twice(value: float) -> float { return value * 2.0; }
                float useTwice() { return twice(1.0); }
                float3 illuminate(float3 color) { return shadeSurface(color, 0.75); }

                [shader("fragment")]
                float4
                fragmentMain(float2 uv : TEXCOORD0) : SV_Target { return float4(uv, 0, 1); }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject("lighting.slang", """
                        public float3 shadeSurface(float3 color, float intensity)
                        {
                            return color * intensity;
                        }
                    """.trimIndent())
                    file = fixture.addFileToProject("shaders/materials.slang", code)
                    fixture.tempDirPath
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
                PlatformTestUtil.waitWithEventsDispatching("slangd starts", { runningSlangClient(fixture.project) != null }, 15)
            }

            runReadActionBlocking {
                val provider = SourceInlineDocumentationProvider()
                val inline = provider.inlineDocumentationItems(file).single()
                assertEquals(code.indexOf("getRoughness"), inline.ownerRange?.startOffset)
                assertNotNull(inline.target())
                assertNotNull(provider.findInlineDocumentation(file, inline.range))
                assertNull(SourceDocumentation.forDeclaration(file, code.lastIndexOf("getRoughness")))
                assertRendered(inline.html())
                val nameless = SourceDocumentation.render(fixture.project, """\param Description""")
                assertTrue(nameless.contains("<table class=\"sections\">"), nameless)
                assertTrue(nameless.contains("Description"), nameless)
                assertFalse(nameless.contains("\\param"), nameless)
                val generic = SourceDocumentation.render(fixture.project, """\tparam T The element type.""")
                assertTrue(generic.contains("<b>T</b> — The element type."), generic)
            }
            val hover = NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.lastIndexOf("getRoughness"))
            }
            assertRendered(checkNotNull(hover))
            assertTrue(hover.startsWith("<div class=\"definition\"><pre>function<br>"), hover)
            assertFalse(hover.contains("font-family:"), hover)
            assertFalse(hover.contains("background-color"), hover)
            assertFileBadge(file, code.lastIndexOf("getRoughness"), hover)
            assertTrue(plainText(hover).contains("float getRoughness(PlaygroundMaterial value, float scale)"), hover)
            assertFalse(plainText(hover).contains("func getRoughness"), hover)
            val modern = NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.lastIndexOf("twice"))
            }
            assertTrue(plainText(checkNotNull(modern)).contains("func twice(value: float) -> float"), modern)

            val imported = checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.indexOf("shadeSurface"))
            })
            assertEquals(
                "public float3 shadeSurface(float3 color, float intensity)",
                plainText(definitionLines(imported).drop(1).single()),
            )

            val entryPoint = checkNotNull(NativeServerSupport.awaitResult {
                NativeHoverDocumentation.html(file, code.indexOf("fragmentMain"))
            })
            val lines = definitionLines(entryPoint)
            assertEquals("function", lines.first())
            val header = lines.drop(1).takeWhile(String::isNotBlank).joinToString(" ") { plainText(it) }
            assertEquals("float4 fragmentMain(float2 uv : TEXCOORD0) : SV_Target", header)
            val properties = lines.last()
            assertTrue(SlangBundle.message("documentation.shader.stage") in properties && "fragment" in properties, entryPoint)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    @Test
    fun preservesSourceSpellingForOtherHoverDeclarations() {
        val fixture = NativeServerSupport.isolatedFixture("SlangSymbolDocumentation")
        runInEdtAndWait { fixture.setUp() }
        try {
            val source = """
                import library;
                #define DOUBLE(x) ((x) * 2)
                public typealias Count = uint32_t;
                public enum Quality : uint { low = 1, high = 1 << 2 }
                public struct Box<T>
                {
                    T value;
                    property T first { get { return value; } }
                    __init(T item) { value = item; }
                };
                public interface IMeasure { float measure(); }
                public let fixedValue : uint32_t = 42u;
                float choose(float x) { return x; }
                /** Integer choice. */
                int choose(int x) { return x; }
                void testOverloads() { choose; }
                float evaluate(in float inputValue : TEXCOORD0, float second = 1.0)
                {
                    let current : Count = 2;
                    var original : LegacySize = 3;
                    let inferred = float(2.0);
                    var changing = max(inferred, inputValue);
                    Box<float> box = Box<float>(inputValue);
                    var annotated : Box<float> = box;
                    var empty : float3 = {};
                    let decoded = Voxel::PrimaryHit(uint4(1));
                    return inputValue + second + current + original + changing + annotated.first +
                        empty.x + float(Quality.high) + DOUBLE(inputValue);
                }
            """.trimIndent()
            lateinit var file: PsiFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    fixture.addFileToProject("library.slang", """
                        module library;
                        public typedef uint32_t LegacySize;
                        namespace Voxel {
                            public struct PrimaryHit {
                                uint4 words;
                                public __init(uint4 encoded) { words = encoded; }
                                public __init(uint encoded) { words = uint4(encoded); }
                            }
                        }
                    """.trimIndent())
                    file = fixture.addFileToProject("shaders/previews.slang", source)
                    fixture.tempDirPath
                }
                FileEditorManager.getInstance(fixture.project).openFile(file.virtualFile, true)
            }
            NativeServerSupport.awaitLiveSymbols(file)

            fun checkDeclaration(probe: String, expected: String, last: Boolean = false): String {
                val offset = if (last) source.lastIndexOf(probe) else source.indexOf(probe)
                check(offset >= 0)
                val html = checkNotNull(NativeHoverDocumentation.html(file, offset)) { probe }
                assertTrue(definitionLines(html).any { plainText(it) == expected }, "$probe: $html")
                return html
            }

            checkDeclaration("Count =", "public typealias Count = uint32_t")
            checkDeclaration("Count = 2", "public typealias Count = uint32_t")
            checkDeclaration("LegacySize", "public typedef uint32_t LegacySize")
            checkDeclaration("Quality :", "public enum Quality : uint")
            checkDeclaration("high", "high = 1 << 2", last = true)
            checkDeclaration("Box<float> box", "public struct Box<T>")
            checkDeclaration("first", "property T first", last = true)
            checkDeclaration("IMeasure", "public interface IMeasure")
            val overload = checkDeclaration("choose;", "int choose(int x)")
            assertTrue(overload.contains("Integer choice."), overload)
            assertTrue(overload.contains("+1 overload"), overload)
            assertFileBadge(file, source.indexOf("choose;"), overload)
            for (probe in listOf("__init", "Box<float>(inputValue)")) {
                val constructor = checkDeclaration(probe, "__init(T item)")
                assertTrue(definitionLines(constructor).any { plainText(it).trim() == "in struct Box" }, constructor)
            }
            val constructor = checkDeclaration("PrimaryHit(uint4", "__init(uint4 encoded)")
            assertTrue(definitionLines(constructor).any { plainText(it) == "public constructor" }, constructor)
            assertTrue(definitionLines(constructor).any { plainText(it).trim() == "in struct PrimaryHit" }, constructor)
            checkDeclaration("inputValue :", "in float inputValue : TEXCOORD0")
            checkDeclaration("inputValue +", "in float inputValue : TEXCOORD0")
            checkDeclaration("second +", "float second = 1.0")
            val globalValue = checkDeclaration("fixedValue", "let fixedValue : uint32_t = 42u")
            assertTrue(plainText(globalValue).contains("Value: 42u"), globalValue)
            val localValue = checkDeclaration("current +", "let current : Count = 2")
            assertTrue(plainText(localValue).contains("Value: 2"), localValue)
            checkDeclaration("original +", "var original : LegacySize = 3")
            checkDeclaration("inferred", "let inferred : float = float(2.0)")
            checkDeclaration("inferred", "let inferred : float = float(2.0)", last = true)
            checkDeclaration("changing +", "var changing : float = max(inferred, inputValue)")
            checkDeclaration("annotated.first", "var annotated : Box<float> = box")
            checkDeclaration("empty.x", "var empty : float3 = {}")
            checkDeclaration("DOUBLE", "#define DOUBLE(x) ((x) * 2)", last = true)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }

    private fun plainText(html: String): String =
        StringUtil.unescapeXmlEntities(html.replace(Regex("<[^>]*>"), "").replace("&#32;", " ").replace("&nbsp;", " "))

    private fun definitionLines(html: String): List<String> =
        checkNotNull(Regex("""<div class="definition"><pre>(.*?)</pre></div>""").find(html)) { html }
            .groupValues[1].split("<br>")

    private fun assertRendered(html: String) {
        assertTrue(html.contains("<table class=\"sections\">"), html)
        assertTrue(Regex("""class="section"[^>]*><p>Params:</p>""").containsMatchIn(html), html)
        assertTrue(Regex("""class="section"[^>]*><p>Returns:</p>""").containsMatchIn(html), html)
        assertTrue(html.contains("<b>value [in]</b> — The material"), html)
        assertTrue(html.contains("<b>scale</b> — A multiplier."), html)
        assertTrue(html.contains("This can span several lines."), html)
        assertTrue(html.contains("The scaled roughness."), html)
        assertTrue(html.contains("Values are not clamped."), html)
        assertTrue(html.contains("&lt;value&gt;"), html)
        assertFalse(html.contains("\\param"), html)
    }
}
