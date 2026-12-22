package com.tamako.mizutama.tv.update;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class UpdateCoordinatorTest {
    private static final String BASE = "https://updates.example.org/mizutama/tv/";
    private static final String STATUS_ACTION = "com.tamako.mizutama.tv.UPDATE_STATUS";
    private static final String SHA_A =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SHA_B =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    private static final String NONCE_1 = "11a2b3c4-22d3-44e5-8f66-5555aa66bb77";
    private static final String NONCE_2 = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static UpdateFeed feed(int versionCode, String versionName) throws IOException {
        return feed(versionCode, versionName, 128L, SHA_A);
    }

    private static UpdateFeed feed(int versionCode, String versionName, long size, String sha256)
            throws IOException {
        String json = "{\"schema\":1,\"packageName\":\"com.tamako.mizutama.tv\","
                + "\"versionCode\":" + versionCode
                + ",\"versionName\":\"" + versionName + "\""
                + ",\"minSdk\":31,\"size\":" + size
                + ",\"sha256\":\"" + sha256 + "\"}\n";
        return UpdateFeed.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private Harness newHarness(String rawBase, Executor executor) {
        return new Harness(rawBase, executor, tempFolder);
    }

    @Test
    public void defaultOffAndInvalidBaseNeverHitNetworkOrSchedule() {
        Harness h = newHarness(BASE, Runnable::run);
        UpdateEngine engine = h.engine();

        assertFalse(engine.snapshot().enabled);
        assertEquals(UpdateCoordinator.Phase.OFF, engine.snapshot().phase);
        assertEquals("1.1", engine.snapshot().installedName);
        assertEquals("", engine.snapshot().availableName);

        engine.checkNow();
        assertFalse(engine.continueUpdate(engine.snapshot()));
        engine.reconcile();
        assertFalse(engine.startJob(new Object(), () -> {}));
        assertEquals(0, h.clientOpenCount.get());
        assertEquals(0, h.scheduleCalls.get());
        assertTrue(h.cancelCalls.get() >= 1);

        Harness invalid = newHarness("http://updates.example.org/mizutama/tv/", Runnable::run);
        UpdateEngine badEngine = invalid.engine();
        assertEquals(UpdateCoordinator.Phase.OFF, badEngine.snapshot().phase);
        badEngine.setEnabled(true);
        assertFalse(badEngine.snapshot().enabled);
        assertEquals(UpdateCoordinator.Phase.ERROR, badEngine.snapshot().phase);
        assertEquals(0, invalid.clientOpenCount.get());
        assertEquals(0, invalid.scheduleCalls.get());
    }

    @Test
    public void enableTracksPermissionAndSchedulerFailureWithoutFakingOff() {
        Harness h = newHarness(BASE, Runnable::run);
        h.canRequest = false;
        UpdateEngine engine = h.engine();

        engine.setEnabled(true);
        assertTrue(engine.snapshot().enabled);
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, engine.snapshot().phase);
        assertEquals(1, h.scheduleCalls.get());
        assertEquals(0, h.clientOpenCount.get());

        // Permission restored -> reconcile transitions to IDLE without network.
        h.canRequest = true;
        engine.reconcile();
        assertEquals(UpdateCoordinator.Phase.IDLE, engine.snapshot().phase);
        assertEquals(0, h.clientOpenCount.get());

        // Scheduler failure keeps enabled=true and exposes ERROR.
        h.scheduleResult = false;
        engine.reconcile();
        assertTrue(engine.snapshot().enabled);
        assertEquals(UpdateCoordinator.Phase.ERROR, engine.snapshot().phase);
    }

    @Test
    public void manualCheckOnlyNeverDownloadsOrInstalls() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        // With permission -> READY, no download/prepare/commit.
        engine.checkNow();
        assertEquals(UpdateCoordinator.Phase.READY, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().availableName);
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());

        // Without permission -> NEED_PERMISSION, still no download/install.
        h.canRequest = false;
        engine.checkNow();
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().availableName);
        assertEquals(0, h.downloadCalls.get());

        // Same version -> CURRENT.
        h.canRequest = true;
        h.nextFeed = feed(2, "1.1");
        engine.checkNow();
        assertEquals(UpdateCoordinator.Phase.CURRENT, engine.snapshot().phase);
        assertEquals("", engine.snapshot().availableName);

        // Network error -> ERROR.
        h.checkError = new IOException("offline");
        engine.checkNow();
        assertEquals(UpdateCoordinator.Phase.ERROR, engine.snapshot().phase);
    }

    @Test
    public void manualContinueUpdateAndPendingUserActionFlow() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        h.confirmResult = true;
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);
        engine.checkNow();

        assertTrue(engine.continueUpdate(engine.snapshot()));
        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.prepareCalls.get());
        assertEquals(Boolean.FALSE, h.lastUnattended.get());
        assertEquals(1, h.commitCalls.get());
        assertTrue(h.lastTempFileWasEmpty.get());
        assertTrue(h.tempFilesDeletedAfterUse());
        assertTrue(h.pendingSavedBeforeCommit.get());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);

        // Manual PENDING_USER_ACTION on main thread with listener returning true waits.
        Object confirmToken = new Object();
        engine.onStatusCallback(
                STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_PENDING_USER_ACTION, confirmToken, true);
        assertEquals(1, h.confirmCalls.get());
        assertEquals(0, h.abandonedSessions.size());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);

        // SUCCESS updates installed info and clears pending/available/deferred.
        h.installed = new UpdateEngine.InstalledInfo(3L, "1.2", 31);
        engine.onStatusCallback(
                STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        assertEquals(UpdateCoordinator.Phase.CURRENT, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().installedName);
        assertEquals("", engine.snapshot().availableName);
        assertNull(h.store.state.pending);
        assertNull(h.store.state.available);
        assertEquals(0, h.store.state.deferredVersionCode);
    }

    @Test
    public void manualPendingUserActionRejectedByUiTransitionsToRecoverableState() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        h.confirmResult = false;
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);
        engine.checkNow();
        assertTrue(engine.continueUpdate(engine.snapshot()));

        engine.onStatusCallback(
                STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_PENDING_USER_ACTION, new Object(), true);
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertEquals(Collections.singletonList(h.nextSessionId), h.abandonedSessions);
        assertNull(h.store.state.pending);
        assertEquals(3, h.store.state.deferredVersionCode);
    }

    @Test
    public void autoJobUsesUnattendedTrueAndSuppressesRepeatedConfirmationForSameVersion() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        AtomicInteger jobFinished = new AtomicInteger();
        assertTrue(engine.startJob(new Object(), jobFinished::incrementAndGet));
        assertEquals(1, jobFinished.get());
        assertEquals(Boolean.TRUE, h.lastUnattended.get());
        assertEquals(1, h.commitCalls.get());

        // Auto PENDING_USER_ACTION must never invoke UI confirmation.
        engine.onStatusCallback(
                STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_PENDING_USER_ACTION, new Object(), true);
        assertEquals(0, h.confirmCalls.get());
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertEquals(Collections.singletonList(h.nextSessionId), h.abandonedSessions);

        // Next auto job seeing the same version 3 must NOT download/commit again.
        AtomicInteger jobFinished2 = new AtomicInteger();
        assertTrue(engine.startJob(new Object(), jobFinished2::incrementAndGet));
        assertEquals(1, jobFinished2.get());
        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);

        // Manual checkNow still reports READY, and continueUpdate uses unattended=false.
        engine.checkNow();
        assertEquals(UpdateCoordinator.Phase.READY, engine.snapshot().phase);
        h.nextNonce = NONCE_2;
        h.nextSessionId = 43;
        assertTrue(engine.continueUpdate(engine.snapshot()));
        assertEquals(Boolean.FALSE, h.lastUnattended.get());
        assertEquals(2, h.commitCalls.get());
    }

    @Test
    public void autoJobTransientDownloadErrorDoesNotDeferButPrepareErrorDefers() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        h.downloadError = new IOException("network drop");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        assertTrue(engine.startJob(new Object(), () -> {}));
        assertEquals(UpdateCoordinator.Phase.ERROR, engine.snapshot().phase);
        assertEquals(0, h.store.state.deferredVersionCode);
        assertTrue(h.tempFilesDeletedAfterUse());

        // Download recovers, prepare fails -> version is deferred to avoid repeated bad APK loops.
        h.downloadError = null;
        h.prepareError = new IOException("signature mismatch");
        assertTrue(engine.startJob(new Object(), () -> {}));
        assertEquals(UpdateCoordinator.Phase.ERROR, engine.snapshot().phase);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertTrue(h.tempFilesDeletedAfterUse());
    }

    @Test
    public void statusCallbackRejectsForgedOrMismatchedIntentsAndHandlesFailures() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);
        assertTrue(engine.startJob(new Object(), () -> {}));

        // Wrong action, wrong nonce, bad UUID, wrong sessionId, missing flags -> all ignored.
        engine.onStatusCallback("wrong.action", true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        engine.onStatusCallback(STATUS_ACTION, true, h.nextSessionId, NONCE_2,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        engine.onStatusCallback(STATUS_ACTION, true, h.nextSessionId, NONCE_1.toUpperCase(Locale.ROOT),
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        engine.onStatusCallback(STATUS_ACTION, true, h.nextSessionId + 1, NONCE_1,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        engine.onStatusCallback(STATUS_ACTION, false, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        engine.onStatusCallback(STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                false, UpdateEngine.STATUS_SUCCESS, null, true);
        assertNotNull(h.store.state.pending);
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);

        // STATUS_FAILURE_ABORTED moves to NEED_CONFIRMATION and defers version.
        engine.onStatusCallback(STATUS_ACTION, true, h.nextSessionId, NONCE_1,
                true, UpdateEngine.STATUS_FAILURE_ABORTED, null, true);
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertNull(h.store.state.pending);

        // Manual non-aborted failure sets ERROR without deferring.
        h.nextNonce = NONCE_2;
        h.nextSessionId = 44;
        assertTrue(engine.continueUpdate(engine.snapshot()));
        engine.onStatusCallback(STATUS_ACTION, true, 44, NONCE_2,
                true, 1, null, true);
        assertEquals(UpdateCoordinator.Phase.ERROR, engine.snapshot().phase);
        assertNull(h.store.state.pending);
    }

    @Test
    public void offThenOnCancelsInFlightCheckAndIgnoresStaleResult() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Harness h = newHarness(BASE, executor);
            h.nextFeed = feed(3, "1.2");
            CountDownLatch checkStarted = new CountDownLatch(1);
            CountDownLatch releaseCheck = new CountDownLatch(1);
            AtomicBoolean clientClosed = new AtomicBoolean(false);
            h.checkHook = () -> {
                checkStarted.countDown();
                try {
                    releaseCheck.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            h.closeHook = () -> {
                clientClosed.set(true);
                releaseCheck.countDown();
            };

            UpdateEngine engine = h.engine();
            engine.setEnabled(true);
            engine.checkNow();
            assertTrue(checkStarted.await(5, TimeUnit.SECONDS));

            engine.setEnabled(false);
            assertTrue(clientClosed.get());
            assertEquals(UpdateCoordinator.Phase.OFF, engine.snapshot().phase);

            // Re-enable immediately; stale check completion must not publish READY.
            h.checkHook = null;
            engine.setEnabled(true);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(UpdateCoordinator.Phase.IDLE, engine.snapshot().phase);
            assertEquals("", engine.snapshot().availableName);
            assertNull(h.store.state.available);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void offDuringPreparePreventsCommitAndAbandonsSession() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Harness h = newHarness(BASE, executor);
            h.nextFeed = feed(3, "1.2");
            CountDownLatch prepareStarted = new CountDownLatch(1);
            CountDownLatch releasePrepare = new CountDownLatch(1);
            h.prepareHook = () -> {
                prepareStarted.countDown();
                try {
                    releasePrepare.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };

            UpdateEngine engine = h.engine();
            engine.setEnabled(true);
            engine.checkNow();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            assertTrue(engine.continueUpdate(engine.snapshot()));
            assertTrue(prepareStarted.await(5, TimeUnit.SECONDS));

            engine.setEnabled(false);
            releasePrepare.countDown();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            assertEquals(0, h.commitCalls.get());
            assertTrue(h.abandonedSessions.contains(h.nextSessionId));
            assertEquals(UpdateCoordinator.Phase.OFF, engine.snapshot().phase);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void singleWorkerSerializationAndStoppedJobNeverFinishesNewJob() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Harness h = newHarness(BASE, executor);
            h.nextFeed = feed(3, "1.2");
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            h.checkHook = () -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            h.closeHook = release::countDown;

            UpdateEngine engine = h.engine();
            engine.setEnabled(true);

            // Manual check blocks job start.
            engine.checkNow();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            AtomicInteger rejectedFinish = new AtomicInteger();
            assertFalse(engine.startJob(new Object(), rejectedFinish::incrementAndGet));
            assertEquals(0, rejectedFinish.get());
            engine.setEnabled(false);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            // Restart with job #1 stopped mid-flight; job #1 must not invoke finisher1 or finisher2.
            CountDownLatch job1Started = new CountDownLatch(1);
            CountDownLatch releaseJob1 = new CountDownLatch(1);
            h.checkHook = () -> {
                job1Started.countDown();
                try {
                    releaseJob1.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            h.closeHook = releaseJob1::countDown;
            engine.setEnabled(true);

            Object token1 = new Object();
            AtomicInteger finisher1 = new AtomicInteger();
            assertTrue(engine.startJob(token1, finisher1::incrementAndGet));
            assertTrue(job1Started.await(5, TimeUnit.SECONDS));

            Object duplicateToken = new Object();
            assertFalse(engine.startJob(duplicateToken, () -> {}));

            engine.stopJob(token1);
            h.checkHook = null;
            h.closeHook = null;
            h.nextFeed = feed(2, "1.1");

            Object token2 = new Object();
            AtomicInteger finisher2 = new AtomicInteger();
            assertTrue(engine.startJob(token2, finisher2::incrementAndGet));
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            assertEquals(0, finisher1.get());
            assertEquals(1, finisher2.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void restartBootAndPackageReplacedNeverStickInInstalling() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        UpdateFeed available = feed(3, "1.2");
        UpdateEngine.PendingCommit pending = new UpdateEngine.PendingCommit(
                99, NONCE_1, 3, "1.2", true, h.nowMs.get());
        h.store.state = new UpdateEngine.PersistedState(true, available, 0, "", pending);

        // Fresh engine with non-expired, non-installed pending restores INSTALLING and blocks duplicates.
        UpdateEngine engine = h.engine();
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);
        assertFalse(engine.startJob(new Object(), () -> {}));
        engine.checkNow();
        assertFalse(engine.continueUpdate(engine.snapshot()));
        assertEquals(0, h.clientOpenCount.get());
        assertEquals(0, h.commitCalls.get());

        // Callback matching restored pending is still accepted.
        h.installed = new UpdateEngine.InstalledInfo(3L, "1.2", 31);
        engine.onStatusCallback(
                STATUS_ACTION, true, 99, NONCE_1,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        assertNull(h.store.state.pending);
        assertEquals(UpdateCoordinator.Phase.CURRENT, engine.snapshot().phase);

        // Stale pending is cleared on reconcile, defers the version, and cleans orphans.
        h.installed = new UpdateEngine.InstalledInfo(2L, "1.1", 31);
        h.orphanKeepArgs.clear();
        h.store.state = new UpdateEngine.PersistedState(true, available, 0, "", pending);
        h.nowMs.addAndGet(UpdateEngine.STALE_PENDING_MS + 1L);
        engine.reconcile();
        assertNull(h.store.state.pending);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertTrue(h.orphanKeepArgs.contains(-1));
        assertEquals(0, h.clientOpenCount.get());

        // BOOT_COMPLETED always clears pending and abandons orphans.
        h.store.state = new UpdateEngine.PersistedState(
                true, available, 0, "",
                new UpdateEngine.PendingCommit(100, NONCE_2, 3, "1.2", false, h.nowMs.get()));
        h.orphanKeepArgs.clear();
        engine.onBootCompleted();
        assertNull(h.store.state.pending);
        assertTrue(h.orphanKeepArgs.contains(-1));
        assertEquals(0, h.clientOpenCount.get());

        // MY_PACKAGE_REPLACED after upgrade clears pending/available/deferred -> CURRENT.
        h.store.state = new UpdateEngine.PersistedState(
                true, available, 3, "",
                new UpdateEngine.PendingCommit(101, NONCE_1, 3, "1.2", true, h.nowMs.get()));
        h.installed = new UpdateEngine.InstalledInfo(3L, "1.2", 31);
        engine.onPackageReplaced();
        assertNull(h.store.state.pending);
        assertNull(h.store.state.available);
        assertEquals(0, h.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.CURRENT, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().installedName);
    }

    @Test
    public void autoJobChecksMetadataWithoutPermissionButNeverDownloadsOrInstalls() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.canRequest = false;
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();

        engine.setEnabled(true);
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, engine.snapshot().phase);
        assertEquals(1, h.scheduleCalls.get());
        assertEquals(0, h.clientOpenCount.get());

        // Newer version discovered without permission -> NEED_PERMISSION, no APK/prepare/commit.
        AtomicInteger jobFinished1 = new AtomicInteger();
        assertTrue(engine.startJob(new Object(), jobFinished1::incrementAndGet));
        assertEquals(1, jobFinished1.get());
        assertEquals(1, h.clientOpenCount.get());
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().availableName);
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());

        // Same version -> CURRENT, still no APK/prepare/commit.
        h.nextFeed = feed(2, "1.1");
        AtomicInteger jobFinished2 = new AtomicInteger();
        assertTrue(engine.startJob(new Object(), jobFinished2::incrementAndGet));
        assertEquals(1, jobFinished2.get());
        assertEquals(UpdateCoordinator.Phase.CURRENT, engine.snapshot().phase);
        assertEquals("", engine.snapshot().availableName);
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());
    }

    @Test
    public void staleAndFuturePendingReleaseWhileAliveAndOnStartJobSuppressesAutoRetry() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        assertTrue(engine.startJob(new Object(), () -> {}));
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);
        assertEquals(1, h.commitCalls.get());

        // Within 10 min, reconcile keeps INSTALLING and preserves the active session.
        h.orphanKeepArgs.clear();
        engine.reconcile();
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);
        assertNotNull(h.store.state.pending);
        assertTrue(h.orphanKeepArgs.contains(h.nextSessionId));
        assertFalse(h.orphanKeepArgs.contains(-1));
        assertFalse(engine.startJob(new Object(), () -> {}));
        assertFalse(engine.continueUpdate(engine.snapshot()));
        assertEquals(1, h.commitCalls.get());

        // Past 10 min while process stays alive -> released, deferred, orphans cleaned.
        h.orphanKeepArgs.clear();
        h.nowMs.addAndGet(UpdateEngine.STALE_PENDING_MS + 1L);
        engine.reconcile();
        assertNull(h.store.state.pending);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertTrue(h.orphanKeepArgs.contains(-1));

        // Next auto job must NOT retry version 3 automatically.
        AtomicInteger jobFinished = new AtomicInteger();
        assertTrue(engine.startJob(new Object(), jobFinished::incrementAndGet));
        assertEquals(1, jobFinished.get());
        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);

        // Explicit manual continueUpdate resumes version 3.
        h.nextNonce = NONCE_2;
        h.nextSessionId = 43;
        assertTrue(engine.continueUpdate(engine.snapshot()));
        assertEquals(Boolean.FALSE, h.lastUnattended.get());
        assertEquals(2, h.commitCalls.get());

        // Fresh engine with future pending started directly via startJob (no reconcile).
        Harness hFuture = newHarness(BASE, Runnable::run);
        UpdateFeed avail = feed(3, "1.2");
        hFuture.nextFeed = avail;
        hFuture.store.state = new UpdateEngine.PersistedState(
                true, avail, 0, "",
                new UpdateEngine.PendingCommit(77, NONCE_1, 3, "1.2", false, hFuture.nowMs.get() + 5_000L));
        UpdateEngine futureEngine = hFuture.engine();
        AtomicInteger futureFinished = new AtomicInteger();
        assertTrue(futureEngine.startJob(new Object(), futureFinished::incrementAndGet));
        assertEquals(1, futureFinished.get());
        assertNull(hFuture.store.state.pending);
        assertEquals(3, hFuture.store.state.deferredVersionCode);
        assertTrue(hFuture.orphanKeepArgs.contains(-1));
        assertEquals(0, hFuture.downloadCalls.get());
        assertEquals(0, hFuture.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, futureEngine.snapshot().phase);

        // Fresh engine with valid pending started directly via startJob stays INSTALLING.
        Harness hFresh = newHarness(BASE, Runnable::run);
        hFresh.store.state = new UpdateEngine.PersistedState(
                true, avail, 0, "",
                new UpdateEngine.PendingCommit(88, NONCE_2, 3, "1.2", false, hFresh.nowMs.get()));
        UpdateEngine freshEngine = hFresh.engine();
        assertEquals(UpdateCoordinator.Phase.INSTALLING, freshEngine.snapshot().phase);
        assertFalse(freshEngine.startJob(new Object(), () -> {}));
        assertEquals(0, hFresh.clientOpenCount.get());
        hFresh.installed = new UpdateEngine.InstalledInfo(3L, "1.2", 31);
        freshEngine.onStatusCallback(
                STATUS_ACTION, true, 88, NONCE_2,
                true, UpdateEngine.STATUS_SUCCESS, null, true);
        assertNull(hFresh.store.state.pending);
        assertEquals(UpdateCoordinator.Phase.CURRENT, freshEngine.snapshot().phase);
    }

    @Test
    public void queuedOrphanCleanupSkipsWhenStateChangesBeforeExecution() throws Exception {
        AtomicBoolean queueMode = new AtomicBoolean(false);
        List<Runnable> queued = new ArrayList<>();
        Executor switchableExecutor = task -> {
            if (queueMode.get()) {
                queued.add(task);
            } else {
                task.run();
            }
        };

        Harness h = newHarness(BASE, switchableExecutor);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        // Queue reconcile cleanup when pending is null (keep = -1).
        queueMode.set(true);
        engine.reconcile();
        assertEquals(1, queued.size());
        Runnable staleReconcileCleanup = queued.remove(0);

        // Before stale cleanup runs, a new session is committed.
        queueMode.set(false);
        assertTrue(engine.startJob(new Object(), () -> {}));
        assertNotNull(h.store.state.pending);
        h.orphanKeepArgs.clear();

        staleReconcileCleanup.run();
        assertTrue(h.orphanKeepArgs.isEmpty());

        // Queue disable cleanup, then re-enable before it runs -> must not abandon anything.
        queueMode.set(true);
        engine.setEnabled(false);
        assertEquals(1, queued.size());
        Runnable staleDisableCleanup = queued.remove(0);
        queueMode.set(false);
        engine.setEnabled(true);
        h.abandonedSessions.clear();
        h.orphanKeepArgs.clear();

        staleDisableCleanup.run();
        assertTrue(h.abandonedSessions.isEmpty());
        assertTrue(h.orphanKeepArgs.isEmpty());
    }

    @Test
    public void manualContinueUpdateRechecksLatestBeforeDownload() throws Exception {
        // Withdrawn / already installed version -> CURRENT.
        Harness hWithdrawn = newHarness(BASE, Runnable::run);
        hWithdrawn.nextFeed = feed(3, "1.2");
        UpdateEngine withdrawnEngine = hWithdrawn.engine();
        withdrawnEngine.setEnabled(true);
        withdrawnEngine.checkNow();
        hWithdrawn.nextFeed = feed(2, "1.1");
        assertTrue(withdrawnEngine.continueUpdate(withdrawnEngine.snapshot()));
        assertEquals(UpdateCoordinator.Phase.CURRENT, withdrawnEngine.snapshot().phase);
        assertEquals("", withdrawnEngine.snapshot().availableName);
        assertEquals(0, hWithdrawn.downloadCalls.get());
        assertEquals(0, hWithdrawn.prepareCalls.get());
        assertEquals(0, hWithdrawn.commitCalls.get());

        // Downgrade below installed -> CURRENT.
        Harness hDowngrade = newHarness(BASE, Runnable::run);
        hDowngrade.nextFeed = feed(3, "1.2");
        UpdateEngine downgradeEngine = hDowngrade.engine();
        downgradeEngine.setEnabled(true);
        downgradeEngine.checkNow();
        hDowngrade.nextFeed = feed(1, "1.0");
        assertTrue(downgradeEngine.continueUpdate(downgradeEngine.snapshot()));
        assertEquals(UpdateCoordinator.Phase.CURRENT, downgradeEngine.snapshot().phase);
        assertEquals(0, hDowngrade.downloadCalls.get());
        assertEquals(0, hDowngrade.commitCalls.get());

        // Different newer version -> READY for re-confirmation, no auto install.
        Harness hNewer = newHarness(BASE, Runnable::run);
        hNewer.nextFeed = feed(3, "1.2");
        UpdateEngine newerEngine = hNewer.engine();
        newerEngine.setEnabled(true);
        newerEngine.checkNow();
        hNewer.nextFeed = feed(4, "1.3");
        assertTrue(newerEngine.continueUpdate(newerEngine.snapshot()));
        assertEquals(UpdateCoordinator.Phase.READY, newerEngine.snapshot().phase);
        assertEquals("1.3", newerEngine.snapshot().availableName);
        assertEquals(0, hNewer.downloadCalls.get());
        assertEquals(0, hNewer.commitCalls.get());

        // Same versionCode with different sha256, versionName, or size -> ERROR.
        UpdateFeed[] mismatches = new UpdateFeed[] {
                feed(3, "1.2", 128L, SHA_B),
                feed(3, "1.2.1", 128L, SHA_A),
                feed(3, "1.2", 256L, SHA_A)
        };
        for (UpdateFeed mismatch : mismatches) {
            Harness hm = newHarness(BASE, Runnable::run);
            hm.nextFeed = feed(3, "1.2");
            UpdateEngine me = hm.engine();
            me.setEnabled(true);
            me.checkNow();
            hm.nextFeed = mismatch;
            assertTrue(me.continueUpdate(me.snapshot()));
            assertEquals(UpdateCoordinator.Phase.ERROR, me.snapshot().phase);
            assertEquals(0, hm.downloadCalls.get());
            assertEquals(0, hm.prepareCalls.get());
            assertEquals(0, hm.commitCalls.get());
        }

        // Network failure during re-check -> ERROR.
        Harness hErr = newHarness(BASE, Runnable::run);
        hErr.nextFeed = feed(3, "1.2");
        UpdateEngine errEngine = hErr.engine();
        errEngine.setEnabled(true);
        errEngine.checkNow();
        hErr.checkError = new IOException("offline");
        assertTrue(errEngine.continueUpdate(errEngine.snapshot()));
        assertEquals(UpdateCoordinator.Phase.ERROR, errEngine.snapshot().phase);
        assertEquals(0, hErr.downloadCalls.get());
        assertEquals(0, hErr.commitCalls.get());

        // Matching feed reuses the single opened client for check + download.
        Harness hOk = newHarness(BASE, Runnable::run);
        hOk.nextFeed = feed(3, "1.2");
        UpdateEngine okEngine = hOk.engine();
        okEngine.setEnabled(true);
        okEngine.checkNow();
        int opensBefore = hOk.clientOpenCount.get();
        int checksBefore = hOk.checkCalls.get();
        assertTrue(okEngine.continueUpdate(okEngine.snapshot()));
        assertEquals(opensBefore + 1, hOk.clientOpenCount.get());
        assertEquals(checksBefore + 1, hOk.checkCalls.get());
        assertEquals(1, hOk.downloadCalls.get());
        assertEquals(Boolean.FALSE, hOk.lastUnattended.get());
        assertEquals(1, hOk.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, okEngine.snapshot().phase);
    }

    @Test
    public void offDuringManualContinueRecheckStopsWithoutDownloadOrStaleEmit() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Harness h = newHarness(BASE, executor);
            h.nextFeed = feed(3, "1.2");
            UpdateEngine engine = h.engine();
            engine.setEnabled(true);
            engine.checkNow();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            CountDownLatch checkStarted = new CountDownLatch(1);
            CountDownLatch releaseCheck = new CountDownLatch(1);
            AtomicBoolean clientClosed = new AtomicBoolean(false);
            h.checkHook = () -> {
                checkStarted.countDown();
                try {
                    releaseCheck.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            h.closeHook = () -> {
                clientClosed.set(true);
                releaseCheck.countDown();
            };

            h.snapshots.clear();
            assertTrue(engine.continueUpdate(engine.snapshot()));
            assertTrue(checkStarted.await(5, TimeUnit.SECONDS));

            engine.setEnabled(false);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);

            assertTrue(clientClosed.get());
            assertEquals(0, h.downloadCalls.get());
            assertEquals(0, h.prepareCalls.get());
            assertEquals(0, h.commitCalls.get());
            assertEquals(UpdateCoordinator.Phase.OFF, engine.snapshot().phase);

            int offIndex = -1;
            for (int i = 0; i < h.snapshots.size(); i++) {
                UpdateCoordinator.Snapshot snap = h.snapshots.get(i);
                if (i > 0) {
                    UpdateCoordinator.Snapshot prev = h.snapshots.get(i - 1);
                    assertFalse(prev.enabled == snap.enabled
                            && prev.phase == snap.phase
                            && prev.installedName.equals(snap.installedName)
                            && prev.availableName.equals(snap.availableName));
                }
                if (snap.phase == UpdateCoordinator.Phase.OFF) {
                    offIndex = i;
                }
            }
            assertTrue(offIndex >= 0);
            assertEquals(h.snapshots.size() - 1, offIndex);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void deferUpdatePersistsAcrossRestartBlocksAutoJobAllowsManualAndNewVersion() throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);
        engine.checkNow();

        UpdateCoordinator.Snapshot shown = engine.snapshot();
        assertEquals(UpdateCoordinator.Phase.READY, shown.phase);
        assertEquals(3, shown.availableVersionCode);
        assertTrue(engine.deferUpdate(shown));
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertEquals("1.2", engine.snapshot().availableName);
        assertEquals(3, h.store.state.deferredVersionCode);
        assertNotNull(h.store.state.available);
        assertEquals(3, h.store.state.available.versionCode);

        // Simulate process restart with the same persisted store.
        UpdateEngine restored = h.engine();
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, restored.snapshot().phase);
        assertEquals("1.2", restored.snapshot().availableName);
        assertEquals(3, restored.snapshot().availableVersionCode);

        // Next periodic job seeing the same version must NOT download/prepare/commit.
        AtomicInteger jobFinished = new AtomicInteger();
        assertTrue(restored.startJob(new Object(), jobFinished::incrementAndGet));
        assertEquals(1, jobFinished.get());
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, restored.snapshot().phase);

        // Manual continueUpdate re-verifies and proceeds for the deferred version.
        assertTrue(restored.continueUpdate(restored.snapshot()));
        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.prepareCalls.get());
        assertEquals(Boolean.FALSE, h.lastUnattended.get());
        assertEquals(1, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, restored.snapshot().phase);

        // A newer versionCode after restart is processed automatically as usual.
        Harness hNewer = newHarness(BASE, Runnable::run);
        hNewer.nextFeed = feed(3, "1.2");
        UpdateEngine engineNewer = hNewer.engine();
        engineNewer.setEnabled(true);
        engineNewer.checkNow();
        assertTrue(engineNewer.deferUpdate(engineNewer.snapshot()));

        UpdateEngine restoredNewer = hNewer.engine();
        hNewer.nextFeed = feed(4, "1.3");
        AtomicInteger newerJobFinished = new AtomicInteger();
        assertTrue(restoredNewer.startJob(new Object(), newerJobFinished::incrementAndGet));
        assertEquals(1, newerJobFinished.get());
        assertEquals(1, hNewer.downloadCalls.get());
        assertEquals(1, hNewer.prepareCalls.get());
        assertEquals(Boolean.TRUE, hNewer.lastUnattended.get());
        assertEquals(1, hNewer.commitCalls.get());
        assertEquals(0, hNewer.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.INSTALLING, restoredNewer.snapshot().phase);
        assertEquals("1.3", restoredNewer.snapshot().availableName);
    }

    @Test
    public void deferUpdateRejectsStaleTargetOffPendingBusyAndHandlesSaveFailure() throws Exception {
        // Off state rejects without modifying store.
        Harness hOff = newHarness(BASE, Runnable::run);
        UpdateEngine offEngine = hOff.engine();
        assertFalse(offEngine.deferUpdate(null));
        assertFalse(offEngine.deferUpdate(new UpdateCoordinator.Snapshot(
                false, UpdateCoordinator.Phase.OFF, "1.1", "1.2", 3)));
        assertFalse(offEngine.deferUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2", 3)));
        assertFalse(offEngine.snapshot().enabled);
        assertEquals(0, hOff.store.state.deferredVersionCode);

        // Invalid / mismatched snapshots (including missing versionCode and same name with newer code).
        Harness hMismatch = newHarness(BASE, Runnable::run);
        hMismatch.nextFeed = feed(3, "1.2");
        UpdateEngine mismatchEngine = hMismatch.engine();
        mismatchEngine.setEnabled(true);
        mismatchEngine.checkNow();
        UpdateCoordinator.Snapshot shownV3 = mismatchEngine.snapshot();

        assertFalse(mismatchEngine.deferUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2")));
        assertFalse(mismatchEngine.deferUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.CHECKING, "1.1", "1.2", 3)));
        assertEquals(0, hMismatch.store.state.deferredVersionCode);

        // Newer versionCode with identical versionName must not be deferred by old snapshot.
        hMismatch.nextFeed = feed(4, "1.2");
        mismatchEngine.checkNow();
        assertEquals(4, mismatchEngine.snapshot().availableVersionCode);
        assertFalse(mismatchEngine.deferUpdate(shownV3));
        assertEquals(0, hMismatch.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.READY, mismatchEngine.snapshot().phase);
        assertEquals(4, mismatchEngine.snapshot().availableVersionCode);

        // Pending commit rejects without mutating pending or deferredVersionCode.
        hMismatch.nextFeed = feed(4, "1.2");
        assertTrue(mismatchEngine.continueUpdate(mismatchEngine.snapshot()));
        assertNotNull(hMismatch.store.state.pending);
        assertEquals(UpdateCoordinator.Phase.INSTALLING, mismatchEngine.snapshot().phase);
        assertFalse(mismatchEngine.deferUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2", 4)));
        assertNotNull(hMismatch.store.state.pending);
        assertEquals(0, hMismatch.store.state.deferredVersionCode);
        assertEquals(UpdateCoordinator.Phase.INSTALLING, mismatchEngine.snapshot().phase);

        // Save failure reports ERROR and does not fake deferral.
        Harness hFail = newHarness(BASE, Runnable::run);
        hFail.nextFeed = feed(3, "1.2");
        UpdateEngine failEngine = hFail.engine();
        failEngine.setEnabled(true);
        failEngine.checkNow();
        UpdateCoordinator.Snapshot failShown = failEngine.snapshot();
        hFail.store.saveResult = false;
        assertFalse(failEngine.deferUpdate(failShown));
        assertEquals(UpdateCoordinator.Phase.ERROR, failEngine.snapshot().phase);
        assertEquals(0, hFail.store.state.deferredVersionCode);

        // Busy task rejects deferral while check is active.
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Harness hBusy = newHarness(BASE, executor);
            hBusy.nextFeed = feed(3, "1.2");
            UpdateEngine busyEngine = hBusy.engine();
            busyEngine.setEnabled(true);
            busyEngine.checkNow();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            UpdateCoordinator.Snapshot busyShown = busyEngine.snapshot();

            CountDownLatch checkStarted = new CountDownLatch(1);
            CountDownLatch releaseCheck = new CountDownLatch(1);
            hBusy.checkHook = () -> {
                checkStarted.countDown();
                try {
                    releaseCheck.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            busyEngine.checkNow();
            assertTrue(checkStarted.await(5, TimeUnit.SECONDS));
            assertFalse(busyEngine.deferUpdate(busyShown));
            assertEquals(0, hBusy.store.state.deferredVersionCode);
            releaseCheck.countDown();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void queuedManualContinuePermissionLossEmitsNeedPermissionOnceAndResumesAfterRestore()
            throws Exception {
        List<Runnable> queued = new ArrayList<>();
        Harness h = newHarness(BASE, queued::add);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();
        engine.setEnabled(true);

        engine.checkNow();
        assertEquals(1, queued.size());
        queued.remove(0).run();
        UpdateCoordinator.Snapshot ready = engine.snapshot();
        assertEquals(UpdateCoordinator.Phase.READY, ready.phase);
        assertEquals(3, ready.availableVersionCode);

        h.snapshots.clear();
        assertTrue(engine.continueUpdate(ready));
        assertEquals(UpdateCoordinator.Phase.CHECKING, engine.snapshot().phase);
        assertEquals(1, queued.size());

        // Lose permission after worker is queued but before it runs.
        h.canRequest = false;
        queued.remove(0).run();

        int needPermCount = 0;
        for (UpdateCoordinator.Snapshot snap : h.snapshots) {
            if (snap.phase == UpdateCoordinator.Phase.NEED_PERMISSION) {
                needPermCount++;
            }
        }
        assertEquals(1, needPermCount);
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, engine.snapshot().phase);
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());
        assertEquals(h.clientOpenCount.get(), h.closedClientCount.get());

        // Restore permission -> reconcile -> READY -> manual continue resumes cleanly.
        h.canRequest = true;
        engine.reconcile();
        assertEquals(1, queued.size());
        queued.remove(0).run();
        assertTrue(queued.isEmpty());
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        UpdateCoordinator.Snapshot restoredReady = engine.snapshot();
        assertEquals(UpdateCoordinator.Phase.READY, restoredReady.phase);
        assertTrue(engine.continueUpdate(restoredReady));
        assertEquals(1, queued.size());
        queued.remove(0).run();

        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.prepareCalls.get());
        assertEquals(1, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);
        assertEquals(h.clientOpenCount.get(), h.closedClientCount.get());
    }

    @Test
    public void manualContinueHandoffEarlyReturnsEmitOnceAndCancelClosesClient() throws Exception {
        // (a) Permission lost right after handoff in runDownloadPrepareCommitTask.
        Harness hPerm = newHarness(BASE, Runnable::run);
        hPerm.nextFeed = feed(3, "1.2");
        UpdateEngine permEngine = hPerm.engine();
        permEngine.setEnabled(true);
        permEngine.checkNow();
        assertEquals(UpdateCoordinator.Phase.READY, permEngine.snapshot().phase);

        hPerm.snapshots.clear();
        AtomicInteger permCalls = new AtomicInteger();
        hPerm.canRequestHook = () -> {
            if (permCalls.incrementAndGet() == 4) {
                hPerm.canRequest = false;
            }
        };
        assertTrue(permEngine.continueUpdate(permEngine.snapshot()));
        hPerm.canRequestHook = null;

        int needPermCount = 0;
        for (UpdateCoordinator.Snapshot snap : hPerm.snapshots) {
            if (snap.phase == UpdateCoordinator.Phase.NEED_PERMISSION) {
                needPermCount++;
            }
        }
        assertEquals(1, needPermCount);
        assertEquals(UpdateCoordinator.Phase.NEED_PERMISSION, permEngine.snapshot().phase);
        assertEquals(0, hPerm.downloadCalls.get());
        assertEquals(0, hPerm.prepareCalls.get());
        assertEquals(0, hPerm.commitCalls.get());
        assertEquals(hPerm.clientOpenCount.get(), hPerm.closedClientCount.get());

        // Task slot was released so restoring permission allows checking again.
        hPerm.canRequest = true;
        int checksBefore = hPerm.checkCalls.get();
        permEngine.checkNow();
        assertEquals(checksBefore + 1, hPerm.checkCalls.get());
        assertEquals(UpdateCoordinator.Phase.READY, permEngine.snapshot().phase);

        // (b) Already current right after handoff in runDownloadPrepareCommitTask.
        Harness hCurr = newHarness(BASE, Runnable::run);
        hCurr.nextFeed = feed(3, "1.2");
        UpdateEngine currEngine = hCurr.engine();
        currEngine.setEnabled(true);
        currEngine.checkNow();
        assertEquals(UpdateCoordinator.Phase.READY, currEngine.snapshot().phase);

        hCurr.snapshots.clear();
        AtomicInteger installedCalls = new AtomicInteger();
        hCurr.installedHook = () -> {
            if (installedCalls.incrementAndGet() == 3) {
                hCurr.installed = new UpdateEngine.InstalledInfo(3L, "1.2", 31);
            }
        };
        assertTrue(currEngine.continueUpdate(currEngine.snapshot()));
        hCurr.installedHook = null;

        int currentCount = 0;
        for (UpdateCoordinator.Snapshot snap : hCurr.snapshots) {
            if (snap.phase == UpdateCoordinator.Phase.CURRENT) {
                currentCount++;
            }
        }
        assertEquals(1, currentCount);
        assertEquals(UpdateCoordinator.Phase.CURRENT, currEngine.snapshot().phase);
        assertEquals(0, hCurr.downloadCalls.get());
        assertEquals(0, hCurr.prepareCalls.get());
        assertEquals(0, hCurr.commitCalls.get());
        assertEquals(hCurr.clientOpenCount.get(), hCurr.closedClientCount.get());

        // (c) Cancelled right after handoff closes active client without download or stale emit.
        Harness hCancel = newHarness(BASE, Runnable::run);
        hCancel.nextFeed = feed(3, "1.2");
        UpdateEngine cancelEngine = hCancel.engine();
        cancelEngine.setEnabled(true);
        cancelEngine.checkNow();
        assertEquals(UpdateCoordinator.Phase.READY, cancelEngine.snapshot().phase);

        hCancel.snapshots.clear();
        AtomicInteger cancelPermCalls = new AtomicInteger();
        hCancel.canRequestHook = () -> {
            if (cancelPermCalls.incrementAndGet() == 4) {
                cancelEngine.setEnabled(false);
            }
        };
        assertTrue(cancelEngine.continueUpdate(cancelEngine.snapshot()));
        hCancel.canRequestHook = null;

        assertEquals(UpdateCoordinator.Phase.OFF, cancelEngine.snapshot().phase);
        assertEquals(0, hCancel.downloadCalls.get());
        assertEquals(0, hCancel.prepareCalls.get());
        assertEquals(0, hCancel.commitCalls.get());
        assertEquals(hCancel.clientOpenCount.get(), hCancel.closedClientCount.get());
        assertFalse(hCancel.snapshots.isEmpty());
        assertEquals(
                UpdateCoordinator.Phase.OFF,
                hCancel.snapshots.get(hCancel.snapshots.size() - 1).phase);
    }

    @Test
    public void continueUpdateRejectsMismatchedCodeWithSameNameAndNonCheckedTargets()
            throws Exception {
        Harness h = newHarness(BASE, Runnable::run);
        h.nextFeed = feed(3, "1.2");
        UpdateEngine engine = h.engine();

        // Off / null / non-checked phases / missing versionCode are all rejected.
        assertFalse(engine.continueUpdate(null));
        assertFalse(engine.continueUpdate(new UpdateCoordinator.Snapshot(
                false, UpdateCoordinator.Phase.OFF, "1.1", "1.2", 3)));
        assertFalse(engine.continueUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2", 3)));
        assertEquals(0, h.clientOpenCount.get());

        engine.setEnabled(true);
        engine.checkNow();
        UpdateCoordinator.Snapshot shownV3 = engine.snapshot();
        assertEquals(UpdateCoordinator.Phase.READY, shownV3.phase);
        assertEquals(3, shownV3.availableVersionCode);

        UpdateCoordinator.Phase[] nonChecked = new UpdateCoordinator.Phase[] {
                UpdateCoordinator.Phase.OFF,
                UpdateCoordinator.Phase.IDLE,
                UpdateCoordinator.Phase.CHECKING,
                UpdateCoordinator.Phase.CURRENT,
                UpdateCoordinator.Phase.DOWNLOADING,
                UpdateCoordinator.Phase.INSTALLING,
                UpdateCoordinator.Phase.NEED_PERMISSION,
                UpdateCoordinator.Phase.ERROR
        };
        for (UpdateCoordinator.Phase phase : nonChecked) {
            assertFalse(engine.continueUpdate(new UpdateCoordinator.Snapshot(
                    true, phase, "1.1", "1.2", 3)));
        }
        assertFalse(engine.continueUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2")));
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.commitCalls.get());

        // Newer versionCode with the exact same versionName must NOT be approved by old snapshot.
        h.nextFeed = feed(4, "1.2");
        engine.checkNow();
        assertEquals(4, engine.snapshot().availableVersionCode);
        assertEquals("1.2", engine.snapshot().availableName);
        assertFalse(engine.continueUpdate(shownV3));
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.prepareCalls.get());
        assertEquals(0, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.READY, engine.snapshot().phase);
        assertEquals(4, engine.snapshot().availableVersionCode);

        // Exact phase mismatch (READY snapshot vs NEED_CONFIRMATION state) is rejected.
        assertTrue(engine.deferUpdate(engine.snapshot()));
        assertEquals(UpdateCoordinator.Phase.NEED_CONFIRMATION, engine.snapshot().phase);
        assertFalse(engine.continueUpdate(new UpdateCoordinator.Snapshot(
                true, UpdateCoordinator.Phase.READY, "1.1", "1.2", 4)));
        assertEquals(0, h.downloadCalls.get());
        assertEquals(0, h.commitCalls.get());

        // Matching displayed snapshot proceeds cleanly.
        assertTrue(engine.continueUpdate(engine.snapshot()));
        assertEquals(1, h.downloadCalls.get());
        assertEquals(1, h.prepareCalls.get());
        assertEquals(1, h.commitCalls.get());
        assertEquals(UpdateCoordinator.Phase.INSTALLING, engine.snapshot().phase);
    }

    @Test
    public void pureValidationHelpersMatchContract() {
        assertTrue(UpdateEngine.isValidUuidNonce(NONCE_1));
        assertFalse(UpdateEngine.isValidUuidNonce(null));
        assertFalse(UpdateEngine.isValidUuidNonce("not-a-uuid"));
        assertFalse(UpdateEngine.isValidUuidNonce(NONCE_1.toUpperCase(Locale.ROOT)));

        assertNotNull(UpdateEngine.rebuildFeed(3, "1.2", 128L, SHA_A));
        assertNull(UpdateEngine.rebuildFeed(0, "1.2", 128L, SHA_A));
        assertNull(UpdateEngine.rebuildFeed(3, "bad", 128L, SHA_A));
        assertNull(UpdateEngine.rebuildFeed(3, "1.2", 0L, SHA_A));
        assertNull(UpdateEngine.rebuildFeed(3, "1.2", 128L, SHA_A.toUpperCase()));

        assertTrue(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, true,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID + 1, true, true,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, false, true,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, false,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, true,
                UpdateEngine.JOB_INTERVAL_MS - 1L, 1, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, true,
                UpdateEngine.JOB_INTERVAL_MS, 0, 1, true, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, true,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, false, true));
        assertFalse(UpdateEngine.isSameJobSpec(
                true, UpdateEngine.JOB_ID, true, true,
                UpdateEngine.JOB_INTERVAL_MS, 1, 1, true, false));

        UpdateCoordinator.Snapshot snap =
                new UpdateCoordinator.Snapshot(true, null, null, null);
        assertEquals(UpdateCoordinator.Phase.OFF, snap.phase);
        assertEquals("", snap.installedName);
        assertEquals("", snap.availableName);
    }

    private static final class MemoryStore implements UpdateEngine.Store {
        volatile UpdateEngine.PersistedState state = UpdateEngine.PersistedState.empty();
        volatile boolean saveResult = true;

        @Override
        public UpdateEngine.PersistedState load() {
            return state;
        }

        @Override
        public boolean save(UpdateEngine.PersistedState next) {
            if (!saveResult) {
                return false;
            }
            state = next != null ? next : UpdateEngine.PersistedState.empty();
            return true;
        }
    }

    private static final class Harness {
        final String rawBase;
        final Executor executor;
        final TemporaryFolder tempFolder;
        final MemoryStore store = new MemoryStore();
        final AtomicLong nowMs = new AtomicLong(1_000_000L);
        final AtomicInteger scheduleCalls = new AtomicInteger();
        final AtomicInteger cancelCalls = new AtomicInteger();
        final AtomicInteger clientOpenCount = new AtomicInteger();
        final AtomicInteger closedClientCount = new AtomicInteger();
        final AtomicInteger checkCalls = new AtomicInteger();
        final AtomicInteger downloadCalls = new AtomicInteger();
        final AtomicInteger prepareCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicInteger confirmCalls = new AtomicInteger();
        final AtomicBoolean lastUnattended = new AtomicBoolean();
        final AtomicBoolean lastTempFileWasEmpty = new AtomicBoolean();
        final AtomicBoolean pendingSavedBeforeCommit = new AtomicBoolean();
        final List<Integer> abandonedSessions = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> orphanKeepArgs = Collections.synchronizedList(new ArrayList<>());
        final List<File> createdTempFiles = Collections.synchronizedList(new ArrayList<>());
        final List<UpdateCoordinator.Snapshot> snapshots = Collections.synchronizedList(new ArrayList<>());

        volatile UpdateEngine.InstalledInfo installed = new UpdateEngine.InstalledInfo(2L, "1.1", 31);
        volatile boolean canRequest = true;
        volatile boolean scheduleResult = true;
        volatile UpdateFeed nextFeed;
        volatile IOException checkError;
        volatile IOException downloadError;
        volatile IOException prepareError;
        volatile int nextSessionId = 42;
        volatile String nextNonce = NONCE_1;
        volatile boolean confirmResult;
        volatile Runnable checkHook;
        volatile Runnable closeHook;
        volatile Runnable prepareHook;
        volatile Runnable canRequestHook;
        volatile Runnable installedHook;

        Harness(String rawBase, Executor executor, TemporaryFolder tempFolder) {
            this.rawBase = rawBase;
            this.executor = executor;
            this.tempFolder = tempFolder;
        }

        UpdateEngine engine() {
            return new UpdateEngine(
                    rawBase,
                    store,
                    new UpdateEngine.Scheduler() {
                        @Override
                        public boolean ensureScheduled() {
                            scheduleCalls.incrementAndGet();
                            return scheduleResult;
                        }

                        @Override
                        public void cancel() {
                            cancelCalls.incrementAndGet();
                        }
                    },
                    base -> {
                        clientOpenCount.incrementAndGet();
                        AtomicBoolean closed = new AtomicBoolean(false);
                        return new UpdateEngine.ClientPort() {
                            @Override
                            public UpdateFeed check() throws IOException {
                                checkCalls.incrementAndGet();
                                Runnable hook = checkHook;
                                if (hook != null) {
                                    hook.run();
                                }
                                if (checkError != null) {
                                    throw checkError;
                                }
                                return nextFeed;
                            }

                            @Override
                            public void download(UpdateFeed feed, File target) throws IOException {
                                downloadCalls.incrementAndGet();
                                lastTempFileWasEmpty.set(target.exists() && target.length() == 0L);
                                if (downloadError != null) {
                                    throw downloadError;
                                }
                                Files.write(target.toPath(), "apk".getBytes(StandardCharsets.UTF_8));
                            }

                            @Override
                            public void close() {
                                if (closed.compareAndSet(false, true)) {
                                    closedClientCount.incrementAndGet();
                                }
                                Runnable hook = closeHook;
                                if (hook != null) {
                                    hook.run();
                                }
                            }
                        };
                    },
                    new UpdateEngine.InstallerPort() {
                        @Override
                        public boolean canRequest() {
                            Runnable hook = canRequestHook;
                            if (hook != null) {
                                hook.run();
                            }
                            return canRequest;
                        }

                        @Override
                        public int prepare(
                                UpdateFeed feed,
                                File file,
                                String expectedBase,
                                boolean unattended,
                                AtomicBoolean cancelled) throws IOException {
                            prepareCalls.incrementAndGet();
                            lastUnattended.set(unattended);
                            Runnable hook = prepareHook;
                            if (hook != null) {
                                hook.run();
                            }
                            if (prepareError != null) {
                                throw prepareError;
                            }
                            return nextSessionId;
                        }

                        @Override
                        public void commit(int sessionId, String nonce) {
                            commitCalls.incrementAndGet();
                            pendingSavedBeforeCommit.set(
                                    store.state.pending != null
                                            && store.state.pending.sessionId == sessionId
                                            && nonce.equals(store.state.pending.nonce));
                        }

                        @Override
                        public void abandon(int sessionId) {
                            abandonedSessions.add(sessionId);
                        }

                        @Override
                        public void abandonOrphans(int keepSessionId) {
                            orphanKeepArgs.add(keepSessionId);
                        }

                        @Override
                        public String expectedStatusAction() {
                            return STATUS_ACTION;
                        }
                    },
                    () -> {
                        Runnable hook = installedHook;
                        if (hook != null) {
                            hook.run();
                        }
                        return installed;
                    },
                    new UpdateEngine.CachePort() {
                        @Override
                        public File createEmptyTempFile() throws IOException {
                            File file = tempFolder.newFile("apk-" + createdTempFiles.size() + ".tmp");
                            createdTempFiles.add(file);
                            return file;
                        }

                        @Override
                        public void deleteTempFile(File file) {
                            if (file != null) {
                                file.delete();
                            }
                        }

                        @Override
                        public void cleanupStaleTempFiles() {
                        }
                    },
                    executor,
                    nowMs::get,
                    () -> nextNonce,
                    new UpdateEngine.ListenerPort() {
                        @Override
                        public void onChanged(UpdateCoordinator.Snapshot snapshot) {
                            snapshots.add(snapshot);
                        }

                        @Override
                        public boolean onConfirm(Object sanitizedIntent) {
                            confirmCalls.incrementAndGet();
                            return confirmResult;
                        }
                    });
        }

        boolean tempFilesDeletedAfterUse() {
            for (File file : createdTempFiles) {
                if (file.exists()) {
                    return false;
                }
            }
            return !createdTempFiles.isEmpty();
        }
    }
}
