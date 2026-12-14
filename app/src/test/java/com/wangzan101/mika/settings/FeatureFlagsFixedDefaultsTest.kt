package com.wangzan101.mika.settings

import com.wangzan101.mika.task.ParallelCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 任务运行里不放出来的那些由 Mika 定:一律是默认值,以前存过的旧值不再读。 */
class FeatureFlagsFixedDefaultsTest {
    @Test fun oldStoredValuesAreIgnored() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        prefs.edit()
            .putBoolean("keep_screen_on", false).putBoolean("mute_target", false)
            .putBoolean("animations_off_in_tasks", true).putBoolean("pip_operate", false)
            .putInt("parallel_max", 1).putInt("task_step_limit", 60).putInt("trigger_run_limit_minutes", 30)
            .putInt("sandbox_budget_limit_minutes", 120).putInt("attachment_file_limit_mb", 1024).putInt("workspace_limit_gb", 16)
            .commit()
        val flags = FeatureFlags(prefs)
        assertTrue(flags.keepScreenOn())
        assertTrue(flags.muteTarget())
        assertFalse(flags.animationsOffInTasks())
        assertTrue(flags.pipOperate())
        assertEquals(ParallelCapability.DEFAULT_MAX, flags.parallelMax())
        assertNull(flags.taskStepLimit())
        assertNull(flags.triggerRunMinutes())
        assertEquals(com.wangzan101.mika.core.cap.sandbox.SANDBOX_BUDGET_MS, flags.sandboxBudgetMinutes() * 60_000L)
        assertEquals(com.wangzan101.mika.cap.sandbox.Attachments.MAX_BYTES, flags.attachmentMaxBytes())
        assertEquals(com.wangzan101.mika.core.cap.sandbox.SANDBOX_WORKSPACE_MAX_BYTES, flags.workspaceMaxBytes())
    }
}
