package com.tamako.mizutama.tv.update;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

final class UpdateEngine {
    static final int JOB_ID = 0x4D545601;
    static final long JOB_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    static final long STALE_PENDING_MS = 10L * 60L * 1000L;
    static final String PREFS_NAME = "mizutama_tv_update";
    static final String UPDATE_BASE_META = "com.tamako.mizutama.tv.UPDATE_BASE";

    static final int STATUS_PENDING_USER_ACTION = -1;
    static final int STATUS_SUCCESS = 0;
    static final int STATUS_FAILURE_ABORTED = 3;

    private static final Pattern VERSION_NAME_PATTERN =
            Pattern.compile("\\A[0-9]{1,4}(?:\\.[0-9]{1,4}){1,2}\\z");

    static final class InstalledInfo {
        final long versionCode;
        final String versionName;
        final int sdk;

        InstalledInfo(long versionCode, String versionName, int sdk) {
            this.versionCode = versionCode;
            this.versionName = versionName != null ? versionName : "";
            this.sdk = sdk;
        }
    }

    static final class PendingCommit {
        final int sessionId;
        final String nonce;
        final int targetVersionCode;
        final String targetVersionName;
        final boolean manual;
        final long createdMs;

        PendingCommit(
                int sessionId,
                String nonce,
                int targetVersionCode,
                String targetVersionName,
                boolean manual,
                long createdMs) {
            this.sessionId = sessionId;
            this.nonce = nonce;
            this.targetVersionCode = targetVersionCode;
            this.targetVersionName = targetVersionName != null ? targetVersionName : "";
            this.manual = manual;
            this.createdMs = createdMs;
        }

        boolean isValid() {
            return sessionId > 0
                    && isValidUuidNonce(nonce)
                    && targetVersionCode >= 1
                    && targetVersionCode <= UpdateFeed.MAX_VERSION_CODE
                    && (targetVersionName.isEmpty()
                            || VERSION_NAME_PATTERN.matcher(targetVersionName).matches())
                    && createdMs > 0L;
        }
    }

    static final class PersistedState {
        final boolean enabled;
        final UpdateFeed available;
        final int deferredVersionCode;
        final String lastPhase;
        final PendingCommit pending;

        PersistedState(
                boolean enabled,
                UpdateFeed available,
                int deferredVersionCode,
                String lastPhase,
                PendingCommit pending) {
            this.enabled = enabled;
            this.available = available;
            this.deferredVersionCode =
                    deferredVersionCode >= 1 && deferredVersionCode <= UpdateFeed.MAX_VERSION_CODE
                            ? deferredVersionCode
                            : 0;
            this.lastPhase = ("CURRENT".equals(lastPhase) || "ERROR".equals(lastPhase))
                    ? lastPhase
                    : "";
            this.pending = (pending != null && pending.isValid()) ? pending : null;
        }

        static PersistedState empty() {
            return new PersistedState(false, null, 0, "", null);
        }

        PersistedState withAvailable(UpdateFeed nextAvailable, int nextDeferred, String nextLastPhase) {
            return new PersistedState(enabled, nextAvailable, nextDeferred, nextLastPhase, pending);
        }

        PersistedState withPending(PendingCommit nextPending) {
            return new PersistedState(enabled, available, deferredVersionCode, lastPhase, nextPending);
        }

        PersistedState withLastPhase(String nextLastPhase) {
            return new PersistedState(enabled, available, deferredVersionCode, nextLastPhase, pending);
        }

        PersistedState withDeferred(int nextDeferred, String nextLastPhase) {
            return new PersistedState(enabled, available, nextDeferred, nextLastPhase, pending);
        }
    }

    interface Store {
        PersistedState load();
        boolean save(PersistedState state);
    }

    interface Scheduler {
        boolean ensureScheduled();
        void cancel();
    }

    interface ClientPort extends Closeable {
        UpdateFeed check() throws IOException;
        void download(UpdateFeed feed, File target) throws IOException;
        @Override
        void close();
    }

    interface ClientFactory {
        ClientPort open(String base) throws IOException;
    }

    interface InstallerPort {
        boolean canRequest();
        int prepare(
                UpdateFeed feed,
                File file,
                String expectedBase,
                boolean unattended,
                AtomicBoolean cancelled) throws IOException;
        void commit(int sessionId, String nonce) throws IOException;
        void abandon(int sessionId);
        void abandonOrphans(int keepSessionId);
        String expectedStatusAction();
    }

    interface PackagePort {
        InstalledInfo installed();
    }

    interface CachePort {
        File createEmptyTempFile() throws IOException;
        void deleteTempFile(File file);
        void cleanupStaleTempFiles();
    }

    interface Clock {
        long nowMs();
    }

    interface NonceSource {
        String nextNonce();
    }

    interface ListenerPort {
        void onChanged(UpdateCoordinator.Snapshot snapshot);
        boolean onConfirm(Object sanitizedIntent);
    }

    private final Object stateLock = new Object();
    private final String base;
    private final boolean configValid;
    private final Store store;
    private final Scheduler scheduler;
    private final ClientFactory clientFactory;
    private final InstallerPort installer;
    private final PackagePort packagePort;
    private final CachePort cache;
    private final Executor worker;
    private final Clock clock;
    private final NonceSource nonceSource;
    private final ListenerPort listener;

    private PersistedState state;
    private UpdateCoordinator.Snapshot currentSnapshot;
    private long generation;
    private long nextTaskId = 1L;
    private long activeTaskId;
    private boolean inFlightCommit;
    private ClientPort activeClient;
    private AtomicBoolean activeCancelFlag;
    private Object activeJobToken;
    private Runnable activeJobFinisher;

    UpdateEngine(
            String rawBase,
            Store store,
            Scheduler scheduler,
            ClientFactory clientFactory,
            InstallerPort installer,
            PackagePort packagePort,
            CachePort cache,
            Executor worker,
            Clock clock,
            NonceSource nonceSource,
            ListenerPort listener) {
        String validated = null;
        boolean valid = false;
        try {
            validated = UpdateFeed.requireBase(rawBase);
            valid = true;
        } catch (IOException ignored) {
            // Leave invalid config disabled and surfaced as ERROR when enabled/invoked.
        }
        this.base = validated;
        this.configValid = valid;
        this.store = store;
        this.scheduler = scheduler;
        this.clientFactory = clientFactory;
        this.installer = installer;
        this.packagePort = packagePort;
        this.cache = cache;
        this.worker = worker;
        this.clock = clock;
        this.nonceSource = nonceSource;
        this.listener = listener;

        PersistedState loaded = store.load();
        this.state = loaded != null ? loaded : PersistedState.empty();
        InstalledInfo installed = packagePort.installed();
        boolean canReq = safeCanRequest();
        this.inFlightCommit = state.enabled
                && configValid
                && isPendingActive(state.pending, installed, clock.nowMs());
        UpdateCoordinator.Phase initialPhase = resolveRestoredPhase(
                state, installed, canReq, configValid, this.inFlightCommit);
        this.currentSnapshot = buildSnapshot(state.enabled, initialPhase, installed, state.available);
    }

    static UpdateFeed rebuildFeed(int versionCode, String versionName, long size, String sha256) {
        if (versionCode < 1
                || versionCode > UpdateFeed.MAX_VERSION_CODE
                || versionName == null
                || versionName.isEmpty()
                || size < 1L
                || size > UpdateFeed.MAX_APK_BYTES
                || sha256 == null
                || sha256.length() != 64) {
            return null;
        }
        String json = "{\"schema\":1,\"packageName\":\"" + UpdateFeed.PACKAGE_NAME
                + "\",\"versionCode\":" + versionCode
                + ",\"versionName\":\"" + versionName
                + "\",\"minSdk\":" + UpdateFeed.REQUIRED_MIN_SDK
                + ",\"size\":" + size
                + ",\"sha256\":\"" + sha256 + "\"}\n";
        try {
            return UpdateFeed.parse(json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            return null;
        }
    }

    static boolean isValidUuidNonce(String nonce) {
        if (nonce == null || nonce.length() != 36) {
            return false;
        }
        try {
            UUID parsed = UUID.fromString(nonce);
            return parsed.toString().equals(nonce);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    static boolean matchesCallback(
            PendingCommit pending,
            String action,
            String expectedAction,
            boolean hasSessionId,
            int sessionId,
            String nonce,
            boolean hasStatus) {
        if (pending == null || !pending.isValid() || !hasSessionId || !hasStatus) {
            return false;
        }
        if (expectedAction == null || !expectedAction.equals(action)) {
            return false;
        }
        if (sessionId <= 0 || sessionId != pending.sessionId) {
            return false;
        }
        if (!isValidUuidNonce(nonce)) {
            return false;
        }
        return MessageDigest.isEqual(
                pending.nonce.getBytes(StandardCharsets.US_ASCII),
                nonce.getBytes(StandardCharsets.US_ASCII));
    }

    static boolean isSameJobSpec(
            boolean exists,
            int id,
            boolean serviceMatches,
            boolean periodic,
            long intervalMillis,
            int networkType,
            int expectedNetworkType,
            boolean requiresDeviceIdle,
            boolean persisted) {
        return exists
                && id == JOB_ID
                && serviceMatches
                && periodic
                && intervalMillis == JOB_INTERVAL_MS
                && networkType == expectedNetworkType
                && requiresDeviceIdle
                && persisted;
    }

    static boolean isNewerAvailable(PersistedState s, InstalledInfo installed) {
        return s != null
                && s.available != null
                && installed != null
                && s.available.isNewerThan(installed.versionCode, installed.sdk);
    }

    static boolean shouldAutoAttempt(
            PersistedState s,
            UpdateFeed feed,
            InstalledInfo installed,
            boolean canRequest) {
        return s != null
                && s.enabled
                && canRequest
                && feed != null
                && installed != null
                && feed.isNewerThan(installed.versionCode, installed.sdk)
                && s.deferredVersionCode != feed.versionCode;
    }

    static UpdateCoordinator.Phase resolveRestoredPhase(
            PersistedState s,
            InstalledInfo installed,
            boolean canRequest,
            boolean configValid,
            boolean liveInFlightCommit) {
        if (!configValid) {
            return s != null && s.enabled
                    ? UpdateCoordinator.Phase.ERROR
                    : UpdateCoordinator.Phase.OFF;
        }
        if (s == null || !s.enabled) {
            return UpdateCoordinator.Phase.OFF;
        }
        if (liveInFlightCommit) {
            return UpdateCoordinator.Phase.INSTALLING;
        }
        if (isNewerAvailable(s, installed)) {
            if (s.deferredVersionCode == s.available.versionCode) {
                return UpdateCoordinator.Phase.NEED_CONFIRMATION;
            }
            if (!canRequest) {
                return UpdateCoordinator.Phase.NEED_PERMISSION;
            }
            return UpdateCoordinator.Phase.READY;
        }
        if (!canRequest) {
            return UpdateCoordinator.Phase.NEED_PERMISSION;
        }
        if ("ERROR".equals(s.lastPhase)) {
            return UpdateCoordinator.Phase.ERROR;
        }
        if ("CURRENT".equals(s.lastPhase)) {
            return UpdateCoordinator.Phase.CURRENT;
        }
        return UpdateCoordinator.Phase.IDLE;
    }

    static UpdateCoordinator.Snapshot buildSnapshot(
            boolean enabled,
            UpdateCoordinator.Phase phase,
            InstalledInfo installed,
            UpdateFeed available) {
        String installedName = installed != null && installed.versionName != null
                ? installed.versionName
                : "";
        boolean showAvailable = enabled
                && available != null
                && (phase == UpdateCoordinator.Phase.READY
                        || phase == UpdateCoordinator.Phase.DOWNLOADING
                        || phase == UpdateCoordinator.Phase.INSTALLING
                        || phase == UpdateCoordinator.Phase.NEED_PERMISSION
                        || phase == UpdateCoordinator.Phase.NEED_CONFIRMATION);
        String availableName = showAvailable && available.versionName != null
                ? available.versionName
                : "";
        int availableCode = showAvailable ? available.versionCode : 0;
        return new UpdateCoordinator.Snapshot(
                enabled, phase, installedName, availableName, availableCode);
    }

    UpdateCoordinator.Snapshot snapshot() {
        synchronized (stateLock) {
            return currentSnapshot;
        }
    }

    void reconcile() {
        reconcileInternal(false, false);
    }

    void onPackageReplaced() {
        reconcileInternal(true, true);
    }

    void onBootCompleted() {
        reconcileInternal(true, false);
    }

    static boolean isPendingExpired(PendingCommit pending, long nowMs) {
        if (pending == null || !pending.isValid()) {
            return false;
        }
        return pending.createdMs > nowMs || nowMs - pending.createdMs > STALE_PENDING_MS;
    }

    static boolean isPendingInstalled(PendingCommit pending, InstalledInfo installed) {
        return pending != null
                && installed != null
                && installed.versionCode >= pending.targetVersionCode;
    }

    static boolean isPendingActive(PendingCommit pending, InstalledInfo installed, long nowMs) {
        return pending != null
                && pending.isValid()
                && !isPendingInstalled(pending, installed)
                && !isPendingExpired(pending, nowMs);
    }

    static boolean isSameFeed(UpdateFeed a, UpdateFeed b) {
        return a != null
                && b != null
                && a.versionCode == b.versionCode
                && a.minSdk == b.minSdk
                && a.size == b.size
                && a.packageName.equals(b.packageName)
                && a.versionName.equals(b.versionName)
                && a.sha256.equals(b.sha256);
    }

    private static final class PendingResolution {
        final boolean cleared;
        final boolean hasActivePending;
        final int keepSessionId;

        PendingResolution(boolean cleared, boolean hasActivePending, int keepSessionId) {
            this.cleared = cleared;
            this.hasActivePending = hasActivePending;
            this.keepSessionId = keepSessionId;
        }
    }

    private PendingResolution normalizeStateLocked(
            InstalledInfo installed,
            long nowMs,
            boolean forceAbandonPending,
            boolean packageReplaced) {
        boolean changed = false;
        boolean cleared = false;
        boolean hasActivePending = false;
        int keepSessionId = -1;

        PendingCommit pending = state.pending;
        if (pending != null) {
            boolean replacedTarget = isPendingInstalled(pending, installed);
            boolean expired = isPendingExpired(pending, nowMs);
            if (packageReplaced || replacedTarget || forceAbandonPending || expired) {
                inFlightCommit = false;
                state = state.withPending(null);
                changed = true;
                cleared = true;
                if (replacedTarget) {
                    UpdateFeed nextAvail = isNewerAvailable(state, installed)
                            ? state.available
                            : null;
                    int nextDeferred = nextAvail != null
                            && state.deferredVersionCode == nextAvail.versionCode
                            ? state.deferredVersionCode
                            : 0;
                    state = state.withAvailable(
                            nextAvail, nextDeferred, nextAvail == null ? "CURRENT" : "");
                } else {
                    state = state.withDeferred(pending.targetVersionCode, state.lastPhase);
                }
            } else {
                inFlightCommit = true;
                hasActivePending = true;
                keepSessionId = pending.sessionId;
            }
        } else {
            inFlightCommit = false;
        }

        if (state.available != null
                && !state.available.isNewerThan(installed.versionCode, installed.sdk)) {
            state = state.withAvailable(null, 0, packageReplaced ? "CURRENT" : state.lastPhase);
            changed = true;
        }
        if (state.deferredVersionCode != 0
                && (installed.versionCode >= state.deferredVersionCode
                        || (state.available != null
                                && state.deferredVersionCode != state.available.versionCode))) {
            state = state.withDeferred(0, state.lastPhase);
            changed = true;
        }

        if (changed) {
            store.save(state);
        }
        return new PendingResolution(cleared, hasActivePending, keepSessionId);
    }

    private void reconcileInternal(boolean forceAbandonPending, boolean packageReplaced) {
        InstalledInfo installed = packagePort.installed();
        boolean canReq = safeCanRequest();
        long nowMs = clock.nowMs();
        boolean shouldSchedule;
        boolean shouldCancel;
        int keepSessionId = -1;
        long cleanupGen;
        boolean cleanupEnabled;
        PendingCommit cleanupPending;
        boolean cleanupInFlight;
        boolean idleForCacheCleanup;
        UpdateCoordinator.Snapshot notify;
        boolean scheduleFailed = false;

        synchronized (stateLock) {
            state = safeLoad();
            if (!state.enabled) {
                if (state.pending != null || state.available != null
                        || state.deferredVersionCode != 0 || !state.lastPhase.isEmpty()) {
                    state = PersistedState.empty();
                    store.save(state);
                }
                inFlightCommit = false;
                shouldSchedule = false;
                shouldCancel = true;
                keepSessionId = -1;
            } else {
                PendingResolution res = normalizeStateLocked(
                        installed, nowMs, forceAbandonPending, packageReplaced);
                keepSessionId = res.hasActivePending ? res.keepSessionId : -1;
                shouldSchedule = configValid;
                shouldCancel = !configValid;
            }
            cleanupGen = generation;
            cleanupEnabled = state.enabled;
            cleanupPending = state.pending;
            cleanupInFlight = inFlightCommit;
            idleForCacheCleanup = activeTaskId == 0L;
        }

        if (shouldSchedule) {
            scheduleFailed = !scheduler.ensureScheduled();
        } else if (shouldCancel) {
            scheduler.cancel();
        }

        if (idleForCacheCleanup) {
            queueOrphanCleanup(
                    cleanupGen, cleanupEnabled, cleanupPending, cleanupInFlight, keepSessionId);
        }

        synchronized (stateLock) {
            if (isActiveTaskLiveLocked()) {
                return;
            }
            UpdateCoordinator.Phase phase;
            if (!configValid) {
                phase = state.enabled ? UpdateCoordinator.Phase.ERROR : UpdateCoordinator.Phase.OFF;
            } else if (!state.enabled) {
                phase = UpdateCoordinator.Phase.OFF;
            } else if (scheduleFailed) {
                phase = UpdateCoordinator.Phase.ERROR;
            } else {
                phase = resolveRestoredPhase(state, installed, canReq, true, inFlightCommit);
            }
            notify = setSnapshotLocked(state.enabled, phase, installed, state.available);
        }
        emitChanged(notify);
    }

    void setEnabled(boolean enabled) {
        InstalledInfo installed = packagePort.installed();
        if (!enabled) {
            final ClientPort clientToClose;
            final AtomicBoolean flagToCancel;
            final Runnable jobToFinish;
            final int pendingSessionToAbandon;
            final UpdateCoordinator.Snapshot notify;

            final long offGen;
            synchronized (stateLock) {
                generation++;
                offGen = generation;
                clientToClose = activeClient;
                activeClient = null;
                flagToCancel = activeCancelFlag;
                activeCancelFlag = null;
                jobToFinish = activeJobFinisher;
                activeJobFinisher = null;
                activeJobToken = null;
                inFlightCommit = false;
                pendingSessionToAbandon = state.pending != null ? state.pending.sessionId : -1;
                state = PersistedState.empty();
                store.save(state);
                if (flagToCancel != null) {
                    flagToCancel.set(true);
                }
                notify = setSnapshotLocked(false, UpdateCoordinator.Phase.OFF, installed, null);
            }

            closeQuietly(clientToClose);
            scheduler.cancel();
            if (jobToFinish != null) {
                jobToFinish.run();
            }
            worker.execute(() -> {
                synchronized (stateLock) {
                    if (generation != offGen
                            || state.enabled
                            || isActiveTaskLiveLocked()
                            || inFlightCommit
                            || state.pending != null) {
                        return;
                    }
                }
                if (pendingSessionToAbandon > 0) {
                    installer.abandon(pendingSessionToAbandon);
                }
                installer.abandonOrphans(-1);
                cache.cleanupStaleTempFiles();
            });
            emitChanged(notify);
            return;
        }

        boolean canReq = safeCanRequest();
        if (!configValid) {
            UpdateCoordinator.Snapshot notify;
            synchronized (stateLock) {
                generation++;
                inFlightCommit = false;
                state = PersistedState.empty();
                store.save(state);
                notify = setSnapshotLocked(false, UpdateCoordinator.Phase.ERROR, installed, null);
            }
            scheduler.cancel();
            emitChanged(notify);
            return;
        }

        boolean alreadyEnabled;
        synchronized (stateLock) {
            alreadyEnabled = state.enabled;
            if (!alreadyEnabled) {
                generation++;
                inFlightCommit = false;
                state = new PersistedState(true, null, 0, "", null);
                store.save(state);
            }
        }

        boolean scheduled = scheduler.ensureScheduled();
        UpdateCoordinator.Snapshot notify = null;
        synchronized (stateLock) {
            if (!state.enabled) {
                return;
            }
            if (!alreadyEnabled || activeTaskId == 0L) {
                UpdateCoordinator.Phase phase = scheduled
                        ? resolveRestoredPhase(state, installed, canReq, true, inFlightCommit)
                        : UpdateCoordinator.Phase.ERROR;
                notify = setSnapshotLocked(true, phase, installed, state.available);
            }
        }
        emitChanged(notify);
    }

    void checkNow() {
        InstalledInfo installed = packagePort.installed();
        long nowMs = clock.nowMs();
        final long taskGen;
        final long taskId;
        final AtomicBoolean cancelled;
        final boolean cleanupOrphansFirst;
        final UpdateCoordinator.Snapshot notify;

        synchronized (stateLock) {
            if (!configValid) {
                notify = setSnapshotLocked(state.enabled, UpdateCoordinator.Phase.ERROR, installed, state.available);
                taskGen = -1L;
                taskId = 0L;
                cancelled = null;
                cleanupOrphansFirst = false;
            } else if (!state.enabled) {
                return;
            } else if (isActiveTaskLiveLocked()) {
                return;
            } else {
                PendingResolution res = normalizeStateLocked(installed, nowMs, false, false);
                if (res.hasActivePending || inFlightCommit) {
                    return;
                }
                cleanupOrphansFirst = res.cleared;
                taskGen = generation;
                taskId = ++nextTaskId;
                activeTaskId = taskId;
                cancelled = new AtomicBoolean(false);
                activeCancelFlag = cancelled;
                activeClient = null;
                notify = setSnapshotLocked(true, UpdateCoordinator.Phase.CHECKING, installed, state.available);
            }
        }

        emitChanged(notify);
        if (taskId == 0L) {
            return;
        }

        worker.execute(() -> runCheckOnly(taskGen, taskId, cancelled, cleanupOrphansFirst));
    }

    boolean continueUpdate(UpdateCoordinator.Snapshot expected) {
        if (!isValidDisplayedTarget(expected)) {
            return false;
        }
        InstalledInfo installed = packagePort.installed();
        boolean canReq = safeCanRequest();
        final long taskGen;
        final long taskId;
        final AtomicBoolean cancelled;
        final UpdateFeed targetFeed;
        final UpdateCoordinator.Snapshot notify;
        final boolean started;

        synchronized (stateLock) {
            if (!configValid
                    || !state.enabled
                    || isActiveTaskLiveLocked()
                    || inFlightCommit
                    || state.pending != null) {
                return false;
            }
            if (!matchesDisplayedTargetLocked(expected, installed, true)) {
                return false;
            }
            if (!canReq) {
                notify = setSnapshotLocked(
                        true, UpdateCoordinator.Phase.NEED_PERMISSION, installed, state.available);
                taskGen = -1L;
                taskId = 0L;
                cancelled = null;
                targetFeed = null;
                started = false;
            } else {
                taskGen = generation;
                taskId = ++nextTaskId;
                activeTaskId = taskId;
                cancelled = new AtomicBoolean(false);
                activeCancelFlag = cancelled;
                activeClient = null;
                targetFeed = state.available;
                notify = setSnapshotLocked(true, UpdateCoordinator.Phase.CHECKING, installed, targetFeed);
                started = true;
            }
        }

        emitChanged(notify);
        if (!started) {
            return false;
        }

        worker.execute(() -> runManualContinue(
                taskGen, taskId, targetFeed, cancelled, false));
        return true;
    }

    boolean deferUpdate(UpdateCoordinator.Snapshot expected) {
        if (!isValidDisplayedTarget(expected)) {
            return false;
        }
        InstalledInfo installed = packagePort.installed();
        UpdateCoordinator.Snapshot notify;
        boolean deferred;
        synchronized (stateLock) {
            if (!configValid
                    || !state.enabled
                    || isActiveTaskLiveLocked()
                    || inFlightCommit
                    || state.pending != null) {
                return false;
            }
            if (!matchesDisplayedTargetLocked(expected, installed, false)) {
                return false;
            }
            PersistedState next = state.withDeferred(state.available.versionCode, "");
            if (!store.save(next)) {
                deferred = false;
                notify = setSnapshotLocked(
                        true, UpdateCoordinator.Phase.ERROR, installed, state.available);
            } else {
                deferred = true;
                state = next;
                notify = setSnapshotLocked(
                        true,
                        UpdateCoordinator.Phase.NEED_CONFIRMATION,
                        installed,
                        state.available);
            }
        }
        emitChanged(notify);
        return deferred;
    }

    boolean startJob(Object jobToken, Runnable finisher) {
        if (jobToken == null || finisher == null) {
            return false;
        }
        InstalledInfo installed = packagePort.installed();
        long nowMs = clock.nowMs();
        final long taskGen;
        final long taskId;
        final AtomicBoolean cancelled;
        final boolean cleanupOrphansFirst;

        synchronized (stateLock) {
            if (!configValid || activeJobToken != null || isActiveTaskLiveLocked()) {
                return false;
            }
            if (activeTaskId == 0L) {
                state = safeLoad();
            }
            if (!state.enabled) {
                inFlightCommit = false;
                return false;
            }
            PendingResolution res = normalizeStateLocked(installed, nowMs, false, false);
            if (res.hasActivePending || inFlightCommit) {
                return false;
            }
            cleanupOrphansFirst = res.cleared;
            taskGen = generation;
            taskId = ++nextTaskId;
            activeTaskId = taskId;
            cancelled = new AtomicBoolean(false);
            activeCancelFlag = cancelled;
            activeClient = null;
            activeJobToken = jobToken;
            activeJobFinisher = finisher;
        }

        worker.execute(() -> runAutoJob(
                taskGen, taskId, cancelled, jobToken, cleanupOrphansFirst));
        return true;
    }

    void stopJob(Object jobToken) {
        if (jobToken == null) {
            return;
        }
        final ClientPort clientToClose;
        final AtomicBoolean flagToCancel;
        final UpdateCoordinator.Snapshot notify;

        synchronized (stateLock) {
            if (activeJobToken != jobToken) {
                return;
            }
            activeJobToken = null;
            activeJobFinisher = null;
            flagToCancel = activeCancelFlag;
            activeCancelFlag = null;
            if (flagToCancel != null) {
                flagToCancel.set(true);
            }
            clientToClose = activeClient;
            activeClient = null;
            if (!inFlightCommit && state.enabled) {
                InstalledInfo installed = packagePort.installed();
                UpdateCoordinator.Phase phase = resolveRestoredPhase(
                        state, installed, safeCanRequest(), configValid, false);
                notify = setSnapshotLocked(true, phase, installed, state.available);
            } else {
                notify = null;
            }
        }

        closeQuietly(clientToClose);
        emitChanged(notify);
    }

    void onStatusCallback(
            String action,
            boolean hasSessionId,
            int sessionId,
            String nonce,
            boolean hasStatus,
            int status,
            Object validatedConfirmIntent,
            boolean isMainThread) {
        final PendingCommit pending;
        final boolean enabled;
        final String expectedAction = installer.expectedStatusAction();

        synchronized (stateLock) {
            state = safeLoad();
            enabled = state.enabled;
            pending = state.pending;
            if (!enabled || !matchesCallback(pending, action, expectedAction, hasSessionId, sessionId, nonce, hasStatus)) {
                return;
            }
        }

        if (status == STATUS_PENDING_USER_ACTION) {
            boolean handedToUi = false;
            if (pending.manual && isMainThread && validatedConfirmIntent != null) {
                try {
                    handedToUi = listener.onConfirm(validatedConfirmIntent);
                } catch (RuntimeException ignored) {
                    handedToUi = false;
                }
            }
            if (handedToUi) {
                UpdateCoordinator.Snapshot notify;
                synchronized (stateLock) {
                    if (!state.enabled || !isSamePending(state.pending, pending)) {
                        return;
                    }
                    inFlightCommit = true;
                    InstalledInfo installed = packagePort.installed();
                    notify = setSnapshotLocked(
                            true, UpdateCoordinator.Phase.INSTALLING, installed, state.available);
                }
                emitChanged(notify);
                return;
            }

            installer.abandon(pending.sessionId);
            UpdateCoordinator.Snapshot notify;
            synchronized (stateLock) {
                if (!state.enabled || !isSamePending(state.pending, pending)) {
                    return;
                }
                inFlightCommit = false;
                state = state.withPending(null).withDeferred(pending.targetVersionCode, "");
                store.save(state);
                InstalledInfo installed = packagePort.installed();
                notify = setSnapshotLocked(
                        true, UpdateCoordinator.Phase.NEED_CONFIRMATION, installed, state.available);
            }
            emitChanged(notify);
            return;
        }

        if (status == STATUS_SUCCESS) {
            InstalledInfo installed = packagePort.installed();
            UpdateCoordinator.Snapshot notify;
            final long successGen;
            final boolean successEnabled;
            synchronized (stateLock) {
                if (!isSamePending(state.pending, pending)) {
                    return;
                }
                successGen = generation;
                inFlightCommit = false;
                UpdateFeed nextAvail = (state.available != null
                        && state.available.versionCode > pending.targetVersionCode
                        && state.available.isNewerThan(installed.versionCode, installed.sdk))
                        ? state.available
                        : null;
                int nextDeferred = state.deferredVersionCode > pending.targetVersionCode
                        ? state.deferredVersionCode
                        : 0;
                String nextPhaseStr = nextAvail == null ? "CURRENT" : "";
                state = state.withPending(null).withAvailable(nextAvail, nextDeferred, nextPhaseStr);
                store.save(state);
                successEnabled = state.enabled;
                UpdateCoordinator.Phase phase = resolveRestoredPhase(
                        state, installed, safeCanRequest(), configValid, false);
                notify = setSnapshotLocked(state.enabled, phase, installed, state.available);
            }
            abandonOrphansIfUnchanged(successGen, successEnabled, null, false, -1, false);
            emitChanged(notify);
            return;
        }

        installer.abandon(pending.sessionId);
        boolean canReq = safeCanRequest();
        UpdateCoordinator.Snapshot notify;
        synchronized (stateLock) {
            if (!isSamePending(state.pending, pending)) {
                return;
            }
            inFlightCommit = false;
            int nextDeferred = state.deferredVersionCode;
            String nextLastPhase = "";
            UpdateCoordinator.Phase nextPhase;
            if (!canReq) {
                nextPhase = UpdateCoordinator.Phase.NEED_PERMISSION;
            } else if (status == STATUS_FAILURE_ABORTED) {
                nextDeferred = pending.targetVersionCode;
                nextPhase = UpdateCoordinator.Phase.NEED_CONFIRMATION;
            } else {
                if (!pending.manual) {
                    nextDeferred = pending.targetVersionCode;
                }
                nextLastPhase = "ERROR";
                nextPhase = UpdateCoordinator.Phase.ERROR;
            }
            state = state.withPending(null).withDeferred(nextDeferred, nextLastPhase);
            store.save(state);
            InstalledInfo installed = packagePort.installed();
            notify = setSnapshotLocked(state.enabled, nextPhase, installed, state.available);
        }
        emitChanged(notify);
    }

    private void runCheckOnly(
            long taskGen, long taskId, AtomicBoolean cancelled, boolean cleanupOrphansFirst) {
        ClientPort client = null;
        UpdateCoordinator.Snapshot notify = null;
        try {
            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            if (cleanupOrphansFirst) {
                abandonOrphansIfActive(taskGen, taskId, cancelled);
            }
            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            client = clientFactory.open(base);
            if (!registerActiveClient(taskGen, taskId, cancelled, client)) {
                closeQuietly(client);
                client = null;
                return;
            }
            UpdateFeed feed = client.check();
            closeAndClearClient(taskId, client);
            client = null;

            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            InstalledInfo installed = packagePort.installed();
            boolean canReq = safeCanRequest();
            synchronized (stateLock) {
                if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                    return;
                }
                if (feed.isNewerThan(installed.versionCode, installed.sdk)) {
                    saveNewerAvailableLocked(feed);
                    UpdateCoordinator.Phase phase = canReq
                            ? UpdateCoordinator.Phase.READY
                            : UpdateCoordinator.Phase.NEED_PERMISSION;
                    notify = setSnapshotLocked(true, phase, installed, feed);
                } else {
                    notify = saveCurrentLocked(installed);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            notify = handleTaskError(taskGen, taskId, cancelled, false, null);
        } finally {
            closeAndClearClient(taskId, client);
            finishTask(taskId, null);
        }
        emitIfActiveGeneration(taskGen, cancelled, notify);
    }

    private void runAutoJob(
            long taskGen,
            long taskId,
            AtomicBoolean cancelled,
            Object jobToken,
            boolean cleanupOrphansFirst) {
        ClientPort client = null;
        UpdateCoordinator.Snapshot notify = null;
        boolean delegated = false;
        try {
            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            if (cleanupOrphansFirst) {
                abandonOrphansIfActive(taskGen, taskId, cancelled);
            }
            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            InstalledInfo before = packagePort.installed();
            synchronized (stateLock) {
                if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                    return;
                }
                notify = setSnapshotLocked(true, UpdateCoordinator.Phase.CHECKING, before, state.available);
            }
            UpdateCoordinator.Snapshot progress = notify;
            notify = null;
            emitIfActiveGeneration(taskGen, cancelled, progress);

            client = clientFactory.open(base);
            if (!registerActiveClient(taskGen, taskId, cancelled, client)) {
                closeQuietly(client);
                client = null;
                return;
            }
            UpdateFeed feed = client.check();
            closeAndClearClient(taskId, client);
            client = null;

            if (!isTaskActive(taskGen, taskId, cancelled)) {
                return;
            }
            InstalledInfo installed = packagePort.installed();
            boolean canReq = safeCanRequest();
            boolean proceed;
            synchronized (stateLock) {
                if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                    return;
                }
                if (!feed.isNewerThan(installed.versionCode, installed.sdk)) {
                    notify = saveCurrentLocked(installed);
                    proceed = false;
                } else {
                    saveNewerAvailableLocked(feed);
                    if (!canReq) {
                        notify = setSnapshotLocked(true, UpdateCoordinator.Phase.NEED_PERMISSION, installed, feed);
                        proceed = false;
                    } else if (state.deferredVersionCode == feed.versionCode) {
                        notify = setSnapshotLocked(true, UpdateCoordinator.Phase.NEED_CONFIRMATION, installed, feed);
                        proceed = false;
                    } else {
                        proceed = true;
                    }
                }
            }
            if (proceed) {
                delegated = true;
                runDownloadPrepareCommitTask(
                        taskGen, taskId, feed, false, cancelled, jobToken, null, cleanupOrphansFirst);
            }
        } catch (IOException | RuntimeException ignored) {
            notify = handleTaskError(taskGen, taskId, cancelled, false, null);
        } finally {
            closeAndClearClient(taskId, client);
            if (!delegated) {
                finishTask(taskId, jobToken);
            }
        }
        emitIfActiveGeneration(taskGen, cancelled, notify);
    }

    private void runManualContinue(
            long taskGen,
            long taskId,
            UpdateFeed expectedFeed,
            AtomicBoolean cancelled,
            boolean cleanupOrphansFirst) {
        ClientPort client = null;
        UpdateCoordinator.Snapshot notify = null;
        boolean delegated = false;
        try {
            try {
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                if (cleanupOrphansFirst) {
                    abandonOrphansIfActive(taskGen, taskId, cancelled);
                }
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                if (!safeCanRequest()) {
                    InstalledInfo installed = packagePort.installed();
                    synchronized (stateLock) {
                        if (isTaskActiveLocked(taskGen, taskId, cancelled)) {
                            notify = setSnapshotLocked(
                                    true, UpdateCoordinator.Phase.NEED_PERMISSION, installed, expectedFeed);
                        }
                    }
                    return;
                }

                client = clientFactory.open(base);
                if (!registerActiveClient(taskGen, taskId, cancelled, client)) {
                    closeQuietly(client);
                    client = null;
                    return;
                }
                UpdateFeed latest = client.check();
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                if (latest == null) {
                    throw new IOException("Empty update feed");
                }
                InstalledInfo installed = packagePort.installed();
                boolean canReq = safeCanRequest();
                boolean matchesExpected;
                synchronized (stateLock) {
                    if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                        return;
                    }
                    if (!latest.isNewerThan(installed.versionCode, installed.sdk)) {
                        notify = saveCurrentLocked(installed);
                        matchesExpected = false;
                    } else if (latest.versionCode != expectedFeed.versionCode) {
                        saveNewerAvailableLocked(latest);
                        UpdateCoordinator.Phase phase = canReq
                                ? UpdateCoordinator.Phase.READY
                                : UpdateCoordinator.Phase.NEED_PERMISSION;
                        notify = setSnapshotLocked(true, phase, installed, latest);
                        matchesExpected = false;
                    } else if (!isSameFeed(latest, expectedFeed)) {
                        state = state.withLastPhase("ERROR");
                        store.save(state);
                        notify = setSnapshotLocked(
                                true, UpdateCoordinator.Phase.ERROR, installed, state.available);
                        matchesExpected = false;
                    } else if (!canReq) {
                        notify = setSnapshotLocked(
                                true, UpdateCoordinator.Phase.NEED_PERMISSION, installed, expectedFeed);
                        matchesExpected = false;
                    } else {
                        matchesExpected = true;
                    }
                }
                if (matchesExpected) {
                    ClientPort handoff = client;
                    client = null;
                    delegated = true;
                    runDownloadPrepareCommitTask(
                            taskGen, taskId, latest, true, cancelled, null, handoff, cleanupOrphansFirst);
                }
            } catch (IOException | RuntimeException ignored) {
                notify = handleTaskError(taskGen, taskId, cancelled, false, null);
            } finally {
                closeAndClearClient(taskId, client);
                if (!delegated) {
                    finishTask(taskId, null);
                }
            }
        } finally {
            emitIfActiveGeneration(taskGen, cancelled, notify);
        }
    }

    private void runDownloadPrepareCommitTask(
            long taskGen,
            long taskId,
            UpdateFeed feed,
            boolean manual,
            AtomicBoolean cancelled,
            Object jobToken,
            ClientPort existingClient,
            boolean orphansCleaned) {
        ClientPort client = existingClient;
        File tempFile = null;
        int sessionId = -1;
        PendingCommit savedPending = null;
        boolean downloadFinished = false;
        boolean committed = false;
        UpdateCoordinator.Snapshot notify = null;
        try {
            try {
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                if (!orphansCleaned) {
                    abandonOrphansIfActive(taskGen, taskId, cancelled);
                }
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }

                InstalledInfo pre = packagePort.installed();
                if (!safeCanRequest()) {
                    synchronized (stateLock) {
                        if (isTaskActiveLocked(taskGen, taskId, cancelled)) {
                            notify = setSnapshotLocked(
                                    true, UpdateCoordinator.Phase.NEED_PERMISSION, pre, feed);
                        }
                    }
                    return;
                }
                if (!feed.isNewerThan(pre.versionCode, pre.sdk)) {
                    synchronized (stateLock) {
                        if (isTaskActiveLocked(taskGen, taskId, cancelled)) {
                            notify = saveCurrentLocked(pre);
                        }
                    }
                    return;
                }
                boolean deferredAuto = false;
                synchronized (stateLock) {
                    if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                        return;
                    }
                    if (!manual && state.deferredVersionCode == feed.versionCode) {
                        deferredAuto = true;
                        notify = setSnapshotLocked(
                                true, UpdateCoordinator.Phase.NEED_CONFIRMATION, pre, feed);
                    } else {
                        notify = setSnapshotLocked(true, UpdateCoordinator.Phase.DOWNLOADING, pre, feed);
                    }
                }
                if (deferredAuto) {
                    return;
                }
                UpdateCoordinator.Snapshot downloading = notify;
                notify = null;
                emitIfActiveGeneration(taskGen, cancelled, downloading);

                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                tempFile = cache.createEmptyTempFile();
                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                if (client == null) {
                    client = clientFactory.open(base);
                    if (!registerActiveClient(taskGen, taskId, cancelled, client)) {
                        closeQuietly(client);
                        client = null;
                        return;
                    }
                }
                client.download(feed, tempFile);
                downloadFinished = true;
                closeAndClearClient(taskId, client);
                client = null;

                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    return;
                }
                InstalledInfo mid = packagePort.installed();
                synchronized (stateLock) {
                    if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                        return;
                    }
                    notify = setSnapshotLocked(true, UpdateCoordinator.Phase.INSTALLING, mid, feed);
                }
                UpdateCoordinator.Snapshot preparing = notify;
                notify = null;
                emitIfActiveGeneration(taskGen, cancelled, preparing);

                try {
                    sessionId = installer.prepare(feed, tempFile, base, !manual, cancelled);
                } finally {
                    cache.deleteTempFile(tempFile);
                    tempFile = null;
                }

                if (sessionId <= 0) {
                    throw new IOException("Invalid installer session");
                }

                InstalledInfo preCommit = packagePort.installed();
                boolean canReqNow = safeCanRequest();
                String nonce = nonceSource.nextNonce();
                if (!isValidUuidNonce(nonce)) {
                    throw new IOException("Invalid callback nonce");
                }

                PendingCommit candidate = new PendingCommit(
                        sessionId, nonce, feed.versionCode, feed.versionName, manual, clock.nowMs());

                boolean abortBeforeCommit = false;
                synchronized (stateLock) {
                    if (!isTaskActiveLocked(taskGen, taskId, cancelled)
                            || !canReqNow
                            || !feed.isNewerThan(preCommit.versionCode, preCommit.sdk)
                            || (!manual && state.deferredVersionCode == feed.versionCode)) {
                        abortBeforeCommit = true;
                        if (isTaskActiveLocked(taskGen, taskId, cancelled)) {
                            if (!canReqNow) {
                                notify = setSnapshotLocked(
                                        true, UpdateCoordinator.Phase.NEED_PERMISSION, preCommit, feed);
                            } else if (!feed.isNewerThan(preCommit.versionCode, preCommit.sdk)) {
                                notify = saveCurrentLocked(preCommit);
                            } else {
                                notify = setSnapshotLocked(
                                        true, UpdateCoordinator.Phase.NEED_CONFIRMATION, preCommit, feed);
                            }
                        }
                    } else {
                        PersistedState withPending = state.withPending(candidate).withLastPhase("");
                        if (!store.save(withPending)) {
                            throw new IOException("Failed to persist pending update");
                        }
                        state = withPending;
                        savedPending = candidate;
                        inFlightCommit = true;
                        notify = setSnapshotLocked(true, UpdateCoordinator.Phase.INSTALLING, preCommit, feed);
                    }
                }
                if (abortBeforeCommit) {
                    installer.abandon(sessionId);
                    sessionId = -1;
                    return;
                }
                UpdateCoordinator.Snapshot installing = notify;
                notify = null;
                emitIfActiveGeneration(taskGen, cancelled, installing);

                if (!isTaskActive(taskGen, taskId, cancelled)) {
                    installer.abandon(sessionId);
                    synchronized (stateLock) {
                        if (isSamePending(state.pending, savedPending)) {
                            inFlightCommit = false;
                            state = state.withPending(null);
                            store.save(state);
                        }
                    }
                    sessionId = -1;
                    return;
                }

                installer.commit(sessionId, nonce);
                committed = true;
            } catch (IOException | RuntimeException ignored) {
                if (sessionId > 0 && !committed) {
                    installer.abandon(sessionId);
                }
                boolean active = isTaskActive(taskGen, taskId, cancelled);
                InstalledInfo installed = packagePort.installed();
                boolean canReq = safeCanRequest();
                synchronized (stateLock) {
                    if (savedPending != null && isSamePending(state.pending, savedPending) && !committed) {
                        inFlightCommit = false;
                        state = state.withPending(null);
                    }
                    if (active && isTaskActiveLocked(taskGen, taskId, cancelled)) {
                        if (!canReq) {
                            store.save(state);
                            notify = setSnapshotLocked(
                                    true, UpdateCoordinator.Phase.NEED_PERMISSION, installed, feed);
                        } else {
                            int nextDeferred = (!manual && downloadFinished && feed != null)
                                    ? feed.versionCode
                                    : state.deferredVersionCode;
                            state = state.withDeferred(nextDeferred, "ERROR");
                            store.save(state);
                            notify = setSnapshotLocked(
                                    true, UpdateCoordinator.Phase.ERROR, installed, state.available);
                        }
                    } else if (savedPending != null && !committed) {
                        store.save(state);
                    }
                }
            } finally {
                closeAndClearClient(taskId, client);
                if (tempFile != null) {
                    cache.deleteTempFile(tempFile);
                }
                finishTask(taskId, jobToken);
            }
        } finally {
            emitIfActiveGeneration(taskGen, cancelled, notify);
        }
    }

    private boolean isActiveTaskLiveLocked() {
        return activeTaskId != 0L && activeCancelFlag != null && !activeCancelFlag.get();
    }

    private boolean isTaskActive(long taskGen, long taskId, AtomicBoolean cancelled) {
        synchronized (stateLock) {
            return isTaskActiveLocked(taskGen, taskId, cancelled);
        }
    }

    private boolean isTaskActiveLocked(long taskGen, long taskId, AtomicBoolean cancelled) {
        return configValid
                && state.enabled
                && generation == taskGen
                && activeTaskId == taskId
                && (cancelled == null || !cancelled.get());
    }

    private boolean registerActiveClient(
            long taskGen, long taskId, AtomicBoolean cancelled, ClientPort client) {
        synchronized (stateLock) {
            if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                return false;
            }
            activeClient = client;
            return true;
        }
    }

    private void closeAndClearClient(long taskId, ClientPort client) {
        if (client == null) {
            return;
        }
        synchronized (stateLock) {
            if (activeTaskId == taskId && activeClient == client) {
                activeClient = null;
            }
        }
        closeQuietly(client);
    }

    private void finishTask(long taskId, Object jobToken) {
        Runnable finisher = null;
        synchronized (stateLock) {
            if (activeTaskId == taskId) {
                activeTaskId = 0L;
                activeCancelFlag = null;
                activeClient = null;
            }
            if (jobToken != null && activeJobToken == jobToken) {
                finisher = activeJobFinisher;
                activeJobToken = null;
                activeJobFinisher = null;
            }
        }
        if (finisher != null) {
            finisher.run();
        }
    }

    private UpdateCoordinator.Snapshot setSnapshotLocked(
            boolean enabled,
            UpdateCoordinator.Phase phase,
            InstalledInfo installed,
            UpdateFeed available) {
        UpdateCoordinator.Snapshot next = buildSnapshot(enabled, phase, installed, available);
        if (next.enabled == currentSnapshot.enabled
                && next.phase == currentSnapshot.phase
                && next.installedName.equals(currentSnapshot.installedName)
                && next.availableName.equals(currentSnapshot.availableName)
                && next.availableVersionCode == currentSnapshot.availableVersionCode) {
            return null;
        }
        currentSnapshot = next;
        return next;
    }

    private void saveNewerAvailableLocked(UpdateFeed feed) {
        int nextDeferred = state.deferredVersionCode == feed.versionCode
                ? state.deferredVersionCode
                : 0;
        state = state.withAvailable(feed, nextDeferred, "");
        store.save(state);
    }

    private UpdateCoordinator.Snapshot saveCurrentLocked(InstalledInfo installed) {
        state = state.withAvailable(null, 0, "CURRENT");
        store.save(state);
        return setSnapshotLocked(true, UpdateCoordinator.Phase.CURRENT, installed, null);
    }

    private UpdateCoordinator.Snapshot handleTaskError(
            long taskGen,
            long taskId,
            AtomicBoolean cancelled,
            boolean deferOnFailure,
            UpdateFeed feed) {
        if (!isTaskActive(taskGen, taskId, cancelled)) {
            return null;
        }
        InstalledInfo installed = packagePort.installed();
        synchronized (stateLock) {
            if (!isTaskActiveLocked(taskGen, taskId, cancelled)) {
                return null;
            }
            int nextDeferred = (deferOnFailure && feed != null)
                    ? feed.versionCode
                    : state.deferredVersionCode;
            state = state.withDeferred(nextDeferred, "ERROR");
            store.save(state);
            return setSnapshotLocked(true, UpdateCoordinator.Phase.ERROR, installed, state.available);
        }
    }

    private void queueOrphanCleanup(
            long expectedGen,
            boolean expectedEnabled,
            PendingCommit expectedPending,
            boolean expectedInFlight,
            int keepSessionId) {
        worker.execute(() -> abandonOrphansIfUnchanged(
                expectedGen, expectedEnabled, expectedPending, expectedInFlight, keepSessionId, true));
    }

    private void abandonOrphansIfUnchanged(
            long expectedGen,
            boolean expectedEnabled,
            PendingCommit expectedPending,
            boolean expectedInFlight,
            int keepSessionId,
            boolean cleanupTempFiles) {
        synchronized (stateLock) {
            if (generation != expectedGen
                    || activeTaskId != 0L
                    || state.enabled != expectedEnabled
                    || inFlightCommit != expectedInFlight
                    || !isSamePendingOrBothNull(state.pending, expectedPending)) {
                return;
            }
        }
        installer.abandonOrphans(keepSessionId);
        if (cleanupTempFiles) {
            cache.cleanupStaleTempFiles();
        }
    }

    private void abandonOrphansIfActive(long taskGen, long taskId, AtomicBoolean cancelled) {
        synchronized (stateLock) {
            if (!isTaskActiveLocked(taskGen, taskId, cancelled)
                    || state.pending != null
                    || inFlightCommit) {
                return;
            }
        }
        installer.abandonOrphans(-1);
        cache.cleanupStaleTempFiles();
    }

    private void emitChanged(UpdateCoordinator.Snapshot notify) {
        if (notify != null) {
            listener.onChanged(notify);
        }
    }

    private static boolean isValidDisplayedTarget(UpdateCoordinator.Snapshot expected) {
        return expected != null
                && expected.enabled
                && (expected.phase == UpdateCoordinator.Phase.READY
                        || expected.phase == UpdateCoordinator.Phase.NEED_CONFIRMATION)
                && expected.availableVersionCode > 0;
    }

    private boolean matchesDisplayedTargetLocked(
            UpdateCoordinator.Snapshot expected,
            InstalledInfo installed,
            boolean requireExactPhase) {
        if (!currentSnapshot.enabled) {
            return false;
        }
        if (currentSnapshot.phase != UpdateCoordinator.Phase.READY
                && currentSnapshot.phase != UpdateCoordinator.Phase.NEED_CONFIRMATION) {
            return false;
        }
        if (requireExactPhase && currentSnapshot.phase != expected.phase) {
            return false;
        }
        return isNewerAvailable(state, installed)
                && state.available.versionCode == expected.availableVersionCode
                && state.available.versionName.equals(expected.availableName)
                && currentSnapshot.availableVersionCode == expected.availableVersionCode
                && currentSnapshot.availableName.equals(expected.availableName);
    }

    private void emitIfActiveGeneration(
            long taskGen, AtomicBoolean cancelled, UpdateCoordinator.Snapshot notify) {
        if (notify == null || (cancelled != null && cancelled.get())) {
            return;
        }
        synchronized (stateLock) {
            if (generation != taskGen
                    || !state.enabled
                    || (cancelled != null && cancelled.get())
                    || currentSnapshot != notify) {
                return;
            }
        }
        listener.onChanged(notify);
    }

    private PersistedState safeLoad() {
        PersistedState loaded = store.load();
        return loaded != null ? loaded : PersistedState.empty();
    }

    private boolean safeCanRequest() {
        try {
            return installer.canRequest();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isSamePending(PendingCommit current, PendingCommit expected) {
        return current != null
                && expected != null
                && current.sessionId == expected.sessionId
                && current.nonce.equals(expected.nonce)
                && current.targetVersionCode == expected.targetVersionCode
                && current.manual == expected.manual
                && current.createdMs == expected.createdMs
                && current.targetVersionName.equals(expected.targetVersionName);
    }

    private static boolean isSamePendingOrBothNull(PendingCommit current, PendingCommit expected) {
        if (current == null && expected == null) {
            return true;
        }
        return isSamePending(current, expected);
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException | RuntimeException ignored) {
            // Best-effort cleanup.
        }
    }
}
