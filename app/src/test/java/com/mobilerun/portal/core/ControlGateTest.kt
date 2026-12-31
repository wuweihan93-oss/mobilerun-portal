package com.mobilerun.portal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test

class ControlGateTest {
    @Before fun setUp() = ControlGate.resetForTest()
    @After fun tearDown() = ControlGate.resetForTest()

    @Test fun pauseRejectsActionsButAllowsReads() {
        ControlGate.togglePause()
        assertNotNull(ControlGate.rejectionFor("tap"))
        assertNotNull(ControlGate.rejectionFor("keyboard/input"))
        assertNotNull(ControlGate.rejectionFor("app"))
        assertNull(ControlGate.rejectionFor("state"))
        assertNull(ControlGate.rejectionFor("version"))
        assertNull(ControlGate.rejectionFor("status"))
    }

    @Test fun stopLatchesUntilResume() {
        ControlGate.stop()
        assertNotNull(ControlGate.rejectionFor("swipe"))
        ControlGate.onMethod("tap")
        assertEquals(ControlGate.Phase.STOPPED, ControlGate.snapshot().phase)
        ControlGate.onCustomStatus("", "resume")
        assertNotNull(ControlGate.rejectionFor("swipe")) // stop latch: user only
        ControlGate.togglePause()
        assertNull(ControlGate.rejectionFor("swipe"))
    }

    @Test fun logKeepsTypesOnlyAndCapsAt8() {
        repeat(10) { ControlGate.onMethod("tap", it.toLong()) }
        val snap = ControlGate.snapshot()
        assertEquals(8, snap.log.size)
        assertEquals("点击", snap.label)
        assertEquals(ControlGate.Phase.WORKING, snap.phase)
    }

    @Test fun customDoneAndError() {
        ControlGate.onCustomStatus("搞定", "done")
        assertEquals(ControlGate.Phase.DONE, ControlGate.snapshot().phase)
        ControlGate.onCustomStatus("网络断了", "error")
        assertEquals("网络断了", ControlGate.snapshot().label)
    }
}
