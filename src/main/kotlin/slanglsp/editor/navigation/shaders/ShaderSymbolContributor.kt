package slanglsp.editor.navigation.shaders

import com.intellij.navigation.ChooseByNameContributorEx2
import com.intellij.navigation.GotoClassContributor
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.Processor
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon
import slanglsp.SlangBundle.message
import slanglsp.analysis.hasSourceName
import slanglsp.build.ShaderTargets
import slanglsp.build.discoveredSources
import slanglsp.build.discoveryTracker
import slanglsp.language.NodeIcons
import slanglsp.language.SlangFileType

// GotoSymbolModel2 pools names across languages, then asks *every* contributor that supplied
// a given name to resolve it once per occurrence. A zero-width suffix distinguishes our keys
// from e.g. Java's main without adding searchable words to every name.
private const val SYMBOL_SUFFIX = "\u200B"

internal class ShaderSymbolContributor : ChooseByNameContributorEx2, GotoClassContributor, DumbAware {
    private class Query(val buffers: ShaderBuffers) {
        val emitted: MutableSet<Pair<VirtualFile, Int>> = ConcurrentHashMap.newKeySet()
    }

    // The model shares one parameters instance across name enumeration and all subsequent lookups.
    // Values must not retain the parameters, project or search scope.
    private val queries = WeakHashMap<FindSymbolParameters, Query>()

    override fun processNames(processor: Processor<in String>, parameters: FindSymbolParameters) {
        withShaderSources(parameters.searchScope) { sources ->
            synchronized(queries) { queries[parameters] = Query(sources.buffers) }
            sources.processNames({ processor.process(it + SYMBOL_SUFFIX) }, parameters.idFilter)
        }
    }

    override fun processNames(processor: Processor<in String>, scope: GlobalSearchScope, filter: IdFilter?) {
        withShaderSources(scope) { sources -> sources.processNames(processor, filter) }
    }

    override fun processElementsWithName(
        name: String,
        processor: Processor<in NavigationItem>,
        parameters: FindSymbolParameters,
    ) {
        val query = synchronized(queries) { queries[parameters] }
        if (query != null && !name.endsWith(SYMBOL_SUFFIX)) return
        val key = name.removeSuffix(SYMBOL_SUFFIX)
        withShaderSources(parameters.searchScope, query?.buffers) { sources ->
            sources.processFiles(key) { file, symbols ->
                for (symbol in symbols) {
                    ProgressManager.checkCanceled()
                    if (query != null && !query.emitted.add(file to symbol.offset)) continue
                    val item = ShaderNavigationItem(parameters.project, file, symbol, searchResult = true)
                    if (!processor.process(item)) return@processFiles false
                }
                true
            }
        }
    }

    // Symbols applies a second, qualified-name match after resolving the index key.
    override fun getQualifiedName(item: NavigationItem): String? {
        if (item !is ShaderNavigationItem) return null
        return item.symbol.searchNames(item.file.name).joinToString(".")
    }

    override fun getQualifiedNameSeparator(): String = "."
}

internal class ShaderNavigationItem(
    private val project: Project,
    val file: VirtualFile,
    val symbol: ShaderSymbol,
    private val searchResult: Boolean = false,
) : NavigationItem, ItemPresentation {
    private val path = project.basePath?.let { file.path.removePrefix("$it/") } ?: file.presentableUrl

    // Keep a moving range for edited files without creating documents or markers for every closed file.
    private val stamp = file.modificationStamp
    private val target = FileDocumentManager.getInstance().getCachedDocument(file)?.let {
        OpenFileDescriptor(project, file, symbol.offset)
    }

    override fun getName(): String = symbol.name
    override fun getPresentation(): ItemPresentation = this
    override fun getIcon(unused: Boolean): Icon =
        if (symbol.kind == ShaderKind.ENTRY) NodeIcons.stage(symbol.stages) else SlangFileType.icon

    override fun getPresentableText(): String = when (symbol.kind) {
        ShaderKind.ENTRY -> {
            val stages = symbol.stages.joinToString(", ")
            if (searchResult && symbol.name == "main") message("search.shaders.main", file.name, symbol.name, stages)
            else message("search.shaders.entry", symbol.name, stages)
        }
        ShaderKind.MODULE -> message("search.shaders.module", symbol.name)
        ShaderKind.IMPLEMENTATION -> message("search.shaders.implementation", symbol.name)
    }

    override fun getLocationString(): String = if (symbol.module != null) {
        message("search.shaders.module.location", symbol.module, path, symbol.line.toString())
    } else {
        message("search.shaders.location", path, symbol.line.toString())
    }

    override fun canNavigate(): Boolean {
        if (project.isDisposed || !file.isValid || file.fileType !== SlangFileType) return false
        val document = FileDocumentManager.getInstance().getCachedDocument(file)
            ?: return file.modificationStamp == stamp
        return document.immutableCharSequence.hasSourceName(target?.offset ?: symbol.offset, symbol.name)
    }

    override fun canNavigateToSource(): Boolean = canNavigate()

    override fun navigate(requestFocus: Boolean) {
        if (!canNavigate()) return
        (target ?: OpenFileDescriptor(project, file, symbol.offset)).navigate(requestFocus)
    }
}

internal fun <T> withShaderSources(
    scope: GlobalSearchScope,
    buffers: ShaderBuffers? = null,
    action: (ShaderSources) -> T,
): T? {
    val project = scope.project ?: return null
    return runReadActionBlocking {
        if (project.isDisposed || project.isDefault) return@runReadActionBlocking null
        try {
            val workspace = scope.intersectWith(GlobalSearchScope.projectScope(project))
            action(ShaderSources(workspace, buffers ?: ShaderBuffers(project, workspace)))
        } catch (_: IndexNotReadyException) {
            // An index rebuild can start between checking dumb mode and querying the index.
            null
        }
    }
}

/** Project-specific build settings and uncommitted edits cannot be stored in the shared file index. */
internal class ShaderBuffers(project: Project, scope: GlobalSearchScope) {
    val indexing = DumbService.isDumb(project)
    val files = mutableSetOf<VirtualFile>()
    val byName = mutableMapOf<String, MutableList<Pair<VirtualFile, List<ShaderSymbol>>>>()

    init {
        val documents = FileDocumentManager.getInstance()
        val cache = CachedValuesManager.getManager(project)

        fun include(document: Document, discovered: Boolean = false) {
            ProgressManager.checkCanceled()
            val file = documents.getFile(document) ?: return
            if (!file.isValid || file.fileType !== SlangFileType || !scope.contains(file) || !files.add(file)) return
            val postings = if (discovered) {
                val psi = PsiManager.getInstance(project).findFile(file) ?: return
                cache.getCachedValue(psi) {
                    val symbols = shaderPostings(file.name, document.immutableCharSequence, ShaderTargets.entries(psi))
                    CachedValueProvider.Result.create(symbols, document, discoveryTracker(project), VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS)
                }
            } else {
                cache.getCachedValue(document) {
                    val symbols = shaderPostings(file.name, document.immutableCharSequence)
                    CachedValueProvider.Result.create(symbols, document, VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS)
                }
            }
            for ((name, symbols) in postings) {
                byName.getOrPut(name) { mutableListOf() }.add(file to symbols)
            }
        }

        for (file in discoveredSources(project)) {
            ProgressManager.checkCanceled()
            if (file.isValid && scope.contains(file)) documents.getDocument(file)?.let { include(it, discovered = true) }
        }
        for (document in PsiDocumentManager.getInstance(project).uncommittedDocuments) include(document)
        if (indexing) {
            for (document in documents.unsavedDocuments) include(document)
            for (file in FileEditorManager.getInstance(project).openFiles) {
                documents.getCachedDocument(file)?.let(::include)
            }
        }
    }
}

internal class ShaderSources(private val scope: GlobalSearchScope, val buffers: ShaderBuffers) {
    fun processNames(processor: Processor<in String>, filter: IdFilter?) {
        val liveNames = buffers.byName.keys
        for (name in liveNames) {
            if (!processor.process(name)) return
        }
        if (!buffers.indexing) {
            FileBasedIndex.getInstance().processAllKeys(shaderIndex, {
                ProgressManager.checkCanceled()
                it in liveNames || processor.process(it)
            }, scope, filter)
        }
    }

    fun processFiles(name: String, consume: (VirtualFile, List<ShaderSymbol>) -> Boolean): Boolean {
        for ((file, symbols) in buffers.byName[name].orEmpty()) {
            ProgressManager.checkCanceled()
            if (file.isValid && !consume(file, symbols)) return false
        }
        return processIndexedFiles(name, consume)
    }

    private fun processIndexedFiles(name: String, consume: (VirtualFile, List<ShaderSymbol>) -> Boolean): Boolean {
        if (buffers.indexing) return true
        return FileBasedIndex.getInstance().processValues(shaderIndex, name, null, { file, symbols ->
            file in buffers.files || !file.isValid || consume(file, symbols)
        }, scope)
    }

    /**
     * Search Everywhere can suspend the consumer until the user asks for more. Never hold the index
     * or read lock over a yield. Defer collecting matching file IDs until the first page is exhausted.
     */
    fun files(name: String): Sequence<Pair<VirtualFile, List<ShaderSymbol>>> = sequence {
        yieldAll(buffers.byName[name].orEmpty())
        if (buffers.indexing) return@sequence

        val first = linkedMapOf<VirtualFile, List<ShaderSymbol>>()
        val complete = runReadActionBlocking {
            processIndexedFiles(name) { file, symbols ->
                if (first.size == FIRST_PAGE_FILES) return@processIndexedFiles false
                first[file] = symbols
                true
            }
        }
        for (entry in first) yield(entry.toPair())
        if (complete) return@sequence

        val project = scope.project ?: return@sequence
        val index = FileBasedIndex.getInstance()
        val remaining = VfsUtilCore.createCompactVirtualFileSet()
        runReadActionBlocking {
            processIndexedFiles(name) { file, _ ->
                if (file !in first) remaining.add(file)
                true
            }
        }
        for (file in remaining) {
            ProgressManager.checkCanceled()
            val symbols = runReadActionBlocking {
                if (!file.isValid || project.isDisposed) null else index.getFileData(shaderIndex, file, project)[name]
            }
            if (symbols != null) yield(file to symbols)
        }
    }
}

// The single-contributor popup asks for 30 results plus one to decide whether to offer more.
private const val FIRST_PAGE_FILES = 32
