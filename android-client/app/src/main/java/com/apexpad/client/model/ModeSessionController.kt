package com.apexpad.client.model

/**
 * Pure Kotlin, JVM-testable session state machine governing:
 *  - Two-tier screen flow: Upright Portrait Home Hub -> Distraction-Free Play Modes
 *  - Per-Mode Lock (`unlocked` / `locked`) preventing accidental exit, edit, settings, rotate, or Back
 *  - Exact orientation policy:
 *      * Home Hub: strictly Portrait (0°)
 *      * PS5, F1 Steering & PC Hardware Monitor: 2 locked landscape orientations (90° <-> 270°)
 *      * Trackpad, PC Keyboard & Stream Deck Mini: all 4 orientations (0° -> 90° -> 180° -> 270°) + optional Auto-Rotate (frozen while locked)
 */
class ModeSessionController {

    enum class ActiveScreen {
        HOME_HUB,
        PLAY_MODE
    }

    enum class TrackpadOrientation(val degrees: Int, val shortLabel: String) {
        PORTRAIT_0(0, "0° Port"),
        LANDSCAPE_90(90, "90° Land"),
        REVERSE_PORTRAIT_180(180, "180° Rev-P"),
        REVERSE_LANDSCAPE_270(270, "270° Rev-L");

        fun nextClockwise90(): TrackpadOrientation = when (this) {
            PORTRAIT_0 -> LANDSCAPE_90
            LANDSCAPE_90 -> REVERSE_PORTRAIT_180
            REVERSE_PORTRAIT_180 -> REVERSE_LANDSCAPE_270
            REVERSE_LANDSCAPE_270 -> PORTRAIT_0
        }
    }

    // Mirrors android.content.pm.ActivityInfo.SCREEN_ORIENTATION_* constants for pure JVM testing
    companion object {
        const val ORIENTATION_LANDSCAPE: Int = 0          // ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        const val ORIENTATION_PORTRAIT: Int = 1           // ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        const val ORIENTATION_REVERSE_LANDSCAPE: Int = 8  // ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        const val ORIENTATION_REVERSE_PORTRAIT: Int = 9   // ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        const val ORIENTATION_FULL_SENSOR: Int = 10       // ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
    }

    var activeScreen: ActiveScreen = ActiveScreen.HOME_HUB
        private set
    var activeMode: OperatingMode = OperatingMode.CONTROLLER
        private set
    var isModeLocked: Boolean = false
        private set
    var isLandscapeFlipped180: Boolean = false
        private set
    var trackpadOrientation: TrackpadOrientation = TrackpadOrientation.PORTRAIT_0
        private set
    var trackpadAutoRotate: Boolean = false

    fun enterPlayMode(mode: OperatingMode) {
        activeScreen = ActiveScreen.PLAY_MODE
        activeMode = mode
        isModeLocked = false
    }

    /** Attempts to exit back to Home Hub. Blocked when Mode Lock is active! */
    fun tryExitToHome(): Boolean {
        if (activeScreen == ActiveScreen.HOME_HUB) return false
        if (isModeLocked) return false
        activeScreen = ActiveScreen.HOME_HUB
        isModeLocked = false
        return true
    }

    /** Only action permitted to clear an active Mode Lock. */
    fun toggleModeLock(): Boolean {
        if (activeScreen != ActiveScreen.PLAY_MODE) return false
        isModeLocked = !isModeLocked
        return isModeLocked
    }

    fun setLandscapeFlipped180(flipped: Boolean): Boolean {
        if (activeScreen == ActiveScreen.PLAY_MODE && isModeLocked) return false
        isLandscapeFlipped180 = flipped
        return true
    }

    fun toggleLandscapeFlip180(): Boolean {
        if (activeScreen == ActiveScreen.PLAY_MODE && isModeLocked) return false
        isLandscapeFlipped180 = !isLandscapeFlipped180
        return true
    }

    /** Cycles 4-orientation modes (Trackpad & Keyboard: 0° -> 90° -> 180° -> 270°). Blocked if locked. */
    fun rotateTrackpad90(): Boolean {
        if (activeScreen == ActiveScreen.PLAY_MODE && isModeLocked) return false
        trackpadAutoRotate = false
        trackpadOrientation = trackpadOrientation.nextClockwise90()
        return true
    }

    /** Freezes auto-rotate into the supplied current physical orientation when locking Trackpad/Keyboard Mode. */
    fun freezeTrackpadOrientation(current: TrackpadOrientation) {
        trackpadOrientation = current
    }

    fun isFourOrientationMode(): Boolean =
        activeScreen == ActiveScreen.PLAY_MODE &&
            (activeMode == OperatingMode.TRACKPAD ||
                activeMode == OperatingMode.KEYBOARD ||
                activeMode == OperatingMode.STREAM_DECK ||
                activeMode == OperatingMode.WINDOW_MIRROR)

    fun isMouseOrKeyboardMode(): Boolean =
        activeScreen == ActiveScreen.PLAY_MODE &&
            (activeMode == OperatingMode.TRACKPAD || activeMode == OperatingMode.KEYBOARD)

    /**
     * Evaluates an incoming Windows foreground-app Auto-Profile Switch Hint (0x0C).
     * Strictly respects Mode Lock (`🔒`): if locked in Play Mode or disabled in Settings,
     * returns false and NEVER interrupts active gameplay!
     */
    fun canApplyAutoProfileSwitch(autoSwitchEnabled: Boolean): Boolean {
        if (!autoSwitchEnabled) return false
        if (activeScreen == ActiveScreen.PLAY_MODE && isModeLocked) return false
        return true
    }

    /** Fast 1-tap toggle between Mouse/Trackpad and PC Keyboard. Blocked when Mode Lock is active! */
    fun switchBetweenMouseAndKeyboard(): Boolean {
        if (activeScreen != ActiveScreen.PLAY_MODE || isModeLocked) return false
        activeMode = when (activeMode) {
            OperatingMode.TRACKPAD -> OperatingMode.KEYBOARD
            OperatingMode.KEYBOARD -> OperatingMode.TRACKPAD
            else -> return false
        }
        return true
    }

    fun canOpenProtectedControl(): Boolean =
        activeScreen == ActiveScreen.HOME_HUB || !isModeLocked

    fun shouldConsumeSystemBack(): Boolean =
        activeScreen == ActiveScreen.PLAY_MODE && isModeLocked

    /** Computes exact Android ActivityInfo.SCREEN_ORIENTATION_* constant for the current state. */
    fun resolveRequestedOrientation(): Int {
        if (activeScreen == ActiveScreen.HOME_HUB) {
            return ORIENTATION_PORTRAIT
        }
        return when (activeMode) {
            OperatingMode.CONTROLLER, OperatingMode.RACING, OperatingMode.MONITOR -> {
                if (isLandscapeFlipped180) ORIENTATION_REVERSE_LANDSCAPE else ORIENTATION_LANDSCAPE
            }
            OperatingMode.TRACKPAD, OperatingMode.KEYBOARD, OperatingMode.STREAM_DECK, OperatingMode.WINDOW_MIRROR -> {
                if (!isModeLocked && trackpadAutoRotate) {
                    ORIENTATION_FULL_SENSOR
                } else {
                    when (trackpadOrientation) {
                        TrackpadOrientation.PORTRAIT_0 -> ORIENTATION_PORTRAIT
                        TrackpadOrientation.LANDSCAPE_90 -> ORIENTATION_LANDSCAPE
                        TrackpadOrientation.REVERSE_PORTRAIT_180 -> ORIENTATION_REVERSE_PORTRAIT
                        TrackpadOrientation.REVERSE_LANDSCAPE_270 -> ORIENTATION_REVERSE_LANDSCAPE
                    }
                }
            }
            OperatingMode.AUDIO_BROADCAST -> ORIENTATION_PORTRAIT
        }
    }
}
