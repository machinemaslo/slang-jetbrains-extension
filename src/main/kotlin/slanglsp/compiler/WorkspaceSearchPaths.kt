package slanglsp.compiler

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileTypes.FileTypeEvent
import com.intellij.openapi.fileTypes.FileTypeListener
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.AsyncFileListener
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.containers.CollectionFactory

/** Search-path membership follows filenames, including files with an overridden IDE file type. */
@Service(Service.Level.PROJECT)
internal class WorkspaceSearchPaths(private val project: Project) : Disposable {
    private val membership = SimpleModificationTracker()
    private val paths = CachedValuesManager.getManager(project).createCachedValue({
        CachedValueProvider.Result.create(directories(), membership, ProjectRootModificationTracker.getInstance(project))
    }, false)

    init {
        VirtualFileManager.getInstance().addAsyncFileListener({ events ->
            if (events.none(::changesMembership)) null else object : AsyncFileListener.ChangeApplier {
                override fun afterVfsChange() {
                    membership.incModificationCount()
                }
            }
        }, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(FileTypeManager.TOPIC, object : FileTypeListener {
            override fun fileTypesChanged(event: FileTypeEvent) {
                membership.incModificationCount()
            }
        })
    }

    fun get(): List<String> = paths.value

    override fun dispose() = Unit

    private fun directories(): List<String> {
        val sources = hashSetOf<String>()
        val headers = hashSetOf<String>()
        FilenameIndex.processAllFileNames({ name ->
            when {
                isShaderName(name, ".slang") -> sources.add(name)
                isShaderName(name, ".slangh") -> headers.add(name)
            }
            true
        }, GlobalSearchScope.allScope(project), null)

        val scope = GlobalSearchScope.projectScope(project)
        val index = ProjectFileIndex.getInstance(project)
        val contentRoots = linkedMapOf<VirtualFile, VirtualFile>()
        return buildSet {
            // Match FilenameIndex.getAllFilesByExt's per-extension file order.
            for (names in listOf(sources, headers)) {
                val files = CollectionFactory.createSmallMemoryFootprintSet<VirtualFile>()
                FilenameIndex.processFilesByNames(names, true, scope, null) { file ->
                    files.add(file)
                    true
                }
                for (file in files) {
                    if (!file.isInLocalFileSystem) continue

                    val directory = file.parent
                    if (add(directory.path)) {
                        compilerContentRoot(file, index::getContentRootForFile, index::isInContent)?.let {
                            contentRoots[directory] = it
                        }
                    }
                }
            }
            // A dotted import can start above every shader file (e.g. shader/shared/scene.slang).
            // Keep the existing directory order ahead of these inferred roots.
            for ((directory, root) in contentRoots) {
                var parent = directory
                while (parent != root) {
                    parent = parent.parent ?: break
                    if (parent.path != project.basePath) add(parent.path)
                }
            }
        }.toList()
    }

    private fun changesMembership(event: VFileEvent): Boolean {
        if (event.fileSystem.protocol != StandardFileSystems.FILE_PROTOCOL) return false

        return when (event) {
            is VFileContentChangeEvent -> false
            is VFileCreateEvent -> event.isDirectory || isShaderName(event.childName)
            is VFileCopyEvent -> event.file.isDirectory || isShaderName(event.newChildName)
            is VFileDeleteEvent -> event.file.isDirectory || isShaderName(event.file.name)
            is VFileMoveEvent -> event.file.isDirectory || isShaderName(event.file.name)
            is VFilePropertyChangeEvent -> when {
                event.isRename -> event.file.isDirectory ||
                    isShaderName(event.oldValue as String) || isShaderName(event.newValue as String)
                event.propertyName == VirtualFile.PROP_SYMLINK_TARGET ||
                    event.propertyName == VirtualFile.PROP_CHILDREN_CASE_SENSITIVITY -> true
                else -> false
            }
            else -> true
        }
    }
}

internal inline fun compilerContentRoot(
    file: VirtualFile,
    moduleRoot: (VirtualFile) -> VirtualFile?,
    isInContent: (VirtualFile) -> Boolean,
): VirtualFile? {
    moduleRoot(file)?.let { return it }
    if (!isInContent(file)) return null

    // CLion can index files without assigning them a module. Stay inside that content
    // and don't cross into an enclosing module or through an excluded directory.
    var directory = file.parent ?: return null
    if (!isInContent(directory) || moduleRoot(directory) != null) return null
    while (true) {
        val parent = directory.parent ?: return directory
        if (!isInContent(parent) || moduleRoot(parent) != null) return directory
        directory = parent
    }
}

private fun isShaderName(name: String): Boolean = isShaderName(name, ".slang") || isShaderName(name, ".slangh")

private fun isShaderName(name: String, suffix: String): Boolean =
    name.length > suffix.length && name.endsWith(suffix, ignoreCase = true)
