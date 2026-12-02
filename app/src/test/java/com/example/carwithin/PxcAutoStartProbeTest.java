package com.example.carwithin;

import org.junit.Test;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

/**
 * BDD scenario for the 春风 instrument auto-start probe (ported from iOS PxcAutoStartProbe).
 * Given a peer that may or may not speak the PXC probe protocol,
 * When the app tries to auto-start,
 * Then only a valid 0x70000010 -> 0x70000011 {"status":true} handshake is accepted.
 */
public class PxcAutoStartProbeTest {

    private interface Responder {
        void respond(Socket socket) throws Exception;
    }

    private boolean probeWith(Responder responder) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    responder.respond(socket);
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            worker.start();
            boolean result = PxcAutoStartProbe.verify("127.0.0.1", "127.0.0.1", port, 1200);
            worker.join(2000);
            if (failure.get() != null) throw new AssertionError("fake peer failed", failure.get());
            return result;
        }
    }

    @Test
    public void givenValidAck_whenProbed_thenAccepted() throws Exception {
        boolean result = probeWith(socket -> {
            TailingProtocol.Message request = TailingProtocol.read(socket.getInputStream(), true);
            assertEquals(0x70000010, request.command());
            OutputStream out = socket.getOutputStream();
            out.write(TailingProtocol.message(0x70000011, "{\"status\":true}"));
            out.flush();
        });
        assertTrue(result);
    }

    @Test
    public void givenStatusFalse_whenProbed_thenRejected() throws Exception {
        boolean result = probeWith(socket -> {
            TailingProtocol.read(socket.getInputStream(), true);
            OutputStream out = socket.getOutputStream();
            out.write(TailingProtocol.message(0x70000011, "{\"status\":false}"));
            out.flush();
        });
        assertFalse(result);
    }

    @Test
    public void givenWrongCommand_whenProbed_thenRejected() throws Exception {
        boolean result = probeWith(socket -> {
            TailingProtocol.read(socket.getInputStream(), true);
            OutputStream out = socket.getOutputStream();
            out.write(TailingProtocol.message(0x10001, "{\"status\":true}"));
            out.flush();
        });
        assertFalse(result);
    }

    @Test
    public void givenPlainHttpServer_whenProbed_thenRejected() throws Exception {
        boolean result = probeWith(socket -> {
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        });
        assertFalse(result);
    }

    @Test
    public void givenNoServer_whenProbed_thenRejected() {
        // Nothing listening on this likely-free port -> connection refused -> false.
        assertFalse(PxcAutoStartProbe.verify("127.0.0.1", "127.0.0.1", 1, 400));
        assertFalse(PxcAutoStartProbe.verify("127.0.0.1", "", 10930, 400));
    }

    @Test
    public void givenLocalIp_whenDerivingGateway_thenLastOctetIsOne() {
        assertEquals("192.168.4.1", PxcAutoStartProbe.gateway("192.168.4.25"));
        assertEquals("10.0.0.1", PxcAutoStartProbe.gateway("10.0.0.7"));
        assertNull(PxcAutoStartProbe.gateway(null));
        assertNull(PxcAutoStartProbe.gateway("not-an-ip"));
    }
}
