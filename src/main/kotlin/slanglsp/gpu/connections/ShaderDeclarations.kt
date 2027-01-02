package slanglsp.gpu.connections

import com.intellij.openapi.progress.ProgressManager
import slanglsp.gpu.model.Address
import slanglsp.gpu.model.ShaderFact
import slanglsp.language.CodeToken
import slanglsp.language.isAsciiIdentifier

/** Global declarations are useful for reflection even when no source read can be proved. */
internal class ResourceDeclaration(
    val name: String,
    val offset: Int,
    val type: String,
    val argument: String?,
    val address: Address?,
) {
    fun fact(entry: String, stage: String, resolved: Address, digest: String) =
        ShaderFact(name, entry, stage, "global", resolved, offset, digest)
}

internal class ShaderDeclarations(tokens: List<CodeToken>) {
    val resources = ResourceParser(tokens).collectResources()
    private val byName = resources.groupBy { it.name }
    private val byAddress = resources.filter { it.address != null }.groupBy { it.address }

    fun unique(name: String): ResourceDeclaration? {
        val declaration = byName[name]?.singleOrNull() ?: return null
        if (declaration.address != null && byAddress[declaration.address]?.size != 1) return null
        return declaration
    }
}

// The cached declaration index must not keep the entire token stream alive.
private class ResourceParser(private val tokens: List<CodeToken>) {
    private fun word(i: Int) = tokens.getOrNull(i)?.text.orEmpty()

    private fun attribute(end: Int): Address? {
        fun vk(i: Int) = word(i - 5) == "[" && word(i - 4) == "[" && word(i - 3) == "vk" &&
            word(i - 2) == ":" && word(i - 1) == ":"
        if (word(end) != "]" || word(end - 1) != "]") return null
        if (word(end - 2) == "push_constant" && vk(end - 2)) return Address.PushConstants
        val i = end - 7
        if (!vk(i) || word(i) != "binding" || word(i + 1) != "(" || word(i + 3) != "," || word(i + 5) != ")") {
            return null
        }
        val slot = word(i + 2).toIntOrNull() ?: return null
        val set = word(i + 4).toIntOrNull() ?: return null
        return Address.Vulkan(set, slot, 0)
    }

    private fun register(i: Int): Address.Register? {
        if (word(i) != ":" || word(i + 1) != "register" || word(i + 2) != "(") return null
        val name = word(i + 3)
        val kind = name.firstOrNull()?.takeIf { it in "tubs" } ?: return null
        val index = name.drop(1).toIntOrNull() ?: return null
        val explicit = word(i + 4) == ","
        val end = if (explicit) i + 6 else i + 4
        if (word(end) != ")" || word(end + 1) != ";") return null
        val space = if (explicit) {
            val value = word(i + 5)
            if (!value.startsWith("space")) return null
            value.drop(5).toIntOrNull() ?: return null
        } else {
            0
        }
        return Address.Register(kind, space, index, 0)
    }

    fun collectResources(): List<ResourceDeclaration> {
        val result = mutableListOf<ResourceDeclaration>()
        var depth = 0
        for (i in tokens.indices) {
            ProgressManager.checkCanceled()
            val type = word(i)
            if (type == "{" || type == "}") {
                depth += if (type == "{") 1 else -1
                continue
            }
            if (depth != 0) continue
            val id = when {
                word(i + 1) != "<" -> i + 1
                word(i + 3) == ">" -> i + 4
                word(i + 3) == "," && word(i + 4).isAsciiIdentifier() && word(i + 5) == ">" -> i + 6
                else -> continue
            }
            if (word(id + 1) != ";" && word(id + 1) != ":") continue
            if (!type.isAsciiIdentifier() || !word(id).isAsciiIdentifier()) continue
            val end = if (word(i - 1) == "public") i - 2 else i - 1
            val annotation = attribute(end)
            if (word(end) == "]" && annotation == null) continue
            val address = when (word(id + 1)) {
                ";" -> annotation
                ":" -> register(id + 1) ?: continue
                else -> continue
            }
            if (address == null && "Buffer" !in type && "Texture" !in type && "Sampler" !in type) continue
            result.add(ResourceDeclaration(word(id), tokens[id].start, type, if (id != i + 1) word(i + 2) else null, address))
        }
        return result
    }
}
