package slanglsp.compiler

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path
import slanglsp.language.IncludeOperand
import slanglsp.language.ModuleDirectives
import slanglsp.language.PreprocessorDirectives
import slanglsp.language.SlangFileType
import slanglsp.language.literalInclude
import slanglsp.language.sourceTokens

/** Literal lookup candidates for validating compiler results across invocations. */
internal class CompilerLookups private constructor(
    val characters: Int,
    val includes: Set<IncludeOperand>,
    val modules: List<ModuleLookup>,
    val macros: Set<String>,
) {
    data class ModuleLookup(val paths: List<Path>, val identifiers: List<String>)

    val retainedBytes: Long get() =
        includes.sumOf { 128L + 2L * it.path.toString().length } +
            macros.sumOf { 64L + 2L * it.length } +
            modules.sumOf { lookup ->
                64L + lookup.paths.sumOf { 128L + 2L * it.toString().length } +
                    lookup.identifiers.sumOf { 64L + 2L * it.length }
            }

    companion object {
        /** A deliberately narrow proof for a plain source sent to slangd without predefined macros. */
        fun hasNoFileLookups(source: CharSequence, limit: Int): Boolean =
            source.length <= limit && !potentialFileLookup.containsMatchIn(source)

        fun scan(source: CharSequence, limit: Int): CompilerLookups? {
            ProgressManager.checkCanceled()
            if (source.length > limit || unsupportedSyntax.containsMatchIn(source)) {
                return null
            }

            val text = source.normalizedCompilerText()
            // These keywords prevent proving the lookup set when used as code, not in prose.
            if (unsupportedKeyword.containsMatchIn(text) && sourceTokens(text).any { unsupportedKeyword.matches(it.text) }) {
                return null
            }
            val directives = PreprocessorDirectives.scan(text).completeDirectives ?: return null
            val includes = linkedSetOf<IncludeOperand>()
            val macros = hashSetOf<String>()
            for (directive in directives) {
                when (directive.name) {
                    "include" -> includes.add(literalInclude(text.subSequence(directive.operand, directive.end)) ?: return null)
                    "define" -> macros.add(macroIdentifier(text.subSequence(directive.operand, directive.end)) ?: return null)
                    in knownDirectives -> Unit
                    else -> return null
                }
            }

            val modules = if (lookupKeyword.containsMatchIn(text)) {
                val requests = ModuleDirectives.fileLookups(text) ?: return null
                requests.distinct().map { ModuleLookup(it.names.map(Path::of), it.identifiers) }
            } else {
                emptyList()
            }
            return CompilerLookups(source.length, includes, modules, macros)
        }

        fun macroIdentifier(definition: CharSequence): String? {
            if (unsupportedSyntax.containsMatchIn(definition) || unsupportedKeyword.containsMatchIn(definition) ||
                lookupKeyword.containsMatchIn(definition)
            ) {
                return null
            }
            return macroName.find(definition)?.groupValues?.get(1)
        }
    }
}

internal fun isStandaloneSlangSource(file: VirtualFile, text: CharSequence): Boolean =
    file.isInLocalFileSystem && file.isValid && file.fileType === SlangFileType &&
        file.name.endsWith(".slang", ignoreCase = true) && CompilerLookups.hasNoFileLookups(text, MAX_STANDALONE_SOURCE_CHARS) &&
        file.canonicalPath == file.path

internal fun CharSequence.normalizedCompilerText(): CharSequence {
    val text = removePrefix("\uFEFF")
    return if ('\r' in text) text.toString().replace("\r\n", "\n").replace('\r', '\n') else text
}

internal fun Path.isSerializedSlangModule(): Boolean =
    fileName?.toString()?.endsWith(".slang-module", ignoreCase = true) == true

internal fun Path.isLiterateSlangSource(): Boolean =
    fileName?.toString()?.endsWith(".md", ignoreCase = true) == true

private val unsupportedSyntax = Regex("""\\(?:\R|[0-7uUxX])|##|%:|[\u0000\u000B\u000C]""")
private val unsupportedKeyword = Regex("""\b(?:syntax|__has_include)\b""")
private val lookupKeyword = Regex("""\b(?:import|__import|__include)\b""")
// Include directive introducers, escapes and syntax aliases as well as direct module lookups.
private val potentialFileLookup = Regex("""[#\\\u0000]|%:|import|__include|implementing|syntax|__file_decl""")
private val macroName = Regex("""^\s*([A-Za-z_]\w*)""")
private const val MAX_STANDALONE_SOURCE_CHARS = 128 * 1024
private val knownDirectives = setOf(
    "if", "ifdef", "ifndef", "else", "elif", "endif", "undef", "warning", "error", "line", "pragma",
    "lang", "language", "version", "extension",
)
