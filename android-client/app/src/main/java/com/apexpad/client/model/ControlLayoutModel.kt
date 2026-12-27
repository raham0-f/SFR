package com.apexpad.client.model

import com.apexpad.client.protocol.Protocol
import com.apexpad.client.sensor.GyroAimMode
import org.json.JSONArray
import org.json.JSONObject

enum class OperatingMode(val wireName: String) {
    CONTROLLER("CONTROLLER"),
    RACING("RACING"),
    TRACKPAD("TRACKPAD"),
    KEYBOARD("KEYBOARD"),
    MONITOR("MONITOR"),
    STREAM_DECK("STREAM_DECK"),
    AUDIO_BROADCAST("AUDIO_BROADCAST"),
    WINDOW_MIRROR("WINDOW_MIRROR");

    companion object {
        fun fromWireName(s: String?): OperatingMode =
            entries.firstOrNull { it.wireName == s } ?: CONTROLLER

        fun fromProfileHintMode(code: Int): OperatingMode? = when (code) {
            Protocol.HINT_MODE_CONTROLLER -> CONTROLLER
            Protocol.HINT_MODE_RACING -> RACING
            Protocol.HINT_MODE_TRACKPAD -> TRACKPAD
            Protocol.HINT_MODE_KEYBOARD -> KEYBOARD
            Protocol.HINT_MODE_MONITOR -> MONITOR
            Protocol.HINT_MODE_STREAM_DECK -> STREAM_DECK
            else -> null
        }
    }
}

enum class ControlType(val wireName: String) {
    BUTTON("Button"),
    ANALOG_STICK("AnalogStick"),
    GRADUATED_PEDAL("GraduatedPedal"),
    DPAD("DPad"),
    TOUCHPAD("Touchpad");

    companion object {
        fun fromWireName(s: String?): ControlType =
            entries.firstOrNull { it.wireName == s } ?: BUTTON
    }
}

enum class AnalogAxis(val wireName: String) {
    NONE("None"),
    LEFT_STICK("LeftStick"),
    RIGHT_STICK("RightStick"),
    L2_BRAKE("L2Brake"),
    R2_THROTTLE("R2Throttle"),
    CLUTCH_RY_POS("ClutchRyPos"),
    HANDBRAKE_RY_POS("HandbrakeRyPos");

    companion object {
        fun fromWireName(s: String?): AnalogAxis =
            entries.firstOrNull { it.wireName == s } ?: NONE
    }
}

/**
 * Normalized, resolution-independent on-screen control definition.
 * Compiled into flat pixel hitboxes upon leaving Edit Mode or loading a profile
 * so Play Mode reads zero JSON and performs zero allocations.
 */
data class ControlItem(
    val id: String,
    var controlType: ControlType,
    var xPercent: Float,                 // Center X in [0.0..1.0]
    var yPercent: Float,                 // Center Y in [0.0..1.0]
    var widthScale: Float = 1.0f,        // [0.5..2.0]
    var heightScale: Float = 1.0f,       // [0.5..2.0]
    var opacity: Float = 0.85f,          // [0.2..1.0]
    var visible: Boolean = true,
    var mappedButtonMask: Int = 0,       // Single Protocol.BTN_* OR multi-button Combo bitmask
    var mappedAnalogAxis: AnalogAxis = AnalogAxis.NONE,
    var customLabel: String = "",
    var isActionRecenter: Boolean = false, // Special local Racing button: zeroes steering angle
    var pedalAnalogOverride: Boolean? = null // null = inherit profile throttle/brake/clutch toggle
) {
    fun deepCopy(): ControlItem = copy()

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("controlType", controlType.wireName)
        put("xPercent", xPercent.toDouble())
        put("yPercent", yPercent.toDouble())
        put("widthScale", widthScale.toDouble())
        put("heightScale", heightScale.toDouble())
        put("opacity", opacity.toDouble())
        put("visible", visible)
        put("mappedButtonMask", mappedButtonMask)
        put("mappedAnalogAxis", mappedAnalogAxis.wireName)
        put("customLabel", customLabel)
        if (isActionRecenter) put("isActionRecenter", true)
        if (pedalAnalogOverride != null) put("pedalAnalogOverride", pedalAnalogOverride)
    }

    companion object {
        fun fromJson(obj: JSONObject): ControlItem = ControlItem(
            id = obj.optString("id", "ctrl_${System.nanoTime()}"),
            controlType = ControlType.fromWireName(obj.optString("controlType")),
            xPercent = obj.optDouble("xPercent", 0.5).toFloat().coerceIn(0.02f, 0.98f),
            yPercent = obj.optDouble("yPercent", 0.5).toFloat().coerceIn(0.05f, 0.96f),
            widthScale = obj.optDouble("widthScale", 1.0).toFloat().coerceIn(0.5f, 2.0f),
            heightScale = obj.optDouble("heightScale", 1.0).toFloat().coerceIn(0.5f, 2.0f),
            opacity = obj.optDouble("opacity", 0.85).toFloat().coerceIn(0.2f, 1.0f),
            visible = obj.optBoolean("visible", true),
            mappedButtonMask = obj.optInt("mappedButtonMask", 0) and 0xFFFF,
            mappedAnalogAxis = AnalogAxis.fromWireName(obj.optString("mappedAnalogAxis")),
            customLabel = obj.optString("customLabel", ""),
            isActionRecenter = obj.optBoolean("isActionRecenter", false),
            pedalAnalogOverride = if (obj.has("pedalAnalogOverride") && !obj.isNull("pedalAnalogOverride")) {
                obj.optBoolean("pedalAnalogOverride")
            } else {
                null
            }
        )
    }
}

/**
 * Per-profile steering, graduated pedal, physical volume-key, trackpad, and ergonomics tuning.
 */
data class ProfileTuning(
    // Steering (Mode 2 — v2 fast-lock F1 defaults)
    var maxLockAngleDeg: Float = 35.0f,        // 15..90 deg (default 35° for responsive F1 lock)
    var steeringDeadzoneDeg: Float = 1.5f,     // 0..5 deg
    var steeringGamma: Float = 0.95f,          // 0.5..2.0 (<1.0 ramps faster to full turn)
    var steeringGain: Float = 1.20f,           // 1.0..2.5x steering sensitivity multiplier
    var oneEuroMinCutoff: Float = 1.5f,        // 0.2..5.0 Hz
    var oneEuroBeta: Float = 0.09f,            // 0.0..0.5
    var pauseWhenLaidFlat: Boolean = true,

    // Graduated Pedals (Mode 2)
    var throttleAnalogEnabled: Boolean = true,
    var brakeAnalogEnabled: Boolean = true,
    var clutchAnalogEnabled: Boolean = false,
    var pedalGridStepPercent: Int = 25,        // 25 or 10
    var pedalSnapToSteps: Boolean = false,
    var pedalHapticDetents: Boolean = true,

    // Hardware Volume Keys & Ergonomics
    var volumeKeysEnabled: Boolean = true,
    var volumeUpButtonMask: Int = Protocol.BTN_R1,
    var volumeDownButtonMask: Int = Protocol.BTN_L1,
    var amoledDimMode: Boolean = false,
    var stickDeadzone: Float = 0.08f,
    var floatingSticks: Boolean = false,
    var trackpadShowClickZones: Boolean = true,
    var trackpadSensitivity: Float = 1.35f,
    var trackpadAutoRotate: Boolean = false,
    var trackpadMultiFingerGestures: Boolean = true,
    var trackpadThreeFingerTapSearch: Boolean = true,
    var autoProfileSwitchingEnabled: Boolean = true,

    // Shooter Gyro Aiming (PS5 Controller Mode — v2.2)
    var gyroAimMode: GyroAimMode = GyroAimMode.OFF,
    var gyroAimSensitivityX: Float = 1.0f,     // 0.2..3.0
    var gyroAimSensitivityY: Float = 1.0f,     // 0.2..3.0
    var gyroAimDeadzoneDps: Float = 1.5f,      // 0.5..8.0 deg/s
    var gyroAimInvertY: Boolean = false,

    // Eco Desk Stand Backlight Dim Floor (v2.4 — 0.02..0.40, default 0.06f for IPS/AMOLED)
    var ecoStandDimBrightness: Float = EcoStandController.DEFAULT_DIM_FLOOR,

    // Live F1/Forza Racing Telemetry HUD & Smart Haptics (v2.5 Part 2)
    var f1TelemetryHudEnabled: Boolean = true,
    var racingHapticIntensity: Float = 0.85f,  // 0.0..1.0 master scale
    var racingHapticShiftTick: Boolean = true,
    var racingHapticWheelLock: Boolean = true,
    var racingHapticKerb: Boolean = true
) {
    fun deepCopy(): ProfileTuning = copy()

    fun isPedalAnalogEnabled(ctrl: ControlItem): Boolean {
        ctrl.pedalAnalogOverride?.let { return it }
        return when (ctrl.mappedAnalogAxis) {
            AnalogAxis.R2_THROTTLE -> throttleAnalogEnabled
            AnalogAxis.L2_BRAKE -> brakeAnalogEnabled
            AnalogAxis.CLUTCH_RY_POS, AnalogAxis.HANDBRAKE_RY_POS -> clutchAnalogEnabled
            else -> true
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("maxLockAngleDeg", maxLockAngleDeg.toDouble())
        put("steeringDeadzoneDeg", steeringDeadzoneDeg.toDouble())
        put("steeringGamma", steeringGamma.toDouble())
        put("steeringGain", steeringGain.toDouble())
        put("oneEuroMinCutoff", oneEuroMinCutoff.toDouble())
        put("oneEuroBeta", oneEuroBeta.toDouble())
        put("pauseWhenLaidFlat", pauseWhenLaidFlat)

        put("throttleAnalogEnabled", throttleAnalogEnabled)
        put("brakeAnalogEnabled", brakeAnalogEnabled)
        put("clutchAnalogEnabled", clutchAnalogEnabled)
        put("pedalGridStepPercent", if (pedalGridStepPercent == 10) 10 else 25)
        put("pedalSnapToSteps", pedalSnapToSteps)
        put("pedalHapticDetents", pedalHapticDetents)

        put("volumeKeysEnabled", volumeKeysEnabled)
        put("volumeUpButtonMask", volumeUpButtonMask)
        put("volumeDownButtonMask", volumeDownButtonMask)
        put("amoledDimMode", amoledDimMode)
        put("stickDeadzone", stickDeadzone.toDouble())
        put("floatingSticks", floatingSticks)
        put("trackpadShowClickZones", trackpadShowClickZones)
        put("trackpadSensitivity", trackpadSensitivity.toDouble())
        put("trackpadAutoRotate", trackpadAutoRotate)
        put("trackpadMultiFingerGestures", trackpadMultiFingerGestures)
        put("trackpadThreeFingerTapSearch", trackpadThreeFingerTapSearch)
        put("autoProfileSwitchingEnabled", autoProfileSwitchingEnabled)

        put("gyroAimMode", gyroAimMode.wireName)
        put("gyroAimSensitivityX", gyroAimSensitivityX.toDouble())
        put("gyroAimSensitivityY", gyroAimSensitivityY.toDouble())
        put("gyroAimDeadzoneDps", gyroAimDeadzoneDps.toDouble())
        put("gyroAimInvertY", gyroAimInvertY)
        put("ecoStandDimBrightness", ecoStandDimBrightness.toDouble())
        put("f1TelemetryHudEnabled", f1TelemetryHudEnabled)
        put("racingHapticIntensity", racingHapticIntensity.toDouble())
        put("racingHapticShiftTick", racingHapticShiftTick)
        put("racingHapticWheelLock", racingHapticWheelLock)
        put("racingHapticKerb", racingHapticKerb)
    }

    companion object {
        fun fromJson(obj: JSONObject?): ProfileTuning {
            if (obj == null) return ProfileTuning()
            val step = obj.optInt("pedalGridStepPercent", 25)
            return ProfileTuning(
                maxLockAngleDeg = obj.optDouble("maxLockAngleDeg", 35.0).toFloat().coerceIn(15f, 90f),
                steeringDeadzoneDeg = obj.optDouble("steeringDeadzoneDeg", 1.5).toFloat().coerceIn(0f, 5f),
                steeringGamma = obj.optDouble("steeringGamma", 0.95).toFloat().coerceIn(0.5f, 2.0f),
                steeringGain = obj.optDouble("steeringGain", 1.20).toFloat().coerceIn(1.0f, 2.5f),
                oneEuroMinCutoff = obj.optDouble("oneEuroMinCutoff", 1.5).toFloat().coerceIn(0.2f, 5.0f),
                oneEuroBeta = obj.optDouble("oneEuroBeta", 0.09).toFloat().coerceIn(0.0f, 0.5f),
                pauseWhenLaidFlat = obj.optBoolean("pauseWhenLaidFlat", true),

                throttleAnalogEnabled = obj.optBoolean("throttleAnalogEnabled", true),
                brakeAnalogEnabled = obj.optBoolean("brakeAnalogEnabled", true),
                clutchAnalogEnabled = obj.optBoolean("clutchAnalogEnabled", false),
                pedalGridStepPercent = if (step == 10) 10 else 25,
                pedalSnapToSteps = obj.optBoolean("pedalSnapToSteps", false),
                pedalHapticDetents = obj.optBoolean("pedalHapticDetents", true),

                volumeKeysEnabled = obj.optBoolean("volumeKeysEnabled", true),
                volumeUpButtonMask = obj.optInt("volumeUpButtonMask", Protocol.BTN_R1) and 0xFFFF,
                volumeDownButtonMask = obj.optInt("volumeDownButtonMask", Protocol.BTN_L1) and 0xFFFF,
                amoledDimMode = obj.optBoolean("amoledDimMode", false),
                stickDeadzone = obj.optDouble("stickDeadzone", 0.08).toFloat().coerceIn(0.0f, 0.35f),
                floatingSticks = obj.optBoolean("floatingSticks", false),
                trackpadShowClickZones = obj.optBoolean("trackpadShowClickZones", true),
                trackpadSensitivity = obj.optDouble("trackpadSensitivity", 1.35).toFloat().coerceIn(0.4f, 4.0f),
                trackpadAutoRotate = obj.optBoolean("trackpadAutoRotate", false),
                trackpadMultiFingerGestures = obj.optBoolean("trackpadMultiFingerGestures", true),
                trackpadThreeFingerTapSearch = obj.optBoolean("trackpadThreeFingerTapSearch", true),
                autoProfileSwitchingEnabled = obj.optBoolean("autoProfileSwitchingEnabled", true),

                gyroAimMode = GyroAimMode.fromWireName(obj.optString("gyroAimMode", "OFF")),
                gyroAimSensitivityX = obj.optDouble("gyroAimSensitivityX", 1.0).toFloat().coerceIn(0.2f, 3.0f),
                gyroAimSensitivityY = obj.optDouble("gyroAimSensitivityY", 1.0).toFloat().coerceIn(0.2f, 3.0f),
                gyroAimDeadzoneDps = obj.optDouble("gyroAimDeadzoneDps", 1.5).toFloat().coerceIn(0.5f, 8.0f),
                gyroAimInvertY = obj.optBoolean("gyroAimInvertY", false),
                ecoStandDimBrightness = obj.optDouble("ecoStandDimBrightness", EcoStandController.DEFAULT_DIM_FLOOR.toDouble())
                    .toFloat().coerceIn(EcoStandController.MIN_DIM_FLOOR, EcoStandController.MAX_DIM_FLOOR),
                f1TelemetryHudEnabled = obj.optBoolean("f1TelemetryHudEnabled", true),
                racingHapticIntensity = obj.optDouble("racingHapticIntensity", 0.85).toFloat().coerceIn(0f, 1f),
                racingHapticShiftTick = obj.optBoolean("racingHapticShiftTick", true),
                racingHapticWheelLock = obj.optBoolean("racingHapticWheelLock", true),
                racingHapticKerb = obj.optBoolean("racingHapticKerb", true)
            )
        }
    }
}

/**
 * Complete named profile storing layouts for both Controller Mode and Racing Mode plus tuning.
 */
data class ControllerProfile(
    val id: String,
    var name: String,
    val controllerControls: MutableList<ControlItem>,
    val racingControls: MutableList<ControlItem>,
    var tuning: ProfileTuning = ProfileTuning()
) {
    fun controlsFor(mode: OperatingMode): MutableList<ControlItem> = when (mode) {
        OperatingMode.RACING -> racingControls
        else -> controllerControls
    }

    fun deepCopy(newId: String = id, newName: String = name): ControllerProfile = ControllerProfile(
        id = newId,
        name = newName,
        controllerControls = controllerControls.mapTo(ArrayList(controllerControls.size)) { it.deepCopy() },
        racingControls = racingControls.mapTo(ArrayList(racingControls.size)) { it.deepCopy() },
        tuning = tuning.deepCopy()
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("id", id)
        put("name", name)
        put("tuning", tuning.toJson())
        put("controllerControls", JSONArray().apply {
            for (c in controllerControls) put(c.toJson())
        })
        put("racingControls", JSONArray().apply {
            for (c in racingControls) put(c.toJson())
        })
    }

    companion object {
        const val SCHEMA_VERSION: Int = 1

        fun fromJson(obj: JSONObject): ControllerProfile {
            val id = obj.optString("id", "profile_custom")
            val name = obj.optString("name", "Custom Profile")
            val tuning = ProfileTuning.fromJson(obj.optJSONObject("tuning"))

            val ctrlList = ArrayList<ControlItem>()
            val ctrlArr = obj.optJSONArray("controllerControls")
            if (ctrlArr != null) {
                for (i in 0 until ctrlArr.length()) {
                    ctrlArr.optJSONObject(i)?.let { ctrlList.add(ControlItem.fromJson(it)) }
                }
            }
            if (ctrlList.isEmpty()) ctrlList.addAll(DefaultProfiles.defaultPs5Controls())

            val raceList = ArrayList<ControlItem>()
            val raceArr = obj.optJSONArray("racingControls")
            if (raceArr != null) {
                for (i in 0 until raceArr.length()) {
                    raceArr.optJSONObject(i)?.let { raceList.add(ControlItem.fromJson(it)) }
                }
            }
            if (raceList.isEmpty()) raceList.addAll(DefaultProfiles.defaultRacingControls())

            return ControllerProfile(
                id = id,
                name = name,
                controllerControls = ctrlList,
                racingControls = raceList,
                tuning = tuning
            )
        }
    }
}

/**
 * Built-in ergonomic profiles covering PS5 DualSense, F1 Sim, Manual Clutch Sim, and Fighting Games.
 */
object DefaultProfiles {

    fun defaultPs5Controls(): MutableList<ControlItem> = mutableListOf(
        // Shoulders & Triggers (top left / top right)
        ControlItem("ps_l2", ControlType.GRADUATED_PEDAL, 0.08f, 0.25f, 0.90f, 0.55f, 0.85f, true, 0, AnalogAxis.L2_BRAKE, "L2", pedalAnalogOverride = false),
        ControlItem("ps_l1", ControlType.BUTTON, 0.20f, 0.22f, 1.15f, 0.72f, 0.85f, true, Protocol.BTN_L1, AnalogAxis.NONE, "L1"),
        ControlItem("ps_r1", ControlType.BUTTON, 0.80f, 0.22f, 1.15f, 0.72f, 0.85f, true, Protocol.BTN_R1, AnalogAxis.NONE, "R1"),
        ControlItem("ps_r2", ControlType.GRADUATED_PEDAL, 0.92f, 0.25f, 0.90f, 0.55f, 0.85f, true, 0, AnalogAxis.R2_THROTTLE, "R2", pedalAnalogOverride = false),

        // Hybrid Central Touchpad + Create / PS / Options
        ControlItem("ps_touchpad", ControlType.TOUCHPAD, 0.50f, 0.28f, 1.0f, 1.0f, 0.80f, true, Protocol.BTN_TOUCHPAD, AnalogAxis.NONE, "TOUCHPAD"),
        ControlItem("ps_create", ControlType.BUTTON, 0.34f, 0.24f, 0.78f, 0.62f, 0.80f, true, Protocol.BTN_CREATE, AnalogAxis.NONE, "SHARE"),
        ControlItem("ps_options", ControlType.BUTTON, 0.66f, 0.24f, 0.78f, 0.62f, 0.80f, true, Protocol.BTN_OPTIONS, AnalogAxis.NONE, "OPT"),
        ControlItem("ps_home", ControlType.BUTTON, 0.50f, 0.48f, 0.72f, 0.72f, 0.85f, true, Protocol.BTN_PS, AnalogAxis.NONE, "PS"),

        // D-Pad & Left/Right Analog Sticks + L3/R3
        ControlItem("ps_dpad", ControlType.DPAD, 0.14f, 0.56f, 1.0f, 1.0f, 0.88f, true, 0, AnalogAxis.NONE, "DPAD"),
        ControlItem("ps_lstick", ControlType.ANALOG_STICK, 0.32f, 0.74f, 1.0f, 1.0f, 0.90f, true, 0, AnalogAxis.LEFT_STICK, "L"),
        ControlItem("ps_rstick", ControlType.ANALOG_STICK, 0.68f, 0.74f, 1.0f, 1.0f, 0.90f, true, 0, AnalogAxis.RIGHT_STICK, "R"),
        ControlItem("ps_l3", ControlType.BUTTON, 0.42f, 0.86f, 0.70f, 0.65f, 0.75f, true, Protocol.BTN_L3, AnalogAxis.NONE, "L3"),
        ControlItem("ps_r3", ControlType.BUTTON, 0.58f, 0.86f, 0.70f, 0.65f, 0.75f, true, Protocol.BTN_R3, AnalogAxis.NONE, "R3"),

        // DualSense Face Buttons (Cross, Circle, Square, Triangle)
        ControlItem("ps_triangle", ControlType.BUTTON, 0.86f, 0.44f, 0.95f, 0.95f, 0.90f, true, Protocol.BTN_TRIANGLE, AnalogAxis.NONE, "△"),
        ControlItem("ps_square", ControlType.BUTTON, 0.78f, 0.58f, 0.95f, 0.95f, 0.90f, true, Protocol.BTN_SQUARE, AnalogAxis.NONE, "□"),
        ControlItem("ps_circle", ControlType.BUTTON, 0.94f, 0.58f, 0.95f, 0.95f, 0.90f, true, Protocol.BTN_CIRCLE, AnalogAxis.NONE, "○"),
        ControlItem("ps_cross", ControlType.BUTTON, 0.86f, 0.72f, 0.95f, 0.95f, 0.90f, true, Protocol.BTN_CROSS, AnalogAxis.NONE, "✕")
    )

    /**
     * Physical F1 Racing Cockpit Layout:
     * - STRICTLY NO on-screen steering wheel icon or left thumbstick.
     * - Left edge: Graduated Brake (L2) + Optional 3rd Analog Clutch/Handbrake slider (hidden by default).
     * - Right edge: Graduated Throttle (R2).
     * - Ergonomic thumb Paddle Shifters (L1 Downshift / R1 Upshift), DRS, ERS, Camera, Pause, and Recenter.
     */
    fun defaultRacingControls(showClutch: Boolean = false): MutableList<ControlItem> = mutableListOf(
        // Graduated Pedals (edges)
        ControlItem("race_brake", ControlType.GRADUATED_PEDAL, 0.085f, 0.60f, 1.0f, 1.15f, 0.92f, true, 0, AnalogAxis.L2_BRAKE, "BRAKE"),
        ControlItem("race_throttle", ControlType.GRADUATED_PEDAL, 0.915f, 0.60f, 1.0f, 1.15f, 0.92f, true, 0, AnalogAxis.R2_THROTTLE, "THROTTLE"),
        // Optional 3rd Analog Slider (Clutch / Analog Handbrake -> ry positive 0..32767), hidden by default
        ControlItem("race_clutch", ControlType.GRADUATED_PEDAL, 0.21f, 0.62f, 0.85f, 1.05f, 0.88f, showClutch, 0, AnalogAxis.CLUTCH_RY_POS, "CLUTCH"),

        // Ergonomic Thumb Paddle Shifters (L1 Downshift / R1 Upshift)
        ControlItem("race_shift_dn", ControlType.BUTTON, 0.27f, 0.32f, 1.35f, 0.90f, 0.90f, true, Protocol.BTN_L1, AnalogAxis.NONE, "L1  DN"),
        ControlItem("race_shift_up", ControlType.BUTTON, 0.73f, 0.32f, 1.35f, 0.90f, 0.90f, true, Protocol.BTN_R1, AnalogAxis.NONE, "UP  R1"),

        // Compact Cockpit Action Buttons (DRS, ERS, Camera, Look Back, Pause)
        ControlItem("race_drs", ControlType.BUTTON, 0.75f, 0.62f, 1.05f, 0.88f, 0.90f, true, Protocol.BTN_TRIANGLE, AnalogAxis.NONE, "DRS"),
        ControlItem("race_ers", ControlType.BUTTON, 0.75f, 0.82f, 1.05f, 0.88f, 0.90f, true, Protocol.BTN_CROSS, AnalogAxis.NONE, "ERS"),
        ControlItem("race_cam", ControlType.BUTTON, 0.34f, 0.82f, 0.95f, 0.82f, 0.85f, true, Protocol.BTN_SQUARE, AnalogAxis.NONE, "CAM"),
        ControlItem("race_mfd", ControlType.BUTTON, 0.60f, 0.82f, 0.95f, 0.82f, 0.85f, true, Protocol.BTN_CIRCLE, AnalogAxis.NONE, "MFD"),
        ControlItem("race_pause", ControlType.BUTTON, 0.50f, 0.84f, 0.82f, 0.70f, 0.80f, true, Protocol.BTN_OPTIONS, AnalogAxis.NONE, "PAUSE"),

        // One-Tap Zero / Recenter Steering Calibration
        ControlItem("race_recenter", ControlType.BUTTON, 0.50f, 0.36f, 1.30f, 0.76f, 0.88f, true, 0, AnalogAxis.NONE, "RECENTER", isActionRecenter = true)
    )

    fun createBuiltInPresets(): List<ControllerProfile> {
        val ps5 = ControllerProfile(
            id = "preset_default_ps5",
            name = "Default PS5",
            controllerControls = defaultPs5Controls(),
            racingControls = defaultRacingControls(showClutch = false),
            tuning = ProfileTuning()
        )

        val f1Sim = ControllerProfile(
            id = "preset_f1_sim",
            name = "F1 Sim",
            controllerControls = defaultPs5Controls(),
            racingControls = defaultRacingControls(showClutch = false),
            tuning = ProfileTuning(
                maxLockAngleDeg = 35.0f,
                steeringDeadzoneDeg = 1.5f,
                steeringGamma = 0.95f,
                steeringGain = 1.20f,
                oneEuroMinCutoff = 1.5f,
                oneEuroBeta = 0.10f,
                pauseWhenLaidFlat = true,
                throttleAnalogEnabled = true,
                brakeAnalogEnabled = true,
                clutchAnalogEnabled = false,
                pedalGridStepPercent = 25,
                pedalSnapToSteps = false,
                pedalHapticDetents = true,
                volumeKeysEnabled = true,
                volumeUpButtonMask = Protocol.BTN_R1,
                volumeDownButtonMask = Protocol.BTN_L1
            )
        )

        val manualClutch = ControllerProfile(
            id = "preset_manual_clutch",
            name = "Manual Clutch Sim",
            controllerControls = defaultPs5Controls(),
            racingControls = defaultRacingControls(showClutch = true),
            tuning = ProfileTuning(
                maxLockAngleDeg = 55.0f,
                steeringDeadzoneDeg = 1.2f,
                steeringGamma = 1.00f,
                steeringGain = 1.10f,
                oneEuroMinCutoff = 1.5f,
                oneEuroBeta = 0.09f,
                pauseWhenLaidFlat = true,
                throttleAnalogEnabled = true,
                brakeAnalogEnabled = true,
                clutchAnalogEnabled = true,
                pedalGridStepPercent = 10,
                pedalSnapToSteps = false,
                pedalHapticDetents = true,
                volumeKeysEnabled = true,
                volumeUpButtonMask = Protocol.BTN_R1,
                volumeDownButtonMask = Protocol.BTN_L1
            )
        )

        val fightingControls = defaultPs5Controls().apply {
            // Enlarge D-Pad and face buttons and add two ergonomic multi-button Combo macros
            find { it.id == "ps_dpad" }?.apply { widthScale = 1.25f; heightScale = 1.25f }
            find { it.id == "ps_cross" }?.apply { widthScale = 1.1f; heightScale = 1.1f }
            find { it.id == "ps_circle" }?.apply { widthScale = 1.1f; heightScale = 1.1f }
            find { it.id == "ps_square" }?.apply { widthScale = 1.1f; heightScale = 1.1f }
            find { it.id == "ps_triangle" }?.apply { widthScale = 1.1f; heightScale = 1.1f }
            add(
                ControlItem(
                    id = "fg_combo_l1r1",
                    controlType = ControlType.BUTTON,
                    xPercent = 0.67f,
                    yPercent = 0.44f,
                    widthScale = 1.05f,
                    heightScale = 0.78f,
                    opacity = 0.90f,
                    visible = true,
                    mappedButtonMask = Protocol.BTN_L1 or Protocol.BTN_R1,
                    customLabel = "L1+R1"
                )
            )
            add(
                ControlItem(
                    id = "fg_combo_sqtri",
                    controlType = ControlType.BUTTON,
                    xPercent = 0.67f,
                    yPercent = 0.58f,
                    widthScale = 1.05f,
                    heightScale = 0.78f,
                    opacity = 0.90f,
                    visible = true,
                    mappedButtonMask = Protocol.BTN_SQUARE or Protocol.BTN_TRIANGLE,
                    customLabel = "□+△"
                )
            )
        }

        val fighting = ControllerProfile(
            id = "preset_fighting",
            name = "Fighting Games",
            controllerControls = fightingControls,
            racingControls = defaultRacingControls(showClutch = false),
            tuning = ProfileTuning(
                volumeKeysEnabled = true,
                volumeUpButtonMask = Protocol.BTN_R1,
                volumeDownButtonMask = Protocol.BTN_L1
            )
        )

        return listOf(ps5, f1Sim, manualClutch, fighting)
    }

    /** Formats a button bitmask (single or combo) into a compact readable label. */
    fun formatButtonMask(mask: Int): String {
        if (mask == 0) return "NONE"
        val parts = ArrayList<String>(4)
        if ((mask and Protocol.BTN_CROSS) != 0) parts.add("✕")
        if ((mask and Protocol.BTN_CIRCLE) != 0) parts.add("○")
        if ((mask and Protocol.BTN_SQUARE) != 0) parts.add("□")
        if ((mask and Protocol.BTN_TRIANGLE) != 0) parts.add("△")
        if ((mask and Protocol.BTN_L1) != 0) parts.add("L1")
        if ((mask and Protocol.BTN_R1) != 0) parts.add("R1")
        if ((mask and Protocol.BTN_L3) != 0) parts.add("L3")
        if ((mask and Protocol.BTN_R3) != 0) parts.add("R3")
        if ((mask and Protocol.BTN_DPAD_UP) != 0) parts.add("UP")
        if ((mask and Protocol.BTN_DPAD_DOWN) != 0) parts.add("DN")
        if ((mask and Protocol.BTN_DPAD_LEFT) != 0) parts.add("LT")
        if ((mask and Protocol.BTN_DPAD_RIGHT) != 0) parts.add("RT")
        if ((mask and Protocol.BTN_CREATE) != 0) parts.add("SHARE")
        if ((mask and Protocol.BTN_OPTIONS) != 0) parts.add("OPT")
        if ((mask and Protocol.BTN_PS) != 0) parts.add("PS")
        if ((mask and Protocol.BTN_TOUCHPAD) != 0) parts.add("PAD")
        return parts.joinToString("+")
    }
}
