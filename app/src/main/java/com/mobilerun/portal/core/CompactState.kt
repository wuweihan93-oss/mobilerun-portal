package com.mobilerun.portal.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Compact state payload (fork addition, 2026-12-31).
 *
 * The full state response is 51-165KB; on a mobile uplink (~50KB/s
 * observed) transfer alone costs 3-5s even when the cache snapshot is
 * milliseconds old. `state` with {"compact": true} returns only the
 * nodes shark needs; the default full response is unchanged.
 *
 * Kept nodes: any node with text/contentDescription, PLUS clickable
 * nodes without text (icon buttons are identified by
 * contentDescription / resourceId / position). Node shape, empty/false
 * fields omitted to save bytes:
 *   {t: text (<=80 chars), d: contentDescription (if differs from t),
 *    r: resourceId short name (after '/'), b: boundsInScreen,
 *    c: isClickable, e: isEditable, f: isFocused}
 * Top level: {nodes, phone_state:{packageName, activityName,
 * currentApp, keyboardVisible, focusedElement:{text}}, cacheSeq?,
 * cacheAgeMs?, cacheDirty?, cacheCaptureMs?}
 */
object CompactState {
    private const val MAX_TEXT = 80
    private val CACHE_KEYS = listOf("cacheSeq", "cacheAgeMs", "cacheDirty", "cacheCaptureMs")

    fun compact(full: JSONObject): JSONObject {
        val nodes = JSONArray()
        collect(full.opt("a11y_tree"), nodes)
        val ps = full.optJSONObject("phone_state") ?: JSONObject()
        val focused = ps.optJSONObject("focusedElement")
        val out = JSONObject().apply {
            put("nodes", nodes)
            put(
                "phone_state",
                JSONObject().apply {
                    put("packageName", ps.optString("packageName"))
                    put("activityName", ps.optString("activityName"))
                    put("currentApp", ps.optString("currentApp"))
                    put("keyboardVisible", ps.optBoolean("keyboardVisible"))
                    put(
                        "focusedElement",
                        JSONObject().apply {
                            put("text", focused?.opt("text") ?: JSONObject.NULL)
                        },
                    )
                },
            )
        }
        for (key in CACHE_KEYS) {
            if (full.has(key)) out.put(key, full.opt(key))
        }
        return out
    }

    private fun collect(node: Any?, out: JSONArray) {
        when (node) {
            is JSONObject -> {
                val text = node.optString("text").trim()
                val desc = node.optString("contentDescription").trim()
                val clickable = node.optBoolean("isClickable")
                if (text.isNotEmpty() || desc.isNotEmpty() || clickable) {
                    out.put(
                        JSONObject().apply {
                            if (text.isNotEmpty()) put("t", text.take(MAX_TEXT))
                            if (desc.isNotEmpty() && desc != text) put("d", desc.take(MAX_TEXT))
                            val rid = node.optString("resourceId").substringAfterLast('/')
                            if (rid.isNotEmpty()) put("r", rid)
                            put("b", node.optJSONObject("boundsInScreen") ?: JSONObject.NULL)
                            if (clickable) put("c", true)
                            if (node.optBoolean("isEditable")) put("e", true)
                            if (node.optBoolean("isFocused")) put("f", true)
                        },
                    )
                }
                val children = node.optJSONArray("children")
                if (children != null) {
                    for (i in 0 until children.length()) collect(children.opt(i), out)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), out)
        }
    }
}
