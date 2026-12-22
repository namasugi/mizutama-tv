package com.tamako.mizutama.tv.update;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicBoolean;

final class ApkVerifier {
    static final int MIN_TARGET_SDK = 35;

    private static final int SHA256_BYTES = 32;
    private static final int SHA256_HEX_LENGTH = 64;
    private static final int COPY_BUFFER_BYTES = 16 * 1024;

    private ApkVerifier() {
    }

    static final class ApkInfo {
        final String packageName;
        final long versionCode;
        final String versionName;
        final int minSdkVersion;
        final int targetSdkVersion;
        final boolean split;
        final boolean debuggable;
        final boolean testOnly;
        final String updateBase;
        final byte[][] signers;

        ApkInfo(
                String packageName,
                long versionCode,
                String versionName,
                int minSdkVersion,
                int targetSdkVersion,
                boolean split,
                boolean debuggable,
                boolean testOnly,
                String updateBase,
                byte[][] signers) {
            this.packageName = packageName;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.minSdkVersion = minSdkVersion;
            this.targetSdkVersion = targetSdkVersion;
            this.split = split;
            this.debuggable = debuggable;
            this.testOnly = testOnly;
            this.updateBase = updateBase;
            this.signers = copySigners(signers);
        }
    }

    static void verifyMetadata(
            UpdateFeed feed,
            ApkInfo installed,
            ApkInfo candidate,
            String expectedBase,
            int deviceSdk) throws IOException {
        if (feed == null || installed == null || candidate == null) {
            throw new IOException("Missing APK verification metadata");
        }
        String validatedBase = UpdateFeed.requireBase(expectedBase);

        if (!UpdateFeed.PACKAGE_NAME.equals(installed.packageName)
                || !UpdateFeed.PACKAGE_NAME.equals(candidate.packageName)) {
            throw new IOException("Unexpected package name");
        }
        if (feed.minSdk != UpdateFeed.REQUIRED_MIN_SDK) {
            throw new IOException("Unexpected feed minSdk");
        }
        if (installed.versionCode < 1L) {
            throw new IOException("Invalid installed versionCode");
        }
        if (candidate.versionCode != (long) feed.versionCode) {
            throw new IOException("Candidate versionCode mismatch");
        }
        if (!feed.isNewerThan(installed.versionCode, deviceSdk)) {
            throw new IOException("Candidate APK is not a valid upgrade");
        }
        if (candidate.versionName == null || !candidate.versionName.equals(feed.versionName)) {
            throw new IOException("Candidate versionName mismatch");
        }
        if (candidate.minSdkVersion != UpdateFeed.REQUIRED_MIN_SDK) {
            throw new IOException("Candidate minSdkVersion mismatch");
        }
        if (candidate.targetSdkVersion < MIN_TARGET_SDK) {
            throw new IOException("Candidate targetSdkVersion too low");
        }
        if (candidate.split) {
            throw new IOException("Split APK candidate is not allowed");
        }
        if (candidate.debuggable) {
            throw new IOException("Debuggable APK candidate is not allowed");
        }
        if (candidate.testOnly) {
            throw new IOException("testOnly APK candidate is not allowed");
        }
        if (!validatedBase.equals(installed.updateBase)
                || !validatedBase.equals(candidate.updateBase)) {
            throw new IOException("Update base metadata mismatch");
        }

        byte[] installedCert = requireSingleSigner(installed.signers, "installed");
        byte[] candidateCert = requireSingleSigner(candidate.signers, "candidate");
        if (!MessageDigest.isEqual(installedCert, candidateCert)) {
            throw new IOException("Signing certificate mismatch");
        }
    }

    static long copyAndVerify(
            InputStream in,
            OutputStream out,
            UpdateFeed feed,
            AtomicBoolean cancelled) throws IOException {
        if (in == null || out == null || feed == null) {
            throw new IOException("Invalid APK verification stream");
        }
        checkNotCancelled(cancelled);

        MessageDigest digest = newSha256();
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            checkNotCancelled(cancelled);
            if (read == 0) {
                continue;
            }
            if (read > feed.size - total) {
                throw new IOException("APK size exceeds expected length");
            }
            digest.update(buffer, 0, read);
            out.write(buffer, 0, read);
            total += read;
        }
        out.flush();
        checkNotCancelled(cancelled);
        verifyDigest(total, digest.digest(), feed);
        return total;
    }

    static void verifyDigest(long actualSize, byte[] actualSha256, UpdateFeed feed) throws IOException {
        if (feed == null) {
            throw new IOException("Missing update feed");
        }
        if (actualSize != feed.size) {
            throw new IOException("APK size mismatch");
        }
        if (actualSha256 == null || actualSha256.length != SHA256_BYTES) {
            throw new IOException("Invalid APK digest");
        }
        byte[] expected = hexToBytes(feed.sha256);
        if (!MessageDigest.isEqual(actualSha256, expected)) {
            throw new IOException("APK digest mismatch");
        }
    }

    static void checkNotCancelled(AtomicBoolean cancelled) throws IOException {
        if ((cancelled != null && cancelled.get()) || Thread.currentThread().isInterrupted()) {
            throw new IOException("Update cancelled");
        }
    }

    private static byte[] requireSingleSigner(byte[][] signers, String role) throws IOException {
        if (signers == null || signers.length != 1) {
            throw new IOException("Expected exactly one " + role + " signer");
        }
        byte[] cert = signers[0];
        if (cert == null || cert.length == 0) {
            throw new IOException("Missing " + role + " signer certificate");
        }
        return cert;
    }

    private static byte[][] copySigners(byte[][] source) {
        if (source == null) {
            return null;
        }
        byte[][] copy = new byte[source.length][];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i] == null ? null : source[i].clone();
        }
        return copy;
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable");
        }
    }

    private static byte[] hexToBytes(String hex) throws IOException {
        if (hex == null || hex.length() != SHA256_HEX_LENGTH) {
            throw new IOException("Invalid expected digest");
        }
        byte[] out = new byte[SHA256_BYTES];
        for (int i = 0; i < SHA256_BYTES; i++) {
            int hi = lowerHexNibble(hex.charAt(i * 2));
            int lo = lowerHexNibble(hex.charAt(i * 2 + 1));
            if (hi < 0 || lo < 0) {
                throw new IOException("Invalid expected digest");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int lowerHexNibble(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        if (ch >= 'a' && ch <= 'f') {
            return 10 + (ch - 'a');
        }
        return -1;
    }
}
