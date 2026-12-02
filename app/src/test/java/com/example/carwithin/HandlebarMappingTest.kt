package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BDD: Given 车把按键桥, When a gesture is decoded,
 * Then it maps to the CarLife 0x68008 hard-key code for the selected mode and swap setting.
 */
class HandlebarMappingTest {
    @Test
    fun `导航模式把上下翻映射为方向键`() {
        assertEquals(HandlebarMapping.KEY_DPAD_UP, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.UP, false))
        assertEquals(HandlebarMapping.KEY_DPAD_DOWN, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.DOWN, false))
        assertEquals(HandlebarMapping.KEY_DPAD_CENTER, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK, false))
        assertEquals(HandlebarMapping.KEY_BACK, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_DOUBLE, false))
        assertEquals(HandlebarMapping.KEY_HOME, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_LONG, false))
    }

    @Test
    fun `媒体模式映射为播放与切歌`() {
        assertEquals(HandlebarMapping.KEY_MEDIA_PREVIOUS, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.UP, false))
        assertEquals(HandlebarMapping.KEY_MEDIA_NEXT, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.DOWN, false))
        assertEquals(HandlebarMapping.KEY_MEDIA_PLAY_PAUSE, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.OK, false))
        assertNull(HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.OK_DOUBLE, false))
    }

    @Test
    fun `交换方向只影响上下翻`() {
        assertEquals(HandlebarMapping.KEY_DPAD_DOWN, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.UP, true))
        assertEquals(HandlebarMapping.KEY_DPAD_UP, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.DOWN, true))
        assertEquals(HandlebarMapping.KEY_DPAD_CENTER, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK, true))
    }

    @Test
    fun `模式按导航 媒体 混合循环`() {
        assertEquals(HandlebarMapping.MODE_MEDIA, HandlebarMapping.nextMode(HandlebarMapping.MODE_NAV))
        assertEquals(HandlebarMapping.MODE_MIX, HandlebarMapping.nextMode(HandlebarMapping.MODE_MEDIA))
        assertEquals(HandlebarMapping.MODE_NAV, HandlebarMapping.nextMode(HandlebarMapping.MODE_MIX))
    }
}
