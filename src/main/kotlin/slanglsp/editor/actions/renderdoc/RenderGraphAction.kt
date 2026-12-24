package slanglsp.editor.actions.renderdoc

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.rendergraph.GraphEditors
import slanglsp.editor.rendergraph.InspectorNavigation
import slanglsp.editor.rendergraph.SourceJump
import slanglsp.editor.rendergraph.entryJump
import slanglsp.editor.rendergraph.stageName
import slanglsp.gpu.model.Confidence
import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.runtime.entryName
import slanglsp.renderdoc.CaptureRegistry

internal class RenderGraphAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        project.service<GraphEditors>().show()
    }
}

private class Node(label: String, val jump: Long? = null, val source: SourceJump? = null) : DefaultMutableTreeNode(label)

@Service(Service.Level.PROJECT)
internal class GraphViewer(private val project: Project, private val scope: CoroutineScope) {
    fun show(path: String, fragment: RuntimeFragment) {
        scope.launch(Dispatchers.Default) {
            val root = Node(path)
            val graph = fragment.versions
            val frame = fragment.frame
            val passes = frame.events.associate { event ->
                val type = event.flags.joinToString().ifEmpty { event.accesses.firstOrNull()?.evidence.orEmpty() }
                val node = Node("#${event.id}  $type  ${event.pipeline}")
                root.add(node)
                for (id in event.shaders) {
                    val shader = frame.shaders[id] ?: continue
                    val jump = fragment.entryJump(id)
                    val label = jump?.label ?: "${stageName(shader.stage)} · ${shader.entryName}"
                    node.add(Node(label, source = jump))
                }
                for ((resource, mode, _, view) in event.accesses) {
                    val lifetime = fragment.events.getValue(resource)
                    val range = "#${lifetime.first().id}–#${lifetime.last().id}"
                    node.add(Node("$mode  $resource  $view  [$range]"))
                }
                event.id to node
            }
            val probable = project.service<CaptureRegistry>().state.probable
            for ((_, version, consumer, confidence, current) in graph.connections) {
                if (!current || confidence == Confidence.UNKNOWN) continue
                if (!probable && confidence != Confidence.VERIFIED) continue
                var from = version.writer?.event ?: continue
                val label = "${version.resource} · $confidence"
                for (to in version.copies + consumer.event) {
                    passes[from]?.add(Node("→ #$to  $label", jump = to))
                    passes[to]?.add(Node("← #$from  $label", jump = from))
                    from = to
                }
            }
            withContext(Dispatchers.EDT) {
                if (project.service<RuntimeIndex>().snapshot.fragments[path] !== fragment) return@withContext
                val navigation = InspectorNavigation(project, path, fragment)
                object : DialogWrapper(project) {
                    init {
                        title = message("action.Slang.RenderGraph.text")
                        init()
                    }

                    override fun createActions() = arrayOf(cancelAction)

                    override fun createCenterPanel() = JBScrollPane(Tree(root).apply {
                        addMouseListener(object : MouseAdapter() {
                            override fun mouseClicked(e: MouseEvent) {
                                if (e.clickCount != 2) return
                                val node = lastSelectedPathComponent as? Node ?: return
                                passes[node.jump]?.let {
                                    val target = TreePath(it.path)
                                    expandPath(target)
                                    selectionPath = target
                                    scrollPathToVisible(target)
                                }
                                val descriptor = node.source?.let(navigation::descriptor) ?: return
                                close(OK_EXIT_CODE)
                                descriptor.navigate(true)
                            }
                        })
                    }).apply { preferredSize = JBUI.size(800, 540) }
                }.show()
            }
        }
    }
}
