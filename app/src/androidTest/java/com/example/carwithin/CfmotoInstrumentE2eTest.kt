package com.example.carwithin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BDD end-to-end test for the 春风 (CFMOTO) PXC instrument output on Android.
 *
 * Given a fake 春风 dashboard reachable on loopback that follows the real PXC wire protocol
 * (0x70000010 probe -> 0x70000011 ack, reverse connect on 10922/10921/10920, identity + media
 * handshake, per-frame 114 pull), When [EasyConnPxcConnection] runs the CFMoto path
 * (fixed gateway, no mDNS), Then it negotiates the native instrument size and pushes H.264 frames.
 */
@RunWith(AndroidJUnit4::class)
class CfmotoInstrumentE2eTest {

    private lateinit var fake: FakeCfmotoDashboard

    @Before
    fun setUp() {
        fake = FakeCfmotoDashboard()
    }

    @After
    fun tearDown() {
        fake.close()
    }

    @Test
    fun fiveInchDashboardHandshakeNegotiatesNativeSizeAndPullsFrame() {
        runScenario(width = 800, height = 386, fps = 30, expectWidth = 800, expectHeight = 386, expectFps = 30)
    }

    @Test
    fun sixTwoInchDashboardRoundsHeightAndPullsFrame() {
        runScenario(width = 1024, height = 515, fps = 30, expectWidth = 1024, expectHeight = 514, expectFps = 30)
    }

    private fun runScenario(width: Int, height: Int, fps: Int, expectWidth: Int, expectHeight: Int, expectFps: Int) {
        fake.config = intArrayOf(width, height, fps)
        fake.start()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = Target("CFMOTO-TEST", "02:00:00:00:00:01")
        val loop = InetAddress.getByName("127.0.0.1") as java.net.Inet4Address
        val route = P2pController.Route(target, "lo", loop, loop, null)
        val connection = EasyConnPxcConnection(
            context, route,
            object : MirrorSession.Listener {
                override fun log(message: String) {}
                override fun stats(message: String) {}
                override fun finished() {}
            },
            "127.0.0.1", false,
        )
        try {
            connection.start()
            assertEquals(expectWidth, connection.negotiatedWidth)
            assertEquals(expectHeight, connection.negotiatedHeight)
            assertEquals(expectFps, connection.negotiatedFps)
            assertTrue("unknown control frame should be acked cmd+1 (CFDL26-class dash)", fake.cfdNotifyLatch.await(2, TimeUnit.SECONDS))

            val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)
            connection.sendAvc(frame)
            assertEquals(true, fake.frameLatch.await(5, TimeUnit.SECONDS))
            assertArrayEquals(frame, fake.receivedFrame())
        } finally {
            connection.close()
        }
    }
}

/** Minimal fake 春风 dashboard implementing the PXC reverse-TCP handshake on loopback. */
private class FakeCfmotoDashboard {
    private val server = ServerSocket(10930, 1, InetAddress.getByName("127.0.0.1"))
    private var control = Socket()
    private var media = Socket()
    private var video = Socket()
    @Volatile var config = intArrayOf(800, 386, 30)
    @Volatile private var received: ByteArray? = null
    @Volatile var error: Throwable? = null
    val frameLatch = CountDownLatch(1)
    val cfdNotifyLatch = CountDownLatch(1)
    private var worker: Thread? = null

    fun start() {
        val t = Thread({ run() }, "fake-cfmoto")
        worker = t
        t.start()
    }

    private fun run() {
        try {
            server.accept().use { probe ->
                val request = TailingProtocol.read(probe.getInputStream(), true)
                check(request.command() == 0x70000010) { "expected probe 0x70000010, got ${request.command()}" }
                val out = probe.getOutputStream()
                out.write(TailingProtocol.message(0x70000011, "{\"status\":true}"))
                out.flush()
            }
            control.connect(InetSocketAddress("127.0.0.1", 10922))
            media.connect(InetSocketAddress("127.0.0.1", 10921))
            video.connect(InetSocketAddress("127.0.0.1", 10920))

            // Identity handshake on control.
            control.getOutputStream().write(
                TailingProtocol.message(0x10010, "{\"HUName\":\"CFMOTO-5\",\"HUID\":\"TESTHUID12345\"}")
            )
            control.getOutputStream().flush()
            TailingProtocol.read(control.getInputStream(), true) // 0x10011 reply

            // CFDL26-class dash behaviour: an unknown even control frame must be acked with cmd+1,
            // otherwise the newer dashboard stays silent and never opens the media ports.
            control.soTimeout = 4000
            control.getOutputStream().write(TailingProtocol.message(0x10750, "{}"))
            control.getOutputStream().flush()
            val unknownAck = TailingProtocol.read(control.getInputStream(), true)
            check(unknownAck.command() == 0x10751) {
                "expected 0x10751 ack for unknown 0x10750, got 0x" + Integer.toHexString(unknownAck.command())
            }
            control.soTimeout = 0
            cfdNotifyLatch.countDown()

            // Media configuration + stream start.
            val body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(config[0].toShort()).putShort(config[1].toShort())
                .putInt(config[2]).putInt(2).array()
            media.getOutputStream().write(TailingProtocol.auxiliary(16, 1, body))
            media.getOutputStream().flush()
            TailingProtocol.readAuxiliary(media.getInputStream()) // 17 reply
            media.getOutputStream().write(TailingProtocol.auxiliary(112, 2, null))
            media.getOutputStream().flush()
            TailingProtocol.readAuxiliary(media.getInputStream()) // 113 reply

            // Ask the phone for one frame, then read the length-prefixed H.264 access unit.
            video.getOutputStream().write(TailingProtocol.auxiliary(114, 3, null))
            video.getOutputStream().flush()
            val lengthBytes = readFully(video.getInputStream(), 4)
            val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.LITTLE_ENDIAN).int
            received = readFully(video.getInputStream(), length)
            frameLatch.countDown()
        } catch (t: Throwable) {
            error = t
            frameLatch.countDown()
        }
    }

    fun receivedFrame(): ByteArray? {
        error?.let { throw AssertionError("fake dashboard failed", it) }
        return received
    }

    fun close() {
        runCatching { server.close() }
        runCatching { control.close() }
        runCatching { media.close() }
        runCatching { video.close() }
        worker?.interrupt()
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(buffer, offset, size - offset)
            if (read < 0) throw java.io.EOFException("dashboard closed early")
            offset += read
        }
        return buffer
    }
}
