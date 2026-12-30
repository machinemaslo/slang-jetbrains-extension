package slanglsp.editor.documentation

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import slanglsp.SlangBundle
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.forEachCodeToken
import slanglsp.language.matchingCodeDelimiter
import slanglsp.language.shaderDeclarationModifiers

internal enum class ShaderQualifier(
    val detailKey: String? = null,
    val flag: Boolean = false,
    val stageAttribute: Boolean = false,
) {
    SHADER("documentation.shader.stage", stageAttribute = true),
    THREADS(stageAttribute = true),
    WAVE_SIZE("documentation.shader.wave.size", stageAttribute = true),
    MAX_VERTEX_COUNT("documentation.shader.geometry.vertices", stageAttribute = true),
    GEOMETRY_INSTANCES("documentation.shader.geometry.instances", stageAttribute = true),
    OUTPUT_CONTROL_POINTS("documentation.shader.tessellation.points", stageAttribute = true),
    MAX_TESS_FACTOR("documentation.shader.tessellation.factor", stageAttribute = true),
    OUTPUT_TOPOLOGY("documentation.shader.topology", stageAttribute = true),
    PARTITIONING("documentation.shader.tessellation.partitioning", stageAttribute = true),
    PATCH_CONSTANT_FUNCTION("documentation.shader.tessellation.patch.function", stageAttribute = true),
    DOMAIN("documentation.shader.tessellation.domain", stageAttribute = true),
    EARLY_DEPTH_STENCIL("documentation.shader.early.depth", flag = true, stageAttribute = true),
    POST_DEPTH_COVERAGE("documentation.shader.post.depth.coverage", flag = true, stageAttribute = true),
    DERIVATIVE_QUADS("documentation.shader.derivative.quads", flag = true, stageAttribute = true),
    DERIVATIVE_LINEAR("documentation.shader.derivative.linear", flag = true, stageAttribute = true),
    QUAD_DERIVATIVES("documentation.shader.quad.derivatives", flag = true, stageAttribute = true),
    REQUIRE_FULL_QUADS("documentation.shader.full.quads", flag = true, stageAttribute = true),
    MAXIMALLY_RECONVERGES("documentation.shader.reconverges", flag = true, stageAttribute = true),
    SHADER_64_BIT_INDEXING("documentation.shader.indexing.64.bit", flag = true, stageAttribute = true),
    VULKAN_BINDING,
    DESCRIPTOR_BINDING,
    LOCATION("documentation.shader.location"),
    INDEX("documentation.shader.output.index"),
    INPUT_ATTACHMENT("documentation.shader.input.attachment"),
    IMAGE_FORMAT("documentation.shader.image.format"),
    OFFSET("documentation.shader.member.offset"),
    SHADER_RECORD("documentation.shader.record", flag = true),
    RAY_PAYLOAD("documentation.shader.ray.payload", flag = true),
    PUSH_CONSTANT,
    NO_INTERPOLATION("documentation.shader.interpolation.flat", flag = true),
    NO_PERSPECTIVE("documentation.shader.interpolation.no.perspective", flag = true),
    LINEAR("documentation.shader.interpolation.linear", flag = true),
    SAMPLE("documentation.shader.interpolation.sample", flag = true),
    CENTROID("documentation.shader.interpolation.centroid", flag = true),
    ROW_MAJOR("documentation.shader.matrix.row", flag = true),
    COLUMN_MAJOR("documentation.shader.matrix.column", flag = true),
    CONSTANT_ID,
    SPECIALIZATION,
    LAYOUT;

    companion object {
        fun named(namespace: String?, name: String): ShaderQualifier? =
            when (namespace) {
                null -> shaderAttributesByName[name]
                "vk" -> vulkanAttributesByName[name]
                "gl" -> DESCRIPTOR_BINDING.takeIf { name == "binding" }
                else -> null
            }

        fun hasSpelling(name: String): Boolean =
            shaderAttributesByName.containsKey(name) || vulkanAttributesByName.containsKey(name)
    }
}

private val vulkanAttributesByName = mapOf(
    "binding" to ShaderQualifier.VULKAN_BINDING,
    "location" to ShaderQualifier.LOCATION,
    "index" to ShaderQualifier.INDEX,
    "input_attachment_index" to ShaderQualifier.INPUT_ATTACHMENT,
    "image_format" to ShaderQualifier.IMAGE_FORMAT,
    "offset" to ShaderQualifier.OFFSET,
    "shader_record" to ShaderQualifier.SHADER_RECORD,
    "push_constant" to ShaderQualifier.PUSH_CONSTANT,
    "constant_id" to ShaderQualifier.CONSTANT_ID,
    "specialization_constant" to ShaderQualifier.SPECIALIZATION,
)

private val shaderAttributesByName = buildMap {
    for ((name, qualifier) in vulkanAttributesByName) put("vk_$name", qualifier)
    put("gl_binding", ShaderQualifier.DESCRIPTOR_BINDING)
    put("shader", ShaderQualifier.SHADER)
    put("Shader", ShaderQualifier.SHADER)
    put("numthreads", ShaderQualifier.THREADS)
    put("NumThreads", ShaderQualifier.THREADS)
    put("WaveSize", ShaderQualifier.WAVE_SIZE)
    put("maxvertexcount", ShaderQualifier.MAX_VERTEX_COUNT)
    put("instance", ShaderQualifier.GEOMETRY_INSTANCES)
    put("outputcontrolpoints", ShaderQualifier.OUTPUT_CONTROL_POINTS)
    put("maxtessfactor", ShaderQualifier.MAX_TESS_FACTOR)
    put("outputtopology", ShaderQualifier.OUTPUT_TOPOLOGY)
    put("OutputTopology", ShaderQualifier.OUTPUT_TOPOLOGY)
    put("partitioning", ShaderQualifier.PARTITIONING)
    put("patchconstantfunc", ShaderQualifier.PATCH_CONSTANT_FUNCTION)
    put("domain", ShaderQualifier.DOMAIN)
    put("earlydepthstencil", ShaderQualifier.EARLY_DEPTH_STENCIL)
    put("postdepthcoverage", ShaderQualifier.POST_DEPTH_COVERAGE)
    put("DerivativeGroupQuad", ShaderQualifier.DERIVATIVE_QUADS)
    put("DerivativeGroupLinear", ShaderQualifier.DERIVATIVE_LINEAR)
    put("QuadDerivatives", ShaderQualifier.QUAD_DERIVATIVES)
    put("RequireFullQuads", ShaderQualifier.REQUIRE_FULL_QUADS)
    put("MaximallyReconverges", ShaderQualifier.MAXIMALLY_RECONVERGES)
    put("Shader64BitIndexing", ShaderQualifier.SHADER_64_BIT_INDEXING)
    put("shader_record", ShaderQualifier.SHADER_RECORD)
    put("raypayload", ShaderQualifier.RAY_PAYLOAD)
    put("format", ShaderQualifier.IMAGE_FORMAT)
    put("push_constant", ShaderQualifier.PUSH_CONSTANT)
    put("SpecializationConstant", ShaderQualifier.SPECIALIZATION)
}

internal val shaderInterfaceModifiers = mapOf(
    "nointerpolation" to ShaderQualifier.NO_INTERPOLATION,
    "noperspective" to ShaderQualifier.NO_PERSPECTIVE,
    "linear" to ShaderQualifier.LINEAR,
    "sample" to ShaderQualifier.SAMPLE,
    "centroid" to ShaderQualifier.CENTROID,
    "row_major" to ShaderQualifier.ROW_MAJOR,
    "column_major" to ShaderQualifier.COLUMN_MAJOR,
)

internal class ShaderAttribute(
    val kind: ShaderQualifier,
    val offset: Int,
    private val arguments: TextRange?,
) {
    fun describe(file: PsiFile, source: CharSequence, details: ShaderDetails) {
        when (kind) {
            ShaderQualifier.SPECIALIZATION -> {
                details.specialization = true
                return
            }
            ShaderQualifier.PUSH_CONSTANT -> {
                if (arguments == null || arguments.isEmpty) details.pushConstant = true
                return
            }
            else -> Unit
        }
        val key = kind.detailKey
        if (key != null && kind.flag) {
            if (arguments == null || arguments.isEmpty) details.lines.add(ShaderProperty(SlangBundle.message(key)))
            return
        }
        val ranges = arguments?.let { shaderArgumentRanges(source, it.startOffset, it.endOffset) }.orEmpty()
        if (kind == ShaderQualifier.LAYOUT) {
            layoutDetails(file, source, ranges, details)
            return
        }

        if (ranges.isEmpty()) return
        if (key != null) {
            ranges.singleOrNull()?.let {
                details.lines.add(ShaderProperty(SlangBundle.message(key), it.subSequence(source).toString(), kind == ShaderQualifier.OFFSET))
            }
            return
        }

        val args = ranges.map { it.subSequence(source).toString() }
        when (kind) {
            ShaderQualifier.THREADS -> if (args.size in 1..3) {
                details.threads(args[0], args.getOrElse(1) { "1" }, args.getOrElse(2) { "1" })
            }
            ShaderQualifier.VULKAN_BINDING, ShaderQualifier.DESCRIPTOR_BINDING -> {
                if (args.size in 1..2) {
                    details.descriptorBinding(args[0], args.getOrElse(1) { "0" }, kind == ShaderQualifier.VULKAN_BINDING)
                }
            }
            ShaderQualifier.CONSTANT_ID -> args.singleOrNull()?.let(details::constantId)
            else -> Unit
        }
    }
}

internal class ShaderDetails {
    val lines: MutableList<ShaderProperty> = ArrayList(2)
    var hasBinding = false
    var register = false
    var specialization = false
    var pushConstant = false
    private var hasConstantId = false

    fun descriptorBinding(binding: String, set: String, vulkan: Boolean) {
        if (vulkan) lines.add(ShaderProperty(SlangBundle.message("documentation.shader.binding.vulkan")))
        descriptorSet(set, sameLine = vulkan)
        lines.add(ShaderProperty(SlangBundle.message("documentation.shader.binding.descriptor"), binding, sameLine = true))
    }

    fun descriptorSet(set: String, sameLine: Boolean = false) {
        lines.add(ShaderProperty(SlangBundle.message("documentation.shader.descriptor.set"), set, sameLine = sameLine))
        hasBinding = true
    }

    fun constantId(id: String) {
        lines.add(ShaderProperty(SlangBundle.message("documentation.shader.constant.id"), id))
        hasConstantId = true
    }

    fun threads(x: String, y: String, z: String) {
        lines.add(ShaderProperty(SlangBundle.message("documentation.shader.threads"), "$x × $y × $z"))
        val dimensions = listOf(x, y, z).map { it.toLongOrNull()?.takeIf { n -> n in 1..65536 } ?: return }
        lines.add(ShaderProperty(SlangBundle.message("vision.threadCount"), dimensions.reduce(Long::times).toString()))
    }

    fun finish(attribute: Boolean = false): List<ShaderProperty> {
        if (pushConstant && attribute) {
            lines.add(ShaderProperty(SlangBundle.message("documentation.shader.push.constant.description"), description = true))
        }
        if (specialization && !hasConstantId) {
            lines.add(ShaderProperty(SlangBundle.message("documentation.shader.constant.automatic")))
        }
        return lines
    }
}

internal class ShaderPrefix(type: PsiElement, private val function: Boolean) {
    var start = type
    var signatureStart = type.textOffset
    private var attributes: MutableList<ShaderAttribute>? = null
    val hasAttributes get() = attributes != null
    val hasStage get() = attributes?.any { it.kind == ShaderQualifier.SHADER } == true

    fun add(attribute: ShaderAttribute) {
        if (attribute.kind.stageAttribute != function) return
        val list = attributes ?: ArrayList<ShaderAttribute>(2).also { attributes = it }
        list.add(attribute)
    }

    fun describe(file: PsiFile): ShaderDetails {
        val details = ShaderDetails()
        val list = attributes ?: return details
        if (list.size > 1) list.sortBy(ShaderAttribute::offset)
        val source = file.viewProvider.contents
        for (attribute in list) attribute.describe(file, source, details)
        return details
    }
}

/** Walk the attached prefix once, retaining only contiguous modifiers in the displayed signature. */
internal fun shaderDeclarationPrefix(type: PsiElement, function: Boolean): ShaderPrefix? {
    val prefix = ShaderPrefix(type, function)
    var start = type
    repeat(SHADER_SCAN_LIMIT) {
        val end = start.adjacentCodeToken(forward = false) ?: return prefix
        start = when (end.text) {
            "]" -> {
                val open = end.shaderDelimiter("]", "[", forward = false) ?: return null
                shaderAttributes(open, end, prefix::add)
                open
            }
            ")" -> {
                val open = end.shaderDelimiter(")", "(", forward = false) ?: return prefix
                val layout = open.adjacentCodeToken(forward = false)?.takeIf { it.textMatches("layout") } ?: return prefix
                prefix.add(ShaderAttribute(ShaderQualifier.LAYOUT, layout.textOffset, argumentsBetween(open, end)))
                layout
            }
            in shaderDeclarationModifiers -> {
                if (prefix.signatureStart == start.textOffset) prefix.signatureStart = end.textOffset
                shaderInterfaceModifiers[end.text]?.let { prefix.add(ShaderAttribute(it, end.textOffset, null)) }
                end
            }
            else -> return prefix
        }
        prefix.start = start
        if (type.textOffset - start.textOffset > SHADER_SOURCE_LIMIT) return null
    }
    return null
}

internal inline fun shaderAttributes(open: PsiElement, close: PsiElement, attribute: (ShaderAttribute) -> Unit) {
    var token = open.adjacentCodeToken()
    if (token?.textMatches("[") == true) {
        token = token.adjacentCodeToken()
    }
    repeat(SHADER_SCAN_LIMIT) {
        val first = token?.takeIf { it.textOffset < close.textOffset } ?: return
        var name = first
        var next = first.adjacentCodeToken() ?: return
        val namespace = if (next.textMatches(":")) {
            val colon = next.adjacentCodeToken()?.takeIf { it.textMatches(":") } ?: return
            name = colon.adjacentCodeToken() ?: return
            next = name.adjacentCodeToken() ?: return
            first.text
        } else {
            null
        }
        var args: TextRange? = null
        if (next.textMatches("(")) {
            val end = next.shaderDelimiter("(", ")")?.takeIf { it.textOffset < close.textOffset } ?: return
            args = argumentsBetween(next, end)
            next = end.adjacentCodeToken() ?: return
        }
        if (!next.textMatches(",") && !next.textMatches("]")) {
            return
        }
        ShaderQualifier.named(namespace, name.text)?.let { attribute(ShaderAttribute(it, name.textOffset, args)) }
        if (!next.textMatches(",")) {
            return
        }
        token = next.adjacentCodeToken()
    }
}

internal fun PsiElement.shaderDelimiter(start: String, end: String, forward: Boolean = true): PsiElement? {
    val origin = textOffset
    return matchingCodeDelimiter(start, end, forward, limit = SHADER_SCAN_LIMIT) {
        it.node.elementType === SlangLexer.DIRECTIVE || it.textMatches(";") ||
            kotlin.math.abs(it.textOffset - origin) > SHADER_SOURCE_LIMIT
    }
}

internal fun argumentsBetween(open: PsiElement, close: PsiElement): TextRange =
    TextRange(open.textRange.endOffset, close.textOffset)

/** Split top-level commas while retaining the original spelling of expressions and ignoring outer trivia. */
internal fun shaderArgumentRanges(source: CharSequence, start: Int, end: Int): List<TextRange> {
    if (end - start > SHADER_SOURCE_LIMIT) return emptyList()
    var depth = 0
    var first = -1
    var last = -1
    val ranges = ArrayList<TextRange>(3)
    forEachCodeToken(source, start, end) { _, tokenStart, tokenEnd ->
        if (tokenEnd == tokenStart + 1) {
            when (source[tokenStart]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) {
                    if (first < 0 || ranges.size == SHADER_ARGUMENT_LIMIT) return emptyList()
                    ranges.add(TextRange(first, last))
                    first = -1
                    return@forEachCodeToken
                }
            }
        }
        if (first < 0) first = tokenStart
        last = tokenEnd
    }
    if (depth != 0 || first < 0 || ranges.size == SHADER_ARGUMENT_LIMIT) return emptyList()
    ranges.add(TextRange(first, last))
    return ranges
}

private fun layoutDetails(file: PsiFile, source: CharSequence, ranges: List<TextRange>, details: ShaderDetails) {
    var binding: String? = null
    var set: String? = null
    for (range in ranges) {
        val key = file.findElementAt(range.startOffset) ?: continue
        val name = key.text
        if (key.textRange.endOffset == range.endOffset) {
            val label = layoutFlags[name]
            if (name == "push_constant") {
                details.pushConstant = true
            } else if (label != null) {
                details.lines.add(ShaderProperty(SlangBundle.message(label)))
            } else if (name in imageFormats) {
                details.lines.add(ShaderProperty(SlangBundle.message("documentation.shader.image.format"), name))
            } else if (name in memoryLayouts) {
                details.lines.add(ShaderProperty(SlangBundle.message("documentation.shader.memory.layout"), name))
            }
            continue
        }
        val equals = key.adjacentCodeToken()?.takeIf { it.textMatches("=") } ?: continue
        val value = equals.adjacentCodeToken()?.takeIf { it.textOffset < range.endOffset } ?: continue
        val spelling = source.subSequence(value.textOffset, range.endOffset).toString()
        when (name) {
            "binding" -> binding = spelling
            "set" -> set = spelling
            "constant_id" -> details.constantId(spelling)
            else -> layoutValues[name]?.let { details.lines.add(ShaderProperty(SlangBundle.message(it), spelling, name == "offset")) }
        }
    }
    if (binding != null) {
        details.descriptorBinding(binding, set ?: "0", vulkan = false)
    } else if (set != null) {
        details.descriptorSet(set)
    }
}

private val layoutFlags = mapOf(
    "shaderRecordNV" to "documentation.shader.record",
    "shaderRecordEXT" to "documentation.shader.record",
)

private val layoutValues = mapOf(
    "location" to "documentation.shader.location",
    "index" to "documentation.shader.output.index",
    "input_attachment_index" to "documentation.shader.input.attachment",
    "offset" to "documentation.shader.member.offset",
)

private val memoryLayouts = setOf("std140", "std430", "scalar")

// Bare layout formats recognized by Slang's slang-image-format-defs.h.
private val imageFormats = setOf(
    "unknown", "rgba32f", "rgba16f", "rg32f", "rg16f", "r11f_g11f_b10f", "r32f", "r16f", "rgba16", "rgb10_a2",
    "rgba8", "rg16", "rg8", "r16", "r8", "rgba16_snorm", "rgba8_snorm", "rg16_snorm", "rg8_snorm", "r16_snorm",
    "r8_snorm", "rgba32i", "rgba16i", "rgba8i", "rg32i", "rg16i", "rg8i", "r32i", "r16i", "r8i", "rgba32ui",
    "rgba16ui", "rgb10_a2ui", "rgba8ui", "rg32ui", "rg16ui", "rg8ui", "r32ui", "r16ui", "r8ui", "r64ui", "r64i",
    "bgra8",
)

internal const val SHADER_SCAN_LIMIT = 256
internal const val SHADER_SOURCE_LIMIT = 16 * 1024
private const val SHADER_ARGUMENT_LIMIT = 32
