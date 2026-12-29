package slanglsp.gpu.runtime

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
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
import slanglsp.compiler.Compiler
import slanglsp.language.SlangLexer
import slanglsp.renderdoc.ShaderModule
import slanglsp.renderdoc.shaderDatabases
import slanglsp.settings.project.ProjectSettings

internal data class Compilation(
    val source: String, val output: String, val entry: String, val stage: String?, val options: List<String>,
)

private fun JsonObject.string(name: String) =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

/** Parse data only. Never run the recorded program, shell, response files or output arguments. */
internal fun compilation(record: JsonObject): Compilation? {
    val args = record["arguments"]?.takeIf { it.isJsonArray }?.asJsonArray?.map {
        if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) return null
        it.asString
    } ?: arguments(record.string("command") ?: return null) ?: return null
    if (args.size !in 8..128 || args.first().replace('\\', '/').substringAfterLast('/') !in setOf("slangc", "slangc.exe")) {
        return null
    }
    try {
        val directory = Path.of(record.string("directory") ?: return null)
        if (!directory.isAbsolute) return null
        fun resolve(path: String) = directory.resolve(path).normalize().toString().replace('\\', '/')
        val source = resolve(record.string("file") ?: return null)
        if (!source.endsWith(".slang")) return null
        val fields = mutableMapOf<String, String>()
        val flags = mutableListOf<String>()
        var input = false
        val tokens = args.listIterator(1)
        while (tokens.hasNext()) {
            val token = tokens.next()
            when {
                token in setOf("-entry", "-stage", "-target", "-profile", "-o", "-depfile") -> {
                    if (!tokens.hasNext() || fields.put(token, tokens.next()) != null) return null
                }
                safeSwitch(token) -> flags.add(token)
                !input && !token.startsWith('-') && resolve(token) == source -> input = true
                else -> return null
            }
        }
        if (!input || fields["-target"] != "spirv" || "-g0" !in flags) return null
        val entry = fields["-entry"] ?: return null
        val profile = fields["-profile"] ?: return null
        val output = resolve(fields["-o"] ?: return null)
        if (!output.endsWith(".spv") || record.string("output")?.let { resolve(it) != output } == true) return null
        val options = listOf("-entry", entry, "-target", "spirv", "-profile", profile) + flags
        return Compilation(source, output, entry, fields["-stage"], options)
    } catch (_: InvalidPathException) {
        return null
    }
}

/** Recognize literal CMake custom commands. Never expand Ninja variables or shell expressions. */
internal fun ninjaCompilation(line: String): Compilation? {
    val prefix = "  COMMAND = cd "
    if (!line.startsWith(prefix) || "slangc" !in line || '$' in line || '`' in line) return null
    val parts = line.substring(prefix.length).split(" && ")
    if (parts.size !in 2..3) return null
    if (parts.size == 3) {
        val tail = arguments(parts.last()) ?: return null
        if (tail.firstOrNull()?.substringAfterLast('/') != "cmake" ||
            tail.drop(1).take(2) != listOf("-E", "cmake_transform_depfile")
        ) return null
    }
    val directory = arguments(parts.first())?.singleOrNull() ?: return null
    val file = arguments(parts[1])?.singleOrNull { it.endsWith(".slang") } ?: return null
    return compilation(JsonObject().apply {
        addProperty("directory", directory)
        addProperty("file", file)
        addProperty("command", parts[1])
    })
}

/** Only explicit comparison requests can read build commands or start the compiler. */
@Service(Service.Level.PROJECT)
internal class CompilationDatabase(private val project: Project) {
    private val compilerLock = Mutex()
    private data class Recipe(
        val build: ShaderBuild, val compiler: Path, val modified: String, val bytes: Long, val fileKey: String?,
    )
    private val verified = linkedMapOf<Recipe, Boolean>()

    private suspend fun read(): Map<String, List<Compilation>> = withContext(Dispatchers.IO) {
        val databases = smartReadAction(project) {
            val scope = GlobalSearchScope.projectScope(project)
            shaderDatabases.flatMap { FilenameIndex.getVirtualFilesByName(it, scope) }
        }
        val result = mutableListOf<Compilation>()
        var remaining = 64L * 1024 * 1024
        for (file in databases) {
            remaining -= file.length
            if (remaining < 0 || unsaved(file)) return@withContext emptyMap()
            try {
                if (file.name == "build.ninja") {
                    file.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val line = reader.readLine() ?: break
                            ninjaCompilation(line)?.let(result::add)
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
                        compilation(row.asJsonObject)?.let(result::add)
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
                    val compiler = Compiler.executable(project, settings).toRealPath()
                    val attrs = Files.readAttributes(compiler, BasicFileAttributes::class.java)
                    Recipe(build, compiler, attrs.lastModifiedTime().toString(), attrs.size(), attrs.fileKey()?.toString())
                }
                verified[key]?.let { return if (it) build else null }
                val match = runInterruptible(Dispatchers.IO) {
                    val code = Base64.getDecoder().decode(compilePreview(key.compiler, build, text))
                    HexFormat.of().formatHex(sha256(code)) == shader.binary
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
