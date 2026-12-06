package slanglsp.reflection

import com.intellij.openapi.progress.EmptyProgressIndicator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Arrays
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import slanglsp.TestDependencies

@EnabledOnOs(OS.LINUX) // Runs a native generator and creates a filesystem symlink.
internal class ReflectionWriterTest {
    @ParameterizedTest
    @ValueSource(strings = ["c++17", "c++20", "c++23"])
    fun emitsIndexedVariantPacksWithoutRewritingGeneratorOutputs(standard: String, @TempDir root: Path) {
        val workspace = Files.createDirectory(root.resolve("shader project"))
        val build = Files.createDirectory(root.resolve("separate build directory"))
        val header = ReflectionHeaderRegistry.HEADER_NAME
        copyResource("/reflection/$header", root.resolve(header))
        val generator = root.resolve("generator.cpp")
        copyResource("/reflection-writer/generator.cpp", generator)
        val executable = root.resolve("generator")
        val sdk = Path.of(TestDependencies.slangd()).parent.parent.parent
        val libraries = sdk.resolve("lib")
        command(
            root.resolve("compile.log"), "c++", "-std=$standard", "-Wall", "-Wextra", "-Werror", "-pedantic",
            "-isystem", sdk.resolve("include").toString(), generator.toString(),
            "-L", libraries.toString(), "-Wl,-rpath,$libraries", "-lslang-compiler", "-o", executable.toString(),
        )
        command(root.resolve("run.log"), executable.toString(), workspace.toString(), build.toString())

        val debug = packPath(build, "Debug")
        val release = packPath(build, "Release")
        val paths = Files.list(debug.parent).use { files -> files.toList().toSet() }
        assertEquals(setOf(debug, release), paths, "Exactly one file per variant and no temporary files")
        val pack = Index(debug, "Debug")
        assertEquals(1, pack.count)
        assertEquals(0, Index(release, "Release").count)
        assertNull(pack.record("retired.slang"), "Full replacement must remove omitted shaders")

        val sourcePath = "café material.slang"
        val material = checkNotNull(pack.record(sourcePath))
        val source = pack.files[material.int]
        assertEquals(sourcePath, source.path)
        val sourceBytes = Files.readAllBytes(workspace.resolve(sourcePath))
        assertArrayEquals(sha256(sourceBytes), source.hash)
        assertArrayEquals(sha256(sourceBytes.editorText().encodeToByteArray()), source.editorHash)
        val input = pack.inputs.single { it.path == "build receipt.bin" }
        assertEquals(0, input.root)
        assertEquals("build receipt.bin", input.path)
        assertArrayEquals(sha256(ByteArray(128 * 1024 + 17)), input.hash)

        assertEquals(1, material.int, "One binding")
        assertRange(sourceBytes, material, "Paint")
        assertEquals(2, material.int, "Two destinations")
        val cppBytes = Files.readAllBytes(build.resolve("bindings.hpp"))
        val outputId = pack.files.indexOfFirst { it.path == "bindings.hpp" }
        val output = pack.files[outputId]
        assertEquals(1, output.root)
        assertArrayEquals(sha256(cppBytes), output.hash)
        assertArrayEquals(sha256(cppBytes.editorText().encodeToByteArray()), output.editorHash)
        assertEquals(3, pack.files.size, "The two destinations share one file table entry")
        assertTrue(source in pack.inputs, "A declaration file and compiler input share one file table entry")
        for (name in listOf("HostPaint", "HostPaintView")) {
            assertEquals(outputId, material.int)
            assertRange(cppBytes, material, name)
            assertEquals(0, material.get().toInt(), "Declaration relationship")
        }
        assertEquals(0, material.remaining())
        assertTrue("\r\n" in cppBytes.decodeToString(), "The writer must not normalize the generated file")

        FileChannel.open(debug).use { channel ->
            val indicator = EmptyProgressIndicator()
            val identity = ReflectionBuildIdentity("cmake", "render target", "Debug", "")
            val index = ReflectionPack.index(channel, identity, indicator)
            assertNull(index.shader(channel, "retired.slang", indicator))
            val mapped = checkNotNull(index.shader(channel, sourcePath, indicator))
            assertEquals(listOf("HostPaint", "HostPaintView"), mapped.bindings.single().destinations.map { cppBytes.text(it.range) })
            val key = ReflectionPack.FileKey(ReflectionPack.Root.BUILD, "bindings.hpp")
            val reverse = checkNotNull(index.reverse({ channel }, key, indicator))
            val hostPaint = checkNotNull(mapped.bindings.single().destinations.firstOrNull { cppBytes.text(it.range) == "HostPaint" })
            val entry = reverse.at({ error("A cached single-block reverse record needs no channel") }, hostPaint.range.begin, indicator).single()
            assertEquals(ReflectionPack.ReverseEntry(hostPaint.range, 0, 0, 0), entry)
            assertEquals(ReflectionPack.shaderId(sourcePath), index.shaderId(entry.shader))
        }

        val projectIdentity = ReflectionBuildIdentity("msbuild", "host/Renderer.vcxproj", "Checked", "x64")
        val projectPack = ReflectionPack.path(build.resolve("project-build"), projectIdentity)
        FileChannel.open(projectPack).use { channel ->
            ReflectionPack.index(channel, projectIdentity, EmptyProgressIndicator())
        }

        val recorderIdentity = ReflectionBuildIdentity("cmake", "render target", "Recorder", "")
        val recorderPack = ReflectionPack.path(build.resolve("recorder"), recorderIdentity)
        FileChannel.open(recorderPack).use { channel ->
            val indicator = EmptyProgressIndicator()
            val index = ReflectionPack.index(channel, recorderIdentity, indicator)
            val dependency = index.inputs.snapshots.single { it.file.path == "recorder_entry.slang" }
            assertArrayEquals(sha256(Files.readAllBytes(workspace.resolve(dependency.file.path))), dependency.hash)
            assertNull(dependency.editorLength)
            assertArrayEquals(ByteArray(32), dependency.editorHash)
            val derived = mutableListOf<ReflectionPack.Destination>()
            for ((path, sourceName, generatedName) in listOf(
                Triple("recorder_shared.slang", "RecordedPaint", "HostPaint"),
                Triple("recorder_memory.slang", "MemoryPaint", "HostPaintView"),
            )) {
                val mapped = checkNotNull(index.shader(channel, path, indicator))
                val mapping = mapped.bindings.single()
                assertEquals(sourceName, Files.readAllBytes(workspace.resolve(path)).text(mapping.source))
                val declaration = mapping.destinations.single { it.relationship == ReflectionRelationship.DECLARATION }
                assertEquals(generatedName, cppBytes.text(declaration.range))
                val descriptor = mapping.destinations.single { it.relationship == ReflectionRelationship.DERIVED_VALUE }
                assertEquals("{\n    16, 4\n}", cppBytes.text(descriptor.range))
                derived += descriptor
            }
            assertEquals(derived.first(), derived.last(), "Both source files share the same output range and snapshot")
            assertTrue(derived.first().snapshot in index.inputs.snapshots, "A mapped output can also be a tracked input")
            val reverse = checkNotNull(index.reverse({ channel }, derived.first().snapshot.file, indicator))
            assertEquals(2, reverse.at({ channel }, derived.first().range.begin, indicator).size)
        }

        assertTypedOrigins(workspace, build.resolve("recorder"))
    }

    private fun assertTypedOrigins(workspace: Path, build: Path) {
        val identity = ReflectionBuildIdentity("cmake", "render target", "Typed", "")
        val path = "typed-origins.slang"
        val source = Files.readAllBytes(workspace.resolve(path))
        val generated = Files.readAllBytes(build.resolve("typed-origins.hpp"))
        FileChannel.open(ReflectionPack.path(build, identity)).use { channel ->
            val indicator = EmptyProgressIndicator()
            val index = ReflectionPack.index(channel, identity, indicator)
            assertNull(index.shader(channel, "remapped.slang", indicator))
            assertNull(index.shader(channel, "macro-origin.slang", indicator))
            val mapped = checkNotNull(index.shader(channel, path, indicator))
            val expected = listOf(
                Triple("CppLeft", "Twin", "Twin { float shade"),
                Triple("CppRight", "Twin", "Twin { int shade"),
                Triple("CppBox", "Box", "Box<T>"),
                Triple("CppBoxView", "Box", "Box<T>"),
                Triple("CppBoxNested", "Nested", "Nested { T element"),
                Triple("cppFloatBoxField", "item", "item;"),
                Triple("cppIntBoxField", "item", "item;"),
                Triple("cppFloatBoxWeight", "weight", "weight;"),
                Triple("cppIntBoxWeight", "weight", "weight;"),
                Triple("CppKind", "PaintKind", "PaintKind {"),
                Triple("cppKindMember", "Flat", "Flat, Glossy"),
                Triple("cppParameter", "paintParameters", "paintParameters;"),
                Triple("cppField", "shade", "shade;"),
                Triple("cppFunction", "shade", "shade(int value)"),
                Triple("cppLeftIdentity", "identity", "identity<T>"),
                Triple("cppRightIdentity", "identity", "identity<T>"),
                Triple("cppEntry", "paintMain", "paintMain()"),
            )
            val mappings = mapped.bindings.flatMap { binding ->
                binding.destinations.map { destination ->
                    val name = generated.text(destination.range)
                    assertEquals(ReflectionRelationship.DECLARATION, destination.relationship, name)
                    name to binding.source
                }
            }
            assertEquals(expected.size, mappings.size)
            val byDestination = mappings.toMap()
            assertEquals(expected.map { it.first }.toSet(), byDestination.keys)
            for ((generatedName, sourceName, sourcePrefix) in expected) {
                val declaration = byDestination.getValue(generatedName)
                assertEquals(sourceName, source.text(declaration))
                assertEquals(source.editorText().indexOf(sourcePrefix), declaration.begin, generatedName)
            }
        }
    }

    private fun assertRange(bytes: ByteArray, declaration: ByteBuffer, expected: String) {
        val start = declaration.int
        val end = declaration.int
        val content = bytes.editorText()
        assertEquals(expected, content.substring(start, end))
        assertEquals(content.indexOf(expected), start)
    }

    private class Index(path: Path, configuration: String) {
        class FileSnapshot(val root: Int, val path: String, val hash: ByteArray, val editorHash: ByteArray)

        private val pack = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        val count: Int
        val files: List<FileSnapshot>
        val inputs: List<FileSnapshot>
        private val keys: List<ByteArray>
        private val ranges: List<Pair<Int, Int>>

        init {
            assertArrayEquals("JBSLRPK\u0001".encodeToByteArray(), pack.bytes(8))
            assertEquals(1, pack.int)
            count = pack.int
            assertEquals(listOf("cmake", "render target", configuration, ""), List(4) { pack.text() })
            val tableSize = pack.int
            val tableEnd = pack.position() + tableSize
            files = List(pack.int) {
                val root = pack.get().toInt()
                val name = pack.text()
                val hash = pack.bytes(32)
                pack.int // Editor text length
                FileSnapshot(root, name, hash, pack.bytes(32))
            }
            assertEquals(tableEnd, pack.position())
            inputs = List(pack.int) { files[pack.int] }
            val reverseBytes = List(pack.int) {
                assertTrue(pack.int in files.indices)
                pack.int
            }.sum()
            val firstRecord = pack.position() + count * 48
            val indexKeys = ArrayList<ByteArray>(count)
            val indexRanges = ArrayList<Pair<Int, Int>>(count)
            fun expectedEnd(): Int = indexRanges.lastOrNull()?.let { (start, size) -> start + size } ?: firstRecord
            while (indexRanges.size < count) {
                val key = pack.bytes(32)
                val previous = indexKeys.lastOrNull()
                assertTrue(previous == null || Arrays.compareUnsigned(previous, key) < 0, "Index keys must be sorted")
                indexKeys += key
                val start = Math.toIntExact(pack.long)
                val size = Math.toIntExact(pack.long)
                assertEquals(expectedEnd(), start, "Index entries must be contiguous and follow the index")
                indexRanges.add(start to size)
            }
            keys = indexKeys
            ranges = indexRanges
            assertEquals(pack.limit(), expectedEnd() + reverseBytes, "No trailing bytes outside records")
        }

        fun record(sourcePath: String): ByteBuffer? {
            val key = sha256(sourcePath.encodeToByteArray())
            val index = keys.binarySearch { Arrays.compareUnsigned(it, key) }
            if (index < 0) {
                return null
            }
            val (offset, length) = ranges[index]
            return pack.slice(offset, length).order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    private fun packPath(build: Path, configuration: String): Path {
        val key = sha256("cmake\nrender target\n$configuration\n".encodeToByteArray())
        return build.resolve(".jb-slanglsp/reflection/v1/${HexFormat.of().formatHex(key)}.pack")
    }

    private fun copyResource(name: String, target: Path) {
        checkNotNull(javaClass.getResourceAsStream(name)).use {
            Files.copy(it, target)
        }
    }

    private fun command(log: Path, vararg args: String) {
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
}

private fun ByteBuffer.bytes(size: Int): ByteArray = ByteArray(size).also { get(it) }

private fun ByteBuffer.text(): String = bytes(int).decodeToString(throwOnInvalidSequence = true)

private fun ByteArray.editorText(): String =
    decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

private fun ByteArray.text(range: ReflectionPack.EditorRange): String = editorText().substring(range.begin, range.end)

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
