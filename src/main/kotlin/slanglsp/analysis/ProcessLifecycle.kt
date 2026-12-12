package slanglsp.analysis

import java.util.concurrent.TimeUnit

/** Snapshot descendants before stopping the parent, which can detach them. Never wait on the EDT. */
internal fun Process.terminateTree() {
    if (!isAlive) return
    val children = descendants().use { it.toList() }
    destroyForcibly()
    children.asReversed().forEach { it.destroyForcibly() }
}

/** Blocking workers must release their working files before temporary directory cleanup. */
internal fun Process.terminateTreeAndWait() {
    if (!isAlive) return
    terminateTree()
    try {
        waitFor(2, TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}
