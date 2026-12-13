package slanglsp.gpu

import com.intellij.openapi.progress.ProgressManager

/** Ordered, per-capture resource versions. Reject the entire trace on malformed or incomplete rows. */
internal fun traceFacts(text: CharSequence): List<Fact> {
    val lines = text.lineSequence().iterator()
    if (!lines.hasNext() || lines.next() != "slang-gpu-v1") return emptyList()
    val facts = mutableListOf<Fact>()
    for (line in lines) {
        ProgressManager.checkCanceled()
        if (line.isEmpty()) continue
        val columns = line.split('\t', limit = 8)
        if (columns.size != 7 || columns.any { it.isBlank() || it.length > 1024 }) return emptyList()
        val (op, resource, path, entry, hash) = columns
        val kind = when (op) {
            "store" -> Kind.STORE
            "sample" -> Kind.SAMPLE
            else -> return emptyList()
        }
        val set = columns[5].toIntOrNull() ?: return emptyList()
        val slot = columns[6].toIntOrNull() ?: return emptyList()
        val validSet = if (kind == Kind.STORE) set == -1 else set >= 0
        if (slot < 0 || !validSet || hash.length != 64 || hash.any { it !in "0123456789abcdef" }) return emptyList()
        facts.add(Fact(kind, resource, slot, set, "$path#$entry", digest = hash))
    }
    return facts
}

internal data class Endpoint(val path: String, val fact: Fact)
internal data class Link(
    val source: Fact,
    val target: Endpoint,
    val view: String,
    val verified: Boolean,
    val runtime: RuntimeDetail? = null,
)

private data class ShaderKey(val path: String, val digest: String, val set: Int, val slot: Int)

/** Materialized both ways; no scan of unrelated shaders on a navigation request. */
internal class ResourceGraph(files: Map<String, List<Fact>>) {
    private val edges = hashMapOf<String, MutableMap<Int, MutableSet<Link>>>()

    fun targets(path: String): Map<Int, Set<Link>> = edges[path].orEmpty()

    init {
        val shaders = hashMapOf<ShaderKey, Endpoint?>()
        val outputs = hashMapOf<String, MutableList<Endpoint>>()
        val inputs = hashMapOf<String, MutableList<Endpoint>>()
        val host = mutableSetOf<Fact>()
        for ((path, facts) in files) {
            ProgressManager.checkCanceled()
            if (facts.firstOrNull()?.kind in traceKinds) continue
            val stem = path.substringAfterLast('/').substringBefore('.').lowercase()
            for (fact in facts) {
                when (fact.kind) {
                    Kind.OUTPUT, Kind.INPUT -> {
                        val endpoint = Endpoint(path, fact)
                        val key = ShaderKey("$path#${fact.owner}", fact.digest, fact.set, fact.slot)
                        shaders[key] = if (key in shaders) null else endpoint
                        val byName = if (fact.kind == Kind.OUTPUT) outputs else inputs
                        byName.getOrPut(stem) { mutableListOf() }.add(endpoint)
                    }
                    Kind.STORE, Kind.SAMPLE -> Unit
                    else -> host.add(fact)
                }
            }
        }
        for ((path, facts) in files) {
            if (facts.firstOrNull()?.kind !in traceKinds) continue
            val prefix = path.substring(0, path.lastIndexOf('/') + 1)
            val stores = facts.asSequence().filter { it.kind == Kind.STORE }.groupingBy { it.name }.eachCount()
            val writers = hashMapOf<String, Endpoint?>()
            for (row in facts) {
                ProgressManager.checkCanceled()
                if (stores[row.name] != 1) continue
                val endpoint = shaders[ShaderKey(prefix + row.owner, row.digest, row.set, row.slot)]
                if (row.kind == Kind.STORE) {
                    writers[row.name] = endpoint
                } else {
                    val producer = writers[row.name] ?: continue
                    if (endpoint != null) connect(producer, endpoint, row.name, true)
                }
            }
        }
        if (host.isNotEmpty() && outputs.isNotEmpty() && inputs.isNotEmpty()) infer(host, outputs, inputs)
    }

    private fun infer(host: Set<Fact>, outputs: Map<String, List<Endpoint>>, inputs: Map<String, List<Endpoint>>) {
        val byKind = host.groupBy(Fact::kind)
        val locations = byKind[Kind.LOCATION].orEmpty().groupBy(Fact::slot)
        val attachments = byKind[Kind.ATTACHMENT].orEmpty().groupBy(Fact::slot)
        val writes = byKind[Kind.WRITE].orEmpty().groupBy(Fact::name)
        val sets = byKind[Kind.SET].orEmpty().groupBy(Fact::name)
        val consumers = inputs.mapValues { (_, entries) -> entries.groupBy { it.fact.set to it.fact.slot } }
        val counts = byKind[Kind.PIPELINE].orEmpty().groupBy { it.name.substringAfterLast("::").lowercase() }
        val producers = mutableMapOf<Int, MutableSet<Endpoint>>()
        for ((shader, pipelines) in counts) {
            val pipeline = pipelines.singleOrNull() ?: continue
            for (output in outputs[shader].orEmpty()) {
                ProgressManager.checkCanceled()
                val location = output.fact.slot
                if (location >= pipeline.slot) continue
                val attachment = locations[location]?.singleOrNull()?.set ?: continue
                producers.getOrPut(attachment) { mutableSetOf() }.add(output)
            }
        }
        val views = byKind[Kind.ATTACHMENT].orEmpty().groupBy(Fact::name)
        val destinations = byKind[Kind.WRITE].orEmpty().groupBy { it.owner to it.slot }
        for ((attachment, candidates) in producers) {
            val producer = candidates.singleOrNull() ?: continue
            for (field in attachments[attachment].orEmpty()) {
                ProgressManager.checkCanceled()
                val view = field.name
                if (views[view]?.size != 1) continue
                for (write in writes[view].orEmpty()) {
                    if (destinations[write.owner to write.slot]?.size != 1) continue
                    val set = sets[write.owner]?.singleOrNull() ?: continue
                    val shader = set.owner.substringAfterLast("::").lowercase()
                    val consumer = consumers[shader]?.get(set.slot to write.slot)?.singleOrNull() ?: continue
                    if (targets(consumer.path)[consumer.fact.offset].orEmpty().none { it.verified }) {
                        connect(producer, consumer, view, false)
                    }
                }
            }
        }
    }

    private fun connect(output: Endpoint, input: Endpoint, view: String, verified: Boolean) {
        fun add(source: Endpoint, target: Endpoint) {
            edges.getOrPut(source.path) { hashMapOf() }
                .getOrPut(source.fact.offset) { linkedSetOf() }.add(Link(source.fact, target, view, verified))
        }
        add(output, input)
        add(input, output)
    }
}

private val traceKinds = setOf(Kind.STORE, Kind.SAMPLE)
