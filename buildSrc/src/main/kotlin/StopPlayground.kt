import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

/** Stops only the IDE owning this sandbox's configuration lock, before any files are staged. */
@Suppress("unused") // Registered in the root build.gradle.kts.
abstract class StopPlayground : DefaultTask() {
    @get:Internal abstract val configDirectory: DirectoryProperty
    @get:Internal abstract val systemDirectory: DirectoryProperty

    @TaskAction
    fun stop() {
        val config = configDirectory.get().asFile.toPath()
        val process = runningSandbox(config) ?: return
        val system = systemDirectory.get().asFile.toPath()
        val request = system.resolve("slang-playground.shutdown")
        val temporary = Files.createTempFile(system, ".slang-playground-", ".shutdown")

        try {
            Files.writeString(temporary, process.pid().toString())
            try {
                Files.move(temporary, request, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, request, REPLACE_EXISTING)
            }
            logger.lifecycle("Waiting for the sandbox IDE (PID {}) to quit before staging.", process.pid())
            try {
                process.onExit().get(30, TimeUnit.SECONDS)
            } catch (failure: TimeoutException) {
                throw GradleException(
                    "The sandbox IDE did not quit. Close it manually and run the task again. Sandbox: $config",
                    failure,
                )
            }
        } finally {
            Files.deleteIfExists(temporary)
            Files.deleteIfExists(request)
        }
        if (runningSandbox(config) != null) {
            throw GradleException("Another IDE opened the sandbox before staging. Close it and run the task again: $config")
        }
    }
}

internal fun runningSandbox(config: Path): ProcessHandle? {
    val lock = config.resolve(".lock")
    val owner = try {
        Files.readString(lock).trim()
    } catch (_: NoSuchFileException) {
        return null
    }
    val pid = owner.toLongOrNull()?.takeIf { it > 0 }
        ?: throw GradleException("Cannot determine whether the sandbox is running: invalid IDE lock $lock")
    return ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive }
}
