package com.tamako.mizutama.tv.update;

import com.tamako.mizutama.tv.update.UpdateCoordinator.Phase;
import com.tamako.mizutama.tv.update.UpdateScreen.BackAction;
import com.tamako.mizutama.tv.update.UpdateScreen.Model;
import com.tamako.mizutama.tv.update.UpdateScreen.Screen;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UpdateScreenTest {

    @Test
    public void initialOffOpensConfirmAndSupportsSkipAndReopenWithoutLoop() {
        UpdateScreen state = new UpdateScreen();

        Model initial = state.apply(false, Phase.OFF, "1.1", "");
        assertEquals(Screen.CONFIRM, initial.screen);
        assertEquals(BackAction.FINISH, initial.backAction);
        assertTrue(initial.isFooterClose());
        assertFalse(initial.animateRipple);

        // Duplicate OFF notification must keep user on CONFIRM.
        Model dup = state.apply(false, Phase.OFF, "1.1", "");
        assertEquals(initial, dup);

        // "Not Now" moves to OFF screen (preview 3).
        Model off = state.onSkipFromConfirm(false, Phase.OFF, "1.1", "");
        assertEquals(Screen.OFF, off.screen);
        assertEquals("1.1", off.installedVersion);
        assertEquals(BackAction.SHOW_CONFIRM, off.backAction);
        assertFalse(off.isFooterClose());

        // Duplicate OFF keeps OFF screen.
        assertEquals(Screen.OFF, state.apply(false, Phase.OFF, "1.1", "").screen);

        // Back / "Set Up Updates" goes to CONFIRM; Back from CONFIRM finishes.
        Model reopened = state.onOpenConfirmFromOff(false, Phase.OFF, "1.1", "");
        assertEquals(Screen.CONFIRM, reopened.screen);
        assertEquals(BackAction.FINISH, reopened.backAction);
    }

    @Test
    public void enableDisableCycleTransitionsCleanlyAndClearsDeferrals() {
        UpdateScreen state = new UpdateScreen();

        assertEquals(Screen.CONFIRM, state.apply(false, Phase.OFF, "1.1", "").screen);

        Model on = state.apply(true, Phase.IDLE, "1.1", "");
        assertEquals(Screen.ON_IDLE, on.screen);
        assertEquals(BackAction.FINISH, on.backAction);
        assertEquals("1.1", on.installedVersion);

        // Defer READY 1.2 while enabled.
        assertEquals(Screen.READY, state.apply(true, Phase.READY, "1.1", "1.2").screen);
        assertEquals(Screen.ON_DEFERRED_UPDATE, state.onDeferUpdate(true, Phase.READY, "1.1", "1.2").screen);

        // Turning off transitions to OFF (preview 3) and clears deferral state.
        Model off = state.apply(false, Phase.OFF, "1.1", "1.2");
        assertEquals(Screen.OFF, off.screen);
        assertEquals(BackAction.SHOW_CONFIRM, off.backAction);

        // Turning back on must show READY 1.2 fresh (not stale deferral from prior session).
        Model reenabled = state.apply(true, Phase.READY, "1.1", "1.2");
        assertEquals(Screen.READY, reenabled.screen);
    }

    @Test
    public void activeAndStatusPhasesMapCorrectlyAndRippleOnlyWhileBusy() {
        UpdateScreen state = new UpdateScreen();

        Model checking = state.apply(true, Phase.CHECKING, "1.1", "");
        assertEquals(Screen.CHECKING, checking.screen);
        assertTrue(checking.animateRipple);
        assertEquals(BackAction.FINISH, checking.backAction);

        Model current = state.apply(true, Phase.CURRENT, "1.1", "");
        assertEquals(Screen.ON_CURRENT, current.screen);
        assertEquals("1.1", current.installedVersion);
        assertFalse(current.animateRipple);

        Model error = state.apply(true, Phase.ERROR, "1.1", "");
        assertEquals(Screen.ON_ERROR, error.screen);
        assertEquals("1.1", error.installedVersion);
        assertFalse(error.animateRipple);

        Model downloading = state.apply(true, Phase.DOWNLOADING, "1.1", "1.2");
        assertEquals(Screen.DOWNLOADING, downloading.screen);
        assertEquals("1.2", downloading.availableVersion);
        assertTrue(downloading.animateRipple);

        Model installing = state.apply(true, Phase.INSTALLING, "1.1", "1.2");
        assertEquals(Screen.INSTALLING, installing.screen);
        assertFalse(installing.animateRipple);

        // Enabled with momentary OFF phase falls back safely to ON_IDLE.
        assertEquals(Screen.ON_IDLE, state.apply(true, Phase.OFF, "1.1", "").screen);
    }

    @Test
    public void deferredUpdateDoesNotReinterruptSameVersionButAllowsManualReentryAndNewVersion() {
        UpdateScreen state = new UpdateScreen();

        Model ready = state.apply(true, Phase.READY, "1.1", "1.2");
        assertEquals(Screen.READY, ready.screen);
        assertEquals(BackAction.DEFER_UPDATE, ready.backAction);
        assertFalse(ready.isFooterClose());

        Model deferred = state.onDeferUpdate(true, Phase.READY, "1.1", "1.2");
        assertEquals(Screen.ON_DEFERRED_UPDATE, deferred.screen);
        assertEquals("1.2", deferred.availableVersion);
        assertEquals(BackAction.FINISH, deferred.backAction);

        // Same version on READY or NEED_CONFIRMATION must not interrupt again.
        assertEquals(Screen.ON_DEFERRED_UPDATE, state.apply(true, Phase.READY, "1.1", "1.2").screen);
        assertEquals(Screen.ON_DEFERRED_UPDATE, state.apply(true, Phase.NEED_CONFIRMATION, "1.1", "1.2").screen);

        // Manual re-entry reveals confirmation again.
        assertEquals(Screen.NEED_CONFIRMATION, state.onResumeDeferredUpdate(true, Phase.NEED_CONFIRMATION, "1.1", "1.2").screen);

        // Defer again, then a newer version 1.3 must surface immediately.
        assertEquals(Screen.ON_DEFERRED_UPDATE, state.onDeferUpdate(true, Phase.NEED_CONFIRMATION, "1.1", "1.2").screen);
        Model newer = state.apply(true, Phase.READY, "1.1", "1.3");
        assertEquals(Screen.READY, newer.screen);
        assertEquals("1.3", newer.availableVersion);

        // Becoming CURRENT clears deferral so a later version is never suppressed.
        assertEquals(Screen.ON_CURRENT, state.apply(true, Phase.CURRENT, "1.3", "").screen);
    }

    @Test
    public void permissionDeferralAndSettingsOpenFailureWorkCleanly() {
        UpdateScreen state = new UpdateScreen();

        Model needPerm = state.apply(true, Phase.NEED_PERMISSION, "1.1", "1.2");
        assertEquals(Screen.NEED_PERMISSION, needPerm.screen);
        assertEquals(BackAction.DEFER_PERMISSION, needPerm.backAction);
        assertFalse(needPerm.settingsOpenFailed);

        Model failed = state.onSettingsOpenFailed(true, Phase.NEED_PERMISSION, "1.1", "1.2");
        assertEquals(Screen.NEED_PERMISSION, failed.screen);
        assertTrue(failed.settingsOpenFailed);

        Model deferred = state.onDeferPermission(true, Phase.NEED_PERMISSION, "1.1", "1.2");
        assertEquals(Screen.ON_DEFERRED_PERMISSION, deferred.screen);
        assertFalse(deferred.settingsOpenFailed);
        assertEquals(BackAction.FINISH, deferred.backAction);

        // Repeated NEED_PERMISSION stays deferred until user clears deferral or checks again.
        assertEquals(Screen.ON_DEFERRED_PERMISSION, state.apply(true, Phase.NEED_PERMISSION, "1.1", "1.2").screen);

        state.clearDeferredPermission();
        Model reopened = state.apply(true, Phase.NEED_PERMISSION, "1.1", "1.2");
        assertEquals(Screen.NEED_PERMISSION, reopened.screen);
        assertFalse(reopened.settingsOpenFailed);

        // Moving to another phase clears settingsOpenFailed.
        assertTrue(state.onSettingsOpenFailed(true, Phase.NEED_PERMISSION, "1.1", "1.2").settingsOpenFailed);
        assertFalse(state.apply(true, Phase.IDLE, "1.1", "").settingsOpenFailed);
    }

    @Test
    public void actionGuardsPreventDuplicateOperationsAndStaleConfirmations() {
        assertFalse(UpdateScreen.canCheckNow(false, Phase.IDLE));
        assertTrue(UpdateScreen.canCheckNow(true, Phase.IDLE));
        assertTrue(UpdateScreen.canCheckNow(true, Phase.CURRENT));
        assertTrue(UpdateScreen.canCheckNow(true, Phase.ERROR));
        assertTrue(UpdateScreen.canCheckNow(true, Phase.NEED_PERMISSION));
        assertFalse(UpdateScreen.canCheckNow(true, Phase.CHECKING));
        assertFalse(UpdateScreen.canCheckNow(true, Phase.DOWNLOADING));
        assertFalse(UpdateScreen.canCheckNow(true, Phase.INSTALLING));
        assertFalse(UpdateScreen.canCheckNow(true, Phase.READY));
        assertFalse(UpdateScreen.canCheckNow(true, Phase.NEED_CONFIRMATION));

        assertFalse(UpdateScreen.canContinueUpdate(false, Phase.READY));
        assertTrue(UpdateScreen.canContinueUpdate(true, Phase.READY));
        assertTrue(UpdateScreen.canContinueUpdate(true, Phase.NEED_CONFIRMATION));
        assertFalse(UpdateScreen.canContinueUpdate(true, Phase.CHECKING));
        assertFalse(UpdateScreen.canContinueUpdate(true, Phase.DOWNLOADING));
        assertFalse(UpdateScreen.canContinueUpdate(true, Phase.INSTALLING));
        assertFalse(UpdateScreen.canContinueUpdate(true, Phase.IDLE));
        assertFalse(UpdateScreen.canContinueUpdate(true, Phase.NEED_PERMISSION));

        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.CHECKING));
        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.DOWNLOADING));
        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.INSTALLING));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.READY));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.NEED_CONFIRMATION));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(false, Phase.CHECKING));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(false, Phase.DOWNLOADING));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(false, Phase.INSTALLING));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(false, Phase.READY));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.IDLE));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.CURRENT));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.ERROR));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.NEED_PERMISSION));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(true, Phase.OFF));

        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(
                new UpdateCoordinator.Snapshot(true, Phase.CHECKING, "1.1", "1.2", 3)));
        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(
                new UpdateCoordinator.Snapshot(true, Phase.DOWNLOADING, "1.1", "1.2", 3)));
        assertTrue(UpdateScreen.shouldKeepAwaitingConfirmation(
                new UpdateCoordinator.Snapshot(true, Phase.INSTALLING, "1.1", "1.2", 3)));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(
                new UpdateCoordinator.Snapshot(true, Phase.READY, "1.1", "1.3", 4)));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(
                new UpdateCoordinator.Snapshot(true, Phase.NEED_CONFIRMATION, "1.1", "1.2", 3)));
    }

    @Test
    public void safeVersionAndNullSnapshotHandling() {
        assertEquals("1.1", UpdateScreen.safeVersion("1.1"));
        assertEquals("9999.9999.9999", UpdateScreen.safeVersion("9999.9999.9999"));
        assertEquals("", UpdateScreen.safeVersion(null));
        assertEquals("", UpdateScreen.safeVersion(""));
        assertEquals("", UpdateScreen.safeVersion("1.2\n3.4"));
        assertEquals("", UpdateScreen.safeVersion("1.2 <bad>"));
        assertEquals("", UpdateScreen.safeVersion("1234567890123456789012345"));

        UpdateScreen state = new UpdateScreen();
        Model nullModel = state.apply(null);
        assertEquals(Screen.CONFIRM, nullModel.screen);
        assertEquals("", nullModel.installedVersion);
        assertEquals("", nullModel.availableVersion);
        assertFalse(UpdateScreen.canCheckNow(null));
        assertFalse(UpdateScreen.canContinueUpdate(null));
        assertFalse(UpdateScreen.shouldKeepAwaitingConfirmation(null));
    }

    @Test
    public void backActionNeverExceedsTwoStepsToFinish() {
        UpdateScreen state = new UpdateScreen();

        // From initial off: CONFIRM -> FINISH
        assertEquals(BackAction.FINISH, state.apply(false, Phase.OFF, "1.1", "").backAction);

        // From OFF: OFF -> CONFIRM -> FINISH
        Model off = state.onSkipFromConfirm(false, Phase.OFF, "1.1", "");
        assertEquals(BackAction.SHOW_CONFIRM, off.backAction);
        assertEquals(BackAction.FINISH, state.onOpenConfirmFromOff(false, Phase.OFF, "1.1", "").backAction);

        // From READY: READY -> ON_DEFERRED_UPDATE -> FINISH
        Model ready = state.apply(true, Phase.READY, "1.1", "1.2");
        assertEquals(BackAction.DEFER_UPDATE, ready.backAction);
        assertEquals(BackAction.FINISH, state.onDeferUpdate(true, Phase.READY, "1.1", "1.2").backAction);

        // From NEED_PERMISSION: NEED_PERMISSION -> ON_DEFERRED_PERMISSION -> FINISH
        Model perm = state.apply(true, Phase.NEED_PERMISSION, "1.1", "1.2");
        assertEquals(BackAction.DEFER_PERMISSION, perm.backAction);
        assertEquals(BackAction.FINISH, state.onDeferPermission(true, Phase.NEED_PERMISSION, "1.1", "1.2").backAction);
    }
}
