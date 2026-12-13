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

internal data class ReplayCapabilities(val version: String, val apis: Set<String>, val gpus: List<String>)

/** Each operation owns both its wire name and its result type. Only this file interprets JSON. */
internal sealed class RenderDocOperation<T>(private val name: String, val timeoutSeconds: Long) {
    protected abstract fun result(data: JsonObject): T

    fun request(host: ReplayHost, path: Path?): String = JsonObject().apply {
        addProperty("protocol", PROTOCOL)
        addProperty("standalone", host.standalone)
        addProperty("operation", name)
        addProperty("modules", host.modules?.toString())
        addProperty("path", path?.toString())
        if (this@RenderDocOperation is Control) {
            addProperty("ident", ident)
            addProperty("pid", pid)
        }
    }.toString()

    fun reply(bytes: ByteArray): T {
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
        return result(data.asJsonObject)
    }

    object Probe : RenderDocOperation<ReplayCapabilities>("probe", 15) {
        override fun result(data: JsonObject): ReplayCapabilities {
            val version = data.text("version")
            if (version.isBlank()) throw RenderDocException(Failure.BINDINGS)
            return ReplayCapabilities(version, data.strings("apis").toSet(), data.strings("gpus"))
        }
    }

    object Header : RenderDocOperation<CaptureHeader>("header", 15) {
        override fun result(data: JsonObject) = header(data)
    }

    class Control(val ident: Int, val pid: Long) : RenderDocOperation<Long>("control", 15) {
        override fun result(data: JsonObject) = data.number("pid").takeIf { it > 0 } ?: invalid("pid")
    }

    object Inspect : RenderDocOperation<CaptureMetadata>("inspect", 120) {
        override fun result(data: JsonObject): CaptureMetadata {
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
    for (event in frame.events) {
        if (event.id <= last) invalid("event order")
        last = event.id
        for (access in event.accesses) {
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
