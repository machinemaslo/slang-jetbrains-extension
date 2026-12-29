package slanglsp.editor.documentation

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.editor.Document
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.highlighting.CodeSpan
import slanglsp.highlighting.sourceColors
import slanglsp.highlighting.sourceScheme
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.language.filePresentation
import slanglsp.language.isSlangIdentifierToken
import slanglsp.language.shaderDeclarationModifiers

/** Present shader declarations as written, without an LSP request. */
internal fun shaderInterfaceDeclaration(name: PsiElement): ShaderInterfaceDeclaration? {
    if (!isSlangIdentifier(name) && !isShaderInterfaceKeyword(name)) {
        return null
    }

    return CachedValuesManager.getCachedValue(name, shaderDeclarationKey) {
        CachedValueProvider.Result.create(shaderDocumentation(name), name.containingFile)
    }
}

private fun isShaderInterfaceKeyword(name: PsiElement): Boolean =
    name.node?.elementType === SlangLexer.KEYWORD && name.containingFile.language === SlangLanguage.INSTANCE &&
        (name.textMatches("layout") || name.text in shaderInterfaceModifiers)

internal class ShaderInterfaceDeclaration(
    private val file: PsiFile,
    val definition: HoverDefinition,
    val enrichesUsage: Boolean = false,
) {
    private var rendered: String? = null
    private var colorRevision: DocumentationColors.Revision? = null
    private var spans: List<CodeSpan>? = null

    @Synchronized
    fun html(project: Project, origin: Document? = null): String {
        val colors = sourceColors(project, file.viewProvider.document, definition.sourceStart, definition.signature)
        val scheme = origin?.let { sourceScheme(project, it) } ?: colors.scheme
        val revision = service<DocumentationColors>().revision().copy(scheme = scheme)
        if (revision == colorRevision && spans == colors.spans) {
            rendered?.let { return it }
        }
        val html = definition.render(scheme, colors.spans).toString()
        colorRevision = revision
        spans = colors.spans
        rendered = html
        return html
    }
}

private fun shaderDocumentation(name: PsiElement): ShaderInterfaceDeclaration? {
    val file = name.containingFile
    val next = name.adjacentCodeToken() ?: return null
    val following = next.text
    if (name.node.elementType === SlangLexer.KEYWORD) {
        if (following == "(" && name.textMatches("layout")) {
            return shaderAttributeDocumentation(name, next)?.let { ShaderInterfaceDeclaration(file, it) }
        }
        val key = shaderInterfaceModifiers[name.text]?.detailKey
        val nextType = next.node.elementType
        if (key != null && (nextType.isSlangIdentifierToken() || nextType === SlangLexer.BUILTIN_TYPE ||
                following in shaderDeclarationModifiers)
        ) {
            val definition = HoverDefinition(
                name.text,
                details = listOf(ShaderProperty(SlangBundle.message(key))),
                sourceStart = name.textOffset,
            )
            return ShaderInterfaceDeclaration(file, definition)
        }
    }

    if (following !in functionSuffixes && following !in variableSuffixes && following != "]") return null
    val before = name.adjacentCodeToken(forward = false) ?: return null
    if (following in attributeContinuations && before.text in attributeContexts &&
        ShaderQualifier.hasSpelling(name.text)
    ) {
        shaderAttributeDocumentation(name, next)?.let { return ShaderInterfaceDeclaration(file, it) }
    }
    if (before.textMatches(":")) {
        if (following in semanticTerminators && hasSemanticOwner(before)) {
            val spelling = name.text
            val definition = HoverDefinition(
                spelling,
                details = listOf(semanticDetail(spelling, standalone = true)),
                sourceStart = name.textOffset,
            )
            return ShaderInterfaceDeclaration(file, definition)
        }
        if (following == "(" && name.text in interfaceSuffixes) {
            shaderSuffixDocumentation(name, next, before)?.let { return ShaderInterfaceDeclaration(file, it) }
        }
    }
    if (following !in functionSuffixes && following !in variableSuffixes) return null
    return if (following in functionSuffixes) {
        val type = declarationTypeStart(before) ?: return null
        shaderFunctionDeclaration(name, type)?.let { ShaderInterfaceDeclaration(file, it, enrichesUsage = true) }
    } else {
        val named = following == ":" && canPrecedeNamedDeclarator(before) && followingNamedType(next)
        val anchor = when {
            !named -> declarationTypeStart(before) ?: return null
            before.textMatches("let") || before.textMatches("var") -> before
            else -> name
        }
        shaderVariableDeclaration(name, anchor, next, named)?.let { ShaderInterfaceDeclaration(file, it, enrichesUsage = true) }
    }
}

private fun shaderFunctionDeclaration(name: PsiElement, type: PsiElement): HoverDefinition? {
    var hasShader = false
    var attributes: MutableList<ShaderAttribute>? = null
    shaderDeclarationPrefix(type) {
        if (it.kind == ShaderQualifier.SHADER) {
            hasShader = true
        }
        if (it.kind.stageAttribute) {
            val matches = attributes ?: ArrayList<ShaderAttribute>(2).also { matches -> attributes = matches }
            matches.add(it)
        }
    } ?: return null
    if (!hasShader && attributes == null) return null
    val file = name.containingFile
    if (hasShader && filePresentation(file).entryPoints.none { it.offset == name.textOffset }) return null
    val source = file.viewProvider.contents
    val details = describeAttributes(attributes, file, source)
    if (!hasShader && details.lines.isEmpty()) return null
    val range = SourceFunctionSignature.rangeAt(name) ?: return null
    val returnSemantic = file.findElementAt(range.endOffset - 1)?.takeIf {
        it.node.elementType.isSlangIdentifierToken() && hasSemanticOwner(it.adjacentCodeToken(forward = false))
    }
    if (returnSemantic != null) {
        details.lines.add(semanticDetail(returnSemantic.text))
    }
    val start = signatureStart(type)
    return HoverDefinition(
        source.subSequence(start, range.endOffset).toString(),
        name = name.textRange.shiftLeft(start), details = details.finish(), sourceStart = start,
    )
}

private fun signatureStart(type: PsiElement): Int {
    var first = type
    while (true) {
        val previous = first.adjacentCodeToken(forward = false) ?: break
        if (previous.text !in shaderDeclarationModifiers && previous.text !in blockIntroducers) break
        first = previous
    }
    return first.textOffset
}

private fun shaderVariableDeclaration(
    name: PsiElement,
    anchor: PsiElement,
    following: PsiElement,
    named: Boolean = false,
): HoverDefinition? {
    var attributes: MutableList<ShaderAttribute>? = null
    shaderDeclarationPrefix(anchor) {
        if (!it.kind.stageAttribute) {
            val matches = attributes ?: ArrayList<ShaderAttribute>(2).also { matches -> attributes = matches }
            matches.add(it)
        }
    } ?: return null
    val declaratorEnd = when {
        named -> shaderTypeAnnotationEnd(following) ?: return null
        following.textMatches("[") -> shaderArrayEnd(name.textOffset, following) ?: return null
        else -> name
    }
    val suffix = if (declaratorEnd === name) following else declaratorEnd.adjacentCodeToken() ?: return null
    if (attributes == null && !suffix.textMatches(":")) return null

    val file = name.containingFile
    val source = file.viewProvider.contents
    val details = describeAttributes(attributes, file, source)
    val end = shaderVariableSuffix(declaratorEnd, suffix, anchor.text in blockIntroducers, source, details) ?: return null
    val lines = details.finish()
    if (lines.isEmpty() && !details.hasBinding) return null
    val start = signatureStart(anchor)
    val signatureEnd = if (details.register && suffix.textMatches(":")) declaratorEnd else end
    val signature = source.subSequence(start, signatureEnd.textRange.endOffset).toString()
    return HoverDefinition(
        VariableInitializer.after(end)?.appendTo(signature, source) ?: signature,
        name = TextRange.from(name.textOffset - start, name.textLength),
        details = lines,
        sourceStart = start,
    )
}

private fun describeAttributes(attributes: MutableList<ShaderAttribute>?, file: PsiFile, source: CharSequence): ShaderDetails {
    val details = ShaderDetails()
    attributes?.takeIf { it.size > 1 }?.sortBy(ShaderAttribute::offset)
    for (attribute in attributes.orEmpty()) attribute.describe(file, source, details)
    return details
}

private fun shaderVariableSuffix(
    declaration: PsiElement,
    suffix: PsiElement,
    block: Boolean,
    source: CharSequence,
    details: ShaderDetails,
): PsiElement? {
    val origin = declaration.textOffset
    var end = declaration
    var next = suffix
    var hasSemantic = false
    repeat(SHADER_SCAN_LIMIT) {
        if (next.textOffset - origin > SHADER_SOURCE_LIMIT) return null
        if (!next.textMatches(":")) {
            return end.takeIf { next.text in variableTerminators || block && next.textMatches("{") }
        }

        val keyword = next.adjacentCodeToken() ?: return null
        val kind = keyword.text
        if (kind in interfaceSuffixes) {
            val open = keyword.adjacentCodeToken()?.takeIf { it.textMatches("(") } ?: return null
            val close = open.shaderDelimiter("(", ")")
            if (close == null) {
                if (kind != "register") return null
                details.hasBinding = true
                return open
            }
            end = close
            if (kind == "register") details.hasBinding = true
            suffixDetail(kind, source, open, close)?.let {
                if (kind == "register") details.register = true
                details.lines.addAll(it)
            }
        } else {
            if (block || hasSemantic || !keyword.node.elementType.isSlangIdentifierToken()) return null
            hasSemantic = true
            end = keyword
            details.lines.add(semanticDetail(kind))
        }
        next = end.adjacentCodeToken() ?: return null
    }
    return null
}

private fun shaderSuffixDocumentation(name: PsiElement, open: PsiElement, separator: PsiElement): HoverDefinition? {
    val colon = firstSuffixSeparator(separator) ?: return null
    val previous = colon.adjacentCodeToken(forward = false) ?: return null
    if (!hasSemanticOwner(colon) && previous.adjacentCodeToken(forward = false)?.text !in blockIntroducers) return null
    val close = open.shaderDelimiter("(", ")") ?: return null
    val following = close.adjacentCodeToken()?.text ?: return null
    if (following !in suffixTerminators) return null

    val source = name.containingFile.viewProvider.contents
    val detail = suffixDetail(name.text, source, open, close) ?: return null
    return HoverDefinition(
        source.subSequence(name.textOffset, close.textRange.endOffset).toString(),
        details = detail,
        sourceStart = name.textOffset,
    )
}

private fun firstSuffixSeparator(separator: PsiElement): PsiElement? {
    var colon = separator
    repeat(SHADER_SCAN_LIMIT) {
        val previous = colon.adjacentCodeToken(forward = false) ?: return null
        if (!previous.textMatches(")")) return colon
        val start = previous.shaderDelimiter(")", "(", forward = false) ?: return null
        val qualifier = start.adjacentCodeToken(forward = false)?.takeIf { it.text in interfaceSuffixes } ?: return null
        colon = qualifier.adjacentCodeToken(forward = false)?.takeIf { it.textMatches(":") } ?: return null
        if (separator.textOffset - colon.textOffset > SHADER_SOURCE_LIMIT) return null
    }
    return null
}

private fun suffixDetail(kind: String, source: CharSequence, open: PsiElement, close: PsiElement): List<ShaderProperty>? {
    val args = shaderArgumentRanges(source, open.textRange.endOffset, close.textOffset).map { it.subSequence(source).toString() }
    return when (kind) {
        "register" -> describeRegister(args)
        "packoffset" -> args.singleOrNull()?.let { listOf(ShaderProperty(SlangBundle.message("documentation.shader.packoffset"), it)) }
        "read", "write" -> args.takeIf { it.isNotEmpty() }?.let {
            val key = if (kind == "read") "documentation.shader.payload.read" else "documentation.shader.payload.write"
            listOf(ShaderProperty(SlangBundle.message(key), it.joinToString()))
        }
        else -> null
    }
}

private fun shaderArrayEnd(origin: Int, first: PsiElement): PsiElement? {
    var opening = first
    repeat(SHADER_SCAN_LIMIT) {
        if (opening.textOffset - origin > SHADER_SOURCE_LIMIT) return null
        val end = opening.shaderDelimiter("[", "]") ?: return null
        val next = end.adjacentCodeToken() ?: return null
        if (!next.textMatches("[")) return end
        opening = next
    }
    return null
}

/** Read the type after a named declarator, leaving its semantic or register suffix to the caller. */
private fun shaderTypeAnnotationEnd(colon: PsiElement): PsiElement? {
    val ceiling = colon.textOffset + SHADER_SOURCE_LIMIT
    var token = colon.adjacentCodeToken() ?: return null
    var end: PsiElement? = null
    repeat(SHADER_SCAN_LIMIT) {
        if (token.textOffset > ceiling || token.node.elementType === SlangLexer.DIRECTIVE) return null
        end = when (token.text) {
            "<" -> token.shaderDelimiter("<", ">") ?: return null
            "[" -> token.shaderDelimiter("[", "]") ?: return null
            ":" -> token.adjacentCodeToken()?.takeIf { it.textMatches(":") } ?: return end
            in variableTerminators -> return end
            "{", "}" -> return null
            else -> token
        }
        token = end.adjacentCodeToken() ?: return null
    }
    return null
}

internal fun canPrecedeNamedDeclarator(before: PsiElement): Boolean =
    before.text in namedDeclaratorBoundaries || before.text in shaderDeclarationModifiers

private fun followingNamedType(colon: PsiElement): Boolean =
    colon.adjacentCodeToken()?.let {
        it.node.elementType === SlangLexer.BUILTIN_TYPE || it.node.elementType.isSlangIdentifierToken()
    } == true

/** Skip only a type's own balanced suffixes and qualifications, so a parameter never reads its neighbor's attributes. */
internal fun declarationTypeStart(before: PsiElement): PsiElement? {
    var token = before
    val floor = before.textOffset - SHADER_SOURCE_LIMIT
    repeat(SHADER_SCAN_LIMIT) {
        if (token.textOffset < floor) return null
        val unopened = when (token.text) {
            ">" -> token.shaderDelimiter(">", "<", forward = false) ?: return null
            "]" -> token.shaderDelimiter("]", "[", forward = false) ?: return null
            "*", "&" -> token
            else -> null
        }
        if (unopened != null) {
            token = unopened.adjacentCodeToken(forward = false) ?: return null
            return@repeat
        }
        if (!token.node.elementType.isSlangIdentifierToken() && token.node.elementType !== SlangLexer.BUILTIN_TYPE &&
            token.text !in declarationIntroducers
        ) return null

        val separator = token.adjacentCodeToken(forward = false) ?: return token
        token = when {
            separator.textMatches(".") -> separator.adjacentCodeToken(forward = false) ?: return null
            separator.textMatches(":") -> {
                val first = separator.adjacentCodeToken(forward = false)?.takeIf { it.textMatches(":") } ?: return token
                first.adjacentCodeToken(forward = false) ?: return null
            }
            else -> return token
        }
    }
    return null
}

private fun describeRegister(args: List<String>): List<ShaderProperty>? {
    val space = args.singleOrNull { registerSpace.matches(it) }?.removePrefix("space")
    val slot = args.singleOrNull { registerSlot.matches(it) }
    if (args.isEmpty() || args.size != listOfNotNull(slot, space).size) return null
    return buildList {
        add(ShaderProperty(SlangBundle.message("documentation.shader.binding.directx")))
        if (slot != null) add(ShaderProperty(SlangBundle.message("vision.register"), slot, sameLine = true))
        add(ShaderProperty(SlangBundle.message("documentation.shader.binding.directx.space"), space ?: "0", sameLine = true))
    }
}

private val shaderDeclarationKey = Key.create<CachedValue<ShaderInterfaceDeclaration?>>("slang.shaderInterfaceDeclaration")
private val blockIntroducers = setOf("cbuffer", "tbuffer", "struct")
private val functionSuffixes = setOf("(", "<")
private val variableTerminators = setOf(";", "=", ",", ")")
private val semanticTerminators = variableTerminators + "{"
private val suffixTerminators = semanticTerminators + ":"
private val interfaceSuffixes = setOf("register", "packoffset", "read", "write")
private val variableSuffixes = variableTerminators + setOf("[", ":", "{")
private val namedDeclaratorBoundaries = setOf("(", ",", "]", ")", "let", "var")
private val declarationIntroducers = setOf("let", "var", "func", "void", "struct")
private val attributeContinuations = setOf("(", "]", ",")
private val attributeContexts = setOf("[", ",", ":")
private val registerSpace = Regex("space[0-9]+")
private val registerSlot = Regex("[A-Za-z][0-9]+")
