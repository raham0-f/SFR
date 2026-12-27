package com.apexpad.client.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.apexpad.client.model.AnalogAxis
import com.apexpad.client.model.ControllerProfile
import com.apexpad.client.model.DefaultProfiles
import com.apexpad.client.model.EcoStandController
import com.apexpad.client.model.ProfileManager
import com.apexpad.client.network.ApexPadRuntime
import com.apexpad.client.network.DiscoveryClient
import com.apexpad.client.network.UdpTransportEngine
import com.apexpad.client.protocol.Protocol
import com.apexpad.client.sensor.GyroAimMode
import com.apexpad.client.sensor.SteeringPreset
import com.apexpad.client.sensor.SteeringSensorEngine
import com.apexpad.client.theme.ApexTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Native lightweight modal dialogs for:
 *  1. Manual / Quick Connection Setup
 *  2. Profile Manager (Switch, New, Duplicate, Rename, Delete)
 *  3. Per-Profile Tuning & F1 Steering Settings featuring:
 *     - 3 One-Tap Steering Presets (F1 Fast ±30°, Balanced ±45°, Sim Precision ±70°)
 *     - Live Steering Lock Test Preview Bar (tilt phone while tuning to see 100% lock!)
 *     - Plain-language labels + Hold-to-Read `!` Info Tooltip popovers on EVERY steering setting
 */
object SettingsAndProfileDialogs {

    private val mainHandler = Handler(Looper.getMainLooper())

    fun showConnectionDialog(
        context: Context,
        currentHost: String,
        currentPort: Int,
        currentMode: UdpTransportEngine.TransportMode,
        activeEmuMode: Byte,
        onScanQrRequested: () -> Unit,
        onConnectRequested: (host: String, port: Int, mode: UdpTransportEngine.TransportMode) -> Unit,
        onEmulationModeSelected: (Byte) -> Unit,
        onDialogStateChanged: (open: Boolean) -> Unit
    ) {
        onDialogStateChanged(true)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        var dialogRef: AlertDialog? = null

        val quickRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val qrBtn = Button(context).apply {
            text = "Scan QR"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                dialogRef?.dismiss()
                onScanQrRequested()
            }
        }
        val adbBtn = Button(context).apply {
            text = "USB ADB (127.0.0.1)"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                onConnectRequested("127.0.0.1", currentPort, UdpTransportEngine.TransportMode.ADB_TCP)
                dialogRef?.dismiss()
            }
        }
        quickRow.addView(qrBtn)
        quickRow.addView(adbBtn)
        root.addView(quickRow)

        val discoverBtn = Button(context).apply { text = "Auto-Discover PC on Wi-Fi / USB LAN" }
        val discoveredBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        discoverBtn.setOnClickListener {
            discoverBtn.isEnabled = false
            discoverBtn.text = "Scanning LAN..."
            discoveredBox.removeAllViews()
            Thread {
                val found = DiscoveryClient.discoverServers(currentPort, timeoutMs = 900)
                mainHandler.post {
                    discoverBtn.isEnabled = true
                    discoverBtn.text = "Auto-Discover PC on Wi-Fi / USB LAN"
                    discoveredBox.removeAllViews()
                    if (found.isEmpty()) {
                        discoveredBox.addView(TextView(context).apply {
                            text = "No PC responded. Ensure SFR is running and allowed in Firewall."
                            textSize = 11.5f
                            setPadding(dp(4), dp(4), dp(4), dp(4))
                        })
                    } else {
                        for (srv in found) {
                            discoveredBox.addView(Button(context).apply {
                                text = "${srv.hostName}  •  ${srv.ipAddress}:${srv.udpPort} (${srv.activeSlots}/4)"
                                isAllCaps = false
                                setOnClickListener {
                                    onConnectRequested(srv.ipAddress, srv.udpPort, UdpTransportEngine.TransportMode.UDP)
                                    dialogRef?.dismiss()
                                }
                            })
                        }
                    }
                }
            }.start()
        }
        root.addView(discoverBtn)
        root.addView(discoveredBox)

        val ipInput = EditText(context).apply {
            hint = "PC IPv4 Address (e.g. 192.168.1.42)"
            setText(currentHost)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val portInput = EditText(context).apply {
            hint = "Port (27015)"
            setText(currentPort.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val macInput = EditText(context).apply {
            hint = "PC MAC for Wake-on-LAN (AA:BB:CC:DD:EE:FF)"
            setText(ApexPadRuntime.savedPcMac)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        root.addView(TextView(context).apply { text = "Manual Server Address"; textSize = 12f })
        root.addView(ipInput)
        root.addView(portInput)
        root.addView(TextView(context).apply {
            text = "PC Physical MAC (Auto-detected for Wake-on-LAN)"
            textSize = 11.5f
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(macInput)

        val transportGroup = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val rbUdp = RadioButton(context).apply { id = 1001; text = "UDP (Wi-Fi / USB RNDIS)" }
        val rbTcp = RadioButton(context).apply { id = 1002; text = "ADB Reverse TCP" }
        transportGroup.addView(rbUdp)
        transportGroup.addView(rbTcp)
        transportGroup.check(if (currentMode == UdpTransportEngine.TransportMode.ADB_TCP) rbTcp.id else rbUdp.id)
        root.addView(transportGroup)

        root.addView(TextView(context).apply {
            text = "Virtual PC Controller Emulation Mode"
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
        })
        val emuGroup = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val rbX360 = RadioButton(context).apply { id = 2001; text = "Xbox 360 (16-bit F1)" }
        val rbDs4 = RadioButton(context).apply { id = 2002; text = "DualShock 4 (DS4)" }
        emuGroup.addView(rbX360)
        emuGroup.addView(rbDs4)
        emuGroup.check(if (activeEmuMode == Protocol.EMU_MODE_DS4) rbDs4.id else rbX360.id)
        emuGroup.setOnCheckedChangeListener { _, checkedId ->
            val modeByte = if (checkedId == rbDs4.id) Protocol.EMU_MODE_DS4 else Protocol.EMU_MODE_XBOX360
            onEmulationModeSelected(modeByte)
        }
        root.addView(emuGroup)

        val scroll = ScrollView(context).apply { addView(root) }
        dialogRef = AlertDialog.Builder(context)
            .setTitle("Connect to SFR PC")
            .setView(scroll)
            .setPositiveButton("Connect") { _, _ ->
                val host = ipInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull() ?: Protocol.DEFAULT_SERVER_PORT
                val macStr = macInput.text.toString().trim()
                if (macStr.isNotEmpty()) {
                    ApexPadRuntime.saveManualPcMac(macStr)
                }
                val mode = if (transportGroup.checkedRadioButtonId == rbTcp.id) {
                    UdpTransportEngine.TransportMode.ADB_TCP
                } else {
                    UdpTransportEngine.TransportMode.UDP
                }
                if (host.isNotEmpty()) {
                    onConnectRequested(host, port.coerceIn(1024, 65535), mode)
                }
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener { onDialogStateChanged(false) }
            .show()
    }

    fun showProfileDialog(
        context: Context,
        profileManager: ProfileManager,
        onProfileActivated: (ControllerProfile) -> Unit,
        onDialogStateChanged: (open: Boolean) -> Unit
    ) {
        onDialogStateChanged(true)
        val profiles = profileManager.listProfiles()
        val activeId = profileManager.getActiveProfileId()
        val labels = profiles.map { p ->
            if (p.id == activeId) "${p.name}  [Active]" else p.name
        }.toTypedArray()

        val activeIndex = profiles.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
        var selectedIdx = activeIndex

        AlertDialog.Builder(context)
            .setTitle("Controller Profiles")
            .setSingleChoiceItems(labels, activeIndex) { _, which -> selectedIdx = which }
            .setPositiveButton("Load") { _, _ ->
                val chosen = profiles.getOrNull(selectedIdx) ?: return@setPositiveButton
                profileManager.setActiveProfile(chosen.id)?.let(onProfileActivated)
            }
            .setNeutralButton("Manage...") { _, _ ->
                val chosen = profiles.getOrNull(selectedIdx) ?: return@setNeutralButton
                showProfileManageActions(context, profileManager, chosen, onProfileActivated, onDialogStateChanged)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { onDialogStateChanged(false) }
            .show()
    }

    private fun showProfileManageActions(
        context: Context,
        profileManager: ProfileManager,
        target: ControllerProfile,
        onProfileActivated: (ControllerProfile) -> Unit,
        onDialogStateChanged: (open: Boolean) -> Unit
    ) {
        onDialogStateChanged(true)
        val actions = arrayOf("New Profile", "Duplicate '${target.name}'", "Rename '${target.name}'", "Delete '${target.name}'")
        AlertDialog.Builder(context)
            .setTitle("Manage Profile")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> promptText(context, "New Profile Name", "My Custom Setup", onDialogStateChanged) { name ->
                        val created = profileManager.createProfile(name)
                        profileManager.setActiveProfile(created.id)?.let(onProfileActivated)
                    }
                    1 -> promptText(context, "Duplicate Profile Name", "${target.name} Copy", onDialogStateChanged) { name ->
                        val dup = profileManager.duplicateProfile(target.id, name)
                        if (dup != null) profileManager.setActiveProfile(dup.id)?.let(onProfileActivated)
                    }
                    2 -> promptText(context, "Rename Profile", target.name, onDialogStateChanged) { name ->
                        val renamed = profileManager.renameProfile(target.id, name)
                        if (renamed != null && target.id == profileManager.getActiveProfileId()) {
                            onProfileActivated(renamed)
                        }
                    }
                    3 -> {
                        if (profileManager.deleteProfile(target.id)) {
                            onProfileActivated(profileManager.getActiveProfile())
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { onDialogStateChanged(false) }
            .show()
    }

    private fun promptText(
        context: Context,
        title: String,
        initial: String,
        onDialogStateChanged: (open: Boolean) -> Unit,
        onConfirm: (String) -> Unit
    ) {
        onDialogStateChanged(true)
        val input = EditText(context).apply {
            setText(initial)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(context)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) onConfirm(text)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { onDialogStateChanged(false) }
            .show()
    }

    /**
     * Full Profile Settings dialog featuring:
     *  - 3 One-Tap Steering Presets (F1 Fast ±30°, Balanced ±45°, Sim Precision ±70°)
     *  - Live Steering Lock Test Preview Bar (tilt phone right inside settings!)
     *  - Plain-language labels + Hold-to-Read `!` Info Tooltips on EVERY steering setting
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showSettingsDialog(
        context: Context,
        profile: ControllerProfile,
        isFlipped180: Boolean,
        onProfileSettingsUpdated: (ControllerProfile) -> Unit,
        onDialogStateChanged: (open: Boolean) -> Unit,
        onOpenNetworkDiagnostics: (() -> Unit)? = null,
        onExportBackupRequested: (() -> Unit)? = null,
        onImportBackupRequested: (() -> Unit)? = null,
        onSyncDeckNowRequested: (() -> Unit)? = null
    ) {
        onDialogStateChanged(true)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val edited = profile.deepCopy()
        val t = edited.tuning

        // Dedicated temporary preview sensor engine so user sees live 100% steering lock while tuning!
        val previewSensor = SteeringSensorEngine(context).apply {
            setFlipped180(isFlipped180)
        }
        val steeringCurveView = InputCurveView(context).apply {
            setCaption("F1 STEERING RESPONSE CURVE  (TILT LIVE)")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(104)
            ).apply { bottomMargin = dp(8) }
        }
        val gyroCurveView = InputCurveView(context).apply {
            setCaption("GYRO AIM RESPONSE CURVE  (ROTATE LIVE)")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(96)
            ).apply { bottomMargin = dp(8) }
        }
        fun syncPreviewMath() {
            previewSensor.math.configure(
                maxLockAngleDeg = t.maxLockAngleDeg,
                deadzoneDeg = t.steeringDeadzoneDeg,
                gamma = t.steeringGamma,
                oneEuroMinCutoff = t.oneEuroMinCutoff,
                oneEuroBeta = t.oneEuroBeta,
                pauseWhenLaidFlat = t.pauseWhenLaidFlat,
                steeringGain = t.steeringGain
            )
            steeringCurveView.updateParameters(
                deadzoneNorm = (t.steeringDeadzoneDeg / t.maxLockAngleDeg.coerceAtLeast(15f)).coerceIn(0f, 0.45f),
                gamma = t.steeringGamma,
                gain = t.steeringGain
            )
            gyroCurveView.updateParameters(
                deadzoneNorm = (t.gyroAimDeadzoneDps / 90f).coerceIn(0f, 0.35f),
                gamma = 1.0f,
                gain = ((t.gyroAimSensitivityX + t.gyroAimSensitivityY) * 0.5f).coerceIn(0.2f, 3.0f)
            )
        }
        syncPreviewMath()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }

        val pal = ApexTheme.current

        fun addSection(title: String, target: LinearLayout = root) {
            target.addView(TextView(context).apply {
                text = title
                setTextColor(pal.accent)
                textSize = 13.5f
                paint.isFakeBoldText = true
                setPadding(0, dp(10), 0, dp(5))
            })
        }

        // Hold-to-read `!` circular info icon with clean floating tooltip popover
        var activeTooltip: PopupWindow? = null
        fun makeHoldInfoIcon(tooltipText: String): TextView {
            return TextView(context).apply {
                text = "!"
                gravity = Gravity.CENTER
                textSize = 11.5f
                paint.isFakeBoldText = true
                setTextColor(pal.accent)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(pal.cardSub)
                    setStroke(dp(1), pal.accent)
                }
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                    marginStart = dp(8)
                }
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                            activeTooltip?.dismiss()
                            val tipView = TextView(context).apply {
                                text = tooltipText
                                setTextColor(pal.textPrimary)
                                textSize = 12f
                                setPadding(dp(12), dp(9), dp(12), dp(9))
                                maxWidth = dp(270)
                                background = GradientDrawable().apply {
                                    setColor(pal.alertFill)
                                    setStroke(dp(1), pal.accent)
                                    cornerRadius = dp(10).toFloat()
                                }
                            }
                            val popup = PopupWindow(
                                tipView,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                false
                            ).apply {
                                isOutsideTouchable = true
                                elevation = dp(8).toFloat()
                            }
                            popup.showAsDropDown(v, -dp(210), dp(4))
                            activeTooltip = popup
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            activeTooltip?.dismiss()
                            activeTooltip = null
                            true
                        }
                        else -> true
                    }
                }
            }
        }

        // Helper returning a binding handle so one-tap presets immediately sync slider thumbs & labels
        data class SliderHandle(val setValue: (Float) -> Unit)

        fun addSlider(
            label: String,
            minVal: Float,
            maxVal: Float,
            step: Float,
            current: Float,
            format: (Float) -> String,
            tooltip: String? = null,
            target: LinearLayout = root,
            onValue: (Float) -> Unit
        ): SliderHandle {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(3), 0, dp(7))
            }
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val header = TextView(context).apply {
                text = "$label: ${format(current)}"
                textSize = 12.5f
                fontFeatureSettings = "tnum"
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            headerRow.addView(header)
            if (tooltip != null) {
                headerRow.addView(makeHoldInfoIcon(tooltip))
            }

            val stepsCount = ((maxVal - minVal) / step).roundToInt().coerceAtLeast(1)
            var suppress = false
            val seek = SeekBar(context).apply {
                max = stepsCount
                progress = ((current - minVal) / step).roundToInt().coerceIn(0, stepsCount)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        if (suppress) return
                        val v = (minVal + p * step).coerceIn(minVal, maxVal)
                        header.text = "$label: ${format(v)}"
                        onValue(v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            row.addView(headerRow)
            row.addView(seek)
            target.addView(row)

            return SliderHandle { newVal ->
                val clamped = newVal.coerceIn(minVal, maxVal)
                suppress = true
                seek.progress = ((clamped - minVal) / step).roundToInt().coerceIn(0, stepsCount)
                header.text = "$label: ${format(clamped)}"
                suppress = false
            }
        }

        fun addCheck(
            label: String,
            checked: Boolean,
            tooltip: String? = null,
            target: LinearLayout = root,
            onChange: (Boolean) -> Unit
        ): CheckBox {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cb = CheckBox(context).apply {
                text = label
                isChecked = checked
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnCheckedChangeListener { _, v -> onChange(v) }
            }
            row.addView(cb)
            if (tooltip != null) {
                row.addView(makeHoldInfoIcon(tooltip))
            }
            target.addView(row)
            return cb
        }

        // ====================================================================
        // 1. F1 PHYSICAL STEERING WHEEL (Presets + Live Test Bar + Hold `!` Info)
        // ====================================================================
        addSection("F1 Physical Steering Wheel  (Hold ! for help)")

        // Live Steering Lock Test Bar (tilt phone right now to see 100% lock!)
        val previewRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val previewBar = SteeringPreviewBarView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(8) }
        }
        val recenterPreviewBtn = Button(context).apply {
            text = "Zero"
            isAllCaps = false
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { previewSensor.recenter() }
        }
        previewRow.addView(previewBar)
        previewRow.addView(recenterPreviewBtn)
        root.addView(previewRow)
        root.addView(steeringCurveView)

        previewSensor.outputListener = object : SteeringSensorEngine.SteeringOutputListener {
            override fun onSteeringUpdated(
                lx: Short, gyroX: Short, gyroY: Short, gyroZ: Short,
                accelX: Short, accelY: Short, accelZ: Short
            ) {
                previewBar.updateLiveState(
                    normalizedSteer = previewSensor.math.normalizedSteering,
                    rawAngleDeg = previewSensor.math.rawAngleDeg,
                    pausedFlat = previewSensor.math.isPausedFlat
                )
                val rawNorm = (previewSensor.math.rawAngleDeg / t.maxLockAngleDeg.coerceAtLeast(15f)).coerceIn(-1f, 1f)
                val gyroNorm = ((gyroZ.toFloat() / Protocol.GYRO_SCALE_LSB_PER_DPS) / 90f).coerceIn(-1f, 1f)
                steeringCurveView.post {
                    steeringCurveView.updateLiveInput(rawNorm)
                    gyroCurveView.updateLiveInput(gyroNorm)
                }
            }
        }
        previewSensor.start(enableRawImuForDsu = true, enableSteeringFusion = true)

        // 3 One-Tap Steering Presets
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        lateinit var hLock: SliderHandle
        lateinit var hGamma: SliderHandle
        lateinit var hGain: SliderHandle
        lateinit var hDz: SliderHandle
        lateinit var hSmooth: SliderHandle
        lateinit var hSnap: SliderHandle

        for (preset in SteeringPreset.entries) {
            presetRow.addView(Button(context).apply {
                text = preset.displayName
                isAllCaps = false
                textSize = 10.5f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    t.maxLockAngleDeg = preset.maxLockAngleDeg
                    t.steeringDeadzoneDeg = preset.deadzoneDeg
                    t.steeringGamma = preset.gamma
                    t.steeringGain = preset.gain
                    t.oneEuroMinCutoff = preset.oneEuroMinCutoff
                    t.oneEuroBeta = preset.oneEuroBeta
                    hLock.setValue(t.maxLockAngleDeg)
                    hGamma.setValue(t.steeringGamma)
                    hGain.setValue(t.steeringGain)
                    hDz.setValue(t.steeringDeadzoneDeg)
                    hSmooth.setValue(t.oneEuroMinCutoff)
                    hSnap.setValue(t.oneEuroBeta)
                    syncPreviewMath()
                }
            })
        }
        root.addView(presetRow)

        hLock = addSlider(
            label = "Full-Turn Angle",
            minVal = 15f, maxVal = 90f, step = 1f, current = t.maxLockAngleDeg,
            format = { "±${it.roundToInt()}°" },
            tooltip = "How far you tilt the phone to reach 100% full steering lock.\n• Lower (25°–35°): rapid F1 hairpins with quick wrist turns.\n• Higher (60°–80°): wider wheel throw for gradual sim control."
        ) {
            t.maxLockAngleDeg = it
            syncPreviewMath()
        }

        hGamma = addSlider(
            label = "Turn-In Speed",
            minVal = 0.50f, maxVal = 2.00f, step = 0.05f, current = t.steeringGamma,
            format = { String.format("%.2f", it) },
            tooltip = "Shapes how quickly steering builds from center to full lock.\n• Below 1.0 (e.g. 0.85–0.95): reaches full turn faster and more aggressively.\n• Above 1.0 (e.g. 1.2–1.5): softer, calmer center for long straights."
        ) {
            t.steeringGamma = it
            syncPreviewMath()
        }

        hGain = addSlider(
            label = "Steering Gain",
            minVal = 1.00f, maxVal = 2.50f, step = 0.05f, current = t.steeringGain,
            format = { String.format("%.2fx", it) },
            tooltip = "Multiplies steering sensitivity across the entire turn.\n• Raise (1.2x–1.8x) if corners feel slow or you want to hit 100% lock earlier.\n• Keep at 1.0x for strict 1:1 angle mapping."
        ) {
            t.steeringGain = it
            syncPreviewMath()
        }

        hDz = addSlider(
            label = "Center Steadiness (Deadzone)",
            minVal = 0.0f, maxVal = 5.0f, step = 0.1f, current = t.steeringDeadzoneDeg,
            format = { String.format("%.1f°", it) },
            tooltip = "Small neutral buffer around straight-ahead where tiny accidental tilts are ignored.\n• Raise (1.5°–2.5°) if the car drifts slightly on straights.\n• Lower (0.5°–1.0°) for razor-sharp center response."
        ) {
            t.steeringDeadzoneDeg = it
            syncPreviewMath()
        }

        addCheck(
            label = "Auto-Center on Desk (Flat Auto-Pause)",
            checked = t.pauseWhenLaidFlat,
            tooltip = "Automatically centers steering to 0% when you set the phone flat on a desk so menus/cars don't turn on their own.\n• Turn OFF only if you mount the phone flat on a horizontal swivel stand."
        ) {
            t.pauseWhenLaidFlat = it
            syncPreviewMath()
        }

        // ====================================================================
        // 1b. LIVE F1 / FORZA TELEMETRY HUD & SMART HAPTICS (v2.5 Part 2)
        // ====================================================================
        addSection("Live F1 / Forza Telemetry & Smart Haptics")
        addCheck(
            label = "Show Live RPM / Gear / DRS Strip in F1 Mode",
            checked = t.f1TelemetryHudEnabled,
            tooltip = "Displays a compact 15-LED shift bar, live gear, speed, and DRS indicator at the top of F1 Mode whenever F1 (UDP 20777) or Forza (UDP 5300) telemetry is active. Auto-hides when no game is sending telemetry."
        ) {
            t.f1TelemetryHudEnabled = it
        }
        addSlider(
            label = "Smart Haptics Master Intensity",
            minVal = 0.0f, maxVal = 1.0f, step = 0.05f, current = t.racingHapticIntensity,
            format = { "${(it * 100f).roundToInt()}%" },
            tooltip = "Master strength for F1/Forza shift tick, brake lockup shudder, and kerb vibration."
        ) {
            t.racingHapticIntensity = it
        }
        addCheck("Gear Shift Tick (crisp 12ms pulse at redline)", t.racingHapticShiftTick) {
            t.racingHapticShiftTick = it
        }
        addCheck("Brake / Wheel Lock Shudder", t.racingHapticWheelLock) {
            t.racingHapticWheelLock = it
        }
        addCheck("Kerb / Rumble Strip Feedback", t.racingHapticKerb) {
            t.racingHapticKerb = it
        }

        // ====================================================================
        // 2. GRADUATED PEDALS & CLUTCH (Everyday Controls)
        // ====================================================================
        addSection("Graduated Pedals & Clutch")
        addCheck("Throttle (R2) Graduated Analog % Mode", t.throttleAnalogEnabled) {
            t.throttleAnalogEnabled = it
            edited.racingControls.firstOrNull { c -> c.mappedAnalogAxis == AnalogAxis.R2_THROTTLE }?.pedalAnalogOverride = it
        }
        addCheck("Brake (L2) Graduated Analog % Mode", t.brakeAnalogEnabled) {
            t.brakeAnalogEnabled = it
            edited.racingControls.firstOrNull { c -> c.mappedAnalogAxis == AnalogAxis.L2_BRAKE }?.pedalAnalogOverride = it
        }
        addCheck("Enable 3rd Analog Slider (Clutch / Handbrake -> RY+)", t.clutchAnalogEnabled) {
            t.clutchAnalogEnabled = it
            edited.racingControls.firstOrNull { c ->
                c.mappedAnalogAxis == AnalogAxis.CLUTCH_RY_POS || c.mappedAnalogAxis == AnalogAxis.HANDBRAKE_RY_POS
            }?.apply {
                visible = it
                pedalAnalogOverride = it
            }
        }

        // ====================================================================
        // 2b. SHOOTER GYRO AIMING (PS5 CONTROLLER MODE & DSU)
        // ====================================================================
        addSection("Shooter Gyro Aiming — PS5 Mode  (Hold ! for help)")

        val gyroModeHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        gyroModeHeader.addView(TextView(context).apply {
            text = "Gyro Aim Activation"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        gyroModeHeader.addView(
            makeHoldInfoIcon(
                "Controls when tilting the phone moves your aim (Right Stick):\n" +
                    "• Off: thumbstick only (6-axis IMU still streams to Windows DSU).\n" +
                    "• ADS Hold (L2): activates automatically while aiming down sights.\n" +
                    "• Hold R1: activates while holding R1/RB.\n" +
                    "• Always On: continuous fine gyro aiming."
            )
        )
        root.addView(gyroModeHeader)

        val gyroModeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        val gyroModeButtons = ArrayList<Button>(4)
        fun refreshGyroModeButtons() {
            for ((idx, m) in GyroAimMode.entries.withIndex()) {
                val selected = (t.gyroAimMode == m)
                gyroModeButtons[idx].alpha = if (selected) 1.0f else 0.55f
                gyroModeButtons[idx].paint.isFakeBoldText = selected
            }
        }
        for (m in GyroAimMode.entries) {
            val b = Button(context).apply {
                text = m.shortLabel
                isAllCaps = false
                textSize = 10.5f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(3)
                }
                setOnClickListener {
                    t.gyroAimMode = m
                    refreshGyroModeButtons()
                }
            }
            gyroModeButtons.add(b)
            gyroModeRow.addView(b)
        }
        refreshGyroModeButtons()
        root.addView(gyroModeRow)
        root.addView(gyroCurveView)

        addSlider(
            label = "Horizontal Aim Speed",
            minVal = 0.20f, maxVal = 3.00f, step = 0.05f, current = t.gyroAimSensitivityX,
            format = { String.format("%.2fx", it) },
            tooltip = "How fast left/right phone turns rotate the camera horizontally.\n• Lower (0.6x–1.0x): steady long-range sniper micro-adjustments.\n• Higher (1.5x–2.5x): faster close-quarters flicks."
        ) {
            t.gyroAimSensitivityX = it
            syncPreviewMath()
        }

        addSlider(
            label = "Vertical Aim Speed",
            minVal = 0.20f, maxVal = 3.00f, step = 0.05f, current = t.gyroAimSensitivityY,
            format = { String.format("%.2fx", it) },
            tooltip = "How fast tilting the phone up/down aims vertically.\n• Often feels best slightly lower than horizontal speed (e.g. 0.8x) to keep headshots level."
        ) {
            t.gyroAimSensitivityY = it
            syncPreviewMath()
        }

        // ====================================================================
        // 3. HARDWARE VOLUME KEYS, TRACKPAD & ECO DESK STAND
        // ====================================================================
        addSection("Volume Keys, Trackpad & Eco Stand")
        addCheck("Use Volume Up / Down as Tactile Game Buttons", t.volumeKeysEnabled) {
            t.volumeKeysEnabled = it
        }

        val volRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        volRow.addView(Button(context).apply {
            text = "Vol+: ${DefaultProfiles.formatButtonMask(t.volumeUpButtonMask)}"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                pickButtonMask(context, "Map Physical Volume UP", t.volumeUpButtonMask) { mask ->
                    t.volumeUpButtonMask = mask
                    text = "Vol+: ${DefaultProfiles.formatButtonMask(mask)}"
                }
            }
        })
        volRow.addView(Button(context).apply {
            text = "Vol-: ${DefaultProfiles.formatButtonMask(t.volumeDownButtonMask)}"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                pickButtonMask(context, "Map Physical Volume DOWN", t.volumeDownButtonMask) { mask ->
                    t.volumeDownButtonMask = mask
                    text = "Vol-: ${DefaultProfiles.formatButtonMask(mask)}"
                }
            }
        })
        root.addView(volRow)

        addCheck("AMOLED Dim Mode (#000000 wireframe + low brightness)", t.amoledDimMode) {
            t.amoledDimMode = it
        }
        addSlider(
            label = "Eco Stand Backlight Dim Floor",
            minVal = EcoStandController.MIN_DIM_FLOOR,
            maxVal = EcoStandController.MAX_DIM_FLOOR,
            step = 0.01f,
            current = t.ecoStandDimBrightness,
            format = { "${(it * 100f).roundToInt()}%" },
            tooltip = "Screen brightness floor used ONLY when Eco Stand Mode (Mode B) or Android Screen Saver is active. Double-tap anywhere in Eco Stand to peek at full brightness for 5 seconds."
        ) {
            t.ecoStandDimBrightness = it
        }
        addSlider("Trackpad Cursor Sensitivity", 0.5f, 3.0f, 0.05f, t.trackpadSensitivity, { String.format("%.2fx", it) }) {
            t.trackpadSensitivity = it
        }
        addCheck("Trackpad Bottom Left / Right Click Bars", t.trackpadShowClickZones) {
            t.trackpadShowClickZones = it
        }
        addCheck("Trackpad Auto-Rotate (All 4 Orientations when Unlocked)", t.trackpadAutoRotate) {
            t.trackpadAutoRotate = it
        }
        addCheck("Trackpad 3-Finger & 4-Finger Windows 11 Gestures", t.trackpadMultiFingerGestures) {
            t.trackpadMultiFingerGestures = it
        }
        addCheck(
            label = "Auto-Profile Switching (follows active PC window when Unlocked)",
            checked = t.autoProfileSwitchingEnabled,
            tooltip = "When enabled, SFR automatically switches mode/profile when your PC focuses a matching game or app (e.g. F1_24.exe -> F1 Sim). Completely paused whenever Mode Lock is active."
        ) {
            t.autoProfileSwitchingEnabled = it
        }

        // ====================================================================
        // 4. PROGRESSIVE DISCLOSURE — COLLAPSIBLE ADVANCED TUNING DRAWER (Part 1.4)
        // ====================================================================
        val advDrawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(4), dp(6))
        }
        val advToggleBtn = Button(context).apply {
            text = "▶  Advanced Tuning, Diagnostics & Backup"
            isAllCaps = false
            textSize = 12f
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                val nowOpen = (advDrawer.visibility != View.VISIBLE)
                advDrawer.visibility = if (nowOpen) View.VISIBLE else View.GONE
                text = if (nowOpen) {
                    "▼  Advanced Tuning, Diagnostics & Backup"
                } else {
                    "▶  Advanced Tuning, Diagnostics & Backup"
                }
            }
        }
        root.addView(advToggleBtn)
        root.addView(advDrawer)

        addSection("One-Euro Filter & Steering Dynamics", target = advDrawer)
        hSmooth = addSlider(
            label = "Hand-Shake Smoothing (MinCutoff)",
            minVal = 0.2f, maxVal = 5.0f, step = 0.1f, current = t.oneEuroMinCutoff,
            format = { String.format("%.1f Hz", it) },
            tooltip = "Filters out small hand tremors when holding the wheel steady.\n• Lower (0.8–1.5 Hz): rock-steady straights.\n• Higher (2.5–4.0 Hz): raw, unfiltered sensor response.",
            target = advDrawer
        ) {
            t.oneEuroMinCutoff = it
            syncPreviewMath()
        }
        hSnap = addSlider(
            label = "Quick-Snap Response (Beta)",
            minVal = 0.0f, maxVal = 0.40f, step = 0.01f, current = t.oneEuroBeta,
            format = { String.format("%.2f", it) },
            tooltip = "Reduces filter lag whenever you flick the wheel rapidly (counter-steering).\n• Higher (0.10–0.20): instant snap to catch oversteer slides.\n• Lower (0.02–0.05): heavier, more damped wheel weight.",
            target = advDrawer
        ) {
            t.oneEuroBeta = it
            syncPreviewMath()
        }

        addSection("Pedal Steps, Sticks & Gyro Fine Tuning", target = advDrawer)
        addCheck("Fine 10% Tick Grid (OFF = 25% Steps)", t.pedalGridStepPercent == 10, target = advDrawer) {
            t.pedalGridStepPercent = if (it) 10 else 25
        }
        addCheck("Snap Pedals to Discrete Percentage Steps", t.pedalSnapToSteps, target = advDrawer) {
            t.pedalSnapToSteps = it
        }
        addCheck("Haptic Percentage Detents (1.5% anti-chatter hysteresis)", t.pedalHapticDetents, target = advDrawer) {
            t.pedalHapticDetents = it
        }
        addCheck("Floating Virtual Analog Sticks (PS5 Mode)", t.floatingSticks, target = advDrawer) {
            t.floatingSticks = it
        }
        addSlider("Analog Stick Deadzone", 0.0f, 0.30f, 0.01f, t.stickDeadzone, { "${(it * 100).roundToInt()}%" }, target = advDrawer) {
            t.stickDeadzone = it
        }
        addSlider(
            label = "Hand-Steadiness (Gyro Deadzone)",
            minVal = 0.5f, maxVal = 8.0f, step = 0.25f, current = t.gyroAimDeadzoneDps,
            format = { String.format("%.2f °/s", it) },
            tooltip = "Ignores tiny hand vibrations below this turn speed.\n• Raise (2.0–3.5 °/s) if crosshair jitters.\n• Lower (0.5–1.2 °/s) for fine pixel tracking.",
            target = advDrawer
        ) { t.gyroAimDeadzoneDps = it }
        addCheck(
            label = "Invert Vertical Gyro Aim (Y-Axis)",
            checked = t.gyroAimInvertY,
            tooltip = "Flips up/down tilt direction for players who prefer inverted look pitch.",
            target = advDrawer
        ) { t.gyroAimInvertY = it }
        addCheck("3-Finger Tap: Windows Search (Win+S) [OFF = Middle Click]", t.trackpadThreeFingerTapSearch, target = advDrawer) {
            t.trackpadThreeFingerTapSearch = it
        }

        // v2.5 Part 3 & Part 4: Network & Jitter Profiler + .apexpad Backup & Stream Deck Sync
        var settingsDialogRef: AlertDialog? = null
        if (onOpenNetworkDiagnostics != null || onExportBackupRequested != null ||
            onImportBackupRequested != null || onSyncDeckNowRequested != null
        ) {
            addSection("Network Diagnostics, Backup & Local Sync", target = advDrawer)

            if (onOpenNetworkDiagnostics != null) {
                advDrawer.addView(Button(context).apply {
                    text = "Network & Jitter Profiler (RTT / RFC 3550)"
                    isAllCaps = false
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        settingsDialogRef?.dismiss()
                        onOpenNetworkDiagnostics()
                    }
                })
            }

            if (onExportBackupRequested != null || onImportBackupRequested != null) {
                val bkRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                if (onExportBackupRequested != null) {
                    bkRow.addView(Button(context).apply {
                        text = "Export .sfr"
                        isAllCaps = false
                        textSize = 11.5f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(4)
                        }
                        setOnClickListener {
                            settingsDialogRef?.dismiss()
                            onExportBackupRequested()
                        }
                    })
                }
                if (onImportBackupRequested != null) {
                    bkRow.addView(Button(context).apply {
                        text = "Import .sfr / .apexpad"
                        isAllCaps = false
                        textSize = 11.5f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            settingsDialogRef?.dismiss()
                            onImportBackupRequested()
                        }
                    })
                }
                advDrawer.addView(bkRow)
            }

            if (onSyncDeckNowRequested != null) {
                advDrawer.addView(Button(context).apply {
                    text = "Sync Stream Deck to PC Now"
                    isAllCaps = false
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setOnClickListener {
                        onSyncDeckNowRequested()
                    }
                })
            }
        }

        val scroll = ScrollView(context).apply { addView(root) }
        settingsDialogRef = AlertDialog.Builder(context)
            .setTitle("Settings: ${edited.name}")
            .setView(scroll)
            .setPositiveButton("Save & Apply") { _, _ ->
                onProfileSettingsUpdated(edited)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener {
                activeTooltip?.dismiss()
                previewSensor.stop()
                onDialogStateChanged(false)
            }
            .show()
    }

    /**
     * Compact live steering test preview gauge embedded right inside F1 Steering Settings.
     * Pre-allocated paints & RectF -> smooth real-time feedback while tilting the phone.
     */
    private class SteeringPreviewBarView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(18, 24, 34)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            color = Color.rgb(66, 86, 114)
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 11.5f * density
            isFakeBoldText = true
            color = Color.WHITE
        }
        private val outerRect = RectF()
        private val barRect = RectF()

        @Volatile private var steerNorm: Float = 0f
        @Volatile private var angleDeg: Float = 0f
        @Volatile private var pausedFlat: Boolean = false

        fun updateLiveState(normalizedSteer: Float, rawAngleDeg: Float, pausedFlat: Boolean) {
            steerNorm = normalizedSteer.coerceIn(-1f, 1f)
            angleDeg = rawAngleDeg
            this.pausedFlat = pausedFlat
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = 8f * density
            outerRect.set(1f, 1f, w - 1f, h - 1f)
            canvas.drawRoundRect(outerRect, r, r, bgPaint)

            val midX = w * 0.5f
            val s = steerNorm
            if (!pausedFlat && abs(s) > 0.005f) {
                val endX = midX + s * (w * 0.5f - 3f * density)
                barRect.set(min(midX, endX), 3f * density, max(midX, endX), h - 3f * density)
                fillPaint.color = if (abs(s) >= 0.99f) ApexTheme.current.accentGlow else ApexTheme.current.accent
                canvas.drawRoundRect(barRect, r * 0.6f, r * 0.6f, fillPaint)
            }

            canvas.drawRoundRect(outerRect, r, r, strokePaint)
            canvas.drawLine(midX, 2f, midX, h - 2f, strokePaint)

            val pct = (abs(s) * 100f).roundToInt()
            val label = when {
                pausedFlat -> "FLAT PAUSED (Tilt upright to test)"
                pct >= 100 -> "100% FULL LOCK (${angleDeg.roundToInt()}°)"
                else -> "Live Test: ${angleDeg.roundToInt()}°  ($pct%)"
            }
            val baseline = h * 0.5f - (txtPaint.descent() + txtPaint.ascent()) * 0.5f
            canvas.drawText(label, midX, baseline, txtPaint)
        }
    }

    private fun pickButtonMask(
        context: Context,
        title: String,
        currentMask: Int,
        onPicked: (Int) -> Unit
    ) {
        val names = LayoutEditorOverlay.ALL_BUTTON_CHOICES.map { it.first }.toTypedArray()
        val checked = BooleanArray(LayoutEditorOverlay.ALL_BUTTON_CHOICES.size) { i ->
            (currentMask and LayoutEditorOverlay.ALL_BUTTON_CHOICES[i].second) != 0
        }
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMultiChoiceItems(names, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Apply") { _, _ ->
                var mask = 0
                for (i in checked.indices) {
                    if (checked[i]) mask = mask or LayoutEditorOverlay.ALL_BUTTON_CHOICES[i].second
                }
                onPicked(mask)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
