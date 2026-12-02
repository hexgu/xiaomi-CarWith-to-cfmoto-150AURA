// Original implementation for CarWithin. See THIRD_PARTY_NOTICES; idea informed by public
// interop work (QITOU/OpenCfMoto), no code copied.
package com.example.carwithin.vendor.carlife;

import java.util.ArrayList;
import java.util.List;

/**
 * Chooses which of the phone's OWN local addresses to try when dialing the CarLife engine.
 *
 * <p>Most phones expose the CarLife server (ports 7240/8240/...) on loopback, so 127.0.0.1 works.
 * Some systems (observed with Xiaomi CarWith + P2P/Wi-Fi) bind it only to the Wi-Fi / P2P IPv4, so
 * loopback alone leaves the receiver waiting forever. We probe loopback first, then the phone's
 * own private Wi-Fi/P2P addresses of the same session, never scanning peers or resolving names.
 */
public final class CarLifeAddresses {
    private CarLifeAddresses() {}

    /** Loopback plus at most three device-owned IPv4 addresses. */
    static final int MAX = 4;

    /** @param wifiAddresses addresses of Wi-Fi networks, @param interfaceAddresses addresses of Wi-Fi/P2P interfaces */
    public static List<String> candidates(List<String> wifiAddresses, List<String> interfaceAddresses) {
        List<String> out = new ArrayList<>();
        out.add("127.0.0.1");
        if (wifiAddresses != null) {
            for (String address : wifiAddresses) add(out, address);
        }
        if (interfaceAddresses != null) {
            for (String address : interfaceAddresses) add(out, address);
        }
        return out;
    }

    private static void add(List<String> out, String address) {
        if (out.size() >= MAX) return;
        if (!usableIpv4(address)) return;
        if (!out.contains(address)) out.add(address);
    }

    /** True for a syntactically valid private/loopback IPv4 the phone can own; public addresses are rejected. */
    static boolean usableIpv4(String address) {
        if (address == null) return false;
        String[] parts = address.trim().split("\\.");
        if (parts.length != 4) return false;
        int[] n = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return false;
            for (int c = 0; c < parts[i].length(); c++) {
                if (parts[i].charAt(c) < '0' || parts[i].charAt(c) > '9') return false;
            }
            n[i] = Integer.parseInt(parts[i]);
            if (n[i] < 0 || n[i] > 255) return false;
        }
        if (n[0] == 10) return true;                       // 10.0.0.0/8
        if (n[0] == 172 && n[1] >= 16 && n[1] <= 31) return true; // 172.16.0.0/12
        if (n[0] == 192 && n[1] == 168) return true;       // 192.168.0.0/16
        if (n[0] == 169 && n[1] == 254) return true;       // 169.254.0.0/16 link-local
        if (n[0] == 100 && n[1] >= 64 && n[1] <= 127) return true; // 100.64.0.0/10 CGNAT
        return false;
    }

    /** Wi-Fi Direct / Wi-Fi / phone-hosted AP interface names seen on Android. */
    public static boolean isWifiInterface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.startsWith("wlan") || n.startsWith("p2p") || n.startsWith("swlan")
                || n.startsWith("wifi") || n.matches("ap\\d+");
    }
}
