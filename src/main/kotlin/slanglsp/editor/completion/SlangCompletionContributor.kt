package slanglsp.editor.completion

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.completion.InsertionContext
import com.intellij.codeInsight.lookup.AutoCompletionPolicy
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import java.nio.file.InvalidPathException
import java.nio.file.Path
import slanglsp.SlangBundle
import slanglsp.editor.navigation.isSlangIdentifier
import slanglsp.language.SlangFileType
import slanglsp.language.SlangLexer
import slanglsp.language.adjacentCodeToken
import slanglsp.settings.project.ProjectSettings

internal class SlangCompletionContributor : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile
        if (parameters.completionType != CompletionType.BASIC || file.fileType !== SlangFileType) {
            return
        }

        val visible = hashSetOf<String>()
        result.runRemainingContributors(parameters, { completion ->
            val element = completion.lookupElement
            visible.addAll(element.allLookupStrings)
            val wrapped = CompletionLookupElement.wrap(element)
            result.passResult(if (wrapped === element) completion else completion.withLookupElement(wrapped))
        })
        if (result.prefixMatcher.prefix.isEmpty() || !canComplete(file, parameters.offset)) {
            return
        }
        val candidates = candidates(file).filter { result.prefixMatcher.prefixMatches(it.name) }
        for ((name, exports) in candidates.groupBy { it.name }) {
            if (name in visible || exports.map { it.module }.distinct().size != 1) {
                continue
            }
            val export = exports.first()
            val element = LookupElementBuilder.create(export, name)
                .withIcon(when (export.kind) {
                    ModuleExports.Kind.TYPE, ModuleExports.Kind.STRUCT -> AllIcons.Nodes.Class
                    ModuleExports.Kind.FUNCTION -> AllIcons.Nodes.Function
                    ModuleExports.Kind.VARIABLE -> AllIcons.Nodes.Variable
                })
                .withTailText(" " + SlangBundle.message("completion.declared.in.module", export.module), true)
                .withInsertHandler { context, selected ->
                    insertImport(context, export.module)
                    if (export.kind == ModuleExports.Kind.FUNCTION) {
                        insertCallParentheses(context, selected)
                    }
                }
            result.addElement(AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(element))
        }
    }

    private fun canComplete(file: PsiFile, offset: Int): Boolean {
        val token = file.findElementAt(offset - 1)?.takeIf(::isSlangIdentifier) ?: return false
        val previous = token.adjacentCodeToken(forward = false) ?: return true
        return previous.node.elementType !in setOf(SlangLexer.DOT, SlangLexer.DIRECTIVE) &&
            previous.text !in setOf("import", "module", "implementing", "__include") &&
            !(previous.textMatches(":") && previous.adjacentCodeToken(forward = false)?.textMatches(":") == true)
    }

    private fun candidates(file: PsiFile): List<ModuleExports.Export> {
        val source = file.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return emptyList()
        val site = ModuleExports.importSite(file) ?: return emptyList()
        val project = file.project
        val settings = ProjectSettings.getInstance(project).state
        val roots = buildSet {
            source.parent?.let(::add)
            for (directory in settings.additionalIncludePaths.filterNotNull().filter(String::isNotBlank)) {
                val path = try {
                    Path.of(directory)
                } catch (_: InvalidPathException) {
                    continue
                }
                val root = if (path.isAbsolute) path else project.basePath?.let { Path.of(it).resolve(path) } ?: continue
                LocalFileSystem.getInstance().findFileByNioFile(root.normalize())?.takeIf { it.isDirectory }?.let(::add)
            }
        }
        val files = buildSet<VirtualFile> {
            roots.flatMapTo(this) { it.children.asIterable() }
            if (settings.enableSearchingSubDirectoriesOfWorkspace) {
                addAll(FileTypeIndex.getFiles(SlangFileType, GlobalSearchScope.projectScope(project)))
            }
        }.filter { !it.isDirectory && it.isValid && it.isInLocalFileSystem && it.fileType === SlangFileType }
        val byFileName = files.groupBy { it.name }
        val psi = PsiManager.getInstance(project)
        return files.asSequence().filter { it != source && byFileName[it.name]?.size == 1 }.flatMap { candidate ->
            ProgressManager.checkCanceled()
            psi.findFile(candidate)?.let(ModuleExports::inFile).orEmpty()
        }.filter { site.canImport(it.module) }.toList()
    }

    private fun insertImport(context: InsertionContext, module: String) {
        val document = context.document
        val text = document.charsSequence
        val offset = ModuleExports.importSite(text)?.takeIf { it.canImport(module) }?.offset ?: return
        val newline = if (offset > 0 && text[offset - 1] !in setOf('\n', '\uFEFF')) "\n" else ""
        document.insertString(offset, "${newline}import $module;\n")
    }
}
