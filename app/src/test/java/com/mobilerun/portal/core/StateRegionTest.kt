package com.mobilerun.portal.core

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StateRegionTest {
    private val region = StateRegion(10, 20, 100, 200)

    private fun bounds(l: Int, t: Int, r: Int, b: Int) = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    @Test
    fun roundTripsAbsolutePixelsAndRejectsOffScreenRequests() {
        assertEquals(region, StateRegion.parse(JSONObject(region.toJson().toString())))
        assertTrue(region.fits(bounds(0, 0, 100, 200)))
        assertFalse(region.fits(bounds(0, 0, 99, 200)))
        assertFalse(region.fits(bounds(0, 0, 100, 199)))
    }

    @Test
    fun requiresPositiveIntersectionAndDoesNotClipCrossingBounds() {
        assertTrue(region.intersects(bounds(10, 20, 11, 21)))
        assertTrue(region.intersects(bounds(0, 0, 300, 500)))
        val crossing = bounds(99, 100, 150, 180)
        assertTrue(region.intersects(crossing))
        assertEquals(150, crossing.right)
        assertFalse(region.intersects(bounds(100, 0, 150, 300)))
        assertFalse(region.intersects(bounds(0, 200, 300, 250)))
        assertFalse(region.intersects(bounds(0, 0, 10, 20)))
        assertFalse(region.intersects(bounds(20, 30, 20, 40)))
        assertFalse(region.intersects(bounds(20, 40, 30, 30)))
    }

    @Test
    fun rejectsMissingMalformedReversedAndOverflowingCoordinates() {
        for (raw in listOf(null, JSONObject.NULL, "0,0,10,10", JSONArray(), JSONObject(),
            region.toJson().put("left", -1),
            region.toJson().put("top", 20.5),
            region.toJson().put("right", "100"),
            region.toJson().put("bottom", false),
            region.toJson().put("bottom", JSONObject.NULL),
            region.toJson().put("right", 10),
            region.toJson().put("bottom", 19),
            region.toJson().put("right", 4_294_967_396L),
        )) {
            assertNull(raw.toString(), StateRegion.parse(raw))
        }
    }
}
