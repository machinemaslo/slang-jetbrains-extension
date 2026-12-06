package slanglsp.editor.navigation

import com.intellij.openapi.progress.ProgressManager
import com.intellij.util.containers.Interner
import java.lang.ref.WeakReference
import java.nio.file.Path
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import slanglsp.editor.navigation.ImplementationMarkerAnalysis.Match
import slanglsp.editor.navigation.ImplementationMarkers.Direction

/** Relationships from one compiler batch, grouped by source file for direct lookup. */
internal class ConformanceGraph private constructor(val files: Map<Path, FileSites>) {
    data class Edge(val target: NavigationSite, val direction: Direction, val methodLabel: String? = null)
    data class SiteLinks(val isInterface: Boolean, val edges: List<Edge>)

    val paths: Set<Path> get() = files.keys
    fun sites(path: Path): Map<NavigationSite, SiteLinks> = files[path]?.sites.orEmpty()

    /** Order is part of the fragment's identity because it is used for navigation and gutter targets. */
    class FileSites(val sites: Map<NavigationSite, SiteLinks>) {
        private val hash = sites.entries.fold(1) { hash, entry -> 31 * hash + entry.hashCode() }

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FileSites || hash != other.hash || sites.size != other.sites.size) return false
            val entries = other.sites.entries.iterator()
            return sites.entries.all { it == entries.next() }
        }
    }

    /** Share immutable results without keeping fragments from retired graphs alive. */
    class Fragments {
        private val files = Interner.createWeakInterner<FileSites>()

        fun share(sites: FileSites): FileSites = files.intern(sites)
    }

    class Builder {
        private class MutableLinks {
            var isInterface = false
            val edges = linkedSetOf<Edge>()
        }

        private val files = mutableMapOf<Path, MutableMap<NavigationSite, MutableLinks>>()

        fun markInterface(site: NavigationSite) {
            links(site).isInterface = true
        }

        fun implementation(requirement: NavigationSite, body: TargetSite) {
            links(requirement).edges.add(Edge(body.site, Direction.IMPLEMENTATIONS, body.label))
        }

        fun requirement(body: NavigationSite, requirement: TargetSite) {
            links(body).edges.add(Edge(requirement.site, Direction.REQUIREMENTS, requirement.label))
        }

        fun parent(child: NavigationSite, parent: NavigationSite) {
            if (child == parent) return
            links(child).edges.add(Edge(parent, Direction.SUPERTYPES))
            links(parent).edges.add(Edge(child, Direction.SUBTYPES))
        }

        fun build(fragments: Fragments): ConformanceGraph = ConformanceGraph(buildMap(files.size) {
            for ((path, entries) in files) {
                val sites = buildMap(entries.size) {
                    for ((site, links) in entries) {
                        ProgressManager.checkCanceled()
                        put(site, SiteLinks(links.isInterface, java.util.List.copyOf(links.edges)))
                    }
                }
                put(path, fragments.share(FileSites(sites)))
            }
        })

        private fun links(site: NavigationSite): MutableLinks =
            files.getOrPut(site.path, ::mutableMapOf).getOrPut(site, ::MutableLinks)
    }
}

/** Each published view shares the unchanged path entries with its predecessor. */
internal class ConformanceView private constructor(
    private val batches: PersistentMap<Path, ConformanceGraph>,
    private val byPath: PersistentMap<Path, PathSites>,
) {
    constructor() : this(persistentHashMapOf(), persistentHashMapOf())

    val graphs: List<ConformanceGraph> get() = batches.toSortedMap().values.toList()

    internal class PathSites(val batches: PersistentMap<Path, ConformanceGraph.FileSites>) {
        val ordered by lazy { batches.toSortedMap().values.distinct() }
    }

    fun replace(updates: Map<Path, ConformanceGraph?>, reuseIfUnchanged: Boolean = true): ConformanceView {
        if (updates.isEmpty()) return if (reuseIfUnchanged) this else ConformanceView(batches, byPath)

        val graphs = batches.builder()
        val paths = byPath.builder()
        for ((batch, graph) in updates) {
            val previous = if (graph == null) graphs.remove(batch) else graphs.put(batch, graph)
            if (previous === graph) continue

            for (path in previous?.paths.orEmpty() + graph?.paths.orEmpty()) {
                ProgressManager.checkCanceled()
                val before = paths[path]?.batches ?: persistentHashMapOf()
                val fragment = graph?.files?.get(path)
                val after = if (fragment == null) before.removing(batch) else before.putting(batch, fragment)
                if (after.isEmpty()) paths.remove(path) else if (after !== before) paths[path] = PathSites(after)
            }
        }
        val next = graphs.build()
        return if (reuseIfUnchanged && next === batches) this else ConformanceView(next, paths.build())
    }

    fun hasSites(path: Path): Boolean = path in byPath

    class MarkerSnapshot internal constructor(sites: PathSites?, val matches: Map<Int, List<Match>>) {
        private val fragment = sites?.let(::WeakReference)

        internal fun isFor(sites: PathSites?): Boolean =
            if (sites == null) fragment == null else fragment?.get() === sites
    }

    fun markerSnapshot(path: Path, previous: MarkerSnapshot?): MarkerSnapshot {
        val sites = byPath[path]
        if (previous?.isFor(sites) == true) return previous

        return MarkerSnapshot(sites, markersFor(sites))
    }

    fun markers(path: Path): Map<Int, List<Match>> = markersFor(byPath[path])

    private fun markersFor(sites: PathSites?): Map<Int, List<Match>> {
        val bySite = mutableMapOf<NavigationSite, MutableMap<Direction, MutableSet<NavigationSite>>>()
        for (fragment in sites?.ordered.orEmpty()) {
            for ((site, links) in fragment.sites) {
                ProgressManager.checkCanceled()
                for ((target, edgeDirection) in links.edges) {
                    if (target == site) continue
                    // This batch may classify an interface differently from another batch.
                    val direction = if (edgeDirection == Direction.SUBTYPES && links.isInterface) {
                        Direction.IMPLEMENTATIONS
                    } else {
                        edgeDirection
                    }
                    bySite.getOrPut(site, ::mutableMapOf).getOrPut(direction, ::linkedSetOf).add(target)
                }
            }
        }
        val offsets = mutableMapOf<Int, MutableList<Match>>()
        for ((site, directions) in bySite) {
            val matches = offsets.getOrPut(site.offset, ::mutableListOf)
            for ((direction, targets) in directions) {
                matches.add(Match(site, direction, targets))
            }
        }
        return offsets
    }

    operator fun contains(site: NavigationSite): Boolean = links(site).any()

    fun isInterface(site: NavigationSite): Boolean = links(site).any { it.isInterface }

    fun methods(site: NavigationSite): Sequence<TargetSite> =
        edges(site).mapNotNull { edge -> edge.methodLabel?.let { TargetSite(edge.target, it) } }.distinct()

    fun parents(site: NavigationSite): Sequence<NavigationSite> =
        edges(site).filter { it.direction == Direction.SUPERTYPES }.map(ConformanceGraph.Edge::target).distinct()

    fun children(site: NavigationSite): Sequence<NavigationSite> =
        edges(site).filter { it.direction == Direction.SUBTYPES }.map(ConformanceGraph.Edge::target).distinct()

    private fun links(site: NavigationSite): Sequence<ConformanceGraph.SiteLinks> =
        byPath[site.path]?.ordered.orEmpty().asSequence().mapNotNull { it.sites[site] }

    private fun edges(site: NavigationSite): Sequence<ConformanceGraph.Edge> =
        links(site).flatMap { it.edges.asSequence() }
}
