package com.example.carwithin

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.example.carwithin.vendor.carlife.CarLifeLink
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * BDD end-to-end test for the multi-address CarLife receive path (Xiaomi CarWith case).
 *
 * Given a fake CarLife engine that listens ONLY on the phone's own non-loopback Wi-Fi/P2P IPv4
 * (as Xiaomi CarWith does), and nothing on loopback,
 * When [CarLifeLink] dials the candidate addresses loopback-first,
 * Then it skips loopback, selects that Wi-Fi/P2P address, and opens the CarLife command + video
 * channels there — instead of waiting forever on 127.0.0.1.
 */
@RunWith(AndroidJUnit4::class)
class CarLifeReceiveAddressE2eTest {

    private class FakeEngine(val host: Inet4Address) {
        private val servers = mutableListOf<ServerSocket>()
        private val sockets = CopyOnWriteArrayList<Socket>()
        val cmdAccepted = CountDownLatch(1)
        val videoAccepted = CountDownLatch(1)
        @Volatile var error: Throwable? = null

        fun start() {
            for ((port, latch) in listOf(7240 to cmdAccepted, 8240 to videoAccepted)) {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(host, port))
                servers.add(server)
                Thread({
                    try {
                        val socket = server.accept()
                        sockets.add(socket)
                        latch.countDown()
                    } catch (t: Throwable) {
                        if (!server.isClosed) error = t
                    }
                }, "fake-carlife-$port").start()
            }
        }

        fun close() {
            servers.forEach { runCatching { it.close() } }
            sockets.forEach { runCatching { it.close() } }
            error?.let { throw AssertionError("fake CarLife engine failed", it) }
        }
    }

    private var engine: FakeEngine? = null

    @Before
    fun setUp() {
        // Nothing to do; each test discovers and binds.
    }

    @After
    fun tearDown() {
        engine?.close()
    }

    @Test
    fun selectsWifiOrP2pAddressWhenLoopbackIsSilent() {
        val host = bindableNonLoopbackIpv4()
        assumeTrue("no bindable non-loopback private IPv4 on this device", host != null)

        val fake = FakeEngine(host!!)
        engine = fake
        fake.start()

        val states = CopyOnWriteArrayList<String>()
        val closed = AtomicReference<String>()
        val link = CarLifeLink(object : CarLifeLink.Callback {
            override fun onState(state: String) { states.add(state) }
            override fun onVideoInit(width: Int, height: Int, fps: Int) {}
            override fun onVideoFrame(data: ByteArray, timestampSec: Long) {}
            override fun onClosed(reason: String) { closed.set(reason) }
        }, 848, 480, 30, listOf("127.0.0.1", host.hostAddress!!))

        val worker = Thread({ runCatching { link.connect(8_000) } }, "carlife-connect")
        worker.start()
        worker.join(10_000)
        try {
            assertTrue("command channel should be reached at $host", fake.cmdAccepted.await(2, TimeUnit.SECONDS))
            assertEquals(
                "receiver must select the phone's Wi-Fi/P2P address, not loopback",
                host.hostAddress, link.selectedAddress,
            )
            assertTrue("accept state should name the selected address",
                states.any { it.contains(host.hostAddress!!) })
            assertEquals(null, closed.get())
        } finally {
            link.stop()
        }
    }

    /** First non-loopback private IPv4 that we can actually bind a server to. */
    private fun bindableNonLoopbackIpv4(): Inet4Address? {
        val addresses = mutableListOf<Inet4Address>()
        for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in Collections.list(ni.inetAddresses)) {
                val v4 = addr as? Inet4Address ?: continue
                if (v4.isLoopbackAddress) continue
                val text = v4.hostAddress ?: continue
                if (text.startsWith("10.") || text.startsWith("192.168.") ||
                    text.startsWith("172.") || text.startsWith("169.254.")) {
                    addresses.add(v4)
                }
            }
        }
        for (candidate in addresses.distinctBy { it.hostAddress }) {
            val probe = ServerSocket()
            try {
                probe.reuseAddress = true
                probe.bind(InetSocketAddress(candidate, 0))
                return candidate
            } catch (_: Throwable) {
                // not bindable, try next
            } finally {
                runCatching { probe.close() }
            }
        }
        return null
    }
}

