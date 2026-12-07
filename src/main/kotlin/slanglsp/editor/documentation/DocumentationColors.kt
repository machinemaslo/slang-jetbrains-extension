package slanglsp.editor.documentation

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.util.SimpleModificationTracker

@Service
internal class DocumentationColors : Disposable {
    private val changes = SimpleModificationTracker()

    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener { changes.incModificationCount() },
        )
    }

    // The change event also covers edits to the active scheme. A switch may publish its event later on the EDT.
    fun revision(): Revision = Revision(EditorColorsManager.getInstance().globalScheme, changes.modificationCount)

    override fun dispose() = Unit

    data class Revision(val scheme: EditorColorsScheme, val changes: Long)
}
