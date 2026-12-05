package com.wangzan101.mika.task

/**
 * 终态归属与用户取消之间的原子仲裁边界。
 *
 * 任务一旦产出终态并 [claim],结果就不可逆转地属于这次运行:此后的「停止当前任务」或全局暂停
 * 只能作用于还没确定终态的其它运行—[cancelUnlessOwned] 返回 false,调用方不得再置 stopPressed、
 * 取消子任务或 job.cancel。反过来,取消先到([cancelUnlessOwned] 成功)则这次运行按取消收尾,
 * 后到的 [claim] 返回 false。
 *
 * 两侧都在同一把锁里换状态,所以不存在「终态已经定了、却还被取消覆盖」的窗口。判定只看状态,
 * 不拿时间戳,也不靠延长睡眠。
 */
internal class OutcomeOwnership {
    enum class State { Open, CancelClaimed, OutcomeOwned }

    private val lock = Any()
    @Volatile private var state = State.Open

    /** 只读的当前状态,便于断言与排查。 */
    val current: State get() = synchronized(lock) { state }

    /**
     * 产出终态的一方认领这次运行。用户取消已经先到时返回 false,调用方应按取消收尾,
     * 不能把这一刻的结果算作这次运行的结局。
     */
    fun claim(): Boolean = synchronized(lock) {
        if (state != State.Open) return false
        state = State.OutcomeOwned
        true
    }

    /**
     * 用户停止 / 全局暂停的仲裁点。终态已归属这次运行就整个不执行 [cancel](返回 false);
     * 否则记下取消归属并执行它(返回 true)。
     *
     * [cancel] 在锁外执行:这里只保证「检查与认领」是原子的,真正的取消动作不会占着锁。
     * 重复点停止时取消仍会再跑一次,保持原有「多按一次也有效」的行为。
     */
    fun cancelUnlessOwned(cancel: () -> Unit): Boolean {
        synchronized(lock) {
            if (state == State.OutcomeOwned) return false
            state = State.CancelClaimed
        }
        cancel()
        return true
    }
}
