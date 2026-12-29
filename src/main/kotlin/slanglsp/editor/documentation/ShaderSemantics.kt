package slanglsp.editor.documentation

import com.intellij.psi.PsiElement
import java.util.Locale
import slanglsp.SlangBundle
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.isSlangIdentifierToken

internal fun semanticDetail(name: String, standalone: Boolean = false): ShaderProperty {
    val key = shaderSemanticKey(name)
    if (key == "documentation.shader.semantic.target") {
        return ShaderProperty(SlangBundle.message(key), name.drop("SV_Target".length).ifEmpty { "0" })
    }
    val text = SlangBundle.message(key)
    return ShaderProperty(if (standalone) SlangBundle.message("documentation.shader.semantic") else name, text, description = true)
}

internal fun shaderSemanticKey(name: String): String {
    if (!name.startsWith("SV_", ignoreCase = true) && !name.startsWith("TEXCOORD", ignoreCase = true)) {
        return "documentation.shader.semantic.user"
    }

    val upper = name.uppercase(Locale.ROOT)
    if (upper.startsWith("SV_TARGET") && upper.removePrefix("SV_TARGET").all { it in '0'..'9' }) {
        return "documentation.shader.semantic.target"
    }
    if (upper.startsWith("TEXCOORD") && upper.removePrefix("TEXCOORD").all { it in '0'..'9' }) {
        return "documentation.shader.semantic.texcoord"
    }
    return shaderSemantics[upper.trimEnd { it in '0'..'9' }]
        ?: "documentation.shader.semantic.system"
}

internal fun hasSemanticOwner(colon: PsiElement?): Boolean {
    if (colon?.textMatches(":") != true) return false
    val end = colon.adjacentCodeToken(forward = false) ?: return false
    val owner = when {
        end.textMatches(")") -> functionBeforeParameters(end)
        end.textMatches("]") -> beforeShaderArray(end)
        else -> end
    } ?: return false
    if (owner.node.elementType.isSlangIdentifierToken()) {
        val type = owner.adjacentCodeToken(forward = false)?.let(::declarationTypeStart)
        if (type != null && type.text !in nonSemanticIntroducers) return true
    }
    if (end.textMatches(")")) return false

    // Slang's named syntax places the type between two colons: id : uint3 : SV_DispatchThreadID.
    val type = declarationTypeStart(end) ?: return false
    val typeColon = type.adjacentCodeToken(forward = false) ?: return false
    if (!typeColon.textMatches(":")) return false
    val variable = typeColon.adjacentCodeToken(forward = false) ?: return false
    val prefix = variable.adjacentCodeToken(forward = false) ?: return false
    return variable.node.elementType.isSlangIdentifierToken() && canPrecedeNamedDeclarator(prefix)
}

private fun functionBeforeParameters(end: PsiElement): PsiElement? {
    val opening = end.shaderDelimiter(")", "(", forward = false) ?: return null
    val function = opening.adjacentCodeToken(forward = false) ?: return null
    return if (function.textMatches(">")) {
        function.shaderDelimiter(">", "<", forward = false)?.adjacentCodeToken(forward = false)
    } else {
        function
    }
}

private fun beforeShaderArray(end: PsiElement): PsiElement? {
    val origin = end.textOffset
    var token = end
    repeat(SHADER_SCAN_LIMIT) {
        if (!token.textMatches("]")) return token
        if (origin - token.textOffset > SHADER_SOURCE_LIMIT) return null
        token = token.shaderDelimiter("]", "[", forward = false)?.adjacentCodeToken(forward = false) ?: return null
    }
    return null
}

internal fun shaderAttributeDocumentation(name: PsiElement, next: PsiElement): HoverDefinition? {
    val file = name.containingFile
    val source = file.viewProvider.contents
    val details = ShaderDetails()
    if (name.textMatches("layout")) {
        val close = next.shaderDelimiter("(", ")") ?: return null
        ShaderAttribute(ShaderQualifier.LAYOUT, name.textOffset, argumentsBetween(next, close)).describe(file, source, details)
        val lines = details.finish()
        if (lines.isEmpty()) return null
        return HoverDefinition(
            source.subSequence(name.textOffset, close.textRange.endOffset).toString(),
            details = lines,
            sourceStart = name.textOffset,
        )
    }

    val bracket = shaderAttributeBracket(name) ?: return null
    val outer = bracket.adjacentCodeToken(forward = false)?.takeIf { it.textMatches("[") } ?: bracket
    val end = outer.shaderDelimiter("[", "]") ?: return null
    val declaration = end.adjacentCodeToken() ?: return null
    val type = declaration.node.elementType
    // An ordinary function called from a subscript is not an attribute.
    if (!declaration.textMatches("[") && !type.isSlangIdentifierToken() &&
        type !== SlangLexer.BUILTIN_TYPE && type !== SlangLexer.KEYWORD
    ) return null

    var title: String? = null
    shaderAttributes(outer, end) {
        if (it.offset == name.textOffset) {
            it.describe(file, source, details)
            if (it.kind == ShaderQualifier.THREADS) title = SlangBundle.message("documentation.shader.thread.group")
        }
    }
    val lines = details.finish()
    if (lines.isEmpty()) return null
    return HoverDefinition(
        source.subSequence(outer.textOffset, end.textRange.endOffset).toString(),
        title,
        details = lines,
        sourceStart = outer.textOffset,
    )
}

private fun shaderAttributeBracket(name: PsiElement): PsiElement? {
    val origin = name.textOffset
    var before = attributePrefix(name) ?: return null
    if (before.textMatches("[")) return before
    repeat(SHADER_SCAN_LIMIT) {
        if (!before.textMatches(",") || origin - before.textOffset > SHADER_SOURCE_LIMIT) return null
        var previous = before.adjacentCodeToken(forward = false) ?: return null
        if (previous.textMatches(")")) {
            previous = previous.shaderDelimiter(")", "(", forward = false)?.adjacentCodeToken(forward = false) ?: return null
        }
        if (!previous.node.elementType.isSlangIdentifierToken()) return null
        before = attributePrefix(previous) ?: return null
        if (before.textMatches("[")) {
            return before.takeIf { it.adjacentCodeToken(forward = false)?.textMatches("[") == true }
        }
    }
    return null
}

private fun attributePrefix(name: PsiElement): PsiElement? {
    val before = name.adjacentCodeToken(forward = false) ?: return null
    if (!before.textMatches(":")) return before
    val first = before.adjacentCodeToken(forward = false)?.takeIf { it.textMatches(":") } ?: return null
    return first.adjacentCodeToken(forward = false)?.adjacentCodeToken(forward = false)
}

private val shaderSemantics = mapOf(
    "SV_DISPATCHTHREADID" to "documentation.shader.semantic.dispatch.thread",
    "SV_GROUPID" to "documentation.shader.semantic.group",
    "SV_GROUPTHREADID" to "documentation.shader.semantic.group.thread",
    "SV_GROUPINDEX" to "documentation.shader.semantic.group.index",
    "SV_POSITION" to "documentation.shader.semantic.position",
    "SV_DEPTH" to "documentation.shader.semantic.depth",
    "SV_DEPTHGREATEREQUAL" to "documentation.shader.semantic.depth.ge",
    "SV_DEPTHLESSEQUAL" to "documentation.shader.semantic.depth.le",
    "SV_CLIPDISTANCE" to "documentation.shader.semantic.clip.distance",
    "SV_CULLDISTANCE" to "documentation.shader.semantic.cull.distance",
    "SV_COVERAGE" to "documentation.shader.semantic.coverage",
    "SV_INNERCOVERAGE" to "documentation.shader.semantic.inner.coverage",
    "SV_STENCILREF" to "documentation.shader.semantic.stencil",
    "SV_BARYCENTRICS" to "documentation.shader.semantic.barycentric",
    "SV_CULLPRIMITIVE" to "documentation.shader.semantic.cull.primitive",
    "SV_DOMAINLOCATION" to "documentation.shader.semantic.domain",
    "SV_DRAWINDEX" to "documentation.shader.semantic.draw",
    "SV_DEVICEINDEX" to "documentation.shader.semantic.device",
    "SV_FRAGINVOCATIONCOUNT" to "documentation.shader.semantic.fragment.invocations",
    "SV_FRAGSIZE" to "documentation.shader.semantic.fragment.size",
    "SV_GSINSTANCEID" to "documentation.shader.semantic.geometry.instance",
    "SV_OUTPUTCONTROLPOINTID" to "documentation.shader.semantic.control.point",
    "SV_POINTSIZE" to "documentation.shader.semantic.point.size",
    "SV_POINTCOORD" to "documentation.shader.semantic.point.coord",
    "SV_RENDERTARGETARRAYINDEX" to "documentation.shader.semantic.target.layer",
    "SV_SHADINGRATE" to "documentation.shader.semantic.shading.rate",
    "SV_STARTVERTEXLOCATION" to "documentation.shader.semantic.base.vertex",
    "SV_STARTINSTANCELOCATION" to "documentation.shader.semantic.base.instance",
    "SV_TESSFACTOR" to "documentation.shader.semantic.tessellation.outer",
    "SV_INSIDETESSFACTOR" to "documentation.shader.semantic.tessellation.inner",
    "SV_VIEWID" to "documentation.shader.semantic.view",
    "SV_VIEWPORTARRAYINDEX" to "documentation.shader.semantic.viewport",
    "SV_VULKANSAMPLEPOSITION" to "documentation.shader.semantic.sample.position",
    "SV_WAVELANECOUNT" to "documentation.shader.semantic.wave.lanes",
    "SV_WAVELANEINDEX" to "documentation.shader.semantic.wave.lane",
    "SV_WAVEINDEX" to "documentation.shader.semantic.wave.index",
    "SV_RAYPAYLOAD" to "documentation.shader.semantic.ray.payload",
    "SV_INTERSECTIONATTRIBUTES" to "documentation.shader.semantic.intersection",
    "SV_VERTEXID" to "documentation.shader.semantic.vertex",
    "SV_INSTANCEID" to "documentation.shader.semantic.instance",
    "SV_VULKANVERTEXID" to "documentation.shader.semantic.vulkan.vertex",
    "SV_VULKANINSTANCEID" to "documentation.shader.semantic.vulkan.instance",
    "SV_ISFRONTFACE" to "documentation.shader.semantic.front.face",
    "SV_PRIMITIVEID" to "documentation.shader.semantic.primitive",
    "SV_SAMPLEINDEX" to "documentation.shader.semantic.sample",
)

private val nonSemanticIntroducers = setOf("let", "var", "struct")
