package slanglsp.editor.rendergraph

import slanglsp.gpu.runtime.RuntimeFragment
import slanglsp.gpu.graph.FrameGraph
import slanglsp.gpu.graph.FrameNode
import slanglsp.gpu.graph.GraphView
import slanglsp.gpu.graph.NodeId
import slanglsp.gpu.graph.OperationKind
import slanglsp.gpu.graph.layout as layoutGraph
import slanglsp.gpu.graph.project

/** Capture-wide data survives changes to descriptor expansion and graph mode. */
internal class GraphModel(val graph: FrameGraph, val fragment: RuntimeFragment) {
    val labels = GraphLabels(graph, fragment)
    val inspections = Inspections(graph, fragment.versions)
    val preserved = graph.preserved.groupBy { it.to }
    private val retained = graph.preserved.groupBy { it.from }

    fun preservedAt(id: NodeId) = when (id) {
        is NodeId.Operation -> preserved[id].orEmpty()
        is NodeId.Version -> retained[id].orEmpty() + preserved[NodeId.Operation(id.event)].orEmpty().filter {
            it.access.resource == id.resource
        }
    }

    val previousPass = graph.nodes.values.filterIsInstance<FrameNode.Pass>()
        .filter { it.kind == OperationKind.DRAW || it.kind == OperationKind.COMPUTE }
        .groupBy { it.kind }.values.flatMap { passes ->
            passes.zipWithNext { previous, current -> current.id to previous.event }
        }.toMap()

    fun project(view: GraphView, checkCanceled: () -> Unit = {}): GraphScene =
        GraphScene(this, graph.project(view, checkCanceled), checkCanceled)
}

internal class GraphScene(
    val model: GraphModel,
    val visual: FrameGraph = model.graph,
    checkCanceled: () -> Unit = {},
) {
    val graph get() = model.graph
    val labels get() = model.labels
    val inspections get() = model.inspections
    val cards: Map<NodeId, Card>
    // Prepare both layouts off the EDT so a wheel event only switches geometry.
    val layout = layoutGraph(visual, checkCanceled)
    private val detailed = GraphGeometry(layout, 1.0)
    private val compact = GraphGeometry(layoutGraph(visual, checkCanceled, compact = true), 1.8)
    val paths get() = detailed.paths.items

    fun geometry(detail: Detail) = if (detail < Detail.PORTS) compact else detailed

    /** A collapsed descriptor's findings appear on the pass that owns it. */
    fun anchor(note: ReviewNote) = note.target.takeIf { it in cards } ?: NodeId.Operation(note.event)

    init {
        val ports = layout.routes.groupBy { it.edge.operation }
        cards = layout.boxes.mapValues { (id, box) ->
            checkCanceled()
            val inputs = mutableListOf<Port>()
            val outputs = mutableListOf<Port>()
            if (id is NodeId.Operation) {
                for ((edge, points) in ports[id].orEmpty()) {
                    if ((visual.nodes[id] as FrameNode.Pass).group(edge) != null) continue
                    val output = edge.from == id
                    val y = if (output) points.first().y else points.last().y
                    val port = Port(edge, y, labels.port(edge), labels.code.port(edge))
                    if (output) outputs.add(port) else inputs.add(port)
                }
            }
            Card(visual.nodes.getValue(id), box, visual, labels, inputs, outputs)
        }
    }
}
