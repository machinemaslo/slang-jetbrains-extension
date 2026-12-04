package slanglsp.editor.documentation

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangLanguage
import slanglsp.language.SlangLexer

internal object SourceDocumentation {
    private val command = Regex("""^\s*[\\@]([a-z]+)(?:\s*(\[[^]\r\n]+]))?(?:\s+(.*))?$""")
    private val parameter = Regex("""^([\p{L}_][\p{L}\p{N}_]*)(?:\s+(.*))?$""")
    private val star = Regex("""^\s*\*(?: |$)""")
    internal val fence = Regex("""^\s*(`{3,}|~{3,})""")
    private val overviewCommands = setOf("brief", "details")
    private val sections = mapOf(
        "param" to Section.PARAMETERS,
        "tparam" to Section.TYPE_PARAMETERS,
        "return" to Section.RETURNS,
        "returns" to Section.RETURNS,
        "result" to Section.RETURNS,
        "retval" to Section.RETURN_VALUES,
        "remarks" to Section.REMARKS,
        "remark" to Section.REMARKS,
        "note" to Section.REMARKS,
        "see" to Section.SEE_ALSO,
        "sa" to Section.SEE_ALSO,
        "warning" to Section.WARNING,
        "deprecated" to Section.DEPRECATED,
    )
    val commands = overviewCommands + sections.keys

    data class Comment(val range: TextRange, val owner: TextRange?, val body: String)

    fun isSlang(file: PsiFile): Boolean = file.language === SlangLanguage.INSTANCE

    fun isExplicitComment(text: CharSequence): Boolean = text.startsWith("/**") || text.startsWith("/*!")

    fun atComment(element: PsiElement): Comment? {
        if (element.node.elementType !== SlangLexer.BLOCK_COMMENT) {
            return null
        }
        val text = element.text
        if (!text.endsWith("*/")) {
            return null
        }
        val body = text.removeSuffix("*/").removePrefix("/*").removePrefix("*").removePrefix("!")
            .lineSequence().map { it.replaceFirst(star, "").trimEnd() }.joinToString("\n").trim()
        if (body.isEmpty() || (!isExplicitComment(text) && !hasTags(body))) {
            return null
        }
        return Comment(element.textRange, declarationAfter(element)?.textRange, body)
    }

    /** Only borrow a comment if the local declaration starts immediately after it. */
    fun forDeclaration(file: PsiFile, offset: Int): Comment? {
        if (!isSlang(file)) {
            return null
        }
        val leaf = file.findElementAt(offset)?.takeIf(::isSlangIdentifier) ?: return null
        var element = leaf.prevSibling
        repeat(128) {
            val previous = element ?: return null
            when (previous.node.elementType) {
                SlangLexer.BLOCK_COMMENT -> return atComment(previous)?.takeIf { it.owner == leaf.textRange }
                SlangLexer.SEMICOLON, SlangLexer.LBRACE, SlangLexer.RBRACE, SlangLexer.COMMENT, SlangLexer.DIRECTIVE -> return null
            }
            element = previous.prevSibling
        }
        return null
    }

    fun declarationAfter(comment: PsiElement): PsiElement? {
        var element = comment.nextSibling
        if (element?.node?.elementType === TokenType.WHITE_SPACE) {
            if (element.text.count { it == '\n' } > 1) {
                return null
            }
            element = element.nextSibling
        }
        var name: PsiElement? = null
        var words = 0
        var brackets = 0
        var angles = 0
        repeat(128) {
            val token = element ?: return name.takeIf { words > 1 }
            val kind = token.node.elementType
            when {
                kind === SlangLexer.LBRACKET -> brackets++
                kind === SlangLexer.RBRACKET -> if (brackets > 0) brackets-- else return null
                brackets > 0 -> Unit
                token.textMatches("<") -> angles++
                token.textMatches(">") && angles > 0 -> angles--
                angles > 0 -> Unit
                kind === TokenType.WHITE_SPACE -> Unit
                kind === SlangLexer.DOT || token.text in NON_DECLARATION_WORDS -> return null
                kind === SlangLexer.LPAREN || kind === SlangLexer.LBRACE || kind === SlangLexer.SEMICOLON ||
                    token.textMatches("=") || token.textMatches(":") -> return name.takeIf { words > 1 }
                isSlangIdentifier(token) -> {
                    words++
                    name = token
                }
                kind === SlangLexer.KEYWORD || kind === SlangLexer.BUILTIN_TYPE -> words++
                else -> return null
            }
            element = token.nextSibling
        }
        return null
    }

    fun hasTags(text: String): Boolean = split(text).hasCommands

    fun parameterDescriptions(text: String): Map<String, String> =
        split(normalizeHover(text)).tags.asSequence()
            .filter { it.section == Section.PARAMETERS && it.name != null }
            .groupBy({ it.name!!.substringBefore(' ') }, { it.text.toString().trim() })
            .mapValues { (_, descriptions) -> descriptions.filter { it.isNotEmpty() }.joinToString("\n\n") }

    /** slangd can leave the block's leading stars in place, which Markdown reads as list bullets. */
    fun normalizeHover(text: String): String {
        if (hasTags(text)) {
            return text
        }
        val withoutStars = text.lineSequence().joinToString("\n") { it.replaceFirst(star, "") }
        return if (hasTags(withoutStars)) withoutStars else text
    }

    fun render(project: Project, text: String, escapeHtml: Boolean = true): String {
        val (overview, tags) = split(text)
        fun markdown(content: String): String = DocMarkdownToHtmlConverter.convert(
            project, if (escapeHtml) StringUtil.escapeXmlEntities(content) else content, SlangLanguage.INSTANCE,
        )

        return buildString {
            if (overview.isNotBlank()) {
                append(DocumentationMarkup.CONTENT_ELEMENT.child(HtmlChunk.raw(markdown(overview))))
            }
            if (tags.isNotEmpty()) {
                val rows = tags.groupBy { it.section.key }.map { (key, entries) ->
                    val heading = SlangBundle.message("documentation.section.heading", SlangBundle.message(key))
                    val header = DocumentationMarkup.SECTION_HEADER_CELL.child(HtmlChunk.p().addText(heading))
                    val content = DocumentationMarkup.SECTION_CONTENT_CELL.children(entries.map { entry ->
                        val description = entry.text.toString().trim().takeIf(String::isNotEmpty)?.let(::markdown).orEmpty()
                        val name = entry.name?.let { HtmlChunk.text(it).bold() }
                        HtmlChunk.raw(when {
                            name == null -> description
                            description.startsWith("<p>") -> "<p>" + SlangBundle.message(
                                "documentation.named.entry", name.toString(), description.removePrefix("<p>"),
                            )
                            else -> "${HtmlChunk.p().child(name)}$description"
                        })
                    })
                    HtmlChunk.tag("tr").children(header, content)
                }
                append(DocumentationMarkup.SECTIONS_TABLE.children(rows))
            }
        }
    }

    private data class Entry(val section: Section, val name: String?, val text: StringBuilder)
    private data class Parts(val overview: String, val tags: List<Entry>, val hasCommands: Boolean)

    private enum class Section(val key: String, val named: Boolean = false) {
        PARAMETERS("documentation.parameters", true),
        TYPE_PARAMETERS("documentation.type.parameters", true),
        RETURNS("documentation.returns"),
        RETURN_VALUES("documentation.returns", true),
        REMARKS("documentation.remarks"),
        SEE_ALSO("documentation.see.also"),
        WARNING("documentation.warning"),
        DEPRECATED("documentation.deprecated"),
    }

    private fun split(source: String): Parts {
        val overview = StringBuilder()
        val entries = mutableListOf<Entry>()
        var paragraph = overview
        var codeFence: String? = null
        var hasOverviewTag = false
        for (line in source.lineSequence()) {
            ProgressManager.checkCanceled()
            val marker = fence.find(line)?.groupValues?.get(1)
            if (marker != null) {
                codeFence = if (codeFence == null) marker else if (marker.startsWith(codeFence)) null else codeFence
                paragraph.appendLine(line)
                continue
            }
            val match = if (codeFence == null) command.matchEntire(line) else null
            val tag = match?.groupValues?.get(1)
            val description = match?.groupValues?.get(3).orEmpty()
            val section = sections[tag]
            when {
                tag == "category" -> Unit // Slang's documentation index metadata is not part of the popup.
                section != null -> {
                    val named = if (section.named) parameter.matchEntire(description) else null
                    // A bare \param Description still shows the description, even without a name.
                    val name = named?.groupValues?.get(1)?.takeIf { named.groupValues[2].isNotBlank() }
                    val direction = match?.groupValues?.get(2).orEmpty()
                    val label = name?.let { if (direction.isEmpty()) it else "$it $direction" }
                    val body = StringBuilder(if (name == null) description else named.groupValues[2]).appendLine()
                    entries.add(Entry(section, label, body))
                    paragraph = body
                }
                tag in overviewCommands -> {
                    hasOverviewTag = true
                    paragraph = overview
                    paragraph.appendLine().appendLine(description)
                }
                else -> paragraph.appendLine(line)
            }
        }
        return Parts(overview.toString().trim(), entries, hasOverviewTag || entries.isNotEmpty())
    }

    private val NON_DECLARATION_WORDS = setOf("return", "if", "while", "for", "switch", "case", "import", "module")
}
