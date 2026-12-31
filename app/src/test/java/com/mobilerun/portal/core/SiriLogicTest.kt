package com.mobilerun.portal.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SiriLogicTest {
    @Before fun setUp() = ControlGate.resetForTest()
    @After fun tearDown() = ControlGate.resetForTest()

    @Test fun remoteStatusCannotUnlockStop() {
        ControlGate.stop()
        ControlGate.pause()
        for (state in listOf("done", "error", "idle", "working", "resume", "reply")) {
            ControlGate.onCustomStatus("hello", state)
            assertEquals(ControlGate.Phase.STOPPED, ControlGate.snapshot().phase)
            for (method in listOf("tap", "sms/send", "input", "triggers/rules/test")) {
                assertNotNull(ControlGate.checkAndRecord(method))
            }
        }
        assertEquals("hello", ControlGate.snapshot().reply)
        ControlGate.resumeLocally()
        assertNull(ControlGate.checkAndRecord("tap"))
    }

    @Test fun pauseSurvivesRepliesAndTerminalUpdates() {
        ControlGate.pause()
        ControlGate.pause()
        for (state in listOf("done", "error", "idle", "reply", "working")) {
            ControlGate.onCustomStatus("hello", state)
            assertNotNull(ControlGate.checkAndRecord("tap"))
        }
        ControlGate.onCustomStatus("", "resume")
        assertNull(ControlGate.checkAndRecord("tap"))
    }

    @Test fun stallRequiresMoreThanFiveSecondsWithoutProgress() {
        ControlGate.onMethod("tap", 100)
        ControlGate.onCustomStatus("hello", "reply", 5000)
        val snap = ControlGate.snapshot()
        assertFalse(SiriLogic.isStalled(snap.phase, snap.lastActionAtMs, 5100))
        assertTrue(SiriLogic.isStalled(snap.phase, snap.lastActionAtMs, 5101))
        assertFalse(SiriLogic.isStalled(ControlGate.Phase.PAUSED, 100, 5101))
    }

    @Test fun completionStaysHiddenUntilNextTask() {
        ControlGate.onCustomStatus("", "done", 200)
        val snap = ControlGate.snapshot()
        assertFalse(SiriLogic.doneExpired(snap, 1799))
        assertTrue(SiriLogic.doneExpired(snap, 1800))
        assertTrue(SiriLogic.doneExpired(snap, 5000))
        ControlGate.onMethod("tap", 6000)
        assertFalse(SiriLogic.doneExpired(ControlGate.snapshot(), 6000))
    }

    @Test fun safeTruncationAndTyping() {
        assertEquals("", SiriLogic.truncateReply("abc", 0))
        assertEquals("a…", SiriLogic.truncateReply("a😀b", 3))
        assertEquals(3, SiriLogic.nextEnd("a😀b", 1))
        ControlGate.onCustomStatus("字".repeat(601), "reply", 1)
        assertEquals("字".repeat(599) + "…", ControlGate.snapshot().reply)
        ControlGate.onCustomStatus("second", "reply", 1)
        assertTrue(ControlGate.snapshot().replyAtMs > 1)
    }

    @Test fun fuseRunsCleanupOnceEvenWhenCleanupThrows() {
        var calls = 0
        val fuse = SiriFuse { calls++; error("teardown") }
        fuse.guard { error("window") }
        fuse.guard { calls++ }
        fuse.trip(Exception())
        assertTrue(fuse.tripped)
        assertEquals(1, calls)
    }

    @Test fun relayEnvelopeHasOnlyNestedId() {
        assertEquals(
            """{"method":"user_message","params":{"id":"abc","text":"说\n\"hi\"\\","ts":123}}""",
            SiriLogic.userMessageJson("abc", "说\n\"hi\"\\", 123),
        )
    }

    @Test fun spectrumAndPulse() {
        assertEquals(0xFF79DCD5.toInt(), SiriLogic.spectrumColor(0f))
        assertEquals(0xFFFFE3E8.toInt(), SiriLogic.spectrumColor(.88f))
        assertTrue(SiriLogic.barHeightDp(11, 0.0, .5f, 1f) > SiriLogic.barHeightDp(11, 0.0, .5f, 0f))
    }
}
