package com.tamako.mizutama.tv.update;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class ApkVerifierTest {
    private static final String BASE = "https://updates.example.org/mizutama/tv/";
    private static final String OTHER_BASE = "https://other.example.org/mizutama/tv/";
    private static final String OTHER_PKG = "com.example.other";
    private static final byte[] CERT_A = new byte[]{0x30, 0x11, 0x22, 0x33, 0x44, 0x55};
    private static final byte[] CERT_B = new byte[]{0x30, 0x11, 0x22, 0x33, 0x44, 0x56};
    private static final byte[] CERT_SHORT = new byte[]{0x30, 0x11, 0x22};
    private static final String DUMMY_SHA =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static UpdateFeed makeFeed(int versionCode, String versionName, long size, String sha256)
            throws IOException {
        String json = "{\"schema\":1,\"packageName\":\"com.tamako.mizutama.tv\","
                + "\"versionCode\":" + versionCode
                + ",\"versionName\":\"" + versionName + "\""
                + ",\"minSdk\":31"
                + ",\"size\":" + size
                + ",\"sha256\":\"" + sha256 + "\"}\n";
        return UpdateFeed.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static ApkVerifier.ApkInfo installed(long versionCode, String updateBase, byte[][] signers) {
        return new ApkVerifier.ApkInfo(
                UpdateFeed.PACKAGE_NAME,
                versionCode,
                "1.1",
                31,
                35,
                false,
                false,
                false,
                updateBase,
                signers);
    }

    private static ApkVerifier.ApkInfo candidate(
            String pkg,
            long versionCode,
            String versionName,
            int minSdk,
            int targetSdk,
            boolean split,
            boolean debuggable,
            boolean testOnly,
            String updateBase,
            byte[][] signers) {
        return new ApkVerifier.ApkInfo(
                pkg, versionCode, versionName, minSdk, targetSdk, split, debuggable, testOnly, updateBase, signers);
    }

    private static ApkVerifier.ApkInfo validCandidate() {
        return candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static void assertMetadataFails(
            UpdateFeed feed,
            ApkVerifier.ApkInfo current,
            ApkVerifier.ApkInfo next,
            String expectedBase,
            int deviceSdk) {
        try {
            ApkVerifier.verifyMetadata(feed, current, next, expectedBase, deviceSdk);
            fail("Expected IOException for invalid APK metadata");
        } catch (IOException expected) {
            String message = expected.getMessage();
            if (message != null) {
                assertFalse(message.contains(BASE));
                assertFalse(message.contains(OTHER_BASE));
                assertFalse(message.contains(DUMMY_SHA));
                assertFalse(message.contains(OTHER_PKG));
            }
        }
    }

    @Test
    public void verifyMetadataAcceptsValidUpgrade() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});
        ApkVerifier.verifyMetadata(feed, current, validCandidate(), BASE, 31);

        ApkVerifier.ApkInfo higherTarget = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 36, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.verifyMetadata(feed, current, higherTarget, BASE, 35);
    }

    @Test
    public void verifyMetadataRejectsMissingArgumentsAndInvalidBase() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo next = validCandidate();

        assertMetadataFails(null, current, next, BASE, 31);
        assertMetadataFails(feed, null, next, BASE, 31);
        assertMetadataFails(feed, current, null, BASE, 31);
        assertMetadataFails(feed, current, next, null, 31);
        assertMetadataFails(feed, current, next, "http://updates.example.org/mizutama/tv/", 31);
        assertMetadataFails(feed, current, next, "https://127.0.0.1/mizutama/tv/", 31);
        assertMetadataFails(feed, current, next, BASE + "?a=1", 31);
    }

    @Test
    public void verifyMetadataRejectsOtherPackage() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo wrongInstalledPkg = new ApkVerifier.ApkInfo(
                OTHER_PKG, 2L, "1.1", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo wrongCandidatePkg = candidate(
                OTHER_PKG, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo nullCandidatePkg = candidate(
                null, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});

        assertMetadataFails(feed, wrongInstalledPkg, validCandidate(), BASE, 31);
        assertMetadataFails(feed, current, wrongCandidatePkg, BASE, 31);
        assertMetadataFails(feed, current, nullCandidatePkg, BASE, 31);
    }

    @Test
    public void verifyMetadataRejectsVersionAndSdkViolations() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});

        assertMetadataFails(feed, installed(0L, BASE, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(-1L, BASE, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(3L, BASE, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(4L, BASE, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, current, validCandidate(), BASE, 30);

        ApkVerifier.ApkInfo wrongVersionCode = candidate(
                UpdateFeed.PACKAGE_NAME, 4L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo versionCodeMajor = candidate(
                UpdateFeed.PACKAGE_NAME, (1L << 32) | 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo wrongVersionName = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.3", 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo nullVersionName = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, null, 31, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo lowMinSdk = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 30, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo highMinSdk = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 32, 35, false, false, false, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo lowTargetSdk = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 34, false, false, false, BASE, new byte[][]{CERT_A});

        assertMetadataFails(feed, current, wrongVersionCode, BASE, 31);
        assertMetadataFails(feed, current, versionCodeMajor, BASE, 31);
        assertMetadataFails(feed, current, wrongVersionName, BASE, 31);
        assertMetadataFails(feed, current, nullVersionName, BASE, 31);
        assertMetadataFails(feed, current, lowMinSdk, BASE, 31);
        assertMetadataFails(feed, current, highMinSdk, BASE, 31);
        assertMetadataFails(feed, current, lowTargetSdk, BASE, 31);
    }

    @Test
    public void verifyMetadataRejectsSplitDebugTestOnlyAndUpdateBaseMismatch() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});

        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, true, false, false, BASE, new byte[][]{CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, true, false, BASE, new byte[][]{CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, true, BASE, new byte[][]{CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, OTHER_BASE, new byte[][]{CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, null, new byte[][]{CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, installed(2L, OTHER_BASE, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(2L, null, new byte[][]{CERT_A}), validCandidate(), BASE, 31);
    }

    @Test
    public void verifyMetadataRejectsSignerMismatchMissingAndMultipleSigners() throws Exception {
        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});

        // Different certificate content or length
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_B}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_SHORT}),
                BASE, 31);

        // Additional signer on candidate or installed (even if CERT_A is duplicated or present)
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A, CERT_B}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{CERT_A, CERT_A}),
                BASE, 31);
        assertMetadataFails(feed, installed(2L, BASE, new byte[][]{CERT_A, CERT_B}), validCandidate(), BASE, 31);

        // Missing, empty, or null signers
        assertMetadataFails(feed, installed(2L, BASE, null), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(2L, BASE, new byte[0][]), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(2L, BASE, new byte[][]{null}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, installed(2L, BASE, new byte[][]{new byte[0]}), validCandidate(), BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, null),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[0][]),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{null}),
                BASE, 31);
        assertMetadataFails(feed, current,
                candidate(UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{new byte[0]}),
                BASE, 31);
    }

    @Test
    public void apkInfoDefensivelyCopiesSignerBytes() throws Exception {
        byte[] mutable = CERT_A.clone();
        ApkVerifier.ApkInfo current = installed(2L, BASE, new byte[][]{CERT_A});
        ApkVerifier.ApkInfo next = candidate(
                UpdateFeed.PACKAGE_NAME, 3L, "1.2", 31, 35, false, false, false, BASE, new byte[][]{mutable});
        mutable[0] ^= 0xFF;

        UpdateFeed feed = makeFeed(3, "1.2", 128L, DUMMY_SHA);
        ApkVerifier.verifyMetadata(feed, current, next, BASE, 31);
    }

    @Test
    public void copyAndVerifyAcceptsMatchingStream() throws Exception {
        byte[] payload = "mizutama-tv-apk-payload-0123456789".getBytes(StandardCharsets.UTF_8);
        UpdateFeed feed = makeFeed(3, "1.2", payload.length, sha256Hex(payload));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        long copied = ApkVerifier.copyAndVerify(
                new ByteArrayInputStream(payload), out, feed, new AtomicBoolean(false));
        assertEquals(payload.length, copied);
        assertArrayEquals(payload, out.toByteArray());
    }

    @Test
    public void copyAndVerifyRejectsTamperedTruncatedOversizedAndNull() throws Exception {
        byte[] payload = "mizutama-tv-apk-payload-0123456789".getBytes(StandardCharsets.UTF_8);
        UpdateFeed feed = makeFeed(3, "1.2", payload.length, sha256Hex(payload));

        byte[] tampered = payload.clone();
        tampered[tampered.length - 1] ^= 0x01;
        try {
            ApkVerifier.copyAndVerify(
                    new ByteArrayInputStream(tampered), new ByteArrayOutputStream(), feed, new AtomicBoolean(false));
            fail("Expected IOException for tampered payload");
        } catch (IOException expected) {
            assertFalse(expected.getMessage().contains(feed.sha256));
        }

        byte[] truncated = new byte[payload.length - 1];
        System.arraycopy(payload, 0, truncated, 0, truncated.length);
        try {
            ApkVerifier.copyAndVerify(
                    new ByteArrayInputStream(truncated), new ByteArrayOutputStream(), feed, new AtomicBoolean(false));
            fail("Expected IOException for truncated payload");
        } catch (IOException expected) {
            // expected
        }

        byte[] oversized = new byte[payload.length + 1];
        System.arraycopy(payload, 0, oversized, 0, payload.length);
        oversized[payload.length] = 0x01;
        ByteArrayOutputStream oversizedOut = new ByteArrayOutputStream();
        try {
            ApkVerifier.copyAndVerify(
                    new ByteArrayInputStream(oversized), oversizedOut, feed, new AtomicBoolean(false));
            fail("Expected IOException for oversized payload");
        } catch (IOException expected) {
            assertEquals(0, oversizedOut.size());
        }

        ByteArrayOutputStream trailingByteOut = new ByteArrayOutputStream();
        InputStream exactThenExtra = new InputStream() {
            private int index;

            @Override
            public int read() {
                return index < oversized.length ? oversized[index++] & 0xFF : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (len == 0) {
                    return 0;
                }
                if (index >= oversized.length) {
                    return -1;
                }
                int remainingInExpected = payload.length - index;
                int chunkLimit = remainingInExpected > 0 ? remainingInExpected : 1;
                int count = Math.min(len, Math.min(chunkLimit, oversized.length - index));
                System.arraycopy(oversized, index, b, off, count);
                index += count;
                return count;
            }
        };
        try {
            ApkVerifier.copyAndVerify(exactThenExtra, trailingByteOut, feed, new AtomicBoolean(false));
            fail("Expected IOException for oversized trailing byte");
        } catch (IOException expected) {
            assertEquals(payload.length, trailingByteOut.size());
            assertArrayEquals(payload, trailingByteOut.toByteArray());
        }

        try {
            ApkVerifier.copyAndVerify(null, new ByteArrayOutputStream(), feed, new AtomicBoolean(false));
            fail("Expected IOException for null input");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.copyAndVerify(new ByteArrayInputStream(payload), null, feed, new AtomicBoolean(false));
            fail("Expected IOException for null output");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.copyAndVerify(
                    new ByteArrayInputStream(payload), new ByteArrayOutputStream(), null, new AtomicBoolean(false));
            fail("Expected IOException for null feed");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void copyAndVerifyStopsWhenCancelled() throws Exception {
        byte[] payload = "mizutama-tv-apk-payload-0123456789".getBytes(StandardCharsets.UTF_8);
        UpdateFeed feed = makeFeed(3, "1.2", payload.length, sha256Hex(payload));

        ByteArrayOutputStream preOut = new ByteArrayOutputStream();
        try {
            ApkVerifier.copyAndVerify(
                    new ByteArrayInputStream(payload), preOut, feed, new AtomicBoolean(true));
            fail("Expected IOException when pre-cancelled");
        } catch (IOException expected) {
            assertEquals(0, preOut.size());
        }

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        InputStream cancellingStream = new InputStream() {
            private int index;

            @Override
            public int read() {
                if (index == 4) {
                    cancelled.set(true);
                }
                return index < payload.length ? payload[index++] & 0xFF : -1;
            }
        };
        try {
            ApkVerifier.copyAndVerify(cancellingStream, new ByteArrayOutputStream(), feed, cancelled);
            fail("Expected IOException when cancelled mid-stream");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void verifyDigestRejectsInvalidSizeAndDigest() throws Exception {
        byte[] payload = "verify-digest".getBytes(StandardCharsets.UTF_8);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload);
        UpdateFeed feed = makeFeed(3, "1.2", payload.length, sha256Hex(payload));

        ApkVerifier.verifyDigest(payload.length, digest, feed);

        byte[] badDigest = digest.clone();
        badDigest[0] ^= 0x01;
        try {
            ApkVerifier.verifyDigest(payload.length, badDigest, feed);
            fail("Expected IOException for mismatched digest");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.verifyDigest(payload.length + 1, digest, feed);
            fail("Expected IOException for mismatched size");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.verifyDigest(payload.length, new byte[16], feed);
            fail("Expected IOException for short digest");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.verifyDigest(payload.length, null, feed);
            fail("Expected IOException for null digest");
        } catch (IOException expected) {
            // expected
        }
        try {
            ApkVerifier.verifyDigest(payload.length, digest, null);
            fail("Expected IOException for null feed");
        } catch (IOException expected) {
            // expected
        }
    }
}
