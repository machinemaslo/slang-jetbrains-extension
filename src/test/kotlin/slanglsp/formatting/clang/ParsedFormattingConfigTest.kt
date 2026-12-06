package slanglsp.formatting.clang

import com.intellij.openapi.application.WriteAction
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.runInEdtAndWait
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.formatting.clang.ClangFormatSettingsImporter.Options.readOptions

internal class ParsedFormattingConfigTest {
    @Test
    @Throws(Exception::class)
    fun reusesParsedYamlUntilTheFileChanges() {
        val file = LightVirtualFile(".clang-format", """
            BasedOnStyle: InheritParentConfig
            IndentWidth: 2
            IncludeCategories:
              - Regex: '.*'
                Priority: 1
            BraceWrapping:
              AfterFunction: true
              AfterExternBlock: true
        """.trimIndent())
        val first = readOptions(file)
        Assertions.assertSame(first, readOptions(file))
        Assertions.assertEquals(
            mapOf(
                "BasedOnStyle" to "InheritParentConfig",
                "IndentWidth" to 2,
                "BraceWrapping" to mapOf("AfterFunction" to true),
            ),
            first,
        )

        runInEdtAndWait {
            WriteAction.run<RuntimeException?> { file.setContent(this, "IndentWidth: 6\n", true) }
        }
        val updated = readOptions(file)
        Assertions.assertNotSame(first, updated)
        Assertions.assertEquals(2, first["IndentWidth"])
        Assertions.assertEquals(6, updated["IndentWidth"])
        Assertions.assertSame(updated, readOptions(file))
    }
}
