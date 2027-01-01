package com.mobilerun.portal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateReadBudgetTest {
    @Test
    fun attemptsAreSharedByRootsAndEvenNullChildren() {
        val budget = StateReadBudget(compact = true, maxVisits = 3)
        assertTrue(budget.reserve(0))
        assertTrue(budget.enterNode())
        assertTrue(budget.reserve(1)) // null child
        assertTrue(budget.reserve(0)) // second window
        assertTrue(budget.enterNode())
        assertFalse(budget.reserve(1))
        assertEquals(3, budget.visits)
        assertEquals(2, budget.nodes)
        assertEquals("node_limit", budget.partialReason)
    }

    @Test
    fun depthLimitDoesNotLoseShallowerSiblings() {
        val budget = StateReadBudget(compact = false, maxDepth = 1)
        assertTrue(budget.reserve(1))
        assertFalse(budget.reserve(2))
        assertTrue(budget.reserve(1))
        assertEquals("depth_limit", budget.partialReason)
    }

    @Test
    fun slowChildStopsTraversalBeforeNextRead() {
        var now = 10L
        val budget = StateReadBudget(compact = true, nowMs = { now })
        assertTrue(budget.reserve(1))
        now += 2_400
        assertFalse(budget.enterNode())
        assertFalse(budget.reserve(1))
        assertEquals("tree_timeout", budget.partialReason)
    }
}
