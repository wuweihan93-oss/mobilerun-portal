package com.mobilerun.portal.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactStateTest {
    private fun fullState(): JSONObject = JSONObject(
        """
        {
          "a11y_tree": {
            "text": "", "contentDescription": "", "isClickable": false,
            "boundsInScreen": {"left":0,"top":0,"right":1200,"bottom":2670},
            "className": "android.widget.FrameLayout", "resourceId": "root",
            "children": [
              {"text": "陈文", "contentDescription": "", "isClickable": true,
               "boundsInScreen": {"left":114,"top":157,"right":267,"bottom":226},
               "children": []},
              {"text": "", "contentDescription": "发送", "isClickable": true,
               "boundsInScreen": {"left":936,"top":2334,"right":1152,"bottom":2460},
               "children": [
                 {"text": "  nested  ", "isClickable": false,
                  "boundsInScreen": {"left":1,"top":2,"right":3,"bottom":4},
                  "children": []}
               ]},
              {"text": "", "contentDescription": "", "isClickable": true,
               "resourceId": "com.tencent.mobileqq:id/ivTitleBtnRight",
               "boundsInScreen": {"left":0,"top":0,"right":10,"bottom":10},
               "children": []},
              {"text": "", "contentDescription": "", "isClickable": false,
               "boundsInScreen": {"left":0,"top":0,"right":5,"bottom":5},
               "children": []}
            ]
          },
          "phone_state": {
            "packageName": "com.tencent.mobileqq",
            "activityName": "com.tencent.mobileqq.activity.ChatActivity",
            "currentApp": "QQ", "keyboardVisible": true, "isEditable": true,
            "focusedElement": {"text": "你好", "className": "EditText", "resourceId": "input"}
          },
          "device_context": {"width": 1200},
          "cacheSeq": 45, "cacheAgeMs": 33, "cacheDirty": false, "cacheCaptureMs": 120
        }
        """.trimIndent(),
    )

    @Test
    fun keepsOnlyTextNodesWithBoundsAndClickability() {
        val out = CompactState.compact(fullState())
        val nodes = out.getJSONArray("nodes")
        assertEquals(4, nodes.length())
        assertEquals("陈文", nodes.getJSONObject(0).getString("t"))
        assertTrue(nodes.getJSONObject(0).getBoolean("c"))
        assertEquals(114, nodes.getJSONObject(0).getJSONObject("b").getInt("left"))
        // contentDescription kept in d, nested children walked
        assertEquals("发送", nodes.getJSONObject(1).getString("d"))
        assertEquals("nested", nodes.getJSONObject(2).getString("t"))
        assertFalse(nodes.getJSONObject(2).has("c"))
        // textless clickable icon kept, identified by resourceId short name
        val icon = nodes.getJSONObject(3)
        assertFalse(icon.has("t"))
        assertEquals("ivTitleBtnRight", icon.getString("r"))
        assertTrue(icon.getBoolean("c"))
        assertFalse(out.has("a11y_tree"))
        assertFalse(out.has("device_context"))
    }

    @Test
    fun phoneStateSubsetAndCacheMetadataPreserved() {
        val out = CompactState.compact(fullState())
        val ps = out.getJSONObject("phone_state")
        assertEquals("com.tencent.mobileqq", ps.getString("packageName"))
        assertTrue(ps.getString("activityName").endsWith("ChatActivity"))
        assertEquals("QQ", ps.getString("currentApp"))
        assertTrue(ps.getBoolean("keyboardVisible"))
        assertEquals("你好", ps.getJSONObject("focusedElement").getString("text"))
        assertFalse(ps.has("isEditable"))
        assertEquals(45, out.getInt("cacheSeq"))
        assertEquals(33, out.getInt("cacheAgeMs"))
        assertFalse(out.getBoolean("cacheDirty"))
        assertEquals(120, out.getInt("cacheCaptureMs"))
    }

    @Test
    fun truncatesLongTextAndHandlesMissingFields() {
        val full = JSONObject(
            """{"a11y_tree":{"text":"${"x".repeat(200)}","children":[]}}""",
        )
        val out = CompactState.compact(full)
        assertEquals(80, out.getJSONArray("nodes").getJSONObject(0).getString("t").length)
        assertTrue(out.getJSONObject("phone_state").getJSONObject("focusedElement").isNull("text"))
        assertFalse(out.has("cacheSeq"))
    }

    @Test
    fun emptyTreeYieldsEmptyNodes() {
        val out = CompactState.compact(JSONObject("{}"))
        assertEquals(0, out.getJSONArray("nodes").length())
    }

    @Test
    fun boundedProjectionMarksOverflowAndDoesNotSplitEmoji() {
        val prefix = "a".repeat(79)
        val children = JSONArray()
        repeat(257) { children.put(JSONObject().put("text", prefix + "😀")) }
        val budget = StateReadBudget(compact = true)
        val full = fullState().put("a11y_tree", children)
        val out = CompactState.compact(full, budget)
        assertEquals(256, out.getJSONArray("nodes").length())
        assertEquals(prefix, out.getJSONArray("nodes").getJSONObject(0).getString("t"))
        assertEquals("compact_limit", budget.partialReason)
        assertEquals("你好", out.getJSONObject("phone_state").getJSONObject("focusedElement").getString("text"))
    }
}
