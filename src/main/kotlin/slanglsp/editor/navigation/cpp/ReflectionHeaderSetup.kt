package slanglsp.editor.navigation.cpp

import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.NlsContexts
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import javax.swing.Icon
import org.jetbrains.annotations.Nls
import slanglsp.SlangBundle
import slanglsp.reflection.ReflectionHeaderRegistry
import slanglsp.reflection.ReflectionMetadataLookup.Result.Unavailable

internal object ReflectionHeaderSetup {
    private val logger = Logger.getInstance(ReflectionHeaderSetup::class.java)

    fun isHeaderMissing(project: Project): Boolean = runReadActionBlocking {
        val root = projectRoot(project) ?: return@runReadActionBlocking false
        project.service<ReflectionHeaderRegistry>().find(root) == ReflectionHeaderRegistry.Lookup.Missing
    }

    fun open(project: Project, @Nls reason: String, lookupFinished: () -> Unit) {
        if (project.isDisposed) {
            return
        }

        val root = projectRoot(project)
        if (root == null) {
            lookupFinished()
            notify(project, reason)
            return
        }
        val registry = project.service<ReflectionHeaderRegistry>()

        inspect(project, { registry.find(root) }) { result ->
            lookupFinished()
            when (result) {
                is ReflectionHeaderRegistry.Lookup.Found -> {
                    if (registry.canUpgrade(root, result.file)) {
                        offerUpgrade(project, root, registry, result.file, reason)
                    } else {
                        notify(project, reason)
                    }
                }
                ReflectionHeaderRegistry.Lookup.Missing -> offerHeader(project, root, registry, reason)
                ReflectionHeaderRegistry.Lookup.Ambiguous -> notify(
                    project,
                    reason + "\n" + SlangBundle.message("cpp.usages.header.ambiguous", ReflectionHeaderRegistry.HEADER_NAME),
                )
            }
        }
    }

    fun checkVersion(project: Project, finished: (replaced: Boolean) -> Unit) {
        if (project.isDisposed) {
            return
        }
        val root = projectRoot(project)
        if (root == null) {
            finished(false)
            return
        }
        val registry = project.service<ReflectionHeaderRegistry>()
        inspect(project, {
            val file = (registry.find(root) as? ReflectionHeaderRegistry.Lookup.Found)?.file
            file?.let { registry.outdated(root, it) }
        }) { update ->
            finished(update != null && offerReplacement(project, root, registry, update))
        }
    }

    fun previewMissingHeader(project: Project) {
        val root = projectRoot(project) ?: return
        offerHeader(project, root, project.service<ReflectionHeaderRegistry>(), Unavailable.MISSING_PACK.message())
    }

    private fun projectRoot(project: Project): VirtualFile? =
        project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }

    private fun <T> inspect(
        project: Project,
        read: () -> T,
        finished: (T) -> Unit,
    ) {
        ReadAction.nonBlocking<T> { read() }
            .inSmartMode(project)
            .finishOnUiThread(ModalityState.nonModal(), finished)
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun offerReplacement(
        project: Project,
        root: VirtualFile,
        registry: ReflectionHeaderRegistry,
        update: ReflectionHeaderRegistry.Update,
    ): Boolean {
        val file = update.file
        val label = SlangBundle.message("cpp.usages.header.replace")
        val content = SlangBundle.message("cpp.usages.header.outdated", file.name, update.installedVersion, update.bundledVersion)
        val confirmed = confirm(
            project,
            content + "\n\n" + SlangBundle.message("cpp.usages.header.replace.confirm", file.presentableUrl),
            label,
            Messages.getWarningIcon(),
        )
        if (!confirmed) {
            return false
        }

        val replaced = install(project, label, file) { registry.replaceOutdated(root, update) } ?: return false
        notify(
            project,
            SlangBundle.message(if (replaced) "cpp.usages.header.replaced" else "cpp.usages.header.replace.changed", file.name),
        )
        return replaced
    }

    private fun offerHeader(project: Project, root: VirtualFile, registry: ReflectionHeaderRegistry, @Nls reason: String) {
        val name = ReflectionHeaderRegistry.HEADER_NAME
        val add = SlangBundle.message("cpp.usages.header.add")
        val content = reason + "\n\n" + SlangBundle.message("cpp.usages.header.setup", name)
        if (!confirm(project, content, add) || project.isDisposed) {
            return
        }

        val descriptor = FileChooserDescriptorFactory.singleDir()
            .withRoots(root)
            .withTitle(SlangBundle.message("cpp.usages.header.select.folder"))
        FileChooser.chooseFile(descriptor, project, root) { folder ->
            install(project, add, folder) { registry.create(root, folder) }
        }
    }

    private fun offerUpgrade(
        project: Project,
        root: VirtualFile,
        registry: ReflectionHeaderRegistry,
        file: VirtualFile,
        @Nls reason: String,
    ) {
        val upgrade = SlangBundle.message("cpp.usages.header.install")
        if (confirm(project, reason + "\n\n" + SlangBundle.message("cpp.usages.header.upgrade", file.name), upgrade)) {
            install(project, upgrade, file) { registry.upgradeEmpty(root, file) }
        }
    }

    private fun confirm(
        project: Project,
        @NlsContexts.DialogMessage content: String,
        @NlsContexts.Button action: String,
        icon: Icon = Messages.getInformationIcon(),
    ): Boolean = MessageDialogBuilder.okCancel(SlangBundle.message("cpp.usages.quick.view"), content)
        .yesText(action)
        .icon(icon)
        .ask(project)

    private fun <T : Any> install(project: Project, title: String, location: VirtualFile, write: () -> T): T? {
        if (project.isDisposed) {
            return null
        }
        return try {
            WriteCommandAction.writeCommandAction(project).withName(title).compute<T, IOException> { write() }
        } catch (failure: IOException) {
            logger.warn("Could not install reflection metadata helper at ${location.path}", failure)
            notify(project, SlangBundle.message("cpp.usages.header.failed", ReflectionHeaderRegistry.HEADER_NAME))
            null
        }
    }
}
