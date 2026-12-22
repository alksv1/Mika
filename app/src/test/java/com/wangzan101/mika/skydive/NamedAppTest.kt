package com.wangzan101.mika.skydive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NamedAppTest {
    private val apps = listOf("com.tencent.mm" to "微信", "com.tencent.mm" to "WeChat", "com.tencent.weread" to "微信读书", "com.android.settings" to "设置", "x" to "X", "com.android.vending" to "Play 商店")

    /** 话里点了名就认出来;几个都出现时取最长的名字;一个字的名字不算。 */
    @Test fun picksTheLongestNamedApp() {
        assertEquals("com.tencent.mm", namedApp("打开微信给张三发个消息", apps))
        assertEquals("com.tencent.mm", namedApp("Open WeChat and check messages", apps))
        assertEquals("com.tencent.weread", namedApp("在微信读书里找三体", apps))
        assertEquals("com.android.settings", namedApp("打开设置看电池", apps))
        assertEquals("com.android.vending", namedApp("open play 商店 and search", apps))
        assertNull(namedApp("帮我点个外卖", apps))
        assertNull(namedApp("x marks the spot", apps))
    }
}
