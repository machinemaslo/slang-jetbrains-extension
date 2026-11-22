package slanglsp.playground

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Enabled only in an IDE JVM started by the Gradle playground launcher. */
internal class PlaygroundShutdownListener : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: List<String>) = startIfEnabled()

    override fun welcomeScreenDisplayed() = startIfEnabled()

    private fun startIfEnabled() {
        if (System.getProperty("slang.playground.shutdown.enabled") == "true") {
            service<PlaygroundShutdown>().start()
        }
    }
}

@Service
internal class PlaygroundShutdown(private val scope: CoroutineScope) {
    private val started = AtomicBoolean()

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        val request = PathManager.getSystemDir().resolve("slang-playground.shutdown")
        val pid = ProcessHandle.current().pid().toString()
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(500.milliseconds)
                if (acceptRequest(request, pid)) {
                    withContext(Dispatchers.EDT) {
                        // Use normal Exit so the IDE can save files or let the user cancel.
                        ApplicationManager.getApplication().exit()
                    }
                }
            }
        }
    }

    private fun acceptRequest(path: Path, pid: String): Boolean = try {
        Files.readString(path) == pid && Files.deleteIfExists(path)
    } catch (_: NoSuchFileException) {
        false
    } catch (failure: IOException) {
        log.debug("Could not read the playground shutdown request", failure)
        false
    }

    private companion object {
        val log = Logger.getInstance(PlaygroundShutdown::class.java)
    }
}
