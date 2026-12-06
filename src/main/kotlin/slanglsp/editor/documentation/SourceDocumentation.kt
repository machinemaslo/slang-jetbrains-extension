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

    class Comment(val range: TextRange, val owner: TextRange?, val body: String, parsed: Parsed?) {
        private val documentation by lazy { parsed ?: parse(body) }

        fun render(project: Project): String = render(project, documentation, escapeHtml = true)

        fun parameterDescriptions(): Map<String, String> = parseHover(body, documentation).parameterDescriptions()
    }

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
            .lineSequence().joinToString("\n") { it.replaceFirst(star, "").trimEnd() }.trim()
        if (body.isEmpty()) {
            return null
        }
        val parsed = if (isExplicitComment(text)) {
            null
        } else {
            parse(body).takeIf { it.hasCommands } ?: return null
        }
        return Comment(element.textRange, declarationAfter(element)?.textRange, body, parsed)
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

    fun parameterDescriptions(text: String): Map<String, String> = parseHover(text).parameterDescriptions()

    /** slangd can leave the block's leading stars in place, which Markdown reads as list bullets. */
    fun parseHover(text: String): Parsed = parseHover(text, parse(text))

    private fun parseHover(text: String, parsed: Parsed): Parsed {
        if (parsed.hasCommands || '*' !in text) {
            return parsed
        }
        var strippedStars = false
        val withoutStars = text.lineSequence().joinToString("\n") { line ->
            line.replaceFirst(star, "").also { strippedStars = strippedStars || it.length != line.length }
        }
        if (!strippedStars) {
            return parsed
        }
        return parse(withoutStars).takeIf { it.hasCommands } ?: parsed
    }

    fun render(project: Project, text: String): String = render(project, parse(text), escapeHtml = true)

    fun render(project: Project, documentation: Parsed, escapeHtml: Boolean): String {
        val (overview, tags) = documentation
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
                        val description = entry.text.takeIf(String::isNotEmpty)?.let(::markdown).orEmpty()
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

    data class Parsed(val overview: String, val tags: List<Entry>, val hasCommands: Boolean) {
        fun parameterDescriptions(): Map<String, String> = tags.asSequence()
            .filter { it.section == Section.PARAMETERS && it.name != null }
            .groupBy({ it.name!!.substringBefore(' ') }, Entry::text)
            .mapValues { (_, descriptions) -> descriptions.filter { it.isNotEmpty() }.joinToString("\n\n") }
    }

    data class Entry(val section: Section, val name: String?, val text: String)

    enum class Section(val key: String, val named: Boolean = false) {
        PARAMETERS("documentation.parameters", true),
        TYPE_PARAMETERS("documentation.type.parameters", true),
        RETURNS("documentation.returns"),
        RETURN_VALUES("documentation.returns", true),
        REMARKS("documentation.remarks"),
        SEE_ALSO("documentation.see.also"),
        WARNING("documentation.warning"),
        DEPRECATED("documentation.deprecated"),
    }

    private fun parse(source: String): Parsed {
        val overview = StringBuilder()
        val entries = mutableListOf<EntryBuilder>()
        var paragraph = overview
        val fences = DocumentationFences()
        var hasOverviewTag = false
        for (line in source.lineSequence()) {
            ProgressManager.checkCanceled()
            val match = if (fences.isProse(line)) command.matchEntire(line) else null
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
                    entries.add(EntryBuilder(section, label, body))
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
        return Parsed(
            overview.toString().trim(),
            entries.map { Entry(it.section, it.name, it.text.toString().trim()) },
            hasOverviewTag || entries.isNotEmpty(),
        )
    }

    private data class EntryBuilder(val section: Section, val name: String?, val text: StringBuilder)

    private val NON_DECLARATION_WORDS = setOf("return", "if", "while", "for", "switch", "case", "import", "module")
}

/** Call once per line, in order; opening and closing fence lines are part of the code block. */
internal class DocumentationFences {
    private var opened: String? = null

    fun isProse(line: String): Boolean {
        val marker = documentationFence.find(line)?.groupValues?.get(1)
        val current = opened
        if (marker == null) return current == null

        opened = when {
            current == null -> marker
            marker.startsWith(current) -> null
            else -> current
        }
        return false
    }
}

private val documentationFence = Regex("""^\s*(`{3,}|~{3,})""")
