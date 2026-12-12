package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.io.FileUtil

/** Source dependencies are shared by every layout and both inspection modes. */
internal class PackingGraph(sources: Map<String, PackingFile>) {
    private val dependencies = mutableMapOf<PackingFile, Set<PackingFile>>()
    private val ambiguous = mutableSetOf<PackingFile>()
    val contextualFiles = mutableSetOf<PackingFile>()

    init {
        val byName = sources.keys.groupBy { it.substringAfterLast('/') }
        for ((path, file) in sources) {
            ProgressManager.checkCanceled()
            val directory = path.substringBeforeLast('/', "")
            val edges = mutableSetOf<PackingFile>()
            for (lookup in file.dependencies) {
                for (name in lookup) {
                    val relative = FileUtil.toCanonicalPath("$directory/$name")
                    val local = sources[relative]
                    if (local != null) {
                        edges.add(local)
                        continue
                    }
                    val matches = byName[name.substringAfterLast('/')].orEmpty().filter {
                        it.endsWith("/$name") || it == name
                    }
                    for (match in matches) {
                        val candidate = sources.getValue(match)
                        if (matches.size > 1) ambiguous.add(candidate)
                        edges.add(candidate)
                    }
                }
            }
            dependencies[file] = edges
        }

        // A bare list passed to a call has no type spelling. Keep the warning, but don't
        // offer to reorder types visible at that site, including types behind imports.
        val pending = ArrayDeque(sources.values.filter { it.contextualInitializer })
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val file = pending.removeFirst()
            if (!contextualFiles.add(file)) continue
            pending.addAll(dependencies[file].orEmpty())
        }
    }

    fun visibleFrom(source: PackingFile): Set<PackingFile> = buildSet {
        val pending = ArrayDeque<PackingFile>()
        pending.add(source)
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val file = pending.removeFirst()
            if (add(file)) pending.addAll(dependencies[file].orEmpty())
        }
    }

    /** A monotone union handles diamonds, cycles, and shared modules built for several targets. */
    fun propagate(seeds: Map<PackingFile, PackingDefaults>): Map<PackingFile, PackingDefaults> {
        val result = seeds.toMutableMap()
        for (file in ambiguous) result[file] = PackingDefaults(setOf(PackingTarget.AUTO), null)
        val pending = ArrayDeque(result.keys)
        while (pending.isNotEmpty()) {
            ProgressManager.checkCanceled()
            val file = pending.removeFirst()
            val defaults = result.getValue(file)
            for (dependency in dependencies[file].orEmpty()) {
                val old = result[dependency]
                val merged = old?.merge(defaults) ?: defaults
                if (old == merged) continue
                result[dependency] = merged
                pending.add(dependency)
            }
        }
        return result
    }
}
