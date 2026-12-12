package slanglsp.editor.inspections.packing

import com.intellij.openapi.progress.ProgressManager
import java.util.IdentityHashMap

/** Snapshot-local identities. Only colliding declarations require walking the import graph. */
internal class PackingSymbols(files: Collection<PackingFile>, private val graph: PackingGraph?) {
    private val declarations = mutableMapOf<String, MutableList<PackingFile>>()
    private val visible = mutableMapOf<PackingFile, Set<PackingFile>>()
    private val keys = IdentityHashMap<Record, String>()
    val records = mutableMapOf<String, Record>()
    val aliases = mutableMapOf<String, MemberType>()
    val positional = mutableSetOf<String>()

    init {
        for (file in files) {
            for (name in file.names) declarations.getOrPut(name) { mutableListOf() }.add(file)
        }
        val initializers = files.flatMapTo(hashSetOf()) { it.positional }
        for (file in files) {
            ProgressManager.checkCanceled()
            for (name in file.names) {
                if (file.contextualInitializer || graph?.contextualFiles?.contains(file) == true ||
                    name.substringAfterLast("::") in initializers || name in initializers
                ) {
                    positional.add(identity(file, name))
                }
            }
            for (record in file.records) {
                val key = identity(file, record.qualified)
                keys[record] = key
                if (key == unresolved) continue
                val scope = record.qualified.substringBeforeLast("::", "")
                val members = record.members.map { member ->
                    val type = bind(file, scope, member.type)
                    if (type === member.type) member else member.copy(type = type)
                }
                records[key] = record.copy(members = members)
            }
            for ((name, type) in file.aliases) {
                val key = identity(file, name)
                if (key != unresolved) aliases[key] = bind(file, name.substringBeforeLast("::", ""), type)
            }
        }
    }

    fun key(record: Record): String = keys.getValue(record)

    private fun identity(file: PackingFile, name: String): String {
        val owners = declarations.getValue(name)
        if (owners.size == 1) return name
        val index = owners.indexOf(file)
        if (index < 0 || owners.lastIndexOf(file) != index) return unresolved
        return "$index:$name"
    }

    private fun bind(file: PackingFile, scope: String, type: MemberType): MemberType {
        val bound = resolve(file, scope, type.name)
        return if (bound == type.name) type else type.copy(name = bound)
    }

    fun resolve(file: PackingFile, scope: String, name: String): String {
        var namespace = scope
        while (namespace.isNotEmpty()) {
            val candidate = qualify(namespace, name)
            if (candidate in declarations) return lookup(file, candidate)
            namespace = namespace.substringBeforeLast("::", "")
        }
        var found: String? = if (name in declarations) lookup(file, name) else null
        for (imported in file.using) {
            val candidate = qualify(imported, name)
            if (candidate !in declarations) continue
            if (found != null) return unresolved
            found = lookup(file, candidate)
        }
        return found ?: name
    }

    private fun lookup(file: PackingFile, name: String): String {
        val owners = declarations.getValue(name)
        if (owners.size == 1) return name
        if (graph == null) return unresolved
        val scope = visible.getOrPut(file) { graph.visibleFrom(file) }
        val owner = owners.singleOrNull { it in scope } ?: return unresolved
        return identity(owner, name)
    }
}

private const val unresolved = "<ambiguous>"
