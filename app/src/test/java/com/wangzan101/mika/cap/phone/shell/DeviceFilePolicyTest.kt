package com.wangzan101.mika.cap.phone.shell

import org.junit.Assert.*
import org.junit.Test

class DeviceFilePolicyTest {
    @Test fun onlyRegularFilesDirectlyInThisUsersDownloadCanBeListedSearchedOrOpened() {
        val policy = DeviceFilePolicy(10, true)
        assertEquals("/storage/emulated/10/Download", policy.root)
        assertTrue(policy.allows("report.pdf", true))
        assertFalse(policy.allows("WeChat", false))
        for (name in listOf("QQ/report.pdf", "../report.pdf", "..", "/sdcard/Download/report.pdf"))
            assertFalse(policy.allows(name, true))
        assertFalse(DeviceFilePolicy(10, false).allows("report.pdf", true))
    }
}
