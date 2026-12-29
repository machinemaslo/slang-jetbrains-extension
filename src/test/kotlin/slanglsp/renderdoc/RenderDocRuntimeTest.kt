package slanglsp.renderdoc

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@Tag("gpu")
internal class RenderDocRuntimeTest {
    @Tag("renderdoc")
    @Tag("windowsReplay")
    @Test
    @EnabledOnOs(OS.WINDOWS)
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_WINDOWS_FRAMES", matches = ".+")
    fun nativeWindowsFrames() = runBlocking(Dispatchers.IO) {
        val directory = Path.of(System.getenv("SLANG_RENDERDOC_WINDOWS_FRAMES"))
        val runtime = RenderDocRuntime()
        try {
            runtime.checkWindowsFrames(directory)
        } finally {
            runtime.closeSession()
        }
    }

    private suspend fun RenderDocRuntime.checkWindowsFrames(directory: Path) {
        for (api in listOf("Vulkan", "D3D11", "D3D12")) {
            val path = directory.resolve("$api.rdc")
            val capture = inspect(path)
            assertEquals(api, capture.header.api)
            assertTrue(capture.analysis.events.isNotEmpty())
            assertTrue(capture.analysis.shaders.isNotEmpty())
            closeSession()
            assertEquals(capture.sha256, inspect(path).sha256)
            if (api == "D3D12") {
                val event = capture.analysis.events.first { it.shaders.isNotEmpty() }
                val query = ReplayQuery(QueryKind.PIPELINE, event = event.id)
                val report = inspectResource(
                    captureRevision(path), installation(), RenderDocOperation.Detail(query),
                ) { true }
                assertTrue(report.properties.any { it.label == "RootSignature" })
                assertTrue(event.push.none { it.source == "PushConstants" })
            }
        }
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.MAC)
    fun unavailableReplayDoesNotDisableShaderFacts(@TempDir temp: Path) = runBlocking {
        val failure = runCatching {
            RenderDocRuntime().installation(RenderDocSettings(temp.toString(), null, null, ""))
        }.exceptionOrNull()
        assertEquals(Failure.UNAVAILABLE, (failure as RenderDocException).reason)
        val text = """struct Out { float4 color : SV_Target0; }; [shader("fragment")] Out main() { return {}; }"""
        assertTrue(slanglsp.gpu.connections.shaderFacts(text).any { it.name == "color" })
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.LINUX)
    fun cachesMissingBindingsUntilRefreshOrSettingsChange(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val runtime = RenderDocRuntime()
        val attempts = temp.resolve("attempts")
        val settings = RenderDocSettings(temp.toString(), null, null, "")
        executable(temp, """
            echo probe >> "$attempts"
            echo '{"protocol":1,"error":"BINDINGS"}' > reply.json
        """.trimIndent())
        repeat(5) {
            val error = runCatching { runtime.installation(settings) }.exceptionOrNull()
            assertEquals(Failure.BINDINGS, (error as RenderDocException).reason)
        }
        assertEquals(listOf("probe"), Files.readAllLines(attempts))
        val ready = """echo '{"protocol":1,"data":{"version":"1.46","apis":[],"gpus":[]}}' > reply.json"""
        executable(temp, ready)
        assertEquals("1.46", runtime.installation(settings, refresh = true).version)
        val other = settings.copy(installation = temp.resolve("missing").toString())
        val error = runCatching { runtime.installation(other) }.exceptionOrNull()
        assertEquals(Failure.UNAVAILABLE, (error as RenderDocException).reason)
        val source = """struct Out { float4 color : SV_Target0; }; [shader("fragment")] Out main() { return {}; }"""
        assertTrue(slanglsp.gpu.connections.shaderFacts(source).any { it.name == "color" })
        assertEquals("1.46", runtime.installation(settings).version)
    }

    @Tag("fast")
    @Test
    fun rejectsMalformedWorkerResponses() {
        val replies = listOf(
            """{"protocol":"1","data":{"version":"1.46","apis":[],"gpus":[]}}""",
            """{"protocol":1,"data":{"version":"1.46","apis":[42],"gpus":[]}}""",
            """{"protocol":1,"error":"unrecognized"}""",
            """{"protocol":1,"data":null}""",
        )
        for (reply in replies) {
            val error = assertThrows(RenderDocException::class.java) {
                RenderDocOperation.Probe.reply(reply.toByteArray())
            }
            assertEquals(Failure.PROTOCOL, error.reason)
        }
    }

    @Tag("renderdoc")
    @Test
    @EnabledIfEnvironmentVariable(named = "SLANG_RENDERDOC_CAPTURE", matches = ".+")
    fun readsStandalonePlaygroundCapture(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val source = Path.of(System.getenv("SLANG_RENDERDOC_CAPTURE"))
        val copy = Files.copy(source, temp.resolve("unrelated name.rdc"))
        val runtime = RenderDocRuntime()
        val install = runtime.installation()
        assertSame(install, runtime.installation())
        assertNotNull(install.qrenderdoc)
        assertNotNull(install.renderdoccmd)
        assertTrue("Vulkan" in install.compiledApis, install.toString())
        val header = runtime.header(copy)
        assertEquals("Vulkan", header.api)
        assertEquals(ReplaySupport.SUPPORTED, header.support)
        val metadata = try {
            val first = runtime.inspect(copy)
            assertTrue(checkNotNull(runtime.lastTiming).initialization > 0)
            val second = runtime.inspect(source)
            assertEquals(0L, checkNotNull(runtime.lastTiming).initialization)
            assertEquals(first.sha256, second.sha256)
            first
        } finally {
            runtime.closeSession()
        }
        assertEquals(header, metadata.header)
        assertEquals("Slang Playground", metadata.application)
        assertEquals(2L, metadata.drawCount)
        assertEquals(0L, metadata.dispatchCount)
        assertEquals(setOf("Pixel", "Vertex"), metadata.shaderStages)
        assertTrue(metadata.hasDebugSources)
        assertNotNull(metadata.recordedGpu)
        assertEquals(null, metadata.frameNumber)
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(copy))
        assertEquals(HexFormat.of().formatHex(digest), metadata.sha256)
        Files.writeString(copy, "invalid")
        val error = runCatching { runtime.header(copy) }.exceptionOrNull()
        assertEquals(Failure.OPEN, (error as RenderDocException).reason)
        assertEquals(1L, Files.list(temp).use { it.count() })
        val frame = metadata.analysis
        assertEquals(install.version, frame.renderDoc)
        assertEquals(3, frame.shaders.size)
        assertTrue(frame.shaders.values.all { it.encoding == "SPIRV" && it.binary.length == 64 })
        val output = frame.events.single { it.id == 8L }.accesses.single { it.slot == 1L }
        val input = frame.events.single { it.id == 14L }.accesses.single { it.mode == AccessMode.READ }
        assertEquals(output.resource, input.resource)
        assertTrue(output.partial)
        assertTrue(output.directColor)
        assertEquals("PS_Resource", input.evidence)
        assertTrue(frame.resources.any { it.id == input.resource && it.width == 256L && it.height == 256L })
        assertTrue(frame.resources.any { it.id == input.view && input.resource in it.parents })
        assertTrue(frame.resources.any { it.id == input.store && it.kind == "DescriptorStore" })
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.LINUX)
    fun standalonePythonPreflightsUnsupportedCaptureWithoutReplay(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        // Exercise the standalone interpreter lifecycle on distributions with only embedded bindings.
        val module = temp.resolve("renderdoc.py")
        Files.writeString(module, """
            from pathlib import Path
            from types import SimpleNamespace

            log = Path(__file__).with_suffix(".log")
            GlobalEnvironment = object
            ResultCode = SimpleNamespace(Succeeded=0)
            ReplaySupport = SimpleNamespace(Unsupported=SimpleNamespace(name="Unsupported"))
            GetVersionString = lambda: "1.46"

            def InitialiseReplay(env, args):
                log.write_text("init")

            def ShutdownReplay():
                assert log.read_text() == "closed"
                log.write_text("shutdown")

            class OpenCaptureFile:
                def GetAvailableGPUs(self): return []
                def OpenFile(self, *args): return 0
                def DriverName(self): return "Unavailable"
                def RecordedMachineIdent(self): return "remote"
                def LocalReplaySupport(self): return ReplaySupport.Unsupported
                def OpenCapture(self, *args): raise AssertionError("unexpected replay")
                def Shutdown(self): log.write_text("closed")
        """.trimIndent() + "\n")
        val settings = RenderDocSettings(temp.toString(), "/usr/bin/python3", temp.toString(), "")
        val runtime = RenderDocRuntime()
        val capture = Files.createFile(temp.resolve("remote.rdc"))
        assertTrue(runtime.installation(settings).host.standalone)
        assertEquals(ReplaySupport.UNSUPPORTED, runtime.header(capture, settings).support)
        val failure = runCatching { runtime.inspect(capture, settings) }.exceptionOrNull()
        assertEquals(Failure.UNSUPPORTED, (failure as RenderDocException).reason)
        assertEquals("shutdown", Files.readString(temp.resolve("renderdoc.log")))
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.LINUX)
    fun installationChangeInvalidatesProbeAndRejectsOtherProtocols(@TempDir temp: Path) {
        val runtime = RenderDocRuntime()
        fun settings(name: String, protocol: Int): RenderDocSettings {
            val directory = Files.createDirectory(temp.resolve(name))
            executable(directory, """
                echo '{"protocol":$protocol,"data":{"version":"1.46","apis":[],"gpus":[]}}' > reply.json
            """.trimIndent())
            return RenderDocSettings(directory.toString(), null, null, "")
        }
        val valid = settings("valid", 1)
        val invalid = settings("other", 2)
        assertEquals("1.46", runBlocking { runtime.installation(valid) }.version)
        val error = assertThrows(RenderDocException::class.java) {
            runBlocking { runtime.installation(invalid) }
        }
        assertEquals(Failure.PROTOCOL, error.reason)
        val missing = valid.copy(installation = temp.resolve("absent").toString())
        val unavailable = assertThrows(RenderDocException::class.java) {
            runBlocking { runtime.installation(missing) }
        }
        assertEquals(Failure.UNAVAILABLE, unavailable.reason)
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.LINUX)
    fun cancellationTerminatesReplayAndRemovesItsWorkspace(@TempDir temp: Path) = runBlocking(Dispatchers.IO) {
        val start = temp.resolve("worker")
        executable(temp, """
            echo "$$" > "$start"
            pwd >> "$start"
            exec sleep 60
        """.trimIndent())
        val runtime = RenderDocRuntime()
        val task = launch { runtime.installation(RenderDocSettings(temp.toString(), null, null, "")) }
        withTimeout(5.seconds) {
            while (!Files.exists(start) || Files.readAllLines(start).size < 2) {
                delay(10.milliseconds)
            }
            task.cancelAndJoin()
        }
        val (pid, directory) = Files.readAllLines(start)
        assertFalse(ProcessHandle.of(pid.toLong()).isPresent)
        assertFalse(Files.exists(Path.of(directory)))
    }

    @Tag("platform")
    @Test
    @EnabledOnOs(OS.LINUX)
    fun boundsHungProcesses() {
        val error = assertThrows(RenderDocException::class.java) {
            RenderDocWorker.runProcess(ProcessBuilder("/bin/sleep", "60"), 1)
        }
        assertEquals(Failure.TIMEOUT, error.reason)
    }

    private fun executable(directory: Path, script: String) {
        val executable = Files.writeString(directory.resolve("qrenderdoc"), "#!/bin/sh\n$script\n")
        assertTrue(executable.toFile().setExecutable(true))
    }
}
