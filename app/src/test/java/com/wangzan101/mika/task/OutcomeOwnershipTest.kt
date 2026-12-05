package com.wangzan101.mika.task

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终态归属与用户取消的仲裁边界:终态一定,之后的停止/暂停不再作用于这次运行;
 * 取消先到则这次的结局由取消决定。两侧在同一把锁里换状态,不存在「定了又被取消」的窗口。
 */
class OutcomeOwnershipTest {
    @Test fun stopBeforeTheOutcomeStillCancels() {
        val gate = OutcomeOwnership()
        var cancelled = 0
        assertTrue(gate.cancelUnlessOwned { cancelled++ })
        assertEquals(1, cancelled)
        // 取消先到:这一刻的结果不再算作本次运行的结局
        assertFalse(gate.claim())
        assertEquals(OutcomeOwnership.State.CancelClaimed, gate.current)
    }

    @Test fun stopAfterTheOutcomeIsIgnored() {
        val gate = OutcomeOwnership()
        assertTrue(gate.claim())
        var cancelled = 0
        assertFalse(gate.cancelUnlessOwned { cancelled++ })
        assertEquals(0, cancelled)
        assertEquals(OutcomeOwnership.State.OutcomeOwned, gate.current)
    }

    @Test fun repeatedStopBeforeOutcomeKeepsCancelling() {
        val gate = OutcomeOwnership()
        var cancelled = 0
        assertTrue(gate.cancelUnlessOwned { cancelled++ })
        assertTrue(gate.cancelUnlessOwned { cancelled++ })
        assertEquals(2, cancelled)
        assertFalse(gate.claim())
    }

    @Test fun cancelFirstOrderingIsDeterministic() = runBlocking {
        val gate = OutcomeOwnership()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelJob = launch(Dispatchers.IO) {
            gate.cancelUnlessOwned {
                entered.countDown()
                // 取消动作还在做(比如正在取消子任务),此刻终态才产出。取消动作不是挂起函数,这里只阻塞测试线程。
                release.await()
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(gate.claim())
        } finally {
            release.countDown()
        }
        cancelJob.join()
    }

    @Test fun outcomeFirstOrderingIsDeterministic() {
        val gate = OutcomeOwnership()
        assertTrue(gate.claim())
        var cancelled = false
        assertFalse(gate.cancelUnlessOwned { cancelled = true })
        assertFalse(cancelled)
    }

    /** 两个方向同时尝试时只能有一方生效:不会既认领终态又执行取消。 */
    @Test fun concurrentClaimAndCancelNeverBothWin() = runBlocking {
        repeat(200) {
            val gate = OutcomeOwnership()
            val start = CompletableDeferred<Unit>()
            val claimed = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)
            val claimer = launch(Dispatchers.Default) { start.await(); claimed.set(gate.claim()) }
            val canceller = launch(Dispatchers.IO) { start.await(); cancelled.set(gate.cancelUnlessOwned { }) }
            start.complete(Unit)
            joinAll(claimer, canceller)
            assertTrue("claim and cancel both won", claimed.get() != cancelled.get())
        }
    }
}
