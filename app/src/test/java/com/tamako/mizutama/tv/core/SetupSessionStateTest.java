package com.tamako.mizutama.tv.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SetupSessionStateTest {

    @Test
    public void rejectsStaleScanGenerationCallbacks() {
        SetupSessionState state = new SetupSessionState();
        long gen1 = state.beginScan();
        assertTrue(state.isScanGenerationCurrent(gen1));
        assertTrue(state.shouldAnimateRipple());

        state.stopScanManually();
        assertFalse(state.isScanGenerationCurrent(gen1));
        assertFalse(state.finishScan(gen1, true));

        long gen2 = state.beginScan();
        assertFalse(state.isScanGenerationCurrent(gen1));
        assertTrue(state.isScanGenerationCurrent(gen2));
        assertTrue(state.finishScan(gen2, true));
        assertEquals(SetupScreen.PICK_PRIMARY, state.getScreen());
    }

    @Test
    public void validatesBondGenerationAddressAndOsBondState() {
        SetupSessionState state = new SetupSessionState();
        long gen = state.beginBond("aa:bb:cc:dd:ee:11");
        assertEquals(SetupScreen.PAIRING, state.getScreen());
        assertTrue(state.shouldAnimateRipple());

        // Wrong device address ignored
        assertEquals(
                SetupSessionState.BondEventResult.IGNORED,
                state.handleBondStateChanged(gen, "aa:bb:cc:dd:ee:22", SetupSessionState.BOND_BONDED)
        );
        // Stale generation ignored
        assertEquals(
                SetupSessionState.BondEventResult.IGNORED,
                state.handleBondStateChanged(gen - 1, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_BONDED)
        );
        // Still bonding keeps waiting
        assertEquals(
                SetupSessionState.BondEventResult.STILL_BONDING,
                state.handleBondStateChanged(gen, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_BONDING)
        );
        assertTrue(state.isBonding());
        // Real OS BOND_BONDED succeeds and invalidates future duplicates
        assertEquals(
                SetupSessionState.BondEventResult.SUCCEEDED,
                state.handleBondStateChanged(gen, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_BONDED)
        );
        assertFalse(state.isBonding());
        assertEquals(
                SetupSessionState.BondEventResult.IGNORED,
                state.handleBondStateChanged(gen, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_NONE)
        );
    }

    @Test
    public void navigatesBackStepByStepAndExitsFromIntro() {
        SetupSessionState state = new SetupSessionState();
        assertNull(state.navigateBack());

        state.showPickPrimary();
        state.showPickOther();
        state.selectCandidate("11:22:33:44:55:66", false, SetupScreen.PICK_OTHER);
        assertEquals(SetupScreen.CONFIRM_PAIR, state.getScreen());
        assertEquals(SetupScreen.PICK_OTHER, state.navigateBack());
        assertEquals(SetupScreen.PICK_PRIMARY, state.navigateBack());
        assertEquals(SetupScreen.INTRO, state.navigateBack());
        assertNull(state.navigateBack());
    }

    @Test
    public void explicitStopShowsResultsWhenCandidatesExistAndIntroWhenEmpty() {
        SetupSessionState state = new SetupSessionState();
        long gen1 = state.beginScan();
        state.stopScanManually(true);
        assertFalse(state.isScanGenerationCurrent(gen1));
        assertEquals(SetupScreen.PICK_PRIMARY, state.getScreen());

        long gen2 = state.beginScan();
        state.stopScanManually(false);
        assertFalse(state.isScanGenerationCurrent(gen2));
        assertEquals(SetupScreen.INTRO, state.getScreen());
    }

    @Test
    public void guardsAgainstEarlyBondNoneBeforeBondingStarts() {
        SetupSessionState state = new SetupSessionState();
        long gen = state.beginBond("aa:bb:cc:dd:ee:11", 1000L, false);

        // Early BOND_NONE inside grace window without prior BOND_BONDING keeps waiting
        assertEquals(
                SetupSessionState.BondEventResult.STILL_BONDING,
                state.handleBondStateChanged(gen, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_NONE, SetupSessionState.BOND_NONE, 1500L)
        );
        assertTrue(state.isBonding());

        // After grace window expires, BOND_NONE cancels
        assertEquals(
                SetupSessionState.BondEventResult.FAILED_OR_CANCELLED,
                state.handleBondStateChanged(gen, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_NONE, SetupSessionState.BOND_NONE, 1000L + SetupSessionState.EARLY_BOND_NONE_GRACE_MS)
        );
        assertFalse(state.isBonding());

        // When previous state was BOND_BONDING, BOND_NONE cancels immediately
        long gen2 = state.beginBond("aa:bb:cc:dd:ee:11", 5000L, false);
        assertEquals(
                SetupSessionState.BondEventResult.FAILED_OR_CANCELLED,
                state.handleBondStateChanged(gen2, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_NONE, SetupSessionState.BOND_BONDING, 5100L)
        );
        assertFalse(state.isBonding());

        // Retrying when already BOND_BONDING tracks sawBonding=true
        long gen3 = state.beginBond("aa:bb:cc:dd:ee:11", 8000L, true);
        assertTrue(state.hasSawBonding());
        assertEquals(
                SetupSessionState.BondEventResult.FAILED_OR_CANCELLED,
                state.handleBondStateChanged(gen3, "AA:BB:CC:DD:EE:11", SetupSessionState.BOND_NONE, -1, 8100L)
        );
    }

    @Test
    public void validatesCurrentPairConfirmationBeforeSelectionAndAddressMatching() {
        SetupSessionState state = new SetupSessionState();
        assertFalse(state.isCurrentPairConfirmation(state.getBondGeneration(), "aa:bb:cc:dd:ee:11"));

        state.selectCandidate("aa:bb:cc:dd:ee:11", false, SetupScreen.PICK_PRIMARY);
        long confirmGen = state.getBondGeneration();
        assertFalse(state.isCurrentPairConfirmation(confirmGen, null));
        assertFalse(state.isCurrentPairConfirmation(confirmGen, ""));
        assertFalse(state.isCurrentPairConfirmation(confirmGen, "   "));
        assertFalse(state.isCurrentPairConfirmation(confirmGen, "aa:bb:cc:dd:ee:22"));
        assertTrue(state.isCurrentPairConfirmation(confirmGen, "  aa:bb:cc:dd:ee:11 "));
        assertTrue(state.isCurrentPairConfirmation(confirmGen, "AA:BB:CC:DD:EE:11"));
    }

    @Test
    public void rejectsStaleOrRepeatedPairConfirmationAndAllowsExplicitRetry() {
        SetupSessionState state = new SetupSessionState();
        state.selectCandidate("aa:bb:cc:dd:ee:11", false, SetupScreen.PICK_PRIMARY);
        long gen1 = state.getBondGeneration();
        assertTrue(state.isCurrentPairConfirmation(gen1, "aa:bb:cc:dd:ee:11"));

        // Navigating back and re-selecting the same device invalidates the previous generation.
        assertEquals(SetupScreen.PICK_PRIMARY, state.navigateBack());
        assertFalse(state.isCurrentPairConfirmation(gen1, "aa:bb:cc:dd:ee:11"));
        state.selectCandidate("aa:bb:cc:dd:ee:11", false, SetupScreen.PICK_PRIMARY);
        long gen2 = state.getBondGeneration();
        assertFalse(state.isCurrentPairConfirmation(gen1, "aa:bb:cc:dd:ee:11"));
        assertTrue(state.isCurrentPairConfirmation(gen2, "AA:BB:CC:DD:EE:11"));

        // Repeated confirmation after pairing starts is rejected.
        long bondGen = state.beginBond("aa:bb:cc:dd:ee:11");
        assertFalse(state.isCurrentPairConfirmation(gen2, "aa:bb:cc:dd:ee:11"));
        assertFalse(state.isCurrentPairConfirmation(bondGen, "aa:bb:cc:dd:ee:11"));

        // Explicit retry after returning to confirmation is accepted with the new generation.
        assertEquals(SetupScreen.CONFIRM_PAIR, state.navigateBack());
        long retryGen = state.getBondGeneration();
        assertFalse(state.isCurrentPairConfirmation(gen2, "aa:bb:cc:dd:ee:11"));
        assertFalse(state.isCurrentPairConfirmation(bondGen, "aa:bb:cc:dd:ee:11"));
        assertTrue(state.isCurrentPairConfirmation(retryGen, "AA:BB:CC:DD:EE:11"));
    }
}
