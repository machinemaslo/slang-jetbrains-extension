package slanglsp.editor.actions.renderdoc

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopupFactory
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
import slanglsp.gpu.Confidence
import slanglsp.gpu.RuntimeFragment
import slanglsp.gpu.RuntimeIndex
import slanglsp.renderdoc.CaptureRegistry

internal class RenderGraphAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.service<RuntimeIndex>()?.snapshot?.fragments?.isNotEmpty() == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val captures = project.service<RuntimeIndex>().snapshot.fragments
        JBPopupFactory.getInstance().createPopupChooserBuilder(captures.keys.sorted())
            .setTitle(event.presentation.text)
            .setItemChosenCallback { project.service<GraphViewer>().show(it, captures.getValue(it)) }
            .createPopup().showCenteredInCurrentWindow(project)
    }
}

private class Node(label: String, val jump: Long? = null, val source: String? = null) : DefaultMutableTreeNode(label)

@Service(Service.Level.PROJECT)
internal class GraphViewer(private val project: Project, private val scope: CoroutineScope) {
    fun show(path: String, fragment: RuntimeFragment) {
        scope.launch(Dispatchers.Default) {
            val root = Node(path)
            val graph = fragment.versions
            val frame = graph.capture.analysis
            val passes = frame.events.associate { event ->
                val type = event.flags.joinToString().ifEmpty { event.accesses.firstOrNull()?.evidence.orEmpty() }
                val node = Node("#${event.id}  $type  ${event.pipeline}")
                root.add(node)
                for (id in event.shaders) {
                    val shader = frame.shaders[id] ?: continue
                    val file = graph.matches[id]?.takeIf { it.current && it.confidence == Confidence.VERIFIED }?.source
                    node.add(Node("${shader.stage} · ${shader.entry}  ${file.orEmpty()}", source = file))
                }
                for (access in event.accesses) {
                    val lifetime = fragment.events.getValue(access.resource)
                    val range = "#${lifetime.first().id}–#${lifetime.last().id}"
                    node.add(Node("${access.mode}  ${access.resource}  ${access.view}  [$range]"))
                }
                event.id to node
            }
            val probable = project.service<CaptureRegistry>().state.probable
            for (edge in graph.connections) {
                if (!edge.current || edge.confidence == Confidence.UNKNOWN) continue
                if (!probable && edge.confidence != Confidence.VERIFIED) continue
                val from = edge.version.writer?.event ?: continue
                val to = edge.consumer.event
                val label = "${edge.version.resource} · ${edge.confidence}"
                val chain = listOf(from) + edge.version.copies + to
                for ((a, b) in chain.zipWithNext()) {
                    passes[a]?.add(Node("→ #$b  $label", jump = b))
                    passes[b]?.add(Node("← #$a  $label", jump = a))
                }
            }
            withContext(Dispatchers.EDT) {
                if (project.service<RuntimeIndex>().snapshot.fragments[path] !== fragment) return@withContext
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
                                val index = project.service<RuntimeIndex>()
                                if (index.snapshot.fragments[path] !== fragment) return
                                val file = index.file(node.source)?.file ?: return
                                close(OK_EXIT_CODE)
                                OpenFileDescriptor(project, file).navigate(true)
                            }
                        })
                    }).apply { preferredSize = JBUI.size(800, 540) }
                }.show()
            }
        }
    }
}
