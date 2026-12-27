package com.apexpad.client.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.apexpad.client.theme.ApexTheme
import kotlin.math.roundToInt

/**
 * Dedicated Top-Right In-App Alert Notification Pill (v2.4 Part 2).
 *
 * Keeps the main UI strictly Black / White / Turquoise, routing all warnings/alerts
 * (high thermal >=85°C / >=92°C, failover, VPN TUN, Admin UIPI) here with:
 *  - Matte frosted monochrome pill + 1px desaturated semantic hairline
 *  - Smooth 180ms slide-in / fade animation
 *  - Tap-to-dismiss + auto-dismiss + cooldown rate-limiting via AlertPillController
 */
class AlertPillView(context: Context) : LinearLayout(context) {

    val controller = AlertPillController()

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val iconView: VectorIconView
    private val textView: TextView
    private val bgDrawable = GradientDrawable()

    private val autoHideRunnable = Runnable {
        if (controller.tick(nowMs())) {
            animateOut()
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        elevation = dp(8).toFloat()
        setPadding(dp(11), dp(7), dp(12), dp(7))

        bgDrawable.cornerRadius = dp(12).toFloat()
        background = bgDrawable

        iconView = VectorIconView(context, VectorIconType.ALERT_INFO).apply {
            layoutParams = LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(7)
            }
        }
        addView(iconView)

        textView = TextView(context).apply {
            textSize = 12f
            paint.isFakeBoldText = true
            maxLines = 2
            maxWidth = dp(260)
        }
        addView(textView)

        setOnClickListener {
            controller.dismiss()
            animateOut()
        }
        applyTheme()
    }

    fun applyTheme() {
        val alert = controller.activeAlert
        val pal = ApexTheme.current
        bgDrawable.setColor(pal.alertFill)
        val edgeCol = when (alert?.severity) {
            AlertPillController.Severity.CRITICAL -> pal.alertCrimson
            AlertPillController.Severity.WARNING -> pal.alertAmber
            else -> pal.accent
        }
        bgDrawable.setStroke(dp(1), edgeCol)
        iconView.iconColor = edgeCol
        textView.setTextColor(pal.textPrimary)
    }

    fun showAlert(
        key: String,
        severity: AlertPillController.Severity,
        message: String,
        cooldownMs: Long = AlertPillController.DEFAULT_COOLDOWN_MS,
        autoDismissMs: Long = AlertPillController.DEFAULT_AUTO_DISMISS_MS
    ) {
        val now = nowMs()
        if (!controller.postAlert(key, severity, message, now, cooldownMs, autoDismissMs)) {
            return
        }
        iconView.iconType = when (severity) {
            AlertPillController.Severity.CRITICAL -> VectorIconType.ALERT_CRIT
            AlertPillController.Severity.WARNING -> VectorIconType.ALERT_WARN
            else -> VectorIconType.ALERT_INFO
        }
        textView.text = message
        applyTheme()

        handler.removeCallbacks(autoHideRunnable)
        if (autoDismissMs > 0L) {
            handler.postDelayed(autoHideRunnable, autoDismissMs + 20L)
        }

        animate().cancel()
        if (visibility != View.VISIBLE) {
            alpha = 0f
            translationX = dp(24).toFloat()
            visibility = View.VISIBLE
        }
        animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(180L)
            .start()
    }

    fun dismissImmediate() {
        handler.removeCallbacks(autoHideRunnable)
        controller.dismiss()
        animate().cancel()
        visibility = View.GONE
    }

    private fun animateOut() {
        handler.removeCallbacks(autoHideRunnable)
        animate().cancel()
        animate()
            .alpha(0f)
            .translationX(dp(18).toFloat())
            .setDuration(160L)
            .withEndAction { visibility = View.GONE }
            .start()
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
    private fun dp(v: Int): Int = (v * density).roundToInt()
}
