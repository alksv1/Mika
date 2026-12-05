package com.wangzan101.mika.task

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 终态之后的收尾顺序:
 * 1. [bookkeep] 在 [NonCancellable] 里把交付所需的本地持久化按顺序做完(先落整份交付、再记结局),
 *    返回接下来要交付的东西;返回 null 表示落盘失败,跳过交付;
 * 2. [deliver] 可取消地做网络交付(远程渠道推送等),不把网络发送永久钉在 NonCancellable 上;
 * 3. 不论交付成功、失败还是被取消,[settle] 都在 [NonCancellable] 里跑完。
 *
 * 这样用户停止 / 全局暂停或服务退出都不会跳过收口与 slot 释放,而网络发送也不会把关服卡死;
 * 进程被杀时由持久化回执与 RunRecovery 接住。
 */
internal class RunFinishSequence<T>(
    private val bookkeep: suspend () -> T?,
    private val deliver: suspend (T) -> Boolean,
    private val settle: suspend (delivered: Boolean) -> Unit,
) {
    /** 返回是否送达;交付被取消时异常照旧外抛,但 [settle] 已经跑完。 */
    suspend fun run(): Boolean {
        var delivered = false
        try {
            val prepared = withContext(NonCancellable) { bookkeep() } ?: return false
            delivered = deliver(prepared)
            return delivered
        } finally {
            withContext(NonCancellable) { settle(delivered) }
        }
    }
}
