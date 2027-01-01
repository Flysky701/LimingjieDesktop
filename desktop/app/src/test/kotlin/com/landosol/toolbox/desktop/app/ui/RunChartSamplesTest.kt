package com.landosol.toolbox.desktop.app.ui

import com.landosol.toolbox.desktop.app.adapters.storage.DesktopRunRecord
import org.junit.Assert.assertEquals
import org.junit.Test

class RunChartSamplesTest {
    @Test fun partialClearsKeepScorePositionsButNeverContributeZeroOrFragmentTime() {
        val fresh = DesktopRunRecord("run:b-run002", 0, "账号", "单局", "通关", endedAt = 180_000,
            result = "通关", singleRun = true, cleared = 1, score = 500)
        val resumed = fresh.copy(id = "worker:run:b-run001-resume2", endedAt = 100_000)
        val partial = fresh.copy(id = "recognition:1", startedMidRun = true, endedAt = 120_000)
        val stopped = fresh.copy(id = "run:b-run001", result = "已停止", cleared = 0)
        val records = listOf(fresh, resumed, partial, stopped)
        val samples = scoredClears(records, 50)
        assertEquals(listOf(resumed, partial, fresh), samples)
        assertEquals(listOf(null, null, 180_000L), samples.map { it.durationMillis })
        assertEquals("—", averageRunDuration(samples.take(2)))
        assertEquals(formatDuration(180_000), averageRunDuration(samples))
        assertEquals(formatDuration(180_000), averageRunDuration(records))
    }

    @Test fun rangeCountsOnlyDistinctCompletedScoredRunsInFinishOrder() {
        val clear = DesktopRunRecord("a", 1, "账号", "单局", "通关", endedAt = 10, result = "通关",
            singleRun = true, cleared = 1, score = 500)
        val later = clear.copy(id = "b", endedAt = 20)
        val rows = listOf(
            later.copy(score = null), clear.copy(id = "older", endedAt = 5), clear, later, later,
            clear.copy(id = "running", endedAt = null),
            clear.copy(id = "stopped", endedAt = 30, cleared = 0, result = "手动停止"),
            clear.copy(id = "batch", endedAt = 31, singleRun = false),
            clear.copy(id = "no-score", endedAt = 32, score = null),
            clear.copy(id = "zero", endedAt = 33, score = 0),
            clear.copy(id = "invalid", endedAt = 34, score = -1),
        )
        assertEquals(listOf(clear, later), scoredClears(rows, 2))
    }

    @Test fun adaptiveScoreAxisHandlesEmptyEqualAndSpreadSamples() {
        assertEquals(ScoreAxisBounds(0L, 100L, 50L), computeScoreAxisBounds(emptyList(), zeroBaseline = false))
        assertEquals(ScoreAxisBounds(0L, 1000L, 500L), computeScoreAxisBounds(listOf(800L, 1000L), zeroBaseline = true))
        val flat = computeScoreAxisBounds(listOf(1000L), zeroBaseline = false)
        assertEquals(ScoreAxisBounds(950L, 1050L, 1000L), flat)
        val spread = computeScoreAxisBounds(listOf(1000L, 1200L), zeroBaseline = false)
        assertEquals(ScoreAxisBounds(984L, 1216L, 1100L), spread)
    }
}
