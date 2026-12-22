package com.tamako.mizutama.tv.update;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class UpdateCoordinator {
    public enum Phase {
        OFF,
        IDLE,
        CHECKING,
        CURRENT,
        READY,
        DOWNLOADING,
        INSTALLING,
        NEED_PERMISSION,
        NEED_CONFIRMATION,
        ERROR
    }

    public static final class Snapshot {
        public final boolean enabled;
        public final Phase phase;
        public final String installedName;
        public final String availableName;
        final int availableVersionCode;

        Snapshot(boolean enabled, Phase phase, String installedName, String availableName) {
            this(enabled, phase, installedName, availableName, 0);
        }

        Snapshot(
                boolean enabled,
                Phase phase,
                String installedName,
                String availableName,
                int availableVersionCode) {
            this.enabled = enabled;
            this.phase = phase != null ? phase : Phase.OFF;
            this.installedName = installedName != null ? installedName : "";
            this.availableName = availableName != null ? availableName : "";
            this.availableVersionCode = availableVersionCode > 0 ? availableVersionCode : 0;
        }
    }

    public interface Listener {
        void onUpdateChanged(Snapshot snapshot);
        boolean onConfirmationRequired(Intent intent);
    }

    private static final String CACHE_DIR_NAME = "mizutama-update";
    private static final String TEMP_PREFIX = "apk-";
    private static final String TEMP_SUFFIX = ".tmp";
    private static final int GRANT_FLAGS_MASK =
            Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    private static volatile UpdateCoordinator instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final UpdateEngine engine;

    public static UpdateCoordinator get(Context context) {
        UpdateCoordinator existing = instance;
        if (existing != null) {
            return existing;
        }
        synchronized (UpdateCoordinator.class) {
            existing = instance;
            if (existing == null) {
                existing = new UpdateCoordinator(context.getApplicationContext());
                instance = existing;
            }
            return existing;
        }
    }

    private UpdateCoordinator(Context appContext) {
        this.appContext = appContext;
        final UpdateInstaller installer = new UpdateInstaller(appContext);
        final Executor worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "mizutama-update");
            thread.setDaemon(true);
            return thread;
        });

        this.engine = new UpdateEngine(
                readUpdateBaseMeta(appContext),
                new PrefsStore(appContext),
                new AndroidScheduler(appContext),
                base -> new ClientAdapter(new UpdateClient(base)),
                new InstallerAdapter(installer),
                () -> readInstalledInfo(appContext),
                new PrivateCache(appContext),
                worker,
                System::currentTimeMillis,
                () -> UUID.randomUUID().toString(),
                new UpdateEngine.ListenerPort() {
                    @Override
                    public void onChanged(Snapshot snapshot) {
                        dispatchChanged(snapshot);
                    }

                    @Override
                    public boolean onConfirm(Object sanitizedIntent) {
                        if (!(sanitizedIntent instanceof Intent)) {
                            return false;
                        }
                        return dispatchConfirmation((Intent) sanitizedIntent);
                    }
                });
    }

    public void reconcile() {
        engine.reconcile();
    }

    public Snapshot snapshot() {
        return engine.snapshot();
    }

    public void setEnabled(boolean enabled) {
        engine.setEnabled(enabled);
    }

    public void checkNow() {
        engine.checkNow();
    }

    public boolean continueUpdate(Snapshot expected) {
        return engine.continueUpdate(expected);
    }

    public boolean deferUpdate(Snapshot expected) {
        return engine.deferUpdate(expected);
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    boolean startJob(Object token, Runnable finisher) {
        return engine.startJob(token, finisher);
    }

    void stopJob(Object token) {
        engine.stopJob(token);
    }

    void onPackageReplaced() {
        engine.onPackageReplaced();
    }

    void onBootCompleted() {
        engine.onBootCompleted();
    }

    void onStatusBroadcast(Intent intent) {
        if (intent == null) {
            return;
        }
        final String action;
        final String nonce;
        final Integer sessionId;
        final Integer status;
        final Intent confirmIntent;
        try {
            action = intent.getAction();
            Bundle extras = intent.getExtras();
            if (extras == null) {
                return;
            }
            Object rawSession = extras.get(PackageInstaller.EXTRA_SESSION_ID);
            sessionId = (rawSession instanceof Integer) ? (Integer) rawSession : null;
            Object rawStatus = extras.get(PackageInstaller.EXTRA_STATUS);
            status = (rawStatus instanceof Integer) ? (Integer) rawStatus : null;
            nonce = UpdateInstaller.readNonce(intent);
            if (status != null && status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent rawConfirm = readExtraIntent(intent);
                confirmIntent = validateConfirmationIntent(appContext, rawConfirm);
            } else {
                confirmIntent = null;
            }
        } catch (RuntimeException ignored) {
            return;
        }
        boolean isMain = Looper.myLooper() == Looper.getMainLooper();
        engine.onStatusCallback(
                action,
                sessionId != null,
                sessionId != null ? sessionId : -1,
                nonce,
                status != null,
                status != null ? status : Integer.MIN_VALUE,
                confirmIntent,
                isMain);
    }

    private void dispatchChanged(Snapshot snapshot) {
        if (listeners.isEmpty()) {
            return;
        }
        Runnable notifyTask = () -> {
            for (Listener listener : listeners) {
                try {
                    listener.onUpdateChanged(snapshot);
                } catch (RuntimeException ignored) {
                    // Isolate listener failures.
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notifyTask.run();
        } else {
            mainHandler.post(notifyTask);
        }
    }

    private boolean dispatchConfirmation(Intent intent) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return false;
        }
        for (Listener listener : listeners) {
            try {
                if (listener.onConfirmationRequired(new Intent(intent))) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Try next listener or fall back to recoverable confirmation state.
            }
        }
        return false;
    }

    private static Intent readExtraIntent(Intent source) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return source.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        Parcelable parcelable = source.getParcelableExtra(Intent.EXTRA_INTENT);
        return (parcelable instanceof Intent) ? (Intent) parcelable : null;
    }

    static Intent validateConfirmationIntent(Context context, Intent rawIntent) {
        if (context == null || rawIntent == null) {
            return null;
        }
        if (rawIntent.getData() != null
                || rawIntent.getSelector() != null
                || rawIntent.getClipData() != null
                || (rawIntent.getFlags() & GRANT_FLAGS_MASK) != 0) {
            return null;
        }
        if (rawIntent.getAction() == null && rawIntent.getComponent() == null) {
            return null;
        }
        PackageManager pm = context.getPackageManager();
        if (pm == null) {
            return null;
        }
        ResolveInfo resolved;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            resolved = pm.resolveActivity(
                    rawIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY));
        } else {
            resolved = pm.resolveActivity(rawIntent, PackageManager.MATCH_SYSTEM_ONLY);
        }
        if (resolved == null
                || resolved.activityInfo == null
                || resolved.activityInfo.applicationInfo == null) {
            return null;
        }
        ActivityInfo ai = resolved.activityInfo;
        if (!ai.exported || ai.packageName == null || ai.name == null) {
            return null;
        }
        if ((ai.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
            return null;
        }
        if (UpdateFeed.PACKAGE_NAME.equals(ai.packageName)) {
            return null;
        }
        String declaredPackage = rawIntent.getPackage();
        if (declaredPackage != null && !ai.packageName.equals(declaredPackage)) {
            return null;
        }
        ComponentName declaredComponent = rawIntent.getComponent();
        if (declaredComponent != null
                && (!ai.packageName.equals(declaredComponent.getPackageName())
                        || !ai.name.equals(declaredComponent.getClassName()))) {
            return null;
        }
        Intent sanitized = new Intent(rawIntent);
        sanitized.setPackage(ai.packageName);
        sanitized.setComponent(new ComponentName(ai.packageName, ai.name));
        sanitized.setFlags(sanitized.getFlags() & ~GRANT_FLAGS_MASK);
        return sanitized;
    }

    private static String readUpdateBaseMeta(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo appInfo;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appInfo = pm.getApplicationInfo(
                        context.getPackageName(),
                        PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA));
            } else {
                appInfo = pm.getApplicationInfo(
                        context.getPackageName(), PackageManager.GET_META_DATA);
            }
            Bundle meta = appInfo != null ? appInfo.metaData : null;
            return meta != null ? meta.getString(UpdateEngine.UPDATE_BASE_META) : null;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return null;
        }
    }

    private static UpdateEngine.InstalledInfo readInstalledInfo(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                info = pm.getPackageInfo(
                        context.getPackageName(), PackageManager.PackageInfoFlags.of(0));
            } else {
                info = pm.getPackageInfo(context.getPackageName(), 0);
            }
            long code = info != null ? info.getLongVersionCode() : 0L;
            String name = info != null && info.versionName != null ? info.versionName : "";
            return new UpdateEngine.InstalledInfo(code, name, Build.VERSION.SDK_INT);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return new UpdateEngine.InstalledInfo(0L, "", Build.VERSION.SDK_INT);
        }
    }

    private static final class ClientAdapter implements UpdateEngine.ClientPort {
        private final UpdateClient delegate;

        ClientAdapter(UpdateClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public UpdateFeed check() throws IOException {
            return delegate.check();
        }

        @Override
        public void download(UpdateFeed feed, File target) throws IOException {
            delegate.download(feed, target);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    private static final class InstallerAdapter implements UpdateEngine.InstallerPort {
        private final UpdateInstaller delegate;

        InstallerAdapter(UpdateInstaller delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean canRequest() {
            return delegate.canRequest();
        }

        @Override
        public int prepare(
                UpdateFeed feed,
                File file,
                String expectedBase,
                boolean unattended,
                AtomicBoolean cancelled) throws IOException {
            return delegate.prepare(feed, file, expectedBase, unattended, cancelled);
        }

        @Override
        public void commit(int sessionId, String nonce) throws IOException {
            delegate.commit(sessionId, nonce);
        }

        @Override
        public void abandon(int sessionId) {
            delegate.abandon(sessionId);
        }

        @Override
        public void abandonOrphans(int keepSessionId) {
            delegate.abandonOrphans(keepSessionId);
        }

        @Override
        public String expectedStatusAction() {
            return UpdateInstaller.ACTION_STATUS;
        }
    }

    private static final class AndroidScheduler implements UpdateEngine.Scheduler {
        private final Context context;
        private final ComponentName serviceComponent;

        AndroidScheduler(Context context) {
            this.context = context;
            this.serviceComponent = new ComponentName(context, UpdateJobService.class);
        }

        @Override
        public boolean ensureScheduled() {
            try {
                JobScheduler scheduler = context.getSystemService(JobScheduler.class);
                if (scheduler == null) {
                    return false;
                }
                JobInfo existing = scheduler.getPendingJob(UpdateEngine.JOB_ID);
                if (existing != null
                        && UpdateEngine.isSameJobSpec(
                                true,
                                existing.getId(),
                                serviceComponent.equals(existing.getService()),
                                existing.isPeriodic(),
                                existing.getIntervalMillis(),
                                existing.getNetworkType(),
                                JobInfo.NETWORK_TYPE_ANY,
                                existing.isRequireDeviceIdle(),
                                existing.isPersisted())) {
                    return true;
                }
                JobInfo job = new JobInfo.Builder(UpdateEngine.JOB_ID, serviceComponent)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setRequiresDeviceIdle(true)
                        .setPeriodic(UpdateEngine.JOB_INTERVAL_MS)
                        .setPersisted(true)
                        .build();
                return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS;
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        @Override
        public void cancel() {
            try {
                JobScheduler scheduler = context.getSystemService(JobScheduler.class);
                if (scheduler != null) {
                    scheduler.cancel(UpdateEngine.JOB_ID);
                }
            } catch (RuntimeException ignored) {
                // Best-effort cancellation.
            }
        }
    }

    private static final class PrivateCache implements UpdateEngine.CachePort {
        private final File cacheDir;

        PrivateCache(Context context) {
            this.cacheDir = new File(context.getCacheDir(), CACHE_DIR_NAME);
        }

        private Path ensureDir() throws IOException {
            Path path = cacheDir.toPath().toAbsolutePath().normalize();
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Update cache path is invalid");
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(path);
            }
            return path;
        }

        @Override
        public File createEmptyTempFile() throws IOException {
            Path dir = ensureDir();
            return Files.createTempFile(dir, TEMP_PREFIX, TEMP_SUFFIX).toFile();
        }

        @Override
        public void deleteTempFile(File file) {
            if (file == null) {
                return;
            }
            try {
                Path dir = cacheDir.toPath().toAbsolutePath().normalize();
                Path target = file.toPath().toAbsolutePath().normalize();
                if (!dir.equals(target.getParent())) {
                    return;
                }
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(target);
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort cleanup.
            }
        }

        @Override
        public void cleanupStaleTempFiles() {
            try {
                Path dir = cacheDir.toPath().toAbsolutePath().normalize();
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                    for (Path entry : stream) {
                        Path fileName = entry.getFileName();
                        if (fileName == null) {
                            continue;
                        }
                        String name = fileName.toString();
                        if (name.startsWith(TEMP_PREFIX)
                                && name.endsWith(TEMP_SUFFIX)
                                && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(entry);
                        }
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static final class PrefsStore implements UpdateEngine.Store {
        private static final String KEY_ENABLED = "enabled";
        private static final String KEY_AVAIL_CODE = "available_version_code";
        private static final String KEY_AVAIL_NAME = "available_version_name";
        private static final String KEY_AVAIL_SIZE = "available_size";
        private static final String KEY_AVAIL_SHA = "available_sha256";
        private static final String KEY_DEFERRED_CODE = "deferred_version_code";
        private static final String KEY_LAST_PHASE = "last_phase";
        private static final String KEY_PENDING_SESSION = "pending_session_id";
        private static final String KEY_PENDING_NONCE = "pending_nonce";
        private static final String KEY_PENDING_CODE = "pending_version_code";
        private static final String KEY_PENDING_NAME = "pending_version_name";
        private static final String KEY_PENDING_MANUAL = "pending_manual";
        private static final String KEY_PENDING_CREATED = "pending_created_ms";

        private final SharedPreferences prefs;

        PrefsStore(Context context) {
            this.prefs = context.getSharedPreferences(UpdateEngine.PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override
        public UpdateEngine.PersistedState load() {
            try {
                Map<String, ?> all = prefs.getAll();
                if (all == null) {
                    return UpdateEngine.PersistedState.empty();
                }
                Object rawEnabled = all.get(KEY_ENABLED);
                if (!(rawEnabled instanceof Boolean) || !((Boolean) rawEnabled)) {
                    return UpdateEngine.PersistedState.empty();
                }
                UpdateFeed available = UpdateEngine.rebuildFeed(
                        readInt(all, KEY_AVAIL_CODE, 0),
                        readString(all, KEY_AVAIL_NAME, ""),
                        readLong(all, KEY_AVAIL_SIZE, 0L),
                        readString(all, KEY_AVAIL_SHA, ""));
                int deferred = readInt(all, KEY_DEFERRED_CODE, 0);
                String lastPhase = readString(all, KEY_LAST_PHASE, "");

                UpdateEngine.PendingCommit pending = null;
                int sessionId = readInt(all, KEY_PENDING_SESSION, -1);
                String nonce = readString(all, KEY_PENDING_NONCE, null);
                int pendingCode = readInt(all, KEY_PENDING_CODE, 0);
                String pendingName = readString(all, KEY_PENDING_NAME, "");
                Object rawManual = all.get(KEY_PENDING_MANUAL);
                long createdMs = readLong(all, KEY_PENDING_CREATED, 0L);
                if (rawManual instanceof Boolean) {
                    UpdateEngine.PendingCommit candidate = new UpdateEngine.PendingCommit(
                            sessionId, nonce, pendingCode, pendingName, (Boolean) rawManual, createdMs);
                    if (candidate.isValid()) {
                        pending = candidate;
                    }
                }
                return new UpdateEngine.PersistedState(true, available, deferred, lastPhase, pending);
            } catch (RuntimeException ignored) {
                return UpdateEngine.PersistedState.empty();
            }
        }

        @Override
        public boolean save(UpdateEngine.PersistedState state) {
            try {
                SharedPreferences.Editor editor = prefs.edit();
                editor.clear();
                if (state == null || !state.enabled) {
                    editor.putBoolean(KEY_ENABLED, false);
                    return editor.commit();
                }
                editor.putBoolean(KEY_ENABLED, true);
                if (state.available != null) {
                    editor.putInt(KEY_AVAIL_CODE, state.available.versionCode);
                    editor.putString(KEY_AVAIL_NAME, state.available.versionName);
                    editor.putLong(KEY_AVAIL_SIZE, state.available.size);
                    editor.putString(KEY_AVAIL_SHA, state.available.sha256);
                }
                if (state.deferredVersionCode > 0) {
                    editor.putInt(KEY_DEFERRED_CODE, state.deferredVersionCode);
                }
                if (!state.lastPhase.isEmpty()) {
                    editor.putString(KEY_LAST_PHASE, state.lastPhase);
                }
                if (state.pending != null && state.pending.isValid()) {
                    editor.putInt(KEY_PENDING_SESSION, state.pending.sessionId);
                    editor.putString(KEY_PENDING_NONCE, state.pending.nonce);
                    editor.putInt(KEY_PENDING_CODE, state.pending.targetVersionCode);
                    editor.putString(KEY_PENDING_NAME, state.pending.targetVersionName);
                    editor.putBoolean(KEY_PENDING_MANUAL, state.pending.manual);
                    editor.putLong(KEY_PENDING_CREATED, state.pending.createdMs);
                }
                return editor.commit();
            } catch (RuntimeException ignored) {
                return false;
            }
        }

        private static int readInt(Map<String, ?> map, String key, int fallback) {
            Object value = map.get(key);
            return (value instanceof Integer) ? (Integer) value : fallback;
        }

        private static long readLong(Map<String, ?> map, String key, long fallback) {
            Object value = map.get(key);
            return (value instanceof Long) ? (Long) value : fallback;
        }

        private static String readString(Map<String, ?> map, String key, String fallback) {
            Object value = map.get(key);
            return (value instanceof String) ? (String) value : fallback;
        }
    }
}
