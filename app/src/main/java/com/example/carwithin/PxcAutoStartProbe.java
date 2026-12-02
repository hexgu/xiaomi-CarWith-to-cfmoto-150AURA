package com.example.carwithin;

import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;

/**
 * Foreground-only PXC discovery, ported from iOS PxcAutoStartProbe.
 * An open TCP port alone is never accepted as a 春风 instrument: the peer must answer the
 * 0x70000010 probe with 0x70000011 {"status":true}. Pure java.net so it runs in JVM unit tests.
 */
public final class PxcAutoStartProbe {
    private PxcAutoStartProbe() {}

    public static boolean verify(String localIp, String targetIp, int port, int timeoutMs) {
        if (targetIp == null || targetIp.isBlank()) return false;
        int timeout = Math.max(200, timeoutMs);
        try (Socket socket = new Socket()) {
            if (localIp != null && !localIp.isBlank()) {
                try {
                    socket.bind(new InetSocketAddress(InetAddress.getByName(localIp), 0));
                } catch (Exception ignored) {
                    // Fall back to OS routing when the local address is not assignable.
                }
            }
            socket.connect(new InetSocketAddress(targetIp, port), timeout);
            socket.setSoTimeout(timeout);
            String body = "{\"phoneType\":\"Android\",\"packageName\":\"com.xmz28.carwithin\"}";
            OutputStream out = socket.getOutputStream();
            out.write(TailingProtocol.message(0x70000010, body));
            out.flush();
            TailingProtocol.Message reply = TailingProtocol.read(socket.getInputStream(), true);
            if (reply.command() != 0x70000011) return false;
            String text = new String(reply.payload(), StandardCharsets.UTF_8);
            return text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT).contains("\"status\":true");
        } catch (Exception e) {
            return false;
        }
    }

    /** Best-effort Wi-Fi IPv4 (skips loopback and p2p), used to derive the dashboard gateway when no IP is typed. */
    public static String localWifiIPv4() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("p2p") || name.startsWith("docker") || name.startsWith("veth")) continue;
                boolean prefer = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap");
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address v4 && !v4.isLoopbackAddress() && prefer) return v4.getHostAddress();
                }
            }
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address v4 && !v4.isLoopbackAddress()) return v4.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 春风热点固定把仪表放在网关 .1：由本机 IP 推出仪表地址。 */
    public static String gateway(String localIp) {
        if (localIp == null) return null;
        String[] parts = localIp.split("\\.");
        if (parts.length != 4) return null;
        return parts[0] + "." + parts[1] + "." + parts[2] + ".1";
    }
}
