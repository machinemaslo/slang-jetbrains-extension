package slanglsp.editor.documentation

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import slanglsp.editor.documentation.BuiltinHoverDocumentation.CommentIndex
import slanglsp.editor.documentation.BuiltinHoverDocumentation.builtinModuleAtLocation

internal class BuiltinHoverDocumentationTest {
    @Test
    fun linksPublishedSymbolsAndUsesSearchWhenCompletionHasNoOrigin() {
        val docs = "https://docs.shader-slang.org/en/latest/"
        val reference = docs + "external/core-module-reference/"
        val signature = "func sin<T>(T x) -> T"
        Assertions.assertEquals(ReferencePages.forBuiltin("sin", signature), reference + "global-decls/sin.html")
        Assertions.assertEquals(
            ReferencePages.forBuiltin("WaveActiveSum", "func WaveActiveSum<T>(T value) -> T"),
            reference + "global-decls/waveactivesum-04a.html",
        )
        Assertions.assertEquals(
            ReferencePages.forBuiltin("Load", "func StructuredBuffer<vector<float,4>, DefaultDataLayout>.Load<int>(int location)"),
            reference + "types/structuredbuffer-0a/index.html",
        )
        Assertions.assertNull(ReferencePages.forBuiltin("sin", "func UnpublishedType.sin(float x)"))
        Assertions.assertEquals(
            ReferencePages.forCompletion("sin", signature, "Sine.\n\nDefined in core(12)\r\n"),
            reference + "global-decls/sin.html",
        )
        Assertions.assertEquals(ReferencePages.forCompletion("sin", signature, "\n\n"), docs + "search.html?q=sin")
        Assertions.assertNull(ReferencePages.forCompletion("sin", signature, "Defined in utils.slang(12)"))
        Assertions.assertNull(ReferencePages.forCompletion("projectFunction", "", ""))
    }

    @Test
    fun recognizesMissingAbsoluteBuiltinPathsButNotRealFiles(@TempDir directory: Path) {
        val parent = Files.createDirectory(directory.resolve("slang project (test)"))
        val core = parent.resolve("core")
        val glsl = parent.resolve("glsl")

        Assertions.assertEquals("core", builtinModuleAtLocation("core"))
        Assertions.assertEquals("core", builtinModuleAtLocation(core.toString()))
        Assertions.assertEquals("glsl", builtinModuleAtLocation(glsl.toString()))
        Assertions.assertNull(builtinModuleAtLocation(Path.of("src", "core").toString()))
        Assertions.assertNull(builtinModuleAtLocation(parent.resolve("core.slang").toString()))

        Files.createFile(core)
        Assertions.assertNull(builtinModuleAtLocation(core.toString()))
    }

    @Test
    fun extractsBlockDocumentationAcrossGenericAndIntrinsicModifiers() {
        val source =
            """
                /**
                 * A read-only buffer of `T` elements.
                 * @param T The element type.
                 * @remarks
                 * Uses the selected layout.
                 * @see `RWStructuredBuffer`.
                 * @category buffer_types Buffer types
                 **/
                __generic<T, L:IBufferDataLayout=DefaultDataLayout>
                __magic_type(HLSLStructuredBufferType)
                __intrinsic_type(116)
                struct StructuredBuffer : IArray<T>
                {
                };
                
                """
                .trimIndent()
        val docs = CommentIndex(source).atLine(12)
        Assertions.assertTrue(docs.startsWith("A read-only buffer of `T` elements."))
        Assertions.assertTrue(docs.contains("@param T The element type."))
        Assertions.assertTrue(docs.contains("@remarks"))
        Assertions.assertTrue(docs.contains("@see `RWStructuredBuffer`."))
        Assertions.assertFalse(docs.contains("__generic"))
    }

    @Test
    fun extractsLineDocumentationWithoutBorrowingFromAdjacentDeclarations() {
        val source =
            """
                /// Sine.
                /// @param x Angle in radians.
                /// @return The sine of `x`.
                __generic<T>
                [require(cpp_cuda, sm_4_0_version)]
                T sin(T x);
                T undocumented(T x);
                /// A container.
                struct Container {
                    int undocumentedField;
                }
                
                """
                .trimIndent()
        val comments = CommentIndex(source)
        Assertions.assertTrue(comments.atLine(6).contains("@return The sine of `x`."))
        Assertions.assertEquals("", comments.atLine(7))
        Assertions.assertEquals("", comments.atLine(10))
        Assertions.assertEquals("", comments.atLine(0))
        Assertions.assertEquals("", comments.atLine(100))
    }

    @Test
    fun keepsLineBoundariesAndResetsAtNonDocumentationTokens() {
        val source = "/// First\r\n/// Second\r\nfloat f();\r\n/** Block\n * documentation.\n */\n" +
            "#define ENABLED 1\nfloat g();\n/// Last.\n\n"
        val comments = CommentIndex(source)
        Assertions.assertEquals("Last.", comments.atLine(10))
        Assertions.assertEquals("Block\ndocumentation.", comments.atLine(5))
        Assertions.assertEquals("First\r\nSecond", comments.atLine(3))
        Assertions.assertEquals("First", comments.atLine(2))
        Assertions.assertEquals("", comments.atLine(1))
        Assertions.assertEquals("", comments.atLine(4))
        Assertions.assertEquals("", comments.atLine(8))
        Assertions.assertEquals("", comments.atLine(11))
    }
}
