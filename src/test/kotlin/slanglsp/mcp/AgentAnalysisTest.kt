package slanglsp.mcp

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.compiler.Compiler
import slanglsp.editor.NativeServerSupport
import slanglsp.mcp.AgentAnalysis.checkFiles
import slanglsp.mcp.AgentAnalysis.symbol
import slanglsp.replaceAllText
import slanglsp.settings.project.ProjectSettings

internal class AgentAnalysisTest {
    @Test
    @Throws(Exception::class)
    fun compilerToolUsesUnsavedEditorTextAndRejectsEscapingPaths(@TempDir temporary: Path) {
        val root = temporary.toRealPath()
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createFixtureBuilder("SlangAgentAnalysis", root, false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val source = Path.of(checkNotNull(project.basePath)).resolve("shader.slang")
            val saved = "int shade() { return 1; }\n"
            Files.writeString(source, saved)
            val state = ProjectSettings.getInstance(project).getState()
            state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
            state.enableSearchingSubDirectoriesOfWorkspace = false
            ProjectSettings.getInstance(project).loadState(state)
            Assertions.assertThrows<IllegalArgumentException?>(IllegalArgumentException::class.java) {
                checkFiles(project, mutableListOf("../shader.slang"))
            }
            Assertions.assertEquals("shader.slang: clean", checkFiles(project, mutableListOf("shader.slang")))

            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)
            Assertions.assertNotNull(file)
            val document = runReadActionBlocking { FileDocumentManager.getInstance().getDocument(file!!) }
            Assertions.assertNotNull(document)
            runInEdtAndWait {
                WriteAction.run<RuntimeException?> {
                    document!!.replaceAllText("int shade() { return missingName; }\n")
                }
            }
            val diagnostics = checkFiles(project, mutableListOf("shader.slang", "shader.slang"))
            Assertions.assertTrue(
                diagnostics.contains("shader.slang:1:") && diagnostics.contains("missingName"), diagnostics)
            Assertions.assertEquals(saved, Files.readString(source))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    fun compilerToolContinuesCheckingFilesAfterTheDiagnosticLimit(@TempDir temporary: Path) {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createFixtureBuilder("SlangAgentDiagnosticLimit", temporary.toRealPath(), false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val root = Path.of(checkNotNull(project.basePath))
            val settings = ProjectSettings.getInstance(project)
            settings.loadState(settings.state.copy(
                explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString(),
                useLocalVcpkgSlangd = false,
                enableSearchingSubDirectoriesOfWorkspace = false,
            ))
            Files.writeString(root.resolve("warnings.slangh"), (1..30).joinToString("\n") { "#warning marker $it" })
            Files.writeString(root.resolve("first.slang"), "#include \"warnings.slangh\"\n")
            Files.writeString(root.resolve("second.slang"), "#include \"warnings.slangh\"\n")
            Files.writeString(root.resolve("more.slang"), "#warning not displayed\n")
            Files.writeString(root.resolve("clean.slang"), "int shade() { return 1; }\n")
            Files.writeString(root.resolve("notes.txt"), "not Slang")

            val shared = listOf("first.slang", "second.slang")
            val limited = checkFiles(project, shared)
            Assertions.assertEquals(30, limited.lines().size, limited)
            Assertions.assertTrue(limited.endsWith("#warning: marker 30"), limited)

            val result = checkFiles(project, shared + listOf("more.slang", "clean.slang", "notes.txt"))
            Assertions.assertEquals(
                listOf(
                    "clean.slang: clean",
                    "notes.txt: not checked (not a Slang file)",
                    limited,
                    "Additional diagnostics omitted; check individual files for more.",
                ).joinToString("\n"),
                result,
            )
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun compilerToolChecksSharedModuleOncePerCall(@TempDir temporary: Path) {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createFixtureBuilder("SlangAgentModules", temporary.toRealPath(), false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val root = Path.of(checkNotNull(project.basePath))
            val sources = mapOf(
                "materials.slang" to "module materials;\n__include \"left.slang\";\n__include \"right.slang\";\n",
                "left.slang" to "implementing materials;\n#warning left marker\nint first() { return 1; }\n",
                "right.slang" to "implementing materials;\n#warning right marker\nint second() { return 2; }\n",
            )
            for ((name, text) in sources) {
                Files.writeString(root.resolve(name), text)
            }
            runInEdtAndWait {
                val module = WriteAction.compute<Module, RuntimeException?> {
                    ModuleManager.getInstance(project).newModule(root.resolve("shaders.iml"), "EMPTY_MODULE")
                }
                ModuleRootModificationUtil.addContentRoot(module, root.toString())
                TrustedProjects.setProjectTrusted(project, true)
            }
            for (name in sources.keys) {
                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(name)))
            }

            val sdk = Files.createDirectory(root.resolve("counting-sdk"))
            val invocations = sdk.resolve("invocations.txt")
            val server = Files.writeString(sdk.resolve("slangd"), "Discovery fixture; never executed.")
            val compiler = Compiler.siblingCompiler(Path.of(TestDependencies.slangd()))
            fun shellPath(path: Path) = "'" + path.toString().replace("'", "'\"'\"'") + "'"
            val wrapper = Files.writeString(
                sdk.resolve("slangc"),
                "#!/bin/sh\nprintf '%s\\n' compile >> ${shellPath(invocations)}\nexec ${shellPath(compiler)} \"$@\"\n",
            )
            Assertions.assertTrue(server.toFile().setExecutable(true))
            Assertions.assertTrue(wrapper.toFile().setExecutable(true))
            val settings = ProjectSettings.getInstance(project)
            settings.loadState(settings.state.copy(
                explicitSlangdLocation = sdk.toString(),
                useLocalVcpkgSlangd = false,
                enableSearchingSubDirectoriesOfWorkspace = false,
            ))

            val members = listOf("left.slang", "right.slang")
            val result = checkFiles(project, members)
            Assertions.assertTrue("left marker" in result && "right marker" in result, result)
            Assertions.assertEquals(1, Files.readAllLines(invocations).size)

            val next = checkFiles(project, members)
            Assertions.assertEquals(result, next)
            Assertions.assertEquals(2, Files.readAllLines(invocations).size)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    @Test
    @Throws(Exception::class)
    fun symbolToolUsesSlangdToResolveTheCorrectOverload(@TempDir temporary: Path) {
        val factory = IdeaTestFixtureFactory.getFixtureFactory()
        val fixture = factory.createFixtureBuilder("SlangAgentSymbols", temporary.toRealPath(), false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val basePath = checkNotNull(project.basePath)
            val root = Path.of(basePath)
            runInEdtAndWait {
                val module =
                    WriteAction.compute<Module, RuntimeException?> {
                        ModuleManager.getInstance(project).newModule(root.resolve("shaders.iml"), "EMPTY_MODULE")
                    }
                ModuleRootModificationUtil.addContentRoot(module, basePath)
            }
            val state = ProjectSettings.getInstance(project).getState()
            state.explicitSlangdLocation = Path.of(TestDependencies.slangd()).parent.toString()
            ProjectSettings.getInstance(project).loadState(state)
            NativeServerSupport.enable(project)
            Files.writeString(
                root.resolve("shading.slang"),
                """
                    module shading;
                    public float shade(float x) { return x; }
                    public int shade(int x) { return x; }
                    
                    """
                    .trimIndent())
            Files.writeString(
                root.resolve("shader.slang"),
                """
                    import shading;
                    float test() { return shade(1.0); }
                    
                    """
                    .trimIndent())
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("shading.slang"))
            val result = symbol(project, "shader.slang", 2, 23, references = true)
            Assertions.assertTrue(
                result.contains("Definition: shading.slang:2:") && result.contains("float shade"), result)
            Assertions.assertFalse(result.contains("Definition: shading.slang:3:"), result)
            Assertions.assertTrue(result.contains("Reference: shader.slang:2:23"), result)
        } finally {
            try {
                NativeServerSupport.stop(fixture.project)
            } finally {
                runInEdtAndWait { fixture.tearDown() }
            }
        }
    }
}
