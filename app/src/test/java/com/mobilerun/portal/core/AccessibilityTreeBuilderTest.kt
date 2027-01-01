package com.mobilerun.portal.core

import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.mobilerun.portal.model.PhoneState
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccessibilityTreeBuilderTest {

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any<Throwable>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun buildFullAccessibilityTreeJson_skipsSelfRecursiveNode() {
        val root = node("root")
        configureNode(root, children = listOf(root))

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(root)

        assertNotNull(json)
        assertEquals(0, json!!.getJSONArray("children").length())
    }

    @Test
    fun buildFullAccessibilityTreeJson_cutsOffOverlyDeepTrees() {
        val nodes = (0..AccessibilityTraversalGuard.MAX_ACCESSIBILITY_TREE_DEPTH + 2)
            .map { node("node-$it") }
        nodes.forEachIndexed { index, node ->
            configureNode(
                node,
                viewId = "node-$index",
                children = nodes.getOrNull(index + 1)?.let { listOf(it) } ?: emptyList(),
            )
        }

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(nodes.first())

        assertNotNull(json)
        assertTrue(treeDepth(json!!) <= AccessibilityTraversalGuard.MAX_ACCESSIBILITY_TREE_DEPTH)
    }

    @Test
    fun buildFullAccessibilityTreeJson_preservesLongRepeatedSyntheticKeyChains() {
        val nodes = (0..12).map { node("repeated-$it") }
        nodes.forEachIndexed { index, node ->
            configureNode(node, viewId = "same", children = nodes.getOrNull(index + 1)?.let { listOf(it) } ?: emptyList())
        }

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(nodes.first())

        assertNotNull(json)
        assertEquals(12, treeDepth(json!!))
    }

    @Test
    fun buildFullAccessibilityTreeJson_preservesRepeatedSiblingKeys() {
        val childOne = node("child")
        val childTwo = node("child")
        val root = node("root")
        configureNode(childOne, viewId = "same", text = "same")
        configureNode(childTwo, viewId = "same", text = "same")
        configureNode(root, children = listOf(childOne, childTwo))

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(root)

        assertNotNull(json)
        assertEquals(2, json!!.getJSONArray("children").length())
    }

    @Test
    fun buildFullAccessibilityTreeJson_doesNotRecycleActiveAncestorCycleChild() {
        val root = node("root")
        val child = node("child")
        var rootRecycled = false
        configureNode(root, viewId = "root", children = listOf(child))
        configureNode(child, viewId = "child", children = listOf(root))
        every { root.recycle() } answers {
            rootRecycled = true
        }
        every { root.viewIdResourceName } answers {
            if (rootRecycled) throw RuntimeException("root was recycled early") else "root"
        }

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(root)

        assertNotNull(json)
        assertEquals("root", json!!.getString("resourceId"))
        assertEquals(1, json.getJSONArray("children").length())
        assertEquals(0, json.getJSONArray("children").getJSONObject(0).getJSONArray("children").length())
        verify(exactly = 1) { root.recycle() }
    }

    @Test
    fun buildFullAccessibilityTreeJson_mapsNonFiniteRangeValuesToJsonNull() {
        val root = node("root")
        val range = mockk<AccessibilityNodeInfo.RangeInfo>()
        configureNode(root)
        every { range.type } returns AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT
        every { range.min } returns Float.NEGATIVE_INFINITY
        every { range.max } returns Float.POSITIVE_INFINITY
        every { range.current } returns Float.NaN
        every { root.rangeInfo } returns range

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(root)

        assertNotNull(json)
        val rangeJson = JSONObject(json!!.toString()).getJSONObject("rangeInfo")
        assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, rangeJson.getInt("type"))
        assertTrue(rangeJson.isNull("min"))
        assertTrue(rangeJson.isNull("max"))
        assertTrue(rangeJson.isNull("current"))
    }

    @Test
    fun buildFullAccessibilityTreeJson_preservesFiniteRangeValues() {
        val root = node("root")
        val range = mockk<AccessibilityNodeInfo.RangeInfo>()
        configureNode(root)
        every { range.type } returns AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT
        every { range.min } returns -10.5f
        every { range.max } returns 42.25f
        every { range.current } returns 7.5f
        every { root.rangeInfo } returns range

        val json = AccessibilityTreeBuilder.buildFullAccessibilityTreeJson(root)

        assertNotNull(json)
        val rangeJson = JSONObject(json!!.toString()).getJSONObject("rangeInfo")
        assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, rangeJson.getInt("type"))
        assertEquals(-10.5, rangeJson.getDouble("min"), 0.0)
        assertEquals(42.25, rangeJson.getDouble("max"), 0.0)
        assertEquals(7.5, rangeJson.getDouble("current"), 0.0)
    }

    @Test
    fun compactStateReturnsCollectedNodesWithoutFullMetadataOrExtraChildReads() {
        val root = node("root")
        val first = node("first")
        val second = node("second")
        configureNode(first, text = "first")
        configureNode(second, text = "second")
        configureNode(root, children = listOf(first, second))
        val budget = StateReadBudget(compact = true, maxVisits = 2)
        assertTrue(budget.reserve(0))
        val tree = AccessibilityTreeBuilder.buildStateTree(root, null, budget)!!
        val compact = CompactState.compact(JSONObject().put("a11y_tree", tree), budget)
        assertEquals(1, compact.getJSONArray("nodes").length())
        assertEquals("first", compact.getJSONArray("nodes").getJSONObject(0).getString("t"))
        assertEquals("node_limit", budget.partialReason)
        verify(exactly = 0) { root.getChild(1) }
        verify(exactly = 0) { first.labelFor }
        verify(exactly = 0) { first.extras }
        verify(exactly = 1) { first.recycle() }
        verify(exactly = 1) { root.recycle() }
    }

    @Test
    fun regionPrunesOutsideBranchBeforeReadingChildrenOrTextAndKeepsCrossingBounds() {
        for (compact in listOf(true, false)) {
            val root = node("root")
            val inside = node("inside")
            val outside = node("outside")
            val crossing = node("crossing")
            configureNode(inside, text = "inside", rect = verticalBounds(20, 40))
            configureNode(outside, text = "outside", rect = verticalBounds(60, 90), children = listOf(node("hidden")))
            configureNode(crossing, text = "crossing", rect = verticalBounds(50, 70))
            configureNode(root, rect = verticalBounds(0, 100), children = listOf(outside, inside, crossing))
            val budget = StateReadBudget(compact, region = StateRegion(0, 20, 100, 60))
            assertTrue(budget.reserve(0))
            val tree = AccessibilityTreeBuilder.buildStateTree(root, null, budget)!!
            val children = tree.getJSONArray("children")
            assertEquals(2, children.length())
            assertEquals("inside", children.getJSONObject(0).getString("text"))
            assertEquals("crossing", children.getJSONObject(1).getString("text"))
            assertEquals(70, children.getJSONObject(1).getJSONObject("boundsInScreen").getInt("bottom"))
            assertNull(budget.partialReason)
            assertEquals(4, budget.visits)
            verify(exactly = 0) { outside.childCount }
            verify(exactly = 0) { outside.getChild(any()) }
            verify(exactly = 0) { outside.text }
            verify(exactly = 1) { outside.recycle() }
        }
    }

    @Test
    fun prunedChildStillConsumesVisitAndCannotBypassTheBudget() {
        val root = node("root")
        val outside = node("outside")
        configureNode(root, rect = verticalBounds(0, 100), children = listOf(outside, node("later")))
        configureNode(outside, rect = verticalBounds(0, 20))
        val budget = StateReadBudget(true, maxVisits = 2, region = StateRegion(0, 20, 100, 60))
        assertTrue(budget.reserve(0))
        val tree = AccessibilityTreeBuilder.buildStateTree(root, null, budget)!!
        assertEquals(0, tree.getJSONArray("children").length())
        assertEquals("node_limit", budget.partialReason)
        assertEquals(2, budget.visits)
        verify(exactly = 0) { root.getChild(1) }
    }

    @Test
    fun regionDoesNotLeakOutOfBoundsFocusedTextThroughPhoneState() {
        val input = node("input")
        configureNode(input, text = "private", rect = verticalBounds(60, 100))
        val phone = PhoneState(input, true, "app", "App", true, "Chat")
        val header = StateRegion(0, 0, 100, 60).restrictFocus(phone)
        assertNull(header.focusedElement)
        assertTrue(header.keyboardVisible)
        assertTrue(!JsonBuilders.phoneStateToJson(header).toString().contains("private"))
        verify(exactly = 0) { input.text }
        val footer = StateRegion(0, 60, 100, 100).restrictFocus(phone)
        assertEquals(input, footer.focusedElement)
        assertEquals("private", JsonBuilders.phoneStateToJson(footer).getJSONObject("focusedElement").getString("text"))
    }

    // Android's mockable JVM jar does not populate fields in the Rect constructor.
    private fun verticalBounds(start: Int, end: Int) = Rect().apply {
        left = 0
        top = start
        right = 100
        bottom = end
    }

    @Test
    fun slowChildIsRecycledAndStopsBeforeNextBinderCall() {
        var now = 0L
        val root = node("root")
        val slow = node("slow")
        configureNode(root, text = "root", children = listOf(slow, node("other")))
        configureNode(slow)
        every { root.getChild(0) } answers { now += 2_500; slow }
        val budget = StateReadBudget(compact = true, nowMs = { now })
        assertTrue(budget.reserve(0))
        val tree = AccessibilityTreeBuilder.buildStateTree(root, null, budget)!!
        assertEquals("root", tree.getString("text"))
        assertEquals("tree_timeout", budget.partialReason)
        verify(exactly = 0) { root.getChild(1) }
        verify(exactly = 1) { slow.recycle() }
        verify(exactly = 1) { root.recycle() }
    }

    private fun node(name: String): AccessibilityNodeInfo {
        return mockk(name = name, relaxed = true)
    }

    private fun configureNode(
        node: AccessibilityNodeInfo,
        viewId: String = "id",
        text: String? = null,
        rect: Rect = Rect(0, 0, 100, 100),
        children: List<AccessibilityNodeInfo> = emptyList()
    ) {
        every { node.getBoundsInScreen(any()) } answers {
            firstArg<Rect>().copyFrom(rect)
        }
        every { node.getBoundsInParent(any()) } answers {
            firstArg<Rect>().copyFrom(rect)
        }
        every { node.packageName } returns "com.example"
        every { node.className } returns "android.widget.TextView"
        every { node.viewIdResourceName } returns viewId
        every { node.text } returns text
        every { node.contentDescription } returns null
        every { node.hintText } returns null
        every { node.error } returns null
        every { node.childCount } returns children.size
        every { node.getChild(any()) } returns null
        children.forEachIndexed { index, child ->
            every { node.getChild(index) } returns child
        }
        every { node.actionList } returns emptyList()
        every { node.rangeInfo } returns null
        every { node.collectionInfo } returns null
        every { node.collectionItemInfo } returns null
        every { node.extras } returns null as Bundle?
        every { node.labelFor } returns null
        every { node.labeledBy } returns null
        every { node.traversalBefore } returns null
        every { node.traversalAfter } returns null
        every { node.recycle() } just Runs
    }

    private fun Rect.copyFrom(other: Rect) {
        left = other.left
        top = other.top
        right = other.right
        bottom = other.bottom
    }

    private fun treeDepth(json: JSONObject): Int {
        var depth = 0
        var current = json
        while (current.getJSONArray("children").length() > 0) {
            depth++
            current = current.getJSONArray("children").getJSONObject(0)
        }
        return depth
    }
}
