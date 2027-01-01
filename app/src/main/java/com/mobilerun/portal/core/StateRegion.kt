package com.mobilerun.portal.core

import android.graphics.Rect
import com.mobilerun.portal.model.PhoneState
import org.json.JSONObject

/** Absolute screen pixels, right/bottom exclusive. Keep original bounds on crossing nodes. */
internal data class StateRegion(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    companion object {
        const val INVALID = "invalid_region"

        fun parse(value: Any?): StateRegion? {
            val obj = value as? JSONObject ?: return null
            // optInt would silently truncate fractions and wrap oversized coordinates.
            fun coordinate(name: String): Int? {
                val n = obj.opt(name) as? Number ?: return null
                return n.toString().toIntOrNull()?.takeIf { it >= 0 }
            }
            val left = coordinate("left") ?: return null
            val top = coordinate("top") ?: return null
            val right = coordinate("right") ?: return null
            val bottom = coordinate("bottom") ?: return null
            if (right <= left || bottom <= top) return null
            return StateRegion(left, top, right, bottom)
        }
    }

    fun fits(screen: Rect): Boolean =
        left >= screen.left && top >= screen.top && right <= screen.right && bottom <= screen.bottom

    fun intersects(bounds: Rect): Boolean =
        maxOf(left, bounds.left) < minOf(right, bounds.right) &&
            maxOf(top, bounds.top) < minOf(bottom, bounds.bottom)

    fun toJson(): JSONObject = JSONObject()
        .put("left", left).put("top", top).put("right", right).put("bottom", bottom)

    // findFocus is a separate, screen-wide lookup outside tree traversal.
    fun restrictFocus(state: PhoneState): PhoneState {
        val focused = state.focusedElement ?: return state
        val bounds = Rect()
        focused.getBoundsInScreen(bounds)
        return if (intersects(bounds)) state else state.copy(focusedElement = null, isEditable = false)
    }
}
