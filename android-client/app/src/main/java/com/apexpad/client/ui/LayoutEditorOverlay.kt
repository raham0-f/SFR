package com.apexpad.client.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.apexpad.client.model.AnalogAxis
import com.apexpad.client.model.ControlItem
import com.apexpad.client.model.ControlType
import com.apexpad.client.model.ControllerProfile
import com.apexpad.client.model.DefaultProfiles
import com.apexpad.client.model.OperatingMode
import com.apexpad.client.protocol.Protocol
import kotlin.math.roundToInt

/**
 * Compact floating visual Layout Editor overlay shared by Controller Mode and Racing Mode.
 *
 * Allows adjusting Width/Height scale, Opacity, Show/Hide, Single or Multi-Button Combo remapping,
 * Pedal Digital vs. Graduated % sensitivity, custom labels, adding new Combo buttons, Snap-to-Grid,
 * Reset Control, and Reset Entire Layout.
 */
class LayoutEditorOverlay(
    context: Context,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onSnapToGridToggled(enabled: Boolean)
        fun onAddComboButtonRequested()
        fun onResetEntireLayoutRequested()
        fun onDoneEditingRequested()
        fun onControlMutated(control: ControlItem)
        fun onControlDeleted(control: ControlItem)
        fun onResetSingleControlRequested(control: ControlItem)
        fun onSubDialogVisibilityChanged(open: Boolean)
    }

    private val density = resources.displayMetrics.density
    private var selectedControl: ControlItem? = null
    private var activeProfile: ControllerProfile? = null
    private var activeMode: OperatingMode = OperatingMode.CONTROLLER
    private var suppressSliderCallbacks: Boolean = false

    private val snapBtn: Button
    private val inspectorPanel: LinearLayout
    private val titleLabel: TextView
    private val widthSeek: SeekBar
    private val widthValText: TextView
    private val heightSeek: SeekBar
    private val heightValText: TextView
    private val opacitySeek: SeekBar
    private val opacityValText: TextView
    private val visibleCheck: CheckBox
    private val pedalAnalogCheck: CheckBox
    private val remapBtn: Button
    private val labelBtn: Button
    private val resetCtrlBtn: Button
    private val deleteCtrlBtn: Button

    init {
        orientation = VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.argb(232, 16, 21, 32))
            setStroke(dp(1), Color.argb(180, 0, 212, 255))
            cornerRadius = dp(12).toFloat()
        }

        // ---- Row 1: Global Edit Toolbar ----
        val globalRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val editTag = TextView(context).apply {
            text = "EDIT LAYOUT"
            setTextColor(Color.rgb(0, 212, 255))
            textSize = 12f
            paint.isFakeBoldText = true
            setPadding(0, 0, dp(10), 0)
        }
        globalRow.addView(editTag)

        snapBtn = makeChipButton("Grid: ON", Color.rgb(32, 72, 96)) {
            val next = !snapBtn.isSelected
            snapBtn.isSelected = next
            snapBtn.text = if (next) "Grid: ON" else "Grid: OFF"
            callbacks.onSnapToGridToggled(next)
        }.apply { isSelected = true }
        globalRow.addView(snapBtn)

        globalRow.addView(makeChipButton("+ Combo", Color.rgb(74, 44, 118)) {
            callbacks.onAddComboButtonRequested()
        })

        globalRow.addView(makeChipButton("Reset All", Color.rgb(92, 46, 46)) {
            callbacks.onResetEntireLayoutRequested()
        })

        val spacer = View(context).apply {
            layoutParams = LayoutParams(0, 1, 1f)
        }
        globalRow.addView(spacer)

        globalRow.addView(makeChipButton("Done & Save", Color.rgb(22, 130, 74)) {
            callbacks.onDoneEditingRequested()
        })

        addView(globalRow)

        // ---- Row 2: Selected Control Inspector (visible when a control is tapped) ----
        inspectorPanel = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleLabel = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            paint.isFakeBoldText = true
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(titleLabel)

        visibleCheck = CheckBox(context).apply {
            text = "Visible"
            setTextColor(Color.WHITE)
            textSize = 11.5f
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressSliderCallbacks) return@setOnCheckedChangeListener
                val ctrl = selectedControl ?: return@setOnCheckedChangeListener
                ctrl.visible = isChecked
                if (ctrl.mappedAnalogAxis == AnalogAxis.CLUTCH_RY_POS || ctrl.mappedAnalogAxis == AnalogAxis.HANDBRAKE_RY_POS) {
                    activeProfile?.tuning?.clutchAnalogEnabled = isChecked
                }
                callbacks.onControlMutated(ctrl)
            }
        }
        headerRow.addView(visibleCheck)

        pedalAnalogCheck = CheckBox(context).apply {
            text = "Graduated %"
            setTextColor(Color.rgb(90, 235, 160))
            textSize = 11.5f
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressSliderCallbacks) return@setOnCheckedChangeListener
                val ctrl = selectedControl ?: return@setOnCheckedChangeListener
                ctrl.pedalAnalogOverride = isChecked
                val tuning = activeProfile?.tuning
                if (tuning != null) {
                    when (ctrl.mappedAnalogAxis) {
                        AnalogAxis.R2_THROTTLE -> tuning.throttleAnalogEnabled = isChecked
                        AnalogAxis.L2_BRAKE -> tuning.brakeAnalogEnabled = isChecked
                        AnalogAxis.CLUTCH_RY_POS, AnalogAxis.HANDBRAKE_RY_POS -> tuning.clutchAnalogEnabled = isChecked
                        else -> {}
                    }
                }
                callbacks.onControlMutated(ctrl)
            }
        }
        headerRow.addView(pedalAnalogCheck)

        remapBtn = makeChipButton("Map / Combo", Color.rgb(44, 62, 108)) {
            selectedControl?.let { openRemapDialog(it) }
        }
        headerRow.addView(remapBtn)

        labelBtn = makeChipButton("Label", Color.rgb(48, 56, 74)) {
            selectedControl?.let { openRenameLabelDialog(it) }
        }
        headerRow.addView(labelBtn)

        resetCtrlBtn = makeChipButton("Reset", Color.rgb(74, 58, 38)) {
            selectedControl?.let { callbacks.onResetSingleControlRequested(it) }
        }
        headerRow.addView(resetCtrlBtn)

        deleteCtrlBtn = makeChipButton("Del", Color.rgb(122, 36, 36)) {
            selectedControl?.let { callbacks.onControlDeleted(it) }
        }
        headerRow.addView(deleteCtrlBtn)

        inspectorPanel.addView(headerRow)

        // ---- Row 3: Width / Height / Opacity Sliders ----
        val sliderRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }

        val wTriple = makeCompactSlider("W", 150) { progress ->
            if (suppressSliderCallbacks) return@makeCompactSlider
            val ctrl = selectedControl ?: return@makeCompactSlider
            ctrl.widthScale = 0.5f + (progress / 100f)
            widthValText.text = "${(ctrl.widthScale * 100).roundToInt()}%"
            callbacks.onControlMutated(ctrl)
        }
        widthSeek = wTriple.second
        widthValText = wTriple.third
        sliderRow.addView(wTriple.first)

        val hTriple = makeCompactSlider("H", 150) { progress ->
            if (suppressSliderCallbacks) return@makeCompactSlider
            val ctrl = selectedControl ?: return@makeCompactSlider
            ctrl.heightScale = 0.5f + (progress / 100f)
            heightValText.text = "${(ctrl.heightScale * 100).roundToInt()}%"
            callbacks.onControlMutated(ctrl)
        }
        heightSeek = hTriple.second
        heightValText = hTriple.third
        sliderRow.addView(hTriple.first)

        val oTriple = makeCompactSlider("Alpha", 80) { progress ->
            if (suppressSliderCallbacks) return@makeCompactSlider
            val ctrl = selectedControl ?: return@makeCompactSlider
            ctrl.opacity = 0.2f + (progress / 100f)
            opacityValText.text = "${(ctrl.opacity * 100).roundToInt()}%"
            callbacks.onControlMutated(ctrl)
        }
        opacitySeek = oTriple.second
        opacityValText = oTriple.third
        sliderRow.addView(oTriple.first)

        inspectorPanel.addView(sliderRow)
        addView(inspectorPanel)
    }

    fun bindContext(profile: ControllerProfile, mode: OperatingMode) {
        activeProfile = profile
        activeMode = mode
    }

    fun bindSelectedControl(control: ControlItem?) {
        selectedControl = control
        if (control == null) {
            inspectorPanel.visibility = View.GONE
            repositionBar(placeAtTop = false)
            return
        }

        // Automatically dock inspector bar away from the control being edited
        repositionBar(placeAtTop = control.yPercent > 0.62f)

        suppressSliderCallbacks = true
        inspectorPanel.visibility = View.VISIBLE
        titleLabel.text = "${control.customLabel.ifEmpty { control.id }} (${control.controlType.wireName})"

        visibleCheck.isChecked = control.visible
        val isPedal = control.controlType == ControlType.GRADUATED_PEDAL
        pedalAnalogCheck.visibility = if (isPedal) View.VISIBLE else View.GONE
        if (isPedal) {
            pedalAnalogCheck.isChecked = activeProfile?.tuning?.isPedalAnalogEnabled(control) ?: true
        }

        remapBtn.visibility = if (control.controlType == ControlType.BUTTON || isPedal) View.VISIBLE else View.GONE
        remapBtn.text = if (isPedal) "Axis" else "Map / Combo"
        deleteCtrlBtn.visibility = if (control.id.startsWith("custom_") || control.id.startsWith("fg_combo_")) {
            View.VISIBLE
        } else {
            View.GONE
        }

        widthSeek.progress = ((control.widthScale - 0.5f) * 100f).roundToInt().coerceIn(0, 150)
        widthValText.text = "${(control.widthScale * 100).roundToInt()}%"
        heightSeek.progress = ((control.heightScale - 0.5f) * 100f).roundToInt().coerceIn(0, 150)
        heightValText.text = "${(control.heightScale * 100).roundToInt()}%"
        opacitySeek.progress = ((control.opacity - 0.2f) * 100f).roundToInt().coerceIn(0, 80)
        opacityValText.text = "${(control.opacity * 100).roundToInt()}%"
        suppressSliderCallbacks = false
    }

    private fun repositionBar(placeAtTop: Boolean) {
        val lp = layoutParams as? FrameLayout.LayoutParams ?: return
        val desiredGravity = if (placeAtTop) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        if (lp.gravity != desiredGravity) {
            lp.gravity = desiredGravity
            lp.topMargin = if (placeAtTop) dp(50) else 0
            lp.bottomMargin = if (placeAtTop) 0 else dp(8)
            layoutParams = lp
        }
    }

    private fun openRemapDialog(control: ControlItem) {
        callbacks.onSubDialogVisibilityChanged(true)
        if (control.controlType == ControlType.GRADUATED_PEDAL) {
            val axes = arrayOf(
                AnalogAxis.R2_THROTTLE,
                AnalogAxis.L2_BRAKE,
                AnalogAxis.CLUTCH_RY_POS,
                AnalogAxis.HANDBRAKE_RY_POS
            )
            val labels = arrayOf("Throttle (R2)", "Brake (L2)", "Clutch (RY+ 0..32767)", "Handbrake (RY+ 0..32767)")
            val currentIdx = axes.indexOf(control.mappedAnalogAxis).coerceAtLeast(0)
            AlertDialog.Builder(context)
                .setTitle("Select Pedal Analog Axis")
                .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                    control.mappedAnalogAxis = axes[which]
                    callbacks.onControlMutated(control)
                    bindSelectedControl(control)
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .setOnDismissListener { callbacks.onSubDialogVisibilityChanged(false) }
                .show()
            return
        }

        // Multi-Select Single Button / Simultaneous Combo Macro Remapper
        val names = ALL_BUTTON_CHOICES.map { it.first }.toTypedArray()
        val checked = BooleanArray(ALL_BUTTON_CHOICES.size) { i ->
            (control.mappedButtonMask and ALL_BUTTON_CHOICES[i].second) != 0
        }

        AlertDialog.Builder(context)
            .setTitle("Bind Single Button or Multi-Button Combo")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Apply") { _, _ ->
                var newMask = 0
                for (i in checked.indices) {
                    if (checked[i]) newMask = newMask or ALL_BUTTON_CHOICES[i].second
                }
                control.mappedButtonMask = newMask
                control.isActionRecenter = false
                if (control.customLabel.isEmpty() || control.id.startsWith("custom_")) {
                    control.customLabel = DefaultProfiles.formatButtonMask(newMask)
                }
                callbacks.onControlMutated(control)
                bindSelectedControl(control)
            }
            .setNeutralButton("Recenter Action") { _, _ ->
                control.mappedButtonMask = 0
                control.isActionRecenter = true
                control.customLabel = "RECENTER"
                callbacks.onControlMutated(control)
                bindSelectedControl(control)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { callbacks.onSubDialogVisibilityChanged(false) }
            .show()
    }

    private fun openRenameLabelDialog(control: ControlItem) {
        callbacks.onSubDialogVisibilityChanged(true)
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setText(control.customLabel)
            hint = "e.g. DRS, ERS, L1+R1, CLUTCH"
        }
        val box = ScrollView(context).apply {
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(input)
        }
        AlertDialog.Builder(context)
            .setTitle("Custom Control Label")
            .setView(box)
            .setPositiveButton("OK") { _, _ ->
                control.customLabel = input.text.toString().trim().take(12)
                callbacks.onControlMutated(control)
                bindSelectedControl(control)
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { callbacks.onSubDialogVisibilityChanged(false) }
            .show()
    }

    private fun makeChipButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(30)
            minimumHeight = dp(30)
            setPadding(dp(9), dp(2), dp(9), dp(2))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(7).toFloat()
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCompactSlider(
        label: String,
        maxVal: Int,
        onChange: (Int) -> Unit
    ): Triple<LinearLayout, SeekBar, TextView> {
        val container = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val lbl = TextView(context).apply {
            text = label
            setTextColor(Color.rgb(180, 200, 225))
            textSize = 11f
        }
        val valTxt = TextView(context).apply {
            text = "100%"
            setTextColor(Color.WHITE)
            textSize = 10.5f
            minWidth = dp(34)
            gravity = Gravity.END
        }
        val seek = SeekBar(context).apply {
            max = maxVal
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onChange(progress)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        container.addView(lbl)
        container.addView(seek)
        container.addView(valTxt)
        return Triple(container, seek, valTxt)
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    companion object {
        val ALL_BUTTON_CHOICES: List<Pair<String, Int>> = listOf(
            "Cross (✕ / A)" to Protocol.BTN_CROSS,
            "Circle (○ / B)" to Protocol.BTN_CIRCLE,
            "Square (□ / X)" to Protocol.BTN_SQUARE,
            "Triangle (△ / Y)" to Protocol.BTN_TRIANGLE,
            "L1 / LB (Downshift)" to Protocol.BTN_L1,
            "R1 / RB (Upshift)" to Protocol.BTN_R1,
            "L3 (Left Stick Click)" to Protocol.BTN_L3,
            "R3 (Right Stick Click)" to Protocol.BTN_R3,
            "D-Pad Up" to Protocol.BTN_DPAD_UP,
            "D-Pad Down" to Protocol.BTN_DPAD_DOWN,
            "D-Pad Left" to Protocol.BTN_DPAD_LEFT,
            "D-Pad Right" to Protocol.BTN_DPAD_RIGHT,
            "Create / Share / Back" to Protocol.BTN_CREATE,
            "Options / Start" to Protocol.BTN_OPTIONS,
            "PS / Guide" to Protocol.BTN_PS,
            "Touchpad Click" to Protocol.BTN_TOUCHPAD
        )
    }
}
