package com.example.carwithin

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.carwithin.vendor.media.H264Decoder
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
 * BDD end-to-end test of the GPU transcode path (CarLife canvas ≠ dashboard canvas).
 *
 * Given CarLife renders 1024×576 (what Xiaomi CarWith actually reports) while the 150AURA
 * negotiated 1024×514, When [MirrorSession] runs with the H.264 tap, Then the dashboard still
 * receives decodable H.264 at its own 1024×514 canvas — decoded and scaled on the GPU instead of
 * being decoded to a Bitmap and re-encoded on the CPU (which starved CarWith and Amap).
 */
@RunWith(AndroidJUnit4::class)
class GpuTranscodeE2eTest {

    @Test
    fun givenCarLifeCanvasDiffers_thenDashboardReceivesItsOwnCanvasOverGpu() {
        val carLife = encodeFrames(1024, 576, frames = 12)
        assertTrue("需要至少一个关键帧", carLife.isNotEmpty())
        val pulls = 8
        val fake = FakeDashboard(pulls)
        fake.start()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val loop = InetAddress.getByName("127.0.0.1") as java.net.Inet4Address
        val route = P2pController.Route(Target("CFMOTO-GPU", "02:00:00:00:00:03"), "lo", loop, loop, null)
        val tap = QueueTap(carLife, 1024, 576)
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        var failure: Throwable? = null
        val session = MirrorSession(
            context, route, null, false, StreamProfile.cfmoto62(), null,
            object : MirrorSession.Listener {
                override fun log(message: String) { logs.add(message) }
                override fun stats(message: String) { logs.add(message) }
                override fun finished() {}
            },
            "127.0.0.1", false, tap,
        )
        val worker = Thread({ runCatching { session.run() }.onFailure { failure = it } }, "gpu-e2e")
        try {
            worker.start()
            if (!fake.done.await(40, TimeUnit.SECONDS)) {
                throw AssertionError(
                    "仪表应在 40 秒内拉完 $pulls 帧（收到 ${fake.received.size}）；" +
                        "仪表异常=${fake.error}；日志：\n" + logs.joinToString("\n")
                )
            }
            assertTrue("应走 GPU 转码而不是回退 CPU 位图链路：$logs", logs.any { it.contains("GPU 转码") })
            assertTrue("仪表应收到帧，实际 ${fake.received.size}", fake.received.size >= 4)
            val decoded = decodeReceived(fake.received)
            assertEquals("仪表画布宽应为协商值", 1024, decoded.width)
            assertEquals("仪表画布高应为协商值（515 取偶成 514）", 514, decoded.height)
            assertTrue("画面应真的是内容而不是全黑（平均亮度 ${decoded.luma}）", decoded.luma > 40)
        } finally {
            session.stop()
            worker.join(3000)
            fake.close()
        }
        failure?.let { throw AssertionError("会话异常", it) }
    }

    /**
     * 上下方向：CarLife 的画面顶白底黑，仪表收到的画面必须也顶白底黑。
     * 这条盯的是 SurfaceTexture 变换矩阵和填充矩形这两处 Y 翻转有没有被叠加两次——叠加两次就是仪表上上下颠倒。
     */
    @Test
    fun givenCarLifePictureWithBrightTop_thenDashboardReceivesUprightPicture() {
        val carLife = encodeFrames(1024, 576, frames = 12) { canvas, _ ->
            canvas.drawColor(Color.BLACK)
            canvas.drawRect(0f, 0f, 1024f, 288f, Paint().apply { color = Color.WHITE })
        }
        assertTrue("需要至少一个关键帧", carLife.isNotEmpty())
        val pulls = 8
        val fake = FakeDashboard(pulls)
        fake.start()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val loop = InetAddress.getByName("127.0.0.1") as java.net.Inet4Address
        val route = P2pController.Route(Target("CFMOTO-UPRIGHT", "02:00:00:00:00:05"), "lo", loop, loop, null)
        val tap = QueueTap(carLife, 1024, 576)
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        var failure: Throwable? = null
        val session = MirrorSession(
            context, route, null, false, StreamProfile.cfmoto62(), null,
            object : MirrorSession.Listener {
                override fun log(message: String) { logs.add(message) }
                override fun stats(message: String) { logs.add(message) }
                override fun finished() {}
            },
            "127.0.0.1", false, tap,
        )
        val worker = Thread({ runCatching { session.run() }.onFailure { failure = it } }, "gpu-upright")
        try {
            worker.start()
            if (!fake.done.await(40, TimeUnit.SECONDS)) {
                throw AssertionError(
                    "仪表应在 40 秒内拉完 $pulls 帧（收到 ${fake.received.size}）；" +
                        "仪表异常=${fake.error}；日志：\n" + logs.joinToString("\n")
                )
            }
            assertTrue("仪表应收到帧，实际 ${fake.received.size}", fake.received.size >= 4)
            val decoded = decodeReceived(fake.received)
            assertEquals(1024 to 514, decoded.width to decoded.height)
            assertTrue(
                "画面被上下颠倒了：源顶白底黑，仪表却顶 ${decoded.topLuma} / 底 ${decoded.bottomLuma}",
                decoded.topLuma > decoded.bottomLuma + 80,
            )
        } finally {
            session.stop()
            worker.join(3000)
            fake.close()
        }
        failure?.let { throw AssertionError("会话异常", it) }
    }

    /** 用车上的硬件编码器造一段真实 H.264（CarLife 画布尺寸）；[draw] 决定每一帧画什么。 */
    private fun encodeFrames(
        width: Int,
        height: Int,
        frames: Int,
        draw: (Canvas, Int) -> Unit = { canvas, frame ->
            canvas.drawColor(if (frame % 2 == 0) Color.DKGRAY else Color.GRAY)
        },
    ): List<ByteArray> {
        val format = MediaFormat.createVideoFormat("video/avc", width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
            ?: throw AssertionError("设备没有 Surface H.264 编码器")
        val encoder = MediaCodec.createByCodecName(name)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input: Surface = encoder.createInputSurface()
        encoder.start()
        val gpu = GpuEncoderSurface(input, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val out = mutableListOf<ByteArray>()
        var config: ByteArray? = null
        val info = MediaCodec.BufferInfo()
        try {
            var submitted = 0
            var idle = 0
            while (out.size < frames && idle < 400) {
                if (submitted < frames * 2) {
                    draw(canvas, submitted)
                    gpu.submit(bitmap, submitted * 33_333L, true)
                    submitted++
                }
                var drained = 0
                while (true) {
                    val index = encoder.dequeueOutputBuffer(info, 5_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (index < 0) break
                    if (info.size > 0) {
                        val buffer = encoder.getOutputBuffer(index)
                        if (buffer != null) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buffer.get(bytes)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) config = Avc.annexB(bytes)
                            else out.add(Avc.annexB(bytes))
                        }
                    }
                    encoder.releaseOutputBuffer(index, false)
                    drained++
                }
                if (drained == 0) idle++ else idle = 0
            }
        } finally {
            runCatching { gpu.close() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { input.release() }
            bitmap.recycle()
        }
        // CarLife 的关键帧自带 SPS/PPS；这里的编码器可能把 csd 单独吐出来，补进去才像真实码流。
        val header = config
        return if (header != null && out.isNotEmpty()) listOf(Avc.join(header, out[0])) + out.drop(1) else out
    }

    /** 解码结果：真实输出尺寸、整帧亮度，以及上下两半各自的亮度（用来判断画面有没有被上下翻转）。 */
    private class Decoded(val width: Int, val height: Int, val luma: Int, val topLuma: Int, val bottomLuma: Int)

    /** 把仪表收到的码流解一遍：读回真实输出尺寸、平均亮度与上下两半亮度，证明码流合法且方向正确。 */
    private fun decodeReceived(frames: List<ByteArray>): Decoded {
        var width = 0
        var height = 0
        var luma = -1
        var top = -1
        var bottom = -1
        val decoder = H264Decoder(object : H264Decoder.Listener {
            override fun onDecoderReady(w: Int, h: Int) {}
            override fun onFrameRendered(totalFrames: Long, luminance: Int) { luma = luminance }
            override fun onBitmap(bitmap: Bitmap) {
                width = bitmap.width
                height = bitmap.height
                if (width > 0 && height > 1) {
                    top = meanLuma(bitmap, 0, height / 2)
                    bottom = meanLuma(bitmap, height / 2, height)
                }
            }
            override fun onDecoderError(message: String) { throw AssertionError("解码失败：$message") }
        })
        try {
            var pts = SystemClock.elapsedRealtimeNanos() / 1000
            frames.forEach { frame ->
                decoder.feed(frame, 0, frame.size, pts, 1024, 514)
                pts += 1000
            }
        } finally {
            decoder.release()
        }
        return Decoded(width, height, luma, top, bottom)
    }

    /** 区间内隔行隔列采样的平均亮度（0–255）。 */
    private fun meanLuma(bitmap: Bitmap, fromRow: Int, toRow: Int): Int {
        val row = IntArray(bitmap.width)
        var sum = 0L
        var count = 0
        var y = fromRow
        while (y < toRow) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            var x = 0
            while (x < row.size) {
                val pixel = row[x]
                sum += ((pixel shr 16 and 0xFF) * 299 + (pixel shr 8 and 0xFF) * 587 + (pixel and 0xFF) * 114) / 1000
                count++
                x += 4
            }
            y += 8
        }
        return if (count == 0) 0 else (sum / count).toInt()
    }

    private class QueueTap(frames: List<ByteArray>, private val w: Int, private val h: Int) : MirrorSession.AvcTap {
        private val queue = LinkedBlockingQueue<MirrorSession.AvcTap.Frame>()
        init { frames.forEach { f -> queue.add(MirrorSession.AvcTap.Frame(f, Avc.hasNal(f, 5))) } }
        override fun width() = w
        override fun height() = h
        override fun next(timeoutMs: Long): MirrorSession.AvcTap.Frame? =
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
        override fun claim() {}
    }
}

/** 简化版春风仪表：探测 → 身份 → 协商 1024×515 → 逐帧拉取。 */
private class FakeDashboard(private val pulls: Int) {
    @Volatile var error: Throwable? = null
    private val server = ServerSocket(10930, 1, InetAddress.getByName("127.0.0.1"))
    private var control = Socket()
    private var media = Socket()
    private var video = Socket()
    val done = CountDownLatch(1)
    val received = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())

    fun start() {
        Thread({ run() }, "fake-gpu-dashboard").start()
    }

    private fun run() {
        try {
            server.accept().use { probe ->
                TailingProtocol.read(probe.getInputStream(), true)
                probe.getOutputStream().apply {
                    write(TailingProtocol.message(0x70000011, "{\"status\":true}")); flush()
                }
            }
            control.connect(InetSocketAddress("127.0.0.1", 10922))
            media.connect(InetSocketAddress("127.0.0.1", 10921))
            video.connect(InetSocketAddress("127.0.0.1", 10920))
            control.getOutputStream().apply {
                write(TailingProtocol.message(0x10010, "{\"HUName\":\"CFMOTO-GPU\",\"HUID\":\"TESTHUID12345\"}")); flush()
            }
            TailingProtocol.read(control.getInputStream(), true)
            val body = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(1024).putShort(515).putInt(30).putInt(2).array()
            media.getOutputStream().apply { write(TailingProtocol.auxiliary(16, 1, body)); flush() }
            TailingProtocol.readAuxiliary(media.getInputStream())
            media.getOutputStream().apply { write(TailingProtocol.auxiliary(112, 2, null)); flush() }
            TailingProtocol.readAuxiliary(media.getInputStream())
            for (pull in 0 until pulls) {
                video.getOutputStream().apply { write(TailingProtocol.auxiliary(114, 3, null)); flush() }
                val length = ByteBuffer.wrap(readFully(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
                if (length <= 0 || length > 4 * 1024 * 1024) break
                received.add(readFully(video.getInputStream(), length))
            }
        } catch (t: Throwable) {
            error = t
        } finally {
            done.countDown()
        }
    }

    fun close() {
        runCatching { server.close() }
        runCatching { control.close() }
        runCatching { media.close() }
        runCatching { video.close() }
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
