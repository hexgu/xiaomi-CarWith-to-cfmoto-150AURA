package com.example.carwithin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * BDD end-to-end test of the CFMOTO H.264 passthrough fast path.
 *
 * Given CarLife already produces H.264 at the dashboard's negotiated canvas,
 * When [MirrorSession] runs with a raw tap, Then it forwards every access unit byte-for-byte
 * to the dashboard without decoding or re-encoding (which is what removes the phone-side lag).
 */
@RunWith(AndroidJUnit4::class)
class PassthroughE2eTest {

    @Test
    fun givenCarLifeCanvasMatchesDashboard_thenFramesAreForwardedUnchanged() {
        val frames = listOf(
            annexB(0x65, 11, 12, 13),
            annexB(0x41, 21, 22, 23),
            annexB(0x41, 31, 32, 33),
        )
        val fake = FakePullingDashboard(frames.size)
        fake.start()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = Target("CFMOTO-PT", "02:00:00:00:00:02")
        val loop = InetAddress.getByName("127.0.0.1") as java.net.Inet4Address
        val route = P2pController.Route(target, "lo", loop, loop, null)
        val tap = QueueTap(frames, 1024, 514)
        var failure: Throwable? = null
        val session = MirrorSession(
            context, route, null, false, StreamProfile.cfmoto62(), null,
            object : MirrorSession.Listener {
                override fun log(message: String) {}
                override fun stats(message: String) {}
                override fun finished() {}
            },
            "127.0.0.1", false, tap,
        )
        val worker = Thread({ runCatching { session.run() }.onFailure { failure = it } }, "passthrough-e2e")
        try {
            worker.start()
            assertEquals(true, fake.done.await(20, TimeUnit.SECONDS))
            val received = fake.received
            assertEquals("仪表应收到全部帧", frames.size, received.size)
            for (i in frames.indices) assertArrayEquals(frames[i], received[i])
        } finally {
            session.stop()
            worker.join(3000)
            fake.close()
        }
        failure?.let { throw AssertionError("会话异常", it) }
    }

    private fun annexB(nalType: Int, vararg body: Int): ByteArray =
        byteArrayOf(0, 0, 0, 1, nalType.toByte()) + body.map { it.toByte() }.toByteArray()

    private class QueueTap(frames: List<ByteArray>, private val w: Int, private val h: Int) : MirrorSession.AvcTap {
        private val queue = LinkedBlockingQueue<MirrorSession.AvcTap.Frame>()
        init { frames.forEachIndexed { i, f -> queue.add(MirrorSession.AvcTap.Frame(f, i == 0)) } }
        override fun width() = w
        override fun height() = h
        override fun next(timeoutMs: Long): MirrorSession.AvcTap.Frame? =
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        override fun claim() {}
    }
}

/** Fake 春风 dashboard that probes, handshakes and pulls a fixed number of H.264 access units. */
private class FakePullingDashboard(private val pulls: Int) {
    private val server = ServerSocket(10930, 1, InetAddress.getByName("127.0.0.1"))
    private var control = Socket()
    private var media = Socket()
    private var video = Socket()
    val done = CountDownLatch(1)
    val received = mutableListOf<ByteArray>()
    private var worker: Thread? = null

    fun start() {
        worker = Thread({ run() }, "fake-pt-dashboard").also { it.start() }
    }

    private fun run() {
        try {
            server.accept().use { probe ->
                val request = TailingProtocol.read(probe.getInputStream(), true)
                check(request.command() == 0x70000010)
                probe.getOutputStream().apply {
                    write(TailingProtocol.message(0x70000011, "{\"status\":true}")); flush()
                }
            }
            control.connect(InetSocketAddress("127.0.0.1", 10922))
            media.connect(InetSocketAddress("127.0.0.1", 10921))
            video.connect(InetSocketAddress("127.0.0.1", 10920))
            control.getOutputStream().apply {
                write(TailingProtocol.message(0x10010, "{\"HUName\":\"CFMOTO-PT\",\"HUID\":\"TESTHUID12345\"}")); flush()
            }
            TailingProtocol.read(control.getInputStream(), true)
            val body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(1024).putShort(515).putInt(30).putInt(2).array()
            media.getOutputStream().apply { write(TailingProtocol.auxiliary(16, 1, body)); flush() }
            TailingProtocol.readAuxiliary(media.getInputStream())
            media.getOutputStream().apply { write(TailingProtocol.auxiliary(112, 2, null)); flush() }
            TailingProtocol.readAuxiliary(media.getInputStream())
            repeat(pulls) {
                video.getOutputStream().apply { write(TailingProtocol.auxiliary(114, 3, null)); flush() }
                val length = ByteBuffer.wrap(readFully(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
                received.add(readFully(video.getInputStream(), length))
            }
        } catch (t: Throwable) {
            // surfacing through assertion is not possible here; leave received short
        } finally {
            done.countDown()
        }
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
