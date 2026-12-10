package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundShellExpectTest {
    @Test
    fun `expect seconds are clamped to the allowed range`() {
        // 0.3s 是模型表达「发出去就不用等」的最小值，正好落在下限上
        assertEquals(MIN_EXPECT_MILLIS, expectMillisOf(0.3))
        assertEquals(MIN_EXPECT_MILLIS, expectMillisOf(0.01))
        assertEquals(5_000L, expectMillisOf(5.0))
        assertEquals(MAX_EXPECT_MILLIS, expectMillisOf(99_999.0))
    }

    @Test
    fun `a missing or nonsensical expectation falls back to the default`() {
        assertEquals(DEFAULT_EXPECT_MILLIS, expectMillisOf(null))
        assertEquals(DEFAULT_EXPECT_MILLIS, expectMillisOf(0.0))
        assertEquals(DEFAULT_EXPECT_MILLIS, expectMillisOf(-3.0))
        assertEquals(DEFAULT_EXPECT_MILLIS, expectMillisOf(Double.NaN))
    }
}
