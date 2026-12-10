package slanglsp.server.nativeclient

import com.intellij.application.options.CodeStyle
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.Lsp4jClient
import com.intellij.platform.lsp.api.LspIntegrationProvider
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.LspServerNotificationsHandler
import com.intellij.platform.lsp.api.ProjectWideLspClientDescriptor
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspHoverDisabled
import com.intellij.platform.lsp.api.customization.LspOnTypeFormattingDisabled
import com.intellij.platform.lsp.api.customization.LspRenameDisabled
import com.intellij.platform.lsp.api.customization.LspSemanticTokensSupport
import com.intellij.platform.lsp.api.customization.LspSignatureHelpDisabled
import com.intellij.platform.lsp.api.customization.LspSymbolKindCustomizer
import com.intellij.platform.lsp.api.stopAndRestartClientsIfNeeded
import com.intellij.psi.PsiFile
import com.intellij.util.messages.Topic
import javax.swing.Icon
import kotlin.concurrent.Volatile
import org.eclipse.lsp4j.ConfigurationItem
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.SymbolKind
import slanglsp.SlangBundle
import slanglsp.discovery.ExecutableLocator
import slanglsp.discovery.ExecutableLocator.Source
import slanglsp.discovery.managed.managedSlang
import slanglsp.editor.completion.CompletionPresentation
import slanglsp.highlighting.SemanticHighlighting
import slanglsp.language.NodeIcons
import slanglsp.language.SlangFileType
import slanglsp.server.BuiltinFiles
import slanglsp.server.BuiltinFiles.BuiltinFile
import slanglsp.server.ServerConnection
import slanglsp.server.ServerSettings
import slanglsp.slangPluginUnloading

internal class SlangLspProvider : LspIntegrationProvider {
    override fun fileOpened(
        project: Project,
        file: VirtualFile,
        clientStarter: LspIntegrationProvider.LspClientStarter,
    ) {
        if (supports(file)) {
            clientStarter.ensureClientStarted(SlangLspDescriptor(project))
        }
    }
}

internal fun restartSlangClient(project: Project) {
    if (!project.isDefault && !project.isDisposed) {
        project.service<NativeVerification>().reset()
        LspClientManager.getInstance(project).stopAndRestartClientsIfNeeded<SlangLspProvider>()
    }
}

internal val serverStatusChanged = Topic.create("Slang server status", Runnable::class.java)

internal data class ActiveServer(val executable: ExecutableLocator.Executable, val version: String?)

internal fun activeSlangServer(project: Project): ActiveServer? {
    val client = runningSlangClient(project) ?: return null
    val executable = (client.descriptor as? SlangLspDescriptor)?.executable ?: return null
    return ActiveServer(executable, client.initializeResult?.serverInfo?.version?.takeIf(String::isNotBlank))
}

private class SlangLspDescriptor(project: Project) : ProjectWideLspClientDescriptor(project, "Slang") {
    @Volatile
    var executable: ExecutableLocator.Executable? = null
        private set

    override fun isSupportedFile(file: VirtualFile): Boolean {
        return supports(file)
    }

    override fun getLanguageId(file: VirtualFile): String {
        return "slang"
    }

    override fun createCommandLine(): GeneralCommandLine {
        val executable = ServerConnection.findEditorExecutable(project)
            ?: throw ExecutionException(SlangBundle.message("server.not.found"))
        this.executable = executable

        return GeneralCommandLine(executable.path).withWorkDirectory(project.basePath)
    }

    override fun getFileUri(file: VirtualFile): String {
        return if (file is BuiltinFile) file.uri().toString() else super.getFileUri(file)
    }

    override fun findFileByUri(fileUri: String): VirtualFile? {
        return if (BuiltinFiles.moduleName(fileUri) != null) {
            project.service<BuiltinFiles>().resolve(fileUri)
        } else {
            super.findFileByUri(fileUri)
        }
    }

    override fun getWorkspaceConfiguration(item: ConfigurationItem): Any? {
        val settings = nativeSettings(project)
        val section = item.section
        return if (section.isNullOrEmpty()) settings else settings[section]
    }

    override fun createLsp4jClient(handler: LspServerNotificationsHandler): Lsp4jClient =
        super.createLsp4jClient(project.service<DiagnosticNotifications>().wrap(this, handler))

    override val lspServerListener = object : LspServerListener {
        override fun serverInitialized(params: InitializeResult) {
            if (slangPluginUnloading || project.isDisposed) {
                return
            }

            project.service<BuiltinFiles>().serverStarted(executable?.path)
            if (executable?.source == Source.BUNDLED) {
                managedSlang()?.serverStarted(this@SlangLspDescriptor)
            }
            ServerSettings.invalidateAnalysis(project)
            notifyNativeSettingsChanged(project)
            project.service<SemanticHighlighting>()
            DaemonCodeAnalyzer.getInstance(project).restart("Slang language server started")
            project.messageBus.syncPublisher(serverStatusChanged).run()
        }

        override fun serverStopped(shutdownNormally: Boolean) {
            if (slangPluginUnloading) {
                return
            }

            if (executable?.source == Source.BUNDLED) {
                managedSlang()?.serverStopped(this@SlangLspDescriptor)
            }
            if (!project.isDisposed) {
                project.getServiceIfCreated(DiagnosticNotifications::class.java)?.stopped(this@SlangLspDescriptor)
                ServerSettings.invalidateAnalysis(project)
                // The stop callback can arrive after plugin services are disposed, while the project is still open.
                project.getServiceIfCreated(BuiltinFiles::class.java)?.clear()
                project.getServiceIfCreated(NativeDocumentSymbols::class.java)?.clear()
                project.getServiceIfCreated(NativeSignatureRequests::class.java)?.clear()
                DaemonCodeAnalyzer.getInstance(project).restart("Slang language server stopped")
                project.messageBus.syncPublisher(serverStatusChanged).run()
            }
        }
    }

    override val lspCustomization = object : LspCustomization() {
        override val completionCustomizer = CompletionPresentation()
        override val diagnosticsCustomizer = DiagnosticPresentation
        override val inlayHintCustomizer = SlangInlayHints(project)
        override val signatureHelpCustomizer = LspSignatureHelpDisabled
        override val symbolKindCustomizer = object : LspSymbolKindCustomizer() {
            override fun getIcon(kind: SymbolKind): Icon? =
                if (kind == SymbolKind.Struct) NodeIcons.struct else super.getIcon(kind)
        }

        override val semanticTokensCustomizer = object : LspSemanticTokensSupport() {
            // Keep the advertised capability; the editor worker requests and corrects the ranges.
            override fun shouldAskServerForSemanticTokens(psiFile: PsiFile): Boolean = false
        }

        override val formattingCustomizer = LspFormattingDisabled
        override val hoverCustomizer = LspHoverDisabled
        override val onTypeFormattingCustomizer = LspOnTypeFormattingDisabled
        override val renameCustomizer = LspRenameDisabled
    }
}

internal fun notifyNativeSettingsChanged(project: Project) {
    val client = runningSlangClient(project) ?: return
    val params = DidChangeConfigurationParams(nativeSettings(project))
    client.sendNotification { it.workspaceService.didChangeConfiguration(params) }
}

private fun nativeSettings(project: Project): Map<String?, Any?> {
    return ServerSettings.settings(project, CodeStyle.getSettings(project))
}

private fun supports(file: VirtualFile): Boolean {
    return file.isInLocalFileSystem && file.fileType === SlangFileType
}
