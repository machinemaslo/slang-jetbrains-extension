package slanglsp.reflection

import com.intellij.execution.ExecutionTarget
import com.intellij.execution.Executor
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.IdeaTestFixtureFactory
import com.intellij.testFramework.runInEdtAndWait
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import slanglsp.TestDependencies
import slanglsp.reflection.ReflectionMetadataLookup.Result
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable
import slanglsp.reflection.ReflectionNavigation.Lookup

/** The fixture emits v1 without using the bundled header or the IDE reader. */
@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "SLANG_REFLECTION_CONTRACT_TESTS", matches = "1")
internal class ReflectionMetadataContractTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_REFLECTION_BENCHMARK", matches = "1")
    fun benchmarkDirectLookup(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        benchmark()
    }

    @Test
    fun resolvesTheBuiltTypeForEachVariantOfTheSameShader(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        build("Release")

        val debug = read("Debug")
        val release = read("Release")
        val debugAgain = read("Debug")
        assertAll(
            { assertBinding("Debug", debug) },
            { assertBinding("Release", release) },
            { assertBinding("Debug", debugAgain) },
        )
    }

    @Test
    fun reversesOnlyTheExactFreshDeclarationInTheSelectedPack(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        build("Release")

        val cpp = (read("Debug") as Result.Mapped).matches.single().location
        val source = reverse("Debug", cpp.copy(offset = cpp.offset + 2)).single()
        assertEquals(shader, source.file.toNioPath())
        assertEquals("PlaygroundMaterial", source.name)
        assertEquals(document(shader).immutableCharSequence.indexOf(source.name), source.offset)
        assertTrue(reverse("Debug", cpp.copy(offset = cpp.offset - 1)).isEmpty())
        assertTrue(reverse("Release", cpp).isEmpty())

        Files.writeString(root.resolve("generator-input.txt"), "inputs changed\n")
        assertTrue(reverse("Debug", cpp).isEmpty())
    }

    @Test
    fun mapsLargeUnicodeFilesInBothDirections(@TempDir temporary: Path) = withWorkspace(temporary) {
        // The emoji starts at byte 1023, leaving different UTF-8 byte and UTF-16 editor offsets.
        val prefix = "\uFEFF//${" ".repeat(1018)}🧪\r\n" + "// Café € 🧪\r\n".repeat(300) + "// CR only\r"
        Files.writeString(shader, prefix + Files.readString(shader).removePrefix("\uFEFF"))
        configure()
        build("Debug")
        val alternate = addDestination("Debug", prefix)

        val source = document(shader)
        val sourceOffset = source.text.indexOf("PlaygroundMaterial")
        val result = read("Debug", source = source, offset = sourceOffset + 2) as Result.Mapped
        val target = result.matches.single { it.text == "AlternatePayload" }
        val output = document(alternate)
        val outputOffset = output.text.indexOf(target.text)
        assertEquals(outputOffset, target.location.offset)
        assertEquals(outputOffset + target.text.length, target.location.endOffset)

        val origin = reverse("Debug", target.location.copy(offset = outputOffset + 2)).single()
        assertEquals(shader, origin.file.toNioPath())
        assertEquals(sourceOffset, origin.offset)
        assertEquals(sourceOffset + origin.name.length, origin.location.endOffset)
    }

    @Test
    fun navigatesANonStructDeclarationAndAMultilineValueWithTwoOrigins(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        val source = document(shader)
        val fieldOffset = source.text.indexOf("roughness;")
        val field = read("Debug", source = source, offset = fieldOffset + 2) as Result.Mapped
        val member = field.matches.single { it.relationship == ReflectionRelationship.DECLARATION }
        val value = field.matches.single { it.relationship == ReflectionRelationship.DERIVED_VALUE }
        assertEquals("roughness", member.text)
        assertEquals("", value.text)
        val output = document(output("Debug"))
        assertEquals("{\n    16, 4\n}", output.text.substring(value.location.offset, value.location.endOffset))

        val origins = reverse("Debug", value.location.copy(offset = output.text.indexOf("16, 4")))
        assertEquals(listOf("roughness", "material"), origins.map { it.name })
        assertEquals(fieldOffset, origins.first().offset)
        assertEquals(source.text.indexOf(" material;") + 1, origins.last().offset)
        assertTrue(origins.all { it.relationship == ReflectionRelationship.DERIVED_VALUE })
        assertEquals(listOf("roughness"), reverse("Debug", value.location).map { it.name })
        assertTrue(reverse("Debug", value.location.copy(offset = value.location.endOffset)).isEmpty())
        assertEquals(Unavailable.NOT_MAPPED, read("Debug", source = source, offset = source.text.lastIndexOf("roughness")))
    }

    @Test
    fun rejectsReverseEntriesThatDisagreeWithTheSourceRecord(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        val cpp = (read("Debug") as Result.Mapped).matches.single().location
        assertEquals("PlaygroundMaterial", reverse("Debug", cpp).single().name)

        redirectFirstReverseEntry("Debug")
        assertEquals(Unavailable.CONFLICTING, reverseResult("Debug", cpp))
    }

    @Test
    fun bothDirectionsRevalidateTheResolvedBuildAndPackBeforeHandoff(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        build("Release")
        val manager = RunManager.getInstance(project)
        val selected = manager.createConfiguration("CMake fixture", VariantFixtureType().factory)
        val runConfig = selected.configuration as VariantFixtureRunConfiguration
        runInEdtAndWait {
            runConfig.build = FixtureCMakeBuild(buildDirectory.toFile(), "Debug")
            manager.addConfiguration(selected)
            manager.selectedConfiguration = selected
        }

        val navigation = project.service<ReflectionNavigation>()
        val indicator = EmptyProgressIndicator()
        val name = "PlaygroundMaterial"
        val source = document(shader)
        val declaration = ReflectionMetadataLookup.SourcePosition(shader, source.text.indexOf(name), source)
        val debug = navigation.findCpp(declaration, indicator) as Lookup.Mapped
        assertEquals("DebugPayload", debug.targets.single().text)
        val cpp = debug.targets.single().location
        val backFromDebug = navigation.findSlang(cpp, indicator) as Lookup.Mapped
        assertEquals(name, backFromDebug.targets.single().name)
        assertNull(navigation.checkCurrent(debug, indicator))
        assertNull(navigation.checkCurrent(backFromDebug, indicator))

        // The profile changes in place, without selecting a different run configuration or target.
        runInEdtAndWait { runConfig.build = FixtureCMakeBuild(buildDirectory.toFile(), "Release") }
        assertTrue(ActiveCppConfiguration.matchesIdeSelection(project, debug.build.configuration))
        assertEquals(Unavailable.BUILD_CHANGED, navigation.checkCurrent(debug, indicator))
        assertEquals(Unavailable.BUILD_CHANGED, navigation.checkCurrent(backFromDebug, indicator))
        assertEquals(Lookup.Rejected(Unavailable.NOT_MAPPED), navigation.findSlang(cpp, indicator))

        val release = navigation.findCpp(declaration, indicator) as Lookup.Mapped
        assertEquals("ReleasePayload", release.targets.single().text)
        val backFromRelease = navigation.findSlang(release.targets.single().location, indicator) as Lookup.Mapped
        assertEquals(name, backFromRelease.targets.single().name)
        Files.delete(packPath("Release"))
        assertEquals(Unavailable.STALE, navigation.checkCurrent(release, indicator))
        assertEquals(Unavailable.STALE, navigation.checkCurrent(backFromRelease, indicator))
    }

    @ParameterizedTest
    @EnumSource(InvalidMetadata::class)
    fun rejectsUnusableMetadataWithoutPickingALegacyDecoy(problem: InvalidMetadata, @TempDir temporary: Path) =
        withWorkspace(temporary) {
            configure()
            build("Debug")
            assertBinding("Debug", read("Debug"))
            when (problem) {
                InvalidMetadata.STALE_SHADER -> Files.writeString(shader, Files.readString(shader) + "\n// edited\n")
                InvalidMetadata.STALE_OUTPUT -> changeOutputWithoutChangingMtime()
                InvalidMetadata.STALE_INPUT -> {
                    // Visit another binding so the next lookup must validate the pack's inputs again.
                    assertTrue(read("Debug", name = "roughness;") is Result.Mapped)
                    val input = root.resolve("generator-input.txt")
                    val modified = Files.getLastModifiedTime(input)
                    Files.writeString(input, Files.readString(input).replace("v1", "v2"))
                    Files.setLastModifiedTime(input, modified)
                }
                InvalidMetadata.DUPLICATE_BINDING -> duplicateBinding("Debug")
                InvalidMetadata.WRONG_VARIANT -> replaceVariant("Debug", "Other")
                InvalidMetadata.CORRUPT_INDEX -> corruptIndex("Debug")
                InvalidMetadata.UNKNOWN_OUTPUT_ID -> corruptFirstDestination("Debug") { it.putInt(Int.MAX_VALUE) }
                InvalidMetadata.UNKNOWN_RELATIONSHIP -> corruptFirstDestination("Debug") { it.put(it.position() + 20, 2) }
                InvalidMetadata.RANGE_OUTSIDE_FILE -> corruptFirstDestination("Debug") { it.putInt(it.position() + 8, Int.MAX_VALUE) }
                InvalidMetadata.ESCAPED_OUTPUT -> escapeOutput("Debug")
            }

            assertEquals(problem.expected, read("Debug"), "$problem must not resolve to the legacy decoy")
        }

    @Test
    fun distinguishesMissingAndUnmappedWithoutSearchingOtherBuilds(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Release")
        assertEquals(Unavailable.MISSING_PACK, read("Debug"))
        assertBinding("Release", read("Release"))
        assertEquals(Unavailable.MISSING_PACK, read("Release", config = configuration("Release").copy(targetName = "other")))
        assertEquals(Unavailable.NOT_MAPPED, read("Release", name = "Unmapped", offset = 0))
        Files.delete(packPath("Release"))
        assertEquals(Unavailable.MISSING_PACK, read("Release"), "A removed pack must invalidate a warm result")
    }

    @Test
    fun neverReturnsOnlyTheFreshDestinationsOfABinding(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        val alternate = addDestination("Debug")
        val result = read("Debug") as Result.Mapped
        assertEquals(listOf("DebugPayload", "AlternatePayload"), result.matches.map { it.text })
        assertSame(result, read("Debug"))
        val cpp = result.matches.first().location
        assertEquals(listOf("PlaygroundMaterial"), reverse("Debug", cpp).map { it.name })

        Files.writeString(alternate, "// stale\n")
        assertEquals(Unavailable.STALE, read("Debug"))
        assertEquals(Unavailable.STALE, reverseResult("Debug", cpp))
    }

    @Test
    fun reusesOnlyTheLastValidatedMappingAndRejectsUnsavedSourceAndOutput(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        val source = document(shader)
        val original = read("Debug", source = source)
        assertBinding("Debug", original)
        assertSame(original, read("Debug", source = source), "An unchanged revision should reuse validation")

        val input = document(root.resolve("generator-input.txt"))
        edit(input)
        assertEquals(Unavailable.STALE, read("Debug", source = source), "An edited dependency invalidates a warm mapping")
        runInEdtAndWait { FileDocumentManager.getInstance().reloadFromDisk(input) }

        assertTrue(read("Debug", source = source, offset = source.text.indexOf("roughness;")) is Result.Mapped)
        val repeated = read("Debug", source = source)
        assertNotSame(original, repeated, "A different binding replaces the previous validated result")
        assertBinding("Debug", repeated)

        val output = document(output("Debug"))
        edit(output)
        assertEquals(Unavailable.STALE, read("Debug", source = source))
        val cpp = (original as Result.Mapped).matches.single().location
        assertEquals(Unavailable.STALE, reverseResult("Debug", cpp))
        runInEdtAndWait { FileDocumentManager.getInstance().reloadFromDisk(output) }
        assertBinding("Debug", read("Debug", source = source))

        edit(source)
        assertEquals(Unavailable.STALE, read("Debug", source = source))
        runInEdtAndWait { FileDocumentManager.getInstance().reloadFromDisk(source) }
    }

    @Test
    fun resolvesOnlyTheNewRelativeShaderAndBuildPathsAfterAMove(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        val originalBuild = buildDirectory
        val originalShader = shader
        val movedShader = root.resolve("moved shaders/material.slang")
        Files.createDirectories(movedShader.parent)
        Files.move(originalShader, movedShader)

        shaderPath = "moved shaders/material.slang"
        buildDirectory = originalBuild.resolveSibling("relocated build")
        configure()
        build("Debug")
        val moved = read("Debug")
        val resultInOldDirectory = read("Debug", configuration("Debug").copy(buildDirectory = originalBuild))
        assertAll(
            { assertBinding("Debug", moved) },
            { assertEquals(Unavailable.MISSING_SHADER, resultInOldDirectory, "The old pack does not index the renamed shader") },
        )
    }

    @Test
    fun discardsAResultWhenTheRunSelectionChangesDuringLookup(@TempDir temporary: Path) = withWorkspace(temporary) {
        configure()
        build("Debug")
        build("Release")
        val manager = RunManager.getInstance(project)
        val factory = VariantFixtureType().factory
        val debug = manager.createConfiguration("Debug fixture", factory)
        val release = manager.createConfiguration("Release fixture", factory)
        runInEdtAndWait {
            manager.addConfiguration(debug)
            manager.addConfiguration(release)
            manager.selectedConfiguration = debug
        }

        val snapshot = configuration("Debug")
        assertTrue(ActiveCppConfiguration.matchesIdeSelection(project, snapshot))
        var switched = false
        var checks = 0
        val delegate = EmptyProgressIndicator()
        // Only the cancellation checkpoint is used here; the obsolete Java defaults are unused no-ops.
        @Suppress("JavaDefaultMethodsNotOverriddenByDelegation")
        val indicator = object : ProgressIndicator by delegate {
            override fun checkCanceled() {
                delegate.checkCanceled()
                if (++checks == 3) {
                    runInEdtAndWait { manager.selectedConfiguration = release }
                    switched = true
                }
            }
        }

        val result = read("Debug", snapshot, indicator)
        assertTrue(switched, "The lookup must check cancellation during its work")
        assertFalse(ActiveCppConfiguration.matchesIdeSelection(project, snapshot))
        assertEquals(Unavailable.BUILD_CHANGED, result)
    }

    enum class InvalidMetadata(val expected: Unavailable) {
        STALE_SHADER(Unavailable.STALE),
        STALE_OUTPUT(Unavailable.STALE),
        STALE_INPUT(Unavailable.STALE),
        DUPLICATE_BINDING(Unavailable.CONFLICTING),
        WRONG_VARIANT(Unavailable.CONFLICTING),
        CORRUPT_INDEX(Unavailable.CONFLICTING),
        UNKNOWN_OUTPUT_ID(Unavailable.CONFLICTING),
        UNKNOWN_RELATIONSHIP(Unavailable.CONFLICTING),
        RANGE_OUTSIDE_FILE(Unavailable.CONFLICTING),
        ESCAPED_OUTPUT(Unavailable.CONFLICTING),
    }

    private fun withWorkspace(temporary: Path, test: Workspace.() -> Unit) {
        val root = Files.createDirectory(temporary.resolve("shader workspace")).toRealPath()
        val fixture = IdeaTestFixtureFactory.getFixtureFactory()
            .createFixtureBuilder("ReflectionMetadataContract", root, false).getFixture()
        runInEdtAndWait { fixture.setUp() }
        try {
            Workspace(fixture.project, root, temporary.resolve("build with spaces")).run(test)
        } finally {
            runInEdtAndWait { fixture.tearDown() }
        }
    }

    private class Workspace(val project: Project, val root: Path, var buildDirectory: Path) {
        var shaderPath = "shaders/material.slang"
        val shader: Path get() = root.resolve(shaderPath)

        init {
            for (path in listOf(
                "CMakeLists.txt", "WriteFixtureMetadata.cmake", "WriteFixturePack.cpp", "main.cpp", "generator-input.txt", shaderPath,
            )) {
                val output = root.resolve(path)
                Files.createDirectories(output.parent)
                checkNotNull(javaClass.getResourceAsStream("/reflection-metadata/$path")).use {
                    Files.copy(it, output)
                }
            }
            Files.writeString(shader, "\uFEFF" + Files.readString(shader).replace("\n", "\r\n"))
        }

        fun configure() {
            val slangc = Path.of(TestDependencies.slangd()).resolveSibling("slangc")
            command(
                "cmake", "-G", "Ninja Multi-Config", "-S", root.toString(), "-B", buildDirectory.toString(),
                "-DSLANGC=$slangc", "-DFIXTURE_SHADER=$shaderPath", "-DCMAKE_CONFIGURATION_TYPES=Debug;Release",
            )
        }

        fun build(variant: String) {
            command("cmake", "--build", buildDirectory.toString(), "--config", variant, "--target", "host")
            command(buildDirectory.resolve("$variant/host").toString())
            assertTrue(Files.isRegularFile(packPath(variant)), "The build must produce a pack for $variant")
        }

        fun output(variant: String): Path = buildDirectory.resolve("generated/$variant/bindings.hpp")

        fun benchmark() {
            val active = configuration("Debug")
            val missing = configuration("Release")
            val name = "PlaygroundMaterial"
            val request = ReflectionMetadataLookup.SourcePosition(shader, editorText(shader).indexOf(name))
            val warm = ReflectionMetadataLookup(project)
            val indicator = EmptyProgressIndicator()
            ProgressManager.getInstance().runProcess({
                fun sample(label: String, config: ActiveCppConfiguration, lookup: () -> ReflectionMetadataLookup) {
                    val times = LongArray(200) {
                        val service = lookup()
                        val start = System.nanoTime()
                        val result = service.find(root, config, request, indicator)
                        val elapsed = System.nanoTime() - start
                        check(if (config == missing) result == Unavailable.MISSING_PACK else result is Result.Mapped)
                        elapsed
                    }.sorted()
                    println("reflection $label, n=${times.size}: p50=${times[99] / 1_000} µs; p95=${times[189] / 1_000} µs")
                }
                repeat(40) { warm.find(root, active, request, indicator) }
                sample("cold hit (new lookup caches, warm OS/VFS)", active) { ReflectionMetadataLookup(project) }
                sample("warm hit", active) { warm }
                sample("missing pack", missing) { warm }
            }, indicator)
        }

        fun configuration(variant: String): ActiveCppConfiguration =
            ActiveCppConfiguration.snapshot(project, buildDirectory, variant, "host")

        fun read(
            variant: String,
            config: ActiveCppConfiguration = configuration(variant),
            indicator: ProgressIndicator = EmptyProgressIndicator(),
            source: Document? = null,
            name: String = "PlaygroundMaterial",
            offset: Int = editorText(shader).indexOf(name),
        ): Result<CppTarget> {
            val request = ReflectionMetadataLookup.SourcePosition(shader, offset, source)
            return ProgressManager.getInstance().runProcess<Result<CppTarget>>({
                project.service<ReflectionMetadataLookup>().find(root, config, request, indicator)
            }, indicator)
        }

        fun reverse(variant: String, location: ReflectionLocation): List<ReflectionMetadataLookup.SlangTarget> =
            (reverseResult(variant, location) as? Result.Mapped)?.matches.orEmpty()

        fun reverseResult(variant: String, location: ReflectionLocation): Result<ReflectionMetadataLookup.SlangTarget> {
            val active = configuration(variant)
            val indicator = EmptyProgressIndicator()
            return ProgressManager.getInstance().runProcess<Result<ReflectionMetadataLookup.SlangTarget>>({
                project.service<ReflectionMetadataLookup>().findSlangTargets(root, active, location, indicator)
            }, indicator)
        }

        fun assertBinding(variant: String, result: Result<CppTarget>) {
            val name = "${variant}Payload"
            assertTrue(result is Result.Mapped, "Expected $name from the pack, got $result")
            val matches = (result as Result.Mapped).matches
            assertEquals(listOf(name), matches.map { it.text }, "$variant should use its v1 pack, not the legacy decoy")
            val match = matches.single()
            assertEquals(output(variant), match.location.file.toNioPath())
            assertEquals(editorText(output(variant)).indexOf(name), match.location.offset, "IDE offsets are not byte offsets")
        }

        fun document(path: Path): Document {
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            lateinit var document: Document
            runInEdtAndWait { document = checkNotNull(FileDocumentManager.getInstance().getDocument(file)) }
            return document
        }

        fun edit(document: Document) {
            runInEdtAndWait {
                WriteCommandAction.runWriteCommandAction(project) { document.insertString(document.textLength, "\n// unsaved\n") }
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(document))
            }
        }

        fun changeOutputWithoutChangingMtime() {
            val output = output("Debug")
            val modified = Files.getLastModifiedTime(output)
            Files.writeString(output, Files.readString(output).replace("roughness", "Roughness"))
            Files.setLastModifiedTime(output, modified)
        }

        fun escapeOutput(variant: String) {
            val escaped = root.resolveSibling("outside.hpp")
            Files.move(output(variant), escaped)
            Files.createSymbolicLink(output(variant), escaped)
        }

        fun packPath(variant: String): Path {
            val key = digest("cmake\nhost\n$variant\n")
            return buildDirectory.resolve(".jb-slanglsp/reflection/v1/$key.pack")
        }

        fun duplicateBinding(variant: String) {
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val lengthField = pack.seekBindingCount()
            val countField = pack.position()
            assertEquals(3, pack.int)
            val binding = bytes.copyOfRange(pack.position(), pack.position() + 8 + 4 + 13)
            val recordEnd = Math.toIntExact(pack.getLong(lengthField - 8) + pack.getLong(lengthField))
            pack.putInt(countField, 4)
            pack.putLong(lengthField, pack.getLong(lengthField) + binding.size)
            Files.write(path, bytes.copyOfRange(0, recordEnd) + binding + bytes.copyOfRange(recordEnd, bytes.size))
        }

        fun addDestination(variant: String, prefix: String = ""): Path {
            val name = "AlternatePayload"
            val relative = "generated/$variant/alternate.hpp"
            val declarationStart = "${prefix}struct "
            val contents = "$declarationStart$name {};\n".encodeToByteArray()
            val output = Files.write(buildDirectory.resolve(relative), contents)
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val lengthField = pack.seekBindingCount()
            assertEquals(3, pack.int)
            pack.position(pack.position() + 8)
            val countField = pack.position()
            assertEquals(1, pack.int)

            val insert = pack.position() + 13
            val editorContents = contents.decodeToString().removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            val snapshot = ByteBuffer.allocate(1 + 4 + relative.length + 32 + 4 + 32)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(1).putInt(relative.length).put(relative.encodeToByteArray())
                .put(MessageDigest.getInstance("SHA-256").digest(contents))
                .putInt(editorContents.length)
                .put(MessageDigest.getInstance("SHA-256").digest(editorContents.encodeToByteArray()))
                .array()
            val offset = editorContents.indexOf(name)
            val destination = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(3).putInt(offset).putInt(offset + name.length).put(0).array()
            val reverse = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(offset).putInt(offset + name.length).putInt(0).putInt(0).putInt(1).array()
            val directory = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(3).putInt(reverse.size).array()
            pack.putInt(countField, 2)
            pack.putLong(lengthField, pack.getLong(lengthField) + destination.size)
            pack.putLong(lengthField - 8, pack.getLong(lengthField - 8) + snapshot.size + directory.size)
            pack.seekFileTable()
            val tableLengthField = pack.position()
            val tableEnd = tableLengthField + 4 + pack.int
            assertEquals(3, pack.getInt(pack.position()))
            pack.putInt(pack.position(), 4)
            pack.putInt(tableLengthField, pack.getInt(tableLengthField) + snapshot.size)
            pack.seekReverseDirectory(tableEnd)
            val directoryCount = pack.position()
            assertEquals(1, pack.int)
            val directoryEnd = pack.position() + 8
            pack.putInt(directoryCount, 2)
            Files.write(path, bytes.copyOfRange(0, tableEnd) + snapshot +
                bytes.copyOfRange(tableEnd, directoryEnd) + directory + bytes.copyOfRange(directoryEnd, insert) +
                destination + bytes.copyOfRange(insert, bytes.size) + reverse)
            return output
        }

        private fun ByteBuffer.seekBindingCount(): Int {
            val pack = this
            assertEquals(1, pack.getInt(12), "The fixture has one index entry")
            pack.seekIndex()
            val offset = pack.getLong(pack.position() + 32).toInt()
            val lengthField = pack.position() + 40
            pack.position(offset + 4)
            return lengthField
        }

        fun replaceVariant(variant: String, replacement: String) {
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            pack.position(16)
            repeat(2) { pack.skipText() }
            val encoded = replacement.encodeToByteArray()
            assertEquals(encoded.size, pack.int, "Changing the fixture identity must not shift the index")
            pack.put(encoded)
            val replacementPath = Files.write(path.resolveSibling("replacement.pack"), bytes)
            Files.setLastModifiedTime(replacementPath, Files.getLastModifiedTime(path))
            Files.move(replacementPath, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        fun corruptIndex(variant: String) {
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            pack.seekIndex()
            pack.putLong(pack.position() + 40, Long.MAX_VALUE)
            Files.write(path, bytes)
        }

        fun corruptFirstDestination(variant: String, edit: (ByteBuffer) -> Unit) {
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            pack.seekBindingCount()
            pack.position(pack.position() + 4 + 8 + 4)
            edit(pack)
            Files.write(path, bytes)
        }

        fun redirectFirstReverseEntry(variant: String) {
            val path = packPath(variant)
            val bytes = Files.readAllBytes(path)
            val pack = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val lengthField = pack.seekBindingCount()
            val endOfSourceRecord = Math.toIntExact(pack.getLong(lengthField - 8) + pack.getLong(lengthField))
            val bindingOrdinal = endOfSourceRecord + 8 + 4
            assertEquals(0, pack.getInt(bindingOrdinal))
            pack.putInt(bindingOrdinal, 1)
            Files.write(path, bytes)
        }

        private fun ByteBuffer.seekFileTable() {
            position(16)
            repeat(4) { skipText() }
        }

        private fun ByteBuffer.seekIndex() {
            seekFileTable()
            val tableSize = int
            seekReverseDirectory(position() + tableSize)
            val count = int
            position(position() + count * 8)
        }

        private fun ByteBuffer.seekReverseDirectory(tableEnd: Int) {
            position(tableEnd)
            val inputs = int
            position(position() + inputs * 4)
        }

        private fun ByteBuffer.skipText() {
            val length = int
            position(position() + length)
        }

        private fun command(vararg args: String) {
            val log = root.resolve("fixture.log")
            val process = ProcessBuilder(*args).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS)) { "Timed out: ${args.joinToString(" ")}" }
                assertEquals(0, process.exitValue(), Files.readString(log))
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }

        private fun digest(value: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))

        private fun editorText(path: Path): String =
            Files.readString(path).removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    }

    private class VariantFixtureType : ConfigurationTypeBase(
        "SlangContractFixture", "Slang contract fixture", "Run selection for reflection contract tests",
        NotNullLazyValue.createValue { AllIcons.General.Information },
    ) {
        val factory = object : ConfigurationFactory(this) {
            override fun getId(): String = "SlangContractFixture"

            override fun createTemplateConfiguration(project: Project) = VariantFixtureRunConfiguration(project, this)
        }

        init {
            addFactory(factory)
        }
    }

    // CMake's optional model is read through the run configuration's reflected API.
    class VariantFixtureRunConfiguration(project: Project, factory: ConfigurationFactory) :
        RunConfigurationBase<Any>(project, factory, "Slang contract fixture") {
        var build: FixtureCMakeBuild? = null

        @Suppress("unused", "UnusedParameters") // ActiveCppConfiguration looks up this exact signature.
        fun getBuildAndRunConfigurations(target: ExecutionTarget): FixtureCMakeSelection? = build?.let(::FixtureCMakeSelection)

        override fun getConfigurationEditor() = error("The fixture has no configuration editor")

        override fun getState(executor: Executor, environment: ExecutionEnvironment) = null
    }

    class FixtureCMakeSelection(
        @Suppress("unused") // ActiveCppConfiguration reads this field by name.
        @JvmField
        val buildConfiguration: FixtureCMakeBuild,
    )

    class FixtureCMakeBuild(
        @Suppress("unused") // ActiveCppConfiguration calls this getter by name.
        val configurationGenerationDir: File,
        @Suppress("unused")
        val buildType: String,
    ) {
        val target = FixtureCMakeTarget("host")
    }

    class FixtureCMakeTarget(val name: String)
}
