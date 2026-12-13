package com.wangzan101.mika.cap.sandbox

import org.junit.Assert.*
import org.junit.Test

class GrantedFolderPaginationTest {
    private val valid: (String) -> Boolean = { it.isNotEmpty() && '/' !in it && it != "." && it != ".." }

    @Test fun paginatesOverTwoHundredEntriesInDeterministicNameOrderAcrossPages() {
        val allNames = (1..350).map { "item-%03d.jpg".format(it) }
        val shuffled = allNames.reversed()

        val collected = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val page = paginateSafEntries(shuffled.iterator(), { it }, valid, afterName = cursor, limit = 128)
            pages++
            collected += page.entries
            if (page.nextCursor == null) {
                assertFalse(page.truncated)
                break
            }
            assertTrue(page.truncated)
            cursor = page.nextCursor
        }

        assertEquals(3, pages)
        assertEquals(allNames, collected)
    }

    @Test fun excludesDuplicateAndInvalidNamesAndReportsTruncationWithoutSkippingItems() {
        val raw = listOf("f.txt", "dup.txt", "b/bad.txt", "c.txt", "a.txt", "dup.txt", "..", "e.txt", "d.txt")

        val collected = mutableListOf<String>()
        var cursor: String? = null
        while (true) {
            val page = paginateSafEntries(raw.iterator(), { it }, valid, afterName = cursor, limit = 2)
            assertTrue(page.truncated)
            collected += page.entries
            cursor = page.nextCursor ?: break
        }

        assertEquals(listOf("a.txt", "c.txt", "d.txt", "e.txt", "f.txt"), collected)
    }

    @Test fun handlesAllWindowItemsDuplicatedBeforeOverflowWithoutLoopOrSkip() {
        // With limit=2 (window=3): a, b, c enter window, d sets overflowMin, then a, b, c all duplicate.
        val raw = listOf("a", "b", "c", "d", "a", "b", "c", "e")

        val p1 = paginateSafEntries(raw.iterator(), { it }, valid, afterName = null, limit = 2)
        assertTrue(p1.entries.isEmpty())
        assertEquals("c", p1.nextCursor)
        assertTrue(p1.truncated)

        val p2 = paginateSafEntries(raw.iterator(), { it }, valid, afterName = p1.nextCursor, limit = 2)
        assertEquals(listOf("d", "e"), p2.entries)
        assertNull(p2.nextCursor)
        assertFalse(p2.truncated)
    }

    @Test fun reportsTruncationWhenProviderLoadingOrScanLimitHit() {
        val loading = paginateSafEntries(listOf("a.txt", "b.txt").iterator(), { it }, valid, afterName = null, limit = 10, providerLoading = true)
        assertEquals(listOf("a.txt", "b.txt"), loading.entries)
        assertNull(loading.nextCursor)
        assertTrue(loading.truncated)

        val capped = paginateSafEntries(listOf("d", "c", "b", "a").iterator(), { it }, valid, afterName = null, limit = 10, maxScan = 2)
        assertEquals(listOf("c", "d"), capped.entries)
        assertTrue(capped.truncated)
    }
}
