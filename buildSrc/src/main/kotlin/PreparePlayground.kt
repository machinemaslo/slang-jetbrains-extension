import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/** Stages fresh CLion sources and IDE settings while retaining the active CMake build. */
abstract class PreparePlayground : DefaultTask() {
    @get:Inject
    protected abstract val fileSystemOperations: FileSystemOperations

    @get:InputDirectory abstract val templateDirectory: DirectoryProperty

    @get:InputDirectory @get:Optional abstract val cppTemplateDirectory: DirectoryProperty

    @get:InputDirectory @get:Optional abstract val reflectionSourcesDirectory: DirectoryProperty

    @get:InputFile @get:Optional abstract val reflectionHelperFile: RegularFileProperty

    @get:InputFile @get:Optional abstract val exampleCapture: RegularFileProperty

    @get:OutputDirectory abstract val playgroundDirectory: DirectoryProperty

    @get:Input abstract val connectNativeTools: Property<Boolean>

    @get:Input abstract val slangdCandidate: Property<String>

    @get:Input abstract val clangFormatCandidate: Property<String>

    @get:Input abstract val searchPath: Property<String>

    init {
        connectNativeTools.convention(true)
    }

    @TaskAction
    @Throws(IOException::class)
    fun prepare() {
        val target = playgroundDirectory.get().asFile.toPath().toAbsolutePath().normalize()
        val template = templateDirectory.get().asFile.toPath()
        val cppTemplate = cppTemplateDirectory.orNull?.asFile?.toPath()
        val excluded = if (cppTemplate != null) {
            val templatePath = cppTemplate.toAbsolutePath().normalize()
            val buildPaths = CMakePlaygroundState.buildDirectories(templatePath).map(templatePath::relativize)
            val activeBuilds = buildPaths.mapTo(hashSetOf(), target::resolve)
            val retiredBuilds = CMakePlaygroundState.buildDirectories(target) - activeBuilds
            clearPlayground(target, activeBuilds, retiredBuilds)
            buildSet {
                addAll(ideaWorkspaceFiles)
                addAll(buildPaths)
                retiredBuilds.mapTo(this, target::relativize)
            }
        } else {
            emptySet()
        }
        val managed = Properties()
        fun stage(source: Path, destination: Path) {
            copyIfChanged(source, destination)
            if (cppTemplate == null) managed.setProperty(target.relativize(destination).toString(), digest(source))
        }
        copyTemplates(template, target, excluded, copy = ::stage)
        exampleCapture.orNull?.asFile?.toPath()?.let { capture ->
            stage(capture, target.resolve("renderdoc").resolve(capture.fileName))
        }
        if (cppTemplate == null) removeRetiredTemplates(target, managed)
        if (cppTemplate != null) {
            copyTemplates(cppTemplate, target, excluded, excludeCMakeBuilds = true)
        }
        reflectionSourcesDirectory.orNull?.let { sources ->
            copyTemplates(sources.asFile.toPath(), target.resolve("reflection"))
        }
        reflectionHelperFile.orNull?.asFile?.toPath()?.let { helper ->
            val destination = target.resolve("reflection").resolve(helper.fileName)
            if (Files.notExists(destination, NOFOLLOW_LINKS)) {
                Files.createDirectories(destination.parent)
                Files.copy(helper, destination)
            }
        }
        if (connectNativeTools.get()) {
            configureNativeTools(target, cppTemplate != null)
        }

        logger.lifecycle("Slang playground: {}", target)
    }

    /** Retire only unchanged copies from the last run. Keep sandbox experiments and IDE settings. */
    private fun removeRetiredTemplates(target: Path, current: Properties) {
        val manifest = temporaryDir.toPath().resolve("templates.properties")
        if (Files.isRegularFile(manifest, NOFOLLOW_LINKS)) {
            val previous = Properties()
            Files.newInputStream(manifest).use(previous::load)
            for (name in previous.stringPropertyNames() - current.stringPropertyNames()) {
                val file = target.resolve(name).normalize()
                if (!file.startsWith(target) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) continue
                if (file.toRealPath() != target.toRealPath().resolve(target.relativize(file))) continue
                if (digest(file) == previous.getProperty(name)) Files.deleteIfExists(file)
            }
        }
        Files.newOutputStream(manifest).use { current.store(it, null) }
    }

    private fun digest(file: Path): String {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return HexFormat.of().formatHex(hash.digest())
    }

    private fun clearPlayground(path: Path, activeBuilds: Set<Path>, retiredBuilds: Set<Path>) {
        val isDirectory = Files.isDirectory(path, NOFOLLOW_LINKS)
        val inActiveBuild = activeBuilds.any { path.startsWith(it) && (path != it || isDirectory) }
        val containsActiveBuild = activeBuilds.any { it != path && it.startsWith(path) }
        if (inActiveBuild && retiredBuilds.none { it.startsWith(path) }) {
            return
        }
        if (isDirectory && (containsActiveBuild || inActiveBuild && path !in retiredBuilds)) {
            Files.newDirectoryStream(path).use { entries ->
                for (entry in entries) {
                    clearPlayground(entry, activeBuilds, retiredBuilds)
                }
            }
        } else {
            fileSystemOperations.delete { spec -> spec.delete(path.toFile()) }
        }
    }

    private fun configureNativeTools(target: Path, configureCMake: Boolean) {
        val slangd = findExecutable(slangdCandidate.get(), "slangd")
        check(slangd.isNotEmpty()) {
            "Playground requires installed slangd on PATH or in vcpkg_installed. " +
                "Install/configure it and rerun Run Plugin; no native tools are installed by this task."
        }
        configurePluginSettings(target)
        if (configureCMake) {
            val tools = Path.of(slangd).toAbsolutePath().normalize().parent.toString().replace('\\', '/')
            Files.createDirectories(target.resolve(".idea"))
            Files.writeString(target.resolve(".idea/slang-tools.path"), "$tools\n")
        }
    }

    private fun configurePluginSettings(target: Path) {
        val settings = target.resolve(".idea/SlangPluginSettings.xml")
        val vcpkgTools = Path.of(slangdCandidate.get()).toAbsolutePath().normalize().parent
        val clang = findExecutable(clangFormatCandidate.get(), "clang-format")
        updateXml(settings, "project") { root ->
            val component = root.child("component", "name", "SlangPersistentStateComponentConfig")
            val external = component?.child("option", "name", "explicitSlangdLocation")
            var changed = false
            // Earlier playground launches wrote the repository's vcpkg tools into the external field.
            if (external != null && resolvesTo(target, external.getAttribute("value"), vcpkgTools)) {
                external.parentNode.removeChild(external)
                changed = true
            }
            if (clang.isNotEmpty() && component?.child("option", "name", "clangFormatLocation") == null) {
                if (!root.hasAttribute("version")) {
                    root.setAttribute("version", "4")
                }
                root.ensure("component", "name", "SlangPersistentStateComponentConfig")
                    .ensure("option", "name", "clangFormatLocation")
                    .setAttribute("value", clang)
                changed = true
            }
            changed
        }
    }

    private fun resolvesTo(project: Path, value: String, directory: Path): Boolean = try {
        value.isNotEmpty() && project.resolve(value).toAbsolutePath().normalize() == directory
    } catch (_: InvalidPathException) {
        false
    }

    private fun copyTemplates(
        source: Path,
        target: Path,
        excluded: Set<Path> = emptySet(),
        excludeCMakeBuilds: Boolean = false,
        copy: (Path, Path) -> Unit = ::copyIfChanged,
    ) {
        fun isExcluded(relative: Path): Boolean =
            excluded.any(relative::startsWith) ||
                excludeCMakeBuilds && relative.getName(0).toString().startsWith("cmake-build-")

        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(path: Path, attributes: BasicFileAttributes): FileVisitResult =
                if (isExcluded(source.relativize(path))) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                val relative = source.relativize(path)
                if (isExcluded(relative) ||
                    !attributes.isRegularFile && !(attributes.isSymbolicLink && Files.isRegularFile(path))) {
                    return FileVisitResult.CONTINUE
                }

                copy(path, target.resolve(relative))
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, exception: IOException): FileVisitResult {
                if (isExcluded(source.relativize(path))) {
                    return FileVisitResult.CONTINUE
                }
                throw exception
            }
        })
    }

    private fun copyIfChanged(source: Path, destination: Path) {
        if (Files.isRegularFile(destination, NOFOLLOW_LINKS) && Files.mismatch(source, destination) == -1L) return
        Files.createDirectories(destination.parent)
        Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun findExecutable(candidate: String, name: String): String {
        if (Files.isExecutable(Path.of(candidate))) {
            return candidate
        }
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "$name.exe" else name
        for (entry in searchPath.get().split(File.pathSeparatorChar)) {
            if (entry.isBlank()) {
                continue
            }
            val path = Path.of(entry).resolve(executable)
            if (Files.isRegularFile(path) && Files.isExecutable(path)) {
                return path.toAbsolutePath().toString()
            }
        }
        return ""
    }

    private companion object {
        val ideaWorkspaceFiles = setOf(
            Path.of(".idea", "modules.xml"), Path.of(".idea", "playground.iml"), Path.of(".idea", "workspace.xml"),
        )
    }
}
