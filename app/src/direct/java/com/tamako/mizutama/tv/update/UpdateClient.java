package com.tamako.mizutama.tv.update;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

public final class UpdateClient implements Closeable {
    interface ConnectionFactory {
        HttpsURLConnection open(URL url) throws IOException;
    }

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final long DEFAULT_MAX_DURATION_NANOS = TimeUnit.SECONDS.toNanos(60L);
    private static final int FEED_BUFFER_BYTES = 4096;
    private static final int APK_BUFFER_BYTES = 16 * 1024;
    private static final String USER_AGENT = "MizutamaTV-Updater";

    private final String base;
    private final String githubRepo;
    private final ConnectionFactory factory;
    private final long maxDurationNanos;
    private final Object lock = new Object();

    private volatile boolean closed;
    private HttpsURLConnection activeConnection;

    public UpdateClient(String base) throws IOException {
        this(base, UpdateClient::openHttps, DEFAULT_MAX_DURATION_NANOS);
    }

    UpdateClient(String base, ConnectionFactory factory) throws IOException {
        this(base, factory, DEFAULT_MAX_DURATION_NANOS);
    }

    UpdateClient(String base, ConnectionFactory factory, long maxDurationNanos) throws IOException {
        if (factory == null || maxDurationNanos <= 0L) {
            throw new IOException("Invalid update client configuration");
        }
        this.base = UpdateFeed.requireBase(base);
        this.githubRepo = GitHubReleaseUrls.findRepoFromBase(this.base);
        this.factory = factory;
        this.maxDurationNanos = maxDurationNanos;
    }

    public UpdateFeed check() throws IOException {
        long deadline = System.nanoTime() + maxDurationNanos;
        boolean githubMode = githubRepo != null;
        URL url = parseHttpsUrl(githubMode
                ? GitHubReleaseUrls.latestFeedUrl(base)
                : base + UpdateFeed.LATEST_FILE);
        GitHubReleaseUrls.HopState initialState = githubMode
                ? GitHubReleaseUrls.HopState.GITHUB_LATEST
                : GitHubReleaseUrls.HopState.CUSTOM;
        TagHolder observedTag = new TagHolder();
        HttpsURLConnection conn = openFollowingAllowedRedirects(
                url, initialState, "application/json", deadline, observedTag);
        try {
            long contentLength = verifyFinalResponse(conn, UpdateFeed.MAX_FEED_BYTES, -1L, deadline);
            ByteArrayOutputStream out = new ByteArrayOutputStream(FEED_BUFFER_BYTES);
            byte[] buffer = new byte[FEED_BUFFER_BYTES];
            long total = 0L;
            try (InputStream in = conn.getInputStream()) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    checkActiveAndDeadline(deadline);
                    if (read == 0) {
                        continue;
                    }
                    if (read > UpdateFeed.MAX_FEED_BYTES - total) {
                        throw new IOException("Update feed too large");
                    }
                    out.write(buffer, 0, read);
                    total += read;
                }
            }
            checkActiveAndDeadline(deadline);
            if (total == 0L || (contentLength >= 0L && total != contentLength)) {
                throw new IOException("Update feed length mismatch");
            }
            UpdateFeed feed = UpdateFeed.parse(out.toByteArray());
            if (observedTag.value != null && observedTag.value.intValue() != feed.versionCode) {
                throw new IOException("Update feed tag mismatch");
            }
            return feed;
        } finally {
            releaseConnection(conn);
        }
    }

    public void download(UpdateFeed feed, File target) throws IOException {
        if (feed == null) {
            throw new IOException("Update feed is required");
        }
        Path targetPath = validateEmptyTarget(target);
        boolean deleteOnFailure = true;
        try {
            long deadline = System.nanoTime() + maxDurationNanos;
            URL url = parseHttpsUrl(feed.apkUrl(base));
            GitHubReleaseUrls.HopState initialState = githubRepo != null
                    ? GitHubReleaseUrls.HopState.GITHUB_APK
                    : GitHubReleaseUrls.HopState.CUSTOM;
            HttpsURLConnection conn = openFollowingAllowedRedirects(
                    url, initialState, "application/vnd.android.package-archive", deadline, null);
            try {
                verifyFinalResponse(conn, UpdateFeed.MAX_APK_BYTES, feed.size, deadline);
                MessageDigest digest = sha256Digest();
                byte[] expectedHash = hexToBytes(feed.sha256);
                byte[] buffer = new byte[APK_BUFFER_BYTES];
                long total = 0L;
                try (InputStream in = conn.getInputStream();
                     FileChannel channel = FileChannel.open(
                             targetPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    if (channel.size() != 0L) {
                        deleteOnFailure = false;
                        throw new IOException("Target file must be empty");
                    }
                    try (OutputStream out = Channels.newOutputStream(channel)) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            checkActiveAndDeadline(deadline);
                            if (read == 0) {
                                continue;
                            }
                            if (read > feed.size - total) {
                                throw new IOException("Update APK too large");
                            }
                            digest.update(buffer, 0, read);
                            out.write(buffer, 0, read);
                            total += read;
                        }
                        out.flush();
                    }
                }
                checkActiveAndDeadline(deadline);
                if (total != feed.size) {
                    throw new IOException("Update APK length mismatch");
                }
                if (!MessageDigest.isEqual(digest.digest(), expectedHash)) {
                    throw new IOException("Update APK digest mismatch");
                }
                checkActiveAndDeadline(deadline);
                deleteOnFailure = false;
            } finally {
                releaseConnection(conn);
            }
        } finally {
            if (deleteOnFailure) {
                deleteQuietly(targetPath);
            }
        }
    }

    @Override
    public void close() {
        final HttpsURLConnection conn;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            conn = activeConnection;
            activeConnection = null;
        }
        if (conn != null) {
            Thread thread = new Thread(() -> disconnectQuietly(conn), "mizutama-update-close");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private HttpsURLConnection openPrepared(URL url, String accept, long deadline) throws IOException {
        checkActiveAndDeadline(deadline);
        HttpsURLConnection conn = factory.open(url);
        if (conn == null) {
            throw new IOException("Failed to open update connection");
        }
        boolean registered = false;
        synchronized (lock) {
            if (!closed && activeConnection == null && !Thread.currentThread().isInterrupted()) {
                activeConnection = conn;
                registered = true;
            }
        }
        if (!registered) {
            disconnectQuietly(conn);
            checkActiveAndDeadline(deadline);
            throw new IOException("Update client busy");
        }
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setDoInput(true);
            conn.setDoOutput(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Cache-Control", "no-store");
            conn.setRequestProperty("User-Agent", USER_AGENT);
            checkActiveAndDeadline(deadline);
            return conn;
        } catch (IOException | RuntimeException e) {
            releaseConnection(conn);
            throw e;
        }
    }

    private HttpsURLConnection openFollowingAllowedRedirects(
            URL initialUrl,
            GitHubReleaseUrls.HopState initialState,
            String accept,
            long deadline,
            TagHolder observedTag) throws IOException {
        URL currentUrl = initialUrl;
        GitHubReleaseUrls.HopState state = initialState;
        int redirects = 0;
        while (true) {
            HttpsURLConnection conn = openPrepared(currentUrl, accept, deadline);
            boolean keepOpen = false;
            try {
                checkActiveAndDeadline(deadline);
                int code = conn.getResponseCode();
                checkActiveAndDeadline(deadline);
                verifyActualUrl(conn, currentUrl);
                if (code == HttpURLConnection.HTTP_OK) {
                    keepOpen = true;
                    return conn;
                }
                if (githubRepo == null || !GitHubReleaseUrls.isRedirectStatus(code)) {
                    throw new IOException("Unexpected HTTP status");
                }
                if (redirects >= GitHubReleaseUrls.MAX_REDIRECTS) {
                    throw new IOException("Too many redirects");
                }
                String location = readSingleLocationHeader(conn);
                GitHubReleaseUrls.RedirectTarget next =
                        GitHubReleaseUrls.resolveRedirect(state, githubRepo, location);
                if (next.observedTagVersionCode != null && observedTag != null) {
                    observedTag.value = next.observedTagVersionCode;
                }
                currentUrl = parseHttpsUrl(next.url);
                state = next.nextState;
                redirects++;
            } finally {
                if (!keepOpen) {
                    releaseConnection(conn);
                }
            }
        }
    }

    private static void verifyActualUrl(HttpsURLConnection conn, URL expectedUrl) throws IOException {
        URL actualUrl = conn.getURL();
        if (actualUrl != null && !expectedUrl.toExternalForm().equals(actualUrl.toExternalForm())) {
            throw new IOException("Unexpected redirect");
        }
    }

    private static String readSingleLocationHeader(HttpsURLConnection conn) throws IOException {
        String found = null;
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String key = entry.getKey();
                if (key == null || !"location".equals(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                List<String> values = entry.getValue();
                if (values == null) {
                    continue;
                }
                for (String value : values) {
                    if (value == null || found != null) {
                        throw new IOException("Invalid redirect");
                    }
                    found = value;
                }
            }
        }
        String single = conn.getHeaderField("Location");
        if (found != null) {
            if (single != null && !found.equals(single)) {
                throw new IOException("Invalid redirect");
            }
            return found;
        }
        if (single == null) {
            throw new IOException("Invalid redirect");
        }
        return single;
    }

    private long verifyFinalResponse(
            HttpsURLConnection conn,
            long maxBytes,
            long expectedExactBytes,
            long deadline) throws IOException {
        checkActiveAndDeadline(deadline);
        verifyIdentityEncoding(conn);
        long contentLength = conn.getContentLengthLong();
        if (contentLength < -1L || contentLength == 0L || contentLength > maxBytes) {
            throw new IOException("Invalid content length");
        }
        if (expectedExactBytes >= 0L && contentLength >= 0L && contentLength != expectedExactBytes) {
            throw new IOException("Content length mismatch");
        }
        return contentLength;
    }

    private static final class TagHolder {
        Integer value;
    }

    private static void verifyIdentityEncoding(HttpsURLConnection conn) throws IOException {
        String encoding = conn.getContentEncoding();
        if (encoding != null && !isIdentity(encoding)) {
            throw new IOException("Unsupported content encoding");
        }
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null || !"content-encoding".equals(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null) {
                continue;
            }
            for (String value : values) {
                if (value == null || !isIdentity(value)) {
                    throw new IOException("Unsupported content encoding");
                }
            }
        }
    }

    private static boolean isIdentity(String value) {
        return "identity".equals(value.trim().toLowerCase(Locale.ROOT));
    }

    private void checkActiveAndDeadline(long deadline) throws IOException {
        if (closed || Thread.currentThread().isInterrupted()) {
            throw new IOException("Update cancelled");
        }
        if (deadline - System.nanoTime() <= 0L) {
            throw new IOException("Update timed out");
        }
    }

    private void releaseConnection(HttpsURLConnection conn) {
        synchronized (lock) {
            if (activeConnection == conn) {
                activeConnection = null;
            }
        }
        disconnectQuietly(conn);
    }

    private static void disconnectQuietly(HttpsURLConnection conn) {
        try {
            conn.disconnect();
        } catch (RuntimeException ignored) {
            // Best-effort cleanup.
        }
    }

    private static HttpsURLConnection openHttps(URL url) throws IOException {
        if (!"https".equals(url.getProtocol())) {
            throw new IOException("HTTPS required");
        }
        URLConnection conn = url.openConnection();
        if (!(conn instanceof HttpsURLConnection)) {
            throw new IOException("HTTPS connection required");
        }
        return (HttpsURLConnection) conn;
    }

    private static URL parseHttpsUrl(String rawUrl) throws IOException {
        try {
            URL url = new URL(rawUrl);
            if (!"https".equals(url.getProtocol())) {
                throw new IOException("HTTPS required");
            }
            return url;
        } catch (MalformedURLException e) {
            throw new IOException("Invalid update URL");
        }
    }

    private static Path validateEmptyTarget(File target) throws IOException {
        if (target == null) {
            throw new IOException("Target file is required");
        }
        Path path = target.toPath();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Target must be a regular file");
        }
        if (Files.size(path) != 0L) {
            throw new IOException("Target file must be empty");
        }
        return path;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup.
        }
    }

    private static MessageDigest sha256Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable");
        }
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
