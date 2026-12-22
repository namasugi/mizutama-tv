package com.tamako.mizutama.tv.update;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UpdateFeedTest {
    private static final String BASE = "https://updates.example.org/mizutama/tv/";
    private static final String SHA =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static byte[] feedBytes(String versionCode, String versionName, String minSdk, String size, String sha) {
        String json = "{\"schema\":1,\"packageName\":\"com.tamako.mizutama.tv\","
                + "\"versionCode\":" + versionCode
                + ",\"versionName\":\"" + versionName + "\""
                + ",\"minSdk\":" + minSdk
                + ",\"size\":" + size
                + ",\"sha256\":\"" + sha + "\"}\n";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertParseFails(byte[] raw) {
        try {
            UpdateFeed.parse(raw);
            fail("Expected IOException for invalid feed");
        } catch (IOException expected) {
            assertFalse(expected.getMessage().contains(SHA));
        }
    }

    private static void assertBaseFails(String base) {
        try {
            UpdateFeed.requireBase(base);
            fail("Expected IOException for invalid base URL");
        } catch (IOException expected) {
            if (base != null && base.length() > 8) {
                assertFalse(expected.getMessage().contains(base));
            }
        }
    }

    @Test
    public void parseValidFeedAndHelpers() throws Exception {
        UpdateFeed feed = UpdateFeed.parse(feedBytes("3", "1.2", "31", "1024", SHA));
        assertEquals(UpdateFeed.PACKAGE_NAME, feed.packageName);
        assertEquals(3, feed.versionCode);
        assertEquals("1.2", feed.versionName);
        assertEquals(31, feed.minSdk);
        assertEquals(1024L, feed.size);
        assertEquals(SHA, feed.sha256);
        assertEquals(BASE + "v3/MizutamaTV.apk", feed.apkUrl(BASE));

        assertTrue(feed.isNewerThan(2L, 31));
        assertTrue(feed.isNewerThan(0L, 35));
        assertFalse(feed.isNewerThan(3L, 31));
        assertFalse(feed.isNewerThan(4L, 35));
        assertFalse(feed.isNewerThan(2L, 30));
        assertFalse(feed.isNewerThan(-1L, 35));
        assertFalse(feed.isNewerThan(Long.MAX_VALUE, 35));
    }

    @Test
    public void parseBoundaryValues() throws Exception {
        UpdateFeed min = UpdateFeed.parse(feedBytes("1", "0.0", "31", "1", SHA));
        assertEquals(1, min.versionCode);
        assertEquals(1L, min.size);

        UpdateFeed max = UpdateFeed.parse(
                feedBytes("2100000000", "9999.9999.9999", "31", "33554432", SHA));
        assertEquals(2_100_000_000, max.versionCode);
        assertEquals(33_554_432L, max.size);
        assertEquals("9999.9999.9999", max.versionName);
    }

    @Test
    public void parseRejectsOutOfRangeAndMalformedValues() {
        assertParseFails(null);
        assertParseFails(new byte[0]);
        assertParseFails(new byte[4097]);

        assertParseFails(feedBytes("0", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("-1", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("03", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("2100000001", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("9999999999", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("\"3\"", "1.2", "31", "1", SHA));
        assertParseFails(feedBytes("3.0", "1.2", "31", "1", SHA));

        assertParseFails(feedBytes("3", "1", "31", "1", SHA));
        assertParseFails(feedBytes("3", "1.2.3.4", "31", "1", SHA));
        assertParseFails(feedBytes("3", "12345.0", "31", "1", SHA));
        assertParseFails(feedBytes("3", "v1.2", "31", "1", SHA));
        assertParseFails(feedBytes("3", "1.2-rc1", "31", "1", SHA));

        assertParseFails(feedBytes("3", "1.2", "30", "1", SHA));
        assertParseFails(feedBytes("3", "1.2", "32", "1", SHA));

        assertParseFails(feedBytes("3", "1.2", "31", "0", SHA));
        assertParseFails(feedBytes("3", "1.2", "31", "-1", SHA));
        assertParseFails(feedBytes("3", "1.2", "31", "01", SHA));
        assertParseFails(feedBytes("3", "1.2", "31", "33554433", SHA));
        assertParseFails(feedBytes("3", "1.2", "31", "100.0", SHA));

        assertParseFails(feedBytes("3", "1.2", "31", "1", SHA.toUpperCase()));
        assertParseFails(feedBytes("3", "1.2", "31", "1", SHA.substring(0, 63)));
        assertParseFails(feedBytes("3", "1.2", "31", "1", SHA + "0"));
        assertParseFails(feedBytes("3", "1.2", "31", "1", "g" + SHA.substring(1)));
    }

    @Test
    public void parseRejectsEncodingAndStructureViolations() {
        byte[] valid = feedBytes("3", "1.2", "31", "1024", SHA);
        String validStr = new String(valid, StandardCharsets.UTF_8);

        // Missing trailing LF
        assertParseFails(validStr.trim().getBytes(StandardCharsets.UTF_8));
        // CRLF terminator
        assertParseFails((validStr.trim() + "\r\n").getBytes(StandardCharsets.UTF_8));
        // Extra LF
        assertParseFails((validStr + "\n").getBytes(StandardCharsets.UTF_8));
        // UTF-8 BOM
        byte[] withBom = new byte[valid.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(valid, 0, withBom, 3, valid.length);
        assertParseFails(withBom);
        // Invalid UTF-8 byte
        byte[] badUtf8 = valid.clone();
        badUtf8[0] = (byte) 0xFF;
        assertParseFails(badUtf8);
        // Whitespace
        assertParseFails(validStr.replace(":", ": ").getBytes(StandardCharsets.UTF_8));
        // Wrong schema
        assertParseFails(validStr.replace("\"schema\":1", "\"schema\":2").getBytes(StandardCharsets.UTF_8));
        // Wrong packageName
        assertParseFails(validStr.replace(UpdateFeed.PACKAGE_NAME, "com.example.other").getBytes(StandardCharsets.UTF_8));
        // Extra key
        assertParseFails(validStr.replace("}\n", ",\"extra\":1}\n").getBytes(StandardCharsets.UTF_8));
        // Duplicate key
        assertParseFails(validStr.replace("\"schema\":1,", "\"schema\":1,\"schema\":1,").getBytes(StandardCharsets.UTF_8));
        // Wrong key order
        String reordered = "{\"packageName\":\"com.tamako.mizutama.tv\",\"schema\":1,"
                + "\"versionCode\":3,\"versionName\":\"1.2\",\"minSdk\":31,\"size\":1024,\"sha256\":\"" + SHA + "\"}\n";
        assertParseFails(reordered.getBytes(StandardCharsets.UTF_8));
        // Exact 4096 bytes with padding fails format check
        byte[] padded = new byte[4096];
        System.arraycopy(valid, 0, padded, 0, valid.length - 1);
        for (int i = valid.length - 1; i < 4095; i++) {
            padded[i] = ' ';
        }
        padded[4095] = '\n';
        assertParseFails(padded);
    }

    @Test
    public void requireBaseValidation() throws Exception {
        assertEquals(BASE, UpdateFeed.requireBase(BASE));
        String puny = "https://sub-1.example.xn--q9jyb4c/mizutama/tv/";
        assertEquals(puny, UpdateFeed.requireBase(puny));

        assertBaseFails(null);
        assertBaseFails("");
        assertBaseFails("http://updates.example.org/mizutama/tv/");
        assertBaseFails("HTTPS://updates.example.org/mizutama/tv/");
        assertBaseFails("https://Updates.example.org/mizutama/tv/");
        assertBaseFails("https://updates.example.org/mizutama/tv");
        assertBaseFails("https://updates.example.org/mizutama/tv/v2/");
        assertBaseFails("https://updates.example.org/other/tv/");
        assertBaseFails("https://updates.example.org//mizutama/tv/");
        assertBaseFails("https://updates.example.org:443/mizutama/tv/");
        assertBaseFails("https://user@updates.example.org/mizutama/tv/");
        assertBaseFails("https://updates.example.org/mizutama/tv/?x=1");
        assertBaseFails("https://updates.example.org/mizutama/tv/#frag");
        assertBaseFails("https://updates.example.org/mizutama/tv/\\");
        assertBaseFails("https://updates.example.org/mizutama/tv/\n");
        assertBaseFails("https://127.0.0.1/mizutama/tv/");
        assertBaseFails("https://[::1]/mizutama/tv/");
        assertBaseFails("https://localhost/mizutama/tv/");
        assertBaseFails("https://updates.example.org./mizutama/tv/");
        assertBaseFails("https://-bad.example.com/mizutama/tv/");
        assertBaseFails("https://bad-.example.com/mizutama/tv/");
        assertBaseFails("https://example.c/mizutama/tv/");
        assertBaseFails("https://example.12/mizutama/tv/");
        assertBaseFails("https://example.co%6d/mizutama/tv/");

        StringBuilder tooLong = new StringBuilder("https://");
        while (tooLong.length() < 250) {
            tooLong.append("a.");
        }
        tooLong.append("com/mizutama/tv/");
        assertBaseFails(tooLong.toString());
    }

    @Test
    public void gitHubBaseAndApkUrlValidation() throws Exception {
        String ghBase = "https://github.com/Owner-1/Mizutama.TV_App/releases/";
        assertEquals(ghBase, UpdateFeed.requireBase(ghBase));
        UpdateFeed feed = UpdateFeed.parse(feedBytes("2", "1.1", "31", "1024", SHA));
        assertEquals(ghBase + "download/v2/MizutamaTV.apk", feed.apkUrl(ghBase));
        assertEquals(BASE + "v2/MizutamaTV.apk", feed.apkUrl(BASE));

        assertBaseFails("https://github.com/owner/repo/releases");
        assertBaseFails("https://github.com/owner/repo/releases/latest/");
        assertBaseFails("https://github.com/owner/repo.git/releases/");
        assertBaseFails("https://github.com/owner/../releases/");
        assertBaseFails("https://github.com/mizutama/tv/");
        assertBaseFails("https://GITHUB.COM/owner/repo/releases/");
        assertBaseFails("https://github.com:443/owner/repo/releases/");
        assertBaseFails("https://user@github.com/owner/repo/releases/");
        assertBaseFails("https://github.com/owner/repo/releases/?a=1");
        assertBaseFails("https://updates.example.org/owner/repo/releases/");
    }
}
