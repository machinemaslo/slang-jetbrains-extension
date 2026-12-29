package slanglsp.gpu.runtime

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import slanglsp.renderdoc.ShaderModule

internal const val BUILD_EXTENSION = "slangbuild"
internal const val MAX_BUILD_BYTES = 512 * 1024
internal val shaderBuildIndex = ID.create<String, Void>("slang.gpu.builds")

/** Indexed during normal IDE indexing, including projects with no imported captures. */
internal class ShaderBuildIndex : ScalarIndexExtension<String>() {
    override fun getName() = shaderBuildIndex
    override fun getVersion() = 2
    override fun dependsOnFileContent() = true
    override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE
    override fun getInputFilter() = FileBasedIndex.InputFilter { it.extension == BUILD_EXTENSION }

    override fun getIndexer() = DataIndexer<String, Void?, FileContent> { input ->
        if (input.content.size > MAX_BUILD_BYTES) return@DataIndexer emptyMap()
        val build = shaderBuild(input.content.decodeToString()) ?: return@DataIndexer emptyMap()
        mapOf(build.binary to null)
    }
}

/** Manifest paths are lookup keys only. Never open a path from build metadata. */
internal data class ShaderBuild(
    val binary: String,
    val entry: String,
    val stage: String,
    val source: String,
    val inputs: Map<String, String>,
    val usedBindings: Set<String>,
    val options: List<String>,
    val includeRoots: List<String> = emptyList(),
    val reproduced: Boolean = false,
)

private val digestPattern = Regex("[0-9a-f]{64}")
private val profile = Regex("spirv_1_[0-6]")
private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
private val switches = setOf(
    "-O0", "-O1", "-O2", "-O3", "-g0", "-g1", "-g2", "-g3",
    "-matrix-layout-column-major", "-matrix-layout-row-major", "-emit-spirv-directly",
)
private val define = Regex("-D[A-Za-z_][A-Za-z0-9_]*(=[A-Za-z0-9_.+-]+)?")
private val argument = Regex("""\s*(?:"([^"]*)"|([^\s"]+))""")
private val valued = setOf("-target", "-profile", "-entry", "-stage")

internal fun arguments(command: String): List<String>? {
    val result = mutableListOf<String>()
    val text = command.trim()
    var index = 0
    while (index < text.length) {
        if (result.size >= 256 || index > 0 && !text[index].isWhitespace()) return null
        val match = argument.matchAt(text, index) ?: return null
        result.add(match.groups[1]?.value ?: match.groupValues[2])
        index = match.range.last + 1
    }
    return result
}

internal fun safeSwitch(value: String) = value in switches || define.matches(value)

// Never execute arbitrary command-line options supplied by a project manifest.
internal val ShaderBuild.previewable: Boolean
    get() = (stage == "fragment" || stage == "compute") && source in inputs && inputs.size <= 512 &&
        identifier.matches(entry) && options.size in 6..128 &&
        options.take(5) == listOf("-entry", entry, "-target", "spirv", "-profile") &&
        profile.matches(options[5]) && options.drop(6).all(::safeSwitch)

/** Recover a recipe only after all debug sources have been verified. Never forward captured paths. */
internal fun ShaderModule.debugBuild(
    source: String, inputs: Map<String, String>, mapping: SourceRoots = SourceRoots(),
): ShaderBuild? {
    if (encoding != "SPIRV" || compiler != "slangSPIRV" || !digestPattern.matches(binary)) return null
    val command = options.singleOrNull { it.startsWith("@cmdline=") }?.substringAfter('=') ?: return null
    val args = arguments(command)?.iterator() ?: return null
    val values = mutableMapOf<String, String>()
    val flags = mutableListOf<String>()
    val roots = linkedSetOf<String>()
    while (args.hasNext()) {
        val key = args.next()
        when {
            safeSwitch(key) -> flags.add(key)
            key == "-D" && args.hasNext() -> {
                val flag = "-D${args.next()}"
                if (!define.matches(flag)) return null
                flags.add(flag)
            }
            key.startsWith("-I") -> {
                val path = if (key == "-I") {
                    if (!args.hasNext()) return null
                    args.next()
                } else key.substring(2)
                val root = path.replace('\\', '/').trimEnd('/')
                if (root.isBlank() || root.startsWith('-')) return null
                // Ignore toolchain search directories. Recreate only ancestors of verified input files.
                val local = if (root == mapping.recorded) mapping.local else mapping.map(root) ?: root
                if (inputs.keys.any { it.startsWith("$local/") }) roots.add(local)
            }
            key in valued && args.hasNext() -> {
                if (values.put(key, args.next()) != null) return null
            }
            else -> return null
        }
    }
    if (values["-entry"] != entryName || values["-target"] != "spirv" || values["-stage"] != stage.lowercase()) return null
    val target = values["-profile"] ?: return null
    val options = listOf("-entry", entryName, "-target", "spirv", "-profile", target) + flags
    return ShaderBuild(binary, entryName, if (stage == "Pixel") "fragment" else stage.lowercase(),
        source, inputs, emptySet(), options, roots.toList()).takeIf { it.previewable }
}

internal fun shaderBuild(text: String): ShaderBuild? {
    val root = try {
        JsonParser.parseString(text)
    } catch (_: JsonParseException) {
        return null
    }
    if (!root.isJsonObject) return null
    val record = root.asJsonObject
    fun field(key: String) = record[key]?.takeIf { it.isJsonPrimitive }?.asString
    if (field("version") != "1") return null
    val binary = field("binary")?.takeIf(digestPattern::matches) ?: return null
    val source = field("source") ?: return null
    val files = record["inputs"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    if (files.size() !in 1..512 || !files.has(source)) return null
    val inputs = files.entrySet().associate { (path, hash) ->
        if (!hash.isJsonPrimitive || !digestPattern.matches(hash.asString)) return null
        path to hash.asString
    }
    val bindings = buildSet {
        val rows = record["bindings"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return@buildSet
        for (row in rows) {
            if (!row.isJsonObject) continue
            val binding = row.asJsonObject["binding"]?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            fun value(key: String) = binding[key]?.takeIf { it.isJsonPrimitive }?.asString
            if (value("kind") != "descriptorTableSlot" || value("used") != "1") continue
            val space = value("space")?.toIntOrNull() ?: 0
            val slot = value("index")?.toIntOrNull() ?: continue
            add("$space:$slot")
        }
    }
    val options = record["options"]?.takeIf { it.isJsonArray }?.asJsonArray?.map {
        if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) return null
        it.asString
    }.orEmpty()
    return ShaderBuild(binary, field("entry") ?: return null, field("stage") ?: return null, source, inputs, bindings, options)
}
