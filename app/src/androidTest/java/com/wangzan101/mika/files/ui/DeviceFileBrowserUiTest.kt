package com.wangzan101.mika.files.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilePage
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilesPort
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.task.DeviceImportRecord
import com.wangzan101.mika.ui.theme.MikaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceFileBrowserUiTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()
    @get:Rule val compose = createComposeRule()

    private class FakeDeviceFiles : DeviceFilesPort {
        private val root = "/folders/a1b2c3d4e5f6a1b2c3d4e5f6"
        override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage = when (path) {
            null -> DeviceFilePage(listOf(DeviceFileEntry("Docs", root, isDirectory = true, description = "工作资料")))
            root -> DeviceFilePage(
                listOf(
                    DeviceFileEntry("Work", "$root/Work", isDirectory = true),
                    DeviceFileEntry("notes.txt", "$root/notes.txt", isDirectory = false, size = 128),
                ),
            )
            "$root/Work" -> DeviceFilePage(
                listOf(
                    DeviceFileEntry("VeryDeepFolderName", "$root/Work/VeryDeepFolderName", isDirectory = true),
                ),
            )
            "$root/Work/VeryDeepFolderName" -> DeviceFilePage(
                listOf(
                    DeviceFileEntry("report.pdf", "$root/Work/VeryDeepFolderName/report.pdf", isDirectory = false, size = 2048),
                ),
            )
            else -> DeviceFilePage(emptyList())
        }

        override suspend fun importFile(path: String, workspace: String): DeviceFileImport = DeviceFileImport("/workspace/inbox/a", 1)

        override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult = DeviceFileSearchResult(
            entries = listOf(
                DeviceFileEntry("VeryDeepFolderName", "$root/Work/VeryDeepFolderName", isDirectory = true),
                DeviceFileEntry("report.pdf", "$root/Work/VeryDeepFolderName/report.pdf", isDirectory = false, size = 2048),
            ),
            visited = 4,
            truncated = true,
            searched = listOf(root),
        )
    }

    @Test
    fun breadcrumbsNavigationSelectionSearchAndHistoryWork() {
        val root = "/folders/a1b2c3d4e5f6a1b2c3d4e5f6"
        val added = mutableListOf<List<String>>()
        var closed = false
        val records = listOf(
            DeviceImportRecord(
                id = "r1",
                conversationId = "c1",
                sourcePath = "$root/old.png",
                workspacePath = "/workspace/inbox/old.png",
                size = 512,
                importedAt = 1_700_000_000_000L,
                sourceModifiedSeconds = null,
                sourceModifiedNanos = null,
            ),
        )
        compose.setContent {
            MikaTheme {
                DeviceFileBrowserDialog(
                    files = FakeDeviceFiles(),
                    records = records,
                    onAddSelected = { added += it },
                    onClose = { closed = true },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Docs").assertIsDisplayed()
        compose.onNodeWithText("工作资料").assertIsDisplayed()
        compose.onNodeWithTag("device-browser-add").assertIsNotEnabled()

        compose.onNodeWithText("Docs").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("notes.txt").performClick()
        compose.onNodeWithText("Work").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("VeryDeepFolderName").performClick()
        compose.waitForIdle()

        compose.onNode(hasText("VeryDeepFolderName") and hasAnyAncestor(hasTestTag("device-browser-breadcrumbs")))
            .assertIsDisplayed()
        compose.onNodeWithText("report.pdf").performClick()
        compose.onNodeWithTag("device-browser-add").assertIsEnabled()
        compose.onNodeWithText("添加已选文件（2）").assertIsDisplayed()

        compose.onNode(hasText("Docs") and hasAnyAncestor(hasTestTag("device-browser-breadcrumbs")))
            .performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("device-browser-search").performTextInput("report")
        compose.onNodeWithTag("device-browser-search-submit").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Work/VeryDeepFolderName").assertIsDisplayed()
        compose.onNodeWithText("VeryDeepFolderName").performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Work") and hasAnyAncestor(hasTestTag("device-browser-breadcrumbs")))
            .assertIsDisplayed()
        compose.onNode(hasText("VeryDeepFolderName") and hasAnyAncestor(hasTestTag("device-browser-breadcrumbs")))
            .assertIsDisplayed()

        compose.onNodeWithTag("device-browser-history-toggle").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("old.png").assertIsDisplayed()
        compose.onNodeWithTag("device-browser-history-toggle").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("device-browser-add").performClick()
        assertEquals(
            listOf(listOf("$root/notes.txt", "$root/Work/VeryDeepFolderName/report.pdf")),
            added,
        )

        compose.onNodeWithTag("device-browser-cancel").performClick()
        assertTrue(closed)
    }
}
