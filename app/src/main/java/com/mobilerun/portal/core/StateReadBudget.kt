package com.mobilerun.portal.core

/**
 * One budget for all windows in a state capture. Check BEFORE getChild: missing,
 * cyclic and filtered children still cost a Binder call. A blocked call cannot
 * be interrupted, so StateCache also bounds the caller's wait independently.
 */
internal class StateReadBudget(
    val compact: Boolean,
    private val maxVisits: Int = 1_024,
    private val maxDepth: Int = 48,
    val region: StateRegion? = null,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    companion object {
        const val BUILD_MS = 3_000L
        private const val TREE_MS = 2_400L // leave time for phone state and encoding
    }

    private val start = nowMs()
    val elapsedMs: Long get() = nowMs() - start

    private var stageStart = 0L
    private val timings = StringBuilder()
    @Volatile var stage = "roots"
        set(value) {
            val end = elapsedMs
            timings.append(" ${field}Ms=${end - stageStart}")
            stageStart = end
            field = value
        }
    @Volatile var visits = 0
        private set
    @Volatile var nodes = 0
        private set
    var partialReason: String? = null
        private set

    // The timeout thread only reads the volatile counters and stage.
    fun progress(): String = "layer=$stage nodes=$nodes visits=$visits elapsedMs=$elapsedMs"
    fun completedTimings(): String = timings.toString()

    fun reserve(depth: Int): Boolean {
        when {
            elapsedMs >= TREE_MS -> partialReason = "tree_timeout"
            visits >= maxVisits -> partialReason = "node_limit"
            depth > maxDepth -> partialReason = "depth_limit"
            else -> {
                visits++
                return true
            }
        }
        return false
    }

    fun treeExpired(): Boolean {
        if (elapsedMs < TREE_MS) return false
        partialReason = "tree_timeout"
        return true
    }

    fun enterNode(): Boolean {
        nodes++
        return !treeExpired()
    }

    fun markPartial(reason: String) {
        if (partialReason == null) partialReason = reason
    }
}
