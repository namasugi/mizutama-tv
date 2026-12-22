package com.tamako.mizutama.tv.update;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

final class UpdateInstaller {
    static final String ACTION_STATUS = "com.tamako.mizutama.tv.update.ACTION_INSTALL_STATUS";

    private static final String STATUS_RECEIVER_CLASS =
            "com.tamako.mizutama.tv.update.UpdateStatusReceiver";
    private static final String EXTRA_NONCE = "com.tamako.mizutama.tv.update.EXTRA_INSTALL_NONCE";
    private static final String UPDATE_BASE_META_NAME = "com.tamako.mizutama.tv.UPDATE_BASE";
    private static final String SPLIT_META_NAME = "com.android.vending.splits";
    private static final String SPLIT_REQUIRED_META_NAME = "com.android.vending.splits.required";
    private static final String SESSION_ENTRY_NAME = "base.apk";
    private static final String DATA_SCHEME = "mizutama-update";
    private static final String DATA_AUTHORITY = "install";
    private static final int PACKAGE_INFO_FLAGS =
            PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_META_DATA;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "\\A[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\z");

    private final Context appContext;
    private final PackageManager pm;
    private final PackageInstaller installer;

    UpdateInstaller(Context ctx) {
        if (ctx == null) {
            throw new IllegalArgumentException("Context is required");
        }
        Context application = ctx.getApplicationContext();
        this.appContext = application != null ? application : ctx;
        this.pm = this.appContext.getPackageManager();
        this.installer = this.pm.getPackageInstaller();
    }

    boolean canRequest() {
        try {
            return pm.canRequestPackageInstalls();
        } catch (RuntimeException e) {
            return false;
        }
    }

    int prepare(
            UpdateFeed feed,
            File file,
            String expectedBase,
            boolean unattended,
            AtomicBoolean cancelled) throws IOException {
        if (feed == null || file == null) {
            throw new IOException("Invalid update candidate");
        }
        String base = UpdateFeed.requireBase(expectedBase);
        ApkVerifier.checkNotCancelled(cancelled);

        Path apkPath = validateCacheFile(file, feed.size);
        ApkVerifier.ApkInfo installedInfo = readInstalledInfo();
        ApkVerifier.ApkInfo candidateInfo = readArchiveInfo(apkPath);
        ApkVerifier.verifyMetadata(feed, installedInfo, candidateInfo, base, Build.VERSION.SDK_INT);
        ApkVerifier.checkNotCancelled(cancelled);

        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(UpdateFeed.PACKAGE_NAME);
        params.setSize(feed.size);
        params.setRequireUserAction(unattended
                ? PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                : PackageInstaller.SessionParams.USER_ACTION_REQUIRED);

        int sessionId;
        try {
            sessionId = installer.createSession(params);
        } catch (IOException | RuntimeException e) {
            throw new IOException("Failed to create install session");
        }
        if (sessionId <= 0) {
            throw new IOException("Invalid install session");
        }

        boolean ok = false;
        try {
            ApkVerifier.checkNotCancelled(cancelled);
            try (PackageInstaller.Session session = installer.openSession(sessionId);
                 InputStream in = Files.newInputStream(apkPath, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = session.openWrite(SESSION_ENTRY_NAME, 0L, feed.size)) {
                ApkVerifier.copyAndVerify(in, out, feed, cancelled);
                ApkVerifier.checkNotCancelled(cancelled);
                session.fsync(out);
                ApkVerifier.checkNotCancelled(cancelled);
            }
            ok = true;
            return sessionId;
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("Failed to stage install session");
        } finally {
            if (!ok) {
                abandon(sessionId);
            }
        }
    }

    void commit(int sessionId, String nonce) throws IOException {
        if (sessionId <= 0 || !isValidNonce(nonce)) {
            throw new IOException("Invalid install commit parameters");
        }
        PackageInstaller.SessionInfo info;
        try {
            info = installer.getSessionInfo(sessionId);
        } catch (RuntimeException e) {
            throw new IOException("Failed to inspect install session");
        }
        if (!isOwnedSelfSession(info)) {
            throw new IOException("Install session is not valid for this app");
        }

        Intent intent = new Intent(ACTION_STATUS);
        intent.setClassName(UpdateFeed.PACKAGE_NAME, STATUS_RECEIVER_CLASS);
        intent.setData(sessionUri(sessionId));
        intent.putExtra(EXTRA_NONCE, nonce);

        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                appContext,
                sessionId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);

        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            session.commit(pendingIntent.getIntentSender());
            committed = true;
        } catch (IOException | RuntimeException e) {
            throw new IOException("Failed to commit install session");
        } finally {
            if (!committed) {
                abandon(sessionId);
            }
        }
    }

    void abandon(int sessionId) {
        if (sessionId <= 0) {
            return;
        }
        try {
            PackageInstaller.SessionInfo info = installer.getSessionInfo(sessionId);
            if (!isOwnedSelfSession(info)) {
                return;
            }
            installer.abandonSession(sessionId);
        } catch (RuntimeException ignored) {
            // Session may already be finalized or gone.
        }
    }

    void abandonOrphans(int keepSessionId) {
        List<PackageInstaller.SessionInfo> sessions;
        try {
            sessions = installer.getMySessions();
        } catch (RuntimeException ignored) {
            return;
        }
        if (sessions == null) {
            return;
        }
        for (PackageInstaller.SessionInfo info : sessions) {
            if (!isOwnedSelfSession(info)) {
                continue;
            }
            int id = info.getSessionId();
            if (id > 0 && id != keepSessionId) {
                try {
                    installer.abandonSession(id);
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup of stale self-update sessions.
                }
            }
        }
    }

    static String readNonce(Intent callback) {
        if (callback == null || !ACTION_STATUS.equals(callback.getAction())) {
            return null;
        }
        ComponentName component = callback.getComponent();
        if (component == null
                || !UpdateFeed.PACKAGE_NAME.equals(component.getPackageName())
                || !STATUS_RECEIVER_CLASS.equals(component.getClassName())) {
            return null;
        }
        int uriSessionId = parseSessionUri(callback.getData());
        if (uriSessionId <= 0) {
            return null;
        }
        try {
            if (!callback.hasExtra(PackageInstaller.EXTRA_SESSION_ID)) {
                return null;
            }
            int extraSessionId = callback.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            if (extraSessionId != uriSessionId) {
                return null;
            }
            String nonce = callback.getStringExtra(EXTRA_NONCE);
            return isValidNonce(nonce) ? nonce : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Path validateCacheFile(File file, long expectedSize) throws IOException {
        File cacheDir = appContext.getCacheDir();
        if (cacheDir == null) {
            throw new IOException("App cache directory unavailable");
        }
        Path rawPath;
        try {
            rawPath = file.toPath();
        } catch (InvalidPathException e) {
            throw new IOException("Update APK path is invalid");
        }
        BasicFileAttributes rawAttrs;
        try {
            rawAttrs = Files.readAttributes(
                    rawPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new IOException("Update APK must be a regular file");
        }
        if (rawAttrs.isSymbolicLink() || !rawAttrs.isRegularFile()) {
            throw new IOException("Update APK must be a regular file");
        }
        Path parent = rawPath.getParent();
        Path fileName = rawPath.getFileName();
        if (parent == null || fileName == null) {
            throw new IOException("Update APK must reside in app cache");
        }
        String name = fileName.toString();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new IOException("Update APK path is invalid");
        }
        Path realCache;
        Path realParent;
        try {
            realCache = cacheDir.toPath().toRealPath();
            realParent = parent.toRealPath();
        } catch (IOException e) {
            throw new IOException("Update APK must reside in app cache");
        }
        Path resolved = realParent.resolve(fileName);
        if (!realParent.startsWith(realCache)
                || !resolved.startsWith(realCache)
                || resolved.equals(realCache)) {
            throw new IOException("Update APK must reside in app cache");
        }
        BasicFileAttributes resolvedAttrs;
        try {
            resolvedAttrs = Files.readAttributes(
                    resolved, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new IOException("Update APK must be a regular file");
        }
        if (resolvedAttrs.isSymbolicLink() || !resolvedAttrs.isRegularFile()) {
            throw new IOException("Update APK must be a regular file");
        }
        long size = resolvedAttrs.size();
        if (size != expectedSize || size < 1L || size > UpdateFeed.MAX_APK_BYTES) {
            throw new IOException("Update APK size mismatch");
        }
        return resolved;
    }

    private ApkVerifier.ApkInfo readInstalledInfo() throws IOException {
        PackageInfo info;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                info = pm.getPackageInfo(
                        UpdateFeed.PACKAGE_NAME,
                        PackageManager.PackageInfoFlags.of(PACKAGE_INFO_FLAGS));
            } else {
                info = getPackageInfoLegacy(pm, UpdateFeed.PACKAGE_NAME);
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            throw new IOException("Unable to inspect installed package");
        }
        return toApkInfo(info);
    }

    private ApkVerifier.ApkInfo readArchiveInfo(Path apkPath) throws IOException {
        PackageInfo info;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                info = pm.getPackageArchiveInfo(
                        apkPath.toString(),
                        PackageManager.PackageInfoFlags.of(PACKAGE_INFO_FLAGS));
            } else {
                info = getPackageArchiveInfoLegacy(pm, apkPath.toString());
            }
        } catch (RuntimeException e) {
            throw new IOException("Unable to inspect update APK");
        }
        return toApkInfo(info);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoLegacy(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(packageName, PACKAGE_INFO_FLAGS);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageArchiveInfoLegacy(PackageManager pm, String archivePath) {
        return pm.getPackageArchiveInfo(archivePath, PACKAGE_INFO_FLAGS);
    }

    private static ApkVerifier.ApkInfo toApkInfo(PackageInfo info) throws IOException {
        if (info == null || info.applicationInfo == null) {
            throw new IOException("Missing package info");
        }
        ApplicationInfo app = info.applicationInfo;
        Bundle meta = app.metaData;
        return new ApkVerifier.ApkInfo(
                info.packageName,
                info.getLongVersionCode(),
                info.versionName,
                app.minSdkVersion,
                app.targetSdkVersion,
                hasSplitMarkers(info, app, meta),
                (app.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                (app.flags & ApplicationInfo.FLAG_TEST_ONLY) != 0,
                readUpdateBase(meta),
                extractCurrentSigners(info));
    }

    private static boolean hasSplitMarkers(PackageInfo info, ApplicationInfo app, Bundle meta) {
        if (info.splitNames != null && info.splitNames.length > 0) {
            return true;
        }
        if (app.splitNames != null && app.splitNames.length > 0) {
            return true;
        }
        if (app.splitSourceDirs != null && app.splitSourceDirs.length > 0) {
            return true;
        }
        if (app.splitPublicSourceDirs != null && app.splitPublicSourceDirs.length > 0) {
            return true;
        }
        if (meta == null) {
            return false;
        }
        if (meta.containsKey(SPLIT_META_NAME)) {
            return true;
        }
        if (meta.containsKey(SPLIT_REQUIRED_META_NAME)) {
            return !Boolean.FALSE.equals(getMetaValue(meta, SPLIT_REQUIRED_META_NAME));
        }
        return false;
    }

    private static String readUpdateBase(Bundle meta) {
        if (meta == null || !meta.containsKey(UPDATE_BASE_META_NAME)) {
            return null;
        }
        Object value = getMetaValue(meta, UPDATE_BASE_META_NAME);
        return value instanceof String ? (String) value : null;
    }

    @SuppressWarnings("deprecation")
    private static Object getMetaValue(Bundle meta, String key) {
        return meta.get(key);
    }

    private static byte[][] extractCurrentSigners(PackageInfo info) {
        SigningInfo signingInfo = info.signingInfo;
        if (signingInfo == null || signingInfo.hasMultipleSigners()) {
            return null;
        }
        return toByteArrays(signingInfo.getApkContentsSigners());
    }

    private static byte[][] toByteArrays(Signature[] signatures) {
        if (signatures == null) {
            return null;
        }
        byte[][] out = new byte[signatures.length][];
        for (int i = 0; i < signatures.length; i++) {
            out[i] = signatures[i] == null ? null : signatures[i].toByteArray();
        }
        return out;
    }

    private static boolean isOwnedSelfSession(PackageInstaller.SessionInfo info) {
        return info != null
                && UpdateFeed.PACKAGE_NAME.equals(info.getAppPackageName())
                && UpdateFeed.PACKAGE_NAME.equals(info.getInstallerPackageName());
    }

    private static boolean isValidNonce(String nonce) {
        return nonce != null && UUID_PATTERN.matcher(nonce).matches();
    }

    private static Uri sessionUri(int sessionId) {
        return new Uri.Builder()
                .scheme(DATA_SCHEME)
                .authority(DATA_AUTHORITY)
                .appendPath(Integer.toString(sessionId))
                .build();
    }

    private static int parseSessionUri(Uri data) {
        if (data == null
                || !DATA_SCHEME.equals(data.getScheme())
                || !DATA_AUTHORITY.equals(data.getAuthority())
                || data.getUserInfo() != null
                || data.getPort() != -1
                || data.getQuery() != null
                || data.getFragment() != null) {
            return -1;
        }
        String path = data.getPath();
        if (path == null || path.length() < 2 || path.charAt(0) != '/') {
            return -1;
        }
        String digits = path.substring(1);
        if (digits.length() > 10 || digits.charAt(0) == '0') {
            return -1;
        }
        for (int i = 0; i < digits.length(); i++) {
            char ch = digits.charAt(i);
            if (ch < '0' || ch > '9') {
                return -1;
            }
        }
        try {
            long parsed = Long.parseLong(digits);
            return parsed >= 1L && parsed <= Integer.MAX_VALUE ? (int) parsed : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
