package com.wangzan101.mika.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureFlagsDeviceFilesTest {
    @Test fun defaultsOnAndPersistsChanges() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val flags = FeatureFlags(prefs)
        assertTrue(flags.deviceFiles())
        flags.setDeviceFiles(false)
        assertFalse(FeatureFlags(prefs).deviceFiles())
        flags.setDeviceFiles(true)
        assertTrue(FeatureFlags(prefs).deviceFiles())
    }
}
