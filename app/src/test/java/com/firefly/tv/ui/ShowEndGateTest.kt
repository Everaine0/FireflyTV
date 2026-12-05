package com.firefly.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剧终页的倒计时边界。
 *
 * 这些数算错不会崩，只会表现成「秒数从 9 开始」「到 0 了还不重播」或
 * 「中间某一集播完也弹剧终页」—— 每一条都要等一集真的播完才看得见，
 * 所以用单元测试钉住。
 */
class ShowEndGateTest {

    private val t0 = 2_000_000L

    @Test
    fun `刚出现时从总秒数开始`() {
        val gate = ShowEndGate()
        gate.show(t0)
        assertEquals(10, gate.secondsLeft(t0))
        assertFalse(gate.isDone(t0))
        assertEquals(1f, gate.remainingFraction(t0), 0.0001f)
    }

    @Test
    fun `秒数向上取整_最后一秒不会提前显示 0`() {
        val gate = ShowEndGate()
        gate.show(t0)
        assertEquals(10, gate.secondsLeft(t0 + 1L))
        assertEquals(10, gate.secondsLeft(t0 + 999L))
        assertEquals(9, gate.secondsLeft(t0 + 1_001L))
        assertEquals(1, gate.secondsLeft(t0 + 9_001L))
        assertEquals(1, gate.secondsLeft(t0 + 9_999L))
        assertEquals(0, gate.secondsLeft(t0 + 10_000L))
    }

    @Test
    fun `到点才算结束`() {
        val gate = ShowEndGate()
        gate.show(t0)
        assertFalse(gate.isDone(t0 + 9_999L))
        assertTrue(gate.isDone(t0 + 10_000L))
        assertTrue(gate.isDone(t0 + 99_999L))
    }

    @Test
    fun `进度条从满到空且夹在零到一之间`() {
        val gate = ShowEndGate()
        gate.show(t0)
        assertEquals(0.75f, gate.remainingFraction(t0 + 2_500L), 0.0001f)
        assertEquals(0.5f, gate.remainingFraction(t0 + 5_000L), 0.0001f)
        assertEquals(0f, gate.remainingFraction(t0 + 10_000L), 0.0001f)
        assertEquals(0f, gate.remainingFraction(t0 + 60_000L), 0.0001f)
    }

    @Test
    fun `时间倒流不会算出负数`() {
        val gate = ShowEndGate()
        gate.show(t0)
        assertEquals(0L, gate.elapsedMs(t0 - 5_000L))
        assertEquals(10, gate.secondsLeft(t0 - 5_000L))
        assertEquals(1f, gate.remainingFraction(t0 - 5_000L), 0.0001f)
        assertFalse(gate.isDone(t0 - 5_000L))
    }

    @Test
    fun `重新 show 重置倒计时`() {
        val gate = ShowEndGate()
        gate.show(t0)
        val again = t0 + 8_000L
        gate.show(again)
        assertEquals(10, gate.secondsLeft(again))
        assertFalse(gate.isDone(again + 9_999L))
        assertTrue(gate.isDone(again + 10_000L))
    }

    @Test
    fun `只有最后一集才算整剧播完`() {
        assertTrue(ShowEndGate.isLastEpisode(75, 76))
        assertTrue(ShowEndGate.isLastEpisode(0, 1))
        assertFalse(ShowEndGate.isLastEpisode(74, 76))
        assertFalse(ShowEndGate.isLastEpisode(0, 0))
        assertFalse(ShowEndGate.isLastEpisode(-1, 0))
    }

    @Test
    fun `总时长可以配置`() {
        val gate = ShowEndGate(3_000L)
        gate.show(t0)
        assertEquals(3, gate.secondsLeft(t0))
        assertEquals(0.5f, gate.remainingFraction(t0 + 1_500L), 0.0001f)
        assertTrue(gate.isDone(t0 + 3_000L))
    }

    @Test
    fun `零总时长立即到点`() {
        val gate = ShowEndGate(0L)
        gate.show(t0)
        assertTrue(gate.isDone(t0))
        assertEquals(0f, gate.remainingFraction(t0), 0.0001f)
    }
}
