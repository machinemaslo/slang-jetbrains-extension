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
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.io.IOException
import javax.swing.Icon
import javax.swing.JPanel
import slanglsp.AlertPopup
import slanglsp.CPP_REFLECTION_GUIDE
import slanglsp.SlangBundle
import slanglsp.documentationLink
import slanglsp.reflection.ReflectionHeaderRegistry

internal object ReflectionHeaderSetup {
    private val logger = Logger.getInstance(ReflectionHeaderSetup::class.java)

    fun open(project: Project) {
        if (project.isDisposed) {
            return
        }

        val root = projectRoot(project) ?: return
        val registry = project.service<ReflectionHeaderRegistry>()

        inspect(project, {
            val header = registry.find(root)
            val update = (header as? ReflectionHeaderRegistry.Lookup.Found)?.let { registry.outdated(root, it.file) }
            header to update
        }) { (header, update) ->
            when (header) {
                is ReflectionHeaderRegistry.Lookup.Found -> {
                    if (update != null) {
                        offerReplacement(project, root, registry, update)
                    } else {
                        notify(project, SlangBundle.message("cpp.usages.header.found", header.file.presentableUrl))
                    }
                }
                ReflectionHeaderRegistry.Lookup.Missing -> offerHeader(project, root, registry)
                ReflectionHeaderRegistry.Lookup.Ambiguous -> notify(
                    project,
                    SlangBundle.message("cpp.usages.header.ambiguous", ReflectionHeaderRegistry.HEADER_NAME),
                )
            }
        }
    }

    fun canOfferInstall(project: Project, source: VirtualFile): Boolean = runReadActionBlocking {
        val root = projectRoot(project) ?: return@runReadActionBlocking false
        project.service<ReflectionHeaderRegistry>().canOfferInstall(root, source)
    }

    fun offerInstall(project: Project) {
        val root = projectRoot(project) ?: return
        offerHeader(project, root, project.service<ReflectionHeaderRegistry>())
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
    ) {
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
            return
        }

        val replaced = install(project, label, file) { registry.replaceOutdated(root, update) } ?: return
        notify(
            project,
            SlangBundle.message(if (replaced) "cpp.usages.header.replaced" else "cpp.usages.header.replace.changed", file.name),
        )
    }

    private fun offerHeader(project: Project, root: VirtualFile, registry: ReflectionHeaderRegistry) {
        val add = SlangBundle.message("cpp.usages.header.add")
        if (!AddHeaderPopup(project, add).showAndGet() || project.isDisposed) {
            return
        }

        val descriptor = FileChooserDescriptorFactory.singleDir()
            .withRoots(root)
            .withTitle(SlangBundle.message("cpp.usages.header.select.folder"))
        FileChooser.chooseFile(descriptor, project, root) { folder ->
            install(project, add, folder) { registry.create(root, folder) }
        }
    }

    private fun confirm(
        project: Project,
        @NlsContexts.DialogMessage content: String,
        @NlsContexts.Button action: String,
        icon: Icon = Messages.getInformationIcon(),
    ): Boolean = MessageDialogBuilder.okCancel(SlangBundle.message("cpp.usages.header.title"), content)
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

private class AddHeaderPopup(project: Project, @NlsContexts.Button add: String) : AlertPopup(project) {
    private val guideLink = documentationLink(SlangBundle.message("documentation.cpp.reflection"), CPP_REFLECTION_GUIDE)

    init {
        title = SlangBundle.message("cpp.usages.header.required.title")
        setOKButtonText(add)
        initPopup()
    }

    override fun createCenterPanel() = alertPanel(
        Messages.getInformationIcon(),
        JBLabel(SlangBundle.message("cpp.usages.header.setup")),
    )

    override fun createContentPaneBorder() = JBUI.Borders.empty(24)

    override fun createSouthAdditionalPanel(): JPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.emptyRight(20)
        add(guideLink, BorderLayout.WEST)
    }
}
