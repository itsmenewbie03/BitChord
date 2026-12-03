package com.music.bitchord.playback

import com.music.bitchord.playback.AiSkipBudget.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class AiSkipBudgetTest {

    @Test
    fun `ten blocked tracks in a row are skipped`() {
        val budget = AiSkipBudget()
        repeat(AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS) { index ->
            assertEquals(
                Verdict.SKIP,
                budget.evaluate("blocked-$index", index, blocked = true),
            )
        }
        assertEquals(AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS, budget.consecutiveBlocked)
    }

    @Test
    fun `the eleventh blocked track stops the run`() {
        val budget = AiSkipBudget()
        repeat(AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS) { index ->
            budget.evaluate("blocked-$index", index, blocked = true)
        }
        assertEquals(
            Verdict.STOP,
            budget.evaluate("blocked-ten", AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS, blocked = true),
        )
    }

    @Test
    fun `a clean track starts a fresh run`() {
        val budget = AiSkipBudget()
        repeat(AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS) { index ->
            budget.evaluate("blocked-$index", index, blocked = true)
        }
        assertEquals(Verdict.CLEAN, budget.evaluate("clean", 10, blocked = false))
        assertEquals(0, budget.consecutiveBlocked)
        assertEquals(Verdict.SKIP, budget.evaluate("next-blocked", 11, blocked = true))
    }

    @Test
    fun `the same blocked track is only counted once`() {
        val budget = AiSkipBudget()
        assertEquals(Verdict.SKIP, budget.evaluate("same", 3, blocked = true))
        assertEquals(Verdict.ALREADY_HANDLED, budget.evaluate("same", 3, blocked = true))
        assertEquals(1, budget.consecutiveBlocked)
    }

    @Test
    fun `a duplicate entry of the same blocked track is skipped again`() {
        val budget = AiSkipBudget()
        assertEquals(Verdict.SKIP, budget.evaluate("same", 3, blocked = true))
        assertEquals(Verdict.SKIP, budget.evaluate("same", 4, blocked = true))
        assertEquals(2, budget.consecutiveBlocked)
    }

    @Test
    fun `reset lets the listener start over`() {
        val budget = AiSkipBudget()
        repeat(AiSkipBudget.MAX_CONSECUTIVE_AI_SKIPS + 1) { index ->
            budget.evaluate("blocked-$index", index, blocked = true)
        }
        budget.reset()
        assertEquals(Verdict.SKIP, budget.evaluate("manual", 12, blocked = true))
        assertEquals(1, budget.consecutiveBlocked)
    }
}
