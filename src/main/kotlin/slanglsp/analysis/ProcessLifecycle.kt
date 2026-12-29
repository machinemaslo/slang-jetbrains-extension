package slanglsp.analysis

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
    val children = descendants().use { it.toList() }
    children.asReversed().forEach { it.destroyForcibly() }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    var interrupted = Thread.interrupted()
    try {
        // Give launchers such as Bubblewrap a chance to reap their worker before killing the launcher.
        if (children.isEmpty() || !waitFor(100, TimeUnit.MILLISECONDS)) {
            if (children.isEmpty()) destroyForcibly() else terminateTree()
            waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        }
        for (child in children) {
            if (child.isAlive) child.onExit().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        }
    } catch (_: InterruptedException) {
        interrupted = true
        terminateTree()
    } catch (_: TimeoutException) {
        // The whole tree shares one shutdown deadline.
    } catch (_: ExecutionException) {
        // A platform process handle can become unavailable during shutdown.
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
