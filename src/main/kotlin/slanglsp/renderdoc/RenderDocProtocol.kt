package slanglsp.renderdoc

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat
import slanglsp.analysis.sha256

private const val PROTOCOL = 1
internal const val MAX_REPLY_BYTES = 8 * 1024 * 1024

internal data class ShaderReplacement(
    val event: Long, val stage: String, val binary: String, val spirv: String,
    val additional: List<ShaderReplacement> = emptyList(),
)

internal enum class Failure {
    UNAVAILABLE, BINDINGS, ISOLATION, START, TIMEOUT, EXIT, PROTOCOL, OPEN, UNSUPPORTED, REPLAY, HELPER, CHANGED,
}

internal class RenderDocException(val reason: Failure, val detail: String = "", cause: Throwable? = null) :
    IOException("${reason.name}: $detail", cause)

internal data class ReplayCapabilities(
    val version: String,
    val apis: Set<String>,
    val gpus: List<String>,
    val images: Boolean,
    val vulkanDriver: String,
)

/** Each operation owns both its wire name and its result type. Only this file interprets JSON. */
internal sealed class RenderDocOperation<T>(
    private val name: String,
    val timeoutSeconds: Long,
    private val replacement: ShaderReplacement? = null,
) {
    val retryAfterExit get() = replacement == null && (this is Images || this is Detail || this is Bindings || this === Inspect)

    protected abstract fun result(data: JsonObject, work: Path?): T

    fun request(host: ReplayHost, path: Path?, revision: String? = null, directory: Path? = null): String = JsonObject().apply {
        addProperty("protocol", PROTOCOL)
        addProperty("standalone", host.standalone)
        addProperty("operation", name)
        if (this@RenderDocOperation is Inspect) addProperty("pages", true)
        addProperty("modules", host.modules?.toString())
        addProperty("path", path?.toString())
        if (revision != null) addProperty("revision", revision)
        if (replacement != null) {
            require(replacement.additional.size < 16 && replacement.additional.all { it.additional.isEmpty() })
            val changes = listOf(replacement.copy(additional = emptyList())) + replacement.additional
            val encoded = Gson().toJsonTree(changes).asJsonArray
            if (directory != null) for ((index, item) in encoded.withIndex()) {
                val shader = item.asJsonObject
                val payload = shader.remove("spirv").asString
                if (payload.length > 5_592_408) invalid("replacement length")
                val bytes = try {
                    Base64.getDecoder().decode(payload)
                } catch (_: IllegalArgumentException) {
                    invalid("replacement encoding")
                }
                if (bytes.size !in 20..4_194_304) invalid("replacement length")
                Files.write(directory.resolve("shader-$index.spv"), bytes)
                shader.addProperty("payload", bytes.size)
                shader.addProperty("digest", HexFormat.of().formatHex(sha256(bytes)))
            }
            add("replacements", encoded)
        }
        if (this@RenderDocOperation is Bindings) {
            addProperty("event", event.id)
            addProperty("offset", offset)
            val gson = Gson()
            add("stages", gson.toJsonTree(event.shaders.associateWith { key ->
                val shader = modules.getValue(key)
                mapOf("stage" to shader.stage, "binary" to shader.binary)
            }))
            add("accesses", gson.toJsonTree(event.accesses.filter { it.shader in event.shaders && it.space >= 0 }))
        }
        if (this@RenderDocOperation is Detail) add("query", Gson().toJsonTree(query))
        if (this@RenderDocOperation is Images) {
            addProperty("images", IMAGE_VERSION)
            add("items", Gson().toJsonTree(items))
        }
        if (this@RenderDocOperation is Control) {
            addProperty("ident", ident)
            addProperty("pid", pid)
            addProperty("frame", frame)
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
        return try {
            result(data.asJsonObject, work)
        } catch (error: JsonSyntaxException) {
            throw RenderDocException(Failure.PROTOCOL, cause = error)
        } catch (error: com.google.gson.stream.MalformedJsonException) {
            throw RenderDocException(Failure.PROTOCOL, cause = error)
        }
    }

    object Probe : RenderDocOperation<ReplayCapabilities>("probe", 15) {
        override fun result(data: JsonObject, work: Path?): ReplayCapabilities {
            val version = data.text("version")
            if (version.isBlank()) throw RenderDocException(Failure.BINDINGS)
            return ReplayCapabilities(
                version, data.strings("apis").toSet(), data.strings("gpus"),
                data.has("images") && data.number("images") == IMAGE_VERSION,
                if (data.has("vulkanDriver")) data.text("vulkanDriver") else "",
            )
        }
    }

    object Header : RenderDocOperation<CaptureHeader>("header", 15) {
        override fun result(data: JsonObject, work: Path?) = header(data)
    }

    class Control(val ident: Int, val pid: Long, val frame: Int = 0) : RenderDocOperation<Long>("control", 15) {
        override fun result(data: JsonObject, work: Path?) = data.number("pid").takeIf { it > 0 } ?: invalid("pid")
    }

    class Images(val items: List<ImageRequest>, replacement: ShaderReplacement? = null) :
        RenderDocOperation<List<Preview>>("images", 45, replacement) {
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

    class Bindings(val event: FrameEvent, val modules: Map<String, ShaderModule>, val offset: Int = 0) :
        RenderDocOperation<FrameEvent>("bindings", 30) {
        override fun result(data: JsonObject, work: Path?): FrameEvent {
            validateTree(data, 0)
            val detail = Gson().fromJson(data, FrameEvent::class.java)
            if (detail.id != event.id || detail.pipeline != event.pipeline || detail.descriptorOffset != offset ||
                detail.descriptors.size > 1024 || detail.descriptorCount > 4096 ||
                offset > 0 && (detail.descriptors.isEmpty() || detail.descriptorCount <= offset) ||
                detail.push.any { it.shader !in event.shaders }
            ) invalid("binding event")
            return event.copy(
                descriptors = detail.descriptors, descriptorCount = detail.descriptorCount, descriptorOffset = offset,
                push = detail.push, bindingCoverage = detail.bindingCoverage, constantCoverage = detail.constantCoverage,
            )
        }
    }

    class Detail(val query: ReplayQuery, replacement: ShaderReplacement? = null) :
        RenderDocOperation<ReplayData>("detail", 90, replacement) {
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
                analysis(data, work),
            )
        }
    }
}

private fun analysis(data: JsonObject, work: Path?): FrameAnalysis {
    val json = data.get("analysis")?.takeIf { it.isJsonObject }?.asJsonObject ?: invalid("analysis")
    if (json.number("version") != ANALYSIS_VERSION.toLong() || json.text("renderDoc").isBlank()) invalid("version")
    val frame = if (json.has("pages")) {
        readPages(json, work ?: invalid("pages"))
    } else decodeFrame(json)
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

private fun readPages(json: JsonObject, work: Path): FrameAnalysis {
    val shaders = linkedMapOf<String, ShaderModule>()
    val events = ArrayList<FrameEvent>()
    val resources = ArrayList<GpuResource>()
    var budget = 512L * 1024 * 1024
    val pages = json.objects("pages").toList()
    if (pages.size > 1024) invalid("pages")
    json.remove("pages")
    json.add("events", com.google.gson.JsonArray())
    json.add("resources", com.google.gson.JsonArray())
    json.add("shaders", JsonObject())
    val header = decodeFrame(json)
    val gson = Gson()
    val accesses = hashMapOf<ResourceAccess, ResourceAccess>()
    var accessCount = 0L
    for ((index, page) in pages.withIndex()) {
        val size = page.number("size")
        budget -= size
        if (size !in 2..MAX_REPLY_BYTES.toLong() || budget < 0) invalid("page size")
        val file = work.resolve("analysis-$index.json")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) invalid("page")
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(size.toInt() + 1) }
        if (bytes.size.toLong() != size || HexFormat.of().formatHex(sha256(bytes)) != page.text("digest")) invalid("page")
        val section = page.text("section")
        if (section !in setOf("events", "resources", "shaders")) invalid("section")
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (section == "events") {
            JsonReader(bytes.inputStream().reader()).use { reader ->
                if (reader.peek() != JsonToken.BEGIN_ARRAY) invalid("event page")
                reader.beginArray()
                while (reader.hasNext()) {
                    if (events.size >= 1_000_000) invalid("event limit")
                    if (events.size % 1024 == 0) ProgressManager.checkCanceled()
                    val row = JsonParser.parseReader(reader)
                    if (!row.isJsonObject) invalid("event")
                    validateTree(row, 0)
                    val jsonEvent = row.asJsonObject
                    validateAccesses(jsonEvent)
                    val event = gson.fromJson(jsonEvent, FrameEvent::class.java)
                    accessCount += event.accesses.size
                    if (accessCount > 8_000_000) invalid("access limit")
                    val slots = if (jsonEvent.has("descriptorRef")) {
                        val ref = jsonEvent.number("descriptorRef")
                        if (ref !in 0L until events.size.toLong() || jsonEvent.has("descriptors")) invalid("descriptor reference")
                        events[ref.toInt()].descriptors.takeIf { it.isNotEmpty() } ?: invalid("empty layout")
                    } else event.descriptors
                    events.add(event.compact(slots, accesses))
                }
                reader.endArray()
                if (reader.peek() != JsonToken.END_DOCUMENT) invalid("event page")
            }
            continue
        }
        val part = json.deepCopy()
        try {
            part.add(section, JsonParser.parseString(bytes.decodeToString()))
        } catch (error: JsonSyntaxException) {
            throw RenderDocException(Failure.PROTOCOL, cause = error)
        }
        val frame = decodeFrame(part)
        if (shaders.size + frame.shaders.size > 100_000) invalid("shader count limit")
        if (resources.size + frame.resources.size > 1_000_000) invalid("resource limit")
        if (frame.shaders.keys.any(shaders::containsKey)) invalid("duplicate shader")
        shaders.putAll(frame.shaders)
        resources.addAll(frame.resources)
    }
    return header.copy(shaders = shaders, events = events, resources = resources)
}

private fun decodeFrame(json: JsonObject): FrameAnalysis {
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
    for (event in json.objects("events")) validateAccesses(event)
    return try {
        Gson().fromJson(json, FrameAnalysis::class.java)
    } catch (error: JsonSyntaxException) {
        throw RenderDocException(Failure.PROTOCOL, cause = error)
    }
}

private fun validateAccesses(event: JsonObject) {
    for (access in event.objects("accesses")) {
        val mode = access.text("mode")
        if (AccessMode.entries.none { it.name == mode }) invalid("mode")
    }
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
