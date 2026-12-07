package slanglsp.editor.documentation

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.adjacentCodeToken
import slanglsp.language.filePresentation
import slanglsp.language.forEachCodeToken
import slanglsp.language.matchingCodeDelimiter

/** Present shader declarations as written, without an LSP request. */
internal fun shaderInterfaceDeclaration(name: PsiElement): ShaderInterfaceDeclaration? {
    if (!isSlangIdentifier(name)) {
        return null
    }

    return CachedValuesManager.getCachedValue(name, shaderDeclarationKey) {
        val declaration = shaderEntryPointDeclaration(name)?.let { ShaderInterfaceDeclaration(it, isBinding = false) }
            ?: resourceBindingDeclaration(name)?.let { ShaderInterfaceDeclaration(it, isBinding = true) }
        CachedValueProvider.Result.create(declaration, name.containingFile)
    }
}

internal class ShaderInterfaceDeclaration(val definition: HoverDefinition, val isBinding: Boolean) {
    private var rendered: String? = null
    private var colorRevision: DocumentationColors.Revision? = null

    @Synchronized
    fun html(project: Project): String {
        val revision = service<DocumentationColors>().revision()
        if (revision == colorRevision) {
            rendered?.let { return it }
        }
        val html = definition.render(project).toString()
        colorRevision = revision
        rendered = html
        return html
    }
}

private fun shaderEntryPointDeclaration(name: PsiElement): HoverDefinition? {
    if (name.adjacentCodeToken()?.text !in functionSuffixes) {
        return null
    }

    val file = name.containingFile
    if (filePresentation(file).entryPoints.none { it.offset == name.textOffset }) {
        return null
    }

    val signature = SourceFunctionSignature.at(file, name.textOffset) ?: name.text
    return HoverDefinition(signature, SlangBundle.message("documentation.shader.entry.point"))
}

private fun resourceBindingDeclaration(name: PsiElement): HoverDefinition? {
    val file = name.containingFile
    val source = file.viewProvider.contents
    val prefix = name.adjacentCodeToken(forward = false) ?: return null
    var end = variableDeclaratorEnd(name) ?: return null
    var register = registerArgumentsAfter(end)
    val hasRegister = register != null
    val directX = mutableListOf<String>()
    while (register != null) {
        val close = register.matchingCodeDelimiter("(", ")", limit = 512)
        end = close ?: register
        if (close == null) {
            break
        }
        val args = bindingArguments(source, register.textRange.endOffset, close.textOffset)
        describeRegister(args)?.let(directX::add)
        register = registerArgumentsAfter(close)
    }

    val header = if (hasRegister || prefix.text in bufferKeywords && end.adjacentCodeToken()?.textMatches("{") == true) {
        val start = declarationStart(prefix) ?: return null
        TextRange(start.textOffset, end.textRange.endOffset)
    } else {
        variableDeclarationRange(name) ?: return null
    }

    val vulkan = vulkanBindingArguments(file.findElementAt(header.startOffset), name.textOffset)
    if (!hasRegister && vulkan == null) {
        return null
    }

    val details = buildList {
        val close = vulkan?.matchingCodeDelimiter("(", ")", limit = 512)
        if (vulkan != null && close != null) {
            val args = bindingArguments(source, vulkan.textRange.endOffset, close.textOffset)
            if (args.size in 1..2 && args.none(String::isBlank)) {
                add(SlangBundle.message("documentation.shader.binding.vulkan", args.getOrElse(1) { "0" }, args[0]))
            }
        }
        addAll(directX)
    }
    return HoverDefinition(
        header.subSequence(source).toString(),
        SlangBundle.message("documentation.shader.resource.binding"),
        details = details,
    )
}

private fun registerArgumentsAfter(declarator: PsiElement): PsiElement? {
    val colon = declarator.adjacentCodeToken()?.takeIf { it.textMatches(":") } ?: return null
    val register = colon.adjacentCodeToken()?.takeIf { it.textMatches("register") } ?: return null
    return register.adjacentCodeToken()?.takeIf { it.textMatches("(") }
}

private fun vulkanBindingArguments(start: PsiElement?, nameOffset: Int): PsiElement? {
    var token = start
    while (token != null && token.textOffset < nameOffset) {
        if (token.textMatches("[")) {
            val namespace = token.adjacentCodeToken()?.let { if (it.textMatches("[")) it.adjacentCodeToken() else it }
            val prefixTokens = generateSequence(namespace) { it.adjacentCodeToken() }
                .take(vulkanBindingPrefix.size)
                .toList()
            if (prefixTokens.map { it.text } == vulkanBindingPrefix) {
                return prefixTokens.last()
            }
            token = token.matchingCodeDelimiter("[", "]", limit = 512) ?: return null
        }
        token = token.adjacentCodeToken()
    }
    return null
}

private fun bindingArguments(source: CharSequence, start: Int, end: Int): List<String> {
    var depth = 0
    var first = start
    var last = start
    return buildList {
        forEachCodeToken(source, start, end) { _, tokenStart, tokenEnd ->
            when (source.subSequence(tokenStart, tokenEnd).toString()) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "," -> if (depth == 0) {
                    add(source.subSequence(first, last).toString())
                    first = tokenEnd
                    last = tokenEnd
                    return@forEachCodeToken
                }
            }
            if (first == last) {
                first = tokenStart
            }
            last = tokenEnd
        }
        add(source.subSequence(first, last).toString())
    }
}

private fun describeRegister(args: List<String>): String? {
    val space = args.singleOrNull { registerSpace.matches(it) }?.removePrefix("space")
    val slot = args.singleOrNull { registerSlot.matches(it) }
    return when {
        slot != null && (args.size == 1 || args.size == 2 && space != null) ->
            SlangBundle.message("documentation.shader.binding.directx", slot, space ?: "0")
        args.size == 1 && space != null ->
            SlangBundle.message("documentation.shader.binding.directx.space", space)
        else -> null
    }
}

private val shaderDeclarationKey = Key.create<CachedValue<ShaderInterfaceDeclaration?>>("slang.shaderInterfaceDeclaration")
private val vulkanBindingPrefix = listOf("vk", ":", ":", "binding", "(")
private val bufferKeywords = setOf("cbuffer", "tbuffer")
private val functionSuffixes = setOf("(", "<")
private val registerSpace = Regex("space[0-9]+")
private val registerSlot = Regex("[A-Za-z][0-9]+")
