package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.editor.NativeServerSupport
import slanglsp.gpu.runtime.CompilationDatabase
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.compilation
import slanglsp.gpu.runtime.ninjaCompilation

@Tag("gpu")
@Tag("renderdoc")
internal class CompilationDatabaseTest {
    @Test
    fun rejectsCommandsThatCannotBeReproducedSafely() {
        val directory = Path.of(".").toAbsolutePath().normalize().toString()
        fun parse(command: String) = compilation(JsonParser.parseString(Gson().toJson(mapOf(
            "directory" to directory, "file" to "input.slang", "command" to command,
        ))).asJsonObject)
        val cli = "slangc input.slang -entry main -target spirv -profile spirv_1_5 -O3 -g0 -o output.spv"
        assertEquals("main", parse(cli)?.entry)
        for (extra in listOf(" && run", " @args", " -o other.spv", " -I /unknown", " -load-repro payload")) {
            assertNull(parse(cli + extra))
        }
        assertNull(parse(cli.replace("slangc", "wrapper")))
        val ninja = "  COMMAND = cd \"$directory\" && $cli -depfile output.spv.d"
        assertEquals(parse(cli), ninjaCompilation("$ninja && /usr/bin/cmake -E cmake_transform_depfile Ninja"))
        assertNull(ninjaCompilation("$ninja && run"))
        assertNull(ninjaCompilation(ninja.replace("input.slang", $$"$in")))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_PREVIEW_COMPILER", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_EXTENDED", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_FIXTURE", matches = ".+")
    fun reproducesStrippedBinaryWithoutManifest() {
        val compiler = System.getenv("SLANG_PREVIEW_COMPILER")
        val capture = Path.of(System.getenv("SLANG_RENDERDOC_EXTENDED"))
        val text = Files.readString(Path.of(System.getenv("SLANG_RENDERDOC_FIXTURE"), "blend.frag.slang"))
        val fixture = NativeServerSupport.isolatedFixture("CompileDatabase")
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val root = Path.of(fixture.tempDirPath)
            val args = listOf(compiler, "pixel.slang", "-entry", "main", "-target", "spirv",
                "-profile", "spirv_1_5", "-O3", "-g0", "-o", "artifact.spv")
            runInEdtAndWait {
                NativeServerSupport.configure(fixture, compiler)
                fixture.addFileToProject("pixel.slang", text)
                fixture.addFileToProject("compile_commands.json", Gson().toJson(listOf(mapOf(
                    "directory" to root.toString(), "file" to "pixel.slang", "arguments" to args,
                ))))
            }
            val bytes = Files.createTempDirectory("slang-database-").toFile().let { work ->
                try {
                    work.resolve("pixel.slang").writeText(text)
                    assertEquals(0, ProcessBuilder(args).directory(work).inheritIO().start().waitFor())
                    work.resolve("artifact.spv").readBytes()
                } finally {
                    work.deleteRecursively()
                }
            }
            runInEdtAndWait {
                val directory = checkNotNull(fixture.findFileInTempDir("pixel.slang")).parent
                runWriteAction { directory.createChildData(this, "artifact.spv").setBinaryContent(bytes) }
            }
            val path = runBlocking(Dispatchers.IO) {
                project.service<CaptureRegistry>().importCapture(capture, project.shaderConfiguration()).revision.path
            }
            val fragment = project.awaitCapture(path)
            val key = fragment.frame.shaders.entries.single { it.value.sources.isEmpty() && it.value.stage == "Pixel" }.key
            val match = fragment.versions.matches.getValue(key)
            assertNull(fragment.versions.verifiedMatch(key))
            assertNull(fragment.entries[key])
            assertNull(match.source)
            assertNull(match.build)
            val file = checkNotNull(fixture.findFileInTempDir("pixel.slang"))
            val result = runBlocking(Dispatchers.IO) {
                project.service<CompilationDatabase>().compare(file, project.service<RuntimeIndex>().snapshot)
            }
            assertEquals(file.path, result?.takeIf { it.reproduced }?.source)
            assertNull(fragment.versions.verifiedMatch(key))
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }
}
