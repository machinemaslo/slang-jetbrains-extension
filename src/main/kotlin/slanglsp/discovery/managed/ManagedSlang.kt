package slanglsp.discovery.managed

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.messages.Topic
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.discovery.ExecutableLocator
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.server.nativeclient.activeSlangServer
import slanglsp.server.nativeclient.restartSlangClient

internal val managedSlangUpdateChanged = Topic.create("Managed Slang update", Runnable::class.java)

@Service(Service.Level.APP)
internal class ManagedSlang(private val scope: CoroutineScope) {
    private val store by lazy {
        SlangPlatform.current()?.let { platform ->
            val directory = PathManager.getCommonDataPath().resolve("JetBrains").resolve("Slang").resolve(platform.directory)
            val releases = SlangReleases(platform)
            ManagedSlangStore(directory, ExecutableLocator.slangdName, releases::latest, releases::download, releases::tagged)
        }
    }
    private val servers = mutableSetOf<Any>()
    private var checking: Job? = null
    private val updating = AtomicBoolean()

    private val updateStateLock = Mutex()
    private val updateRefreshes = Channel<Unit>(Channel.CONFLATED)
    private var shownUpdate: Pair<ManagedSlangStore.Update, Notification>? = null

    init {
        scope.launch(Dispatchers.IO) {
            while (updateRefreshes.receiveCatching().isSuccess) {
                updateStateLock.withLock {
                    // This read also covers refresh requests received while waiting for the lock.
                    updateRefreshes.tryReceive()
                    access { showUpdateNotification(store?.readUpdateState()) }
                }
            }
        }
    }

    val isUpdating: Boolean
        get() = updating.get()

    fun installed(): Path? = access { store?.installed() }

    fun install(project: Project) {
        object : Task.Backgroundable(project, message("server.managed.install.progress"), true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                requireStore().installIfAbsent()
            }

            override fun onSuccess() {
                restartSlangClient(project)
            }

            override fun onThrowable(error: Throwable) {
                logger.info("Could not install managed Slang", error)
                Notification(
                    "Slang LSP",
                    message("server.managed.install.failed.title"),
                    message("server.managed.install.failed.message"),
                    NotificationType.WARNING,
                ).addAction(NotificationAction.createExpiring(message("server.managed.update.retry")) { _, _ ->
                    if (!project.isDisposed) {
                        install(project)
                    }
                }).notify(project.takeUnless { it.isDisposed })
            }
        }.queue()
    }

    @Synchronized
    fun serverStarted(server: Any) {
        servers.add(server)
        if (checking?.isActive != true) {
            checking = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    val check = checkForUpdates()
                    delay(check?.nextCheck ?: ManagedSlangStore.checkInterval)
                }
            }
        }
    }

    @Synchronized
    fun serverStopped(server: Any) {
        servers.remove(server)
        if (servers.isEmpty()) {
            checking?.cancel()
            checking = null
        }
    }

    fun checkForUpdate(
        project: Project,
        running: ExecutableLocator.Executable,
        onResult: (Result<SlangVersion?>?) -> Unit,
    ) {
        scope.launch(Dispatchers.IO) {
            val version = running.managedVersion()
            val checked = if (version != null && !project.isDisposed && activeSlangServer(project)?.executable == running) {
                val check = checkForUpdates(force = true)
                if (check == null) {
                    Result.failure(IOException("Could not check for a Slang update"))
                } else {
                    Result.success(check.state?.availableFor(version))
                }
            } else {
                null
            }
            withContext(Dispatchers.EDT) {
                if (!project.isDisposed) {
                    onResult(checked?.takeIf { activeSlangServer(project)?.executable == running })
                }
            }
        }
    }

    fun requestUpdateRefresh() {
        updateRefreshes.trySend(Unit)
    }

    private suspend fun checkForUpdates(force: Boolean = false): ManagedSlangStore.UpdateCheck? =
        updateStateLock.withLock {
            val check = access { store?.checkForUpdates(force) }
            if (check == null) {
                requestUpdateRefresh()
            } else {
                showUpdateNotification(check.state)
            }
            check
        }

    /** Called with the update-state lock so an older disk observation cannot overwrite a newer notification. */
    private fun showUpdateNotification(state: ManagedSlangStore.UpdateState?) {
        val pending = state?.pendingDownload()
        if (pending != shownUpdate?.first) {
            shownUpdate?.second?.expire()
            shownUpdate = pending?.let { release ->
                val notification = createUpdateNotification(release.installed, release.available) { project ->
                    update(release.available, project)
                }
                notification.notify(null)
                release to notification
            }
        }
    }

    fun update(version: SlangVersion, project: Project?) {
        if (!updating.compareAndSet(false, true)) {
            return
        }
        publishUpdateState()
        val context = project?.takeUnless { it.isDisposed }
        object : Task.Backgroundable(context, message("server.managed.update.progress", version.text), true) {
            private lateinit var installation: ManagedSlangStore.Installation

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                installation = requireStore().installUpdate(version)
                requestUpdateRefresh()
            }

            override fun onSuccess() {
                for (openProject in ProjectManager.getInstance().openProjects) {
                    val executable = activeSlangServer(openProject)?.executable
                    if (executable?.source == Source.BUNDLED && Path.of(executable.path) != installation.executable) {
                        restartSlangClient(openProject)
                    }
                }
                Notification(
                    "Slang LSP",
                    message("server.managed.updated.title", installation.version.text),
                    NotificationType.INFORMATION,
                ).notify(context?.takeUnless { it.isDisposed })
            }

            override fun onThrowable(error: Throwable) {
                logger.info("Could not update managed Slang", error)
                Notification(
                    "Slang LSP",
                    message("server.managed.update.failed.title"),
                    message("server.managed.update.failed.message", version.text),
                    NotificationType.WARNING,
                ).addAction(NotificationAction.createExpiring(message("server.managed.update.retry")) { event, _ ->
                    update(version, event.project)
                }).notify(context?.takeUnless { it.isDisposed })
            }

            override fun onFinished() {
                updating.set(false)
                publishUpdateState()
            }
        }.queue()
    }

    private fun publishUpdateState() {
        val app = ApplicationManager.getApplication()
        if (!app.isDisposed) {
            app.messageBus.syncPublisher(managedSlangUpdateChanged).run()
        }
    }

    private fun requireStore(): ManagedSlangStore = store ?: throw IOException("Managed Slang is unsupported on this platform")

    private fun <T> access(action: () -> T?): T? {
        return try {
            action()
        } catch (failure: IOException) {
            logger.info("Managed Slang is unavailable", failure)
            null
        } catch (failure: UncheckedIOException) {
            logger.info("Managed Slang storage is unavailable", failure)
            null
        } catch (failure: SecurityException) {
            logger.info("Managed Slang storage is inaccessible", failure)
            null
        }
    }

    private companion object {
        val logger = Logger.getInstance(ManagedSlang::class.java)
    }
}

internal class ManagedSlangUpdateStartup : ProjectActivity, DumbAware {
    override suspend fun execute(project: Project) {
        if (!project.isDisposed) {
            managedSlang()?.requestUpdateRefresh()
        }
    }
}

internal fun managedSlang(): ManagedSlang? {
    val app = ApplicationManager.getApplication()
    // IDE fixtures must not download executables into the user's shared directory.
    return if (app.isDisposed || app.isUnitTestMode) null else app.service()
}

internal fun ExecutableLocator.Executable.managedVersion(): SlangVersion? =
    if (source == Source.BUNDLED) SlangVersion.parse(Path.of(path).parent?.parent?.fileName?.toString()) else null
