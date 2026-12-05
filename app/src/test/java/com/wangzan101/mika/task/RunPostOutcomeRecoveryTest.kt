package com.wangzan101.mika.task

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.SharedFile
import com.wangzan101.mika.i18n.ChineseTexts
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.MemoryOutboxStore
import com.wangzan101.mika.core.run.MemoryRunStore
import com.wangzan101.mika.core.run.Outbox
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunPhase
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.core.run.StoredRun
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 终态已经落账(交付编号与回复都写进运行账本)之后的恢复:即便进程在交付前退出,
 * 恢复也只补送这一次结果,不会再把已有合法结局的运行当成「中断」追加一轮。
 * 真正没有结局的运行仍走原来的中断语义。
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RunPostOutcomeRecoveryTest {
    @get:Rule val texts = ChineseTexts()

    @get:Rule val tmp = TemporaryFolder()

    private class RecordingChannel(
        override val id: String = LocalChannel.ID,
        override val supportsImages: Boolean = false,
    ) : Channel {
        val sent = mutableListOf<Delivery>()
        override val confirms = true
        override fun start(sink: ChannelInputSink) = AutoCloseable { }
        override suspend fun send(peer: ChannelPeer, delivery: Delivery): SendOutcome {
            sent += delivery
            return SendOutcome.Delivered
        }
    }

    private object NoTriggers : TriggerOutcomes {
        override fun interrupted(key: String, reason: String) {}
        override fun delivered(key: String) {}
        override fun actionFailed(key: String, reason: String) {}
    }

    private inner class Rig(val scope: TestScope, images: Boolean = false) {
        val store = MemoryRunStore()
        val channel = RecordingChannel(supportsImages = images)
        val outbox = Outbox(MemoryOutboxStore())
        val conversations = ConversationStore(tmp.newFolder())
        val recovery = RunRecovery(store, outbox, { channel }, NoTriggers, conversations, scope)
    }

    @Test fun persistedOutcomeIsDeliveredInsteadOfBeingCalledInterrupted() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.store.save(StoredRun(RunId("job"), "thread-a", "目标", RunPhase.Aftercare,
            reply = "已经完成", deliveryId = "result:job", runSucceeded = true))

        rig.recovery.recover()

        assertEquals(RunPhase.Ended, rig.store.get(RunId("job"))?.phase)
        assertEquals(listOf("result:job"), rig.channel.sent.map { it.id })
        // 已有的合法结局不会再追加一条「任务中断」
        assertTrue(rig.conversations.turns("thread-a").isEmpty())
    }

    @Test fun preparedBatchPlusRecordedOutcomeIsSentExactlyOnce() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        val peer = ChannelPeer(LocalChannel.ID, "phone-owner", "thread-a")
        val result = Delivery.Result("result:job", peer.threadId, "已经完成")
        ResultDelivery.prepare(rig.outbox, rig.channel, peer, result, emptyList())
        rig.store.save(StoredRun(RunId("job"), "thread-a", "目标", RunPhase.Aftercare,
            reply = result.text, deliveryId = result.id, runSucceeded = true))

        rig.recovery.recover()
        rig.recovery.settleInterrupted()

        assertEquals(listOf("result:job"), rig.channel.sent.map { it.id })
        assertEquals(RunPhase.Ended, rig.store.get(RunId("job"))?.phase)
        assertTrue(rig.conversations.turns("thread-a").isEmpty())
    }

    @Test fun alreadyDeliveredReceiptIsNotSentAgain() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        val peer = ChannelPeer(LocalChannel.ID, "phone-owner", "thread-a")
        val result = Delivery.Result("result:job", peer.threadId, "已经完成")
        rig.outbox.deliver(rig.channel, peer, result)
        rig.store.save(StoredRun(RunId("job"), "thread-a", "目标", RunPhase.Aftercare,
            reply = result.text, deliveryId = result.id, runSucceeded = true))
        rig.channel.sent.clear()

        rig.recovery.recover()

        assertTrue("already delivered result was sent again", rig.channel.sent.isEmpty())
        assertEquals(RunPhase.Ended, rig.store.get(RunId("job"))?.phase)
        assertTrue(rig.conversations.turns("thread-a").isEmpty())
    }

    @Test fun runWithoutAnOutcomeStillUsesTheInterruptedBranch() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        rig.store.save(StoredRun(RunId("gone"), "thread-b", "目标", RunPhase.Running))

        rig.recovery.recover()

        assertEquals(RunPhase.Interrupted, rig.store.get(RunId("gone"))?.phase)
        assertEquals(listOf("interrupted:gone"), rig.channel.sent.map { it.id })
        assertEquals(1, rig.conversations.turns("thread-b").size)
    }

    @Test fun outcomePersistedBeforeCancelledJudgingIsDeliveredNotInterrupted() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this)
        val peer = ChannelPeer(LocalChannel.ID, "phone-owner", "thread-a")
        val result = Delivery.Result("result:job", "thread-a", "已经完成")
        val judging = CompletableDeferred<Unit>()
        val job = launch {
            RunFinishSequence<Delivery.Result>(
                bookkeep = {
                    // 与生产收尾一致:先落整份交付与回执,再进入可取消的模型结局判定。
                    ResultDelivery.prepare(rig.outbox, rig.channel, peer, result, emptyList())
                    rig.store.save(
                        StoredRun(RunId("job"), "thread-a", "目标", RunPhase.Aftercare,
                            reply = result.text, deliveryId = result.id, runSucceeded = true)
                    )
                    result
                },
                deliver = { judging.complete(Unit); awaitCancellation() },
                settle = { },
            ).run()
        }
        // 判定期间服务被销毁:可取消的交付被取消,已落盘的回执保持原样。
        judging.await()
        job.cancel()
        job.join()

        rig.recovery.recover()

        // 只补送原结果,不会再把已落账的结局当成「任务中断」追加一轮。
        assertEquals(listOf("result:job"), rig.channel.sent.map { it.id })
        assertEquals(RunPhase.Ended, rig.store.get(RunId("job"))?.phase)
        assertTrue("interrupted turn was appended after a persisted outcome", rig.conversations.turns("thread-a").isEmpty())
    }

    @Test fun imageBatchPreparedBeforeOutcomeSurvivesCancelledPush() = runTest(UnconfinedTestDispatcher()) {
        val rig = Rig(this, images = true)
        val peer = ChannelPeer(LocalChannel.ID, "phone-owner", "thread-a")
        val image = SharedFile("结果.png", 42, "结果.png", "content://mika/result.png", "sha-1")
        val pushing = CompletableDeferred<Unit>()
        val job = launch {
            RunFinishSequence<Delivery.Result>(
                bookkeep = {
                    // 与生产收尾一致:先把整份交付(含图片)写进 Outbox,再把结局写进运行账本。
                    val result = Delivery.Result("result:job", "thread-a", "已经完成")
                    ResultDelivery.prepare(rig.outbox, rig.channel, peer, result, listOf(image))
                    rig.store.save(
                        StoredRun(RunId("job"), "thread-a", "目标", RunPhase.Aftercare,
                            reply = result.text, deliveryId = result.id, runSucceeded = true)
                    )
                    result
                },
                deliver = { pushing.complete(Unit); awaitCancellation() },
                settle = { },
            ).run()
        }
        // 推送卡在网络上时进程退出:可取消的交付被取消,已经落盘的 Outbox 批次保持原样。
        pushing.await()
        job.cancel()
        job.join()

        rig.recovery.recover()

        // 补送沿用原批次:图片文件和文字一起送出,不会退化成只有纯文本。
        assertEquals(listOf("result:job", "result:job:image:0"), rig.channel.sent.map { it.id })
        val sentImage = rig.channel.sent.filterIsInstance<Delivery.Image>().single()
        assertEquals("content://mika/result.png", sentImage.uri)
        assertEquals("结果.png", sentImage.name)
        assertEquals(RunPhase.Ended, rig.store.get(RunId("job"))?.phase)
        assertTrue(rig.conversations.turns("thread-a").isEmpty())
    }
}
