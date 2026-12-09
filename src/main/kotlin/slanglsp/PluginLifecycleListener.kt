package slanglsp

import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.util.EmptyEditorHighlighter
import com.intellij.openapi.editor.ex.util.LexerEditorHighlighter
import slanglsp.highlighting.SlangSyntaxHighlighter
import slanglsp.language.SlangFileType

private const val PLUGIN_ID = "slanglsp_r"

@Volatile
internal var slangPluginUnloading = false
    private set

internal class PluginLifecycleListener : DynamicPluginListener {
    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        if (pluginDescriptor.pluginId.idString == PLUGIN_ID) {
            showWelcomeAfterInstallation(pluginDescriptor)
        }
    }

    override fun beforePluginUnload(pluginDescriptor: IdeaPluginDescriptor, isUpdate: Boolean) {
        if (pluginDescriptor.pluginId.idString != PLUGIN_ID) {
            return
        }

        slangPluginUnloading = true
        // Existing highlighters store lexer token IDs that the IDE is about to unregister.
        for (editor in EditorFactory.getInstance().allEditors) {
            if (editor !is EditorEx) {
                continue
            }

            val highlighter = editor.highlighter as? LexerEditorHighlighter
            if (editor.virtualFile?.fileType === SlangFileType || highlighter?.syntaxHighlighter === SlangSyntaxHighlighter) {
                editor.highlighter = EmptyEditorHighlighter()
                // The editor can outlive the plugin and cache the Language in its settings.
                editor.settings.setLanguageSupplier(null)
            }
        }
    }
}
