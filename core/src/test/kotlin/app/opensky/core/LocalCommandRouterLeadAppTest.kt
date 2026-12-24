package app.opensky.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalCommandRouterLeadAppTest {

    private val router = LocalCommandRouter()

    @Test
    fun extractsLeadingAppFromCompoundChineseGoal() {
        assertEquals(
            "抖音",
            router.extractLeadingAppLaunch("打开抖音，搜索雷军，给他的最新视频点个赞，评论666")
        )
        assertEquals(
            "微信",
            router.extractLeadingAppLaunch("请帮我进入微信然后给张三发消息")
        )
        assertEquals(
            "小红书",
            router.extractLeadingAppLaunch("启动小红书去搜旅游攻略")
        )
    }

    @Test
    fun extractsLeadingAppFromCompoundEnglishGoal() {
        assertEquals(
            "Douyin",
            router.extractLeadingAppLaunch("open Douyin and search Lei Jun")
        )
        assertEquals(
            "Spotify",
            router.extractLeadingAppLaunch("launch Spotify app, play jazz")
        )
    }

    @Test
    fun skipsAtomicAppLaunchAndSystemSettings() {
        assertNull(router.extractLeadingAppLaunch("打开抖音"))
        assertNull(router.extractLeadingAppLaunch("open Douyin"))
        assertNull(router.extractLeadingAppLaunch("打开蓝牙设置，连接耳机"))
        assertNull(router.extractLeadingAppLaunch("open settings and enable wifi"))
    }
}
