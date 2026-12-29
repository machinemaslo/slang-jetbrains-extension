package slanglsp.renderdoc

import com.google.gson.Gson
import java.lang.management.ManagementFactory
import kotlin.math.ceil

private val json = Gson()

internal fun metric(name: String, vararg fields: Pair<String, Any?>) {
    val values = mapOf(
        "name" to name,
        "run" to System.getenv("SLANG_GPU_VALIDATION_RUN"),
        "jdk" to Runtime.version().toString(),
        "os" to System.getProperty("os.name"),
        "arch" to System.getProperty("os.arch"),
        "heapLimit" to Runtime.getRuntime().maxMemory(),
    ) + fields
    println("GPU_METRIC ${json.toJson(values)}")
}

internal fun timings(name: String, samples: LongArray, budgetNs: Long, checkStalls: Boolean = false): Long {
    val sorted = samples.sorted()
    fun percentile(p: Double) = sorted[ceil(p * sorted.size).toInt() - 1]
    val p95 = percentile(0.95)
    metric(name, "samples" to sorted.size, "medianNs" to percentile(0.5), "p95Ns" to p95,
        "p99Ns" to percentile(0.99), "maxNs" to sorted.last(), "budgetNs" to budgetNs)
    check(p95 <= budgetNs) { "$name p95: $p95 ns exceeds $budgetNs ns" }
    if (checkStalls) check(sorted.last() < 100_000_000L) { "$name blocked the EDT for ${sorted.last()} ns" }
    return p95
}

internal fun allocatedBytes(): Long? {
    val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return null
    return if (bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled) bean.currentThreadAllocatedBytes else null
}
