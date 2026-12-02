package com.example.carwithin;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses Carbit / EasyConn motorcycle dashboard pairing QR codes into connection fields.
 *
 * <p>Formats seen in the wild (kept tolerant, never guesses an SSID it cannot read):
 * <ul>
 *   <li>Standard Wi-Fi: {@code WIFI:T:WPA;S:CFMOTO-1234;P:12345678;;}</li>
 *   <li>CFMOTO/MotoPlay legacy: {@code ...?Wifi=CFMOTO-8A21#pwd#MAC ... &MachineID=...&ProductID=...}
 *       (also with {@code #} / {@code &} escaped as {@code %23} / {@code %26})</li>
 *   <li>Query URL: {@code ?ssid=...&pwd=...&mac=...&modelid=...&action=...}, with alias keys</li>
 *   <li>JSON object, or plain {@code Wifi=SSID#PASSWORD}</li>
 * </ul>
 */
public final class EasyConnQrParser {

    public enum LinkMode {
        WIFI_DIRECT,
        WIFI_AP
    }

    public record ParsedQr(
            String ssid,
            String password,
            String mac,
            String name,
            String modelId,
            String auth,
            int action,
            String host,
            LinkMode recommendedMode,
            String raw
    ) {}

    private EasyConnQrParser() {}

    private static final String[] SSID_KEYS = {"ssid", "s", "wifi", "wifiname", "wifi_name",
            "wifi_ssid", "wifissid", "hotspot", "apname", "device"};
    private static final String[] PASSWORD_KEYS = {"pwd", "p", "password", "passphrase", "pass",
            "wifi_pwd", "wifipassword", "wifipwd", "key"};
    private static final String[] MAC_KEYS = {"mac", "bm", "bssid"};
    private static final String[] MODEL_KEYS = {"modelid", "productid", "model", "product"};
    private static final String[] HOST_KEYS = {"ip", "host", "addr", "address", "daship", "deviceip", "server"};
    private static final String[] NAME_KEYS = {"name", "devicename", "device_name", "vehiclename", "title"};

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern LEGACY_WIFI = Pattern.compile("(?i)(?:^|[?&])Wifi=([^&#\\s]+)");
    private static final Pattern MACHINE_ID = Pattern.compile("(?i)MachineID=([^&#\\s]+)");
    private static final Pattern PRODUCT_ID = Pattern.compile("(?i)ProductID=([^&#\\s]+)");

    public static ParsedQr parse(String rawInput) {
        if (rawInput == null || rawInput.trim().isEmpty()) {
            throw new IllegalArgumentException("二维码内容为空");
        }
        String raw = rawInput.trim();

        ParsedQr wifi = parseWifiScheme(raw);
        if (wifi != null) return wifi;

        // CFMOTO MotoPlay legacy: Wifi=SSID#password#MAC, with MachineID/ProductID nearby.
        String normalized = raw.replace("%23", "#").replace("%26", "&");
        ParsedQr legacy = parseCfmotoLegacy(raw, normalized);
        if (legacy != null) return legacy;

        if (raw.startsWith("{")) {
            ParsedQr json = fromKeyValues(jsonPairs(raw), raw);
            if (json != null) return json;
        }

        ParsedQr query = fromKeyValues(parseQueryParams(raw), raw);
        if (query != null) return query;

        throw new IllegalArgumentException("未在二维码中找到有效的 Wi-Fi 名称（ssid / wifi）");
    }

    private static ParsedQr parseWifiScheme(String raw) {
        if (!raw.regionMatches(true, 0, "WIFI:", 0, 5)) return null;
        String body = raw.substring(5);
        String ssid = "", pwd = "", auth = "WPA2";
        boolean hidden = false;
        for (String part : body.split(";")) {
            int colon = part.indexOf(':');
            if (colon <= 0) continue;
            String k = part.substring(0, colon).trim().toUpperCase(Locale.ROOT);
            String v = unescapeWifi(part.substring(colon + 1)).trim();
            if ("S".equals(k)) ssid = v;
            else if ("P".equals(k)) pwd = v;
            else if ("T".equals(k)) auth = v;
            else if ("H".equals(k)) hidden = "true".equalsIgnoreCase(v);
        }
        if (ssid.isEmpty()) throw new IllegalArgumentException("WIFI 二维码缺少名称 (S:)");
        if (hidden) throw new IllegalArgumentException("隐藏 Wi-Fi 二维码缺少可用名称");
        LinkMode mode = ssid.toUpperCase(Locale.ROOT).startsWith("DIRECT-") ? LinkMode.WIFI_DIRECT : LinkMode.WIFI_AP;
        return new ParsedQr(ssid, pwd, "", ssid, "", auth, 0, "", mode, raw);
    }

    private static ParsedQr parseCfmotoLegacy(String raw, String normalized) {
        Matcher m = LEGACY_WIFI.matcher(normalized);
        if (!m.find()) return null;
        String ssid = decode(m.group(1)).trim();
        if (ssid.isEmpty()) return null;
        String after = normalized.substring(m.end());
        // Legacy form is Wifi=SSID#password[#MAC]; a plain "wifi=SSID&..." query is handled later.
        if (!after.startsWith("#")) return null;
        String pwd = "", macRaw = "";
        {
            String[] parts = after.substring(1).split("#", -1);
            pwd = decode(beforeAmp(parts.length > 0 ? parts[0] : ""));
            macRaw = decode(beforeAmp(parts.length > 1 ? parts[1] : ""));
        }
        String machineId = firstMatch(MACHINE_ID, raw);
        String productId = firstMatch(PRODUCT_ID, raw);
        String mac = normalizeMac(macRaw);
        if (mac.isEmpty()) mac = normalizeMac(machineId);
        String modelId = productId != null ? decode(productId) : "";
        LinkMode mode = inferLinkMode(raw, ssid, 0);
        return new ParsedQr(ssid, pwd, mac, ssid, modelId, pwd.isEmpty() ? "OPEN" : "WPA2", 0, "", mode, raw);
    }

    private static ParsedQr fromKeyValues(Map<String, String> kv, String raw) {
        if (kv == null || kv.isEmpty()) return null;
        String ssid = pick(kv, SSID_KEYS);
        if (ssid == null) ssid = pick(kv, NAME_KEYS);
        if (ssid == null || ssid.trim().isEmpty() || ssid.length() > 64) return null;
        ssid = ssid.trim();
        String pwd = firstNonNull(pick(kv, PASSWORD_KEYS), "");
        String mac = normalizeMac(pick(kv, MAC_KEYS));
        String modelId = firstNonNull(pick(kv, MODEL_KEYS), "");
        String name = firstNonNull(pick(kv, NAME_KEYS), ssid);
        String host = pick(kv, HOST_KEYS);
        if (host != null && !IPV4.matcher(host.trim()).matches()) host = null;
        String auth = firstNonNull(pick(kv, new String[]{"auth"}), pwd.isEmpty() ? "OPEN" : "WPA2");
        int action = parseIntSafe(pick(kv, new String[]{"action"}), 0);
        LinkMode mode = inferLinkMode(raw, ssid, action);
        return new ParsedQr(ssid, pwd, mac, name, modelId, auth, action, host == null ? "" : host.trim(), mode, raw);
    }

    private static Map<String, String> jsonPairs(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        Matcher str = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(raw);
        while (str.find()) {
            map.put(str.group(1).toLowerCase(Locale.ROOT), unescapeJson(str.group(2)));
        }
        Matcher num = Pattern.compile("\"([^\"]+)\"\\s*:\\s*(-?\\d+)").matcher(raw);
        while (num.find()) {
            String k = num.group(1).toLowerCase(Locale.ROOT);
            if (!map.containsKey(k)) map.put(k, num.group(2));
        }
        return map;
    }

    private static Map<String, String> parseQueryParams(String raw) {
        int q = raw.indexOf('?');
        String query = q >= 0 ? raw.substring(q + 1) : raw;
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        Map<String, String> map = new LinkedHashMap<>();
        if (query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String key = decode(pair.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
            String val = decode(pair.substring(eq + 1)).trim();
            if (!key.isEmpty()) map.put(key, val);
        }
        return map;
    }

    private static LinkMode inferLinkMode(String raw, String ssid, int action) {
        if (ssid.toUpperCase(Locale.ROOT).startsWith("DIRECT-")) return LinkMode.WIFI_DIRECT;
        boolean hasP2p = (action & 8) != 0;
        boolean hasAp = (action & 3) != 0;
        if (hasP2p && !hasAp) return LinkMode.WIFI_DIRECT;
        if (hasAp && !hasP2p) return LinkMode.WIFI_AP;
        // QJMotor / EasyRide (_ylqx) with action=0 uses a Wi-Fi Direct peer name in ssid=
        if (raw.toLowerCase(Locale.ROOT).contains("_ylqx") && action == 0) {
            return LinkMode.WIFI_DIRECT;
        }
        return LinkMode.WIFI_AP;
    }

    private static String pick(Map<String, String> kv, String[] keys) {
        for (String k : keys) {
            String v = kv.get(k);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return null;
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static String firstMatch(Pattern p, String raw) {
        Matcher m = p.matcher(raw);
        return m.find() ? m.group(1) : null;
    }

    private static String beforeAmp(String s) {
        int amp = s.indexOf('&');
        return amp >= 0 ? s.substring(0, amp) : s;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }

    private static String unescapeWifi(String s) {
        return s.replace("\\;", ";").replace("\\:", ":").replace("\\\\", "\\");
    }

    private static String unescapeJson(String s) {
        return s.replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\");
    }

    static String normalizeMac(String rawMac) {
        if (rawMac == null) return "";
        String cleaned = rawMac.trim().replace("-", ":").toLowerCase(Locale.ROOT);
        if (cleaned.matches("(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")) {
            return cleaned;
        }
        String hex = cleaned.replaceAll("[^0-9a-f]", "");
        if (hex.length() == 12) {
            StringBuilder sb = new StringBuilder(17);
            for (int i = 0; i < 12; i += 2) {
                if (i > 0) sb.append(':');
                sb.append(hex, i, i + 2);
            }
            return sb.toString();
        }
        return "";
    }

    private static int parseIntSafe(String v, int def) {
        if (v == null || v.isEmpty()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
