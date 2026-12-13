package com.wangzan101.mika.files.ui

import org.junit.Assert.*
import org.junit.Test

class DeviceDirectoryRowsTest {
    private fun grant(
        path: String,
        uri: String,
        name: String,
        location: String? = null,
        provider: String? = null,
        available: Boolean = true,
        writable: Boolean = false,
    ) = FolderGrantInfo(path, uri, name, location, provider, available, writable)

    @Test fun rowsCarrySingleFieldDescriptionsAndReadWriteStatus() {
        val rows = directoryRows(
            grants = listOf(
                grant("/folders/aaaa", "content://tree/work", "Work", "/storage/emulated/0/Documents/Work", writable = true),
                grant("/folders/bbbb", "content://tree/gone", "Old", "/storage/emulated/0/Old", available = false, writable = true),
            ),
            descriptions = mapOf("/folders/aaaa" to "Invoices and receipts"),
        )
        assertEquals(2, rows.size)
        assertEquals("Invoices and receipts", rows[0].description)
        assertTrue(rows[0].available && rows[0].writable)
        assertFalse(rows[0].showDisambiguator)
        assertFalse(rows[1].available)
        assertFalse(rows[1].writable)
    }

    @Test fun sameNameGrantsAreNeverMergedAndShowDisambiguators() {
        val rows = directoryRows(
            grants = listOf(
                grant("/folders/aaaa", "content://tree/local", "Notes", location = "/storage/emulated/0/Documents/Notes"),
                grant("/folders/bbbb", "content://tree/sd", "Notes", location = "/storage/ABCD-1234/Notes"),
                grant("/folders/cccc", "content://tree/drive", "Notes", provider = "Google Drive"),
            ),
            descriptions = mapOf("/folders/cccc" to "Cloud notes"),
        )
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.showDisambiguator })
        assertEquals(
            listOf("/storage/emulated/0/Documents/Notes", "/storage/ABCD-1234/Notes", "Google Drive"),
            rows.map { it.locationOrProvider },
        )
        assertEquals(listOf("", "", "Cloud notes"), rows.map { it.description })
    }
}
