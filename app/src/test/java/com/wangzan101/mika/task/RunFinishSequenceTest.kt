package com.wangzan101.mika.task

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 终态之后的收尾顺序:本地记账不可取消,网络交付可取消,收口(等价于 onRunEnded / slot 释放)无论如何都跑完。
 */
class RunFinishSequenceTest {
    @Test fun localBookkeepingCompletesEvenWhenCancelArrivesMidway() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bookkept = AtomicBoolean(false)
        val settled = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) {
            RunFinishSequence(
                bookkeep = { entered.complete(Unit); release.await(); bookkept.set(true); true },
                deliver = { awaitCancellation() },
                settle = { settled.complete(it) },
            ).run()
        }
        entered.await()
        // 卡在不可取消的本地记账里时用户停止 / 服务退出
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue("local bookkeeping was skipped", bookkept.get())
        assertEquals(false, settled.await())
    }

    @Test fun cancellationDuringNetworkDeliveryStillSettles() = runBlocking {
        val delivered = CompletableDeferred<Unit>()
        val settled = CompletableDeferred<Boolean>()
        val settleCalls = AtomicInteger(0)
        val job = launch(Dispatchers.Default) {
            RunFinishSequence(
                bookkeep = { true },
                deliver = { delivered.complete(Unit); awaitCancellation() },
                settle = { settleCalls.incrementAndGet(); settled.complete(it) },
            ).run()
        }
        delivered.await()
        // 交付正卡在网络发送上:取消不能跳过收口,也不能让收口跑两次
        job.cancel()
        job.join()
        assertEquals(1, settleCalls.get())
        assertEquals(false, settled.await())
    }

    @Test fun workflowStyleSettlementRunsWhenDeliveryIsCancelled() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val onRunEnded = AtomicBoolean(false)
        val job = launch(Dispatchers.Default) {
            RunFinishSequence(
                bookkeep = { true },
                deliver = { entered.complete(Unit); awaitCancellation() },
                settle = { onRunEnded.set(true) },
            ).run()
        }
        entered.await()
        job.cancel()
        job.join()
        assertTrue("onRunEnded was skipped", onRunEnded.get())
    }

    @Test fun failedBookkeepingSkipsDeliveryButStillSettles() {
        var delivered = false
        var settledWith: Boolean? = null
        val outcome = runBlocking {
            RunFinishSequence<Unit>(
                bookkeep = { null },
                deliver = { delivered = true; true },
                settle = { settledWith = it },
            ).run()
        }
        assertFalse(outcome)
        assertFalse(delivered)
        assertEquals(false, settledWith)
    }

    @Test fun preparedValueReachesDeliveryAndSettle() {
        var settledWith: Boolean? = null
        val outcome = runBlocking {
            RunFinishSequence(
                bookkeep = { "prepared" },
                deliver = { prepared -> assertEquals("prepared", prepared); true },
                settle = { settledWith = it },
            ).run()
        }
        assertTrue(outcome)
        assertEquals(true, settledWith)
    }

    // 外层 job 在准备阶段被取消时,bookkeep 里先切 Dispatchers.IO 落盘、随后再记回执:两步都要完整跑完,
    // 不能因为切回已被取消的上下文提前抛出;可取消的交付被跳过,settle 仍然执行。
    @Test fun ioHandoffInsideBookkeepingSurvivesCancellationOfTheOuterJob() = runBlocking {
        val ioEntered = CompletableDeferred<Unit>()
        val ioRelease = CompletableDeferred<Unit>()
        val ioFinished = AtomicBoolean(false)
        val receiptRecorded = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val settled = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) {
            RunFinishSequence(
                bookkeep = {
                    withContext(Dispatchers.IO) { ioEntered.complete(Unit); ioRelease.await() }
                    ioFinished.set(true)
                    receiptRecorded.set(true)
                    true
                },
                deliver = { yield(); delivered.set(true); true },
                settle = { settled.complete(it) },
            ).run()
        }
        ioEntered.await()
        // 准备阶段点停止 / 服务退出
        job.cancel()
        ioRelease.complete(Unit)
        job.join()
        assertTrue("IO bookkeeping was cancelled midway", ioFinished.get())
        assertTrue("result receipt was skipped", receiptRecorded.get())
        assertFalse("cancelled run still delivered", delivered.get())
        assertEquals(false, settled.await())
    }
}
