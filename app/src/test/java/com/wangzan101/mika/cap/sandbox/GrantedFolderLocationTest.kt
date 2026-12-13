package com.wangzan101.mika.cap.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantedFolderLocationTest {
    private val external = "com.android.externalstorage.documents"
    private val downloads = "com.android.providers.downloads.documents"
    private val volumes = mapOf("primary" to "/storage/emulated/10", "ABCD-1234" to "/storage/ABCD-1234")
    private fun location(authority: String, id: String) = grantedFolderLocation(authority, id, volumes::get)

    @Test fun sameNameInDifferentParentsAndVolumesHasDistinctLocations() {
        assertEquals("/storage/emulated/10/Download/Mika", location(external, "primary:Download/Mika"))
        assertEquals("/storage/emulated/10/Documents/Mika", location(external, "primary:Documents/Mika"))
        assertEquals("/storage/ABCD-1234/Download/Mika", location(external, "ABCD-1234:Download/Mika"))
        assertEquals("/storage/emulated/10/Download/学习 %2F", location(downloads, "raw:/storage/emulated/10/Download/学习 %2F"))
    }

    @Test fun opaqueIdentifiersAndMalformedPathsDoNotBecomeLocations() {
        assertNull(location("example.cloud", "primary:Download/Mika"))
        assertNull(location(downloads, "msd:123"))
        assertNull(location(external, "unmounted:Download/Mika"))
        assertNull(location(external, "primary:/Download/Mika"))
        assertNull(location(external, "primary:Download/../Mika"))
        assertNull(location(downloads, "raw:Download/Mika"))
    }

    @Test fun localVsRemoteAuthoritiesAndProviderHintsAreClassifiedClearly() {
        assertTrue(isLocalSafAuthority(external))
        assertTrue(isLocalSafAuthority(downloads))
        assertFalse(isLocalSafAuthority("com.google.android.apps.docs.storage"))
        assertFalse(isLocalSafAuthority(null))

        assertEquals("ABCD-1234/Notes", grantedFolderProvider(external, "ABCD-1234:Notes"))
        assertEquals("Google Drive", grantedFolderProvider("com.google.android.apps.docs.storage", "doc:1", "Google Drive"))
        assertEquals("com.example.cloud", grantedFolderProvider("com.example.cloud", "doc:1", null))
    }

    @Test fun largeSafDirectoryPaginatesBeyondTwoHundredItemsWithoutDrops() {
        val root = "/folders/111111111111111111111111"
        // Provider returns 250 items in reverse (unsorted) order.
        val allItems = (250 downTo 1).map { i ->
            SafChildItem("file-%03d.txt".format(i), directory = false, writable = true, size = i.toLong(), modifiedAt = 1000L + i)
        }
        val collected = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = paginateSafChildren(root, allItems.asSequence(), cursor, limit = 100)
            pages++
            collected += page.entries.map { it.name }
            cursor = page.nextCursor
            if (pages < 3) {
                assertTrue(page.truncated)
                assertEquals(100, page.entries.size)
            } else {
                assertFalse(page.truncated)
                assertEquals(50, page.entries.size)
                assertNull(page.nextCursor)
            }
        } while (cursor != null)

        assertEquals(3, pages)
        assertEquals((1..250).map { "file-%03d.txt".format(it) }, collected)
    }

    @Test fun paginationExcludesDuplicatesInvalidNamesAndReportsScanOrLoadingTruncation() {
        val root = "/folders/111111111111111111111111"
        val items = listOf(
            SafChildItem("dup.txt", false, true, 1, null),
            SafChildItem("dup.txt", false, true, 2, null),
            SafChildItem("bad/name.txt", false, true, 3, null),
            SafChildItem("ok.txt", false, true, 4, 1700000000000L),
        )
        val page = paginateSafChildren(root, items.asSequence(), cursor = null, limit = 10, providerLoading = true)
        assertEquals(listOf("$root/ok.txt"), page.entries.map { it.path })
        assertEquals(1700000000000L, page.entries.single().modifiedAt)
        assertTrue(page.truncated)
        assertEquals("provider_loading", page.reason)

        val scanLimited = paginateSafChildren(root, items.asSequence(), cursor = null, limit = 10, scanLimit = 2)
        assertTrue(scanLimited.truncated)
        assertEquals("scan_limit", scanLimited.reason)
    }
}
