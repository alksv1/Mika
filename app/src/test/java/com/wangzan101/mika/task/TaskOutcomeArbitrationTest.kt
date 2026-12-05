package com.wangzan101.mika.task

import com.wangzan101.mika.core.agent.TaskState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全局暂停 (停止当前任务) 与「终态已定」的仲裁:
 * 已经产出结局的运行即使在不可取消的清理 / 回锁里,也不会被改写为已取消或跳过座位、资源释放;
 * 仍在执行和排队的其它运行照常被取消。
 */
class TaskOutcomeArbitrationTest {
    private data class FakeRun(val conversationId: String, val goal: String) {
        val key = "$conversationId/$goal"
        val gate = OutcomeOwnership()
    }

    @Test fun pauseKeepsTheFinishedOutcomesAndCancelsTheOtherRuns() = runBlocking {
        val center = TaskRegistry<FakeRun>(
            { ParallelLimit(2, null) }, { it.conversationId }, { it.key }, seatCount = { 2 },
        ) { c, g -> FakeRun(c, g) }
        val a = (center.tryStart("a", "已经完成") as StartResult.Started).run
        val b = (center.tryStart("b", "还在执行") as StartResult.Started).run
        val c = (center.tryStart("c", "还在排队") as StartResult.Queued).run
        center.seats.take(a.key) {}
        center.seats.take(b.key) {}
        assertTrue(center.reserve("com.example.app", b.key) { true })

        // A 已经产出终态;它此刻卡在不可取消的清理里(回锁等待是其中最长的一段)。
        assertTrue(a.gate.claim())
        val turns = mutableMapOf<String, TaskState>()
        turns[a.key] = TaskState.Succeeded("已经完成")
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val finishing = launch(Dispatchers.Default) {
            withContext(NonCancellable) {
                cleanupEntered.complete(Unit)
                releaseCleanup.await()
                // 清理的最后几步:放座位、登记处收口(真实代码里还有屏 / shell / 回锁,同样不可取消)
                center.seats.release(a.key)
                center.onEnded(a)
            }
        }
        cleanupEntered.await()

        // 用户全局暂停:对每个运行走同一个取消仲裁点。排队项先撤,免得放出来的空位把它带进执行。
        val liveCancelled = mutableListOf<String>()
        val queuedCancelled = mutableListOf<String>()
        for (run in center.runs()) {
            if (center.cancelIfQueued(run)) {
                queuedCancelled += run.key
                turns[run.key] = TaskState.Cancelled
                center.onEnded(run)
            }
        }
        for (run in center.running()) {
            if (run.gate.cancelUnlessOwned { liveCancelled += run.key }) {
                turns[run.key] = if (run.gate.claim()) TaskState.Succeeded("不该发生") else TaskState.Cancelled
                center.seats.release(run.key)
                center.onEnded(run)
            }
        }

        // 已定终态的 A 没被暂停碰到;仍在执行 / 排队的 B、C 被取消。
        assertEquals(OutcomeOwnership.State.OutcomeOwned, a.gate.current)
        assertEquals(listOf(b.key), liveCancelled)
        assertEquals(listOf(c.key), queuedCancelled)
        assertEquals(TaskState.Succeeded("已经完成"), turns[a.key])
        assertEquals(TaskState.Cancelled, turns[b.key])
        assertEquals(TaskState.Cancelled, turns[c.key])

        // 清理完成:座位、占用的 App 与登记都放干净,回锁义务可以了结。
        releaseCleanup.complete(Unit)
        finishing.join()
        assertTrue(center.runs().isEmpty())
        assertTrue(center.seats.holders().isEmpty())
        assertNull(center.resources.appHolder("com.example.app"))

        val relock = TaskRelock()
        relock.unlocked(0)
        assertEquals(
            TaskRelock.Decision.LOCK,
            relock.decide(runsRemain = center.phoneUsers().isNotEmpty(), locked = false, interactions = 0, canLock = true),
        )
    }

    /** 未进入结果期之前点停止仍要立即取消(执行中 / 启动中的取消能力不能被收窄)。 */
    @Test fun stopStillCancelsBeforeAnyOutcome() {
        val gate = OutcomeOwnership()
        var cancelActions = 0
        assertTrue(gate.cancelUnlessOwned { cancelActions++ })
        assertEquals(1, cancelActions)
        assertFalse(gate.claim())
    }
}
