package com.tamako.mizutama.tv.update;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class GitHubReleaseUrlsTest {
    private static final String REPO = "Owner-1/Mizutama_TV.App";
    private static final String BASE = "https://github.com/" + REPO + "/releases/";
    private static final String CDN_URL =
            "https://release-assets.githubusercontent.com/github-production-release-asset/123456/abcd-1234-ef56"
                    + "?sp=r&sv=2024-01-01&sig=SECRET%2BTOKEN%3D";
    private static final String OBJECTS_CDN_URL =
            "https://objects.githubusercontent.com/github-production-release-asset/999/12345_abc"
                    + "?X-Amz-Signature=deadbeef";

    private static void assertRepoBaseFails(String base) {
        try {
            GitHubReleaseUrls.requireRepoFromBase(base);
            fail("Expected IOException for invalid GitHub base");
        } catch (IOException expected) {
            if (base != null && base.length() > 8) {
                assertFalse(expected.getMessage().contains(base));
            }
        }
    }

    private static void assertRedirectFails(
            GitHubReleaseUrls.HopState state, String repo, String location) {
        try {
            GitHubReleaseUrls.resolveRedirect(state, repo, location);
            fail("Expected IOException for rejected redirect");
        } catch (IOException expected) {
            assertFalse(expected.getMessage().contains("SECRET"));
            assertFalse(expected.getMessage().contains("sig="));
            assertFalse(expected.getMessage().contains("deadbeef"));
            if (location != null && location.length() > 8) {
                assertFalse(expected.getMessage().contains(location));
            }
        }
    }

    @Test
    public void validatesOwnerRepoAndPreservesCase() throws Exception {
        assertEquals(REPO, GitHubReleaseUrls.requireRepoFromBase(BASE));
        assertEquals(BASE + "latest/download/latest.json", GitHubReleaseUrls.latestFeedUrl(BASE));
        assertEquals(BASE + "download/v2/MizutamaTV.apk", GitHubReleaseUrls.apkUrl(BASE, 2));

        // Boundary lengths: owner 1 and 39, repo 1 and 100
        String owner39 = "A" + repeat('b', 37) + "9";
        String repo100 = "r" + repeat('x', 98) + "0";
        assertEquals("a/b", GitHubReleaseUrls.requireValidRepoSlug("a/b"));
        assertEquals(owner39 + "/" + repo100, GitHubReleaseUrls.requireValidRepoSlug(owner39 + "/" + repo100));
        assertEquals("o/r.git2", GitHubReleaseUrls.requireValidRepoSlug("o/r.git2"));
        assertEquals("o/a--b", GitHubReleaseUrls.requireValidRepoSlug("o/a--b"));

        // Invalid bases and slugs
        assertRepoBaseFails(null);
        assertRepoBaseFails("");
        assertRepoBaseFails("http://github.com/owner/repo/releases/");
        assertRepoBaseFails("https://GITHUB.COM/owner/repo/releases/");
        assertRepoBaseFails("https://github.com:443/owner/repo/releases/");
        assertRepoBaseFails("https://user@github.com/owner/repo/releases/");
        assertRepoBaseFails("https://github.com/owner/repo/releases");
        assertRepoBaseFails("https://github.com/owner/repo/releases/latest/");
        assertRepoBaseFails("https://github.com/owner/repo/mizutama/tv/");
        assertRepoBaseFails("https://github.com/mizutama/tv/");
        assertRepoBaseFails("https://github.com//owner/repo/releases/");
        assertRepoBaseFails("https://github.com/owner//repo/releases/");
        assertRepoBaseFails("https://github.com/owner/repo/extra/releases/");
        assertRepoBaseFails("https://github.com/owner/./releases/");
        assertRepoBaseFails("https://github.com/owner/../releases/");
        assertRepoBaseFails("https://github.com/owner/repo.git/releases/");
        assertRepoBaseFails("https://github.com/owner/repo.GIT/releases/");
        assertRepoBaseFails("https://github.com/-owner/repo/releases/");
        assertRepoBaseFails("https://github.com/owner-/repo/releases/");
        assertRepoBaseFails("https://github.com/own_er/repo/releases/");
        assertRepoBaseFails("https://github.com/own.er/repo/releases/");
        assertRepoBaseFails("https://github.com/" + owner39 + "z/repo/releases/");
        assertRepoBaseFails("https://github.com/owner/" + repo100 + "z/releases/");
        assertRepoBaseFails("https://github.com/owner/repo/releases/?x=1");
        assertRepoBaseFails("https://github.com/owner/repo/releases/#frag");
        assertRepoBaseFails("https://github.com/owner/repo/releases/\\");
        assertRepoBaseFails("https://github.com/owner/repo/releases/\n");
        assertRepoBaseFails("https://github.com/owner/re po/releases/");
    }

    @Test
    public void allowsOnlyStrictRedirectTransitions() throws Exception {
        String absTag = "https://github.com/" + REPO + "/releases/download/v12/latest.json";
        GitHubReleaseUrls.RedirectTarget toTag = GitHubReleaseUrls.resolveRedirect(
                GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, absTag);
        assertEquals(absTag, toTag.url);
        assertEquals(GitHubReleaseUrls.HopState.GITHUB_TAGGED_FEED, toTag.nextState);
        assertEquals(Integer.valueOf(12), toTag.observedTagVersionCode);

        String relTag = "/" + REPO + "/releases/download/v2100000000/latest.json";
        GitHubReleaseUrls.RedirectTarget toRelTag = GitHubReleaseUrls.resolveRedirect(
                GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, relTag);
        assertEquals("https://github.com" + relTag, toRelTag.url);
        assertEquals(GitHubReleaseUrls.HopState.GITHUB_TAGGED_FEED, toRelTag.nextState);
        assertEquals(Integer.valueOf(2_100_000_000), toRelTag.observedTagVersionCode);

        GitHubReleaseUrls.RedirectTarget latestToCdn = GitHubReleaseUrls.resolveRedirect(
                GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, CDN_URL);
        assertEquals(CDN_URL, latestToCdn.url);
        assertEquals(GitHubReleaseUrls.HopState.CDN, latestToCdn.nextState);
        assertNull(latestToCdn.observedTagVersionCode);

        GitHubReleaseUrls.RedirectTarget tagToCdn = GitHubReleaseUrls.resolveRedirect(
                GitHubReleaseUrls.HopState.GITHUB_TAGGED_FEED, REPO, OBJECTS_CDN_URL);
        assertEquals(OBJECTS_CDN_URL, tagToCdn.url);
        assertEquals(GitHubReleaseUrls.HopState.CDN, tagToCdn.nextState);
        assertNull(tagToCdn.observedTagVersionCode);

        GitHubReleaseUrls.RedirectTarget apkToCdn = GitHubReleaseUrls.resolveRedirect(
                GitHubReleaseUrls.HopState.GITHUB_APK, REPO, CDN_URL);
        assertEquals(CDN_URL, apkToCdn.url);
        assertEquals(GitHubReleaseUrls.HopState.CDN, apkToCdn.nextState);
        assertNull(apkToCdn.observedTagVersionCode);

        // Redirect status allowlist
        assertTrue(GitHubReleaseUrls.isRedirectStatus(301));
        assertTrue(GitHubReleaseUrls.isRedirectStatus(302));
        assertTrue(GitHubReleaseUrls.isRedirectStatus(303));
        assertTrue(GitHubReleaseUrls.isRedirectStatus(307));
        assertTrue(GitHubReleaseUrls.isRedirectStatus(308));
        assertFalse(GitHubReleaseUrls.isRedirectStatus(300));
        assertFalse(GitHubReleaseUrls.isRedirectStatus(304));
        assertFalse(GitHubReleaseUrls.isRedirectStatus(200));
    }

    @Test
    public void rejectsUnsafeRedirectTargetsAndStates() {
        String validTag = "https://github.com/" + REPO + "/releases/download/v2/latest.json";

        // Disallowed source states
        assertRedirectFails(GitHubReleaseUrls.HopState.CUSTOM, REPO, CDN_URL);
        assertRedirectFails(GitHubReleaseUrls.HopState.CDN, REPO, CDN_URL);
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_TAGGED_FEED, REPO, validTag);
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, validTag);
        assertRedirectFails(
                GitHubReleaseUrls.HopState.GITHUB_APK,
                REPO,
                "https://github.com/" + REPO + "/releases/download/v2/MizutamaTV.apk");

        // Null / empty / scheme / authority / syntax tricks
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, null);
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "http://github.com/" + REPO + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "HTTPS://github.com/" + REPO + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "//github.com/" + REPO + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com:443/" + REPO + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://user@github.com/" + REPO + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, validTag + "?q=1");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, validTag + "#frag");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, validTag + "\r\nX: 1");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, validTag + " ");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "/" + REPO + "/releases/download/v2/latest.json?q=1");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "/" + REPO + "/releases/../releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "/" + REPO + "/releases/download//v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "/" + REPO + "/releases/download/v2\\latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "/" + REPO + "/releases/download/v2/%6catest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "releases/download/v2/latest.json");

        // Wrong repo / case / tag / asset
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/Other/Repo/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO.toLowerCase() + "/releases/download/v2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO + "/releases/download/v0/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO + "/releases/download/v02/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO + "/releases/download/v1.2/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO + "/releases/download/v2100000001/latest.json");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://github.com/" + REPO + "/releases/download/v2/MizutamaTV.apk");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://api.github.com/repos/" + REPO + "/releases/latest");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_LATEST, REPO, "https://raw.githubusercontent.com/" + REPO + "/main/latest.json");

        // CDN validation
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "/github-production-release-asset/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "http://release-assets.githubusercontent.com/github-production-release-asset/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://evil.release-assets.githubusercontent.com/github-production-release-asset/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com:443/github-production-release-asset/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://user@release-assets.githubusercontent.com/github-production-release-asset/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/other/123/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/0/abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/..?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc/extra?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123//abc?sp=r");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc#frag");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?bad=%ZZ");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?bad=%2");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?bad=\\x");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?bad=\u3042");
        assertRedirectFails(GitHubReleaseUrls.HopState.GITHUB_APK, REPO, CDN_URL + repeat('a', 4096));
    }

    private static String repeat(char ch, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }
}
