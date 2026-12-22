package com.tamako.mizutama.tv.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class UpdateFeed {
    public static final String PACKAGE_NAME = "com.tamako.mizutama.tv";

    static final int MAX_FEED_BYTES = 4096;
    static final long MAX_APK_BYTES = 32L * 1024L * 1024L;
    static final int REQUIRED_MIN_SDK = 31;
    static final int MAX_VERSION_CODE = 2_100_000_000;
    static final String LATEST_FILE = "latest.json";
    static final String APK_FILE = "MizutamaTV.apk";

    private static final int MAX_BASE_URL_LENGTH = 256;
    private static final int MAX_HOST_LENGTH = 253;
    private static final String HTTPS_PREFIX = "https://";
    private static final String BASE_PATH = "/mizutama/tv/";

    private static final Pattern HOST_LABEL_PATTERN =
            Pattern.compile("\\A[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\z");
    private static final Pattern FEED_PATTERN = Pattern.compile(
            "\\A\\{\"schema\":1,"
                    + "\"packageName\":\"com\\.tamako\\.mizutama\\.tv\","
                    + "\"versionCode\":([1-9][0-9]{0,9}),"
                    + "\"versionName\":\"([0-9]{1,4}(?:\\.[0-9]{1,4}){1,2})\","
                    + "\"minSdk\":31,"
                    + "\"size\":([1-9][0-9]{0,7}),"
                    + "\"sha256\":\"([0-9a-f]{64})\"\\}\\z");

    public final int versionCode;
    public final int minSdk;
    public final String versionName;
    public final String packageName;
    public final String sha256;
    public final long size;

    private UpdateFeed(int versionCode, String versionName, int minSdk, long size, String sha256) {
        this.packageName = PACKAGE_NAME;
        this.versionCode = versionCode;
        this.versionName = versionName;
        this.minSdk = minSdk;
        this.size = size;
        this.sha256 = sha256;
    }

    public static UpdateFeed parse(byte[] raw) throws IOException {
        if (raw == null || raw.length < 1 || raw.length > MAX_FEED_BYTES) {
            throw new IOException("Invalid update feed length");
        }
        int lineLength = raw.length - 1;
        if (raw[lineLength] != '\n') {
            throw new IOException("Invalid update feed terminator");
        }
        for (int i = 0; i < lineLength; i++) {
            int b = raw[i] & 0xFF;
            if (b < 0x21 || b > 0x7E) {
                throw new IOException("Invalid update feed encoding");
            }
        }
        String line = new String(raw, 0, lineLength, StandardCharsets.US_ASCII);
        Matcher matcher = FEED_PATTERN.matcher(line);
        if (!matcher.matches()) {
            throw new IOException("Invalid update feed format");
        }
        long parsedVersionCode = Long.parseLong(matcher.group(1));
        if (parsedVersionCode < 1L || parsedVersionCode > MAX_VERSION_CODE) {
            throw new IOException("Invalid update versionCode");
        }
        long parsedSize = Long.parseLong(matcher.group(3));
        if (parsedSize < 1L || parsedSize > MAX_APK_BYTES) {
            throw new IOException("Invalid update size");
        }
        return new UpdateFeed(
                (int) parsedVersionCode,
                matcher.group(2),
                REQUIRED_MIN_SDK,
                parsedSize,
                matcher.group(4));
    }

    public boolean isNewerThan(long installedVersionCode, int sdk) {
        return installedVersionCode >= 0L && sdk >= minSdk && versionCode > installedVersionCode;
    }

    public static String requireBase(String base) throws IOException {
        if (base == null || base.isEmpty() || base.length() > MAX_BASE_URL_LENGTH) {
            throw new IOException("Invalid update base URL");
        }
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                throw new IOException("Invalid update base URL");
            }
        }
        if (!base.startsWith(HTTPS_PREFIX)) {
            throw new IOException("Invalid update base URL");
        }
        if (GitHubReleaseUrls.isGitHubBaseCandidate(base)) {
            GitHubReleaseUrls.requireRepoFromBase(base);
            return base;
        }
        int hostStart = HTTPS_PREFIX.length();
        int pathStart = base.indexOf('/', hostStart);
        if (pathStart < 0 || !BASE_PATH.equals(base.substring(pathStart))) {
            throw new IOException("Invalid update base URL");
        }
        String host = base.substring(hostStart, pathStart);
        if (host.isEmpty() || host.length() > MAX_HOST_LENGTH) {
            throw new IOException("Invalid update base URL");
        }
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2) {
            throw new IOException("Invalid update base URL");
        }
        for (String label : labels) {
            if (!HOST_LABEL_PATTERN.matcher(label).matches()) {
                throw new IOException("Invalid update base URL");
            }
        }
        String tld = labels[labels.length - 1];
        if (tld.length() < 2 || (!isLowerAsciiLetters(tld) && !tld.startsWith("xn--"))) {
            throw new IOException("Invalid update base URL");
        }
        return base;
    }

    public String apkUrl(String base) throws IOException {
        String validated = requireBase(base);
        if (GitHubReleaseUrls.isGitHubBaseCandidate(validated)) {
            return GitHubReleaseUrls.apkUrl(validated, versionCode);
        }
        return validated + "v" + versionCode + "/" + APK_FILE;
    }

    private static boolean isLowerAsciiLetters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 'a' || ch > 'z') {
                return false;
            }
        }
        return true;
    }
}
