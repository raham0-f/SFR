package com.apexpad.client.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.apexpad.client.theme.ApexTheme

/**
 * SFR v2.8 4-Category Floating/Docked Bottom Navigation Bar (Reference Image 2 Architecture).
 *
 * - 4 minimalist vector icon tabs (`Play`, `Stand`, `Audio`, `Settings`) with ZERO text clutter
 *   and a subtle active indicator dot beneath the active icon.
 * - Flanking a prominent elevated circular Center Quick Action Orb (`+`) colored strictly in the
 *   active theme accent (**Turquoise** `#00A6B4` in Light Mode, **Bright Red** `#FF3B47` in Dark Mode).
 */
class BottomNavBarView(
    context: Context,
    private val onTabSelected: (tabIndex: Int) -> Unit,
    private val onCenterOrbClicked: () -> Unit
) : FrameLayout(context) {

    companion object {
        const val TAB_PLAY = 0
        const val TAB_STAND = 1
        const val TAB_AUDIO = 2
        const val TAB_SETTINGS = 3
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    var activeTab: Int = TAB_PLAY
        private set

    private val barContainer: LinearLayout
    private val tabIcons = ArrayList<VectorIconView>(4)
    private val tabDots = ArrayList<View>(4)
    private val orbContainer: FrameLayout
    private val orbIcon: VectorIconView

    init {
        clipChildren = false
        clipToPadding = false
        setPadding(dp(14), dp(12), dp(14), dp(10))

        barContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60), Gravity.BOTTOM)
        }

        val leftIcons = listOf(
            TAB_PLAY to VectorIconType.GAMEPAD,
            TAB_STAND to VectorIconType.MONITOR
        )
        val rightIcons = listOf(
            TAB_AUDIO to VectorIconType.AUDIO_BROADCAST,
            TAB_SETTINGS to VectorIconType.SLIDERS
        )

        for ((idx, iconType) in leftIcons) {
            barContainer.addView(buildTabSlot(idx, iconType))
        }
        // Center spacer reserved for the elevated circular Quick Action Orb
        barContainer.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(1))
        })
        for ((idx, iconType) in rightIcons) {
            barContainer.addView(buildTabSlot(idx, iconType))
        }
        addView(barContainer)

        // Elevated circular center Quick Action Orb (Reference Image 2 center button)
        orbIcon = VectorIconView(context, VectorIconType.ORB_PLUS).apply {
            layoutParams = LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        orbContainer = FrameLayout(context).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Quick Actions"
            layoutParams = LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(12)
            }
            addView(orbIcon)
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = true)
            setOnClickListener { onCenterOrbClicked() }
        }
        addView(orbContainer)

        applyTheme()
    }

    private fun buildTabSlot(tabIndex: Int, iconType: VectorIconType): LinearLayout {
        val icon = VectorIconView(context, iconType).apply {
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            SoftTactileUi.clearElevationShadow(this)
        }
        val dot = object : View(context) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            var dotColor: Int = ApexTheme.current.accent
            override fun onDraw(canvas: Canvas) {
                p.color = dotColor
                canvas.drawCircle(width * 0.5f, height * 0.5f, width * 0.5f, p)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(5)).apply { topMargin = dp(5) }
            SoftTactileUi.clearElevationShadow(this)
        }
        tabIcons.add(icon)
        tabDots.add(dot)

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            SoftTactileUi.clearElevationShadow(this)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(icon)
            addView(dot)
            SoftTactileUi.attachPressPhysics(this, hapticOnDown = false)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                setSelectedTab(tabIndex, notify = true)
            }
        }
    }

    fun setSelectedTab(tabIndex: Int, notify: Boolean = false) {
        val clamped = tabIndex.coerceIn(0, 3)
        val changed = (activeTab != clamped)
        activeTab = clamped
        applyTheme()
        if (notify && changed) {
            onTabSelected(clamped)
        }
    }

    fun applyTheme() {
        val pal = ApexTheme.current
        // Single solid opaque rounded GradientDrawable (NEVER LayerDrawable!) + soft tinted outline shadow!
        barContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(28f)
            setColor(pal.card)
            setStroke(dp(1), pal.border)
        }
        SoftTactileUi.applySoftFloatingShadow(barContainer, if (pal.isLight) 6f else 4f, pal)

        orbContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(pal.accent)
            setStroke(dp(3), pal.bg)
        }
        SoftTactileUi.applySoftFloatingShadow(orbContainer, if (pal.isLight) 8f else 6f, pal)
        SoftTactileUi.clearElevationShadow(orbIcon)
        orbIcon.iconColor = pal.onAccent

        for (i in 0 until 4) {
            val active = (i == activeTab)
            SoftTactileUi.clearElevationShadow(tabIcons[i])
            tabIcons[i].iconColor = if (active) pal.accent else pal.textSecondary
            tabDots[i].visibility = if (active) View.VISIBLE else View.INVISIBLE
            tabDots[i].invalidate()
            tabDots[i].background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(pal.accent)
            }
        }
    }
}
