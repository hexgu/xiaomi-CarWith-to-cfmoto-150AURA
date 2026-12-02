package com.example.carwithin.vendor.carlife;

import org.junit.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.*;

/**
 * BDD: Given the phone may expose its CarLife engine on loopback or on its own Wi-Fi/P2P IPv4,
 * When the receiver picks addresses to probe, Then it tries loopback first, adds only private
 * device-owned IPv4 addresses, de-duplicates, and caps the list.
 */
public class CarLifeAddressesTest {

    @Test
    public void loopbackFirstThenWifiThenInterfacesDeduplicated() {
        List<String> result = CarLifeAddresses.candidates(
                Arrays.asList("192.168.49.1", "10.0.2.16"),
                Arrays.asList("10.0.2.16", "10.0.2.15"));
        assertEquals(Arrays.asList("127.0.0.1", "192.168.49.1", "10.0.2.16", "10.0.2.15"), result);
    }

    @Test
    public void rejectsPublicMalformedAndNonPrimaryLoopback() {
        List<String> result = CarLifeAddresses.candidates(
                Arrays.asList("8.8.8.8", "127.0.0.2", "not-an-ip", "172.15.0.1", ""),
                null);
        assertEquals(java.util.Collections.singletonList("127.0.0.1"), result);
    }

    @Test
    public void acceptsEveryPrivateRange() {
        for (String ip : Arrays.asList("10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.4.1",
                "169.254.10.20", "100.64.0.1")) {
            assertTrue(ip + " should be usable", CarLifeAddresses.usableIpv4(ip));
        }
        for (String ip : Arrays.asList("8.8.8.8", "172.32.0.1", "127.0.0.2", "1.1.1.1")) {
            assertFalse(ip + " should be rejected", CarLifeAddresses.usableIpv4(ip));
        }
    }

    @Test
    public void capsAtFourAddresses() {
        List<String> result = CarLifeAddresses.candidates(
                Arrays.asList("10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4", "10.0.0.5"),
                Arrays.asList("10.0.0.6"));
        assertEquals(4, result.size());
        assertEquals("127.0.0.1", result.get(0));
    }

    @Test
    public void wifiInterfaceNameRecognition() {
        assertTrue(CarLifeAddresses.isWifiInterface("wlan0"));
        assertTrue(CarLifeAddresses.isWifiInterface("p2p0"));
        assertTrue(CarLifeAddresses.isWifiInterface("ap1"));
        assertFalse(CarLifeAddresses.isWifiInterface("eth0"));
        assertFalse(CarLifeAddresses.isWifiInterface("rmnet0"));
    }
}
