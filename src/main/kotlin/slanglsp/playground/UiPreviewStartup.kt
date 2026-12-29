package slanglsp.playground

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.impl.JComponentEditorProviderUtils
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.discovery.managed.SlangVersion
import slanglsp.discovery.managed.createUpdateNotification
import slanglsp.editor.inspections.BatchFixSummary
import slanglsp.editor.navigation.cpp.ReflectionHeaderSetup
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.server.showMissingDaemonPopup
import slanglsp.showWelcomeNotification

internal class UiPreviewStartup : ProjectActivity, DumbAware {
    override suspend fun execute(project: Project) {
        // The sandbox stages the exact source tree beside the copied example capture.
        val sandbox = System.getProperty("slang.playground.project")
        val recorded = System.getProperty("slang.playground.sources")
        if (sandbox != null && recorded != null && project.basePath == sandbox) {
            val registry = project.service<CaptureRegistry>()
            if (registry.state.recordedRoot.isEmpty()) registry.mapSources(recorded, "$sandbox/renderdoc")
        }
        if (!java.lang.Boolean.getBoolean("slang.playground.previewUi")) {
            return
        }

        withContext(Dispatchers.EDT) {
            if (project.isDisposed) {
                return@withContext
            }

            JComponentEditorProviderUtils.openEditor(project, message("playground.preview.title"), UiPreviewPanel(project))
        }
    }
}

private class UiPreviewPanel(project: Project) : JPanel(VerticalLayout(8, SwingConstants.LEFT)) {
    init {
        border = JBUI.Borders.empty(16)
        add(JBLabel(message("playground.preview.popups")))

        val daemonButton = JButton(message("playground.preview.missing.daemon"))
        daemonButton.addActionListener { showMissingDaemonPopup(project) }
        add(daemonButton)

        val reflectionButton = JButton(message("playground.preview.missing.reflection.header"))
        reflectionButton.addActionListener { ReflectionHeaderSetup.offerInstall(project) }
        add(reflectionButton)

        val welcomeButton = JButton(message("playground.preview.welcome"))
        welcomeButton.addActionListener { showWelcomeNotification(project) }
        add(welcomeButton)

        val updateButton = JButton(message("playground.preview.update"))
        updateButton.addActionListener {
            val installed = checkNotNull(SlangVersion.parse("2026.1"))
            val available = checkNotNull(SlangVersion.parse("2026.2"))
            createUpdateNotification(installed, available) {
                // Previewing the notification does not install a release.
            }.notify(project)
        }
        add(updateButton)

        val batchSummaryButton = JButton(message("playground.preview.batch.fix.summary"))
        batchSummaryButton.addActionListener {
            val entries = runReadActionBlocking {
                val file = project.basePath?.let(LocalFileSystem.getInstance()::findFileByPath)?.findChild("main.slang")
                    ?.let(PsiManager.getInstance(project)::findFile)
                val source = file?.text.orEmpty()
                listOf("previewColor", "sampleCount").map { name ->
                    val offset = source.indexOf(name)
                    val element = if (offset >= 0) file?.findElementAt(offset) else null
                    val pointer = element?.let(SmartPointerManager::createPointer)
                    BatchFixSummary.Unresolved(BatchFixSummary.Symbol(name, pointer))
                }
            }
            BatchFixSummary.show(project, applied = 3, unresolved = entries)
        }
        add(batchSummaryButton)
    }
}
