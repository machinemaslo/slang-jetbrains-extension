package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.io.IOException
import java.nio.file.Path

private const val PROTOCOL = 1
internal const val MAX_REPLY_BYTES = 8 * 1024 * 1024

internal enum class Failure {
    UNAVAILABLE, BINDINGS, START, TIMEOUT, EXIT, PROTOCOL, OPEN, UNSUPPORTED, REPLAY, HELPER, CHANGED,
}

internal class RenderDocException(val reason: Failure, val detail: String = "", cause: Throwable? = null) :
    IOException("${reason.name}: $detail", cause)

internal data class ReplayCapabilities(
    val version: String,
    val apis: Set<String>,
    val gpus: List<String>,
    val images: Boolean,
)

/** Each operation owns both its wire name and its result type. Only this file interprets JSON. */
internal sealed class RenderDocOperation<T>(private val name: String, val timeoutSeconds: Long) {
    protected abstract fun result(data: JsonObject, work: Path?): T

    fun request(host: ReplayHost, path: Path?, revision: String? = null): String = JsonObject().apply {
        addProperty("protocol", PROTOCOL)
        addProperty("standalone", host.standalone)
        addProperty("operation", name)
        addProperty("modules", host.modules?.toString())
        addProperty("path", path?.toString())
        if (revision != null) addProperty("revision", revision)
        if (this@RenderDocOperation is Detail) add("query", Gson().toJsonTree(query))
        if (this@RenderDocOperation is Images) {
            addProperty("images", IMAGE_VERSION)
            add("items", Gson().toJsonTree(items))
        }
        if (this@RenderDocOperation is Control) {
            addProperty("ident", ident)
            addProperty("pid", pid)
        }
    }.toString()

    fun reply(bytes: ByteArray, work: Path? = null, measured: ((JsonObject) -> Unit)? = null): T {
        if (bytes.size > MAX_REPLY_BYTES) invalid("size")
        val json = try {
            JsonParser.parseString(bytes.decodeToString())
        } catch (error: JsonSyntaxException) {
            throw RenderDocException(Failure.PROTOCOL, cause = error)
        }
        if (!json.isJsonObject) invalid("envelope")
        val envelope = json.asJsonObject
        if (envelope.number("protocol") != PROTOCOL.toLong()) invalid("protocol")
        if (envelope.has("error")) {
            val code = envelope.text("error")
            val reason = Failure.entries.firstOrNull { it.name == code } ?: invalid("error")
            throw RenderDocException(reason, envelope.optional("detail").orEmpty())
        }
        val data = envelope.get("data")?.takeIf { it.isJsonObject } ?: invalid("data")
        envelope.get("timings")?.takeIf { it.isJsonObject }?.let { measured?.invoke(it.asJsonObject) }
        return result(data.asJsonObject, work)
    }

    object Probe : RenderDocOperation<ReplayCapabilities>("probe", 15) {
        override fun result(data: JsonObject, work: Path?): ReplayCapabilities {
            val version = data.text("version")
            if (version.isBlank()) throw RenderDocException(Failure.BINDINGS)
            return ReplayCapabilities(
                version, data.strings("apis").toSet(), data.strings("gpus"),
                data.has("images") && data.number("images") == IMAGE_VERSION,
            )
        }
    }

    object Header : RenderDocOperation<CaptureHeader>("header", 15) {
        override fun result(data: JsonObject, work: Path?) = header(data)
    }

    class Control(val ident: Int, val pid: Long) : RenderDocOperation<Long>("control", 15) {
        override fun result(data: JsonObject, work: Path?) = data.number("pid").takeIf { it > 0 } ?: invalid("pid")
    }

    class Images(val items: List<ImageRequest>) : RenderDocOperation<List<Preview>>("images", 45) {
        init {
            require(items.size in 1..IMAGE_BATCH && items.count { it.large } <= 1)
        }

        override fun result(data: JsonObject, work: Path?): List<Preview> {
            val statuses = data.strings("statuses")
            if (work == null || data.number("images") != IMAGE_VERSION || statuses.size != items.size) invalid("images")
            return statuses.mapIndexed { i, status ->
                when (status) {
                    "ok" -> readPreview(work.resolve("$i.rgb"), items[i].large)
                    "range", "unsupported" -> Preview(failure = Failure.UNSUPPORTED)
                    "unavailable" -> Preview(failure = Failure.REPLAY)
                    else -> invalid("status")
                }
            }
        }
    }

    class Detail(val query: ReplayQuery) : RenderDocOperation<ReplayData>("detail", 90) {
        override fun result(data: JsonObject, work: Path?): ReplayData {
            val version = if (query.kind == QueryKind.PIPELINE) 2L else 1L
            if (work == null || data.number("version") != version) invalid("detail")
            validateTree(data, 0)
            val rows = data.objects("rows").map { row ->
                ReplayRow(row.number("event"), row.strings("cells"))
            }.toList()
            return when (query.kind) {
                QueryKind.PIPELINE -> {
                    fun dimensions(key: String): Dimensions? {
                        if (!data.has(key)) return null
                        val values = data.get(key).takeIf { it.isJsonArray }?.asJsonArray ?: invalid(key)
                        if (values.size() != 3) invalid(key)
                        fun axis(i: Int) = values[i].takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                            ?.asString?.toLongOrNull()?.takeIf { it in 0..0xffffffffL } ?: invalid(key)
                        return Dimensions(axis(0), axis(1), axis(2))
                    }
                    val properties = data.objects("properties").map { item ->
                        val name = item.text("group")
                        val group = PipelineGroup.entries.firstOrNull { it.name.equals(name, true) } ?: invalid("group")
                        PipelineProperty(group, item.text("label"), item.strings("values"))
                    }.toList()
                    if (properties.size > 2048) invalid("properties")
                    ReplayData(rows, properties = properties, groups = dimensions("groups"), threads = dimensions("threads"))
                }
                QueryKind.TEXELS -> {
                    fun dimension(key: String) = data.number(key).takeIf { it in 1..1024 }?.toInt() ?: invalid(key)
                    val spec = TileSpec(
                        dimension("width"), dimension("height"), dimension("channels"), dimension("bytes"),
                        data.text("component"), data.flag("bgra"),
                    )
                    val tile = spec.read(work.resolve("tile.bin"))
                    val prior = if (query.compare && data.flag("paired")) spec.read(work.resolve("prior.bin")) else null
                    val digest = if (query.fingerprint) data.text("sliceDigest").also {
                        if (it.length != 64 || it.any { c -> c !in '0'..'9' && c !in 'a'..'f' }) invalid("sliceDigest")
                    } else null
                    ReplayData(rows, tile, prior, sliceDigest = digest)
                }
                QueryKind.BUFFER -> ReplayData(
                    rows,
                    page = BufferPage(
                        readBlock(work.resolve("page.bin"), query.count, 65536),
                        if (query.compare) readBlock(work.resolve("prior.bin"), query.count, 65536) else null,
                    ),
                )
                else -> ReplayData(rows, device = data.optional("device").orEmpty())
            }
        }
    }

    object Inspect : RenderDocOperation<CaptureMetadata>("inspect", 120) {
        override fun result(data: JsonObject, work: Path?): CaptureMetadata {
            val digest = data.text("sha256")
            if (digest.length != 64 || digest.any { it !in "0123456789abcdef" }) invalid("sha256")
            return CaptureMetadata(
                header(data), digest, data.optional("application"), data.optional("gpu"),
                data.optional("driver"), data.optional("replayDriver"), data.flag("degraded"),
                data.number("frame").takeUnless { it == 0xffffffffL },
                data.number("time").takeIf { it > 0 },
                data.number("draws"), data.number("dispatches"),
                data.strings("stages").toSet(), data.flag("debug"),
                analysis(data),
            )
        }
    }
}

private fun analysis(data: JsonObject): FrameAnalysis {
    val json = data.get("analysis")?.takeIf { it.isJsonObject }?.asJsonObject ?: invalid("analysis")
    if (json.number("version") != ANALYSIS_VERSION.toLong() || json.text("renderDoc").isBlank()) invalid("version")
    if (json.get("shaders")?.isJsonObject != true || json.get("events")?.isJsonArray != true ||
        json.get("resources")?.isJsonArray != true
    ) invalid("analysis")
    validateTree(json, 0)
    for ((id, module) in json.getAsJsonObject("shaders").entrySet()) {
        if (id.length != 64 || !module.isJsonObject) invalid("shader")
        val shader = module.asJsonObject
        shader.text("stage")
        shader.text("entry")
        val binary = shader.text("binary")
        if (binary.isNotEmpty() && binary.length != 64) invalid("binary")
        for (source in shader.objects("sources")) {
            source.text("path")
            source.text("digest")
        }
    }
    for (event in json.objects("events")) {
        for (access in event.objects("accesses")) {
            val mode = access.text("mode")
            if (AccessMode.entries.none { it.name == mode }) invalid("mode")
        }
    }
    val frame = try {
        Gson().fromJson(json, FrameAnalysis::class.java)
    } catch (error: JsonSyntaxException) {
        throw RenderDocException(Failure.PROTOCOL, cause = error)
    }
    var last = -1L
    for ((id, _, accesses) in frame.events) {
        if (id <= last) invalid("event order")
        last = id
        for (access in accesses) {
            if (access.resource.isBlank() || (access.shader.isNotEmpty() && access.shader !in frame.shaders)) {
                invalid("access")
            }
        }
    }
    return frame
}

private fun validateTree(element: JsonElement, depth: Int) {
    if (depth > 12 || element.isJsonNull) invalid("analysis")
    if (element.isJsonArray) element.asJsonArray.forEach { validateTree(it, depth + 1) }
    if (element.isJsonObject) element.asJsonObject.entrySet().forEach { validateTree(it.value, depth + 1) }
}

private fun JsonObject.objects(key: String) =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.asSequence()?.map {
        if (it.isJsonObject) it.asJsonObject else invalid(key)
    } ?: invalid(key)

private fun header(data: JsonObject): CaptureHeader {
    val support = when (data.text("support")) {
        "Supported" -> ReplaySupport.SUPPORTED
        "SuggestRemote" -> ReplaySupport.SUGGEST_REMOTE
        "Unsupported" -> ReplaySupport.UNSUPPORTED
        else -> invalid("support")
    }
    return CaptureHeader(data.text("api"), data.text("machine"), support)
}

private fun invalid(key: String): Nothing = throw RenderDocException(Failure.PROTOCOL, key)

private fun JsonElement.string(key: String): String =
    if (isJsonPrimitive && asJsonPrimitive.isString) asString else invalid(key)

private fun JsonObject.text(key: String): String = get(key)?.string(key) ?: invalid(key)

private fun JsonObject.optional(key: String): String? =
    get(key)?.takeUnless { it.isJsonNull }?.string(key)?.takeIf { it.isNotBlank() }

private fun JsonObject.strings(key: String): List<String> =
    get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.string(key) } ?: invalid(key)

private fun JsonObject.number(key: String): Long = get(key)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull() ?: invalid(key)

private fun JsonObject.flag(key: String): Boolean = get(key)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: invalid(key)
