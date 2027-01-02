package slanglsp.build

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.analysis.sha256
import slanglsp.editor.NativeServerSupport
import slanglsp.settings.project.ProjectSettings

@Timeout(60)
internal class CompilerDependencyTest {
    @Test
    fun durableRecordsAreIsolatedByRecipeAndRejectCorruption(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val path = directory.resolve("cache")
        val store = CompilerDependencyStore(path)
        val entry = CompilerEntry("shader", "main", "compute", ShaderVariant())
        val first = DependencyRecord(entry, "environment", mapOf("shader" to "hash", "a" to "a"))
        val second = first.copy(entry = entry.copy(variant = ShaderVariant(defines = listOf("QUALITY=1"))))
        store.replace(entry, first)
        store.replace(second.entry, second)
        assertEquals(listOf(first, second), CompilerDependencyStore(path).snapshot())
        Files.writeString(path, Files.readString(path).replaceFirst("environment", "tampered"))
        assertEquals(listOf(second), CompilerDependencyStore(path).snapshot())
        val malformed = listOf("{}", """{"entry":null}""", """{"entry":{"variant":{"defines":[null]}}}""")
        val invalid = malformed.joinToString("") { "${HexFormat.of().formatHex(sha256(it.encodeToByteArray()))} $it\n" }
        Files.writeString(path, invalid + Files.readString(path))
        assertEquals(listOf(second), CompilerDependencyStore(path).snapshot())
        store.replace(entry, null)
        assertEquals(listOf(second), CompilerDependencyStore(path).snapshot())
    }

    @Test
    fun nestedShadowMissesSurviveUnrelatedFiles(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val earlier = Files.createDirectories(directory.resolve("src/common"))
        val later = Files.createDirectories(directory.resolve("inc/common"))
        val source = earlier.parent.resolve("main.slang")
        val header = later.resolve("shade.slangh")
        val search = checkNotNull(dependencySearch(listOf(earlier.parent, later.parent), source, setOf(source, header)))
        val original = checkNotNull(search.revision())
        Files.createFile(earlier.resolve("artifact.spv"))
        assertEquals(original, search.revision())
        Files.createFile(earlier.resolve(header.fileName))
        assertNotEquals(original, search.revision())
    }

    @Test
    fun repeatedLookupsAcrossIncludeRootsDetectNewShadows(@TempDir directory: Path) = runBlocking(Dispatchers.IO) {
        val roots = List(16) { Files.createDirectory(directory.resolve("root$it")) }
        val source = roots.last().resolve("shader.slang")
        val headers = List(64) { source.resolveSibling("input$it.slangh") }
        val search = checkNotNull(dependencySearch(roots, source, setOf(source) + headers))
        assertEquals(960, search.paths.size)
        val original = checkNotNull(search.revision())
        val samples = List(110) {
            val start = System.nanoTime()
            assertEquals(original, search.revision())
            System.nanoTime() - start
        }.drop(10).sorted()
        println("Dependency search ns: median=${samples[49]}, p95=${samples[94]}, p99=${samples[98]}")
        Files.createFile(roots.first().resolve(headers.last().fileName))
        assertNotEquals(original, search.revision())
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun cachedMissesDoNotHideSymlinkTargetsCreatedOutsideTheDirectory(@TempDir directory: Path) =
        runBlocking(Dispatchers.IO) {
            val root = Files.createDirectory(directory.resolve("include"))
            val destination = directory.resolve("later.slangh")
            val path = root.resolve("alias.slangh")
            val search = DependencySearch(setOf(path))
            val absent = checkNotNull(search.revision())
            assertEquals(absent, search.revision())
            Files.createSymbolicLink(path, destination)
            assertEquals(absent, search.revision())
            Files.createFile(destination)
            assertNotEquals(absent, search.revision())
        }

    @Test
    fun restoredMacroInputsRemainSchedulableAfterEditsDeletionAndShadowing() = runBlocking(Dispatchers.IO) {
        val fixture = NativeServerSupport.isolatedFixture("DependencyRestore")
        runInEdtAndWait { fixture.setUp() }
        val project = fixture.project
        try {
            lateinit var first: VirtualFile
            lateinit var second: VirtualFile
            lateinit var source: VirtualFile
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, TestDependencies.slangd()) {
                    first = fixture.addFileToProject("inc/a.slangh", "#define A 1\n").virtualFile
                    second = fixture.addFileToProject("inc/b.slangh", "#define B 2\n").virtualFile
                    source = fixture.addFileToProject("src/pass.slang", """
                        #define FIRST "a.slangh"
                        #define SECOND "b.slangh"
                        #include FIRST
                        #include SECOND
                        [shader("fragment")] float4 main() : SV_Target { return A + B; }
                    """.trimIndent()).virtualFile
                    first.parent.path
                }
                val settings = ProjectSettings.getInstance(project)
                settings.setState(settings.state.copy(
                    enableSearchingSubDirectoriesOfWorkspace = false,
                    shaderBuilds = BuildOptions(validation = ValidationMode.OFF),
                ))
                FileDocumentManager.getInstance().saveAllDocuments()
            }
            IndexingTestUtil.waitUntilIndexesAreReady(project)
            val compiler = project.service<ShaderCompiler>()
            val variant = ShaderVariant()
            val target = ShaderTarget(source, "main", "fragment", 0)
            val result = compiler.compile(target, variant, validation = true)
            assertTrue(result.success && result.completeInputs) { result.toString() }
            assertTrue(hasStoredDependencies(project))
            val restored = ShaderCompiler(project, this)
            try {
                restored.awaitDependencies()
                val revision = restored.dependencyRevision
                assertTrue(revision > 0)
                assertEquals(setOf(source), restored.consumers(first))
                assertTrue(restored.consumers(first, variant.copy(defines = listOf("OTHER"))).isEmpty())
                runInEdtAndWait {
                    val artifact = fixture.addFileToProject("src/generated.spv", "artifact").virtualFile
                    WriteCommandAction.runWriteCommandAction(project) { artifact.delete(this) }
                }
                assertEquals(setOf(source), restored.consumers(second, variant))
                assertEquals(revision, restored.dependencyRevision)
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(project) {
                        first.setBinaryContent("#define A 3\n".encodeToByteArray())
                        second.setBinaryContent("#define B 4\n".encodeToByteArray())
                    }
                }
                assertTrue(restored.consumers(first).isEmpty())
                assertTrue(restored.dependencyRevision > revision)
                assertEquals(setOf(source), restored.schedulingConsumers(first))
                assertEquals(setOf(source), restored.schedulingConsumers(second, variant))
                assertTrue(restored.compile(target, variant, validation = true).success)
                assertEquals(setOf(source), restored.consumers(first))
                lateinit var shadow: VirtualFile
                runInEdtAndWait {
                    shadow = fixture.addFileToProject("src/a.slangh", "#define A 5\n").virtualFile
                }
                assertTrue(restored.consumers(first).isEmpty())
                assertEquals(setOf(source), restored.schedulingConsumers(shadow))
                runInEdtAndWait {
                    WriteCommandAction.runWriteCommandAction(project) { second.delete(this) }
                }
                assertEquals(setOf(source), restored.schedulingConsumers(second))
                assertEquals(setOf(source), restored.schedulingConsumers(second, ShaderVariant("Same invocation")))
                val other = ShaderVariant("Other", defines = listOf("OTHER=1"))
                val options = BuildOptions(listOf(other, variant), other.name)
                val settings = project.service<ShaderBuildSettings>()
                runInEdtAndWait { settings.options = options }
                assertTrue(restored.schedulingConsumers(second).isEmpty())
                runInEdtAndWait { settings.options = options.copy(validation = ValidationMode.SAVE_ALL) }
                assertEquals(setOf(source), restored.schedulingConsumers(second))
                assertTrue(restored.schedulingConsumers(second, other).isEmpty())
            } finally {
                Disposer.dispose(restored)
            }
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
