package com.example

import com.example.data.agent.SubagentTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The background-subagent cap must scale with device RAM: a 4 GB phone (Farhan's
 * realme C15 class) gets 4 concurrent jobs, big phones keep the flat ceiling of 12,
 * and an unreadable RAM figure falls back to a safe small cap.
 */
class SubagentToolCapTest {

    @Test
    fun capScalesWithRam() {
        assertEquals(3, SubagentTool.backgroundJobCap(2_048))
        assertEquals(3, SubagentTool.backgroundJobCap(3_072))
        assertEquals(4, SubagentTool.backgroundJobCap(4_096))
        assertEquals(6, SubagentTool.backgroundJobCap(6_144))
        assertEquals(8, SubagentTool.backgroundJobCap(8_192))
        assertEquals(12, SubagentTool.backgroundJobCap(16_384))
    }

    @Test
    fun capFallsBackSafelyOnUnknownRam() {
        assertEquals(4, SubagentTool.backgroundJobCap(0))
        assertEquals(4, SubagentTool.backgroundJobCap(-1))
    }

    @Test
    fun liveCapDropsUnderMemoryPressure() {
        // Plenty free: the total-RAM ceiling rules.
        assertEquals(4, SubagentTool.backgroundJobCap(4_096, 2_048, false))
        // Little free: availability rules, below the ceiling.
        assertEquals(3, SubagentTool.backgroundJobCap(4_096, 1_000, false))
        assertEquals(2, SubagentTool.backgroundJobCap(4_096, 700, false))
        assertEquals(1, SubagentTool.backgroundJobCap(4_096, 300, false))
        // The system low-memory signal wins over everything, even on a big phone.
        assertEquals(1, SubagentTool.backgroundJobCap(16_384, 8_192, true))
    }

    @Test
    fun atCapBoundary() {
        assertFalse(SubagentTool.isAtCap(3, 4))
        assertTrue(SubagentTool.isAtCap(4, 4))
        assertTrue(SubagentTool.isAtCap(5, 4))
    }

    @Test
    fun capNeverExceedsCeiling() {
        assertEquals(
            SubagentTool.MAX_BACKGROUND_JOBS,
            SubagentTool.backgroundJobCap(65_536)
        )
        assertTrue(SubagentTool.backgroundJobCap(1) <= SubagentTool.MAX_BACKGROUND_JOBS)
    }
}
