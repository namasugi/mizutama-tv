package com.tamako.mizutama.tv.update;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.HttpsURLConnection;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UpdateClientTest {
    private static final String BASE = "https://updates.example.org/mizutama/tv/";
    private static final String GH_REPO = "Owner-1/Mizutama.TV_App";
    private static final String GH_BASE = "https://github.com/" + GH_REPO + "/releases/";
    private static final String GH_LATEST = GH_BASE + "latest/download/latest.json";
    private static final String GH_TAG_3 = GH_BASE + "download/v3/latest.json";
    private static final String GH_APK_3 = GH_BASE + "download/v3/MizutamaTV.apk";
    private static final String GH_CDN_QUERY = "sp=r&sv=2024-01-01&sig=SECRET_SIG%2B1%3D";
    private static final String GH_CDN =
            "https://release-assets.githubusercontent.com/github-production-release-asset/42/abc-123-def?"
                    + GH_CDN_QUERY;
    private static final String GH_OBJECTS_CDN =
            "https://objects.githubusercontent.com/github-production-release-asset/42/abc-456-def?"
                    + GH_CDN_QUERY;
    private static final byte[] APK_BYTES = "fake-apk-payload-0123456789".getBytes(StandardCharsets.UTF_8);

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static byte[] feedJson(int versionCode, String versionName, long size, String sha256) {
        String text = "{\"schema\":1,\"packageName\":\"com.tamako.mizutama.tv\","
                + "\"versionCode\":" + versionCode
                + ",\"versionName\":\"" + versionName + "\""
                + ",\"minSdk\":31,\"size\":" + size
                + ",\"sha256\":\"" + sha256 + "\"}\n";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static UpdateFeed validFeed() throws Exception {
        return UpdateFeed.parse(feedJson(3, "1.2", APK_BYTES.length, sha256Hex(APK_BYTES)));
    }

    private File newEmptyFile(String name) throws IOException {
        return tempFolder.newFile(name);
    }

    private static void assertIoFailsWithoutUrl(ThrowingRunnable action) {
        try {
            action.run();
            fail("Expected IOException");
        } catch (IOException expected) {
            assertFalse(expected.getMessage().contains(BASE));
            assertFalse(expected.getMessage().contains("example.org"));
        }
    }

    @Test
    public void checkSuccessAndHardenedRequestSettings() throws Exception {
        byte[] body = feedJson(3, "1.2", APK_BYTES.length, sha256Hex(APK_BYTES));
        FakeConnection conn = FakeConnection.ok(new URL(BASE + "latest.json"), body, body.length);
        try (UpdateClient client = new UpdateClient(BASE, url -> {
            assertEquals(BASE + "latest.json", url.toExternalForm());
            return conn;
        })) {
            UpdateFeed feed = client.check();
            assertEquals(3, feed.versionCode);
            assertEquals("1.2", feed.versionName);
            assertEquals(APK_BYTES.length, feed.size);
        }
        assertFalse(conn.getInstanceFollowRedirects());
        assertFalse(conn.getUseCaches());
        assertEquals("GET", conn.getRequestMethod());
        assertEquals("identity", conn.requestHeaders.get("Accept-Encoding"));
        assertEquals("MizutamaTV-Updater", conn.requestHeaders.get("User-Agent"));
        assertNull(conn.requestHeaders.get("Cookie"));
        assertTrue(conn.getConnectTimeout() > 0);
        assertTrue(conn.getReadTimeout() > 0);
        assertTrue(conn.disconnectCalls.get() >= 1);
    }

    @Test
    public void checkRejectsRedirectsErrorsEncodingAndLengthViolations() throws Exception {
        byte[] body = feedJson(3, "1.2", APK_BYTES.length, sha256Hex(APK_BYTES));
        URL feedUrl = new URL(BASE + "latest.json");

        // HTTP 302 redirect
        FakeConnection redirect = FakeConnection.withStatus(feedUrl, 302, body, body.length);
        try (UpdateClient client = new UpdateClient(BASE, url -> redirect)) {
            assertIoFailsWithoutUrl(client::check);
        }
        assertTrue(redirect.disconnectCalls.get() >= 1);

        // Silent URL change
        FakeConnection moved = FakeConnection.ok(feedUrl, body, body.length);
        moved.overrideUrl = new URL("https://evil.example.com/mizutama/tv/latest.json");
        try (UpdateClient client = new UpdateClient(BASE, url -> moved)) {
            assertIoFailsWithoutUrl(client::check);
        }

        // Non-identity encoding
        FakeConnection gzip = FakeConnection.ok(feedUrl, body, body.length);
        gzip.contentEncoding = "gzip";
        try (UpdateClient client = new UpdateClient(BASE, url -> gzip)) {
            assertIoFailsWithoutUrl(client::check);
        }

        // Oversize Content-Length
        FakeConnection bigHeader = FakeConnection.ok(feedUrl, body, 4097L);
        try (UpdateClient client = new UpdateClient(BASE, url -> bigHeader)) {
            assertIoFailsWithoutUrl(client::check);
        }

        // Oversize stream with unknown Content-Length
        byte[] tooBig = new byte[4097];
        Arrays.fill(tooBig, (byte) 'a');
        FakeConnection bigStream = FakeConnection.ok(feedUrl, tooBig, -1L);
        try (UpdateClient client = new UpdateClient(BASE, url -> bigStream)) {
            assertIoFailsWithoutUrl(client::check);
        }

        // Spoofed Content-Length mismatch
        FakeConnection shortBody = FakeConnection.ok(feedUrl, body, body.length + 10L);
        try (UpdateClient client = new UpdateClient(BASE, url -> shortBody)) {
            assertIoFailsWithoutUrl(client::check);
        }
    }

    @Test
    public void downloadSuccessWithExactAndUnknownContentLength() throws Exception {
        UpdateFeed feed = validFeed();
        URL apkUrl = new URL(feed.apkUrl(BASE));

        File exactTarget = newEmptyFile("exact.apk");
        FakeConnection exactConn = FakeConnection.ok(apkUrl, APK_BYTES, APK_BYTES.length);
        try (UpdateClient client = new UpdateClient(BASE, url -> {
            assertEquals(apkUrl.toExternalForm(), url.toExternalForm());
            return exactConn;
        })) {
            client.download(feed, exactTarget);
        }
        assertArrayEquals(APK_BYTES, Files.readAllBytes(exactTarget.toPath()));
        assertTrue(exactConn.disconnectCalls.get() >= 1);

        File unknownTarget = newEmptyFile("unknown.apk");
        FakeConnection unknownConn = FakeConnection.ok(apkUrl, APK_BYTES, -1L);
        try (UpdateClient client = new UpdateClient(BASE, url -> unknownConn)) {
            client.download(feed, unknownTarget);
        }
        assertArrayEquals(APK_BYTES, Files.readAllBytes(unknownTarget.toPath()));
        assertTrue(unknownConn.disconnectCalls.get() >= 1);
    }

    @Test
    public void downloadCleansUpOnDigestMismatchLengthSpoofEncodingAndRedirect() throws Exception {
        UpdateFeed feed = validFeed();
        URL apkUrl = new URL(feed.apkUrl(BASE));

        // SHA-256 mismatch
        byte[] corrupted = APK_BYTES.clone();
        corrupted[0] ^= 0x01;
        File badHashFile = newEmptyFile("bad-hash.apk");
        FakeConnection badHashConn = FakeConnection.ok(apkUrl, corrupted, corrupted.length);
        try (UpdateClient client = new UpdateClient(BASE, url -> badHashConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, badHashFile));
        }
        assertFalse(badHashFile.exists());
        assertTrue(badHashConn.disconnectCalls.get() >= 1);

        // Spoofed Content-Length header
        File spoofFile = newEmptyFile("spoof.apk");
        FakeConnection spoofConn = FakeConnection.ok(apkUrl, APK_BYTES, APK_BYTES.length + 1L);
        try (UpdateClient client = new UpdateClient(BASE, url -> spoofConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, spoofFile));
        }
        assertFalse(spoofFile.exists());

        // Stream longer than declared feed size with unknown Content-Length
        byte[] extra = Arrays.copyOf(APK_BYTES, APK_BYTES.length + 1);
        File longFile = newEmptyFile("long.apk");
        FakeConnection longConn = FakeConnection.ok(apkUrl, extra, -1L);
        try (UpdateClient client = new UpdateClient(BASE, url -> longConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, longFile));
        }
        assertFalse(longFile.exists());

        // Stream shorter than declared feed size with unknown Content-Length
        byte[] truncated = Arrays.copyOf(APK_BYTES, APK_BYTES.length - 1);
        File shortFile = newEmptyFile("short.apk");
        FakeConnection shortConn = FakeConnection.ok(apkUrl, truncated, -1L);
        try (UpdateClient client = new UpdateClient(BASE, url -> shortConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, shortFile));
        }
        assertFalse(shortFile.exists());

        // Multiple Content-Encoding headers including gzip
        File multiEncFile = newEmptyFile("enc.apk");
        FakeConnection multiEncConn = FakeConnection.ok(apkUrl, APK_BYTES, APK_BYTES.length);
        multiEncConn.headerFields.put("Content-Encoding", Arrays.asList("identity", "gzip"));
        try (UpdateClient client = new UpdateClient(BASE, url -> multiEncConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, multiEncFile));
        }
        assertFalse(multiEncFile.exists());

        // Redirect 301
        File redirFile = newEmptyFile("redir.apk");
        FakeConnection redirConn = FakeConnection.withStatus(apkUrl, 301, APK_BYTES, APK_BYTES.length);
        try (UpdateClient client = new UpdateClient(BASE, url -> redirConn)) {
            assertIoFailsWithoutUrl(() -> client.download(feed, redirFile));
        }
        assertFalse(redirFile.exists());
    }

    @Test
    public void downloadPreservesInvalidTargetsWithoutOpeningConnection() throws Exception {
        UpdateFeed feed = validFeed();
        AtomicInteger opens = new AtomicInteger();

        File nonEmpty = tempFolder.newFile("nonempty.apk");
        byte[] existing = "keep-me".getBytes(StandardCharsets.UTF_8);
        Files.write(nonEmpty.toPath(), existing);

        File dir = tempFolder.newFolder("dir");
        File missing = new File(tempFolder.getRoot(), "missing.apk");
        File emptyReal = tempFolder.newFile("empty-real.apk");
        Path symlinkPath = tempFolder.getRoot().toPath().resolve("sym.apk");
        Files.createSymbolicLink(symlinkPath, emptyReal.toPath());

        try (UpdateClient client = new UpdateClient(BASE, url -> {
            opens.incrementAndGet();
            throw new IOException("Must not open");
        })) {
            assertIoFailsWithoutUrl(() -> client.download(feed, null));
            assertIoFailsWithoutUrl(() -> client.download(feed, nonEmpty));
            assertIoFailsWithoutUrl(() -> client.download(feed, dir));
            assertIoFailsWithoutUrl(() -> client.download(feed, missing));
            assertIoFailsWithoutUrl(() -> client.download(feed, symlinkPath.toFile()));
        }

        assertEquals(0, opens.get());
        assertArrayEquals(existing, Files.readAllBytes(nonEmpty.toPath()));
        assertTrue(dir.isDirectory());
        assertTrue(Files.isSymbolicLink(symlinkPath));
        assertTrue(emptyReal.exists());
    }

    @Test
    public void closeBeforeAndDuringDownloadCancelsAndCleansUp() throws Exception {
        UpdateFeed feed = validFeed();
        URL apkUrl = new URL(feed.apkUrl(BASE));

        // Closed before call
        File preClosedFile = newEmptyFile("preclosed.apk");
        AtomicInteger preOpens = new AtomicInteger();
        UpdateClient preClosed = new UpdateClient(BASE, url -> {
            preOpens.incrementAndGet();
            return FakeConnection.ok(apkUrl, APK_BYTES, APK_BYTES.length);
        });
        preClosed.close();
        assertIoFailsWithoutUrl(() -> preClosed.download(feed, preClosedFile));
        assertEquals(0, preOpens.get());
        assertFalse(preClosedFile.exists());

        // Cancelled while reading
        File cancelFile = newEmptyFile("cancel.apk");
        CountDownLatch startedReading = new CountDownLatch(1);
        CountDownLatch disconnected = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        FakeConnection blockingConn = new FakeConnection(apkUrl, 200, APK_BYTES.length) {
            @Override
            public InputStream getInputStream() {
                return new InputStream() {
                    private int sent;

                    @Override
                    public int read() throws IOException {
                        if (sent == 0) {
                            sent++;
                            return APK_BYTES[0] & 0xFF;
                        }
                        startedReading.countDown();
                        try {
                            if (!disconnected.await(5, TimeUnit.SECONDS)) {
                                throw new IOException("Cancel did not disconnect");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        cancelled.set(true);
                        return -1;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        if (len == 0) {
                            return 0;
                        }
                        int value = read();
                        if (value == -1) {
                            return -1;
                        }
                        b[off] = (byte) value;
                        return 1;
                    }
                };
            }

            @Override
            public void disconnect() {
                super.disconnect();
                disconnected.countDown();
            }
        };

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try (UpdateClient client = new UpdateClient(BASE, url -> blockingConn)) {
            Future<?> future = exec.submit(() -> {
                client.download(feed, cancelFile);
                return null;
            });
            assertTrue(startedReading.await(5, TimeUnit.SECONDS));
            client.close();
            try {
                future.get(5, TimeUnit.SECONDS);
                fail("Expected cancellation IOException");
            } catch (ExecutionException expected) {
                assertTrue(expected.getCause() instanceof IOException);
            }
            assertTrue(disconnected.await(5, TimeUnit.SECONDS));
            assertTrue(cancelled.get());
        } finally {
            exec.shutdownNow();
        }
        assertFalse(cancelFile.exists());
    }

    @Test
    public void downloadFailsWhenTotalDeadlineExpires() throws Exception {
        UpdateFeed feed = validFeed();
        URL apkUrl = new URL(feed.apkUrl(BASE));
        File slowFile = newEmptyFile("slow.apk");
        FakeConnection slowConn = new FakeConnection(apkUrl, 200, APK_BYTES.length) {
            @Override
            public InputStream getInputStream() {
                return new InputStream() {
                    private int index;

                    @Override
                    public int read() {
                        if (index >= APK_BYTES.length) {
                            return -1;
                        }
                        try {
                            Thread.sleep(30L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return APK_BYTES[index++] & 0xFF;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) {
                        if (len == 0) {
                            return 0;
                        }
                        int value = read();
                        if (value == -1) {
                            return -1;
                        }
                        b[off] = (byte) value;
                        return 1;
                    }
                };
            }
        };

        try (UpdateClient client = new UpdateClient(BASE, url -> slowConn, TimeUnit.MILLISECONDS.toNanos(10L))) {
            assertIoFailsWithoutUrl(() -> client.download(feed, slowFile));
        }
        assertFalse(slowFile.exists());
        assertTrue(slowConn.disconnectCalls.get() >= 1);
    }

    private static void assertGitHubIoFailsWithoutLeaking(ThrowingRunnable action) {
        try {
            action.run();
            fail("Expected IOException");
        } catch (IOException expected) {
            String msg = expected.getMessage();
            assertFalse(msg.contains("github.com"));
            assertFalse(msg.contains("githubusercontent.com"));
            assertFalse(msg.contains("SECRET_SIG"));
            assertFalse(msg.contains(GH_REPO));
        }
    }

    @Test
    public void gitHubCheckDirectAndRedirectFlows() throws Exception {
        byte[] body = feedJson(3, "1.2", APK_BYTES.length, sha256Hex(APK_BYTES));

        // Direct 200 on latest.json
        FakeConnection direct = FakeConnection.ok(new URL(GH_LATEST), body, body.length);
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            assertEquals(GH_LATEST, url.toExternalForm());
            return direct;
        })) {
            UpdateFeed feed = client.check();
            assertEquals(3, feed.versionCode);
        }
        assertFalse(direct.getInstanceFollowRedirects());
        assertTrue(direct.disconnectCalls.get() >= 1);

        // latest -> absolute tag -> CDN -> 200
        List<FakeConnection> hopConns = new ArrayList<>();
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            String s = url.toExternalForm();
            FakeConnection c;
            if (GH_LATEST.equals(s)) {
                c = FakeConnection.redirect(url, 302, GH_TAG_3);
            } else if (GH_TAG_3.equals(s)) {
                c = FakeConnection.redirect(url, 307, GH_CDN);
            } else if (GH_CDN.equals(s)) {
                c = FakeConnection.ok(url, body, body.length);
            } else {
                throw new IOException("Unexpected URL in test");
            }
            hopConns.add(c);
            return c;
        })) {
            UpdateFeed feed = client.check();
            assertEquals(3, feed.versionCode);
        }
        assertEquals(3, hopConns.size());
        for (FakeConnection c : hopConns) {
            assertFalse(c.getInstanceFollowRedirects());
            assertFalse(c.getUseCaches());
            assertEquals("identity", c.requestHeaders.get("Accept-Encoding"));
            assertNull(c.requestHeaders.get("Authorization"));
            assertNull(c.requestHeaders.get("Cookie"));
            assertTrue(c.disconnectCalls.get() >= 1);
        }

        // latest -> origin-relative tag -> objects CDN -> 200
        List<String> seenUrls = new ArrayList<>();
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            String s = url.toExternalForm();
            seenUrls.add(s);
            if (GH_LATEST.equals(s)) {
                return FakeConnection.redirect(url, 303, "/" + GH_REPO + "/releases/download/v3/latest.json");
            }
            if (GH_TAG_3.equals(s)) {
                return FakeConnection.redirect(url, 308, GH_OBJECTS_CDN);
            }
            if (GH_OBJECTS_CDN.equals(s)) {
                return FakeConnection.ok(url, body, body.length);
            }
            throw new IOException("Unexpected URL in test");
        })) {
            UpdateFeed feed = client.check();
            assertEquals(3, feed.versionCode);
        }
        assertEquals(Arrays.asList(GH_LATEST, GH_TAG_3, GH_OBJECTS_CDN), seenUrls);
    }

    @Test
    public void gitHubDownloadDirectAndCdnRedirect() throws Exception {
        UpdateFeed feed = validFeed();

        // Direct 200 on APK URL
        File directFile = newEmptyFile("gh-direct.apk");
        FakeConnection direct = FakeConnection.ok(new URL(GH_APK_3), APK_BYTES, APK_BYTES.length);
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            assertEquals(GH_APK_3, url.toExternalForm());
            return direct;
        })) {
            client.download(feed, directFile);
        }
        assertArrayEquals(APK_BYTES, Files.readAllBytes(directFile.toPath()));
        assertTrue(direct.disconnectCalls.get() >= 1);

        // APK -> 302 -> CDN -> 200
        File cdnFile = newEmptyFile("gh-cdn.apk");
        List<FakeConnection> conns = new ArrayList<>();
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            String s = url.toExternalForm();
            FakeConnection c;
            if (GH_APK_3.equals(s)) {
                c = FakeConnection.redirect(url, 302, GH_CDN);
            } else if (GH_CDN.equals(s)) {
                c = FakeConnection.ok(url, APK_BYTES, APK_BYTES.length);
            } else {
                throw new IOException("Unexpected URL in test");
            }
            conns.add(c);
            return c;
        })) {
            client.download(feed, cdnFile);
        }
        assertArrayEquals(APK_BYTES, Files.readAllBytes(cdnFile.toPath()));
        assertEquals(2, conns.size());
        for (FakeConnection c : conns) {
            assertFalse(c.getInstanceFollowRedirects());
            assertTrue(c.disconnectCalls.get() >= 1);
        }
    }

    @Test
    public void gitHubRejectsTagMismatchBadRedirectsCdnReRedirectAndMultipleLocations() throws Exception {
        byte[] bodyV3 = feedJson(3, "1.2", APK_BYTES.length, sha256Hex(APK_BYTES));
        UpdateFeed feed = validFeed();

        // Redirect tag v4 while JSON reports versionCode 3
        String tagV4 = GH_BASE + "download/v4/latest.json";
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            String s = url.toExternalForm();
            if (GH_LATEST.equals(s)) {
                return FakeConnection.redirect(url, 302, tagV4);
            }
            if (tagV4.equals(s)) {
                return FakeConnection.ok(url, bodyV3, bodyV3.length);
            }
            throw new IOException("Unexpected URL");
        })) {
            assertGitHubIoFailsWithoutLeaking(client::check);
        }

        // CDN re-redirect forbidden (even to another valid CDN URL)
        File reRedirFile = newEmptyFile("gh-cdn-reredir.apk");
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            String s = url.toExternalForm();
            if (GH_APK_3.equals(s)) {
                return FakeConnection.redirect(url, 302, GH_CDN);
            }
            if (GH_CDN.equals(s)) {
                return FakeConnection.redirect(url, 302, GH_OBJECTS_CDN);
            }
            throw new IOException("Must not follow CDN redirect");
        })) {
            assertGitHubIoFailsWithoutLeaking(() -> client.download(feed, reRedirFile));
        }
        assertFalse(reRedirFile.exists());

        // Cross-origin, other repo, wrong asset, port, http, and custom base redirect rejection
        String[] badTargets = {
                "https://evil.example.com/github-production-release-asset/42/abc?sig=SECRET_SIG",
                "https://github.com/Other-1/OtherRepo/releases/download/v3/latest.json",
                "https://github.com/" + GH_REPO + "/releases/download/v3/MizutamaTV.apk",
                "https://github.com:443/" + GH_REPO + "/releases/download/v3/latest.json",
                "http://github.com/" + GH_REPO + "/releases/download/v3/latest.json",
                "https://release-assets.githubusercontent.com:443/github-production-release-asset/42/abc?sig=SECRET_SIG",
                "http://release-assets.githubusercontent.com/github-production-release-asset/42/abc?sig=SECRET_SIG"
        };
        for (String bad : badTargets) {
            try (UpdateClient client = new UpdateClient(
                    GH_BASE, url -> FakeConnection.redirect(url, 302, bad))) {
                assertGitHubIoFailsWithoutLeaking(client::check);
            }
        }

        // Multiple Location headers rejected
        FakeConnection multiLoc = FakeConnection.withStatus(new URL(GH_APK_3), 302, new byte[0], 0L);
        multiLoc.headerFields.put("Location", Arrays.asList(GH_CDN, GH_OBJECTS_CDN));
        File multiLocFile = newEmptyFile("gh-multiloc.apk");
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> multiLoc)) {
            assertGitHubIoFailsWithoutLeaking(() -> client.download(feed, multiLocFile));
        }
        assertFalse(multiLocFile.exists());

        // Custom distribution base still rejects redirect even to official GitHub CDN
        FakeConnection customRedir = FakeConnection.redirect(new URL(BASE + "latest.json"), 302, GH_CDN);
        try (UpdateClient client = new UpdateClient(BASE, url -> customRedir)) {
            assertIoFailsWithoutUrl(client::check);
        }

        // Disallowed redirect status (300) rejected on GitHub
        FakeConnection status300 = FakeConnection.redirect(new URL(GH_LATEST), 300, GH_TAG_3);
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> status300)) {
            assertGitHubIoFailsWithoutLeaking(client::check);
        }

        // Silent URL change on redirect hop rejected
        FakeConnection silentMove = FakeConnection.redirect(new URL(GH_LATEST), 302, GH_TAG_3);
        silentMove.overrideUrl = new URL("https://evil.example.com/moved");
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> silentMove)) {
            assertGitHubIoFailsWithoutLeaking(client::check);
        }
    }

    @Test
    public void gitHubCloseDuringRedirectAndCdnReadCancelsAndCleansUp() throws Exception {
        UpdateFeed feed = validFeed();

        // Close before hop 1 opens (triggered inside hop 0's disconnect)
        File midFile = newEmptyFile("gh-mid-cancel.apk");
        AtomicInteger opens = new AtomicInteger();
        UpdateClient[] holder = new UpdateClient[1];
        try (UpdateClient client = new UpdateClient(GH_BASE, url -> {
            int n = opens.incrementAndGet();
            if (n == 1) {
                return new FakeConnection(url, 302, new byte[0], 0L) {
                    {
                        headerFields.put("Location", Collections.singletonList(GH_CDN));
                    }

                    @Override
                    public void disconnect() {
                        super.disconnect();
                        holder[0].close();
                    }
                };
            }
            throw new IOException("Must not open second hop after close");
        })) {
            holder[0] = client;
            assertGitHubIoFailsWithoutLeaking(() -> client.download(feed, midFile));
        }
        assertEquals(1, opens.get());
        assertFalse(midFile.exists());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private static class FakeConnection extends HttpsURLConnection {
        private final int status;
        private final long contentLength;
        private final byte[] body;
        final Map<String, String> requestHeaders = new HashMap<>();
        final Map<String, List<String>> headerFields = new HashMap<>();
        final AtomicInteger disconnectCalls = new AtomicInteger();
        String contentEncoding;
        URL overrideUrl;

        FakeConnection(URL url, int status, long contentLength) {
            this(url, status, new byte[0], contentLength);
        }

        FakeConnection(URL url, int status, byte[] body, long contentLength) {
            super(url);
            this.status = status;
            this.body = body;
            this.contentLength = contentLength;
        }

        static FakeConnection ok(URL url, byte[] body, long contentLength) {
            return new FakeConnection(url, 200, body, contentLength);
        }

        static FakeConnection withStatus(URL url, int status, byte[] body, long contentLength) {
            return new FakeConnection(url, status, body, contentLength);
        }

        static FakeConnection redirect(URL url, int status, String location) {
            FakeConnection conn = new FakeConnection(url, status, new byte[0], 0L);
            conn.headerFields.put("Location", Collections.singletonList(location));
            return conn;
        }

        @Override
        public void connect() {
        }

        @Override
        public void disconnect() {
            disconnectCalls.incrementAndGet();
        }

        @Override
        public boolean usingProxy() {
            return false;
        }

        @Override
        public int getResponseCode() {
            return status;
        }

        @Override
        public URL getURL() {
            return overrideUrl != null ? overrideUrl : url;
        }

        @Override
        public String getContentEncoding() {
            return contentEncoding;
        }

        @Override
        public long getContentLengthLong() {
            return contentLength;
        }

        @Override
        public Map<String, List<String>> getHeaderFields() {
            if (headerFields.isEmpty() && contentEncoding != null) {
                return Collections.singletonMap("Content-Encoding", Collections.singletonList(contentEncoding));
            }
            return headerFields;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void setRequestProperty(String key, String value) {
            requestHeaders.put(key, value);
        }

        @Override
        public String getCipherSuite() {
            return "TLS_AES_128_GCM_SHA256";
        }

        @Override
        public Certificate[] getLocalCertificates() {
            return null;
        }

        @Override
        public Certificate[] getServerCertificates() {
            return new Certificate[0];
        }
    }
}
