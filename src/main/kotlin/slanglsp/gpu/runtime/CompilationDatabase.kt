package slanglsp.gpu.runtime

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.HexFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import slanglsp.analysis.ProjectTrust
import slanglsp.analysis.sha256
import slanglsp.build.ShaderCompiler
import slanglsp.build.engine.CompilerSdk
import slanglsp.build.engine.compilerSdk
import slanglsp.build.targets.shaderOutput
import slanglsp.compiler.Compiler
import slanglsp.language.SlangLexer
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.shaderDatabases
import slanglsp.settings.project.ProjectSettings

internal data class Compilation(
    val source: String, val output: String, val entry: String, val stage: String?, val options: List<String>,
    val includePaths: List<String> = emptyList(),
)

private fun JsonObject.string(name: String) =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun literalCommand(text: String): List<String>? {
    if (text.any { it.isISOControl() || it in "$`;&|<>*?%!" }) return null
    return arguments(text)
}

/** Parse data only. Never run the recorded program, shell, response files or output arguments. */
internal fun compilation(record: JsonObject, settingsOnly: Boolean = false): Compilation? {
    if (record.has("arguments") && (!record["arguments"].isJsonArray || record.has("command"))) return null
    val args = record["arguments"]?.takeIf { it.isJsonArray }?.asJsonArray?.map {
        if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) return null
        it.asString
    } ?: literalCommand(record.string("command") ?: return null) ?: return null
    if (args.size !in 8..128 || File(args.first()).name !in setOf("slangc", "slangc.exe")) {
        return null
    }
    if (args.any { it.isBlank() || it.startsWith('@') || it.any(Char::isISOControl) }) return null
    try {
        val directory = Path.of(record.string("directory") ?: return null)
        if (!directory.isAbsolute) return null
        fun resolve(path: String) = directory.resolve(path).normalize()
        fun Path.portable() = toString().replace(File.separatorChar, '/')
        val source = resolve(record.string("file") ?: return null)
        if (!source.portable().endsWith(".slang", ignoreCase = SystemInfo.isWindows)) return null
        val fields = mutableMapOf<String, String>()
        val flags = mutableListOf<String>()
        val includes = linkedSetOf<String>()
        var input = false
        val tokens = args.listIterator(1)
        while (tokens.hasNext()) {
            val token = tokens.next()
            when {
                token in setOf("-entry", "-stage", "-target", "-profile", "-o", "-depfile") -> {
                    if (!tokens.hasNext()) return null
                    val value = tokens.next()
                    if (value.startsWith('-') || fields.put(token, value) != null) return null
                }
                settingsOnly && token.startsWith("-I") -> {
                    val path = if (token == "-I" && tokens.hasNext()) tokens.next() else token.drop(2)
                    if (path.isBlank() || path.startsWith('@') || path.startsWith('-') || path.any(Char::isISOControl)) return null
                    includes.add(resolve(path).portable())
                }
                settingsOnly && token == "-D" && tokens.hasNext() -> {
                    val flag = "-D${tokens.next()}"
                    if (!safeSwitch(flag)) return null
                    flags.add(flag)
                }
                safeSwitch(token) -> flags.add(token)
                !input && !token.startsWith('-') && resolve(token) == source -> input = true
                else -> return null
            }
        }
        val target = fields["-target"] ?: return null
        if (!input || !settingsOnly && target != "spirv") return null
        val format = shaderOutput(target) ?: return null
        if (!settingsOnly && "-g0" !in flags) return null
        val entry = fields["-entry"] ?: return null
        val profile = fields["-profile"]
        if (settingsOnly) {
            if (profile.orEmpty() !in format.profiles) return null
        } else if (profile == null) return null
        val output = resolve(fields["-o"] ?: return null)
        if (!settingsOnly && !output.portable().endsWith(".spv")) return null
        if (record.has("output") && record.string("output")?.let(::resolve) != output) return null
        val options = buildList {
            addAll(listOf("-entry", entry, "-target", target))
            if (profile != null) addAll(listOf("-profile", profile))
            addAll(flags)
        }
        return Compilation(source.portable(), output.portable(), entry, fields["-stage"], options, includes.toList())
    } catch (_: InvalidPathException) {
        return null
    }
}

/** Recognize literal CMake custom commands. Never expand Ninja variables or shell expressions. */
internal fun ninjaCompilation(line: String, settingsOnly: Boolean = false): Compilation? {
    val record = ninjaRecord(line) ?: return null
    return compilation(record, settingsOnly)
}

private fun ninjaRecord(line: String): JsonObject? {
    val prefix = "  COMMAND = cd "
    if (!line.startsWith(prefix) || "slangc" !in line || '$' in line || '`' in line) return null
    val parts = line.substring(prefix.length).split(" && ")
    if (parts.size !in 2..3) return null
    if (parts.size == 3) {
        val tail = literalCommand(parts.last()) ?: return null
        if (tail.firstOrNull()?.substringAfterLast('/') != "cmake" ||
            tail.drop(1).take(2) != listOf("-E", "cmake_transform_depfile")
        ) return null
    }
    val directory = literalCommand(parts.first())?.singleOrNull() ?: return null
    val file = arguments(parts[1])?.singleOrNull { it.endsWith(".slang", ignoreCase = SystemInfo.isWindows) } ?: return null
    return JsonObject().apply {
        addProperty("directory", directory)
        addProperty("file", file)
        addProperty("command", parts[1])
    }
}

/** An unsupported direct command for the same entry makes automatic selection ambiguous. */
private class RejectedEntries {
    private val entries = mutableMapOf<Path, MutableSet<String>>()

    fun record(row: JsonObject) {
        val source = row.string("file") ?: return
        if (!source.endsWith(".slang", ignoreCase = SystemInfo.isWindows)) return
        val tokens = row["arguments"]?.takeIf { it.isJsonArray }?.asJsonArray?.map {
            if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) return
            it.asString
        } ?: arguments(row.string("command") ?: return) ?: return
        if (File(tokens.firstOrNull() ?: return).name !in setOf("slangc", "slangc.exe")) return
        try {
            val directory = Path.of(row.string("directory") ?: return)
            if (!directory.isAbsolute) return
            val path = directory.resolve(source).normalize()
            for (i in 0 until tokens.lastIndex) {
                if (tokens[i] == "-entry") entries.getOrPut(path) { hashSetOf() }.add(tokens[i + 1])
            }
        } catch (_: InvalidPathException) {
            return
        }
    }

    fun matches(command: Compilation): Boolean = command.entry in entries[Path.of(command.source)].orEmpty()
}

/** Trusted metadata reads are independent of captures. Only explicit comparisons reproduce a binary. */
@Service(Service.Level.PROJECT)
internal class CompilationDatabase(private val project: Project) {
    private val compilerLock = Mutex()
    private data class Recipe(val build: ShaderBuild, val compiler: CompilerSdk)
    private val verified = linkedMapOf<Recipe, Boolean>()

    suspend fun importCandidates(): List<Compilation> =
        if (ProjectTrust.isTrusted(project)) read(settingsOnly = true).values.flatten() else emptyList()

    suspend fun discoveryCandidates(): List<Compilation> {
        if (!ProjectTrust.isTrusted(project)) return emptyList()
        val rejected = RejectedEntries()
        return read(settingsOnly = true, rejected).values.flatten().filterNot(rejected::matches)
    }

    private suspend fun read(
        settingsOnly: Boolean = false,
        rejected: RejectedEntries? = null,
    ): Map<String, List<Compilation>> = withContext(Dispatchers.IO) {
        val databases = smartReadAction(project) {
            val scope = GlobalSearchScope.projectScope(project)
            shaderDatabases.flatMap { FilenameIndex.getVirtualFilesByName(it, scope) }
        }
        val result = mutableListOf<Compilation>()
        fun accept(row: JsonObject) {
            val command = compilation(row, settingsOnly)
            if (command != null) result.add(command) else rejected?.record(row)
        }
        var remaining = 64L * 1024 * 1024
        for (file in databases) {
            if (!ProjectTrust.isTrusted(project)) return@withContext emptyMap()
            remaining -= file.length
            if (remaining < 0 || unsaved(file)) return@withContext emptyMap()
            try {
                if (file.name == "build.ninja") {
                    file.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val line = reader.readLine() ?: break
                            ninjaRecord(line)?.let(::accept)
                        }
                    }
                    continue
                }
                JsonReader(file.inputStream.bufferedReader()).use { reader ->
                    reader.beginArray()
                    while (reader.hasNext()) {
                        currentCoroutineContext().ensureActive()
                        val row = JsonParser.parseReader(reader)
                        if (!row.isJsonObject) return@withContext emptyMap()
                        accept(row.asJsonObject)
                    }
                    reader.endArray()
                    if (reader.peek() != JsonToken.END_DOCUMENT) return@withContext emptyMap()
                }
            } catch (_: JsonParseException) {
                return@withContext emptyMap()
            } catch (_: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                return@withContext emptyMap()
            } catch (_: IOException) {
                return@withContext emptyMap()
            }
        }
        result.distinct().groupBy { it.output }
    }

    suspend fun compare(file: VirtualFile, snapshot: RuntimeSnapshot): ShaderBuild? {
        if (!ProjectTrust.isTrusted(project) || !file.isValid || file.length > 2_000_000 || unsaved(file)) return null
        val path = file.path
        val stamp = file.modificationStamp
        val commands = read()
        val candidates = snapshot.fragments.values.flatMap { fragment ->
            fragment.frame.shaders.mapNotNull { (id, shader) ->
                if (shader.sources.isNotEmpty() || shader.encoding != "SPIRV" || shader.binary.length != 64) return@mapNotNull null
                val match = fragment.versions.matches[id] ?: return@mapNotNull null
                if (match.build != null) return@mapNotNull null
                val command = commands[match.binary]?.singleOrNull() ?: return@mapNotNull null
                if (command.source != path || shader.entryName != command.entry) return@mapNotNull null
                command to shader
            }
        }.distinctBy { (command, shader) -> Triple(command, shader.binary, shader.stage) }
        val (command, shader) = candidates.singleOrNull() ?: return null
        val text = file.contentsToByteArray().toString(file.charset)
        val result = reproduce(command, shader, RuntimeSource(file, ShaderSource(path, text))) ?: return null
        currentCoroutineContext().ensureActive()
        return result.takeIf {
            file.isValid && file.path == path && stamp == file.modificationStamp && !unsaved(file) && ProjectTrust.isTrusted(project)
        }
    }

    private suspend fun reproduce(command: Compilation, shader: ShaderModule, source: RuntimeSource): ShaderBuild? {
        val stage = shaderStages[shader.stage] ?: return null
        if (shader.entryName != command.entry || command.stage != null && command.stage != stage) return null
        val text = source.source.text
        if (text.length > 2_000_000 || unsaved(source.file) || !source.source.declares(shader) ||
            source.source.code.any { it.type === SlangLexer.DIRECTIVE || it.text == "import" || it.text == "__include" }
        ) return null
        val build = ShaderBuild(shader.binary, command.entry, stage, command.source,
            mapOf(command.source to source.source.digest), emptySet(), command.options, reproduced = true)
        if (!build.previewable || !ProjectTrust.isTrusted(project)) return null
        return try {
            compilerLock.withLock {
                if (!ProjectTrust.isTrusted(project)) return null
                val settings = ProjectSettings.getInstance(project).sourceAnalysisSettings()
                val key = withContext(Dispatchers.IO) {
                    Recipe(build, compilerSdk(Compiler.locateServer(project, settings).toRealPath()))
                }
                verified[key]?.let { return if (it) build else null }
                val match = runInterruptible(Dispatchers.IO) {
                    val directory = Files.createTempDirectory("slang-reproduce-")
                    try {
                        val file = Files.writeString(directory.resolve(source.file.name), text)
                        val output = directory.resolve("shader.spv")
                        val arguments = build.options + listOf("-o", output.toString(), "--", file.toString())
                        val result = project.service<ShaderCompiler>().worker.compile(key.compiler.server, arguments, emptyMap())
                        result.diagnostics.exitCode == 0 && Files.size(output) in 20..4_194_304 &&
                            HexFormat.of().formatHex(sha256(Files.readAllBytes(output))) == shader.binary
                    } finally {
                        directory.toFile().deleteRecursively()
                    }
                }
                currentCoroutineContext().ensureActive()
                if (verified.size >= 256) verified.remove(verified.keys.first())
                verified[key] = match
                build.takeIf { match }
            }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun unsaved(file: VirtualFile) = smartReadAction(project) {
        val manager = FileDocumentManager.getInstance()
        manager.getCachedDocument(file)?.let(manager::isDocumentUnsaved) == true
    }
}
