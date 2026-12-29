package slanglsp.gpu

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

@Tag("fast")
@Tag("gpu")
internal class ArchitectureTest {
    @Test
    fun dependenciesPointAwayFromTheEditor() {
        val root = Path.of("src/main/kotlin/slanglsp")
        val editor = """slanglsp\.editor|javax\.swing|java\.awt"""
        val query = """slanglsp\.gpu\.connections\.query"""
        val platform = """com\.intellij\.(?!openapi\.progress\.ProgressManager\b)"""
        val history = setOf("CaptureHistory.kt", "ConnectionIndex.kt", "RecordedObservations.kt", "RecordedConnections.kt")
        Files.walk(root).use { paths ->
            for (file in paths.filter { it.toString().endsWith(".kt") }) {
                val code = Files.readString(file)
                val owner = code.lineSequence().first { it.startsWith("package ") }.removePrefix("package ").trim()
                val feature = owner.removePrefix("slanglsp.gpu.").substringBefore('.')
                val forbidden = when {
                    owner.startsWith("slanglsp.renderdoc") -> """slanglsp\.gpu\b"""
                    feature == "model" -> """$editor|com\.intellij|kotlinx\.|org\.|slanglsp\.(?!gpu\.model\b)"""
                    owner.startsWith("slanglsp.gpu.connections.index") ->
                        """$editor|$query|slanglsp\.(?:compiler|renderdoc|gpu\.runtime)\b"""
                    feature == "runtime" && file.fileName.toString() in history ->
                        """$editor|$platform|$query|Runtime(?:File|Source|Fragment|Index|Connection)|ShaderWorkspace|ResourceVersions"""
                    feature == "runtime" && file.fileName.toString() in setOf("ShaderIdentity.kt", "ResourceVersions.kt") ->
                        """$editor|$platform|$query|Runtime(?:File|Fragment|Index)|CaptureQueries"""
                    feature == "runtime" -> "$editor|$query"
                    owner.startsWith("slanglsp.gpu.connections.query") -> editor
                    feature in setOf("connections", "dependencies", "bindings", "buffers", "interfaces") -> {
                        val allowed = """language|analysis\.sourceDigest|gpu\.(?:model|$feature)"""
                        """$editor|$platform|$query|slanglsp\.gpu\.connections\.index|slanglsp\.(?!(?:$allowed)\b)"""
                    }
                    owner.startsWith("slanglsp.gpu.") -> editor
                    else -> continue
                }
                // Match imports as well as fully qualified references in declarations and bodies.
                val dependency = Regex("""\b($forbidden)""").find(code)
                assertNull(dependency?.value, file.toString())
            }
        }
    }
}
