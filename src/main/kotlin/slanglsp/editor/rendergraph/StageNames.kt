package slanglsp.editor.rendergraph

import slanglsp.SlangBundle.message

/** RenderDoc uses both API-specific and canonical aliases for the same shader stage. */
internal fun stageName(stage: String): String = when (stage.lowercase().filter { it.isLetterOrDigit() }) {
    "vertex" -> message("graph.stage.vertex")
    "pixel", "fragment" -> message("graph.stage.fragment")
    "geometry" -> message("graph.stage.geometry")
    "hull", "tesscontrol", "tessellationcontrol" -> message("graph.stage.hull")
    "domain", "tesseval", "tessevaluation", "tessellationevaluation" -> message("graph.stage.domain")
    "task", "amplification" -> message("graph.stage.task")
    "mesh" -> message("graph.stage.mesh")
    "compute" -> message("graph.COMPUTE")
    "raygen", "raygeneration" -> message("graph.stage.raygen")
    "miss", "raymiss" -> message("graph.stage.miss")
    "anyhit", "rayanyhit" -> message("graph.stage.anyHit")
    "closesthit", "rayclosesthit" -> message("graph.stage.closestHit")
    "intersection", "rayintersection" -> message("graph.stage.intersection")
    "callable", "raycallable" -> message("graph.stage.callable")
    else -> stage
}
