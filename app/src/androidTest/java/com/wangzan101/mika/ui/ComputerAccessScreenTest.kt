package com.wangzan101.mika.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.ChineseUi
import com.wangzan101.mika.core.remote.RemoteActivity
import com.wangzan101.mika.core.remote.RelayState
import com.wangzan101.mika.mcp.McpServerState
import com.wangzan101.mika.ui.theme.MikaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.wangzan101.mika.mcp.ui.ComputerAccessPage
import com.wangzan101.mika.mcp.ui.ComputerAccessUi

@RunWith(AndroidJUnit4::class)
class ComputerAccessScreenTest {
    @get:Rule(order = Int.MIN_VALUE) val chinese = ChineseUi()
    @get:Rule val compose = createComposeRule()

    private val example = ComputerAccessUi(
        McpServerState.Listening(8765), networkEnabled = true, usbEnabled = false, port = 8765,
        RemoteActivity(), listOf("192.168.1.23", "100.64.0.2"), "example-ui-test-value", "adb shell sh /example/connect-computer.sh",
    )
    private val state = mutableStateOf(example)
    private val networkChanges = mutableListOf<Boolean>()
    private val usbChanges = mutableListOf<Boolean>()
    private val portChanges = mutableListOf<Int>()
    private val copied = mutableListOf<String>()

    private var logOpened = 0
    private var docsOpened = 0

    private fun page(initial: ComputerAccessUi = example) {
        state.value = initial
        compose.setContent {
            MikaTheme {
                ComputerAccessPage(state.value, {}, usbChanges::add, networkChanges::add, portChanges::add, copied::add, {},
                    allowRows = { Text("Allow rows slot") }, onOpenDocs = { docsOpened++ },
                    relayGuide = { mcp -> Text(if (mcp) "Remote MCP guide" else "Remote CLI guide") },
                    onOpenLog = { logOpened++ })
            }
        }
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    @Test fun firstVisitExplainsAndCopiesOneInstructionForTheComputerAi() {
        page(example.copy(networkEnabled = false, usbEnabled = true, server = McpServerState.Listening(8765)))
        compose.onNodeWithText("还没连过电脑").assertIsDisplayed()
        compose.onNodeWithText("Claude Code", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("computer-copy-ai").performScrollTo().performClick()
        // 一段指引同时讲 Skill、CLI 和 MCP,由电脑上的 AI 自己选
        assertTrue(copied.single().contains("agent-quickstart"))
        assertTrue(copied.single().contains("MCP"))
        assertFalse(copied.single().contains(example.token!!))
        // 开关平铺,不再藏在「高级设置」后面
        compose.onNodeWithTag("mcp-usb").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("mcp-enabled").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Allow rows slot").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("高级设置").assertCountEquals(0)
        // 没开过任务,就没有「电脑交来的任务」入口
        compose.onNodeWithTag("remote-task-log-open").assertDoesNotExist()
        assertTrue(networkChanges.isEmpty()); assertTrue(usbChanges.isEmpty())
    }

    @Test fun switchesAndMoreRowsAreFlatOnThePage() {
        page(example.copy(networkEnabled = false))
        compose.onNodeWithTag("mcp-usb").performScrollTo().performClick()
        compose.onNodeWithTag("mcp-enabled").performScrollTo().performClick()
        assertEquals(listOf(true), usbChanges)
        assertEquals(listOf(true), networkChanges)
        // 令牌只在经网络或网关连接时出现
        compose.onNodeWithText("访问令牌").assertDoesNotExist()
        compose.runOnIdle { state.value = example }
        compose.onNodeWithText("访问令牌").performScrollTo().assertIsDisplayed()
        // 监听端口、电脑连接通知不在页面上
        compose.onAllNodesWithText("监听端口").assertCountEquals(0)
        compose.onAllNodesWithText("电脑连接通知").assertCountEquals(0)
    }

    // 「自己动手连」只是一行,点开文档;开了 Wi-Fi 时本机地址列在开关下面,点一下复制(不带令牌、不改开关)
    @Test fun manualOpensDocsAndWifiListsAddressesToCopy() {
        page(example.copy(networkEnabled = false))
        compose.onNodeWithTag("computer-manual").performScrollTo().performClick()
        assertEquals(1, docsOpened)
        compose.onAllNodesWithTag("computer-address").assertCountEquals(0)
        compose.runOnIdle { state.value = example }
        compose.onAllNodesWithTag("computer-address").assertCountEquals(2)
        tap("http://100.64.0.2:8765")
        assertEquals(listOf("http://100.64.0.2:8765"), copied)
        assertTrue(networkChanges.isEmpty()); assertTrue(usbChanges.isEmpty())
    }

    @Test fun connectedShowsTimeTaskLogEntryAndCompactConnectRows() {
        page(example.copy(activity = RemoteActivity(1, 1_700_000_000_000), logCount = 12))
        compose.onNodeWithText("已连上电脑").assertIsDisplayed()
        compose.onNodeWithText("上次请求", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Claude Code", substring = true).assertDoesNotExist()
        compose.onNodeWithText("再连一台电脑").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("12 条").assertIsDisplayed()
        compose.onNodeWithTag("remote-task-log-open").performClick()
        assertEquals(1, logOpened)
        compose.onNodeWithTag("computer-copy-ai").performScrollTo().performClick()
        assertTrue(copied.single().contains("agent-quickstart"))
    }

    // 「远程网关」进自己的一页:默认按终端命令给,换成 MCP 客户端就给 MCP 的;选哪个都不改别的连法
    @Test fun gatewayRowOpensItsOwnPage() {
        page(example.copy(networkEnabled = false, relayPaired = false))
        compose.onNodeWithText("未配对").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("computer-relay").performScrollTo().performClick()
        compose.onNodeWithText("Remote CLI guide").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("computer-mcp").performScrollTo().performClick()
        compose.onNodeWithText("Remote MCP guide").performScrollTo().assertIsDisplayed()
        assertTrue(networkChanges.isEmpty()); assertTrue(usbChanges.isEmpty())
    }

    @Test fun remoteOnlyStartupFailureIsShownUntilTheRelayStarts() {
        page(example.copy(networkEnabled = false, usbEnabled = false,
            server = McpServerState.Failed("test-start-denied"), relayEnabled = true, relayState = RelayState.Off))
        compose.onNodeWithText("没能开启：test-start-denied").assertIsDisplayed()
        compose.onNodeWithText("换个端口").assertIsDisplayed()
        compose.onNodeWithText("正在连接远程网关…").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(relayState = RelayState.Online) }
        compose.onNodeWithText("还没连过电脑").assertIsDisplayed()
        compose.onNodeWithText("没能开启：test-start-denied").assertDoesNotExist()
    }

    @Test fun remoteConnectionWaitsForActualRequestAndShowsRevocation() {
        page(example.copy(networkEnabled = false, server = McpServerState.Off, relayEnabled = true, relayState = RelayState.Online, logCount = 3))
        compose.onNodeWithText("等待电脑连接").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(activity = RemoteActivity(1, 1_700_000_000_000)) }
        compose.onNodeWithText("已连上电脑").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(relayState = RelayState.Unauthorized) }
        compose.onNodeWithText("配对已失效或被撤销，请重新配对网关").assertIsDisplayed()
    }

    @Test fun listeningWaitsForARequestAndOffOrFailureOverridesOldActivity() {
        page()
        compose.onNodeWithText("还没连过电脑").assertIsDisplayed()
        compose.onNodeWithText("已连上电脑").assertDoesNotExist()
        compose.runOnIdle { state.value = example.copy(activity = RemoteActivity(1, 1_700_000_000_000)) }
        compose.onNodeWithText("已连上电脑").assertIsDisplayed()
        compose.onNodeWithText("上次请求", substring = true).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(networkEnabled = false) }
        compose.onNodeWithText("电脑访问未开启").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(networkEnabled = true, server = McpServerState.Failed("port busy")) }
        compose.onNodeWithText("port busy", substring = true).assertIsDisplayed()
        compose.onNodeWithText("已连上电脑").assertDoesNotExist()
    }

}
