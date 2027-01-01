package slanglsp.reflection

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import slanglsp.TestDependencies
import slanglsp.editor.rename.CMakeReflectionProducer
import slanglsp.editor.rename.ReflectionRenameRegistration.Entry
import slanglsp.reflection.ReflectionMetadataLookup.Result
import slanglsp.reflection.ReflectionMetadataLookup.SlangTarget

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "SLANG_REFLECTION_CONTRACT_TESTS", matches = "1")
internal class PlaygroundTest {
    @Test
    fun resolvesAndRegeneratesThePlaygroundBindings(@TempDir temporary: Path) {
        val template = Path.of("dev/playground-clion").toRealPath()
        val workspace = Files.createDirectory(temporary.resolve("playground sources"))
        val files = listOf(
            "CMakeLists.txt", ".idea/cmake.xml", "reflection.slang",
            "reflection/GenerateBindings.cpp", "reflection/main.cpp", "reflection/material.cpp",
        )
        for (file in files) {
            val destination = workspace.resolve(file)
            Files.createDirectories(destination.parent)
            Files.copy(template.resolve(file), destination)
        }
        val helper = Path.of("src/main/resources/reflection").toRealPath()
        val sdk = Path.of(TestDependencies.slangd()).parent.parent.parent
        val build = workspace.resolve("cmake-build-playground")
        val log = temporary.resolve("cmake.log")
        val projectHelper = workspace.resolve("reflection/${ReflectionHeaderRegistry.HEADER_NAME}")
        Files.copy(helper.resolve(projectHelper.fileName), projectHelper)
        val query = Files.createDirectories(build.resolve(".cmake/api/v1/query"))
        Files.createFile(query.resolve("codemodel-v2"))
        command(log, "cmake", "-G", "Ninja", "-S", workspace.toString(), "-B", build.toString(),
            "-DCMAKE_BUILD_TYPE=Playground", "-DCMAKE_PREFIX_PATH=$sdk")
        val header = build.resolve("generated/bindings.hpp")
        assertProjectHeadersInCMakeModel(workspace, build, header, projectHelper)

        val fixture = IdeaTestFixtureFactory.getFixtureFactory().createFixtureBuilder("Playground", temporary, false).fixture
        runInEdtAndWait { fixture.setUp() }
        try {
            val project = fixture.project
            val lookup = ReflectionMetadataLookup(project)
            val indicator = EmptyProgressIndicator()
            val shader = workspace.resolve("reflection.slang")
            val name = "PlaygroundMaterial"
            val text = Files.readString(shader)
            val declaration = ReflectionMetadataLookup.SourcePosition(shader, text.indexOf("struct $name") + "struct ".length)

            command(log, "cmake", "--build", build.toString(), "--target", "playground_bindings")
            Files.delete(header)
            command(log, "cmake", "--build", build.toString(), "--target", "playground_bindings")
            assertTrue(Files.isRegularFile(header), "A bindings-only build must restore a missing header")
            command(log, "cmake", "--build", build.toString(), "--target", "playground")
            val host = build.resolve("playground")
            command(log, host.toString())

            // Ninja deletes and recreates generated files outside the IDE.
            val vfs = LocalFileSystem.getInstance()
            vfs.refreshNioFiles(listOf(shader, header), false, false, null)
            val active = ActiveCppConfiguration.snapshot(project, build, "Playground", "playground")
            fun find(position: ReflectionMetadataLookup.SourcePosition): Result<CppTarget> =
                ProgressManager.getInstance().runProcess<Result<CppTarget>>({
                    lookup.find(workspace, active, position, indicator)
                }, indicator)

            fun mapped(position: ReflectionMetadataLookup.SourcePosition): Result.Mapped<CppTarget> {
                val result = find(position)
                check(result is Result.Mapped) { "Expected a mapping at $position, got $result" }
                return result
            }

            val destination = mapped(declaration).matches.single()
            assertEquals("MaterialConstants", destination.text)
            assertEquals(header, destination.location.file.toNioPath())
            val generated = Files.readString(header)
            assertFalse(generated.contains("#line"))

            val field = ReflectionMetadataLookup.SourcePosition(shader, text.indexOf("roughness;"))
            val fieldMapping = mapped(field)
            val member = fieldMapping.matches.single { it.relationship == ReflectionRelationship.DECLARATION }
            assertEquals("roughness", member.text)
            assertEquals(header, member.location.file.toNioPath())

            val value = fieldMapping.matches.single { it.relationship == ReflectionRelationship.DERIVED_VALUE }
            val firstOffset = generated.indexOf("0, // roughness")
            assertEquals("0", value.text)
            assertEquals(firstOffset, value.location.offset)
            assertEquals(firstOffset + 1, value.location.endOffset)
            val reverse = ProgressManager.getInstance().runProcess<Result<SlangTarget>>({
                lookup.findSlangTargets(workspace, active, value.location, indicator)
            }, indicator) as Result.Mapped
            assertEquals(listOf("roughness"), reverse.matches.map { it.name })
            assertTrue(reverse.matches.all { it.relationship == ReflectionRelationship.DERIVED_VALUE })

            val renamed = "RenamedPlaygroundMaterial"
            val renamedText = text.replace(name, renamed)
            Files.writeString(shader, renamedText)
            val renamedDeclaration = ReflectionMetadataLookup.SourcePosition(
                shader, renamedText.indexOf("struct $renamed") + "struct ".length,
            )
            assertEquals(Result.Unavailable.STALE, find(renamedDeclaration))
            val hostTime = Files.getLastModifiedTime(host)
            val directories = CMakeReflectionProducer.buildDirectories(project, workspace)
            assertTrue(build in directories)
            val request = CMakeReflectionProducer.plan(workspace, directories, setOf(shader), lookup, indicator).single()
            val unrelated = workspace.resolve("reflection/GenerateBindings.cpp")
            assertTrue(CMakeReflectionProducer.plan(workspace, directories, setOf(unrelated), lookup, indicator).isEmpty())
            assertTrue(request.isCurrent())
            assertEquals(setOf(shader), request.affected)
            val task = request.task
            assertEquals(build, (task.entry as Entry.CMake).directory)
            assertEquals("Playground", task.configuration)
            assertEquals("playground_bindings", task.target)
            task.verifyBuild(workspace.toRealPath())
            command(log, checkNotNull(task.tool).toString(), *task.arguments().toTypedArray())
            vfs.refreshNioFiles(listOf(shader, header), false, false, null)
            assertEquals("MaterialConstants", mapped(renamedDeclaration).matches.single().text)
            assertEquals(hostTime, Files.getLastModifiedTime(host), "The C++ executable should not have been rebuilt")
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private fun assertProjectHeadersInCMakeModel(workspace: Path, build: Path, header: Path, helper: Path) {
        val reply = build.resolve(".cmake/api/v1/reply")
        val model = Files.newDirectoryStream(reply, "codemodel-v2-*.json").use { it.single() }
        val configuration = JsonParser.parseString(Files.readString(model)).asJsonObject.getAsJsonArray("configurations")
            .single().asJsonObject
        assertEquals("Playground", configuration.get("name").asString)
        val targets = configuration.getAsJsonArray("targets").map { it.asJsonObject }
        fun targetModel(targetName: String): JsonObject {
            val target = targets.single { it.get("name").asString == targetName }
            return JsonParser.parseString(Files.readString(reply.resolve(target.get("jsonFile").asString))).asJsonObject
        }

        val playground = targetModel("playground")
        val sources = playground.getAsJsonArray("sources").map { it.asJsonObject }
        val generated = sources.single { workspace.resolve(it.get("path").asString).normalize() == header }
        assertTrue(generated.get("isGenerated").asBoolean)
        assertFalse(
            generated.has("fileSetIndex") || generated.has("fileSetIndexes"),
            "CLion Nova needs the generated header as a direct target source",
        )
        val compileGroups = playground.getAsJsonArray("compileGroups")
        for (path in listOf("reflection/main.cpp", "reflection/material.cpp")) {
            val source = sources.single { it.get("path").asString == path }
            val compileGroup = compileGroups[source.get("compileGroupIndex").asInt].asJsonObject
            assertTrue(compileGroup.getAsJsonArray("includes").any {
                Path.of(it.asJsonObject.get("path").asString).normalize() == header.parent
            }, "CMake must expose the generated include directory to $path")
        }

        assertTrue(targetModel("playground_generator").getAsJsonArray("sources").any {
            workspace.resolve(it.asJsonObject.get("path").asString).normalize() == helper
        })
    }

    private fun command(log: Path, vararg args: String) {
        val process = ProcessBuilder(*args).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            check(process.waitFor(60, TimeUnit.SECONDS)) { "Timed out: ${args.joinToString(" ")}" }
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }
}
