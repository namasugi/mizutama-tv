package com.tamako.mizutama.tv.update;

import com.tamako.mizutama.tv.update.UpdateCoordinator.Phase;
import com.tamako.mizutama.tv.update.UpdateCoordinator.Snapshot;

import java.util.Objects;

/**
 * Pure Java screen state machine for {@link UpdateActivity}.
 * Holds no Android references and logs nothing.
 */
public final class UpdateScreen {
    private static final int MAX_VERSION_LENGTH = 24;

    public enum Screen {
        CONFIRM,
        OFF,
        ON_IDLE,
        ON_CURRENT,
        ON_ERROR,
        ON_DEFERRED_UPDATE,
        ON_DEFERRED_PERMISSION,
        CHECKING,
        DOWNLOADING,
        INSTALLING,
        READY,
        NEED_CONFIRMATION,
        NEED_PERMISSION
    }

    public enum BackAction {
        FINISH,
        SHOW_CONFIRM,
        DEFER_UPDATE,
        DEFER_PERMISSION
    }

    public static final class Model {
        public final Screen screen;
        public final String installedVersion;
        public final String availableVersion;
        public final boolean settingsOpenFailed;
        public final BackAction backAction;
        public final boolean animateRipple;

        public Model(
                Screen screen,
                String installedVersion,
                String availableVersion,
                boolean settingsOpenFailed,
                BackAction backAction,
                boolean animateRipple
        ) {
            this.screen = screen != null ? screen : Screen.CONFIRM;
            this.installedVersion = safeVersion(installedVersion);
            this.availableVersion = safeVersion(availableVersion);
            this.settingsOpenFailed = settingsOpenFailed;
            this.backAction = backAction != null ? backAction : BackAction.FINISH;
            this.animateRipple = animateRipple;
        }

        public boolean isFooterClose() {
            return backAction == BackAction.FINISH;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Model)) {
                return false;
            }
            Model other = (Model) o;
            return settingsOpenFailed == other.settingsOpenFailed
                    && animateRipple == other.animateRipple
                    && screen == other.screen
                    && backAction == other.backAction
                    && installedVersion.equals(other.installedVersion)
                    && availableVersion.equals(other.availableVersion);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    screen,
                    installedVersion,
                    availableVersion,
                    settingsOpenFailed,
                    backAction,
                    animateRipple
            );
        }
    }

    private boolean initialized = false;
    private boolean lastEnabled = false;
    private boolean showingConfirm = false;
    private boolean showingOff = false;
    private String deferredUpdateVersion = null;
    private boolean deferredPermission = false;
    private boolean settingsOpenFailed = false;

    public Model apply(Snapshot snapshot) {
        if (snapshot == null) {
            return apply(false, Phase.OFF, "", "");
        }
        return apply(snapshot.enabled, snapshot.phase, snapshot.installedName, snapshot.availableName);
    }

    public Model apply(boolean enabled, Phase phase, String installedName, String availableName) {
        String installed = safeVersion(installedName);
        String available = safeVersion(availableName);
        Phase safePhase = phase != null ? phase : Phase.OFF;

        if (!enabled) {
            if (!initialized) {
                initialized = true;
                lastEnabled = false;
                showingConfirm = true;
                showingOff = false;
            } else if (lastEnabled) {
                lastEnabled = false;
                clearDeferrals();
                showingConfirm = false;
                showingOff = true;
            } else if (!showingConfirm && !showingOff) {
                showingConfirm = true;
            }
            settingsOpenFailed = false;
            return buildModel(showingConfirm ? Screen.CONFIRM : Screen.OFF, installed, available);
        }

        if (!lastEnabled) {
            clearDeferrals();
        }
        initialized = true;
        lastEnabled = true;
        showingConfirm = false;
        showingOff = false;

        Screen screen;
        switch (safePhase) {
            case CHECKING:
                screen = Screen.CHECKING;
                break;
            case DOWNLOADING:
                screen = Screen.DOWNLOADING;
                break;
            case INSTALLING:
                screen = Screen.INSTALLING;
                break;
            case CURRENT:
                deferredUpdateVersion = null;
                deferredPermission = false;
                screen = Screen.ON_CURRENT;
                break;
            case ERROR:
                deferredPermission = false;
                screen = Screen.ON_ERROR;
                break;
            case READY:
                deferredPermission = false;
                if (isUpdateDeferred(available)) {
                    screen = Screen.ON_DEFERRED_UPDATE;
                } else {
                    deferredUpdateVersion = null;
                    screen = Screen.READY;
                }
                break;
            case NEED_CONFIRMATION:
                deferredPermission = false;
                if (isUpdateDeferred(available)) {
                    screen = Screen.ON_DEFERRED_UPDATE;
                } else {
                    deferredUpdateVersion = null;
                    screen = Screen.NEED_CONFIRMATION;
                }
                break;
            case NEED_PERMISSION:
                screen = deferredPermission ? Screen.ON_DEFERRED_PERMISSION : Screen.NEED_PERMISSION;
                break;
            case IDLE:
            case OFF:
            default:
                deferredPermission = false;
                screen = Screen.ON_IDLE;
                break;
        }

        if (screen != Screen.NEED_PERMISSION) {
            settingsOpenFailed = false;
        }
        return buildModel(screen, installed, available);
    }

    public Model onSkipFromConfirm(Snapshot snapshot) {
        if (snapshot == null) {
            return onSkipFromConfirm(false, Phase.OFF, "", "");
        }
        return onSkipFromConfirm(snapshot.enabled, snapshot.phase, snapshot.installedName, snapshot.availableName);
    }

    public Model onSkipFromConfirm(boolean enabled, Phase phase, String installedName, String availableName) {
        if (!enabled) {
            initialized = true;
            lastEnabled = false;
            showingConfirm = false;
            showingOff = true;
        }
        return apply(enabled, phase, installedName, availableName);
    }

    public Model onOpenConfirmFromOff(Snapshot snapshot) {
        if (snapshot == null) {
            return onOpenConfirmFromOff(false, Phase.OFF, "", "");
        }
        return onOpenConfirmFromOff(snapshot.enabled, snapshot.phase, snapshot.installedName, snapshot.availableName);
    }

    public Model onOpenConfirmFromOff(boolean enabled, Phase phase, String installedName, String availableName) {
        if (!enabled) {
            initialized = true;
            lastEnabled = false;
            showingConfirm = true;
            showingOff = false;
        }
        return apply(enabled, phase, installedName, availableName);
    }

    public Model onDeferUpdate(Snapshot snapshot) {
        if (snapshot == null) {
            return apply(null);
        }
        return onDeferUpdate(snapshot.enabled, snapshot.phase, snapshot.installedName, snapshot.availableName);
    }

    public Model onDeferUpdate(boolean enabled, Phase phase, String installedName, String availableName) {
        if (enabled && (phase == Phase.READY || phase == Phase.NEED_CONFIRMATION)) {
            deferredUpdateVersion = safeVersion(availableName);
        }
        return apply(enabled, phase, installedName, availableName);
    }

    public Model onResumeDeferredUpdate(Snapshot snapshot) {
        deferredUpdateVersion = null;
        return apply(snapshot);
    }

    public Model onResumeDeferredUpdate(boolean enabled, Phase phase, String installedName, String availableName) {
        deferredUpdateVersion = null;
        return apply(enabled, phase, installedName, availableName);
    }

    public Model onDeferPermission(Snapshot snapshot) {
        deferredPermission = true;
        settingsOpenFailed = false;
        return apply(snapshot);
    }

    public Model onDeferPermission(boolean enabled, Phase phase, String installedName, String availableName) {
        deferredPermission = true;
        settingsOpenFailed = false;
        return apply(enabled, phase, installedName, availableName);
    }

    public void clearDeferredPermission() {
        deferredPermission = false;
        settingsOpenFailed = false;
    }

    public Model onSettingsOpenFailed(Snapshot snapshot) {
        settingsOpenFailed = true;
        return apply(snapshot);
    }

    public Model onSettingsOpenFailed(boolean enabled, Phase phase, String installedName, String availableName) {
        settingsOpenFailed = true;
        return apply(enabled, phase, installedName, availableName);
    }

    public static BackAction backActionFor(Screen screen) {
        if (screen == null) {
            return BackAction.FINISH;
        }
        switch (screen) {
            case OFF:
                return BackAction.SHOW_CONFIRM;
            case READY:
            case NEED_CONFIRMATION:
                return BackAction.DEFER_UPDATE;
            case NEED_PERMISSION:
                return BackAction.DEFER_PERMISSION;
            case CONFIRM:
            case ON_IDLE:
            case ON_CURRENT:
            case ON_ERROR:
            case ON_DEFERRED_UPDATE:
            case ON_DEFERRED_PERMISSION:
            case CHECKING:
            case DOWNLOADING:
            case INSTALLING:
            default:
                return BackAction.FINISH;
        }
    }

    public static boolean canCheckNow(Snapshot snapshot) {
        return snapshot != null && canCheckNow(snapshot.enabled, snapshot.phase);
    }

    public static boolean canCheckNow(boolean enabled, Phase phase) {
        return enabled && (phase == Phase.IDLE
                || phase == Phase.CURRENT
                || phase == Phase.ERROR
                || phase == Phase.NEED_PERMISSION);
    }

    public static boolean canContinueUpdate(Snapshot snapshot) {
        return snapshot != null && canContinueUpdate(snapshot.enabled, snapshot.phase);
    }

    public static boolean canContinueUpdate(boolean enabled, Phase phase) {
        return enabled && (phase == Phase.READY || phase == Phase.NEED_CONFIRMATION);
    }

    public static boolean shouldKeepAwaitingConfirmation(Snapshot snapshot) {
        return snapshot != null && shouldKeepAwaitingConfirmation(snapshot.enabled, snapshot.phase);
    }

    public static boolean shouldKeepAwaitingConfirmation(boolean enabled, Phase phase) {
        return enabled && (phase == Phase.CHECKING
                || phase == Phase.DOWNLOADING
                || phase == Phase.INSTALLING);
    }

    public static String safeVersion(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_VERSION_LENGTH) {
            return "";
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '.'
                    || c == '_'
                    || c == '-';
            if (!ok) {
                return "";
            }
        }
        return raw;
    }

    private boolean isUpdateDeferred(String availableVersion) {
        return deferredUpdateVersion != null && deferredUpdateVersion.equals(availableVersion);
    }

    private void clearDeferrals() {
        deferredUpdateVersion = null;
        deferredPermission = false;
        settingsOpenFailed = false;
    }

    private Model buildModel(Screen screen, String installed, String available) {
        boolean animateRipple = screen == Screen.CHECKING || screen == Screen.DOWNLOADING;
        return new Model(
                screen,
                installed,
                available,
                settingsOpenFailed && screen == Screen.NEED_PERMISSION,
                backActionFor(screen),
                animateRipple
        );
    }
}
