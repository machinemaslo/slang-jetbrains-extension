package slanglsp.renderdoc

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
@Tag("gpu")
@Tag("platform")
@Tag("gpuFaultTest")
internal class ReplaySessionTest {
    @TempDir
    lateinit var temp: Path

    private val operation = RenderDocOperation.Images(listOf(ImageRequest("missing", 1, false, 0, 0)))

    // Exercise the packaged Python entry point without requiring a GPU or a real capture.
    private fun installation(): RenderDocInstallation {
        Files.writeString(temp.resolve("renderdoc.py"), """
            from pathlib import Path
            from types import SimpleNamespace
            import os
            import sys
            import time

            root = Path(__file__).parent
            def log(value):
                with (root / "log").open("a") as out:
                    print(value, file=out)
                if value == "init":
                    (root / "workspace").write_text(os.getcwd())
                    if (root / "profile").exists():
                        import pwd
                        native = Path(pwd.getpwuid(os.getuid()).pw_dir) / ".renderdoc"
                        assert native.samefile(Path.cwd() / ".renderdoc")
                        cache = native / "vkshaders.cache"
                        log(cache.read_text() if cache.exists() else "cold")
                        cache.write_text("warm")
                    if (root / "startup-crash").exists():
                        os._exit(17)

            GlobalEnvironment = object
            ReplayOptions = object
            ResultCode = SimpleNamespace(Succeeded=0)
            ReplaySupport = SimpleNamespace(Unsupported=1)
            ReplayOutputType = SimpleNamespace(Texture=1)
            CreateHeadlessWindowingData = lambda *_: None
            InitialiseReplay = lambda *_: log("init")
            ShutdownReplay = lambda: log("shutdown")

            class OpenCaptureFile:
                def OpenFile(self, path, *_):
                    log(Path(path).name)
                    return 0
                def LocalReplaySupport(self): return 0
                def OpenCapture(self, *_): return 0, Controller()
                def Shutdown(self): log("file closed")

            class Controller:
                def GetRootActions(self): return []
                def GetTextures(self):
                    if (root / "once").exists():
                        (root / "once").unlink()
                        os._exit(17)
                    if (root / "crash").exists():
                        print("x" * 100000 + "driver failed", file=sys.stderr, flush=True)
                        os._exit(17)
                    if (root / "hang").exists():
                        (root / "pid").write_text(str(os.getpid()))
                        time.sleep(60)
                    return []
                def CreateOutput(self, *_): return SimpleNamespace(Shutdown=lambda: None)
                def Shutdown(self): log("controller closed")
        """.trimIndent() + "\n")
        return RenderDocInstallation(
            ReplayHost(Path.of("/usr/bin/python3"), true, temp), "test", null, null, emptySet(), emptySet(), emptyList(), true,
        )
    }

    @Test
    fun privateSnapshotsSurviveCleanShutdownAndRejectIncompatibleDrivers() {
        val store = temp.resolve("snapshots")
        val host = installation().copy(vulkanDriver = "first")
        val frame = captureRevision(Files.createFile(temp.resolve("frame.rdc")))
        Files.createFile(temp.resolve("profile"))
        fun inspect(install: RenderDocInstallation, cold: Boolean = false) {
            val session = ReplaySession(this, install, ReplayEnvironment(store), cold)
            try {
                session.request(frame, operation, { true }, {})
            } finally {
                session.close(true)
            }
        }
        inspect(host)
        assertEquals(4L, ReplayEnvironment(store).diskBytes())
        inspect(host)
        inspect(host, cold = true)
        inspect(host.copy(vulkanDriver = "second"))
        inspect(host.copy(version = "updated"))
        inspect(host.copy(vulkanDriver = ""))
        val states = Files.readAllLines(temp.resolve("log")).filter { it == "cold" || it == "warm" }
        assertEquals(listOf("cold", "warm", "cold", "cold", "cold", "cold"), states)
        assertEquals(12L, ReplayEnvironment(store).diskBytes())
        val other = Files.createFile(store.resolve("unrelated"))
        ReplayEnvironment(store).clear()
        assertEquals(0L, ReplayEnvironment(store).diskBytes())
        assertTrue(Files.exists(other))
    }

    @Test
    fun repeatedImportCrashesStopUntilRetryOrRevisionChange() = runBlocking(Dispatchers.IO) {
        val runtime = RenderDocRuntime()
        val host = installation()
        val path = Files.createFile(temp.resolve("frame.rdc"))
        val revision = captureRevision(path)
        Files.createFile(temp.resolve("startup-crash"))
        suspend fun fail() {
            val error = runCatching {
                runtime.inspectResource(captureRevision(path), host, RenderDocOperation.Inspect) { true }
            }.exceptionOrNull()
            assertEquals(Failure.EXIT, (error as RenderDocException).reason)
        }
        try {
            repeat(3) { fail() }
            assertEquals(2, Files.readAllLines(temp.resolve("log")).size)
            runtime.retryImport(revision.path)
            fail()
            assertEquals(4, Files.readAllLines(temp.resolve("log")).size)
            Files.writeString(path, "new")
            fail()
            assertEquals(6, Files.readAllLines(temp.resolve("log")).size)
        } finally {
            runtime.closeSession()
        }
    }

    @Test
    fun reusesHostAndClosesControllerBeforeSwitchingCaptures() {
        val session = ReplaySession(this, installation())
        val first = captureRevision(Files.createFile(temp.resolve("first.rdc")))
        val second = captureRevision(Files.createFile(temp.resolve("second.rdc")))
        val samples = mutableListOf<ReplayTiming>()
        try {
            for (revision in listOf(first, first, second)) {
                val result = session.request(revision, operation, { true }, samples::add)
                assertEquals(Failure.REPLAY, result.single().failure)
            }
            assertTrue(samples.first().initialization > 0)
            assertEquals(0L, samples[1].open)
            assertTrue(samples[2].open > 0)
            assertFalse(session.expired())
            assertTrue(session.expired(System.nanoTime() + TimeUnit.SECONDS.toNanos(61)))
        } finally {
            session.close(true)
        }
        assertEquals(
            listOf("init", "first.rdc", "controller closed", "file closed", "second.rdc",
                "controller closed", "file closed", "shutdown"),
            Files.readAllLines(temp.resolve("log")),
        )
    }

    @Test
    fun crashRecoveryNeverRepeatsShaderReplacementsOrControlCommands() {
        val replacement = ShaderReplacement(1, "Pixel", "a".repeat(64), "AAAA")
        assertFalse(RenderDocOperation.Images(operation.items, replacement).retryAfterExit)
        assertFalse(RenderDocOperation.Control(42, 1).retryAfterExit)
        assertTrue(operation.retryAfterExit)
        assertTrue(RenderDocOperation.Inspect.retryAfterExit)
    }

    @Test
    fun isolatesOwnersAndRecoversAfterCrash() = runBlocking(Dispatchers.IO) {
        val runtime = RenderDocRuntime()
        val host = installation()
        val revision = captureRevision(Files.createFile(temp.resolve("frame.rdc")))
        try {
            runtime.inspectResource(revision, host, operation, this) { true }
            runtime.inspectResource(revision, host, operation, temp) { true }
            assertEquals(2, Files.readAllLines(temp.resolve("log")).count { it == "init" })
            Files.createFile(temp.resolve("once"))
            runtime.inspectResource(revision, host, operation, temp) { true }
            assertEquals(3, Files.readAllLines(temp.resolve("log")).count { it == "init" })
            val crash = Files.createFile(temp.resolve("crash"))
            val error = runCatching { runtime.inspectResource(revision, host, operation, temp) { true } }
                .exceptionOrNull() as RenderDocException
            assertEquals(Failure.EXIT, error.reason)
            assertTrue(error.detail.endsWith("driver failed") && error.detail.length < 4200)
            Files.delete(crash)
            runtime.inspectResource(revision, host, operation, temp) { true }
            assertEquals(5, Files.readAllLines(temp.resolve("log")).count { it == "init" })
        } finally {
            runtime.closeSession()
        }
    }

    @Test
    fun cancelsBusyWorkerAndRechecksAuthorization() = runBlocking(Dispatchers.IO) {
        val runtime = RenderDocRuntime()
        val host = installation()
        val capture = Files.createFile(temp.resolve("frame.rdc"))
        val revision = captureRevision(capture)
        val allowed = AtomicBoolean(true)
        val hang = Files.createFile(temp.resolve("hang"))
        val pid = temp.resolve("pid")
        try {
            val job = launch { runtime.inspectResource(revision, host, operation) { true } }
            withTimeout(5.seconds) {
                while (!Files.exists(pid) || Files.size(pid) == 0L) delay(10.milliseconds)
                job.cancelAndJoin()
            }
            assertFalse(ProcessHandle.of(Files.readString(pid).toLong()).isPresent)
            Files.delete(pid)
            val revoke = launch {
                withTimeout(5.seconds) {
                    while (!Files.exists(pid)) delay(10.milliseconds)
                    allowed.set(false)
                }
            }
            val error = runCatching { runtime.inspectResource(revision, host, operation, authorized = allowed::get) }
                .exceptionOrNull() as RenderDocException
            revoke.join()
            assertEquals(Failure.CHANGED, error.reason)
            Files.delete(hang)
            runtime.inspectResource(revision, host, operation) { true }
            Files.writeString(capture, "replaced")
            val stale = runCatching { runtime.inspectResource(revision, host, operation) { true } }
                .exceptionOrNull() as RenderDocException
            assertEquals(Failure.CHANGED, stale.reason)
        } finally {
            runtime.closeSession()
        }
    }

    @Test
    fun idleRevocationAndDisposalReleaseWorkspaces() = runBlocking(Dispatchers.IO) {
        val runtime = RenderDocRuntime()
        val host = installation()
        val revision = captureRevision(Files.createFile(temp.resolve("frame.rdc")))
        val allowed = AtomicBoolean(true)
        try {
            repeat(2) { round ->
                allowed.set(true)
                runtime.inspectResource(revision, host, operation, authorized = allowed::get)
                val work = Path.of(Files.readString(temp.resolve("workspace")))
                assertTrue(Files.isDirectory(work))
                if (round == 0) allowed.set(false) else runtime.dispose()
                withTimeout(5.seconds) {
                    while (Files.exists(work)) delay(20.milliseconds)
                }
            }
        } finally {
            runtime.closeSession()
        }
    }

    @Test
    fun timeoutBoundsAnUnresponsiveSession() {
        val session = ReplaySession(this, installation())
        val revision = captureRevision(Files.createFile(temp.resolve("frame.rdc")))
        Files.createFile(temp.resolve("hang"))
        try {
            val error = assertThrows(RenderDocException::class.java) {
                session.request(revision, operation, { true }, {}, timeoutSeconds = 1)
            }
            assertEquals(Failure.TIMEOUT, error.reason)
        } finally {
            session.close(false)
        }
        assertFalse(session.alive)
    }
}
