package com.wangzan101.mika.files.ui

import com.wangzan101.mika.core.workspace.DeviceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceFileBrowserTest {
    private val rootId = "/folders/a1b2c3d4e5f6a1b2c3d4e5f6"
    private val rootNames = mapOf(rootId to "Docs", "/folders/download" to "Download")

    @Test
    fun relativeSubdirReturnsNestedSubdirectoryWithoutRootPrefix() {
        assertEquals(
            "2026/Invoices",
            relativeSubdir("$rootId/2026/Invoices/report.pdf", rootId),
        )
        assertEquals(
            "2026/Invoices",
            relativeSubdir("$rootId/2026/Invoices/report.pdf", "$rootId/"),
        )
    }

    @Test
    fun relativeSubdirMapsGlobalSearchResultsToReadableRootNames() {
        assertEquals(
            "Docs/2026/Invoices",
            relativeSubdir("$rootId/2026/Invoices/report.pdf", null, rootNames),
        )
        assertEquals(
            "Download",
            relativeSubdir("/folders/download/bill.pdf", null, rootNames),
        )
    }

    @Test
    fun relativeSubdirReturnsNullForDirectChildOrOutsideRoot() {
        assertNull(relativeSubdir("$rootId/report.pdf", rootId))
        assertNull(relativeSubdir("/folders/other/report.pdf", rootId))
        assertNull(relativeSubdir("${rootId}extra/a.pdf", rootId))
    }

    @Test
    fun crumbsIntoDirectoryBuildsIntermediateSegmentsFromScopedAndGlobalSearch() {
        val base = listOf(DeviceBreadcrumb("Docs", rootId))
        val entry = DeviceFileEntry(
            name = "Invoices",
            path = "$rootId/Work/Invoices",
            isDirectory = true,
        )
        assertEquals(
            listOf(
                DeviceBreadcrumb("Docs", rootId),
                DeviceBreadcrumb("Work", "$rootId/Work"),
                DeviceBreadcrumb("Invoices", "$rootId/Work/Invoices"),
            ),
            crumbsIntoDirectory(base, rootId, entry, rootNames),
        )
        assertEquals(
            listOf(
                DeviceBreadcrumb("Docs", rootId),
                DeviceBreadcrumb("Work", "$rootId/Work"),
                DeviceBreadcrumb("Invoices", "$rootId/Work/Invoices"),
            ),
            crumbsIntoDirectory(emptyList(), null, entry, rootNames),
        )
    }
}
