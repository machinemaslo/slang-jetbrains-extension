package slanglsp.editor.inspections.packing

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiManager
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import slanglsp.build.targets.ShaderOutput
import slanglsp.build.targets.shaderOutput
import slanglsp.language.SlangFileType

private const val DATABASE = "compile_commands.json"
private val buildNames = setOf("CMakeLists.txt", "Makefile", "GNUmakefile", DATABASE)
private val buildExtensions = setOf("cmake", "mk", "sh", "bat", "cmd", "ps1", "vcxproj", "targets", "props")
private const val MAX_BUILD_BYTES = 2L * 1024 * 1024
private fun VirtualFile.isBuildScript() = name in buildNames || extension in buildExtensions

internal fun defaultPacking(target: String): PackingTarget? = when (shaderOutput(target)) {
    ShaderOutput.DXIL, ShaderOutput.DXIL_ASM, ShaderOutput.DXBC, ShaderOutput.DXBC_ASM -> PackingTarget.DIRECTX
    ShaderOutput.SPIRV, ShaderOutput.SPIRV_ASM -> PackingTarget.VULKAN
    else -> null
}

/** Separate from shader revisions: typing in a shader must not rescan build scripts. */
@Service(Service.Level.PROJECT)
internal class PackingBuilds(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val changes = AtomicLong()
    private val directories = ConcurrentHashMap<VirtualFile, DirectoryBuild>()
    private var refresh: Job? = null
    val revision: Long get() = changes.get()

    init {
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.isBuildScript()) invalidateScript(file)
            }
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun before(events: List<VFileEvent>) = invalidate(events)
                override fun after(events: List<VFileEvent>) = invalidate(events)
            },
        )
    }

    private fun invalidateScript(file: VirtualFile) {
        changed(file.parent)
        if (file.name == DATABASE && file.parent?.name == "build") changed(file.parent?.parent)
    }

    @Synchronized
    private fun changed(directory: VirtualFile?) {
        if (directory == null || project.isDisposed || directories.remove(directory) == null) return
        changes.incrementAndGet()
        refresh?.cancel()
        refresh = scope.launch(Dispatchers.EDT) {
            delay(300.milliseconds)
            if (project.isDisposed) return@launch
            for (file in FileEditorManager.getInstance(project).openFiles) {
                if (file.fileType !== SlangFileType) continue
                val psi = PsiManager.getInstance(project).findFile(file) ?: continue
                DaemonCodeAnalyzer.getInstance(project).restart(psi, this@PackingBuilds)
            }
        }
    }

    private fun invalidate(events: List<VFileEvent>) {
        for (event in events) {
            val file = if (event is VFileCopyEvent) event.newParent.findChild(event.newChildName) else event.file
            if (file == null) continue
            if (file.isDirectory) {
                changed(file)
                if (file.name == "build") changed(file.parent)
            } else if (file.isBuildScript()) invalidateScript(file)
        }
    }

    // A sibling sample or vendored library's build must not choose the layout for this buffer.
    // Scan only ancestors, once per directory, even when many shaders share a build.
    fun detect(file: VirtualFile, stamp: Long): DirectoryBuild {
        val root = runReadActionBlocking { ProjectFileIndex.getInstance(project).getContentRootForFile(file) }
            ?: return DirectoryBuild()
        var directory = file.parent
        var defaults = PackingDefaults()
        val databases = mutableListOf<Map<Path, PackingDefaults>>()
        while (directory != null) {
            ProgressManager.checkCanceled()
            val build = cached(directory, stamp)
            defaults = defaults.merge(build.defaults)
            databases.addAll(build.databases)
            if (directory == root) break
            directory = directory.parent
        }
        return DirectoryBuild(defaults, databases)
    }

    private fun cached(directory: VirtualFile, stamp: Long): DirectoryBuild {
        // Register before reading so even the first scan is invalidated by a concurrent edit.
        val existing = directories.putIfAbsent(directory, pending)
        if (existing != null && existing !== pending) return existing
        val result = scan(directory)
        synchronized(this) {
            if (revision == stamp) directories.replace(directory, pending, result)
        }
        return result
    }

    private fun scan(directory: VirtualFile): DirectoryBuild {
        val commands = PackingCommands()
        val databases = mutableListOf<Map<Path, PackingDefaults>>()
        var budget = MAX_BUILD_BYTES
        val generated = directory.findChild("build")?.findChild(DATABASE)
        for (file in directory.children.asSequence() + listOfNotNull(generated)) {
            ProgressManager.checkCanceled()
            if (file.isDirectory || !file.isBuildScript()) continue
            val overlay = runReadActionBlocking {
                FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence
            }
            budget -= overlay?.length?.toLong() ?: file.length
            if (budget < 0) return DirectoryBuild(unsupportedPacking)
            val text = overlay ?: VfsUtilCore.loadText(file)
            if (!text.contains("slangc", ignoreCase = true)) continue
            when {
                file.name == DATABASE -> databases.add(compilationDatabase(text, file.parent.toNioPath()))
                file.extension in msBuildExtensions -> commands.scanMsBuild(text)
                else -> commands.scan(text, file.name == "CMakeLists.txt" || file.extension == "cmake")
            }
        }
        return DirectoryBuild(commands.defaults(), databases)
    }

    override fun dispose() = Unit
}

internal val unsupportedPacking = PackingDefaults(setOf(PackingTarget.AUTO), rowMajor = null, unsupported = true)

internal data class PackingDefaults(
    val targets: Set<PackingTarget> = emptySet(),
    val rowMajor: Boolean? = false,
    // AUTO can compare candidate layouts for an unconfigured project. An unsupported output cannot.
    val unsupported: Boolean = false,
) {
    fun merge(other: PackingDefaults): PackingDefaults = when {
        unsupported || other.unsupported -> unsupportedPacking
        targets.isEmpty() -> other
        other.targets.isEmpty() || this == other -> this
        else -> PackingDefaults(targets + other.targets, rowMajor.takeIf { it == other.rowMajor })
    }
}

internal class DirectoryBuild(
    val defaults: PackingDefaults = PackingDefaults(),
    val databases: List<Map<Path, PackingDefaults>> = emptyList(),
) {
    fun resolved(file: VirtualFile): PackingDefaults? {
        if (databases.isEmpty() || !file.isInLocalFileSystem) return null
        val path = file.toNioPath().normalize()
        return databases.mapNotNull { it[path] }.reduceOrNull(PackingDefaults::merge)
    }
}

private val pending = DirectoryBuild()
private val msBuildExtensions = setOf("vcxproj", "targets", "props")

/** Only use compilation database entries for the exact input path. Never execute commands. */
internal fun compilationDatabase(text: CharSequence, base: Path): Map<Path, PackingDefaults> {
    val entries = try {
        JsonParser.parseString(text.toString()).takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()
    } catch (_: JsonParseException) {
        return emptyMap()
    }
    val results = mutableMapOf<Path, PackingDefaults>()
    for (entry in entries) {
        ProgressManager.checkCanceled()
        if (!entry.isJsonObject) continue
        val obj = entry.asJsonObject
        fun string(key: String) = obj[key]?.takeIf { it.isJsonPrimitive }?.asString
        val file = string("file") ?: continue
        if (!file.endsWith(".slang", ignoreCase = true)) continue
        val path = try {
            base.resolve(string("directory").orEmpty()).resolve(file).normalize()
        } catch (_: InvalidPathException) {
            continue
        }
        val commands = PackingCommands()
        val args = obj["arguments"]?.takeIf { it.isJsonArray }?.asJsonArray
        if (args != null && args.all { it.isJsonPrimitive }) {
            commands.scanArguments(args.map { it.asString })
        } else {
            commands.scan(string("command") ?: continue, cmake = false)
        }
        val defaults = commands.defaults()
        if (defaults.targets.isNotEmpty()) results.merge(path, defaults, PackingDefaults::merge)
    }
    return results
}

private val continuation = Regex("""[\\^`]\r?\n""")
private val commandBoundary = Regex("""(?i)\bCOMMAND\b|\)|\b(?:DEPENDS|COMMENT|VERBATIM|WORKING_DIRECTORY)\b""")
private val compiler = Regex("""(?i)(?:.*[/\\])?slangc(?:\.exe)?|\$\{?slangc}?|\$\(slangc\)|%slangc%""")
private val argument = Regex(""""[^"]*"|'[^']*'|[^\s"']+""")
private val msBuildCommand = Regex("""(?i)<Command(?:\s[^>]*)?>|<Exec\s[^>]*?\bCommand="""")
private val xmlComment = Regex("""<!--[\s\S]*?-->""")
private val indirectFlags = Regex("""(?i).*(?:flags|options|args|layout|opts).*""")
private val cmakeSet = Regex("""(?i)\bset\s*\(\s*(\w+)\s+([^()]*)\)""")
private val assignment = Regex("""(?m)^\s*(\w+)\s*:?=\s*([^\r\n]+)""")
private val variable = Regex("""\$\{(\w+)}|\$\((\w+)\)|\$(\w+)|%(\w+)%""")
private val conditional = Regex("""(?im)^\s*(?:if|elseif|foreach|while)\s*[( ]""")

private fun arguments(text: String): List<String> =
    argument.findAll(text).map { it.value.trim('"', '\'') }.toList()

/** Only literal compiler invocations count. Never execute scripts or infer a target from a graphics API dependency. */
internal class PackingCommands {
    private val targets = mutableSetOf<PackingTarget>()
    private val orders = mutableSetOf<Boolean>()

    fun scanMsBuild(text: CharSequence) {
        val source = xmlComment.replace(text, "")
        for (match in msBuildCommand.findAll(source)) {
            val start = match.range.last + 1
            val end = source.indexOf(if (match.value.endsWith('"')) '"' else '<', start)
            if (end > start) scan(source.substring(start, end).replace("&quot;", "\""), cmake = false)
        }
    }

    fun scan(text: CharSequence, cmake: Boolean) {
        val source = continuation.replace(text, " ").lineSequence().joinToString("\n") { it.substringBefore('#') }
        // Only expand unambiguous literal assignments. Keep substitutions local to this script.
        val literals = mutableMapOf<String, List<String>>()
        if (!conditional.containsMatchIn(source)) {
            for (match in (if (cmake) cmakeSet else assignment).findAll(source)) {
                val (name, value) = match.destructured
                val words = arguments(value.replace(';', ' '))
                literals[name] = if (name in literals || '$' in value || words.size > 64 ||
                    words.any { it == "CACHE" || it == "PARENT_SCOPE" }
                ) emptyList() else words
            }
        }
        val commands = if (cmake) commandBoundary.splitToSequence(source) else source.lineSequence()
        for (command in commands) {
            ProgressManager.checkCanceled()
            if (!command.contains("slangc", ignoreCase = true) && '$' !in command && '%' !in command) continue
            val args = arguments(command.trim().removePrefix("& ").removePrefix("@")).flatMap { word ->
                val name = variable.matchEntire(word)?.groupValues?.lastOrNull { it.isNotEmpty() }
                literals[name]?.takeIf { it.isNotEmpty() } ?: listOf(word)
            }
            scanArguments(args)
        }
    }

    fun scanArguments(args: List<String>) {
        if (args.isEmpty() || !compiler.matches(args.first())) return
        val flags = args.filter {
            it == "-force-glsl-scalar-layout" || it.startsWith("-fvk-use-") && it.endsWith("-layout")
        }.distinct()
        val outputs = args.indices.filter { args[it] == "-target" }.map { args.getOrNull(it + 1) }
        if (outputs.isEmpty() || args.drop(1).any(::unresolved)) {
            targets.add(PackingTarget.AUTO)
            return
        }
        for (output in outputs) {
            val target = when (output?.let(::defaultPacking)) {
                PackingTarget.DIRECTX -> PackingTarget.DIRECTX
                PackingTarget.VULKAN -> when (flags.singleOrNull()) {
                    "-force-glsl-scalar-layout", "-fvk-use-scalar-layout" -> PackingTarget.SCALAR
                    "-fvk-use-c-layout" -> PackingTarget.C
                    "-fvk-use-dx-layout" -> PackingTarget.DIRECTX
                    else -> if (flags.isEmpty()) PackingTarget.VULKAN else PackingTarget.AUTO
                }
                else -> PackingTarget.AUTO
            }
            targets.add(target)
        }
        orders.add("-matrix-layout-row-major" in args)
        if ("-matrix-layout-column-major" in args) orders.add(false)
    }

    private fun unresolved(arg: String): Boolean =
        arg.startsWith('@') || arg.startsWith("$<") ||
            (arg.startsWith('$') || arg.startsWith('%')) && indirectFlags.matches(arg)

    fun defaults(): PackingDefaults {
        if (PackingTarget.AUTO in targets) return unsupportedPacking
        return PackingDefaults(targets.toSet(), if (orders.isEmpty()) false else orders.singleOrNull())
    }
}
