package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BDD: Given the output menu, When the user picks 春风 5 寸 / 6.2 寸,
 * Then the CarLife request canvas and PXC flow follow the iOS profiles.
 */
class CfmotoModelTest {
    @Test
    fun `春风 5 寸 requests native canvas and pxc`() {
        val model = InstrumentModel.CFMOTO_FIVE
        assertTrue(model.isCfmoto)
        assertTrue(model.isEasyConn)
        assertEquals(800, model.requestWidth)
        assertEquals(386, model.requestHeight)
        assertEquals(30, model.requestFps)
        val (w, h) = model.requestSize(CarLifeCanvasPreset.ULTRAWIDE_1200)
        assertEquals(800, w)
        assertEquals(386, h)
        assertTrue(model.matches("CFMOTO-1234"))
        assertTrue(model.matches("DIRECT-go-CFMOTO-9999"))
        assertFalse(model.matches("ZEEHO-ABC123"))
    }

    @Test
    fun `春风 62 requests native canvas and pxc`() {
        val model = InstrumentModel.CFMOTO_62
        assertTrue(model.isCfmoto)
        assertEquals(1024, model.requestWidth)
        assertEquals(514, model.requestHeight)
        assertEquals(30, model.requestFps)
        assertEquals(1024 to 514, model.requestSize(CarLifeCanvasPreset.ULTRAWIDE_1200))
        assertTrue(model.matches("CFMOTO-62"))
    }

    @Test
    fun `generic easyconn and ninebot keep their request canvas`() {
        val generic = InstrumentModel.EASYCONN_PXC
        assertFalse(generic.isCfmoto)
        assertEquals(1200, generic.requestWidth) // selected canvas preset
        assertEquals(0, generic.requestFps)
        val ninebot = InstrumentModel.NINEBOT_FIVE
        assertEquals(InstrumentOutput.WIDTH, ninebot.requestWidth)
        assertFalse(ninebot.isCfmoto)
    }
}
