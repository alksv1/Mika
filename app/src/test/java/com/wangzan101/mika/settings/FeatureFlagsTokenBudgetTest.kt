package com.wangzan101.mika.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class FeatureFlagsTokenBudgetTest {
    /** 主动能力每日上限由 Mika 定:200,000;以前存过别的值也按默认。 */
    @Test fun proactiveDailyBudgetIsFixedAt200k() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        prefs.edit().putLong("proactive_daily_token_budget", 50_000L).commit()
        assertEquals(200_000L, FeatureFlags(prefs).proactiveDailyTokenBudget())
    }
}
