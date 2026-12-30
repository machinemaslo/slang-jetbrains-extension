package slanglsp.gpu.validation

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import slanglsp.SlangBundle.message
import slanglsp.build.targets.artifactDetails
import slanglsp.build.targets.metalFunction

@Tag("fast")
@Tag("gpu")
internal class RecordedTargetTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_TARGET_REPLAY", matches = "(?s).*")
    fun recordedStageInterfaces() = runBlocking(Dispatchers.IO) {
        val root = checkNotNull(System.getenv("SLANG_TARGET_REPLAY"))
        require(root.isNotBlank()) { "Empty SLANG_TARGET_REPLAY" }
        for (platform in children(Path.of(root), setOf("linux", "win32", "darwin"))) {
            val directories = children(platform, setOf("spirv", "dxil", "dxbc", "details"))
            require(directories.any { it.fileName.toString() != "details" })
            for (target in directories) {
                if (target.fileName.toString() == "details") {
                    checkDetails(target)
                    continue
                }
                val files = setOf("vertex.bin", "matching.bin", "mismatch.bin")
                val stripped = files.map { it.replace(".bin", ".stripped.bin") }
                val spirv = target.fileName.toString() == "spirv"
                val required = if (spirv) files + "fill.bin" else files
                val entries = children(target, required + stripped)
                if (spirv) checkBuffer(target.resolve("fill.bin"))
                checkTriple(target, "")
                if (entries.size > required.size) checkTriple(target, ".stripped")
            }
        }
    }

    private fun checkDetails(directory: Path) {
        val platform = directory.parent.fileName.toString()
        val names = setOf("wgsl.bin", "metallib.bin", "ptx.bin", "llvm-shader-ir.bin")
        for (file in children(directory, names)) {
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            val target = file.fileName.toString().removeSuffix(".bin")
            val expected = when (target) {
                "wgsl" -> message("build.output.wgsl.directives", "requires immediate_address_space;")
                "ptx" -> message("build.output.ptx.target", "8.8", "sm_75")
                "llvm-shader-ir" -> {
                    val triple = when (platform) {
                        "win32" -> "x86_64-pc-windows-msvc"
                        "linux" -> "x86_64-unknown-linux-gnu"
                        else -> error("Unverified LLVM target on $platform")
                    }
                    message("build.output.llvm.triple", triple)
                }
                "metallib" -> {
                    val header = Files.newInputStream(file).use { it.readNBytes(4096) }
                    val size = Files.size(file)
                    val end = 92 + ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(92)
                    require(end in 110..header.size)
                    for (length in 0 until end) {
                        assertEquals(null, metalFunction(header.copyOf(length), size))
                    }
                    for (index in listOf(0, 16, 24, 32, 88, 92, 96, 100, 108, end - 4)) {
                        val damaged = header.clone()
                        damaged[index] = -1
                        assertEquals(null, metalFunction(damaged, size))
                    }
                    message("build.output.metal.function", "main_0")
                }
                else -> error(target)
            }
            assertEquals(expected, artifactDetails(file, target), file.toString())
        }
    }

    private fun checkBuffer(path: Path) {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val artifact = readPipelineArtifact(path, "spirv", "main", "compute")
        check(artifact is PipelineArtifact.Spirv)
        val binding = artifact.module.descriptors.entries.single { (address, _) ->
            address.set == 2 && address.binding == 2
        }
        val tiles = checkNotNull(binding.value)
        assertEquals("tiles", tiles.name)
        assertEquals(48L, tiles.stride)
        assertEquals(mapOf("scale" to 0L, "tint" to 16L, "weight" to 32L), tiles.offsets)
    }

    private fun children(directory: Path, names: Set<String>): List<Path> {
        require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Invalid replay directory: $directory" }
        val entries = Files.list(directory).use { it.toList() }
        require(entries.isNotEmpty() && entries.all { it.fileName.toString() in names }) {
            "Empty or unexpected replay inventory: $directory"
        }
        return entries
    }

    private fun checkTriple(directory: Path, suffix: String) {
        val target = directory.fileName.toString()
        fun decode(name: String, stage: String, width: Int): PipelineArtifact {
            val path = directory.resolve("$name$suffix.bin")
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid fixture: $path" }
            val artifact = readPipelineArtifact(path, target, "main", stage)
            if (artifact is PipelineArtifact.Spirv) {
                assertEquals("spirv", target)
                val fields = if (stage == "vertex") artifact.module.outputs else artifact.module.inputs
                val field = checkNotNull(fields[2L]) { "Missing location 2 in $path" }
                assertEquals("float$width", shaderType(field.type, field.components), path.toString())
                return artifact
            }

            check(artifact is PipelineArtifact.DirectX) { "Cannot decode $path" }
            val module = artifact.module
            assertEquals(target == "dxil", module.dxil, path.toString())
            val field = checkNotNull(module.fields["TEXCOORD" to 2]) { "Missing TEXCOORD2 in $path" }
            assertEquals("float.${"xyz".take(width)}", field.describe(), path.toString())
            return artifact
        }

        val vertex = decode("vertex", "vertex", 2)
        val matching = decode("matching", "fragment", 2)
        val mismatch = decode("mismatch", "fragment", 3)
        val link = PipelineLink(
            target, PipelineEntry("vertex.slang", "main"), PipelineEntry("fragment.slang", "main"), null, null,
        )
        assertEquals(emptyList<String>(), link.problems(vertex, matching), directory.toString())
        val warning = if (target == "spirv") {
            message("gpu.pipeline.stage", target, "2", "float3", link.producer.path, "float2")
        } else {
            message("gpu.pipeline.semantic", target, "TEXCOORD", "2", "float.xyz", link.producer.path, "float.xy")
        }
        assertEquals(listOf(warning), link.problems(vertex, mismatch), directory.toString())
    }
}
