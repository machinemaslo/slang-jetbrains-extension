package slanglsp.editor.rendergraph

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slanglsp.SlangBundle.message
import slanglsp.editor.actions.renderdoc.GraphViewer
import slanglsp.gpu.runtime.RuntimeIndex
import slanglsp.gpu.graph.DescriptorKey
import slanglsp.gpu.graph.GraphMode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.frameGraph
import slanglsp.renderdoc.CaptureRegistry
import slanglsp.renderdoc.TexturePreviews

/** View options live with the editor. Each published snapshot gets its own selection and child jobs. */
internal class GraphCoordinator(private val project: Project, private val path: String) {
    val editors = project.service<GraphEditors>()
    val options = MutableStateFlow(GraphView(GraphMode.SHADERS))
    private val index = project.service<RuntimeIndex>()
    var canvas: GraphCanvas? = null
        private set

    fun events() {
        index.snapshot.fragments[path]?.let { project.service<GraphViewer>().show(path, it) }
    }

    fun locate(event: Long): Boolean {
        val surface = canvas ?: return false
        val id = NodeId.Operation(event)
        if (!surface.containsCard(id)) return false
        surface.reveal(id)
        return true
    }

    fun observe(diagram: Diagram) = editors.observe {
        index.snapshots.map { it.fragments[path] }.distinctUntilChanged().collectLatest { fragment ->
            canvas = null
            diagram.toolbar.reset(fragment != null)
            diagram.status(if (fragment == null) message("graph.unavailable") else message("graph.loading"))
            if (fragment == null) return@collectLatest
            val probable = project.service<CaptureRegistry>().state.probable
            val initial = options.value
            val (scene, model) = withContext(Dispatchers.Default) {
                val check = { coroutineContext.ensureActive() }
                val graph = frameGraph(fragment.versions, probable, check)
                GraphModel(graph, fragment).project(initial, check) to ShaderReviewModel(fragment, graph)
            }
            currentCoroutineContext().ensureActive()
            if (index.snapshot.fragments[path] !== fragment) return@collectLatest
            if (scene.cards.isEmpty()) {
                diagram.status(message("graph.noEvents"))
                return@collectLatest
            }
            connect(diagram, initial, scene, model)
        }
    }

    private fun toggleGroup(id: DescriptorKey) {
        val current = options.value
        val expanded = current.expanded
        options.value = current.copy(expanded = if (id in expanded) expanded - id else expanded + id)
    }

    private suspend fun connect(
        diagram: Diagram, initial: GraphView, scene: GraphScene, model: ShaderReviewModel,
    ) = coroutineScope {
        val fragment = scene.model.fragment
        val toolbar = diagram.toolbar
        val selection = GraphSelection()
        val inspector = GraphInspector(project, path, scene.model)
        val surface = GraphCanvas(scene, toolbar::zoomChanged, inspector::select, inspector::navigate, selection)
        surface.openSource = inspector.navigation::open
        surface.showInspector = { editors.setInspectorVisible(true) }
        surface.review = model
        inspector.review = model
        surface.focusNote = inspector::refreshEvidence
        surface.thumbnails = toolbar.thumbnails
        surface.toggleGroup = ::toggleGroup
        surface.inspectGroup = { group, slot ->
            val uniform = slot?.let(group.uniforms::get)
            if (uniform != null) inspector.select(uniform.id, null) else inspector.selectGroup(group, slot)
            editors.setInspectorVisible(true)
        }
        inspector.navigation.onReveal = surface::reveal
        val source = project.service<TexturePreviews>()
        val session = InspectionSession(this, source, path, fragment.digest)
        val report = inspector.attach(session, surface)
        report.reviewMatches = { notes ->
            if (index.snapshot.fragments[path] === fragment) {
                model.updateMatches(notes)
                surface.refreshFindings()
                toolbar.refresh()
            }
        }
        canvas = surface
        diagram.display(surface, inspector, report)
        launch { projectViews(initial, scene, surface) }
        GraphPreviews(source, path, scene, surface, inspector.image).observe()
    }

    private suspend fun projectViews(initial: GraphView, scene: GraphScene, surface: GraphCanvas) {
        options.dropWhile { it == initial }.collectLatest { requested ->
            val next = if (requested == initial) scene else withContext(Dispatchers.Default) {
                scene.model.project(requested) { coroutineContext.ensureActive() }
            }
            currentCoroutineContext().ensureActive()
            if (options.value == requested && index.snapshot.fragments[path] === scene.model.fragment) {
                surface.relayout(next)
            }
        }
    }
}
