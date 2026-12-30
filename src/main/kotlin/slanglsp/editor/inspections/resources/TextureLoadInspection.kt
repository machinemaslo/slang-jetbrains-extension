package slanglsp.editor.inspections.resources

import com.intellij.openapi.progress.ProgressManager
import slanglsp.SlangBundle.message
import slanglsp.language.CodeToken
import slanglsp.language.isAsciiIdentifier

private val loadDimensions = mapOf(
    "Texture1D" to 2, "Texture1DArray" to 3, "Texture2D" to 3, "Texture2DArray" to 4, "Texture3D" to 4,
)
private val texturePrefixes = setOf("]", "public", "uniform")
private val qualifiedAccess = setOf(".", ":", ">")
private val typeDeclarations = setOf("struct", "class", "interface", "typealias", "extension")

private class GlobalTexture(val name: CodeToken, val dimensions: Int)

internal class TextureLoadInspection : ShaderSourceInspection() {
    override fun getShortName() = "SlangTextureLoad"

    override fun select(findings: ShaderFindings) = findings.textureLoads

    override fun description(argument: String) = message("inspection.texture.load.problem", argument)
}

internal fun textureLoads(tokens: List<CodeToken>, declarations: List<ShaderDeclaration>): Map<CodeToken, String> {
    val globals = mutableMapOf<String, GlobalTexture>()
    for (declaration in declarations) {
        ProgressManager.checkCanceled()
        if (declaration.body != null) continue
        val texture = declaration.header.globalTexture() ?: continue
        globals[texture.name.text] = texture
    }
    if (globals.isEmpty()) return emptyMap()

    // A second declaration, parameter or unclassified use could shadow the global.
    val receivers = mutableListOf<Int>()
    for (i in tokens.indices) {
        ProgressManager.checkCanceled()
        val token = tokens[i]
        if (token.text in loadDimensions && (tokens.word(i - 1) in typeDeclarations || tokens.word(i + 1) == ";")) {
            return emptyMap()
        }
        val global = globals[token.text] ?: continue
        if (token == global.name) continue
        if (tokens.word(i + 1) == "." && tokens.word(i - 1) !in qualifiedAccess) {
            receivers.add(i)
        } else {
            globals.remove(token.text)
        }
    }
    return buildMap {
        for (i in receivers) {
            ProgressManager.checkCanceled()
            val name = tokens[i].text
            val dimensions = globals[name]?.dimensions ?: continue
            val invalid = tokens.invalidLoad(i + 2, dimensions) ?: continue
            put(invalid, name)
        }
    }
}

private fun List<CodeToken>.globalTexture(): GlobalTexture? {
    val type = indexOfFirst { it.text in loadDimensions }
    if (type < 0 || type > 0 && word(type - 1) !in texturePrefixes) return null
    val name = if (word(type + 1) == "<") {
        if (!word(type + 2).isAsciiIdentifier() || word(type + 3) != ">") return null
        type + 4
    } else {
        type + 1
    }
    if (!word(name).isAsciiIdentifier()) return null
    if (name != lastIndex && !(word(name + 1) == ":" && word(name + 2) == "register")) return null
    return GlobalTexture(this[name], loadDimensions.getValue(this[type].text))
}

private fun List<CodeToken>.invalidLoad(method: Int, dimensions: Int): CodeToken? {
    if (word(method) == "mips" && word(method + 1) == "[" && word(method + 4) == "]" && word(method + 5) == "[") {
        return negativeLiteral(method + 2)
    }
    if (word(method) != "Load" || word(method + 1) != "(" ||
        word(method + 2) != "int$dimensions" || word(method + 3) != "("
    ) return null

    // Only the single-argument overload: a separate texel offset can bring a negative coordinate in bounds.
    var i = method + 4
    var invalid: CodeToken? = null
    repeat(dimensions) {
        val negative = negativeLiteral(i)
        if (negative != null) {
            invalid = negative
            i += 2
        } else {
            if (word(i).toIntOrNull() == null && !word(i).isAsciiIdentifier()) return null
            i++
        }
        // An identifier may supply several lanes, as in int3(pixel, -1).
        if (word(i) == ")" && word(i + 1) == ")") return invalid
        if (word(i++) != ",") return null
    }
    return null
}

private fun List<CodeToken>.negativeLiteral(i: Int): CodeToken? {
    if (word(i) != "-" || (word(i + 1).toIntOrNull() ?: 0) <= 0) return null
    return this[i]
}
