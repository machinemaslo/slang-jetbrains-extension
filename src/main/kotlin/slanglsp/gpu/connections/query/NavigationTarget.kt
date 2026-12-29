package slanglsp.gpu.connections.query

import slanglsp.gpu.model.Link

/** Only the verified route authorizes a jump. Other routes are explanatory context. */
internal class NavigationTarget(val anchor: Link, val routes: List<Link>) {
    init {
        require(anchor.verifiedDestination && anchor in routes)
        require(routes.all {
            it.target.key == anchor.target.key && it.target.fact.offset == anchor.target.fact.offset &&
                it.target.path == anchor.target.path
        })
    }

    fun retaining(current: Set<Link>) = navigationTarget(routes.filter { it in current })
}

internal fun navigationTarget(routes: List<Link>): NavigationTarget? =
    routes.firstOrNull { it.verifiedDestination }?.let { NavigationTarget(it, routes) }
