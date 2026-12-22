package com.tamako.mizutama.tv.update;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GitHubReleaseUrls {
    static final int MAX_REDIRECTS = 2;

    private static final int MAX_LOCATION_LENGTH = 4096;
    private static final String HTTPS_PREFIX = "https://";
    private static final String GITHUB_HOST = "github.com";
    private static final String GITHUB_ORIGIN = HTTPS_PREFIX + GITHUB_HOST;
    private static final String GITHUB_BASE_PREFIX = GITHUB_ORIGIN + "/";
    private static final String RELEASES_SUFFIX = "/releases/";
    private static final String LATEST_DOWNLOAD_SUFFIX = "latest/download/" + UpdateFeed.LATEST_FILE;
    private static final String RELEASE_DOWNLOAD_PREFIX = "/releases/download/v";
    private static final String FEED_DOWNLOAD_SUFFIX = "/" + UpdateFeed.LATEST_FILE;

    private static final Pattern OWNER_PATTERN =
            Pattern.compile("\\A[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?\\z");
    private static final Pattern REPO_PATTERN =
            Pattern.compile("\\A[A-Za-z0-9._-]{1,100}\\z");
    private static final Pattern TAG_VERSION_PATTERN =
            Pattern.compile("\\A([1-9][0-9]{0,9})\\z");
    private static final Pattern CDN_PATH_PATTERN =
            Pattern.compile("\\A/github-production-release-asset/[1-9][0-9]{0,19}/[A-Za-z0-9][A-Za-z0-9_-]{0,127}\\z");

    private static final Set<String> ALLOWED_CDN_HOSTS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "release-assets.githubusercontent.com",
                    "objects.githubusercontent.com")));

    enum HopState {
        CUSTOM,
        GITHUB_LATEST,
        GITHUB_TAGGED_FEED,
        GITHUB_APK,
        CDN
    }

    static final class RedirectTarget {
        final String url;
        final HopState nextState;
        final Integer observedTagVersionCode;

        RedirectTarget(String url, HopState nextState, Integer observedTagVersionCode) {
            this.url = url;
            this.nextState = nextState;
            this.observedTagVersionCode = observedTagVersionCode;
        }
    }

    private GitHubReleaseUrls() {
    }

    static boolean isGitHubBaseCandidate(String base) {
        return base != null && base.startsWith(GITHUB_BASE_PREFIX);
    }

    static String requireRepoFromBase(String base) throws IOException {
        if (!isGitHubBaseCandidate(base) || !isPrintableAsciiNoSpace(base) || !base.endsWith(RELEASES_SUFFIX)) {
            throw new IOException("Invalid update base URL");
        }
        String slug = base.substring(GITHUB_BASE_PREFIX.length(), base.length() - RELEASES_SUFFIX.length());
        return requireValidRepoSlug(slug);
    }

    static String findRepoFromBase(String validatedBase) throws IOException {
        if (!isGitHubBaseCandidate(validatedBase)) {
            return null;
        }
        return requireRepoFromBase(validatedBase);
    }

    static String requireValidRepoSlug(String slug) throws IOException {
        if (slug == null || slug.isEmpty() || !isPrintableAsciiNoSpace(slug)) {
            throw new IOException("Invalid update base URL");
        }
        int slash = slug.indexOf('/');
        if (slash <= 0 || slash == slug.length() - 1 || slug.indexOf('/', slash + 1) >= 0) {
            throw new IOException("Invalid update base URL");
        }
        String owner = slug.substring(0, slash);
        String repo = slug.substring(slash + 1);
        if (!OWNER_PATTERN.matcher(owner).matches() || !REPO_PATTERN.matcher(repo).matches()) {
            throw new IOException("Invalid update base URL");
        }
        if (".".equals(repo) || "..".equals(repo) || repo.toLowerCase(Locale.ROOT).endsWith(".git")) {
            throw new IOException("Invalid update base URL");
        }
        return slug;
    }

    static String latestFeedUrl(String validatedBase) throws IOException {
        requireRepoFromBase(validatedBase);
        return validatedBase + LATEST_DOWNLOAD_SUFFIX;
    }

    static String apkUrl(String validatedBase, int versionCode) throws IOException {
        requireRepoFromBase(validatedBase);
        if (versionCode < 1 || versionCode > UpdateFeed.MAX_VERSION_CODE) {
            throw new IOException("Invalid update versionCode");
        }
        return validatedBase + "download/v" + versionCode + "/" + UpdateFeed.APK_FILE;
    }

    static boolean isRedirectStatus(int code) {
        return code == HttpURLConnection.HTTP_MOVED_PERM
                || code == HttpURLConnection.HTTP_MOVED_TEMP
                || code == HttpURLConnection.HTTP_SEE_OTHER
                || code == 307
                || code == 308;
    }

    static RedirectTarget resolveRedirect(HopState currentState, String repoSlug, String location)
            throws IOException {
        if (currentState == null || currentState == HopState.CUSTOM || currentState == HopState.CDN) {
            throw new IOException("Unexpected redirect");
        }
        String validSlug = requireValidRepoSlug(repoSlug);
        validateRawLocation(location);

        if (currentState == HopState.GITHUB_LATEST) {
            RedirectTarget tagged = tryResolveTaggedFeed(validSlug, location);
            if (tagged != null) {
                return tagged;
            }
        }
        if (currentState == HopState.GITHUB_LATEST
                || currentState == HopState.GITHUB_TAGGED_FEED
                || currentState == HopState.GITHUB_APK) {
            RedirectTarget cdn = tryResolveCdnAsset(location);
            if (cdn != null) {
                return cdn;
            }
        }
        throw new IOException("Unexpected redirect");
    }

    private static void validateRawLocation(String location) throws IOException {
        if (location == null || location.isEmpty() || location.length() > MAX_LOCATION_LENGTH) {
            throw new IOException("Invalid redirect");
        }
        if (!isPrintableAsciiNoSpace(location)) {
            throw new IOException("Invalid redirect");
        }
        if (location.indexOf('\\') >= 0 || location.indexOf('#') >= 0) {
            throw new IOException("Invalid redirect");
        }
    }

    private static RedirectTarget tryResolveTaggedFeed(String repoSlug, String location)
            throws IOException {
        String path;
        if (location.startsWith(GITHUB_ORIGIN + "/")) {
            path = location.substring(GITHUB_ORIGIN.length());
        } else if (location.startsWith("/") && !location.startsWith("//")) {
            path = location;
        } else {
            return null;
        }

        if (path.indexOf('?') >= 0 || path.indexOf('%') >= 0 || path.indexOf(';') >= 0) {
            throw new IOException("Invalid redirect");
        }
        String expectedPrefix = "/" + repoSlug + RELEASE_DOWNLOAD_PREFIX;
        if (!path.startsWith(expectedPrefix) || !path.endsWith(FEED_DOWNLOAD_SUFFIX)) {
            throw new IOException("Invalid redirect");
        }
        int tagStart = expectedPrefix.length();
        int tagEnd = path.length() - FEED_DOWNLOAD_SUFFIX.length();
        if (tagEnd <= tagStart) {
            throw new IOException("Invalid redirect");
        }
        String rawVersion = path.substring(tagStart, tagEnd);
        Matcher matcher = TAG_VERSION_PATTERN.matcher(rawVersion);
        if (!matcher.matches()) {
            throw new IOException("Invalid redirect");
        }
        long parsedVersion = Long.parseLong(matcher.group(1));
        if (parsedVersion < 1L || parsedVersion > UpdateFeed.MAX_VERSION_CODE) {
            throw new IOException("Invalid redirect");
        }

        String resolved = GITHUB_ORIGIN + path;
        verifyParsedHttpsUrl(resolved, GITHUB_HOST, path, null);
        return new RedirectTarget(resolved, HopState.GITHUB_TAGGED_FEED, Integer.valueOf((int) parsedVersion));
    }

    private static RedirectTarget tryResolveCdnAsset(String location) throws IOException {
        if (!location.startsWith(HTTPS_PREFIX)) {
            return null;
        }
        int hostStart = HTTPS_PREFIX.length();
        int pathStart = location.indexOf('/', hostStart);
        int queryStart = location.indexOf('?', hostStart);
        if (pathStart <= hostStart || (queryStart >= 0 && queryStart < pathStart)) {
            throw new IOException("Invalid redirect");
        }
        String host = location.substring(hostStart, pathStart);
        if (!ALLOWED_CDN_HOSTS.contains(host)) {
            throw new IOException("Invalid redirect");
        }
        String path = queryStart >= 0
                ? location.substring(pathStart, queryStart)
                : location.substring(pathStart);
        if (path.indexOf('%') >= 0 || !CDN_PATH_PATTERN.matcher(path).matches()) {
            throw new IOException("Invalid redirect");
        }
        String query = null;
        if (queryStart >= 0) {
            query = location.substring(queryStart + 1);
            if (query.isEmpty() || !isValidPercentEncoding(query)) {
                throw new IOException("Invalid redirect");
            }
        }
        verifyParsedHttpsUrl(location, host, path, query);
        return new RedirectTarget(location, HopState.CDN, null);
    }

    private static void verifyParsedHttpsUrl(
            String rawUrl, String expectedHost, String expectedPath, String expectedQuery)
            throws IOException {
        final URL parsed;
        try {
            parsed = new URL(rawUrl);
        } catch (MalformedURLException e) {
            throw new IOException("Invalid redirect");
        }
        if (!"https".equals(parsed.getProtocol())
                || parsed.getPort() != -1
                || parsed.getUserInfo() != null
                || parsed.getRef() != null
                || !expectedHost.equals(parsed.getHost())
                || !expectedPath.equals(parsed.getPath())) {
            throw new IOException("Invalid redirect");
        }
        String actualQuery = parsed.getQuery();
        if (expectedQuery == null ? actualQuery != null : !expectedQuery.equals(actualQuery)) {
            throw new IOException("Invalid redirect");
        }
    }

    private static boolean isPrintableAsciiNoSpace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidPercentEncoding(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == '%') {
                if (i + 2 >= value.length()
                        || !isHexDigit(value.charAt(i + 1))
                        || !isHexDigit(value.charAt(i + 2))) {
                    return false;
                }
                i += 2;
            }
        }
        return true;
    }

    private static boolean isHexDigit(char ch) {
        return (ch >= '0' && ch <= '9')
                || (ch >= 'a' && ch <= 'f')
                || (ch >= 'A' && ch <= 'F');
    }
}
