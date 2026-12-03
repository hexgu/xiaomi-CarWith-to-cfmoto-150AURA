package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BDD: Given 车把按键桥, When a gesture is decoded,
 * Then it maps to the CarLife 0x68008 hard-key enum used by the phone side (nav/media/mix),
 * or to a vertical swipe amount in the touch mode, honoring the swap setting.
 */
class HandlebarMappingTest {
    @Test
    fun `导航模式默认发 CarLife 枚举码而不是 Android 码`() {
        assertEquals(HandlebarMapping.CL_UP, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.UP, false))
        assertEquals(HandlebarMapping.CL_DOWN, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.DOWN, false))
        assertEquals(HandlebarMapping.CL_OK, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK, false))
        assertEquals(HandlebarMapping.CL_BACK, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_DOUBLE, false))
        assertEquals(HandlebarMapping.CL_HOME, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_LONG, false))
    }

    @Test
    fun `旧 Android 码仍可切换对照`() {
        val protocol = HandlebarMapping.PROTOCOL_ANDROID
        assertEquals(HandlebarMapping.KEY_DPAD_UP, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.UP, false, protocol))
        assertEquals(HandlebarMapping.KEY_DPAD_DOWN, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.DOWN, false, protocol))
        assertEquals(HandlebarMapping.KEY_DPAD_CENTER, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK, false, protocol))
        assertEquals(HandlebarMapping.KEY_BACK, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_DOUBLE, false, protocol))
        assertEquals(HandlebarMapping.KEY_HOME, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK_LONG, false, protocol))
    }

    @Test
    fun `媒体模式映射为切歌`() {
        assertEquals(HandlebarMapping.CL_SEEK_SUB, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.UP, false))
        assertEquals(HandlebarMapping.CL_SEEK_ADD, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.DOWN, false))
        assertEquals(HandlebarMapping.CL_OK, HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.OK, false))
        assertNull(HandlebarMapping.keyCode(HandlebarMapping.MODE_MEDIA, HandlebarGesture.OK_DOUBLE, false))
    }

    @Test
    fun `交换方向只影响上下翻`() {
        assertEquals(HandlebarMapping.CL_DOWN, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.UP, true))
        assertEquals(HandlebarMapping.CL_UP, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.DOWN, true))
        assertEquals(HandlebarMapping.CL_OK, HandlebarMapping.keyCode(HandlebarMapping.MODE_NAV, HandlebarGesture.OK, true))
    }

    @Test
    fun `触摸模式给出纵向滑动距离并支持反向`() {
        assertEquals(0.30f, HandlebarMapping.scrollAmount(HandlebarGesture.UP, false)!!, 0.0001f)
        assertEquals(-0.30f, HandlebarMapping.scrollAmount(HandlebarGesture.DOWN, false)!!, 0.0001f)
        assertEquals(-0.60f, HandlebarMapping.scrollAmount(HandlebarGesture.UP_DOUBLE, true)!!, 0.0001f)
        assertNull(HandlebarMapping.scrollAmount(HandlebarGesture.OK, false))
        assertNull(HandlebarMapping.keyCode(HandlebarMapping.MODE_SCROLL, HandlebarGesture.UP, false))
    }

    @Test
    fun `直连方向键按协议翻译成 CarLife 枚举`() {
        assertEquals(HandlebarMapping.CL_UP, HandlebarMapping.fromAndroidKeyCode(HandlebarMapping.KEY_DPAD_UP))
        assertEquals(HandlebarMapping.CL_DOWN, HandlebarMapping.fromAndroidKeyCode(HandlebarMapping.KEY_DPAD_DOWN))
        assertEquals(HandlebarMapping.CL_OK, HandlebarMapping.fromAndroidKeyCode(HandlebarMapping.KEY_DPAD_CENTER))
        assertEquals(HandlebarMapping.CL_BACK, HandlebarMapping.fromAndroidKeyCode(HandlebarMapping.KEY_BACK))
        assertNull(HandlebarMapping.fromAndroidKeyCode(999))
    }

    @Test
    fun `自检按钮按当前协议取码`() {
        assertEquals(HandlebarMapping.CL_DOWN, HandlebarMapping.testCode("down", HandlebarMapping.PROTOCOL_CARLIFE))
        assertEquals(HandlebarMapping.CL_SEEK_ADD, HandlebarMapping.testCode("next", HandlebarMapping.PROTOCOL_CARLIFE))
        assertEquals(HandlebarMapping.CL_OK, HandlebarMapping.testCode("ok", HandlebarMapping.PROTOCOL_CARLIFE))
        assertEquals(HandlebarMapping.KEY_MEDIA_NEXT, HandlebarMapping.testCode("next", HandlebarMapping.PROTOCOL_ANDROID))
    }

    @Test
    fun `模式按导航 媒体 混合 触摸滑动循环`() {
        assertEquals(HandlebarMapping.MODE_MEDIA, HandlebarMapping.nextMode(HandlebarMapping.MODE_NAV))
        assertEquals(HandlebarMapping.MODE_MIX, HandlebarMapping.nextMode(HandlebarMapping.MODE_MEDIA))
        assertEquals(HandlebarMapping.MODE_SCROLL, HandlebarMapping.nextMode(HandlebarMapping.MODE_MIX))
        assertEquals(HandlebarMapping.MODE_NAV, HandlebarMapping.nextMode(HandlebarMapping.MODE_SCROLL))
    }
}
